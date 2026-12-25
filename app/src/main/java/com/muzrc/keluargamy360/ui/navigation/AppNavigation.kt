package com.muzrc.keluargamy360.ui.navigation

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.muzrc.keluargamy360.data.local.SecureStorage
import com.muzrc.keluargamy360.data.repository.AuthRepository
import com.muzrc.keluargamy360.data.repository.FamilyRepository
import com.muzrc.keluargamy360.service.LocationTrackingService
import com.muzrc.keluargamy360.service.MyFirebaseMessagingService
import com.muzrc.keluargamy360.ui.auth.AuthViewModel
import com.muzrc.keluargamy360.ui.auth.LoginScreen
import com.muzrc.keluargamy360.ui.auth.RegisterScreen
import com.muzrc.keluargamy360.ui.family.FamilyViewModel
import com.muzrc.keluargamy360.ui.family.JoinCreateScreen
import com.muzrc.keluargamy360.ui.family.UnlockFamilyScreen
import com.muzrc.keluargamy360.ui.map.MapViewModel
import com.muzrc.keluargamy360.util.ApkDownloadState
import com.muzrc.keluargamy360.util.ApkUpdateInstaller
import com.muzrc.keluargamy360.util.AppUpdateInfo
import com.muzrc.keluargamy360.util.DeviceRingerHelper
import com.muzrc.keluargamy360.util.UpdateChecker
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

