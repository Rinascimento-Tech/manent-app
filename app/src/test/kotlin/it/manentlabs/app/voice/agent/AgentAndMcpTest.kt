// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.agent

import it.manentlabs.app.speech.AnswerSpeaker
import it.manentlabs.app.speech.SpokenAnswerConfig
import it.manentlabs.app.voice.phone.ClockTime
import it.manentlabs.app.voice.phone.PhoneAction
import it.manentlabs.app.voice.routes.CommandSpeed
import it.manentlabs.app.voice.routes.Destination
import it.manentlabs.app.voice.routes.Route
import it.manentlabs.app.voice.routes.RouteCodec
import it.manentlabs.app.voice.routes.TranscriptionEngine
import it.manentlabs.app.voice.routes.VoiceSettings
import it.manentlabs.app.voice.transcribe.CommandTranscriber
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.util.Locale

class AgentAndMcpTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `McpServerCodec round-trips list`() {
        val servers = listOf(
            McpServer("s1", "Home Assistant", "http://ha.local:8123/mcp", enabled = true),
            McpServer("s2", "Notion", "https://mcp.notion.example/mcp", enabled = false),
        )
        assertEquals(servers, McpServerCodec.decode(McpServerCodec.encode(servers)))
        assertEquals(emptyList<McpServer>(), McpServerCodec.decode("not json"))
    }

    @Test
    fun `McpClient parses direct JSON and SSE JSON-RPC responses`() {
        val direct = """{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"turn_on","description":"Turn on light","inputSchema":{"type":"object"}}]}}"""
        val parsedDirect = McpClient.parseRpcResponse("application/json", direct, expectedId = 2)
        assertNotNull(parsedDirect)
        val tools = McpClient.parseTools(parsedDirect!!["result"] as JsonObject)
        assertEquals(1, tools.size)
        assertEquals("turn_on", tools[0].name)

        val sse = """
            event: message
            data: {"jsonrpc":"2.0","method":"notifications/progress","params":{}}

            event: message
            data: {"jsonrpc":"2.0","id":7,"result":{"content":[{"type":"text","text":"Lights on"}],"isError":false}}
        """.trimIndent()
        val parsedSse = McpClient.parseRpcResponse("text/event-stream", sse, expectedId = 7)
        assertNotNull(parsedSse)
        val toolResult = McpClient.parseToolResult(parsedSse!!["result"] as JsonObject)
        assertEquals("Lights on", toolResult.text)
        assertFalse(toolResult.isError)
    }

    @Test
    fun `PhoneTools parses every supported phone action`() {
        val today = LocalDate.of(2026, 12, 20)
        assertEquals(
            PhoneAction.Timer(600),
            PhoneTools.parsePhoneToolCall(PhoneTools.SET_TIMER, buildJsonObject { put("seconds", 600) }, today),
        )
        assertEquals(
            PhoneAction.Alarm(ClockTime(7, 30)),
            PhoneTools.parsePhoneToolCall(PhoneTools.SET_ALARM, buildJsonObject { put("hour", 7); put("minute", 30) }, today),
        )
        assertNull(
            PhoneTools.parsePhoneToolCall(PhoneTools.SET_ALARM, buildJsonObject { put("hour", 25); put("minute", 0) }, today),
        )
        assertEquals(
            PhoneAction.Navigate("Stazione Centrale"),
            PhoneTools.parsePhoneToolCall(PhoneTools.NAVIGATE, buildJsonObject { put("destination", "Stazione Centrale") }, today),
        )
        assertEquals(
            PhoneAction.Calendar("Dentist", LocalDate.of(2026, 12, 21), ClockTime(15, 0)),
            PhoneTools.parsePhoneToolCall(
                PhoneTools.CREATE_EVENT,
                buildJsonObject {
                    put("title", "Dentist")
                    put("date", "2026-12-21")
                    put("hour", 15)
                    put("minute", 0)
                },
                today,
            ),
        )
        assertEquals(
            PhoneAction.Share("Buy milk"),
            PhoneTools.parsePhoneToolCall(PhoneTools.ADD_NOTE, buildJsonObject { put("text", "Buy milk") }, today),
        )
    }

    @Test
    fun `AgentClient parses tool calls and disambiguates duplicate tool names`() {
        val msg = json.parseToJsonElement(
            """
            {
              "role": "assistant",
              "content": null,
              "tool_calls": [
                {
                  "id": "call_1",
                  "type": "function",
                  "function": {
                    "name": "phone_set_timer",
                    "arguments": "{\"seconds\":120}"
                  }
                }
              ]
            }
            """.trimIndent(),
        ) as JsonObject
        val calls = AgentClient.parseToolCalls(msg)
        assertEquals(1, calls.size)
        assertEquals("call_1", calls[0].id)
        assertEquals("phone_set_timer", calls[0].name)
        assertEquals("120", calls[0].arguments["seconds"].toString())

        val existing = setOf("search_notes", "mcp1_search_notes")
        val unique = AgentClient.uniqueToolName("search.notes", serverIndex = 1, existing = setOf("search_notes"))
        assertEquals("mcp1_search_notes", unique)
        val unique2 = AgentClient.uniqueToolName("search_notes", serverIndex = 1, existing = existing)
        assertTrue(unique2 !in existing)
    }

    @Test
    fun `RouteCodec round-trips Destination Agent`() {
        val routes = listOf(Route("r1", "ok_home", Destination.Agent))
        assertEquals(routes, RouteCodec.decode(RouteCodec.encode(routes)))
    }

    @Test
    fun `TTS speed clamp, voice label, Whisper parser, and fast-mode payload`() {
        assertEquals(0.5f, SpokenAnswerConfig.clampRate(0.1f))
        assertEquals(2.5f, SpokenAnswerConfig.clampRate(5.0f))
        assertEquals(1.5f, SpokenAnswerConfig.clampRate(1.5f))

        val label = AnswerSpeaker.formatVoiceLabel("it-it-x-itd-local", Locale.ITALY, network = false)
        assertTrue("expected short id in label: $label", label.contains("itd") && label.contains("offline"))

        assertEquals("accendi la luce", CommandTranscriber.parseWhisperText("""{"text":"  accendi la luce  "}"""))
        assertNull(CommandTranscriber.parseWhisperText("""{"text":"   "}"""))
        assertNull(CommandTranscriber.parseWhisperText("not json"))

        assertEquals(CommandSpeed.FAST, VoiceSettings.parseCommandSpeed("FAST"))
        assertEquals(CommandSpeed.BALANCED, VoiceSettings.parseCommandSpeed("unknown"))
        assertEquals(TranscriptionEngine.WHISPER_API, VoiceSettings.parseTranscriptionEngine("WHISPER_API"))
        assertEquals(TranscriptionEngine.GATEWAY, VoiceSettings.parseTranscriptionEngine(null))

        val fastPayload = AgentClient.buildChatRequest("qwen4", emptyList(), emptyList(), disableThinking = true)
        assertTrue(fastPayload.contains("enable_thinking"))
        val normalPayload = AgentClient.buildChatRequest("qwen4", emptyList(), emptyList(), disableThinking = false)
        assertFalse(normalPayload.contains("enable_thinking"))
    }
}
