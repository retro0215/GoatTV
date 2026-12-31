package tv.own.owntv.features.askai

import java.util.Locale

/**
 * What a provider's VOD category says about its titles: genres ("Comedy", "Action & Adventure", "Sci-Fi & Fantasy"),
 * a language ("FR | Movies", "Bollywood", "Korean Drama"), a release year ("2026 Releases"), or that it is adult and
 * never a source of picks. Per-title genre metadata is almost never cached on the device (9 of 279,084 movies on the
 * onn), so the category is the genre signal. Genres use the assistant's lower-case English names.
 */
object AskAiGenres {
    data class CategoryInfo(
        val genres: Set<String> = emptySet(),
        val language: String? = null,
        val releaseYear: Int? = null,
        val adult: Boolean = false,
    )

    /** genre=words that name it in a category or a question (EN/ES/FR), matched as whole words. */
    private const val GENRE_TABLE =
        "comedy=comedy,comedies,comedia,comedias,comédie,comédies,comedie,funny,funnier,laugh,divertido,divertida,drôle,drole,humor,humour,sitcom;" +
            "drama=drama,dramas,drame,dramatique;" +
            "documentary=documentary,documentaries,docs,docuseries,documental,documentales,documentaire,documentaires;" +
            "action=action,acción,accion;" +
            "adventure=adventure,adventures,aventura,aventuras,aventure,aventures;" +
            "horror=horror,scary,scarier,terror,miedo,horreur,peur,frightening;" +
            "crime=crime,crimes,crimen,policial,policier;" +
            "thriller=thriller,thrillers,suspense,suspenso;" +
            "mystery=mystery,mysteries,misterio,mystère,mystere;" +
            "romance=romance,romantic,romántica,romantica,romantique,love story;" +
            "family=family,familia,familiar,famille,familial;" +
            "kids=kids,children,child,cartoons,cartoon,infantil,niños,ninos,enfants,dibujos;" +
            "animation=animation,animated,animación,animacion,anime,cartoons;" +
            "sci-fi=sci-fi,scifi,science fiction,ciencia ficción,ciencia ficcion,science-fiction;" +
            "fantasy=fantasy,fantasía,fantasia,fantastique,fantasie;" +
            "western=western,westerns,oeste;" +
            "war=war,guerra,guerre;" +
            "history=history,historical,historia,histórica,histoire,historique;" +
            "music=music,musical,musicals,música,musique;" +
            "reality=reality;" +
            "talk=talk,talk show;" +
            "soap=soap,novela,telenovela;" +
            "news=news,noticias,informations;" +
            "sports=sports,sport,deportes,wrestling,ufc,wwe"

    private const val LANGUAGE_TAGS = "fr,es,it,pt,de,dk,nl,zh,ar,tr,pl,se,no,fi,ru,ja,ko,hi"
    private const val LANGUAGE_WORDS = "hi=bollywood,hindi;ko=korean;ja=anime sub,anime dub,japanese;zh=chinese;es=spanish,latino;fr=french"
    private const val ADULT_WORDS = "18+,xxx,adult,adults only,porn"

    private val GENRES: List<Pair<Regex, String>> = GENRE_TABLE.split(';').flatMap { entry ->
        val genre = entry.substringBefore('=')
        entry.substringAfter('=').split(',').map { word -> wordRegex(word) to genre }
    }
    private val LANGUAGES: List<Pair<Regex, String>> = LANGUAGE_WORDS.split(';').flatMap { entry ->
        val lang = entry.substringBefore('=')
        entry.substringAfter('=').split(',').map { word -> wordRegex(word) to lang }
    }
    private val ADULT: List<Regex> = ADULT_WORDS.split(',').map(::wordRegex)
    private val LANGUAGE_PREFIX = Regex("""^\s*([A-Za-z]{2})\s*[|:]""")
    private val RELEASES = Regex("""(?i)^\s*((?:19|20)\d\d)\s+(?:releases?|movies|films|estrenos|sorties)\b""")
    private val NOT_A_WORD = """[\p{L}\p{N}+]"""

    private fun wordRegex(word: String) =
        Regex("(?i)(?<!" + NOT_A_WORD + ")" + Regex.escape(word) + "(?!" + NOT_A_WORD + ")")

