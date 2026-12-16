package tv.own.owntv.core.sync.work

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import org.koin.core.context.GlobalContext
import tv.own.owntv.core.download.DownloadWorker

class KoinWorkerFactory : WorkerFactory() {
    override fun createWorker(
        appContext: Context,
        workerClassName: String,
        workerParameters: WorkerParameters,
    ): ListenableWorker? {
        // PERF-STARTUP-WORKER: while the UI starts, build nothing under Koin's lock before the first screen's warm-up has.
        tv.own.owntv.core.startup.StartupGate.awaitForWorker()
        val koin = GlobalContext.get()
        return when (workerClassName) {
            EpgSyncWorker::class.java.name -> EpgSyncWorker(
                appContext,
                workerParameters,
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
            )
            EpgAutoRefreshWorker::class.java.name -> EpgAutoRefreshWorker(appContext, workerParameters, koin.get())
            tv.own.owntv.core.storage.StorageMaintenanceWorker::class.java.name ->
                tv.own.owntv.core.storage.StorageMaintenanceWorker(appContext, workerParameters, koin.get())
            TrendingRefreshWorker::class.java.name -> TrendingRefreshWorker(
                appContext,
                workerParameters,
                koin.get(),
                koin.get(),
                koin.get(),
            )
            CatalogSyncWorker::class.java.name -> CatalogSyncWorker(
                appContext,
                workerParameters,
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
                koin.get(),
            )
            CatalogTitleBackfillWorker::class.java.name -> CatalogTitleBackfillWorker(
                appContext,
                workerParameters,
                koin.get(),
            )
            ContentIndexWorker::class.java.name -> ContentIndexWorker(
                appContext,
                workerParameters,
                koin.get(),
            )
            DownloadWorker::class.java.name -> DownloadWorker(
                appContext,
                workerParameters,
                koin.get(),
                koin.get(),
            )
            ReminderRescheduleWorker::class.java.name -> ReminderRescheduleWorker(appContext, workerParameters, koin.get())
            ReminderWorker::class.java.name -> ReminderWorker(
                appContext,
                workerParameters,
                koin.get(),
            )
            else -> null
        }
    }
}
