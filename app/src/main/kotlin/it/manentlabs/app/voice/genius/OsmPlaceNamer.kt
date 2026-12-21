// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.genius

import it.manentlabs.app.voice.VoiceHttp
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves a human-readable POI name (e.g. "Coop", "Lidl", "Palestra") for an auto-discovered
 * GPS cluster using OpenStreetMap Nominatim reverse geocoding.
 */
@Singleton
class OsmPlaceNamer @Inject constructor(@VoiceHttp http: OkHttpClient) {
    private val client = http.newBuilder()
        .callTimeout(TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    /** Blocking best-effort reverse geocode; returns null on network/parse failure. */
    fun lookupName(latitude: Double, longitude: Double): String? {
        val url = NOMINATIM_URL.toHttpUrl().newBuilder()
            .addQueryParameter("format", "jsonv2")
            .addQueryParameter("lat", String.format(Locale.US, "%.6f", latitude))
            .addQueryParameter("lon", String.format(Locale.US, "%.6f", longitude))
            .addQueryParameter("zoom", "18")
            .addQueryParameter("addressdetails", "1")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                parseNominatimPlaceName(response.body?.string())
            }
        } catch (_: IOException) {
            null
        }
    }

    companion object {
        private const val TIMEOUT_S = 5L
        private const val NOMINATIM_URL = "https://nominatim.openstreetmap.org/reverse"
        private const val USER_AGENT = "ManentApp/0.5 (https://manentlabs.it)"
        private val json = Json { ignoreUnknownKeys = true }

        /** Pure-Kotlin parser for Nominatim `jsonv2` responses (unit-testable offline). */
        fun parseNominatimPlaceName(rawJson: String?): String? {
            if (rawJson.isNullOrBlank()) return null
            val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null

            val directName = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()
            if (!directName.isNullOrBlank()) return directName.take(MAX_NAME_LEN)

            val address = obj["address"] as? JsonObject ?: return null
            val priorityKeys = listOf(
                "shop", "supermarket", "amenity", "leisure", "building", "office", "road",
            )
            for (key in priorityKeys) {
                val value = (address[key] as? JsonPrimitive)?.contentOrNull?.trim()
                if (!value.isNullOrBlank()) return value.take(MAX_NAME_LEN)
            }
            return null
        }

        private const val MAX_NAME_LEN = 48
    }
}
