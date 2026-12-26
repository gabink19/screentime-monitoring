package com.gabink.screentime

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build

/**
 * Detects the currently active foreground application package using
 * Android's official [UsageStatsManager] API (no AccessibilityService required).
 */
object ForegroundAppDetector {

    private const val RECENT_EVENTS_WINDOW_MS = 15_000L
    private const val INITIAL_LOOKBACK_WINDOW_MS = 60 * 60_000L

    fun detectCurrentForegroundPackage(context: Context, includeInitialFallback: Boolean = false): String? {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null

        val now = System.currentTimeMillis()
        val recentPkg = queryLatestResumedPackage(usm, now - RECENT_EVENTS_WINDOW_MS, now)
        if (!recentPkg.isNullOrBlank()) {
            return recentPkg
        }

        if (!includeInitialFallback) {
            return null
        }

        val olderEventPkg = queryLatestResumedPackage(usm, now - INITIAL_LOOKBACK_WINDOW_MS, now)
        if (!olderEventPkg.isNullOrBlank()) {
            return olderEventPkg
        }

        val stats = usm.queryUsageStats(
            UsageStatsManager.INTERVAL_DAILY,
            now - INITIAL_LOOKBACK_WINDOW_MS,
            now
        ).orEmpty()

        return stats
            .filter { it.lastTimeUsed > 0L && !it.packageName.isNullOrBlank() }
            .maxByOrNull { it.lastTimeUsed }
            ?.packageName
    }

    private fun queryLatestResumedPackage(
        usm: UsageStatsManager,
        startMs: Long,
        endMs: Long
    ): String? {
        val events = usm.queryEvents(startMs, endMs) ?: return null
        val event = UsageEvents.Event()
        var latestPackage: String? = null
        var latestTimestamp = 0L

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (isForegroundResumeEvent(event.eventType) && event.timeStamp >= latestTimestamp) {
                val pkg = event.packageName?.trim()
                if (!pkg.isNullOrEmpty()) {
                    latestPackage = pkg
                    latestTimestamp = event.timeStamp
                }
            }
        }
        return latestPackage
    }

    private fun isForegroundResumeEvent(eventType: Int): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            eventType == UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            @Suppress("DEPRECATION")
            eventType == UsageEvents.Event.MOVE_TO_FOREGROUND
        }
    }
}
