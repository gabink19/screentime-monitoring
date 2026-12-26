package com.gabink.screentime

import com.gabink.screentime.TimerMilestoneTracker.Milestone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            "Halo Zaki, waktu bermainnya dimulai ya, selama 20 menit. Selamat bermain!",
            NarrationMessages.onStart("  Zaki ", 20)
        )
        assertEquals(
            "Halo Zaki, waktu bermainnya tinggal 5 menit lagi ya.",
            NarrationMessages.onFiveMinutesLeft("Zaki")
        )
        assertEquals(
            "Zaki, yuk siap-siap selesai ya, waktu bermainnya tinggal 1 menit lagi.",
            NarrationMessages.onOneMinuteLeft("Zaki")
        )
        assertEquals(
            "Zaki, waktu kamu sudah habis ya. Yuk istirahat dulu.",
            NarrationMessages.onTimeUp("Zaki")
        )

        assertEquals(
            "Halo, waktu bermainnya dimulai ya, selama 20 menit. Selamat bermain!",
            NarrationMessages.onStart("   ", 20)
        )
        assertEquals(
            "Halo, waktu bermainnya tinggal 5 menit lagi ya.",
            NarrationMessages.onFiveMinutesLeft(null)
        )
        assertEquals(
            "Yuk siap-siap selesai ya, waktu bermainnya tinggal 1 menit lagi.",
            NarrationMessages.onOneMinuteLeft("")
        )
        assertEquals(
            "Waktu kamu sudah habis ya. Yuk istirahat dulu.",
            NarrationMessages.onTimeUp(null)
        )
    }

    @Test
    fun pinHasher_validatesAndVerifiesSaltedHashes() {
        assertTrue(PinHasher.isValidPin("1234"))
        assertFalse(PinHasher.isValidPin("123"))
        assertFalse(PinHasher.isValidPin("12ab"))

        val salt = PinHasher.generateSalt()
        val hash = PinHasher.hashPin("4826", salt)
        assertTrue(PinHasher.verifyPin("4826", salt, hash))
        assertFalse(PinHasher.verifyPin("0000", salt, hash))
    }

    @Test
    fun appVersionComparator_comparesSemanticVersions() {
        assertTrue(AppVersionComparator.isNewerVersion("v1.0.1", "1.0.0"))
        assertTrue(AppVersionComparator.isNewerVersion("1.2.0", "1.1.9"))
        assertFalse(AppVersionComparator.isNewerVersion("v1.0.0", "1.0.0"))
        assertFalse(AppVersionComparator.isNewerVersion("1.0.0", "1.0.1"))
    }

    @Test
    fun appLockPolicy_normalizesServerUrlAndEvaluatesLocks() {
        assertEquals("http://192.168.1.26:8099", AppLockPolicy.normalizeServerUrl("192.168.1.26:8099/"))
        assertEquals("https://parent.example.com", AppLockPolicy.normalizeServerUrl("  https://parent.example.com/// "))
        assertEquals("", AppLockPolicy.normalizeServerUrl("   "))

        val locked = setOf("com.google.android.youtube", "com.roblox.client")
        val selfPkg = "com.gabink.screentime"

        // Locked app blocked normally
        assertTrue(
            AppLockPolicy.shouldBlockPackage(
                packageName = "com.google.android.youtube",
                selfPackageName = selfPkg,
                lockedPackages = locked,
                tempUnlockExpiryByPackage = emptyMap(),
                nowElapsedMs = 1_000L
            )
        )

        // App not in locked set is allowed
        assertFalse(
            AppLockPolicy.shouldBlockPackage(
                packageName = "com.android.calculator2",
                selfPackageName = selfPkg,
                lockedPackages = locked,
                tempUnlockExpiryByPackage = emptyMap(),
                nowElapsedMs = 1_000L
            )
        )

        // Self package and system UI are never blocked
        assertFalse(
            AppLockPolicy.shouldBlockPackage(
                packageName = selfPkg,
                selfPackageName = selfPkg,
                lockedPackages = setOf(selfPkg),
                tempUnlockExpiryByPackage = emptyMap(),
                nowElapsedMs = 1_000L
            )
        )
        assertFalse(
            AppLockPolicy.shouldBlockPackage(
                packageName = "com.android.systemui",
                selfPackageName = selfPkg,
                lockedPackages = setOf("com.android.systemui"),
                tempUnlockExpiryByPackage = emptyMap(),
                nowElapsedMs = 1_000L
            )
        )

        // Temporary parent unlock allows access until expiry, then blocks again
        val tempUnlocks = mapOf("com.google.android.youtube" to 60_000L)
        assertFalse(
            AppLockPolicy.shouldBlockPackage(
                packageName = "com.google.android.youtube",
                selfPackageName = selfPkg,
                lockedPackages = locked,
                tempUnlockExpiryByPackage = tempUnlocks,
                nowElapsedMs = 30_000L
            )
        )
        assertTrue(
            AppLockPolicy.shouldBlockPackage(
                packageName = "com.google.android.youtube",
                selfPackageName = selfPkg,
                lockedPackages = locked,
                tempUnlockExpiryByPackage = tempUnlocks,
                nowElapsedMs = 60_000L
            )
        )
    }
}
