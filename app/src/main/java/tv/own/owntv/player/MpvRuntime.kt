package tv.own.owntv.player

import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Whether mpv can run on this device at all (OwnTV 5.2.3 audit F2, 21 Dec 2026).
 *
 * GoatTV supports Android 7 (minSdk 24), but the bundled libmpv (dev.jdtech.mpv 1.1.0) is built for API 26 and is
 * linked only through `tools:overrideLibrary`. On a device where its native libraries cannot load, the first touch of
 * `MPVLib` throws a [LinkageError] (UnsatisfiedLinkError) that nothing caught: every playback, ExoPlayer included,
 * crashed, because the player creates mpv on its first use.
 *
 * Now the native load is tried once, guarded. If it fails, mpv is reported unavailable and every engine choice is
 * narrowed to [EnginePreference.EXO_ONLY] by [restrict]: ExoPlayer plays everything it can, and nothing hands a
 * stream over to an engine that is not there. The customer's saved engine settings are left as they are.
 *
 * Until a load has been tried the state is unknown and [restrict] changes nothing, so devices where mpv works keep the
 * exact behaviour they have today. [probeEarlyIfOldAndroid] tries the load at app start only on Android 7.x (API < 26),
 * the one range where failure is expected, so the very first tune there is already routed correctly.
 */
object MpvRuntime {
    private const val TAG = "MpvRuntime"
    private const val MPV_CLASS = "dev.jdtech.mpv.MPVLib"

    /** null = not tried yet; true = native libraries loaded; false = they cannot load on this device. */
    @Volatile
    private var loaded: Boolean? = null

    /** Test hook: the loader used by [probe] (the real one initialises `MPVLib`, which loads its native libraries). */
    @Volatile
    internal var loader: () -> Unit = { Class.forName(MPV_CLASS, true, MpvRuntime::class.java.classLoader) }

    /** False only once a load has been tried and failed. */
    val unavailable: Boolean get() = loaded == false

    /** Tries the native load once (later calls return the first answer). Never throws. */
    @Synchronized
    fun probe(): Boolean {
        loaded?.let { return it }
        val ok = try {
            loader()
            true
        } catch (t: Throwable) {
            // LinkageError (UnsatisfiedLinkError / NoClassDefFoundError) or an ExceptionInInitializerError around it.
            SafeLog.w(TAG, "mpv unavailable on this device (${t.javaClass.simpleName}): ExoPlayer only")
            false
        }
        loaded = ok
        return ok
    }

    /** Records that creating mpv failed after the libraries loaded (e.g. `MPVLib.create` threw). */
    fun markUnavailable(reason: Throwable) {
        SafeLog.w(TAG, "mpv could not be created (${reason.javaClass.simpleName}): ExoPlayer only")
        loaded = false
    }

    /** The engine preference to actually use: unchanged, unless mpv is known to be unavailable. */
    fun restrict(preference: EnginePreference): EnginePreference =
        if (unavailable) EnginePreference.EXO_ONLY else preference

    /** Called once at app start: on Android 7.x the load is tried at once (off the main thread by the caller). */
    fun probeEarlyIfOldAndroid(sdkInt: Int) {
        if (sdkInt < 26) probe()
    }

    /** Test only: forget the probe result. */
    internal fun resetForTest() {
        loaded = null
        loader = { Class.forName(MPV_CLASS, true, MpvRuntime::class.java.classLoader) }
    }
}
