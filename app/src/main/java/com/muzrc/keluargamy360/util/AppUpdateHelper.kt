package com.muzrc.keluargamy360.util

import com.muzrc.keluargamy360.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

sealed class AppUpdateResult {
    data class UpToDate(val currentVersion: String) : AppUpdateResult()
    data class UpdateAvailable(
        val currentVersion: String,
        val latestVersion: String,
        val releaseNotes: String,
        val apkFileName: String,
        val downloadUrl: String,
        val versionCode: Int = 0
    ) : AppUpdateResult()
    data class Error(val message: String) : AppUpdateResult()
}

object AppUpdateHelper {

    private const val VERSION_JSON_URL =
        "https://raw.githubusercontent.com/MuzRC/KeluargaMY-360/main/version.json"

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/MuzRC/KeluargaMY-360/releases/latest"

    private data class ApkAsset(
        val name: String,
        val url: String,
        val updatedAt: String
    )

    /**
     * Menyemak kemas kini dengan keutamaan kepada version.json (pantas & bebas had kadar API),
     * dan menggunakan GitHub Releases API secara automatik sebagai sandaran.
     */
    suspend fun checkForUpdates(): AppUpdateResult = withContext(Dispatchers.IO) {
        val currentVersion = BuildConfig.VERSION_NAME.removePrefix("v").removePrefix("V").trim()
        val currentCode = BuildConfig.VERSION_CODE

        // 1. Sumber utama: version.json (dijana automatik oleh GitHub Actions)
        val jsonResult = checkViaVersionJson(currentVersion, currentCode)
        if (jsonResult != null) {
            return@withContext jsonResult
        }

        // 2. Sumber sandaran: GitHub Releases API
        checkViaGithubReleaseApi(currentVersion)
    }

