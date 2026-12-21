// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import it.manentlabs.app.R
import it.manentlabs.app.speech.ui.SpokenAnswersSection
import it.manentlabs.app.ui.theme.ChoiceChip
import it.manentlabs.app.ui.theme.Field
import it.manentlabs.app.ui.theme.Fine
import it.manentlabs.app.ui.theme.Hairline
import it.manentlabs.app.ui.theme.Manent
import it.manentlabs.app.ui.theme.ManentPage
import it.manentlabs.app.ui.theme.ManentText
import it.manentlabs.app.ui.theme.SecondaryButton
import it.manentlabs.app.ui.theme.Section
import it.manentlabs.app.ui.theme.TextAction
import it.manentlabs.app.ui.theme.ToggleRow
import it.manentlabs.app.voice.phone.PhonePermissions
import it.manentlabs.app.voice.routes.CommandSpeed
import it.manentlabs.app.voice.routes.Destination
import it.manentlabs.app.voice.routes.TranscriptionEngine
import it.manentlabs.app.voice.routes.VoiceConfig
import it.manentlabs.app.voice.routes.VoiceInput

/**
 * Everything about voice commands: wake words and where they go, the models,
 * Home Assistant, Hermes Agent and their spoken replies, phone actions and transcription.
 */
@Composable
fun VoiceCommandsScreen(onBack: () -> Unit, viewModel: VoiceCommandsViewModel = hiltViewModel()) {
    val card by viewModel.card.collectAsStateWithLifecycle()
    val downloading by viewModel.downloading.collectAsStateWithLifecycle()
    val test by viewModel.test.collectAsStateWithLifecycle()
    val hermesTest by viewModel.hermesTest.collectAsStateWithLifecycle()
    val agentTest by viewModel.agentTest.collectAsStateWithLifecycle()
    val mcpTests by viewModel.mcpTests.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val calling = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { viewModel.onResume() }
    var enableAfterMic by remember { mutableStateOf(false) }
    val headsetPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        viewModel.onResume()
        if (enableAfterMic && grants[Manifest.permission.RECORD_AUDIO] == true) {
            viewModel.setEnabled(true)
        }
        enableAfterMic = false
    }
    val askHeadsetPermissions = { enableOnGrant: Boolean ->
        enableAfterMic = enableOnGrant
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.RECORD_AUDIO)
        }
        headsetPermissions.launch(perms)
    }

    LifecycleResumeEffect(Unit) {
        viewModel.onResume()
        onPauseOrDispose { }
    }

    ManentPage(title = stringResource(R.string.voice_title), onBack = onBack) {
        val c = card
        Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text(stringResource(R.string.voice_intro), style = ManentText.lede, color = Manent.colors.ink)
            if (c != null) {
                Column(Modifier.fillMaxWidth()) {
                    Hairline()
                    ListenToggle(c) { on ->
                        if (on && c.config.input == VoiceInput.HEADSET && !c.micAllowed) {
                            askHeadsetPermissions(true)
                        } else {
                            viewModel.setEnabled(on)
                        }
                    }
                    Hairline()
                    VoiceSourcePicker(
                        card = c,
                        onPick = { choice ->
                            viewModel.setInput(choice)
                            if (choice == VoiceInput.HEADSET && !c.micAllowed) askHeadsetPermissions(false)
                        },
                        onAllowMic = { askHeadsetPermissions(false) },
                    )
                    Hairline()
                }
            }
            error?.let { Fine(VoiceText.error(it), color = Manent.colors.danger) }
        }
        if (c == null) return@ManentPage

        var number = 0
        val geniusMode = c.config.geniusPrimary && c.config.geniusUrl.isNotBlank()
        if (geniusMode) {
            if (c.missing.isNotEmpty()) {
                ModelsSection(++number, c.missing, downloading, viewModel::downloadModels) { viewModel.importModel(context.contentResolver, it) }
            }
            SpokenAnswersSection(++number)
            return@ManentPage
        }

        val openOverlay = { PhonePermissions.openOverlaySettings(context) }
        Section(++number, stringResource(R.string.voice_section_wake_words), stringResource(R.string.voice_words_title)) {
            Column {
                Hairline()
                for (row in c.rows) {
                    WakeWordRow(
                        row = row,
                        overlayAllowed = c.overlayAllowed,
                        onWord = { viewModel.setWord(row.route.id, it) },
                        onDestination = { choice ->
                            viewModel.setDestination(row.route.id, choice)
                            if (choice == DestinationChoice.PHONE && !c.overlayAllowed) openOverlay()
                        },
                        onRemove = { viewModel.removeRoute(row.route.id) },
                        onSaveWebhook = { url, secret -> viewModel.saveWebhook(row.route.id, url, secret) },
                        onAllowOverlay = openOverlay,
                    )
                    Hairline()
                }
            }
            if (c.unusedWords.isNotEmpty()) {
                SecondaryButton(
                    stringResource(R.string.voice_add_wake_word),
                    onClick = viewModel::addRoute,
                    leading = { Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }
        }

        ModelsSection(++number, c.missing, downloading, viewModel::downloadModels) { viewModel.importModel(context.contentResolver, it) }

        if (c.config.routes.any { it.destination == Destination.HomeAssistant }) {
            HomeAssistantSection(++number, c.config, test, viewModel::saveHomeAssistant, viewModel::setPipeline)
        }
        if (c.config.routes.any { it.destination == Destination.Hermes }) {
            HermesSection(++number, c.config, hermesTest, viewModel::saveHermes)
        }
        if (c.config.routes.any { it.destination == Destination.Agent }) {
            AgentSection(
                number = ++number,
                config = c.config,
                overlayAllowed = c.overlayAllowed,
                test = agentTest,
                mcpTests = mcpTests,
                onSaveAndTest = viewModel::saveAgent,
                onClearKey = viewModel::clearAgentKey,
                onSetPhoneTools = viewModel::setAgentPhoneTools,
                onSetFastMode = viewModel::setAgentFastMode,
                onAllowOverlay = openOverlay,
                onAddMcp = viewModel::addMcpServer,
                onToggleMcp = viewModel::toggleMcpServer,
                onTestMcp = viewModel::testMcpServer,
                onRemoveMcp = viewModel::removeMcpServer,
            )
        }
        SpokenAnswersSection(++number)
        c.phoneRows?.let { rows ->
            PhoneActionsSection(++number, rows, c.callingAllowed, viewModel::setPhoneApp) { calling.launch(PhonePermissions.CALLING) }
        }
        TranscriptionSection(
            number = ++number,
            config = c.config,
            line = c.transcription,
            onSpeed = viewModel::setCommandSpeed,
            onEngine = viewModel::setTranscriptionEngine,
            onSaveWhisper = viewModel::saveWhisper,
            onClearWhisperKey = viewModel::clearWhisperKey,
        )

        if (c.showForget) {
            Column(Modifier.fillMaxWidth()) {
                Hairline()
                TextAction(stringResource(R.string.voice_forget), viewModel::forget, danger = true)
            }
        }
    }
}

