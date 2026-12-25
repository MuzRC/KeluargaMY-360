package com.muzrc.keluargamy360.ui.map

import android.Manifest
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.animation.LinearInterpolator
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.muzrc.keluargamy360.data.model.DecryptedMemberLocation
import com.muzrc.keluargamy360.service.LocationTrackingService
import com.muzrc.keluargamy360.util.PermissionHelper
import com.muzrc.keluargamy360.util.RoadDistanceHelper
import kotlinx.coroutines.delay
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.BackgroundLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private const val SATELLITE_STYLE_JSON = """
{
  "version": 8,
  "sources": {
    "esri-satellite": {
      "type": "raster",
      "tiles": [
        "https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/{z}/{y}/{x}"
      ],
      "tileSize": 256,
      "attribution": "Esri, Maxar, Earthstar Geographics"
    }
  },
  "layers": [
    {
      "id": "esri-satellite-layer",
      "type": "raster",
      "source": "esri-satellite",
      "minzoom": 0,
      "maxzoom": 19
    }
  ]
}
"""

private fun buildMapStyle(mode: Int): Style.Builder {
    return when (mode) {
        2 -> Style.Builder().fromJson(SATELLITE_STYLE_JSON)
        else -> Style.Builder().fromUri("https://tiles.openfreemap.org/styles/liberty")
    }
}

private fun applyStyleTheme(style: Style, mode: Int) {
    if (mode != 1 || !style.isFullyLoaded) return
    for (layer in style.layers) {
        val id = layer.id.lowercase(Locale.US)
        when (layer) {
            is BackgroundLayer -> {
                runCatching { layer.setProperties(PropertyFactory.backgroundColor("#1E293B")) }
            }
            is FillLayer -> {
                val fillHex = when {
                    "water" in id -> "#0F172A"
                    "park" in id || "forest" in id || "wood" in id || "grass" in id || "landcover" in id -> "#18332B"
                    "building" in id -> "#334155"
                    else -> "#243247"
                }
                runCatching { layer.setProperties(PropertyFactory.fillColor(fillHex)) }
            }
            is LineLayer -> {
                val lineHex = when {
                    "water" in id -> "#1E3A5F"
                    "motorway" in id || "trunk" in id || "primary" in id -> "#FBBF24"
                    "secondary" in id || "tertiary" in id -> "#CBD5E1"
                    "boundary" in id || "admin" in id -> "#64748B"
                    else -> "#94A3B8"
                }
                runCatching { layer.setProperties(PropertyFactory.lineColor(lineHex)) }
            }
            is SymbolLayer -> {
                runCatching {
                    layer.setProperties(
                        PropertyFactory.textColor("#F8FAFC"),
                        PropertyFactory.textHaloColor("#0F172A"),
                        PropertyFactory.textHaloWidth(1.5f)
                    )
                }
            }
        }
    }
}

private fun isValidMapCoord(lat: Double, lng: Double): Boolean {
    return lat.isFinite() &&
        lng.isFinite() &&
        lat in -90.0..90.0 &&
        lng in -180.0..180.0 &&
        !(lat == 0.0 && lng == 0.0)
}

private data class MemberAnimPlan(
    val startLat: Double,
    val startLng: Double,
    val targetLat: Double,
    val targetLng: Double,
    val travelDurationMs: Long,
    val deadReckonLat: Double,
    val deadReckonLng: Double,
    val totalDurationMs: Long
)

