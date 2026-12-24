package com.muzrc.keluargamy360.util

import android.app.ActivityManager
import android.app.DownloadManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.muzrc.keluargamy360.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean

sealed class ApkDownloadState {
    data object Idle : ApkDownloadState()
    data class Downloading(
        val progressPercent: Int,
        val downloadedMb: Float,
        val totalMb: Float,
        val isPaused: Boolean = false,
        val statusMessage: String = ""
    ) : ApkDownloadState()
    data class ReadyToInstall(
        val apkFile: File,
        val targetVersion: String = ""
    ) : ApkDownloadState()
    data class Failed(val reason: String) : ApkDownloadState()
}

object ApkUpdateInstaller {

    const val EXTRA_TRIGGER_APK_INSTALL_PATH = "extra_trigger_apk_install_path"

    private const val PREFS_NAME = "keluargamy360_apk_update_prefs"
    private const val KEY_ACTIVE_DOWNLOAD_ID = "active_download_id"
    private const val KEY_TARGET_APK_PATH = "target_apk_path"
    private const val KEY_TARGET_VERSION = "target_version"
    private const val KEY_APK_FILE_NAME = "apk_file_name"
    private const val KEY_LAST_LAUNCHED_ID = "last_launched_download_id"
    private const val KEY_PENDING_AUTO_INSTALL = "pending_auto_install"

    private const val UPDATE_NOTIFICATION_ID = 9360
    private const val MIN_VALID_APK_BYTES = 512L * 1024L // 512 KB minimum munasabah
    private const val LAUNCH_COOLDOWN_MS = 3000L

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _downloadState = MutableStateFlow<ApkDownloadState>(ApkDownloadState.Idle)
    val downloadState: StateFlow<ApkDownloadState> = _downloadState.asStateFlow()

    private val stateLock = Any()
    private val launchInProgress = AtomicBoolean(false)
    @Volatile
    private var lastLaunchElapsedMs: Long = 0L
    @Volatile
    private var progressJob: Job? = null

