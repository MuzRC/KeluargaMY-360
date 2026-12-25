package com.muzrc.keluargamy360.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.muzrc.keluargamy360.data.local.SecureStorage
import com.muzrc.keluargamy360.util.ApkUpdateInstaller
import com.muzrc.keluargamy360.util.AppDiagnosticLogHelper
import com.muzrc.keluargamy360.util.GeofenceManagerHelper
import com.muzrc.keluargamy360.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val validActions = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON"
        )
        if (action !in validActions) return

        val appContext = context.applicationContext
        val triggerLabel = when (action) {
            Intent.ACTION_MY_PACKAGE_REPLACED -> "Selepas Kemas Kini APK"
            Intent.ACTION_BOOT_COMPLETED -> "Telefon Dihidupkan Semula (Boot)"
            else -> "QuickBoot PowerOn"
        }

        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                // Bersihkan fail APK kemas kini lama & notifikasi sebaik kemas kini selesai dipasang
                if (action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                    runCatching {
                        ApkUpdateInstaller.syncPendingDownload(
                            context = appContext,
                            autoLaunchIfReady = false,
                            isForegroundContext = false
                        )
                    }
                }

                val secureStorage = try {
                    SecureStorage(appContext)
                } catch (e: Exception) {
                    AppDiagnosticLogHelper.logServiceLifecycle(
                        context = appContext,
                        eventTitle = "BootReceiver: Storan Terkunci Belum Bersedia",
                        extraDetail = "Pencetus: $triggerLabel | Ralat: ${e.message ?: e.javaClass.simpleName}"
                    )
                    return@launch
                }

                val hasFamilyId = !secureStorage.getFamilyId().isNullOrBlank()
                val hasMasterKey = !secureStorage.getFamilyMasterKey().isNullOrBlank()
                val hasSession = hasFamilyId && hasMasterKey
                val isTrackingOn = secureStorage.isTrackingEnabled()
                val hasLocationPerm = PermissionHelper.hasFineLocation(appContext)
                val hasBackgroundLocationPerm = PermissionHelper.hasBackgroundLocation(appContext)

                if (hasSession && isTrackingOn && hasLocationPerm && hasBackgroundLocationPerm) {
                    AppDiagnosticLogHelper.logServiceLifecycle(
                        context = appContext,
                        eventTitle = "BootReceiver: Menghidupkan Semula Servis GPS",
                        extraDetail = "Pencetus: $triggerLabel"
                    )
                    try {
                        LocationTrackingService.start(appContext)
                    } catch (e: Exception) {
                        AppDiagnosticLogHelper.logServiceLifecycle(
                            context = appContext,
                            eventTitle = "BootReceiver: Gagal Memulakan Servis",
                            extraDetail = "Ralat: ${e.message ?: "Sekatan latar belakang OEM"}"
                        )
                    }

                    // Daftar semula semua zon selamat daripada cache secara berasingan supaya kekal aktif
                    // walaupun ROM OEM menyekat Foreground Service semasa boot
                    try {
                        val cachedPlaces = secureStorage.getFamilyPlaces()
                        if (cachedPlaces.isNotEmpty()) {
                            val registered = GeofenceManagerHelper.registerGeofencesSuspend(
                                context = appContext,
                                places = cachedPlaces,
                                forceRefresh = true,
                                timeoutMs = 4_000L
                            )
                            AppDiagnosticLogHelper.logServiceLifecycle(
                                context = appContext,
                                eventTitle = if (registered) {
                                    "BootReceiver: Geofence Didaftar Semula (${cachedPlaces.size} zon)"
                                } else {
                                    "BootReceiver: Gagal Daftar Semula Geofence"
                                },
                                extraDetail = "Pencetus: $triggerLabel"
                            )
                        }
                    } catch (e: Exception) {
                        AppDiagnosticLogHelper.logServiceLifecycle(
                            context = appContext,
                            eventTitle = "BootReceiver: Ralat Pendaftaran Geofence",
                            extraDetail = e.message ?: e.javaClass.simpleName
                        )
                    }
                } else {
                    if (!hasSession || !isTrackingOn) {
                        runCatching {
                            GeofenceManagerHelper.clearGeofencesSuspend(
                                context = appContext,
                                clearSavedState = !hasSession,
                                timeoutMs = 3_000L
                            )
                        }
                    }
                    AppDiagnosticLogHelper.logServiceLifecycle(
                        context = appContext,
                        eventTitle = "BootReceiver: Servis Tidak Dimulakan",
                        extraDetail = "Pencetus: $triggerLabel | Sesi: $hasSession (Kunci: $hasMasterKey) | Tracking: $isTrackingOn | FineGPS: $hasLocationPerm | BgGPS: $hasBackgroundLocationPerm"
                    )
                }
            } finally {
                runCatching { pendingResult?.finish() }
            }
        }
    }
}
