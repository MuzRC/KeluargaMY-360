package com.muzrc.keluargamy360.util

import android.location.Location
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

data class RoadRouteEstimate(
    val distanceMeters: Float,
    val durationSeconds: Float?,
    val isRoadDistance: Boolean
) {
    fun formatCompact(): String {
        val distStr = when {
            distanceMeters < 50f -> "Berhampiran anda"
            distanceMeters < 999.5f -> "${distanceMeters.roundToInt()} m"
            else -> String.format(Locale.US, "%.1f km", distanceMeters / 1000f)
        }
        if (distanceMeters < 50f) return distStr

        val etaStr = durationSeconds?.let { sec ->
            val mins = (sec / 60f).roundToInt().coerceAtLeast(1)
            when {
                mins < 60 -> "$mins min"
                mins % 60 == 0 -> "${mins / 60}j"
                else -> "${mins / 60}j ${mins % 60}m"
            }
        }

        return if (isRoadDistance) {
            if (etaStr != null) "$distStr • ~$etaStr memandu" else "$distStr (jalan raya)"
        } else {
            "$distStr dari anda"
        }
    }

    fun formatBadgeShort(): String {
        val distStr = when {
            distanceMeters < 50f -> "Dekat"
            distanceMeters < 999.5f -> "${distanceMeters.roundToInt()} m"
            else -> String.format(Locale.US, "%.1f km", distanceMeters / 1000f)
        }
        val etaStr = if (isRoadDistance && durationSeconds != null && distanceMeters >= 50f) {
            val mins = (durationSeconds / 60f).roundToInt().coerceAtLeast(1)
            when {
                mins < 60 -> " (~${mins}m)"
                mins % 60 == 0 -> " (~${mins / 60}j)"
                else -> " (~${mins / 60}j ${mins % 60}m)"
            }
        } else {
            ""
        }
        return "$distStr$etaStr"
    }
}

object RoadDistanceHelper {

    private data class CacheEntry(
        val estimate: RoadRouteEstimate,
        val cachedAtElapsedMs: Long,
        val ttlMs: Long
    )

    private const val SUCCESS_CACHE_TTL_MS = 120_000L // Simpan cache berjaya / NoRoute selama 2 minit
    private const val FAILURE_COOLDOWN_MS = 30_000L   // Tempoh bertenang 30s bagi satu laluan gagal
    private const val GLOBAL_BACKOFF_BASE_MS = 30_000L
    private const val GLOBAL_BACKOFF_MAX_MS = 180_000L
    private const val NETWORK_TIMEOUT_MS = 5_500L
    private const val MAX_CACHE_ENTRIES = 120

    private val routeCache = ConcurrentHashMap<String, CacheEntry>()
    private val inFlightRequests = ConcurrentHashMap<String, CompletableDeferred<RoadRouteEstimate>>()
    private val consecutiveFailures = AtomicInteger(0)

    @Volatile
    private var globalBackoffUntilElapsedMs: Long = 0L

    private fun isValidCoordinate(lat: Double, lng: Double): Boolean {
        return lat.isFinite() &&
            lng.isFinite() &&
            lat in -90.0..90.0 &&
            lng in -180.0..180.0 &&
            !(lat == 0.0 && lng == 0.0)
    }

    fun computeStraightLine(
        myLat: Double,
        myLng: Double,
        targetLat: Double,
        targetLng: Double
    ): RoadRouteEstimate {
        if (!isValidCoordinate(myLat, myLng) || !isValidCoordinate(targetLat, targetLng)) {
            return RoadRouteEstimate(distanceMeters = 0f, durationSeconds = null, isRoadDistance = false)
        }
        val res = FloatArray(1)
        Location.distanceBetween(myLat, myLng, targetLat, targetLng, res)
        val dist = if (res[0].isFinite() && res[0] >= 0f) res[0] else 0f
        return RoadRouteEstimate(
            distanceMeters = dist,
            durationSeconds = null,
            isRoadDistance = false
        )
    }

