package tv.own.owntv.player

/**
 * ANR-001: the app-wide playback engines that exist in this process, recorded when Koin creates them
 * (`di/PlayerModule.kt`). Activity lifecycle hooks go through this instead of `inject()`, so a hook never constructs
 * an engine just to tell it the app moved to the background or foreground.
 *
 * An engine that was never created has nothing to stop, free or restore: its background-restore state lives inside
 * the instance. `Lazy.isInitialized` on an Activity's `by inject()` would not do, because the shell creates engines
 * through its own `koinInject()` and the Activity's delegate would still say "not created".
 *
 * Written once per engine, on the thread Koin creates it on (the main thread for these); read on the main thread.
 */
object PlaybackEngineInstances {
    @Volatile var player: OwnTVPlayer? = null
        private set

    @Volatile var live: LivePreviewEngine? = null
        private set

    @Volatile var hero: HeroPreviewEngine? = null
        private set

    fun created(engine: OwnTVPlayer) { player = engine }
    fun created(engine: LivePreviewEngine) { live = engine }
    fun created(engine: HeroPreviewEngine) { hero = engine }
}
