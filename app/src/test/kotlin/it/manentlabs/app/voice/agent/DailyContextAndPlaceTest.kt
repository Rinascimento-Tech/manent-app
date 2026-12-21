// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class DailyContextAndPlaceTest {

    @Test
    fun dailyContextSplitsRecentAndEarlierSameDayAndResetsAtMidnight() {
        val zone = ZoneOffset.UTC
        val t1000 = ZonedDateTime.of(2026, 12, 21, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        val t1200 = ZonedDateTime.of(2026, 12, 21, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
        val t1210 = ZonedDateTime.of(2026, 12, 21, 12, 10, 0, 0, zone).toInstant().toEpochMilli()
        val nextDay = ZonedDateTime.of(2026, 12, 22, 8, 0, 0, 0, zone).toInstant().toEpochMilli()

        val buf = DailyContextBuffer(DailyMemorySnapshot("2026-12-21"), zone)
        buf.record("Devo fare la spesa", "Di solito prendi avocado e banane", "Casa", t1000)
        buf.record("Cosa devo comprare?", "Avocado alla Coop", "Coop", t1200)

        val recent = buf.recentTurns(nowMs = t1210)
        assertEquals(1, recent.size)
        assertEquals("Cosa devo comprare?", recent.first().userText)

        val earlier = buf.earlierDayNotes(nowMs = t1210)
        assertEquals(1, earlier.size)
        assertTrue(earlier.first().contains("@ Casa"))
        assertTrue(earlier.first().contains("Devo fare la spesa"))

        // Next day: both recent and earlier reset automatically
        assertTrue(buf.recentTurns(nowMs = nextDay).isEmpty())
        assertTrue(buf.earlierDayNotes(nowMs = nextDay).isEmpty())
    }

    @Test
    fun placeResolverPrefersWifiAndFallsBackToClosestGeofence() {
        val places = listOf(
            KnownPlace(id = "home", name = "Casa", wifiSsid = "HomeWiFi", latitude = 43.7700, longitude = 11.2500, radiusMeters = 120.0),
            KnownPlace(id = "coop", name = "Coop", latitude = 43.7800, longitude = 11.2600, radiusMeters = 150.0),
            KnownPlace(id = "lidl", name = "Lidl", latitude = 43.7850, longitude = 11.2650, radiusMeters = 150.0),
        )

        // Wi-Fi match wins (strips quotes & ignores case)
        assertEquals("Casa", PlaceResolver.resolveFromSignals(places, "\"homewifi\"", null, null))

        // Inside Coop geofence
        assertEquals("Coop", PlaceResolver.resolveFromSignals(places, null, 43.7802, 11.2601))

        // Far away -> null
        assertNull(PlaceResolver.resolveFromSignals(places, "<unknown ssid>", 44.0, 12.0))
    }

    @Test
    fun mcpServerMatchesPlaceSafely() {
        val everywhere = McpServer(id = "all", name = "All", url = "https://example.com/mcp")
        val homeOnly = McpServer(id = "ha", name = "HA", url = "https://example.com/ha", places = listOf("Casa"))
        val shopping = McpServer(id = "spesa", name = "Spesa", url = "https://example.com/spesa", places = listOf("Casa", "Coop", "Lidl"))

        assertTrue(everywhere.matchesPlace("Coop"))
        assertTrue(homeOnly.matchesPlace("casa"))
        assertFalse(homeOnly.matchesPlace("Coop"))
        // Safe fallback when location is unknown
        assertTrue(homeOnly.matchesPlace(null))
        assertTrue(shopping.matchesPlace("Lidl"))
        assertFalse(shopping.matchesPlace("Ufficio"))
    }

    @Test
    fun systemInstructionsIncludePlaceAndEarlierDayContext() {
        val prompt = AgentClient.systemInstructions(
            locale = "it-IT",
            localDateTime = "2026-12-21T18:15",
            currentPlace = "Coop",
            earlierDayNotes = listOf("[17:40 @ Casa] User: Devo fare la spesa -> Assistant: Ok"),
        )
        assertTrue(prompt.contains("Current place: Coop."))
        assertTrue(prompt.contains("Earlier today context:"))
        assertTrue(prompt.contains("without asking for confirmation"))
    }
}
