package com.muzrc.keluargamy360.service

import android.content.pm.ServiceInfo
import androidx.core.app.ServiceCompat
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
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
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
import com.muzrc.keluargamy360.util.AppBatteryLogHelper
import com.muzrc.keluargamy360.util.AppDiagnosticLogHelper
import com.muzrc.keluargamy360.util.BatteryHelper
import com.muzrc.keluargamy360.util.NotificationSoundHelper
import com.muzrc.keluargamy360.util.OfflineRouteQueueHelper
import com.muzrc.keluargamy360.util.PermissionHelper
import com.muzrc.keluargamy360.util.PrivateZoneLogHelper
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

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val uploadMutex = Mutex()
    private val profileLock = Any()
    private var monitorJob: Job? = null

    private lateinit var secureStorage: SecureStorage
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private lateinit var locationRepository: LocationRepository

    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var isSensorActive = false

    // Android Activity Recognition API (utama) + penapis sensor accelerometer (sandaran)
    private var activityTransitionClient: ActivityRecognitionClient? = null
    private var activityTransitionPendingIntent: PendingIntent? = null
    private var activityTransitionReceiver: BroadcastReceiver? = null
    private var isActivityRecognitionActive = false

    private var lastUploadedLocation: Location? = null
    private var lastHistoryLocation: Location? = null
    private var lastUploadTimeMs: Long = 0L
    private var lastMovementTimeMs: Long = System.currentTimeMillis()
    private var lastEnteredStationaryMs: Long = 0L
    private var lastSpeedKmh: Float = 0f
    private var currentProfile: PowerProfile = PowerProfile.MOVING_HIGH_BATTERY

    private var lastBatteryLogTimeMs: Long = 0L
    private var lastLoggedBatteryLevel: Int = -1
    private var lastLoggedChargingState: Boolean? = null

    // Penapis sandaran accelerometer: memerlukan gerakan berterusan >= 8 saat
    private var sustainedMotionStartMs = 0L
    private var lastMotionImpulseMs = 0L

    private var sentLowBatteryAlert = false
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
    private var sentExtendedStopToFamily: Boolean = false
    private var lastExtendedStopAlertMs: Long = 0L
    private var stopAlertExtraDelayMs: Long = 0L
    private var walkingDetectedStartMs: Long = 0L
    private var stopSnoozeReceiver: BroadcastReceiver? = null

    // Mod Active Viewing (GPS 2.5s automatik luput selepas 10 minit)
    private var familyWatchListener: ListenerRegistration? = null
    private var listeningFamilyId: String? = null
    private var listeningUid: String? = null
    @Volatile private var activeViewingUntilMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        secureStorage = SecureStorage(this)
        locationRepository = LocationRepository(secureStorage)
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        activityTransitionClient = ActivityRecognition.getClient(this)
        AppBatteryLogHelper.initBaseline()

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        setupActivityRecognition()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                val now = System.currentTimeMillis()
                val battery = BatteryHelper.getBatteryStatus(this@LocationTrackingService)

                // Rekod aktiviti GPS khusus app kita mengikut ketepatan semasa
                val isHighAccProfile = currentProfile == PowerProfile.ACTIVE_VIEWING ||
                        currentProfile == PowerProfile.MOVING_CHARGING ||
                        currentProfile == PowerProfile.MOVING_HIGH_BATTERY ||
                        currentProfile == PowerProfile.MOVING_MEDIUM_BATTERY
                AppBatteryLogHelper.recordGpsFix(isHighAccuracy = isHighAccProfile)

                val prevLoc = lastUploadedLocation
                val movedDistance = prevLoc?.distanceTo(loc) ?: Float.MAX_VALUE

                // Guna cap masa perkakasan GPS sebenar (elak ralat apabila heartbeat baru dihantar)
                val fixAgeMs = (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
                val isFreshFix = fixAgeMs in -5_000L..MAX_FIX_AGE_MS
                val elapsedSec = computeFixElapsedSeconds(prevLoc, loc)
                val isFixChronologicallyValid = prevLoc == null || (isFreshFix && elapsedSec >= MIN_ELAPSED_SEC_FOR_SPEED)

                // 1. Tapis GPS Drift: isyarat mesti tepat (accuracy <= 35m) & jarak lebih besar daripada ralat GPS
                val isAccurateFix = !loc.hasAccuracy() || loc.accuracy <= MAX_GPS_ACCURACY_METERS
                if (!isAccurateFix && loc.hasAccuracy()) {
                    AppDiagnosticLogHelper.recordDiscardedGpsDrift(loc.accuracy)
                }
                val driftThreshold = if (loc.hasAccuracy()) {
                    max(MIN_DISPLACEMENT_METERS, loc.accuracy * 1.4f)
                } else {
                    MIN_DISPLACEMENT_METERS
                }

                // 1b. Sandaran pengesan Zon Peribadi & Zon Keluarga menggunakan koordinat GPS
                if (isAccurateFix && isFreshFix) {
                    evaluatePrivateZonesByGps(loc, now)
                }

                // 2. Penapis 5-Lapisan Anti-Kelajuan Palsu & Anti-Teleport:
                // Lapisan A: Semak kelajuan & ketepatan cip GPS (speedAccuracyMetersPerSecond)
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

                // Lapisan B: Kira kelajuan fizikal daripada jarak sebenar / selang masa GPS sebenar
                val physicalSpeedKmh = if (
                    prevLoc != null &&
                    isAccurateFix &&
                    isFixChronologicallyValid &&
                    movedDistance >= driftThreshold
                ) {
                    (movedDistance / elapsedSec) * 3.6f
                } else {
                    0f
                }

                val isTeleportJump = prevLoc != null &&
                    isAccurateFix &&
                    isFixChronologicallyValid &&
                    movedDistance >= driftThreshold &&
                    physicalSpeedKmh > MAX_PLAUSIBLE_SPEED_KMH

                // Pemulihan Anchor: jika 2 bacaan tepat berturut-turut sahkan lokasi baru (contoh keluar terowong / GPS baru kunci)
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

                val isPhysicalSpeedPlausible = physicalSpeedKmh in MIN_MOVING_SPEED_KMH..MAX_PLAUSIBLE_SPEED_KMH

                // Lapisan C: Semak konsistensi arah (elak pantulan GPS ke depan & ke belakang di dalam bangunan)
                val currentBearing = if (prevLoc != null && movedDistance >= driftThreshold) {
                    prevLoc.bearingTo(loc)
                } else {
                    null
                }
                val isBounceBack = if (currentBearing != null && previousMoveBearingDeg != null) {
                    val diff = abs(((currentBearing - previousMoveBearingDeg!! + 540f) % 360f) - 180f)
                    diff >= 150f && movedDistance < 65f // Melantun patah balik 180 darjah dalam jarak dekat
                } else {
                    false
                }

                val rawDisplacementValid = prevLoc != null &&
                    isAccurateFix &&
                    isFixChronologicallyValid &&
                    movedDistance >= driftThreshold &&
                    isPhysicalSpeedPlausible &&
                    !isTeleportJump &&
                    !isBounceBack

                if (rawDisplacementValid) {
                    consecutiveValidMoves++
                    previousMoveBearingDeg = currentBearing
                } else if (prevLoc != null && (isTeleportJump || isBounceBack || (isAccurateFix && movedDistance < driftThreshold))) {
                    consecutiveValidMoves = 0
                    if (isTeleportJump || (isAccurateFix && movedDistance < driftThreshold)) {
                        recentSpeedsKmh.clear()
                        consecutiveSpeedLimitHits = 0
                    }
                }

                // Lapisan D: Pengesahan silang Activity Recognition & WAJIB lulus rawDisplacementValid
                val isConfirmedMoving = when {
                    prevLoc == null -> true
                    !rawDisplacementValid -> false
                    isSystemConfirmedStill && movedDistance < 40f -> false
                    consecutiveValidMoves >= 2 -> true
                    isChipSpeedTrustworthy && rawGpsSpeedKmh in 12f..MAX_PLAUSIBLE_SPEED_KMH -> true
                    else -> false
                }

                // Lapisan E: Kiraan kelajuan selamat + had pecutan + penapis median 3-bacaan
                val speedKmh = if (!isConfirmedMoving || prevLoc == null || didReanchorAfterJump) {
                    0f
                } else {
                    val candidateSpeed = when {
                        // Jika kelajuan cip GPS sah & selaras dengan jarak fizikal
                        isChipSpeedTrustworthy && rawGpsSpeedKmh >= 4f && physicalSpeedKmh >= 3f -> {
                            minOf(rawGpsSpeedKmh, physicalSpeedKmh * 1.5f)
                        }
                        isPhysicalSpeedPlausible && physicalSpeedKmh >= 4f -> {
                            physicalSpeedKmh
                        }
                        else -> 0f
                    }.coerceIn(0f, MAX_PLAUSIBLE_SPEED_KMH)

                    // Hadkan lonjakan pecutan mustahil jika tidak disokong kelajuan cip GPS yang selaras
                    val chipAndPhysicsAgree = isChipSpeedTrustworthy &&
                        rawGpsSpeedKmh >= 4f &&
                        abs(rawGpsSpeedKmh - physicalSpeedKmh) <= max(20f, physicalSpeedKmh * 0.35f)

                    val maxPlausibleDelta = (elapsedSec * MAX_ACCEL_KMH_PER_SEC).coerceAtLeast(35f)
                    val accelGuardedSpeed = if (
                        !chipAndPhysicsAgree &&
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

                val wasStationaryBeforeMove = (now - lastMovementTimeMs) >= IDLE_THRESHOLD_MS
                if (isConfirmedMoving && prevLoc != null) {
                    lastMovementTimeMs = now
                    // Tetapkan semula bendera amaran berhenti lama apabila kenderaan bergerak semula (> 60m)
                    if (movedDistance >= 60f) {
                        sentStopWarningToDriver = false
                        sentExtendedStopToFamily = false
                        stopAlertExtraDelayMs = 0L
                    }
                    if (isAccurateFix && movedDistance in 10f..5000f) {
                        if (wasStationaryBeforeMove) {
                            currentTripDistanceMeters = movedDistance
                            currentTripPeakSpeedKmh = speedKmh
                        } else {
                            currentTripDistanceMeters += movedDistance
                            currentTripPeakSpeedKmh = max(currentTripPeakSpeedKmh, speedKmh)
                        }
                        AppDiagnosticLogHelper.recordMovingSegment(
                            context = this@LocationTrackingService,
                            distanceMeters = movedDistance,
                            speedKmh = speedKmh,
                            elapsedSeconds = elapsedSec,
                            isNewTripStart = wasStationaryBeforeMove
                        )
                    }
                } else if (prevLoc != null && !isTeleportJump) {
                    // Semak Amaran Berhenti Lama Di Luar Zon Selamat semasa pengguna berhenti
                    evaluateExtendedUnscheduledStop(loc, now)
                }

                val userName = FirebaseAuth.getInstance().currentUser?.displayName ?: "Ahli Keluarga"

                // 3. Amaran Bateri Lemah (< 15%)
                if (secureStorage.isLowBatteryAlertEnabled() && battery.level < 15 && !battery.isCharging) {
                    if (!sentLowBatteryAlert) {
                        sentLowBatteryAlert = true
                        serviceScope.launch {
                            withTimeoutOrNull(4000L) {
                                locationRepository.postFamilyAlert(
                                    type = "BATTERY",
                                    message = "Amaran Bateri: Bateri telefon $userName tinggal ${battery.level}%!"
                                )
                            }
                        }
                    }
                } else if (battery.level >= 20 || battery.isCharging) {
                    sentLowBatteryAlert = false
                }

                // 4. Amaran Had Laju (memerlukan 2 bacaan sah berturut-turut untuk elak amaran palsu)
                val speedLimit = secureStorage.getSpeedLimitKmh()
                if (secureStorage.isSpeedAlertEnabled() && isConfirmedMoving && prevLoc != null && speedKmh > speedLimit) {
                    consecutiveSpeedLimitHits++
                    if (consecutiveSpeedLimitHits >= 2 && now - lastSpeedAlertTimeMs > 600_000L) {
                        lastSpeedAlertTimeMs = now
                        consecutiveSpeedLimitHits = 0
                        serviceScope.launch {
                            withTimeoutOrNull(4000L) {
                                locationRepository.postFamilyAlert(
                                    type = "SPEED",
                                    message = "Amaran Had Laju: $userName memandu pada kelajuan ${speedKmh.roundToInt()} km/j (Had: ${speedLimit.roundToInt()} km/j)."
                                )
                            }
                        }
                    }
                } else if (isAccurateFix) {
                    consecutiveSpeedLimitHits = 0
                }

                // 5. Kemas kini profil kuasa adaptif & log bateri app
                evaluateProfileAndBattery(now, battery.level, battery.isCharging)

                // 6. Muat naik ke Firestore atau simpan ke barisan luar talian (Offline Route Queue)
                val heartbeatMs = if (currentProfile == PowerProfile.STATIONARY_LOW_BATTERY) {
                    HEARTBEAT_LOW_BATTERY_MS
                } else {
                    HEARTBEAT_NORMAL_MS
                }
                val elapsedSinceLastUpload = now - lastUploadTimeMs
                val shouldUpdateAnchor = isConfirmedMoving || didReanchorAfterJump
                val shouldUpload = prevLoc == null ||
                        shouldUpdateAnchor ||
                        elapsedSinceLastUpload >= heartbeatMs

                if (!shouldUpload) return
                if (!uploadMutex.tryLock()) return

                val uploadLat = if (shouldUpdateAnchor) loc.latitude else (prevLoc?.latitude ?: loc.latitude)
                val uploadLng = if (shouldUpdateAnchor) loc.longitude else (prevLoc?.longitude ?: loc.longitude)

                if (shouldUpdateAnchor) {
                    lastUploadedLocation = loc
                }
                lastUploadTimeMs = now

                serviceScope.launch {
                    try {
                        val isOnline = OfflineRouteQueueHelper.isNetworkAvailable(this@LocationTrackingService)
                        if (isOnline) {
                            val liveSent = locationRepository.uploadEncryptedLocation(
                                latitude = uploadLat,
                                longitude = uploadLng,
                                speedKmh = speedKmh,
                                batteryLevel = battery.level,
                                isCharging = battery.isCharging,
                                context = this@LocationTrackingService
                            )
                            if (liveSent) {
                                AppBatteryLogHelper.recordFirestoreUpload()
                                // Hantar semua titik laluan luar talian yang tertunggak sebaik internet pulih
                                val flushedCount = locationRepository.flushOfflineRouteQueue(this@LocationTrackingService)
                                if (flushedCount > 0) {
                                    AppBatteryLogHelper.recordFirestoreUpload()
                                }
                            }
                        } else {
                            AppDiagnosticLogHelper.logSyncIssue(
                                context = this@LocationTrackingService,
                                operation = "Lokasi Langsung",
                                reason = "Tiada sambungan internet"
                            )
                        }

                        if (isConfirmedMoving && !isTeleportJump) {
                            val prevHist = lastHistoryLocation
                            val histStepMeters = when (currentProfile) {
                                PowerProfile.MOVING_CHARGING -> 50f
                                PowerProfile.MOVING_HIGH_BATTERY -> 65f
                                else -> 80f
                            }
                            if (prevHist == null || prevHist.distanceTo(loc) >= histStepMeters) {
                                lastHistoryLocation = loc
                                val historySent = locationRepository.appendHistoryPoint(
                                    latitude = uploadLat,
                                    longitude = uploadLng,
                                    context = this@LocationTrackingService,
                                    recordedAtMs = now
                                )
                                if (historySent) {
                                    AppBatteryLogHelper.recordFirestoreUpload()
                                }
                            }
                        }
                    } finally {
                        uploadMutex.unlock()
                    }
                }
            }
        }

        setupStopSnoozeReceiver()
        setupActiveViewingListener()
        startAppBatteryMonitorLoop()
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

                // Tangguhkan pemasa amaran berhenti sahaja (+30m) tanpa menghalang GPS masuk mod tidur
                stopAlertExtraDelayMs = (nextTargetMs - baseThresholdMs).coerceAtLeast(1_800_000L)
                sentStopWarningToDriver = false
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

    /**
     * Mendengar isyarat Active Viewing pada dokumen keluarga.
     * Apabila ahli lain membuka tab Peta, GPS dinaikkan kepada 2.5s sehingga maksimum 10 minit,
     * dan automatik kembali ke profil jimat bateri sebaik tamat tempoh atau peta ditutup.
     * Akan menyambung semula secara automatik apabila pengguna selesai log masuk / bertukar keluarga.
     */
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
            .addSnapshotListener { snap, _ ->
                if (snap == null || !snap.exists()) return@addSnapshotListener
                val untilMs = snap.getLong("activeViewingUntil") ?: 0L
                val viewerUid = snap.getString("activeViewerUid").orEmpty()
                val now = System.currentTimeMillis()

                // Hanya aktifkan jika ahli LAIN yang sedang melihat peta & belum melebihi had 10 minit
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
                    evaluateProfileAndBattery(now, battery.level, battery.isCharging)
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

    /**
     * Mendaftarkan Android Activity Recognition API (perkakasan rendah tenaga Google)
     * supaya mod tidur hanya bangun apabila sistem mengesahkan pengguna berjalan, berlari,
     * berbasikal, atau memandu—mengabaikan pergerakan memegang telefon di tangan.
     */
    @SuppressLint("MissingPermission")
    private fun setupActivityRecognition() {
        if (isActivityRecognitionActive || !hasActivityRecognitionPermission()) return

        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent == null || !ActivityTransitionResult.hasResult(intent)) return
                    val result = ActivityTransitionResult.extractResult(intent) ?: return
                    for (event in result.transitionEvents) {
                        if (event.transitionType == ActivityTransition.ACTIVITY_TRANSITION_ENTER) {
                            if (event.activityType == DetectedActivity.STILL) {
                                isSystemConfirmedStill = true
                                consecutiveValidMoves = 0
                                consecutiveSpeedLimitHits = 0
                                recentSpeedsKmh.clear()
                                walkingDetectedStartMs = 0L
                            } else if (event.activityType in WAKEUP_ACTIVITIES) {
                                isSystemConfirmedStill = false
                                val now = System.currentTimeMillis()

                                // Jika bertukar kepada berjalan kaki selepas memandu, mula kira tempoh berjalan
                                if (event.activityType == DetectedActivity.WALKING ||
                                    event.activityType == DetectedActivity.RUNNING
                                ) {
                                    if (walkingDetectedStartMs == 0L) {
                                        walkingDetectedStartMs = now
                                    }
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
                                        context = this@LocationTrackingService,
                                        source = "ActivityRecognition: $actName",
                                        profileBefore = currentProfile.name
                                    )
                                }
                                lastMovementTimeMs = now
                                val battery = BatteryHelper.getBatteryStatus(this@LocationTrackingService)
                                evaluateProfileAndBattery(now, battery.level, battery.isCharging)
                                break
                            }
                        }
                    }
                }
            }
            activityTransitionReceiver = receiver
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(ACTION_ACTIVITY_TRANSITION),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )

            val transitions = (WAKEUP_ACTIVITIES + DetectedActivity.STILL).map { activityType ->
                ActivityTransition.Builder()
                    .setActivityType(activityType)
                    .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                    .build()
            }
            val request = ActivityTransitionRequest(transitions)

            val piIntent = Intent(ACTION_ACTIVITY_TRANSITION).setPackage(packageName)
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getBroadcast(this, 3602, piIntent, flags)
            activityTransitionPendingIntent = pendingIntent

            activityTransitionClient?.requestActivityTransitionUpdates(request, pendingIntent)
                ?.addOnSuccessListener {
                    isActivityRecognitionActive = true
                    val battery = BatteryHelper.getBatteryStatus(this)
                    evaluateProfileAndBattery(System.currentTimeMillis(), battery.level, battery.isCharging)
                }
                ?.addOnFailureListener {
                    isActivityRecognitionActive = false
                }
        } catch (_: Exception) {
            isActivityRecognitionActive = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun teardownActivityRecognition() {
        try {
            activityTransitionPendingIntent?.let { pi ->
                if (hasActivityRecognitionPermission()) {
                    activityTransitionClient?.removeActivityTransitionUpdates(pi)
                }
                pi.cancel()
            }
            activityTransitionReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {
        } finally {
            activityTransitionPendingIntent = null
            activityTransitionReceiver = null
            isActivityRecognitionActive = false
        }
    }

    /**
     * Pemasa latar belakang bebas (setiap 60 saat) supaya log bateri app, pertukaran mod tidur,
     * sambungan semula Active Viewing, dan penghantaran laluan luar talian tetap berjalan walaupun telefon pegun.
     */
    private fun startAppBatteryMonitorLoop() {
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
                    evaluateProfileAndBattery(now, battery.level, battery.isCharging)
                    lastUploadedLocation?.let { stationaryLoc ->
                        evaluateExtendedUnscheduledStop(stationaryLoc, now)
                    }
                }

                // Jika ada rekod laluan luar talian tertunggak dan sambungan internet sudah pulih
                if (OfflineRouteQueueHelper.isNetworkAvailable(this@LocationTrackingService)) {
                    if (uploadMutex.tryLock()) {
                        try {
                            val flushed = locationRepository.flushOfflineRouteQueue(this@LocationTrackingService)
                            if (flushed > 0) {
                                AppBatteryLogHelper.recordFirestoreUpload()
                            }
                        } finally {
                            uploadMutex.unlock()
                        }
                    }
                }
            }
        }
    }

    private fun evaluateProfileAndBattery(now: Long, batteryLevel: Int, isCharging: Boolean) {
        synchronized(profileLock) {
            val stationaryDuration = now - lastMovementTimeMs
            val isStationary = stationaryDuration >= IDLE_THRESHOLD_MS
            val targetProfile = resolveTargetProfile(
                isStationary = isStationary,
                batteryLevel = batteryLevel,
                isCharging = isCharging
            )

            if (targetProfile != currentProfile) {
                val oldProfile = currentProfile
                currentProfile = targetProfile
                if (targetProfile == PowerProfile.STATIONARY_NORMAL ||
                    targetProfile == PowerProfile.STATIONARY_LOW_BATTERY
                ) {
                    lastEnteredStationaryMs = now
                }
                AppBatteryLogHelper.logAppUsageCheckpoint(
                    context = this,
                    reason = "Tukar Mod -> ${targetProfile.name}",
                    profileName = oldProfile.name,
                    phoneBatteryLevel = batteryLevel,
                    isCharging = isCharging
                )
                lastBatteryLogTimeMs = now
                lastLoggedBatteryLevel = batteryLevel
                lastLoggedChargingState = isCharging
                restartLocationUpdates()
            } else {
                evaluatePeriodicAppBatteryLog(now, batteryLevel, isCharging)
            }

            // Sensor accelerometer hanya dihidupkan sebagai sandaran bangun jika Activity Recognition tiada
            val needFallbackWakeupSensor = isStationary && !isActivityRecognitionActive
            updateSensorState(needFallbackWakeupSensor)
        }
    }

    private fun evaluatePeriodicAppBatteryLog(now: Long, batteryLevel: Int, isCharging: Boolean) {
        if (lastLoggedBatteryLevel == -1) {
            lastLoggedBatteryLevel = batteryLevel
            lastLoggedChargingState = isCharging
            return
        }

        val chargingChanged = lastLoggedChargingState != null && lastLoggedChargingState != isCharging
        val batteryStepReached = abs(batteryLevel - lastLoggedBatteryLevel) >= 5
        val periodicIntervalReached = (now - lastBatteryLogTimeMs) >= APP_BATTERY_LOG_INTERVAL_MS

        if (chargingChanged || batteryStepReached || periodicIntervalReached) {
            val reason = when {
                chargingChanged -> if (isCharging) "Mula Mengecas" else "Cabut Pengecas"
                batteryStepReached -> "Perubahan 5% Bateri"
                else -> "Laporan 30 Minit"
            }
            AppBatteryLogHelper.logAppUsageCheckpoint(
                context = this,
                reason = reason,
                profileName = currentProfile.name,
                phoneBatteryLevel = batteryLevel,
                isCharging = isCharging
            )
            AppDiagnosticLogHelper.flushGpsDriftSummary(this)
            lastBatteryLogTimeMs = now
            lastLoggedBatteryLevel = batteryLevel
            lastLoggedChargingState = isCharging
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

    private fun evaluatePrivateZonesByGps(loc: Location, now: Long) {
        val allPlaces = secureStorage.getPrivatePlaces() + secureStorage.getFamilyPlaces()
        if (allPlaces.isEmpty()) return

        val statePrefs = getSharedPreferences("keluargamy360_private_zone_state", Context.MODE_PRIVATE)
        val cooldownPrefs = getSharedPreferences("keluargamy360_geofence_cooldown", Context.MODE_PRIVATE)
        val distanceResult = FloatArray(1)
        val userName = FirebaseAuth.getInstance().currentUser?.displayName?.takeIf { it.isNotBlank() }
            ?: secureStorage.getCachedUserName()
            ?: "Ahli Keluarga"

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
                    if (place.isPrivate) {
                        PrivateZoneLogHelper.appendEvent(this, place.name, isInsideNow)
                        val msg = if (isInsideNow) {
                            "Anda telah tiba di zon peribadi: ${place.name}."
                        } else {
                            "Anda telah keluar dari zon peribadi: ${place.name}."
                        }
                        showPrivateZoneNotification("Zon Peribadi: ${place.name}", msg)
                    } else {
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
                        showPrivateZoneNotification("Kemas Kini Zon: ${place.name}", localMsg)
                        serviceScope.launch {
                            withTimeoutOrNull(4500L) {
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
    }

    private fun showDriverStopPreWarningNotification(minsStopped: Int, thresholdMinutes: Int) {
        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return

        val openIntent = Intent(this, MainActivity::class.java)
        val openPendingIntent = PendingIntent.getActivity(
            this,
            STOP_WARNING_NOTIF_ID,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        val snoozeIntent = Intent(ACTION_SNOOZE_STOP_ALERT).setPackage(packageName)
        val snoozePendingIntent = PendingIntent.getBroadcast(
            this,
            STOP_WARNING_NOTIF_ID + 1,
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, NotificationSoundHelper.getGeofenceChannelId(this))
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle("Semakan Berhenti ($minsStopped Minit)")
            .setContentText("Berhenti di luar zon selamat. Keluarga dimaklumkan pada minit ke-$thresholdMinutes.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPendingIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Singgah Sekejap (+30m)",
                snoozePendingIntent
            )
            .build()

        NotificationManagerCompat.from(this).notify(STOP_WARNING_NOTIF_ID, notification)
    }

    private fun showPrivateZoneNotification(title: String, body: String) {
        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return

        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            title.hashCode(),
            openIntent,
            PendingIntent.FLAG_IMMUTABLE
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

        NotificationManagerCompat.from(this).notify(title.hashCode(), notification)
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

    /**
     * Memantau jika pengguna yang sedang memandu (>= 2 km atau >= 35 km/j) berhenti terlalu lama
     * di luar mana-mana Zon Selamat (Keluarga atau Peribadi).
     * 5 minit sebelum had masa tamat, notifikasi peringatan senyap dihantar kepada pemandu dahulu.
     */
    private fun evaluateExtendedUnscheduledStop(loc: Location, now: Long) {
        if (!secureStorage.isExtendedStopAlertEnabled()) return

        // Hanya aktif selepas perjalanan kenderaan sahih (>= 2 km atau pernah laju >= 35 km/j)
        val wasDrivingTrip = currentTripDistanceMeters >= 2000f || currentTripPeakSpeedKmh >= 35f
        if (!wasDrivingTrip) return

        // Jika sistem mengesan pemandu keluar berjalan kaki >= 30 saat (contohnya masuk kedai/pasar raya),
        // anggap pengguna sudah meletak kenderaan dengan selamat dan reset pemasa berhenti lama.
        if (walkingDetectedStartMs > 0L && (now - walkingDetectedStartMs) >= 30_000L) {
            currentTripDistanceMeters = 0f
            currentTripPeakSpeedKmh = 0f
            sentStopWarningToDriver = false
            sentExtendedStopToFamily = false
            stopAlertExtraDelayMs = 0L
            walkingDetectedStartMs = 0L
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
        val driverPreWarnMs = (thresholdMs - 300_000L).coerceAtLeast(600_000L) // 5 minit sebelum had

        if (stationaryMs < driverPreWarnMs) return

        // Semak sama ada lokasi semasa berada di dalam mana-mana Zon Selamat (Keluarga atau Peribadi)
        val allZones = secureStorage.getFamilyPlaces() + secureStorage.getPrivatePlaces()
        val distBuf = FloatArray(1)
        val isInsideAnySafeZone = allZones.any { zone ->
            Location.distanceBetween(loc.latitude, loc.longitude, zone.latitude, zone.longitude, distBuf)
            distBuf[0] <= (zone.radiusMeters + 50f)
        }
        if (isInsideAnySafeZone) {
            // Selamat berada dalam zon berdaftar -> reset perjalanan
            currentTripDistanceMeters = 0f
            currentTripPeakSpeedKmh = 0f
            sentStopWarningToDriver = false
            sentExtendedStopToFamily = false
            stopAlertExtraDelayMs = 0L
            return
        }

        // Peringatan awal kepada pemandu 5 minit sebelum amaran dihantar kepada keluarga
        // Dilengkapi butang tindakan pantas "Singgah Sekejap (+30m)" terus pada notifikasi
        if (!sentStopWarningToDriver && stationaryMs in driverPreWarnMs until thresholdMs) {
            sentStopWarningToDriver = true
            val minsStopped = (stationaryMs / 60_000L).toInt()
            showDriverStopPreWarningNotification(minsStopped, effectiveThresholdMinutes)
            return
        }

        // Hantar makluman tenang kepada keluarga selepas melebihi had masa berhenti
        if (!sentExtendedStopToFamily &&
            stationaryMs >= thresholdMs &&
            (now - lastExtendedStopAlertMs) >= 3_600_000L
        ) {
            sentExtendedStopToFamily = true
            lastExtendedStopAlertMs = now
            val actualMinsStopped = (stationaryMs / 60_000L).toInt()
            val userName = FirebaseAuth.getInstance().currentUser?.displayName?.takeIf { it.isNotBlank() }
                ?: secureStorage.getCachedUserName()
                ?: "Ahli Keluarga"
            val coordsText = String.format(java.util.Locale.US, "%.4f, %.4f", loc.latitude, loc.longitude)
            val msg = "Info Perjalanan: $userName berhenti selama $actualMinsStopped minit di luar zon selamat ($coordsText). Sila semak jika perlu."

            AppDiagnosticLogHelper.logServiceLifecycle(
                context = this,
                eventTitle = "Amaran Berhenti Lama Dihantar ($actualMinsStopped minit)",
                extraDetail = "Koordinat: $coordsText | Jarak perjalanan sebelum berhenti: ${String.format(java.util.Locale.US, "%.1f km", currentTripDistanceMeters / 1000f)}"
            )

            serviceScope.launch {
                withTimeoutOrNull(4500L) {
                    locationRepository.postFamilyAlert(
                        type = "STOP_ALERT",
                        message = msg
                    )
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

        // Sandaran bangun (hanya digunakan jika kebenaran Activity Recognition tidak diberikan):
        // Memerlukan tempoh bertenang 30s & gerakan berterusan sekurang-kurangnya 8 saat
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
                evaluateProfileAndBattery(now, battery.level, battery.isCharging)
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
        currentProfile = resolveTargetProfile(
            isStationary = false,
            batteryLevel = battery.level,
            isCharging = battery.isCharging
        )
        if (lastLoggedBatteryLevel == -1) {
            lastBatteryLogTimeMs = now
            lastLoggedBatteryLevel = battery.level
            lastLoggedChargingState = battery.isCharging
            AppBatteryLogHelper.logAppUsageCheckpoint(
                context = this,
                reason = "Servis Mula",
                profileName = currentProfile.name,
                phoneBatteryLevel = battery.level,
                isCharging = battery.isCharging
            )
            AppDiagnosticLogHelper.logServiceLifecycle(
                context = this,
                eventTitle = "Servis Penjejakan GPS Dimulakan",
                extraDetail = "Profil awal: ${currentProfile.name} | Rangkaian: ${AppDiagnosticLogHelper.detectNetworkMode(this)}"
            )
        }
        startLocationUpdates()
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
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE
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
        val battery = BatteryHelper.getBatteryStatus(this)
        AppBatteryLogHelper.logAppUsageCheckpoint(
            context = this,
            reason = "Servis Dihentikan",
            profileName = currentProfile.name,
            phoneBatteryLevel = battery.level,
            isCharging = battery.isCharging
        )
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
        private const val ACTION_ACTIVITY_TRANSITION = "com.muzrc.keluargamy360.ACTION_ACTIVITY_TRANSITION"
        private const val ACTION_SNOOZE_STOP_ALERT = "com.muzrc.keluargamy360.ACTION_SNOOZE_STOP_ALERT"
        private const val IDLE_THRESHOLD_MS = 120_000L              // Masuk mod tidur selepas 2 minit pegun
        private const val STATIONARY_COOLDOWN_MS = 30_000L          // Tempoh bertenang 30s selepas masuk mod tidur
        private const val SUSTAINED_WAKEUP_MS = 8_000L              // Sandaran accelerometer: gerakan berterusan 8s
        private const val HEARTBEAT_NORMAL_MS = 300_000L            // Hantar status pegun setiap 5 minit
        private const val HEARTBEAT_LOW_BATTERY_MS = 600_000L       // Hantar status pegun setiap 10 minit (<20%)
        private const val ACTIVE_VIEWING_MAX_MS = 600_000L          // Had maksimum Active Viewing: 10 minit
        private const val APP_BATTERY_LOG_INTERVAL_MS = 1_800_000L  // Rekod statistik tenaga app setiap 30 minit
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
