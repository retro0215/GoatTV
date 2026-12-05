package tv.own.owntv.core.database.recovery

import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager

/**
 * Synthetic OwnTV databases for the DATA-001 tests: the REAL current schema (v39 since PERF-005; an older exported
 * version on request) from Room's exported schema JSON (tables,
 * indexes, FTS content triggers, identity hash, user_version), synthetic customer rows, and controlled damage to
 * chosen b-tree pages. xerial SQLite stands in for the platform SQLite.
 */
object RecoveryFixture {

    private val schemaDir: File = listOf(
        "schemas/tv.own.owntv.core.database.OwnTVDatabase",
        "app/schemas/tv.own.owntv.core.database.OwnTVDatabase",
    ).map(::File).first(File::isDirectory)

    /** The newest exported schema: what Room creates for a fresh install of this build. */
    val LATEST: Int = schemaDir.listFiles()!!.mapNotNull { it.name.removeSuffix(".json").toIntOrNull() }.max()

    fun schemaFile(version: Int): File = File(schemaDir, "$version.json")

    private val schemas = HashMap<Int, JSONObject>()
    fun schema(version: Int = LATEST): JSONObject =
        schemas.getOrPut(version) { JSONObject(schemaFile(version).readText()).getJSONObject("database") }

    private val schema: JSONObject get() = schema(LATEST)
    val version: Int get() = schema.getInt("version")

