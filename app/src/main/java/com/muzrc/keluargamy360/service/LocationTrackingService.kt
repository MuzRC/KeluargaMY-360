package com.muzrc.keluargamy360.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.muzrc.keluargamy360.KeluargaApp
import com.muzrc.keluargamy360.MainActivity
import com.muzrc.keluargamy360.R
import com.muzrc.keluargamy360.data.local.SecureStorage
import com.muzrc.keluargamy360.data.repository.LocationRepository
import com.muzrc.keluargamy360.util.AppDiagnosticLogHelper
import com.muzrc.keluargamy360.util.BatteryHelper
import com.muzrc.keluargamy360.util.NotificationSoundHelper
import com.muzrc.keluargamy360.util.OfflineRouteQueueHelper
import com.muzrc.keluargamy360.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

class LocationTrackingService : Service(), SensorEventListener {

    private enum class PowerProfile {
        ACTIVE_VIEWING,         // Ahli sedang melihat peta secara langsung: GPS 2.5s (had 10 minit)
        MOVING_CHARGING,        // Bergerak + Dicas: Ultra-agresif GPS 5s
        MOVING_HIGH_BATTERY,    // Bergerak + Bateri >= 50%: Agresif GPS 8s
        MOVING_MEDIUM_BATTERY,  // Bergerak + Bateri 20%-49%: Seimbang GPS 15s
        MOVING_LOW_BATTERY,     // Bergerak + Bateri < 20%: Jimat bergerak 40s
        STATIONARY_NORMAL,      // Berhenti > 2 minit + Bateri >= 20%/Dicas: Tidur 2 minit
        STATIONARY_LOW_BATTERY  // Berhenti > 2 minit + Bateri < 20%: Tidur dalam 4 minit
    }

