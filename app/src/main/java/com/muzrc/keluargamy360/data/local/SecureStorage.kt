package com.muzrc.keluargamy360.data.local

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.muzrc.keluargamy360.data.model.SafePlace
import org.json.JSONArray
import org.json.JSONObject

class SecureStorage(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences = getOrCreatePrefs(appContext)

    fun saveFamilySession(familyId: String, familyMasterKey: String) {
        synchronized(cacheLock) {
            cachedFamilyId = familyId
            cachedFamilyMasterKey = familyMasterKey
            prefs.edit()
                .putString(KEY_FAMILY_ID, familyId)
                .putString(KEY_FAMILY_MASTER_KEY, familyMasterKey)
                .apply()
        }
    }

    fun getFamilyId(): String? = synchronized(cacheLock) {
        if (cachedFamilyId === UNLOADED) {
            cachedFamilyId = prefs.getString(KEY_FAMILY_ID, null)
        }
        cachedFamilyId as String?
    }

    fun getFamilyMasterKey(): String? = synchronized(cacheLock) {
        if (cachedFamilyMasterKey === UNLOADED) {
            cachedFamilyMasterKey = prefs.getString(KEY_FAMILY_MASTER_KEY, null)
        }
        cachedFamilyMasterKey as String?
    }

    fun setTrackingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TRACKING_ENABLED, enabled).apply()
    }

    fun isTrackingEnabled(): Boolean = prefs.getBoolean(KEY_TRACKING_ENABLED, true)

    fun setAutoStartConfigured(configured: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_START_CONFIGURED, configured).apply()
    }

    fun isAutoStartConfigured(): Boolean = prefs.getBoolean(KEY_AUTO_START_CONFIGURED, false)

    fun setLowBatteryAlertEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LOW_BATTERY_ALERT, enabled).apply()
    }

    fun isLowBatteryAlertEnabled(): Boolean = prefs.getBoolean(KEY_LOW_BATTERY_ALERT, true)

    fun setSpeedAlertEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SPEED_ALERT_ENABLED, enabled).apply()
    }

    fun isSpeedAlertEnabled(): Boolean = prefs.getBoolean(KEY_SPEED_ALERT_ENABLED, true)

    fun setSpeedLimitKmh(limit: Float) {
        prefs.edit().putFloat(KEY_SPEED_LIMIT_KMH, limit).apply()
    }

    fun getSpeedLimitKmh(): Float = prefs.getFloat(KEY_SPEED_LIMIT_KMH, 110f)

    fun setExtendedStopAlertEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_EXTENDED_STOP_ALERT, enabled).apply()
    }

    fun isExtendedStopAlertEnabled(): Boolean = prefs.getBoolean(KEY_EXTENDED_STOP_ALERT, true)

    fun setExtendedStopMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_EXTENDED_STOP_MINUTES, minutes.coerceIn(15, 60)).apply()
    }

    fun getExtendedStopMinutes(): Int = prefs.getInt(KEY_EXTENDED_STOP_MINUTES, 20)

    fun saveMemberNickname(uid: String, nickname: String) {
        synchronized(cacheLock) {
            val clean = nickname.trim()
            val map = getMemberNicknamesLocked().toMutableMap()
            if (clean.isEmpty()) {
                map.remove(uid)
            } else {
                map[uid] = clean
            }
            val obj = JSONObject()
            map.forEach { (k, v) -> obj.put(k, v) }
            cachedNicknames = map.toMap()
            prefs.edit().putString(KEY_MEMBER_NICKNAMES, obj.toString()).apply()
        }
    }

    fun getMemberNicknames(): Map<String, String> = synchronized(cacheLock) {
        getMemberNicknamesLocked()
    }

    private fun getMemberNicknamesLocked(): Map<String, String> {
        cachedNicknames?.let { return it }
        val raw = prefs.getString(KEY_MEMBER_NICKNAMES, null)
        val parsed = if (raw.isNullOrBlank()) {
            emptyMap()
        } else {
            try {
                val obj = JSONObject(raw)
                val result = mutableMapOf<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k, "").trim()
                    if (k.isNotBlank() && v.isNotBlank()) {
                        result[k] = v
                    }
                }
                result
            } catch (_: Exception) {
                emptyMap()
            }
        }
        cachedNicknames = parsed
        return parsed
    }

    fun saveCachedUserName(name: String) {
        val clean = name.trim()
        if (clean.isNotEmpty()) {
            synchronized(cacheLock) {
                cachedUserName = clean
                prefs.edit().putString(KEY_CACHED_USER_NAME, clean).apply()
            }
        }
    }

    fun getCachedUserName(): String? = synchronized(cacheLock) {
        if (cachedUserName === UNLOADED) {
            cachedUserName = prefs.getString(KEY_CACHED_USER_NAME, null)
        }
        cachedUserName as String?
    }

    fun saveFamilyPlaces(places: List<SafePlace>) {
        synchronized(cacheLock) {
            val normalized = places.map { it.copy(isPrivate = false) }
            cachedFamilyPlaces = normalized
            prefs.edit().putString(KEY_FAMILY_PLACES, encodePlaces(normalized)).apply()
        }
    }

    fun getFamilyPlaces(): List<SafePlace> = synchronized(cacheLock) {
        cachedFamilyPlaces?.let { return it }
        val parsed = decodePlaces(prefs.getString(KEY_FAMILY_PLACES, null), isPrivate = false)
        cachedFamilyPlaces = parsed
        parsed
    }

    fun savePrivatePlaces(places: List<SafePlace>) {
        synchronized(cacheLock) {
            val normalized = places.map { it.copy(isPrivate = true) }
            cachedPrivatePlaces = normalized
            prefs.edit().putString(KEY_PRIVATE_PLACES, encodePlaces(normalized)).apply()
        }
    }

    fun getPrivatePlaces(): List<SafePlace> = synchronized(cacheLock) {
        cachedPrivatePlaces?.let { return it }
        val parsed = decodePlaces(prefs.getString(KEY_PRIVATE_PLACES, null), isPrivate = true)
        cachedPrivatePlaces = parsed
        parsed
    }

    fun clearSession() {
        synchronized(cacheLock) {
            val savedPrivate = prefs.getString(KEY_PRIVATE_PLACES, null)
            val savedAutoStart = prefs.getBoolean(KEY_AUTO_START_CONFIGURED, false)
            val savedNicknames = prefs.getString(KEY_MEMBER_NICKNAMES, null)

            prefs.edit().apply {
                clear()
                putBoolean(KEY_AUTO_START_CONFIGURED, savedAutoStart)
                if (savedPrivate != null) putString(KEY_PRIVATE_PLACES, savedPrivate)
                if (savedNicknames != null) putString(KEY_MEMBER_NICKNAMES, savedNicknames)
                apply()
            }

            cachedFamilyId = null
            cachedFamilyMasterKey = null
            cachedUserName = null
            cachedFamilyPlaces = emptyList()
        }
    }

    private fun encodePlaces(places: List<SafePlace>): String {
        val array = JSONArray()
        places.forEach { p ->
            val obj = JSONObject().apply {
                put("placeId", p.placeId)
                put("name", p.name)
                put("latitude", p.latitude)
                put("longitude", p.longitude)
                put("radiusMeters", p.radiusMeters.toDouble())
                put("createdBy", p.createdBy)
            }
            array.put(obj)
        }
        return array.toString()
    }

    private fun decodePlaces(raw: String?, isPrivate: Boolean): List<SafePlace> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                SafePlace(
                    placeId = obj.optString("placeId", ""),
                    name = obj.optString("name", ""),
                    latitude = obj.optDouble("latitude", 0.0),
                    longitude = obj.optDouble("longitude", 0.0),
                    radiusMeters = obj.optDouble("radiusMeters", 150.0).toFloat(),
                    createdBy = obj.optString("createdBy", ""),
                    isPrivate = isPrivate
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val PREFS_FILE_NAME = "keluargamy360_secure_vault"
        private const val KEY_FAMILY_ID = "family_id"
        private const val KEY_FAMILY_MASTER_KEY = "family_master_key"
        private const val KEY_TRACKING_ENABLED = "tracking_enabled"
        private const val KEY_AUTO_START_CONFIGURED = "auto_start_configured"
        private const val KEY_LOW_BATTERY_ALERT = "low_battery_alert"
        private const val KEY_SPEED_ALERT_ENABLED = "speed_alert_enabled"
        private const val KEY_SPEED_LIMIT_KMH = "speed_limit_kmh"
        private const val KEY_EXTENDED_STOP_ALERT = "extended_stop_alert_enabled"
        private const val KEY_EXTENDED_STOP_MINUTES = "extended_stop_minutes"
        private const val KEY_CACHED_USER_NAME = "cached_user_display_name"
        private const val KEY_FAMILY_PLACES = "family_safe_places"
        private const val KEY_PRIVATE_PLACES = "private_safe_places"
        private const val KEY_MEMBER_NICKNAMES = "member_custom_nicknames"

        private val UNLOADED = Any()
        private val prefsLock = Any()
        private val cacheLock = Any()

        @Volatile
        private var sharedPrefsInstance: SharedPreferences? = null

        private var cachedFamilyId: Any? = UNLOADED
        private var cachedFamilyMasterKey: Any? = UNLOADED
        private var cachedUserName: Any? = UNLOADED
        private var cachedFamilyPlaces: List<SafePlace>? = null
        private var cachedPrivatePlaces: List<SafePlace>? = null
        private var cachedNicknames: Map<String, String>? = null

        private fun getOrCreatePrefs(appContext: Context): SharedPreferences {
            sharedPrefsInstance?.let { return it }
            return synchronized(prefsLock) {
                sharedPrefsInstance?.let { return it }
                val masterKey = MasterKey.Builder(appContext)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    appContext,
                    PREFS_FILE_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                ).also { sharedPrefsInstance = it }
            }
        }
    }
}
