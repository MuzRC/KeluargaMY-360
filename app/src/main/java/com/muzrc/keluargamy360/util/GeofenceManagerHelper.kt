package com.muzrc.keluargamy360.util

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.muzrc.keluargamy360.data.model.SafePlace
import com.muzrc.keluargamy360.service.GeofenceReceiver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

object GeofenceManagerHelper {

    const val PREFS_COOLDOWN = "keluargamy360_geofence_cooldown"
    const val PREFS_ZONE_STATE = "keluargamy360_zone_state"
    const val MAX_GEOFENCES = 95

    private const val GEOFENCE_REQUEST_CODE = 3602

    private val mutex = Mutex()
    private val helperScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var lastRegisteredSignature: String? = null

    private fun buildPendingIntent(context: Context): PendingIntent? {
        return runCatching {
            val appContext = context.applicationContext
            val intent = Intent(appContext, GeofenceReceiver::class.java)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            PendingIntent.getBroadcast(appContext, GEOFENCE_REQUEST_CODE, intent, flags)
        }.getOrNull()
    }

    private fun resolveEffectiveId(place: SafePlace): String {
        return place.placeId.trim().ifBlank { place.name.trim() }
    }

    private fun filterValidPlaces(places: List<SafePlace>): List<SafePlace> {
        return places
            .filter { place ->
                val effectiveId = resolveEffectiveId(place)
                effectiveId.isNotBlank() &&
                    effectiveId.length <= 100 &&
                    place.name.trim().isNotBlank() &&
                    place.latitude.isFinite() &&
                    place.longitude.isFinite() &&
                    place.latitude in -90.0..90.0 &&
                    place.longitude in -180.0..180.0 &&
                    !(place.latitude == 0.0 && place.longitude == 0.0) &&
                    place.radiusMeters.isFinite() &&
                    place.radiusMeters >= 30f
            }
            .distinctBy { resolveEffectiveId(it) }
            .take(MAX_GEOFENCES)
    }

    private fun computeSignature(places: List<SafePlace>): String {
        return places
            .sortedBy { resolveEffectiveId(it) }
            .joinToString(";") { place ->
                val id = resolveEffectiveId(place)
                "$id|${place.latitude}|${place.longitude}|${place.radiusMeters}"
            }
    }

