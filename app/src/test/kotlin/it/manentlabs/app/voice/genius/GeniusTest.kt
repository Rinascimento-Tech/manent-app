// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.genius

import it.manentlabs.app.voice.agent.McpServer
import it.manentlabs.app.voice.agent.McpServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

class GeniusTest {

    @Test
    fun placeDiscoveryAutoDetectsHomeAcrossThreeNightsAndRecurringGpsPlace() {
        val zone = ZoneOffset.UTC
        val engine = PlaceDiscoveryEngine(zoneId = zone)

        // 3 distinct nights on the same Wi-Fi -> auto-discovers "Casa"
        val n1 = ZonedDateTime.of(2026, 12, 18, 23, 15, 0, 0, zone).toInstant().toEpochMilli()
        val n2 = ZonedDateTime.of(2026, 12, 20, 1, 10, 0, 0, zone).toInstant().toEpochMilli() // night of Dec 19
        val n3 = ZonedDateTime.of(2026, 12, 20, 22, 45, 0, 0, zone).toInstant().toEpochMilli() // night of Dec 20

        engine.recordVisit("HomeNet", null, null, nowMs = n1)
        engine.recordVisit("HomeNet", null, null, nowMs = n2)
        assertTrue(engine.snapshot().discoveredPlaces.none { it.name == "Casa" })

        engine.recordVisit("HomeNet", null, null, nowMs = n3)
        val home = engine.snapshot().discoveredPlaces.firstOrNull { it.name == "Casa" }
        assertEquals("HomeNet", home?.wifiSsid)

        // 3 distinct days at the same GPS spot -> auto-discovers recurring place
        for (day in listOf(18, 19, 21)) {
            val t = ZonedDateTime.of(2026, 12, day, 17, 30, 0, 0, zone).toInstant().toEpochMilli()
            engine.recordVisit(null, 43.7801, 11.2602, nowMs = t)
        }
        assertTrue(engine.snapshot().discoveredPlaces.any { it.id.startsWith("auto-place-") })
    }

    @Test
    fun profileEngineLearnsHabitsDecaysUnusedAndRespectsDismissals() {
        val engine = GeniusProfileEngine()
        val day0 = 1_700_000_000_000L
        val day45 = day0 + 45L * 24L * 60L * 60L * 1000L

        engine.observeInteraction("Devo fare la spesa alla Coop", "Casa", nowMs = day0)
        assertTrue("shopping" in engine.activeDomains(nowMs = day0))
        assertFalse("dining" in engine.activeDomains(nowMs = day0))

        // After 45 days without shopping, single-use score decays below 0.5 and sleeps
        assertFalse("shopping" in engine.activeDomains(nowMs = day45))

        // Two dismissals (even while at Casa) suppress dining without activating it as a habit
        engine.observeInteraction("No grazie, non mi interessa la cena fuori", "Casa", nowMs = day45)
        assertFalse(engine.isSuppressed("dining"))
        assertFalse("dining" in engine.activeDomains(nowMs = day45))
        engine.observeInteraction("Lascia stare il ristorante", "Casa", nowMs = day45 + 1000)
        assertTrue(engine.isSuppressed("dining"))
        assertFalse(engine.isSuppressed("home"))
        val hints = engine.promptHints(nowMs = day45 + 2000)
        assertTrue(hints.any { it.contains("Do not proactively suggest: dining") })
        assertTrue(hints.none { it.contains("Active habits:") && it.contains("dining") })
    }

