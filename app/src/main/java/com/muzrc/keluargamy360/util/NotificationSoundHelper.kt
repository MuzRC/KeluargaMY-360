package com.muzrc.keluargamy360.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.provider.Settings
import com.muzrc.keluargamy360.R

object NotificationSoundHelper {

    const val CHANNEL_UPDATE_ID = "keluargamy360_update"
    const val CHANNEL_SAFETY_ALERT_ID = "keluargamy360_safety_alerts"

    private const val PREFS_NAME = "keluargamy360_notif_sound_prefs"
    private const val KEY_GEOFENCE_URI = "geofence_sound_uri"
    private const val KEY_GEOFENCE_LABEL = "geofence_sound_label"
    private const val KEY_GEOFENCE_VERSION = "geofence_channel_version"

    private const val KEY_SOS_URI = "sos_sound_uri"
    private const val KEY_SOS_LABEL = "sos_sound_label"
    private const val KEY_SOS_VERSION = "sos_channel_version"

    private const val SENTINEL_SILENT = "__SILENT__"

    fun getGeofenceChannelId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ver = prefs.getInt(KEY_GEOFENCE_VERSION, 0)
        return if (ver == 0) "keluargamy360_geofence" else "keluargamy360_geofence_v$ver"
    }

    fun getSosChannelId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val ver = prefs.getInt(KEY_SOS_VERSION, 0)
        return if (ver == 0) "keluargamy360_sos" else "keluargamy360_sos_v$ver"
    }

    fun getGeofenceSoundUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEOFENCE_URI, null)
        if (raw.isNullOrBlank() || raw == SENTINEL_SILENT) return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun getGeofenceSoundLabel(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEOFENCE_LABEL, null) ?: "Senyap (Lalai)"
    }

    private fun isSosExplicitlySilent(context: Context): Boolean {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SOS_URI, null)
        return raw == SENTINEL_SILENT
    }

    fun getSosSoundUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SOS_URI, null)
        if (raw.isNullOrBlank() || raw == SENTINEL_SILENT) return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun getSosSoundLabel(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SOS_LABEL, null) ?: "Nada Notifikasi Lalai (Tenang)"
    }

    private fun isSoundUriAccessible(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "content") return true
        val authority = uri.authority.orEmpty()
        // URI nada sistem Android tidak perlu dibuka melalui ContentResolver fail
        if (authority == "settings" || authority == "media" || authority.startsWith("com.android.providers.media")) {
            return true
        }
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        }.getOrDefault(false)
    }

    fun resolveSoundDisplayName(context: Context, uri: Uri?): String {
        if (uri == null) return "Senyap (Tiada Bunyi)"
        try {
            val ringtone = RingtoneManager.getRingtone(context, uri)
            val title = ringtone?.getTitle(context)
            if (!title.isNullOrBlank()) return title
        } catch (_: Exception) {
        }
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            val name = cursor.getString(idx)
                            if (!name.isNullOrBlank()) return name
                        }
                    }
                }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment ?: "Nada Pilihan"
    }

    fun setGeofenceSound(context: Context, uri: Uri?, customLabel: String? = null) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val oldChannelId = getGeofenceChannelId(context)
        val nextVer = prefs.getInt(KEY_GEOFENCE_VERSION, 0) + 1
        val label = customLabel ?: if (uri == null) "Senyap (Lalai)" else resolveSoundDisplayName(context, uri)

        prefs.edit()
            .putString(KEY_GEOFENCE_URI, uri?.toString().orEmpty())
            .putString(KEY_GEOFENCE_LABEL, label)
            .putInt(KEY_GEOFENCE_VERSION, nextVer)
            .apply()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager?.deleteNotificationChannel(oldChannelId)
            }
        }
        ensureAllChannels(context)
    }

    fun setSosSound(context: Context, uri: Uri?, customLabel: String? = null) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val oldChannelId = getSosChannelId(context)
        val nextVer = prefs.getInt(KEY_SOS_VERSION, 0) + 1
        val storedValue = uri?.toString() ?: SENTINEL_SILENT
        val label = customLabel ?: if (uri == null) "Senyap (Tiada Bunyi)" else resolveSoundDisplayName(context, uri)

        prefs.edit()
            .putString(KEY_SOS_URI, storedValue)
            .putString(KEY_SOS_LABEL, label)
            .putInt(KEY_SOS_VERSION, nextVer)
            .apply()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager?.deleteNotificationChannel(oldChannelId)
            }
        }
        ensureAllChannels(context)
    }

    fun ensureUpdateChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            val updateChannel = NotificationChannel(
                CHANNEL_UPDATE_ID,
                "Kemas Kini Aplikasi",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Makluman apabila fail kemas kini aplikasi selesai dimuat turun dan sedia dipasang."
                setShowBadge(true)
                enableVibration(true)
            }
            manager.createNotificationChannel(updateChannel)
        }
    }

    fun ensureSafetyAlertChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            val defaultUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val attrs = AudioAttributes.Builder()
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .build()
            val safetyChannel = NotificationChannel(
                CHANNEL_SAFETY_ALERT_ID,
                "Amaran Keselamatan Perjalanan",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Makluman penting semasa perjalanan seperti semakan berhenti lama di luar zon selamat."
                setShowBadge(true)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 250, 150, 250)
                setSound(defaultUri, attrs)
            }
            manager.createNotificationChannel(safetyChannel)
        }
    }

    fun ensureAllChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        // 1. Saluran senyap untuk Foreground Service GPS 24/7
        runCatching {
            val trackingChannel = NotificationChannel(
                "keluargamy360_tracking",
                context.getString(R.string.channel_tracking_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.channel_tracking_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(trackingChannel)
        }

        // 2. Saluran Zon Selamat (Senyap jika tiada bunyi dipilih, atau bunyi pilihan pengguna)
        val rawGeoUri = getGeofenceSoundUri(context)
        val geoUri = rawGeoUri?.takeIf { isSoundUriAccessible(context, it) }
        val geoChannelId = getGeofenceChannelId(context)
        val geoImportance = if (geoUri != null) {
            NotificationManager.IMPORTANCE_HIGH
        } else {
            NotificationManager.IMPORTANCE_LOW
        }
        val geoCreated = runCatching {
            val geofenceChannel = NotificationChannel(
                geoChannelId,
                "Kemas Kini Zon Selamat",
                geoImportance
            ).apply {
                description = "Makluman apabila ahli keluarga tiba atau keluar dari zon selamat."
                setShowBadge(true)
                if (geoUri != null) {
                    val attrs = AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .build()
                    enableVibration(true)
                    setSound(geoUri, attrs)
                } else {
                    enableVibration(false)
                    setSound(null, null)
                }
            }
            manager.createNotificationChannel(geofenceChannel)
        }.isSuccess
        if (!geoCreated) {
            runCatching {
                val fallbackGeo = NotificationChannel(
                    geoChannelId,
                    "Kemas Kini Zon Selamat",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Makluman apabila ahli keluarga tiba atau keluar dari zon selamat."
                    setShowBadge(true)
                    enableVibration(false)
                    setSound(null, null)
                }
                manager.createNotificationChannel(fallbackGeo)
            }
        }

        // 3. Saluran Amaran Kecemasan SOS (hormati pilihan Senyap atau guna nada pilihan / lalai tenang)
        val sosChannelId = getSosChannelId(context)
        val sosSilent = isSosExplicitlySilent(context)
        val customSosUri = getSosSoundUri(context)?.takeIf { isSoundUriAccessible(context, it) }
        val defaultNotifUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val effectiveSosUri = if (sosSilent) null else (customSosUri ?: defaultNotifUri)

        val sosAttrs = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .build()

        val sosCreated = runCatching {
            val sosChannel = NotificationChannel(
                sosChannelId,
                context.getString(R.string.channel_sos_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.channel_sos_desc)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 300, 200, 300)
                if (effectiveSosUri != null) {
                    setSound(effectiveSosUri, sosAttrs)
                } else {
                    setSound(null, null)
                }
            }
            manager.createNotificationChannel(sosChannel)
        }.isSuccess
        if (!sosCreated) {
            runCatching {
                val fallbackSos = NotificationChannel(
                    sosChannelId,
                    context.getString(R.string.channel_sos_name),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = context.getString(R.string.channel_sos_desc)
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 300, 200, 300)
                    setSound(if (sosSilent) null else defaultNotifUri, if (sosSilent) null else sosAttrs)
                }
                manager.createNotificationChannel(fallbackSos)
            }
        }

        // 4. Saluran Kemas Kini Aplikasi (Notifikasi siap pasang)
        ensureUpdateChannel(context)

        // 5. Saluran Amaran Keselamatan Perjalanan (Heads-up untuk pemandu)
        ensureSafetyAlertChannel(context)
    }

    fun openSystemChannelSettings(context: Context, channelId: String) {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    putExtra(Settings.EXTRA_CHANNEL_ID, channelId)
                }
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }
}