    fun canInstallPackages(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(
                    context,
                    "Gagal membuka tetapan kebenaran pemasangan.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    fun resetState() {
        if (_downloadState.value !is ApkDownloadState.Downloading) {
            _downloadState.value = ApkDownloadState.Idle
        }
    }

    /**
     * Memulakan muat turun 1 fail APK kemas kini menggunakan DownloadManager sistem
     * supaya terus berjalan walaupun skrin dimatikan atau aplikasi di latar belakang.
     */
    fun startDownloadAndInstall(
        context: Context,
        downloadUrl: String,
        apkFileName: String,
        targetVersion: String = ""
    ) {
        val appContext = context.applicationContext

        // Jika pautan bukan fail .apk terus (cth: halaman web GitHub), buka pelayar
        if (!downloadUrl.contains(".apk", ignoreCase = true)) {
            try {
                val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(webIntent)
            } catch (_: Exception) {
                Toast.makeText(appContext, "Gagal membuka pautan muat turun.", Toast.LENGTH_SHORT).show()
            }
            return
        }

        ioScope.launch {
            val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            if (dm == null) {
                _downloadState.value = ApkDownloadState.Failed("Perkhidmatan muat turun sistem tidak tersedia.")
                return@launch
            }

            // 1. Semak jika sudah ada muat turun aktif yang masih berjalan dalam DownloadManager
            val existingId = getSavedDownloadId(appContext)
            if (existingId != -1L) {
                val existingSnapshot = queryDownloadSnapshot(dm, existingId)
                if (existingSnapshot != null && (
                        existingSnapshot.status == DownloadManager.STATUS_RUNNING ||
                        existingSnapshot.status == DownloadManager.STATUS_PENDING ||
                        existingSnapshot.status == DownloadManager.STATUS_PAUSED
                    )
                ) {
                    updateProgressStateFromSnapshot(existingSnapshot)
                    val savedPath = getSavedApkPath(appContext)
                    val destFile = savedPath?.let { File(it) }
                    if (destFile != null) {
                        startProgressPolling(appContext, dm, existingId, destFile)
                    }
                    return@launch
                }
            }

            val safeFileName = apkFileName.ifBlank { "KeluargaMY360-update.apk" }
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")

            val downloadDir = appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            if (downloadDir == null) {
                _downloadState.value = ApkDownloadState.Failed("Folder storan muat turun tidak dapat diakses.")
                return@launch
            }
            if (!downloadDir.exists()) downloadDir.mkdirs()

            val destinationFile = File(downloadDir, safeFileName)

            // 2. Jika APK dengan nama sama sudah sedia dimuat turun, sah, dan lebih baharu, terus pasang
            if (destinationFile.exists() && isValidApkFile(appContext, destinationFile)) {
                saveDownloadMetadata(
                    context = appContext,
                    downloadId = -1L,
                    apkPath = destinationFile.absolutePath,
                    targetVersion = targetVersion,
                    fileName = safeFileName,
                    pendingAutoInstall = false
                )
                _downloadState.value = ApkDownloadState.ReadyToInstall(destinationFile, targetVersion)
                handleVerifiedApkReady(
                    appContext = appContext,
                    apkFile = destinationFile,
                    downloadId = -1L,
                    targetVersion = targetVersion,
                    forceAutoLaunch = true
                )
                return@launch
            }

            // 3. Bersihkan fail APK lama supaya storan tidak bertindan
            try {
                downloadDir.listFiles()?.forEach { oldFile ->
                    if (oldFile.name.endsWith(".apk", ignoreCase = true)) {
                        oldFile.delete()
                    }
                }
            } catch (_: Exception) {
            }

            try {
                NotificationSoundHelper.ensureUpdateChannel(appContext)
                cancelUpdateNotification(appContext)

                val request = DownloadManager.Request(Uri.parse(downloadUrl)).apply {
                    setTitle("Kemas Kini KeluargaMY360")
                    setDescription("Memuat turun $safeFileName...")
                    setMimeType("application/vnd.android.package-archive")
                    setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                    setAllowedOverMetered(true)
                    setAllowedOverRoaming(true)
                    setDestinationInExternalFilesDir(
                        appContext,
                        Environment.DIRECTORY_DOWNLOADS,
                        safeFileName
                    )
                }

                val newDownloadId = dm.enqueue(request)
                saveDownloadMetadata(
                    context = appContext,
                    downloadId = newDownloadId,
                    apkPath = destinationFile.absolutePath,
                    targetVersion = targetVersion,
                    fileName = safeFileName,
                    pendingAutoInstall = false
                )
                clearLastLaunchedId(appContext)

                _downloadState.value = ApkDownloadState.Downloading(
                    progressPercent = 0,
                    downloadedMb = 0f,
                    totalMb = 0f,
                    isPaused = false,
                    statusMessage = "Menyediakan muat turun..."
                )
                startProgressPolling(appContext, dm, newDownloadId, destinationFile)
            } catch (e: Exception) {
                clearDownloadMetadata(appContext)
                _downloadState.value = ApkDownloadState.Failed(
                    "Gagal memulakan muat turun: ${e.message ?: "Ralat tidak diketahui"}"
                )
            }
        }
    }

    /**
     * Membatalkan muat turun aktif (berguna jika muat turun terjeda / tersekat)
     * dan membersihkan fail separa di luar Main thread.
     */
    fun cancelActiveDownload(context: Context) {
        val appContext = context.applicationContext
        progressJob?.cancel()
        progressJob = null

        ioScope.launch {
            val activeId = getSavedDownloadId(appContext)
            val savedPath = getSavedApkPath(appContext)
            try {
                if (activeId != -1L) {
                    val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                    dm?.remove(activeId)
                }
            } catch (_: Exception) {
            }

            try {
                if (!savedPath.isNullOrBlank()) {
                    val f = File(savedPath)
                    if (f.exists()) f.delete()
                }
            } catch (_: Exception) {
            }

            clearDownloadMetadata(appContext)
            cancelUpdateNotification(appContext)
            _downloadState.value = ApkDownloadState.Idle
        }
    }

    /**
     * Menyegerakkan status muat turun tertangguh apabila aplikasi dibuka semula
     * atau kembali ke latar depan (selepas skrin dimatikan / proses terbunuh /
     * pengguna kembali dari tetapan kebenaran pemasangan).
     */
    fun syncPendingDownload(
        context: Context,
        autoLaunchIfReady: Boolean = false,
        isForegroundContext: Boolean = false
    ) {
        val appContext = context.applicationContext
        ioScope.launch {
            val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                ?: return@launch

            val savedId = getSavedDownloadId(appContext)
            val savedPath = getSavedApkPath(appContext)
            val savedVersion = getSavedTargetVersion(appContext)

            // Kes A: Ada muat turun aktif dalam DownloadManager
            if (savedId != -1L) {
                val snapshot = queryDownloadSnapshot(dm, savedId)
                if (snapshot == null) {
                    clearDownloadMetadata(appContext)
                    if (_downloadState.value is ApkDownloadState.Downloading) {
                        _downloadState.value = ApkDownloadState.Idle
                    }
                    return@launch
                }

                when (snapshot.status) {
                    DownloadManager.STATUS_RUNNING,
                    DownloadManager.STATUS_PENDING,
                    DownloadManager.STATUS_PAUSED -> {
                        updateProgressStateFromSnapshot(snapshot)
                        val destFile = savedPath?.let { File(it) }
                        if (destFile != null && (progressJob == null || progressJob?.isActive != true)) {
                            startProgressPolling(appContext, dm, savedId, destFile)
                        }
                    }
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        processCompletedDownload(
                            appContext = appContext,
                            downloadId = savedId,
                            snapshot = snapshot,
                            fallbackFile = savedPath?.let { File(it) },
                            targetVersion = savedVersion,
                            forceForegroundReady = isForegroundContext
                        )
                    }
                    DownloadManager.STATUS_FAILED -> {
                        clearDownloadMetadata(appContext)
                        _downloadState.value = ApkDownloadState.Failed(
                            describeFailureReason(snapshot.reason)
                        )
                    }
                }
                return@launch
            }

            // Kes B: Muat turun sudah selesai ketika skrin mati dan menunggu pemasangan
            if (!savedPath.isNullOrBlank()) {
                val apkFile = File(savedPath)
                if (apkFile.exists() && isValidApkFile(appContext, apkFile)) {
                    // Jika aplikasi sudah berjaya dipasang ke versi sama/lebih baharu, bersihkan fail lama
                    if (!isApkNewerThanInstalled(appContext, apkFile)) {
                        try {
                            apkFile.delete()
                        } catch (_: Exception) {
                        }
                        clearDownloadMetadata(appContext)
                        cancelUpdateNotification(appContext)
                        if (_downloadState.value is ApkDownloadState.ReadyToInstall) {
                            _downloadState.value = ApkDownloadState.Idle
                        }
                        return@launch
                    }

                    _downloadState.value = ApkDownloadState.ReadyToInstall(apkFile, savedVersion)
                    val shouldAutoLaunch = autoLaunchIfReady && isPendingAutoInstall(appContext)
                    val isInteractive = isScreenInteractive(appContext)
                    val canLaunchNow = isForegroundContext || isAppInForegroundAndInteractive(appContext)
                    if (shouldAutoLaunch && canInstallPackages(appContext) && isInteractive && canLaunchNow) {
                        setPendingAutoInstall(appContext, false)
                        launchInstallerInternal(appContext, apkFile, -1L)
                    }
                } else {
                    clearDownloadMetadata(appContext)
                    if (_downloadState.value is ApkDownloadState.ReadyToInstall) {
                        _downloadState.value = ApkDownloadState.Idle
                    }
                }
            }
        }
    }

