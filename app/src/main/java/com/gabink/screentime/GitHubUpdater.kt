package com.gabink.screentime

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for newer versions and provides the official
 * release page URL so parents can review and download updates via browser.
 *
 * Owner's decision (2026-12-31): Repo bersifat private sehingga akses langsung ke
 * GitHub API dari perangkat mengembalikan HTTP 404. Cek lewat mini server terlebih
 * dahulu jika perangkat sudah paired, lalu fallback ke GitHub API langsung, dan
 * jangan pernah menganggap HTTP 404 sebagai "sudah versi terbaru".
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
        val releasePageUrl: String
    )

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
            parseReleaseJson(json, currentVersion)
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
            parseReleaseJson(json, currentVersion)
        } catch (e: Exception) {
            CheckResult.Error("Gagal terhubung ke GitHub: ${e.localizedMessage ?: "error jaringan"}")
        }
    }

    private fun parseReleaseJson(json: JSONObject, currentVersion: String): CheckResult {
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
        return CheckResult.UpdateAvailable(
            ReleaseInfo(
                versionName = AppVersionComparator.normalize(tagName),
                releaseNotes = notes,
                releasePageUrl = htmlUrl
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
