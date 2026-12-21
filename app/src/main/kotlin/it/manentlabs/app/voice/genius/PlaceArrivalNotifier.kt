// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.genius

import it.manentlabs.app.voice.agent.McpClient
import it.manentlabs.app.voice.agent.McpServerConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure-logic arrival gatekeeper (JVM-testable):
 * - Tracks departure (`null`) so leaving and returning to the same store later triggers cleanly.
 * - Separates transition check ([checkTransition]) from committing cooldown ([markNotified]),
 *   so transient offline errors never burn the 2-hour cooldown.
 */
class ArrivalGate(private val cooldownMs: Long = COOLDOWN_MS) {
    private var lastPlace: String? = null
    private val lastNotifiedAt = mutableMapOf<String, Long>()

    fun checkTransition(newPlace: String?, nowMs: Long = System.currentTimeMillis()): Boolean {
        val normalized = newPlace?.trim()?.takeIf { it.isNotEmpty() }
        val prev = lastPlace
        lastPlace = normalized
        if (normalized == null) return false
        if (prev != null && prev.equals(normalized, ignoreCase = true)) return false

        val key = normalized.lowercase()
        val lastAt = lastNotifiedAt[key]
        if (lastAt != null && (nowMs - lastAt) in 0 until cooldownMs) return false
        return true
    }

    fun markNotified(place: String, nowMs: Long = System.currentTimeMillis()) {
        val key = place.trim().lowercase()
        if (key.isNotEmpty()) lastNotifiedAt[key] = nowMs
    }

    companion object {
        const val COOLDOWN_MS = 2L * 60L * 60L * 1000L // 2 hours
    }
}

/**
 * Proactive place-arrival notifier:
 * When the wearer arrives at a known shopping place (e.g. Coop, Lidl), checks matching MCP servers
 * for pending items at that store and returns a concise spoken reminder only if items are pending.
 */
@Singleton
class PlaceArrivalNotifier @Inject constructor(
    private val mcp: McpClient,
    private val profileStore: GeniusProfileStore,
) {
    private val lock = Any()
    private val gate = ArrivalGate()

    /**
     * Checks whether arriving at [currentPlace] should produce a proactive spoken reminder.
     * Always updates departure state when [currentPlace] is null/blank.
     * Blocking (must run on IO); returns null when no reminder is needed.
     */
    fun checkArrivalReminder(
        currentPlace: String?,
        servers: List<McpServerConfig>,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        val shouldCheck = synchronized(lock) { gate.checkTransition(currentPlace, nowMs) }
        if (!shouldCheck || currentPlace.isNullOrBlank()) return null

        val matchingShopping = servers.filter { cfg ->
            cfg.server.enabled &&
                cfg.server.matchesPlace(currentPlace) &&
                "shopping" in CapabilityRouter.inferServerDomains(cfg.server)
        }
        if (matchingShopping.isEmpty() || profileStore.isSuppressed("shopping")) return null

        for (cfg in matchingShopping) {
            val session = mcp.initialize(cfg.server.url, cfg.token) ?: continue
            try {
                val tools = mcp.listTools(session)
                if (tools.none { it.name == "get_remaining_items" }) continue
                val res = mcp.callTool(
                    session,
                    "get_remaining_items",
                    buildJsonObject { put("current_store", currentPlace) },
                )
                if (res.isError) continue
                val spoken = extractPendingStoreReminder(res.text)
                if (spoken != null) {
                    synchronized(lock) { gate.markNotified(currentPlace, nowMs) }
                    return spoken
                }
            } finally {
                mcp.close(session)
            }
        }
        return null
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Returns `voice_response` only when `remaining_here` is non-empty, preventing false alarms
         * when the wearer enters a supermarket with no pending items for that store.
         */
        fun extractPendingStoreReminder(toolOutput: String?): String? {
            if (toolOutput.isNullOrBlank()) return null
            val obj = runCatching { json.parseToJsonElement(toolOutput) as? JsonObject }.getOrNull() ?: return null
            val remainingHere = obj["remaining_here"] as? JsonArray ?: return null
            if (remainingHere.isEmpty()) return null
            return (obj["voice_response"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}
