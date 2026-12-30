package com.gabink.screentime

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lightweight HTTP client (Android stdlib) to talk to the local Mini Server
 * ScreenTime Parent Control API.
 */
object RemoteControlClient {

    data class InstalledAppItem(
        val packageName: String,
        val appLabel: String,
        val isSystem: Boolean
    )

    data class PairResponse(
        val deviceId: String,
        val deviceToken: String,
        val policyVersion: Int,
        val lockedPackages: Set<String>
    )

    data class RemoteCommand(
        val id: Long,
        val type: String,
        val payload: JSONObject
    )

    data class SyncResponse(
        val policyVersion: Int,
        val lockedPackages: Set<String>,
        val commands: List<RemoteCommand>,
        val dailyLimitReached: Boolean = false,
        val narratorMode: String = "name",
        val narratorVersion: String = "",
        val narratorReady: Boolean = false
    )

    class UnauthorizedException(message: String) : IOException(message)

    fun pairDevice(
        serverUrl: String,
        code: String,
        deviceId: String,
        deviceName: String,
        childName: String,
        androidVersion: String,
        appVersion: String
    ): PairResponse {
        val base = AppLockPolicy.normalizeServerUrl(serverUrl)
        val body = JSONObject().apply {
            put("code", code.trim())
            put("device_id", deviceId)
            put("device_name", deviceName)
            put("child_name", childName)
            put("android_version", androidVersion)
            put("app_version", appVersion)
        }
        val json = postJson("$base/api/device/pair", body, token = null, readTimeoutMs = 15_000)
        return PairResponse(
            deviceId = json.optString("device_id", deviceId),
            deviceToken = json.getString("device_token"),
            policyVersion = json.optInt("policy_version", 1),
            lockedPackages = jsonArrayToSet(json.optJSONArray("locked_packages"))
        )
    }

    fun sync(
        serverUrl: String,
        token: String,
        heartbeat: JSONObject,
        waitSeconds: Int
    ): SyncResponse {
        val base = AppLockPolicy.normalizeServerUrl(serverUrl)
        val url = "$base/api/device/sync?wait=$waitSeconds"
        val readTimeout = (waitSeconds + 15) * 1000
        val json = postJson(url, heartbeat, token = token, readTimeoutMs = readTimeout)

        val commands = mutableListOf<RemoteCommand>()
        val cmdsArr = json.optJSONArray("commands")
        if (cmdsArr != null) {
            for (i in 0 until cmdsArr.length()) {
                val obj = cmdsArr.optJSONObject(i) ?: continue
                commands.add(
                    RemoteCommand(
                        id = obj.optLong("id", 0L),
                        type = obj.optString("type", ""),
                        payload = obj.optJSONObject("payload") ?: JSONObject()
                    )
                )
            }
        }

        return SyncResponse(
            policyVersion = json.optInt("policy_version", 0),
            lockedPackages = jsonArrayToSet(json.optJSONArray("locked_packages")),
            commands = commands,
            dailyLimitReached = json.optBoolean("daily_limit_reached", false),
            narratorMode = json.optString("narrator_mode", "name"),
            narratorVersion = json.optString("narrator_version", ""),
            narratorReady = json.optBoolean("narrator_ready", false)
        )
    }

    fun downloadNarrationAudio(
        serverUrl: String,
        token: String,
        kind: String,
        minutes: Int
    ): ByteArray? {
        val base = AppLockPolicy.normalizeServerUrl(serverUrl)
        val url = "$base/api/device/narration?kind=$kind&minutes=$minutes"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 95_000
            setRequestProperty("Accept", "audio/mpeg")
            if (token.isNotBlank()) {
                setRequestProperty("X-Device-Token", token)
            }
        }
        return try {
            if (conn.responseCode in 200..299) {
                conn.inputStream.use { it.readBytes() }.takeIf { it.isNotEmpty() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    fun uploadInstalledApps(
        serverUrl: String,
        token: String,
        apps: List<InstalledAppItem>
    ) {
        val base = AppLockPolicy.normalizeServerUrl(serverUrl)
        val arr = JSONArray()
        for (app in apps) {
            arr.put(
                JSONObject().apply {
                    put("package_name", app.packageName)
                    put("app_label", app.appLabel)
                    put("is_system", app.isSystem)
                }
            )
        }
        val body = JSONObject().put("apps", arr)
        postJson("$base/api/device/apps", body, token = token, readTimeoutMs = 15_000)
    }

    fun ackCommand(
        serverUrl: String,
        token: String,
        commandId: Long,
        status: String,
        message: String
    ) {
        val base = AppLockPolicy.normalizeServerUrl(serverUrl)
        val body = JSONObject().apply {
            put("status", status)
            put("message", message)
        }
        postJson("$base/api/device/commands/$commandId/ack", body, token = token, readTimeoutMs = 10_000)
    }

    fun collectLaunchableApps(context: Context): List<InstalledAppItem> {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        @Suppress("DEPRECATION")
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                launcherIntent,
                PackageManager.ResolveInfoFlags.of(0L)
            )
        } else {
            pm.queryIntentActivities(launcherIntent, 0)
        }

        val seen = linkedMapOf<String, InstalledAppItem>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == context.packageName) continue
            if (seen.containsKey(pkg)) continue
            val label = info.loadLabel(pm)?.toString()?.trim().takeIf { !it.isNullOrEmpty() } ?: pkg
            val flags = info.activityInfo?.applicationInfo?.flags ?: 0
            val isSystem = (flags and ApplicationInfo.FLAG_SYSTEM) != 0
            seen[pkg] = InstalledAppItem(packageName = pkg, appLabel = label, isSystem = isSystem)
        }
        return seen.values.sortedBy { it.appLabel.lowercase() }
    }

    private fun postJson(
        url: String,
        body: JSONObject,
        token: String?,
        readTimeoutMs: Int
    ): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            if (!token.isNullOrBlank()) {
                setRequestProperty("X-Device-Token", token)
            }
        }

        try {
            val payloadBytes = body.toString().toByteArray(Charsets.UTF_8)
            conn.outputStream.use { it.write(payloadBytes) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = if (text.isNotBlank()) {
                try {
                    JSONObject(text)
                } catch (_: Exception) {
                    JSONObject()
                }
            } else {
                JSONObject()
            }

            if (code == 401) {
                throw UnauthorizedException(json.optString("error", "Perangkat tidak terotorisasi."))
            }
            if (code !in 200..299) {
                val err = json.optString("error", "Server mengembalikan HTTP $code")
                throw IOException(err)
            }
            return json
        } finally {
            conn.disconnect()
        }
    }

    private fun jsonArrayToSet(arr: JSONArray?): Set<String> {
        if (arr == null) return emptySet()
        val out = mutableSetOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.optString(i, "").trim()
            if (item.isNotEmpty()) out.add(item)
        }
        return out
    }
}
