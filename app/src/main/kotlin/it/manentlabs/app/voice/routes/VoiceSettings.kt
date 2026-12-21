// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.routes

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import it.manentlabs.app.security.SecretBox
import it.manentlabs.app.voice.agent.KnownPlace
import it.manentlabs.app.voice.agent.KnownPlaceCodec
import it.manentlabs.app.voice.agent.McpClient
import it.manentlabs.app.voice.agent.McpServer
import it.manentlabs.app.voice.agent.McpServerCodec
import it.manentlabs.app.voice.phone.PhoneActionKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Where wake-word listening draws audio from. */
enum class VoiceInput {
    /** The paired wearable (e.g. Omi pendant). */
    WEARABLE,

    /** A connected headset (Bluetooth, USB-C, or wired 3.5 mm). */
    HEADSET,
}

/** How quickly Manent ends a spoken command after you pause. */
enum class CommandSpeed(val endSilenceMs: Long, val noSpeechMs: Long) {
    FAST(500L, 2_000L),
    BALANCED(900L, 3_000L),
    PATIENT(1_400L, 4_000L),
}

/** Where spoken commands are transcribed to text. */
enum class TranscriptionEngine {
    /** The paired Manent/Omnesis gateway. */
    GATEWAY,

    /** Any OpenAI-compatible `/v1/audio/transcriptions` endpoint (Whisper server, Groq, OpenAI). */
    WHISPER_API,
}

/** Everything the voice-command settings hold, secrets aside. */
data class VoiceConfig(
    val enabled: Boolean,
    val input: VoiceInput = VoiceInput.WEARABLE,
    val homeAssistantUrl: String,
    /** A token is stored, whether or not it still opens. */
    val hasToken: Boolean,
    /** The stored token opens with this phone's key. */
    val tokenUsable: Boolean,
    val pipeline: String?,
    val routes: List<Route>,
    /** Ids of the routes with a webhook secret saved. */
    val webhookSecrets: Set<String>,
    val phoneApps: Map<PhoneActionKind, String>,
    val hermesUrl: String = "",
    /** A Hermes API key is stored, whether or not it still opens. */
    val hasHermesKey: Boolean = false,
    val hermesKeyUsable: Boolean = false,
    /** OpenAI-compatible LLM endpoint for the MCP/tool-calling agent. */
    val agentUrl: String = "",
    val agentModel: String = "",
    val hasAgentKey: Boolean = false,
    val agentKeyUsable: Boolean = false,
    /** Whether local phone actions are exposed as tools to the agent. */
    val agentPhoneTools: Boolean = true,
    /** Disables chain-of-thought reasoning on local OpenAI-compatible models (e.g. Qwen) for faster replies. */
    val agentFastMode: Boolean = true,
    /** Configured external Streamable HTTP MCP servers. */
    val mcpServers: List<McpServer> = emptyList(),
    /** Ids of MCP servers with a bearer token saved. */
    val mcpTokens: Set<String> = emptySet(),
    /** Known semantic places (e.g. Casa, Coop, Lidl) for context-aware MCP routing. */
    val knownPlaces: List<KnownPlace> = emptyList(),
    /** Optional standalone Genius Personal OS server URL (e.g. http://host:8770). */
    val geniusUrl: String = "",
    /** When true and [geniusUrl] is set, route voice commands directly through Genius (`POST /genius/turn`). */
    val geniusPrimary: Boolean = false,
    val commandSpeed: CommandSpeed = CommandSpeed.BALANCED,
    val transcriptionEngine: TranscriptionEngine = TranscriptionEngine.GATEWAY,
    val whisperUrl: String = "",
    val whisperModel: String = "",
    val hasWhisperKey: Boolean = false,
    val whisperKeyUsable: Boolean = false,
) {
    val homeAssistantReady: Boolean get() = homeAssistantUrl.isNotBlank() && tokenUsable
    val hermesReady: Boolean get() = hermesUrl.isNotBlank() && hermesKeyUsable
    val agentReady: Boolean get() = (geniusPrimary && geniusUrl.isNotBlank()) || (agentUrl.isNotBlank() && (!hasAgentKey || agentKeyUsable))
    val whisperReady: Boolean get() = whisperUrl.isNotBlank() && (!hasWhisperKey || whisperKeyUsable)
}