    private data class PendingLiveUpload(
        val latitude: Double,
        val longitude: Double,
        val speedKmh: Float,
        val batteryLevel: Int,
        val isCharging: Boolean,
        val recordedAtMs: Long,
        val shouldAppendHistory: Boolean
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val uploadMutex = Mutex()
    private val profileLock = Any()
    private val historyLock = Any()
    private val pendingUploadLock = Any()
    private var monitorJob: Job? = null

    private lateinit var secureStorage: SecureStorage
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private lateinit var locationRepository: LocationRepository

    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var isSensorActive = false

    // Android Activity Recognition API (penerima eksplisit patuh Android 14/15) + accelerometer (sandaran)
    private var activityTransitionClient: ActivityRecognitionClient? = null
    private var activityTransitionPendingIntent: PendingIntent? = null
    @Volatile private var isActivityRecognitionActive = false
    @Volatile private var isActivityRecognitionRequestPending = false

    // Anchor GPS & cap masa pengesahan pegun (elak pepijat lokasi terkunci selepas tidur panjang)
    private var lastAnchorLocation: Location? = null
    private var lastAnchorWasFallback: Boolean = false
    private var lastAnchorConfirmedNanos: Long = 0L
    private var lastAnchorConfirmedTimeMs: Long = 0L

    private var lastHistoryLocation: Location? = null
    @Volatile private var lastSuccessfulUploadTimeMs: Long = 0L
    @Volatile private var pendingLiveUpload: PendingLiveUpload? = null

    @Volatile private var lastMovementTimeMs: Long = System.currentTimeMillis()
    @Volatile private var lastConfirmedGpsMoveTimeMs: Long = 0L
    @Volatile private var isInStationaryTripBreak: Boolean = true
    private var serviceStartedAtMs: Long = System.currentTimeMillis()
    private var lastEnteredStationaryMs: Long = 0L
    private var lastDriftFlushTimeMs: Long = 0L
    private var lastSpeedKmh: Float = 0f
    @Volatile private var currentProfile: PowerProfile = PowerProfile.MOVING_HIGH_BATTERY
    private var hasLoggedServiceStart = false

    // Penapis sandaran accelerometer: memerlukan gerakan berterusan >= 8 saat
    private var sustainedMotionStartMs = 0L
    private var lastMotionImpulseMs = 0L

    @Volatile private var sentLowBatteryAlert = false
    @Volatile private var sendingLowBatteryAlert = false
    private var lastSpeedAlertTimeMs: Long = 0L

    // Penapis Anti-Kelajuan Palsu & Anti-Teleport GPS
    private var consecutiveValidMoves: Int = 0
    private var consecutiveSpeedLimitHits: Int = 0
    private var previousMoveBearingDeg: Float? = null
    private var pendingJumpLocation: Location? = null
    private val recentSpeedsKmh = ArrayDeque<Float>()
    @Volatile private var isSystemConfirmedStill: Boolean = false

    // Pemantau Berhenti Lama Di Luar Zon Selamat (Extended Unscheduled Stop Alert)
    private var currentTripDistanceMeters: Float = 0f
    private var currentTripPeakSpeedKmh: Float = 0f
    private var sentStopWarningToDriver: Boolean = false
    private var driverPreWarningSentAtMs: Long = 0L
    @Volatile private var sentExtendedStopToFamily: Boolean = false
    @Volatile private var sendingExtendedStopToFamily: Boolean = false
    private var lastExtendedStopAlertMs: Long = 0L
    private var stopAlertExtraDelayMs: Long = 0L
    private var walkingDetectedStartMs: Long = 0L
    private var accumulatedWalkingMs: Long = 0L
    private var lastWalkingUpdateMs: Long = 0L
    private var stopSnoozeReceiver: BroadcastReceiver? = null

    // Mod Active Viewing (GPS 2.5s automatik luput selepas 10 minit)
    private var familyWatchListener: ListenerRegistration? = null
    private var listeningFamilyId: String? = null
    private var listeningUid: String? = null
    @Volatile private var activeViewingUntilMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        serviceStartedAtMs = System.currentTimeMillis()
        lastMovementTimeMs = serviceStartedAtMs
        secureStorage = SecureStorage(this)
        locationRepository = LocationRepository(secureStorage)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        activityTransitionClient = ActivityRecognition.getClient(this)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        NotificationSoundHelper.ensureSafetyAlertChannel(this)
        registerActivityTransitionCallback()
        setupActivityRecognition()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                handleLocationUpdate(loc)
            }
        }

        setupStopSnoozeReceiver()
        setupActiveViewingListener()
        startBackgroundMonitorLoop()
    }

    private fun resolveUserName(): String {
        return FirebaseAuth.getInstance().currentUser?.displayName
            ?.takeIf { it.isNotBlank() }
            ?: secureStorage.getCachedUserName()?.takeIf { it.isNotBlank() }
            ?: "Ahli Keluarga"
    }

    private fun handleLocationUpdate(loc: Location) {
        val now = System.currentTimeMillis()
        val battery = BatteryHelper.getBatteryStatus(this)

        val prevLoc = lastAnchorLocation
        val movedDistance = prevLoc?.distanceTo(loc) ?: 0f

        // Guna cap masa perkakasan GPS sebenar (elak ralat apabila heartbeat baru dihantar)
        val fixAgeMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
        val isFreshFix = fixAgeMs in -5_000L..MAX_FIX_AGE_MS

        // 1. Tapis GPS Drift: isyarat mesti tepat (accuracy <= 35m) & jarak lebih besar daripada ralat GPS
        val isAccurateFix = !loc.hasAccuracy() || loc.accuracy <= MAX_GPS_ACCURACY_METERS
        if (!isAccurateFix && loc.hasAccuracy()) {
            AppDiagnosticLogHelper.recordDiscardedGpsDrift(loc.accuracy)
        }

        // Kes permulaan (prevLoc == null): tolak bacaan tidak tepat/basi supaya tidak jadi anchor rosak
        if (prevLoc == null) {
            val waitedEnoughForFallback = (now - serviceStartedAtMs) >= INITIAL_FALLBACK_WAIT_MS &&
                (!loc.hasAccuracy() || loc.accuracy <= INITIAL_FALLBACK_MAX_ACCURACY_M)
            if (!isFreshFix || (!isAccurateFix && !waitedEnoughForFallback)) {
                return
            }
            lastAnchorLocation = loc
            lastAnchorWasFallback = !isAccurateFix
            lastAnchorConfirmedNanos = loc.elapsedRealtimeNanos
            lastAnchorConfirmedTimeMs = loc.time
            if (isAccurateFix) {
                serviceScope.launch { evaluateFamilyZonesByGps(loc, now) }
            }
            queueAndTriggerLiveUpload(
                loc = loc,
                speedKmh = 0f,
                battery = battery,
                now = now,
                shouldAppendHistory = false
            )
            return
        }

        // Jika anchor awal ialah sandaran kasar (>35m) dan kini dapat isyarat GPS tepat, ganti terus tanpa anggap teleport
        if (lastAnchorWasFallback && isAccurateFix && isFreshFix) {
            lastAnchorLocation = loc
            lastAnchorWasFallback = false
            lastAnchorConfirmedNanos = loc.elapsedRealtimeNanos
            lastAnchorConfirmedTimeMs = loc.time
            pendingJumpLocation = null
            serviceScope.launch { evaluateFamilyZonesByGps(loc, now) }
            queueAndTriggerLiveUpload(
                loc = loc,
                speedKmh = 0f,
                battery = battery,
                now = now,
                shouldAppendHistory = false
            )
            return
        }

        val elapsedSec = computeElapsedSinceAnchorConfirmedSeconds(loc)
        val isFixChronologicallyValid = isFreshFix && elapsedSec >= MIN_ELAPSED_SEC_FOR_SPEED

        val driftThreshold = if (loc.hasAccuracy()) {
            max(MIN_DISPLACEMENT_METERS, loc.accuracy * 1.4f)
        } else {
            MIN_DISPLACEMENT_METERS
        }

        // 1b. Sandaran pengesan Zon Selamat Keluarga (dijalankan di IO thread supaya tidak sekat Main thread)
        if (isAccurateFix && isFreshFix) {
            serviceScope.launch { evaluateFamilyZonesByGps(loc, now) }
        }

        // Jika bacaan tepat mengesahkan masih pegun berhampiran anchor, segarkan cap masa anchor
        // tanpa mengubah koordinat anchor (cegah drift + cegah lokasi terkunci selepas tidur panjang)
        if (isAccurateFix && isFreshFix && movedDistance < driftThreshold) {
            if (loc.elapsedRealtimeNanos > lastAnchorConfirmedNanos) {
                lastAnchorConfirmedNanos = loc.elapsedRealtimeNanos
                lastAnchorConfirmedTimeMs = loc.time
            }
        }

        // 2. Penapis 5-Lapisan Anti-Kelajuan Palsu & Anti-Teleport:
        // Lapisan A: Semak kelajuan & ketepatan cip GPS
        val rawGpsSpeedKmh = if (loc.hasSpeed() && loc.speed.isFinite()) {
            (loc.speed * 3.6f).coerceAtLeast(0f)
        } else {
            0f
        }
        val isChipSpeedTrustworthy = rawGpsSpeedKmh <= MAX_PLAUSIBLE_SPEED_KMH &&
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && loc.hasSpeedAccuracy()) {
                val speedErrMps = loc.speedAccuracyMetersPerSecond
                speedErrMps in 0f..2.5f && loc.speed > (speedErrMps * 1.2f)
            } else {
                rawGpsSpeedKmh >= 6f
            }

        // Lapisan B: Kira kelajuan fizikal daripada jarak sebenar / selang masa sejak pengesahan anchor terakhir
        val physicalSpeedKmh = if (
            isAccurateFix &&
            isFixChronologicallyValid &&
            movedDistance >= driftThreshold
        ) {
            (movedDistance / elapsedSec) * 3.6f
        } else {
            0f
        }

        val isTeleportJump = isAccurateFix &&
            isFixChronologicallyValid &&
            movedDistance >= driftThreshold &&
            physicalSpeedKmh > MAX_PLAUSIBLE_SPEED_KMH

        // Pemulihan Anchor: jika 2 bacaan tepat berturut-turut sahkan lokasi baru (cth: keluar terowong)
        var didReanchorAfterJump = false
        if (isTeleportJump) {
            val prevPending = pendingJumpLocation
            val pendingElapsedSec = computeFixElapsedSeconds(prevPending, loc)
            val pendingDist = prevPending?.distanceTo(loc) ?: Float.MAX_VALUE
            val pendingSpeedKmh = if (pendingElapsedSec >= MIN_ELAPSED_SEC_FOR_SPEED) {
                (pendingDist / pendingElapsedSec) * 3.6f
            } else {
                Float.MAX_VALUE
            }

            if (prevPending != null &&
                pendingElapsedSec >= 2.0f &&
                pendingDist <= 250f &&
                pendingSpeedKmh <= MAX_PLAUSIBLE_SPEED_KMH
            ) {
                didReanchorAfterJump = true
                pendingJumpLocation = null
            } else {
                pendingJumpLocation = loc
                if (loc.hasAccuracy()) {
                    AppDiagnosticLogHelper.recordDiscardedGpsDrift(loc.accuracy)
                }
            }
        } else if (isAccurateFix && isFreshFix) {
            pendingJumpLocation = null
        }

        // Selepas selang tidur panjang (>60s), jarak besar (>=60m) tetap dianggap gerakan sah
        // walaupun kelajuan purata sepanjang tempoh tidur tercampur dengan waktu pegun
        val isClearWakeDisplacement = elapsedSec > 60f &&
            movedDistance >= max(driftThreshold * 2f, 60f) &&
            physicalSpeedKmh <= MAX_PLAUSIBLE_SPEED_KMH

        val isPhysicalSpeedPlausible =
            (physicalSpeedKmh in MIN_MOVING_SPEED_KMH..MAX_PLAUSIBLE_SPEED_KMH) ||
                isClearWakeDisplacement

        // Lapisan C: Semak konsistensi arah (elak pantulan GPS ke depan & ke belakang di dalam bangunan)
        val currentBearing = if (movedDistance >= driftThreshold) {
            prevLoc.bearingTo(loc)
        } else {
            null
        }
        val isBounceBack = if (currentBearing != null && previousMoveBearingDeg != null) {
            val diff = abs(((currentBearing - previousMoveBearingDeg!! + 540f) % 360f) - 180f)
            diff >= 150f && movedDistance < 65f
        } else {
            false
        }

        val rawDisplacementValid = isAccurateFix &&
            isFixChronologicallyValid &&
            movedDistance >= driftThreshold &&
            isPhysicalSpeedPlausible &&
            !isTeleportJump &&
            !isBounceBack

        if (rawDisplacementValid) {
            consecutiveValidMoves++
            previousMoveBearingDeg = currentBearing
        } else if (isTeleportJump || isBounceBack || (isAccurateFix && movedDistance < driftThreshold)) {
            consecutiveValidMoves = 0
            if (isTeleportJump || (isAccurateFix && movedDistance < driftThreshold)) {
                recentSpeedsKmh.clear()
                consecutiveSpeedLimitHits = 0
            }
        }

        // Lapisan D: Pengesahan silang Activity Recognition & WAJIB lulus rawDisplacementValid
        val isConfirmedMoving = when {
            !rawDisplacementValid -> false
            isSystemConfirmedStill && movedDistance < 40f -> false
            isClearWakeDisplacement -> true
            consecutiveValidMoves >= 2 -> true
            isChipSpeedTrustworthy && rawGpsSpeedKmh in 12f..MAX_PLAUSIBLE_SPEED_KMH -> true
            else -> false
        }

        // Lapisan E: Kiraan kelajuan selamat + had pecutan + penapis median 3-bacaan
        val speedKmh = if (!isConfirmedMoving || didReanchorAfterJump) {
            0f
        } else {
            val candidateSpeed = when {
                isClearWakeDisplacement && isChipSpeedTrustworthy && rawGpsSpeedKmh >= 4f -> {
                    rawGpsSpeedKmh
                }
                isChipSpeedTrustworthy && rawGpsSpeedKmh >= 4f && physicalSpeedKmh >= 3f -> {
                    minOf(rawGpsSpeedKmh, physicalSpeedKmh * 1.5f)
                }
                physicalSpeedKmh in 4f..MAX_PLAUSIBLE_SPEED_KMH -> {
                    physicalSpeedKmh
                }
                else -> 0f
            }.coerceIn(0f, MAX_PLAUSIBLE_SPEED_KMH)

            val chipAndPhysicsAgree = isChipSpeedTrustworthy &&
                rawGpsSpeedKmh >= 4f &&
                abs(rawGpsSpeedKmh - physicalSpeedKmh) <= max(20f, physicalSpeedKmh * 0.35f)

            val maxPlausibleDelta = (elapsedSec * MAX_ACCEL_KMH_PER_SEC).coerceAtLeast(35f)
            val accelGuardedSpeed = if (
                !chipAndPhysicsAgree &&
                !isClearWakeDisplacement &&
                lastSpeedKmh > 0f &&
                (candidateSpeed - lastSpeedKmh) > maxPlausibleDelta
            ) {
                (lastSpeedKmh + maxPlausibleDelta).coerceAtMost(MAX_PLAUSIBLE_SPEED_KMH)
            } else {
                candidateSpeed
            }

            if (accelGuardedSpeed >= 4f) {
                computeMedianSpeed(accelGuardedSpeed).coerceIn(0f, MAX_PLAUSIBLE_SPEED_KMH)
            } else {
                0f
            }
        }
        lastSpeedKmh = speedKmh

        val shouldUpdateAnchor = isConfirmedMoving || didReanchorAfterJump

        // Kemas kini anchor & statistik perjalanan SEBELUM sekatan uploadMutex
        // supaya jarak harian tidak pernah terhitung berganda semasa rangkaian perlahan
        if (isConfirmedMoving) {
            val isNewTripStart = isInStationaryTripBreak ||
                (lastConfirmedGpsMoveTimeMs > 0L && (now - lastConfirmedGpsMoveTimeMs) >= IDLE_THRESHOLD_MS)

            lastMovementTimeMs = now
            lastConfirmedGpsMoveTimeMs = now
            isInStationaryTripBreak = false

            if (movedDistance >= 60f) {
                sentStopWarningToDriver = false
                driverPreWarningSentAtMs = 0L
                sentExtendedStopToFamily = false
                stopAlertExtraDelayMs = 0L
                accumulatedWalkingMs = 0L
                walkingDetectedStartMs = 0L
            }

            if (isAccurateFix && movedDistance in 10f..5000f) {
                if (isNewTripStart) {
                    currentTripDistanceMeters = movedDistance
                    currentTripPeakSpeedKmh = speedKmh
                } else {
                    currentTripDistanceMeters += movedDistance
                    currentTripPeakSpeedKmh = max(currentTripPeakSpeedKmh, speedKmh)
                }
                val segDist = movedDistance
                val segSpd = speedKmh
                val segElapsed = elapsedSec
                serviceScope.launch {
                    AppDiagnosticLogHelper.recordMovingSegment(
                        context = this@LocationTrackingService,
                        distanceMeters = segDist,
                        speedKmh = segSpd,
                        elapsedSeconds = segElapsed,
                        isNewTripStart = isNewTripStart
                    )
                }
            }
        } else if (didReanchorAfterJump) {
            // Keluar terowong / pemulihan anchor: bangunkan daripada mod tidur serta-merta
            lastMovementTimeMs = now
            lastConfirmedGpsMoveTimeMs = now
            isInStationaryTripBreak = false
        } else if (!isTeleportJump) {
            evaluateExtendedUnscheduledStop(loc, now)
        }

        if (shouldUpdateAnchor) {
            lastAnchorLocation = loc
            lastAnchorWasFallback = false
            lastAnchorConfirmedNanos = loc.elapsedRealtimeNanos
            lastAnchorConfirmedTimeMs = loc.time
        }

        val userName = resolveUserName()

        // 3. Amaran Bateri Lemah (< 15%) — hanya tanda dihantar selepas disahkan berjaya
        if (secureStorage.isLowBatteryAlertEnabled() && battery.level < 15 && !battery.isCharging) {
            if (!sentLowBatteryAlert && !sendingLowBatteryAlert) {
                sendingLowBatteryAlert = true
                val levelSnapshot = battery.level
                serviceScope.launch {
                    try {
                        val res = withTimeoutOrNull(6_000L) {
                            locationRepository.postFamilyAlert(
                                type = "BATTERY",
                                message = "Amaran Bateri: Bateri telefon $userName tinggal $levelSnapshot%!"
                            )
                        }
                        if (res?.isSuccess == true) {
                            sentLowBatteryAlert = true
                        }
                    } finally {
                        sendingLowBatteryAlert = false
                    }
                }
            }
        } else if (battery.level >= 20 || battery.isCharging) {
            sentLowBatteryAlert = false
        }

        // 4. Amaran Had Laju (memerlukan 2 bacaan sah berturut-turut)
        val speedLimit = secureStorage.getSpeedLimitKmh()
        if (secureStorage.isSpeedAlertEnabled() && isConfirmedMoving && speedKmh > speedLimit) {
            consecutiveSpeedLimitHits++
            if (consecutiveSpeedLimitHits >= 2 && now - lastSpeedAlertTimeMs > 600_000L) {
                lastSpeedAlertTimeMs = now
                consecutiveSpeedLimitHits = 0
                val reportedSpeed = speedKmh.roundToInt()
                val reportedLimit = speedLimit.roundToInt()
                serviceScope.launch {
                    withTimeoutOrNull(6_000L) {
                        locationRepository.postFamilyAlert(
                            type = "SPEED",
                            message = "Amaran Had Laju: $userName memandu pada kelajuan $reportedSpeed km/j (Had: $reportedLimit km/j)."
                        )
                    }
                }
            }
        } else if (isAccurateFix) {
            consecutiveSpeedLimitHits = 0
        }

        // 5. Kemas kini profil kuasa adaptif
        evaluatePowerProfile(now, battery.level, battery.isCharging)

        // 6. Tentukan sama ada perlu muat naik langsung / rekod sejarah
        val heartbeatMs = if (currentProfile == PowerProfile.STATIONARY_LOW_BATTERY) {
            HEARTBEAT_LOW_BATTERY_MS
        } else {
            HEARTBEAT_NORMAL_MS
        }
        val elapsedSinceLastSuccess = now - lastSuccessfulUploadTimeMs
        val hasPendingRetry = pendingLiveUpload != null
        val shouldUpload = shouldUpdateAnchor ||
            hasPendingRetry ||
            elapsedSinceLastSuccess >= heartbeatMs

        if (!shouldUpload) return

        val uploadLoc = if (shouldUpdateAnchor) loc else (lastAnchorLocation ?: loc)
        val shouldAppendHistory = isConfirmedMoving && !isTeleportJump && shouldRecordHistoryPoint(uploadLoc)
        queueAndTriggerLiveUpload(
            loc = uploadLoc,
            speedKmh = speedKmh,
            battery = battery,
            now = now,
            shouldAppendHistory = shouldAppendHistory
        )
    }

    private fun shouldRecordHistoryPoint(loc: Location): Boolean {
        synchronized(historyLock) {
            val prevHist = lastHistoryLocation
            val histStepMeters = when (currentProfile) {
                PowerProfile.ACTIVE_VIEWING,
                PowerProfile.MOVING_CHARGING -> 50f
                PowerProfile.MOVING_HIGH_BATTERY -> 65f
                else -> 80f
            }
            if (prevHist == null || prevHist.distanceTo(loc) >= histStepMeters) {
                lastHistoryLocation = loc
                return true
            }
            return false
        }
    }

    private fun queueAndTriggerLiveUpload(
        loc: Location,
        speedKmh: Float,
        battery: BatteryHelper.BatteryStatus,
        now: Long,
        shouldAppendHistory: Boolean
    ) {
        synchronized(pendingUploadLock) {
            val existingHist = pendingLiveUpload?.shouldAppendHistory == true
            pendingLiveUpload = PendingLiveUpload(
                latitude = loc.latitude,
                longitude = loc.longitude,
                speedKmh = speedKmh,
                batteryLevel = battery.level,
                isCharging = battery.isCharging,
                recordedAtMs = now,
                shouldAppendHistory = shouldAppendHistory || existingHist
            )
        }
        drainPendingLiveUploadAsync()
    }

    private fun drainPendingLiveUploadAsync() {
        serviceScope.launch {
            if (!uploadMutex.tryLock()) return@launch
            try {
                while (isActive) {
                    val payload = synchronized(pendingUploadLock) {
                        val current = pendingLiveUpload
                        pendingLiveUpload = null
                        current
                    } ?: break

                    val isOnline = OfflineRouteQueueHelper.isNetworkAvailable(this@LocationTrackingService)
                    if (isOnline) {
                        val liveSent = locationRepository.uploadEncryptedLocation(
                            latitude = payload.latitude,
                            longitude = payload.longitude,
                            speedKmh = payload.speedKmh,
                            batteryLevel = payload.batteryLevel,
                            isCharging = payload.isCharging,
                            context = this@LocationTrackingService
                        )
                        if (liveSent) {
                            lastSuccessfulUploadTimeMs = System.currentTimeMillis()
                            locationRepository.flushOfflineRouteQueue(this@LocationTrackingService)
                        } else {
                            // Kekalkan untuk cubaan semula apabila rangkaian pulih jika tiada titik baharu menggantikannya
                            restorePendingLiveIfEmpty(payload.copy(shouldAppendHistory = false))
                        }
                    } else {
                        restorePendingLiveIfEmpty(payload.copy(shouldAppendHistory = false))
                        AppDiagnosticLogHelper.logSyncIssue(
                            context = this@LocationTrackingService,
                            operation = "Lokasi Langsung",
                            reason = "Tiada sambungan internet"
                        )
                    }

                    if (payload.shouldAppendHistory) {
                        locationRepository.appendHistoryPoint(
                            latitude = payload.latitude,
                            longitude = payload.longitude,
                            context = this@LocationTrackingService,
                            recordedAtMs = payload.recordedAtMs
                        )
                    }

                    // Jika luar talian, berhenti sementara dan tunggu monitorJob / bacaan seterusnya
                    if (!isOnline) break
                }
            } finally {
                uploadMutex.unlock()
            }
        }
    }

    private fun restorePendingLiveIfEmpty(fallback: PendingLiveUpload) {
        synchronized(pendingUploadLock) {
            if (pendingLiveUpload == null) {
                pendingLiveUpload = fallback
            }
        }
    }

    private fun computeElapsedSinceAnchorConfirmedSeconds(currLoc: Location): Float {
        if (lastAnchorConfirmedNanos > 0L) {
            val nanoDiff = currLoc.elapsedRealtimeNanos - lastAnchorConfirmedNanos
            if (nanoDiff > 0L) {
                return nanoDiff / 1_000_000_000f
            }
        }
        if (lastAnchorConfirmedTimeMs > 0L) {
            val timeDiffMs = currLoc.time - lastAnchorConfirmedTimeMs
            if (timeDiffMs > 0L) {
                return timeDiffMs / 1000f
            }
        }
        return computeFixElapsedSeconds(lastAnchorLocation, currLoc)
    }

    private fun computeFixElapsedSeconds(prevLoc: Location?, currLoc: Location): Float {
        if (prevLoc == null) return 0f
        val nanoDiff = currLoc.elapsedRealtimeNanos - prevLoc.elapsedRealtimeNanos
        if (nanoDiff > 0L) {
            return nanoDiff / 1_000_000_000f
        }
        val timeDiffMs = currLoc.time - prevLoc.time
        return if (timeDiffMs > 0L) timeDiffMs / 1000f else 0f
    }

    private fun computeMedianSpeed(newSpeedKmh: Float): Float {
        recentSpeedsKmh.addLast(newSpeedKmh)
        while (recentSpeedsKmh.size > 3) {
            recentSpeedsKmh.removeFirst()
        }
        val sorted = recentSpeedsKmh.sorted()
        return when (sorted.size) {
            1 -> sorted[0]
            2 -> (sorted[0] + sorted[1]) / 2f
            else -> sorted[1]
        }
    }

    private fun setupStopSnoozeReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != ACTION_SNOOZE_STOP_ALERT) return
                val now = System.currentTimeMillis()
                val baseThresholdMs = secureStorage.getExtendedStopMinutes() * 60_000L
                val currentStoppedMs = (now - lastMovementTimeMs).coerceAtLeast(0L)
                val currentEffectiveMs = baseThresholdMs + stopAlertExtraDelayMs
                val nextTargetMs = max(currentStoppedMs, currentEffectiveMs) + 1_800_000L

                stopAlertExtraDelayMs = (nextTargetMs - baseThresholdMs).coerceAtLeast(1_800_000L)
                sentStopWarningToDriver = false
                driverPreWarningSentAtMs = 0L
                sentExtendedStopToFamily = false
                NotificationManagerCompat.from(this@LocationTrackingService)
                    .cancel(STOP_WARNING_NOTIF_ID)
                AppDiagnosticLogHelper.logServiceLifecycle(
                    context = this@LocationTrackingService,
                    eventTitle = "Amaran Berhenti Ditangguhkan (+30 Minit)",
                    extraDetail = "Pengguna menekan 'Singgah Sekejap (+30m)'"
                )
            }
        }
        stopSnoozeReceiver = receiver
        ContextCompat.registerReceiver(
            this,
            receiver,
            IntentFilter(ACTION_SNOOZE_STOP_ALERT),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun setupActiveViewingListener() {
        val familyId = secureStorage.getFamilyId()?.takeIf { it.isNotBlank() }
        val myUid = FirebaseAuth.getInstance().currentUser?.uid?.takeIf { it.isNotBlank() }

        if (familyId == null || myUid == null) {
            familyWatchListener?.remove()
            familyWatchListener = null
            listeningFamilyId = null
            listeningUid = null
            activeViewingUntilMs = 0L
            return
        }

        if (familyWatchListener != null && listeningFamilyId == familyId && listeningUid == myUid) {
            return
        }

        familyWatchListener?.remove()
        listeningFamilyId = familyId
        listeningUid = myUid
        familyWatchListener = FirebaseFirestore.getInstance()
            .collection("families")
            .document(familyId)
            .addSnapshotListener { snap, error ->
                if (error != null) {
                    // Lepaskan pendengar rosak supaya monitorJob dapat menyambung semula secara automatik
                    familyWatchListener?.remove()
                    familyWatchListener = null
                    listeningFamilyId = null
                    listeningUid = null
                    AppDiagnosticLogHelper.logSyncIssue(
                        context = this,
                        operation = "Active Viewing Listener",
                        reason = error.message ?: "Ralat sambungan Firestore"
                    )
                    return@addSnapshotListener
                }
                if (snap == null || !snap.exists()) return@addSnapshotListener
                val untilMs = snap.getLong("activeViewingUntil") ?: 0L
                val viewerUid = snap.getString("activeViewerUid").orEmpty()
                val now = System.currentTimeMillis()

                val cappedUntil = if (viewerUid.isNotBlank() && viewerUid != myUid && untilMs > now) {
                    minOf(untilMs, now + ACTIVE_VIEWING_MAX_MS)
                } else {
                    0L
                }

                val wasActive = activeViewingUntilMs > now
                val isNowActive = cappedUntil > now
                activeViewingUntilMs = cappedUntil

                if (wasActive != isNowActive) {
                    AppDiagnosticLogHelper.logServiceLifecycle(
                        context = this,
                        eventTitle = if (isNowActive) {
                            "Mod Active Viewing Aktif (GPS 2.5s)"
                        } else {
                            "Mod Active Viewing Tamat -> Kembali Jimat Bateri"
                        },
                        extraDetail = if (isNowActive) "Had masa automatik: 10 minit" else "Tamat tempoh / Peta ditutup"
                    )
                    val battery = BatteryHelper.getBatteryStatus(this)
                    evaluatePowerProfile(now, battery.level, battery.isCharging)
                }
            }
    }

    private fun hasActivityRecognitionPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACTIVITY_RECOGNITION
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun registerActivityTransitionCallback() {
        ActivityTransitionReceiver.onTransitionEvents = { events ->
            mainHandler.post {
                handleActivityTransitionEvents(events)
            }
        }
    }

    private fun handleActivityTransitionEvents(events: List<ActivityTransitionEvent>) {
        val now = System.currentTimeMillis()
        for (event in events) {
            if (event.transitionType != ActivityTransition.ACTIVITY_TRANSITION_ENTER) continue
            if (event.activityType == DetectedActivity.STILL) {
                if (walkingDetectedStartMs > 0L) {
                    accumulatedWalkingMs += (now - walkingDetectedStartMs).coerceIn(0L, 60_000L)
                    walkingDetectedStartMs = 0L
                    lastWalkingUpdateMs = now
                }
                isSystemConfirmedStill = true
                consecutiveValidMoves = 0
                consecutiveSpeedLimitHits = 0
                recentSpeedsKmh.clear()
            } else if (event.activityType in WAKEUP_ACTIVITIES) {
                isSystemConfirmedStill = false
                if (event.activityType == DetectedActivity.WALKING ||
                    event.activityType == DetectedActivity.RUNNING
                ) {
                    if (walkingDetectedStartMs == 0L) {
                        walkingDetectedStartMs = now
                    }
                    lastWalkingUpdateMs = now
                } else {
                    walkingDetectedStartMs = 0L
                }

                val actName = when (event.activityType) {
                    DetectedActivity.IN_VEHICLE -> "Dalam Kenderaan"
                    DetectedActivity.ON_BICYCLE -> "Berbasikal"
                    DetectedActivity.WALKING -> "Berjalan Kaki"
                    DetectedActivity.RUNNING -> "Berlari"
                    else -> "Aktiviti Fizikal"
                }
                if (currentProfile == PowerProfile.STATIONARY_NORMAL ||
                    currentProfile == PowerProfile.STATIONARY_LOW_BATTERY
                ) {
                    AppDiagnosticLogHelper.logWakeupTrigger(
                        context = this,
                        source = "ActivityRecognition: $actName",
                        profileBefore = currentProfile.name
                    )
                }
                // Kemas kini lastMovementTimeMs untuk bangun profil GPS,
                // tetapi JANGAN reset isInStationaryTripBreak supaya tripCount kekal tepat
                lastMovementTimeMs = now
                val battery = BatteryHelper.getBatteryStatus(this)
                evaluatePowerProfile(now, battery.level, battery.isCharging)
                break
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupActivityRecognition() {
        if (isActivityRecognitionActive || isActivityRecognitionRequestPending || !hasActivityRecognitionPermission()) {
            return
        }

        isActivityRecognitionRequestPending = true
        try {
            val transitions = (WAKEUP_ACTIVITIES + DetectedActivity.STILL).map { activityType ->
                ActivityTransition.Builder()
                    .setActivityType(activityType)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                    .build()
            }
            val request = ActivityTransitionRequest(transitions)

            // Intent eksplisit ke ActivityTransitionReceiver (sah dengan FLAG_MUTABLE pada Android 14/15)
            val piIntent = Intent(this, ActivityTransitionReceiver::class.java)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(this, 3602, piIntent, flags)
            activityTransitionPendingIntent = pendingIntent

            val task = activityTransitionClient?.requestActivityTransitionUpdates(request, pendingIntent)
            if (task == null) {
                isActivityRecognitionRequestPending = false
                return
            }
            task.addOnSuccessListener {
                isActivityRecognitionRequestPending = false
                isActivityRecognitionActive = true
                val battery = BatteryHelper.getBatteryStatus(this)
                evaluatePowerProfile(System.currentTimeMillis(), battery.level, battery.isCharging)
            }.addOnFailureListener {
                isActivityRecognitionRequestPending = false
                isActivityRecognitionActive = false
            }
        } catch (_: Exception) {
            isActivityRecognitionRequestPending = false
            isActivityRecognitionActive = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun teardownActivityRecognition() {
        ActivityTransitionReceiver.onTransitionEvents = null
        try {
            activityTransitionPendingIntent?.let { pi ->
                if (hasActivityRecognitionPermission()) {
                    activityTransitionClient?.removeActivityTransitionUpdates(pi)
                }
                pi.cancel()
            }
        } catch (_: Exception) {
        } finally {
            activityTransitionPendingIntent = null
            isActivityRecognitionActive = false
            isActivityRecognitionRequestPending = false
        }
    }

    private fun startBackgroundMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                delay(60_000L)
                val now = System.currentTimeMillis()
                val battery = BatteryHelper.getBatteryStatus(this@LocationTrackingService)
                withContext(Dispatchers.Main) {
                    setupActiveViewingListener()
                    if (!isActivityRecognitionActive && hasActivityRecognitionPermission()) {
                        setupActivityRecognition()
                    }
                    evaluatePowerProfile(now, battery.level, battery.isCharging)
                    lastAnchorLocation?.let { stationaryLoc ->
                        evaluateExtendedUnscheduledStop(stationaryLoc, now)
                    }
                }

                if ((now - lastDriftFlushTimeMs) >= DRIFT_FLUSH_INTERVAL_MS) {
                    lastDriftFlushTimeMs = now
                    AppDiagnosticLogHelper.flushGpsDriftSummary(this@LocationTrackingService)
                }

                if (OfflineRouteQueueHelper.isNetworkAvailable(this@LocationTrackingService)) {
                    if (pendingLiveUpload != null) {
                        drainPendingLiveUploadAsync()
                    } else if (uploadMutex.tryLock()) {
                        try {
                            locationRepository.flushOfflineRouteQueue(this@LocationTrackingService)
                        } finally {
                            uploadMutex.unlock()
                        }
                    }
                }
            }
        }
    }

    private fun evaluatePowerProfile(now: Long, batteryLevel: Int, isCharging: Boolean) {
        synchronized(profileLock) {
            val stationaryDuration = now - lastMovementTimeMs
            val isStationary = stationaryDuration >= IDLE_THRESHOLD_MS
            val targetProfile = resolveTargetProfile(
                isStationary = isStationary,
                batteryLevel = batteryLevel,
                isCharging = isCharging
            )

            if (isStationary) {
                isInStationaryTripBreak = true
            }

            if (targetProfile != currentProfile) {
                currentProfile = targetProfile
                if (targetProfile == PowerProfile.STATIONARY_NORMAL ||
                    targetProfile == PowerProfile.STATIONARY_LOW_BATTERY
                ) {
                    lastEnteredStationaryMs = now
                    isInStationaryTripBreak = true
                }
                restartLocationUpdates()
            }

            val needFallbackWakeupSensor = isStationary && !isActivityRecognitionActive
            updateSensorState(needFallbackWakeupSensor)
        }
    }

    private fun resolveTargetProfile(
        isStationary: Boolean,
        batteryLevel: Int,
        isCharging: Boolean
    ): PowerProfile {
        val now = System.currentTimeMillis()
        val isActiveViewing = now < activeViewingUntilMs && (batteryLevel >= 15 || isCharging)
        if (isActiveViewing) {
            return PowerProfile.ACTIVE_VIEWING
        }

        return if (isStationary) {
            if (batteryLevel < 20 && !isCharging) {
                PowerProfile.STATIONARY_LOW_BATTERY
            } else {
                PowerProfile.STATIONARY_NORMAL
            }
        } else {
            when {
                isCharging -> PowerProfile.MOVING_CHARGING
                batteryLevel >= 50 -> PowerProfile.MOVING_HIGH_BATTERY
                batteryLevel >= 20 -> PowerProfile.MOVING_MEDIUM_BATTERY
                else -> PowerProfile.MOVING_LOW_BATTERY
            }
        }
    }

    private fun evaluateFamilyZonesByGps(loc: Location, now: Long) {
        val allPlaces = secureStorage.getFamilyPlaces()
        if (allPlaces.isEmpty()) return

        val statePrefs = getSharedPreferences("keluargamy360_zone_state", Context.MODE_PRIVATE)
        val cooldownPrefs = getSharedPreferences("keluargamy360_geofence_cooldown", Context.MODE_PRIVATE)
        val distanceResult = FloatArray(1)
        val userName = resolveUserName()

        for (place in allPlaces) {
            Location.distanceBetween(
                loc.latitude,
                loc.longitude,
                place.latitude,
                place.longitude,
                distanceResult
            )
            val dist = distanceResult[0]
            val stateKey = "inside_${place.placeId}"
            val hasInitialState = statePrefs.contains(stateKey)

            val isInsideNow = if (hasInitialState && statePrefs.getBoolean(stateKey, false)) {
                dist <= (place.radiusMeters + 25f)
            } else {
                dist <= place.radiusMeters
            }

            if (!hasInitialState) {
                statePrefs.edit().putBoolean(stateKey, isInsideNow).apply()
                continue
            }

            val wasInside = statePrefs.getBoolean(stateKey, false)
            if (isInsideNow != wasInside) {
                val transitionCode = if (isInsideNow) {
                    Geofence.GEOFENCE_TRANSITION_ENTER
                } else {
                    Geofence.GEOFENCE_TRANSITION_EXIT
                }
                val cooldownKey = "${place.name}_$transitionCode"
                val lastTriggered = cooldownPrefs.getLong(cooldownKey, 0L)

                statePrefs.edit().putBoolean(stateKey, isInsideNow).apply()

                if (now - lastTriggered >= 600_000L) {
                    cooldownPrefs.edit().putLong(cooldownKey, now).apply()
                    val localMsg = if (isInsideNow) {
                        "Anda telah tiba di zon selamat: ${place.name}."
                    } else {
                        "Anda telah keluar dari zon selamat: ${place.name}."
                    }
                    val familyMsg = if (isInsideNow) {
                        "[MASUK] $userName telah tiba di zon selamat: ${place.name}."
                    } else {
                        "[KELUAR] $userName telah keluar dari zon selamat: ${place.name}."
                    }
                    showZoneNotification("Kemas Kini Zon: ${place.name}", localMsg)
                    serviceScope.launch {
                        withTimeoutOrNull(6_000L) {
                            locationRepository.postFamilyAlert(
                                type = "GEOFENCE",
                                message = familyMsg
                            )
                        }
                    }
                }
            }
        }
    }

    private fun showDriverStopPreWarningNotification(minsStopped: Int, thresholdMinutes: Int) {
        if (!PermissionHelper.hasNotificationPermission(this)) return
        NotificationSoundHelper.ensureSafetyAlertChannel(this)

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            STOP_WARNING_NOTIF_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val snoozeIntent = Intent(ACTION_SNOOZE_STOP_ALERT).setPackage(packageName)
        val snoozePendingIntent = PendingIntent.getBroadcast(
            this,
            STOP_WARNING_NOTIF_ID + 1,
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, NotificationSoundHelper.CHANNEL_SAFETY_ALERT_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle("Semakan Berhenti ($minsStopped Minit)")
            .setContentText("Berhenti di luar zon selamat. Keluarga dimaklumkan jika tiada maklum balas (minit ke-$thresholdMinutes).")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Berhenti di luar zon selamat. Keluarga akan dimaklumkan pada minit ke-$thresholdMinutes. Tekan 'Singgah Sekejap (+30m)' jika anda selamat."
                )
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openPendingIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Singgah Sekejap (+30m)",
                snoozePendingIntent
            )
            .build()

        try {
            NotificationManagerCompat.from(this).notify(STOP_WARNING_NOTIF_ID, notification)
        } catch (_: SecurityException) {
        }
    }

    private fun showZoneNotification(title: String, body: String) {
        if (!PermissionHelper.hasNotificationPermission(this)) return

        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            title.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val soundUri = NotificationSoundHelper.getGeofenceSoundUri(this)
        val builder = NotificationCompat.Builder(this, NotificationSoundHelper.getGeofenceChannelId(this))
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
            NotificationManagerCompat.from(this).notify(title.hashCode(), notification)
        } catch (_: SecurityException) {
        }
    }

    private fun updateSensorState(enable: Boolean) {
        if (enable && !isSensorActive) {
            accelerometer?.let {
                sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
                isSensorActive = true
            }
        } else if (!enable && isSensorActive) {
            sensorManager?.unregisterListener(this)
            isSensorActive = false
            sustainedMotionStartMs = 0L
            lastMotionImpulseMs = 0L
        }
    }

    private fun evaluateExtendedUnscheduledStop(loc: Location, now: Long) {
        if (!secureStorage.isExtendedStopAlertEnabled()) return

        val wasDrivingTrip = currentTripDistanceMeters >= 2000f || currentTripPeakSpeedKmh >= 35f
        if (!wasDrivingTrip) return

        // Hitung jumlah masa berjalan kaki terkumpul (termasuk sesi sedang berjalan)
        val ongoingWalkMs = if (walkingDetectedStartMs > 0L) (now - walkingDetectedStartMs).coerceAtLeast(0L) else 0L
        if (walkingDetectedStartMs == 0L && lastWalkingUpdateMs > 0L && (now - lastWalkingUpdateMs) > 300_000L) {
            accumulatedWalkingMs = 0L
        }
        val totalWalkingMs = accumulatedWalkingMs + ongoingWalkMs
        if (totalWalkingMs >= 30_000L) {
            currentTripDistanceMeters = 0f
            currentTripPeakSpeedKmh = 0f
            sentStopWarningToDriver = false
            driverPreWarningSentAtMs = 0L
            sentExtendedStopToFamily = false
            stopAlertExtraDelayMs = 0L
            walkingDetectedStartMs = 0L
            accumulatedWalkingMs = 0L
            NotificationManagerCompat.from(this).cancel(STOP_WARNING_NOTIF_ID)
            AppDiagnosticLogHelper.logServiceLifecycle(
                context = this,
                eventTitle = "Pemasa Berhenti Ditetapkan Semula (Berjalan Kaki)",
                extraDetail = "Pengguna dikesan berjalan kaki selepas memandu"
            )
            return
        }

        val stationaryMs = now - lastMovementTimeMs
        val thresholdMinutes = secureStorage.getExtendedStopMinutes()
        val thresholdMs = (thresholdMinutes * 60_000L) + stopAlertExtraDelayMs
        val effectiveThresholdMinutes = (thresholdMs / 60_000L).toInt()
        val driverPreWarnMs = (thresholdMs - 300_000L).coerceAtLeast(600_000L)

        if (stationaryMs < driverPreWarnMs) return

        val allZones = secureStorage.getFamilyPlaces()
        val distBuf = FloatArray(1)
        val isInsideAnySafeZone = allZones.any { zone ->
            Location.distanceBetween(loc.latitude, loc.longitude, zone.latitude, zone.longitude, distBuf)
            distBuf[0] <= (zone.radiusMeters + 50f)
        }
        if (isInsideAnySafeZone) {
            currentTripDistanceMeters = 0f
            currentTripPeakSpeedKmh = 0f
            sentStopWarningToDriver = false
            driverPreWarningSentAtMs = 0L
            sentExtendedStopToFamily = false
            stopAlertExtraDelayMs = 0L
            return
        }

        // Sentiasa beri amaran awal kepada pemandu dahulu walaupun Doze melangkau terus melepasi thresholdMs
        if (!sentStopWarningToDriver) {
            sentStopWarningToDriver = true
            driverPreWarningSentAtMs = now
            val minsStopped = (stationaryMs / 60_000L).toInt()
            val notifyAtMinute = max(effectiveThresholdMinutes, minsStopped + 3)
            showDriverStopPreWarningNotification(minsStopped, notifyAtMinute)
            return
        }

        // Pastikan pemandu diberi sekurang-kurangnya 3 minit untuk menekan 'Singgah Sekejap (+30m)'
        val driverGraceElapsed = (now - driverPreWarningSentAtMs) >= DRIVER_PREWARN_MIN_GRACE_MS
        if (!sentExtendedStopToFamily &&
            !sendingExtendedStopToFamily &&
            stationaryMs >= thresholdMs &&
            driverGraceElapsed &&
            (now - lastExtendedStopAlertMs) >= 3_600_000L
        ) {
            sendingExtendedStopToFamily = true
            val actualMinsStopped = (stationaryMs / 60_000L).toInt()
            val userName = resolveUserName()
            val coordsText = String.format(Locale.US, "%.4f, %.4f", loc.latitude, loc.longitude)
            val tripKmSnapshot = currentTripDistanceMeters / 1000f
            val msg = "Info Perjalanan: $userName berhenti selama $actualMinsStopped minit di luar zon selamat ($coordsText). Sila semak jika perlu."

            serviceScope.launch {
                try {
                    val res = withTimeoutOrNull(6_000L) {
                        locationRepository.postFamilyAlert(
                            type = "STOP_ALERT",
                            message = msg
                        )
                    }
                    if (res?.isSuccess == true) {
                        sentExtendedStopToFamily = true
                        lastExtendedStopAlertMs = System.currentTimeMillis()
                        AppDiagnosticLogHelper.logServiceLifecycle(
                            context = this@LocationTrackingService,
                            eventTitle = "Amaran Berhenti Lama Dihantar ($actualMinsStopped minit)",
                            extraDetail = "Koordinat: $coordsText | Jarak perjalanan sebelum berhenti: ${String.format(Locale.US, "%.1f km", tripKmSnapshot)}"
                        )
                    } else {
                        AppDiagnosticLogHelper.logSyncIssue(
                            context = this@LocationTrackingService,
                            operation = "Amaran Berhenti Lama",
                            reason = res?.exceptionOrNull()?.message ?: "Tiada internet / tamat tempoh, akan cuba semula"
                        )
                    }
                } finally {
                    sendingExtendedStopToFamily = false
                }
            }
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ACCELEROMETER) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val gForce = sqrt((x * x + y * y + z * z).toDouble()) / SensorManager.GRAVITY_EARTH
        val now = System.currentTimeMillis()

        val isSleeping = currentProfile == PowerProfile.STATIONARY_NORMAL ||
                currentProfile == PowerProfile.STATIONARY_LOW_BATTERY
        if (!isActivityRecognitionActive &&
            isSleeping &&
            (now - lastEnteredStationaryMs) >= STATIONARY_COOLDOWN_MS &&
            abs(gForce - 1.0) >= 0.25
        ) {
            if (sustainedMotionStartMs == 0L || (now - lastMotionImpulseMs) > 2000L) {
                sustainedMotionStartMs = now
            }
            lastMotionImpulseMs = now

            if ((now - sustainedMotionStartMs) >= SUSTAINED_WAKEUP_MS) {
                sustainedMotionStartMs = 0L
                lastMotionImpulseMs = 0L
                AppDiagnosticLogHelper.logWakeupTrigger(
                    context = this,
                    source = "Accelerometer Fallback (8s)",
                    profileBefore = currentProfile.name
                )
                lastMovementTimeMs = now
                val battery = BatteryHelper.getBatteryStatus(this)
                evaluatePowerProfile(now, battery.level, battery.isCharging)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), fgType)
        } catch (e: Exception) {
            AppDiagnosticLogHelper.logServiceLifecycle(
                context = this,
                eventTitle = "Servis Gagal Dimulakan (Sekatan Sistem/Izin)",
                extraDetail = "Ralat: ${e.message ?: e.javaClass.simpleName}"
            )
            stopSelf()
            return START_NOT_STICKY
        }

        setupActiveViewingListener()
        if (!isActivityRecognitionActive && hasActivityRecognitionPermission()) {
            setupActivityRecognition()
        }

        val battery = BatteryHelper.getBatteryStatus(this)
        val now = System.currentTimeMillis()

        if (!hasLoggedServiceStart) {
            hasLoggedServiceStart = true
            lastDriftFlushTimeMs = now
            synchronized(profileLock) {
                currentProfile = resolveTargetProfile(
                    isStationary = false,
                    batteryLevel = battery.level,
                    isCharging = battery.isCharging
                )
                restartLocationUpdates()
            }
            AppDiagnosticLogHelper.logServiceLifecycle(
                context = this,
                eventTitle = "Servis Penjejakan GPS Dimulakan",
                extraDetail = "Profil awal: ${currentProfile.name} | Rangkaian: ${AppDiagnosticLogHelper.detectNetworkMode(this)}"
            )
        } else {
            // Servis sudah berjalan: kekalkan profil semasa dan elak pendaftaran permintaan lokasi berganda
            evaluatePowerProfile(now, battery.level, battery.isCharging)
        }
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        if (!PermissionHelper.hasFineLocation(this)) return

        val (priority, intervalMs, minUpdateMs) = when (currentProfile) {
            PowerProfile.ACTIVE_VIEWING ->
                Triple(Priority.PRIORITY_HIGH_ACCURACY, 2_500L, 1_500L)
            PowerProfile.MOVING_CHARGING ->
                Triple(Priority.PRIORITY_HIGH_ACCURACY, 5_000L, 3_000L)
            PowerProfile.MOVING_HIGH_BATTERY ->
                Triple(Priority.PRIORITY_HIGH_ACCURACY, 8_000L, 5_000L)
            PowerProfile.MOVING_MEDIUM_BATTERY ->
                Triple(Priority.PRIORITY_HIGH_ACCURACY, 15_000L, 8_000L)
            PowerProfile.MOVING_LOW_BATTERY ->
                Triple(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 40_000L, 20_000L)
            PowerProfile.STATIONARY_NORMAL ->
                Triple(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 120_000L, 60_000L)
            PowerProfile.STATIONARY_LOW_BATTERY ->
                Triple(Priority.PRIORITY_BALANCED_POWER_ACCURACY, 240_000L, 120_000L)
        }

        val request = LocationRequest.Builder(priority, intervalMs)
            .setMinUpdateIntervalMillis(minUpdateMs)
            .build()

        fusedLocationClient.requestLocationUpdates(
            request,
            locationCallback,
            Looper.getMainLooper()
        )
    }

    private fun restartLocationUpdates() {
        fusedLocationClient.removeLocationUpdates(locationCallback)
        startLocationUpdates()
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, KeluargaApp.CHANNEL_TRACKING_ID)
            .setContentTitle(getString(R.string.notif_tracking_title))
            .setContentText(getString(R.string.notif_tracking_body))
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        AppDiagnosticLogHelper.logServiceLifecycle(
            context = this,
            eventTitle = "Aplikasi Dileret Tutup (onTaskRemoved)",
            extraDetail = "Servis latar belakang kekal bertahan (START_STICKY)"
        )
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        try {
            stopSnoozeReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {
        }
        stopSnoozeReceiver = null
        familyWatchListener?.remove()
        familyWatchListener = null
        listeningFamilyId = null
        listeningUid = null
        monitorJob?.cancel()
        teardownActivityRecognition()
        AppDiagnosticLogHelper.flushGpsDriftSummary(this)
        AppDiagnosticLogHelper.logServiceLifecycle(
            context = this,
            eventTitle = "Servis Penjejakan GPS Dihentikan (onDestroy)",
            extraDetail = "Profil terakhir: ${currentProfile.name}"
        )
        updateSensorState(false)
        fusedLocationClient.removeLocationUpdates(locationCallback)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID = 3601
        private const val STOP_WARNING_NOTIF_ID = 3605
        private const val ACTION_SNOOZE_STOP_ALERT = "com.muzrc.keluargamy360.ACTION_SNOOZE_STOP_ALERT"
        private const val IDLE_THRESHOLD_MS = 120_000L              // Masuk mod tidur selepas 2 minit pegun
        private const val STATIONARY_COOLDOWN_MS = 30_000L          // Tempoh bertenang 30s selepas masuk mod tidur
        private const val SUSTAINED_WAKEUP_MS = 8_000L              // Sandaran accelerometer: gerakan berterusan 8s
        private const val HEARTBEAT_NORMAL_MS = 300_000L            // Hantar status pegun setiap 5 minit
        private const val HEARTBEAT_LOW_BATTERY_MS = 600_000L       // Hantar status pegun setiap 10 minit (<20%)
        private const val ACTIVE_VIEWING_MAX_MS = 600_000L          // Had maksimum Active Viewing: 10 minit
        private const val DRIFT_FLUSH_INTERVAL_MS = 1_800_000L      // Rekod ringkasan tapisan GPS setiap 30 minit
        private const val DRIVER_PREWARN_MIN_GRACE_MS = 180_000L    // Minimum 3 minit antara amaran pemandu & keluarga
        private const val INITIAL_FALLBACK_WAIT_MS = 15_000L        // Tunggu 15s sebelum terima anchor awal >35m
        private const val INITIAL_FALLBACK_MAX_ACCURACY_M = 100f    // Had maksimum ralat anchor awal sandaran
        private const val MIN_DISPLACEMENT_METERS = 25f             // Abaikan getaran GPS bawah 25 meter
        private const val MAX_GPS_ACCURACY_METERS = 35f             // Tapis bacaan GPS kurang tepat (> 35m)
        private const val MAX_FIX_AGE_MS = 30_000L                  // Abaikan bacaan GPS lama/basi (> 30s)
        private const val MIN_ELAPSED_SEC_FOR_SPEED = 1.0f          // Elak bahagi masa terlalu kecil (< 1s)
        private const val MIN_MOVING_SPEED_KMH = 3.5f               // Ambang minimum kelajuan bergerak
        private const val MAX_PLAUSIBLE_SPEED_KMH = 190f            // Had maksimum kelajuan munasabah kenderaan
        private const val MAX_ACCEL_KMH_PER_SEC = 25f               // Had pecutan maksimum munasabah (km/j per saat)

        private val WAKEUP_ACTIVITIES = listOf(
            DetectedActivity.IN_VEHICLE,
            DetectedActivity.ON_BICYCLE,
            DetectedActivity.WALKING,
            DetectedActivity.RUNNING
        )

        fun start(context: Context) {
            val intent = Intent(context, LocationTrackingService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, LocationTrackingService::class.java)
            context.stopService(intent)
        }
    }
}
