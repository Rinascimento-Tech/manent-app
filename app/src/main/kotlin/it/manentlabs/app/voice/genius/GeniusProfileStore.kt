// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.genius

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.exp

/** Tracks usage frequency and recency of a single capability domain (e.g. "shopping", "home", "dining"). */
@Serializable
data class CapabilityAffinity(
    val domain: String,
    val score: Double = 0.0,
    val uses: Int = 0,
    val lastUsedMs: Long = 0L,
)

/** Compact local living profile distilled from real behaviour (never leaves the device). */
@Serializable
data class GeniusProfile(
    val capabilities: Map<String, CapabilityAffinity> = emptyMap(),
    val dismissedTopics: Map<String, Int> = emptyMap(),
    val frequentPlaces: Map<String, Int> = emptyMap(),
)

/**
 * Pure-logic living user profile engine (JVM-testable):
 * - Learns which domains the user actually uses (shopping, home, dining, work, etc.).
 * - Applies exponential 30-day decay so unused capabilities sleep automatically.
 * - Tracks explicit rejections ("no grazie", "non mi interessa") so proactive hints back off after 2 dismissals.
 */
class GeniusProfileEngine(private var profile: GeniusProfile = GeniusProfile()) {

    fun snapshot(): GeniusProfile = profile

    fun observeInteraction(
        userText: String,
        place: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): GeniusProfile {
        val dismissed = isDismissal(userText)
        val spokenDomains = detectDomains(userText, place = null)
        val detectedDomains = detectDomains(userText, place)
        val updatedCaps = profile.capabilities.toMutableMap()

        if (!dismissed) {
            for (domain in detectedDomains) {
                val prev = updatedCaps[domain]
                val decayed = if (prev != null) decayedScore(prev.score, prev.lastUsedMs, nowMs) else 0.0
                updatedCaps[domain] = CapabilityAffinity(
                    domain = domain,
                    score = (decayed + 1.0).coerceAtMost(MAX_SCORE),
                    uses = (prev?.uses ?: 0) + 1,
                    lastUsedMs = nowMs,
                )
            }
        }

        val updatedPlaces = profile.frequentPlaces.toMutableMap()
        if (!place.isNullOrBlank()) {
            updatedPlaces[place] = (updatedPlaces[place] ?: 0) + 1
        }

        val updatedDismissed = profile.dismissedTopics.toMutableMap()
        if (dismissed) {
            val topic = spokenDomains.firstOrNull() ?: "general"
            updatedDismissed[topic] = (updatedDismissed[topic] ?: 0) + 1
        }

        profile = GeniusProfile(
            capabilities = updatedCaps,
            dismissedTopics = updatedDismissed,
            frequentPlaces = updatedPlaces,
        )
        return profile
    }

    /** Domains whose decayed score is above the active threshold. */
    fun activeDomains(nowMs: Long = System.currentTimeMillis()): Set<String> =
        profile.capabilities.values
            .filter { decayedScore(it.score, it.lastUsedMs, nowMs) >= ACTIVE_THRESHOLD }
            .map { it.domain }
            .toSet()

    /** True if the user dismissed suggestions for [domain] at least twice. */
    fun isSuppressed(domain: String): Boolean =
        (profile.dismissedTopics[domain] ?: 0) >= MAX_DISMISSALS

    /** Concise natural-language hints injected into the LLM system prompt (<= 3 lines). */
    fun promptHints(nowMs: Long = System.currentTimeMillis()): List<String> {
        val hints = mutableListOf<String>()
        val suppressed = profile.dismissedTopics.filterValues { it >= MAX_DISMISSALS }.keys
        val topDomains = profile.capabilities.values
            .filter { it.domain !in suppressed }
            .map { it.domain to decayedScore(it.score, it.lastUsedMs, nowMs) }
            .filter { it.second >= ACTIVE_THRESHOLD }
            .sortedByDescending { it.second }
            .take(3)
            .map { it.first }
        if (topDomains.isNotEmpty()) {
            hints += "Active habits: ${topDomains.joinToString(", ")}"
        }
        if (suppressed.isNotEmpty()) {
            hints += "Do not proactively suggest: ${suppressed.joinToString(", ")}"
        }
        return hints
    }

    companion object {
        const val ACTIVE_THRESHOLD = 0.5
        const val MAX_SCORE = 10.0
        const val MAX_DISMISSALS = 2
        private const val HALF_LIFE_MS = 30.0 * 24.0 * 60.0 * 60.0 * 1000.0 // 30 days

        private val DOMAIN_KEYWORDS: Map<String, List<String>> = mapOf(
            "shopping" to listOf("spesa", "supermercato", "coop", "lidl", "carrello", "volantin", "offert", "comprare", "cassa", "scont"),
            "home" to listOf("luce", "luci", "tapparell", "climatizzat", "riscaldament", "termostat", "casa", "allarme", "salotto", "cucina"),
            "dining" to listOf("cena", "pranzo", "ristorant", "pizzer", "prenot", "trattor", "osteria"),
            "work" to listOf("riunion", "ufficio", "cliente", "fabbrica", "ordine", "fornitor", "mail", "progetto"),
        )

        private val DISMISSAL_PHRASES = listOf(
            "no grazie", "lascia stare", "non mi interessa", "smetti di chiedere", "non chiedere più", "basta così",
        )

        fun decayedScore(score: Double, lastUsedMs: Long, nowMs: Long): Double {
            if (score <= 0.0 || lastUsedMs <= 0L) return 0.0
            val elapsed = (nowMs - lastUsedMs).coerceAtLeast(0L).toDouble()
            return score * exp(-0.693147 * elapsed / HALF_LIFE_MS)
        }

        fun detectDomains(text: String, place: String? = null): Set<String> {
            val haystack = "${text.lowercase()} ${(place ?: "").lowercase()}"
            return DOMAIN_KEYWORDS.entries
                .filter { (_, words) -> words.any { haystack.contains(it) } }
                .map { it.key }
                .toSet()
        }

        fun isDismissal(text: String): Boolean {
            val lower = text.lowercase()
            return DISMISSAL_PHRASES.any { lower.contains(it) }
        }
    }
}

/** Persistent Android store for [GeniusProfile]. */
@Singleton
class GeniusProfileStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val engine = GeniusProfileEngine(load())

    fun observe(userText: String, place: String?, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            save(engine.observeInteraction(userText, place, nowMs))
        }
    }

    fun activeDomains(nowMs: Long = System.currentTimeMillis()): Set<String> =
        synchronized(lock) { engine.activeDomains(nowMs) }

    fun promptHints(nowMs: Long = System.currentTimeMillis()): List<String> =
        synchronized(lock) { engine.promptHints(nowMs) }

    fun isSuppressed(domain: String): Boolean =
        synchronized(lock) { engine.isSuppressed(domain) }

    private fun load(): GeniusProfile {
        val raw = prefs.getString(KEY_PROFILE, null)
        if (!raw.isNullOrBlank()) {
            try {
                return json.decodeFromString(GeniusProfile.serializer(), raw)
            } catch (_: SerializationException) {
            } catch (_: IllegalArgumentException) {
            }
        }
        return GeniusProfile()
    }

    private fun save(profile: GeniusProfile) {
        prefs.edit().putString(KEY_PROFILE, json.encodeToString(GeniusProfile.serializer(), profile)).apply()
    }

    companion object {
        private const val PREFS_NAME = "manent_genius_profile"
        private const val KEY_PROFILE = "profile"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