    fun ofCategory(name: String): CategoryInfo {
        val adult = ADULT.any { it.containsMatchIn(name) }
        val prefix = LANGUAGE_PREFIX.find(name)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
            ?.takeIf { it in LANGUAGE_TAGS.split(',') }
        val language = prefix ?: LANGUAGES.firstOrNull { it.first.containsMatchIn(name) }?.second
        return CategoryInfo(
            genres = genresIn(name),
            language = language,
            releaseYear = RELEASES.find(name)?.groupValues?.get(1)?.toIntOrNull(),
            adult = adult,
        )
    }

    /** Genres named in some text (a category, or the customer's own words). */
    fun genresIn(text: String): Set<String> = GENRES.filter { it.first.containsMatchIn(text) }.mapTo(LinkedHashSet()) { it.second }

    /** The assistant's genre names, mapped onto the ones above ("science fiction" -> sci-fi; unknown ones dropped). */
    fun canonical(genres: Collection<String>): Set<String> = genres.flatMapTo(LinkedHashSet()) { g ->
        val known = genresIn(g)
        if (known.isNotEmpty()) known else setOfNotNull(g.lowercase(Locale.ROOT).takeIf { it in ALL })
    }

    val ALL: Set<String> = GENRE_TABLE.split(';').mapTo(LinkedHashSet()) { it.substringBefore('=') }

    /** Genres for a profile with no history and an open question ("something to watch tonight"). */
    val STARTER: List<String> = listOf("comedy", "action", "drama", "thriller")
}

/**
 * A follow-up to the last picks that the device answers on its own, with no assistant call: "something newer",
 * "something different", "show me more", "I've already seen that". English, Spanish and French.
 */
enum class AskAiFollowUp {
    NEWER, OLDER, DIFFERENT, MORE, SEEN_FIRST, SEEN_ALL;

    companion object {
        private const val TABLE =
            "NEWER=something newer,newer,more recent,newer ones,anything newer,algo más nuevo,algo mas nuevo,más nuevo,mas nuevo,más reciente,mas reciente,más recientes,plus récent,plus recent,plus récents,quelque chose de plus récent;" +
                "OLDER=something older,older,older ones,classics,algo más antiguo,más antiguo,mas antiguo,clásicos,plus ancien,plus anciens,des classiques;" +
                "DIFFERENT=something different,something else,different,anything else,algo diferente,otra cosa,algo distinto,diferente,autre chose,quelque chose de différent,quelque chose d'autre,différent;" +
                "MORE=more,show me more,more please,other options,other ones,more options,give me more,más,mas,más opciones,mas opciones,otras,otros,muéstrame más,encore,d'autres,plus d'options,autres;" +
                "SEEN_ALL=i've seen those,i have seen those,seen those,seen them all,i've seen them,i have seen them,i've already seen those,i've already seen them,i already saw those,ya las vi,ya los vi,ya las he visto,ya los he visto,je les ai déjà vus,je les ai déjà vues,déjà vus tous;" +
                "SEEN_FIRST=i've seen that,i have seen that,i've already seen that,i have already seen that,already seen that,already seen it,i've seen it,i already saw that,i already saw it,seen it,ya la vi,ya lo vi,ya la he visto,ya lo he visto,je l'ai déjà vu,je l'ai déjà vue,déjà vu celui-là"

        private val PHRASES: Map<String, AskAiFollowUp> = TABLE.split(';').flatMap { entry ->
            val kind = valueOf(entry.substringBefore('='))
            entry.substringAfter('=').split(',').map { it to kind }
        }.toMap()

        private val TRIM = Regex("""^[\s,.!?¡¿]+|[\s,.!?¡¿]+$""")
        private val FILLER = Regex("""(?i)^(?:ok(?:ay)?|no|nah|hmm|actually|well|please|maybe|vale|bueno|pues|d'accord|bon|non)[\s,]+""")

        /** Only a short reply that is just one of these phrases (with "ok"/"no" in front at most) counts. */
        fun parse(text: String): AskAiFollowUp? {
            var t = TRIM.replace(text.lowercase(Locale.ROOT).replace('’', '\''), "")
            repeat(2) { t = TRIM.replace(FILLER.replace(t, ""), "") }
            return PHRASES[t]
        }
    }
}
