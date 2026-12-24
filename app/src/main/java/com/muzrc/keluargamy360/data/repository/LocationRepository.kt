package com.muzrc.keluargamy360.data.repository

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.muzrc.keluargamy360.data.local.SecureStorage
import com.muzrc.keluargamy360.data.model.EncryptedHistoryPoint
import com.muzrc.keluargamy360.data.model.HistoryPoint
import com.muzrc.keluargamy360.data.model.UserLocation
import com.muzrc.keluargamy360.util.AppDiagnosticLogHelper
import com.muzrc.keluargamy360.util.CryptoHelper
import com.muzrc.keluargamy360.util.OfflineRouteQueueHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

class LocationRepository(
    private val secureStorage: SecureStorage,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance()
) {
    private var lastUserMetaUid: String? = null
    private var lastUserMetaBattery: Int = -1
    private var lastUserMetaCharging: Boolean? = null
    private var lastUserMetaUpdateMs: Long = 0L
    private var lastHistoryCleanupMs: Long = 0L

    private fun resolveSenderName(): String {
        return auth.currentUser?.displayName?.takeIf { it.isNotBlank() }
            ?: secureStorage.getCachedUserName()?.takeIf { it.isNotBlank() }
            ?: "Ahli Keluarga"
    }

    suspend fun uploadEncryptedLocation(
        latitude: Double,
        longitude: Double,
        speedKmh: Float,
        batteryLevel: Int,
        isCharging: Boolean,
        context: Context? = null
    ): Boolean {
        val uid = auth.currentUser?.uid ?: return false
        val familyId = secureStorage.getFamilyId() ?: return false
        val masterKey = secureStorage.getFamilyMasterKey() ?: return false
        if (!latitude.isFinite() || !longitude.isFinite()) return false

        val now = System.currentTimeMillis()
        val safeSpeedKmh = if (speedKmh.isFinite()) speedKmh.coerceIn(0f, 190f) else 0f

        val locationDoc = try {
            val rawPayload = "$latitude|$longitude|$safeSpeedKmh|$batteryLevel|$isCharging"
            val encrypted = CryptoHelper.encrypt(rawPayload, masterKey)
            UserLocation(
                uid = uid,
                encryptedPayload = encrypted.ciphertextBase64,
                iv = encrypted.ivBase64,
                updatedAt = now
            )
        } catch (e: Exception) {
            if (context != null) {
                AppDiagnosticLogHelper.logSyncIssue(
                    context = context,
                    operation = "Penyulitan Lokasi",
                    reason = e.message ?: "Kunci keluarga tidak sah"
                )
            }
            return false
        }

        val shouldUpdateUserMeta = lastUserMetaUid != uid ||
            lastUserMetaCharging != isCharging ||
            lastUserMetaBattery < 0 ||
            abs(batteryLevel - lastUserMetaBattery) >= USER_META_BATTERY_STEP ||
            (batteryLevel < 20 && batteryLevel != lastUserMetaBattery) ||
            (now - lastUserMetaUpdateMs) >= USER_META_UPDATE_INTERVAL_MS

        val liveUploaded = try {
            val completed = withTimeoutOrNull(LIVE_UPLOAD_TIMEOUT_MS) {
                db.collection("families").document(familyId)
                    .collection("locations").document(uid)
                    .set(locationDoc, SetOptions.merge())
                    .await()
                true
            }
            if (completed != true) {
                if (context != null) {
                    AppDiagnosticLogHelper.logSyncIssue(
                        context = context,
                        operation = "Lokasi Masa Nyata",
                        reason = "Tamat tempoh sambungan (8s)"
                    )
                }
                false
            } else {
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (context != null) {
                AppDiagnosticLogHelper.logSyncIssue(
                    context = context,
                    operation = "Lokasi Masa Nyata",
                    reason = e.message ?: "Ralat rangkaian Firestore"
                )
            }
            false
        }

        if (liveUploaded && shouldUpdateUserMeta) {
            // Kemas kini metadata pengguna secara berasingan dengan SetOptions.merge()
            // supaya kegagalan kecil metadata tidak menggagalkan muat naik lokasi utama
            try {
                val metaDone = withTimeoutOrNull(USER_META_TIMEOUT_MS) {
                    db.collection("users").document(uid)
                        .set(
                            mapOf(
                                "batteryLevel" to batteryLevel,
                                "isCharging" to isCharging,
                                "lastSeen" to now
                            ),
                            SetOptions.merge()
                        )
                        .await()
                    true
                }
                if (metaDone == true) {
                    lastUserMetaUid = uid
                    lastUserMetaBattery = batteryLevel
                    lastUserMetaCharging = isCharging
                    lastUserMetaUpdateMs = now
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        return liveUploaded
    }

    /**
     * Merakam titik laluan sejarah (disimpan sehingga 7 hari) menggunakan ID dokumen tetap
     * (${uid}_${recordedAtMs}) bagi menghapuskan duplikasi apabila cache Firestore dan
     * barisan luar talian menyegerak semula selepas rangkaian lemah.
     */
    suspend fun appendHistoryPoint(
        latitude: Double,
        longitude: Double,
        context: Context? = null,
        recordedAtMs: Long = System.currentTimeMillis()
    ): Boolean {
        val uid = auth.currentUser?.uid ?: return false
        val familyId = secureStorage.getFamilyId() ?: return false
        val masterKey = secureStorage.getFamilyMasterKey() ?: return false
        if (!latitude.isFinite() || !longitude.isFinite()) return false

        if (context != null && !OfflineRouteQueueHelper.isNetworkAvailable(context)) {
            OfflineRouteQueueHelper.enqueue(context, uid, familyId, latitude, longitude, recordedAtMs)
            AppDiagnosticLogHelper.logSyncIssue(
                context = context,
                operation = "Simpan Titik Laluan",
                reason = "Tiada liputan internet"
            )
            return false
        }

        val saved = try {
            val enc = CryptoHelper.encrypt("$latitude|$longitude", masterKey)
            val point = EncryptedHistoryPoint(
                uid = uid,
                encryptedCoords = enc.ciphertextBase64,
                iv = enc.ivBase64,
                timestamp = recordedAtMs
            )
            val docId = buildHistoryDocId(uid, recordedAtMs)
            val completed = withTimeoutOrNull(HISTORY_UPLOAD_TIMEOUT_MS) {
                db.collection("families").document(familyId)
                    .collection("history").document(docId)
                    .set(point, SetOptions.merge())
                    .await()
                true
            }
            if (completed == true) {
                true
            } else {
                if (context != null) {
                    OfflineRouteQueueHelper.enqueue(context, uid, familyId, latitude, longitude, recordedAtMs)
                    AppDiagnosticLogHelper.logSyncIssue(
                        context = context,
                        operation = "Simpan Titik Laluan",
                        reason = "Muat naik tamat tempoh (6s)"
                    )
                }
                false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (context != null) {
                OfflineRouteQueueHelper.enqueue(context, uid, familyId, latitude, longitude, recordedAtMs)
                AppDiagnosticLogHelper.logSyncIssue(
                    context = context,
                    operation = "Simpan Titik Laluan",
                    reason = e.message ?: "Ralat rangkaian Firestore"
                )
            }
            false
        }

        if (saved) {
            maybeCleanupOldHistory(familyId, System.currentTimeMillis(), context)
        }
        return saved
    }

    private suspend fun maybeCleanupOldHistory(
        familyId: String,
        now: Long,
        context: Context?
    ) {
        val prefs = context?.getSharedPreferences(REPO_PREFS_NAME, Context.MODE_PRIVATE)
        val prefKey = "last_history_cleanup_$familyId"
        val lastCleanup = maxOf(
            lastHistoryCleanupMs,
            prefs?.getLong(prefKey, 0L) ?: 0L
        )
        if (now - lastCleanup < HISTORY_CLEANUP_INTERVAL_MS) return

        try {
            val cutoff = now - SEVEN_DAYS_MS
            var completedAllBatches = true
            repeat(HISTORY_CLEANUP_MAX_BATCHES) {
                val deletedCount = withTimeoutOrNull(6_000L) {
                    val oldDocs = db.collection("families").document(familyId)
                        .collection("history")
                        .whereLessThan("timestamp", cutoff)
                        .limit(HISTORY_CLEANUP_BATCH_SIZE.toLong())
                        .get()
                        .await()

                    if (oldDocs.isEmpty) {
                        0
                    } else {
                        val batch = db.batch()
                        for (doc in oldDocs.documents) {
                            batch.delete(doc.reference)
                        }
                        batch.commit().await()
                        oldDocs.size()
                    }
                }
                if (deletedCount == null) {
                    completedAllBatches = false
                    return@repeat
                }
                if (deletedCount < HISTORY_CLEANUP_BATCH_SIZE) {
                    return@repeat
                }
            }
            if (completedAllBatches) {
                lastHistoryCleanupMs = now
                prefs?.edit()?.putLong(prefKey, now)?.apply()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /**
     * Memuat naik semula titik laluan tertunggak secara berkelompok (sehingga 4 kelompok x 50 titik)
     * menggunakan ID dokumen tetap (${uid}_${timestamp}) supaya tiada rekod berganda.
     */
    suspend fun flushOfflineRouteQueue(context: Context): Int {
        val uid = auth.currentUser?.uid ?: return 0
        val familyId = secureStorage.getFamilyId() ?: return 0
        val masterKey = secureStorage.getFamilyMasterKey() ?: return 0

        if (!OfflineRouteQueueHelper.isNetworkAvailable(context)) return 0

        var totalUploaded = 0
        val historyRef = db.collection("families").document(familyId).collection("history")

        repeat(OFFLINE_FLUSH_MAX_BATCHES) {
            if (!OfflineRouteQueueHelper.isNetworkAvailable(context)) return@repeat

            val pending = OfflineRouteQueueHelper.peekAll(context)
                .filter { it.uid == uid && it.familyId == familyId }
            if (pending.isEmpty()) return@repeat

            val batchSlice = pending.take(OFFLINE_FLUSH_BATCH_SIZE)
            val uploadedTimestamps = mutableSetOf<Long>()

            val batchSuccess = try {
                val batch = db.batch()
                for (item in batchSlice) {
                    val enc = CryptoHelper.encrypt("${item.latitude}|${item.longitude}", masterKey)
                    val point = EncryptedHistoryPoint(
                        uid = item.uid,
                        encryptedCoords = enc.ciphertextBase64,
                        iv = enc.ivBase64,
                        timestamp = item.timestamp
                    )
                    val docId = buildHistoryDocId(item.uid, item.timestamp)
                    batch.set(historyRef.document(docId), point, SetOptions.merge())
                    uploadedTimestamps.add(item.timestamp)
                }

                withTimeoutOrNull(BATCH_COMMIT_TIMEOUT_MS) {
                    batch.commit().await()
                    true
                } == true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppDiagnosticLogHelper.logSyncIssue(
                    context = context,
                    operation = "Batch Sync Luar Talian",
                    reason = e.message ?: "Gagal komit batch Firestore"
                )
                return totalUploaded
            }

            if (!batchSuccess) {
                AppDiagnosticLogHelper.logSyncIssue(
                    context = context,
                    operation = "Batch Sync Luar Talian",
                    reason = "Tamat tempoh komit batch Firestore (8s)"
                )
                return totalUploaded
            }

            OfflineRouteQueueHelper.removeUploadedTimestamps(context, uid, familyId, uploadedTimestamps)
            totalUploaded += uploadedTimestamps.size
            if (batchSlice.size < OFFLINE_FLUSH_BATCH_SIZE) return@repeat
        }

        if (totalUploaded > 0) {
            val remaining = OfflineRouteQueueHelper.peekAll(context)
                .count { it.uid == uid && it.familyId == familyId }
            AppDiagnosticLogHelper.logBatchSyncSuccess(context, totalUploaded, remaining)
        }
        return totalUploaded
    }

    /**
     * Mengambil sejarah laluan mengikut julat masa hari tertentu (startTimeMs..endTimeMs)
     * menggunakan indeks tunggal timestamp sahaja supaya menjimatkan kuota bacaan Firestore
     * dan bebas daripada ralat Composite Index.
     */
    suspend fun getHistoryForRange(
        targetUid: String,
        startTimeMs: Long,
        endTimeMs: Long,
        context: Context? = null
    ): List<HistoryPoint> {
        val familyId = secureStorage.getFamilyId() ?: return emptyList()
        val masterKey = secureStorage.getFamilyMasterKey() ?: return emptyList()

        val remotePoints = try {
            val snap = withTimeoutOrNull(8_000L) {
                db.collection("families").document(familyId)
                    .collection("history")
                    .whereGreaterThanOrEqualTo("timestamp", startTimeMs)
                    .whereLessThanOrEqualTo("timestamp", endTimeMs)
                    .get()
                    .await()
            } ?: return mergeLocalQueuedHistory(targetUid, familyId, startTimeMs, endTimeMs, context, emptyList())

            snap.documents.mapNotNull { doc ->
                val enc = doc.toObject(EncryptedHistoryPoint::class.java) ?: return@mapNotNull null
                val docUid = enc.uid.ifBlank { doc.getString("uid").orEmpty() }
                if (docUid != targetUid) return@mapNotNull null

                val plain = CryptoHelper.decrypt(enc.encryptedCoords, enc.iv, masterKey) ?: return@mapNotNull null
                val parts = plain.split("|")
                val lat = parts.getOrNull(0)?.toDoubleOrNull() ?: return@mapNotNull null
                val lng = parts.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
                HistoryPoint(lat, lng, enc.timestamp)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        return mergeLocalQueuedHistory(targetUid, familyId, startTimeMs, endTimeMs, context, remotePoints)
    }

    private fun mergeLocalQueuedHistory(
        targetUid: String,
        familyId: String,
        startTimeMs: Long,
        endTimeMs: Long,
        context: Context?,
        remotePoints: List<HistoryPoint>
    ): List<HistoryPoint> {
        val localQueuedPoints = if (context != null) {
            OfflineRouteQueueHelper.peekAll(context)
                .filter {
                    it.uid == targetUid &&
                        it.familyId == familyId &&
                        it.timestamp in startTimeMs..endTimeMs
                }
                .map { HistoryPoint(it.latitude, it.longitude, it.timestamp) }
        } else {
            emptyList()
        }

        return (remotePoints + localQueuedPoints)
            .distinctBy { it.timestamp }
            .sortedBy { it.timestamp }
    }

    suspend fun get24HourHistory(targetUid: String, context: Context? = null): List<HistoryPoint> {
        val now = System.currentTimeMillis()
        return getHistoryForRange(targetUid, now - 86_400_000L, now, context)
    }

    suspend fun postFamilyAlert(
        type: String,
        message: String,
        targetUid: String = ""
    ): Result<Unit> {
        val uid = auth.currentUser?.uid ?: return Result.failure(Exception("Tidak log masuk"))
        val familyId = secureStorage.getFamilyId() ?: return Result.failure(Exception("Tiada keluarga"))
        val senderName = resolveSenderName()

        return try {
            val alertData = mapOf(
                "type" to type,
                "senderId" to uid,
                "senderName" to senderName,
                "targetUid" to targetUid,
                "message" to message,
                "timestamp" to System.currentTimeMillis()
            )
            val sent = withTimeoutOrNull(ALERT_UPLOAD_TIMEOUT_MS) {
                db.collection("families").document(familyId)
                    .collection("alerts")
                    .add(alertData)
                    .await()
                true
            }
            if (sent == true) {
                Result.success(Unit)
            } else {
                Result.failure(Exception("Tamat tempoh sambungan semasa menghantar amaran"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun sendSosAlert(senderName: String, latitude: Double, longitude: Double): Result<Unit> {
        val uid = auth.currentUser?.uid ?: return Result.failure(Exception("Tidak log masuk"))
        val familyId = secureStorage.getFamilyId() ?: return Result.failure(Exception("Tiada keluarga"))
        val masterKey = secureStorage.getFamilyMasterKey() ?: return Result.failure(Exception("Kunci tiada"))
        val safeName = senderName.ifBlank { resolveSenderName() }

        return try {
            val encryptedCoords = CryptoHelper.encrypt("$latitude|$longitude", masterKey)
            val alertData = mapOf(
                "type" to "SOS",
                "senderId" to uid,
                "senderName" to safeName,
                "message" to "AMARAN SOS daripada $safeName! Sila semak lokasi beliau segera.",
                "encryptedCoords" to encryptedCoords.ciphertextBase64,
                "iv" to encryptedCoords.ivBase64,
                "timestamp" to System.currentTimeMillis()
            )
            val sent = withTimeoutOrNull(ALERT_UPLOAD_TIMEOUT_MS) {
                db.collection("families").document(familyId)
                    .collection("alerts")
                    .add(alertData)
                    .await()
                true
            }
            if (sent == true) {
                Result.success(Unit)
            } else {
                Result.failure(Exception("Tamat tempoh sambungan semasa menghantar SOS"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun sendSafeCheckIn(senderName: String, addressText: String): Result<Unit> {
        val safeName = senderName.ifBlank { resolveSenderName() }
        return postFamilyAlert(
            type = "CHECKIN",
            message = "$safeName telah daftar masuk selamat di $addressText."
        )
    }

    suspend fun sendRingRequest(targetUid: String, targetName: String): Result<Unit> {
        val senderName = resolveSenderName()
        return postFamilyAlert(
            type = "RING",
            targetUid = targetUid,
            message = "$senderName membunyikan penggera telefon $targetName."
        )
    }

    private fun buildHistoryDocId(uid: String, timestampMs: Long): String {
        val cleanUid = uid.replace(Regex("[^a-zA-Z0-9_-]"), "")
        return "${cleanUid}_$timestampMs"
    }

    companion object {
        private const val SEVEN_DAYS_MS = 7L * 86_400_000L
        private const val HISTORY_CLEANUP_INTERVAL_MS = 12L * 3_600_000L
        private const val HISTORY_CLEANUP_BATCH_SIZE = 150
        private const val HISTORY_CLEANUP_MAX_BATCHES = 4
        private const val OFFLINE_FLUSH_BATCH_SIZE = 50
        private const val OFFLINE_FLUSH_MAX_BATCHES = 4
        private const val LIVE_UPLOAD_TIMEOUT_MS = 8_000L
        private const val USER_META_TIMEOUT_MS = 5_000L
        private const val HISTORY_UPLOAD_TIMEOUT_MS = 6_000L
        private const val BATCH_COMMIT_TIMEOUT_MS = 8_000L
        private const val ALERT_UPLOAD_TIMEOUT_MS = 6_000L
        private const val USER_META_UPDATE_INTERVAL_MS = 300_000L
        private const val USER_META_BATTERY_STEP = 5
        private const val REPO_PREFS_NAME = "keluargamy360_repo_prefs"
    }
}
