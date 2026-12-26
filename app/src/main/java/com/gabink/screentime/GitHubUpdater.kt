package com.gabink.screentime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for newer versions and provides the official
 * release page URL so parents can review and download updates via browser.
 */
object GitHubUpdater {

    private const val REPO_OWNER = "gabink19"
    private const val REPO_NAME = "screentime-monitoring"
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"
    private const val RELEASES_PAGE_FALLBACK =
        "https://github.com/$REPO_OWNER/$REPO_NAME/releases"

    data class ReleaseInfo(
        val versionName: String,
        val releaseNotes: String,
        val releasePageUrl: String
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

            val htmlUrl = json.optString("html_url", "").ifBlank { RELEASES_PAGE_FALLBACK }

            CheckResult.UpdateAvailable(
                ReleaseInfo(
                    versionName = AppVersionComparator.normalize(tagName),
                    releaseNotes = json.optString("body", "").ifBlank { "Pembaruan aplikasi tersedia." },
                    releasePageUrl = htmlUrl
                )
            )
        } catch (e: Exception) {
            CheckResult.Error("Gagal terhubung ke GitHub: ${e.localizedMessage ?: "error jaringan"}")
        }
    }
}
