package com.gabink.screentime

import android.content.Context
import java.io.File

/**
 * Local MP3 cache for GetRun Gemini TTS narration clips served by the Mini Server.
 * Clips are keyed by narrator version, mode ("name"/"none"), kind, and duration.
 */
object NarrationCache {

    private const val DIR_NAME = "narration"

    private fun cacheDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun clipFile(context: Context, kind: String, minutes: Int): File {
        val version = RemoteConfigManager.getNarratorVersion(context).ifBlank { "default" }
        val mode = RemoteConfigManager.getNarratorMode(context)
        val safeMinutes = if (kind == "start") minutes.coerceIn(1, 1440) else minutes.coerceAtLeast(1)
        val safeName = "${version}_${mode}_${kind}_${safeMinutes}.mp3"
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(cacheDir(context), safeName)
    }

    fun getCachedClip(context: Context, kind: String, minutes: Int): File? {
        val file = clipFile(context, kind, minutes)
        return file.takeIf { it.exists() && it.length() > 0L }
    }

    fun fetchAndCacheClip(context: Context, kind: String, minutes: Int): File? {
        if (!RemoteConfigManager.isPaired(context) || !RemoteConfigManager.isNarratorReady(context)) {
            return null
        }
        val existing = getCachedClip(context, kind, minutes)
        if (existing != null) return existing

        val serverUrl = RemoteConfigManager.getServerUrl(context)
        val token = RemoteConfigManager.getDeviceToken(context)
        val bytes = RemoteControlClient.downloadNarrationAudio(serverUrl, token, kind, minutes)
            ?: return null

        val target = clipFile(context, kind, minutes)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        return try {
            tmp.writeBytes(bytes)
            if (tmp.renameTo(target)) target else {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
                target
            }
        } catch (_: Exception) {
            tmp.delete()
            null
        }
    }

    fun prefetchCommonClips(context: Context) {
        if (!RemoteConfigManager.isPaired(context) || !RemoteConfigManager.isNarratorReady(context)) {
            return
        }
        val targets = listOf(
            "start" to TimerUiState.AUTO_START_MINUTES,
            "start" to 10,
            "start" to 20,
            "start" to 30,
            "start" to 40,
            "start" to 50,
            "start" to 60,
            "five_minutes" to 5,
            "time_up" to 1
        )
        for ((kind, minutes) in targets) {
            fetchAndCacheClip(context, kind, minutes)
        }
    }
}
