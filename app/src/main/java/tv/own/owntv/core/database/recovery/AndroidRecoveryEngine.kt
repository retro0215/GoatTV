package tv.own.owntv.core.database.recovery

import android.content.Context
import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.RoomDatabase
import tv.own.owntv.core.database.OwnTVDatabase
import java.io.File

/**
 * [DatabaseRecovery.Engine] on the platform SQLite. Every connection here uses [KEEP_FILES], an error handler
 * that does nothing: the framework's default handler deletes a database (and every attached one) on the first
 * corruption report, which would destroy the very file being recovered.
 */
class AndroidRecoveryEngine(private val context: Context) : DatabaseRecovery.Engine {

    override fun quickCheck(file: File): String? = runCatching {
        open(file).use { it.strings("PRAGMA quick_check").firstOrNull() }
    }.getOrNull()

    override fun createFresh(file: File) {
        // Room's own create path, so the schema, indexes, FTS triggers and identity hash are exactly the app's.
        // TRUNCATE journal: one connection for the copy (ATTACH and WAL do not mix); Room switches it to WAL on
        // the next normal open.
        val fresh = Room.databaseBuilder(context, OwnTVDatabase::class.java, file.name)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .openHelperFactory(PreservingOpenHelperFactory(onCorruption = {}, openAllowed = { true }))
            .build()
        try {
            fresh.openHelper.writableDatabase
        } finally {
            fresh.close()
        }
    }

    override fun open(file: File): RecoveryDb {
        val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE, KEEP_FILES)
        return object : RecoveryDb {
            override fun exec(sql: String, vararg args: Any?) {
                if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, args)
            }

            override fun rows(sql: String): List<List<Any?>> = db.rawQuery(sql, null).use { c ->
                buildList {
                    while (c.moveToNext()) add((0 until c.columnCount).map { i -> value(c, i) })
                }
            }

            override fun close() = db.close()
        }
    }

    private fun value(c: Cursor, i: Int): Any? = when (c.getType(i)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
        Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
        else -> c.getString(i)
    }

    companion object {
        val KEEP_FILES = DatabaseErrorHandler { /* never delete: recovery reads damaged files, it does not discard them */ }

        fun forApp(context: Context): DatabaseRecovery {
            val dbFile = context.getDatabasePath(OwnTVDatabase.NAME)
            return DatabaseRecovery(
                dbFile = dbFile,
                state = DatabaseRecoveryState.forDatabase(dbFile),
                engine = AndroidRecoveryEngine(context),
                usableBytes = { tv.own.owntv.core.storage.CompactionPolicy.volumeFreeBytes(dbFile.parentFile) },
            )
        }
    }
}

/**
 * DATA-001: what an error from opening or using the database means. Only genuine corruption leads to repair;
 * a full disk, a busy or locked file, an I/O hiccup or a migration problem never does (they are retried, or
 * reported, with the file untouched).
 */
object DatabaseFailure {
    enum class Kind { CORRUPT, STORAGE_FULL, TEMPORARY, MIGRATION, REPAIR_PENDING, OTHER }

    fun classify(error: Throwable): Kind {
        val chain = generateSequence(error) { it.cause.takeIf { c -> c !== it } }.take(8).toList()
        fun msg(t: Throwable) = t.message.orEmpty()
        return when {
            chain.any { it is android.database.sqlite.SQLiteDatabaseCorruptException } -> Kind.CORRUPT
            chain.any { msg(it).contains("SQLITE_CORRUPT") || msg(it).contains("SQLITE_NOTADB") ||
                msg(it).contains("file is not a database") || msg(it).contains("malformed") } -> Kind.CORRUPT
            chain.any { it is android.database.sqlite.SQLiteFullException || msg(it).contains("SQLITE_FULL") ||
                msg(it).contains("disk is full") } -> Kind.STORAGE_FULL
            chain.any { msg(it).contains(PreservingOpenHelperFactory.GATE_MESSAGE) } -> Kind.REPAIR_PENDING
            chain.any { it is android.database.sqlite.SQLiteDatabaseLockedException || it is android.database.sqlite.SQLiteDiskIOException ||
                msg(it).contains("SQLITE_BUSY") || msg(it).contains("database is locked") || msg(it).contains("SQLITE_IOERR") } -> Kind.TEMPORARY
            chain.any { it is IllegalStateException && msg(it).contains("igration", ignoreCase = false) } -> Kind.MIGRATION
            else -> Kind.OTHER
        }
    }
}

/** What the app shows before anything else, from the recovery state and the database probe. Pure, for tests. */
object RecoveryStartup {
    sealed interface Screen {
        data object None : Screen
        /** Damage reported (now or earlier) or a repair interrupted: offer Repair. */
        data class Damaged(val attemptsLeft: Int, val lastOutcome: String?) : Screen
        /** A repair finished: show its honest outcome once. */
        data class Result(val outcome: String?, val lost: String?) : Screen
        /** The database could not be opened for a reason that is not damage: retry, nothing is changed. */
        data class OpenFailure(val kind: DatabaseFailure.Kind, val message: String?) : Screen
    }

    fun decide(state: DatabaseRecoveryState.Snapshot, probeError: Throwable?): Screen = when {
        state.phase == DatabaseRecoveryState.Phase.RECOVERED -> Screen.Result(state.outcome, state.lost)
        state.blocksOpen -> Screen.Damaged((DatabaseRecovery.MAX_ATTEMPTS - state.attempts).coerceAtLeast(0), state.outcome)
        probeError == null -> Screen.None
        else -> when (val kind = DatabaseFailure.classify(probeError)) {
            DatabaseFailure.Kind.CORRUPT -> Screen.Damaged(DatabaseRecovery.MAX_ATTEMPTS, null)
            else -> Screen.OpenFailure(kind, probeError.message ?: probeError.javaClass.simpleName)
        }
    }
}