    /**
     * Mengira jarak sebenar melalui jalan raya dan anggaran masa memandu menggunakan OSRM
     * (percuma tanpa kunci API). Dilengkapi penggabungan permintaan serentak (dedup),
     * backoff global berasaskan jam monotonik, cache NoRoute (merentas laut), dan sandaran garis lurus.
     */
    suspend fun getRoadEstimate(
        myLat: Double,
        myLng: Double,
        targetLat: Double,
        targetLng: Double
    ): RoadRouteEstimate {
        if (!isValidCoordinate(myLat, myLng) || !isValidCoordinate(targetLat, targetLng)) {
            return RoadRouteEstimate(distanceMeters = 0f, durationSeconds = null, isRoadDistance = false)
        }

        val straight = computeStraightLine(myLat, myLng, targetLat, targetLng)
        if (straight.distanceMeters < 50f) {
            return straight.copy(isRoadDistance = true, durationSeconds = 60f)
        }

        // Bundarkan koordinat kepada ~110m (3 titik perpuluhan) untuk elak panggilan rangkaian berulang akibat GPS drift
        val cacheKey = String.format(
            Locale.US,
            "%.3f,%.3f->%.3f,%.3f",
            myLat,
            myLng,
            targetLat,
            targetLng
        )

        val nowElapsed = SystemClock.elapsedRealtime()
        routeCache[cacheKey]?.let { entry ->
            if ((nowElapsed - entry.cachedAtElapsedMs) < entry.ttlMs) {
                return entry.estimate
            }
        }

        // Jika pelayan OSRM sedang dalam tempoh backoff global (429 / luar talian berulang), terus pulang garis lurus
        if (nowElapsed < globalBackoffUntilElapsedMs) {
            return straight
        }

        // Gabungkan permintaan serentak bagi laluan sama supaya hanya 1 panggilan HTTP dibuat
        val newDeferred = CompletableDeferred<RoadRouteEstimate>()
        val existingDeferred = inFlightRequests.putIfAbsent(cacheKey, newDeferred)
        if (existingDeferred != null) {
            return existingDeferred.await()
        }

        return try {
            val result = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
                fetchFromOsrm(myLat, myLng, targetLat, targetLng, cacheKey, straight)
            } ?: run {
                recordGlobalFailure(forceImmediateBackoff = false)
                putCacheEntry(cacheKey, straight, SystemClock.elapsedRealtime(), FAILURE_COOLDOWN_MS)
                straight
            }
            newDeferred.complete(result)
            result
        } catch (e: CancellationException) {
            newDeferred.complete(straight)
            throw e
        } catch (t: Throwable) {
            newDeferred.complete(straight)
            throw t
        } finally {
            inFlightRequests.remove(cacheKey, newDeferred)
        }
    }

    private suspend fun fetchFromOsrm(
        myLat: Double,
        myLng: Double,
        targetLat: Double,
        targetLng: Double,
        cacheKey: String,
        straight: RoadRouteEstimate
    ): RoadRouteEstimate = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val urlStr = String.format(
                Locale.US,
                "https://router.project-osrm.org/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=false",
                myLng,
                myLat,
                targetLng,
                targetLat
            )
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3000
                readTimeout = 3000
                setRequestProperty("User-Agent", "KeluargaMY360-Android")
            }

            val code = conn.responseCode
            val nowElapsed = SystemClock.elapsedRealtime()
            if (code == HttpURLConnection.HTTP_OK) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val osrmCode = json.optString("code")
                if (osrmCode == "Ok") {
                    val routes = json.optJSONArray("routes")
                    if (routes != null && routes.length() > 0) {
                        val firstRoute = routes.getJSONObject(0)
                        val roadMeters = firstRoute.optDouble("distance", -1.0).toFloat()
                        val durationSec = firstRoute.optDouble("duration", -1.0).toFloat()
                        if (roadMeters.isFinite() && roadMeters >= 0f) {
                            val estimate = RoadRouteEstimate(
                                distanceMeters = roadMeters,
                                durationSeconds = if (durationSec.isFinite() && durationSec >= 0f) durationSec else null,
                                isRoadDistance = true
                            )
                            consecutiveFailures.set(0)
                            globalBackoffUntilElapsedMs = 0L
                            putCacheEntry(cacheKey, estimate, nowElapsed, SUCCESS_CACHE_TTL_MS)
                            return@withContext estimate
                        }
                    }
                } else if (osrmCode == "NoRoute" || osrmCode == "NoSegment") {
                    // Tiada sambungan jalan darat (cth: merentas laut) — simpan cache penuh 2 minit
                    consecutiveFailures.set(0)
                    putCacheEntry(cacheKey, straight, nowElapsed, SUCCESS_CACHE_TTL_MS)
                    return@withContext straight
                }
            } else if (code == HttpURLConnection.HTTP_BAD_REQUEST) {
                // Permintaan sah tetapi tiada laluan darat pada peta OSRM
                consecutiveFailures.set(0)
                putCacheEntry(cacheKey, straight, nowElapsed, SUCCESS_CACHE_TTL_MS)
                return@withContext straight
            } else if (code == 429 || code >= 500) {
                recordGlobalFailure(forceImmediateBackoff = (code == 429))
            }
            putCacheEntry(cacheKey, straight, nowElapsed, FAILURE_COOLDOWN_MS)
            straight
        } catch (e: CancellationException) {
            // Jangan kira pembatalan UI sebagai kegagalan pelayan atau cemarkan cache
            throw e
        } catch (_: Exception) {
            recordGlobalFailure(forceImmediateBackoff = false)
            putCacheEntry(cacheKey, straight, SystemClock.elapsedRealtime(), FAILURE_COOLDOWN_MS)
            straight
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun recordGlobalFailure(forceImmediateBackoff: Boolean) {
        val fails = consecutiveFailures.incrementAndGet()
        if (forceImmediateBackoff || fails >= 3) {
            val multiplier = when {
                fails >= 6 -> 6L
                fails >= 4 -> 3L
                else -> 1L
            }
            val backoffMs = (GLOBAL_BACKOFF_BASE_MS * multiplier).coerceAtMost(GLOBAL_BACKOFF_MAX_MS)
            globalBackoffUntilElapsedMs = SystemClock.elapsedRealtime() + backoffMs
        }
    }

    private fun putCacheEntry(
        key: String,
        estimate: RoadRouteEstimate,
        nowElapsedMs: Long,
        ttlMs: Long
    ) {
        if (routeCache.size >= MAX_CACHE_ENTRIES) {
            val iter = routeCache.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next().value
                if ((nowElapsedMs - entry.cachedAtElapsedMs) >= entry.ttlMs) {
                    iter.remove()
                }
            }
            // Buat salinan pasangan (key, timestamp) sebelum sortedBy bagi mengelak TimSort exception serentak
            if (routeCache.size >= MAX_CACHE_ENTRIES) {
                val evictCount = (MAX_CACHE_ENTRIES / 4).coerceAtLeast(1)
                routeCache.entries
                    .map { it.key to it.value.cachedAtElapsedMs }
                    .sortedBy { it.second }
                    .take(evictCount)
                    .forEach { routeCache.remove(it.first) }
            }
        }
        routeCache[key] = CacheEntry(estimate, nowElapsedMs, ttlMs)
    }
}
