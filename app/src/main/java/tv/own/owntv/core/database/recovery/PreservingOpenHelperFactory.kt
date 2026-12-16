package tv.own.owntv.core.database.recovery

import android.database.sqlite.SQLiteException
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * DATA-001 root cause: Room installs no corruption callback, so `SupportSQLiteOpenHelper.Callback.onCorruption`'s
 * default runs — and it DELETES the whole database file (and any attached one) the moment SQLite reports
 * `SQLITE_CORRUPT`/`SQLITE_NOTADB`, whether the damage is in the 1M-row guide table or anywhere else, and whether
 * the file is being opened or already open. The next start then finds no file and Room creates an empty one:
 * profiles, playlists and logins, favourites, history, progress, reminders and downloads silently gone, with no
 * recovery screen (the open "succeeds").
 *
 * This factory wraps the normal framework helper and changes exactly two things:
 *  - [SupportSQLiteOpenHelper.Callback.onCorruption] records the report ([onCorruption]) and deletes nothing.
 *    During an open, SQLite's own retry then fails again and the error reaches the recovery screen; during a
 *    session the failing query throws as before, and the next start shows the recovery screen.
 *  - Opening is refused while [openAllowed] is false (a damaged file pending repair, or a repair running), so no
 *    component can create an empty database in its place.
 * Everything else (migrations, the open callbacks, journal mode, `allowDataLossOnRecovery = false`) is the same.
 */
class PreservingOpenHelperFactory(
    private val onCorruption: (path: String?) -> Unit,
    private val openAllowed: () -> Boolean,
    private val delegate: SupportSQLiteOpenHelper.Factory = FrameworkSQLiteOpenHelperFactory(),
) : SupportSQLiteOpenHelper.Factory {

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val wrapped = PreservingCallback(configuration.callback, onCorruption)
        val config = SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
            .name(configuration.name)
            .callback(wrapped)
            .noBackupDirectory(configuration.useNoBackupDirectory)
            .allowDataLossOnRecovery(false)
            .build()
        return GatedOpenHelper(delegate.create(config), openAllowed)
    }

    /** Delegates every callback to Room's, except corruption. */
    internal class PreservingCallback(
        private val room: SupportSQLiteOpenHelper.Callback,
        private val onCorruption: (path: String?) -> Unit,
    ) : SupportSQLiteOpenHelper.Callback(room.version) {
        override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)
        override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)
        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = room.onUpgrade(db, oldVersion, newVersion)
        override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = room.onDowngrade(db, oldVersion, newVersion)
        override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)

        override fun onCorruption(db: SupportSQLiteDatabase) {
            // Deliberately NOT super.onCorruption: that closes and deletes the file.
            val path = runCatching { db.path }.getOrNull()
            Log.e(TAG, "SQLite reported corruption; the database file is kept for repair")
            runCatching { onCorruption(path) }.onFailure { SafeLog.e(TAG, "corruption marker not written", it) }
        }
    }

    /** Refuses to open while [openAllowed] is false; otherwise a transparent delegate. */
    internal class GatedOpenHelper(
        private val helper: SupportSQLiteOpenHelper,
        private val openAllowed: () -> Boolean,
    ) : SupportSQLiteOpenHelper by helper {
        override val writableDatabase: SupportSQLiteDatabase get() { checkGate(); return helper.writableDatabase }
        override val readableDatabase: SupportSQLiteDatabase get() { checkGate(); return helper.readableDatabase }
        private fun checkGate() {
            if (!openAllowed()) throw SQLiteException(GATE_MESSAGE)
        }
    }

    companion object {
        private const val TAG = "DbRecovery"
        const val GATE_MESSAGE = "database repair pending"
    }
}
