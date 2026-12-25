package com.muzrc.keluargamy360.ui.map

import android.annotation.SuppressLint
import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.gms.location.LocationServices
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Query
import com.muzrc.keluargamy360.data.local.SecureStorage
import com.muzrc.keluargamy360.data.model.ActivityLogItem
import com.muzrc.keluargamy360.data.model.DecryptedMemberLocation
import com.muzrc.keluargamy360.data.model.FamilyGroup
import com.muzrc.keluargamy360.data.model.HistoryPoint
import com.muzrc.keluargamy360.data.model.SafePlace
import com.muzrc.keluargamy360.data.model.User
import com.muzrc.keluargamy360.data.model.UserLocation
import com.muzrc.keluargamy360.data.repository.FamilyRepository
import com.muzrc.keluargamy360.data.repository.LocationRepository
import com.muzrc.keluargamy360.service.LocationTrackingService
import com.muzrc.keluargamy360.util.CryptoHelper
import com.muzrc.keluargamy360.util.DeviceRingerHelper
import com.muzrc.keluargamy360.util.GeofenceManagerHelper
import com.muzrc.keluargamy360.util.OfflineRouteQueueHelper
import com.muzrc.keluargamy360.util.PermissionHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.offline.OfflineManager
import org.maplibre.android.offline.OfflineRegion
import org.maplibre.android.offline.OfflineRegionError
import org.maplibre.android.offline.OfflineRegionStatus
import org.maplibre.android.offline.OfflineTilePyramidRegionDefinition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.math.roundToInt

data class SavedCameraState(
    val latitude: Double,
    val longitude: Double,
    val zoom: Double
)

data class MapUiState(
    val familyGroup: FamilyGroup? = null,
    val myAccountName: String = "Ahli Keluarga",
    val members: List<DecryptedMemberLocation> = emptyList(),
    val selectedMember: DecryptedMemberLocation? = null,
    val memberNicknames: Map<String, String> = emptyMap(),
    val safePlaces: List<SafePlace> = emptyList(),
    val activityLogs: List<ActivityLogItem> = emptyList(),
    val activeHistoryRoute: List<HistoryPoint> = emptyList(),
    val historyOwnerName: String? = null,
    val historyTargetMember: DecryptedMemberLocation? = null,
    val historyDayOffset: Int = 0,
    val isLoadingHistory: Boolean = false,
    val activeSosAlert: String? = null,
    val statusMessage: String? = null,
    val isSendingSos: Boolean = false,
    val isSendingCheckIn: Boolean = false,
    val isLeavingFamily: Boolean = false,
    val isTrackingEnabled: Boolean = true,
    val isAutoStartConfigured: Boolean = false,
    val mapStyleMode: Int = 0,
    val isCameraFollowing: Boolean = true,
    val offlineMapStatus: String = "Sedia untuk muat turun peta sekitar lokasi anda",
    val offlineMapProgress: Float? = null,
    val isDownloadingOfflineMap: Boolean = false,
    val lowBatteryAlertEnabled: Boolean = true,
    val speedAlertEnabled: Boolean = true,
    val speedLimitKmh: Float = 110f,
    val extendedStopAlertEnabled: Boolean = true,
    val extendedStopMinutes: Int = 20
)

