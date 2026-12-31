package tv.own.owntv.core.database.recovery

/**
 * DATA-001 Phase 2: what each table of the v38 schema is, verified against its dependants (not assumed).
 *
 * - [Kind.PERMANENT]: customer data that exists nowhere else — losing a row is a real loss, so recovery copies
 *   it row by row around damage and reports anything it could not read.
 * - [Kind.ANCHOR]: the provider catalog. It can be downloaded again, BUT favourites, history, progress, Continue
 *   Watching, custom groups and downloads point at these rows by id (`itemId`), and a fresh download gives new
 *   ids — so it is NOT freely replaceable: recovery copies it like permanent data, and rows it cannot read are
 *   re-added by the next playlist refresh (their favourites cannot be re-linked; that is reported).
 * - [Kind.REPLACEABLE]: nothing customer-owned refers to it; it is rebuilt by the next guide/metadata refresh.
 *   Recovery copies it when readable and otherwise leaves it empty.
 * - [Kind.DERIVED]: full-text indexes rebuilt from their content tables after the copy.
 *
 * Settings, the active profile, parental-control options and guide-feed definitions live in DataStore /
 * SharedPreferences files, not in this database, and are untouched by any database recovery. Profile PINs and
 * Kids flags are columns of `profiles` (PERMANENT).
 */
object DatabaseContents {
    enum class Kind { PERMANENT, ANCHOR, REPLACEABLE, DERIVED }

    /**
     * Earlier schema versions whose tables and columns are IDENTICAL to a newer one (they differ only in indexes),
     * so a damaged file of that version can be copied column for column into a fresh schema of the newer one.
     * v38 -> v39 (PERF-005) only dropped two indexes: a v38 database already waiting for repair when the app is
     * updated (the open gate stops its migration from running) can still be repaired. A unit test compares the two
     * exported Room schemas, so an entry here can never hide a real column change.
     * v39 -> v40 (OwnTV 5.2.3 audit F3) only replaced the reminders unique index with a looser per-profile one, so
     * every row of a v38 or v39 file also fits v40.
     * v40 -> v41 (OwnTV 5.2.3 audit WP-D) only dropped four non-unique catalogue indexes.
     */
    val TABLE_IDENTICAL_PREVIOUS: Map<Long, Set<Long>> = mapOf(39L to setOf(38L), 40L to setOf(39L, 38L), 41L to setOf(40L, 39L, 38L))

    fun copyCompatible(damagedVersion: Long, freshVersion: Long?): Boolean =
        damagedVersion == freshVersion || damagedVersion in TABLE_IDENTICAL_PREVIOUS[freshVersion].orEmpty()

    val PERMANENT = setOf(
        "profiles",                 // names, PIN hashes, Kids / parental flags
        "sources",                  // playlists and their logins
        "profile_source",           // which profile sees which playlist
        "favorites", "watch_history", "playback_progress", // favourites, history, Continue Watching / resume
        "content_order", "custom_category_members", "series_sort_order", // the user's own ordering and groups
        "playback_prefs",           // per-title zoom / volume
        "downloads",                // download ownership (the files are on disk)
        "reminders",
        "subtitle_cache", "subtitle_selection", "subtitle_timing", "subtitle_link", // chosen / imported subtitles
    )

    val ANCHOR = setOf("categories", "channels", "movies", "series", "seasons", "episodes")

    val REPLACEABLE = setOf(
        "epg_channels", "epg_programmes",
        "metadata_cache", "metadata_match", "provider_metadata_cache",
        "trending_snapshots", "trending_items",
        "tv_provider_programs", // launcher rows, reconciled from history on the next refresh
    )

    val DERIVED = setOf("channels_fts", "movies_fts", "series_fts", "episodes_fts")

    /** Unknown tables (a future schema) are treated as permanent: never assume data is disposable. */
    fun kindOf(table: String): Kind = when (table) {
        in REPLACEABLE -> Kind.REPLACEABLE
        in ANCHOR -> Kind.ANCHOR
        in DERIVED -> Kind.DERIVED
        else -> Kind.PERMANENT
    }
}
