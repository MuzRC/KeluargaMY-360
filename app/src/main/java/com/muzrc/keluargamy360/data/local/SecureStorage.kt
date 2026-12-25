package com.muzrc.keluargamy360.data.local

import android.content.Context
import android.content.SharedPreferences
import android.os.UserManager
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.muzrc.keluargamy360.data.model.SafePlace
import com.muzrc.keluargamy360.util.CryptoHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore

class SecureStorage(context: Context) {

    private val appContext = context.applicationContext

    init {
        // Sahkan storan selamat sedia semasa inisialisasi (serasi dengan try/catch BootReceiver
        // semasa Direct Boot sebelum peranti dinyahkunci).
        getOrCreatePrefs(appContext)
    }

    fun saveFamilySession(familyId: String, familyMasterKey: String) {
        val cleanFamilyId = familyId.trim()
        val cleanMasterKey = familyMasterKey.trim()
        if (cleanFamilyId.isEmpty() || !CryptoHelper.isValidMasterKey(cleanMasterKey)) return

        safeWrite { prefs ->
            synchronized(cacheLock) {
                cachedFamilyId = cleanFamilyId
                cachedFamilyMasterKey = cleanMasterKey
                prefs.edit()
                    .putString(KEY_FAMILY_ID, cleanFamilyId)
                    .putString(KEY_FAMILY_MASTER_KEY, cleanMasterKey)
                    .apply()
            }
        }
    }

    fun getFamilyId(): String? {
        val current = cachedFamilyId
        if (current !== UNLOADED) return current as String?
        return safeRead(defaultValue = null) { prefs ->
            synchronized(cacheLock) {
                if (cachedFamilyId === UNLOADED) {
                    cachedFamilyId = prefs.getString(KEY_FAMILY_ID, null)?.takeIf { it.isNotBlank() }
                }
                cachedFamilyId as String?
            }
        }
    }

    fun getFamilyMasterKey(): String? {
        val current = cachedFamilyMasterKey
        if (current !== UNLOADED) return current as String?
        return safeRead(defaultValue = null) { prefs ->
            synchronized(cacheLock) {
                if (cachedFamilyMasterKey === UNLOADED) {
                    cachedFamilyMasterKey = prefs.getString(KEY_FAMILY_MASTER_KEY, null)
                        ?.takeIf { CryptoHelper.isValidMasterKey(it) }
                }
                cachedFamilyMasterKey as String?
            }
        }
    }

    fun setTrackingEnabled(enabled: Boolean) {
        safeWrite { it.edit().putBoolean(KEY_TRACKING_ENABLED, enabled).apply() }
    }

    fun isTrackingEnabled(): Boolean = safeRead(defaultValue = true) {
        it.getBoolean(KEY_TRACKING_ENABLED, true)
    }

    fun setAutoStartConfigured(configured: Boolean) {
        safeWrite { it.edit().putBoolean(KEY_AUTO_START_CONFIGURED, configured).apply() }
    }

    fun isAutoStartConfigured(): Boolean = safeRead(defaultValue = false) {
        it.getBoolean(KEY_AUTO_START_CONFIGURED, false)
    }

    fun setLowBatteryAlertEnabled(enabled: Boolean) {
        safeWrite { it.edit().putBoolean(KEY_LOW_BATTERY_ALERT, enabled).apply() }
    }

    fun isLowBatteryAlertEnabled(): Boolean = safeRead(defaultValue = true) {
        it.getBoolean(KEY_LOW_BATTERY_ALERT, true)
    }

    fun setSpeedAlertEnabled(enabled: Boolean) {
        safeWrite { it.edit().putBoolean(KEY_SPEED_ALERT_ENABLED, enabled).apply() }
    }

    fun isSpeedAlertEnabled(): Boolean = safeRead(defaultValue = true) {
        it.getBoolean(KEY_SPEED_ALERT_ENABLED, true)
    }

    fun setSpeedLimitKmh(limit: Float) {
        val safeLimit = if (limit.isFinite()) limit.coerceIn(MIN_SPEED_LIMIT_KMH, MAX_SPEED_LIMIT_KMH) else DEFAULT_SPEED_LIMIT_KMH
        safeWrite { it.edit().putFloat(KEY_SPEED_LIMIT_KMH, safeLimit).apply() }
    }

