package tv.own.owntv.features.askai

import java.text.Normalizer
import java.util.Locale

/**
 * Where a live channel is from, read from what the provider gives: its category ("USA | Local NBC", "CA | Sports ⚽",
 * "Mexico") first, then a tag in front of its name ("AU: ESPN 1", "Amazon US: CNN Max", "BRA: ESPN 2"). The category
 * wins: "CA | Fresno | NBC KSEE" is a California station filed under "USA | Local NBC", not a Canadian channel.
 *
 * Codes are ISO 3166 alpha-2, except UK (as providers and customers write it) and [ARABIC] for the "AR | …" Arabic
 * packages (Argentina is written out or "ARG:"). Null: the provider says nothing about it ("EN | 4K UHD", "24/7").
 */
object AskAiChannelRegion {
    const val US = "US"
    const val ARABIC = "XA"
    const val CARIBBEAN = "CARIB"
    const val AFRICA = "AFRICA"

    /** The regions the customer can choose as their preferred one (Ask AI settings), US first (the default). */
    val CHOICES = listOf("US", "CA", "UK", "AU", "IE", "MX", "ES", "FR", "DE", "IT", "BR")

    private val CATEGORY_WORDS: Map<String, String> = mapOf(
        "usa" to "US", "us" to "US", "united states" to "US",
        "uk" to "UK", "gb" to "UK", "united kingdom" to "UK", "england" to "UK", "scotland" to "UK",
        "ca" to "CA", "canada" to "CA",
        "au" to "AU", "australia" to "AU", "nz" to "NZ", "new zealand" to "NZ",
        "ie" to "IE", "ireland" to "IE",
        "ar" to ARABIC, "arabic" to ARABIC,
        "mx" to "MX", "mexico" to "MX", "méxico" to "MX",
        "es" to "ES", "españa" to "ES", "espana" to "ES", "spain" to "ES",
        "fr" to "FR", "france" to "FR", "de" to "DE", "germany" to "DE", "deutschland" to "DE",
        "it" to "IT", "italy" to "IT", "italia" to "IT", "pt" to "PT", "portugal" to "PT",
        "nl" to "NL", "netherlands" to "NL", "be" to "BE", "belgium" to "BE", "at" to "AT", "austria" to "AT",
        "ch" to "CH", "switzerland" to "CH", "pl" to "PL", "poland" to "PL", "se" to "SE", "sweden" to "SE",
        "no" to "NO", "norway" to "NO", "dk" to "DK", "denmark" to "DK", "fi" to "FI", "finland" to "FI",
        "br" to "BR", "brazil" to "BR", "brasil" to "BR", "argentina" to "AR", "chile" to "CL", "colombia" to "CO",
        "peru" to "PE", "uruguay" to "UY", "paraguay" to "PY", "bolivia" to "BO", "ecuador" to "EC",
        "caribbean" to "CARIB", "carib" to "CARIB", "india" to "IN", "pakistan" to "PK", "philippine" to "PH",
        "turkey" to "TR", "greece" to "GR", "israel" to "IL", "japan" to "JP", "korea" to "KR", "china" to "CN",
        "africa" to "AFRICA", "russia" to "RU", "ukraine" to "UA",
    )

    /** Name tags: the two-letter ones, the three-letter ones providers use, and US services that only carry US channels. */
    private val NAME_TAGS: Map<String, String> = CATEGORY_WORDS - setOf("ar", "de", "it", "no", "at", "be", "in") + mapOf(
        "amazon us" to "US", "tubi" to "US", "xumo" to "US", "pluto" to "US", "peacock" to "US", "sling" to "US",
        "roku" to "US", "nfl teams" to "US",
        "bra" to "BR", "arg" to "AR", "chl" to "CL", "col" to "CO", "mex" to "MX", "per" to "PE", "uru" to "UY",
        "de" to "DE", "it" to "IT", "ca" to "CA", "carib" to "CARIB",
    )

    // "AR | Jonesboro | NBC 8 KAIT": a US local station (state | city | network).
    private val US_LOCAL = Regex("""^\s*[A-Z]{2}\s*\|\s*[^|]+\|\s*""")
    private val SPLIT = Regex("""\s*[|:]\s*""")
    private val SMALL_CAPS = Regex("""[ᴀ-ᶿʰ-˿⁰-₟]+""")

