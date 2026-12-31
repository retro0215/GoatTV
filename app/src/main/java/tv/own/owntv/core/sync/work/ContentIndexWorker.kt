package tv.own.owntv.core.sync.work

import android.content.Context
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import tv.own.owntv.core.sync.ImportFinalizer
import tv.own.owntv.core.diagnostics.SafeLog

class ContentIndexWorker(
    context: Context,
    params: WorkerParameters,
    private val importFinalizer: ImportFinalizer,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val reason = inputData.getString(KEY_REASON) ?: "unknown"
        val startedAt = SystemClock.elapsedRealtime()
        SafeLog.i(TAG, "Starting content index build reason=$reason")
        importFinalizer.ensureContentIndexes()
        SafeLog.i(TAG, "Content index build finished reason=$reason ms=${SystemClock.elapsedRealtime() - startedAt}")
        return Result.success()
    }

    companion object {
        const val TAG = "ContentIndexWorker"
        const val KEY_REASON = "reason"
        fun workName(): String = "content-index-build"
    }
}
