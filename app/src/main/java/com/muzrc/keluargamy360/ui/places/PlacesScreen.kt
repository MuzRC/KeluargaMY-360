package com.muzrc.keluargamy360.ui.places

import android.annotation.SuppressLint
import android.location.Address
import android.location.Geocoder
import android.os.Build
import android.view.MotionEvent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PinDrop
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.muzrc.keluargamy360.ui.map.MapViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.roundToInt

private fun isValidPlaceCoord(lat: Double, lng: Double): Boolean {
    return lat.isFinite() &&
        lng.isFinite() &&
        lat in -90.0..90.0 &&
        lng in -180.0..180.0 &&
        !(lat == 0.0 && lng == 0.0)
}

private fun parseCoordinatesText(raw: String): Pair<Double, Double>? {
    val cleaned = raw.trim()
    if (cleaned.isBlank()) return null

    // 1. Utamakan pautan Google Maps (@lat,lng atau q=lat,lng)
    val mapsRegex = Regex("""(?:@|[?&]q=)(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)""")
    for (m in mapsRegex.findAll(cleaned)) {
        val lat = m.groupValues[1].toDoubleOrNull() ?: continue
        val lng = m.groupValues[2].toDoubleOrNull() ?: continue
        if (isValidPlaceCoord(lat, lng)) return lat to lng
    }

    // 2. Pasangan berpemisah koma atau koma bernoktah (cth: "89800 5.3473, 115.7455")
    val commaRegex = Regex("""(-?\d+(?:\.\d+)?)\s*[,;]\s*(-?\d+(?:\.\d+)?)""")
    for (m in commaRegex.findAll(cleaned)) {
        val lat = m.groupValues[1].toDoubleOrNull() ?: continue
        val lng = m.groupValues[2].toDoubleOrNull() ?: continue
        if (isValidPlaceCoord(lat, lng)) return lat to lng
    }

    // 3. Sandaran pasangan berpemisah ruang
    val spaceRegex = Regex("""(-?\d+(?:\.\d+)?)\s+(-?\d+(?:\.\d+)?)""")
    for (m in spaceRegex.findAll(cleaned)) {
        val lat = m.groupValues[1].toDoubleOrNull() ?: continue
        val lng = m.groupValues[2].toDoubleOrNull() ?: continue
        if (isValidPlaceCoord(lat, lng)) return lat to lng
    }

    return null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlacesScreen(viewModel: MapViewModel) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()

    var showAddDialog by remember { mutableStateOf(false) }
    var editTargetPlaceId by remember { mutableStateOf<String?>(null) }
    var editPlaceName by remember { mutableStateOf("") }
    var editPlaceRadius by remember { mutableFloatStateOf(150f) }
    var deleteTargetPlaceId by remember { mutableStateOf<String?>(null) }

    var placeName by remember { mutableStateOf("") }
    var radiusMeters by remember { mutableFloatStateOf(150f) }

    // 0 = Lokasi Semasa, 1 = Pilih di Peta, 2 = Koordinat GPS, 3 = Cari Alamat
    var locationSourceMode by remember { mutableIntStateOf(0) }
    var selectedLat by remember { mutableDoubleStateOf(5.3473) }
    var selectedLng by remember { mutableDoubleStateOf(115.7455) }
    var selectedLocationSummary by remember { mutableStateOf("") }
    var coordInputText by remember { mutableStateOf("") }
    var searchAddressQuery by remember { mutableStateOf("") }
    var isSearchingAddress by remember { mutableStateOf(false) }
    var hasSearchResult by remember { mutableStateOf(false) }
    var addressSearchJob by remember { mutableStateOf<Job?>(null) }
    var pickerMapLibre by remember { mutableStateOf<MapLibreMap?>(null) }

    val currentUserId = viewModel.currentUserId
    val actualMyLocation = remember(uiState.members, currentUserId) {
        uiState.members.find { it.uid == currentUserId }
    }
    val fallbackCenterLocation = actualMyLocation ?: uiState.selectedMember

    val editTargetPlace = remember(editTargetPlaceId, uiState.safePlaces) {
        editTargetPlaceId?.let { id -> uiState.safePlaces.find { it.placeId == id } }
    }
    val deleteTargetPlace = remember(deleteTargetPlaceId, uiState.safePlaces) {
        deleteTargetPlaceId?.let { id -> uiState.safePlaces.find { it.placeId == id } }
    }

    fun cancelAddressSearch() {
        addressSearchJob?.cancel()
        addressSearchJob = null
        isSearchingAddress = false
    }

    fun performAddressSearch() {
        val query = searchAddressQuery.trim()
        if (query.isBlank() || isSearchingAddress) return
        cancelAddressSearch()
        isSearchingAddress = true
        hasSearchResult = false

        addressSearchJob = coroutineScope.launch {
            try {
                if (!Geocoder.isPresent()) {
                    Toast.makeText(
                        context,
                        "Perkhidmatan carian alamat tidak tersedia di peranti ini. Guna tab Peta atau Koordinat.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }

                val found: Address? = withTimeoutOrNull(6_000L) {
                    try {
                        val geocoder = Geocoder(context, Locale("ms", "MY"))
                        val results: List<Address>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            suspendCancellableCoroutine { cont ->
                                try {
                                    geocoder.getFromLocationName(query, 1, object : Geocoder.GeocodeListener {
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
                                geocoder.getFromLocationName(query, 1)
                            }
                        }
                        results?.firstOrNull()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }

                if (found != null &&
                    found.hasLatitude() &&
                    found.hasLongitude() &&
                    isValidPlaceCoord(found.latitude, found.longitude)
                ) {
                    selectedLat = found.latitude
                    selectedLng = found.longitude
                    hasSearchResult = true
                    val addrLine = found.getAddressLine(0)
                        ?: String.format(Locale.US, "%.5f, %.5f", found.latitude, found.longitude)
                    selectedLocationSummary = addrLine
                    if (placeName.isBlank()) {
                        placeName = query.take(60)
                    }
                } else {
                    hasSearchResult = false
                    Toast.makeText(
                        context,
                        "Lokasi tidak dijumpai. Cuba nama bandar atau guna tab Peta/Koordinat.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                isSearchingAddress = false
            }
        }
    }

    fun openAddDialogWithDefaults() {
        cancelAddressSearch()
        locationSourceMode = if (actualMyLocation != null) 0 else 1
        placeName = ""
        radiusMeters = 150f
        val baseLat = fallbackCenterLocation?.latitude?.takeIf { isValidPlaceCoord(it, fallbackCenterLocation.longitude) } ?: 5.3473
        val baseLng = fallbackCenterLocation?.longitude?.takeIf { isValidPlaceCoord(fallbackCenterLocation.latitude, it) } ?: 115.7455
        selectedLat = baseLat
        selectedLng = baseLng
        selectedLocationSummary = actualMyLocation?.addressText
            ?: String.format(Locale.US, "%.5f, %.5f", baseLat, baseLng)
        coordInputText = String.format(Locale.US, "%.5f, %.5f", baseLat, baseLng)
        searchAddressQuery = ""
        hasSearchResult = false
        showAddDialog = true
    }

    // Dialog Pengesahan Padam Zon
    deleteTargetPlace?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTargetPlaceId = null },
            title = { Text("Padam Zon Selamat?", fontWeight = FontWeight.Bold) },
            text = {
                Text("Zon '${target.name}' (${target.radiusMeters.roundToInt()}m) akan dipadam daripada kumpulan keluarga.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteSafePlace(target)
                        deleteTargetPlaceId = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("Padam") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargetPlaceId = null }) { Text("Batal") }
            }
        )
    }

    // Dialog Sunting Nama & Jejari Zon
    editTargetPlace?.let { target ->
        AlertDialog(
            onDismissRequest = { editTargetPlaceId = null },
            title = { Text("Sunting Zon Selamat", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = editPlaceName,
                        onValueChange = { editPlaceName = it.take(60) },
                        label = { Text("Nama Zon") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Column {
                        Text(
                            "Jejari Zon: ${editPlaceRadius.roundToInt()} meter",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Slider(
                            value = editPlaceRadius,
                            onValueChange = { editPlaceRadius = it },
                            valueRange = 100f..500f,
                            steps = 7
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = editPlaceName.isNotBlank(),
                    onClick = {
                        viewModel.updateSafePlace(target, editPlaceName, editPlaceRadius)
                        editTargetPlaceId = null
                    }
                ) { Text("Simpan") }
            },
            dismissButton = {
                TextButton(onClick = { editTargetPlaceId = null }) { Text("Batal") }
            }
        )
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = {
                cancelAddressSearch()
                showAddDialog = false
            },
            title = { Text("Tambah Zon Selamat", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = locationSourceMode == 0,
                            onClick = {
                                cancelAddressSearch()
                                locationSourceMode = 0
                                actualMyLocation?.let {
                                    selectedLat = it.latitude
                                    selectedLng = it.longitude
                                    selectedLocationSummary = it.addressText
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 4),
                            icon = {}
                        ) {
                            Text("Semasa", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                        SegmentedButton(
                            selected = locationSourceMode == 1,
                            onClick = {
                                cancelAddressSearch()
                                locationSourceMode = 1
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 4),
                            icon = {}
                        ) {
                            Text("Peta", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                        SegmentedButton(
                            selected = locationSourceMode == 2,
                            onClick = {
                                cancelAddressSearch()
                                locationSourceMode = 2
                                coordInputText = String.format(Locale.US, "%.5f, %.5f", selectedLat, selectedLng)
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 2, count = 4),
                            icon = {}
                        ) {
                            Text("Koordinat", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                        SegmentedButton(
                            selected = locationSourceMode == 3,
                            onClick = {
                                locationSourceMode = 3
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = 3, count = 4),
                            icon = {}
                        ) {
                            Text("Cari", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                        }
                    }

                    when (locationSourceMode) {
                        0 -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.MyLocation,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = actualMyLocation?.addressText ?: "Menunggu isyarat GPS lokasi anda...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        1 -> {
                            Text(
                                text = "Gerakkan peta sehingga pin sasaran berada tepat di tengah lokasi:",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(210.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                            ) {
                                val miniMapDisposed = remember { AtomicBoolean(false) }

                                @SuppressLint("ClickableViewAccessibility")
                                val miniMapView = remember {
                                    MapView(context).apply {
                                        onCreate(null)
                                        // Halang tatalan menegak dialog daripada merampas sentuhan seret/cubit-zum peta mini
                                        setOnTouchListener { v, event ->
                                            when (event.actionMasked) {
                                                MotionEvent.ACTION_DOWN,
                                                MotionEvent.ACTION_POINTER_DOWN,
                                                MotionEvent.ACTION_MOVE -> {
                                                    v.parent?.requestDisallowInterceptTouchEvent(true)
                                                }
                                                MotionEvent.ACTION_UP,
                                                MotionEvent.ACTION_CANCEL -> {
                                                    v.parent?.requestDisallowInterceptTouchEvent(false)
                                                }
                                            }
                                            false
                                        }
                                        getMapAsync { m ->
                                            if (miniMapDisposed.get()) return@getMapAsync
                                            pickerMapLibre = m
                                            m.moveCamera(
                                                CameraUpdateFactory.newLatLngZoom(
                                                    LatLng(selectedLat, selectedLng),
                                                    15.5
                                                )
                                            )
                                            m.addOnCameraIdleListener {
                                                if (miniMapDisposed.get()) return@addOnCameraIdleListener
                                                val center = m.cameraPosition.target ?: return@addOnCameraIdleListener
                                                if (isValidPlaceCoord(center.latitude, center.longitude)) {
                                                    selectedLat = center.latitude
                                                    selectedLng = center.longitude
                                                    selectedLocationSummary = String.format(
                                                        Locale.US,
                                                        "%.5f, %.5f",
                                                        center.latitude,
                                                        center.longitude
                                                    )
                                                }
                                            }
                                            m.setStyle(
                                                Style.Builder().fromUri("https://tiles.openfreemap.org/styles/liberty")
                                            ) {
                                                if (miniMapDisposed.get()) return@setStyle
                                            }
                                        }
                                    }
                                }

                                DisposableEffect(lifecycleOwner, miniMapView) {
                                    var started = false
                                    var resumed = false

                                    fun destroyMiniMap() {
                                        if (!miniMapDisposed.compareAndSet(false, true)) return
                                        pickerMapLibre = null
                                        if (resumed) {
                                            miniMapView.onPause()
                                            resumed = false
                                        }
                                        if (started) {
                                            miniMapView.onStop()
                                            started = false
                                        }
                                        miniMapView.onDestroy()
                                    }

                                    val obs = LifecycleEventObserver { _, event ->
                                        if (miniMapDisposed.get()) return@LifecycleEventObserver
                                        when (event) {
                                            Lifecycle.Event.ON_START -> {
                                                if (!started) {
                                                    miniMapView.onStart()
                                                    started = true
                                                }
                                            }
                                            Lifecycle.Event.ON_RESUME -> {
                                                if (!started) {
                                                    miniMapView.onStart()
                                                    started = true
                                                }
                                                if (!resumed) {
                                                    miniMapView.onResume()
                                                    resumed = true
                                                }
                                            }
                                            Lifecycle.Event.ON_PAUSE -> {
                                                if (resumed) {
                                                    miniMapView.onPause()
                                                    resumed = false
                                                }
                                            }
                                            Lifecycle.Event.ON_STOP -> {
                                                if (started) {
                                                    miniMapView.onStop()
                                                    started = false
                                                }
                                            }
                                            Lifecycle.Event.ON_DESTROY -> destroyMiniMap()
                                            else -> Unit
                                        }
                                    }
                                    lifecycleOwner.lifecycle.addObserver(obs)
                                    onDispose {
                                        lifecycleOwner.lifecycle.removeObserver(obs)
                                        destroyMiniMap()
                                    }
                                }

                                AndroidView(factory = { miniMapView }, modifier = Modifier.fillMaxSize())

                                Icon(
                                    imageVector = Icons.Default.Place,
                                    contentDescription = "Pin Sasaran",
                                    tint = Color(0xFFD32F2F),
                                    modifier = Modifier
                                        .size(36.dp)
                                        .align(Alignment.Center)
                                        .offset(y = (-16).dp)
                                )
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFFD32F2F))
                                        .align(Alignment.Center)
                                )

                                actualMyLocation?.let { me ->
                                    SmallFloatingActionButton(
                                        onClick = {
                                            if (isValidPlaceCoord(me.latitude, me.longitude)) {
                                                selectedLat = me.latitude
                                                selectedLng = me.longitude
                                                selectedLocationSummary = String.format(
                                                    Locale.US,
                                                    "%.5f, %.5f",
                                                    me.latitude,
                                                    me.longitude
                                                )
                                                pickerMapLibre?.moveCamera(
                                                    CameraUpdateFactory.newLatLngZoom(
                                                        LatLng(me.latitude, me.longitude),
                                                        16.0
                                                    )
                                                )
                                            }
                                        },
                                        modifier = Modifier
                                            .align(Alignment.BottomEnd)
                                            .padding(8.dp)
                                    ) {
                                        Icon(Icons.Default.MyLocation, contentDescription = "Lokasi Saya", modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                            Text(
                                text = String.format(Locale.US, "Koordinat Pin: %.5f, %.5f", selectedLat, selectedLng),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        2 -> {
                            val parsed = remember(coordInputText) { parseCoordinatesText(coordInputText) }
                            OutlinedTextField(
                                value = coordInputText,
                                onValueChange = { txt ->
                                    coordInputText = txt
                                    parseCoordinatesText(txt)?.let { (lat, lng) ->
                                        selectedLat = lat
                                        selectedLng = lng
                                        selectedLocationSummary = String.format(Locale.US, "%.5f, %.5f", lat, lng)
                                    }
                                },
                                label = { Text("Tampal Koordinat (Lat, Lng)") },
                                placeholder = { Text("cth: 5.34730, 115.74550") },
                                singleLine = true,
                                isError = coordInputText.isNotBlank() && parsed == null,
                                leadingIcon = { Icon(Icons.Default.PinDrop, null) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = if (parsed != null) {
                                    String.format(Locale.US, "Sah: Lat %.5f, Lng %.5f", parsed.first, parsed.second)
                                } else {
                                    "Format diterima: 5.3473, 115.7455 (boleh terus salin dari Google Maps)"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (parsed != null) Color(0xFF4CAF50) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        3 -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                OutlinedTextField(
                                    value = searchAddressQuery,
                                    onValueChange = {
                                        searchAddressQuery = it
                                        hasSearchResult = false
                                    },
                                    label = { Text("Nama Tempat / Alamat") },
                                    placeholder = { Text("cth: SMK Beaufort") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = { performAddressSearch() }),
                                    modifier = Modifier.weight(1f)
                                )
                                FilledTonalIconButton(
                                    enabled = searchAddressQuery.isNotBlank() && !isSearchingAddress,
                                    onClick = { performAddressSearch() }
                                ) {
                                    if (isSearchingAddress) {
                                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    } else {
                                        Icon(Icons.Default.Search, contentDescription = "Cari")
                                    }
                                }
                            }
                            if (hasSearchResult && selectedLocationSummary.isNotBlank()) {
                                Text(
                                    text = "Hasil: $selectedLocationSummary",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else {
                                Text(
                                    text = "Taip nama tempat kemudian tekan ikon carian sebelum menyimpan.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = placeName,
                        onValueChange = { placeName = it.take(60) },
                        label = { Text("Nama Zon (cth: Rumah, Sekolah, Pejabat)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Column {
                        Text("Jejari Zon: ${radiusMeters.roundToInt()} meter", style = MaterialTheme.typography.labelMedium)
                        Slider(
                            value = radiusMeters,
                            onValueChange = { radiusMeters = it },
                            valueRange = 100f..500f,
                            steps = 7
                        )
                    }
                }
            },
            confirmButton = {
                val canSave = placeName.isNotBlank() && when (locationSourceMode) {
                    0 -> actualMyLocation != null && isValidPlaceCoord(actualMyLocation.latitude, actualMyLocation.longitude)
                    2 -> parseCoordinatesText(coordInputText) != null
                    3 -> hasSearchResult && isValidPlaceCoord(selectedLat, selectedLng)
                    else -> isValidPlaceCoord(selectedLat, selectedLng)
                }

                Button(
                    onClick = {
                        val finalCoords = when (locationSourceMode) {
                            0 -> actualMyLocation?.let { it.latitude to it.longitude }
                            1 -> {
                                val liveTarget = pickerMapLibre?.cameraPosition?.target
                                if (liveTarget != null && isValidPlaceCoord(liveTarget.latitude, liveTarget.longitude)) {
                                    liveTarget.latitude to liveTarget.longitude
                                } else {
                                    selectedLat to selectedLng
                                }
                            }
                            2 -> parseCoordinatesText(coordInputText)
                            else -> selectedLat to selectedLng
                        }
                        if (finalCoords != null &&
                            isValidPlaceCoord(finalCoords.first, finalCoords.second) &&
                            placeName.isNotBlank()
                        ) {
                            viewModel.addSafePlace(
                                name = placeName,
                                lat = finalCoords.first,
                                lng = finalCoords.second,
                                radiusMeters = radiusMeters
                            )
                            cancelAddressSearch()
                            placeName = ""
                            showAddDialog = false
                        }
                    },
                    enabled = canSave
                ) { Text("Simpan") }
            },
            dismissButton = {
                TextButton(onClick = {
                    cancelAddressSearch()
                    showAddDialog = false
                }) { Text("Batal") }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Zon Selamat & Peta Offline", fontWeight = FontWeight.Bold) })
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { openAddDialogWithDefaults() },
                icon = { Icon(Icons.Default.Add, null) },
                text = { Text("Tambah Zon") }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 14.dp)
            ) {
                Column(
                    modifier = Modifier
                        .padding(14.dp)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.CloudDownload, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Peta Luar Talian (Offline Cache)", fontWeight = FontWeight.Bold)
                            Text(uiState.offlineMapStatus, style = MaterialTheme.typography.bodySmall)
                        }
                        if (uiState.isDownloadingOfflineMap) {
                            TextButton(onClick = { viewModel.cancelOfflineMapDownload() }) {
                                Text("Batal", color = MaterialTheme.colorScheme.error)
                            }
                        } else {
                            FilledTonalButton(
                                enabled = fallbackCenterLocation != null &&
                                    isValidPlaceCoord(fallbackCenterLocation.latitude, fallbackCenterLocation.longitude),
                                onClick = {
                                    val loc = fallbackCenterLocation ?: return@FilledTonalButton
                                    viewModel.downloadOfflineMapAround(loc.latitude, loc.longitude)
                                }
                            ) {
                                Text("Simpan")
                            }
                        }
                    }

                    if (uiState.isDownloadingOfflineMap) {
                        val progress = uiState.offlineMapProgress
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = { progress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            if (uiState.safePlaces.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = "Tiada zon selamat didaftarkan lagi.\nTekan '+ Tambah Zon' atau tekan lama mana-mana lokasi di atas Peta.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 84.dp)
                ) {
                    items(uiState.safePlaces, key = { it.placeId }) { place ->
                        Card(
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    editTargetPlaceId = place.placeId
                                    editPlaceName = place.name
                                    editPlaceRadius = place.radiusMeters.coerceIn(100f, 500f)
                                }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 14.dp, top = 12.dp, bottom = 12.dp, end = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Group,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(place.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    Text(
                                        text = "Zon Keluarga • ${place.radiusMeters.roundToInt()}m",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = {
                                    editTargetPlaceId = place.placeId
                                    editPlaceName = place.name
                                    editPlaceRadius = place.radiusMeters.coerceIn(100f, 500f)
                                }) {
                                    Icon(Icons.Default.Edit, "Sunting", tint = MaterialTheme.colorScheme.primary)
                                }
                                IconButton(onClick = { deleteTargetPlaceId = place.placeId }) {
                                    Icon(Icons.Default.Delete, "Padam", tint = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
