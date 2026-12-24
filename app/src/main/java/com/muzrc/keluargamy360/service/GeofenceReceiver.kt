package com.muzrc.keluargamy360.service

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingEvent
import com.google.firebase.auth.FirebaseAuth
import com.muzrc.keluargamy360.MainActivity
import com.muzrc.keluargamy360.data.local.SecureStorage
import com.muzrc.keluargamy360.data.repository.LocationRepository
import com.muzrc.keluargamy360.util.AppDiagnosticLogHelper
import com.muzrc.keluargamy360.util.NotificationSoundHelper
import com.muzrc.keluargamy360.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class GeofenceReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val geofencingEvent = GeofencingEvent.fromIntent(intent) ?: return
        if (geofencingEvent.hasError()) return

        val transition = geofencingEvent.geofenceTransition
        if (transition != Geofence.GEOFENCE_TRANSITION_ENTER &&
            transition != Geofence.GEOFENCE_TRANSITION_EXIT
        ) return

        val triggeringGeofences = geofencingEvent.triggeringGeofences ?: return
        if (triggeringGeofences.isEmpty()) return

        val isEnter = transition == Geofence.GEOFENCE_TRANSITION_ENTER
        val requestIds = triggeringGeofences.mapNotNull { it.requestId?.takeIf { id -> id.isNotBlank() } }
        if (requestIds.isEmpty()) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()

        CoroutineScope(Dispatchers.IO).launch {
            try {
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

                val locationRepo = LocationRepository(secureStorage)
                val userName = FirebaseAuth.getInstance().currentUser?.displayName
                    ?.takeIf { it.isNotBlank() }
                    ?: secureStorage.getCachedUserName()?.takeIf { it.isNotBlank() }
                    ?: "Ahli Keluarga"
                val cooldownPrefs = appContext.getSharedPreferences("keluargamy360_geofence_cooldown", Context.MODE_PRIVATE)
                val statePrefs = appContext.getSharedPreferences("keluargamy360_zone_state", Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()

                val familyPlaces = secureStorage.getFamilyPlaces()
                val pendingFamilyAlerts = mutableListOf<String>()

                for (reqId in requestIds) {
                    val familyPlace = familyPlaces.find {
                        it.placeId == reqId || it.name == reqId
                    } ?: continue

                    val stateKey = "inside_${familyPlace.placeId}"
                    val hasState = statePrefs.contains(stateKey)
                    val wasInside = statePrefs.getBoolean(stateKey, false)

                    // Elak amaran berganda jika status zon tidak berubah (cth: siaran ulangan sistem)
                    if (hasState && wasInside == isEnter) continue

                    val eventKey = "${familyPlace.name}_$transition"
                    val lastTriggered = cooldownPrefs.getLong(eventKey, 0L)

                    // Penampan masa 10 minit (600,000 ms) untuk elak rekod berulang di sempadan zon
                    if (now - lastTriggered < 600_000L) {
                        statePrefs.edit().putBoolean(stateKey, isEnter).apply()
                        continue
                    }

                    cooldownPrefs.edit().putLong(eventKey, now).apply()
                    statePrefs.edit().putBoolean(stateKey, isEnter).apply()

                    val placeName = familyPlace.name
                    val localMsg = if (isEnter) {
                        "Anda telah tiba di zon selamat: $placeName."
                    } else {
                        "Anda telah keluar dari zon selamat: $placeName."
                    }
                    val familyMsg = if (isEnter) {
                        "[MASUK] $userName telah tiba di zon selamat: $placeName."
                    } else {
                        "[KELUAR] $userName telah keluar dari zon selamat: $placeName."
                    }

                    showGeofenceNotification(appContext, "Kemas Kini Zon: $placeName", localMsg)
                    pendingFamilyAlerts.add(familyMsg)
                }

                if (pendingFamilyAlerts.isNotEmpty()) {
                    // Had jumlah masa keseluruhan 7.5s supaya tidak pernah melepasi had ANR 10s goAsync()
                    val finishedAll = withTimeoutOrNull(7_500L) {
                        for (msg in pendingFamilyAlerts) {
                            val res = locationRepo.postFamilyAlert(type = "GEOFENCE", message = msg)
                            if (res.isFailure) {
                                AppDiagnosticLogHelper.logSyncIssue(
                                    context = appContext,
                                    operation = "Amaran Zon Selamat",
                                    reason = res.exceptionOrNull()?.message ?: "Gagal muat naik amaran zon"
                                )
                            }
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
                try {
                    pendingResult.finish()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun showGeofenceNotification(context: Context, title: String, body: String) {
        if (!PermissionHelper.hasNotificationPermission(context)) return

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            title.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val soundUri = NotificationSoundHelper.getGeofenceSoundUri(context)
        val builder = NotificationCompat.Builder(context, NotificationSoundHelper.getGeofenceChannelId(context))
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle(title)
            .setContentText(body)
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
            NotificationManagerCompat.from(context).notify(title.hashCode(), notification)
        } catch (_: SecurityException) {
        }
    }
}
