// SPDX-License-Identifier: MIT

package it.manentlabs.app.voice.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A user-defined semantic place (e.g. "Casa", "Coop", "Lidl") matched via
 * Wi-Fi SSID (zero battery, works indoors) and/or GPS geofence.
 */
@Serializable
data class KnownPlace(
    val id: String = UUID.randomUUID().toString().take(8),
    val name: String,
    val wifiSsid: String? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val radiusMeters: Double = 150.0,
)

object KnownPlaceCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val serializer = ListSerializer(KnownPlace.serializer())

    fun decode(stored: String?): List<KnownPlace> {
        if (stored.isNullOrBlank()) return emptyList()
        return try {
            json.decodeFromString(serializer, stored)
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
    }

    fun encode(places: List<KnownPlace>): String = json.encodeToString(serializer, places)
}

/** Passive Wi-Fi/GPS signals captured without waking GPS hardware. */
data class PlaceSignals(
    val wifiSsid: String?,
    val latitude: Double?,
    val longitude: Double?,
)

/**
 * Resolves the wearer's current semantic place from passive Wi-Fi SSID and last-known GPS location.
 * Never requests active GPS updates (zero extra battery drain) and degrades gracefully when
 * location permissions are not granted.
 */
@Singleton
class PlaceResolver @Inject constructor(@ApplicationContext private val context: Context) {

    fun captureSignals(): PlaceSignals {
        val ssid = currentWifiSsid()
        val loc = lastKnownLocation()
        return PlaceSignals(ssid, loc?.latitude, loc?.longitude)
    }

    fun resolve(places: List<KnownPlace>): String? {
        if (places.isEmpty()) return null
        val signals = captureSignals()
        return resolveFromSignals(places, signals.wifiSsid, signals.latitude, signals.longitude)
    }

    @SuppressLint("MissingPermission")
    private fun lastKnownLocation(): Location? {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = buildList {
            if (hasFine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
        }
        val cutoff = System.currentTimeMillis() - MAX_LOCATION_AGE_MS
        return providers.mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
        }.filter { it.time >= cutoff }.maxByOrNull { it.time }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun currentWifiSsid(): String? = runCatching {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine) return null

        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        cleanSsid(wm?.connectionInfo?.ssid)
    }.getOrNull()

    companion object {
        private const val MAX_LOCATION_AGE_MS = 20L * 60L * 1000L // 20 minutes
        internal fun cleanSsid(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val unquoted = raw.trim().removePrefix("\"").removeSuffix("\"")
            if (unquoted.isEmpty() || unquoted.equals("<unknown ssid>", ignoreCase = true)) return null
            return unquoted
        }

        /** Pure-Kotlin resolution for unit testing: Wi-Fi SSID match wins, then closest geofence within radius. */
        fun resolveFromSignals(
            places: List<KnownPlace>,
            wifiSsid: String?,
            latitude: Double?,
            longitude: Double?,
        ): String? {
            val cleanedSsid = cleanSsid(wifiSsid)
            if (cleanedSsid != null) {
                val wifiMatch = places.firstOrNull {
                    !it.wifiSsid.isNullOrBlank() && it.wifiSsid.trim().equals(cleanedSsid, ignoreCase = true)
                }
                if (wifiMatch != null) return wifiMatch.name
            }

            if (latitude != null && longitude != null) {
                val geoMatch = places.mapNotNull { place ->
                    val lat = place.latitude ?: return@mapNotNull null
                    val lon = place.longitude ?: return@mapNotNull null
                    val dist = haversineMeters(latitude, longitude, lat, lon)
                    if (dist <= place.radiusMeters) place to dist else null
                }.minByOrNull { it.second }?.first
                if (geoMatch != null) return geoMatch.name
            }

            return null
        }

        internal fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = (sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2) * sin(dLon / 2)).coerceIn(0.0, 1.0)
            val c = 2 * atan2(sqrt(a), sqrt(1 - a))
            return r * c
        }
    }
}
