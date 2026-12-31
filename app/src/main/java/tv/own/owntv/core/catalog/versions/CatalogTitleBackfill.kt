package tv.own.owntv.core.catalog.versions

import tv.own.owntv.core.catalog.ProviderCatalogMetadata
import tv.own.owntv.core.catalog.ProviderCatalogMetadataParser
import tv.own.owntv.core.diagnostics.SafeLog

/** One table's rows as the backfill pages and rewrites them (movies or series). */
interface TitleRowStore {
    val label: String
    suspend fun page(after: Long, limit: Int, missingOnly: Boolean): List<TitleRow>
    suspend fun writeDerived(id: Long, parsed: ProviderCatalogMetadata)
    /** One page's changes; the real tables write them in one transaction (one disk flush, one refresh of the screens). */
    suspend fun writePage(rows: List<Pair<Long, ProviderCatalogMetadata>>) = rows.forEach { (id, parsed) -> writeDerived(id, parsed) }
}

/** Which parse rules the stored derived fields were written with. */
interface TitleRulesVersionStore {
    suspend fun read(): Int
    suspend fun write(version: Int)
}

/**
 * Keeps every movie and series row's derived title fields (signature, year, quality, picture, language)
 * computed with the current parse rules — what version discovery groups by.
 *
 * - **Missing:** rows written before schema v31 kept an empty signature until something rewrote them,
 *   and the existing backfill only ran for playlists with Now Trending on. Every run fills them.
 * - **Rules changed:** when [ProviderCatalogMetadataParser.RULES_VERSION] is newer than the stored one,
 *   every row is re-parsed once and only rows whose result differs are written; then the new version is
 *   stored. An interrupted pass leaves the old version stored, so it simply runs again.
 *
 * Pages of [pageSize] rows in id order (a rowid range read, never one whole-catalogue query). Before each
 * page it waits through [waitForIdle], so a catalogue sync always goes first, and only the derived
 * columns are written — the provider's own fields stay as they are.
 */
class CatalogTitleBackfill(
    private val stores: List<TitleRowStore>,
    private val versions: TitleRulesVersionStore,
    private val waitForIdle: suspend () -> Unit,
    private val pageSize: Int = PAGE_SIZE,
    private val parse: (String, Int?) -> ProviderCatalogMetadata = ProviderCatalogMetadataParser::parse,
    private val currentVersion: Int = ProviderCatalogMetadataParser.RULES_VERSION,
) {
    data class Report(val scanned: Int, val written: Int, val fullPass: Boolean)

    suspend fun run(): Report {
        val fullPass = versions.read() < currentVersion
        var scanned = 0
        var written = 0
        for (store in stores) {
            var after = 0L
            while (true) {
                waitForIdle()
                val page = store.page(after, pageSize, missingOnly = !fullPass)
                if (page.isEmpty()) break
                val changed = page.mapNotNull { row -> parse(row.name, row.year).takeIf { row.differsFrom(it) }?.let { row.id to it } }
                if (changed.isNotEmpty()) store.writePage(changed)
                written += changed.size
                scanned += page.size
                after = page.last().id
                if (page.size < pageSize) break
            }
            SafeLog.i(TAG, "${store.label}: scanned=$scanned written=$written fullPass=$fullPass")
        }
        if (fullPass) versions.write(currentVersion)
        return Report(scanned, written, fullPass)
    }

    companion object {
        private const val TAG = "CatalogTitleBackfill"
        const val PAGE_SIZE = 500

        /**
         * The rules version an install with no stored version is on. It was not stored before
         * version 2, so such an install has rows of version 1 and gets one full pass; a new install finds
         * nothing to rewrite in it.
         */
        const val BASELINE_VERSION = 1

        internal fun TitleRow.differsFrom(p: ProviderCatalogMetadata): Boolean =
            canonicalTitle != p.canonicalTitle ||
                titleSignature != p.titleSignature ||
                parsedYear != p.parsedYear ||
                providerLanguage != p.language ||
                qualityRank != p.qualityRank ||
                advertisedCapabilities != p.capabilities
    }
}
