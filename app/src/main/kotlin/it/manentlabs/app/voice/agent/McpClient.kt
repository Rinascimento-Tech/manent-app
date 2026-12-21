// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.agent

import it.manentlabs.app.voice.webhook.WebhookUrl
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One tool advertised by an MCP server or built into the phone. */
data class ToolSpec(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
)

/** Result of invoking a tool on an MCP server. */
data class McpToolResult(val text: String, val isError: Boolean)

/** An initialised MCP Streamable HTTP session. */
data class McpSession(
    val url: String,
    val token: String?,
    val sessionId: String?,
    val serverName: String?,
)

/** Result of testing an MCP server from the settings screen. */
sealed interface McpCheck {
    data class Ok(val serverName: String?, val toolCount: Int) : McpCheck
    data object BadToken : McpCheck
    data class Unreachable(val reason: String) : McpCheck
}

/**
 * Minimal Streamable HTTP MCP client (`initialize`, `tools/list`, `tools/call`).
 * Accepts both direct `application/json` and `text/event-stream` (SSE) JSON-RPC responses,
 * streaming SSE line-by-line so long-lived streams return as soon as the matching reply arrives.
 */
class McpClient(http: OkHttpClient) {
    private val calling = http.newBuilder()
        .callTimeout(CALL_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(CALL_TIMEOUT_S, TimeUnit.SECONDS)
        .build()
    private val probing = http.newBuilder()
        .callTimeout(PROBE_TIMEOUT_S, TimeUnit.SECONDS)
        .readTimeout(PROBE_TIMEOUT_S, TimeUnit.SECONDS)
        .build()
    private val ids = AtomicInteger(1)

    /** Tests [url] with optional [token] by running `initialize` + `tools/list`, then closes the session. Blocking. */
    fun test(url: String, token: String?): McpCheck {
        val parsedUrl = validUrl(url) ?: return McpCheck.Unreachable("bad address")
        return when (val init = initializeResult(parsedUrl, token, probing)) {
            is RpcOutcome.AuthError -> McpCheck.BadToken
            is RpcOutcome.Error -> McpCheck.Unreachable(init.reason)
            is RpcOutcome.Ok -> {
                val session = init.value
                try {
                    when (val listed = listToolsResult(session, probing)) {
                        is RpcOutcome.AuthError -> McpCheck.BadToken
                        is RpcOutcome.Error -> McpCheck.Unreachable(listed.reason)
                        is RpcOutcome.Ok -> McpCheck.Ok(session.serverName, listed.value.size)
                    }
                } finally {
                    close(session)
                }
            }
        }
    }

    /** Opens an MCP session on [url]. Returns null on any failure. Blocking. */
    fun initialize(url: String, token: String?): McpSession? {
        val parsedUrl = validUrl(url) ?: return null
        return (initializeResult(parsedUrl, token, probing) as? RpcOutcome.Ok)?.value
    }

    /** Lists the tools exposed by [session]. Empty on error. Blocking. */
    fun listTools(session: McpSession): List<ToolSpec> =
        (listToolsResult(session, probing) as? RpcOutcome.Ok)?.value.orEmpty()

    /** Calls [toolName] with [arguments] on [session]. Blocking. */
    fun callTool(session: McpSession, toolName: String, arguments: JsonObject): McpToolResult {
        val parsedUrl = validUrl(session.url) ?: return McpToolResult("Error: bad MCP URL", isError = true)
        val params = buildJsonObject {
            put("name", toolName)
            put("arguments", arguments)
        }
        return when (val reply = rpc(calling, parsedUrl, session.token, session.sessionId, "tools/call", params)) {
            is RpcOutcome.Ok -> parseToolResult(reply.value.result)
            is RpcOutcome.AuthError -> McpToolResult("Error: MCP server rejected credentials", isError = true)
            is RpcOutcome.Error -> McpToolResult("Error: ${reply.reason}", isError = true)
        }
    }

    /** Best-effort session teardown (`DELETE` with `Mcp-Session-Id`) so stateful servers do not leak sessions. */
    fun close(session: McpSession) {
        val sid = session.sessionId ?: return
        val parsedUrl = validUrl(session.url) ?: return
        val builder = Request.Builder()
            .url(parsedUrl)
            .delete()
            .header("Mcp-Session-Id", sid)
        if (!session.token.isNullOrBlank()) builder.header("Authorization", "Bearer ${session.token.trim()}")
        runCatching { probing.newCall(builder.build()).execute().close() }
    }

    private fun listToolsResult(session: McpSession, client: OkHttpClient): RpcOutcome<List<ToolSpec>> {
        val parsedUrl = validUrl(session.url) ?: return RpcOutcome.Error("bad address")
        return when (val reply = rpc(client, parsedUrl, session.token, session.sessionId, "tools/list", buildJsonObject {})) {
            is RpcOutcome.AuthError -> reply
            is RpcOutcome.Error -> reply
            is RpcOutcome.Ok -> RpcOutcome.Ok(parseTools(reply.value.result))
        }
    }

    private fun initializeResult(url: HttpUrl, token: String?, client: OkHttpClient): RpcOutcome<McpSession> {
        val params = buildJsonObject {
            put("protocolVersion", PROTOCOL_VERSION)
            putJsonObject("capabilities") {}
            putJsonObject("clientInfo") {
                put("name", "manent")
                put("version", "0.4.0")
            }
        }
        return when (val reply = rpc(client, url, token, null, "initialize", params)) {
            is RpcOutcome.AuthError -> reply
            is RpcOutcome.Error -> reply
            is RpcOutcome.Ok -> {
                val serverName = (reply.value.result["serverInfo"] as? JsonObject)?.string("name")
                val session = McpSession(url.toString(), token, reply.value.sessionId, serverName)
                notify(client, url, session.token, session.sessionId, "notifications/initialized")
                RpcOutcome.Ok(session)
            }
        }
    }

    private fun notify(client: OkHttpClient, url: HttpUrl, token: String?, sessionId: String?, method: String) {
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
        }.toString()
        val request = buildRequest(url, token, sessionId, payload)
        runCatching { client.newCall(request).execute().close() }
    }

