package tv.own.owntv.features.versions

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ask AI's "Hold OK to ask": the held OK's repeats and its release never press what Ask AI focuses first. */
class HeldConfirmKeyGuardTest {
    @Test
    fun theHeldKeyIsSwallowedUntilItsReleaseThenEverythingPasses() {
        HeldConfirmKeyGuard.armNow()
        val t = android.os.SystemClock.uptimeMillis()
        assertFalse("other keys pass", HeldConfirmKeyGuard.swallows(isConfirmKey = false, isRelease = false, eventUptimeMs = t))
        assertTrue("a repeat of the held OK", HeldConfirmKeyGuard.swallows(isConfirmKey = true, isRelease = false, eventUptimeMs = t + 50))
        assertTrue("its release", HeldConfirmKeyGuard.swallows(isConfirmKey = true, isRelease = true, eventUptimeMs = t + 900))
        assertFalse("the next OK press works", HeldConfirmKeyGuard.swallows(isConfirmKey = true, isRelease = false, eventUptimeMs = t + 1500))
        assertFalse(HeldConfirmKeyGuard.swallows(isConfirmKey = true, isRelease = true, eventUptimeMs = t + 1600))
    }

    @Test
    fun aReleaseThatNeverArrivesIsForgotten() {
        HeldConfirmKeyGuard.armNow()
        val t = android.os.SystemClock.uptimeMillis()
        assertFalse(HeldConfirmKeyGuard.swallows(isConfirmKey = true, isRelease = false, eventUptimeMs = t + 10_001))
        assertFalse(HeldConfirmKeyGuard.swallows(isConfirmKey = true, isRelease = false, eventUptimeMs = t + 10_002))
    }

    @Test
    fun aQuickPressIsNotAHold() {
        // On the onn a quick OK tap opened Ask AI: its release landed outside the player's controls.
        HeldConfirmKeyGuard.track(isConfirmKey = true, isPress = true, isRelease = false)
        assertTrue(HeldConfirmKeyGuard.isHeld)
        HeldConfirmKeyGuard.track(isConfirmKey = false, isPress = false, isRelease = true) // another key's release
        assertTrue(HeldConfirmKeyGuard.isHeld)
        HeldConfirmKeyGuard.track(isConfirmKey = true, isPress = false, isRelease = true)
        assertFalse(HeldConfirmKeyGuard.isHeld)
    }
}
