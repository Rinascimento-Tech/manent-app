// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * A user-configured Streamable HTTP MCP server. Its optional bearer token is sealed separately.
 * If [places] is non-empty, the server is only loaded when the wearer is at one of those semantic
 * places (or when location is unknown, as a safe fallback).
 */
@Serializable
data class McpServer(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val places: List<String> = emptyList(),
) {
    fun matchesPlace(currentPlace: String?): Boolean {
        if (places.isEmpty() || currentPlace.isNullOrBlank()) return true
        return places.any { it.trim().equals(currentPlace.trim(), ignoreCase = true) }
    }

    companion object {
        fun newId(): String = UUID.randomUUID().toString().take(8)
    }
}

object McpServerCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val serializer = ListSerializer(McpServer.serializer())

    fun decode(stored: String?): List<McpServer> {
        if (stored.isNullOrBlank()) return emptyList()
        return try {
            json.decodeFromString(serializer, stored)
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    fun encode(servers: List<McpServer>): String = json.encodeToString(serializer, servers)
}