/**
 * The voice-command settings, in the preferences file earlier releases used
 * (`omnesis_assist`), so an update keeps them. The Home Assistant token, the
 * Hermes API key and webhook secrets are sealed with [SecretBox].
 */
@Singleton
class VoiceSettings @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(read())
    val state: StateFlow<VoiceConfig> = _state.asStateFlow()

    fun setEnabled(enabled: Boolean) = edit { putBoolean(KEY_ENABLED, enabled) }

    fun setInput(input: VoiceInput) = edit { putString(KEY_INPUT, input.name) }

    /** Saves the address, trimmed, and the token when one is given; a null token keeps the stored one. */
    fun saveHomeAssistant(url: String, token: String?) = edit {
        putString(KEY_BASE_URL, url.trim())
        if (!token.isNullOrBlank()) putString(KEY_TOKEN, SecretBox.seal(token.trim()))
    }

    /** Saves Hermes Agent's address, trimmed, and its API key when one is given; a null key keeps the stored one. */
    fun saveHermes(url: String, key: String?) = edit {
        putString(KEY_HERMES_URL, url.trim())
        if (!key.isNullOrBlank()) putString(KEY_HERMES_KEY, SecretBox.seal(key.trim()))
    }

    /** Saves the Agent LLM address, optional model, and optional API key (null keeps existing; blank clears if requested). */
    fun saveAgent(url: String, model: String, key: String?) = edit {
        putString(KEY_AGENT_URL, url.trim())
        putString(KEY_AGENT_MODEL, model.trim())
        if (!key.isNullOrBlank()) putString(KEY_AGENT_KEY, SecretBox.seal(key.trim()))
    }

    fun clearAgentKey() = edit { remove(KEY_AGENT_KEY) }

    fun setAgentPhoneTools(enabled: Boolean) = edit { putBoolean(KEY_AGENT_PHONE_TOOLS, enabled) }

    fun setAgentFastMode(enabled: Boolean) = edit { putBoolean(KEY_AGENT_FAST_MODE, enabled) }

    fun setCommandSpeed(speed: CommandSpeed) = edit { putString(KEY_COMMAND_SPEED, speed.name) }

    fun setTranscriptionEngine(engine: TranscriptionEngine) = edit { putString(KEY_TRANSCRIPTION_ENGINE, engine.name) }

    fun saveWhisper(url: String, model: String, key: String?) = edit {
        putString(KEY_WHISPER_URL, url.trim())
        putString(KEY_WHISPER_MODEL, model.trim())
        if (!key.isNullOrBlank()) putString(KEY_WHISPER_KEY, SecretBox.seal(key.trim()))
    }

    fun clearWhisperKey() = edit { remove(KEY_WHISPER_KEY) }

    fun saveMcpServers(servers: List<McpServer>) {
        val kept = servers.map { it.id }.toSet()
        edit {
            putString(KEY_MCP_SERVERS, McpServerCodec.encode(servers))
            prefs.all.keys.filter { it.startsWith(MCP_TOKEN_PREFIX) && it.removePrefix(MCP_TOKEN_PREFIX) !in kept }.forEach(::remove)
        }
    }

    fun saveMcpToken(serverId: String, token: String) = edit {
        if (token.isBlank()) remove(MCP_TOKEN_PREFIX + serverId) else putString(MCP_TOKEN_PREFIX + serverId, SecretBox.seal(token.trim()))
    }

    /** The assistant to run; null or blank for the one Home Assistant prefers. */
    fun setPipeline(id: String?) = edit {
        if (id.isNullOrBlank()) remove(KEY_PIPELINE) else putString(KEY_PIPELINE, id)
    }

    /** Saves [routes]; false, saving nothing, when two share a word. Secrets of routes no longer present go. */
    fun saveRoutes(routes: List<Route>): Boolean {
        if (routes.map { it.wakeWord }.toSet().size != routes.size) return false
        val kept = routes.map { it.id }.toSet()
        edit {
            putString(KEY_ROUTES, RouteCodec.encode(routes))
            prefs.all.keys.filter { it.startsWith(SECRET_PREFIX) && it.removePrefix(SECRET_PREFIX) !in kept }.forEach(::remove)
        }
        return true
    }

    /** Saves the bearer secret for a webhook route; blank removes it. */
    fun saveWebhookSecret(routeId: String, secret: String) = edit {
        if (secret.isBlank()) remove(SECRET_PREFIX + routeId) else putString(SECRET_PREFIX + routeId, SecretBox.seal(secret.trim()))
    }

    fun setPhoneApp(kind: PhoneActionKind, packageName: String?) = edit {
        if (packageName == null) remove(APP_PREFIX + kind.name) else putString(APP_PREFIX + kind.name, packageName)
    }

    fun homeAssistantToken(): String? = SecretBox.open(prefs.getString(KEY_TOKEN, null))

    fun hermesKey(): String? = SecretBox.open(prefs.getString(KEY_HERMES_KEY, null))

    fun agentKey(): String? = SecretBox.open(prefs.getString(KEY_AGENT_KEY, null))

    fun whisperKey(): String? = SecretBox.open(prefs.getString(KEY_WHISPER_KEY, null))

    fun mcpToken(serverId: String): String? = SecretBox.open(prefs.getString(MCP_TOKEN_PREFIX + serverId, null))

    /**
     * Returns the bearer token for [server]: its own saved token, or the Home Assistant token
     * when no dedicated token is stored and [server] targets the configured Home Assistant origin.
     */
    fun resolveMcpToken(server: McpServer): String? {
        mcpToken(server.id)?.let { return it }
        val ha = McpClient.validUrl(state.value.homeAssistantUrl) ?: return null
        val target = McpClient.validUrl(server.url) ?: return null
        return if (ha.scheme == target.scheme && ha.host.equals(target.host, ignoreCase = true) && ha.port == target.port) {
            homeAssistantToken()
        } else {
            null
        }
    }

    fun webhookSecret(routeId: String): String? = SecretBox.open(prefs.getString(SECRET_PREFIX + routeId, null))

    /** Clears every voice-command setting, which also stops listening. */
    fun forget() = edit { clear() }

    private fun edit(change: android.content.SharedPreferences.Editor.() -> Unit) {
        synchronized(this) {
            prefs.edit().apply(change).apply()
            _state.value = read()
        }
    }

    fun setKnownPlaces(places: List<KnownPlace>) = edit {
        putString(KEY_KNOWN_PLACES, KnownPlaceCodec.encode(places))
    }

    fun setGeniusUrl(url: String) = edit { putString(KEY_GENIUS_URL, url.trim()) }

    fun setGeniusPrimary(primary: Boolean) = edit { putBoolean(KEY_GENIUS_PRIMARY, primary) }

    private fun read(): VoiceConfig {
        val token = prefs.getString(KEY_TOKEN, null)
        val hermesKey = prefs.getString(KEY_HERMES_KEY, null)
        val agentKey = prefs.getString(KEY_AGENT_KEY, null)
        val whisperKey = prefs.getString(KEY_WHISPER_KEY, null)
        return VoiceConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            input = parseInput(prefs.getString(KEY_INPUT, null)),
            homeAssistantUrl = prefs.getString(KEY_BASE_URL, null).orEmpty(),
            hasToken = token != null,
            tokenUsable = SecretBox.open(token) != null,
            pipeline = prefs.getString(KEY_PIPELINE, null)?.takeIf { it.isNotBlank() },
            routes = RouteCodec.decode(prefs.getString(KEY_ROUTES, null)),
            webhookSecrets = prefs.all.keys.filter { it.startsWith(SECRET_PREFIX) }.map { it.removePrefix(SECRET_PREFIX) }.toSet(),
            phoneApps = PhoneActionKind.entries.mapNotNull { kind ->
                prefs.getString(APP_PREFIX + kind.name, null)?.let { kind to it }
            }.toMap(),
            hermesUrl = prefs.getString(KEY_HERMES_URL, null).orEmpty(),
            hasHermesKey = hermesKey != null,
            hermesKeyUsable = SecretBox.open(hermesKey) != null,
            agentUrl = prefs.getString(KEY_AGENT_URL, null).orEmpty(),
            agentModel = prefs.getString(KEY_AGENT_MODEL, null).orEmpty(),
            hasAgentKey = agentKey != null,
            agentKeyUsable = SecretBox.open(agentKey) != null,
            agentPhoneTools = prefs.getBoolean(KEY_AGENT_PHONE_TOOLS, true),
            agentFastMode = prefs.getBoolean(KEY_AGENT_FAST_MODE, true),
            mcpServers = McpServerCodec.decode(prefs.getString(KEY_MCP_SERVERS, null)),
            mcpTokens = prefs.all.keys.filter { it.startsWith(MCP_TOKEN_PREFIX) }.map { it.removePrefix(MCP_TOKEN_PREFIX) }.toSet(),
            knownPlaces = KnownPlaceCodec.decode(prefs.getString(KEY_KNOWN_PLACES, null)),
            geniusUrl = prefs.getString(KEY_GENIUS_URL, null).orEmpty(),
            geniusPrimary = prefs.getBoolean(KEY_GENIUS_PRIMARY, false),
            commandSpeed = parseCommandSpeed(prefs.getString(KEY_COMMAND_SPEED, null)),
            transcriptionEngine = parseTranscriptionEngine(prefs.getString(KEY_TRANSCRIPTION_ENGINE, null)),
            whisperUrl = prefs.getString(KEY_WHISPER_URL, null).orEmpty(),
            whisperModel = prefs.getString(KEY_WHISPER_MODEL, null).orEmpty(),
            hasWhisperKey = whisperKey != null,
            whisperKeyUsable = SecretBox.open(whisperKey) != null,
        )
    }

    companion object {
        private const val PREFS_NAME = "omnesis_assist"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_INPUT = "voice_input"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_TOKEN = "token"
        private const val KEY_PIPELINE = "pipeline"
        private const val KEY_ROUTES = "routes"
        private const val SECRET_PREFIX = "webhook_secret:"
        private const val APP_PREFIX = "phone_app:"
        private const val KEY_HERMES_URL = "hermes_url"
        private const val KEY_HERMES_KEY = "hermes_key"
        private const val KEY_AGENT_URL = "agent_url"
        private const val KEY_AGENT_MODEL = "agent_model"
        private const val KEY_AGENT_KEY = "agent_key"
        private const val KEY_AGENT_PHONE_TOOLS = "agent_phone_tools"
        private const val KEY_AGENT_FAST_MODE = "agent_fast_mode"
        private const val KEY_MCP_SERVERS = "mcp_servers"
        private const val MCP_TOKEN_PREFIX = "mcp_token:"
        private const val KEY_KNOWN_PLACES = "known_places"
        private const val KEY_GENIUS_URL = "genius_url"
        private const val KEY_GENIUS_PRIMARY = "genius_primary"
        private const val KEY_COMMAND_SPEED = "command_speed"
        private const val KEY_TRANSCRIPTION_ENGINE = "transcription_engine"
        private const val KEY_WHISPER_URL = "whisper_url"
        private const val KEY_WHISPER_MODEL = "whisper_model"
        private const val KEY_WHISPER_KEY = "whisper_key"

        internal fun parseInput(value: String?): VoiceInput =
            VoiceInput.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: VoiceInput.WEARABLE

        internal fun parseCommandSpeed(value: String?): CommandSpeed =
            CommandSpeed.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: CommandSpeed.BALANCED

        internal fun parseTranscriptionEngine(value: String?): TranscriptionEngine =
            TranscriptionEngine.entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: TranscriptionEngine.GATEWAY
    }
}
