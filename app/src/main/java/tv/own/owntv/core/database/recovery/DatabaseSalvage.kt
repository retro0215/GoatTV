package tv.own.owntv.core.database.recovery

import java.io.File

/**
 * DATA-001: copies everything still readable from a damaged database into a freshly created one with the same
 * schema. Works on the open fresh database through [RecoveryDb] (Android's SQLite in the app, JDBC SQLite in
 * tests), with the damaged file ATTACHed — it is only ever read.
 *
 * Per table: one `INSERT … SELECT` (fast path). If SQLite hits damage, that statement is rolled back by SQLite and:
 *  - PERMANENT and ANCHOR tables are copied again by rowid ranges ([CHUNK] rows), and a range that fails is copied
 *    one row at a time, so only rows on damaged pages are lost — and they are counted;
 *  - REPLACEABLE tables are left empty (they are rebuilt by the next refresh).
 * Then the full-text indexes are rebuilt, references to rows that could not be read are resolved the way the
 * schema's foreign keys would (SET NULL, else the dependent row goes and is counted), and the result must pass
 * `PRAGMA integrity_check`. Row ids are kept, so every profile's favourites, history and downloads stay attached
 * to the same profile and the same titles.
 */
class DatabaseSalvage(private val db: RecoveryDb) {

    enum class Status { COMPLETE, PARTIAL, LOST }

    data class TableResult(
        val table: String,
        val kind: DatabaseContents.Kind,
        val status: Status,
        val rowsCopied: Long,
        /** Row ids that could not be read (located on damaged pages; some may not have held a row). */
        val rowsLost: Long,
        /** Rows removed afterwards because the row they belonged to could not be recovered. */
        val rowsDetached: Long = 0,
    )

    data class Report(
        val readable: Boolean,
        val versionMatches: Boolean,
        val tables: List<TableResult>,
        val integrityOk: Boolean,
    ) {
        private fun damaged(kind: DatabaseContents.Kind) =
            tables.filter { it.kind == kind && (it.status != Status.COMPLETE || it.rowsDetached > 0) }
        val permanentLosses: List<TableResult> get() = damaged(DatabaseContents.Kind.PERMANENT)
        val anchorLosses: List<TableResult> get() = damaged(DatabaseContents.Kind.ANCHOR)
        val replaceableLosses: List<TableResult> get() = damaged(DatabaseContents.Kind.REPLACEABLE)
    }

    fun copyFrom(damaged: File): Report {
        db.exec("PRAGMA foreign_keys = OFF")
        val attached = runCatching { db.exec("ATTACH DATABASE ? AS damaged", damaged.absolutePath) }.isSuccess
        if (!attached) return Report(readable = false, versionMatches = false, tables = emptyList(), integrityOk = false)
        try {
            // Reading the schema is the first real read of the damaged file: a destroyed header or schema page
            // fails here, and nothing can be recovered from it.
            val damagedVersion = runCatching { db.longs("PRAGMA damaged.user_version").firstOrNull() }.getOrNull()
            val damagedTables = runCatching {
                db.strings("SELECT name FROM damaged.sqlite_master WHERE type = 'table'").toSet()
            }.getOrNull()
            if (damagedVersion == null || damagedTables == null) {
                return Report(readable = false, versionMatches = false, tables = emptyList(), integrityOk = false)
            }
            val freshVersion = db.longs("PRAGMA main.user_version").firstOrNull()
            if (!DatabaseContents.copyCompatible(damagedVersion, freshVersion)) {
                // A file from another schema version needs its migration, not a blind copy (unless its tables
                // and columns are identical to the current ones: PERF-005's v38 -> v39 changed indexes only).
                return Report(readable = true, versionMatches = false, tables = emptyList(), integrityOk = false)
            }
            val results = ArrayList<TableResult>()
            for (table in freshTables()) {
                val kind = DatabaseContents.kindOf(table)
                if (kind == DatabaseContents.Kind.DERIVED) continue
                results += if (table !in damagedTables) {
                    TableResult(table, kind, Status.LOST, 0, 0)
                } else {
                    copyTable(table, kind)
                }
            }
            for (fts in DatabaseContents.DERIVED) {
                if (fts in freshVirtualTables()) runCatching { db.exec("INSERT INTO `$fts`(`$fts`) VALUES('rebuild')") }
            }
            val detached = resolveDanglingReferences()
            val final = results.map { r -> detached[r.table]?.let { r.copy(rowsDetached = it, rowsCopied = r.rowsCopied - it) } ?: r }
            val integrity = runCatching { db.strings("PRAGMA main.integrity_check").firstOrNull() == "ok" }.getOrDefault(false)
            return Report(readable = true, versionMatches = true, tables = final, integrityOk = integrity)
        } finally {
            runCatching { db.exec("DETACH DATABASE damaged") }
        }
    }

