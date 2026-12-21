// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.genius

import it.manentlabs.app.voice.agent.McpServer
import it.manentlabs.app.voice.agent.McpServerConfig

/**
 * Just-in-time MCP capability router:
 * - Always keeps servers matching the current semantic place.
 * - Immediately wakes up a place-restricted server when the spoken command explicitly references its domain
 *   (e.g. saying "spegni la luce di casa" while outside wakes up Home Assistant).
 */
object CapabilityRouter {

    fun selectServers(
        servers: List<McpServerConfig>,
        currentPlace: String?,
        userText: String,
    ): List<McpServerConfig> {
        val spokenDomains = GeniusProfileEngine.detectDomains(userText, place = null)
        return servers.filter { cfg ->
            if (!cfg.server.enabled) return@filter false
            if (cfg.server.matchesPlace(currentPlace)) return@filter true
            // Explicit voice wake-up: if the user explicitly mentions this server's domain, wake it up
            val serverDomains = inferServerDomains(cfg.server)
            (spokenDomains intersect serverDomains).isNotEmpty()
        }
    }

    internal fun inferServerDomains(server: McpServer): Set<String> {
        // Infer domain strictly from server identity (id/name), never from its allowed places list.
        val descriptor = "${server.id} ${server.name}".lowercase()
        val domains = mutableSetOf<String>()
        if (listOf("spesa", "shop", "grocery", "coop", "lidl").any { descriptor.contains(it) }) {
            domains += "shopping"
        }
        if (listOf("home", "assistant", "ha-", "domotic").any { descriptor.contains(it) }) {
            domains += "home"
        }
        if (listOf("dinner", "food", "ristor", "dining").any { descriptor.contains(it) }) {
            domains += "dining"
        }
        return domains
    }
}