    fun getSpeedLimitKmh(): Float = safeRead(defaultValue = DEFAULT_SPEED_LIMIT_KMH) { prefs ->
        val raw = prefs.getFloat(KEY_SPEED_LIMIT_KMH, DEFAULT_SPEED_LIMIT_KMH)
        if (raw.isFinite()) raw.coerceIn(MIN_SPEED_LIMIT_KMH, MAX_SPEED_LIMIT_KMH) else DEFAULT_SPEED_LIMIT_KMH
    }

    fun setExtendedStopAlertEnabled(enabled: Boolean) {
        safeWrite { it.edit().putBoolean(KEY_EXTENDED_STOP_ALERT, enabled).apply() }
    }

    fun isExtendedStopAlertEnabled(): Boolean = safeRead(defaultValue = true) {
        it.getBoolean(KEY_EXTENDED_STOP_ALERT, true)
    }

    fun setExtendedStopMinutes(minutes: Int) {
        safeWrite { it.edit().putInt(KEY_EXTENDED_STOP_MINUTES, minutes.coerceIn(15, 60)).apply() }
    }

    fun getExtendedStopMinutes(): Int = safeRead(defaultValue = 20) {
        it.getInt(KEY_EXTENDED_STOP_MINUTES, 20).coerceIn(15, 60)
    }

    fun saveMemberNickname(uid: String, nickname: String) {
        val cleanUid = uid.trim()
        if (cleanUid.isEmpty()) return
        safeWrite { prefs ->
            synchronized(cacheLock) {
                val clean = nickname.trim()
                val map = getMemberNicknamesLocked(prefs).toMutableMap()
                if (clean.isEmpty()) {
                    map.remove(cleanUid)
                } else {
                    map[cleanUid] = clean
                }
                val obj = JSONObject()
                map.forEach { (k, v) -> obj.put(k, v) }
                cachedNicknames = map.toMap()
                prefs.edit().putString(KEY_MEMBER_NICKNAMES, obj.toString()).apply()
            }
        }
    }

    fun getMemberNicknames(): Map<String, String> {
        cachedNicknames?.let { return it }
        return safeRead(defaultValue = emptyMap()) { prefs ->
            synchronized(cacheLock) {
                getMemberNicknamesLocked(prefs)
            }
        }
    }

    private fun getMemberNicknamesLocked(prefs: SharedPreferences): Map<String, String> {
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
        if (clean.isEmpty()) return
        safeWrite { prefs ->
            synchronized(cacheLock) {
                cachedUserName = clean
                prefs.edit().putString(KEY_CACHED_USER_NAME, clean).apply()
            }
        }
    }

    fun getCachedUserName(): String? {
        val current = cachedUserName
        if (current !== UNLOADED) return current as String?
        return safeRead(defaultValue = null) { prefs ->
            synchronized(cacheLock) {
                if (cachedUserName === UNLOADED) {
                    cachedUserName = prefs.getString(KEY_CACHED_USER_NAME, null)?.takeIf { it.isNotBlank() }
                }
                cachedUserName as String?
            }
        }
    }

    fun saveFamilyPlaces(places: List<SafePlace>) {
        safeWrite { prefs ->
            synchronized(cacheLock) {
                val normalized = places.mapNotNull { place ->
                    val cleanId = place.placeId.trim()
                    val cleanName = place.name.trim()
                    if (cleanId.isEmpty() || cleanName.isEmpty()) return@mapNotNull null
                    if (!place.latitude.isFinite() || !place.longitude.isFinite()) return@mapNotNull null
                    if (place.latitude !in -90.0..90.0 || place.longitude !in -180.0..180.0) return@mapNotNull null
                    if (!place.radiusMeters.isFinite() || place.radiusMeters <= 0f) return@mapNotNull null
                    place.copy(
                        placeId = cleanId,
                        name = cleanName,
                        radiusMeters = place.radiusMeters.coerceIn(MIN_PLACE_RADIUS_M, MAX_PLACE_RADIUS_M),
                        isPrivate = false
                    )
                }
                cachedFamilyPlaces = normalized
                prefs.edit().putString(KEY_FAMILY_PLACES, encodePlaces(normalized)).apply()
            }
        }
    }

