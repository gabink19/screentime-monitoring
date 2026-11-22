package com.gabink.screentime

/**
 * Pure state tracker for countdown voice milestones so warnings fire once
 * at the 5-minute, 1-minute, and 0-minute boundaries without repeating.
 */
class TimerMilestoneTracker(totalMinutes: Int) {

    enum class Milestone {
        FIVE_MINUTES_LEFT,
        ONE_MINUTE_LEFT,
        TIME_UP
    }

    val totalMillis: Long = totalMinutes.coerceAtLeast(1) * 60_000L

    // Skip warnings that are already at or below the initial duration so
    // starting a 5-minute timer doesn't immediately say "5 menit lagi".
    private var announced5Min: Boolean = totalMillis <= FIVE_MINUTES_MS
    private var announced1Min: Boolean = totalMillis <= ONE_MINUTE_MS
    private var finished: Boolean = false

    fun onTick(remainingMillis: Long): Milestone? {
        if (finished) return null

        if (remainingMillis <= 0L) {
            finished = true
            announced5Min = true
            announced1Min = true
            return Milestone.TIME_UP
        }

        if (!announced1Min && remainingMillis <= ONE_MINUTE_MS) {
            announced1Min = true
            announced5Min = true
            return Milestone.ONE_MINUTE_LEFT
        }

        if (!announced5Min && remainingMillis <= FIVE_MINUTES_MS) {
            announced5Min = true
            return Milestone.FIVE_MINUTES_LEFT
        }

        return null
    }

    companion object {
        const val FIVE_MINUTES_MS: Long = 5 * 60_000L
        const val ONE_MINUTE_MS: Long = 1 * 60_000L

        fun formatCountdown(remainingMillis: Long): String {
            val clampedSeconds = ((remainingMillis.coerceAtLeast(0L) + 999L) / 1000L)
            val hours = clampedSeconds / 3600L
            val minutes = (clampedSeconds % 3600L) / 60L
            val seconds = clampedSeconds % 60L
            return if (hours > 0L) {
                String.format("%02d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format("%02d:%02d", minutes, seconds)
            }
        }
    }
}
