// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.agent

import it.manentlabs.app.voice.CommandOutcome
import it.manentlabs.app.voice.phone.ClockTime
import it.manentlabs.app.voice.phone.PhoneAction
import it.manentlabs.app.voice.phone.PhoneActions
import it.manentlabs.app.voice.phone.PhonePermissions
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.LocalDate
import java.time.format.DateTimeParseException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Exposes the phone's built-in [PhoneActions] as structured tools for the voice agent,
 * mirroring the Pebble Index model where local phone capabilities are first-class tools
 * alongside external MCP servers.
 */
@Singleton
class PhoneTools @Inject constructor(
    private val actions: PhoneActions,
    private val permissions: PhonePermissions,
) {
    fun definitions(): List<ToolSpec> = DEFINITIONS

    /** Executes one local phone tool and returns a short result string for the LLM. */
    fun execute(name: String, arguments: JsonObject, today: LocalDate = LocalDate.now()): String {
        val action = parsePhoneToolCall(name, arguments, today)
            ?: return "Error: invalid arguments for $name"
        if (!permissions.refresh()) {
            return "Error: display-over-other-apps permission is not granted on this phone"
        }
        return when (val outcome = actions.carryOut(action)) {
            is CommandOutcome.Done -> "OK: carried out $name"
            is CommandOutcome.NotUnderstood -> "Error: ${outcome.reason}"
            is CommandOutcome.Failed -> "Error: ${outcome.reason}"
        }
    }

    companion object {
        const val SET_TIMER = "phone_set_timer"
        const val SET_ALARM = "phone_set_alarm"
        const val NAVIGATE = "phone_navigate"
        const val PLAY_MUSIC = "phone_play_music"
        const val OPEN_APP = "phone_open_app"
        const val CALL = "phone_call"
        const val CREATE_EVENT = "phone_create_calendar_event"
        const val ADD_NOTE = "phone_add_note"

        val DEFINITIONS: List<ToolSpec> = listOf(
            ToolSpec(
                name = SET_TIMER,
                description = "Start a countdown timer on the user's phone.",
                inputSchema = schema(
                    required = listOf("seconds"),
                    props = mapOf("seconds" to prop("integer", "Duration of the timer in seconds, > 0.")),
                ),
            ),
            ToolSpec(
                name = SET_ALARM,
                description = "Set an alarm on the user's phone (24-hour clock).",
                inputSchema = schema(
                    required = listOf("hour", "minute"),
                    props = mapOf(
                        "hour" to prop("integer", "Hour 0-23."),
                        "minute" to prop("integer", "Minute 0-59."),
                    ),
                ),
            ),
            ToolSpec(
                name = NAVIGATE,
                description = "Start turn-by-turn navigation to a place or address on the user's phone.",
                inputSchema = schema(
                    required = listOf("destination"),
                    props = mapOf("destination" to prop("string", "Place name or street address.")),
                ),
            ),
            ToolSpec(
                name = PLAY_MUSIC,
                description = "Play music, an artist, album, or genre on the user's phone.",
                inputSchema = schema(
                    required = listOf("query"),
                    props = mapOf("query" to prop("string", "Song, artist, album, or genre to play.")),
                ),
            ),
            ToolSpec(
                name = OPEN_APP,
                description = "Open an installed app by name on the user's phone.",
                inputSchema = schema(
                    required = listOf("name"),
                    props = mapOf("name" to prop("string", "App name, e.g. Camera, WhatsApp, Spotify.")),
                ),
            ),
            ToolSpec(
                name = CALL,
                description = "Call a contact by name or dial a phone number on the user's phone.",
                inputSchema = schema(
                    required = listOf("who"),
                    props = mapOf("who" to prop("string", "Contact name or phone number.")),
                ),
            ),
            ToolSpec(
                name = CREATE_EVENT,
                description = "Create a calendar event on the user's phone.",
                inputSchema = schema(
                    required = listOf("date"),
                    props = mapOf(
                        "title" to prop("string", "Short event title."),
                        "date" to prop("string", "Event date in ISO format YYYY-MM-DD."),
                        "hour" to prop("integer", "Optional start hour 0-23; omit for all-day event."),
                        "minute" to prop("integer", "Optional start minute 0-59."),
                    ),
                ),
            ),
            ToolSpec(
                name = ADD_NOTE,
                description = "Send a note or list item to the user's notes app on the phone.",
                inputSchema = schema(
                    required = listOf("text"),
                    props = mapOf("text" to prop("string", "Text of the note or list item.")),
                ),
            ),
        )

        internal fun parsePhoneToolCall(name: String, args: JsonObject, today: LocalDate): PhoneAction? = when (name) {
            SET_TIMER -> {
                val seconds = args.int("seconds")?.takeIf { it > 0 } ?: return null
                PhoneAction.Timer(seconds)
            }
            SET_ALARM -> {
                val hour = args.int("hour") ?: return null
                val minute = args.int("minute") ?: 0
                val time = ClockTime(hour, minute)
                if (!time.isValid) null else PhoneAction.Alarm(time)
            }
            NAVIGATE -> {
                val dest = args.str("destination")?.takeIf { it.isNotBlank() } ?: return null
                PhoneAction.Navigate(dest)
            }
            PLAY_MUSIC -> {
                val query = args.str("query")?.takeIf { it.isNotBlank() } ?: return null
                PhoneAction.Music(query)
            }
            OPEN_APP -> {
                val app = args.str("name")?.takeIf { it.isNotBlank() } ?: return null
                PhoneAction.OpenApp(app)
            }
            CALL -> {
                val who = args.str("who")?.takeIf { it.isNotBlank() } ?: return null
                PhoneAction.Call(who)
            }
            CREATE_EVENT -> {
                val dateStr = args.str("date")
                val date = if (dateStr.isNullOrBlank()) {
                    today
                } else {
                    try {
                        LocalDate.parse(dateStr.trim())
                    } catch (_: DateTimeParseException) {
                        return null
                    }
                }
                val hour = args.int("hour")
                val time = if (hour != null) {
                    ClockTime(hour, args.int("minute") ?: 0).takeIf { it.isValid } ?: return null
                } else {
                    null
                }
                val title = args.str("title")?.takeIf { it.isNotBlank() }
                PhoneAction.Calendar(title, date, time)
            }
            ADD_NOTE -> {
                val text = args.str("text")?.takeIf { it.isNotBlank() } ?: return null
                PhoneAction.Share(text)
            }
            else -> null
        }

        private fun prop(type: String, description: String): JsonObject = buildJsonObject {
            put("type", type)
            put("description", description)
        }

        private fun schema(required: List<String>, props: Map<String, JsonObject>): JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                for ((k, v) in props) put(k, v)
            }
            if (required.isNotEmpty()) {
                putJsonArray("required") { required.forEach { add(it) } }
            }
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()
        private fun JsonObject.int(key: String): Int? =
            (this[key] as? JsonPrimitive)?.intOrNull ?: (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
    }
}
