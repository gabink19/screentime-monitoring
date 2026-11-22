package com.gabink.screentime

import com.gabink.screentime.TimerMilestoneTracker.Milestone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimerMilestoneTrackerTest {

    @Test
    fun defaultTwentyMinuteTimer_firesAllMilestonesOnce() {
        val tracker = TimerMilestoneTracker(20)

        assertNull(tracker.onTick(10 * 60_000L))
        assertEquals(Milestone.FIVE_MINUTES_LEFT, tracker.onTick(5 * 60_000L))
        assertNull(tracker.onTick(4 * 60_000L))

        assertEquals(Milestone.ONE_MINUTE_LEFT, tracker.onTick(60_000L))
        assertNull(tracker.onTick(30_000L))

        assertEquals(Milestone.TIME_UP, tracker.onTick(0L))
        assertNull(tracker.onTick(0L))
    }

    @Test
    fun fiveMinuteTimer_skipsFiveMinuteWarning_firesOneMinuteAndTimeUp() {
        val tracker = TimerMilestoneTracker(5)

        assertNull(tracker.onTick(5 * 60_000L))
        assertEquals(Milestone.ONE_MINUTE_LEFT, tracker.onTick(60_000L))
        assertEquals(Milestone.TIME_UP, tracker.onTick(0L))
    }

    @Test
    fun oneMinuteTimer_skipsBothWarnings_firesTimeUpOnly() {
        val tracker = TimerMilestoneTracker(1)

        assertNull(tracker.onTick(60_000L))
        assertNull(tracker.onTick(10_000L))
        assertEquals(Milestone.TIME_UP, tracker.onTick(0L))
    }

    @Test
    fun formatCountdown_formatsMinutesAndHours() {
        assertEquals("20:00", TimerMilestoneTracker.formatCountdown(20 * 60_000L))
        assertEquals("04:59", TimerMilestoneTracker.formatCountdown(4 * 60_000L + 58_200L))
        assertEquals("01:05:00", TimerMilestoneTracker.formatCountdown(65 * 60_000L))
    }

    @Test
    fun narrationMessages_includeNameWhenProvided_andFallbackWhenBlank() {
        assertEquals(
            "Timer dimulai. Waktu bermain Zaki 20 menit.",
            NarrationMessages.onStart("  Zaki ", 20)
        )
        assertEquals(
            "Perhatian Zaki, waktu bermain akan berakhir 5 menit lagi.",
            NarrationMessages.onFiveMinutesLeft("Zaki")
        )
        assertEquals(
            "Perhatian Zaki, waktu bermain akan berakhir 1 menit lagi.",
            NarrationMessages.onOneMinuteLeft("Zaki")
        )
        assertEquals(
            "Zaki, waktu kamu sudah habis.",
            NarrationMessages.onTimeUp("Zaki")
        )

        assertEquals(
            "Timer dimulai. Waktu bermain kamu 20 menit.",
            NarrationMessages.onStart("   ", 20)
        )
        assertEquals(
            "Perhatian, waktu bermain akan berakhir 5 menit lagi.",
            NarrationMessages.onFiveMinutesLeft(null)
        )
        assertEquals(
            "Perhatian, waktu bermain akan berakhir 1 menit lagi.",
            NarrationMessages.onOneMinuteLeft("")
        )
        assertEquals(
            "Waktu kamu sudah habis.",
            NarrationMessages.onTimeUp(null)
        )
    }
}
