package com.muzrc.keluargamy360.service

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.muzrc.keluargamy360.util.ApkUpdateInstaller

/**
 * Penerima statik bagi siaran DOWNLOAD_COMPLETE supaya kemas kini APK
 * tetap disahkan dan sedia dipasang walaupun skrin dimatikan atau proses
 * aplikasi telah dihentikan oleh sistem Android semasa muat turun berjalan.
 */
class ApkDownloadCompleteReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
        val completedId = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
        if (completedId == -1L) return

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        ApkUpdateInstaller.handleDownloadCompleteBroadcast(
            context = appContext,
            completedId = completedId,
            onFinished = {
                try {
                    pendingResult.finish()
                } catch (_: Exception) {
                }
            }
        )
    }
}
