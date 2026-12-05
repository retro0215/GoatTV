package tv.own.owntv.core.database

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import io.mockk.every
import io.mockk.mockk
import java.sql.Connection
import java.security.MessageDigest

/**
 * Room's [SupportSQLiteDatabase] over a JDBC connection (xerial SQLite), so the app's REAL migration and
 * [OwnTVDatabase.healSchema] code runs on the JVM. Only what migrations and the heal call is provided: `execSQL(sql)`
 * and `query(sql[, args])` with a materialised cursor. Anything else fails loudly (a strict mock), so a migration
 * that starts using another call cannot pass by accident. Desktop SQLite, not the Android platform's: Room's own
 * schema validation and the platform SQLite run in the instrumented OwnTVDatabaseMigrationTest.
 */
object JdbcSupportDatabase {

    fun wrap(c: Connection, beforeExec: (String) -> Unit = {}): SupportSQLiteDatabase {
        val db = mockk<SupportSQLiteDatabase>()
        every { db.execSQL(any<String>()) } answers {
            val sql = firstArg<String>()
            beforeExec(sql)
            c.createStatement().use { it.execute(sql) }
        }
        every { db.query(any<String>()) } answers { cursor(c, firstArg(), emptyArray()) }
        every { db.query(any<String>(), any<Array<out Any?>>()) } answers { cursor(c, firstArg(), secondArg()) }
        return db
    }

    private fun cursor(c: Connection, sql: String, args: Array<out Any?>): Cursor {
        val (names, rows) = c.prepareStatement(sql).use { st ->
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs ->
                val n = rs.metaData.columnCount
                (1..n).map { rs.metaData.getColumnLabel(it) } to buildList { while (rs.next()) add((1..n).map { rs.getObject(it) }) }
            }
        }
        var pos = -1
        val cur = mockk<Cursor>()
        every { cur.moveToFirst() } answers { pos = 0; rows.isNotEmpty() }
        every { cur.moveToNext() } answers { pos++; pos < rows.size }
        every { cur.getColumnIndex(any()) } answers { names.indexOf(firstArg<String>()) }
        every { cur.getString(any()) } answers { rows[pos][firstArg<Int>()]?.toString() }
        every { cur.getInt(any()) } answers { (rows[pos][firstArg<Int>()] as Number).toInt() }
        every { cur.getLong(any()) } answers { (rows[pos][firstArg<Int>()] as Number).toLong() }
        every { cur.close() } answers { }
        return cur
    }

    // ---- inspection helpers ------------------------------------------------------------------------------

    fun strings(c: Connection, sql: String): List<String> = c.createStatement().use { st ->
        st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
    }

    fun long(c: Connection, sql: String): Long = c.createStatement().use { st -> st.executeQuery(sql).use { it.next(); it.getLong(1) } }

    fun indexes(c: Connection): Set<String> = strings(c, "SELECT name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_%'").toSet()

    /** Plain (non-virtual) tables, FTS shadow tables included: everything that holds rows. */
    fun dataTables(c: Connection): List<String> = strings(
        c,
        "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND sql NOT LIKE 'CREATE VIRTUAL TABLE%' ORDER BY name",
    )

    /** Row count and a SHA-256 over every row (rowid first, so ids and relationships are part of the checksum). */
    fun checksums(c: Connection): Map<String, Pair<Long, String>> = dataTables(c).associateWith { t ->
        val md = MessageDigest.getInstance("SHA-256")
        var n = 0L
        c.createStatement().use { st ->
            st.executeQuery("SELECT rowid AS __r, * FROM `$t` ORDER BY rowid").use { rs ->
                val cols = rs.metaData.columnCount
                while (rs.next()) {
                    n++
                    for (i in 1..cols) {
                        val v = rs.getObject(i)
                        md.update((if (v is ByteArray) v.joinToString(",") else v?.toString() ?: "<null>").toByteArray())
                        md.update(0x1F)
                    }
                    md.update(0x1E)
                }
            }
        }
        n to md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * The structure Room validates, per table: columns (name, type, not-null, default, primary-key position), every
     * index (name, unique, ordered columns) and foreign keys, plus the FTS tables and triggers. Comparing this
     * between an upgraded and a freshly created database is the desktop equivalent of Room's TableInfo check; it
     * ignores DDL whitespace, which differs between a migration's CREATE and Room's generated one.
     */
    fun structure(c: Connection): Map<String, String> {
        val out = sortedMapOf<String, String>()
        val tables = strings(c, "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")
        for (t in tables) {
            val rows = { sql: String -> c.createStatement().use { st -> st.executeQuery(sql).use { rs -> val n = rs.metaData.columnCount; buildList { while (rs.next()) add((1..n).map { rs.getObject(it)?.toString() }) } } } }
            val cols = rows("PRAGMA table_info(`$t`)").map { "${it[1]}:${it[2]}:${it[3]}:${it[4]}:${it[5]}" }.sorted()
            val idx = rows("PRAGMA index_list(`$t`)").filterNot { it[1]!!.startsWith("sqlite_") }.map { ix ->
                val ixCols = rows("PRAGMA index_info(`${ix[1]}`)").sortedBy { it[0]!!.toInt() }.map { it[2] }
                "${ix[1]}:u=${ix[2]}:$ixCols"
            }.sorted()
            val fks = rows("PRAGMA foreign_key_list(`$t`)").map { "${it[2]}:${it[3]}->${it[4]}:${it[5]}:${it[6]}" }.sorted()
            out[t] = "cols=$cols idx=$idx fk=$fks"
        }
        strings(c, "SELECT name FROM sqlite_master WHERE type = 'trigger' ORDER BY name").forEach { out["trigger:$it"] = "trigger" }
        return out
    }
}
