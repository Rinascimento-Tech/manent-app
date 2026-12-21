// SPDX-License-Identifier: MIT

package it.manentlabs.app.speech.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import it.manentlabs.app.R
import it.manentlabs.app.speech.AnswerSpeaker
import it.manentlabs.app.speech.SpokenAnswerConfig
import it.manentlabs.app.speech.SpokenAnswerSettings
import it.manentlabs.app.speech.SpokenAnswers
import it.manentlabs.app.speech.TtsVoice
import it.manentlabs.app.ui.theme.ChoiceChip
import it.manentlabs.app.ui.theme.Dropdown
import it.manentlabs.app.ui.theme.Fine
import it.manentlabs.app.ui.theme.Hairline
import it.manentlabs.app.ui.theme.OptionRow
import it.manentlabs.app.ui.theme.SecondaryButton
import it.manentlabs.app.ui.theme.Section
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import javax.inject.Inject

/** Which replies the phone reads aloud, which voice, how fast, and a sample to hear how it sounds. */
@HiltViewModel
class SpokenAnswersViewModel @Inject constructor(
    private val settings: SpokenAnswerSettings,
    private val speaker: AnswerSpeaker,
) : ViewModel() {
    val config: StateFlow<SpokenAnswerConfig> = settings.config
    val voices: StateFlow<List<TtsVoice>> = speaker.voices

    fun warmup() = speaker.warmup()

    fun set(mode: SpokenAnswers) = settings.set(mode)

    fun setVoice(name: String?) = settings.setVoice(name)

    fun setSpeechRate(rate: Float) = settings.setSpeechRate(rate)

    fun speak(sample: String) = speaker.speak(sample)
}

/** Spoken answers, on the Voice commands screen: replies read aloud, voice and speed. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpokenAnswersSection(number: Int, modifier: Modifier = Modifier, viewModel: SpokenAnswersViewModel = hiltViewModel()) {
    val cfg by viewModel.config.collectAsStateWithLifecycle()
    val voices by viewModel.voices.collectAsStateWithLifecycle()
    val sample = stringResource(R.string.app_spoken_answers_sample)

    LaunchedEffect(Unit) { viewModel.warmup() }

    Section(
        number = number,
        label = stringResource(R.string.app_spoken_answers_label),
        title = stringResource(R.string.app_spoken_answers_title),
        lede = stringResource(R.string.app_spoken_answers_description),
        modifier = modifier,
    ) {
        Column(Modifier.selectableGroup()) {
            Hairline()
            for (option in SpokenAnswers.entries) {
                OptionRow(
                    title = stringResource(label(option)),
                    hint = stringResource(hint(option)),
                    selected = option == cfg.mode,
                    onClick = { viewModel.set(option) },
                )
                Hairline()
            }
        }
        if (cfg.mode != SpokenAnswers.OFF) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Fine(stringResource(R.string.app_spoken_answers_speed))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (rate in SpokenAnswerConfig.SPEECH_RATES) {
                        val label = formatRate(rate)
                        ChoiceChip(label, kotlin.math.abs(cfg.speechRate - rate) < 0.01f, { viewModel.setSpeechRate(rate) })
                    }
                }
            }
            if (voices.isNotEmpty()) {
                val defaultLabel = stringResource(R.string.app_spoken_answers_voice_default)
                val options: List<TtsVoice?> = listOf(null) + voices
                val currentLabel = cfg.voiceName?.let { saved ->
                    voices.firstOrNull { it.name == saved }?.label
                } ?: defaultLabel
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Fine(stringResource(R.string.app_spoken_answers_voice))
                    Dropdown(
                        current = currentLabel,
                        options = options,
                        optionLabel = { it?.label ?: defaultLabel },
                        onPick = { viewModel.setVoice(it?.name) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        SecondaryButton(
            stringResource(R.string.app_spoken_answers_try),
            onClick = { viewModel.speak(sample) },
            enabled = cfg.mode != SpokenAnswers.OFF,
        )
    }
}

private fun formatRate(rate: Float): String =
    String.format(Locale.US, "%.2f", rate).trimEnd('0').trimEnd('.') + "×"

private fun label(mode: SpokenAnswers) = when (mode) {
    SpokenAnswers.OFF -> R.string.app_spoken_answers_off
    SpokenAnswers.QUESTIONS -> R.string.app_spoken_answers_questions
    SpokenAnswers.ALWAYS -> R.string.app_spoken_answers_always
}

private fun hint(mode: SpokenAnswers) = when (mode) {
    SpokenAnswers.OFF -> R.string.app_spoken_answers_off_hint
    SpokenAnswers.QUESTIONS -> R.string.app_spoken_answers_questions_hint
    SpokenAnswers.ALWAYS -> R.string.app_spoken_answers_always_hint
}
