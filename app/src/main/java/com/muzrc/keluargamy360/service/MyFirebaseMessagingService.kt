package com.muzrc.keluargamy360.service

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.muzrc.keluargamy360.KeluargaApp
import com.muzrc.keluargamy360.MainActivity
import com.muzrc.keluargamy360.data.local.SecureStorage
import com.muzrc.keluargamy360.util.DeviceRingerHelper
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class MyFirebaseMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val cleanToken = token.trim()
        if (cleanToken.isEmpty()) return

        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        saveTokenToFirestore(uid, cleanToken)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)

        // Jangan proses amaran keluarga jika pengguna sudah log keluar
        val currentUid = FirebaseAuth.getInstance().currentUser?.uid ?: return

        val data = message.data
        val senderId = (data["senderId"] ?: data["senderUid"])?.trim()
        if (!senderId.isNullOrEmpty() && senderId == currentUid) {
            return
        }

        // Tapis kumpulan berbeza secara selamat (balut runCatching untuk kes Direct Boot / Keystore)
        val messageFamilyId = data["familyId"]?.trim()
        if (!messageFamilyId.isNullOrEmpty()) {
            val localFamilyId = runCatching {
                SecureStorage(applicationContext).getFamilyId()?.trim()
            }.getOrNull()
            if (!localFamilyId.isNullOrEmpty() && localFamilyId != messageFamilyId) {
                return
            }
        }

        val type = data["type"]?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val isRingDevice = type == TYPE_RING_DEVICE
        val isRoutineAlert = type in ROUTINE_ALERT_TYPES
        val shouldAttemptRinging = isRingDevice || type == TYPE_SOS || type == TYPE_CRASH

        // 1. Bunyikan deringan kecemasan SEBELUM semakan kebenaran notifikasi supaya telefon hilang/SOS
        //    tetap berbunyi walaupun notifikasi ditutup pengguna.
        var didTriggerRinging = false
        if (shouldAttemptRinging && !isAlertTimestampStale(data["timestamp"], isRingDevice)) {
            DeviceRingerHelper.ringLoudlyFor15Seconds(applicationContext)
            didTriggerRinging = true
        }

        // 2. Semak kebenaran POST_NOTIFICATIONS hanya bermula Android 13 (API 33+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val title = message.notification?.title?.takeIf { it.isNotBlank() }
            ?: data["title"]?.takeIf { it.isNotBlank() }
            ?: defaultTitleForType(type)

        val body = message.notification?.body?.takeIf { it.isNotBlank() }
            ?: data["body"]?.takeIf { it.isNotBlank() }
            ?: data["message"]?.takeIf { it.isNotBlank() }
            ?: defaultBodyForType(type)

        val notificationId = if (isRingDevice) RING_NOTIFICATION_ID else nextAlertNotificationId()
        val channelId = if (isRoutineAlert) {
            KeluargaApp.CHANNEL_GEOFENCE_ID
        } else {
            KeluargaApp.CHANNEL_SOS_ID
        }

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_ALERT_TYPE, type)
            if (!messageFamilyId.isNullOrEmpty()) {
                putExtra(EXTRA_FAMILY_ID, messageFamilyId)
            }
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(
                if (isRoutineAlert) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_MAX
            )
            .setCategory(
                if (isRoutineAlert) NotificationCompat.CATEGORY_STATUS else NotificationCompat.CATEGORY_ALARM
            )
            .setAutoCancel(true)
            .setContentIntent(contentPendingIntent)

        if (didTriggerRinging) {
            val stopIntent = Intent(this, StopRingingReceiver::class.java).apply {
                action = StopRingingReceiver.ACTION_STOP_RINGING
                putExtra(StopRingingReceiver.EXTRA_NOTIFICATION_ID, notificationId)
            }
            val stopPendingIntent = PendingIntent.getBroadcast(
                this,
                notificationId,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder
                // Senyapkan bunyi saluran notifikasi agar tidak bertindih gema atas deringan penggera penuh
                .setSilent(true)
                .setDeleteIntent(stopPendingIntent)
                .addAction(
                    android.R.drawable.ic_media_pause,
                    "Hentikan Deringan",
                    stopPendingIntent
                )
        }

        runCatching {
            NotificationManagerCompat.from(this).notify(notificationId, builder.build())
        }
    }

    private fun isAlertTimestampStale(rawTimestamp: String?, isRingDevice: Boolean): Boolean {
        val parsed = rawTimestamp?.trim()?.toLongOrNull() ?: return false
        if (parsed <= 0L) return false
        // Normalisasi cap masa saat Unix (10 digit) kepada milisaat (13 digit)
        val timestampMs = if (parsed < 1_000_000_000_000L) parsed * 1000L else parsed
        val ageMs = System.currentTimeMillis() - timestampMs
        val maxAllowedAgeMs = if (isRingDevice) RING_STALE_LIMIT_MS else SOS_STALE_LIMIT_MS
        return ageMs > maxAllowedAgeMs
    }

    private fun defaultTitleForType(type: String): String {
        return when (type) {
            TYPE_RING_DEVICE -> "Panggilan Dering Peranti"
            TYPE_SOS -> "AMARAN KECEMASAN SOS!"
            TYPE_CRASH -> "Amaran Kemalangan Dikesan!"
            "GEOFENCE", "ZONE" -> "Notifikasi Zon Selamat"
            "BATTERY" -> "Amaran Bateri Rendah"
            "SPEED" -> "Amaran Had Laju"
            "STOP" -> "Amaran Berhenti Lama"
            else -> "Amaran KeluargaMY360"
        }
    }

    private fun defaultBodyForType(type: String): String {
        return when (type) {
            TYPE_RING_DEVICE -> "Ahli keluarga sedang menderingkan telefon anda."
            TYPE_SOS, TYPE_CRASH -> "Ahli keluarga memerlukan bantuan segera! Sila semak lokasi sekarang."
            else -> "Sila semak lokasi keluarga anda segera."
        }
    }

    companion object {
        private const val TYPE_RING_DEVICE = "RING_DEVICE"
        private const val TYPE_SOS = "SOS"
        private const val TYPE_CRASH = "CRASH"

        private val ROUTINE_ALERT_TYPES = setOf("GEOFENCE", "ZONE", "BATTERY", "SPEED", "STOP")

        private const val EXTRA_ALERT_TYPE = "extra_alert_type"
        private const val EXTRA_FAMILY_ID = "extra_family_id"

        private const val RING_NOTIFICATION_ID = 19401
        private const val MIN_ALERT_NOTIFICATION_ID = 20000
        private const val MAX_ALERT_NOTIFICATION_ID = 69999

        private const val RING_STALE_LIMIT_MS = 5 * 60_000L
        private const val SOS_STALE_LIMIT_MS = 30 * 60_000L

        private val alertNotificationCounter = AtomicInteger(MIN_ALERT_NOTIFICATION_ID)
        private val tokenSyncLock = Any()

        @Volatile
        private var lastSyncedUid: String? = null

        @Volatile
        private var lastSyncedToken: String? = null

        private fun nextAlertNotificationId(): Int {
            return alertNotificationCounter.getAndUpdate { current ->
                if (current >= MAX_ALERT_NOTIFICATION_ID) MIN_ALERT_NOTIFICATION_ID else current + 1
            }
        }

        fun clearLocalTokenCache() {
            synchronized(tokenSyncLock) {
                lastSyncedUid = null
                lastSyncedToken = null
            }
        }

        /**
         * Menyelaraskan token FCM semasa pengguna yang telah log masuk ke Firestore secara selamat.
         * Kalis peranti tanpa Google Play Services dan kalis perlumbaan log keluar.
         */
        fun syncCurrentToken() {
            val requestedUid = FirebaseAuth.getInstance().currentUser?.uid ?: return
            runCatching {
                FirebaseMessaging.getInstance().token.addOnSuccessListener { rawToken ->
                    val cleanToken = rawToken?.trim().orEmpty()
                    if (cleanToken.isEmpty()) return@addOnSuccessListener
                    // Sahkan pengguna masih akaun yang sama (tidak sempat log keluar semasa token ditarik)
                    if (FirebaseAuth.getInstance().currentUser?.uid != requestedUid) {
                        return@addOnSuccessListener
                    }
                    saveTokenToFirestore(requestedUid, cleanToken)
                }
            }
        }

        private fun saveTokenToFirestore(uid: String, token: String) {
            synchronized(tokenSyncLock) {
                if (lastSyncedUid == uid && lastSyncedToken == token) {
                    return
                }
            }
            // Sertakan "uid" + SetOptions.merge() supaya patuh penuh peraturan Firestore Fasa 3
            FirebaseFirestore.getInstance()
                .collection("users")
                .document(uid)
                .set(
                    mapOf(
                        "uid" to uid,
                        "fcmToken" to token
                    ),
                    SetOptions.merge()
                )
                .addOnSuccessListener {
                    // Simpan dalam cache hanya selepas pelayan mengesahkan penulisan berjaya
                    if (FirebaseAuth.getInstance().currentUser?.uid == uid) {
                        synchronized(tokenSyncLock) {
                            lastSyncedUid = uid
                            lastSyncedToken = token
                        }
                    }
                }
        }
    }
}
