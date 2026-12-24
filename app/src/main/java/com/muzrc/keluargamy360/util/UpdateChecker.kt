package com.muzrc.keluargamy360.util

data class AppUpdateInfo(
    val latestVersion: String,
    val versionCode: Int,
    val releaseNotes: String,
    val downloadUrl: String,
    val apkFileName: String = ""
)

/**
 * Pembungkus ringkas yang mewakilkan semakan kemas kini kepada AppUpdateHelper
 * supaya semakan automatik & semakan manual menggunakan satu enjin yang sama.
 */
object UpdateChecker {

    suspend fun checkForUpdate(): AppUpdateInfo? {
        return when (val result = AppUpdateHelper.checkForUpdates()) {
            is AppUpdateResult.UpdateAvailable -> AppUpdateInfo(
                latestVersion = result.latestVersion,
                versionCode = result.versionCode,
                releaseNotes = result.releaseNotes,
                downloadUrl = result.downloadUrl,
                apkFileName = result.apkFileName
            )
            else -> null
        }
    }
}
