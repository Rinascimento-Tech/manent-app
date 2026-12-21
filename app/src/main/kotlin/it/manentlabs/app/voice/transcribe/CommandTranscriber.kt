// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.transcribe

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import it.manentlabs.app.audio.PcmFormat
import it.manentlabs.app.gateway.Gateway
import it.manentlabs.app.voice.VoiceHttp
import it.manentlabs.app.voice.agent.AgentClient
import it.manentlabs.app.voice.routes.TranscriptionEngine
import it.manentlabs.app.voice.routes.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** How long the last transcription took, for the settings: [elapsedMs] for [audioMs] of audio. */
data class TranscriptionTiming(val audioMs: Long, val elapsedMs: Long, val heard: Boolean)

/**
 * Turns a command's audio into text through either the paired gateway or an
 * OpenAI-compatible Whisper endpoint (`/v1/audio/transcriptions`), as chosen in
 * [VoiceSettings]. Temporary WAV files are always deleted once the call ends.
 */
@Singleton
class CommandTranscriber @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gateway: Gateway,
    private val settings: VoiceSettings,
    @VoiceHttp http: OkHttpClient,
) {
    private val whisperHttp = http.newBuilder()
        .callTimeout(WHISPER_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(WHISPER_TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    private val _lastTiming = MutableStateFlow<TranscriptionTiming?>(null)

    /** The last transcription's timing; kept in memory only. */
    val lastTiming: StateFlow<TranscriptionTiming?> = _lastTiming.asStateFlow()

    /** The command's text, trimmed; null when unavailable or nothing was heard. */
    suspend fun transcribe(pcm: ShortArray): String? = withContext(Dispatchers.IO) {
        val config = settings.state.value
        val useWhisper = config.transcriptionEngine == TranscriptionEngine.WHISPER_API
        if (!useWhisper && gateway.transcriberBlock.value != null) return@withContext null
        if (useWhisper && !config.whisperReady) return@withContext null

        val folder = File(context.cacheDir, FOLDER).apply { mkdirs() }
        val wav = File(folder, "command-${UUID.randomUUID()}.wav")
        val started = SystemClock.elapsedRealtime()
        try {
            wav.writeBytes(Wav.of(pcm))
            val text = if (useWhisper) {
                transcribeWithWhisper(
                    wav = wav,
                    address = config.whisperUrl,
                    model = config.whisperModel,
                    apiKey = settings.whisperKey(),
                    language = Locale.getDefault().language,
                )
            } else {
                gateway.transcribe(wav, Locale.getDefault().toLanguageTag())
            }?.trim()?.takeIf { it.isNotEmpty() }
            _lastTiming.value = TranscriptionTiming(
                audioMs = PcmFormat.samplesToMs(pcm.size.toLong()),
                elapsedMs = SystemClock.elapsedRealtime() - started,
                heard = text != null,
            )
            text
        } catch (e: IOException) {
            Log.w(TAG, "Could not transcribe command audio: ${e::class.java.simpleName}")
            null
        } finally {
            wav.delete()
        }
    }

    private fun transcribeWithWhisper(
        wav: File,
        address: String,
        model: String,
        apiKey: String?,
        language: String,
    ): String? {
        val url = AgentClient.endpoint(address, "audio/transcriptions") ?: return null
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", wav.name, wav.asRequestBody(WAV_MEDIA))
            .addFormDataPart("model", model.trim().ifBlank { DEFAULT_WHISPER_MODEL })
            .apply {
                if (language.isNotBlank()) addFormDataPart("language", language)
            }
            .build()
        val builder = Request.Builder().url(url).post(body)
        if (!apiKey.isNullOrBlank()) builder.header("Authorization", "Bearer ${apiKey.trim()}")
        whisperHttp.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Whisper HTTP ${response.code}")
            }
            return parseWhisperText(response.body?.string())
        }
    }

    companion object {
        private const val TAG = "Manent:Assist"
        private const val FOLDER = "voice-commands"
        private const val WHISPER_TIMEOUT_S = 30L
        private const val DEFAULT_WHISPER_MODEL = "whisper-1"
        private val WAV_MEDIA = "audio/wav".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        internal fun parseWhisperText(body: String?): String? {
            if (body.isNullOrBlank()) return null
            val obj = try {
                json.parseToJsonElement(body) as? JsonObject
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            return (obj?.get("text") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}
