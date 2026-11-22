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
    private var currentUserName: String? = null
    private var isFinishing = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (isFinishing) return

            val remainingMs = (endElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            val tracker = milestoneTracker ?: return

            TimerStateHolder.update(
                TimerUiState(
                    isRunning = true,
                    isFinishing = false,
                    totalMillis = totalMillis,
                    remainingMillis = remainingMs
                )
            )
            updateNotification(remainingMs)

            when (tracker.onTick(remainingMs)) {
                TimerMilestoneTracker.Milestone.FIVE_MINUTES_LEFT -> {
                    voiceAnnouncer?.speak(NarrationMessages.onFiveMinutesLeft(currentUserName))
                }

                TimerMilestoneTracker.Milestone.ONE_MINUTE_LEFT -> {
                    voiceAnnouncer?.speak(NarrationMessages.onOneMinuteLeft(currentUserName))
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
        currentUserName = userName?.trim()?.takeIf { it.isNotEmpty() }

        val tracker = TimerMilestoneTracker(minutes)
        milestoneTracker = tracker
        totalMillis = tracker.totalMillis
        endElapsedMs = SystemClock.elapsedRealtime() + totalMillis

        startForeground(NOTIFICATION_ID, buildNotification(totalMillis))

        TimerStateHolder.update(
            TimerUiState(
                isRunning = true,
                isFinishing = false,
                totalMillis = totalMillis,
                remainingMillis = totalMillis
            )
        )

        voiceAnnouncer?.speak(NarrationMessages.onStart(currentUserName, minutes))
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
                remainingMillis = 0L
            )
        )
        updateNotification(0L)

        val announcer = voiceAnnouncer
        val timeUpMessage = NarrationMessages.onTimeUp(currentUserName)
        if (announcer != null) {
            announcer.speak(timeUpMessage) {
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

    private fun buildNotification(remainingMs: Long): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenTimeService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val formatted = TimerMilestoneTracker.formatCountdown(remainingMs)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_timer_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_content_remaining, formatted))
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.notif_action_stop), stopIntent)
            .build()
    }

    private fun updateNotification(remainingMs: Long) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(remainingMs))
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
        const val EXTRA_DURATION_MINUTES = "extra_duration_minutes"
        const val EXTRA_USER_NAME = "extra_user_name"
        private const val CHANNEL_ID = "screentime_timer_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TICK_INTERVAL_MS = 500L
        private const val MAX_MINUTES = 1440
    }
}