class MapViewModel(
    private val appContext: Context,
    private val secureStorage: SecureStorage,
    private val auth: FirebaseAuth = FirebaseAuth.getInstance(),
    private val db: FirebaseFirestore = FirebaseFirestore.getInstance()
) : ViewModel() {

    private val locationRepository = LocationRepository(secureStorage)
    private val familyRepository = FamilyRepository(secureStorage)

    private val _uiState = MutableStateFlow(
        MapUiState(
            myAccountName = secureStorage.getCachedUserName()?.takeIf { it.isNotBlank() }
                ?: auth.currentUser?.displayName?.takeIf { it.isNotBlank() }
                ?: "Ahli Keluarga",
            memberNicknames = secureStorage.getMemberNicknames(),
            isTrackingEnabled = secureStorage.isTrackingEnabled(),
            isAutoStartConfigured = secureStorage.isAutoStartConfigured(),
            lowBatteryAlertEnabled = secureStorage.isLowBatteryAlertEnabled(),
            speedAlertEnabled = secureStorage.isSpeedAlertEnabled(),
            speedLimitKmh = secureStorage.getSpeedLimitKmh(),
            extendedStopAlertEnabled = secureStorage.isExtendedStopAlertEnabled(),
            extendedStopMinutes = secureStorage.getExtendedStopMinutes()
        )
    )
    val uiState: StateFlow<MapUiState> = _uiState.asStateFlow()

    var savedCameraState: SavedCameraState? = null
    var lastFocusedMemberUid: String? = null
    var hasInitializedLocationSession: Boolean = false

    private var familyGroupListener: ListenerRegistration? = null
    private var locationsListener: ListenerRegistration? = null
    private var placesListener: ListenerRegistration? = null
    private var alertsListener: ListenerRegistration? = null

    private var locationsProcessJob: Job? = null
    private var historyLoadJob: Job? = null
    private var disableActiveViewingJob: Job? = null

    private val userProfilesCache = ConcurrentHashMap<String, User>()
    private val profileFetchFailMs = ConcurrentHashMap<String, Long>()
    private val inFlightProfileUids = ConcurrentHashMap.newKeySet<String>()

    private val addressCache = ConcurrentHashMap<String, String>()
    private val geocodeFailMs = ConcurrentHashMap<String, Long>()
    private val inFlightGeocodeKeys = ConcurrentHashMap.newKeySet<String>()

    private val pendingRemovedUids = ConcurrentHashMap.newKeySet<String>()
    private val lastRingSentMsByUid = ConcurrentHashMap<String, Long>()

    private val processedAlertIds = LinkedHashSet<String>()
    private val processedAlertLock = Any()

    @Volatile
    private var isInitialAlertsSnapshot: Boolean = true

    @Volatile
    private var lastFetchedMemberIds: Set<String> = emptySet()

    @Volatile
    private var lastActiveViewSentMs: Long = 0L

    @Volatile
    private var currentRemoteActiveViewerUid: String = ""

    @Volatile
    private var activeOfflineRegion: OfflineRegion? = null

    @Volatile
    private var offlineDownloadToken: Long = 0L

    val currentUserId: String
        get() = auth.currentUser?.uid.orEmpty()

    init {
        startRealtimeListeners()
    }

    private fun resolveMyAccountName(): String {
        val uid = currentUserId
        return userProfilesCache[uid]?.name?.trim()?.takeIf { it.isNotBlank() }
            ?: secureStorage.getCachedUserName()?.trim()?.takeIf { it.isNotBlank() }
            ?: auth.currentUser?.displayName?.trim()?.takeIf { it.isNotBlank() }
            ?: "Ahli Keluarga"
    }

    private fun resolveEffectiveDisplayName(uid: String, accountName: String): String {
        val customNickname = _uiState.value.memberNicknames[uid]?.trim()
        return if (!customNickname.isNullOrEmpty()) customNickname else accountName
    }

    private fun gridKeyFor(lat: Double, lng: Double): String {
        return String.format(Locale.US, "%.3f,%.3f", lat, lng)
    }

    private fun isValidCoordinate(lat: Double, lng: Double): Boolean {
        return lat.isFinite() &&
            lng.isFinite() &&
            lat in -90.0..90.0 &&
            lng in -180.0..180.0 &&
            !(lat == 0.0 && lng == 0.0)
    }

    private fun sortMembersStably(list: List<DecryptedMemberLocation>): List<DecryptedMemberLocation> {
        val myUid = currentUserId
        return list
            .distinctBy { it.uid }
            .sortedWith(compareBy<DecryptedMemberLocation> { it.uid != myUid }.thenBy { it.uid })
    }

    private fun readTimestampMs(doc: DocumentSnapshot): Long {
        val raw = doc.get("timestamp") ?: return 0L
        return when (raw) {
            is Number -> raw.toLong()
            is Timestamp -> raw.toDate().time
            is String -> raw.toLongOrNull() ?: 0L
            else -> 0L
        }
    }

    fun isNetworkAvailable(): Boolean {
        return try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun handleFirestoreListenerError(error: FirebaseFirestoreException?, label: String) {
        if (error == null) return
        if (error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
            _uiState.update {
                it.copy(statusMessage = "Akses kumpulan keluarga ditolak ($label). Sila semak keahlian anda.")
            }
        }
    }

    private fun removeAllListeners() {
        familyGroupListener?.remove()
        familyGroupListener = null
        locationsListener?.remove()
        locationsListener = null
        placesListener?.remove()
        placesListener = null
        alertsListener?.remove()
        alertsListener = null
        locationsProcessJob?.cancel()
        locationsProcessJob = null
    }

    fun startRealtimeListeners() {
        val familyId = secureStorage.getFamilyId() ?: return
        val masterKey = secureStorage.getFamilyMasterKey() ?: return

        removeAllListeners()
        isInitialAlertsSnapshot = true
        lastFetchedMemberIds = emptySet()
        synchronized(processedAlertLock) {
            processedAlertIds.clear()
        }

        // 0. Metadata kumpulan keluarga masa nyata (ketua, kod jemputan & ahli sah)
        familyGroupListener = db.collection("families").document(familyId)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    handleFirestoreListenerError(error, "Keluarga")
                    return@addSnapshotListener
                }
                if (snapshot == null || !snapshot.exists()) return@addSnapshotListener

                currentRemoteActiveViewerUid = snapshot.getString("activeViewerUid").orEmpty()
                val group = runCatching { snapshot.toObject(FamilyGroup::class.java) }.getOrNull() ?: return@addSnapshotListener
                val activeMemberIds = group.memberIds.toSet()

                // Bersihkan penanda ahli yang memang sudah tiada di pelayan
                pendingRemovedUids.removeAll { it !in activeMemberIds }

                _uiState.update { state ->
                    val filteredMembers = if (activeMemberIds.isEmpty()) {
                        state.members
                    } else {
                        state.members.filter { it.uid in activeMemberIds && it.uid !in pendingRemovedUids }
                    }
                    val updatedSelected = state.selectedMember?.let { sel ->
                        filteredMembers.find { it.uid == sel.uid }
                    } ?: filteredMembers.firstOrNull()
                    val clearHistory = state.historyTargetMember?.uid?.let { hUid ->
                        activeMemberIds.isNotEmpty() && hUid !in activeMemberIds
                    } == true

                    state.copy(
                        familyGroup = group,
                        members = filteredMembers,
                        selectedMember = updatedSelected,
                        activeHistoryRoute = if (clearHistory) emptyList() else state.activeHistoryRoute,
                        historyOwnerName = if (clearHistory) null else state.historyOwnerName,
                        historyTargetMember = if (clearHistory) null else state.historyTargetMember,
                        historyDayOffset = if (clearHistory) 0 else state.historyDayOffset
                    )
                }

                // Elak spam bacaan Firestore apabila activeViewingUntil berubah: hanya tarik profil ahli baharu
                val missingUids = activeMemberIds.filter { uid ->
                    uid !in lastFetchedMemberIds || !userProfilesCache.containsKey(uid)
                }
                if (missingUids.isNotEmpty()) {
                    lastFetchedMemberIds = activeMemberIds
                    fetchMissingUserProfilesAsync(missingUids)
                }
            }

        // 1. Lokasi ahli masa nyata
        locationsListener = db.collection("families").document(familyId)
            .collection("locations")
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    handleFirestoreListenerError(error, "Lokasi")
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener

                locationsProcessJob?.cancel()
                locationsProcessJob = viewModelScope.launch {
                    val allowedIds = _uiState.value.familyGroup?.memberIds?.toSet().orEmpty()
                    val missingProfileUids = mutableSetOf<String>()

                    val immediateList = withContext(Dispatchers.Default) {
                        val decoded = snapshot.documents.mapNotNull { doc ->
                            runCatching {
                                val encLoc = doc.toObject(UserLocation::class.java) ?: return@runCatching null
                                val uid = encLoc.uid.ifBlank { doc.id }
                                if (uid.isBlank()) return@runCatching null
                                if (uid in pendingRemovedUids) return@runCatching null
                                if (allowedIds.isNotEmpty() && uid !in allowedIds) return@runCatching null

                                val plain = CryptoHelper.decrypt(
                                    encLoc.encryptedPayload,
                                    encLoc.iv,
                                    masterKey
                                ) ?: return@runCatching null

                                val parts = plain.split("|")
                                if (parts.size < 5) return@runCatching null

                                val lat = parts[0].toDoubleOrNull() ?: return@runCatching null
                                val lng = parts[1].toDoubleOrNull() ?: return@runCatching null
                                if (!isValidCoordinate(lat, lng)) return@runCatching null

                                val speed = parts[2].toFloatOrNull()
                                    ?.takeIf { it.isFinite() }
                                    ?.coerceIn(0f, 190f)
                                    ?: 0f
                                val battery = (parts[3].toIntOrNull() ?: 100).coerceIn(0, 100)
                                val charging = parts[4].toBooleanStrictOrNull() ?: false

                                val profile = userProfilesCache[uid]
                                if (profile == null) {
                                    missingProfileUids.add(uid)
                                }
                                val accountName = profile?.name?.takeIf { it.isNotBlank() }
                                    ?: if (uid == currentUserId) resolveMyAccountName() else "Ahli Keluarga"
                                val displayName = resolveEffectiveDisplayName(uid, accountName)
                                val cacheKey = gridKeyFor(lat, lng)
                                val cachedAddress = addressCache[cacheKey]
                                    ?: String.format(Locale.US, "%.4f, %.4f", lat, lng)

                                DecryptedMemberLocation(
                                    uid = uid,
                                    name = displayName,
                                    photoUrl = profile?.photoUrl.orEmpty(),
                                    latitude = lat,
                                    longitude = lng,
                                    speedKmh = speed,
                                    batteryLevel = battery,
                                    isCharging = charging,
                                    updatedAt = encLoc.updatedAt,
                                    addressText = cachedAddress
                                )
                            }.getOrNull()
                        }
                        sortMembersStably(decoded)
                    }

                    _uiState.update { state ->
                        val updatedSelected = state.selectedMember?.let { sel ->
                            immediateList.find { it.uid == sel.uid }
                        } ?: immediateList.firstOrNull()

                        state.copy(
                            members = immediateList,
                            selectedMember = updatedSelected
                        )
                    }

                    if (missingProfileUids.isNotEmpty()) {
                        fetchMissingUserProfilesAsync(missingProfileUids)
                    }

                    // Diasingkan daripada locationsProcessJob supaya kemas kini GPS laju tidak membunuh Geocoder
                    if (immediateList.isNotEmpty() && isNetworkAvailable()) {
                        enrichAddressesAsync(immediateList)
                    }
                }
            }

        // 2. Zon Selamat Keluarga
        placesListener = db.collection("families").document(familyId)
            .collection("places")
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    handleFirestoreListenerError(error, "Zon Selamat")
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener

                val familyPlaces = snapshot.documents.mapNotNull { doc ->
                    runCatching {
                        val parsed = doc.toObject(SafePlace::class.java) ?: return@runCatching null
                        val safeId = parsed.placeId.trim().ifBlank { doc.id }
                        if (safeId.isBlank()) return@runCatching null
                        parsed.copy(
                            placeId = safeId,
                            name = parsed.name.trim().ifBlank { "Zon Selamat" },
                            isPrivate = false
                        )
                    }.getOrNull()
                }.distinctBy { it.placeId }

                _uiState.update { it.copy(safePlaces = familyPlaces) }

                viewModelScope.launch(Dispatchers.IO) {
                    runCatching { secureStorage.saveFamilyPlaces(familyPlaces) }
                    if (_uiState.value.isTrackingEnabled) {
                        GeofenceManagerHelper.registerGeofencesSuspend(
                            context = appContext,
                            places = familyPlaces,
                            forceRefresh = false
                        )
                    }
                }
            }

        // 3. Log Aktiviti Keluarga & Amaran Masa Nyata
        alertsListener = db.collection("families").document(familyId)
            .collection("alerts")
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .limit(100)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    handleFirestoreListenerError(error, "Aktiviti")
                    return@addSnapshotListener
                }
                if (snapshot == null) return@addSnapshotListener

                val logs = snapshot.documents.mapNotNull { doc ->
                    runCatching {
                        ActivityLogItem(
                            id = doc.id,
                            type = doc.getString("type") ?: "INFO",
                            senderId = doc.getString("senderId").orEmpty(),
                            senderName = doc.getString("senderName") ?: "Ahli",
                            message = doc.getString("message").orEmpty(),
                            timestamp = readTimestampMs(doc)
                        )
                    }.getOrNull()
                }
                _uiState.update { it.copy(activityLogs = logs) }

                if (isInitialAlertsSnapshot) {
                    synchronized(processedAlertLock) {
                        for (doc in snapshot.documents) {
                            recordProcessedAlertIdLocked(doc.id)
                        }
                    }
                    isInitialAlertsSnapshot = false
                    return@addSnapshotListener
                }

                val now = System.currentTimeMillis()
                for (change in snapshot.documentChanges) {
                    if (change.type != DocumentChange.Type.ADDED) continue
                    val doc = change.document
                    val alreadySeen = synchronized(processedAlertLock) {
                        if (processedAlertIds.contains(doc.id)) {
                            true
                        } else {
                            recordProcessedAlertIdLocked(doc.id)
                            false
                        }
                    }
                    if (alreadySeen) continue

                    val timestamp = readTimestampMs(doc)
                    val ageMs = if (timestamp > 0L) (now - timestamp) else 0L
                    val senderId = doc.getString("senderId").orEmpty()
                    val targetUid = doc.getString("targetUid").orEmpty()
                    val alertType = doc.getString("type").orEmpty()
                    val msg = doc.getString("message").orEmpty()

                    if ((alertType == "RING" || alertType == "RING_DEVICE") &&
                        targetUid == currentUserId &&
                        senderId != currentUserId
                    ) {
                        if (ageMs <= RING_MAX_AGE_MS) {
                            DeviceRingerHelper.ringLoudlyFor15Seconds(appContext)
                            _uiState.update { it.copy(statusMessage = msg) }
                        }
                        continue
                    }

                    if (senderId == currentUserId) continue

                    when (alertType) {
                        "SOS", "CRASH" -> {
                            if (ageMs <= SOS_MAX_AGE_MS) {
                                DeviceRingerHelper.ringLoudlyFor15Seconds(appContext)
                                _uiState.update { it.copy(activeSosAlert = msg) }
                            }
                        }
                        "CHECKIN", "BATTERY", "SPEED", "GEOFENCE", "STOP_ALERT" -> {
                            if (ageMs <= ROUTINE_ALERT_MAX_AGE_MS) {
                                _uiState.update { it.copy(statusMessage = msg) }
                            }
                        }
                    }
                }
            }
    }

    private fun recordProcessedAlertIdLocked(id: String) {
        processedAlertIds.add(id)
        if (processedAlertIds.size > MAX_PROCESSED_ALERT_IDS) {
            val iter = processedAlertIds.iterator()
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
    }

    private fun fetchMissingUserProfilesAsync(uids: Collection<String>) {
        val now = SystemClock.elapsedRealtime()
        val toFetch = uids.filter { uid ->
            if (uid.isBlank() || userProfilesCache.containsKey(uid)) return@filter false
            val lastFail = profileFetchFailMs[uid] ?: 0L
            if (lastFail > 0L && (now - lastFail) < FAILURE_COOLDOWN_MS) return@filter false
            inFlightProfileUids.add(uid)
        }
        if (toFetch.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                var anyUpdated = false
                coroutineScope {
                    toFetch.map { uid ->
                        async {
                            try {
                                val user = withTimeoutOrNull(2_500L) {
                                    db.collection("users").document(uid).get().await()
                                        .toObject(User::class.java)
                                }
                                if (user != null) {
                                    userProfilesCache[uid] = user
                                    profileFetchFailMs.remove(uid)
                                    if (uid == currentUserId && user.name.isNotBlank()) {
                                        secureStorage.saveCachedUserName(user.name)
                                    }
                                    anyUpdated = true
                                } else {
                                    profileFetchFailMs[uid] = SystemClock.elapsedRealtime()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                profileFetchFailMs[uid] = SystemClock.elapsedRealtime()
                            } finally {
                                inFlightProfileUids.remove(uid)
                            }
                        }
                    }.awaitAll()
                }

                if (anyUpdated) {
                    val myLatestAccountName = resolveMyAccountName()
                    _uiState.update { state ->
                        val refreshed = state.members.map { m ->
                            val cached = userProfilesCache[m.uid] ?: return@map m
                            val baseName = cached.name.takeIf { it.isNotBlank() } ?: m.name
                            val effectiveName = resolveEffectiveDisplayName(m.uid, baseName)
                            val photo = cached.photoUrl.ifBlank { m.photoUrl }
                            m.copy(name = effectiveName, photoUrl = photo)
                        }
                        val updatedSelected = state.selectedMember?.let { sel ->
                            refreshed.find { it.uid == sel.uid }
                        } ?: refreshed.firstOrNull()
                        state.copy(
                            myAccountName = myLatestAccountName,
                            members = refreshed,
                            selectedMember = updatedSelected
                        )
                    }
                }
            } finally {
                toFetch.forEach { inFlightProfileUids.remove(it) }
            }
        }
    }

    private fun enrichAddressesAsync(membersSnapshot: List<DecryptedMemberLocation>) {
        val now = SystemClock.elapsedRealtime()
        val pendingCoords = linkedMapOf<String, Pair<Double, Double>>()

        for (member in membersSnapshot) {
            val key = gridKeyFor(member.latitude, member.longitude)
            if (addressCache.containsKey(key)) continue
            val lastFail = geocodeFailMs[key] ?: 0L
            if (lastFail > 0L && (now - lastFail) < FAILURE_COOLDOWN_MS) continue
            if (inFlightGeocodeKeys.add(key)) {
                pendingCoords[key] = member.latitude to member.longitude
            }
        }
        if (pendingCoords.isEmpty()) return

        viewModelScope.launch(Dispatchers.IO) {
            val resolvedMap = ConcurrentHashMap<String, String>()
            try {
                coroutineScope {
                    pendingCoords.entries.map { (key, latLng) ->
                        async {
                            try {
                                val resolved = resolveAddressFast(latLng.first, latLng.second, key)
                                if (resolved != null) {
                                    resolvedMap[key] = resolved
                                    geocodeFailMs.remove(key)
                                } else {
                                    geocodeFailMs[key] = SystemClock.elapsedRealtime()
                                }
                            } finally {
                                inFlightGeocodeKeys.remove(key)
                            }
                        }
                    }.awaitAll()
                }

                if (resolvedMap.isNotEmpty()) {
                    // Hanya tampal medan addressText pada ahli yang masih berada di grid sama (elak tindih koordinat baharu)
                    _uiState.update { state ->
                        var changed = false
                        val patched = state.members.map { member ->
                            val currentKey = gridKeyFor(member.latitude, member.longitude)
                            val newAddr = resolvedMap[currentKey]
                            if (newAddr != null && newAddr != member.addressText) {
                                changed = true
                                member.copy(addressText = newAddr)
                            } else {
                                member
                            }
                        }
                        if (!changed) {
                            state
                        } else {
                            val updatedSelected = state.selectedMember?.let { sel ->
                                patched.find { it.uid == sel.uid }
                            } ?: patched.firstOrNull()
                            state.copy(members = patched, selectedMember = updatedSelected)
                        }
                    }
                }
            } finally {
                pendingCoords.keys.forEach { inFlightGeocodeKeys.remove(it) }
            }
        }
    }

    private suspend fun resolveAddressFast(lat: Double, lng: Double, cacheKey: String): String? {
        addressCache[cacheKey]?.let { return it }
        if (!Geocoder.isPresent()) return null

        val geocoded = withTimeoutOrNull(2_500L) {
            try {
                val geocoder = Geocoder(appContext, Locale("ms", "MY"))
                val results: List<Address>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    suspendCancellableCoroutine { cont ->
                        try {
                            geocoder.getFromLocation(lat, lng, 1, object : Geocoder.GeocodeListener {
                                override fun onGeocode(addresses: MutableList<Address>) {
                                    if (cont.isActive) cont.resume(addresses)
                                }

                                override fun onError(errorMessage: String?) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            })
                        } catch (_: Exception) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                } else {
                    withContext(Dispatchers.IO) {
                        @Suppress("DEPRECATION")
                        geocoder.getFromLocation(lat, lng, 1)
                    }
                }

                val addr = results?.firstOrNull() ?: return@withTimeoutOrNull null
                val formatted = listOfNotNull(
                    addr.thoroughfare,
                    addr.locality ?: addr.subAdminArea,
                    addr.adminArea
                )
                    .distinct()
                    .joinToString(", ")
                    .ifBlank { addr.getAddressLine(0).orEmpty() }
                    .trim()
                    .take(200)

                formatted.takeIf { it.isNotBlank() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

        if (geocoded != null) {
            if (addressCache.size >= MAX_ADDRESS_CACHE_SIZE) {
                addressCache.clear()
            }
            addressCache[cacheKey] = geocoded
        }
        return geocoded
    }

    fun refreshSystemGeofences(forceRefresh: Boolean = false) {
        if (!_uiState.value.isTrackingEnabled) return
        viewModelScope.launch(Dispatchers.IO) {
            val places = _uiState.value.safePlaces.ifEmpty {
                runCatching { secureStorage.getFamilyPlaces() }.getOrDefault(emptyList())
            }
            GeofenceManagerHelper.registerGeofencesSuspend(
                context = appContext,
                places = places,
                forceRefresh = forceRefresh
            )
        }
    }

    fun setMapStyleMode(mode: Int) {
        _uiState.update { it.copy(mapStyleMode = mode.coerceIn(0, 2)) }
    }

    fun setCameraFollowing(following: Boolean) {
        _uiState.update { it.copy(isCameraFollowing = following) }
    }

    fun markAutoStartConfigured() {
        _uiState.update { it.copy(isAutoStartConfigured = true) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { secureStorage.setAutoStartConfigured(true) }
        }
    }

    fun selectMember(member: DecryptedMemberLocation) {
        _uiState.update { it.copy(selectedMember = member) }
    }

    fun setMemberNickname(targetUid: String, nickname: String) {
        if (targetUid.isBlank()) return
        val cleanNickname = nickname.trim().take(40)
        secureStorage.saveMemberNickname(targetUid, cleanNickname)
        val updatedMap = secureStorage.getMemberNicknames()

        val baseAccountName = if (targetUid == currentUserId) {
            resolveMyAccountName()
        } else {
            userProfilesCache[targetUid]?.name?.takeIf { it.isNotBlank() } ?: "Ahli Keluarga"
        }
        val effectiveName = if (cleanNickname.isNotEmpty()) cleanNickname else baseAccountName

        _uiState.update { state ->
            val updatedMembers = state.members.map { m ->
                if (m.uid == targetUid) m.copy(name = effectiveName) else m
            }
            val updatedSelected = state.selectedMember?.let { sel ->
                if (sel.uid == targetUid) sel.copy(name = effectiveName) else sel
            }
            val updatedHistoryMember = state.historyTargetMember?.let { hm ->
                if (hm.uid == targetUid) hm.copy(name = effectiveName) else hm
            }
            val updatedHistoryOwner = if (state.historyTargetMember?.uid == targetUid) {
                effectiveName
            } else {
                state.historyOwnerName
            }
            state.copy(
                memberNicknames = updatedMap,
                members = updatedMembers,
                selectedMember = updatedSelected,
                historyTargetMember = updatedHistoryMember,
                historyOwnerName = updatedHistoryOwner,
                statusMessage = if (cleanNickname.isNotEmpty()) {
                    "Nama panggilan ditukar ke '$cleanNickname'."
                } else {
                    "Nama panggilan dipulihkan ke '$baseAccountName'."
                }
            )
        }
    }

    fun load24HourRoute(member: DecryptedMemberLocation, dayOffset: Int = 0) {
        val safeOffset = dayOffset.coerceIn(0, 6)
        historyLoadJob?.cancel()

        // Segerakkan barisan luar talian di latar belakang tanpa menyekat paparan laluan
        if (member.uid == currentUserId) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { locationRepository.flushOfflineRouteQueue(appContext) }
            }
        }

        _uiState.update {
            it.copy(
                selectedMember = member,
                historyTargetMember = member,
                historyOwnerName = member.name,
                historyDayOffset = safeOffset,
                isLoadingHistory = true
            )
        }

        historyLoadJob = viewModelScope.launch {
            try {
                val startCal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                    add(Calendar.DAY_OF_YEAR, -safeOffset)
                }
                val startOfDayMs = startCal.timeInMillis
                val endOfDayMs = if (safeOffset == 0) {
                    System.currentTimeMillis()
                } else {
                    (startCal.clone() as Calendar).apply {
                        add(Calendar.DAY_OF_YEAR, 1)
                    }.timeInMillis - 1L
                }

                val dayLabel = when (safeOffset) {
                    0 -> "Hari Ini"
                    1 -> "Semalam"
                    else -> SimpleDateFormat("dd MMM", Locale("ms", "MY")).format(Date(startOfDayMs))
                }

                val points = locationRepository.getHistoryForRange(
                    targetUid = member.uid,
                    startTimeMs = startOfDayMs,
                    endTimeMs = endOfDayMs,
                    context = appContext
                )

                _uiState.update {
                    it.copy(
                        selectedMember = member,
                        historyTargetMember = member,
                        historyOwnerName = member.name,
                        historyDayOffset = safeOffset,
                        isLoadingHistory = false,
                        activeHistoryRoute = if (points.size >= 2) points else emptyList(),
                        statusMessage = if (points.size >= 2) {
                            "Memaparkan ${points.size} titik laluan ${member.name} ($dayLabel)."
                        } else {
                            "Tiada rekod perjalanan mencukupi untuk ${member.name} pada $dayLabel."
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingHistory = false,
                        statusMessage = "Gagal memuat sejarah laluan: ${e.message}"
                    )
                }
            }
        }
    }

    fun selectHistoryDay(dayOffset: Int) {
        val target = _uiState.value.historyTargetMember ?: _uiState.value.selectedMember ?: return
        load24HourRoute(target, dayOffset)
    }

    fun clear24HourRoute() {
        historyLoadJob?.cancel()
        historyLoadJob = null
        _uiState.update {
            it.copy(
                activeHistoryRoute = emptyList(),
                historyOwnerName = null,
                historyTargetMember = null,
                historyDayOffset = 0,
                isLoadingHistory = false
            )
        }
    }

    fun ringMemberDevice(member: DecryptedMemberLocation) {
        val now = SystemClock.elapsedRealtime()
        val lastSent = lastRingSentMsByUid[member.uid] ?: 0L
        if (lastSent > 0L && (now - lastSent) < RING_COOLDOWN_MS) {
            _uiState.update {
                it.copy(statusMessage = "Sila tunggu beberapa saat sebelum membunyikan telefon ${member.name} semula.")
            }
            return
        }
        lastRingSentMsByUid[member.uid] = now

        viewModelScope.launch {
            val res = locationRepository.sendRingRequest(member.uid, member.name)
            res.fold(
                onSuccess = {
                    _uiState.update {
                        it.copy(statusMessage = "Isyarat deringan penggera telah dihantar ke telefon ${member.name}!")
                    }
                },
                onFailure = { err ->
                    lastRingSentMsByUid.remove(member.uid)
                    _uiState.update { it.copy(statusMessage = "Gagal menghantar deringan: ${err.message}") }
                }
            )
        }
    }

    fun updateMyDisplayName(newName: String) {
        val uid = currentUserId
        val cleanName = newName.trim().take(50)
        if (uid.isBlank() || cleanName.isBlank()) return

        val previousAccountName = resolveMyAccountName()
        if (cleanName == previousAccountName) return

        val previousUser = userProfilesCache[uid]
        secureStorage.saveCachedUserName(cleanName)
        userProfilesCache[uid] = (previousUser ?: User(uid = uid)).copy(name = cleanName)
        val effectiveName = resolveEffectiveDisplayName(uid, cleanName)

        _uiState.update { state ->
            val updatedMembers = state.members.map { m ->
                if (m.uid == uid) m.copy(name = effectiveName) else m
            }
            val updatedSelected = state.selectedMember?.let { sel ->
                if (sel.uid == uid) sel.copy(name = effectiveName) else sel
            }
            state.copy(
                myAccountName = cleanName,
                members = updatedMembers,
                selectedMember = updatedSelected
            )
        }

        viewModelScope.launch {
            familyRepository.updateDisplayName(cleanName).fold(
                onSuccess = {
                    _uiState.update { it.copy(statusMessage = "Nama akaun berjaya ditukar ke '$cleanName'.") }
                },
                onFailure = { err ->
                    // Pulihkan nama asal (rollback) jika pelayan gagal menyimpan
                    secureStorage.saveCachedUserName(previousAccountName)
                    if (previousUser != null) {
                        userProfilesCache[uid] = previousUser
                    } else {
                        userProfilesCache[uid] = User(uid = uid, name = previousAccountName)
                    }
                    val restoredEffective = resolveEffectiveDisplayName(uid, previousAccountName)
                    _uiState.update { state ->
                        val restoredMembers = state.members.map { m ->
                            if (m.uid == uid) m.copy(name = restoredEffective) else m
                        }
                        val restoredSelected = state.selectedMember?.let { sel ->
                            if (sel.uid == uid) sel.copy(name = restoredEffective) else sel
                        }
                        state.copy(
                            myAccountName = previousAccountName,
                            members = restoredMembers,
                            selectedMember = restoredSelected,
                            statusMessage = "Gagal menyimpan ke pelayan: ${err.message}"
                        )
                    }
                }
            )
        }
    }

    fun removeMember(member: DecryptedMemberLocation) {
        val familyId = secureStorage.getFamilyId() ?: return
        val isOwner = _uiState.value.familyGroup?.ownerId == currentUserId
        if (!isOwner || member.uid == currentUserId) {
            _uiState.update { it.copy(statusMessage = "Hanya ketua keluarga boleh mengeluarkan ahli lain.") }
            return
        }

        pendingRemovedUids.add(member.uid)
        viewModelScope.launch {
            familyRepository.removeMemberFromFamily(familyId, member.uid).fold(
                onSuccess = {
                    _uiState.update { state ->
                        val remaining = state.members.filter { m -> m.uid != member.uid }
                        val updatedSelected = if (state.selectedMember?.uid == member.uid) {
                            remaining.firstOrNull()
                        } else {
                            state.selectedMember
                        }
                        val clearHistory = state.historyTargetMember?.uid == member.uid
                        state.copy(
                            members = remaining,
                            selectedMember = updatedSelected,
                            activeHistoryRoute = if (clearHistory) emptyList() else state.activeHistoryRoute,
                            historyOwnerName = if (clearHistory) null else state.historyOwnerName,
                            historyTargetMember = if (clearHistory) null else state.historyTargetMember,
                            historyDayOffset = if (clearHistory) 0 else state.historyDayOffset,
                            statusMessage = "${member.name} telah dikeluarkan daripada kumpulan."
                        )
                    }
                },
                onFailure = { err ->
                    pendingRemovedUids.remove(member.uid)
                    _uiState.update { it.copy(statusMessage = "Gagal mengeluarkan ahli: ${err.message}") }
                }
            )
        }
    }

    fun leaveCurrentFamily(onLeftSuccess: () -> Unit) {
        val familyId = secureStorage.getFamilyId() ?: return
        if (_uiState.value.isLeavingFamily) return
        _uiState.update { it.copy(isLeavingFamily = true) }

        viewModelScope.launch {
            disableActiveViewingJob?.cancel()
            disableActiveViewingJob = null
            resetActiveViewingImmediate(familyId)

            familyRepository.leaveFamily(familyId).fold(
                onSuccess = {
                    removeAllListeners()
                    historyLoadJob?.cancel()
                    detachOfflineRegionSafely()
                    GeofenceManagerHelper.clearGeofencesSuspend(appContext, clearSavedState = true)
                    runCatching { LocationTrackingService.stop(appContext) }
                    secureStorage.clearSession()
                    _uiState.update { it.copy(isLeavingFamily = false) }
                    withContext(Dispatchers.Main.immediate) {
                        onLeftSuccess()
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isLeavingFamily = false,
                            statusMessage = "Gagal keluar kumpulan: ${err.message}"
                        )
                    }
                }
            )
        }
    }

    fun cleanupBeforeSignOut() {
        disableActiveViewingJob?.cancel()
        disableActiveViewingJob = null
        historyLoadJob?.cancel()
        historyLoadJob = null
        removeAllListeners()
        detachOfflineRegionSafely()

        val familyId = secureStorage.getFamilyId()
        val uid = currentUserId
        if (!familyId.isNullOrBlank() &&
            uid.isNotBlank() &&
            auth.currentUser != null &&
            (currentRemoteActiveViewerUid.isBlank() || currentRemoteActiveViewerUid == uid)
        ) {
            // Hantar terus tanpa bergantung kepada viewModelScope yang mungkin dibatalkan semasa navigasi log keluar
            runCatching {
                db.collection("families").document(familyId)
                    .update(
                        mapOf(
                            "activeViewingUntil" to 0L,
                            "activeViewerUid" to ""
                        )
                    )
            }
        }
        lastActiveViewSentMs = 0L
        currentRemoteActiveViewerUid = ""
        GeofenceManagerHelper.clearGeofencesAsync(appContext, clearSavedState = true)
    }

    fun toggleTracking(enabled: Boolean) {
        secureStorage.setTrackingEnabled(enabled)
        _uiState.update {
            it.copy(
                isTrackingEnabled = enabled,
                statusMessage = if (enabled) "Perkongsian GPS disambung semula." else "Perkongsian GPS dijeda sementara."
            )
        }
        if (enabled) {
            runCatching { LocationTrackingService.start(appContext) }
            refreshSystemGeofences(forceRefresh = true)
        } else {
            runCatching { LocationTrackingService.stop(appContext) }
            GeofenceManagerHelper.clearGeofencesAsync(appContext, clearSavedState = false)
        }
    }

    fun toggleLowBatteryAlert(enabled: Boolean) {
        secureStorage.setLowBatteryAlertEnabled(enabled)
        _uiState.update { it.copy(lowBatteryAlertEnabled = enabled) }
    }

    fun toggleSpeedAlert(enabled: Boolean) {
        secureStorage.setSpeedAlertEnabled(enabled)
        _uiState.update { it.copy(speedAlertEnabled = enabled) }
    }

    fun setSpeedLimit(limitKmh: Float) {
        val safeLimit = limitKmh.coerceIn(80f, 140f)
        secureStorage.setSpeedLimitKmh(safeLimit)
        _uiState.update { it.copy(speedLimitKmh = safeLimit) }
    }

    fun toggleExtendedStopAlert(enabled: Boolean) {
        secureStorage.setExtendedStopAlertEnabled(enabled)
        _uiState.update { it.copy(extendedStopAlertEnabled = enabled) }
    }

    fun setExtendedStopMinutes(minutes: Int) {
        secureStorage.setExtendedStopMinutes(minutes)
        _uiState.update { it.copy(extendedStopMinutes = minutes) }
    }

    fun sendSafeCheckIn() {
        if (_uiState.value.isSendingCheckIn) return
        val me = _uiState.value.members.find { it.uid == currentUserId }
        val senderName = resolveMyAccountName()
        val address = (me?.addressText?.trim()?.ifBlank { "lokasi terkini" } ?: "lokasi terkini").take(200)

        _uiState.update { it.copy(isSendingCheckIn = true) }
        viewModelScope.launch {
            locationRepository.sendSafeCheckIn(senderName, address).fold(
                onSuccess = {
                    _uiState.update {
                        it.copy(
                            isSendingCheckIn = false,
                            statusMessage = "Status 'Saya Selamat' di $address telah dihantar!"
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isSendingCheckIn = false,
                            statusMessage = "Gagal menghantar status: ${err.message}"
                        )
                    }
                }
            )
        }
    }

    @SuppressLint("MissingPermission")
    fun triggerSos(customPrefix: String = "") {
        if (_uiState.value.isSendingSos) return
        val baseName = resolveMyAccountName()
        val senderName = if (customPrefix.isNotBlank()) {
            "$customPrefix ($baseName)"
        } else {
            baseName
        }

        _uiState.update { it.copy(isSendingSos = true) }
        viewModelScope.launch {
            val me = _uiState.value.members.find { it.uid == currentUserId }
            var lat = me?.latitude ?: 0.0
            var lng = me?.longitude ?: 0.0

            // Sandaran FusedLocation jika lokasi sendiri belum sempat turun ke uiState
            if (!isValidCoordinate(lat, lng) && PermissionHelper.hasFineLocation(appContext)) {
                val lastLoc = withTimeoutOrNull(1_500L) {
                    runCatching {
                        LocationServices.getFusedLocationProviderClient(appContext).lastLocation.await()
                    }.getOrNull()
                }
                if (lastLoc != null && isValidCoordinate(lastLoc.latitude, lastLoc.longitude)) {
                    lat = lastLoc.latitude
                    lng = lastLoc.longitude
                }
            }

            locationRepository.sendSosAlert(senderName, lat, lng).fold(
                onSuccess = {
                    _uiState.update {
                        it.copy(
                            isSendingSos = false,
                            statusMessage = "Amaran kecemasan SOS telah dihantar kepada semua ahli keluarga!"
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isSendingSos = false,
                            statusMessage = "Gagal menghantar SOS: ${err.message}"
                        )
                    }
                }
            )
        }
    }

    fun addSafePlace(name: String, lat: Double, lng: Double, radiusMeters: Float) {
        val uid = currentUserId
        val familyId = secureStorage.getFamilyId() ?: return
        val cleanName = name.trim().take(60)
        if (uid.isBlank() || cleanName.isBlank()) return

        if (!isValidCoordinate(lat, lng)) {
            _uiState.update { it.copy(statusMessage = "Koordinat lokasi zon tidak sah.") }
            return
        }
        if (_uiState.value.safePlaces.size >= GeofenceManagerHelper.MAX_GEOFENCES) {
            _uiState.update {
                it.copy(statusMessage = "Had maksimum ${GeofenceManagerHelper.MAX_GEOFENCES} zon selamat telah dicapai.")
            }
            return
        }

        val safeRadius = radiusMeters.takeIf { it.isFinite() }?.coerceIn(50f, 1000f) ?: 150f

        viewModelScope.launch {
            try {
                val docRef = db.collection("families").document(familyId).collection("places").document()
                val place = SafePlace(
                    placeId = docRef.id,
                    name = cleanName,
                    latitude = lat,
                    longitude = lng,
                    radiusMeters = safeRadius,
                    createdBy = uid,
                    isPrivate = false
                )
                val saved = withTimeoutOrNull(FIRESTORE_WRITE_TIMEOUT_MS) {
                    docRef.set(place).await()
                    true
                }
                _uiState.update {
                    it.copy(
                        statusMessage = if (saved == true) {
                            "Zon selamat '${place.name}' berjaya ditambah."
                        } else {
                            "Zon '${place.name}' disimpan sementara dan akan disegerakkan apabila internet pulih."
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(statusMessage = "Gagal menambah zon: ${e.message}") }
            }
        }
    }

    fun updateSafePlace(place: SafePlace, newName: String, newRadiusMeters: Float) {
        val familyId = secureStorage.getFamilyId() ?: return
        val cleanName = newName.trim().take(60)
        if (place.placeId.isBlank() || cleanName.isBlank()) return
        val safeRadius = newRadiusMeters.takeIf { it.isFinite() }?.coerceIn(50f, 1000f) ?: 150f

        viewModelScope.launch {
            try {
                val updated = withTimeoutOrNull(FIRESTORE_WRITE_TIMEOUT_MS) {
                    db.collection("families").document(familyId)
                        .collection("places").document(place.placeId)
                        .update(
                            mapOf(
                                "name" to cleanName,
                                "radiusMeters" to safeRadius
                            )
                        )
                        .await()
                    true
                }
                _uiState.update {
                    it.copy(
                        statusMessage = if (updated == true) {
                            "Zon '$cleanName' berjaya dikemas kini."
                        } else {
                            "Perubahan zon '$cleanName' akan disegerakkan apabila internet pulih."
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(statusMessage = "Gagal mengemas kini zon: ${e.message}") }
            }
        }
    }

    fun deleteSafePlace(place: SafePlace) {
        val familyId = secureStorage.getFamilyId() ?: return
        if (place.placeId.isBlank()) return

        viewModelScope.launch {
            try {
                val deleted = withTimeoutOrNull(FIRESTORE_WRITE_TIMEOUT_MS) {
                    db.collection("families").document(familyId)
                        .collection("places").document(place.placeId)
                        .delete()
                        .await()
                    true
                }
                _uiState.update {
                    it.copy(
                        statusMessage = if (deleted == true) {
                            "Zon '${place.name}' telah dipadam."
                        } else {
                            "Pemadaman zon '${place.name}' akan disegerakkan apabila internet pulih."
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(statusMessage = "Gagal memadam zon: ${e.message}") }
            }
        }
    }

    fun downloadOfflineMapAround(latitude: Double, longitude: Double) {
        if (!isValidCoordinate(latitude, longitude)) {
            _uiState.update {
                it.copy(offlineMapStatus = "Koordinat lokasi tidak sah untuk muat turun peta.")
            }
            return
        }
        if (!OfflineRouteQueueHelper.isNetworkAvailable(appContext)) {
            _uiState.update {
                it.copy(
                    offlineMapStatus = "Tiada sambungan internet untuk memuat turun peta.",
                    statusMessage = "Sila sambung internet untuk memuat turun peta luar talian."
                )
            }
            return
        }
        if (_uiState.value.isDownloadingOfflineMap) return

        // Semua panggilan OfflineManager MapLibre wajib dijalankan pada Dispatchers.Main
        viewModelScope.launch(Dispatchers.Main.immediate) {
            val myToken = ++offlineDownloadToken
            _uiState.update {
                it.copy(
                    isDownloadingOfflineMap = true,
                    offlineMapProgress = null,
                    offlineMapStatus = "Menyediakan jubin peta 10km..."
                )
            }

            val manager = runCatching { OfflineManager.getInstance(appContext) }.getOrElse { err ->
                if (myToken == offlineDownloadToken) {
                    _uiState.update {
                        it.copy(
                            isDownloadingOfflineMap = false,
                            offlineMapProgress = null,
                            offlineMapStatus = "Gagal memulakan pengurus peta: ${err.message}"
                        )
                    }
                }
                return@launch
            }

            // Padam wilayah "Kawasan Semasa" lama secara berjujukan supaya tidak membazir storan
            val existingRegions = listOfflineRegionsOnMain(manager)
            if (myToken != offlineDownloadToken) return@launch

            for (region in existingRegions) {
                val regionName = runCatching {
                    JSONObject(String(region.metadata, Charsets.UTF_8)).optString("name")
                }.getOrDefault("")
                if (regionName == OFFLINE_REGION_NAME) {
                    deleteOfflineRegionOnMain(region)
                    if (myToken != offlineDownloadToken) return@launch
                }
            }

            val northLat = (latitude + 0.08).coerceIn(-85.0, 85.0)
            val southLat = (latitude - 0.08).coerceIn(-85.0, 85.0)
            val eastLng = (longitude + 0.08).coerceIn(-179.9, 179.9)
            val westLng = (longitude - 0.08).coerceIn(-179.9, 179.9)

            val bounds = runCatching {
                LatLngBounds.Builder()
                    .include(LatLng(northLat, eastLng))
                    .include(LatLng(southLat, westLng))
                    .build()
            }.getOrElse { err ->
                if (myToken == offlineDownloadToken) {
                    _uiState.update {
                        it.copy(
                            isDownloadingOfflineMap = false,
                            offlineMapProgress = null,
                            offlineMapStatus = "Sempadan peta tidak sah: ${err.message}"
                        )
                    }
                }
                return@launch
            }

            val pixelRatio = appContext.resources.displayMetrics.density.coerceAtLeast(1f)
            val def = OfflineTilePyramidRegionDefinition(
                "https://tiles.openfreemap.org/styles/liberty",
                bounds,
                10.0,
                15.0,
                pixelRatio
            )
            val meta = JSONObject()
                .put("name", OFFLINE_REGION_NAME)
                .toString()
                .toByteArray(Charsets.UTF_8)

            runCatching {
                manager.createOfflineRegion(
                    def,
                    meta,
                    object : OfflineManager.CreateOfflineRegionCallback {
                        override fun onCreate(region: OfflineRegion) {
                            if (myToken != offlineDownloadToken) {
                                runCatching { region.setDownloadState(OfflineRegion.STATE_INACTIVE) }
                                return
                            }
                            activeOfflineRegion = region
                            region.setObserver(object : OfflineRegion.OfflineRegionObserver {
                                override fun onStatusChanged(status: OfflineRegionStatus) {
                                    if (myToken != offlineDownloadToken) return
                                    if (status.requiredResourceCount <= 0L) return

                                    val pct = (
                                        status.completedResourceCount.toFloat() /
                                            status.requiredResourceCount.toFloat()
                                        ).coerceIn(0f, 1f)

                                    if (status.isComplete) {
                                        runCatching {
                                            region.setObserver(null)
                                            region.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                        }
                                        if (activeOfflineRegion === region) activeOfflineRegion = null
                                        _uiState.update {
                                            it.copy(
                                                isDownloadingOfflineMap = false,
                                                offlineMapProgress = 1f,
                                                offlineMapStatus = "Peta luar talian berjaya disimpan di telefon!",
                                                statusMessage = "Peta luar talian sedia digunakan!"
                                            )
                                        }
                                    } else {
                                        _uiState.update {
                                            it.copy(
                                                offlineMapProgress = pct,
                                                offlineMapStatus = "Memuat turun jubin peta 10km... ${(pct * 100f).roundToInt()}%"
                                            )
                                        }
                                    }
                                }

                                override fun onError(error: OfflineRegionError) {
                                    if (myToken != offlineDownloadToken) return
                                    runCatching {
                                        region.setObserver(null)
                                        region.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                    }
                                    if (activeOfflineRegion === region) activeOfflineRegion = null
                                    _uiState.update {
                                        it.copy(
                                            isDownloadingOfflineMap = false,
                                            offlineMapProgress = null,
                                            offlineMapStatus = "Gagal muat turun: ${error.message}"
                                        )
                                    }
                                }

                                override fun mapboxTileCountLimitExceeded(limit: Long) {
                                    if (myToken != offlineDownloadToken) return
                                    runCatching {
                                        region.setObserver(null)
                                        region.setDownloadState(OfflineRegion.STATE_INACTIVE)
                                    }
                                    if (activeOfflineRegion === region) activeOfflineRegion = null
                                    _uiState.update {
                                        it.copy(
                                            isDownloadingOfflineMap = false,
                                            offlineMapProgress = null,
                                            offlineMapStatus = "Had jubin peta luar talian melebihi kuota ($limit)."
                                        )
                                    }
                                }
                            })
                            region.setDownloadState(OfflineRegion.STATE_ACTIVE)
                        }

                        override fun onError(error: String) {
                            if (myToken != offlineDownloadToken) return
                            _uiState.update {
                                it.copy(
                                    isDownloadingOfflineMap = false,
                                    offlineMapProgress = null,
                                    offlineMapStatus = "Gagal muat turun: $error"
                                )
                            }
                        }
                    }
                )
            }.onFailure { err ->
                if (myToken == offlineDownloadToken) {
                    _uiState.update {
                        it.copy(
                            isDownloadingOfflineMap = false,
                            offlineMapProgress = null,
                            offlineMapStatus = "Gagal memulakan muat turun: ${err.message}"
                        )
                    }
                }
            }
        }
    }

    fun cancelOfflineMapDownload() {
        viewModelScope.launch(Dispatchers.Main.immediate) {
            offlineDownloadToken++
            activeOfflineRegion?.let { region ->
                runCatching {
                    region.setObserver(null)
                    region.setDownloadState(OfflineRegion.STATE_INACTIVE)
                }
            }
            activeOfflineRegion = null
            _uiState.update {
                it.copy(
                    isDownloadingOfflineMap = false,
                    offlineMapProgress = null,
                    offlineMapStatus = "Muat turun peta luar talian dibatalkan."
                )
            }
        }
    }

    private suspend fun listOfflineRegionsOnMain(manager: OfflineManager): List<OfflineRegion> {
        return withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine { cont ->
                runCatching {
                    manager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
                        override fun onList(offlineRegions: Array<OfflineRegion>?) {
                            if (cont.isActive) cont.resume(offlineRegions?.toList().orEmpty())
                        }

                        override fun onError(error: String) {
                            if (cont.isActive) cont.resume(emptyList())
                        }
                    })
                }.onFailure {
                    if (cont.isActive) cont.resume(emptyList())
                }
            }
        }.orEmpty()
    }

    private suspend fun deleteOfflineRegionOnMain(region: OfflineRegion) {
        withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<Unit> { cont ->
                runCatching {
                    region.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                        override fun onDelete() {
                            if (cont.isActive) cont.resume(Unit)
                        }

                        override fun onError(error: String) {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    })
                }.onFailure {
                    if (cont.isActive) cont.resume(Unit)
                }
            }
        }
    }

    private fun detachOfflineRegionSafely() {
        offlineDownloadToken++
        val region = activeOfflineRegion ?: return
        activeOfflineRegion = null
        runCatching {
            region.setObserver(null)
            region.setDownloadState(OfflineRegion.STATE_INACTIVE)
        }
    }

    private suspend fun resetActiveViewingImmediate(familyId: String) {
        val uid = currentUserId
        if (uid.isBlank() || auth.currentUser == null) return
        if (currentRemoteActiveViewerUid.isNotBlank() && currentRemoteActiveViewerUid != uid) return
        lastActiveViewSentMs = 0L
        withTimeoutOrNull(3_000L) {
            runCatching {
                db.collection("families").document(familyId)
                    .update(
                        mapOf(
                            "activeViewingUntil" to 0L,
                            "activeViewerUid" to ""
                        )
                    )
                    .await()
            }
        }
    }

    fun notifyActiveViewing(isViewing: Boolean) {
        val familyId = secureStorage.getFamilyId() ?: return
        val uid = currentUserId
        if (uid.isBlank() || auth.currentUser == null) return

        val now = System.currentTimeMillis()
        if (isViewing) {
            disableActiveViewingJob?.cancel()
            disableActiveViewingJob = null
            if (now - lastActiveViewSentMs < ACTIVE_VIEW_THROTTLE_MS) return

            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val sent = withTimeoutOrNull(5_000L) {
                        db.collection("families").document(familyId)
                            .update(
                                mapOf(
                                    "activeViewingUntil" to (now + 600_000L),
                                    "activeViewerUid" to uid
                                )
                            )
                            .await()
                        true
                    }
                    if (sent == true) {
                        lastActiveViewSentMs = now
                        currentRemoteActiveViewerUid = uid
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        } else {
            // Tangguh 3s supaya pertukaran tab pantas tidak membazir kuota tulis Firestore
            disableActiveViewingJob?.cancel()
            disableActiveViewingJob = viewModelScope.launch(Dispatchers.IO) {
                delay(3_000L)
                if (auth.currentUser == null) return@launch
                if (currentRemoteActiveViewerUid.isNotBlank() && currentRemoteActiveViewerUid != uid) {
                    return@launch
                }
                lastActiveViewSentMs = 0L
                try {
                    withTimeoutOrNull(4_000L) {
                        db.collection("families").document(familyId)
                            .update(
                                mapOf(
                                    "activeViewingUntil" to 0L,
                                    "activeViewerUid" to ""
                                )
                            )
                            .await()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun stopRingerSafely() {
        runCatching {
            val clazz = DeviceRingerHelper::class.java
            val withCtx = clazz.methods.firstOrNull {
                it.name == "stopRinging" &&
                    it.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(it.parameterTypes[0])
            }
            if (withCtx != null) {
                withCtx.invoke(DeviceRingerHelper, appContext)
                return@runCatching
            }
            val noArg = clazz.methods.firstOrNull {
                it.name == "stopRinging" && it.parameterTypes.isEmpty()
            }
            noArg?.invoke(DeviceRingerHelper)
        }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun dismissSosAlert() {
        stopRingerSafely()
        _uiState.update { it.copy(activeSosAlert = null) }
    }

    override fun onCleared() {
        disableActiveViewingJob?.cancel()
        historyLoadJob?.cancel()
        removeAllListeners()
        detachOfflineRegionSafely()
        super.onCleared()
    }

    companion object {
        private const val ACTIVE_VIEW_THROTTLE_MS = 180_000L
        private const val FAILURE_COOLDOWN_MS = 60_000L
        private const val RING_COOLDOWN_MS = 5_000L
        private const val RING_MAX_AGE_MS = 5L * 60_000L
        private const val ROUTINE_ALERT_MAX_AGE_MS = 10L * 60_000L
        private const val SOS_MAX_AGE_MS = 30L * 60_000L
        private const val FIRESTORE_WRITE_TIMEOUT_MS = 8_000L
        private const val MAX_ADDRESS_CACHE_SIZE = 300
        private const val MAX_PROCESSED_ALERT_IDS = 500
        private const val OFFLINE_REGION_NAME = "Kawasan Semasa"
    }
}
