package tv.own.owntv.core.diagnostics

import android.content.Context
import androidx.work.ExistingWorkPolicy
import coil3.SingletonImageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import tv.own.owntv.core.content.ProfileManagementGuard
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.sync.ImportFinalizer
import tv.own.owntv.core.sync.SyncContentTypes
import tv.own.owntv.core.sync.work.CatalogSyncScheduler
import tv.own.owntv.core.sync.work.EpgSyncScheduler
import tv.own.owntv.features.settings.data.SettingsRepository
import tv.own.owntv.player.EnginePreference

/**
 * The quick fixes of the Diagnostic Center and of Ask AI's device check, each through the app's existing production
 * path: the same WorkManager schedulers as Settings → Playlists / EPG Sources and the same "Movies & Series player"
 * preference as Settings → Video Player.
 */
class DiagnosticFixes(
    private val appContext: Context,
    private val probes: AndroidDiagnosticProbes,
    private val settings: SettingsRepository,
    private val importFinalizer: ImportFinalizer,
    private val catalogSyncScheduler: CatalogSyncScheduler,
    private val epgSyncScheduler: EpgSyncScheduler,
    private val epgSources: EpgSourceStore,
    private val epgDao: EpgDao,
) {
    /** Re-sync every active playlist through the normal (non-pruning) Settings → Playlists path. False: there is none. */
    suspend fun resyncPlaylists(): Boolean {
        val sources = probes.activeSources()
        for (s in sources) {
            val counts = importFinalizer.contentCounts(s.id)
            catalogSyncScheduler.enqueueSync(
                s.id,
                reason = RESYNC_REASON,
                contentTypes = SyncContentTypes.enabledOf(s),
                baseItemCount = counts.channels + counts.movies + counts.series,
                // A playlist sync already running (startup refresh, or an earlier press) is left alone.
                policy = ExistingWorkPolicy.KEEP,
            )
        }
        return sources.isNotEmpty()
    }

    /**
     * Re-sync every EPG source through the production EpgSyncWorker (Settings → EPG Sources → Re-sync).
     * The work belongs to WorkManager, so it keeps running after this screen or the app is left. A sync
     * that is already running is never started again: the caller reports it instead, and KEEP makes
     * WorkManager ignore a second request even if two presses race.
     */
    suspend fun resyncGuide(): EpgResync.Decision {
        val sources = epgSources.getAll()
        val current = EpgResync.progressOf(sources.map { epgSyncScheduler.observeSync(it.id).first() })
        val decision = EpgResync.decide(sources.size, current)
        if (decision == EpgResync.Decision.START) {
            for (s in sources) {
                epgSyncScheduler.enqueueSync(s.id, RESYNC_REASON, epgDao.countForSources(listOf(s.id)), ExistingWorkPolicy.KEEP)
            }
        }
        return decision
    }

    /**
     * MPV ↔ ExoPlayer for Movies & Series. Moves to the other engine's "first" mode, so automatic
     * fallback to the other engine stays on — the safest choice for a customer who is troubleshooting.
     */
    suspend fun switchVodPlayer(current: VodEngine): VodEngine {
        val target = DiagnosticEvaluator.switchTarget(current)
        settings.setVodEnginePreference(if (target == VodEngine.MPV) EnginePreference.MPV_FIRST else EnginePreference.EXO_FIRST)
        return target
    }

    suspend fun currentVodPlayer(): VodEngine = if (settings.vodEnginePreference.first().startsOnMpv) VodEngine.MPV else VodEngine.EXO

    /**
     * Clears only the poster/logo image cache (memory + disk) through the image loader's own API.
     * Everything else in the app's cache directory is left alone on purpose: it also holds EPG import
     * files and pending remote-import/backup files, which are not safe to delete underneath the app.
     * Playlists, profiles, favorites, history, settings and databases live elsewhere and are untouched.
     */
    suspend fun clearImages() = withContext(Dispatchers.IO) {
        val loader = SingletonImageLoader.get(appContext)
        loader.memoryCache?.clear()
        loader.diskCache?.clear()
        Unit
    }

    private companion object {
        const val RESYNC_REASON = "diagnostic_resync"
    }
}

/** The one-click steps of Ask AI's device check. A Kids profile, or one that cannot be established, runs none of them. */
class AskAiDeviceFixes(
    private val fixes: DiagnosticFixes,
    private val guard: ProfileManagementGuard,
    private val source: DeviceCheckSource,
) : DeviceFixActions {
    override suspend fun allowed(): Boolean = guard.mayManage() == ProfileManagementGuard.Decision.Allowed

    override suspend fun apply(fix: DeviceFix): FixStart {
        if (!allowed()) return FixStart.NOT_ALLOWED
        return when (fix) {
            DeviceFix.REFRESH_PLAYLIST -> {
                val running = source.playlistSync() == SyncOutcome.RUNNING
                if (!fixes.resyncPlaylists()) FixStart.NOTHING_TO_DO else if (running) FixStart.ALREADY_RUNNING else FixStart.STARTED
            }
            DeviceFix.REFRESH_GUIDE -> when (fixes.resyncGuide()) {
                EpgResync.Decision.START -> FixStart.STARTED
                EpgResync.Decision.ALREADY_RUNNING -> FixStart.ALREADY_RUNNING
                EpgResync.Decision.NO_SOURCES -> FixStart.NOTHING_TO_DO
            }
            DeviceFix.SWITCH_PLAYER -> { fixes.switchVodPlayer(fixes.currentVodPlayer()); FixStart.DONE }
            DeviceFix.CLEAR_IMAGES -> { fixes.clearImages(); FixStart.DONE }
            else -> FixStart.NOTHING_TO_DO // the player's and the Settings pages' own steps do not come through here
        }
    }

    override suspend fun ended(fix: DeviceFix): Boolean = when (fix) {
        DeviceFix.REFRESH_PLAYLIST -> source.playlistSync() != SyncOutcome.RUNNING
        DeviceFix.REFRESH_GUIDE -> source.guideSync() != SyncOutcome.RUNNING
        else -> true
    }
}
