package com.muzrc.keluargamy360.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent
import com.google.firebase.auth.FirebaseAuth
import com.muzrc.keluargamy360.MainActivity
import com.muzrc.keluargamy360.data.local.SecureStorage
import com.muzrc.keluargamy360.data.repository.LocationRepository
import com.muzrc.keluargamy360.util.AppDiagnosticLogHelper
import com.muzrc.keluargamy360.util.GeofenceManagerHelper
import com.muzrc.keluargamy360.util.NotificationSoundHelper
import com.muzrc.keluargamy360.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

class GeofenceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val geofencingEvent = GeofencingEvent.fromIntent(intent) ?: return
        val appContext = context.applicationContext

        if (geofencingEvent.hasError()) {
            val errorCode = geofencingEvent.errorCode
            val errorLabel = runCatching {
                GeofenceStatusCodes.getStatusCodeString(errorCode)
            }.getOrDefault("CODE_$errorCode")
            val pendingResult = goAsync()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    AppDiagnosticLogHelper.logServiceLifecycle(
                        context = appContext,
                        eventTitle = "GeofenceReceiver: Ralat Peristiwa Sistem",
                        extraDetail = "Kod: $errorCode ($errorLabel)"
                    )
                } finally {
                    runCatching { pendingResult?.finish() }
                }
            }
            return
        }

        val transition = geofencingEvent.geofenceTransition
        if (transition != Geofence.GEOFENCE_TRANSITION_ENTER &&
            transition != Geofence.GEOFENCE_TRANSITION_EXIT
        ) return

        val triggeringGeofences = geofencingEvent.triggeringGeofences ?: return
        if (triggeringGeofences.isEmpty()) return

        if (FirebaseAuth.getInstance().currentUser == null) return

        val isEnter = transition == Geofence.GEOFENCE_TRANSITION_ENTER
        val requestIds = triggeringGeofences
            .mapNotNull { it.requestId?.trim()?.takeIf { id -> id.isNotBlank() } }
            .distinct()
        if (requestIds.isEmpty()) return

        val pendingResult = goAsync()

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                if (FirebaseAuth.getInstance().currentUser == null) return@launch

                val secureStorage = try {
                    SecureStorage(appContext)
                } catch (e: Exception) {
                    AppDiagnosticLogHelper.logServiceLifecycle(
                        context = appContext,
                        eventTitle = "GeofenceReceiver: Gagal Akses Storan Selamat",
                        extraDetail = e.message ?: e.javaClass.simpleName
                    )
                    return@launch
                }

                val hasSession = !secureStorage.getFamilyId().isNullOrBlank() &&
                    !secureStorage.getFamilyMasterKey().isNullOrBlank()
                if (!hasSession || !secureStorage.isTrackingEnabled()) {
                    return@launch
                }

                val locationRepo = LocationRepository(secureStorage)
                val userName = secureStorage.getCachedUserName()?.takeIf { it.isNotBlank() }
                    ?: FirebaseAuth.getInstance().currentUser?.displayName?.takeIf { it.isNotBlank() }
                    ?: "Ahli Keluarga"

                val cooldownPrefs = appContext.getSharedPreferences(
                    GeofenceManagerHelper.PREFS_COOLDOWN,
                    Context.MODE_PRIVATE
                )
                val statePrefs = appContext.getSharedPreferences(
                    GeofenceManagerHelper.PREFS_ZONE_STATE,
                    Context.MODE_PRIVATE
                )
                val now = System.currentTimeMillis()

                val familyPlaces = secureStorage.getFamilyPlaces()
                val pendingFamilyAlerts = mutableListOf<String>()

                synchronized(eventLock) {
                    for (reqId in requestIds) {
                        val familyPlace = familyPlaces.find { it.placeId.isNotBlank() && it.placeId == reqId }
                            ?: familyPlaces.find { it.name == reqId }
                            ?: continue

                        val placeKey = familyPlace.placeId.trim().ifBlank { familyPlace.name.trim() }
                        if (placeKey.isBlank()) continue

                        val stateKey = "inside_$placeKey"
                        val hasState = statePrefs.contains(stateKey)
                        val wasInside = statePrefs.getBoolean(stateKey, false)

                        // Elak amaran berganda jika status zon tidak berubah (cth: siaran ulangan sistem)
                        if (hasState && wasInside == isEnter) continue

                        val eventKey = "${placeKey}_$transition"
                        val lastTriggered = cooldownPrefs.getLong(eventKey, 0L)

                        // Penampan masa 10 minit per arah (ENTER/EXIT) dengan pelindung jam NTP berundur
                        if (lastTriggered in 1L..now && (now - lastTriggered) < COOLDOWN_MS) {
                            statePrefs.edit().putBoolean(stateKey, isEnter).commit()
                            continue
                        }

                        cooldownPrefs.edit().putLong(eventKey, now).commit()
                        statePrefs.edit().putBoolean(stateKey, isEnter).commit()

                        val placeName = familyPlace.name.trim().ifBlank { "Zon Selamat" }.take(60)
                        val localMsg = if (isEnter) {
                            "Anda telah tiba di zon selamat: $placeName."
                        } else {
                            "Anda telah keluar dari zon selamat: $placeName."
                        }
                        val familyMsg = if (isEnter) {
                            "[MASUK] $userName telah tiba di zon selamat: $placeName."
                        } else {
                            "[KELUAR] $userName telah keluar dari zon selamat: $placeName."
                        }.take(480)

                        val notificationId = buildNotificationId(placeKey)
                        showGeofenceNotification(
                            context = appContext,
                            notificationId = notificationId,
                            title = "Kemas Kini Zon: $placeName",
                            body = localMsg
                        )
                        pendingFamilyAlerts.add(familyMsg)
                    }
                }

                if (pendingFamilyAlerts.isNotEmpty()) {
                    // Hantar selari dengan had keseluruhan 7.5s supaya tidak melepasi had ANR 10s goAsync()
                    val finishedAll = withTimeoutOrNull(7_500L) {
                        supervisorScope {
                            pendingFamilyAlerts.map { msg ->
                                async {
                                    val res = locationRepo.postFamilyAlert(type = "GEOFENCE", message = msg)
                                    if (res.isFailure) {
                                        AppDiagnosticLogHelper.logSyncIssue(
                                            context = appContext,
                                            operation = "Amaran Zon Selamat",
                                            reason = res.exceptionOrNull()?.message ?: "Gagal muat naik amaran zon"
                                        )
                                    }
                                }
                            }.awaitAll()
                        }
                        true
                    }
                    if (finishedAll == null) {
                        AppDiagnosticLogHelper.logSyncIssue(
                            context = appContext,
                            operation = "Amaran Zon Selamat",
                            reason = "Tamat tempoh (7.5s) semasa menghantar makluman zon"
                        )
                    }
                }
            } finally {
                runCatching { pendingResult?.finish() }
            }
        }
    }

    private fun buildNotificationId(placeKey: String): Int {
        return NOTIFICATION_ID_BASE + ((placeKey.hashCode() and 0x7FFFFFFF) % NOTIFICATION_ID_RANGE)
    }

    private fun showGeofenceNotification(
        context: Context,
        notificationId: Int,
        title: String,
        body: String
    ) {
        if (!PermissionHelper.hasNotificationPermission(context)) return

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val soundUri = NotificationSoundHelper.getGeofenceSoundUri(context)
        val builder = NotificationCompat.Builder(context, NotificationSoundHelper.getGeofenceChannelId(context))
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(if (soundUri != null) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)

        if (soundUri != null) {
            builder.setSound(soundUri)
        } else {
            builder.setSilent(true)
        }
        val notification = builder.build()

        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (_: SecurityException) {
        }
    }

    companion object {
        private const val COOLDOWN_MS = 600_000L
        private const val NOTIFICATION_ID_BASE = 15_000
        private const val NOTIFICATION_ID_RANGE = 4_000
        private val eventLock = Any()
    }
}
