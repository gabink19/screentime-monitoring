package com.gabink.screentime

/**
 * Pure state tracker for countdown voice milestones so warnings fire once
 * at the 5-minute and 0-minute boundaries without repeating.
 */
class TimerMilestoneTracker(totalMillis: Long) {

    constructor(totalMinutes: Int) : this(totalMinutes.coerceAtLeast(1) * 60_000L)

    enum class Milestone {
        FIVE_MINUTES_LEFT,
        TIME_UP
    }

    val totalMillis: Long = totalMillis.coerceAtLeast(1L)

    // Skip 5-minute warning if initial/resumed duration is already <= 5 minutes.
    private var announced5Min: Boolean = this.totalMillis <= FIVE_MINUTES_MS
    private var finished: Boolean = false

    fun onTick(remainingMillis: Long): Milestone? {
        if (finished) return null

        if (remainingMillis <= 0L) {
            finished = true
            announced5Min = true
            return Milestone.TIME_UP
        }

        if (!announced5Min && remainingMillis <= FIVE_MINUTES_MS) {
            announced5Min = true
            return Milestone.FIVE_MINUTES_LEFT
        }

        return null
    }

    companion object {
        const val FIVE_MINUTES_MS: Long = 5 * 60_000L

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
