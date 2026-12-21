// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import it.manentlabs.app.gateway.Gateway
import it.manentlabs.app.gateway.TranscriberBlock
import it.manentlabs.app.voice.VoiceCommands
import it.manentlabs.app.voice.agent.AgentCheck
import it.manentlabs.app.voice.agent.AgentClient
import it.manentlabs.app.voice.agent.McpClient
import it.manentlabs.app.voice.agent.McpServer
import it.manentlabs.app.voice.headset.HeadsetAudio
import it.manentlabs.app.voice.headset.HeadsetInfo
import it.manentlabs.app.voice.hermes.HermesClient
import it.manentlabs.app.voice.homeassistant.HomeAssistantAddress
import it.manentlabs.app.voice.homeassistant.HomeAssistantClient
import it.manentlabs.app.voice.phone.AppPick
import it.manentlabs.app.voice.phone.PhoneActionKind
import it.manentlabs.app.voice.phone.PhoneApps
import it.manentlabs.app.voice.phone.PhonePermissions
import it.manentlabs.app.voice.routes.CommandSpeed
import it.manentlabs.app.voice.routes.Destination
import it.manentlabs.app.voice.routes.Route
import it.manentlabs.app.voice.routes.RouteStatus
import it.manentlabs.app.voice.routes.TranscriptionEngine
import it.manentlabs.app.voice.routes.VoiceConfig
import it.manentlabs.app.voice.routes.VoiceInput
import it.manentlabs.app.voice.routes.VoiceSettings
import it.manentlabs.app.voice.transcribe.CommandTranscriber
import it.manentlabs.app.voice.transcribe.TranscriptionTiming
import it.manentlabs.app.voice.wakeword.ModelStore
import it.manentlabs.app.voice.webhook.WebhookUrl
import it.manentlabs.app.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject

