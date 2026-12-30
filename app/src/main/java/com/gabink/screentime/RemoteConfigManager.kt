package com.gabink.screentime

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class RemoteConnectionState(
    val isPaired: Boolean = false,
    val isConnected: Boolean = false,
    val serverUrl: String = RemoteConfigManager.DEFAULT_SERVER_URL,
    val lastSyncEpochMs: Long = 0L,
    val lastError: String = ""
)

/**
 * Persists pairing credentials (server URL, unique device ID, auth token)
 * and publishes live remote-control connection state for the UI.
 */
object RemoteConfigManager {

    const val DEFAULT_SERVER_URL = "http://192.168.1.26:8099"

    private const val PREFS_NAME = "screentime_remote_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_DEVICE_TOKEN = "device_token"
    private const val KEY_DAILY_LIMIT_REACHED = "daily_limit_reached"
    private const val KEY_NARRATOR_MODE = "narrator_mode"
    private const val KEY_NARRATOR_VERSION = "narrator_version"
    private const val KEY_NARRATOR_READY = "narrator_ready"

    private val _connectionState = MutableStateFlow(RemoteConnectionState())
    val connectionState: StateFlow<RemoteConnectionState> = _connectionState.asStateFlow()

    fun getOrCreateDeviceId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun getServerUrl(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL)
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_SERVER_URL
    }

    fun getDeviceToken(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_DEVICE_TOKEN, "").orEmpty()
    }

    fun isPaired(context: Context): Boolean {
        return getDeviceToken(context).isNotBlank() && getServerUrl(context).isNotBlank()
    }

    fun refreshState(context: Context) {
        val paired = isPaired(context)
        val url = getServerUrl(context)
        val current = _connectionState.value
        _connectionState.value = current.copy(
            isPaired = paired,
            isConnected = if (paired) current.isConnected else false,
            serverUrl = url
        )
    }

    fun savePairing(context: Context, serverUrl: String, deviceToken: String) {
        val cleanUrl = AppLockPolicy.normalizeServerUrl(serverUrl)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_SERVER_URL, cleanUrl)
            .putString(KEY_DEVICE_TOKEN, deviceToken.trim())
            .apply()
        _connectionState.value = RemoteConnectionState(
            isPaired = true,
            isConnected = true,
            serverUrl = cleanUrl,
            lastSyncEpochMs = System.currentTimeMillis(),
            lastError = ""
        )
    }

    fun clearPairing(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastUrl = getServerUrl(context)
        prefs.edit().remove(KEY_DEVICE_TOKEN).apply()
        _connectionState.value = RemoteConnectionState(
            isPaired = false,
            isConnected = false,
            serverUrl = lastUrl,
            lastSyncEpochMs = 0L,
            lastError = ""
        )
    }

    fun markConnected(context: Context) {
        _connectionState.value = _connectionState.value.copy(
            isPaired = isPaired(context),
            isConnected = true,
            serverUrl = getServerUrl(context),
            lastSyncEpochMs = System.currentTimeMillis(),
            lastError = ""
        )
    }

    fun isDailyLimitReached(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_DAILY_LIMIT_REACHED, false)
    }

    fun setDailyLimitReached(context: Context, reached: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_DAILY_LIMIT_REACHED, reached).apply()
    }

    fun getNarratorMode(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_NARRATOR_MODE, "name").orEmpty()
        return if (raw == "none") "none" else "name"
    }

    fun getNarratorVersion(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_NARRATOR_VERSION, "").orEmpty()
    }

    fun isNarratorReady(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_NARRATOR_READY, false)
    }

    fun saveNarratorConfig(context: Context, mode: String, version: String, ready: Boolean) {
        val cleanMode = if (mode == "none") "none" else "name"
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_NARRATOR_MODE, cleanMode)
            .putString(KEY_NARRATOR_VERSION, version)
            .putBoolean(KEY_NARRATOR_READY, ready)
            .apply()
    }

    fun resolveNarratorName(context: Context, rawName: String?): String? {
        if (getNarratorMode(context) == "none") return null
        return rawName?.trim()?.takeIf { it.isNotEmpty() } ?: "Rara"
    }

    fun markError(context: Context, message: String) {
        _connectionState.value = _connectionState.value.copy(
            isPaired = isPaired(context),
            isConnected = false,
            serverUrl = getServerUrl(context),
            lastError = message
        )
    }
}