    fun connect(file: File): Connection = DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}")

    /** Create the exact schema of [version] in an empty file (what Room's onCreate does; current by default). */
    fun createSchema(c: Connection, version: Int = LATEST) {
        val schema = schema(version)
        c.createStatement().use { st ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val e = entities.getJSONObject(i)
                val t = e.getString("tableName")
                st.executeUpdate(e.getString("createSql").replace("\${TABLE_NAME}", t))
                e.optJSONArray("indices")?.let { ix -> for (j in 0 until ix.length()) st.executeUpdate(ix.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", t)) }
                e.optJSONArray("contentSyncTriggers")?.let { tr -> for (j in 0 until tr.length()) st.executeUpdate(tr.getString(j)) }
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) st.executeUpdate(setup.getString(i))
            st.executeUpdate("PRAGMA user_version = ${schema.getInt("version")}")
        }
    }

    private val defaults = mapOf<String, Any?>(
        "profileId" to 1L, "sourceId" to 1L, "seriesId" to 1L, "seasonId" to 1L, "snapshotId" to 1L,
        "categoryId" to null, "cacheId" to 1L,
    )

    /** Insert one row, filling every NOT NULL column not given in [values] with a synthetic, unique value. */
    fun insert(c: Connection, table: String, values: Map<String, Any?> = emptyMap(), seq: Long) {
        val e = (0 until schema.getJSONArray("entities").length()).map { schema.getJSONArray("entities").getJSONObject(it) }.first { it.getString("tableName") == table }
        val pk = e.getJSONObject("primaryKey")
        val auto = pk.optBoolean("autoGenerate")
        val row = LinkedHashMap<String, Any?>()
        val fields = e.getJSONArray("fields")
        for (i in 0 until fields.length()) {
            val f = fields.getJSONObject(i)
            val col = f.getString("columnName")
            when {
                col in values -> row[col] = values[col]
                auto && col == "id" -> Unit
                col in defaults && (defaults[col] != null || !f.optBoolean("notNull")) -> row[col] = defaults[col]
                !f.optBoolean("notNull") -> Unit
                f.getString("affinity") == "INTEGER" -> row[col] = seq
                f.getString("affinity") == "REAL" -> row[col] = seq.toDouble()
                else -> row[col] = "$col-$seq"
            }
        }
        val cols = row.keys.joinToString(",") { "`$it`" }
        c.prepareStatement("INSERT INTO `$table` ($cols) VALUES (${row.keys.joinToString(",") { "?" }})").use { st ->
            row.values.forEachIndexed { i, v -> st.setObject(i + 1, v) }
            st.executeUpdate()
        }
    }

    /**
     * A WAL-mode database like the app's, with synthetic customer data in every permanent table, a catalog,
     * and a large guide (the high-churn table most likely to be hit by a power cut).
     */
    fun build(file: File, favorites: Int = 2_000, programmes: Int = 20_000, version: Int = LATEST) {
        connect(file).use { c ->
            c.createStatement().use { it.execute("PRAGMA journal_mode=WAL") }
            createSchema(c, version)
            c.autoCommit = false
            var n = 0L
            insert(c, "profiles", mapOf("id" to 1L, "name" to "Adult", "isKids" to 0, "pinHash" to "synthetic-pin-hash"), ++n)
            insert(c, "profiles", mapOf("id" to 2L, "name" to "Kids", "isKids" to 1, "pinHash" to null), ++n)
            insert(c, "sources", mapOf("id" to 1L, "name" to "Synthetic playlist", "type" to "XTREAM", "url" to "http://provider.invalid",
                "username" to "synthetic-user", "password" to "synthetic-pass"), ++n)
            insert(c, "profile_source", mapOf("profileId" to 1L, "sourceId" to 1L), ++n)
            insert(c, "profile_source", mapOf("profileId" to 2L, "sourceId" to 1L), ++n)
            for (i in 1L..3) insert(c, "categories", mapOf("id" to i), ++n)
            for (i in 1L..300) insert(c, "channels", mapOf("id" to i, "categoryId" to 1L + i % 3), ++n)
            for (i in 1L..50) insert(c, "movies", mapOf("id" to i, "categoryId" to 1L), ++n)
            insert(c, "series", mapOf("id" to 1L), ++n)
            insert(c, "seasons", mapOf("id" to 1L, "seriesId" to 1L), ++n)
            for (i in 1L..10) insert(c, "episodes", mapOf("id" to i), ++n)
            for (i in 1L..favorites) insert(c, "favorites", mapOf("profileId" to 1L + i % 2, "itemId" to i, "mediaType" to "LIVE"), ++n)
            for (i in 1L..50) insert(c, "watch_history", mapOf("profileId" to 1L + i % 2, "itemId" to i, "mediaType" to "MOVIE"), ++n)
            for (i in 1L..50) insert(c, "playback_progress", mapOf("profileId" to 1L, "itemId" to i, "mediaType" to "MOVIE"), ++n)
            for (i in 1L..5) insert(c, "reminders", mapOf("profileId" to 1L, "channelId" to i), ++n)
            for (i in 1L..3) insert(c, "downloads", mapOf("profileId" to 2L, "itemId" to i, "status" to "COMPLETED"), ++n)
            insert(c, "playback_prefs", mapOf("profileId" to 1L), ++n)
            insert(c, "subtitle_cache", mapOf("id" to 1L), ++n)
            insert(c, "subtitle_link", mapOf("profileId" to 1L, "cacheId" to 1L), ++n)
            for (i in 1L..programmes) insert(c, "epg_programmes", mapOf("sourceId" to -1L, "epgChannelId" to "ch${i % 200}", "startMs" to i), ++n)
            for (i in 1L..20) insert(c, "metadata_cache", emptyMap(), ++n)
            c.commit()
            c.autoCommit = true
            c.createStatement().use { it.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").close() }
        }
    }

    /** Every row of [table] in rowid order, for exact before/after comparisons. */
    fun dump(file: File, table: String): List<List<Any?>> = connect(file).use { c ->
        c.createStatement().use { st ->
            st.executeQuery("SELECT * FROM `$table` ORDER BY rowid").use { rs ->
                val n = rs.metaData.columnCount
                buildList { while (rs.next()) add((1..n).map { rs.getObject(it) }) }
            }
        }
    }

    fun count(file: File, table: String): Long = connect(file).use { c ->
        c.createStatement().use { st -> st.executeQuery("SELECT count(*) FROM `$table`").use { it.next(); it.getLong(1) } }
    }

    fun integrity(file: File): String = connect(file).use { c ->
        c.createStatement().use { st -> st.executeQuery("PRAGMA integrity_check").use { it.next(); it.getString(1) } }
    }

    private fun pageSize(file: File): Int = RandomAccessFile(file, "r").use { f ->
        f.seek(16); val v = (f.readUnsignedByte() shl 8) or f.readUnsignedByte(); if (v == 1) 65536 else v
    }

    fun rootPage(file: File, table: String): Int = connect(file).use { c ->
        c.prepareStatement("SELECT rootpage FROM sqlite_master WHERE name = ?").use { st -> st.setString(1, table); st.executeQuery().use { it.next(); it.getInt(1) } }
    }

    /** Overwrite one page with bytes SQLite cannot parse as a b-tree page. */
    fun destroyPage(file: File, page: Int) {
        val size = pageSize(file)
        RandomAccessFile(file, "rw").use { f -> f.seek((page - 1).toLong() * size); f.write(ByteArray(size) { 0x5A }) }
    }

    /** The left-child pages of a table's interior root page (its leaves for a two-level table). */
    fun childPages(file: File, table: String): List<Int> {
        val root = rootPage(file, table)
        val size = pageSize(file)
        RandomAccessFile(file, "r").use { f ->
            val base = (root - 1).toLong() * size
            val h = base + if (root == 1) 100 else 0
            f.seek(h); check(f.readUnsignedByte() == 0x05) { "root of $table is not an interior table page" }
            f.seek(h + 3); val cells = f.readUnsignedShort()
            return (0 until cells).map { i ->
                f.seek(h + 12 + 2 * i); val off = f.readUnsignedShort()
                f.seek(base + off); f.readInt()
            }
        }
    }

    /** Destroy the first 100 bytes: SQLite no longer recognises the file at all ("file is not a database"). */
    fun destroyHeader(file: File) = RandomAccessFile(file, "rw").use { f -> f.seek(0); f.write(ByteArray(100) { 0x5A }) }

    fun sha(file: File): String = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
}

/** [RecoveryDb] over JDBC: the same statements the app runs through android.database.sqlite. */
class JdbcRecoveryDb(file: File) : RecoveryDb {
    private val c: Connection = RecoveryFixture.connect(file)
    override fun exec(sql: String, vararg args: Any?) {
        c.prepareStatement(sql).use { st -> args.forEachIndexed { i, a -> st.setObject(i + 1, a) }; st.execute() }
    }
    override fun rows(sql: String): List<List<Any?>> = c.createStatement().use { st ->
        st.executeQuery(sql).use { rs ->
            val n = rs.metaData.columnCount
            buildList { while (rs.next()) add((1..n).map { rs.getObject(it) }) }
        }
    }
    override fun close() = c.close()
}

/** [DatabaseRecovery.Engine] over JDBC, with the schema created from Room's exported JSON. */
class JdbcRecoveryEngine : DatabaseRecovery.Engine {
    var createFreshCalls = 0
    var failCreate = false
    override fun quickCheck(file: File): String? = runCatching { JdbcRecoveryDb(file).use { it.strings("PRAGMA quick_check").firstOrNull() } }.getOrNull()
    override fun createFresh(file: File) {
        createFreshCalls++
        check(!failCreate) { "synthetic create failure" }
        RecoveryFixture.connect(file).use { RecoveryFixture.createSchema(it) }
    }
    override fun open(file: File): RecoveryDb = JdbcRecoveryDb(file)
}