    private fun checkViaVersionJson(currentVersion: String, currentCode: Int): AppUpdateResult? {
        var connection: HttpURLConnection? = null
        return try {
            val cacheBuster = System.currentTimeMillis()
            val url = URL("$VERSION_JSON_URL?t=$cacheBuster")
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 7000
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "KeluargaMY360-Android")
            }

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return null
            }

            val responseText = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(responseText)

            val remoteVersion = json.optString("latestVersion", "")
                .removePrefix("v")
                .removePrefix("V")
                .trim()
            val remoteCode = json.optInt("versionCode", 0)
            val downloadUrl = json.optString("downloadUrl", "").trim()
            val rawNotes = json.optString("releaseNotes", "")

            if (remoteVersion.isBlank() || downloadUrl.isBlank()) {
                return null
            }

            val hasNewerBuild = (remoteCode > 0 && remoteCode > currentCode) ||
                isNewerVersion(remoteVersion, currentVersion)

            if (hasNewerBuild) {
                val apkFileName = extractApkFileName(downloadUrl, remoteVersion)
                AppUpdateResult.UpdateAvailable(
                    currentVersion = currentVersion,
                    latestVersion = remoteVersion,
                    releaseNotes = formatReleaseNotes(rawNotes),
                    apkFileName = apkFileName,
                    downloadUrl = downloadUrl,
                    versionCode = remoteCode
                )
            } else {
                AppUpdateResult.UpToDate(currentVersion = currentVersion)
            }
        } catch (_: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun checkViaGithubReleaseApi(currentVersion: String): AppUpdateResult {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(LATEST_RELEASE_API)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "KeluargaMY360-Android")
            }

            val code = connection.responseCode
            if (code == 404) {
                return AppUpdateResult.Error(
                    "Tiada Release dijumpai. Pastikan repositori GitHub bertetapan Public dan mempunyai Release."
                )
            }
            if (code != HttpURLConnection.HTTP_OK) {
                return AppUpdateResult.Error(
                    "Pelayan GitHub memulangkan ralat HTTP $code."
                )
            }

            val responseText = connection.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(responseText)

            val rawTag = json.optString("tag_name", "").trim()
            val cleanRemoteVersion = rawTag.removePrefix("v").removePrefix("V").trim()

            if (cleanRemoteVersion.isBlank()) {
                return AppUpdateResult.Error("Format versi pada GitHub Release tidak sah.")
            }

            val htmlUrl = json.optString(
                "html_url",
                "https://github.com/MuzRC/KeluargaMY-360/releases/latest"
            )
            val bodyNotes = formatReleaseNotes(json.optString("body", ""))

            val apkCandidates = mutableListOf<ApkAsset>()
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val assetName = asset.optString("name", "").trim()
                    val downloadUrl = asset.optString("browser_download_url", "").trim()
                    val updatedAt = asset.optString("updated_at", asset.optString("created_at", ""))
                    if (assetName.endsWith(".apk", ignoreCase = true) && downloadUrl.isNotBlank()) {
                        apkCandidates.add(
                            ApkAsset(name = assetName, url = downloadUrl, updatedAt = updatedAt)
                        )
                    }
                }
            }

            val selectedApk = selectSingleLatestApk(apkCandidates)

            if (isNewerVersion(cleanRemoteVersion, currentVersion)) {
                AppUpdateResult.UpdateAvailable(
                    currentVersion = currentVersion,
                    latestVersion = cleanRemoteVersion,
                    releaseNotes = bodyNotes,
                    apkFileName = selectedApk?.name ?: "KeluargaMY360-v$cleanRemoteVersion.apk",
                    downloadUrl = selectedApk?.url ?: htmlUrl,
                    versionCode = 0
                )
            } else {
                AppUpdateResult.UpToDate(currentVersion = currentVersion)
            }
        } catch (_: Exception) {
            AppUpdateResult.Error("Gagal menyemak kemas kini. Pastikan sambungan internet aktif.")
        } finally {
            connection?.disconnect()
        }
    }

    private fun extractApkFileName(downloadUrl: String, version: String): String {
        val lastSegment = downloadUrl.substringAfterLast('/').substringBefore('?').trim()
        return if (lastSegment.endsWith(".apk", ignoreCase = true)) {
            lastSegment
        } else {
            "KeluargaMY360-v$version-signed.apk"
        }
    }

    /**
     * Membersihkan format Markdown mentah (###, **, `, -) daripada nota keluaran GitHub
     * supaya dipaparkan kemas di dalam dialog aplikasi.
     */
    private fun formatReleaseNotes(rawBody: String): String {
        val fallback = "Penambahbaikan prestasi, kestabilan GPS, dan keselamatan keluarga."
        if (rawBody.isBlank()) return fallback

        val normalized = rawBody
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .trim()

        val cleanedLines = mutableListOf<String>()
        var previousBlank = false

        for (rawLine in normalized.lines()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```")) continue

            if (trimmed.isEmpty()) {
                if (!previousBlank && cleanedLines.isNotEmpty()) {
                    cleanedLines.add("")
                    previousBlank = true
                }
                continue
            }

            val cleaned = trimmed
                .replace(Regex("^#{1,6}\\s*"), "")
                .replace(Regex("^[-*]\\s+"), "• ")
                .replace("**", "")
                .replace("__", "")
                .replace("`", "")
                .trim()

            if (cleaned.isNotEmpty()) {
                cleanedLines.add(cleaned)
                previousBlank = false
            }
        }

        while (cleanedLines.isNotEmpty() && cleanedLines.last().isEmpty()) {
            cleanedLines.removeAt(cleanedLines.lastIndex)
        }

        return cleanedLines.joinToString("\n").ifBlank { fallback }
    }

    /**
     * Memilih HANYA SATU fail .apk terkini:
     * 1. Utamakan APK release rasmi (bukan debug / unsigned).
     * 2. Susun mengikut masa kemas kini paling baharu (updated_at descending) dan ambil 1 sahaja.
     */
    private fun selectSingleLatestApk(candidates: List<ApkAsset>): ApkAsset? {
        if (candidates.isEmpty()) return null
        val signedReleaseApks = candidates.filter {
            !it.name.contains("debug", ignoreCase = true) &&
                !it.name.contains("unsigned", ignoreCase = true)
        }
        val pool = signedReleaseApks.ifEmpty { candidates }
        return pool.sortedByDescending { it.updatedAt }.firstOrNull()
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val remoteParts = remote.substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val localParts = local.substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(remoteParts.size, localParts.size)

        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val l = localParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }
}