private fun projectDeadReckoning(
    fromLat: Double,
    fromLng: Double,
    toLat: Double,
    toLng: Double,
    speedKmh: Float,
    projectionSeconds: Float = 1.4f
): Pair<Double, Double> {
    if (speedKmh < 8f || !speedKmh.isFinite()) return toLat to toLng

    val dLatRad = Math.toRadians(toLat - fromLat)
    val dLngRad = Math.toRadians(toLng - fromLng)
    val avgLatRad = Math.toRadians((fromLat + toLat) * 0.5)
    val x = dLngRad * cos(avgLatRad)
    val y = dLatRad
    if (x == 0.0 && y == 0.0) return toLat to toLng

    val bearingRad = atan2(x, y)
    val speedMps = (speedKmh / 3.6f) * 0.75f
    val lookaheadMeters = (speedMps * projectionSeconds).coerceIn(0f, 25f)
    if (lookaheadMeters < 1.5f) return toLat to toLng

    val earthRadius = 6378137.0
    val cosToLat = cos(Math.toRadians(toLat)).coerceAtLeast(0.01)
    val deltaLat = (lookaheadMeters * cos(bearingRad)) / earthRadius
    val deltaLng = (lookaheadMeters * sin(bearingRad)) / (earthRadius * cosToLat)

    val nextLat = toLat + Math.toDegrees(deltaLat)
    val nextLng = toLng + Math.toDegrees(deltaLng)
    return if (isValidMapCoord(nextLat, nextLng)) nextLat to nextLng else toLat to toLng
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapScreen(
    viewModel: MapViewModel,
    onNavigateToPlaces: () -> Unit,
    onSignOut: () -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val screenDensity = remember(context) { context.resources.displayMetrics.density.coerceIn(1f, 4f) }

    val currentUserId = viewModel.currentUserId
    val myLocation = remember(uiState.members, currentUserId) {
        uiState.members.find { it.uid == currentUserId }
    }

    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    val isMapDisposed = remember { AtomicBoolean(false) }
    val styleRequestGen = remember { AtomicInteger(0) }
    var isMapResumed by remember { mutableStateOf(false) }
    var isFullscreenMap by remember { mutableStateOf(false) }
    var showSosDialog by remember { mutableStateOf(false) }

    // Simpan UID sahaja supaya dialog sentiasa memaparkan data ahli terkini & auto-tutup jika ahli dibuang
    var mapActionMemberUid by remember { mutableStateOf<String?>(null) }
    var nicknameTargetMemberUid by remember { mutableStateOf<String?>(null) }
    var removeTargetMemberUid by remember { mutableStateOf<String?>(null) }
    var nicknameInput by remember { mutableStateOf("") }

    var longPressZoneCoords by remember { mutableStateOf<LatLng?>(null) }
    var longPressZoneName by remember { mutableStateOf("") }
    var longPressZoneRadius by remember { mutableFloatStateOf(150f) }

    var hasBatteryExemption by remember {
        mutableStateOf(PermissionHelper.isIgnoringBatteryOptimizations(context))
    }
    var hadBackgroundLocation by remember {
        mutableStateOf(PermissionHelper.hasBackgroundLocation(context))
    }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    // Susunan LIFO: BackHandler sejarah didaftar dulu, skrin penuh kedua supaya skrin penuh ditutup dahulu
    BackHandler(enabled = uiState.historyOwnerName != null) {
        viewModel.clear24HourRoute()
    }
    BackHandler(enabled = isFullscreenMap) {
        isFullscreenMap = false
    }

    val renderedCoords = remember { mutableMapOf<String, Pair<Double, Double>>() }
    val lastTargetCoords = remember { mutableMapOf<String, Pair<Double, Double>>() }
    val lastCoordArrivalMs = remember { mutableMapOf<String, Long>() }
    val animTargetDeadlineMs = remember { mutableMapOf<String, Long>() }
    var activePinAnimator by remember { mutableStateOf<ValueAnimator?>(null) }
    var cameraAnimateUntilElapsedMs by remember { mutableLongStateOf(0L) }

    val latestMembers by rememberUpdatedState(uiState.members)
    val latestSafePlaces by rememberUpdatedState(uiState.safePlaces)
    val latestHistoryRoute by rememberUpdatedState(uiState.activeHistoryRoute)
    val latestSelectedUid by rememberUpdatedState(uiState.selectedMember?.uid)
    val latestIsFollowing by rememberUpdatedState(uiState.isCameraFollowing)
    val latestNowMs by rememberUpdatedState(nowMs)

    // Pemasa berpusat 30 saat untuk menyegarkan status masa kad, pin luar talian & nadi tontonan aktif
    LaunchedEffect(isMapResumed) {
        if (!isMapResumed) return@LaunchedEffect
        nowMs = System.currentTimeMillis()
        while (true) {
            delay(30_000L)
            nowMs = System.currentTimeMillis()
            viewModel.notifyActiveViewing(true)
        }
    }

    val activityPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && uiState.isTrackingEnabled) {
            runCatching { LocationTrackingService.start(context) }
        }
    }

    val bgPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hadBackgroundLocation = PermissionHelper.hasBackgroundLocation(context)
        if (granted) {
            viewModel.refreshSystemGeofences(forceRefresh = true)
        }
        if (uiState.isTrackingEnabled) {
            runCatching { LocationTrackingService.start(context) }
        }
    }

    val fgPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { perms ->
        val fineGranted = perms[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarseGranted = perms[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (fineGranted) {
            if (uiState.isTrackingEnabled) {
                runCatching { LocationTrackingService.start(context) }
            }
            viewModel.refreshSystemGeofences(forceRefresh = true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !PermissionHelper.hasBackgroundLocation(context)
            ) {
                bgPermLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        } else if (coarseGranted) {
            Toast.makeText(
                context,
                "Sila pilih 'Lokasi Tepat' supaya penjejakan GPS dan zon selamat berfungsi dengan tepat.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    // Dijalankan sekali per sesi supaya tukar tab tidak memicu semula dialog kebenaran
    LaunchedEffect(Unit) {
        if (viewModel.hasInitializedLocationSession) return@LaunchedEffect
        viewModel.hasInitializedLocationSession = true

        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            perms.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        if (PermissionHelper.hasFineLocation(context)) {
            if (uiState.isTrackingEnabled) {
                runCatching { LocationTrackingService.start(context) }
            }
            viewModel.refreshSystemGeofences(forceRefresh = false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.ACTIVITY_RECOGNITION
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                activityPermLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
            }
        } else {
            fgPermLauncher.launch(perms.toTypedArray())
        }
    }

    fun buildMembersAtRenderedCoords(members: List<DecryptedMemberLocation>): List<DecryptedMemberLocation> {
        return members.map { m ->
            val pos = renderedCoords[m.uid]
            if (pos != null) m.copy(latitude = pos.first, longitude = pos.second) else m
        }
    }

    val coordSignature = remember(uiState.members) {
        uiState.members.map { "${it.uid}:${it.latitude}:${it.longitude}" }
    }

    // Animasi koordinat pin ahli (terpisah daripada perubahan nama/bateri/status luar talian)
    DisposableEffect(coordSignature, mapLibreMap, isMapResumed) {
        val map = mapLibreMap
        val targetMembers = latestMembers

        if (map != null && !isMapDisposed.get()) {
            activePinAnimator?.cancel()
            activePinAnimator = null

            val activeUids = targetMembers.map { it.uid }.toSet()
            renderedCoords.keys.retainAll(activeUids)
            lastTargetCoords.keys.retainAll(activeUids)
            lastCoordArrivalMs.keys.retainAll(activeUids)
            animTargetDeadlineMs.keys.retainAll(activeUids)

            if (targetMembers.isEmpty()) {
                MapMarkerHelper.updateMembers(map, emptyList(), latestNowMs)
            } else if (!isMapResumed) {
                targetMembers.forEach { m ->
                    val pair = m.latitude to m.longitude
                    renderedCoords[m.uid] = pair
                    lastTargetCoords[m.uid] = pair
                    animTargetDeadlineMs.remove(m.uid)
                }
            } else {
                val nowElapsed = SystemClock.elapsedRealtime()
                val distBuffer = FloatArray(1)

                val animPlans = targetMembers.associate { m ->
                    val prevRendered = renderedCoords[m.uid]
                    val prevTarget = lastTargetCoords[m.uid]
                    val targetPair = m.latitude to m.longitude

                    val isNewCoordinate = prevTarget == null || prevTarget != targetPair
                    val prevArrival = lastCoordArrivalMs[m.uid] ?: nowElapsed
                    val arrivalDeltaMs = if (isNewCoordinate) {
                        lastTargetCoords[m.uid] = targetPair
                        lastCoordArrivalMs[m.uid] = nowElapsed
                        (nowElapsed - prevArrival).coerceIn(2200L, 10000L)
                    } else {
                        ((animTargetDeadlineMs[m.uid] ?: nowElapsed) - nowElapsed).coerceAtLeast(0L)
                    }

                    if (prevRendered == null) {
                        animTargetDeadlineMs.remove(m.uid)
                        m.uid to MemberAnimPlan(
                            m.latitude, m.longitude, m.latitude, m.longitude, 0L,
                            m.latitude, m.longitude, 0L
                        )
                    } else {
                        Location.distanceBetween(
                            prevRendered.first,
                            prevRendered.second,
                            m.latitude,
                            m.longitude,
                            distBuffer
                        )
                        val distanceMeters = distBuffer[0]

                        when {
                            distanceMeters > 5000f || distanceMeters < 1.2f -> {
                                animTargetDeadlineMs.remove(m.uid)
                                m.uid to MemberAnimPlan(
                                    m.latitude, m.longitude, m.latitude, m.longitude, 0L,
                                    m.latitude, m.longitude, 0L
                                )
                            }
                            !isNewCoordinate -> {
                                // Sambung baki tempoh asal tanpa tetapkan semula 3.5s (elak Zeno crawl)
                                val remainingMs = arrivalDeltaMs.coerceIn(0L, 8500L)
                                m.uid to MemberAnimPlan(
                                    startLat = prevRendered.first,
                                    startLng = prevRendered.second,
                                    targetLat = m.latitude,
                                    targetLng = m.longitude,
                                    travelDurationMs = remainingMs,
                                    deadReckonLat = m.latitude,
                                    deadReckonLng = m.longitude,
                                    totalDurationMs = remainingMs
                                )
                            }
                            m.speedKmh >= 8f && distanceMeters <= 400f -> {
                                val speedMps = (m.speedKmh / 3.6f).coerceAtLeast(1f)
                                val physicsDurationMs = ((distanceMeters / speedMps) * 1000f).toLong()
                                val travelMs = maxOf(physicsDurationMs, arrivalDeltaMs).coerceIn(2200L, 8500L)
                                val (drLat, drLng) = projectDeadReckoning(
                                    fromLat = prevRendered.first,
                                    fromLng = prevRendered.second,
                                    toLat = m.latitude,
                                    toLng = m.longitude,
                                    speedKmh = m.speedKmh,
                                    projectionSeconds = 1.4f
                                )
                                val drExtraMs = if (drLat != m.latitude || drLng != m.longitude) 1400L else 0L
                                val totalMs = travelMs + drExtraMs
                                animTargetDeadlineMs[m.uid] = nowElapsed + totalMs
                                m.uid to MemberAnimPlan(
                                    startLat = prevRendered.first,
                                    startLng = prevRendered.second,
                                    targetLat = m.latitude,
                                    targetLng = m.longitude,
                                    travelDurationMs = travelMs,
                                    deadReckonLat = drLat,
                                    deadReckonLng = drLng,
                                    totalDurationMs = totalMs
                                )
                            }
                            else -> {
                                val travelMs = arrivalDeltaMs.coerceIn(2200L, 7500L)
                                animTargetDeadlineMs[m.uid] = nowElapsed + travelMs
                                m.uid to MemberAnimPlan(
                                    startLat = prevRendered.first,
                                    startLng = prevRendered.second,
                                    targetLat = m.latitude,
                                    targetLng = m.longitude,
                                    travelDurationMs = travelMs,
                                    deadReckonLat = m.latitude,
                                    deadReckonLng = m.longitude,
                                    totalDurationMs = travelMs
                                )
                            }
                        }
                    }
                }

                val maxDuration = animPlans.values.maxOfOrNull { it.totalDurationMs } ?: 0L

                if (maxDuration <= 0L) {
                    targetMembers.forEach { m ->
                        renderedCoords[m.uid] = m.latitude to m.longitude
                    }
                    MapMarkerHelper.updateMembers(map, targetMembers, latestNowMs)
                    if (latestIsFollowing && SystemClock.elapsedRealtime() >= cameraAnimateUntilElapsedMs) {
                        targetMembers.find { it.uid == latestSelectedUid }?.let { sel ->
                            map.moveCamera(CameraUpdateFactory.newLatLng(LatLng(sel.latitude, sel.longitude)))
                        }
                    }
                } else {
                    var lastGeoJsonPushMs = 0L
                    var lastCameraPushMs = 0L

                    val animator = ValueAnimator.ofFloat(0f, maxDuration.toFloat()).apply {
                        duration = maxDuration
                        interpolator = LinearInterpolator()
                        addUpdateListener { anim ->
                            if (isMapDisposed.get()) {
                                anim.cancel()
                                return@addUpdateListener
                            }
                            val tickNow = SystemClock.elapsedRealtime()
                            val isFinalFrame = anim.animatedFraction >= 0.995f
                            if (!isFinalFrame && (tickNow - lastGeoJsonPushMs) < 33L) return@addUpdateListener
                            lastGeoJsonPushMs = tickNow

                            val elapsed = (anim.animatedValue as Float).toLong()
                            val currentList = latestMembers
                            var followedLatLng: LatLng? = null

                            val interpolatedList = ArrayList<DecryptedMemberLocation>(currentList.size)
                            for (m in currentList) {
                                val plan = animPlans[m.uid]
                                if (plan == null || plan.totalDurationMs <= 0L) {
                                    renderedCoords[m.uid] = m.latitude to m.longitude
                                    if (m.uid == latestSelectedUid) {
                                        followedLatLng = LatLng(m.latitude, m.longitude)
                                    }
                                    interpolatedList.add(m)
                                } else if (elapsed <= plan.travelDurationMs || plan.totalDurationMs <= plan.travelDurationMs) {
                                    val fraction = (elapsed.toFloat() / plan.travelDurationMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                                    val curLat = plan.startLat + (plan.targetLat - plan.startLat) * fraction
                                    val curLng = plan.startLng + (plan.targetLng - plan.startLng) * fraction
                                    renderedCoords[m.uid] = curLat to curLng
                                    if (m.uid == latestSelectedUid) {
                                        followedLatLng = LatLng(curLat, curLng)
                                    }
                                    interpolatedList.add(m.copy(latitude = curLat, longitude = curLng))
                                } else {
                                    val drSpan = (plan.totalDurationMs - plan.travelDurationMs).coerceAtLeast(1L)
                                    val drFraction = ((elapsed - plan.travelDurationMs).toFloat() / drSpan.toFloat()).coerceIn(0f, 1f)
                                    val curLat = plan.targetLat + (plan.deadReckonLat - plan.targetLat) * drFraction
                                    val curLng = plan.targetLng + (plan.deadReckonLng - plan.targetLng) * drFraction
                                    renderedCoords[m.uid] = curLat to curLng
                                    if (m.uid == latestSelectedUid) {
                                        followedLatLng = LatLng(curLat, curLng)
                                    }
                                    interpolatedList.add(m.copy(latitude = curLat, longitude = curLng))
                                }
                            }

                            MapMarkerHelper.updateMembers(map, interpolatedList, latestNowMs)

                            if (latestIsFollowing &&
                                tickNow >= cameraAnimateUntilElapsedMs &&
                                (isFinalFrame || (tickNow - lastCameraPushMs) >= 45L)
                            ) {
                                lastCameraPushMs = tickNow
                                followedLatLng?.let { pos ->
                                    map.moveCamera(CameraUpdateFactory.newLatLng(pos))
                                }
                            }
                        }
                        start()
                    }
                    activePinAnimator = animator
                }
            }
        }

        onDispose {
            activePinAnimator?.cancel()
            activePinAnimator = null
        }
    }

    // Kemas kini lencana bateri/nama/status luar talian tanpa mengganggu animator koordinat
    val metadataSignature = remember(uiState.members, nowMs) {
        val bucket = nowMs / 30_000L
        bucket to uiState.members.map {
            "${it.uid}:${it.name}:${it.batteryLevel}:${it.isCharging}:${it.speedKmh.roundToInt()}:${it.updatedAt}"
        }
    }
    LaunchedEffect(metadataSignature, mapLibreMap, isMapResumed) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (isMapDisposed.get() || !isMapResumed) return@LaunchedEffect
        if (activePinAnimator?.isRunning == true) return@LaunchedEffect
        MapMarkerHelper.updateMembers(map, buildMembersAtRenderedCoords(latestMembers), nowMs)
    }

    LaunchedEffect(uiState.safePlaces, mapLibreMap) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (isMapDisposed.get()) return@LaunchedEffect
        MapMarkerHelper.updateSafePlaces(map, uiState.safePlaces)
    }

    LaunchedEffect(uiState.activeHistoryRoute, mapLibreMap) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (isMapDisposed.get()) return@LaunchedEffect
        MapMarkerHelper.updateHistoryRoute(map, uiState.activeHistoryRoute)

        val validRoute = uiState.activeHistoryRoute.filter { isValidMapCoord(it.latitude, it.longitude) }
        if (validRoute.size >= 2) {
            viewModel.setCameraFollowing(false)
            val boundsBuilder = LatLngBounds.Builder()
            validRoute.forEach { boundsBuilder.include(LatLng(it.latitude, it.longitude)) }
            val bounds = runCatching { boundsBuilder.build() }.getOrNull() ?: return@LaunchedEffect
            cameraAnimateUntilElapsedMs = SystemClock.elapsedRealtime() + 800L
            if (bounds.latitudeSpan < 0.0005 && bounds.longitudeSpan < 0.0005) {
                map.animateCamera(CameraUpdateFactory.newLatLngZoom(bounds.center, 16.0), 700)
            } else {
                map.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, 100), 700)
            }
        }
    }

    // Hanya zum kamera apabila UID pilihan benar-benar bertukar (elak merampas kamera masa balik dari tab lain)
    LaunchedEffect(uiState.selectedMember?.uid, mapLibreMap) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (isMapDisposed.get()) return@LaunchedEffect
        val target = uiState.selectedMember ?: return@LaunchedEffect
        if (uiState.historyOwnerName != null || uiState.activeHistoryRoute.isNotEmpty()) return@LaunchedEffect
        if (viewModel.lastFocusedMemberUid == target.uid && viewModel.savedCameraState != null) return@LaunchedEffect

        viewModel.lastFocusedMemberUid = target.uid
        viewModel.setCameraFollowing(true)
        val currentPos = renderedCoords[target.uid] ?: (target.latitude to target.longitude)
        if (isValidMapCoord(currentPos.first, currentPos.second)) {
            cameraAnimateUntilElapsedMs = SystemClock.elapsedRealtime() + 1000L
            map.animateCamera(
                CameraUpdateFactory.newLatLngZoom(LatLng(currentPos.first, currentPos.second), 16.0),
                900
            )
        }
    }

    val mapActionMember = remember(mapActionMemberUid, uiState.members) {
        mapActionMemberUid?.let { uid -> uiState.members.find { it.uid == uid } }
    }
    val nicknameTargetMember = remember(nicknameTargetMemberUid, uiState.members) {
        nicknameTargetMemberUid?.let { uid -> uiState.members.find { it.uid == uid } }
    }
    val removeTargetMember = remember(removeTargetMemberUid, uiState.members) {
        removeTargetMemberUid?.let { uid -> uiState.members.find { it.uid == uid } }
    }

    // Dialog Tindakan Pantas (terbuka apabila tekan butang ⋮ pada kad atau ketik pin ahli di peta)
    mapActionMember?.let { member ->
        val isOwner = uiState.familyGroup?.ownerId == currentUserId
        val isNotMe = member.uid != currentUserId
        val isWaiting = member.updatedAt <= 0L
        val isOffline = !isWaiting && (nowMs - member.updatedAt) >= MapMarkerHelper.OFFLINE_THRESHOLD_MS
        val safeBattery = member.batteryLevel.coerceIn(0, 100)
        val hasValidDistCoords = isNotMe &&
            myLocation != null &&
            isValidMapCoord(myLocation.latitude, myLocation.longitude) &&
            isValidMapCoord(member.latitude, member.longitude)

        val actionGridKey = remember(
            member.uid,
            myLocation?.latitude,
            myLocation?.longitude,
            member.latitude,
            member.longitude,
            hasValidDistCoords
        ) {
            if (!hasValidDistCoords || myLocation == null) null
            else "${(myLocation.latitude * 1000).roundToInt()},${(myLocation.longitude * 1000).roundToInt()}->${(member.latitude * 1000).roundToInt()},${(member.longitude * 1000).roundToInt()}"
        }
        var roadEst by remember(actionGridKey) {
            mutableStateOf(
                if (!hasValidDistCoords || myLocation == null) null
                else RoadDistanceHelper.computeStraightLine(
                    myLocation.latitude,
                    myLocation.longitude,
                    member.latitude,
                    member.longitude
                )
            )
        }
        LaunchedEffect(actionGridKey) {
            if (hasValidDistCoords && myLocation != null && actionGridKey != null) {
                roadEst = RoadDistanceHelper.getRoadEstimate(
                    myLocation.latitude,
                    myLocation.longitude,
                    member.latitude,
                    member.longitude
                )
            }
        }
        val distanceText = roadEst?.formatCompact()
        val statusSummary = buildString {
            append("Bateri $safeBattery%")
            if (member.isCharging) append(" (Dicas)")
            if (isOffline) {
                append(" • Luar talian")
            } else if (!isWaiting && member.speedKmh >= 5f) {
                append(" • ${member.speedKmh.roundToInt()} km/j")
            }
            if (distanceText != null) append(" • $distanceText")
        }

        AlertDialog(
            onDismissRequest = { mapActionMemberUid = null },
            title = {
                Column {
                    Text(member.name, fontWeight = FontWeight.Bold)
                    Text(
                        text = statusSummary,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(member.addressText, style = MaterialTheme.typography.bodySmall)

                    if (isNotMe && isValidMapCoord(member.latitude, member.longitude)) {
                        Button(
                            onClick = {
                                mapActionMemberUid = null
                                val uri = Uri.parse(
                                    "geo:${member.latitude},${member.longitude}?q=${member.latitude},${member.longitude}(${Uri.encode(member.name)})"
                                )
                                val navIntent = Intent(Intent.ACTION_VIEW, uri)
                                try {
                                    context.startActivity(Intent.createChooser(navIntent, "Pandu ke ${member.name}"))
                                } catch (_: Exception) {
                                    Toast.makeText(context, "Tiada aplikasi peta/navigasi dijumpai.", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Navigation, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Pandu ke Lokasi (Waze / Maps)", fontWeight = FontWeight.Bold)
                        }
                    }

                    FilledTonalButton(
                        onClick = {
                            mapActionMemberUid = null
                            viewModel.load24HourRoute(member, 0)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Timeline, null)
                        Spacer(Modifier.width(8.dp))
                        Text("Lihat Sejarah Laluan (7 Hari)")
                    }

                    FilledTonalButton(
                        onClick = {
                            mapActionMemberUid = null
                            nicknameTargetMemberUid = member.uid
                            nicknameInput = uiState.memberNicknames[member.uid]?.takeIf { it.isNotBlank() } ?: member.name
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Edit, null)
                        Spacer(Modifier.width(8.dp))
                        Text("Ubah Nama Panggilan (Telefon Ini)")
                    }

                    if (isNotMe) {
                        FilledTonalButton(
                            onClick = {
                                mapActionMemberUid = null
                                viewModel.ringMemberDevice(member)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.NotificationsActive, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Deringkan Telefon (Walaupun Senyap)")
                        }
                    }

                    if (isOwner && isNotMe) {
                        OutlinedButton(
                            onClick = {
                                mapActionMemberUid = null
                                removeTargetMemberUid = member.uid
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.PersonRemove, null, tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(8.dp))
                            Text("Keluarkan dari Keluarga", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { mapActionMemberUid = null }) { Text("Tutup") }
            }
        )
    }

    // Dialog Pengesahan Keluarkan Ahli (elak tersentuh secara tidak sengaja)
    removeTargetMember?.let { target ->
        AlertDialog(
            onDismissRequest = { removeTargetMemberUid = null },
            icon = { Icon(Icons.Default.PersonRemove, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("Keluarkan Ahli Keluarga?", fontWeight = FontWeight.Bold) },
            text = {
                Text("Adakah anda pasti mahu mengeluarkan '${target.name}' daripada kumpulan keluarga ini? Lokasi beliau tidak lagi dipaparkan.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.removeMember(target)
                        removeTargetMemberUid = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("Keluarkan") }
            },
            dismissButton = {
                TextButton(onClick = { removeTargetMemberUid = null }) { Text("Batal") }
            }
        )
    }

    nicknameTargetMember?.let { target ->
        AlertDialog(
            onDismissRequest = { nicknameTargetMemberUid = null },
            title = { Text("Ubah Nama Panggilan") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Nama panggilan ini disimpan secara peribadi di telefon anda sahaja.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = nicknameInput,
                        onValueChange = { nicknameInput = it.take(40) },
                        label = { Text("Nama Panggilan (cth: Ayah, Ibu, Adik)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.setMemberNickname(target.uid, nicknameInput)
                    nicknameTargetMemberUid = null
                }) { Text("Simpan") }
            },
            dismissButton = {
                Row {
                    if (!uiState.memberNicknames[target.uid].isNullOrBlank()) {
                        TextButton(onClick = {
                            viewModel.setMemberNickname(target.uid, "")
                            nicknameTargetMemberUid = null
                        }) { Text("Set Semula") }
                    }
                    TextButton(onClick = { nicknameTargetMemberUid = null }) { Text("Batal") }
                }
            }
        )
    }

    // Dialog Cipta Zon Selamat Keluarga apabila pengguna tekan lama (Long-Press) di atas peta
    longPressZoneCoords?.let { tappedLatLng ->
        AlertDialog(
            onDismissRequest = { longPressZoneCoords = null },
            icon = { Icon(Icons.Default.AddLocationAlt, null, tint = MaterialTheme.colorScheme.primary) },
            title = { Text("Cipta Zon Selamat di Titik Ini") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = String.format(
                            Locale.US,
                            "Koordinat dipilih: %.5f, %.5f",
                            tappedLatLng.latitude,
                            tappedLatLng.longitude
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    OutlinedTextField(
                        value = longPressZoneName,
                        onValueChange = { longPressZoneName = it.take(60) },
                        label = { Text("Nama Zon (cth: Sekolah, Rumah Kampung)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column {
                        Text(
                            text = "Jejari Zon: ${longPressZoneRadius.roundToInt()} meter",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(
                            value = longPressZoneRadius,
                            onValueChange = { longPressZoneRadius = it },
                            valueRange = 100f..500f,
                            steps = 7
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = longPressZoneName.isNotBlank(),
                    onClick = {
                        viewModel.addSafePlace(
                            name = longPressZoneName,
                            lat = tappedLatLng.latitude,
                            lng = tappedLatLng.longitude,
                            radiusMeters = longPressZoneRadius
                        )
                        longPressZoneCoords = null
                        longPressZoneName = ""
                    }
                ) { Text("Simpan Zon") }
            },
            dismissButton = {
                TextButton(onClick = { longPressZoneCoords = null }) { Text("Batal") }
            }
        )
    }

    if (showSosDialog) {
        AlertDialog(
            onDismissRequest = { showSosDialog = false },
            icon = { Icon(Icons.Default.Warning, null, tint = Color.Red) },
            title = { Text("Hantar Isyarat Kecemasan SOS?") },
            text = { Text("Amaran kecemasan berserta lokasi masa nyata anda akan dihantar kepada semua ahli keluarga.") },
            confirmButton = {
                Button(
                    enabled = !uiState.isSendingSos,
                    onClick = { showSosDialog = false; viewModel.triggerSos() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.Red)
                ) { Text("HANTAR SOS SEKARANG") }
            },
            dismissButton = {
                TextButton(onClick = { showSosDialog = false }) { Text("Batal") }
            }
        )
    }

    Scaffold(
        topBar = {
            if (!isFullscreenMap) {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = uiState.familyGroup?.familyName ?: "KeluargaMY360",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${uiState.members.size} ahli aktif • Tersulit E2EE",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    },
                    actions = {
                        FilledTonalButton(
                            enabled = !uiState.isSendingCheckIn,
                            onClick = { viewModel.sendSafeCheckIn() },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.padding(end = 8.dp).height(36.dp)
                        ) {
                            Icon(Icons.Default.CheckCircle, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Saya Selamat", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                )
            }
        }
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            if (!isFullscreenMap && !uiState.isAutoStartConfigured) {
                Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.BatteryAlert, null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Aktifkan Auto-Lancar & Bateri supaya GPS tidak terhenti.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        if (!hasBatteryExemption) {
                            TextButton(onClick = {
                                runCatching {
                                    context.startActivity(PermissionHelper.createBatteryOptimizationIntent(context))
                                }.onFailure {
                                    Toast.makeText(
                                        context,
                                        "Sila matikan sekatan bateri secara manual di Tetapan aplikasi.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                hasBatteryExemption = PermissionHelper.isIgnoringBatteryOptimizations(context)
                            }) { Text("Bateri", fontWeight = FontWeight.Bold) }
                        }
                        TextButton(onClick = {
                            Toast.makeText(
                                context,
                                "Sila hidupkan 'Auto-lancar / Benarkan aktiviti latar belakang' untuk KeluargaMY360.",
                                Toast.LENGTH_LONG
                            ).show()
                            runCatching { PermissionHelper.openOemAutoStartSettings(context) }
                            viewModel.markAutoStartConfigured()
                        }) { Text("Auto-Lancar", fontWeight = FontWeight.Bold) }
                        IconButton(onClick = {
                            viewModel.markAutoStartConfigured()
                        }) {
                            Icon(Icons.Default.Close, "Tutup", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }

            uiState.historyOwnerName?.let { ownerName ->
                val dayKey = remember(nowMs) {
                    val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
                    "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.DAY_OF_YEAR)}"
                }
                val dayChipLabels = remember(dayKey) {
                    val fmt = SimpleDateFormat("dd MMM", Locale("ms", "MY"))
                    (0..6).map { offset ->
                        when (offset) {
                            0 -> offset to "Hari Ini"
                            1 -> offset to "Semalam"
                            else -> {
                                val c = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -offset) }
                                offset to fmt.format(Date(c.timeInMillis))
                            }
                        }
                    }
                }
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Sejarah Laluan: $ownerName",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = { viewModel.clear24HourRoute() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                            ) { Text("Tutup") }
                        }
                        if (uiState.isLoadingHistory) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 4.dp)
                            )
                        }
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)
                        ) {
                            items(dayChipLabels, key = { it.first }) { (offset, label) ->
                                FilterChip(
                                    selected = uiState.historyDayOffset == offset,
                                    onClick = { viewModel.selectHistoryDay(offset) },
                                    label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(if (isFullscreenMap) 1f else 0.55f)
            ) {
                val mapView = remember {
                    MapView(context).apply {
                        onCreate(null)
                        getMapAsync { map ->
                            if (isMapDisposed.get()) return@getMapAsync
                            mapLibreMap = map

                            viewModel.savedCameraState?.let { saved ->
                                if (isValidMapCoord(saved.latitude, saved.longitude)) {
                                    map.moveCamera(
                                        CameraUpdateFactory.newLatLngZoom(
                                            LatLng(saved.latitude, saved.longitude),
                                            saved.zoom
                                        )
                                    )
                                }
                            }

                            map.addOnCameraMoveStartedListener { reason ->
                                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                                    viewModel.setCameraFollowing(false)
                                }
                            }
                            map.addOnMapClickListener { tapPoint ->
                                val clickedUid = MapMarkerHelper.findClickedMemberUid(map, tapPoint, screenDensity)
                                if (clickedUid != null) {
                                    val tappedMember = latestMembers.find { it.uid == clickedUid }
                                    if (tappedMember != null) {
                                        viewModel.setCameraFollowing(true)
                                        if (latestSelectedUid == tappedMember.uid) {
                                            mapActionMemberUid = tappedMember.uid
                                        } else {
                                            viewModel.selectMember(tappedMember)
                                        }
                                        return@addOnMapClickListener true
                                    }
                                }
                                false
                            }
                            map.addOnMapLongClickListener { point ->
                                if (isValidMapCoord(point.latitude, point.longitude)) {
                                    longPressZoneCoords = point
                                    longPressZoneName = ""
                                    longPressZoneRadius = 150f
                                    true
                                } else {
                                    false
                                }
                            }

                            val initialMode = viewModel.uiState.value.mapStyleMode
                            val gen = styleRequestGen.incrementAndGet()
                            map.setStyle(buildMapStyle(initialMode)) { style ->
                                if (isMapDisposed.get() || styleRequestGen.get() != gen) return@setStyle
                                applyStyleTheme(style, initialMode)
                                MapMarkerHelper.setupLayers(style)
                                MapMarkerHelper.updateMembers(map, buildMembersAtRenderedCoords(latestMembers), latestNowMs)
                                MapMarkerHelper.updateSafePlaces(map, latestSafePlaces)
                                MapMarkerHelper.updateHistoryRoute(map, latestHistoryRoute)
                            }
                        }
                    }
                }

                DisposableEffect(lifecycleOwner, mapView) {
                    var isStarted = false
                    var isResumed = false

                    fun saveCurrentCamera() {
                        val pos = mapLibreMap?.cameraPosition ?: return
                        val target = pos.target ?: return
                        if (isValidMapCoord(target.latitude, target.longitude) && pos.zoom.isFinite()) {
                            viewModel.savedCameraState = SavedCameraState(
                                latitude = target.latitude,
                                longitude = target.longitude,
                                zoom = pos.zoom
                            )
                        }
                    }

                    fun destroyMapSafely() {
                        if (!isMapDisposed.compareAndSet(false, true)) return
                        saveCurrentCamera()
                        activePinAnimator?.cancel()
                        activePinAnimator = null
                        isMapResumed = false
                        if (isResumed) {
                            viewModel.notifyActiveViewing(false)
                            mapView.onPause()
                            isResumed = false
                        }
                        if (isStarted) {
                            mapView.onStop()
                            isStarted = false
                        }
                        mapLibreMap = null
                        MapMarkerHelper.clearCache()
                        mapView.onDestroy()
                    }

                    val observer = LifecycleEventObserver { _, event ->
                        if (isMapDisposed.get()) return@LifecycleEventObserver
                        when (event) {
                            Lifecycle.Event.ON_START -> {
                                if (!isStarted) {
                                    mapView.onStart()
                                    isStarted = true
                                }
                            }
                            Lifecycle.Event.ON_RESUME -> {
                                if (!isStarted) {
                                    mapView.onStart()
                                    isStarted = true
                                }
                                if (!isResumed) {
                                    mapView.onResume()
                                    isResumed = true
                                }
                                isMapResumed = true
                                hasBatteryExemption = PermissionHelper.isIgnoringBatteryOptimizations(context)
                                val nowHasBg = PermissionHelper.hasBackgroundLocation(context)
                                val bgJustGranted = !hadBackgroundLocation && nowHasBg
                                hadBackgroundLocation = nowHasBg
                                viewModel.refreshSystemGeofences(forceRefresh = bgJustGranted)
                                viewModel.notifyActiveViewing(true)
                            }
                            Lifecycle.Event.ON_PAUSE -> {
                                saveCurrentCamera()
                                activePinAnimator?.cancel()
                                activePinAnimator = null
                                isMapResumed = false
                                viewModel.notifyActiveViewing(false)
                                if (isResumed) {
                                    mapView.onPause()
                                    isResumed = false
                                }
                            }
                            Lifecycle.Event.ON_STOP -> {
                                if (isStarted) {
                                    mapView.onStop()
                                    isStarted = false
                                }
                            }
                            Lifecycle.Event.ON_DESTROY -> destroyMapSafely()
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                        destroyMapSafely()
                    }
                }

                AndroidView(factory = { mapView }, modifier = Modifier.fillMaxSize())

                ExtendedFloatingActionButton(
                    onClick = { if (!uiState.isSendingSos) showSosDialog = true },
                    containerColor = Color(0xFFD32F2F),
                    contentColor = Color.White,
                    icon = { Icon(Icons.Default.Warning, "SOS") },
                    text = { Text(if (uiState.isSendingSos) "..." else "SOS", fontWeight = FontWeight.Bold) },
                    modifier = Modifier.align(Alignment.TopStart).padding(14.dp)
                )

                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.align(Alignment.TopEnd).padding(14.dp)
                ) {
                    SmallFloatingActionButton(
                        onClick = {
                            val requestedMode = (uiState.mapStyleMode + 1) % 3
                            viewModel.setMapStyleMode(requestedMode)
                            val modeLabel = when (requestedMode) {
                                1 -> "Mod Peta: Gelap"
                                2 -> if (viewModel.isNetworkAvailable()) {
                                    "Mod Peta: Satelit"
                                } else {
                                    "Mod Satelit memerlukan sambungan internet aktif."
                                }
                                else -> "Mod Peta: Cerah"
                            }
                            Toast.makeText(context, modeLabel, Toast.LENGTH_SHORT).show()

                            val activeMap = mapLibreMap ?: return@SmallFloatingActionButton
                            val gen = styleRequestGen.incrementAndGet()
                            activeMap.setStyle(buildMapStyle(requestedMode)) { style ->
                                if (isMapDisposed.get() || styleRequestGen.get() != gen) return@setStyle
                                applyStyleTheme(style, requestedMode)
                                MapMarkerHelper.setupLayers(style)
                                MapMarkerHelper.updateMembers(activeMap, buildMembersAtRenderedCoords(latestMembers), latestNowMs)
                                MapMarkerHelper.updateSafePlaces(activeMap, latestSafePlaces)
                                MapMarkerHelper.updateHistoryRoute(activeMap, latestHistoryRoute)
                            }
                        }
                    ) {
                        val styleIcon = when (uiState.mapStyleMode) {
                            0 -> Icons.Default.DarkMode
                            1 -> Icons.Default.SatelliteAlt
                            else -> Icons.Default.LightMode
                        }
                        Icon(styleIcon, "Tukar Jenis Peta")
                    }

                    SmallFloatingActionButton(
                        onClick = { isFullscreenMap = !isFullscreenMap }
                    ) {
                        Icon(
                            imageVector = if (isFullscreenMap) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                            contentDescription = if (isFullscreenMap) "Keluar Skrin Penuh" else "Peta Skrin Penuh"
                        )
                    }
                }

                if (isFullscreenMap) {
                    uiState.selectedMember?.let { sel ->
                        val hasValidBadgeDist = myLocation != null &&
                            myLocation.uid != sel.uid &&
                            isValidMapCoord(myLocation.latitude, myLocation.longitude) &&
                            isValidMapCoord(sel.latitude, sel.longitude)

                        val badgeGridKey = remember(
                            myLocation?.latitude,
                            myLocation?.longitude,
                            sel.latitude,
                            sel.longitude,
                            sel.uid,
                            hasValidBadgeDist
                        ) {
                            if (!hasValidBadgeDist || myLocation == null) null
                            else "${(myLocation.latitude * 1000).roundToInt()},${(myLocation.longitude * 1000).roundToInt()}->${(sel.latitude * 1000).roundToInt()},${(sel.longitude * 1000).roundToInt()}"
                        }
                        var badgeRoadEst by remember(badgeGridKey) {
                            mutableStateOf(
                                if (!hasValidBadgeDist || myLocation == null) null
                                else RoadDistanceHelper.computeStraightLine(
                                    myLocation.latitude,
                                    myLocation.longitude,
                                    sel.latitude,
                                    sel.longitude
                                )
                            )
                        }
                        LaunchedEffect(badgeGridKey) {
                            if (hasValidBadgeDist && myLocation != null && badgeGridKey != null) {
                                badgeRoadEst = RoadDistanceHelper.getRoadEstimate(
                                    myLocation.latitude,
                                    myLocation.longitude,
                                    sel.latitude,
                                    sel.longitude
                                )
                            }
                        }
                        val distText = badgeRoadEst?.formatBadgeShort()

                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                            shadowElevation = 6.dp,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(start = 14.dp, bottom = 14.dp, end = 76.dp)
                                .clickable { mapActionMemberUid = sel.uid }
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Default.PersonPinCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(Modifier.width(8.dp))
                                Column(modifier = Modifier.weight(1f, fill = false)) {
                                    val titleLine = buildString {
                                        append("${sel.name} • ${sel.batteryLevel.coerceIn(0, 100)}%")
                                        if (distText != null) append(" • $distText")
                                    }
                                    Text(
                                        text = titleLine,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = sel.addressText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (myLocation?.uid != sel.uid && isValidMapCoord(sel.latitude, sel.longitude)) {
                                    IconButton(
                                        onClick = {
                                            val uri = Uri.parse(
                                                "geo:${sel.latitude},${sel.longitude}?q=${sel.latitude},${sel.longitude}(${Uri.encode(sel.name)})"
                                            )
                                            try {
                                                context.startActivity(
                                                    Intent.createChooser(Intent(Intent.ACTION_VIEW, uri), "Pandu ke ${sel.name}")
                                                )
                                            } catch (_: Exception) {
                                                Toast.makeText(context, "Tiada aplikasi navigasi dijumpai.", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    ) {
                                        Icon(
                                            Icons.Default.Navigation,
                                            contentDescription = "Pandu ke ${sel.name}",
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                SmallFloatingActionButton(
                    onClick = {
                        viewModel.setCameraFollowing(true)
                        uiState.selectedMember?.let { sel ->
                            val pos = renderedCoords[sel.uid] ?: (sel.latitude to sel.longitude)
                            if (isValidMapCoord(pos.first, pos.second)) {
                                cameraAnimateUntilElapsedMs = SystemClock.elapsedRealtime() + 800L
                                mapLibreMap?.animateCamera(
                                    CameraUpdateFactory.newLatLngZoom(LatLng(pos.first, pos.second), 16.0),
                                    700
                                )
                            }
                        }
                    },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp)
                ) {
                    Icon(
                        imageVector = if (uiState.isCameraFollowing) Icons.Default.GpsFixed else Icons.Default.MyLocation,
                        contentDescription = "Fokus"
                    )
                }
            }

            if (!isFullscreenMap) {
                Surface(
                    modifier = Modifier.fillMaxWidth().weight(0.45f),
                    shadowElevation = 8.dp,
                    shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
                ) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text("Ahli Keluarga", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text(
                                    "Tekan kad untuk fokus • Tekan ⋮ untuk tindakan",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = if (uiState.isTrackingEnabled) "GPS Aktif" else "Dijeda",
                                    style = MaterialTheme.typography.labelMedium
                                )
                                Spacer(Modifier.width(6.dp))
                                Switch(checked = uiState.isTrackingEnabled, onCheckedChange = { viewModel.toggleTracking(it) })
                            }
                        }

                        if (uiState.members.isEmpty()) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("Menunggu isyarat GPS pertama...", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        } else {
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
                                items(uiState.members, key = { it.uid }) { member ->
                                    val isSelected = member.uid == uiState.selectedMember?.uid
                                    MemberCard(
                                        member = member,
                                        isSelected = isSelected,
                                        myLocation = myLocation,
                                        nowMs = nowMs,
                                        onClick = {
                                            viewModel.setCameraFollowing(true)
                                            if (isSelected) {
                                                mapActionMemberUid = member.uid
                                            } else {
                                                viewModel.selectMember(member)
                                            }
                                        },
                                        onMoreClick = {
                                            mapActionMemberUid = member.uid
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