    @Test
    fun capabilityRouterFiltersByPlaceAndWakesUpOnExplicitIntent() {
        val ha = McpServerConfig(
            McpServer(id = "ha-mcp", name = "Home Assistant", url = "https://ha.local/mcp", places = listOf("Casa")),
            token = null,
        )
        val spesa = McpServerConfig(
            McpServer(id = "spesa-mcp", name = "Spesa", url = "https://spesa.local/mcp", places = listOf("Casa", "Coop", "Lidl")),
            token = null,
        )

        // At Coop asking about groceries -> only Spesa loads (keeps prompt lean)
        val atCoop = CapabilityRouter.selectServers(listOf(ha, spesa), currentPlace = "Coop", userText = "Cosa devo comprare?")
        assertEquals(listOf("spesa-mcp"), atCoop.map { it.server.id })

        // At Coop explicitly asking to turn off home lights -> wakes up Home Assistant just-in-time!
        val wakeHome = CapabilityRouter.selectServers(listOf(ha, spesa), currentPlace = "Coop", userText = "Spegni la luce in cucina")
        assertEquals(listOf("ha-mcp", "spesa-mcp"), wakeHome.map { it.server.id })

        // At Office asking about home lights -> wakes up only Home Assistant, NOT Spesa (even though Spesa allows Casa)
        val atOffice = CapabilityRouter.selectServers(listOf(ha, spesa), currentPlace = "Ufficio", userText = "Spegni la luce in salotto")
        assertEquals(listOf("ha-mcp"), atOffice.map { it.server.id })
    }

    @Test
    fun osmPlaceNamerExtractsPoiNameAndFallsBackToAddress() {
        val withName = """{"name": "Lidl", "address": {"supermarket": "Lidl", "road": "Via Test"}}"""
        assertEquals("Lidl", OsmPlaceNamer.parseNominatimPlaceName(withName))

        val withAddressOnly = """{"name": "", "address": {"shop": "Coop Firenze", "road": "Via Roma"}}"""
        assertEquals("Coop Firenze", OsmPlaceNamer.parseNominatimPlaceName(withAddressOnly))

        assertEquals(null, OsmPlaceNamer.parseNominatimPlaceName("not json"))
    }

    @Test
    fun arrivalGateFiresOncePerTransitionWithCooldownAndPendingCheck() {
        val gate = ArrivalGate(cooldownMs = 2L * 60L * 60L * 1000L)
        val t0 = 1_700_000_000_000L

        assertTrue(gate.checkTransition("Lidl", t0))
        gate.markNotified("Lidl", t0)
        // Staying at Lidl -> does not repeat
        assertFalse(gate.checkTransition("Lidl", t0 + 60_000L))
        // Leaving and coming back within 2 hours -> blocked by cooldown
        assertFalse(gate.checkTransition(null, t0 + 120_000L))
        assertFalse(gate.checkTransition("Lidl", t0 + 180_000L))
        // Entering Coop (different place) -> fires immediately
        assertTrue(gate.checkTransition("Coop", t0 + 240_000L))
        gate.markNotified("Coop", t0 + 240_000L)
        // Back to Lidl after 3 hours -> fires again
        assertTrue(gate.checkTransition("Lidl", t0 + 3L * 60L * 60L * 1000L))

        val withItems = """{"remaining_here":[{"display_name":"Banane"}],"voice_response":"Qui da Lidl devi prendere: Banane."}"""
        assertEquals("Qui da Lidl devi prendere: Banane.", PlaceArrivalNotifier.extractPendingStoreReminder(withItems))

        val emptyItems = """{"remaining_here":[],"voice_response":"Qui da Lidl hai finito."}"""
        assertEquals(null, PlaceArrivalNotifier.extractPendingStoreReminder(emptyItems))
    }

    @Test
    fun geniusSyncClientParsesRemoteContextSnapshot() {
        val raw = """
            {
              "current_place": "Coop",
              "known_places": [{"id": "coop", "name": "Coop", "latitude": 43.8, "longitude": 11.2, "radius_meters": 180.0}],
              "profile_hints": ["Active habits: shopping"],
              "earlier_day_notes": ["[10:00 @ Casa] User: spesa -> Assistant: ok"],
              "omnesis_memories": ["Likes organic milk"]
            }
        """.trimIndent()
        val parsed = GeniusSyncClient.parseContextResponse(raw)
        assertEquals("Coop", parsed?.currentPlace)
        assertEquals(1, parsed?.knownPlaces?.size)
        assertEquals(listOf("Active habits: shopping"), parsed?.profileHints)
        assertEquals(listOf("Likes organic milk"), parsed?.omnesisMemories)
        assertEquals(null, GeniusSyncClient.parseContextResponse("invalid"))
        assertEquals("Fatto!", GeniusSyncClient.parseTurnSpeech("""{"speech":"Fatto!","place":"Casa"}"""))
        assertEquals(null, GeniusSyncClient.parseTurnSpeech("""{"speech":""}"""))
    }
}