    fun getFamilyPlaces(): List<SafePlace> {
        cachedFamilyPlaces?.let { return it }
        return safeRead(defaultValue = emptyList()) { prefs ->
            synchronized(cacheLock) {
                cachedFamilyPlaces?.let { return@synchronized it }
                val parsed = decodePlaces(prefs.getString(KEY_FAMILY_PLACES, null))
                cachedFamilyPlaces = parsed
                parsed
            }
        }
    }

    fun clearSession() {
        // Hanya buang kunci sesi keluarga & status zon supaya tetapan amaran pengguna kekal terpelihara
        safeWrite { prefs ->
            synchronized(cacheLock) {
                prefs.edit()
                    .remove(KEY_FAMILY_ID)
                    .remove(KEY_FAMILY_MASTER_KEY)
                    .remove(KEY_CACHED_USER_NAME)
                    .remove(KEY_FAMILY_PLACES)
                    .apply()

                cachedFamilyId = null
                cachedFamilyMasterKey = null
                cachedUserName = null
                cachedFamilyPlaces = emptyList()
            }
        }

        // Bersihkan status zon selamat & cooldown geofence daripada kumpulan terdahulu
        runCatching {
            appContext.getSharedPreferences(ZONE_STATE_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }
        runCatching {
            appContext.getSharedPreferences(GEOFENCE_COOLDOWN_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }

    private inline fun <T> safeRead(defaultValue: T, block: (SharedPreferences) -> T): T {
        return try {
            block(getOrCreatePrefs(appContext))
        } catch (e: Exception) {
            if (tryRecoverCorruptedPrefs(appContext, e)) {
                try {
                    block(getOrCreatePrefs(appContext))
                } catch (_: Exception) {
                    defaultValue
                }
            } else {
                defaultValue
            }
        }
    }

    private inline fun safeWrite(block: (SharedPreferences) -> Unit) {
        try {
            block(getOrCreatePrefs(appContext))
        } catch (e: Exception) {
            if (tryRecoverCorruptedPrefs(appContext, e)) {
                runCatching { block(getOrCreatePrefs(appContext)) }
            }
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

    private fun decodePlaces(raw: String?): List<SafePlace> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val obj = array.optJSONObject(i) ?: return@mapNotNull null
                val placeId = obj.optString("placeId", "").trim()
                val name = obj.optString("name", "").trim()
                val lat = obj.optDouble("latitude", Double.NaN)
                val lng = obj.optDouble("longitude", Double.NaN)
                val radius = obj.optDouble("radiusMeters", Double.NaN).toFloat()
                if (placeId.isEmpty() || name.isEmpty()) return@mapNotNull null
                if (!lat.isFinite() || !lng.isFinite() || lat !in -90.0..90.0 || lng !in -180.0..180.0) {
                    return@mapNotNull null
                }
                if (!radius.isFinite() || radius <= 0f) return@mapNotNull null
                SafePlace(
                    placeId = placeId,
                    name = name,
                    latitude = lat,
                    longitude = lng,
                    radiusMeters = radius.coerceIn(MIN_PLACE_RADIUS_M, MAX_PLACE_RADIUS_M),
                    createdBy = obj.optString("createdBy", ""),
                    isPrivate = false
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    companion object {
        private const val PREFS_FILE_NAME = "keluargamy360_secure_vault"
        private const val ZONE_STATE_PREFS = "keluargamy360_zone_state"
        private const val GEOFENCE_COOLDOWN_PREFS = "keluargamy360_geofence_cooldown"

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
        private const val KEY_MEMBER_NICKNAMES = "member_custom_nicknames"

        private const val DEFAULT_SPEED_LIMIT_KMH = 110f
        private const val MIN_SPEED_LIMIT_KMH = 40f
        private const val MAX_SPEED_LIMIT_KMH = 180f
        private const val MIN_PLACE_RADIUS_M = 20f
        private const val MAX_PLACE_RADIUS_M = 5000f

        private val UNLOADED = Any()
        private val prefsLock = Any()
        private val cacheLock = Any()

        @Volatile
        private var sharedPrefsInstance: SharedPreferences? = null

        @Volatile
        private var cachedFamilyId: Any? = UNLOADED

        @Volatile
        private var cachedFamilyMasterKey: Any? = UNLOADED

        @Volatile
        private var cachedUserName: Any? = UNLOADED

        @Volatile
        private var cachedFamilyPlaces: List<SafePlace>? = null

        @Volatile
        private var cachedNicknames: Map<String, String>? = null

        private fun resetMemoryCache() {
            // Pemboleh ubah @Volatile ditetapkan semula tanpa kunci bersarang (elak deadlock AB-BA)
            cachedFamilyId = UNLOADED
            cachedFamilyMasterKey = UNLOADED
            cachedUserName = UNLOADED
            cachedFamilyPlaces = null
            cachedNicknames = null
        }

        private fun isDeviceUnlocked(appContext: Context): Boolean {
            return try {
                val um = appContext.getSystemService(Context.USER_SERVICE) as? UserManager
                um?.isUserUnlocked ?: true
            } catch (_: Exception) {
                false
            }
        }

        private fun isKeystoreCorruptionError(throwable: Throwable): Boolean {
            var cursor: Throwable? = throwable
            while (cursor != null) {
                val name = cursor.javaClass.name
                if (cursor is GeneralSecurityException ||
                    cursor is SecurityException ||
                    name.contains("AEADBadTagException") ||
                    name.contains("InvalidProtocolBufferException") ||
                    name.contains("KeyStoreException")
                ) {
                    return true
                }
                cursor = cursor.cause
            }
            return false
        }

        private fun buildEncryptedPrefs(appContext: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(appContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                appContext,
                PREFS_FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        private fun deleteCorruptedPrefsFile(appContext: Context) {
            runCatching { appContext.deleteSharedPreferences(PREFS_FILE_NAME) }
            runCatching {
                val prefsFile = File(appContext.dataDir, "shared_prefs/$PREFS_FILE_NAME.xml")
                if (prefsFile.exists()) prefsFile.delete()
                val bakFile = File(appContext.dataDir, "shared_prefs/$PREFS_FILE_NAME.xml.bak")
                if (bakFile.exists()) bakFile.delete()
            }
        }

        private fun deleteMasterKeyAlias() {
            runCatching {
                val keyStore = KeyStore.getInstance("AndroidKeyStore")
                keyStore.load(null)
                if (keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                    keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                }
            }
        }

        private fun tryRecoverCorruptedPrefs(appContext: Context, error: Throwable): Boolean {
            // Jangan sekali-kali padam peti simpanan jika peranti masih terkunci (Direct Boot)
            if (!isDeviceUnlocked(appContext) || !isKeystoreCorruptionError(error)) {
                return false
            }
            return synchronized(prefsLock) {
                sharedPrefsInstance = null
                resetMemoryCache()
                try {
                    // Tahap 1: Padam fail prefs rosak sahaja tanpa sentuh MasterKey perkakasan
                    deleteCorruptedPrefsFile(appContext)
                    sharedPrefsInstance = buildEncryptedPrefs(appContext)
                    true
                } catch (_: Exception) {
                    try {
                        // Tahap 2: Jika masih gagal, bina semula alias MasterKey & prefs tersulit
                        deleteCorruptedPrefsFile(appContext)
                        deleteMasterKeyAlias()
                        sharedPrefsInstance = buildEncryptedPrefs(appContext)
                        true
                    } catch (_: Exception) {
                        sharedPrefsInstance = null
                        false
                    }
                }
            }
        }

        private fun getOrCreatePrefs(appContext: Context): SharedPreferences {
            sharedPrefsInstance?.let { return it }
            return synchronized(prefsLock) {
                sharedPrefsInstance?.let { return it }
                try {
                    buildEncryptedPrefs(appContext).also { sharedPrefsInstance = it }
                } catch (e: Exception) {
                    if (!isDeviceUnlocked(appContext) || !isKeystoreCorruptionError(e)) {
                        throw e
                    }
                    resetMemoryCache()
                    // Tahap 1: Padam fail prefs rosak dahulu
                    try {
                        deleteCorruptedPrefsFile(appContext)
                        buildEncryptedPrefs(appContext).also { sharedPrefsInstance = it }
                    } catch (_: Exception) {
                        // Tahap 2: Padam alias MasterKey & bina semula peti tersulit (tanpa turun taraf biasa)
                        deleteCorruptedPrefsFile(appContext)
                        deleteMasterKeyAlias()
                        buildEncryptedPrefs(appContext).also { sharedPrefsInstance = it }
                    }
                }
            }
        }
    }
}