    private fun pruneDeletedZonePrefs(context: Context, activePlaces: List<SafePlace>) {
        runCatching {
            val activeKeys = buildSet {
                for (place in activePlaces) {
                    val id = place.placeId.trim()
                    val name = place.name.trim()
                    if (id.isNotBlank()) add(id)
                    if (name.isNotBlank()) add(name)
                }
            }

            val statePrefs = context.getSharedPreferences(PREFS_ZONE_STATE, Context.MODE_PRIVATE)
            val stateEditor = statePrefs.edit()
            var stateChanged = false
            for (key in statePrefs.all.keys) {
                if (key.startsWith("inside_")) {
                    val zoneKey = key.removePrefix("inside_")
                    if (zoneKey !in activeKeys) {
                        stateEditor.remove(key)
                        stateChanged = true
                    }
                }
            }
            if (stateChanged) stateEditor.apply()

            val cooldownPrefs = context.getSharedPreferences(PREFS_COOLDOWN, Context.MODE_PRIVATE)
            val cooldownEditor = cooldownPrefs.edit()
            var cooldownChanged = false
            for (key in cooldownPrefs.all.keys) {
                val sepIdx = key.lastIndexOf('_')
                if (sepIdx > 0) {
                    val zoneKey = key.substring(0, sepIdx)
                    if (zoneKey !in activeKeys) {
                        cooldownEditor.remove(key)
                        cooldownChanged = true
                    }
                }
            }
            if (cooldownChanged) cooldownEditor.apply()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun registerGeofencesSuspend(
        context: Context,
        places: List<SafePlace>,
        forceRefresh: Boolean = false,
        timeoutMs: Long = 5_000L
    ): Boolean {
        val appContext = context.applicationContext
        if (!PermissionHelper.hasFineLocation(appContext) ||
            !PermissionHelper.hasBackgroundLocation(appContext)
        ) {
            lastRegisteredSignature = null
            return false
        }

        return mutex.withLock {
            val validPlaces = filterValidPlaces(places)
            pruneDeletedZonePrefs(appContext, validPlaces)

            val signature = computeSignature(validPlaces)
            if (!forceRefresh && lastRegisteredSignature != null && lastRegisteredSignature == signature) {
                return@withLock true
            }

            val pendingIntent = buildPendingIntent(appContext) ?: run {
                lastRegisteredSignature = null
                return@withLock false
            }

            val client = runCatching {
                LocationServices.getGeofencingClient(appContext)
            }.getOrElse { err ->
                lastRegisteredSignature = null
                AppDiagnosticLogHelper.logServiceLifecycle(
                    context = appContext,
                    eventTitle = "GeofenceManager: Gagal Akses Play Services",
                    extraDetail = err.message ?: err.javaClass.simpleName
                )
                return@withLock false
            }

            try {
                withTimeoutOrNull(timeoutMs) {
                    runCatching { client.removeGeofences(pendingIntent).await() }
                }
            } catch (e: CancellationException) {
                throw e
            }

            if (validPlaces.isEmpty()) {
                lastRegisteredSignature = signature
                return@withLock true
            }

            val geofences = validPlaces.mapNotNull { place ->
                val reqId = resolveEffectiveId(place)
                runCatching {
                    Geofence.Builder()
                        .setRequestId(reqId)
                        .setCircularRegion(
                            place.latitude,
                            place.longitude,
                            place.radiusMeters.coerceIn(30f, 10_000f)
                        )
                        .setExpirationDuration(Geofence.NEVER_EXPIRE)
                        .setNotificationResponsiveness(15_000)
                        .setTransitionTypes(
                            Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT
                        )
                        .build()
                }.getOrNull()
            }

            if (geofences.isEmpty()) {
                lastRegisteredSignature = ""
                return@withLock true
            }

            val request = GeofencingRequest.Builder()
                .setInitialTrigger(0)
                .addGeofences(geofences)
                .build()

            try {
                val added = withTimeoutOrNull(timeoutMs) {
                    client.addGeofences(request, pendingIntent).await()
                    true
                }
                if (added == true) {
                    lastRegisteredSignature = signature
                    true
                } else {
                    lastRegisteredSignature = null
                    AppDiagnosticLogHelper.logServiceLifecycle(
                        context = appContext,
                        eventTitle = "GeofenceManager: Daftar Zon Tamat Tempoh",
                        extraDetail = "Jumlah zon: ${geofences.size} | Had masa: ${timeoutMs}ms"
                    )
                    false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRegisteredSignature = null
                AppDiagnosticLogHelper.logServiceLifecycle(
                    context = appContext,
                    eventTitle = "GeofenceManager: Gagal Daftar Zon",
                    extraDetail = e.message ?: e.javaClass.simpleName
                )
                false
            }
        }
    }

    fun registerGeofencesAsync(
        context: Context,
        places: List<SafePlace>,
        forceRefresh: Boolean = false
    ) {
        val appContext = context.applicationContext
        helperScope.launch {
            registerGeofencesSuspend(
                context = appContext,
                places = places,
                forceRefresh = forceRefresh
            )
        }
    }

    suspend fun clearGeofencesSuspend(
        context: Context,
        clearSavedState: Boolean = true,
        timeoutMs: Long = 4_000L
    ) {
        val appContext = context.applicationContext
        mutex.withLock {
            lastRegisteredSignature = null
            val pendingIntent = buildPendingIntent(appContext)
            if (pendingIntent != null) {
                try {
                    withTimeoutOrNull(timeoutMs) {
                        runCatching {
                            LocationServices.getGeofencingClient(appContext)
                                .removeGeofences(pendingIntent)
                                .await()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
            if (clearSavedState) {
                runCatching {
                    appContext.getSharedPreferences(PREFS_ZONE_STATE, Context.MODE_PRIVATE)
                        .edit().clear().commit()
                    appContext.getSharedPreferences(PREFS_COOLDOWN, Context.MODE_PRIVATE)
                        .edit().clear().commit()
                }
            }
        }
    }

    fun clearGeofencesAsync(
        context: Context,
        clearSavedState: Boolean = true
    ) {
        val appContext = context.applicationContext
        lastRegisteredSignature = null
        helperScope.launch {
            clearGeofencesSuspend(
                context = appContext,
                clearSavedState = clearSavedState
            )
        }
    }
}