@Composable
fun AppNavigation() {
    val context = LocalContext.current
    val navController = rememberNavController()
    val signOutScope = rememberCoroutineScope()

    val secureStorage = remember { SecureStorage(context) }
    val authRepository = remember { AuthRepository() }
    val familyRepository = remember { FamilyRepository(secureStorage) }

    var startDestination by remember { mutableStateOf<String?>(null) }
    var availableUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var showInstallPermDialog by remember { mutableStateOf(false) }
    var isSigningOut by remember { mutableStateOf(false) }
    val apkDownloadState by ApkUpdateInstaller.downloadState.collectAsState()

    fun performSignOut() {
        if (isSigningOut) return
        isSigningOut = true

        // Hentikan deringan, GPS, dan cache token serta-merta apabila pengguna menekan log keluar
        DeviceRingerHelper.stopRinging()
        LocationTrackingService.stop(context)
        MyFirebaseMessagingService.clearLocalTokenCache()

        signOutScope.launch {
            try {
                if (authRepository.currentUser != null) {
                    withTimeoutOrNull(1_500L) {
                        authRepository.clearFcmToken()
                    }
                }
                secureStorage.clearSession()
                authRepository.signOut()
                navController.navigate("login") {
                    popUpTo(0) { inclusive = true }
                }
            } finally {
                isSigningOut = false
            }
        }
    }

    // Semak kemas kini secara selari supaya sambungan GitHub yang perlahan tidak menyekat skrin mula
    LaunchedEffect(Unit) {
        availableUpdate = UpdateChecker.checkForUpdate()
    }

    LaunchedEffect(Unit) {
        val firebaseUser = authRepository.currentUser
        if (firebaseUser == null) {
            secureStorage.clearSession()
            MyFirebaseMessagingService.clearLocalTokenCache()
            startDestination = "login"
        } else {
            MyFirebaseMessagingService.syncCurrentToken()
            val savedFamilyId = secureStorage.getFamilyId()
            val savedMasterKey = secureStorage.getFamilyMasterKey()
            if (!savedFamilyId.isNullOrBlank() && !savedMasterKey.isNullOrBlank()) {
                startDestination = "map"
            } else {
                val profile = authRepository.getCurrentUserProfile()
                val existingFamilyId = profile?.familyId?.trim().orEmpty()
                startDestination = if (existingFamilyId.isNotBlank()) {
                    "unlock_family/${Uri.encode(existingFamilyId)}"
                } else {
                    "family_lobby"
                }
            }
        }
    }

    if (showInstallPermDialog) {
        AlertDialog(
            onDismissRequest = { showInstallPermDialog = false },
            icon = {
                Icon(
                    Icons.Default.Security,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(40.dp)
                )
            },
            title = {
                Text(
                    "Benarkan Pemasangan Kemas Kini",
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            },
            text = {
                Text(
                    "Sila hidupkan kebenaran 'Benarkan daripada sumber ini' untuk KeluargaMY360 supaya kemas kini APK dapat dipasang terus dalam aplikasi."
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
                TextButton(onClick = { showInstallPermDialog = false }) {
                    Text("Batal")
                }
            }
        )
    }

    availableUpdate?.let { update ->
        val isDownloading = apkDownloadState is ApkDownloadState.Downloading
        val readyState = apkDownloadState as? ApkDownloadState.ReadyToInstall
        val failedState = apkDownloadState as? ApkDownloadState.Failed
        val notesScrollState = rememberScrollState()
        val resolvedApkName = update.apkFileName.ifBlank {
            "KeluargaMY360-v${update.latestVersion}-signed.apk"
        }

        AlertDialog(
            onDismissRequest = {
                if (!isDownloading) {
                    if (failedState != null) ApkUpdateInstaller.resetState()
                    availableUpdate = null
                }
            },
            icon = {
                Icon(
                    Icons.Default.SystemUpdate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(40.dp)
                )
            },
            title = {
                Text(
                    "Kemas Kini Baharu v${update.latestVersion}",
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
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
                                text = "Muat turun diteruskan di latar belakang walaupun skrin dimatikan.",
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
                        Icon(Icons.Default.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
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
                                    apkFileName = resolvedApkName,
                                    targetVersion = update.latestVersion
                                )
                            }
                        }
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            when {
                                isDownloading -> "Memuat Turun..."
                                failedState != null -> "Cuba Semula"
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
                            if (failedState != null) ApkUpdateInstaller.resetState()
                            availableUpdate = null
                        }
                    ) {
                        Text(if (readyState != null) "Tutup" else "Nanti")
                    }
                }
            }
        )
    }

    val initialRoute = startDestination
    if (initialRoute == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }

    NavHost(navController = navController, startDestination = initialRoute) {
        composable("login") {
            val authViewModel: AuthViewModel = viewModel { AuthViewModel(authRepository) }
            LoginScreen(
                viewModel = authViewModel,
                onLoginSuccess = { user ->
                    MyFirebaseMessagingService.syncCurrentToken()

                    val userFamilyId = user.familyId.trim()
                    val savedFamilyId = secureStorage.getFamilyId()?.trim()
                    val savedMasterKey = secureStorage.getFamilyMasterKey()
                    val hasMatchingLocalKey = userFamilyId.isNotBlank() &&
                        savedFamilyId == userFamilyId &&
                        !savedMasterKey.isNullOrBlank()

                    // Bersihkan sebarang sesi tempatan jika tidak sepadan dengan akaun yang baru log masuk
                    if (!hasMatchingLocalKey) {
                        secureStorage.clearSession()
                    }

                    val dest = when {
                        hasMatchingLocalKey -> "map"
                        userFamilyId.isNotBlank() -> "unlock_family/${Uri.encode(userFamilyId)}"
                        else -> "family_lobby"
                    }
                    navController.navigate(dest) {
                        popUpTo("login") { inclusive = true }
                    }
                },
                onNavigateToRegister = {
                    navController.navigate("register")
                }
            )
        }

        composable("register") {
            val authViewModel: AuthViewModel = viewModel { AuthViewModel(authRepository) }
            RegisterScreen(
                viewModel = authViewModel,
                onRegisterSuccess = {
                    secureStorage.clearSession()
                    MyFirebaseMessagingService.syncCurrentToken()
                    navController.navigate("family_lobby") {
                        popUpTo("login") { inclusive = true }
                    }
                },
                onNavigateBack = {
                    navController.popBackStack()
                }
            )
        }

        composable(
            route = "unlock_family/{familyId}",
            arguments = listOf(navArgument("familyId") { type = NavType.StringType })
        ) { backStackEntry ->
            val familyId = backStackEntry.arguments?.getString("familyId").orEmpty()
            val familyViewModel: FamilyViewModel = viewModel { FamilyViewModel(familyRepository) }
            UnlockFamilyScreen(
                familyId = familyId,
                viewModel = familyViewModel,
                onUnlocked = {
                    navController.navigate("map") {
                        popUpTo("unlock_family/{familyId}") { inclusive = true }
                    }
                },
                onSwitchFamily = {
                    navController.navigate("family_lobby") {
                        popUpTo("unlock_family/{familyId}") { inclusive = true }
                    }
                },
                onSignOut = { performSignOut() }
            )
        }

        composable("family_lobby") {
            val familyViewModel: FamilyViewModel = viewModel { FamilyViewModel(familyRepository) }
            JoinCreateScreen(
                viewModel = familyViewModel,
                onFamilyReady = {
                    navController.navigate("map") {
                        popUpTo("family_lobby") { inclusive = true }
                    }
                },
                onSignOut = { performSignOut() }
            )
        }

        composable("map") {
            val mapViewModel: MapViewModel = viewModel {
                MapViewModel(context.applicationContext, secureStorage)
            }
            MainDashboardScreen(
                mapViewModel = mapViewModel,
                onSignOut = { performSignOut() }
            )
        }
    }
}
