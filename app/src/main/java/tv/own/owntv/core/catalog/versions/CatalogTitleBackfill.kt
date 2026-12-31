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
    /** How far an unfinished full pass came ([TitlePassProgress.text]); cleared by [write]. */
    suspend fun progress(): String? = null
    suspend fun saveProgress(text: String) {}
}

/** Everything up to row [after] of [label] is done for rules [version]. */
internal data class TitlePassProgress(val version: Int, val label: String, val after: Long) {
    val text get() = "$version:$label:$after"
    companion object {
        fun of(text: String?): TitlePassProgress? = text?.split(':')?.takeIf { it.size == 3 }?.let { (v, l, a) ->
            TitlePassProgress(v.toIntOrNull() ?: return null, l, a.toLongOrNull() ?: return null)
        }
    }
}

/**
 * Keeps every movie and series row's derived title fields (signature, year, quality, picture, language)
 * computed with the current parse rules — what version discovery groups by.
 *
 * - **Missing:** rows written before schema v31 kept an empty signature until something rewrote them,
 *   and the existing backfill only ran for playlists with Now Trending on. Every run fills them.
 * - **Rules changed:** when [ProviderCatalogMetadataParser.RULES_VERSION] is newer than the stored one,
 *   every row is re-parsed once and only rows whose result differs are written; then the new version is
 *   stored. An interrupted pass (a big catalogue takes minutes, and Android may stop background work) goes on from its
 *   last saved row at the next start: rows a sync writes meanwhile already have the current rules.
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
        val resume = if (fullPass) TitlePassProgress.of(versions.progress())?.takeIf { p -> p.version == currentVersion && stores.any { it.label == p.label } } else null
        val from = resume?.let { p -> stores.indexOfFirst { it.label == p.label } } ?: 0
        for ((i, store) in stores.withIndex()) {
            if (i < from) continue
            var after = if (i == from) resume?.after ?: 0L else 0L
            var pages = 0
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
                if (fullPass && ++pages % SAVE_EVERY_PAGES == 0) versions.saveProgress(TitlePassProgress(currentVersion, store.label, after).text)
            }
            SafeLog.i(TAG, "${store.label}: scanned=$scanned written=$written fullPass=$fullPass")
        }
        if (fullPass) versions.write(currentVersion)
        return Report(scanned, written, fullPass)
    }

    companion object {
        private const val TAG = "CatalogTitleBackfill"
        const val PAGE_SIZE = 500
        const val SAVE_EVERY_PAGES = 20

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
