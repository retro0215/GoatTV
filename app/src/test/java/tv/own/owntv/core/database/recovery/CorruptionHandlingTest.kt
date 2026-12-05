package tv.own.owntv.core.database.recovery

import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteFullException
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * DATA-001: the corruption callback (the original defect: its default closes and DELETES the database), the open
 * gate, error classification and the start-up decision.
 */
class CorruptionHandlingTest {

    @get:Rule val tmp = TemporaryFolder()

    /** Room's callback stand-in: records what reached it. */
    private class RecordingCallback : SupportSQLiteOpenHelper.Callback(38) {
        val calls = mutableListOf<String>()
        override fun onConfigure(db: SupportSQLiteDatabase) { calls += "configure" }
        override fun onCreate(db: SupportSQLiteDatabase) { calls += "create" }
        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) { calls += "upgrade $oldVersion-$newVersion" }
        override fun onOpen(db: SupportSQLiteDatabase) { calls += "open" }
        override fun onCorruption(db: SupportSQLiteDatabase) { calls += "corruption" }
    }

    private fun helperWith(onCorruption: (String?) -> Unit, allowed: () -> Boolean = { true }): Triple<SupportSQLiteOpenHelper, SupportSQLiteOpenHelper.Callback, RecordingCallback> {
        val room = RecordingCallback()
        val captured = slot<SupportSQLiteOpenHelper.Configuration>()
        val inner = mockk<SupportSQLiteOpenHelper>(relaxed = true)
        val delegate = mockk<SupportSQLiteOpenHelper.Factory>()
        every { delegate.create(capture(captured)) } returns inner
        val config = SupportSQLiteOpenHelper.Configuration.builder(mockk(relaxed = true)).name("owntv.db").callback(room).build()
        val helper = PreservingOpenHelperFactory(onCorruption, allowed, delegate).create(config)
        return Triple(helper, captured.captured.callback, room)
    }

    @Test fun `SQLite reporting corruption on an open database deletes nothing - it is recorded for repair`() {
        val reported = mutableListOf<String?>()
        val (_, callback, room) = helperWith({ reported += it })
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        every { db.isOpen } returns true
        every { db.path } returns "/data/owntv.db"
        callback.onCorruption(db)
        // The platform default would list attached databases, close the connection and delete every file.
        verify(exactly = 0) { db.close() }
        verify(exactly = 0) { db.attachedDbs }
        assertFalse("Room's default (delete) never runs", "corruption" in room.calls)
        assertEquals(listOf<String?>("/data/owntv.db"), reported)
    }

    @Test fun `corruption reported while opening deletes nothing either`() {
        var reported = 0
        val (_, callback, _) = helperWith({ reported++ })
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        every { db.isOpen } returns false
        callback.onCorruption(db)
        verify(exactly = 0) { db.close() }
        assertEquals(1, reported)
    }

    @Test fun `every other callback is Room's own (migrations unchanged), and data loss on recovery stays off`() {
        val (_, callback, room) = helperWith({})
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        callback.onConfigure(db); callback.onCreate(db); callback.onUpgrade(db, 37, 38); callback.onOpen(db)
        assertEquals(listOf("configure", "create", "upgrade 37-38", "open"), room.calls)
        assertEquals(38, callback.version)
    }

    @Test fun `no open while a repair is pending - nothing can recreate an empty database`() {
        var allowed = false
        val (helper, _, _) = helperWith({}, { allowed })
        assertThrows(SQLiteException::class.java) { helper.writableDatabase }
        assertThrows(SQLiteException::class.java) { helper.readableDatabase }
        allowed = true
        helper.writableDatabase // delegated
    }

    @Test fun `only genuine corruption leads to repair`() {
        assertEquals(DatabaseFailure.Kind.CORRUPT, DatabaseFailure.classify(SQLiteDatabaseCorruptException()))
        assertEquals(DatabaseFailure.Kind.CORRUPT, DatabaseFailure.classify(RuntimeException("wrapped", RuntimeException("database disk image is malformed (code 11 SQLITE_CORRUPT)"))))
        assertEquals(DatabaseFailure.Kind.CORRUPT, DatabaseFailure.classify(RuntimeException("file is not a database (code 26 SQLITE_NOTADB)")))
        assertEquals(DatabaseFailure.Kind.STORAGE_FULL, DatabaseFailure.classify(SQLiteFullException()))
        assertEquals(DatabaseFailure.Kind.STORAGE_FULL, DatabaseFailure.classify(RuntimeException("database or disk is full (code 13 SQLITE_FULL)")))
        assertEquals(DatabaseFailure.Kind.TEMPORARY, DatabaseFailure.classify(SQLiteDatabaseLockedException()))
        assertEquals(DatabaseFailure.Kind.TEMPORARY, DatabaseFailure.classify(RuntimeException("database is locked (code 5 SQLITE_BUSY)")))
        assertEquals(DatabaseFailure.Kind.MIGRATION, DatabaseFailure.classify(IllegalStateException("A migration from 37 to 38 was required but not found.")))
        assertEquals(DatabaseFailure.Kind.REPAIR_PENDING, DatabaseFailure.classify(RuntimeException(PreservingOpenHelperFactory.GATE_MESSAGE)))
        assertEquals(DatabaseFailure.Kind.OTHER, DatabaseFailure.classify(RuntimeException("something else")))
    }

    @Test fun `start-up decision`() {
        val none = DatabaseRecoveryState.Snapshot()
        assertEquals(RecoveryStartup.Screen.None, RecoveryStartup.decide(none, null))
        assertEquals(RecoveryStartup.Screen.Damaged(DatabaseRecovery.MAX_ATTEMPTS, null), RecoveryStartup.decide(none, SQLiteDatabaseCorruptException()))
        val full = RecoveryStartup.decide(none, SQLiteFullException())
        assertTrue(full is RecoveryStartup.Screen.OpenFailure && full.kind == DatabaseFailure.Kind.STORAGE_FULL)
        val migration = RecoveryStartup.decide(none, IllegalStateException("Migration didn't properly handle: x"))
        assertTrue("a failed migration is never 'repaired'", migration is RecoveryStartup.Screen.OpenFailure && migration.kind == DatabaseFailure.Kind.MIGRATION)
        val pending = DatabaseRecoveryState.Snapshot(phase = DatabaseRecoveryState.Phase.REPAIRING, attempts = 1)
        assertEquals(RecoveryStartup.Screen.Damaged(DatabaseRecovery.MAX_ATTEMPTS - 1, null), RecoveryStartup.decide(pending, null))
        val spent = DatabaseRecoveryState.Snapshot(phase = DatabaseRecoveryState.Phase.FAILED, attempts = 9, outcome = "FAILED")
        assertEquals(RecoveryStartup.Screen.Damaged(0, "FAILED"), RecoveryStartup.decide(spent, null))
    }

    @Test fun `the state file - repeat reports keep the first time and attempts, writes are atomic, the gate follows it`() {
        val dbFile = File(tmp.newFolder("databases"), "owntv.db")
        var t = 5L
        val s = DatabaseRecoveryState(File(dbFile.parentFile, DatabaseRecoveryState.FILE_NAME)) { t }
        assertFalse(s.read().blocksOpen)
        DatabaseRecoveryGate.initAtProcessStart(s); assertTrue(DatabaseRecoveryGate.openAllowed)
        s.markCorruption("sqlite")
        s.write(s.read().copy(attempts = 2))
        t = 99; s.markCorruption("sqlite again")
        assertEquals(5L, s.read().detectedAt); assertEquals(2, s.read().attempts)
        assertFalse(File(dbFile.parentFile, DatabaseRecoveryState.FILE_NAME + ".tmp").exists())
        DatabaseRecoveryGate.initAtProcessStart(s); assertFalse(DatabaseRecoveryGate.openAllowed)
        s.clear(); DatabaseRecoveryGate.initAtProcessStart(s); assertTrue(DatabaseRecoveryGate.openAllowed)
    }

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    @Test fun `wiring - Room uses the preserving factory, the gate is set before Koin, the probe never deletes`() {
        val module = source("di/DatabaseModule.kt")
        assertTrue(module.contains(".openHelperFactory(") && module.contains("PreservingOpenHelperFactory("))
        assertFalse(module.contains("fallbackToDestructiveMigration"))
        val app = source("OwnTVApp.kt")
        assertTrue(app.indexOf("DatabaseRecoveryGate.initAtProcessStart(") in 0 until app.indexOf("startKoin {"))
        val main = source("MainActivity.kt")
        assertFalse("the reset no longer deletes the database", main.contains("deleteDatabase("))
        assertTrue(main.indexOf("recoveryState.read()") in 0 until main.indexOf("try { probeDatabase() }"))
        assertFalse(source("core/database/recovery/AndroidRecoveryEngine.kt").contains("SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)"))
    }
}
