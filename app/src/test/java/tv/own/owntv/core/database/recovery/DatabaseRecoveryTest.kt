package tv.own.owntv.core.database.recovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.database.recovery.DatabaseRecovery.Outcome.Kind
import java.io.File

/**
 * DATA-001 on real SQLite files (xerial) with the real v38 schema and synthetic customer data. Damage is made by
 * overwriting chosen b-tree pages, as a torn eMMC write would. What cannot be shown on the JVM — the platform
 * SQLite raising SQLITE_CORRUPT through its error handler — is covered by the callback test and the device checks.
 */
class DatabaseRecoveryTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var db: File
    private lateinit var state: DatabaseRecoveryState
    private val engine = JdbcRecoveryEngine()
    private var free = 10L * 1024 * 1024 * 1024
    private var now = 1_000L

    private val permanent = DatabaseContents.PERMANENT.toList()
    private val anchors = DatabaseContents.ANCHOR.toList()
    private lateinit var before: Map<String, List<List<Any?>>>

    @Before fun setUp() {
        dir = tmp.newFolder("databases")
        db = File(dir, "owntv.db")
        RecoveryFixture.build(db)
        before = (permanent + anchors).associateWith { RecoveryFixture.dump(db, it) }
        state = DatabaseRecoveryState.forDatabase(db)
        state.markCorruption("sqlite")
    }

    private fun recovery() = DatabaseRecovery(db, state, engine, { free }, { now })

    private fun assertCustomerDataIdentical(except: Set<String> = emptySet()) {
        for (t in permanent + anchors) if (t !in except) assertEquals("table $t", before[t], RecoveryFixture.dump(db, t))
    }

    private fun quarantined(): File = File(dir, state.read().quarantine!!)

    @Test fun `the fixture is a real v38 database with customer data in every permanent table that has rows`() {
        assertEquals("ok", RecoveryFixture.integrity(db))
        for (t in listOf("profiles", "sources", "favorites", "watch_history", "playback_progress", "reminders", "downloads")) {
            assertTrue(t, RecoveryFixture.count(db, t) > 0)
        }
    }

    @Test fun `damaged guide table - every customer record recovered exactly, guide rebuilt later, damaged copy kept unchanged`() {
        RecoveryFixture.destroyPage(db, RecoveryFixture.rootPage(db, "epg_programmes"))
        val damagedSha = RecoveryFixture.sha(db)
        assertNotEquals("ok", engine.quickCheck(db))

        val o = recovery().repair()

        assertEquals(Kind.RECOVERED_CUSTOMER_DATA, o.kind)
        assertCustomerDataIdentical() // profiles incl. PIN hash and Kids flag, playlists and logins, favourites, history…
        assertEquals(0, RecoveryFixture.count(db, "epg_programmes"))
        assertEquals("ok", RecoveryFixture.integrity(db))
        assertEquals(DatabaseRecoveryState.Phase.RECOVERED, state.read().phase)
        assertEquals("the damaged file is kept byte for byte", damagedSha, RecoveryFixture.sha(quarantined()))
        assertTrue(o.report!!.permanentLosses.isEmpty())
    }

    @Test fun `damage inside favorites - unreadable rows are counted and reported, never called a full recovery`() {
        val leaves = RecoveryFixture.childPages(db, "favorites")
        assertTrue("favorites spans several pages", leaves.size >= 4)
        RecoveryFixture.destroyPage(db, leaves[leaves.size / 2])

        val o = recovery().repair()

        assertEquals(Kind.RECOVERED_PARTIAL, o.kind)
        val fav = o.report!!.tables.single { it.table == "favorites" }
        assertEquals(DatabaseSalvage.Status.PARTIAL, fav.status)
        assertTrue(fav.rowsLost > 0)
        assertTrue("rows on intact pages are kept", fav.rowsCopied > before.getValue("favorites").size / 2)
        // Every recovered favourite is an exact original row, still on its own profile.
        assertTrue(before.getValue("favorites").containsAll(RecoveryFixture.dump(db, "favorites")))
        assertCustomerDataIdentical(except = setOf("favorites"))
        assertEquals("favorites", state.read().lost)
        assertEquals("ok", RecoveryFixture.integrity(db))
    }

    @Test fun `a lost category clears the channel reference (SET NULL) - channels and their favourites stay`() {
        RecoveryFixture.destroyPage(db, RecoveryFixture.rootPage(db, "categories"))
        val o = recovery().repair()
        assertEquals(Kind.RECOVERED_CATALOG_PARTIAL, o.kind)
        assertEquals(0, RecoveryFixture.count(db, "categories"))
        assertEquals(300, RecoveryFixture.count(db, "channels"))
        assertEquals(0L, RecoveryFixture.connect(db).use { c -> c.createStatement().use { it.executeQuery("SELECT count(*) FROM channels WHERE categoryId IS NOT NULL").use { r -> r.next(); r.getLong(1) } } })
        assertCustomerDataIdentical(except = setOf("categories", "channels", "movies"))
    }

    @Test fun `an unreadable file is kept unchanged in place - a safe failure, not a wipe`() {
        RecoveryFixture.destroyHeader(db)
        val sha = RecoveryFixture.sha(db)
        val o = recovery().repair()
        assertEquals(Kind.FAILED, o.kind)
        assertTrue(db.exists())
        assertEquals(sha, RecoveryFixture.sha(db))
        assertEquals(DatabaseRecoveryState.Phase.FAILED, state.read().phase)
        assertTrue(state.read().blocksOpen)
        assertEquals("no copy left behind", setOf("owntv.db", DatabaseRecoveryState.FILE_NAME), dir.list()!!.filterNot { it.endsWith("-wal") || it.endsWith("-shm") }.toSet())
    }

    @Test fun `low storage - nothing changes, the attempt is not counted, the damage report stays`() {
        RecoveryFixture.destroyPage(db, RecoveryFixture.rootPage(db, "epg_programmes"))
        val sha = RecoveryFixture.sha(db)
        free = 1024
        val o = recovery().repair()
        assertEquals(Kind.LOW_STORAGE, o.kind)
        assertTrue(o.neededBytes >= db.length())
        assertEquals(sha, RecoveryFixture.sha(db))
        assertEquals(0, state.read().attempts)
        assertEquals(DatabaseRecoveryState.Phase.CORRUPTION_DETECTED, state.read().phase)
        assertEquals(0, engine.createFreshCalls)
        free = 10L * 1024 * 1024 * 1024
        assertEquals(Kind.RECOVERED_CUSTOMER_DATA, recovery().repair().kind)
    }

    @Test fun `a stale report on a healthy file - no damage, nothing rebuilt, state cleared`() {
        val sha = RecoveryFixture.sha(db)
        assertEquals(Kind.NO_DAMAGE, recovery().repair().kind)
        assertEquals(sha, RecoveryFixture.sha(db))
        assertEquals(0, engine.createFreshCalls)
        assertEquals(DatabaseRecoveryState.Phase.NONE, state.read().phase)
    }

    @Test fun `at most MAX_ATTEMPTS repairs - then it stops, without touching the file`() {
        RecoveryFixture.destroyHeader(db)
        val sha = RecoveryFixture.sha(db)
        repeat(DatabaseRecovery.MAX_ATTEMPTS) { assertEquals(Kind.FAILED, recovery().repair().kind) }
        assertEquals(Kind.GAVE_UP, recovery().repair().kind)
        assertEquals(Kind.GAVE_UP, recovery().repair().kind)
        assertEquals(sha, RecoveryFixture.sha(db))
        assertEquals(DatabaseRecovery.MAX_ATTEMPTS, state.read().attempts)
    }

    @Test fun `a failed rebuild restores the damaged file to its place`() {
        RecoveryFixture.destroyPage(db, RecoveryFixture.rootPage(db, "epg_programmes"))
        val sha = RecoveryFixture.sha(db)
        engine.failCreate = true
        assertEquals(Kind.FAILED, recovery().repair().kind)
        assertEquals(sha, RecoveryFixture.sha(db))
        assertFalse(File(dir, "owntv.db" + DatabaseRecovery.FRESH_SUFFIX).exists())
    }

    @Test fun `killed after moving the damaged file aside - the next start finishes the repair`() {
        RecoveryFixture.destroyPage(db, RecoveryFixture.rootPage(db, "epg_programmes"))
        val base = DatabaseRecovery.quarantineName(now)
        DatabaseRecovery.renameSet(db, File(dir, base))
        state.write(state.read().copy(phase = DatabaseRecoveryState.Phase.REPAIRING, attempts = 1, quarantine = base))
        assertFalse(db.exists())
        // Half-built copy from the killed run.
        File(dir, "owntv.db" + DatabaseRecovery.FRESH_SUFFIX).writeText("partial")

        assertEquals(Kind.RECOVERED_CUSTOMER_DATA, recovery().repair().kind)
        assertCustomerDataIdentical()
    }

    @Test fun `killed right after the swap - the recorded outcome is reported, nothing is rebuilt`() {
        RecoveryFixture.destroyPage(db, RecoveryFixture.rootPage(db, "epg_programmes"))
        // The process dies at the final state write (after the swap).
        val dying = object : DatabaseRecoveryState(File(dir, DatabaseRecoveryState.FILE_NAME), { now }) {
            override fun write(s: Snapshot) {
                if (s.phase == Phase.RECOVERED) throw IllegalStateException("killed")
                super.write(s)
            }
        }
        runCatching { DatabaseRecovery(db, dying, engine, { free }, { now }).repair() }
        assertEquals(DatabaseRecoveryState.Phase.REPAIRING, state.read().phase)
        assertTrue(db.exists())
        val calls = engine.createFreshCalls
        assertEquals(Kind.RECOVERED_CUSTOMER_DATA, recovery().repair().kind)
        assertEquals(calls, engine.createFreshCalls)
        assertCustomerDataIdentical()
    }

    @Test fun `a file from another schema version is not blindly copied`() {
        RecoveryFixture.connect(db).use { c -> c.createStatement().use { it.executeUpdate("PRAGMA user_version = 37") } }
        RecoveryFixture.destroyPage(db, RecoveryFixture.rootPage(db, "epg_programmes"))
        val sha = RecoveryFixture.sha(db)
        assertEquals(Kind.FAILED, recovery().repair().kind)
        assertEquals(sha, RecoveryFixture.sha(db))
    }

    @Test fun `start fresh moves the database aside - nothing is deleted`() {
        val sha = RecoveryFixture.sha(db)
        val base = recovery().startFreshKeepingCopy()!!
        assertFalse(db.exists())
        assertEquals(sha, RecoveryFixture.sha(File(dir, base)))
        assertEquals(DatabaseRecoveryState.Phase.NONE, state.read().phase)
    }

    @Test fun `the outcome is shown once, then the state is cleared`() {
        RecoveryFixture.destroyPage(db, RecoveryFixture.rootPage(db, "epg_programmes"))
        recovery().repair()
        val shown = RecoveryStartup.decide(state.read(), null)
        assertEquals(RecoveryStartup.Screen.Result(Kind.RECOVERED_CUSTOMER_DATA.name, null), shown)
        recovery().acknowledge()
        assertEquals(RecoveryStartup.Screen.None, RecoveryStartup.decide(state.read(), null))
    }

    @Test fun `an interrupted compaction (VACUUM stopped by SQLite's interrupt) leaves the database intact and complete`() {
        RecoveryFixture.connect(db).use { c -> c.createStatement().use { it.executeUpdate("DELETE FROM epg_programmes WHERE id % 2 = 0") } }
        val programmes = RecoveryFixture.count(db, "epg_programmes")
        var interrupted = false
        RecoveryFixture.connect(db).use { c ->
            val st = c.createStatement()
            val stopper = Thread { Thread.sleep(5); runCatching { st.cancel() } }.apply { start() }
            interrupted = runCatching { st.executeUpdate("VACUUM") }.isFailure
            stopper.join()
            st.close()
        }
        assertEquals("ok", RecoveryFixture.integrity(db))
        assertEquals(programmes, RecoveryFixture.count(db, "epg_programmes"))
        assertCustomerDataIdentical()
        // Whether or not the interrupt landed before VACUUM finished, nothing was lost (logged for the record).
        println("VACUUM interrupted=$interrupted")
    }

    @Test fun `an interrupted write leaves no partial transaction and an intact database (SQLite atomic commit)`() {
        val favs = RecoveryFixture.count(db, "favorites")
        RecoveryFixture.connect(db).use { c ->
            c.autoCommit = false
            repeat(100) { i -> RecoveryFixture.insert(c, "favorites", mapOf("profileId" to 1L, "itemId" to 90_000L + i, "mediaType" to "LIVE"), 90_000L + i) }
            // connection dropped without commit (process killed)
        }
        assertEquals(favs, RecoveryFixture.count(db, "favorites"))
        assertEquals("ok", RecoveryFixture.integrity(db))
    }
}
