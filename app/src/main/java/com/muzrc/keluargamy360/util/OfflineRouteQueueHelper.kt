package com.muzrc.keluargamy360.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class QueuedRoutePoint(
    val uid: String,
    val familyId: String,
    val latitude: Double,
    val longitude: Double,
    val timestamp: Long
)

object OfflineRouteQueueHelper {

    private const val QUEUE_FILE_NAME = "offline_route_queue.json"
    private const val MAX_QUEUE_POINTS = 1500
    private const val MAX_AGE_MS = 7L * 86_400_000L // 7 hari
    private val lock = Any()

    // Cache memori supaya semakan peekAll() tidak baca & tulis cakera berulang kali
    private var cachedItems: MutableList<QueuedRoutePoint>? = null

    fun isNetworkAvailable(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!hasInternet) return false

            val notSuspended = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
            } else {
                true
            }
            if (!notSuspended) return false

            // Sesetengah peranti Android menggugurkan flag VALIDATED apabila VPN aktif
            val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            isVpn || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    fun enqueue(
        context: Context,
        uid: String,
        familyId: String,
        latitude: Double,
        longitude: Double,
        timestamp: Long
    ) {
        if (uid.isBlank() || familyId.isBlank() || !latitude.isFinite() || !longitude.isFinite()) return
        synchronized(lock) {
            try {
                val cutoff = System.currentTimeMillis() - MAX_AGE_MS
                val (items, _) = loadValidItemsLocked(context, cutoff)

                // Elak duplikasi cap masa yang sama bagi ahli & keluarga yang sama
                if (items.any { it.timestamp == timestamp && it.uid == uid && it.familyId == familyId }) return

                items.add(
                    QueuedRoutePoint(
                        uid = uid,
                        familyId = familyId,
                        latitude = latitude,
                        longitude = longitude,
                        timestamp = timestamp
                    )
                )

                val trimmed = if (items.size > MAX_QUEUE_POINTS) {
                    items.takeLast(MAX_QUEUE_POINTS).toMutableList()
                } else {
                    items
                }
                cachedItems = trimmed
                saveItemsLocked(context, trimmed)
            } catch (_: Exception) {
            }
        }
    }

    fun peekAll(context: Context): List<QueuedRoutePoint> {
        synchronized(lock) {
            return try {
                val cutoff = System.currentTimeMillis() - MAX_AGE_MS
                val (valid, didPruneExpired) = loadValidItemsLocked(context, cutoff)
                // Hanya tulis semula ke cakera jika benar-benar ada titik luput (> 7 hari) dibuang
                if (didPruneExpired) {
                    saveItemsLocked(context, valid)
                }
                valid.toList()
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    fun removeUploadedTimestamps(context: Context, uploadedTimestamps: Set<Long>) {
        if (uploadedTimestamps.isEmpty()) return
        synchronized(lock) {
            try {
                val cutoff = System.currentTimeMillis() - MAX_AGE_MS
                val (current, didPruneExpired) = loadValidItemsLocked(context, cutoff)
                val beforeSize = current.size
                val remaining = current.filterNot { it.timestamp in uploadedTimestamps }.toMutableList()
                if (didPruneExpired || remaining.size != beforeSize) {
                    cachedItems = remaining
                    saveItemsLocked(context, remaining)
                }
            } catch (_: Exception) {
            }
        }
    }

    fun removeUploadedTimestamps(
        context: Context,
        uid: String,
        familyId: String,
        uploadedTimestamps: Set<Long>
    ) {
        if (uploadedTimestamps.isEmpty()) return
        synchronized(lock) {
            try {
                val cutoff = System.currentTimeMillis() - MAX_AGE_MS
                val (current, didPruneExpired) = loadValidItemsLocked(context, cutoff)
                val beforeSize = current.size
                val remaining = current.filterNot {
                    it.uid == uid && it.familyId == familyId && it.timestamp in uploadedTimestamps
                }.toMutableList()
                if (didPruneExpired || remaining.size != beforeSize) {
                    cachedItems = remaining
                    saveItemsLocked(context, remaining)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun loadValidItemsLocked(
        context: Context,
        cutoffMs: Long
    ): Pair<MutableList<QueuedRoutePoint>, Boolean> {
        val loaded = cachedItems ?: readFromDiskLocked(context).also { cachedItems = it }
        val beforeSize = loaded.size
        if (beforeSize == 0) return loaded to false

        val valid = loaded.filter { it.timestamp >= cutoffMs }.toMutableList()
        val didPrune = valid.size != beforeSize
        if (didPrune) {
            cachedItems = valid
        }
        return valid to didPrune
    }

    private fun readFromDiskLocked(context: Context): MutableList<QueuedRoutePoint> {
        val file = File(context.filesDir, QUEUE_FILE_NAME)
        if (!file.exists()) return mutableListOf()

        return try {
            val raw = file.readText()
            if (raw.isBlank()) return mutableListOf()

            val arr = JSONArray(raw)
            val result = mutableListOf<QueuedRoutePoint>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val ts = obj.optLong("timestamp", 0L)
                val uid = obj.optString("uid", "")
                val familyId = obj.optString("familyId", "")
                val lat = obj.optDouble("latitude", Double.NaN)
                val lng = obj.optDouble("longitude", Double.NaN)
                if (uid.isNotBlank() && familyId.isNotBlank() && lat.isFinite() && lng.isFinite()) {
                    result.add(QueuedRoutePoint(uid, familyId, lat, lng, ts))
                }
            }
            result
        } catch (_: Exception) {
            // Pemulihan automatik: padam fail JSON rosak supaya barisan luar talian tidak mati kekal
            runCatching { file.delete() }
            runCatching { File(context.filesDir, "$QUEUE_FILE_NAME.tmp").delete() }
            mutableListOf()
        }
    }

    private fun saveItemsLocked(context: Context, items: List<QueuedRoutePoint>) {
        val dir = context.filesDir
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, QUEUE_FILE_NAME)
        val tmpFile = File(dir, "$QUEUE_FILE_NAME.tmp")

        if (items.isEmpty()) {
            if (file.exists()) file.delete()
            if (tmpFile.exists()) tmpFile.delete()
            return
        }

        val arr = JSONArray()
        for (item in items) {
            arr.put(
                JSONObject().apply {
                    put("uid", item.uid)
                    put("familyId", item.familyId)
                    put("latitude", item.latitude)
                    put("longitude", item.longitude)
                    put("timestamp", item.timestamp)
                }
            )
        }

        val serialized = arr.toString()
        // Penulisan atomik melalui fail sementara supaya tidak rosak jika aplikasi terhenti tiba-tiba
        tmpFile.writeText(serialized)
        val moved = try {
            Files.move(
                tmpFile.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
            true
        } catch (_: Exception) {
            try {
                Files.move(tmpFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: Exception) {
                tmpFile.renameTo(file)
            }
        }
        if (!moved) {
            file.writeText(serialized)
            runCatching { tmpFile.delete() }
        }
    }
}