    private fun freshTables(): List<String> = db.strings(
        "SELECT name FROM main.sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' " +
            "AND name != 'room_master_table' AND sql NOT LIKE 'CREATE VIRTUAL TABLE%' ORDER BY name",
    ).filterNot { isFtsShadow(it) }

    private fun freshVirtualTables(): Set<String> =
        db.strings("SELECT name FROM main.sqlite_master WHERE type = 'table' AND sql LIKE 'CREATE VIRTUAL TABLE%'").toSet()

    /** FTS4 keeps its index in `<name>_segments`, `_segdir`, `_docsize`, `_stat` (and `_content` when not external). */
    private fun isFtsShadow(table: String): Boolean =
        DatabaseContents.DERIVED.any { table.startsWith(it + "_") }

    private fun columns(table: String): String =
        db.rows("PRAGMA main.table_info(`$table`)").joinToString(", ") { "`${it[1]}`" }

    private fun copyTable(table: String, kind: DatabaseContents.Kind): TableResult {
        val cols = columns(table)
        val all = "INSERT INTO main.`$table` ($cols) SELECT $cols FROM damaged.`$table`"
        if (runCatching { db.exec(all) }.isSuccess) {
            return TableResult(table, kind, Status.COMPLETE, count(table), 0)
        }
        runCatching { db.exec("DELETE FROM main.`$table`") }
        if (kind == DatabaseContents.Kind.REPLACEABLE) return TableResult(table, kind, Status.LOST, 0, 0)

        val maxRowid = runCatching { db.longs("SELECT max(rowid) FROM damaged.`$table`").firstOrNull() ?: 0L }.getOrNull()
            ?: return TableResult(table, kind, Status.LOST, 0, 0) // the table's root is unreadable: nothing to copy
        var lost = 0L
        var start = 1L
        while (start <= maxRowid) {
            val end = minOf(maxRowid, start + CHUNK - 1)
            val range = "$all WHERE rowid BETWEEN $start AND $end"
            if (runCatching { db.exec(range) }.isFailure) {
                for (r in start..end) {
                    if (runCatching { db.exec("$all WHERE rowid = $r") }.isFailure) lost++
                }
            }
            start = end + 1
        }
        val copied = count(table)
        val status = when {
            lost == 0L -> Status.COMPLETE // every rowid was read: the damage was outside this table's rows
            copied == 0L -> Status.LOST
            else -> Status.PARTIAL
        }
        return TableResult(table, kind, status, copied, lost)
    }

    private fun count(table: String): Long = db.longs("SELECT count(*) FROM main.`$table`").firstOrNull() ?: 0L

    /**
     * Rows whose parent could not be recovered (a channel whose category was on a damaged page, an episode whose
     * series was): resolved the way the schema's foreign key would — `SET NULL` clears the reference, anything else
     * removes the dependent row. Returns the rows removed per table.
     */
    private fun resolveDanglingReferences(): Map<String, Long> {
        val removed = HashMap<String, Long>()
        repeat(MAX_FK_PASSES) {
            val violations = runCatching { db.rows("PRAGMA main.foreign_key_check") }.getOrDefault(emptyList())
            if (violations.isEmpty()) return removed
            for (v in violations) {
                val table = v[0].toString()
                val rowid = (v[1] as? Number)?.toLong() ?: continue
                val fkId = (v[3] as? Number)?.toInt() ?: continue
                val fk = db.rows("PRAGMA main.foreign_key_list(`$table`)").filter { (it[0] as? Number)?.toInt() == fkId }
                val setNull = fk.firstOrNull()?.get(6)?.toString().equals("SET NULL", ignoreCase = true)
                if (setNull) {
                    val assignments = fk.joinToString(", ") { "`${it[3]}` = NULL" }
                    db.exec("UPDATE main.`$table` SET $assignments WHERE rowid = $rowid")
                } else {
                    db.exec("DELETE FROM main.`$table` WHERE rowid = $rowid")
                    removed[table] = (removed[table] ?: 0) + 1
                }
            }
        }
        return removed
    }

    companion object {
        const val CHUNK = 256L
        private const val MAX_FK_PASSES = 4
    }
}

/** The few SQLite calls recovery needs, on one open connection (the fresh database). */
interface RecoveryDb : java.io.Closeable {
    fun exec(sql: String, vararg args: Any?)
    /** Each result row's columns. */
    fun rows(sql: String): List<List<Any?>>
    fun longs(sql: String): List<Long> = rows(sql).mapNotNull { (it.firstOrNull() as? Number)?.toLong() }
    fun strings(sql: String): List<String> = rows(sql).mapNotNull { it.firstOrNull()?.toString() }
}
