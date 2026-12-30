package com.gabink.screentime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat

/**
 * Foreground service that keeps the screen-time countdown accurate while
 * the user plays games or watches videos in other apps, announces voice
 * milestones, and locks the screen when time expires.
 */
class ScreenTimeService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var voiceAnnouncer: VoiceAnnouncer? = null
    private var milestoneTracker: TimerMilestoneTracker? = null
    private var endElapsedMs: Long = 0L
    private var totalMillis: Long = 0L
    private var pausedRemainingMs: Long = 0L
    private var isPaused: Boolean = false
    private var currentUserName: String? = null
    private var isFinishing = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isPaused) return

            val remainingMs = (endElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            val tracker = milestoneTracker ?: return

            TimerStateHolder.update(
                TimerUiState(
                    isRunning = true,
                    isPaused = false,
                    isFinishing = false,
                    totalMillis = totalMillis,
                    remainingMillis = remainingMs,
                    userName = currentUserName.orEmpty()
                )
            )
            updateNotification(remainingMs)

            when (tracker.onTick(remainingMs)) {
                TimerMilestoneTracker.Milestone.FIVE_MINUTES_LEFT -> {
                    val narratorName = RemoteConfigManager.resolveNarratorName(
                        this@ScreenTimeService,
                        currentUserName
                    )
                    voiceAnnouncer?.speakNarration(
                        kind = "five_minutes",
                        minutes = 5,
                        fallbackText = NarrationMessages.onFiveMinutesLeft(narratorName)
                    )
                }

                TimerMilestoneTracker.Milestone.TIME_UP -> {
                    handleTimeUp()
                    return
                }

                null -> Unit
            }

            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        voiceAnnouncer = VoiceAnnouncer(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCountdown()
                return START_NOT_STICKY
            }

            ACTION_PAUSE -> {
                pauseCountdownIfEligible()
            }

            ACTION_RESUME -> {
                resumeCountdown()
            }

            ACTION_START -> {
                val minutes = intent.getIntExtra(
                    EXTRA_DURATION_MINUTES,
                    TimerUiState.DEFAULT_MINUTES
                ).coerceIn(1, MAX_MINUTES)
                val userName = intent.getStringExtra(EXTRA_USER_NAME)
                startCountdown(minutes, userName)
            }
        }
        return START_STICKY
    }

    private fun startCountdown(minutes: Int, userName: String?) {
        handler.removeCallbacks(tickRunnable)
        isFinishing = false
        isPaused = false
        pausedRemainingMs = 0L
        currentUserName = userName?.trim()?.takeIf { it.isNotEmpty() }

        val tracker = TimerMilestoneTracker(minutes)
        milestoneTracker = tracker
        totalMillis = tracker.totalMillis
        endElapsedMs = SystemClock.elapsedRealtime() + totalMillis

        startForeground(NOTIFICATION_ID, buildNotification(totalMillis))

        TimerStateHolder.update(
            TimerUiState(
                isRunning = true,
                isPaused = false,
                isFinishing = false,
                totalMillis = totalMillis,
                remainingMillis = totalMillis,
                userName = currentUserName.orEmpty()
            )
        )

        val narratorName = RemoteConfigManager.resolveNarratorName(this, currentUserName)
        voiceAnnouncer?.speakNarration(
            kind = "start",
            minutes = minutes,
            fallbackText = NarrationMessages.onStart(narratorName, minutes)
        )
        handler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
    }

    private fun pauseCountdownIfEligible() {
        if (isFinishing || isPaused || endElapsedMs <= 0L) return
        val remainingMs = (endElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        if (remainingMs <= TimerMilestoneTracker.FIVE_MINUTES_MS) return

        handler.removeCallbacks(tickRunnable)
        isPaused = true
        pausedRemainingMs = remainingMs

        TimerStateHolder.update(
            TimerUiState(
                isRunning = false,
                isPaused = true,
                isFinishing = false,
                totalMillis = totalMillis,
                remainingMillis = pausedRemainingMs,
                userName = currentUserName.orEmpty()
            )
        )
        updateNotification(pausedRemainingMs, paused = true)
    }

    private fun resumeCountdown() {
        if (isFinishing || !isPaused || pausedRemainingMs <= 0L) return

        handler.removeCallbacks(tickRunnable)
        isPaused = false
        endElapsedMs = SystemClock.elapsedRealtime() + pausedRemainingMs
        milestoneTracker = TimerMilestoneTracker(pausedRemainingMs)

        TimerStateHolder.update(
            TimerUiState(
                isRunning = true,
                isPaused = false,
                isFinishing = false,
                totalMillis = totalMillis,
                remainingMillis = pausedRemainingMs,
                userName = currentUserName.orEmpty()
            )
        )
        updateNotification(pausedRemainingMs, paused = false)
        pausedRemainingMs = 0L
        handler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
    }

    private fun handleTimeUp() {
        isFinishing = true
        handler.removeCallbacks(tickRunnable)

        TimerStateHolder.update(
            TimerUiState(
                isRunning = false,
                isFinishing = true,
                totalMillis = totalMillis,
                remainingMillis = 0L,
                userName = currentUserName.orEmpty()
            )
        )
        updateNotification(0L)

        val announcer = voiceAnnouncer
        val narratorName = RemoteConfigManager.resolveNarratorName(this, currentUserName)
        val timeUpMessage = NarrationMessages.onTimeUp(narratorName)
        if (announcer != null) {
            announcer.speakNarration(
                kind = "time_up",
                minutes = 1,
                fallbackText = timeUpMessage
            ) {
                ScreenTimeDeviceAdminReceiver.lockDeviceNow(this)
                TimerStateHolder.reset()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        } else {
            ScreenTimeDeviceAdminReceiver.lockDeviceNow(this)
            TimerStateHolder.reset()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopCountdown() {
        isFinishing = false
        isPaused = false
        pausedRemainingMs = 0L
        handler.removeCallbacks(tickRunnable)
        TimerStateHolder.reset()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(remainingMs: Long, paused: Boolean = false): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val formatted = TimerMilestoneTracker.formatCountdown(remainingMs)
        val title = currentUserName?.let { "Waktu Bermain $it" } ?: getString(R.string.notif_title)
        val text = if (paused) {
            "Timer dijeda (sisa $formatted)"
        } else {
            getString(R.string.notif_content_remaining, formatted)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_timer_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(remainingMs: Long, paused: Boolean = false) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(remainingMs, paused))
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        voiceAnnouncer?.release()
        voiceAnnouncer = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.gabink.screentime.action.START"
        const val ACTION_STOP = "com.gabink.screentime.action.STOP"
        const val ACTION_PAUSE = "com.gabink.screentime.action.PAUSE"
        const val ACTION_RESUME = "com.gabink.screentime.action.RESUME"
        const val EXTRA_DURATION_MINUTES = "extra_duration_minutes"
        const val EXTRA_USER_NAME = "extra_user_name"
        private const val CHANNEL_ID = "screentime_timer_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TICK_INTERVAL_MS = 500L
        private const val MAX_MINUTES = 1440
    }
}
