package com.gabink.screentime

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for newer versions, downloads the APK in-app
 * (via the paired mini server proxy when available or directly from GitHub),
 * and launches the Android package installer via FileProvider.
 *
 * Owner's decision (2026-12-31): Repo bersifat private sehingga akses langsung ke
 * GitHub API dari perangkat mengembalikan HTTP 404. Cek & download lewat mini server
 * terlebih dahulu jika perangkat sudah paired, lalu fallback ke GitHub API langsung,
 * dan jangan pernah menganggap HTTP 404 sebagai "sudah versi terbaru".
 */
object GitHubUpdater {

    private const val REPO_OWNER = "gabink19"
    private const val REPO_NAME = "screentime-monitoring"
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    private const val RELEASES_LIST_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=1"
    const val RELEASES_PAGE_FALLBACK =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases"

    data class ReleaseInfo(
        val versionName: String,
        val releaseNotes: String,
        val releasePageUrl: String,
        val apkDownloadUrl: String = "",
        val apkName: String = "",
        val apkSizeBytes: Long = 0L,
        val canDownloadViaServer: Boolean = false
    ) {
        val canDownloadInApp: Boolean
            get() = canDownloadViaServer || apkDownloadUrl.isNotBlank()
    }

    sealed class CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Error(val message: String, val releasePageUrl: String = RELEASES_PAGE_FALLBACK) : CheckResult()
    }

    suspend fun checkForUpdate(context: Context, currentVersion: String): CheckResult =
        withContext(Dispatchers.IO) {
            if (RemoteConfigManager.isPaired(context)) {
                val serverUrl = RemoteConfigManager.getServerUrl(context)
                val token = RemoteConfigManager.getDeviceToken(context)
                val viaServer = checkViaParentServer(serverUrl, token, currentVersion)
                if (viaServer != null) {
                    return@withContext viaServer
                }
            }
            checkDirectlyOnGitHub(currentVersion)
        }

    suspend fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updatesDir, "update.apk")
        if (apkFile.exists()) apkFile.delete()

        // Try parent server proxy first when paired and server reports APK ready.
        if (release.canDownloadViaServer && RemoteConfigManager.isPaired(context)) {
            val base = AppLockPolicy.normalizeServerUrl(RemoteConfigManager.getServerUrl(context))
            val token = RemoteConfigManager.getDeviceToken(context)
            val serverResult = downloadToFile(
                url = "$base/api/device/latest-release/apk",
                deviceToken = token,
                expectedSize = release.apkSizeBytes,
                targetFile = apkFile,
                onProgress = onProgress
            )
            if (serverResult.isSuccess) {
                return@withContext serverResult
            }
        }

        if (release.apkDownloadUrl.isNotBlank()) {
            return@withContext downloadToFile(
                url = release.apkDownloadUrl,
                deviceToken = null,
                expectedSize = release.apkSizeBytes,
                targetFile = apkFile,
                onProgress = onProgress
            )
        }

        Result.failure(IllegalStateException("URL download APK tidak tersedia."))
    }

    fun createInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun downloadToFile(
        url: String,
        deviceToken: String?,
        expectedSize: Long,
        targetFile: File,
        onProgress: (Int) -> Unit
    ): Result<File> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 120_000
                setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream")
                setRequestProperty("User-Agent", "ScreenTimeMonitoring-Android")
                if (!deviceToken.isNullOrBlank()) {
                    setRequestProperty("X-Device-Token", deviceToken)
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                if (targetFile.exists()) targetFile.delete()
                return Result.failure(IllegalStateException("Gagal mengunduh APK (HTTP $code)."))
            }

            val contentLength = conn.contentLengthLong.takeIf { it > 0 } ?: expectedSize
            var downloaded = 0L
            var lastPercent = -1

            conn.inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (contentLength > 0) {
                            val percent = ((downloaded * 100L) / contentLength).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (targetFile.length() == 0L) {
                targetFile.delete()
                return Result.failure(IllegalStateException("File APK yang diunduh kosong."))
            }
            onProgress(100)
            Result.success(targetFile)
        } catch (e: Exception) {
            if (targetFile.exists()) targetFile.delete()
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun checkViaParentServer(
        serverUrl: String,
        token: String,
        currentVersion: String
    ): CheckResult? {
        val base = AppLockPolicy.normalizeServerUrl(serverUrl)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$base/api/device/latest-release").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/json")
                if (token.isNotBlank()) {
                    setRequestProperty("X-Device-Token", token)
                }
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            if (!json.optBoolean("ok", false)) {
                return null
            }
            parseReleaseJson(json, currentVersion, fromServer = true)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun checkDirectlyOnGitHub(currentVersion: String): CheckResult {
        return try {
            val (code, body) = httpGet(LATEST_RELEASE_URL)
            val json: JSONObject = when {
                code in 200..299 && body != null -> JSONObject(body)
                code == 404 -> {
                    val (listCode, listBody) = httpGet(RELEASES_LIST_URL)
                    if (listCode in 200..299 && listBody != null) {
                        val arr = JSONArray(listBody)
                        if (arr.length() == 0) {
                            return CheckResult.Error(
                                "Belum ada rilis di GitHub. Cek lewat halaman rilis di browser."
                            )
                        }
                        arr.getJSONObject(0)
                    } else if (listCode == 404) {
                        return CheckResult.Error(
                            "Tidak bisa membaca rilis GitHub (HTTP 404). " +
                                "Repo mungkin bersifat private; buka halaman rilis di browser atau atur GITHUB_TOKEN di mini server."
                        )
                    } else {
                        return CheckResult.Error("Gagal mengecek update (HTTP $listCode).")
                    }
                }
                else -> return CheckResult.Error("Gagal mengecek update (HTTP $code).")
            }
            parseReleaseJson(json, currentVersion, fromServer = false)
        } catch (e: Exception) {
            CheckResult.Error("Gagal terhubung ke GitHub: ${e.localizedMessage ?: "error jaringan"}")
        }
    }

    private fun parseReleaseJson(
        json: JSONObject,
        currentVersion: String,
        fromServer: Boolean
    ): CheckResult {
        val tagName = json.optString("tag_name", "").trim()
        if (tagName.isBlank()) {
            return CheckResult.Error("Tag rilis GitHub tidak ditemukan.")
        }
        if (!AppVersionComparator.isNewerVersion(tagName, currentVersion)) {
            return CheckResult.UpToDate(currentVersion)
        }
        val htmlUrl = json.optString("html_url", "").ifBlank { RELEASES_PAGE_FALLBACK }
        val notes = json.optString("release_notes", "")
            .ifBlank { json.optString("body", "") }
            .ifBlank { "Pembaruan aplikasi tersedia." }

        var apkUrl = json.optString("apk_download_url", "").trim()
        var apkName = json.optString("apk_name", "").trim()
        var apkSize = json.optLong("apk_size", 0L)
        val canDownloadViaServer = fromServer && json.optBoolean("apk_ready", false)

        if (!fromServer && apkUrl.isBlank()) {
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                var fallbackUrl = ""
                var fallbackName = ""
                var fallbackSize = 0L
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (!name.lowercase().endsWith(".apk")) continue
                    val url = asset.optString("browser_download_url", "")
                    val size = asset.optLong("size", 0L)
                    if (fallbackUrl.isBlank()) {
                        fallbackUrl = url
                        fallbackName = name
                        fallbackSize = size
                    }
                    if (name.lowercase().contains("release")) {
                        apkUrl = url
                        apkName = name
                        apkSize = size
                        break
                    }
                }
                if (apkUrl.isBlank()) {
                    apkUrl = fallbackUrl
                    apkName = fallbackName
                    apkSize = fallbackSize
                }
            }
        }

        return CheckResult.UpdateAvailable(
            ReleaseInfo(
                versionName = AppVersionComparator.normalize(tagName),
                releaseNotes = notes,
                releasePageUrl = htmlUrl,
                apkDownloadUrl = apkUrl,
                apkName = apkName,
                apkSizeBytes = apkSize,
                canDownloadViaServer = canDownloadViaServer
            )
        )
    }

    private fun httpGet(url: String): Pair<Int, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "ScreenTimeMonitoring-Android")
            }
            val code = conn.responseCode
            val body = if (code in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
            code to body
        } finally {
            conn?.disconnect()
        }
    }
}
