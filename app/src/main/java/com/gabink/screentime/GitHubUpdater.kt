package com.gabink.screentime

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for newer APK versions, downloads the APK,
 * and verifies its signing certificate before installation.
 */
object GitHubUpdater {

    private const val REPO_OWNER = "gabink19"
    private const val REPO_NAME = "screentime-monitoring"
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    data class ReleaseInfo(
        val versionName: String,
        val releaseNotes: String,
        val apkDownloadUrl: String,
        val apkFileName: String
    )

    sealed class CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    suspend fun checkForUpdate(currentVersion: String): CheckResult = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "ScreenTimeMonitoring-Android")
            }

            val code = conn.responseCode
            if (code == 404) {
                return@withContext CheckResult.UpToDate(currentVersion)
            }
            if (code !in 200..299) {
                return@withContext CheckResult.Error("Gagal mengecek update (HTTP $code).")
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "")
            if (tagName.isBlank()) {
                return@withContext CheckResult.Error("Tag rilis GitHub tidak ditemukan.")
            }

            if (!AppVersionComparator.isNewerVersion(tagName, currentVersion)) {
                return@withContext CheckResult.UpToDate(currentVersion)
            }

            val assets = json.optJSONArray("assets")
            var apkUrl = ""
            var apkName = ""
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url", "")
                        apkName = name
                        break
                    }
                }
            }

            if (apkUrl.isBlank()) {
                return@withContext CheckResult.Error("File APK tidak ditemukan pada rilis GitHub terbaru.")
            }

            CheckResult.UpdateAvailable(
                ReleaseInfo(
                    versionName = AppVersionComparator.normalize(tagName),
                    releaseNotes = json.optString("body", "").ifBlank { "Pembaruan aplikasi tersedia." },
                    apkDownloadUrl = apkUrl,
                    apkFileName = apkName
                )
            )
        } catch (e: Exception) {
            CheckResult.Error("Gagal terhubung ke GitHub: ${e.localizedMessage ?: "error jaringan"}")
        }
    }

    suspend fun downloadAndVerifyApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val updateDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val targetFile = File(updateDir, "screentime-update.apk")
            if (targetFile.exists()) targetFile.delete()

            val conn = (URL(release.apkDownloadUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "ScreenTimeMonitoring-Android")
            }

            if (conn.responseCode !in 200..299) {
                return@withContext Result.failure(
                    IllegalStateException("Gagal mengunduh APK (HTTP ${conn.responseCode}).")
                )
            }

            val totalBytes = conn.contentLengthLong
            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            withContext(Dispatchers.Main) { onProgress(pct) }
                        }
                    }
                }
            }

            val verification = ApkSignatureVerifier.verifyDownloadedApk(context, targetFile)
            if (!verification.isValid) {
                targetFile.delete()
                return@withContext Result.failure(SecurityException(verification.reason))
            }

            Result.success(targetFile)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
