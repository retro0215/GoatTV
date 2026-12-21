package tv.own.owntv.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.database.entity.TrendingItemEntity
import tv.own.owntv.core.database.entity.TrendingSnapshotEntity
import tv.own.owntv.core.database.entity.TrendingSnapshotStatus

@RunWith(AndroidJUnit4::class)
class OwnTVDatabaseMigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testContext = InstrumentationRegistry.getInstrumentation().context

    @After
    fun tearDown() {
        context.deleteDatabase(DB_NAME)
    }

    @Test
    fun migrateVersion2ToCurrent_preservesUserData_andUnifiesTvProviderAndCatchup() {
        context.deleteDatabase(DB_NAME)
        bootstrapVersion2Database()

        val db = openWithAllMigrations()

        try {
            val sqlite = db.openHelper.readableDatabase
            assertTableExists(sqlite, "tv_provider_programs")
            assertIndexExists(sqlite, "index_tv_provider_programs_profileId_surface_mediaType_groupId")
            assertColumnExists(sqlite, "channels", "catchup")
            assertColumnExists(sqlite, "channels", "catchupDays")
            assertColumnExists(sqlite, "channels", "catchupSource")

            assertCount(sqlite, "profiles", 1)
            assertCount(sqlite, "sources", 1)
            assertCount(sqlite, "profile_source", 1)
            assertCount(sqlite, "categories", 3)
            assertCount(sqlite, "channels", 1)
            assertCount(sqlite, "movies", 1)
            assertCount(sqlite, "series", 1)
            assertCount(sqlite, "seasons", 1)
            assertCount(sqlite, "episodes", 1)
            assertCount(sqlite, "watch_history", 3)
            assertCount(sqlite, "playback_progress", 2)
            assertCount(sqlite, "tv_provider_programs", 0)
        } finally {
            db.close()
        }
    }

    /** Dev devices on unreleased main builds (DB v7 with content_order, no contentHash). */
    @Test
    fun migrateVersion7ToCurrent_addsContentHashesAndEpgNaturalKey() {
        context.deleteDatabase(DB_NAME)
        bootstrapVersion7Database()

        val db = openWithAllMigrations()

        try {
            val sqlite = db.openHelper.readableDatabase
            assertColumnExists(sqlite, "channels", "contentHash")
            assertColumnExists(sqlite, "movies", "contentHash")
            assertColumnExists(sqlite, "series", "contentHash")
            assertColumnExists(sqlite, "epg_programmes", "contentHash")
            assertIndexExists(sqlite, "index_epg_programmes_natural_key")
            assertTableExists(sqlite, "content_order")
            assertIndexExists(sqlite, "index_content_order_profileId_mediaType_contextKey_itemId")
            // D1: v8→v9 now truncates the rebuildable programme cache (instant first launch)
            // instead of the old row-wise de-dup; the guide re-downloads on the next EPG sync.
            // epg_channels is untouched.
            assertCount(sqlite, "epg_programmes", 0)
            assertCount(sqlite, "epg_channels", 2)
        } finally {
            db.close()
        }
    }

    /** The public upgrade path: a real v3.2.0 database (DB v3) all the way to the current version. */
    @Test
    fun migrateVersion3ToCurrent_publicUpgradePath_preservesUserData() {
        context.deleteDatabase(DB_NAME)
        bootstrapVersion3Database()

        val db = openWithAllMigrations()

        try {
            val sqlite = db.openHelper.readableDatabase
            // Structure added along the way.
            assertTableExists(sqlite, "content_order")
            assertIndexExists(sqlite, "index_content_order_profileId_mediaType_contextKey_itemId")
            // v24: custom category membership (issue #87).
            assertTableExists(sqlite, "custom_category_members")
            assertIndexExists(sqlite, "index_custom_category_members_profileId_mediaType_contextKey_itemId")
            assertColumnExists(sqlite, "channels", "contentHash")
            assertColumnExists(sqlite, "movies", "contentHash")
            assertColumnExists(sqlite, "series", "contentHash")
            assertColumnExists(sqlite, "epg_programmes", "contentHash")
            assertIndexExists(sqlite, "index_channels_sourceId_sortOrder_name")
            assertIndexExists(sqlite, "index_movies_sourceId_remoteId")
            assertIndexExists(sqlite, "index_series_sourceId_remoteId")
            assertIndexExists(sqlite, "index_epg_programmes_natural_key")
            // v39 (PERF-005): the redundant guide index is gone; the natural key above serves its lookups.
            assertMissing(sqlite, "index", "index_epg_programmes_sourceId_epgChannelId")
            assertTableExists(sqlite, "metadata_cache")
            assertColumnExists(sqlite, "metadata_cache", "logoPath")
            assertColumnExists(sqlite, "sources", "mac")
            // v25: per-playlist "Pre-buffer" override.
            assertColumnExists(sqlite, "sources", "livePrerollSecs")
            // v26: M3U catch-up style + per-channel HTTP headers.
            assertColumnExists(sqlite, "channels", "catchupType")
            assertColumnExists(sqlite, "channels", "httpHeaders")
            // v27: Xtream session limit read at sync.
            assertColumnExists(sqlite, "sources", "maxConnections")
            assertColumnExists(sqlite, "sources", "stalkerSerialNumber")
            assertColumnExists(sqlite, "sources", "stalkerDeviceId")
            assertColumnExists(sqlite, "sources", "stalkerDeviceId2")
            assertColumnExists(sqlite, "sources", "stalkerSignature")
            assertTableExists(sqlite, "trending_snapshots")
            assertTableExists(sqlite, "trending_items")
            assertIndexExists(sqlite, "index_movies_sourceId_rating_name")
            // v20: direct-tune index on (sourceId, number).
            assertIndexExists(sqlite, "index_channels_sourceId_number")
            // Channel number column preserved through the full migration chain.
            assertColumnValue(sqlite, "channels", "number", 30, 1L)
            // User data survives.
            assertCount(sqlite, "profiles", 1)
            assertCount(sqlite, "sources", 1)
            assertCount(sqlite, "profile_source", 1)
            assertCount(sqlite, "categories", 3)
            assertCount(sqlite, "channels", 1)
            assertCount(sqlite, "movies", 1)
            assertCount(sqlite, "series", 1)
            assertCount(sqlite, "favorites", 3)
            assertCount(sqlite, "playback_progress", 2)
        } finally {
            db.close()
        }
    }

    @Test
    fun migrateVersion29ToCurrent_addsIndependentTrendingSnapshots_andCascadesSourceDelete() {
        context.deleteDatabase(DB_NAME)
        bootstrapVersion29Database()

        val db = openWithAllMigrations()
        try {
            val sqlite = db.openHelper.writableDatabase
            assertTableExists(sqlite, "trending_snapshots")
            assertTableExists(sqlite, "trending_items")
            assertIndexExists(sqlite, "index_trending_items_sourceId_mediaType_providerItemId")
            assertIndexExists(sqlite, "index_trending_items_mediaType_tmdbId")
            assertCount(sqlite, "sources", 2)

            runBlocking {
                val dao = db.trendingDao()
                dao.replaceSnapshot(
                    trendingState(sourceId = 10, generationId = "source-a-1"),
                    trendingItems(sourceId = 10, generationId = "source-a-1", titlePrefix = "A"),
                )
                dao.replaceSnapshot(
                    trendingState(sourceId = 11, generationId = "source-b-1"),
                    trendingItems(sourceId = 11, generationId = "source-b-1", titlePrefix = "B"),
                )

                val sourceB = dao.getSnapshot(11) ?: error("Source B snapshot missing")
                assertEquals(5, sourceB.items.size)
                assertEquals("B 1", sourceB.items.first().localizedTitle)

                dao.writeBelowThreshold(
                    TrendingSnapshotEntity(
                        sourceId = 10,
                        status = TrendingSnapshotStatus.BELOW_THRESHOLD,
                        metadataLanguage = "de-DE",
                        refreshedAt = 2_000,
                        candidateFetchedAt = 1_900,
                        generationId = "source-a-2",
                        itemCount = 0,
                        lastAttemptStatus = tv.own.owntv.core.database.entity.TrendingAttemptStatus.BELOW_THRESHOLD,
                    ),
                )

                assertEquals(0, dao.getSnapshot(10)?.items?.size)
                assertEquals("source-b-1", dao.getSnapshot(11)?.state?.generationId)
            }

            sqlite.execSQL("DELETE FROM sources WHERE id = 11")
            assertCount(sqlite, "trending_snapshots", 1)
            assertCount(sqlite, "trending_items", 0)
        } finally {
            db.close()
        }
    }

    /**
     * The v23 → v24 hop: custom category membership (issue #87). A user arriving from a v23 dev
     * build (or the next public release built on it) must gain the table with zero data loss —
     * content_order rows made before the upgrade survive, and the new table is empty but fully
     * indexed. `everyExportedSchemaVersionMigratesToCurrent` covers the schema-validity half of
     * this hop from every start version; this test pins the user-data half.
     */
    @Test
    fun migrateVersion23ToCurrent_addsCustomCategoryMembers() {
        context.deleteDatabase(DB_NAME)
        val db23 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db23, "tv.own.owntv.core.database.OwnTVDatabase/23.json")
            db23.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            // A manual-order row the user made before the upgrade must survive it.
            db23.execSQL("INSERT INTO content_order (profileId, mediaType, contextKey, itemId, position) VALUES (1, '${MediaType.LIVE.name}', '10:cat-live', 30, 0)")
            db23.version = 23
        } finally {
            db23.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = db.openHelper.readableDatabase
            assertTableExists(sqlite, "custom_category_members")
            assertIndexExists(sqlite, "index_custom_category_members_profileId")
            assertIndexExists(sqlite, "index_custom_category_members_profileId_mediaType_contextKey")
            assertIndexExists(sqlite, "index_custom_category_members_profileId_mediaType_contextKey_itemId")
            assertCount(sqlite, "profiles", 1)
            assertCount(sqlite, "content_order", 1)
            assertCount(sqlite, "custom_category_members", 0)
        } finally {
            db.close()
        }
    }

    /**
     * The v31 → v32 hop: `playback_prefs`, the per-item zoom/volume the player remembers. The table
     * is new and starts empty, so the point of this test is that an upgrade from the current public
     * schema loses nothing and that a profile delete still cascades — a row keyed on a stable
     * content key is never orphaned by a re-sync, but it must not outlive its profile.
     */
    @Test
    fun migrateVersion31ToCurrent_addsPlaybackPrefs_andCascadesProfileDelete() {
        context.deleteDatabase(DB_NAME)
        val db31 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db31, "tv.own.owntv.core.database.OwnTVDatabase/31.json")
            db31.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            db31.execSQL("INSERT INTO content_order (profileId, mediaType, contextKey, itemId, position) VALUES (1, '${MediaType.LIVE.name}', '10:cat-live', 30, 0)")
            db31.version = 31
        } finally {
            db31.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = db.openHelper.readableDatabase
            assertTableExists(sqlite, "playback_prefs")
            assertIndexExists(sqlite, "index_playback_prefs_profileId")
            assertCount(sqlite, "profiles", 1)
            assertCount(sqlite, "content_order", 1)
            assertCount(sqlite, "playback_prefs", 0)

            sqlite.execSQL("PRAGMA foreign_keys = ON")
            sqlite.execSQL(
                "INSERT INTO playback_prefs (profileId, contentKey, zoomMode, volumeBoost, updatedAt) " +
                    "VALUES (1, '10:MOVIE:art-42', 'FILL', 130, 5)",
            )
            assertCount(sqlite, "playback_prefs", 1)
            sqlite.execSQL("DELETE FROM profiles WHERE id = 1")
            assertCount(sqlite, "playback_prefs", 0)
        } finally {
            db.close()
        }
    }

    /**
     * Regression for the 4.0.x → 4.1.0 upgrade crash: an interrupted bulk import leaves
     * BulkInsertHelper's dropped non-unique indexes missing. That drift is invisible while the DB
     * version doesn't change, but the next migration triggers Room's full-schema validation, which
     * used to throw "Migration didn't properly handle" and crash-loop the app at launch. The final
     * migration now runs OwnTVDatabase.healSchema, so opening a drifted v12 database must succeed
     * and end with every expected index back in place.
     */
    @Test
    fun migrateDriftedVersion12ToCurrent_healsDroppedIndexes() {
        context.deleteDatabase(DB_NAME)
        val db12 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db12, "tv.own.owntv.core.database.OwnTVDatabase/12.json")
            db12.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            // Simulate the interrupted-import drift.
            db12.execSQL("DROP INDEX IF EXISTS `index_movies_sourceId_rating_name`")
            db12.execSQL("DROP INDEX IF EXISTS `index_series_categoryId_rating_name`")
            db12.execSQL("DROP INDEX IF EXISTS `index_channels_sourceId`")
            db12.execSQL("DROP INDEX IF EXISTS `index_epg_programmes_stopMs`")
            db12.version = 12
        } finally {
            db12.close()
        }

        val db = openWithAllMigrations()
        try {
            // Would throw IllegalStateException here without the heal (validation failure).
            val sqlite = db.openHelper.readableDatabase
            assertIndexExists(sqlite, "index_movies_sourceId_rating_name")
            assertIndexExists(sqlite, "index_series_categoryId_rating_name")
            // Dropped on purpose in v41 (covered by the composite sourceId indexes); healing must not bring it back.
            assertMissing(sqlite, "index", "index_channels_sourceId")
            assertIndexExists(sqlite, "index_epg_programmes_stopMs")
            assertColumnExists(sqlite, "metadata_cache", "logoPath")
            assertColumnExists(sqlite, "sources", "mac")
            assertColumnExists(sqlite, "sources", "syncLive")
            assertColumnExists(sqlite, "sources", "syncMovies")
            assertColumnExists(sqlite, "sources", "syncSeries")
            assertColumnExists(sqlite, "series", "episodesSyncedAt")
            assertCount(sqlite, "profiles", 1)
        } finally {
            db.close()
        }
    }

    /**
     * D2 — the tests above each pick one interesting starting version, which leaves the hops in
     * between covered only by accident. A user can arrive from *any* shipped version, so every
     * exported schema must migrate all the way to the current one and pass Room's full-schema
     * validation. This is the test that fails when a new migration is added without its predecessor
     * being reachable, or when a hand-written migration drifts from the entity definitions.
     *
     * Schema-only on purpose: seeding each version would mean hand-maintaining a column list per
     * version, and data preservation is already asserted from v2/v3/v7 above.
     */
    @Test
    fun everyExportedSchemaVersionMigratesToCurrent() {
        MIGRATABLE_START_VERSIONS.forEach { version ->
            context.deleteDatabase(DB_NAME)
            val old = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
            try {
                executeSchemaQueries(old, "tv.own.owntv.core.database.OwnTVDatabase/$version.json")
                old.version = version
            } finally {
                old.close()
            }

            val db = openWithAllMigrations()
            try {
                // Room validates the whole schema while opening; a broken hop throws here.
                val sqlite = db.openHelper.readableDatabase
                assertEquals("v$version did not reach the current version", CURRENT_VERSION, sqlite.version)
                OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES.values.flatten().forEach {
                    assertIndexExists(sqlite, indexNameOf(it))
                }
                (OwnTVDatabase.REDUNDANT_EPG_INDEXES_V39 + OwnTVDatabase.REDUNDANT_CATALOGUE_INDEXES_V41)
                    .forEach { assertMissing(sqlite, "index", it) }
                assertHealthy(sqlite)
            } finally {
                db.close()
            }
        }
    }

    /**
     * D2 — MIGRATION_4_6 skips version 5 rather than shipping 4→5 and 5→6. That is only safe
     * because v5 never reached a public build: it existed on dev machines for one change to
     * `favorites` that was reverted before release, so 4.json and 6.json describe the identical
     * schema (same identityHash). If a future change ever makes them differ, this no-op hop would
     * silently leave a v4 database malformed — so pin the property the shortcut depends on.
     */
    @Test
    fun migration4to6IsANoOpBecauseVersion5WasNeverPublic() {
        assertEquals(4, OwnTVDatabase.MIGRATION_4_6.startVersion)
        assertEquals(6, OwnTVDatabase.MIGRATION_4_6.endVersion)
        assertEquals(
            "4.json and 6.json describe different schemas — MIGRATION_4_6 can no longer be a no-op",
            identityHashOf(4),
            identityHashOf(6),
        )
    }

    /**
     * D2 — [OwnTVDatabase.healSchema] is the last line of defence against the interrupted-import
     * drift that crash-looped 4.0.x → 4.1.0. The test above proves it rescues one drifted upgrade;
     * this one proves it is complete: strip *every* object it claims to guarantee (all non-unique
     * indexes on the bulk-synced tables and all four external-content FTS tables) from a current
     * database, heal, and require the full set back — each FTS table actually queryable, not just
     * present in sqlite_master.
     */
    @Test
    fun healSchemaRestoresEveryGuaranteedIndexAndFtsTable() {
        context.deleteDatabase(DB_NAME)
        val expectedIndexes = OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES.values.flatten().map(::indexNameOf)
        val expectedFts = OwnTVDatabase.EXPECTED_FTS_TABLES.keys

        val current = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(current, "tv.own.owntv.core.database.OwnTVDatabase/$CURRENT_VERSION.json")
            current.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            expectedIndexes.forEach { current.execSQL("DROP INDEX IF EXISTS `$it`") }
            expectedFts.forEach { current.execSQL("DROP TABLE IF EXISTS `$it`") }
            current.version = CURRENT_VERSION
        } finally {
            current.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = db.openHelper.writableDatabase
            // Opening at the current version runs no migration, so nothing has healed yet.
            expectedIndexes.forEach { assertMissing(sqlite, "index", it) }
            expectedFts.forEach { assertMissing(sqlite, "table", it) }

            OwnTVDatabase.healSchema(sqlite)

            expectedIndexes.forEach { assertIndexExists(sqlite, it) }
            expectedFts.forEach { fts ->
                assertTableExists(sqlite, fts)
                // A CREATE VIRTUAL TABLE that registered but is unusable (missing shadow tables,
                // content table mismatch) only shows up when something reads from it.
                countRows(sqlite, "SELECT COUNT(*) FROM `$fts`")
            }
            // Idempotent: the app runs this on every drifted open.
            OwnTVDatabase.healSchema(sqlite)
            expectedIndexes.forEach { assertIndexExists(sqlite, it) }
            assertCount(sqlite, "profiles", 1)
        } finally {
            db.close()
        }
    }

    /** `CREATE INDEX IF NOT EXISTS \`name\` ON …` -> `name`. */
    /**
     * D3 — Regression for the 4.x upgrade failure: some version 33 databases shipped with an
     * epg_programmes table whose contentHash column missed its DEFAULT 0 constraint. Opening
     * that database under version 34 (Room 2.8.4) throws validation errors. MIGRATION_33_34
     * must detect or fix this by recreating the cache table.
     */
    @Test
    fun migrateVersion33ToCurrent_fixesEpgProgrammesDefaultValue() {
        context.deleteDatabase(DB_NAME)
        val db33 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db33, "tv.own.owntv.core.database.OwnTVDatabase/33.json")
            // Manually break the schema by recreating the table without the default value.
            // (SQLite doesn't support ALTER TABLE ... DROP DEFAULT).
            db33.execSQL("DROP TABLE epg_programmes")
            db33.execSQL(
                "CREATE TABLE `epg_programmes` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`sourceId` INTEGER NOT NULL, " +
                    "`epgChannelId` TEXT NOT NULL, " +
                    "`startMs` INTEGER NOT NULL, " +
                    "`stopMs` INTEGER NOT NULL, " +
                    "`title` TEXT NOT NULL, " +
                    "`description` TEXT, " +
                    "`contentHash` INTEGER NOT NULL" + // MISSING DEFAULT 0
                    ")",
            )
            // Re-add indices that were dropped with the table.
            db33.execSQL("CREATE INDEX `index_epg_programmes_epgChannelId_startMs` ON `epg_programmes` (`epgChannelId`, `startMs`)")
            db33.execSQL("CREATE UNIQUE INDEX `index_epg_programmes_natural_key` ON `epg_programmes` (`sourceId`, `epgChannelId`, `startMs`)")
            
            db33.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            db33.version = 33
        } finally {
            db33.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = db.openHelper.readableDatabase
            assertColumnExists(sqlite, "epg_programmes", "contentHash")
            // Verify default value is restored (requires PRAGMA table_info).
            sqlite.query("PRAGMA table_info(`epg_programmes`)").use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                val dfltIdx = cursor.getColumnIndex("dflt_value")
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIdx) == "contentHash") {
                        assertEquals("0", cursor.getString(dfltIdx))
                        found = true
                    }
                }
                assert(found) { "contentHash column missing after migration" }
            }
            assertCount(sqlite, "profiles", 1)
        } finally {
            db.close()
        }
    }

    /**
     * (missing DEFAULT 0 on contentHash) and is fixed by MIGRATION_36_37.
     */
    @Test
    fun verifyVersion35To37MigrationFix() {
        context.deleteDatabase(DB_NAME)
        val db35 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db35, "tv.own.owntv.core.database.OwnTVDatabase/35.json")
            // Manually break the schema by recreating the table without the default value.
            db35.execSQL("DROP TABLE epg_programmes")
            db35.execSQL(
                "CREATE TABLE `epg_programmes` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`sourceId` INTEGER NOT NULL, " +
                    "`epgChannelId` TEXT NOT NULL, " +
                    "`startMs` INTEGER NOT NULL, " +
                    "`stopMs` INTEGER NOT NULL, " +
                    "`title` TEXT NOT NULL, " +
                    "`description` TEXT, " +
                    "`contentHash` INTEGER NOT NULL" + // MISSING DEFAULT 0
                    ")",
            )
            // Re-add indices that Room expects for version 35.
            db35.execSQL("CREATE INDEX `index_epg_programmes_epgChannelId_startMs` ON `epg_programmes` (`epgChannelId`, `startMs`)")
            db35.execSQL("CREATE INDEX `index_epg_programmes_sourceId` ON `epg_programmes` (`sourceId`)")
            db35.execSQL("CREATE INDEX `index_epg_programmes_stopMs` ON `epg_programmes` (`stopMs`)")
            db35.execSQL("CREATE INDEX `index_epg_programmes_sourceId_epgChannelId` ON `epg_programmes` (`sourceId`, `epgChannelId`)")
            db35.execSQL("CREATE UNIQUE INDEX `index_epg_programmes_natural_key` ON `epg_programmes` (`sourceId`, `epgChannelId`, `startMs`)")

            db35.version = 35
        } finally {
            db35.close()
        }

        // Attempting to open at version 37 will run MIGRATION_35_36 and MIGRATION_36_37.
        // MIGRATION_36_37 recreates epg_programmes correctly.
        val db = openWithAllMigrations()
        try {
            val sqlite = db.openHelper.writableDatabase
            assertEquals(CURRENT_VERSION, sqlite.version)
            assertColumnExists(sqlite, "epg_programmes", "contentHash")
            // Verify default value is restored.
            sqlite.query("PRAGMA table_info(`epg_programmes`)").use { cursor ->
                val nameIdx = cursor.getColumnIndex("name")
                val dfltIdx = cursor.getColumnIndex("dflt_value")
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIdx) == "contentHash") {
                        assertEquals("0", cursor.getString(dfltIdx))
                        found = true
                    }
                }
                assert(found) { "contentHash column missing after migration" }
            }
        } finally {
            db.close()
        }
    }

    /**
     * PERF-005: v38 -> v39 on the platform SQLite with Room's own schema validation. The two redundant guide
     * indexes go (also when one is already missing), every customer row keeps its id and values, the natural key
     * still rejects a duplicate programme, and the database passes integrity and foreign-key checks.
     */
    @Test
    fun migrateVersion38To39_dropsRedundantEpgIndexes_keepsEveryRow() {
        for (preDropped in listOf(emptyList(), listOf("index_epg_programmes_sourceId"), OwnTVDatabase.REDUNDANT_EPG_INDEXES_V39)) {
            context.deleteDatabase(DB_NAME)
            val db38 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
            try {
                executeSchemaQueries(db38, "tv.own.owntv.core.database.OwnTVDatabase/38.json")
                db38.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Adult', 1, 1, 0, 'synthetic-hash', 1), (2, 'Kids', 2, 2, 1, NULL, 2)")
                db38.execSQL("INSERT INTO watch_history (id, profileId, itemId, mediaType, watchedAt) VALUES (7, 1, 42, 'SERIES', 100)")
                db38.execSQL("INSERT INTO playback_progress (id, profileId, itemId, mediaType, positionMs, durationMs, updatedAt) VALUES (9, 1, 4201, 'EPISODE', 600000, 2400000, 100)")
                for (i in 1..50) db38.execSQL("INSERT INTO epg_programmes (sourceId, epgChannelId, startMs, stopMs, title) VALUES (-1, 'ch${i % 5}.example', $i, ${i + 1}, 'Synthetic $i')")
                preDropped.forEach { db38.execSQL("DROP INDEX IF EXISTS `$it`") }
                db38.version = 38
            } finally {
                db38.close()
            }
            val db = openWithAllMigrations()
            try {
                val sqlite = db.openHelper.writableDatabase // Room validates the full current schema here
                assertEquals(CURRENT_VERSION, sqlite.version)
                OwnTVDatabase.REDUNDANT_EPG_INDEXES_V39.forEach { assertMissing(sqlite, "index", it) }
                assertIndexExists(sqlite, "index_epg_programmes_natural_key")
                assertCount(sqlite, "profiles", 2)
                assertCount(sqlite, "watch_history", 1)
                assertColumnValue(sqlite, "playback_progress", "positionMs", 9L, 600000L)
                assertCount(sqlite, "epg_programmes", 50)
                assertEquals(1L, countRows(sqlite, "SELECT COUNT(*) FROM profiles WHERE id = 2 AND isKids = 1"))
                sqlite.query("PRAGMA integrity_check").use { it.moveToFirst(); assertEquals("ok", it.getString(0)) }
                sqlite.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
                val duplicate = runCatching {
                    sqlite.execSQL("INSERT INTO epg_programmes (sourceId, epgChannelId, startMs, stopMs, title) VALUES (-1, 'ch1.example', 1, 2, 'dup')")
                }
                assert(duplicate.isFailure) { "the natural key must still reject a duplicate programme" }
            } finally {
                db.close()
            }
        }
    }

    /**
     * v39 -> v41 (reminders unique per profile, four redundant catalogue indexes dropped) on the platform SQLite:
     * every catalogue and customer row keeps its id and values, and two profiles can hold the same reminder.
     */
    @Test
    fun migrateVersion39To41_keepsEveryRow_andMakesRemindersPerProfile() {
        context.deleteDatabase(DB_NAME)
        val db39 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db39, "tv.own.owntv.core.database.OwnTVDatabase/39.json")
            db39.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Adult', 1, 1, 0, 'synthetic-hash', 1), (2, 'Kids', 2, 2, 1, NULL, 2)")
            db39.execSQL("INSERT INTO sources (id, name, type, url, syncLive, syncMovies, syncSeries, hlsSupported, preferHls, livePrerollSecs, maxConnections, createdAt) VALUES (5, 'Synthetic', 'M3U', 'http://example.invalid/a.m3u', 1, 1, 1, 0, 0, 0, 1, 1)")
            for (i in 1..50) {
                db39.execSQL("INSERT INTO channels (id, sourceId, name, streamUrl, sortOrder, catchup, catchupDays) VALUES ($i, 5, 'Channel $i', 'http://example.invalid/$i', $i, 0, 0)")
                db39.execSQL("INSERT INTO movies (id, sourceId, name, streamUrl, sortOrder) VALUES ($i, 5, 'Movie $i', 'http://example.invalid/m$i', $i)")
            }
            db39.execSQL("INSERT INTO favorites (id, profileId, mediaType, itemId, addedAt) VALUES (3, 2, 'LIVE', 42, 1)")
            db39.execSQL("INSERT INTO watch_history (id, profileId, itemId, mediaType, watchedAt) VALUES (7, 1, 42, 'LIVE', 100)")
            db39.execSQL("INSERT INTO playback_progress (id, profileId, itemId, mediaType, positionMs, durationMs, updatedAt) VALUES (9, 1, 12, 'MOVIE', 600000, 2400000, 100)")
            db39.execSQL(reminderSql(id = 11, profileId = 1))
            db39.version = 39
        } finally {
            db39.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = db.openHelper.writableDatabase
            assertEquals(CURRENT_VERSION, sqlite.version)
            OwnTVDatabase.REDUNDANT_CATALOGUE_INDEXES_V41.forEach { assertMissing(sqlite, "index", it) }
            assertMissing(sqlite, "index", "index_reminders_channelId_programStartMs")
            assertIndexExists(sqlite, "index_reminders_profileId_channelId_programStartMs")

            assertCount(sqlite, "profiles", 2)
            assertCount(sqlite, "sources", 1)
            assertCount(sqlite, "channels", 50)
            assertCount(sqlite, "movies", 50)
            assertEquals(1L, countRows(sqlite, "SELECT COUNT(*) FROM channels WHERE id = 42 AND name = 'Channel 42' AND streamUrl = 'http://example.invalid/42'"))
            assertEquals(1L, countRows(sqlite, "SELECT COUNT(*) FROM profiles WHERE id = 1 AND pinHash = 'synthetic-hash'"))
            assertColumnValue(sqlite, "favorites", "itemId", 3L, 42L)
            assertColumnValue(sqlite, "watch_history", "watchedAt", 7L, 100L)
            assertColumnValue(sqlite, "playback_progress", "positionMs", 9L, 600000L)
            assertColumnValue(sqlite, "reminders", "programStartMs", 11L, 1000L)

            sqlite.execSQL(reminderSql(id = 12, profileId = 2)) // same programme, other profile: allowed since v40
            assert(runCatching { sqlite.execSQL(reminderSql(id = 13, profileId = 1)) }.isFailure) {
                "one profile must still not hold the same reminder twice"
            }
            assertCount(sqlite, "reminders", 2)
            assertHealthy(sqlite)
        } finally {
            db.close()
        }
    }

    private fun reminderSql(id: Int, profileId: Int) =
        "INSERT INTO reminders (id, profileId, sourceId, channelId, channelName, programTitle, programStartMs, programEndMs, triggerAtMs, createdAtMs) " +
            "VALUES ($id, $profileId, 5, 42, 'Channel 42', 'Synthetic show', 1000, 2000, 900, 1)"

    private fun assertHealthy(db: SupportSQLiteDatabase) {
        db.query("PRAGMA integrity_check").use { it.moveToFirst(); assertEquals("ok", it.getString(0)) }
        db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
    }

    private fun indexNameOf(createSql: String) =
        createSql.substringAfter("IF NOT EXISTS `").substringBefore('`')

    private fun identityHashOf(version: Int): String {
        val asset = "tv.own.owntv.core.database.OwnTVDatabase/$version.json"
        val json = JSONObject(testContext.assets.open(asset).bufferedReader().use { it.readText() })
        return json.getJSONObject("database").getString("identityHash")
    }

    private fun assertMissing(db: SupportSQLiteDatabase, type: String, name: String) {
        assertEquals(
            "$type $name should not exist yet",
            0L,
            countRows(db, "SELECT COUNT(*) FROM sqlite_master WHERE type = ? AND name = ?", arrayOf<Any?>(type, name)),
        )
    }

    private fun openWithAllMigrations() = Room.databaseBuilder(context, OwnTVDatabase::class.java, DB_NAME)
        .addMigrations(
            OwnTVDatabase.MIGRATION_1_2,
            OwnTVDatabase.MIGRATION_2_3,
            OwnTVDatabase.MIGRATION_3_4,
            OwnTVDatabase.MIGRATION_4_6,
            OwnTVDatabase.MIGRATION_6_7,
            OwnTVDatabase.MIGRATION_7_8,
            OwnTVDatabase.MIGRATION_8_9,
            OwnTVDatabase.MIGRATION_9_10,
            OwnTVDatabase.MIGRATION_10_11,
            OwnTVDatabase.MIGRATION_11_12,
            OwnTVDatabase.MIGRATION_12_13,
            OwnTVDatabase.MIGRATION_13_14,
            OwnTVDatabase.MIGRATION_14_15,
            OwnTVDatabase.MIGRATION_15_16,
            OwnTVDatabase.MIGRATION_16_17,
            OwnTVDatabase.MIGRATION_17_18,
            OwnTVDatabase.MIGRATION_18_19,
            OwnTVDatabase.MIGRATION_19_20,
            OwnTVDatabase.MIGRATION_20_21,
            OwnTVDatabase.MIGRATION_21_22,
            OwnTVDatabase.MIGRATION_22_23,
            OwnTVDatabase.MIGRATION_23_24,
            OwnTVDatabase.MIGRATION_24_25,
            OwnTVDatabase.MIGRATION_25_26,
            OwnTVDatabase.MIGRATION_26_27,
            OwnTVDatabase.MIGRATION_27_28,
            OwnTVDatabase.MIGRATION_28_29,
            OwnTVDatabase.MIGRATION_29_30,
            OwnTVDatabase.MIGRATION_30_31,
            OwnTVDatabase.MIGRATION_31_32,
            OwnTVDatabase.MIGRATION_32_33,
            OwnTVDatabase.MIGRATION_33_34,
            OwnTVDatabase.MIGRATION_34_35,
            OwnTVDatabase.MIGRATION_35_36,
            OwnTVDatabase.MIGRATION_36_37,
            OwnTVDatabase.MIGRATION_37_38,
            OwnTVDatabase.MIGRATION_38_39,
            OwnTVDatabase.MIGRATION_39_40,
            OwnTVDatabase.MIGRATION_40_41,
        )
        .allowMainThreadQueries()
        .build()

    private fun bootstrapVersion2Database() {
        val db = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db, "tv.own.owntv.core.database.OwnTVDatabase/2.json")
            seedVersion2Data(db)
            db.version = 2
        } finally {
            db.close()
        }
    }

    private fun bootstrapVersion7Database() {
        val db = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db, "tv.own.owntv.core.database.OwnTVDatabase/7.json")
            seedVersion7Data(db)
            db.version = 7
        } finally {
            db.close()
        }
    }

    private fun bootstrapVersion29Database() {
        val db = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db, "tv.own.owntv.core.database.OwnTVDatabase/29.json")
            db.execSQL(
                "INSERT INTO sources (id, name, type, url, username, password, mac, " +
                    "stalkerSerialNumber, stalkerDeviceId, stalkerDeviceId2, stalkerSignature, " +
                    "userAgent, epgUrl, syncLive, syncMovies, syncSeries, hlsSupported, preferHls, " +
                    "livePrerollSecs, maxConnections, createdAt, lastSyncAt) VALUES " +
                    "(10, 'Source A', '${SourceType.XTREAM.name}', 'https://a.example', NULL, NULL, NULL, " +
                    "NULL, NULL, NULL, NULL, NULL, NULL, 1, 1, 1, 0, 0, -1, 0, 1, NULL), " +
                    "(11, 'Source B', '${SourceType.XTREAM.name}', 'https://b.example', NULL, NULL, NULL, " +
                    "NULL, NULL, NULL, NULL, NULL, NULL, 1, 1, 1, 0, 0, -1, 0, 1, NULL)",
            )
            db.version = 29
        } finally {
            db.close()
        }
    }

    private fun trendingState(sourceId: Long, generationId: String) = TrendingSnapshotEntity(
        sourceId = sourceId,
        status = TrendingSnapshotStatus.ELIGIBLE,
        metadataLanguage = "de-DE",
        refreshedAt = 1_000,
        candidateFetchedAt = 900,
        generationId = generationId,
        itemCount = 5,
        lastAttemptStatus = tv.own.owntv.core.database.entity.TrendingAttemptStatus.SUCCESS,
    )

    private fun trendingItems(sourceId: Long, generationId: String, titlePrefix: String) =
        (0 until 5).map { position ->
            val mediaType = if (position % 2 == 0) MediaType.MOVIE else MediaType.SERIES
            TrendingItemEntity(
                sourceId = sourceId,
                position = position,
                tmdbId = 1_000 + position,
                mediaType = mediaType,
                trendingRank = position + 1,
                providerItemId = 2_000L + position,
                providerRemoteId = "remote-$position",
                providerStableKey = "remote-$position",
                providerRawName = "$titlePrefix ${position + 1}",
                canonicalTitle = "$titlePrefix ${position + 1}",
                providerLanguage = "DE",
                advertisedQuality = "FHD",
                advertisedCapabilities = null,
                localizedTitle = "$titlePrefix ${position + 1}",
                originalTitle = null,
                year = 2026,
                overview = null,
                posterPath = null,
                backdropPath = null,
                rating = 8.0,
                trailerKey = null,
                generationId = generationId,
                refreshedAt = 1_000,
            )
        }

    private fun bootstrapVersion3Database() {
        val db = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db, "tv.own.owntv.core.database.OwnTVDatabase/3.json")
            seedVersion3Data(db)
            db.version = 3
        } finally {
            db.close()
        }
    }

    /** Representative v3.2.0 user data (column lists match 3.json exactly). */
    private fun seedVersion3Data(db: SQLiteDatabase) {
        db.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
        db.execSQL("INSERT INTO sources (id, name, type, url, username, password, userAgent, epgUrl, createdAt, lastSyncAt) VALUES (10, 'Playlist', '${SourceType.XTREAM.name}', 'https://example.test', 'user', 'pass', NULL, NULL, 2, 3)")
        db.execSQL("INSERT INTO profile_source (profileId, sourceId) VALUES (1, 10)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (20, 10, '${MediaType.LIVE.name}', 'Live', 'cat-live', 0)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (21, 10, '${MediaType.MOVIE.name}', 'Movies', 'cat-movies', 1)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (22, 10, '${MediaType.SERIES.name}', 'Series', 'cat-series', 2)")
        db.execSQL(
            "INSERT INTO channels (id, sourceId, categoryId, name, logoUrl, streamUrl, epgChannelId, number, remoteId, sortOrder, catchup, catchupDays, catchupSource) " +
                "VALUES (30, 10, 20, 'News', 'https://example.test/logo.png', 'https://example.test/live.m3u8', 'news-epg', 1, 'ch-30', 0, 1, 7, 'default')",
        )
        db.execSQL(
            "INSERT INTO movies (id, sourceId, categoryId, name, posterUrl, backdropUrl, year, rating, durationSecs, plot, streamUrl, containerExt, remoteId, addedAt, sortOrder) " +
                "VALUES (40, 10, 21, 'Movie One', 'https://example.test/movie.jpg', NULL, 2026, 8.1, 7200, 'Plot', 'https://example.test/movie.mp4', 'mp4', 'movie-40', 4, 0)",
        )
        db.execSQL(
            "INSERT INTO series (id, sourceId, categoryId, name, posterUrl, backdropUrl, year, rating, plot, remoteId, sortOrder) " +
                "VALUES (50, 10, 22, 'Show One', 'https://example.test/show.jpg', NULL, 2026, 8.4, 'Plot', 'series-50', 0)",
        )
        db.execSQL("INSERT INTO seasons (id, seriesId, seasonNumber, name, remoteId) VALUES (60, 50, 1, 'Season 1', 'season-1')")
        db.execSQL(
            "INSERT INTO episodes (id, seriesId, seasonId, seasonNumber, episodeNumber, name, plot, streamUrl, durationSecs, containerExt, remoteId) " +
                "VALUES (70, 50, 60, 1, 1, 'Episode 1', NULL, 'https://example.test/episode1.mp4', 3600, 'mp4', 'episode-70')",
        )
        db.execSQL("INSERT INTO favorites (id, profileId, mediaType, itemId, addedAt) VALUES (80, 1, '${MediaType.LIVE.name}', 30, 100)")
        db.execSQL("INSERT INTO favorites (id, profileId, mediaType, itemId, addedAt) VALUES (81, 1, '${MediaType.MOVIE.name}', 40, 101)")
        db.execSQL("INSERT INTO favorites (id, profileId, mediaType, itemId, addedAt) VALUES (82, 1, '${MediaType.SERIES.name}', 50, 102)")
        db.execSQL("INSERT INTO watch_history (id, profileId, mediaType, itemId, watchedAt) VALUES (85, 1, '${MediaType.MOVIE.name}', 40, 110)")
        db.execSQL("INSERT INTO playback_progress (id, profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (90, 1, '${MediaType.MOVIE.name}', 40, 120000, 7200000, 200)")
        db.execSQL("INSERT INTO playback_progress (id, profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (91, 1, '${MediaType.EPISODE.name}', 70, 150000, 3600000, 201)")
        db.execSQL("INSERT INTO epg_channels (id, sourceId, epgChannelId, displayName) VALUES (1, -1, 'news', 'News')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (10, -1, 'news', 1000, 2000, 'News One', 'A')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (11, -1, 'news', 1000, 2000, 'News Duplicate', 'B')")
    }

    private fun executeSchemaQueries(db: SQLiteDatabase, assetPath: String) {
        val json = JSONObject(testContext.assets.open(assetPath).bufferedReader().use { it.readText() })
        val database = json.getJSONObject("database")
        val entities = database.getJSONArray("entities")
        for (entityIndex in 0 until entities.length()) {
            val entity = entities.getJSONObject(entityIndex)
            val tableName = entity.getString("tableName")
            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", tableName))
            val indices = entity.optJSONArray("indices") ?: continue
            for (index in 0 until indices.length()) {
                db.execSQL(indices.getJSONObject(index).getString("createSql").replace("\${TABLE_NAME}", tableName))
            }
        }
        val setupQueries = database.getJSONArray("setupQueries")
        for (index in 0 until setupQueries.length()) {
            db.execSQL(setupQueries.getString(index))
        }
    }

    private fun seedVersion2Data(db: SQLiteDatabase) {
        db.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
        db.execSQL("INSERT INTO sources (id, name, type, url, username, password, userAgent, epgUrl, createdAt, lastSyncAt) VALUES (10, 'Playlist', '${SourceType.XTREAM.name}', 'https://example.test', 'user', 'pass', NULL, NULL, 2, 3)")
        db.execSQL("INSERT INTO profile_source (profileId, sourceId) VALUES (1, 10)")

        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (20, 10, '${MediaType.LIVE.name}', 'Live', 'cat-live', 0)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (21, 10, '${MediaType.MOVIE.name}', 'Movies', 'cat-movies', 1)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (22, 10, '${MediaType.SERIES.name}', 'Series', 'cat-series', 2)")

        db.execSQL("INSERT INTO channels (id, sourceId, categoryId, name, logoUrl, streamUrl, epgChannelId, number, remoteId, sortOrder) VALUES (30, 10, 20, 'News', 'https://example.test/logo.png', 'https://example.test/live.m3u8', 'news-epg', 1, 'ch-30', 0)")
        db.execSQL("INSERT INTO movies (id, sourceId, categoryId, name, posterUrl, backdropUrl, year, rating, durationSecs, plot, streamUrl, containerExt, remoteId, addedAt, sortOrder) VALUES (40, 10, 21, 'Movie One', 'https://example.test/movie.jpg', NULL, 2026, 8.1, 7200, 'Plot', 'https://example.test/movie.mp4', 'mp4', 'movie-40', 4, 0)")
        db.execSQL("INSERT INTO series (id, sourceId, categoryId, name, posterUrl, backdropUrl, year, rating, plot, remoteId, sortOrder) VALUES (50, 10, 22, 'Series One', 'https://example.test/show.jpg', NULL, 2026, 8.4, 'Plot', 'series-50', 0)")
        db.execSQL("INSERT INTO seasons (id, seriesId, seasonNumber, name, remoteId) VALUES (60, 50, 1, 'Season 1', 'season-1')")
        db.execSQL("INSERT INTO episodes (id, seriesId, seasonId, seasonNumber, episodeNumber, name, plot, streamUrl, durationSecs, containerExt, remoteId) VALUES (70, 50, 60, 1, 1, 'Episode 1', 'Plot', 'https://example.test/episode1.mp4', 3600, 'mp4', 'episode-70')")

        db.execSQL("INSERT INTO watch_history (id, profileId, mediaType, itemId, watchedAt) VALUES (80, 1, '${MediaType.LIVE.name}', 30, 100)")
        db.execSQL("INSERT INTO watch_history (id, profileId, mediaType, itemId, watchedAt) VALUES (81, 1, '${MediaType.MOVIE.name}', 40, 101)")
        db.execSQL("INSERT INTO watch_history (id, profileId, mediaType, itemId, watchedAt) VALUES (82, 1, '${MediaType.SERIES.name}', 50, 102)")

        db.execSQL("INSERT INTO playback_progress (id, profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (90, 1, '${MediaType.MOVIE.name}', 40, 120000, 7200000, 200)")
        db.execSQL("INSERT INTO playback_progress (id, profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (91, 1, '${MediaType.EPISODE.name}', 70, 150000, 3600000, 201)")
    }

    private fun seedVersion7Data(db: SQLiteDatabase) {
        db.execSQL("INSERT INTO epg_channels (id, sourceId, epgChannelId, displayName) VALUES (1, -1, 'news', 'News')")
        db.execSQL("INSERT INTO epg_channels (id, sourceId, epgChannelId, displayName) VALUES (2, -1, 'sports', 'Sports')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (10, -1, 'news', 1000, 2000, 'News One', 'A')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (11, -1, 'news', 1000, 2000, 'News Duplicate', 'B')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (12, -1, 'sports', 3000, 4000, 'Sports One', 'C')")
    }

    private fun assertTableExists(db: SupportSQLiteDatabase, table: String) {
        assertEquals(1L, countRows(db, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf<Any?>(table)))
    }

    private fun assertIndexExists(db: SupportSQLiteDatabase, index: String) {
        assertEquals(1L, countRows(db, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = ?", arrayOf<Any?>(index)))
    }

    /** Plain `PRAGMA table_info`: the `pragma_table_info()` table function needs SQLite 3.16, newer than Android 7's. */
    private fun assertColumnExists(db: SupportSQLiteDatabase, table: String, column: String) {
        val columns = db.query("PRAGMA table_info(`$table`)").use { cursor ->
            val name = cursor.getColumnIndexOrThrow("name")
            buildList { while (cursor.moveToNext()) add(cursor.getString(name)) }
        }
        assertEquals("column $table.$column", 1, columns.count { it == column })
    }

    private fun assertColumnValue(db: SupportSQLiteDatabase, table: String, column: String, rowId: Long, expected: Long?) {
        db.query(SimpleSQLiteQuery("SELECT `$column` FROM `$table` WHERE id = ?", arrayOf(rowId))).use { cursor ->
            if (!cursor.moveToFirst()) throw AssertionError("Row $rowId not found in $table")
            val actual = if (cursor.isNull(0)) null else cursor.getLong(0)
            assertEquals(expected, actual)
        }
    }

    private fun assertCount(db: SupportSQLiteDatabase, table: String, expected: Long) {
        assertEquals(expected, countRows(db, "SELECT COUNT(*) FROM `$table`"))
    }

    private fun countRows(db: SupportSQLiteDatabase, sql: String, args: Array<Any?> = emptyArray()): Long {
        db.query(SimpleSQLiteQuery(sql, args)).use { cursor ->
            if (!cursor.moveToFirst()) return 0L
            return cursor.getLong(0)
        }
    }

    companion object {
        private const val DB_NAME = "owntv-migration-test.db"

        /** Must match `@Database(version = …)` on [OwnTVDatabase]. */
        private const val CURRENT_VERSION = 41

        /**
         * Every version with an exported schema that a real database can be sitting at.
         * Deliberate omissions:
         *  - 1 and 8 were never exported, so no database can be reconstructed at them.
         *  - 5 exists on disk but was never public and has no migration out of it (MIGRATION_4_6
         *    jumps over it); see [migration4to6IsANoOpBecauseVersion5WasNeverPublic].
         */
        private val MIGRATABLE_START_VERSIONS = listOf(2, 3, 4, 6, 7, 9) + (10 until CURRENT_VERSION)
    }
}
