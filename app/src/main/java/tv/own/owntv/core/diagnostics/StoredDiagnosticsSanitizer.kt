package tv.own.owntv.core.diagnostics

import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.player.LiveDiagnosticsLog
import tv.own.owntv.player.PlaybackErrorLog

/**
 * 4.6.6: diagnostics written by older builds were redacted with older [SensitiveText] rules, and a CDN session
 * token in a long path segment (or a signed query) passed through them. This re-redacts everything those builds
 * persisted, once per [RULES_VERSION], or deletes what it cannot re-redact:
 *  - `filesDir/diagnostics/` (the live diagnostics rolling file, [LiveDiagnosticsLog]), on its writer thread;
 *  - `filesDir/playback_errors.json` ([PlaybackErrorLog]), every string field, on its IO thread;
 *  - the exported playback report: the app's external files fallback, the public Download file on Android 8–9,
 *    and the app's own MediaStore Download entry on Android 10+.
 *
 * Failure-safe and bounded: one low-priority daemon thread started [START_DELAY_MS] after launch (never the main
 * thread, never in the start-up path), files over [MAX_BYTES] are deleted unread, a file that can't be parsed or
 * rewritten is deleted, and nothing here can throw out. The pass is marked done only after the app-private files
 * were handled, so an interrupted pass simply runs again at the next start (it is idempotent).
 */
object StoredDiagnosticsSanitizer {
    /** Bump when [SensitiveText] gains rules that files written by older builds predate. */
    const val RULES_VERSION = 1

    internal const val MAX_BYTES = 2L * 1024 * 1024
    internal const val START_DELAY_MS = 10_000L
    private const val WAIT_MS = 30_000L
    private const val PREFS = "owntv_diagnostics_sanitizer"
    private const val KEY_VERSION = "sanitized_rules_version"
    private const val TAG = "DiagSanitizer"
    private const val TMP_SUFFIX = ".sanitize.tmp"

    enum class Outcome { ABSENT, CLEAN, REWRITTEN, DELETED, FAILED }