    private data class RpcReply(val result: JsonObject, val sessionId: String?)

    private sealed interface RpcOutcome<out T> {
        data class Ok<T>(val value: T) : RpcOutcome<T>
        data object AuthError : RpcOutcome<Nothing>
        data class Error(val reason: String) : RpcOutcome<Nothing>
    }

    private fun rpc(
        client: OkHttpClient,
        url: HttpUrl,
        token: String?,
        sessionId: String?,
        method: String,
        params: JsonObject,
    ): RpcOutcome<RpcReply> {
        val id = ids.getAndIncrement()
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }.toString()
        val request = buildRequest(url, token, sessionId, payload)
        return try {
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 401 || response.code == 403 -> RpcOutcome.AuthError
                    !response.isSuccessful -> RpcOutcome.Error("HTTP ${response.code}")
                    else -> {
                        val contentType = response.header("Content-Type").orEmpty()
                        val body = response.body ?: return RpcOutcome.Error("empty MCP response")
                        val parsed = if (contentType.contains("text/event-stream", ignoreCase = true)) {
                            readSseRpcResponse(body.charStream().buffered(), id)
                        } else {
                            parseRpcResponse(contentType, body.string(), id)
                        } ?: return RpcOutcome.Error("not an MCP server")
                        if (!parsed.containsKey("result") && !parsed.containsKey("error")) {
                            return RpcOutcome.Error("not an MCP server")
                        }
                        val err = parsed["error"] as? JsonObject
                        if (err != null) {
                            return RpcOutcome.Error(err.string("message") ?: "MCP error")
                        }
                        val result = parsed["result"] as? JsonObject ?: return RpcOutcome.Error("invalid MCP result")
                        val nextSession = response.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() } ?: sessionId
                        RpcOutcome.Ok(RpcReply(result, nextSession))
                    }
                }
            }
        } catch (_: IOException) {
            RpcOutcome.Error("unreachable")
        }
    }

    private fun buildRequest(url: HttpUrl, token: String?, sessionId: String?, payload: String): Request {
        val builder = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(JSON_MEDIA))
            .header("Accept", "application/json, text/event-stream")
        if (!token.isNullOrBlank()) builder.header("Authorization", "Bearer ${token.trim()}")
        if (!sessionId.isNullOrBlank()) builder.header("Mcp-Session-Id", sessionId)
        return builder.build()
    }

    companion object {
        private const val PROTOCOL_VERSION = "2025-03-26"
        private const val PROBE_TIMEOUT_S = 8L
        private const val CALL_TIMEOUT_S = 30L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        /** Parses and validates an http(s) MCP endpoint URL. */
        fun validUrl(url: String): HttpUrl? {
            val trimmed = url.trim()
            if (!WebhookUrl.isValid(trimmed)) return null
            return trimmed.toHttpUrlOrNull()
        }

        /**
         * Reads an SSE stream line-by-line and returns as soon as a JSON-RPC object
         * matching [expectedId] arrives, without waiting for EOF.
         */
        internal fun readSseRpcResponse(reader: BufferedReader, expectedId: Int): JsonObject? {
            val current = StringBuilder()
            var fallback: JsonObject? = null
            while (true) {
                val rawLine = reader.readLine() ?: break
                val line = rawLine.trimEnd('\r')
                if (line.isBlank()) {
                    if (current.isNotEmpty()) {
                        val obj = parseObject(current.toString())
                        current.clear()
                        if (obj != null) {
                            if ((obj["id"] as? JsonPrimitive)?.intOrNull == expectedId) return obj
                            if (obj.containsKey("result") || obj.containsKey("error")) fallback = obj
                        }
                    }
                } else if (line.startsWith("data:")) {
                    if (current.isNotEmpty()) current.append('\n')
                    current.append(line.removePrefix("data:").trimStart())
                }
            }
            if (current.isNotEmpty()) {
                val obj = parseObject(current.toString())
                if (obj != null) {
                    if ((obj["id"] as? JsonPrimitive)?.intOrNull == expectedId) return obj
                    if (obj.containsKey("result") || obj.containsKey("error")) fallback = obj
                }
            }
            return fallback
        }

        /**
         * Parses a buffered Streamable HTTP MCP response, handling both direct `application/json`
         * and `text/event-stream` (SSE) envelopes, picking the JSON-RPC object matching [expectedId].
         */
        internal fun parseRpcResponse(contentType: String, body: String, expectedId: Int): JsonObject? {
            if (contentType.contains("text/event-stream", ignoreCase = true) || body.trimStart().startsWith("event:") || body.trimStart().startsWith("data:")) {
                return readSseRpcResponse(body.reader().buffered(), expectedId)
            }
            return parseObject(body)
        }

        internal fun parseTools(result: JsonObject): List<ToolSpec> {
            val array = result["tools"] as? JsonArray ?: return emptyList()
            return array.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val name = obj.string("name")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val description = obj.string("description").orEmpty()
                val schema = obj["inputSchema"] as? JsonObject ?: buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {}
                }
                ToolSpec(name, description, schema)
            }
        }

        internal fun parseToolResult(result: JsonObject): McpToolResult {
            val isError = (result["isError"] as? JsonPrimitive)?.booleanOrNull == true
            val content = result["content"] as? JsonArray
            val text = content?.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                obj.string("text")?.takeIf { it.isNotBlank() }
            }?.joinToString("\n").orEmpty()
            return McpToolResult(text.ifBlank { if (isError) "Tool returned an error" else "OK" }, isError)
        }

        private fun parseObject(text: String): JsonObject? = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    }
}