    fun of(name: String, category: String?): String? = fromCategory(category) ?: fromName(name)

    fun fromCategory(category: String?): String? {
        val head = category?.let { clean(it).split(SPLIT).firstOrNull() }?.trim()?.lowercase(Locale.ROOT) ?: return null
        CATEGORY_WORDS[head]?.let { return it }
        // "Germany - Deutschland", "India - भारत", "Thailand - ประเทศไทย", "France | Général"
        return CATEGORY_WORDS[head.substringBefore(" - ").trim()]
    }

    fun fromName(name: String): String? {
        val text = clean(name)
        if (US_LOCAL.containsMatchIn(text)) return US
        val parts = text.split(SPLIT)
        if (parts.size < 2) return null
        // "Ex-Yu | Srb: Fox Movies": the first tag that names a place
        for (tag in parts.dropLast(1).take(2)) NAME_TAGS[tag.trim().lowercase(Locale.ROOT)]?.let { return it }
        return null
    }

    private fun clean(s: String) = SMALL_CAPS.replace(s, " ").trim()

    // ---- the customer's question ----

    /**
     * A country the customer asked for ("UK ESPN", "Canadian TSN", "ESPN de México", "TSN canadienne"), and the
     * channel name without it. Region words are matched as whole words; "us" only as a capitalised tag ("US ESPN").
     */
    data class Asked(val region: String?, val name: String)

    private val ASKED_WORDS: List<Pair<Regex, String>> = listOf(
        "(?:usa|u\\.s\\.a?\\.?|united states|american|estados unidos|estadounidense|am[ée]ricaine?|[ée]tats[- ]unis)" to US,
        "(?:uk|u\\.k\\.|british|britain|united kingdom|england|reino unido|brit[áa]nic[oa]|britannique|royaume[- ]uni)" to "UK",
        "(?:canada|canadian|canadiense|canadienne?|canad[áa])" to "CA",
        "(?:australia|australian|aussie|australien(?:ne)?|australiano|australie)" to "AU",
        "(?:ireland|irish|irlanda|irland[ée]s|irlande|irlandaise?)" to "IE",
        "(?:mexico|m[ée]xico|mexican|mexicano|mexicaine?|mexique)" to "MX",
        "(?:spain|espa[ñn]a|espagne)" to "ES",
        "(?:france|francia)" to "FR",
        "(?:germany|alemania|allemagne|deutschland)" to "DE",
        "(?:italy|italia|italie)" to "IT",
        "(?:brazil|brasil|brazilian|br[ée]sil)" to "BR",
        "(?:argentina|argentine|argentino)" to "AR",
        "(?:new zealand|nueva zelanda|nouvelle[- ]z[ée]lande)" to "NZ",
    ).map { (words, code) -> Regex("""(?i)(?<![\p{L}\p{N}])(?:from |de |del |d'|du |en )?(?:the )?$words(?![\p{L}\p{N}])""") to code }

    private val TAG_FIRST = Regex("""^(US|UK|CA|AU|IE|MX|NZ)\s*[:|]?\s+""")
    private val TAG_LAST = Regex("""\s+(US|UK|CA|AU|IE|MX|NZ)$""")
    private val SPACES = Regex("""\s+""")

    fun asked(text: String): Asked {
        TAG_FIRST.find(text)?.let { m -> return Asked(m.groupValues[1], text.substring(m.range.last + 1).trim()) }
        TAG_LAST.find(text)?.let { m -> return Asked(m.groupValues[1], text.substring(0, m.range.first).trim()) }
        for ((re, code) in ASKED_WORDS) {
            val m = re.find(text) ?: continue
            val rest = text.removeRange(m.range).replace(SPACES, " ").trim()
            return Asked(code, rest.ifEmpty { text })
        }
        return Asked(null, text)
    }

    // ---- quality and kind, from the name ----

    private val UHD = Regex("""(?i)(?<![\p{L}\p{N}])(?:8K|4K|UHD|2160P)(?![\p{L}\p{N}])""")
    private val FHD = Regex("""(?i)(?<![\p{L}\p{N}])(?:FHD|1080P|HEVC)(?![\p{L}\p{N}])""")
    private val HD = Regex("""(?i)(?<![\p{L}\p{N}])(?:HD|720P|ᴴᴰ)(?![\p{L}\p{N}])""")
    private val SD = Regex("""(?i)(?<![\p{L}\p{N}])(?:SD|LOW BANDWIDTH)(?![\p{L}\p{N}])""")
    private val MARKERS = Regex("""(?i)(?<![\p{L}\p{N}])(?:8K|4K|UHD|2160P|FHD|1080P|HEVC|HD|720P|SD|HDR|ᴴᴰ|[0-9]\.[0-9])(?![\p{L}\p{N}])""")