/** The voice-commands card: routes, models, Home Assistant, Hermes Agent, phone actions and the switch. */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class VoiceCommandsViewModel @Inject constructor(
    private val settings: VoiceSettings,
    private val models: ModelStore,
    private val permissions: PhonePermissions,
    private val apps: PhoneApps,
    private val homeAssistant: HomeAssistantClient,
    private val hermes: HermesClient,
    private val agent: AgentClient,
    private val mcp: McpClient,
    private val headset: HeadsetAudio,
    private val wearable: Wearable,
    private val voiceCommands: VoiceCommands,
    gateway: Gateway,
    transcriber: CommandTranscriber,
) : ViewModel() {
    /** Moves on when the screen comes back, as permissions and files may have changed meanwhile. */
    private val resumed = MutableStateFlow(0)

    private data class Inputs(
        val config: VoiceConfig,
        val overlay: Boolean,
        val headset: HeadsetInfo?,
        val block: TranscriberBlock?,
        val timing: TranscriptionTiming?,
    )

    val card: StateFlow<VoiceCard?> = combine(
        combine(settings.state, models.version, permissions.overlay, resumed) { config, _, overlay, _ -> config to overlay },
        headset.connected,
        gateway.transcriberBlock,
        transcriber.lastTiming,
    ) { (config, overlay), connectedHeadset, block, timing -> Inputs(config, overlay, connectedHeadset, block, timing) }
        .mapLatest(::build)
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_DELAY_MS), null)

    private val _downloading = MutableStateFlow(false)
    val downloading: StateFlow<Boolean> = _downloading.asStateFlow()

    private val _test = MutableStateFlow<HomeAssistantTest>(HomeAssistantTest.Idle)
    val test: StateFlow<HomeAssistantTest> = _test.asStateFlow()

    private val _hermesTest = MutableStateFlow<HermesTest>(HermesTest.Idle)
    val hermesTest: StateFlow<HermesTest> = _hermesTest.asStateFlow()

    private val _agentTest = MutableStateFlow<AgentTest>(AgentTest.Idle)
    val agentTest: StateFlow<AgentTest> = _agentTest.asStateFlow()

    private val _mcpTests = MutableStateFlow<Map<String, McpTest>>(emptyMap())
    val mcpTests: StateFlow<Map<String, McpTest>> = _mcpTests.asStateFlow()

    private val _error = MutableStateFlow<VoiceError?>(null)
    val error: StateFlow<VoiceError?> = _error.asStateFlow()

    fun onResume() {
        permissions.refresh()
        headset.refresh()
        voiceCommands.ensureServiceRunning()
        resumed.update { it + 1 }
    }

    fun setEnabled(enabled: Boolean) {
        if (enabled && card.value?.anyActive != true) return
        settings.setEnabled(enabled)
        if (enabled) voiceCommands.ensureServiceRunning()
    }

    fun setInput(input: VoiceInput) {
        settings.setInput(input)
        headset.refresh()
        if (input == VoiceInput.HEADSET) voiceCommands.ensureServiceRunning()
    }

    fun setWord(routeId: String, wordId: String) = editRoutes { routes ->
        routes.map { if (it.id == routeId) it.copy(wakeWord = wordId) else it }
    }

    fun setDestination(routeId: String, choice: DestinationChoice) = editRoutes { routes ->
        routes.map { route ->
            if (route.id != routeId || choiceOf(route.destination) == choice) return@map route
            route.copy(
                destination = when (choice) {
                    DestinationChoice.HOME_ASSISTANT -> Destination.HomeAssistant
                    DestinationChoice.WEBHOOK -> Destination.Webhook("")
                    DestinationChoice.PHONE -> Destination.Phone
                    DestinationChoice.HERMES -> Destination.Hermes
                    DestinationChoice.AGENT -> Destination.Agent
                },
            )
        }
    }

    fun removeRoute(routeId: String) = editRoutes { routes -> routes.filter { it.id != routeId } }

    /** Adds a route for the first word not in use: to the phone if nothing goes there yet, else to a webhook. */
    fun addRoute() {
        val word = card.value?.unusedWords?.firstOrNull() ?: return
        editRoutes { routes ->
            val destination = if (routes.none { it.destination == Destination.Phone }) Destination.Phone else Destination.Webhook("")
            routes + Route(Route.newId(), word.id, destination)
        }
    }

    /** Saves a webhook's address and, if one was typed, its secret. False when the address is not usable. */
    fun saveWebhook(routeId: String, url: String, secret: String): Boolean {
        if (!WebhookUrl.isValid(url)) {
            _error.value = VoiceError.WebhookAddress
            return false
        }
        editRoutes { routes -> routes.map { if (it.id == routeId) it.copy(destination = Destination.Webhook(url.trim())) else it } }
        if (secret.isNotBlank()) settings.saveWebhookSecret(routeId, secret)
        return true
    }

    fun downloadModels() {
        val missing = card.value?.missing.orEmpty()
        if (missing.isEmpty() || _downloading.value) return
        _downloading.value = true
        _error.value = null
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { models.download(missing) }
            } catch (e: IOException) {
                _error.value = VoiceError.Download(e.message ?: e::class.java.simpleName)
            } finally {
                _downloading.value = false
            }
        }
    }

    fun importModel(resolver: ContentResolver, uri: Uri) {
        _error.value = null
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val (name, size) = describe(resolver, uri)
                    models.import(name, size) {
                        try {
                            resolver.openInputStream(uri)
                        } catch (_: FileNotFoundException) {
                            null
                        }
                    }
                } catch (_: SecurityException) {
                    null
                }
            }
            when (result) {
                null -> _error.value = VoiceError.Unreadable
                is ModelStore.ImportResult.Refused -> _error.value = VoiceError.Import(result.problem)
                is ModelStore.ImportResult.Imported -> Unit
            }
        }
    }

    /** Saves the address (and the token, if typed) and tests them. */
    fun saveHomeAssistant(address: String, token: String) {
        if (HomeAssistantAddress.webSocketUrl(address) == null) {
            _error.value = VoiceError.HomeAssistantAddress
            return
        }
        _error.value = null
        _test.value = HomeAssistantTest.Running
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                settings.saveHomeAssistant(address, token.takeIf { it.isNotBlank() })
                homeAssistant.test(address.trim(), settings.homeAssistantToken().orEmpty())
            }
            _test.value = HomeAssistantTest.Done(check)
        }
    }

    /** Saves Hermes Agent's address (and the API key, if typed) and tests them. */
    fun saveHermes(address: String, key: String) {
        if (HermesClient.endpoint(address, "models") == null) {
            _error.value = VoiceError.HermesAddress
            return
        }
        _error.value = null
        _hermesTest.value = HermesTest.Running
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                settings.saveHermes(address, key.takeIf { it.isNotBlank() })
                hermes.test(address.trim(), settings.hermesKey().orEmpty())
            }
            _hermesTest.value = HermesTest.Done(check)
        }
    }

    /** Saves the Agent LLM address, model, and optional key, then tests `/v1/models`. */
    fun saveAgent(address: String, model: String, key: String): Boolean {
        val nextUrl = AgentClient.endpoint(address, "models")
        if (nextUrl == null) {
            _error.value = VoiceError.AgentAddress
            return false
        }
        _error.value = null
        _agentTest.value = AgentTest.Running
        val previousHost = AgentClient.endpoint(settings.state.value.agentUrl, "models")?.host
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                // Never forward an old API key to a different host unless the user typed one.
                if (previousHost != null && !previousHost.equals(nextUrl.host, ignoreCase = true) && key.isBlank()) {
                    settings.clearAgentKey()
                }
                settings.saveAgent(address, model, key.takeIf { it.isNotBlank() })
                val res = agent.test(address.trim(), settings.agentKey())
                if (res is AgentCheck.Ok && model.isBlank() && res.models.isNotEmpty()) {
                    settings.saveAgent(address, res.models.first(), null)
                }
                res
            }
            _agentTest.value = AgentTest.Done(check)
        }
        return true
    }

    fun clearAgentKey() = settings.clearAgentKey()

    fun setAgentPhoneTools(enabled: Boolean) = settings.setAgentPhoneTools(enabled)

    fun setAgentFastMode(enabled: Boolean) = settings.setAgentFastMode(enabled)

    fun setCommandSpeed(speed: CommandSpeed) = settings.setCommandSpeed(speed)

    fun setTranscriptionEngine(engine: TranscriptionEngine) = settings.setTranscriptionEngine(engine)

    fun saveWhisper(address: String, model: String, key: String): Boolean {
        val nextUrl = AgentClient.endpoint(address, "audio/transcriptions")
        if (nextUrl == null) {
            _error.value = VoiceError.WhisperAddress
            return false
        }
        _error.value = null
        val previousOrigin = AgentClient.endpoint(settings.state.value.whisperUrl, "audio/transcriptions")
        viewModelScope.launch(Dispatchers.IO) {
            val sameOrigin = previousOrigin != null &&
                previousOrigin.scheme == nextUrl.scheme &&
                previousOrigin.host.equals(nextUrl.host, ignoreCase = true) &&
                previousOrigin.port == nextUrl.port
            if (previousOrigin != null && !sameOrigin && key.isBlank()) {
                settings.clearWhisperKey()
            }
            settings.saveWhisper(address, model, key.takeIf { it.isNotBlank() })
        }
        return true
    }

    fun clearWhisperKey() = settings.clearWhisperKey()

    fun addMcpServer(name: String, url: String, token: String): Boolean {
        if (McpClient.validUrl(url) == null) {
            _error.value = VoiceError.McpAddress
            return false
        }
        _error.value = null
        val server = McpServer(
            id = McpServer.newId(),
            name = name.trim().ifBlank { url.trim() },
            url = url.trim(),
            enabled = true,
        )
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                settings.saveMcpServers(settings.state.value.mcpServers + server)
                if (token.isNotBlank()) settings.saveMcpToken(server.id, token)
            }
            testMcpServer(server.id)
        }
        return true
    }

    fun toggleMcpServer(id: String, enabled: Boolean) {
        val updated = settings.state.value.mcpServers.map { if (it.id == id) it.copy(enabled = enabled) else it }
        settings.saveMcpServers(updated)
    }

    fun removeMcpServer(id: String) {
        val updated = settings.state.value.mcpServers.filterNot { it.id == id }
        settings.saveMcpServers(updated)
        _mcpTests.update { it - id }
    }

    fun testMcpServer(id: String) {
        val server = settings.state.value.mcpServers.firstOrNull { it.id == id } ?: return
        if (_mcpTests.value[id] == McpTest.Running) return
        _mcpTests.update { it + (id to McpTest.Running) }
        viewModelScope.launch {
            val check = withContext(Dispatchers.IO) {
                mcp.test(server.url, settings.resolveMcpToken(server))
            }
            if (settings.state.value.mcpServers.any { it.id == id }) {
                _mcpTests.update { it + (id to McpTest.Done(check)) }
            }
        }
    }

    fun setPipeline(id: String?) = settings.setPipeline(id)

    fun setPhoneApp(kind: PhoneActionKind, packageName: String) = settings.setPhoneApp(kind, packageName)

    /** Clears every voice-command setting and model. Spoken answers are a separate setting and stay. */
    fun forget() {
        _error.value = null
        _test.value = HomeAssistantTest.Idle
        _hermesTest.value = HermesTest.Idle
        _agentTest.value = AgentTest.Idle
        _mcpTests.value = emptyMap()
        viewModelScope.launch(Dispatchers.IO) {
            settings.forget()
            models.forget()
        }
    }

    private fun editRoutes(change: (List<Route>) -> List<Route>) {
        _error.value = null
        settings.saveRoutes(change(settings.state.value.routes))
    }

    private fun build(inputs: Inputs): VoiceCard {
        val config = inputs.config
        val words = models.words()
        val used = config.routes.map { it.wakeWord }.toSet()
        val rows = config.routes.map { route ->
            val word = words.firstOrNull { it.id == route.wakeWord }
            val installed = word != null && models.isInstalled(word)
            RouteRow(
                route = route,
                word = word,
                choices = words.filter { it.id == route.wakeWord || it.id !in used },
                problem = RouteStatus.problem(
                    route,
                    word,
                    installed,
                    config.homeAssistantReady,
                    config.hermesReady,
                    config.agentReady,
                ),
                secretSaved = route.id in config.webhookSecrets,
            )
        }
        val toPhone = config.routes.any { it.destination == Destination.Phone } ||
            (config.routes.any { it.destination == Destination.Agent } && config.agentPhoneTools)
        val needsText = config.routes.any { it.destination != Destination.HomeAssistant }
        return VoiceCard(
            config = config,
            rows = rows,
            unusedWords = words.filter { it.id !in used },
            missing = models.missing(rows.mapNotNull { it.word }),
            anyActive = rows.any { RouteStatus.isActive(it.problem, it.route, inputs.overlay) },
            overlayAllowed = inputs.overlay,
            callingAllowed = permissions.canReadContacts() && permissions.canCall(),
            micAllowed = headset.hasMicPermission(),
            wearableName = wearable.audio.name,
            headsetName = inputs.headset?.name,
            phoneRows = if (toPhone) phoneRows(config) else null,
            transcription = when {
                !needsText -> null
                config.transcriptionEngine == TranscriptionEngine.WHISPER_API -> {
                    if (inputs.timing != null) TranscriptionLine.Timing(inputs.timing) else TranscriptionLine.Ready
                }
                inputs.block != null -> TranscriptionLine.Unavailable(inputs.block)
                inputs.timing != null -> TranscriptionLine.Timing(inputs.timing)
                else -> TranscriptionLine.Ready
            },
            showForget = config.homeAssistantUrl.isNotBlank() || config.hasToken ||
                config.hermesUrl.isNotBlank() || config.hasHermesKey ||
                config.agentUrl.isNotBlank() || config.hasAgentKey || config.mcpServers.isNotEmpty() ||
                config.whisperUrl.isNotBlank() || config.hasWhisperKey ||
                rows.any { it.word != null && models.isInstalled(it.word) } || config.routes != Route.DEFAULTS,
        )
    }

    private fun phoneRows(config: VoiceConfig): List<PhoneRow> = PhoneActionKind.entries.map { kind ->
        val candidates = apps.candidates(kind)
        val app = when (val pick = apps.pick(kind, config.phoneApps[kind])) {
            is AppPick.Use -> candidates.firstOrNull { it.packageName == pick.packageName }
            AppPick.NoApp, AppPick.MustChoose -> null
        }
        PhoneRow(kind, candidates, app)
    }

    private fun describe(resolver: ContentResolver, uri: Uri): Pair<String?, Long?> {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return resolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null to null
            val name = if (cursor.isNull(0)) null else cursor.getString(0)
            val size = if (cursor.isNull(1)) null else cursor.getLong(1)
            name to size
        } ?: (uri.lastPathSegment to null)
    }

    private companion object {
        const val STOP_DELAY_MS = 5_000L
    }
}
