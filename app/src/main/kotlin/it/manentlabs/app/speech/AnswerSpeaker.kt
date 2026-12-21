// SPDX-License-Identifier: MIT

package it.manentlabs.app.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** One Android TTS voice selectable by the user. */
data class TtsVoice(
    val name: String,
    val label: String,
    val network: Boolean,
)

/**
 * Reads replies aloud with the phone's text-to-speech engine, through
 * headphones when connected, otherwise the speaker. Uses the voice and
 * speech rate chosen in [SpokenAnswerSettings].
 */
@Singleton
class AnswerSpeaker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: SpokenAnswerSettings,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .build()

    private val _voices = MutableStateFlow<List<TtsVoice>>(emptyList())

    /** Voices available for the phone's language, offline ones first. Populated once TTS starts. */
    val voices: StateFlow<List<TtsVoice>> = _voices.asStateFlow()

    private var engine: TextToSpeech? = null
    private var created: TextToSpeech? = null
    private var voiceByName: Map<String, Voice> = emptyMap()
    private var starting = false
    private var ready = false
    private val waiting = ArrayDeque<String>()

    /** Initialises the TTS engine if not started yet so [voices] can be shown in settings. */
    @Synchronized
    fun warmup() {
        if (ready || engine != null || starting) return
        startEngine()
    }

    @Synchronized
    fun speak(text: String) {
        if (ready) {
            say(text)
            return
        }
        waiting.addLast(text)
        if (engine == null && !starting) {
            startEngine()
        }
    }

    private fun startEngine() {
        starting = true
        // Some phones call onInit from inside the constructor, before the
        // assignment below; onInit then finds the engine through [created].
        created = TextToSpeech(context, ::onInit)
        if (starting) engine = created
        created = null
    }

    @Synchronized
    private fun onInit(status: Int) {
        val tts = engine ?: created ?: return
        engine = tts
        starting = false
        if (status != TextToSpeech.SUCCESS) {
            Log.w(TAG, "Text-to-speech did not start ($status)")
            tts.shutdown()
            engine = null
            waiting.clear()
            return
        }
        tts.setAudioAttributes(attributes)
        val language = tts.setLanguage(Locale.getDefault())
        if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.w(TAG, "No voice for ${Locale.getDefault()}; using the engine's default")
        }
        tts.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) = release()

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) = release()
            },
        )
        val available = runCatching { tts.voices }.getOrNull().orEmpty().filter { !it.isNotInstalled() }
        voiceByName = available.associateBy { it.name }
        _voices.value = listVoices(available, Locale.getDefault())
        ready = true
        while (waiting.isNotEmpty()) say(waiting.removeFirst())
    }

    private fun say(text: String) {
        val tts = engine ?: return
        val cfg = settings.config.value
        tts.setSpeechRate(cfg.speechRate)
        applyVoice(tts, cfg.voiceName)
        audio.requestAudioFocus(focus)
        if (tts.speak(text, TextToSpeech.QUEUE_ADD, null, UUID.randomUUID().toString()) != TextToSpeech.SUCCESS) {
            Log.w(TAG, "Text-to-speech refused a reply")
            release()
        }
    }

    private fun applyVoice(tts: TextToSpeech, voiceName: String?) {
        val target = voiceName?.takeIf { it.isNotBlank() }?.let(voiceByName::get)
        if (target != null) {
            tts.voice = target
        } else {
            tts.setLanguage(Locale.getDefault())
        }
    }

    @Synchronized
    private fun release() {
        if (engine?.isSpeaking != true) audio.abandonAudioFocusRequest(focus)
    }

    companion object {
        private const val TAG = "Manent:Speech"

        private fun listVoices(available: List<Voice>, locale: Locale): List<TtsVoice> {
            val lang = locale.language
            val matching = available.filter { it.locale?.language.equals(lang, ignoreCase = true) }
            val chosen = if (matching.isNotEmpty()) matching else available
            return chosen
                .sortedWith(compareBy<Voice> { it.isNetworkConnectionRequired }.thenByDescending { it.quality }.thenBy { it.name })
                .map { voice ->
                    TtsVoice(
                        name = voice.name,
                        label = formatVoiceLabel(voice.name, voice.locale, voice.isNetworkConnectionRequired),
                        network = voice.isNetworkConnectionRequired,
                    )
                }
        }

        private fun Voice.isNotInstalled(): Boolean =
            features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true

        /** Turns raw Android voice IDs like `it-it-x-itd-local` into a readable label. */
        internal fun formatVoiceLabel(name: String, locale: Locale?, network: Boolean): String {
            val lang = locale?.getDisplayName(Locale.getDefault())
                ?.replaceFirstChar { it.titlecase(Locale.getDefault()) }
                ?: name
            val shortId = name
                .substringAfter("-x-", missingDelimiterValue = name)
                .removeSuffix("-local")
                .removeSuffix("-network")
                .take(20)
            val suffix = if (network) "online" else "offline"
            return if (shortId.isBlank() || shortId.equals(lang, ignoreCase = true)) "$lang ($suffix)" else "$lang · $shortId ($suffix)"
        }
    }
}