    /** The quality the provider advertises for a channel (name, then category), as the card shows it; null if none. */
    fun quality(name: String, category: String?): String? = listOfNotNull(name, category).firstNotNullOfOrNull { s ->
        when {
            UHD.containsMatchIn(s) -> "4K"
            FHD.containsMatchIn(s) -> "FHD"
            HD.containsMatchIn(s) -> "HD"
            SD.containsMatchIn(s) -> "SD"
            else -> null
        }
    }

    /** Order among copies of one channel: FHD, HD, untagged, 4K (slow to start on low-end boxes), SD. */
    fun qualityOrder(label: String?): Int = when (label) { "FHD" -> 0; "HD" -> 1; null -> 2; "4K" -> 3; else -> 4 }

    /** The name a customer would say: no region tag, quality markers or small-caps decoration. */
    fun spokenName(name: String): String {
        var s = clean(name)
        if (US_LOCAL.containsMatchIn(s)) s = s.replaceFirst(US_LOCAL, "")
        val parts = s.split(SPLIT)
        if (parts.size >= 2 && NAME_TAGS.containsKey(parts[0].trim().lowercase(Locale.ROOT))) s = parts.drop(1).joinToString(" ")
        return MARKERS.replace(s, " ").replace(SPACES, " ").trim()
    }

    /** An event feed ("ESPN+ 13: Bears vs. Packers @ 1:00PM") or an empty slot ("ESPN+ 110: NO EVENT"). */
    fun kind(name: String): Kind {
        val n = Normalizer.normalize(name, Normalizer.Form.NFKC).uppercase(Locale.ROOT)
        return when {
            "NO EVENT" in n || "NO EVENTS" in n || n.endsWith(": OFF AIR") -> Kind.EMPTY_SLOT
            " VS" in n || " @ " in n || EVENT_SLOT.containsMatchIn(n) -> Kind.EVENT
            else -> Kind.CHANNEL
        }
    }

    private val EVENT_SLOT = Regex("""\+\s*\d{1,3}\s*:""")

    enum class Kind { CHANNEL, EVENT, EMPTY_SLOT }
}

/**
 * The order of live channels that match a search: strong matches (the name is, or starts with, what was asked) before
 * weak ones; then the asked or preferred region, then channels the provider does not place, then other countries;
 * real channels before event feeds and empty slots; then match quality, the better copy, and the shorter name.
 */
internal object AskAiChannelOrder {
    data class Row(
        val card: AskAiCard,
        /** 0 the name is what was asked, 1 starts with it, 2 other. */
        val match: Int,
        val region: String?,
        val quality: String?,
        val kind: AskAiChannelRegion.Kind,
        val spokenLength: Int,
    )

    fun regionRank(region: String?, wanted: String?): Int = when {
        wanted == null -> 0
        region == wanted -> 0
        region == null -> 1
        else -> 2
    }

    fun sort(rows: List<Row>, wanted: String?): List<Row> = rows.sortedWith(
        compareBy<Row> { if (it.match <= 1) 0 else 1 }
            .thenBy { regionRank(it.region, wanted) }
            .thenBy { it.kind.ordinal }
            .thenBy { it.match }
            .thenBy { AskAiChannelRegion.qualityOrder(it.quality) }
            .thenBy { it.spokenLength },
    )

    /** Sorted, with at most [COPIES] copies of one channel from one region (the better ones), then [limit]. */
    fun pick(rows: List<Row>, wanted: String?, limit: Int): List<AskAiCard> {
        val perChannel = HashMap<String, Int>()
        return sort(rows, wanted).filter { r ->
            val k = AskAiTitles.signature(AskAiChannelRegion.spokenName(r.card.title)) + "|" + r.region
            val n = perChannel.getOrDefault(k, 0)
            perChannel[k] = n + 1
            n < COPIES
        }.map { it.card }.distinctBy { it.key }.take(limit)
    }

    const val COPIES = 2
}
