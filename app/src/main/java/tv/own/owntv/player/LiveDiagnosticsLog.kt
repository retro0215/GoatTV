package tv.own.owntv.player

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import tv.own.owntv.BuildConfig

/**
 * Bounded ring buffer + rolling file for Live TV (ExoPlayer) playback diagnostics. A hang can happen at any
 * time, and this device's vendor PQ/AI logging floods logcat fast enough that OwnTV's own lines don't survive
 * to a bugreport — so this keeps its own bounded record independent of Logcat.
 *
 * Enabled by default in debug builds, disabled by default in release. Callers redact URLs/credentials before
 * passing text in, and [event] runs [tv.own.owntv.core.diagnostics.SensitiveText] again before storing it.
 *
 * BUG-035: the one SimpleDateFormat (not thread-safe) was used outside the lock by every engine thread, and each
 * event opened, appended and closed the file on the caller's thread — mostly Main, many times a second while a
 * stream misbehaves. Now the timestamp is taken and the line queued under one lock (thread-safe, and the ring, the
 * queue and the file keep the same order), and a single background writer appends queued lines in batches. The
 * queue is bounded ([MAX_PENDING]): if the writer falls behind, the oldest queued lines are dropped and the file
 * says how many. A failing write (full storage) costs only the file copy; the in-memory ring is kept regardless.
 */
object LiveDiagnosticsLog {
    const val TAG = "OwnTV-LivePreviewEngine"

    @Volatile var enabled: Boolean = BuildConfig.DEBUG || BuildConfig.DIAGNOSTIC_BUILD

    private const val MAX_EVENTS = 1000
    private const val MAX_FILE_BYTES = 256 * 1024L
    /** Lines waiting for the writer; beyond this the oldest are dropped (counted). */
    internal const val MAX_PENDING = 2000
    private val ring = ArrayDeque<String>()
    private val pending = ArrayDeque<String>()
    private var droppedPending = 0
    private var drainScheduled = false
    private val lock = Any()
    /** Only ever used while holding [lock]. */
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var logFile: File? = null

    private val backgroundWriter: Executor by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "OwnTV-diagnostics").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    }
    @Volatile private var writer: Executor? = null

    /** Call once with an app [Context] so events can be flushed to [file]. Safe to call repeatedly. */
    fun init(context: Context) {
        if (logFile != null) return
        runCatching {
            val dir = directory(context).apply { mkdirs() }
            logFile = File(dir, "live_diagnostics.log")
        }
    }

    /** Tests: write to [file] through [executor] instead of the app's file and background thread. */
    internal fun useForTest(file: File?, executor: Executor?) {
        synchronized(lock) {
            logFile = file
            writer = executor
            ring.clear(); pending.clear(); droppedPending = 0; drainScheduled = false
        }
    }

    /** Record one diagnostic line. Always kept in the in-memory ring; also written to Logcat + the rolling
     *  file when [enabled]. Callers redact already; [raw] is redacted again here as the backstop for the
     *  ring, Logcat and the file (4.6.0). Never touches the disk on the caller's thread. */
    fun event(raw: String) {
        val message = tv.own.owntv.core.diagnostics.SensitiveText.redact(raw)
        var schedule = false
        synchronized(lock) {
            val line = "${timeFmt.format(Date())} $message"
            ring.addLast(line)
            while (ring.size > MAX_EVENTS) ring.pollFirst()
            if (enabled && logFile != null) {
                pending.addLast(line)
                while (pending.size > MAX_PENDING) { pending.pollFirst(); droppedPending++ }
                if (!drainScheduled) { drainScheduled = true; schedule = true }
            }
        }
        if (enabled) android.util.Log.i(TAG, message)
        if (schedule) {
            val runner = writer ?: backgroundWriter
            runCatching { runner.execute(::drain) }.onFailure { synchronized(lock) { drainScheduled = false } }
        }
    }

    /** Writer thread: append everything queued, oldest first, until the queue is empty. */
    private fun drain() {
        while (true) {
            val batch: List<String>
            val dropped: Int
            synchronized(lock) {
                if (pending.isEmpty()) { drainScheduled = false; return }
                batch = pending.toList()
                pending.clear()
                dropped = droppedPending
                droppedPending = 0
            }
            val lines = if (dropped > 0) listOf("-- $dropped diagnostic lines dropped (writer behind) --") + batch else batch
            writeLines(lines)
        }
    }

    private fun writeLines(lines: List<String>) {
        val f = logFile ?: return
        runCatching {
            if (f.exists() && f.length() > MAX_FILE_BYTES) {
                val kept = f.readLines().takeLast(MAX_EVENTS / 2)
                f.writeText(kept.joinToString("\n") + "\n")
            }
            f.appendText(lines.joinToString("\n") + "\n")
        }
    }

    /** Oldest-first snapshot of the in-memory ring buffer (e.g. for an in-app export action). */
    fun snapshot(): String = synchronized(lock) { ring.joinToString("\n") }

    /**
     * Runs [task] on the writer thread, after every line already queued, so it never races an append (the
     * 4.6.6 stored-diagnostics sanitizer rewrites the file there). Waits at most [timeoutMs]; null on timeout.
     */
    internal fun <T> onWriterThread(timeoutMs: Long, task: () -> T): T? {
        val job = java.util.concurrent.FutureTask(task)
        (writer ?: backgroundWriter).execute(job)
        return runCatching { job.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
    }

    /** The directory [init] keeps the rolling file in. */
    fun directory(context: Context): File = File(context.filesDir, "diagnostics")

    /** Path of the rolling diagnostic file on disk, once [init] has run. */
    fun file(): File? = logFile
}
