package com.gabink.screentime

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Foreground service maintaining:
 * 1) A low-overhead long-poll connection to the parent Mini Server (<1s remote commands).
 * 2) A UsageStats foreground monitor (~700ms while screen is on) to block locked apps.
 */
class RemoteControlService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var syncJob: Job? = null
    private var appLockMonitorJob: Job? = null
    private var handledUnlockForCurrentScreenOn = false

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    handledUnlockForCurrentScreenOn = false
                    val state = TimerStateHolder.state.value
                    if (state.isRunning &&
                        !state.isFinishing &&
                        state.remainingMillis > TimerMilestoneTracker.FIVE_MINUTES_MS
                    ) {
                        val pauseIntent = Intent(this@RemoteControlService, ScreenTimeService::class.java).apply {
                            action = ScreenTimeService.ACTION_PAUSE
                        }
                        ContextCompat.startForegroundService(this@RemoteControlService, pauseIntent)
                    }
                }

                Intent.ACTION_USER_PRESENT -> {
                    if (!handledUnlockForCurrentScreenOn) {
                        handledUnlockForCurrentScreenOn = true
                        handleScreenUnlocked()
                    }
                }

                Intent.ACTION_SCREEN_ON -> {
                    val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    if (km != null && !km.isKeyguardLocked && !handledUnlockForCurrentScreenOn) {
                        handledUnlockForCurrentScreenOn = true
                        handleScreenUnlocked()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        AppLockManager.loadFromPrefs(this)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        registerReceiver(screenStateReceiver, filter)
    }

    private fun handleScreenUnlocked() {
        val state = TimerStateHolder.state.value
        if (state.isPaused) {
            val resumeIntent = Intent(this, ScreenTimeService::class.java).apply {
                action = ScreenTimeService.ACTION_RESUME
            }
            ContextCompat.startForegroundService(this, resumeIntent)
            return
        }
        if (state.isRunning || state.isFinishing) return

        if (RemoteConfigManager.isDailyLimitReached(this)) {
            val popupIntent = Intent(this, OvertimePinActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            }
            startActivity(popupIntent)
        } else {
            val startIntent = Intent(this, ScreenTimeService::class.java).apply {
                action = ScreenTimeService.ACTION_START
                putExtra(ScreenTimeService.EXTRA_DURATION_MINUTES, TimerUiState.AUTO_START_MINUTES)
            }
            ContextCompat.startForegroundService(this, startIntent)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSyncAndSelf()
                return START_NOT_STICKY
            }

            ACTION_SYNC_APPS_NOW -> {
                if (RemoteConfigManager.isPaired(this)) {
                    ensureForeground()
                    serviceScope.launch { uploadAppsSafe() }
                    ensureLoopsRunning()
                }
                return START_STICKY
            }

            else -> {
                if (!RemoteConfigManager.isPaired(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensureForeground()
                ensureLoopsRunning()
                return START_STICKY
            }
        }
    }

    private fun ensureForeground() {
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    private fun ensureLoopsRunning() {
        ensureAppLockMonitorRunning()
        ensureSyncLoopRunning()
    }

    private fun ensureAppLockMonitorRunning() {
        if (appLockMonitorJob?.isActive == true) return
        appLockMonitorJob = serviceScope.launch {
            var initialized = false
            while (isActive) {
                if (!isScreenInteractive()) {
                    delay(SCREEN_OFF_POLL_MS)
                    continue
                }

                if (AppLockManager.hasUsageAccessPermission(this@RemoteControlService)) {
                    val detected = ForegroundAppDetector.detectCurrentForegroundPackage(
                        this@RemoteControlService,
                        includeInitialFallback = !initialized
                    )
                    initialized = true

                    if (!detected.isNullOrBlank()) {
                        if (detected != packageName && detected != "com.android.systemui") {
                            AppLockManager.updateForegroundApp(this@RemoteControlService, detected)
                        }
                        if (AppLockManager.shouldBlockPackage(this@RemoteControlService, detected)) {
                            AppLockManager.enforceLockIfNeeded(this@RemoteControlService, detected)
                        }
                    } else if (AppLockManager.currentForegroundPackage.isNotBlank() &&
                        AppLockManager.shouldBlockPackage(
                            this@RemoteControlService,
                            AppLockManager.currentForegroundPackage
                        )
                    ) {
                        // Child stayed inside an app that was just locked remotely.
                        AppLockManager.enforceLockIfNeeded(this@RemoteControlService)
                    }
                }

                delay(APP_LOCK_POLL_MS)
            }
        }
    }

    private fun ensureSyncLoopRunning() {
        if (syncJob?.isActive == true) return
        syncJob = serviceScope.launch {
            uploadAppsSafe()
            var backoffMs = 2_000L

            while (isActive && RemoteConfigManager.isPaired(this@RemoteControlService)) {
                val serverUrl = RemoteConfigManager.getServerUrl(this@RemoteControlService)
                val token = RemoteConfigManager.getDeviceToken(this@RemoteControlService)
                if (serverUrl.isBlank() || token.isBlank()) break

                try {
                    val response = RemoteControlClient.sync(
                        serverUrl = serverUrl,
                        token = token,
                        heartbeat = buildHeartbeatJson(),
                        waitSeconds = LONG_POLL_WAIT_SECONDS
                    )
                    backoffMs = 2_000L
                    RemoteConfigManager.markConnected(this@RemoteControlService)
                    RemoteConfigManager.setDailyLimitReached(
                        this@RemoteControlService,
                        response.dailyLimitReached
                    )

                    val prevNarratorMode = RemoteConfigManager.getNarratorMode(this@RemoteControlService)
                    val prevNarratorVer = RemoteConfigManager.getNarratorVersion(this@RemoteControlService)
                    RemoteConfigManager.saveNarratorConfig(
                        this@RemoteControlService,
                        response.narratorMode,
                        response.narratorVersion,
                        response.narratorReady
                    )
                    if (response.narratorReady &&
                        (response.narratorMode != prevNarratorMode ||
                            response.narratorVersion != prevNarratorVer)
                    ) {
                        serviceScope.launch {
                            NarrationCache.prefetchCommonClips(this@RemoteControlService)
                        }
                    }

                    val previousVersion = AppLockManager.getPolicyVersion(this@RemoteControlService)
                    if (response.policyVersion != previousVersion) {
                        AppLockManager.updatePolicy(
                            this@RemoteControlService,
                            response.lockedPackages,
                            response.policyVersion
                        )
                        AppLockManager.enforceLockIfNeeded(this@RemoteControlService)
                    }

                    for (cmd in response.commands) {
                        executeRemoteCommand(serverUrl, token, cmd)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RemoteControlClient.UnauthorizedException) {
                    RemoteConfigManager.clearPairing(this@RemoteControlService)
                    RemoteConfigManager.markError(
                        this@RemoteControlService,
                        "Perangkat dihapus atau token kedaluwarsa. Hubungkan ulang."
                    )
                    stopSyncAndSelf()
                    break
                } catch (e: Exception) {
                    RemoteConfigManager.markError(
                        this@RemoteControlService,
                        e.localizedMessage ?: "Tidak dapat terhubung ke server"
                    )
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                }
            }
        }
    }

    private suspend fun executeRemoteCommand(
        serverUrl: String,
        token: String,
        cmd: RemoteControlClient.RemoteCommand
    ) {
        when (cmd.type) {
            "LOCK_SCREEN" -> {
                if (!ScreenTimeDeviceAdminReceiver.isAdminActive(this)) {
                    safeAck(serverUrl, token, cmd.id, "failed", "Izin Device Admin belum aktif.")
                    return
                }
                // Acknowledge before locking so the parent dashboard immediately reflects success.
                safeAck(serverUrl, token, cmd.id, "acked", "Layar perangkat dikunci.")
                ScreenTimeDeviceAdminReceiver.lockDeviceNow(this)
            }

            "START_TIMER" -> {
                val minutes = cmd.payload.optInt("minutes", TimerUiState.DEFAULT_MINUTES).coerceIn(1, 1440)
                val userName = cmd.payload.optString("user_name", "").trim()
                val startIntent = Intent(this, ScreenTimeService::class.java).apply {
                    action = ScreenTimeService.ACTION_START
                    putExtra(ScreenTimeService.EXTRA_DURATION_MINUTES, minutes)
                    putExtra(ScreenTimeService.EXTRA_USER_NAME, userName)
                }
                ContextCompat.startForegroundService(this, startIntent)
                safeAck(serverUrl, token, cmd.id, "acked", "Timer $minutes menit dimulai.")
            }

            "STOP_TIMER" -> {
                val stopIntent = Intent(this, ScreenTimeService::class.java).apply {
                    action = ScreenTimeService.ACTION_STOP
                }
                startService(stopIntent)
                safeAck(serverUrl, token, cmd.id, "acked", "Timer dihentikan.")
            }

            "REFRESH_APPS" -> {
                val uploaded = uploadAppsSafe()
                if (uploaded) {
                    safeAck(serverUrl, token, cmd.id, "acked", "Daftar aplikasi diperbarui.")
                } else {
                    safeAck(serverUrl, token, cmd.id, "failed", "Gagal mengunggah daftar aplikasi.")
                }
            }

            else -> {
                safeAck(serverUrl, token, cmd.id, "failed", "Perintah tidak dikenal: ${cmd.type}")
            }
        }
    }

    private fun isScreenInteractive(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isInteractive
        } catch (_: Exception) {
            true
        }
    }

    private fun safeAck(serverUrl: String, token: String, commandId: Long, status: String, message: String) {
        try {
            RemoteControlClient.ackCommand(serverUrl, token, commandId, status, message)
        } catch (_: Exception) {
            // Best-effort ack
        }
    }

    private fun uploadAppsSafe(): Boolean {
        val serverUrl = RemoteConfigManager.getServerUrl(this)
        val token = RemoteConfigManager.getDeviceToken(this)
        if (serverUrl.isBlank() || token.isBlank()) return false
        return try {
            val apps = RemoteControlClient.collectLaunchableApps(this)
            RemoteControlClient.uploadInstalledApps(serverUrl, token, apps)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun buildHeartbeatJson(): JSONObject {
        val timerState = TimerStateHolder.state.value
        val batteryPct = readBatteryPercent()
        val usageAccess = AppLockManager.hasUsageAccessPermission(this@RemoteControlService)
        val overlay = AppLockManager.hasOverlayPermission(this@RemoteControlService)
        return JSONObject().apply {
            put("device_admin_active", ScreenTimeDeviceAdminReceiver.isAdminActive(this@RemoteControlService))
            put("accessibility_active", usageAccess && overlay)
            put("usage_access_active", usageAccess)
            put("overlay_active", overlay)
            put("battery_pct", batteryPct)
            put("foreground_package", AppLockManager.currentForegroundPackage)
            put("foreground_app_label", AppLockManager.currentForegroundLabel)
            put("timer_running", timerState.isRunning)
            put("timer_remaining_ms", timerState.remainingMillis)
            put("timer_total_ms", timerState.totalMillis)
            put("user_name", timerState.userName)
            put("app_version", BuildConfig.VERSION_NAME)
            put("known_policy_version", AppLockManager.getPolicyVersion(this@RemoteControlService))
        }
    }

    private fun readBatteryPercent(): Int {
        return try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(-1, 100)
        } catch (_: Exception) {
            -1
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.remote_notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.remote_notif_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_timer_notification)
            .setContentTitle(getString(R.string.remote_notif_title))
            .setContentText(getString(R.string.remote_notif_content))
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun stopSyncAndSelf() {
        syncJob?.cancel()
        syncJob = null
        appLockMonitorJob?.cancel()
        appLockMonitorJob = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(screenStateReceiver)
        } catch (_: IllegalArgumentException) {
            // Receiver already unregistered.
        }
        syncJob?.cancel()
        appLockMonitorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.gabink.screentime.action.REMOTE_START"
        const val ACTION_STOP = "com.gabink.screentime.action.REMOTE_STOP"
        const val ACTION_SYNC_APPS_NOW = "com.gabink.screentime.action.REMOTE_SYNC_APPS"

        private const val CHANNEL_ID = "screentime_remote_channel"
        private const val NOTIFICATION_ID = 1002
        private const val LONG_POLL_WAIT_SECONDS = 20
        private const val APP_LOCK_POLL_MS = 700L
        private const val SCREEN_OFF_POLL_MS = 1_500L
        private const val MAX_BACKOFF_MS = 12_000L

        fun startIfPaired(context: Context) {
            if (!RemoteConfigManager.isPaired(context)) return
            val intent = Intent(context.applicationContext, RemoteControlService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun syncAppsNow(context: Context) {
            if (!RemoteConfigManager.isPaired(context)) return
            val intent = Intent(context.applicationContext, RemoteControlService::class.java).apply {
                action = ACTION_SYNC_APPS_NOW
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context.applicationContext, RemoteControlService::class.java).apply {
                action = ACTION_STOP
            }
            context.applicationContext.startService(intent)
        }
    }
}
