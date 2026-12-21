// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.genius

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import it.manentlabs.app.voice.agent.KnownPlace
import it.manentlabs.app.voice.agent.PlaceResolver
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/** A passive location/Wi-Fi observation captured during normal device use. */
@Serializable
data class PlaceVisit(
    val timestampMs: Long,
    val wifiSsid: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val resolvedName: String? = null,
)

@Serializable
data class VisitLogSnapshot(
    val visits: List<PlaceVisit> = emptyList(),
    val discoveredPlaces: List<KnownPlace> = emptyList(),
)

/**
 * Pure-logic passive place discovery engine (JVM-testable):
 * - Clusters recurring Wi-Fi SSIDs and GPS coordinates (~120m radius).
 * - Automatically detects "Casa" when the same Wi-Fi SSID is observed across >= 3 distinct nights.
 * - Discovers other recurring places once visited on >= 3 distinct days.
 */
class PlaceDiscoveryEngine(
    private var snapshot: VisitLogSnapshot = VisitLogSnapshot(),
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    fun snapshot(): VisitLogSnapshot = snapshot

    fun recordVisit(
        wifiSsid: String?,
        latitude: Double?,
        longitude: Double?,
        resolvedName: String? = null,
        existingPlaces: List<KnownPlace> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
    ): VisitLogSnapshot {
        val cleanedSsid = PlaceResolver.cleanSsid(wifiSsid)
        if (cleanedSsid == null && (latitude == null || longitude == null)) return snapshot

        // Avoid flooding the log with back-to-back visits within 10 minutes at the same spot
        val last = snapshot.visits.lastOrNull()
        val deltaMs = if (last != null) nowMs - last.timestampMs else Long.MAX_VALUE
        if (last != null && deltaMs in 0 until MIN_VISIT_INTERVAL_MS) {
            val sameWifi = cleanedSsid != null && cleanedSsid.equals(last.wifiSsid, ignoreCase = true)
            val sameGeo = latitude != null && longitude != null &&
                last.latitude != null && last.longitude != null &&
                PlaceResolver.haversineMeters(latitude, longitude, last.latitude, last.longitude) <= CLUSTER_RADIUS_M
            if (sameWifi || sameGeo) return snapshot
        }

        val updatedVisits = (snapshot.visits + PlaceVisit(nowMs, cleanedSsid, latitude, longitude, resolvedName))
            .takeLast(MAX_VISITS)
        val discovered = discoverPlaces(updatedVisits, existingPlaces + snapshot.discoveredPlaces)
        snapshot = VisitLogSnapshot(visits = updatedVisits, discoveredPlaces = discovered)
        return snapshot
    }

    fun discoverPlaces(
        visits: List<PlaceVisit>,
        knownPlaces: List<KnownPlace>,
    ): List<KnownPlace> {
        val discovered = snapshot.discoveredPlaces.toMutableList()
        val allKnown = { knownPlaces + discovered }

        // 1. Auto-detect Home ("Casa") from recurring nighttime Wi-Fi SSID (>= 3 distinct nights)
        val hasHome = allKnown().any { it.name.equals(HOME_NAME, ignoreCase = true) }
        if (!hasHome) {
            val nightsBySsid = mutableMapOf<String, MutableSet<String>>()
            val canonicalSsid = mutableMapOf<String, String>()
            for (v in visits) {
                val ssid = v.wifiSsid ?: continue
                val zdt = Instant.ofEpochMilli(v.timestampMs).atZone(zoneId)
                val hour = zdt.hour
                if (hour >= 22 || hour < 7) {
                    val key = ssid.lowercase()
                    canonicalSsid.putIfAbsent(key, ssid)
                    // Shift early-morning hours back 1 day so 23:30 and 01:00 count as the same night
                    val nightDate = if (hour < 7) zdt.toLocalDate().minusDays(1) else zdt.toLocalDate()
                    nightsBySsid.getOrPut(key) { mutableSetOf() }.add(nightDate.toString())
                }
            }
            val homeSsidKey = nightsBySsid.entries
                .filter { it.value.size >= MIN_NIGHTS_FOR_HOME }
                .maxByOrNull { it.value.size }
                ?.key
            if (homeSsidKey != null) {
                val ssid = canonicalSsid.getValue(homeSsidKey)
                discovered += KnownPlace(
                    id = "auto-casa",
                    name = HOME_NAME,
                    wifiSsid = ssid,
                    radiusMeters = CLUSTER_RADIUS_M,
                )
            }
        }

        // 2. Cluster recurring GPS visits (>= 3 distinct days) not already covered by a known place
        val geoVisits = visits.filter { it.latitude != null && it.longitude != null }
        val clusters = mutableListOf<MutableList<PlaceVisit>>()
        for (v in geoVisits) {
            val match = clusters.firstOrNull { cluster ->
                val ref = cluster.first()
                PlaceResolver.haversineMeters(
                    v.latitude!!, v.longitude!!, ref.latitude!!, ref.longitude!!,
                ) <= CLUSTER_RADIUS_M
            }
            if (match != null) match += v else clusters += mutableListOf(v)
        }

        var autoIdx = discovered.count { it.id.startsWith("auto-place-") } + 1
        for (cluster in clusters) {
            val distinctDays = cluster.map {
                Instant.ofEpochMilli(it.timestampMs).atZone(zoneId).toLocalDate().toString()
            }.toSet()
            if (distinctDays.size < MIN_DAYS_FOR_PLACE) continue

            val avgLat = cluster.map { it.latitude!! }.average()
            val avgLon = cluster.map { it.longitude!! }.average()
            val clusterSsids = cluster.mapNotNull { it.wifiSsid?.lowercase() }.toSet()
            val clusterNames = cluster.mapNotNull { it.resolvedName?.lowercase() }.toSet()
            val alreadyKnown = allKnown().any { p ->
                val sameWifi = !p.wifiSsid.isNullOrBlank() && p.wifiSsid.trim().lowercase() in clusterSsids
                val sameName = p.name.trim().lowercase() in clusterNames
                val sameGeo = p.latitude != null && p.longitude != null &&
                    PlaceResolver.haversineMeters(avgLat, avgLon, p.latitude, p.longitude) <= maxOf(CLUSTER_RADIUS_M, p.radiusMeters)
                sameWifi || sameName || sameGeo
            }
            if (!alreadyKnown) {
                val hintName = cluster.mapNotNull { it.resolvedName }.firstOrNull()
                    ?: "Luogo abituale $autoIdx"
                discovered += KnownPlace(
                    id = "auto-place-$autoIdx",
                    name = hintName,
                    latitude = avgLat,
                    longitude = avgLon,
                    radiusMeters = CLUSTER_RADIUS_M,
                )
                autoIdx++
            }
        }

        return discovered.distinctBy { it.id }
    }

    /** Rename an auto-discovered place (e.g. after OSM Nominatim lookup). */
    fun renameDiscoveredPlace(placeId: String, newName: String): VisitLogSnapshot {
        val cleaned = newName.trim()
        if (cleaned.isEmpty()) return snapshot
        var changed = false
        val updated = snapshot.discoveredPlaces.map { p ->
            if (p.id == placeId && p.name != cleaned) {
                changed = true
                p.copy(name = cleaned)
            } else {
                p
            }
        }
        if (changed) {
            snapshot = snapshot.copy(discoveredPlaces = updated)
        }
        return snapshot
    }

    companion object {
        const val HOME_NAME = "Casa"
        const val CLUSTER_RADIUS_M = 120.0
        const val MIN_NIGHTS_FOR_HOME = 3
        const val MIN_DAYS_FOR_PLACE = 3
        const val MIN_VISIT_INTERVAL_MS = 10L * 60L * 1000L
        const val MAX_VISITS = 200
    }
}

