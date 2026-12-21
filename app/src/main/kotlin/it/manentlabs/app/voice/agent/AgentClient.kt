// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.agent

import android.util.Log
import it.manentlabs.app.voice.CommandOutcome
import it.manentlabs.app.voice.genius.CapabilityRouter
import it.manentlabs.app.voice.webhook.WebhookUrl
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Result of "Save and test" for the Agent LLM endpoint. */
sealed interface AgentCheck {
    /** [models] lists model IDs advertised by `/v1/models` (may be empty if the server omits them). */
    data class Ok(val models: List<String>) : AgentCheck
    data object BadKey : AgentCheck
    data class Unreachable(val reason: String) : AgentCheck
}

/** One configured MCP server together with its optional decrypted bearer token. */
data class McpServerConfig(val server: McpServer, val token: String?)

/**
 * OpenAI-compatible tool-calling agent that routes spoken commands across
 * built-in phone tools ([PhoneTools]) and any user-configured MCP servers ([McpClient]).
 *
 * Works with local servers (`llama-server`, Ollama) where no API key is required,
 * as well as cloud providers (OpenAI, OpenRouter, etc.).
 */
class AgentClient(
    http: OkHttpClient,
    private val mcp: McpClient,
) {
    private val calling = http.newBuilder()
        .callTimeout(CALL_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(CALL_TIMEOUT_S, TimeUnit.SECONDS)
        .build()
    private val testing = http.newBuilder()
        .callTimeout(TEST_TIMEOUT_S, TimeUnit.SECONDS)
        .build()

    /** Checks the endpoint via `GET /v1/models`. API key is optional. Blocking. */
    fun test(address: String, apiKey: String?): AgentCheck {
        val url = endpoint(address, "models") ?: return AgentCheck.Unreachable("bad address")
        val builder = Request.Builder().url(url).get()
        if (!apiKey.isNullOrBlank()) builder.header("Authorization", "Bearer ${apiKey.trim()}")
        return try {
            testing.newCall(builder.build()).execute().use { response ->
                when {
                    response.code == 401 || response.code == 403 -> AgentCheck.BadKey
                    !response.isSuccessful -> AgentCheck.Unreachable("HTTP ${response.code}")
                    else -> {
                        val body = parseObject(response.body?.string())
                            ?: return AgentCheck.Unreachable("not an OpenAI-compatible server")
                        val models = (body["data"] as? JsonArray)
                            ?.mapNotNull { (it as? JsonObject)?.string("id")?.takeIf { id -> id.isNotBlank() } }
                            .orEmpty()
                        AgentCheck.Ok(models)
                    }
                }
            }
        } catch (_: IOException) {
            AgentCheck.Unreachable("unreachable")
        }
    }

    /**
     * Runs a voice command through the LLM with tool calling over [phoneTools] (when enabled)
     * and every enabled server in [mcpServers]. Blocking.
     */
    fun run(
        address: String,
        apiKey: String?,
        configuredModel: String,
        text: String,
        locale: String,
        includePhoneTools: Boolean,
        phoneTools: PhoneTools,
        mcpServers: List<McpServerConfig>,
        fastMode: Boolean = true,
        currentPlace: String? = null,
        recentTurns: List<ContextTurn> = emptyList(),
        earlierDayNotes: List<String> = emptyList(),
        profileHints: List<String> = emptyList(),
    ): CommandOutcome {
        val url = endpoint(address, "chat/completions") ?: return CommandOutcome.Failed("bad agent address")
        val model = resolveModel(address, apiKey, configuredModel)
            ?: return CommandOutcome.Failed("no model available")

        // Gather all available tools (local phone tools + external MCP servers).
        val bindings = LinkedHashMap<String, ToolBinding>()
        val specs = mutableListOf<ToolSpec>()
        val openSessions = mutableListOf<McpSession>()

        if (includePhoneTools) {
            for (spec in phoneTools.definitions()) {
                bindings[spec.name] = ToolBinding.Local(spec.name)
                specs += spec
            }
        }

        try {
            val selectedServers = CapabilityRouter.selectServers(mcpServers, currentPlace, text)
            for ((index, cfg) in selectedServers.withIndex()) {
                if (McpClient.validUrl(cfg.server.url) == null) continue
                val session = mcp.initialize(cfg.server.url, cfg.token)
                if (session == null) {
                    Log.w(TAG, "MCP server '${cfg.server.name}' unreachable; skipping")
                    continue
                }
                openSessions += session
                val remoteTools = mcp.listTools(session)
                for (tool in remoteTools) {
                    val exposed = uniqueToolName(tool.name, index + 1, bindings.keys)
                    bindings[exposed] = ToolBinding.Remote(session, tool.name)
                    specs += tool.copy(name = exposed)
                }
            }

            val now = LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME).take(16)
            val messages = mutableListOf<JsonObject>(
                buildJsonObject {
                    put("role", "system")
                    put("content", systemInstructions(locale, now, currentPlace, earlierDayNotes, profileHints))
                },
            )
            for (turn in recentTurns) {
                messages += buildJsonObject {
                    put("role", "user")
                    put("content", turn.userText)
                }
                messages += buildJsonObject {
                    put("role", "assistant")
                    put("content", turn.assistantText)
                }
            }
            messages += buildJsonObject {
                put("role", "user")
                put("content", text)
            }

            var anyToolSucceeded = false
            var disableThinking = fastMode && !url.host.equals("api.openai.com", ignoreCase = true)
            for (step in 0 until MAX_STEPS) {
                var reply = postChat(url, apiKey, buildChatRequest(model, messages, specs, disableThinking))
                if (disableThinking && reply is ChatReply.Failed && (reply.reason == "HTTP 400" || reply.reason == "HTTP 422")) {
                    disableThinking = false
                    reply = postChat(url, apiKey, buildChatRequest(model, messages, specs, false))
                }
                val choice = when (reply) {
                    is ChatReply.Failed -> return CommandOutcome.Failed(reply.reason)
                    is ChatReply.Ok -> reply.message
                }

                val toolCalls = parseToolCalls(choice)
                if (toolCalls.isEmpty()) {
                    val content = choice.string("content")?.trim()
                    return if (!content.isNullOrEmpty()) {
                        CommandOutcome.Done(speech = content, answered = true)
                    } else if (anyToolSucceeded) {
                        CommandOutcome.Done(speech = null, answered = false)
                    } else {
                        CommandOutcome.Failed("empty agent reply")
                    }
                }

                // Append a clean, schema-valid assistant message matching the parsed toolCalls.
                messages += buildAssistantToolMessage(choice.string("content"), toolCalls)

                for (call in toolCalls) {
                    val binding = bindings[call.name]
                    val resultText = when (binding) {
                        null -> "Error: unknown tool '${call.name}'"
                        is ToolBinding.Local -> {
                            val out = phoneTools.execute(binding.toolName, call.arguments)
                            if (!out.startsWith("Error:")) anyToolSucceeded = true
                            out
                        }
                        is ToolBinding.Remote -> {
                            val res = mcp.callTool(binding.session, binding.toolName, call.arguments)
                            if (!res.isError) anyToolSucceeded = true
                            res.text
                        }
                    }
                    messages += buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", call.id)
                        put("content", resultText.take(MAX_TOOL_RESULT_CHARS))
                    }
                }
            }

            return if (anyToolSucceeded) {
                CommandOutcome.Done(speech = null, answered = false)
            } else {
                CommandOutcome.Failed("agent ran out of steps")
            }
        } finally {
            openSessions.forEach(mcp::close)
        }
    }

    private fun resolveModel(address: String, apiKey: String?, configuredModel: String): String? {
        val trimmed = configuredModel.trim()
        if (trimmed.isNotEmpty()) return trimmed
        val check = test(address, apiKey)
        return (check as? AgentCheck.Ok)?.models?.firstOrNull()
    }

    private sealed interface ChatReply {
        data class Ok(val message: JsonObject) : ChatReply
        data class Failed(val reason: String) : ChatReply
    }

    private fun postChat(url: HttpUrl, apiKey: String?, payload: String): ChatReply {
        val builder = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(JSON_MEDIA))
        if (!apiKey.isNullOrBlank()) builder.header("Authorization", "Bearer ${apiKey.trim()}")
        return try {
            calling.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return ChatReply.Failed("HTTP ${response.code}")
                val body = parseObject(response.body?.string()) ?: return ChatReply.Failed("not a chat completion")
                val choice = (body["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                    ?: return ChatReply.Failed("no choices")
                val message = choice["message"] as? JsonObject ?: return ChatReply.Failed("no message")
                ChatReply.Ok(message)
            }
        } catch (_: IOException) {
            ChatReply.Failed("unreachable")
        }
    }

    private sealed interface ToolBinding {
        data class Local(val toolName: String) : ToolBinding
        data class Remote(val session: McpSession, val toolName: String) : ToolBinding
    }

    internal data class ParsedToolCall(val id: String, val name: String, val arguments: JsonObject)

    companion object {
        private const val TAG = "Manent:Agent"
        private const val CALL_TIMEOUT_S = 60L
        private const val TEST_TIMEOUT_S = 10L
        private const val MAX_STEPS = 5
        private const val MAX_TOOL_RESULT_CHARS = 8_000
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }
        private val INVALID_TOOL_CHARS = Regex("[^a-zA-Z0-9_-]")

        /**
         * `http://host:8080` or `https://api.openai.com/v1` → `<base>/v1/<path>`.
         */
        fun endpoint(address: String, path: String): HttpUrl? {
            val text = address.trim().trimEnd('/')
            if (!WebhookUrl.isValid(text)) return null
            val base = text.removeSuffix("/v1")
            return "$base/v1/$path".toHttpUrlOrNull()
        }

        internal fun systemInstructions(
            locale: String,
            localDateTime: String,
            currentPlace: String? = null,
            earlierDayNotes: List<String> = emptyList(),
            profileHints: List<String> = emptyList(),
        ): String = buildString {
            append(
                "You are Manent's voice assistant. The user spoke a command that was transcribed to text " +
                    "(so it may contain small recognition errors). Current local date and time: $localDateTime. ",
            )
            if (!currentPlace.isNullOrBlank()) {
                append("Current place: $currentPlace. ")
            }
            if (profileHints.isNotEmpty()) {
                append("User profile: ")
                append(profileHints.joinToString("; "))
                append(". ")
            }
            if (earlierDayNotes.isNotEmpty()) {
                append("Earlier today context: ")
                append(earlierDayNotes.joinToString(" | "))
                append(". ")
            }
            append(
                "Use the available tools immediately without asking for confirmation whenever the user's request " +
                    "matches a non-destructive action (phone actions or external MCP tools). " +
                    "After carrying out tools or answering directly, reply in one or two short spoken sentences in " +
                    "the user's language (locale $locale), with no markdown, lists, links or emoji.",
            )
        }

        internal fun buildChatRequest(
            model: String,
            messages: List<JsonObject>,
            tools: List<ToolSpec>,
            disableThinking: Boolean = false,
        ): String = buildJsonObject {
            put("model", model)
            put("stream", false)
            if (disableThinking) {
                putJsonObject("chat_template_kwargs") {
                    put("enable_thinking", false)
                }
            }
            putJsonArray("messages") {
                for (msg in messages) add(msg)
            }
            if (tools.isNotEmpty()) {
                put("tool_choice", "auto")
                put("tools", buildJsonArray {
                    for (tool in tools) {
                        addJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", tool.name)
                                if (tool.description.isNotBlank()) put("description", tool.description)
                                put("parameters", tool.inputSchema)
                            }
                        }
                    }
                })
            }
        }.toString()

        internal fun buildAssistantToolMessage(content: String?, calls: List<ParsedToolCall>): JsonObject = buildJsonObject {
            put("role", "assistant")
            if (!content.isNullOrEmpty()) put("content", content)
            putJsonArray("tool_calls") {
                for (call in calls) {
                    addJsonObject {
                        put("id", call.id)
                        put("type", "function")
                        putJsonObject("function") {
                            put("name", call.name)
                            put("arguments", call.arguments.toString())
                        }
                    }
                }
            }
        }

        internal fun parseToolCalls(message: JsonObject): List<ParsedToolCall> {
            val calls = message["tool_calls"] as? JsonArray ?: return emptyList()
            return calls.mapIndexedNotNull { idx, elem ->
                val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
                val fn = obj["function"] as? JsonObject ?: return@mapIndexedNotNull null
                val name = fn.string("name")?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                val id = obj.string("id")?.takeIf { it.isNotBlank() } ?: "call_$idx"
                val args = parseArguments(fn["arguments"])
                ParsedToolCall(id, name, args)
            }
        }

        internal fun uniqueToolName(raw: String, serverIndex: Int, existing: Set<String>): String {
            val clean = raw.replace(INVALID_TOOL_CHARS, "_").take(64).ifBlank { "tool" }
            if (clean !in existing) return clean
            val prefixed = "mcp${serverIndex}_$clean".take(64)
            if (prefixed !in existing) return prefixed
            var n = 2
            while (true) {
                val candidate = "${prefixed.take(58)}_$n"
                if (candidate !in existing) return candidate
                n++
            }
        }

        private fun parseArguments(element: JsonElement?): JsonObject = when (element) {
            is JsonObject -> element
            is JsonPrimitive -> element.contentOrNull?.let(::parseObject) ?: buildJsonObject {}
            else -> buildJsonObject {}
        }

        private fun parseObject(text: String?): JsonObject? = try {
            text?.let { json.parseToJsonElement(it) as? JsonObject }
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}