    /** Fire-and-forget from Application.onCreate. Never blocks and never throws. */
    fun startOnce(context: Context) {
        val app = context.applicationContext ?: return
        runCatching {
            Thread({
                runCatching {
                    Thread.sleep(START_DELAY_MS)
                    runIfNeeded(app)
                }
            }, "OwnTV-diag-sanitize").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }.start()
        }
    }

    /** The pass itself (on the calling thread); a no-op once [RULES_VERSION] is recorded. */
    internal fun runIfNeeded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_VERSION, 0) >= RULES_VERSION) return
        val outcomes = ArrayList<Outcome?>()
        val diagnosticsDir = LiveDiagnosticsLog.directory(context)
        outcomes += LiveDiagnosticsLog.onWriterThread(WAIT_MS) { sanitizeDirectory(diagnosticsDir) }
        outcomes += PlaybackErrorLog.onIoThread(WAIT_MS) { sanitizeErrorLog(PlaybackErrorLog.file(context)) }
        val privateDone = outcomes.none { it == null || it == Outcome.FAILED }
        // Exported reports: best effort, they may live on storage this app can no longer reach.
        outcomes += runCatching { sanitizeTextFile(PlaybackErrorLog.fallbackExportFile(context)) }.getOrNull()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            outcomes += runCatching { sanitizeMediaStoreExport(context) }.getOrNull()
        } else {
            outcomes += runCatching { sanitizeTextFile(PlaybackErrorLog.legacyDownloadsExportFile()) }.getOrNull()
        }
        if (privateDone) prefs.edit().putInt(KEY_VERSION, RULES_VERSION).apply()
        val counts = outcomes.groupingBy { it?.name ?: "TIMEOUT" }.eachCount()
        SafeLog.i(TAG, "stored diagnostics re-redacted (rules v$RULES_VERSION): $counts done=$privateDone")
    }

    /** Every regular file in [dir] (the rolling diagnostics file and any leftover), as text. */
    internal fun sanitizeDirectory(dir: File, maxBytes: Long = MAX_BYTES): Outcome = try {
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        val results = files.map { f ->
            if (f.name.endsWith(TMP_SUFFIX)) delete(f) else sanitizeTextFile(f, maxBytes)
        }
        when {
            results.isEmpty() -> Outcome.ABSENT
            Outcome.FAILED in results -> Outcome.FAILED
            Outcome.DELETED in results -> Outcome.DELETED
            Outcome.REWRITTEN in results -> Outcome.REWRITTEN
            else -> Outcome.CLEAN
        }
    } catch (t: Throwable) {
        Outcome.FAILED
    }

    /** A plain-text diagnostic file, re-redacted line by line; deleted if too big or unreadable. */
    internal fun sanitizeTextFile(file: File, maxBytes: Long = MAX_BYTES): Outcome =
        sanitize(file, maxBytes) { text -> text.split('\n').joinToString("\n") { SensitiveText.redact(it) } }

    /**
     * The playback error log: every string field of every entry re-redacted. Not plain text, because JSON
     * escapes `/` as `\/` and a URL in it would not look like one to the rules. Unparseable: deleted.
     */
    internal fun sanitizeErrorLog(file: File, maxBytes: Long = MAX_BYTES): Outcome = sanitize(file, maxBytes, ::redactErrorLogJson)

    internal fun redactErrorLogJson(text: String): String {
        val arr = JSONArray(text)
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue // a stray non-entry value carries nothing worth keeping
            val clean = JSONObject()
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = o.opt(k)
                clean.put(k, if (v is String) SensitiveText.redact(v) else v)
            }
            out.put(clean)
        }
        return out.toString()
    }

    private fun sanitize(file: File, maxBytes: Long, transform: (String) -> String): Outcome {
        if (!file.isFile) return Outcome.ABSENT
        return try {
            if (!SensitiveText.available || file.length() > maxBytes) return delete(file)
            val text = file.readText()
            val clean = transform(text)
            if (clean.contains(SensitiveText.WITHHELD) && !text.contains(SensitiveText.WITHHELD)) return delete(file)
            if (clean == text) return Outcome.CLEAN
            val tmp = File(file.parentFile, file.name + TMP_SUFFIX)
            tmp.writeText(clean)
            if (!tmp.renameTo(file) && !(file.delete() && tmp.renameTo(file))) {
                tmp.delete()
                return delete(file)
            }
            Outcome.REWRITTEN
        } catch (t: Throwable) {
            delete(file)
        }
    }

    private fun delete(file: File): Outcome =
        if (runCatching { file.delete() || !file.exists() }.getOrDefault(false)) Outcome.DELETED else Outcome.FAILED

    /** Android 10+: the report export() wrote to Download through MediaStore (only the app's own entry is visible). */
    @android.annotation.SuppressLint("InlinedApi")
    private fun sanitizeMediaStoreExport(context: Context): Outcome {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uris = resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(PlaybackErrorLog.EXPORT_FILE_NAME, "${Environment.DIRECTORY_DOWNLOADS}/"),
            null,
        )?.use { c ->
            buildList { while (c.moveToNext()) add(android.content.ContentUris.withAppendedId(collection, c.getLong(0))) }
        }.orEmpty()
        if (uris.isEmpty()) return Outcome.ABSENT
        var result = Outcome.CLEAN
        for (uri in uris) {
            val outcome = try {
                val bytes = resolver.openInputStream(uri)?.use { it.readNBytesCompat(MAX_BYTES + 1) }
                    ?: error("unreadable")
                if (bytes.size > MAX_BYTES || !SensitiveText.available) error("too large or no rules")
                val text = String(bytes)
                val clean = text.split('\n').joinToString("\n") { SensitiveText.redact(it) }
                if (clean == text) {
                    Outcome.CLEAN
                } else {
                    resolver.openOutputStream(uri, "wt")?.use { it.write(clean.toByteArray()) } ?: error("unwritable")
                    Outcome.REWRITTEN
                }
            } catch (t: Throwable) {
                if (runCatching { resolver.delete(uri, null, null) > 0 }.getOrDefault(false)) Outcome.DELETED else Outcome.FAILED
            }
            if (outcome.ordinal > result.ordinal) result = outcome
        }
        return result
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (total < limit) {
            val n = read(buf, 0, minOf(buf.size.toLong(), limit - total).toInt())
            if (n < 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}
