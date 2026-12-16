package tv.own.owntv.core.sync.work

import android.content.Context
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import tv.own.owntv.core.epg.EpgAutoRefreshPolicy
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.sync.EpgActivityTracker
import tv.own.owntv.core.util.isTransientSyncError
import tv.own.owntv.core.diagnostics.SafeLog

class EpgSyncWorker(
    context: Context,
    params: WorkerParameters,
    private val epgRepository: EpgRepository,
    private val store: EpgSourceStore,
    private val connectivity: ConnectivityObserver,
    private val activityTracker: EpgActivityTracker,
    private val localeStore: tv.own.owntv.core.i18n.LocaleStore,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val sourceId = inputData.getLong(KEY_SOURCE_ID, Long.MIN_VALUE)
        val reason = inputData.getString(KEY_REASON) ?: "unknown"
        if (sourceId == Long.MIN_VALUE) return Result.failure()

        val source = store.getAll().firstOrNull { it.id == sourceId } ?: run {
            SafeLog.i(TAG, "Skipping stale EPG sync sourceId=$sourceId reason=$reason")
            return Result.success()
        }

        val automatic = reason in AUTOMATIC_REASONS
        // WorkManager counts every start of this job, including the restart after Android stops it at the
        // end of its execution window. An automatic refresh that keeps being stopped (or deferred) gives up
        // here instead of downloading the whole guide again and again; the next due check decides.
        if (automatic && !EpgAutoRefreshPolicy.automaticRunAllowed(runAttemptCount)) {
            SafeLog.w(TAG, "EPG sync given up sourceId=$sourceId reason=$reason runs=$runAttemptCount — left to the next due check")
            return Result.success()
        }

        // Another import is running: defer before showing a notification for a job that would only be told
        // Busy (the gate check below still catches one that starts in between).
        if (automatic && epgRepository.isImportRunning()) return deferBusy(source.id, reason)

        // Long guides outlast a regular job's window; a foreground job is not stopped at ten minutes. Android
        // may refuse (Android 12+ does while the app is in the background): the import then runs as a regular
        // job as before, and the run budget above keeps its restarts finite.
        val foreground = runAsForeground()

        val baseProgrammes = inputData.getInt(KEY_BASE_PROGRAMMES, 0)
        val progress = ProgressPublisher(baseProgrammes) { channels, programmes ->
            activityTracker.progress(source.id, channels, programmes)
        }
        val startedAt = SystemClock.elapsedRealtime()
        SafeLog.i(TAG, "Starting EPG sync sourceId=${source.id} reason=$reason foreground=$foreground")
        activityTracker.started(source.id, source.name)

        try {
            val onProgress: (Int, Int) -> Unit = { channels, count -> progress.publish(channels, count) }
            // Recorded inside the import lock with the completion time, so a job waiting behind this one
            // sees the fresh guide when it gets its turn (see EpgImportGate).
            val recordSynced: suspend (Int) -> Unit = { store.setSynced(source.id, System.currentTimeMillis(), null) }
            val programmes = if (automatic) {
                // Only one guide import runs at a time. An automatic one never queues behind another import
                // (onboarding, a manual re-sync): it is deferred, and once it gets the gate it skips if that
                // import refreshed this source meanwhile.
                val turn = epgRepository.tryRefreshUrlIfStillNeeded(
                    source.id, source.url, source.userAgent,
                    stillNeeded = {
                        val lastSyncAt = store.getAll().firstOrNull { it.id == source.id }?.lastSyncAt
                        EpgAutoRefreshPolicy.stillNeeded(lastSyncAt, System.currentTimeMillis())
                    },
                    onProgress = onProgress,
                    onSuccess = recordSynced,
                )
                when (turn) {
                    is tv.own.owntv.core.epg.EpgImportGate.Turn.Ran -> turn.value
                    tv.own.owntv.core.epg.EpgImportGate.Turn.NotNeeded -> {
                        SafeLog.i(TAG, "EPG sync skipped sourceId=${source.id} reason=$reason — refreshed meanwhile")
                        return Result.success()
                    }
                    tv.own.owntv.core.epg.EpgImportGate.Turn.Busy -> return deferBusy(source.id, reason)
                }
            } else {
                epgRepository.refreshUrl(source.id, source.url, source.userAgent, onProgress, onSuccess = recordSynced)
            }
            progress.flush()
            SafeLog.i(
                TAG,
                "EPG sync finished sourceId=${source.id} reason=$reason programmes=$programmes ms=${SystemClock.elapsedRealtime() - startedAt}",
            )
            return Result.success()
        } catch (c: CancellationException) {
            // stopReason tells a user cancel from Android ending the job's window (WorkInfo.STOP_REASON_*).
            val why = if (android.os.Build.VERSION.SDK_INT >= 31) stopReason else -1
            SafeLog.i(TAG, "EPG sync cancelled sourceId=${source.id} reason=$reason stopReason=$why runs=$runAttemptCount")
            throw c
        } catch (e: Exception) {
            val online = connectivity.isOnlineNow()
            // Persist the original exception text. Classification belongs to the EPG Compose renderer;
            // storing a translated sentence would freeze the language active during the background run.
            // The English comparison needles remain in ErrorMessages.kt and are stable protocol keys.
            val rawMessage = e.message
            // Record the failure WITHOUT updating lastSyncAt — staleness-based auto-refresh treats
            // lastSyncAt as the last *successful* sync, so a failed attempt must leave it untouched
            // (otherwise a flaky network would falsely reset the threshold and stop retries).
            // NET-002: a refused login or another 4xx is not network trouble (HttpStatusException is an IOException,
            // which made every status retryable, forever). The failure and its back-off are stored with the source.
            val kind = tv.own.owntv.core.epg.EpgFailurePolicy.kind(e, transient = isTransientSyncError(e.message, online))
            val retryAfter = (e as? tv.own.owntv.core.network.HttpClient.HttpStatusException)?.retryAfterMs
            val failures = store.markFailure(source.id, rawMessage) { count ->
                tv.own.owntv.core.epg.EpgFailurePolicy.nextAttemptAt(kind, count, System.currentTimeMillis(), retryAfter)
            }
            SafeLog.i(TAG, "EPG sync failure sourceId=${source.id} kind=$kind failures=$failures")
            // Transient network trouble → WorkManager retry with backoff instead of staying stale
            // until the next scheduled window. Permanent errors (refused login, bad URL, malformed XML) stay terminal.
            return if (tv.own.owntv.core.epg.EpgFailurePolicy.workRetry(kind, runAttemptCount)) {
                SafeLog.w(TAG, "EPG sync failed transiently sourceId=${source.id} reason=$reason attempt=$runAttemptCount — will retry", e)
                Result.retry()
            } else {
                SafeLog.w(TAG, "EPG sync failed sourceId=${source.id} reason=$reason", e)
                Result.failure()
            }
        } finally {
            // Always clear the pill entry — success, failure, retry, or cancellation — so it never sticks.
            activityTracker.finished(source.id)
        }
    }

    /** Another import holds the gate: retry later (WorkManager backoff) while the run budget allows. */
    private fun deferBusy(sourceId: Long, reason: String): Result {
        val defer = EpgAutoRefreshPolicy.automaticRunAllowed(runAttemptCount + 1)
        SafeLog.i(TAG, "EPG sync deferred sourceId=$sourceId reason=$reason runs=$runAttemptCount — another import is running, retry=$defer")
        return if (defer) Result.retry() else Result.success()
    }

    /**
     * Asks WorkManager to run this job in the foreground with the "Updating TV Guide" notification. True only
     * when Android accepted it. A refusal (ForegroundServiceStartNotAllowedException on Android 12+ while the
     * app is in the background, or any other start failure) is logged and the import runs as a regular job.
     */
    private suspend fun runAsForeground(): Boolean = try {
        setForeground(GuideSyncNotifications.foregroundInfo(applicationContext, localeStore))
        true
    } catch (c: CancellationException) {
        throw c
    } catch (e: Exception) {
        SafeLog.w(TAG, "EPG sync runs without foreground: ${e.javaClass.simpleName}")
        false
    }

    private inner class ProgressPublisher(
        private val baseProgrammes: Int,
        private val onEmit: (channels: Int, programmes: Int) -> Unit,
    ) {
        private var lastEmitAtMs = 0L
        private var lastChannels = -1
        private var lastProgrammes = -1
        private var pendingChannels = 0
        private var pendingProgrammes = 0
        private var hasPending = false

        fun publish(channels: Int, programmes: Int) {
            pendingChannels = channels
            pendingProgrammes = programmes
            hasPending = true
            val now = SystemClock.elapsedRealtime()
            if (lastEmitAtMs == 0L || (now - lastEmitAtMs >= PROGRESS_MIN_INTERVAL_MS && shouldEmit())) {
                emit(now)
            }
        }

        fun flush() {
            if (hasPending) emit(SystemClock.elapsedRealtime())
        }

        private fun shouldEmit(): Boolean =
            pendingChannels != lastChannels || pendingProgrammes != lastProgrammes

        private fun emit(now: Long) {
            if (!hasPending) return
            val channels = pendingChannels
            val programmes = pendingProgrammes
            if (channels == lastChannels && programmes == lastProgrammes && lastEmitAtMs != 0L) {
                hasPending = false
                return
            }
            setProgressAsync(
                workDataOf(
                    KEY_PROGRESS_CHANNELS to channels,
                    KEY_PROGRESS_PROGRAMMES to programmes,
                    KEY_BASE_PROGRAMMES to baseProgrammes,
                ),
            )
            // Also push the counts to the shell status pill (independent of WorkManager progress).
            onEmit(channels, programmes)
            lastEmitAtMs = now
            lastChannels = channels
            lastProgrammes = programmes
            hasPending = false
        }
    }

    companion object {
        const val TAG = "EpgSyncWorker"
        /** Enqueue reasons that are not a user's request: these may be skipped when already fresh. */
        private val AUTOMATIC_REASONS = setOf("auto_refresh", "migration_refill")
        private const val PROGRESS_MIN_INTERVAL_MS = 750L
        const val KEY_SOURCE_ID = "sourceId"
        const val KEY_REASON = "reason"
        const val KEY_PROGRESS_CHANNELS = "channels"
        const val KEY_PROGRESS_PROGRAMMES = "programmes"
        const val KEY_BASE_PROGRAMMES = "baseProgrammes"
    }
}
