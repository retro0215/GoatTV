package tv.own.owntv.player

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F2 (OwnTV 5.2.3 audit): mpv that cannot load narrows every engine choice to ExoPlayer only, never crashes. */
class MpvRuntimeTest {
    @After fun reset() = MpvRuntime.resetForTest()

    @Test fun `before any load is tried nothing is restricted`() {
        MpvRuntime.resetForTest()
        assertFalse(MpvRuntime.unavailable)
        EnginePreference.entries.forEach { assertEquals(it, MpvRuntime.restrict(it)) }
    }

    @Test fun `a native load error is caught and every preference becomes ExoPlayer only`() {
        MpvRuntime.resetForTest()
        var calls = 0
        MpvRuntime.loader = { calls++; throw UnsatisfiedLinkError("dlopen failed: cannot locate symbol") }
        assertFalse(MpvRuntime.probe())
        assertFalse(MpvRuntime.probe()) // answered once, not retried on every playback
        assertEquals(1, calls)
        assertTrue(MpvRuntime.unavailable)
        EnginePreference.entries.forEach { assertEquals(EnginePreference.EXO_ONLY, MpvRuntime.restrict(it)) }
    }

    @Test fun `an initializer error around the load is caught too`() {
        MpvRuntime.resetForTest()
        MpvRuntime.loader = { throw ExceptionInInitializerError(RuntimeException("boom")) }
        assertFalse(MpvRuntime.probe())
        assertTrue(MpvRuntime.unavailable)
    }

    @Test fun `a successful load changes nothing`() {
        MpvRuntime.resetForTest()
        MpvRuntime.loader = { }
        assertTrue(MpvRuntime.probe())
        assertFalse(MpvRuntime.unavailable)
        assertEquals(EnginePreference.MPV_FIRST, MpvRuntime.restrict(EnginePreference.MPV_FIRST))
    }

    @Test fun `creation failing after a good load also falls back to ExoPlayer only`() {
        MpvRuntime.resetForTest()
        MpvRuntime.loader = { }
        assertTrue(MpvRuntime.probe())
        MpvRuntime.markUnavailable(IllegalStateException("mpv_create failed"))
        assertEquals(EnginePreference.EXO_ONLY, MpvRuntime.restrict(EnginePreference.MPV_ONLY))
    }

    @Test fun `the early probe runs only below Android 8`() {
        MpvRuntime.resetForTest()
        var calls = 0
        MpvRuntime.loader = { calls++ }
        MpvRuntime.probeEarlyIfOldAndroid(26)
        assertEquals(0, calls)
        MpvRuntime.probeEarlyIfOldAndroid(24)
        assertEquals(1, calls)
    }
}
