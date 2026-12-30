package tv.own.owntv.features.askai

import kotlinx.coroutines.delay

/**
 * Offline stand-in for the Ask AI service (milestone A2): no network, no key, no cost. It answers the way the real
 * service is specified to, so the screen, focus, states and playback can be tested end to end:
 *
 * - [interpret] turns a question into an [AskAiIntent] with keyword rules and proposes well-known titles for a genre,
 *   mood or actor, exactly as the model will (the device then keeps only titles this customer has);
 * - [rank] keeps the device's candidate order and returns at most [AskAiEngine.MAX_PICKS] refs it was given.
 *
 * Test hooks (GoatTV Test only, where this engine is used): a question starting with "simulate " followed by
 * offline / busy / limit / timeout / error / unavailable fails the way the service would. "simulate long help" answers
 * with ten full-length steps (taller than the panel), "simulate short help" with two.
 */
class SimulatedAskAiEngine(
    private val interpretDelayMs: Long = 700,
    private val rankDelayMs: Long = 500,
) : AskAiEngine {

    /** The offline test assistant can show app control (Ask AI 2.0 Phase 1). */
    override suspend fun capabilities(): Set<String> = setOf("appControl", "voice")

    override suspend fun interpret(question: String, kidsProfile: Boolean): AskAiIntent {
        delay(interpretDelayMs)
        val q = normalize(question)
        simulatedFailure(q)?.let { throw it }
        return interpretText(q, kidsProfile)
    }

    override suspend fun support(question: String, area: SupportArea, facts: AskAiDeviceFacts): AskAiSupportReply {
        delay(rankDelayMs)
        val q = normalize(question)
        return when {
            "long help" in q -> AskAiSupportReply(LONG_HELP.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n"), null, neutralContact = true)
            "short help" in q -> AskAiSupportReply("1. ${LONG_HELP[0]}\n2. ${LONG_HELP[9]}", null, neutralContact = true)
            else -> super.support(question, area, facts)
        }
    }

    override suspend fun rank(intent: AskAiIntent, candidates: AskAiCandidates, kidsProfile: Boolean): AskAiRanking {
        delay(rankDelayMs)
        val reason = when (intent) {
            is AskAiIntent.Discover -> intent.genres.firstOrNull()?.let { "A strong ${it.lowercase()} pick." } ?: "A popular pick."
            is AskAiIntent.MoreLikeThis -> "Similar to ${intent.seed.title}."
            else -> ""
        }
        val picks = candidates.cards.indices.take(AskAiEngine.MAX_PICKS).map { AskAiPick(candidates.ref(it), reason) }
        val message = when (picks.size) {
            0 -> null
            1 -> "Here is one pick from your library."
            else -> "Here are ${picks.size} picks from your library."
        }
        return AskAiRanking(message, picks)
    }

    companion object {
        private val LONG_HELP = listOf(
            "Try another live channel, movie or series to determine whether the issue affects one stream or everything.",
            "Open the GoatTV app and go to Settings → Diagnostic Center → Clear image cache.",
            "If buffering continues, restart your internet router by unplugging it for 30 seconds before reconnecting it.",
            "Use an Ethernet connection if available, or move your streaming device closer to your Wi-Fi router.",
            "Try switching between MPV and ExoPlayer in the playback settings, then test the same channel again.",
            "Press Home to return to the device's home screen.",
            "Fire TV: open Settings → Applications → Manage Installed Applications → GoatTV → Force stop.",
            "Android TV or Google TV (including onn): open Settings → Apps → GoatTV → Force stop. If GoatTV is not listed, choose See all apps first.",
            "Do not select Clear data, Clear storage or Uninstall on that screen.",
            "Restart the device, then reopen the GoatTV app.",
        )

        fun normalize(text: String): String =
            text.lowercase().replace('’', '\'').replace(Regex("[^\\p{L}\\p{N}' ]+"), " ").replace(Regex("\\s+"), " ").trim()

        private fun simulatedFailure(q: String): AskAiEngineException? {
            if (!q.startsWith("simulate ")) return null
            return when (q.removePrefix("simulate ").substringBefore(' ')) {
                "offline" -> AskAiEngineException(AskAiProblem.OFFLINE, retryable = true)
                "busy" -> AskAiEngineException(AskAiProblem.BUSY, retryable = true)
                "limit" -> AskAiEngineException(AskAiProblem.DAILY_LIMIT, retryable = false)
                "timeout" -> AskAiEngineException(AskAiProblem.TIMEOUT, retryable = true)
                "unavailable" -> AskAiEngineException(AskAiProblem.SERVICE_UNAVAILABLE, retryable = false)
                "error" -> AskAiEngineException(AskAiProblem.FAILED, retryable = true)
                else -> null
            }
        }

        private fun has(q: String, vararg words: String): Boolean = words.any { w ->
            Regex("(^| )" + Regex.escape(w) + "( |$)").containsMatchIn(q)
        }

        private fun hasPrefix(q: String, vararg stems: String): Boolean = stems.any { s ->
            Regex("(^| )" + Regex.escape(s)).containsMatchIn(q)
        }

        internal fun interpretText(q: String, kids: Boolean): AskAiIntent {
            if (q.isBlank()) return AskAiIntent.Unsupported(UnsupportedReason.UNCLEAR)
            // "More like this" on a card: titles from the same list as the seed, else popular ones.
            if (q.startsWith("more like ")) {
                val seed = AskAiTitles.signature(q.removePrefix("more like "))
                val (genre, list) = GENRES.firstOrNull { (_, titles) -> titles.any { AskAiTitles.signature(it.title) == seed } }
                    ?: ("" to POPULAR)
                return AskAiIntent.Discover(if (kids) FAMILY else list, emptySet(), listOfNotNull(genre.ifEmpty { null }))
            }
            if (has(q, "weather", "recipe", "joke", "homework", "stock", "stocks", "bitcoin")) {
                return AskAiIntent.Unsupported(UnsupportedReason.OFF_TOPIC)
            }

            // Subscription (answered on the device from the customer's own account).
            if (hasPrefix(q, "subscri", "expir", "renew") || has(q, "days left", "how long do i have", "connections", "my account")) {
                val topic = when {
                    hasPrefix(q, "renew") -> SubscriptionTopic.RENEW
                    has(q, "connections") -> SubscriptionTopic.CONNECTIONS
                    has(q, "days left", "how long", "how many days") -> SubscriptionTopic.DAYS_LEFT
                    else -> SubscriptionTopic.EXPIRY
                }
                return AskAiIntent.Subscription(topic)
            }

            // Support (milestone S: verified knowledge-base answers; escalation until then).
            val support = when {
                hasPrefix(q, "buffer", "lag", "keeps loading") -> SupportArea.BUFFERING
                hasPrefix(q, "freez", "frozen", "stuck") -> SupportArea.FREEZING
                has(q, "no sound", "no audio", "sound", "audio", "volume") && !has(q, "audio description") -> SupportArea.AUDIO
                hasPrefix(q, "login", "log in", "password", "sign in") -> SupportArea.LOGIN
                has(q, "internet", "wifi", "wi fi", "network", "connection") -> SupportArea.CONNECTIVITY
                has(q, "guide", "epg", "tv guide") && has(q, "not", "empty", "missing", "wrong", "problem") -> SupportArea.GUIDE
                has(q, "update", "new version", "upgrade") && !has(q, "new movies", "new shows") -> SupportArea.APP_UPDATE
                has(q, "not working", "doesn't work", "does not work", "broken", "help", "problem", "error") -> SupportArea.OTHER
                else -> null
            }
            if (support != null) return AskAiIntent.Support(support)

            // Recently added: the catalog-addition date, never the release year.
            if (has(q, "new", "newest", "latest", "recent", "recently", "just added", "added")) {
                val window = when {
                    has(q, "today", "tonight") -> RecentWindow.TODAY
                    has(q, "month", "this month") -> RecentWindow.MONTH
                    else -> RecentWindow.WEEK
                }
                return AskAiIntent.RecentlyAdded(window, mediaTypesOf(q))
            }

            // Sports.
            val leagues = listOf("nfl", "nba", "nhl", "mlb", "mls", "ncaa", "ufc", "premier league", "la liga", "champions league")
            if (leagues.any { has(q, it) } || has(q, "game", "games", "score", "scores", "match", "matches", "sports", "football", "soccer", "basketball", "hockey", "baseball")) {
                return AskAiIntent.Sports(team = null, league = leagues.firstOrNull { has(q, it) }?.uppercase())
            }

            if (has(q, "on now", "what's on", "whats on", "live now", "on tv")) return AskAiIntent.LiveNow(null)

            // Play / watch / tune: a title or channel lookup, answered from the device's own search.
            Regex("^(?:play|watch|tune to|put on|open|find|search for|search) (.+)$").find(q)?.let { m ->
                val target = m.groupValues[1].removePrefix("the channel ").removeSuffix(" channel").trim()
                if (target.isNotEmpty() && genreOf(target) == null && actorOf(target) == null) {
                    return AskAiIntent.TitleLookup(target, mediaTypesOf(q))
                }
            }

            val types = mediaTypesOf(q)
            if (kids || has(q, "kids", "family", "children", "cartoon", "cartoons", "animated")) {
                return AskAiIntent.Discover(FAMILY, types, listOf("Family"))
            }
            actorOf(q)?.let { (name, titles) -> return AskAiIntent.Discover(titles, types, listOf(name)) }
            genreOf(q)?.let { (genre, titles) -> return AskAiIntent.Discover(titles, types, listOf(genre)) }
            if (has(q, "something good", "recommend", "suggest", "what should i watch", "anything good", "bored")) {
                return AskAiIntent.Discover(POPULAR, types, emptyList())
            }
            // A short phrase with no other meaning is most likely a title.
            return if (q.split(' ').size <= 5) AskAiIntent.TitleLookup(q, types) else AskAiIntent.Unsupported(UnsupportedReason.UNCLEAR)
        }

        private fun mediaTypesOf(q: String): Set<AskAiMediaType> = buildSet {
            if (has(q, "movie", "movies", "film", "films")) add(AskAiMediaType.MOVIE)
            if (has(q, "show", "shows", "series", "tv show", "tv shows", "episodes")) add(AskAiMediaType.SERIES)
        }

        private fun genreOf(q: String): Pair<String, List<SuggestedTitle>>? = when {
            hasPrefix(q, "action", "fight", "explosion") -> "Action" to ACTION
            hasPrefix(q, "comed", "funny", "laugh") -> "Comedy" to COMEDY
            hasPrefix(q, "horror", "scary", "frighten") -> "Horror" to HORROR
            hasPrefix(q, "thrill", "suspense", "crime", "mystery") -> "Thriller" to THRILLER
            hasPrefix(q, "sci fi", "scifi", "science fiction", "space", "alien") -> "Sci-Fi" to SCIFI
            hasPrefix(q, "romant", "romance", "love stor") -> "Romance" to ROMANCE
            hasPrefix(q, "drama", "great story", "emotional", "true story") -> "Drama" to DRAMA
            hasPrefix(q, "documentar") -> "Documentary" to DOCUMENTARY
            else -> null
        }

        private fun actorOf(q: String): Pair<String, List<SuggestedTitle>>? = when {
            has(q, "denzel", "denzel washington") -> "Denzel Washington" to listOf(
                t("The Equalizer", 2014), t("Training Day", 2001), t("Man on Fire", 2004), t("Inside Man", 2006),
                t("The Book of Eli", 2010), t("American Gangster", 2007), t("Glory", 1989), t("Remember the Titans", 2000),
            )
            has(q, "keanu", "keanu reeves") -> "Keanu Reeves" to listOf(
                t("John Wick", 2014), t("The Matrix", 1999), t("Speed", 1994), t("Point Break", 1991),
                t("John Wick: Chapter 2", 2017), t("Constantine", 2005),
            )
            has(q, "tom cruise", "cruise") -> "Tom Cruise" to listOf(
                t("Top Gun: Maverick", 2022), t("Mission: Impossible - Fallout", 2018), t("Edge of Tomorrow", 2014),
                t("Collateral", 2004), t("Jack Reacher", 2012), t("Minority Report", 2002),
            )
            has(q, "will smith") -> "Will Smith" to listOf(
                t("Bad Boys", 1995), t("Men in Black", 1997), t("I Am Legend", 2007), t("The Pursuit of Happyness", 2006),
                t("Independence Day", 1996), t("Hitch", 2005),
            )
            else -> null
        }

        private fun t(title: String, year: Int?) = SuggestedTitle(title, year)

        private val ACTION = listOf(
            t("The Dark Knight", 2008), t("John Wick", 2014), t("The Equalizer", 2014), t("Mad Max: Fury Road", 2015),
            t("Gladiator", 2000), t("Die Hard", 1988), t("Top Gun: Maverick", 2022), t("Heat", 1995),
            t("Mission: Impossible - Fallout", 2018), t("The Bourne Identity", 2002), t("Extraction", 2020), t("Nobody", 2021),
            t("Reacher", 2022), t("Jack Ryan", 2018), t("The Boys", 2019),
        )
        private val COMEDY = listOf(
            t("Superbad", 2007), t("The Hangover", 2009), t("Step Brothers", 2008), t("Bridesmaids", 2011),
            t("Friday", 1995), t("Coming to America", 1988), t("Game Night", 2018), t("21 Jump Street", 2012),
            t("The Office", 2005), t("Brooklyn Nine-Nine", 2013), t("Abbott Elementary", 2021), t("Friends", 1994),
        )
        private val HORROR = listOf(
            t("Get Out", 2017), t("The Conjuring", 2013), t("A Quiet Place", 2018), t("Hereditary", 2018),
            t("It", 2017), t("Scream", 1996), t("The Shining", 1980), t("Sinister", 2012), t("The Walking Dead", 2010),
        )
        private val THRILLER = listOf(
            t("Se7en", 1995), t("Gone Girl", 2014), t("Prisoners", 2013), t("Zodiac", 2007), t("The Silence of the Lambs", 1991),
            t("Shutter Island", 2010), t("Nightcrawler", 2014), t("Breaking Bad", 2008), t("Ozark", 2017), t("True Detective", 2014),
        )
        private val SCIFI = listOf(
            t("Interstellar", 2014), t("Inception", 2010), t("The Matrix", 1999), t("Dune", 2021), t("Arrival", 2016),
            t("Blade Runner 2049", 2017), t("Alien", 1979), t("Stranger Things", 2016), t("The Expanse", 2015),
        )
        private val ROMANCE = listOf(
            t("The Notebook", 2004), t("Pride & Prejudice", 2005), t("La La Land", 2016), t("Crazy Rich Asians", 2018),
            t("Love & Basketball", 2000), t("Titanic", 1997), t("Bridgerton", 2020),
        )
        private val DRAMA = listOf(
            t("The Shawshank Redemption", 1994), t("The Godfather", 1972), t("Forrest Gump", 1994), t("The Dark Knight", 2008),
            t("Gladiator", 2000), t("Good Will Hunting", 1997), t("The Green Mile", 1999), t("Succession", 2018),
            t("The Crown", 2016), t("This Is Us", 2016),
        )
        private val DOCUMENTARY = listOf(
            t("Planet Earth", 2006), t("The Last Dance", 2020), t("Free Solo", 2018), t("Our Planet", 2019), t("Making a Murderer", 2015),
        )
        private val FAMILY = listOf(
            t("Toy Story", 1995), t("Finding Nemo", 2003), t("The Lion King", 1994), t("Frozen", 2013), t("Moana", 2016),
            t("Shrek", 2001), t("Coco", 2017), t("Zootopia", 2016), t("Bluey", 2018), t("Paw Patrol", 2013), t("SpongeBob SquarePants", 1999),
        )
        private val GENRES: List<Pair<String, List<SuggestedTitle>>> by lazy {
            listOf(
                "Action" to ACTION, "Comedy" to COMEDY, "Horror" to HORROR, "Thriller" to THRILLER, "Sci-Fi" to SCIFI,
                "Romance" to ROMANCE, "Drama" to DRAMA, "Documentary" to DOCUMENTARY, "Family" to FAMILY,
            )
        }
        private val POPULAR = listOf(
            t("The Dark Knight", 2008), t("Inception", 2010), t("The Shawshank Redemption", 1994), t("Top Gun: Maverick", 2022),
            t("John Wick", 2014), t("Breaking Bad", 2008), t("Stranger Things", 2016), t("The Office", 2005),
        )
    }
}

/**
 * Installs the simulated assistant at process start (tutorialTest manifest only), and the staging hook: when the
 * tester has written `files/askai-staging.json` into this app's private storage (`adb shell run-as`), Ask AI talks to
 * that staging service instead, with the real automatic authorization. Customer builds have neither.
 */
class AskAiSimulationInstaller : android.content.ContentProvider() {
    override fun onCreate(): Boolean {
        AskAiEngines.installed = { SimulatedAskAiEngine() }
        AskAiEngines.remote = AskAiStagingHook::engine
        return true
    }

    override fun query(uri: android.net.Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): android.database.Cursor? = null
    override fun getType(uri: android.net.Uri): String? = null
    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri? = null
    override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: android.net.Uri, values: android.content.ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/**
 * `files/askai-staging.json` = `{"url": "https://…" | "http://127.0.0.1:<port>", "attestation": true|false,
 * "subscription": "real"|"expired"}`. `attestation: false` acts as a box without attestation support (public key
 * only), for the Limited-tier test; `subscription: "expired"` reports the real account as expired yesterday, for the
 * refusal test (the server cannot tell it from a real expiry: it only ever sees the report).
 * One engine (one session) per process and configuration; delete the file and restart the app to go back.
 */
internal object AskAiStagingHook {
    private const val FILE = "askai-staging.json"
    private var cached: Pair<String, AskAiEngine>? = null

    @Synchronized
    fun engine(deps: AskAiRemoteDeps): AskAiEngine? {
        val file = java.io.File(deps.context.filesDir, FILE)
        val text = runCatching { file.takeIf { it.isFile && it.length() < 4096 }?.readText() }.getOrNull() ?: return null
        cached?.takeIf { it.first == text }?.let { return it.second }
        val cfg = runCatching { org.json.JSONObject(text) }.getOrNull() ?: return null
        val url = cfg.optString("url").trim()
        val attest = cfg.optBoolean("attestation", true)
        val expired = cfg.optString("subscription") == "expired"
        // Test only: claim another package than the one the hardware evidence names (how a clone posing as an official
        // app looks to the server). Must stay a short dotted name.
        val declare = cfg.optString("declarePackage").trim().takeIf { Regex("^[a-z][a-z0-9_.]{2,60}$").matches(it) }
        val transport = runCatching { tv.own.owntv.features.askai.auth.OkHttpAskAiTransport(url, timedClient(deps.http)) }.getOrNull() ?: return null
        val brand = tv.own.owntv.rooms.BrandResolver.resolveBrandId()
        val installId = tv.own.owntv.features.askai.auth.AskAiInstallId(deps.context)
        val auth = tv.own.owntv.features.askai.auth.AskAiAuthClient(
            transport = transport,
            keys = tv.own.owntv.features.askai.auth.KeystoreAskAiKeyFactory(attest = attest),
            // Without attestation the test build declares the customer package, exactly as the customer app on a box
            // without attestation support does (with no hardware evidence the server cannot tell them apart).
            identity = {
                val pkg = declare ?: if (attest) deps.context.packageName else deps.context.packageName.removeSuffix(".tutorialtest")
                tv.own.owntv.features.askai.auth.AskAiIdentity(brand, pkg, installId.get())
            },
            claim = {
                val (source, status) = deps.subscription(true)
                val now = System.currentTimeMillis()
                tv.own.owntv.features.askai.auth.AskAiClaims.from(brand, source, status, now)?.let {
                    if (expired) it.copy(state = tv.own.owntv.features.askai.auth.SubscriptionClaim.State.EXPIRED, expiresAtMs = now - 86_400_000L, checkedAtMs = now) else it
                }
            },
        )
        val engine = tv.own.owntv.features.askai.auth.RemoteAskAiEngine(auth)
        cached = text to engine
        tv.own.owntv.core.diagnostics.SafeLog.i("AskAiStaging", "staging service on (attestation=$attest, expired=$expired, declare=${declare ?: "-"})")
        return engine
    }

    private val ERROR_CODE = Regex("\"code\"\\s*:\\s*\"([A-Z_]{2,40})\"")

    /**
     * Logs each staging call as "method path status ms [error code]" so latency can be measured over HTTPS.
     * Never logs bodies, tokens, headers or the host.
     */
    private fun timedClient(http: okhttp3.OkHttpClient): okhttp3.OkHttpClient = http.newBuilder()
        .addInterceptor { chain ->
            val request = chain.request()
            val started = System.nanoTime()
            val response = chain.proceed(request)
            val ms = (System.nanoTime() - started) / 1_000_000
            val code = if (response.isSuccessful) "" else
                runCatching { ERROR_CODE.find(response.peekBody(512).string())?.groupValues?.get(1) }.getOrNull().orEmpty()
            tv.own.owntv.core.diagnostics.SafeLog.i("AskAiStaging", "call ${request.method} ${request.url.encodedPath} ${response.code} ${ms}ms $code".trim())
            response
        }
        .build()
}
