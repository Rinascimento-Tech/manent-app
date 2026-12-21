// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.agent

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/** One completed voice exchange stored in the daily memory. */
@Serializable
data class ContextTurn(
    val timestampMs: Long,
    val place: String? = null,
    val userText: String,
    val assistantText: String,
)

@Serializable
data class DailyMemorySnapshot(
    val date: String,
    val turns: List<ContextTurn> = emptyList(),
)

/**
 * Pure-logic daily context window (JVM-testable):
 * - Resets automatically at midnight (date boundary).
 * - Exposes recent turns (within [RECENT_WINDOW_MS], up to [MAX_RECENT_TURNS]) as multi-turn chat history.
 * - Condenses earlier same-day turns into compact one-line notes so cross-place context survives for the whole day.
 */
class DailyContextBuffer(
    private var snapshot: DailyMemorySnapshot,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    fun currentSnapshot(): DailyMemorySnapshot = snapshot

    fun record(
        userText: String,
        assistantText: String,
        place: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): DailyMemorySnapshot {
        val today = dateFor(nowMs)
        val base = if (snapshot.date == today) snapshot.turns else emptyList()
        val trimmedUser = userText.trim().take(MAX_TURN_CHARS)
        val trimmedAssistant = assistantText.trim().take(MAX_TURN_CHARS)
        if (trimmedUser.isEmpty() || trimmedAssistant.isEmpty()) return snapshot

        val updated = (base + ContextTurn(nowMs, place?.takeIf { it.isNotBlank() }, trimmedUser, trimmedAssistant))
            .takeLast(MAX_DAILY_TURNS)
        snapshot = DailyMemorySnapshot(date = today, turns = updated)
        return snapshot
    }

    fun recentTurns(
        nowMs: Long = System.currentTimeMillis(),
        maxTurns: Int = MAX_RECENT_TURNS,
        maxAgeMs: Long = RECENT_WINDOW_MS,
    ): List<ContextTurn> {
        val today = dateFor(nowMs)
        if (snapshot.date != today) return emptyList()
        val cutoff = nowMs - maxAgeMs
        return snapshot.turns.filter { it.timestampMs >= cutoff }.takeLast(maxTurns)
    }

    fun earlierDayNotes(
        nowMs: Long = System.currentTimeMillis(),
        maxNotes: Int = MAX_EARLIER_NOTES,
        recentAgeMs: Long = RECENT_WINDOW_MS,
    ): List<String> {
        val today = dateFor(nowMs)
        if (snapshot.date != today) return emptyList()
        val cutoff = nowMs - recentAgeMs
        val earlier = snapshot.turns.filter { it.timestampMs < cutoff }.takeLast(maxNotes)
        return earlier.map { turn ->
            val time = Instant.ofEpochMilli(turn.timestampMs).atZone(zoneId).format(TIME_FMT)
            val where = turn.place?.let { " @ $it" }.orEmpty()
            "[$time$where] User: ${turn.userText.take(80)} -> Assistant: ${turn.assistantText.take(120)}"
        }
    }

    fun clear(nowMs: Long = System.currentTimeMillis()): DailyMemorySnapshot {
        snapshot = DailyMemorySnapshot(date = dateFor(nowMs), turns = emptyList())
        return snapshot
    }

    private fun dateFor(epochMs: Long): String =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate().toString()

    companion object {
        const val MAX_DAILY_TURNS = 40
        const val MAX_RECENT_TURNS = 8
        const val MAX_EARLIER_NOTES = 4
        const val RECENT_WINDOW_MS = 45L * 60L * 1000L // 45 minutes
        private const val MAX_TURN_CHARS = 400
        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}

/** Persistent daily conversation store backed by SharedPreferences. */
@Singleton
class DailyContextStore @Inject constructor(@ApplicationContext context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val buffer = DailyContextBuffer(load())

    fun snapshotContext(nowMs: Long = System.currentTimeMillis()): Pair<List<ContextTurn>, List<String>> =
        synchronized(lock) { buffer.recentTurns(nowMs) to buffer.earlierDayNotes(nowMs) }

    fun recentTurns(nowMs: Long = System.currentTimeMillis()): List<ContextTurn> =
        synchronized(lock) { buffer.recentTurns(nowMs) }

    fun earlierDayNotes(nowMs: Long = System.currentTimeMillis()): List<String> =
        synchronized(lock) { buffer.earlierDayNotes(nowMs) }

    fun record(userText: String, assistantText: String?, place: String?, nowMs: Long = System.currentTimeMillis()) {
        if (assistantText.isNullOrBlank()) return
        synchronized(lock) {
            val snap = buffer.record(userText, assistantText, place, nowMs)
            save(snap)
        }
    }

    fun clear() = synchronized(lock) { save(buffer.clear()) }

    private fun load(): DailyMemorySnapshot {
        val raw = prefs.getString(KEY_SNAPSHOT, null)
        if (!raw.isNullOrBlank()) {
            try {
                return json.decodeFromString(DailyMemorySnapshot.serializer(), raw)
            } catch (_: SerializationException) {
            } catch (_: IllegalArgumentException) {
            }
        }
        return DailyMemorySnapshot(date = LocalDate.now().toString())
    }

    private fun save(snapshot: DailyMemorySnapshot) {
        prefs.edit().putString(KEY_SNAPSHOT, json.encodeToString(DailyMemorySnapshot.serializer(), snapshot)).apply()
    }

    companion object {
        private const val PREFS_NAME = "manent_daily_context"
        private const val KEY_SNAPSHOT = "snapshot"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
