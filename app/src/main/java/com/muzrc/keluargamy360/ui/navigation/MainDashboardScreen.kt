package com.muzrc.keluargamy360.ui.navigation

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.muzrc.keluargamy360.BuildConfig
import com.muzrc.keluargamy360.ui.map.MapScreen
import com.muzrc.keluargamy360.ui.map.MapViewModel
import com.muzrc.keluargamy360.ui.places.PlacesScreen
import com.muzrc.keluargamy360.util.ApkDownloadState
import com.muzrc.keluargamy360.util.ApkUpdateInstaller
import com.muzrc.keluargamy360.util.AppDiagnosticLogHelper
import com.muzrc.keluargamy360.util.AppUpdateHelper
import com.muzrc.keluargamy360.util.AppUpdateResult
import com.muzrc.keluargamy360.util.DiagnosticCategory
import com.muzrc.keluargamy360.util.NotificationSoundHelper
import com.muzrc.keluargamy360.util.OfflineRouteQueueHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainDashboardScreen(
    mapViewModel: MapViewModel,
    onSignOut: () -> Unit
) {
    // 4 Tab: 0 = Peta (Utama), 1 = Zon, 2 = Aktiviti, 3 = Tetapan
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val uiState by mapViewModel.uiState.collectAsState()
    val apkDownloadState by ApkUpdateInstaller.downloadState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()

    var nicknameTargetMemberUid by remember { mutableStateOf<String?>(null) }
    var nicknameInput by remember { mutableStateOf("") }
    var showEditNameDialog by remember { mutableStateOf(false) }
    var showLeaveFamilyDialog by remember { mutableStateOf(false) }
    var showSignOutDialog by remember { mutableStateOf(false) }
    var showDiagnosticsDialog by remember { mutableStateOf(false) }
    var showClearDiagDialog by remember { mutableStateOf(false) }
    var newDisplayName by remember { mutableStateOf("") }

    // Status semakan kemas kini & pemasangan dalam aplikasi
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var availableUpdate by remember { mutableStateOf<AppUpdateResult.UpdateAvailable?>(null) }
    var showInstallPermDialog by remember { mutableStateOf(false) }

    // Penapis & pembilang segar semula semasa ON_RESUME (sifar I/O pada Tab 0)
    var familyZoneOnlyFilter by remember { mutableStateOf(false) }
    var diagCategoryFilter by remember { mutableStateOf<DiagnosticCategory?>(null) }
    var offlineQueueCount by remember { mutableIntStateOf(0) }
    var resumeTick by remember { mutableIntStateOf(0) }

    // Tetapan Bunyi Notifikasi Tersuai (Zon Selamat & SOS)
    var geofenceSoundLabel by remember { mutableStateOf(NotificationSoundHelper.getGeofenceSoundLabel(context)) }
    var sosSoundLabel by remember { mutableStateOf(NotificationSoundHelper.getSosSoundLabel(context)) }
    var pickingSoundForSos by rememberSaveable { mutableStateOf(false) }

    // Butang undur di Tab Zon/Aktiviti/Tetapan membawa pengguna balik ke Tab Peta dahulu
    BackHandler(enabled = selectedTab != 0) {
        selectedTab = 0
    }

    // Toast status global merentas kesemua 4 tab
    LaunchedEffect(uiState.statusMessage) {
        uiState.statusMessage?.let { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            mapViewModel.clearStatusMessage()
        }
    }

    // Kesan ON_RESUME untuk menyegarkan ringkasan perjalanan/diagnostik jika pengguna kembali pada Tab 2/3
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(selectedTab, showDiagnosticsDialog, resumeTick) {
        if (selectedTab == 3 || showDiagnosticsDialog) {
            offlineQueueCount = withContext(Dispatchers.IO) {
                OfflineRouteQueueHelper.peekAll(context).size
            }
        }
    }

    val ringtonePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val pickedUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
            } else {
                result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            }
            if (pickingSoundForSos) {
                NotificationSoundHelper.setSosSound(context, pickedUri)
                sosSoundLabel = NotificationSoundHelper.getSosSoundLabel(context)
                Toast.makeText(context, "Bunyi amaran SOS dikemas kini: $sosSoundLabel", Toast.LENGTH_SHORT).show()
            } else {
                NotificationSoundHelper.setGeofenceSound(context, pickedUri)
                geofenceSoundLabel = NotificationSoundHelper.getGeofenceSoundLabel(context)
                Toast.makeText(context, "Bunyi zon selamat dikemas kini: $geofenceSoundLabel", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val audioFilePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            if (pickingSoundForSos) {
                NotificationSoundHelper.setSosSound(context, uri)
                sosSoundLabel = NotificationSoundHelper.getSosSoundLabel(context)
                Toast.makeText(context, "Fail audio SOS dipilih: $sosSoundLabel", Toast.LENGTH_SHORT).show()
            } else {
                NotificationSoundHelper.setGeofenceSound(context, uri)
                geofenceSoundLabel = NotificationSoundHelper.getGeofenceSoundLabel(context)
                Toast.makeText(context, "Fail audio zon selamat dipilih: $geofenceSoundLabel", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Dialog Amaran Kecemasan SOS global (muncul di mana-mana tab dan hentikan deringan apabila ditutup)
    uiState.activeSosAlert?.let { alertMsg ->
        AlertDialog(
            onDismissRequest = { mapViewModel.dismissSosAlert() },
            icon = { Icon(Icons.Default.Warning, null, tint = Color.Red) },
            title = { Text("AMARAN KECEMASAN SOS!", fontWeight = FontWeight.Bold, color = Color.Red) },
            text = { Text(alertMsg) },
            confirmButton = {
                Button(
                    onClick = { mapViewModel.dismissSosAlert() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.Red)
                ) { Text("Difahami") }
            }
        )
    }

    // Dialog Kebenaran Pasang Aplikasi dari Sumber Ini (Android 8+)
    if (showInstallPermDialog) {
        AlertDialog(
            onDismissRequest = { showInstallPermDialog = false },
            icon = { Icon(Icons.Default.Security, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp)) },
            title = { Text("Benarkan Pemasangan Kemas Kini", fontWeight = FontWeight.Bold, textAlign = TextAlign.Center) },
            text = {
                Text(
                    "Sila hidupkan kebenaran 'Benarkan daripada sumber ini' untuk KeluargaMY360 supaya kemas kini APK dapat dipasang terus tanpa melalui pelayar."
                )
            },
            confirmButton = {
                Button(onClick = {
                    showInstallPermDialog = false
                    ApkUpdateInstaller.openInstallPermissionSettings(context)
                }) {
                    Text("Buka Tetapan")
                }
            },
            dismissButton = {
                TextButton(onClick = { showInstallPermDialog = false }) { Text("Batal") }
            }
        )
    }

    // Dialog Kemas Kini Baharu Tersedia
    availableUpdate?.let { update ->
        val isDownloading = apkDownloadState is ApkDownloadState.Downloading
        val readyState = apkDownloadState as? ApkDownloadState.ReadyToInstall
        val failedState = apkDownloadState as? ApkDownloadState.Failed
        val notesScrollState = rememberScrollState()

        AlertDialog(
            onDismissRequest = {
                if (!isDownloading) {
                    if (failedState != null) ApkUpdateInstaller.resetState()
                    availableUpdate = null
                }
            },
            icon = { Icon(Icons.Default.SystemUpdate, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(40.dp)) },
            title = {
                Text(
                    "Versi Baharu Tersedia (v${update.latestVersion})",
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Versi semasa anda: v${update.currentVersion}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "Fail terkini: ${update.apkFileName}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 190.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .verticalScroll(notesScrollState)
                                .padding(10.dp)
                        ) {
                            Text(
                                text = update.releaseNotes,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    when (val dl = apkDownloadState) {
                        is ApkDownloadState.Downloading -> {
                            Spacer(Modifier.height(4.dp))
                            if (dl.totalMb > 0f) {
                                LinearProgressIndicator(
                                    progress = { dl.progressPercent / 100f },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(
                                    text = String.format(
                                        Locale.US,
                                        "Memuat turun: %d%% (%.1f / %.1f MB)",
                                        dl.progressPercent,
                                        dl.downloadedMb,
                                        dl.totalMb
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (dl.isPaused) Color(0xFFFF9800) else MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.SemiBold
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            if (dl.statusMessage.isNotBlank()) {
                                Text(
                                    text = dl.statusMessage,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (dl.isPaused) Color(0xFFFF9800) else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = "Muat turun diteruskan walaupun skrin dimatikan.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        is ApkDownloadState.ReadyToInstall -> {
                            Text(
                                text = "Muat turun selesai! Tekan 'Pasang Sekarang' jika tetingkap pemasangan tidak muncul.",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF4CAF50),
                                fontWeight = FontWeight.Bold
                            )
                        }
                        is ApkDownloadState.Failed -> {
                            Text(
                                text = dl.reason,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        else -> Unit
                    }
                }
            },
            confirmButton = {
                if (readyState != null) {
                    Button(
                        onClick = {
                            if (!ApkUpdateInstaller.canInstallPackages(context)) {
                                showInstallPermDialog = true
                            } else {
                                ApkUpdateInstaller.launchInstaller(context, readyState.apkFile)
                            }
                        }
                    ) {
                        Icon(Icons.Default.InstallMobile, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pasang Sekarang")
                    }
                } else {
                    Button(
                        enabled = !isDownloading,
                        onClick = {
                            if (!ApkUpdateInstaller.canInstallPackages(context)) {
                                showInstallPermDialog = true
                            } else {
                                ApkUpdateInstaller.startDownloadAndInstall(
                                    context = context,
                                    downloadUrl = update.downloadUrl,
                                    apkFileName = update.apkFileName,
                                    targetVersion = update.latestVersion
                                )
                            }
                        }
                    ) {
                        Icon(Icons.Default.Download, null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            when {
                                isDownloading -> "Memuat Turun..."
                                failedState != null -> "Cuba Muat Turun Semula"
                                else -> "Muat Turun & Pasang"
                            }
                        )
                    }
                }
            },
            dismissButton = {
                if (isDownloading) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = {
                                ApkUpdateInstaller.cancelActiveDownload(context)
                            }
                        ) {
                            Text("Batal", color = MaterialTheme.colorScheme.error)
                        }
                        TextButton(
                            onClick = {
                                availableUpdate = null
                            }
                        ) {
                            Text("Sembunyi")
                        }
                    }
                } else {
                    TextButton(
                        onClick = {
                            if (failedState != null) {
                                ApkUpdateInstaller.resetState()
                            }
                            availableUpdate = null
                        }
                    ) {
                        Text(if (readyState != null) "Tutup" else "Nanti")
                    }
                }
            }
        )
    }

    // Dialog Log Diagnostik Sistem (skop tersendiri supaya Tab 0 bebas bacaan cakera)
    if (showDiagnosticsDialog) {
        var diagnosticLogs by remember {
            mutableStateOf(AppDiagnosticLogHelper.readLogs(context, diagCategoryFilter))
        }
        var diagReloadTick by remember { mutableIntStateOf(0) }

        LaunchedEffect(diagCategoryFilter, diagReloadTick, resumeTick) {
            val loaded = withContext(Dispatchers.IO) {
                AppDiagnosticLogHelper.flushGpsDriftSummary(context)
                val logs = AppDiagnosticLogHelper.readLogs(context, diagCategoryFilter)
                val queue = OfflineRouteQueueHelper.peekAll(context).size
                logs to queue
            }
            diagnosticLogs = loaded.first
            offlineQueueCount = loaded.second
        }

        AlertDialog(
            onDismissRequest = { showDiagnosticsDialog = false },
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Log Diagnostik Sistem", fontWeight = FontWeight.Bold)
                        Text(
                            "Rangkaian: ${AppDiagnosticLogHelper.detectNetworkMode(context)} • Barisan: $offlineQueueCount",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            },
            text = {
                Column(modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        IconButton(onClick = {
                            diagReloadTick++
                            Toast.makeText(context, "Log disegar semula.", Toast.LENGTH_SHORT).show()
                        }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Segar semula")
                        }
                        IconButton(onClick = {
                            coroutineScope.launch(Dispatchers.IO) {
                                val res = AppDiagnosticLogHelper.exportToDownloads(context)
                                withContext(Dispatchers.Main) {
                                    res.onSuccess { fileName ->
                                        Toast.makeText(context, "Disimpan ke Downloads/$fileName", Toast.LENGTH_LONG).show()
                                    }.onFailure { err ->
                                        Toast.makeText(context, err.message ?: "Gagal eksport.", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }) {
                            Icon(Icons.Default.Download, contentDescription = "Eksport .txt", tint = MaterialTheme.colorScheme.primary)
                        }
                        if (diagnosticLogs.isNotEmpty()) {
                            IconButton(onClick = { showClearDiagDialog = true }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Padam Log", tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }

                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    ) {
                        item {
                            FilterChip(
                                selected = diagCategoryFilter == null,
                                onClick = { diagCategoryFilter = null },
                                label = { Text("Semua", style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                        items(DiagnosticCategory.entries) { cat ->
                            FilterChip(
                                selected = diagCategoryFilter == cat,
                                onClick = { diagCategoryFilter = cat },
                                label = { Text(cat.label, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }

                    if (diagnosticLogs.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxWidth().height(160.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "Belum ada rekod diagnostik dalam kategori ini.",
                                textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(diagnosticLogs) { item ->
                                val catIcon = when (item.category) {
                                    DiagnosticCategory.SYNC -> Icons.Default.SyncProblem
                                    DiagnosticCategory.SERVIS -> Icons.Default.HealthAndSafety
                                    DiagnosticCategory.GPS -> Icons.Default.GpsFixed
                                    DiagnosticCategory.TRIP -> Icons.Default.DirectionsCar
                                }
                                val catColor = when (item.category) {
                                    DiagnosticCategory.SYNC -> Color(0xFFFFB74D)
                                    DiagnosticCategory.SERVIS -> Color(0xFF64B5F6)
                                    DiagnosticCategory.GPS -> Color(0xFFCE93D8)
                                    DiagnosticCategory.TRIP -> Color(0xFF81C784)
                                }
                                Card(
                                    shape = RoundedCornerShape(10.dp),
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(10.dp).fillMaxWidth(),
                                        verticalAlignment = Alignment.Top
                                    ) {
                                        Icon(catIcon, null, tint = catColor, modifier = Modifier.size(18.dp).padding(top = 2.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                "[${item.category.tag}] ${item.title}",
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            if (item.detail.isNotBlank()) {
                                                Text(
                                                    item.detail,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(top = 2.dp)
                                                )
                                            }
                                            if (item.timestampText.isNotBlank()) {
                                                Text(
                                                    item.timestampText,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = catColor,
                                                    modifier = Modifier.padding(top = 3.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDiagnosticsDialog = false }) { Text("Tutup") }
            }
        )

        if (showClearDiagDialog) {
            AlertDialog(
                onDismissRequest = { showClearDiagDialog = false },
                title = { Text("Padam Semua Log Diagnostik?") },
                text = { Text("Fail log_diagnostik_app.txt dalam telefon anda akan dikosongkan sepenuhnya.") },
                confirmButton = {
                    Button(
                        onClick = {
                            showClearDiagDialog = false
                            coroutineScope.launch(Dispatchers.IO) {
                                AppDiagnosticLogHelper.clearLogs(context)
                                withContext(Dispatchers.Main) {
                                    diagReloadTick++
                                    Toast.makeText(context, "Log diagnostik dikosongkan.", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) { Text("Padam") }
                },
                dismissButton = {
                    TextButton(onClick = { showClearDiagDialog = false }) { Text("Batal") }
                }
            )
        }
    }

    val nicknameTargetMember = remember(nicknameTargetMemberUid, uiState.members) {
        nicknameTargetMemberUid?.let { uid -> uiState.members.find { it.uid == uid } }
    }

    nicknameTargetMember?.let { target ->
        AlertDialog(
            onDismissRequest = { nicknameTargetMemberUid = null },
            title = { Text("Ubah Nama Panggilan") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Nama panggilan ini hanya dipaparkan pada telefon anda (tidak mengubah profil asal ahli).",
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
                    mapViewModel.setMemberNickname(target.uid, nicknameInput)
                    nicknameTargetMemberUid = null
                }) { Text("Simpan") }
            },
            dismissButton = {
                Row {
                    if (!uiState.memberNicknames[target.uid].isNullOrBlank()) {
                        TextButton(onClick = {
                            mapViewModel.setMemberNickname(target.uid, "")
                            nicknameTargetMemberUid = null
                        }) { Text("Set Semula") }
                    }
                    TextButton(onClick = { nicknameTargetMemberUid = null }) { Text("Batal") }
                }
            }
        )
    }

    if (showEditNameDialog) {
        AlertDialog(
            onDismissRequest = { showEditNameDialog = false },
            title = { Text("Tukar Nama Paparan") },
            text = {
                OutlinedTextField(
                    value = newDisplayName,
                    onValueChange = { newDisplayName = it.take(50) },
                    label = { Text("Nama Paparan Baharu") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = newDisplayName.isNotBlank(),
                    onClick = {
                        if (newDisplayName.isNotBlank()) {
                            mapViewModel.updateMyDisplayName(newDisplayName)
                            showEditNameDialog = false
                        }
                    }
                ) { Text("Simpan") }
            },
            dismissButton = {
                TextButton(onClick = { showEditNameDialog = false }) { Text("Batal") }
            }
        )
    }

    if (showLeaveFamilyDialog) {
        AlertDialog(
            onDismissRequest = { if (!uiState.isLeavingFamily) showLeaveFamilyDialog = false },
            title = { Text("Keluar Kumpulan Keluarga?") },
            text = { Text("Lokasi anda tidak lagi dikongsi dengan kumpulan ini sehingga anda menyertai semula menggunakan kod jemputan.") },
            confirmButton = {
                Button(
                    enabled = !uiState.isLeavingFamily,
                    onClick = {
                        showLeaveFamilyDialog = false
                        mapViewModel.leaveCurrentFamily(onLeftSuccess = onSignOut)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("Keluar Kumpulan") }
            },
            dismissButton = {
                TextButton(
                    enabled = !uiState.isLeavingFamily,
                    onClick = { showLeaveFamilyDialog = false }
                ) { Text("Batal") }
            }
        )
    }

    if (showSignOutDialog) {
        AlertDialog(
            onDismissRequest = { showSignOutDialog = false },
            title = { Text("Log Keluar Akaun?") },
            text = { Text("Penjejakan GPS dan pemantauan zon selamat di telefon ini akan dihentikan sehingga anda log masuk semula.") },
            confirmButton = {
                Button(
                    onClick = {
                        showSignOutDialog = false
                        mapViewModel.cleanupBeforeSignOut()
                        onSignOut()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                ) { Text("Log Keluar") }
            },
            dismissButton = {
                TextButton(onClick = { showSignOutDialog = false }) { Text("Batal") }
            }
        )
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Explore, contentDescription = "Peta") },
                    label = { Text("Peta", fontWeight = if (selectedTab == 0) FontWeight.Bold else FontWeight.Normal) }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Place, contentDescription = "Zon") },
                    label = { Text("Zon") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.CheckCircle, contentDescription = "Aktiviti") },
                    label = { Text("Aktiviti") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.Settings, contentDescription = "Tetapan") },
                    label = { Text("Tetapan") }
                )
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            when (selectedTab) {
                0 -> MapScreen(
                    viewModel = mapViewModel,
                    onNavigateToPlaces = { selectedTab = 1 },
                    onSignOut = onSignOut
                )
                1 -> PlacesScreen(viewModel = mapViewModel)
                2 -> {
                    // Tab Aktiviti: skop tersendiri bagi todayTripSummary (disegar pada Dispatchers.IO & ON_RESUME)
                    var todayTripSummary by remember {
                        mutableStateOf(AppDiagnosticLogHelper.getTodayTripSummary(context))
                    }
                    LaunchedEffect(resumeTick) {
                        todayTripSummary = withContext(Dispatchers.IO) {
                            AppDiagnosticLogHelper.getTodayTripSummary(context)
                        }
                    }

                    val displayedFamilyLogs = remember(uiState.activityLogs, familyZoneOnlyFilter) {
                        if (familyZoneOnlyFilter) {
                            uiState.activityLogs.filter { it.type == "GEOFENCE" }
                        } else {
                            uiState.activityLogs
                        }
                    }

                    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
                        Button(
                            enabled = !uiState.isSendingCheckIn,
                            onClick = { mapViewModel.sendSafeCheckIn() },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().height(48.dp)
                        ) {
                            Icon(Icons.Default.CheckCircle, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Hantar Status 'Saya Selamat'", fontWeight = FontWeight.Bold)
                        }

                        Spacer(Modifier.height(12.dp))

                        Card(
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    "Perjalanan & Jarak Hari Ini",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    "${todayTripSummary.tripCount}x perjalanan • ${todayTripSummary.movingSeconds / 60L} min bergerak",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                                Spacer(Modifier.height(10.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column {
                                        Text("Jumlah Jarak", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(
                                            String.format(Locale.US, "%.2f km", todayTripSummary.distanceKm),
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        Text("Kelajuan Maksimum", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Text(
                                            "${todayTripSummary.maxSpeedKmh.roundToInt()} km/j",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (familyZoneOnlyFilter) "Sejarah Zon Keluarga" else "Log Aktiviti Keluarga",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = familyZoneOnlyFilter,
                                onClick = { familyZoneOnlyFilter = !familyZoneOnlyFilter },
                                label = { Text("Zon Sahaja", style = MaterialTheme.typography.labelSmall) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Place,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                }
                            )
                        }

                        Spacer(Modifier.height(6.dp))

                        if (displayedFamilyLogs.isEmpty()) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    if (familyZoneOnlyFilter) {
                                        "Belum ada rekod masuk atau keluar zon selamat keluarga."
                                    } else {
                                        "Belum ada rekod aktiviti keluarga hari ini."
                                    },
                                    textAlign = TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            val formatter = remember { SimpleDateFormat("dd MMM, hh:mm a", Locale("ms", "MY")) }
                            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxSize()) {
                                items(displayedFamilyLogs, key = { it.id }) { log ->
                                    val isZoneEnter = log.type == "GEOFENCE" && (
                                        log.message.startsWith("[MASUK]") || log.message.contains("telah tiba")
                                    )
                                    val isZoneExit = log.type == "GEOFENCE" && (
                                        log.message.startsWith("[KELUAR]") || log.message.contains("telah keluar")
                                    )
                                    val icon = when {
                                        isZoneEnter -> Icons.Default.Login
                                        isZoneExit -> Icons.Default.Logout
                                        log.type == "SOS" || log.type == "CRASH" -> Icons.Default.Warning
                                        log.type == "CHECKIN" -> Icons.Default.CheckCircle
                                        log.type == "BATTERY" -> Icons.Default.BatteryAlert
                                        log.type == "SPEED" -> Icons.Default.Speed
                                        log.type == "GEOFENCE" -> Icons.Default.Place
                                        log.type == "STOP_ALERT" -> Icons.Default.PauseCircleOutline
                                        log.type == "RING" || log.type == "RING_DEVICE" -> Icons.Default.NotificationsActive
                                        else -> Icons.Default.Info
                                    }
                                    val iconTint = when {
                                        isZoneEnter -> Color(0xFF4CAF50)
                                        isZoneExit -> Color(0xFFFF9800)
                                        log.type == "SOS" || log.type == "CRASH" -> Color.Red
                                        else -> MaterialTheme.colorScheme.primary
                                    }
                                    val timeText = if (log.timestamp > 0L) {
                                        formatter.format(Date(log.timestamp))
                                    } else {
                                        "Baru sahaja"
                                    }
                                    Card(shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                        Row(
                                            modifier = Modifier.padding(12.dp).fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(icon, null, tint = iconTint)
                                            Spacer(Modifier.width(12.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(log.message, style = MaterialTheme.typography.bodyMedium)
                                                Text(
                                                    timeText,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                3 -> {
                    val code = uiState.familyGroup?.inviteCode.orEmpty().ifBlank { "-" }
                    var sliderSpeedLimit by remember(uiState.speedLimitKmh) {
                        mutableFloatStateOf(uiState.speedLimitKmh.coerceIn(80f, 140f))
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Tetapan & Keselamatan", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

                        Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(14.dp).fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Nama Paparan Akaun Anda", style = MaterialTheme.typography.labelMedium)
                                    Text(uiState.myAccountName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                }
                                TextButton(onClick = {
                                    newDisplayName = uiState.myAccountName
                                    showEditNameDialog = true
                                }) { Text("Tukar Nama") }
                            }
                        }

                        if (uiState.members.isNotEmpty()) {
                            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        "Nama Panggilan Ahli (Telefon Ini)",
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Text(
                                        "Tetapkan gelaran peribadi seperti Ayah, Ibu atau Abang. Perubahan terus dikemas kini secara masa nyata.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    uiState.members.forEach { member ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = member.name,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                                if (!uiState.memberNicknames[member.uid].isNullOrBlank()) {
                                                    Text(
                                                        text = "Nama panggilan peribadi aktif",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.primary
                                                    )
                                                }
                                            }
                                            TextButton(onClick = {
                                                nicknameTargetMemberUid = member.uid
                                                nicknameInput = uiState.memberNicknames[member.uid]?.takeIf { it.isNotBlank() } ?: member.name
                                            }) {
                                                Text("Ubah Gelaran")
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(14.dp).fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column {
                                    Text("Kod Jemputan (${uiState.familyGroup?.familyName ?: ""})", style = MaterialTheme.typography.labelMedium)
                                    Text(code, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                }
                                IconButton(
                                    enabled = code != "-",
                                    onClick = {
                                        runCatching {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            cm?.setPrimaryClip(ClipData.newPlainText("Kod KeluargaMY360", code))
                                        }.onSuccess {
                                            Toast.makeText(context, "Kod jemputan disalin!", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                ) { Icon(Icons.Default.ContentCopy, "Salin Kod") }
                            }
                        }

                        Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Keselamatan Pintar", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)

                                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                    Text("Perkongsian GPS Masa Nyata", modifier = Modifier.weight(1f))
                                    Switch(checked = uiState.isTrackingEnabled, onCheckedChange = { mapViewModel.toggleTracking(it) })
                                }

                                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                    Text("Amaran Automatik Bateri Lemah (< 15%)", modifier = Modifier.weight(1f))
                                    Switch(checked = uiState.lowBatteryAlertEnabled, onCheckedChange = { mapViewModel.toggleLowBatteryAlert(it) })
                                }

                                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Amaran Berhenti Lama Luar Zon (${uiState.extendedStopMinutes} min)")
                                        Text(
                                            "Maklum keluarga jika kereta berhenti lama di luar zon selamat",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Switch(
                                        checked = uiState.extendedStopAlertEnabled,
                                        onCheckedChange = { mapViewModel.toggleExtendedStopAlert(it) }
                                    )
                                }

                                if (uiState.extendedStopAlertEnabled) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        listOf(15, 20, 30, 45).forEach { mins ->
                                            FilterChip(
                                                selected = uiState.extendedStopMinutes == mins,
                                                onClick = { mapViewModel.setExtendedStopMinutes(mins) },
                                                label = { Text("${mins}m", style = MaterialTheme.typography.labelSmall) },
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }

                                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                                    Text("Amaran Had Laju (${sliderSpeedLimit.roundToInt()} km/j)", modifier = Modifier.weight(1f))
                                    Switch(checked = uiState.speedAlertEnabled, onCheckedChange = { mapViewModel.toggleSpeedAlert(it) })
                                }

                                if (uiState.speedAlertEnabled) {
                                    Slider(
                                        value = sliderSpeedLimit,
                                        onValueChange = { sliderSpeedLimit = it },
                                        onValueChangeFinished = {
                                            mapViewModel.setSpeedLimit(sliderSpeedLimit.roundToInt().toFloat())
                                        },
                                        valueRange = 80f..140f,
                                        steps = 5
                                    )
                                }
                            }
                        }

                        // Kad Tetapan Bunyi Notifikasi Tersuai
                        Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.NotificationsActive, null, tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Bunyi Notifikasi Tersuai", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                }

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Zon Selamat (Masuk / Keluar Zon)", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        text = "Semasa: $geofenceSoundLabel",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                        FilledTonalButton(
                                            onClick = {
                                                pickingSoundForSos = false
                                                val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                                    putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                                                    putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Pilih Bunyi Zon Selamat")
                                                    putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                                                    putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, NotificationSoundHelper.getGeofenceSoundUri(context))
                                                }
                                                runCatching { ringtonePickerLauncher.launch(intent) }.onFailure {
                                                    Toast.makeText(context, "Pemilih nada dering tidak tersedia di telefon ini.", Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Nada Sistem", style = MaterialTheme.typography.labelSmall)
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                pickingSoundForSos = false
                                                runCatching { audioFilePickerLauncher.launch(arrayOf("audio/*")) }.onFailure {
                                                    Toast.makeText(context, "Pemilih fail audio tidak tersedia di telefon ini.", Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Fail MP3/Audio", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }

                                HorizontalDivider()

                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text("Amaran Kecemasan SOS", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        text = "Semasa: $sosSoundLabel",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                        FilledTonalButton(
                                            onClick = {
                                                pickingSoundForSos = true
                                                val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                                    putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
                                                    putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Pilih Bunyi Amaran SOS")
                                                    putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
                                                    putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, NotificationSoundHelper.getSosSoundUri(context))
                                                }
                                                runCatching { ringtonePickerLauncher.launch(intent) }.onFailure {
                                                    Toast.makeText(context, "Pemilih nada dering tidak tersedia di telefon ini.", Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Nada Notifikasi", style = MaterialTheme.typography.labelSmall)
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                pickingSoundForSos = true
                                                runCatching { audioFilePickerLauncher.launch(arrayOf("audio/*")) }.onFailure {
                                                    Toast.makeText(context, "Pemilih fail audio tidak tersedia di telefon ini.", Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Fail MP3/Audio", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                        }

                        // Kad Diagnostik Sistem (Log Sync, GPS, Servis & Eksport .txt)
                        Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.padding(14.dp).fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Diagnostik Sistem", style = MaterialTheme.typography.labelMedium)
                                    Text(
                                        "${AppDiagnosticLogHelper.detectNetworkMode(context)} • $offlineQueueCount barisan",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                FilledTonalButton(onClick = { showDiagnosticsDialog = true }) {
                                    Icon(Icons.Default.HealthAndSafety, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Lihat Log")
                                }
                            }
                        }

                        // Kad Versi Aplikasi & Status Langsung Muat Turun / Pasang Kemas Kini
                        Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(14.dp).fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Versi Aplikasi", style = MaterialTheme.typography.labelMedium)
                                        Text(
                                            "KeluargaMY360 v${BuildConfig.VERSION_NAME}",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                    FilledTonalButton(
                                        enabled = !isCheckingUpdate && apkDownloadState !is ApkDownloadState.Downloading,
                                        onClick = {
                                            isCheckingUpdate = true
                                            coroutineScope.launch {
                                                val result = AppUpdateHelper.checkForUpdates()
                                                isCheckingUpdate = false
                                                when (result) {
                                                    is AppUpdateResult.UpToDate -> {
                                                        Toast.makeText(
                                                            context,
                                                            "Aplikasi sudah menggunakan versi terkini (v${result.currentVersion}).",
                                                            Toast.LENGTH_SHORT
                                                        ).show()
                                                    }
                                                    is AppUpdateResult.UpdateAvailable -> {
                                                        availableUpdate = result
                                                    }
                                                    is AppUpdateResult.Error -> {
                                                        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                            }
                                        }
                                    ) {
                                        if (isCheckingUpdate) {
                                            CircularProgressIndicator(
                                                modifier = Modifier.size(16.dp),
                                                strokeWidth = 2.dp
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text("Menyemak...")
                                        } else {
                                            Icon(Icons.Default.SystemUpdate, null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Semak Kemas Kini")
                                        }
                                    }
                                }

                                // Status langsung muat turun / siap pasang kekal nampak walaupun dialog disembunyikan
                                when (val dl = apkDownloadState) {
                                    is ApkDownloadState.Downloading -> {
                                        HorizontalDivider()
                                        if (dl.totalMb > 0f) {
                                            LinearProgressIndicator(
                                                progress = { dl.progressPercent / 100f },
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            Text(
                                                text = String.format(
                                                    Locale.US,
                                                    "Memuat turun kemas kini: %d%% (%.1f / %.1f MB)",
                                                    dl.progressPercent,
                                                    dl.downloadedMb,
                                                    dl.totalMb
                                                ),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (dl.isPaused) Color(0xFFFF9800) else MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        } else {
                                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                        }
                                        if (dl.statusMessage.isNotBlank()) {
                                            Text(
                                                text = dl.statusMessage,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (dl.isPaused) Color(0xFFFF9800) else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "Berjalan di latar belakang (skrin mati disokong)",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.weight(1f)
                                            )
                                            TextButton(
                                                onClick = {
                                                    ApkUpdateInstaller.cancelActiveDownload(context)
                                                }
                                            ) {
                                                Text("Batal", color = MaterialTheme.colorScheme.error)
                                            }
                                        }
                                    }
                                    is ApkDownloadState.ReadyToInstall -> {
                                        HorizontalDivider()
                                        val versionTag = if (dl.targetVersion.isNotBlank()) " v${dl.targetVersion}" else ""
                                        Text(
                                            text = "Kemas kini$versionTag telah selesai dimuat turun dan sedia dipasang.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFF4CAF50),
                                            fontWeight = FontWeight.Bold
                                        )
                                        Button(
                                            onClick = {
                                                if (!ApkUpdateInstaller.canInstallPackages(context)) {
                                                    showInstallPermDialog = true
                                                } else {
                                                    ApkUpdateInstaller.launchInstaller(context, dl.apkFile)
                                                }
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Icon(Icons.Default.InstallMobile, null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Pasang Kemas Kini Sekarang")
                                        }
                                    }
                                    is ApkDownloadState.Failed -> {
                                        HorizontalDivider()
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = dl.reason,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.weight(1f)
                                            )
                                            TextButton(onClick = { ApkUpdateInstaller.resetState() }) {
                                                Text("Tutup")
                                            }
                                        }
                                    }
                                    ApkDownloadState.Idle -> Unit
                                }
                            }
                        }

                        OutlinedButton(
                            enabled = !uiState.isLeavingFamily,
                            onClick = { showLeaveFamilyDialog = true },
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.GroupRemove, null, tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (uiState.isLeavingFamily) "Sedang Keluar Kumpulan..." else "Keluar Kumpulan Keluarga",
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        OutlinedButton(
                            onClick = { showSignOutDialog = true },
                            modifier = Modifier.fillMaxWidth().height(48.dp),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ExitToApp, null, tint = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.width(8.dp))
                            Text("Log Keluar Akaun", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}
