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
    val CHOICES = CHOICE_CODES.split(',')
    private const val CHOICE_CODES = "US,CA,UK,AU,IE,MX,ES,FR,DE,IT,BR"

    /** Category heads and name tags by region: "CODE=word,word;…" (lower case, as providers write them). */
    private const val CATEGORY_TABLE =
        "US=usa,us,united states;UK=uk,gb,united kingdom,england,scotland;CA=ca,canada;AU=au,australia;NZ=nz,new zealand;IE=ie,ireland;XA=ar,arabic;MX=mx,mexico,méxico;ES=es,españa,espana,spain;FR=fr,france;DE=de,germany,deutschland;IT=it,italy,italia;PT=pt,portugal;NL=nl,netherlands;BE=be,belgium;AT=at,austria;CH=ch,switzerland;PL=pl,poland;SE=se,sweden;NO=no,norway;DK=dk,denmark;FI=fi,finland;BR=br,brazil,brasil;AR=argentina;CL=chile;CO=colombia;PE=peru;UY=uruguay;PY=paraguay;BO=bolivia;EC=ecuador;CARIB=caribbean,carib;IN=india;PK=pakistan;PH=philippine;TR=turkey;GR=greece;IL=israel;JP=japan;KR=korea;CN=china;AFRICA=africa;RU=russia;UA=ukraine"

    private val CATEGORY_WORDS: Map<String, String> = table(CATEGORY_TABLE)

    private fun table(t: String): Map<String, String> = t.split(';').flatMap { entry ->
        val code = entry.substringBefore('=')
        entry.substringAfter('=').split(',').map { it to code }
    }.toMap()

    /** Name tags: the two-letter ones, the three-letter ones providers use, and US services that only carry US channels. */
    private const val NAME_TAG_TABLE = "US=amazon us,tubi,xumo,pluto,peacock,sling,roku,nfl teams;BR=bra;AR=arg;CL=chl;CO=col;MX=mex;PE=per;UY=uru;DE=de;IT=it;CA=ca;CARIB=carib"
    private const val NOT_NAME_TAGS = "ar,de,it,no,at,be,in"

    /** Name tags: the two-letter ones, the three-letter ones providers use, and US services that only carry US channels. */
    private val NAME_TAGS: Map<String, String> = CATEGORY_WORDS - NOT_NAME_TAGS.split(',').toSet() + table(NAME_TAG_TABLE)

    // "AR | Jonesboro | NBC 8 KAIT": a US local station (state | city | network).
    private val US_LOCAL = Regex("""^\s*[A-Z]{2}\s*\|\s*[^|]+\|\s*""")
    private val SPLIT = Regex("""\s*[|:]\s*""")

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

    /** Small-caps and superscript decoration ("ᴴᴰ ᴮʳᵃˢᶦˡᵉᶦʳᵃᵒ") becomes spaces. */
    private fun clean(s: String) = s.map { ch -> if (ch.code in 0x1D00..0x1DBF || ch.code in 0x02B0..0x02FF || ch.code in 0x2070..0x209F) ' ' else ch }
        .joinToString("").trim()

    // ---- the customer's question ----

    /**
     * A country the customer asked for ("UK ESPN", "Canadian TSN", "ESPN de México", "TSN canadienne"), and the
     * channel name without it. Region words are matched as whole words; "us" only as a capitalised tag ("US ESPN").
     */
    data class Asked(val region: String?, val name: String)

    /** Words for a country in a question, EN/ES/FR, by region: "CODE=regex alternatives;…". */
    private const val ASKED_TABLE =
        """US=usa|u\.s\.a?\.?|united states|american|estados unidos|estadounidense|am[ée]ricaine?|[ée]tats[- ]unis;UK=uk|u\.k\.|british|britain|united kingdom|england|reino unido|brit[áa]nic[oa]|britannique|royaume[- ]uni;CA=canada|canadian|canadiense|canadienne?|canad[áa];AU=australia|australian|aussie|australien(?:ne)?|australiano|australie;IE=ireland|irish|irlanda|irland[ée]s|irlande|irlandaise?;MX=mexico|m[ée]xico|mexican|mexicano|mexicaine?|mexique;ES=spain|espa[ñn]a|espagne;FR=france|francia;DE=germany|alemania|allemagne|deutschland;IT=italy|italia|italie;BR=brazil|brasil|brazilian|br[ée]sil;AR=argentina|argentine|argentino;NZ=new zealand|nueva zelanda|nouvelle[- ]z[ée]lande"""

    private val ASKED_WORDS: List<Pair<Regex, String>> = ASKED_TABLE.split(';').map { entry ->
        Regex(ASKED_BEFORE + "(?:" + entry.substringAfter('=') + ")" + ASKED_AFTER) to entry.substringBefore('=')
    }

    private const val ASKED_BEFORE = """(?i)(?<![\p{L}\p{N}])(?:from |de |del |d'|du |en )?(?:the )?"""
    private const val ASKED_AFTER = """(?![\p{L}\p{N}])"""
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
