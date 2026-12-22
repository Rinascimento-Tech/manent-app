// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.genius

import it.manentlabs.app.voice.CommandOutcome
import it.manentlabs.app.voice.VoiceHttp
import it.manentlabs.app.voice.agent.KnownPlace
import it.manentlabs.app.voice.webhook.WebhookUrl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Compact context snapshot pulled from a standalone Genius Personal OS server. */
data class RemoteGeniusContext(
    val currentPlace: String? = null,
    val knownPlaces: List<KnownPlace> = emptyList(),
    val profileHints: List<String> = emptyList(),
    val earlierDayNotes: List<String> = emptyList(),
    val omnesisMemories: List<String> = emptyList(),
)

/** Result of a single-hop audio turn (`POST /genius/audio-turn`): transcript + command outcome. */
data class AudioTurnResult(
    val text: String?,
    val outcome: CommandOutcome,
)

/**
 * Lightweight edge-to-core sync client for a standalone Genius service (`POST /genius/events` and `GET /genius/context`).
 * Short timeouts (3s) so edge voice commands never stall when Genius is unreachable or offline.
 */
@Singleton
class GeniusSyncClient @Inject constructor(@VoiceHttp http: OkHttpClient) {
    private val client = http.newBuilder()
        .callTimeout(TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_S, TimeUnit.SECONDS)
        .build()
    private val turnClient = http.newBuilder()
        .callTimeout(TURN_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(TURN_TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cached: RemoteGeniusContext? = null

    /** Zero-latency read of the last synced context snapshot (never blocks voice dispatch). */
    fun cachedContext(): RemoteGeniusContext? = cached

    /** Checks `GET /health` on a Genius server. Blocking. */
    fun checkHealth(baseUrl: String): Boolean {
        val url = endpoint(baseUrl, "/health") ?: return false
        val req = Request.Builder().url(url).get().build()
        return runCatching {
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    /**
     * Single-address Personal OS turn: sends spoken text + passive place signals to `POST /genius/turn`.
     * Genius resolves the place, loads the right MCP servers, runs the LLM, records memory, and returns
     * the concise spoken reply.
     */
    fun askTurn(
        baseUrl: String,
        deviceId: String,
        text: String,
        locale: String,
        place: String? = null,
        wifiSsid: String? = null,
        latitude: Double? = null,
        longitude: Double? = null,
    ): CommandOutcome {
        val url = endpoint(baseUrl, "/genius/turn") ?: return CommandOutcome.Failed("bad Genius address")
        val tzOffsetMin = ZonedDateTime.now().offset.totalSeconds / 60
        val payload = buildJsonObject {
            put("text", text)
            put("device_id", deviceId)
            put("device_kind", "mobile")
            put("locale", locale)
            put("tz_offset_minutes", tzOffsetMin)
            if (!place.isNullOrBlank()) put("place", place)
            if (!wifiSsid.isNullOrBlank()) put("wifi_ssid", wifiSsid)
            if (latitude != null) put("latitude", latitude)
            if (longitude != null) put("longitude", longitude)
        }.toString()

        val req = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        return runCatching {
            turnClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching CommandOutcome.Failed("Genius HTTP ${resp.code}")
                val speech = parseTurnSpeech(resp.body?.string())
                if (!speech.isNullOrBlank()) {
                    CommandOutcome.Done(speech = speech, answered = true)
                } else {
                    CommandOutcome.Failed("empty Genius reply")
                }
            }
        }.getOrElse { CommandOutcome.Failed("Genius unreachable") }
    }

    /**
     * Single-hop voice turn: streams raw WAV audio directly to `POST /genius/audio-turn` so Genius
     * performs local STT + place routing + MCP execution in one roundtrip (no Omnesis gateway hop).
     */
    fun askAudioTurn(
        baseUrl: String,
        deviceId: String,
        wavBytes: ByteArray,
        locale: String,
        place: String? = null,
        wifiSsid: String? = null,
        latitude: Double? = null,
        longitude: Double? = null,
    ): AudioTurnResult {
        val url = endpoint(baseUrl, "/genius/audio-turn")
            ?: return AudioTurnResult(null, CommandOutcome.Failed("bad Genius address"))
        val tzOffsetMin = ZonedDateTime.now().offset.totalSeconds / 60
        val reqBuilder = Request.Builder()
            .url(url)
            .post(wavBytes.toRequestBody(WAV_MEDIA))
            .header("X-Genius-Device-Id", sanitizeHeader(deviceId))
            .header("X-Genius-Device-Kind", "mobile")
            .header("X-Genius-Locale", sanitizeHeader(locale))
            .header("X-Genius-Tz-Offset", tzOffsetMin.toString())
        if (!place.isNullOrBlank()) reqBuilder.header("X-Genius-Place", sanitizeHeader(place))
        if (!wifiSsid.isNullOrBlank()) reqBuilder.header("X-Genius-Wifi-Ssid", sanitizeHeader(wifiSsid))
        if (latitude != null) reqBuilder.header("X-Genius-Latitude", latitude.toString())
        if (longitude != null) reqBuilder.header("X-Genius-Longitude", longitude.toString())

        return runCatching {
            turnClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@runCatching AudioTurnResult(null, CommandOutcome.Failed("Genius HTTP ${resp.code}"))
                }
                val raw = resp.body?.string()
                val text = parseTurnField(raw, "text")
                val speech = parseTurnField(raw, "speech")
                when {
                    !speech.isNullOrBlank() -> AudioTurnResult(text, CommandOutcome.Done(speech = speech, answered = true))
                    text.isNullOrBlank() -> AudioTurnResult(null, CommandOutcome.NotUnderstood("nothing transcribed"))
                    else -> AudioTurnResult(text, CommandOutcome.Failed("empty Genius reply"))
                }
            }
        }.getOrElse { AudioTurnResult(null, CommandOutcome.Failed("Genius unreachable")) }
    }

    /** Push one completed voice turn + optional passive place signal to Genius (best-effort, idempotent). */
    fun pushVoiceTurn(
        baseUrl: String,
        deviceId: String,
        userText: String,
        assistantText: String,
        place: String?,
        wifiSsid: String? = null,
        latitude: Double? = null,
        longitude: Double? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val url = endpoint(baseUrl, "/genius/events") ?: return false
        val tzOffsetMin = ZonedDateTime.now().offset.totalSeconds / 60
        val events = buildJsonArray {
            addJsonObject {
                put("event_id", "turn-${UUID.randomUUID().toString().take(12)}")
                put("kind", "voice_turn")
                put("device_id", deviceId)
                put("device_kind", "mobile")
                put("timestamp_ms", nowMs)
                if (!place.isNullOrBlank()) put("place", place)
                put(
                    "payload",
                    buildJsonObject {
                        put("user_text", userText)
                        put("assistant_text", assistantText)
                    },
                )
            }
            if (!wifiSsid.isNullOrBlank() || (latitude != null && longitude != null)) {
                addJsonObject {
                    put("event_id", "visit-${UUID.randomUUID().toString().take(12)}")
                    put("kind", "place_visit")
                    put("device_id", deviceId)
                    put("device_kind", "mobile")
                    put("timestamp_ms", nowMs)
                    if (!place.isNullOrBlank()) put("place", place)
                    put(
                        "payload",
                        buildJsonObject {
                            if (!wifiSsid.isNullOrBlank()) put("wifi_ssid", wifiSsid)
                            if (latitude != null) put("latitude", latitude)
                            if (longitude != null) put("longitude", longitude)
                        },
                    )
                }
            }
        }
        val body = buildJsonObject {
            put("tz_offset_minutes", tzOffsetMin)
            put("events", events)
        }.toString()

        val req = Request.Builder()
            .url(url)
            .post(body.toRequestBody(JSON_MEDIA))
            .build()
        return runCatching {
            client.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    /**
     * Pull compact context bundle from Genius in background and update [cachedContext].
     * Never sends raw voice transcripts in GET query strings to avoid plaintext access logs.
     */
    fun refreshContext(
        baseUrl: String,
        currentPlace: String? = null,
    ): RemoteGeniusContext? {
        val base = endpoint(baseUrl, "/genius/context") ?: return null
        val tzOffsetMin = ZonedDateTime.now().offset.totalSeconds / 60
        val urlBuilder = base.newBuilder()
            .addQueryParameter("tz_offset_minutes", tzOffsetMin.toString())
        if (!currentPlace.isNullOrBlank()) urlBuilder.addQueryParameter("place", currentPlace)

        val req = Request.Builder().url(urlBuilder.build()).get().build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                parseContextResponse(resp.body?.string())?.also { cached = it }
            }
        }.getOrNull()
    }

    companion object {
        private const val TIMEOUT_S = 3L
        private const val TURN_TIMEOUT_S = 60L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val WAV_MEDIA = "audio/wav".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        private fun sanitizeHeader(value: String): String =
            value.trim().filter { it in '\u0020'..'\u007E' }

        fun parseTurnField(raw: String?, field: String): String? {
            if (raw.isNullOrBlank()) return null
            val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
            return (obj[field] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }

        fun parseTurnSpeech(raw: String?): String? = parseTurnField(raw, "speech")

        fun endpoint(baseUrl: String, path: String): HttpUrl? {
            val trimmed = baseUrl.trim().trimEnd('/')
            if (!WebhookUrl.isValid(trimmed)) return null
            return "$trimmed$path".toHttpUrlOrNull()
        }

        fun parseContextResponse(raw: String?): RemoteGeniusContext? {
            if (raw.isNullOrBlank()) return null
            val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null

            fun strList(key: String): List<String> =
                (obj[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }.orEmpty()

            val places = (obj["known_places"] as? JsonArray)?.mapNotNull { el ->
                val p = el as? JsonObject ?: return@mapNotNull null
                val id = (p["id"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                val name = (p["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
                KnownPlace(
                    id = id,
                    name = name,
                    wifiSsid = (p["wifi_ssid"] as? JsonPrimitive)?.contentOrNull,
                    latitude = (p["latitude"] as? JsonPrimitive)?.doubleOrNull,
                    longitude = (p["longitude"] as? JsonPrimitive)?.doubleOrNull,
                    radiusMeters = (p["radius_meters"] as? JsonPrimitive)?.doubleOrNull ?: 150.0,
                )
            }.orEmpty()

            return RemoteGeniusContext(
                currentPlace = (obj["current_place"] as? JsonPrimitive)?.contentOrNull,
                knownPlaces = places,
                profileHints = strList("profile_hints"),
                earlierDayNotes = strList("earlier_day_notes"),
                omnesisMemories = strList("omnesis_memories"),
            )
        }
    }
}