/** Persistent Android wrapper around [PlaceDiscoveryEngine]. */
@Singleton
class PlaceObserver @Inject constructor(
    @ApplicationContext context: Context,
    private val placeResolver: PlaceResolver,
    private val osmNamer: OsmPlaceNamer,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val engine = PlaceDiscoveryEngine(load())
    private val lookupAttemptedIds = mutableSetOf<String>()

    /** Merge user-configured places with auto-discovered ones (user places take precedence). */
    fun allPlaces(configuredPlaces: List<KnownPlace>): List<KnownPlace> = synchronized(lock) {
        val configuredNames = configuredPlaces.map { it.name.lowercase() }.toSet()
        configuredPlaces + engine.snapshot().discoveredPlaces.filter { it.name.lowercase() !in configuredNames }
    }

    /**
     * Resolve current place and passively record the observation.
     * Set [enrichViaOsm] to true only on background/non-latency-critical paths so voice commands
     * never block on external Nominatim HTTP calls.
     */
    fun resolveAndObserve(
        configuredPlaces: List<KnownPlace>,
        nowMs: Long = System.currentTimeMillis(),
        enrichViaOsm: Boolean = false,
    ): String? {
        val merged = allPlaces(configuredPlaces)
        val signals = placeResolver.captureSignals()
        val resolved = PlaceResolver.resolveFromSignals(merged, signals.wifiSsid, signals.latitude, signals.longitude)

        var unnamedToLookup: KnownPlace? = null
        synchronized(lock) {
            val prev = engine.snapshot()
            val snap = engine.recordVisit(
                wifiSsid = signals.wifiSsid,
                latitude = signals.latitude,
                longitude = signals.longitude,
                resolvedName = resolved,
                existingPlaces = configuredPlaces,
                nowMs = nowMs,
            )
            if (snap !== prev) save(snap)
            if (enrichViaOsm) {
                unnamedToLookup = snap.discoveredPlaces.firstOrNull { p ->
                    p.id.startsWith("auto-place-") &&
                        p.name.startsWith("Luogo abituale") &&
                        p.latitude != null && p.longitude != null &&
                        p.id !in lookupAttemptedIds
                }
            }
        }

        val candidate = unnamedToLookup
        if (candidate != null) {
            val osmName = osmNamer.lookupName(candidate.latitude!!, candidate.longitude!!)
            if (!osmName.isNullOrBlank()) {
                synchronized(lock) {
                    lookupAttemptedIds += candidate.id
                    val prev = engine.snapshot()
                    val renamed = engine.renameDiscoveredPlace(candidate.id, osmName)
                    if (renamed !== prev) save(renamed)
                }
            }
        }

        return resolved
    }

    private fun load(): VisitLogSnapshot {
        val raw = prefs.getString(KEY_SNAPSHOT, null)
        if (!raw.isNullOrBlank()) {
            try {
                return json.decodeFromString(VisitLogSnapshot.serializer(), raw)
            } catch (_: SerializationException) {
            } catch (_: IllegalArgumentException) {
            }
        }
        return VisitLogSnapshot()
    }

    private fun save(snapshot: VisitLogSnapshot) {
        prefs.edit().putString(KEY_SNAPSHOT, json.encodeToString(VisitLogSnapshot.serializer(), snapshot)).apply()
    }

    companion object {
        private const val PREFS_NAME = "manent_genius_visits"
        private const val KEY_SNAPSHOT = "snapshot"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
