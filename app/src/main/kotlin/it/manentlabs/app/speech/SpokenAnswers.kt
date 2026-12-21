// SPDX-License-Identifier: MIT

package it.manentlabs.app.speech

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import it.manentlabs.app.voice.CommandOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Which of a destination's replies the phone reads aloud. */
enum class SpokenAnswers {
    /** None: the pendant's pulses are the only feedback. */
    OFF,

    /** Answers to questions ("the boiler is at 52 degrees"), not confirmations. */
    QUESTIONS,

    /** Every reply, confirmations ("turned on the light") included. */
    ALWAYS,
}

/** Complete TTS configuration: when to speak, which Android voice, and how fast. */
data class SpokenAnswerConfig(
    val mode: SpokenAnswers = SpokenAnswers.QUESTIONS,
    /** Android TTS [android.speech.tts.Voice.getName], or null for the system default voice. */
    val voiceName: String? = null,
    val speechRate: Float = DEFAULT_SPEECH_RATE,
) {
    companion object {
        const val DEFAULT_SPEECH_RATE = 1.0f
        val SPEECH_RATES = listOf(0.85f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

        fun clampRate(rate: Float): Float = rate.coerceIn(0.5f, 2.5f)
    }
}

/** What to say aloud for [outcome] under [mode]; null to stay quiet. */
fun spokenReply(outcome: CommandOutcome, mode: SpokenAnswers): String? {
    val done = outcome as? CommandOutcome.Done ?: return null
    val speech = done.speech?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when (mode) {
        SpokenAnswers.OFF -> null
        SpokenAnswers.QUESTIONS -> speech.takeIf { done.answered }
        SpokenAnswers.ALWAYS -> speech
    }
}

/** The chosen [SpokenAnswers], TTS voice and speech rate, kept on the phone. */
@Singleton
class SpokenAnswerSettings @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _config = MutableStateFlow(read())
    private val mode = MutableStateFlow(_config.value.mode)

    val state: StateFlow<SpokenAnswers> = mode.asStateFlow()
    val config: StateFlow<SpokenAnswerConfig> = _config.asStateFlow()

    fun set(value: SpokenAnswers) = edit { putString(KEY_MODE, value.name) }

    fun setVoice(name: String?) = edit {
        if (name.isNullOrBlank()) remove(KEY_VOICE) else putString(KEY_VOICE, name)
    }

    fun setSpeechRate(rate: Float) = edit {
        putFloat(KEY_RATE, SpokenAnswerConfig.clampRate(rate))
    }

    private fun edit(change: android.content.SharedPreferences.Editor.() -> Unit) {
        synchronized(this) {
            prefs.edit().apply(change).apply()
            val next = read()
            _config.value = next
            mode.value = next.mode
        }
    }

    private fun read(): SpokenAnswerConfig {
        val m = prefs.getString(KEY_MODE, null)
            ?.let { saved -> SpokenAnswers.entries.firstOrNull { it.name == saved } }
            ?: SpokenAnswers.QUESTIONS
        val voice = prefs.getString(KEY_VOICE, null)?.takeIf { it.isNotBlank() }
        val rate = SpokenAnswerConfig.clampRate(prefs.getFloat(KEY_RATE, SpokenAnswerConfig.DEFAULT_SPEECH_RATE))
        return SpokenAnswerConfig(m, voice, rate)
    }

    private companion object {
        const val PREFS_NAME = "manent_spoken_answers"
        const val KEY_MODE = "mode"
        const val KEY_VOICE = "voice_name"
        const val KEY_RATE = "speech_rate"
    }
}