    /**
     * Mengendalikan intent terus daripada notifikasi kemas kini jika diarahkan ke MainActivity.
     */
    fun handleInstallIntent(context: Context, intent: Intent?) {
        val apkPath = intent?.getStringExtra(EXTRA_TRIGGER_APK_INSTALL_PATH) ?: return
        intent.removeExtra(EXTRA_TRIGGER_APK_INSTALL_PATH)
        val apkFile = File(apkPath)
        if (!canInstallPackages(context)) {
            setPendingAutoInstall(context.applicationContext, true)
            openInstallPermissionSettings(context)
            return
        }
        launchInstaller(context, apkFile)
    }

    /**
     * Dipanggil oleh penerima statik ApkDownloadCompleteReceiver apabila sistem
     * menyiarkan ACTION_DOWNLOAD_COMPLETE (termasuk ketika skrin mati).
     */
    fun handleDownloadCompleteBroadcast(
        context: Context,
        completedId: Long,
        onFinished: () -> Unit = {}
    ) {
        val appContext = context.applicationContext
        ioScope.launch {
            try {
                val expectedId = getSavedDownloadId(appContext)
                if (expectedId == -1L || expectedId != completedId) {
                    return@launch
                }

                progressJob?.cancel()
                progressJob = null

                val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
                    ?: return@launch
                val snapshot = queryDownloadSnapshot(dm, completedId)
                val savedPath = getSavedApkPath(appContext)
                val savedVersion = getSavedTargetVersion(appContext)

                if (snapshot == null) {
                    clearDownloadMetadata(appContext)
                    _downloadState.value = ApkDownloadState.Failed("Rekod muat turun tidak dijumpai.")
                    return@launch
                }

                if (snapshot.status == DownloadManager.STATUS_SUCCESSFUL) {
                    processCompletedDownload(
                        appContext = appContext,
                        downloadId = completedId,
                        snapshot = snapshot,
                        fallbackFile = savedPath?.let { File(it) },
                        targetVersion = savedVersion,
                        forceForegroundReady = false
                    )
                } else if (snapshot.status == DownloadManager.STATUS_FAILED) {
                    clearDownloadMetadata(appContext)
                    _downloadState.value = ApkDownloadState.Failed(
                        describeFailureReason(snapshot.reason)
                    )
                }
            } finally {
                onFinished()
            }
        }
    }