/** The switch that starts listening for wake words; off until at least one is ready. */
@Composable
internal fun ListenToggle(card: VoiceCard, onChange: (Boolean) -> Unit) {
    ToggleRow(
        title = stringResource(R.string.voice_listen),
        hint = if (card.anyActive) null else stringResource(R.string.voice_listen_needs_setup),
        checked = card.config.enabled && card.anyActive,
        onCheckedChange = onChange,
        enabled = card.anyActive,
    )
}

@Composable
private fun VoiceSourcePicker(
    card: VoiceCard,
    onPick: (VoiceInput) -> Unit,
    onAllowMic: () -> Unit,
) {
    val wearable = card.wearableName.ifBlank { stringResource(R.string.recording_wearable_fallback) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Fine(stringResource(R.string.voice_input_label))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceChip(wearable, card.config.input == VoiceInput.WEARABLE, { onPick(VoiceInput.WEARABLE) })
            ChoiceChip(stringResource(R.string.voice_input_headset), card.config.input == VoiceInput.HEADSET, { onPick(VoiceInput.HEADSET) })
        }
        if (card.config.input == VoiceInput.HEADSET) {
            when {
                !card.micAllowed -> {
                    Fine(stringResource(R.string.voice_headset_mic_needed), color = Manent.colors.warning)
                    TextAction(stringResource(R.string.voice_allow), onAllowMic)
                }
                card.headsetName != null -> {
                    val status = if (card.headsetName.isNotBlank()) {
                        stringResource(R.string.voice_headset_connected_named, card.headsetName)
                    } else {
                        stringResource(R.string.voice_headset_connected)
                    }
                    Fine(status)
                }
                else -> Fine(stringResource(R.string.voice_headset_waiting))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TranscriptionSection(
    number: Int,
    config: VoiceConfig,
    line: TranscriptionLine?,
    onSpeed: (CommandSpeed) -> Unit,
    onEngine: (TranscriptionEngine) -> Unit,
    onSaveWhisper: (address: String, model: String, key: String) -> Boolean,
    onClearWhisperKey: () -> Unit,
) {
    var whisperUrl by rememberSaveable(config.whisperUrl) { mutableStateOf(config.whisperUrl) }
    var whisperModel by rememberSaveable(config.whisperModel) { mutableStateOf(config.whisperModel) }
    var whisperKey by rememberSaveable { mutableStateOf("") }

    Section(
        number = number,
        label = stringResource(R.string.voice_section_transcription),
        title = stringResource(R.string.voice_transcription_title),
        lede = stringResource(R.string.voice_transcription_hint),
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Fine(stringResource(R.string.voice_command_speed_label))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ChoiceChip(stringResource(R.string.voice_command_speed_fast), config.commandSpeed == CommandSpeed.FAST, { onSpeed(CommandSpeed.FAST) })
                ChoiceChip(stringResource(R.string.voice_command_speed_balanced), config.commandSpeed == CommandSpeed.BALANCED, { onSpeed(CommandSpeed.BALANCED) })
                ChoiceChip(stringResource(R.string.voice_command_speed_patient), config.commandSpeed == CommandSpeed.PATIENT, { onSpeed(CommandSpeed.PATIENT) })
            }
            Fine(stringResource(R.string.voice_command_speed_hint))
        }

        if (line != null) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Fine(stringResource(R.string.voice_transcription_engine_label))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ChoiceChip(
                        stringResource(R.string.voice_transcription_engine_gateway),
                        config.transcriptionEngine == TranscriptionEngine.GATEWAY,
                        { onEngine(TranscriptionEngine.GATEWAY) },
                    )
                    ChoiceChip(
                        stringResource(R.string.voice_transcription_engine_whisper),
                        config.transcriptionEngine == TranscriptionEngine.WHISPER_API,
                        { onEngine(TranscriptionEngine.WHISPER_API) },
                    )
                }
            }

            if (config.transcriptionEngine == TranscriptionEngine.WHISPER_API) {
                Field(
                    value = whisperUrl,
                    onValueChange = { whisperUrl = it },
                    label = stringResource(R.string.voice_whisper_address),
                    placeholder = stringResource(R.string.voice_whisper_placeholder),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                Field(
                    value = whisperModel,
                    onValueChange = { whisperModel = it },
                    label = stringResource(R.string.voice_whisper_model),
                    placeholder = stringResource(R.string.voice_whisper_model_placeholder),
                )
                Field(
                    value = whisperKey,
                    onValueChange = { whisperKey = it },
                    label = stringResource(if (config.hasWhisperKey) R.string.voice_agent_key_saved else R.string.voice_agent_key),
                    placeholder = stringResource(R.string.voice_agent_key_placeholder),
                    secret = true,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SecondaryButton(
                        stringResource(R.string.voice_save),
                        onClick = {
                            if (onSaveWhisper(whisperUrl, whisperModel, whisperKey)) whisperKey = ""
                        },
                        enabled = whisperUrl.isNotBlank(),
                    )
                    if (config.hasWhisperKey) {
                        TextAction(stringResource(R.string.voice_agent_clear_key), onClick = onClearWhisperKey, danger = true)
                    }
                }
                if (!config.whisperReady) {
                    Fine(stringResource(R.string.voice_whisper_not_ready), color = Manent.colors.warning)
                }
            }

            when (line) {
                is TranscriptionLine.Unavailable -> Fine(
                    stringResource(R.string.voice_transcription_unavailable, VoiceText.block(line.block)),
                    color = Manent.colors.warning,
                )
                is TranscriptionLine.Timing -> {
                    val elapsed = VoiceText.seconds(line.timing.elapsedMs)
                    val audio = VoiceText.seconds(line.timing.audioMs)
                    Fine(stringResource(if (line.timing.heard) R.string.voice_timing else R.string.voice_timing_nothing_heard, elapsed, audio))
                }
                TranscriptionLine.Ready -> Unit
            }
        }
    }
}