    /**
     * Membuka pemasang sistem Android untuk fail APK yang sudah disahkan.
     * Dilindungi kunci tunggal untuk mengelak pemasang terbuka berganda (install freeze).
     */
    fun launchInstaller(context: Context, apkFile: File) {
        val appContext = context.applicationContext
        ioScope.launch {
            if (!apkFile.exists() || !isValidApkFile(appContext, apkFile)) {
                _downloadState.value = ApkDownloadState.Failed(
                    "Fail APK rosak atau tidak sah. Sila muat turun semula."
                )
                return@launch
            }
            setPendingAutoInstall(appContext, false)
            launchInstallerInternal(appContext, apkFile, -1L)
        }
    }

    private fun startProgressPolling(
        appContext: Context,
        dm: DownloadManager,
        downloadId: Long,
        destinationFile: File
    ) {
        synchronized(stateLock) {
            progressJob?.cancel()
            progressJob = ioScope.launch {
                while (isActive && getSavedDownloadId(appContext) == downloadId) {
                    val snapshot = queryDownloadSnapshot(dm, downloadId)
                    if (snapshot == null) {
                        clearDownloadMetadata(appContext)
                        _downloadState.value = ApkDownloadState.Failed("Muat turun telah dibatalkan.")
                        break
                    }

                    when (snapshot.status) {
                        DownloadManager.STATUS_RUNNING,
                        DownloadManager.STATUS_PENDING,
                        DownloadManager.STATUS_PAUSED -> {
                            updateProgressStateFromSnapshot(snapshot)
                        }
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            val targetVersion = getSavedTargetVersion(appContext)
                            processCompletedDownload(
                                appContext = appContext,
                                downloadId = downloadId,
                                snapshot = snapshot,
                                fallbackFile = destinationFile,
                                targetVersion = targetVersion,
                                forceForegroundReady = false
                            )
                            break
                        }
                        DownloadManager.STATUS_FAILED -> {
                            clearDownloadMetadata(appContext)
                            _downloadState.value = ApkDownloadState.Failed(
                                describeFailureReason(snapshot.reason)
                            )
                            break
                        }
                    }
                    delay(500L)
                }
            }
        }
    }

    private suspend fun processCompletedDownload(
        appContext: Context,
        downloadId: Long,
        snapshot: DownloadSnapshot,
        fallbackFile: File?,
        targetVersion: String,
        forceForegroundReady: Boolean
    ) {
        // Elak pemprosesan berganda jika broadcast & polling selesai hampir serentak
        synchronized(stateLock) {
            val savedId = getSavedDownloadId(appContext)
            if (savedId != downloadId && savedId != -1L) {
                return
            }
            // Kosongkan active download ID tetapi kekalkan laluan APK siap pasang
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_ACTIVE_DOWNLOAD_ID, -1L)
                .apply()
        }

        val resolvedFile = resolveDownloadedApkFile(snapshot.localUri, fallbackFile)
        if (resolvedFile == null || !resolvedFile.exists() || !isValidApkFile(appContext, resolvedFile)) {
            try {
                resolvedFile?.delete()
            } catch (_: Exception) {
            }
            clearDownloadMetadata(appContext)
            _downloadState.value = ApkDownloadState.Failed(
                "Fail APK yang dimuat turun tidak lengkap atau rosak. Sila cuba muat turun semula."
            )
            return
        }

        // Kemaskini laluan sebenar fail APK yang disahkan
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TARGET_APK_PATH, resolvedFile.absolutePath)
            .apply()

        _downloadState.value = ApkDownloadState.ReadyToInstall(resolvedFile, targetVersion)

        handleVerifiedApkReady(
            appContext = appContext,
            apkFile = resolvedFile,
            downloadId = downloadId,
            targetVersion = targetVersion,
            forceAutoLaunch = forceForegroundReady && isScreenInteractive(appContext)
        )
    }

    private suspend fun handleVerifiedApkReady(
        appContext: Context,
        apkFile: File,
        downloadId: Long,
        targetVersion: String,
        forceAutoLaunch: Boolean
    ) {
        val hasInstallPerm = canInstallPackages(appContext)
        val inForegroundAndAwake = isAppInForegroundAndInteractive(appContext)

        // Sentiasa sediakan notifikasi sedia pasang sebagai jaring keselamatan
        // apabila skrin mati atau Android 10-15 menyekat Background Activity Launch (BAL)
        postInstallReadyNotification(
            appContext = appContext,
            apkFile = apkFile,
            targetVersion = targetVersion,
            needsInstallPermission = !hasInstallPerm
        )

        if (!hasInstallPerm) {
            setPendingAutoInstall(appContext, true)
            return
        }

        if (forceAutoLaunch || inForegroundAndAwake) {
            setPendingAutoInstall(appContext, false)
            launchInstallerInternal(appContext, apkFile, downloadId)
        } else {
            // Skrin mati atau app di latar belakang: jangan paksa startActivity() (elak sekatan BAL),
            // tunggu pengguna ketik notifikasi atau buka semula app
            setPendingAutoInstall(appContext, true)
        }
    }

    private suspend fun launchInstallerInternal(
        appContext: Context,
        apkFile: File,
        downloadId: Long
    ) {
        val now = SystemClock.elapsedRealtime()
        if (downloadId != -1L && getLastLaunchedId(appContext) == downloadId) {
            return
        }
        if (now - lastLaunchElapsedMs < LAUNCH_COOLDOWN_MS) {
            return
        }
        if (!launchInProgress.compareAndSet(false, true)) {
            return
        }

        try {
            lastLaunchElapsedMs = now
            if (downloadId != -1L) {
                setLastLaunchedId(appContext, downloadId)
            }

            val apkUri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            withContext(Dispatchers.Main) {
                try {
                    appContext.startActivity(installIntent)
                } catch (_: Exception) {
                    Toast.makeText(
                        appContext,
                        "Gagal membuka pemasang: sila ketik notifikasi kemas kini.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        } catch (_: Exception) {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    appContext,
                    "Gagal menyediakan pemasang APK.",
                    Toast.LENGTH_LONG
                ).show()
            }
        } finally {
            launchInProgress.set(false)
        }
    }

    private fun postInstallReadyNotification(
        appContext: Context,
        apkFile: File,
        targetVersion: String,
        needsInstallPermission: Boolean
    ) {
        if (!PermissionHelper.hasNotificationPermission(appContext)) return
        try {
            NotificationSoundHelper.ensureUpdateChannel(appContext)
            val manager = appContext.getSystemService(NotificationManager::class.java) ?: return

            val tapIntent = if (needsInstallPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${appContext.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                val apkUri = FileProvider.getUriForFile(
                    appContext,
                    "${appContext.packageName}.fileprovider",
                    apkFile
                )
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }

            val pendingIntent = PendingIntent.getActivity(
                appContext,
                UPDATE_NOTIFICATION_ID,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val versionSuffix = if (targetVersion.isNotBlank()) " v$targetVersion" else ""
            val title = if (needsInstallPermission) {
                "Kemas Kini$versionSuffix Sedia (Perlu Kebenaran)"
            } else {
                "Kemas Kini$versionSuffix Sedia Dipasang"
            }
            val body = if (needsInstallPermission) {
                "Ketik untuk membenarkan pemasangan kemas kini KeluargaMY360."
            } else {
                "Muat turun selesai. Ketik di sini untuk memasang sekarang."
            }

            val notification = NotificationCompat.Builder(
                appContext,
                NotificationSoundHelper.CHANNEL_UPDATE_ID
            )
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            manager.notify(UPDATE_NOTIFICATION_ID, notification)
        } catch (_: Exception) {
        }
    }

    private fun cancelUpdateNotification(appContext: Context) {
        try {
            val manager = appContext.getSystemService(NotificationManager::class.java)
            manager?.cancel(UPDATE_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    /**
     * Mengesahkan fail APK yang dimuat turun:
     * 1. Saiz fail munasabah (>= 512 KB).
     * 2. Kepala fail ZIP/APK sah (bait 0x50 0x4B 0x03 0x04 / PK).
     * 3. PackageManager dapat membaca arkib APK dan packageName sepadan dengan aplikasi ini.
     */
    private fun isValidApkFile(appContext: Context, apkFile: File): Boolean {
        if (!apkFile.exists() || !apkFile.isFile) return false
        if (apkFile.length() < MIN_VALID_APK_BYTES) return false

        // Semak magic bytes ZIP (PK 0x03 0x04) untuk tolak halaman ralat HTML
        try {
            val header = ByteArray(4)
            FileInputStream(apkFile).use { fis ->
                if (fis.read(header) != 4) return false
            }
            val isZip = header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
            if (!isZip) return false
        } catch (_: Exception) {
            return false
        }

        val apkVersionCode = readApkVersionCode(appContext, apkFile)
        return apkVersionCode != null && apkVersionCode > 0L
    }

    private fun isApkNewerThanInstalled(appContext: Context, apkFile: File): Boolean {
        val apkVersionCode = readApkVersionCode(appContext, apkFile) ?: return false
        return apkVersionCode > BuildConfig.VERSION_CODE.toLong()
    }

    private fun readApkVersionCode(appContext: Context, apkFile: File): Long? {
        return try {
            val pm = appContext.packageManager
            @Suppress("DEPRECATION")
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
            if (pkgInfo != null && pkgInfo.packageName == appContext.packageName) {
                PackageInfoCompat.getLongVersionCode(pkgInfo)
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveDownloadedApkFile(localUri: String?, fallbackFile: File?): File? {
        if (!localUri.isNullOrBlank()) {
            try {
                val parsed = Uri.parse(localUri)
                if (parsed.scheme.equals("file", ignoreCase = true)) {
                    val path = parsed.path
                    if (!path.isNullOrBlank()) {
                        val candidate = File(path)
                        if (candidate.exists()) return candidate
                    }
                }
            } catch (_: Exception) {
            }
        }
        return fallbackFile
    }

    private fun isScreenInteractive(appContext: Context): Boolean {
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.isInteractive == true
    }

    private fun isAppInForegroundAndInteractive(appContext: Context): Boolean {
        if (!isScreenInteractive(appContext)) return false

        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return false
        val myPid = Process.myPid()
        val running = activityManager.runningAppProcesses ?: return false
        return running.any { proc ->
            proc.pid == myPid &&
                proc.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }
    }

    private data class DownloadSnapshot(
        val status: Int,
        val reason: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
        val localUri: String?
    )

    private fun queryDownloadSnapshot(dm: DownloadManager, downloadId: Long): DownloadSnapshot? {
        var cursor: Cursor? = null
        return try {
            val query = DownloadManager.Query().setFilterById(downloadId)
            cursor = dm.query(query)
            if (cursor != null && cursor.moveToFirst()) {
                val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val reasonIdx = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)
                val doneIdx = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val uriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_LOCAL_URI)

                DownloadSnapshot(
                    status = if (statusIdx >= 0) cursor.getInt(statusIdx) else -1,
                    reason = if (reasonIdx >= 0) cursor.getInt(reasonIdx) else 0,
                    bytesDone = if (doneIdx >= 0) cursor.getLong(doneIdx) else 0L,
                    bytesTotal = if (totalIdx >= 0) cursor.getLong(totalIdx) else 0L,
                    localUri = if (uriIdx >= 0) cursor.getString(uriIdx) else null
                )
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            cursor?.close()
        }
    }

    private fun updateProgressStateFromSnapshot(snapshot: DownloadSnapshot) {
        val pct = if (snapshot.bytesTotal > 0L) {
            ((snapshot.bytesDone * 100L) / snapshot.bytesTotal).toInt().coerceIn(0, 99)
        } else {
            0
        }
        val doneMb = snapshot.bytesDone / (1024f * 1024f)
        val totalMb = if (snapshot.bytesTotal > 0L) snapshot.bytesTotal / (1024f * 1024f) else 0f
        val isPaused = snapshot.status == DownloadManager.STATUS_PAUSED
        val message = when (snapshot.status) {
            DownloadManager.STATUS_PENDING -> "Menunggu giliran muat turun..."
            DownloadManager.STATUS_PAUSED -> describePauseReason(snapshot.reason)
            else -> ""
        }
        _downloadState.value = ApkDownloadState.Downloading(
            progressPercent = pct,
            downloadedMb = doneMb,
            totalMb = totalMb,
            isPaused = isPaused,
            statusMessage = message
        )
    }

    private fun describePauseReason(reason: Int): String {
        return when (reason) {
            DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "Terjeda: Menunggu sambungan internet..."
            DownloadManager.PAUSED_WAITING_TO_RETRY -> "Terjeda: Cuba menyambung semula..."
            DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "Terjeda: Menunggu sambungan Wi-Fi..."
            else -> "Muat turun terjeda sementara..."
        }
    }

    private fun describeFailureReason(reason: Int): String {
        return when (reason) {
            DownloadManager.ERROR_INSUFFICIENT_SPACE ->
                "Ruang storan telefon tidak mencukupi untuk memuat turun kemas kini."
            DownloadManager.ERROR_HTTP_DATA_ERROR ->
                "Ralat data rangkaian semasa memuat turun. Sila cuba semula."
            DownloadManager.ERROR_TOO_MANY_REDIRECTS ->
                "Pautan muat turun terlalu banyak lencongan. Sila cuba semula nanti."
            DownloadManager.ERROR_CANNOT_RESUME ->
                "Muat turun terputus dan tidak dapat disambung. Sila cuba muat turun semula."
            DownloadManager.ERROR_FILE_ERROR ->
                "Ralat menulis fail APK ke storan telefon."
            else ->
                "Muat turun gagal (kod $reason). Sila semak sambungan internet anda."
        }
    }

    private fun saveDownloadMetadata(
        context: Context,
        downloadId: Long,
        apkPath: String,
        targetVersion: String,
        fileName: String,
        pendingAutoInstall: Boolean
    ) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_ACTIVE_DOWNLOAD_ID, downloadId)
            .putString(KEY_TARGET_APK_PATH, apkPath)
            .putString(KEY_TARGET_VERSION, targetVersion)
            .putString(KEY_APK_FILE_NAME, fileName)
            .putBoolean(KEY_PENDING_AUTO_INSTALL, pendingAutoInstall)
            .apply()
    }

    private fun clearDownloadMetadata(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ACTIVE_DOWNLOAD_ID)
            .remove(KEY_TARGET_APK_PATH)
            .remove(KEY_TARGET_VERSION)
            .remove(KEY_APK_FILE_NAME)
            .remove(KEY_PENDING_AUTO_INSTALL)
            .apply()
    }

    private fun getSavedDownloadId(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_ACTIVE_DOWNLOAD_ID, -1L)
    }

    private fun getSavedApkPath(context: Context): String? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TARGET_APK_PATH, null)
    }

    private fun getSavedTargetVersion(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TARGET_VERSION, null).orEmpty()
    }

    private fun isPendingAutoInstall(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PENDING_AUTO_INSTALL, false)
    }

    private fun setPendingAutoInstall(context: Context, pending: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PENDING_AUTO_INSTALL, pending)
            .apply()
    }

    private fun getLastLaunchedId(context: Context): Long {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_LAUNCHED_ID, -1L)
    }

    private fun setLastLaunchedId(context: Context, downloadId: Long) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_LAUNCHED_ID, downloadId)
            .apply()
    }

    private fun clearLastLaunchedId(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_LAST_LAUNCHED_ID)
            .apply()
    }
}
