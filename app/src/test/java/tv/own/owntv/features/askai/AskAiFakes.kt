package tv.own.owntv.features.askai

/** Test doubles: no database, no network. */
internal class FakeCatalog(
    var scope: AskAiScope? = AskAiScope(profileId = 1, isKids = false, hasMovies = true, hasSeries = true, hasLive = true),
    /** The "library": only these titles exist on the device. */
    val library: List<AskAiCard> = emptyList(),
    val recent: List<AskAiCard> = emptyList(),
) : AskAiCatalog {
    val searches = mutableListOf<String>()
    val prefsSeen = mutableListOf<AskAiTitlePrefs>()
    var lastRecentWindow: RecentWindow? = null

    override suspend fun scope(): AskAiScope? = scope
    var profile: AskAiProfileRef? = null
    var settings: AskAiProfileSettings? = null
    override suspend fun profile(): AskAiProfileRef? = profile
    override suspend fun preferences(): AskAiProfileSettings? = settings

    override suspend fun findSuggested(
        suggested: List<SuggestedTitle>,
        types: Set<AskAiMediaType>,
        limit: Int,
        prefs: AskAiTitlePrefs,
    ): List<AskAiCard> =
        suggested.also { prefsSeen += prefs }.mapNotNull { s ->
            library.firstOrNull { c ->
                AskAiTitles.signature(c.title) == AskAiTitles.signature(s.title) && (types.isEmpty() || c.type in types)
            }
        }.distinctBy { it.key }.take(limit)

    override suspend fun search(query: String, types: Set<AskAiMediaType>, limit: Int, prefs: AskAiTitlePrefs): List<AskAiCard> {
        searches += query
        prefsSeen += prefs
        val sig = AskAiTitles.signature(query)
        return library.filter { AskAiTitles.signature(it.title).contains(sig) && (types.isEmpty() || it.type in types) }.take(limit)
    }

    override suspend fun recentlyAdded(window: RecentWindow, types: Set<AskAiMediaType>, nowMs: Long, limit: Int): List<AskAiCard> {
        lastRecentWindow = window
        return recent.filter { (it.addedAt ?: 0) >= nowMs - window.days * 86_400_000L }.take(limit)
    }
}

internal class FakeEngine(
    var intent: AskAiIntent = AskAiIntent.Unsupported(UnsupportedReason.UNCLEAR),
    var ranking: ((AskAiCandidates) -> AskAiRanking)? = null,
    var failure: AskAiEngineException? = null,
    var supportReply: AskAiSupportReply = AskAiSupportReply(null, null),
    var supportFailure: AskAiEngineException? = null,
    var caps: Set<String> = emptySet(),
    var contactReply: AskAiContactReply = AskAiContactReply(null),
    var contactFailure: Exception? = null,
) : AskAiEngine {
    val contacted = mutableListOf<SubscriptionTopic>()
    var forgotSubscription = 0

    override fun forgetSubscription() {
        forgotSubscription++
    }

    override suspend fun supportContact(topic: SubscriptionTopic): AskAiContactReply {
        contacted += topic
        contactFailure?.let { throw it }
        return contactReply
    }

    val interpreted = mutableListOf<String>()
    val contexts = mutableListOf<List<AskAiContextTurn>>()
    /** What each interpret was: a Try again repeat (true) or a new question (false). */
    val repeats = mutableListOf<Boolean>()
    private var repeatArmed = false

    override fun repeatLastFailed() {
        repeatArmed = true
    }

    override suspend fun capabilities(): Set<String> = caps

    override suspend fun interpret(question: String, kidsProfile: Boolean, context: List<AskAiContextTurn>): AskAiIntent {
        contexts += context
        return interpret(question, kidsProfile)
    }
    val ranked = mutableListOf<AskAiCandidates>()
    val supported = mutableListOf<Triple<String, SupportArea, AskAiDeviceFacts>>()

    override suspend fun support(question: String, area: SupportArea, facts: AskAiDeviceFacts): AskAiSupportReply {
        supported += Triple(question, area, facts)
        supportFailure?.let { throw it }
        return supportReply
    }

    override suspend fun interpret(question: String, kidsProfile: Boolean): AskAiIntent {
        interpreted += question
        repeats += repeatArmed
        repeatArmed = false
        failure?.let { throw it }
        return intent
    }

    override suspend fun rank(intent: AskAiIntent, candidates: AskAiCandidates, kidsProfile: Boolean): AskAiRanking {
        ranked += candidates
        failure?.let { throw it }
        return ranking?.invoke(candidates)
            ?: AskAiRanking("picks", candidates.cards.indices.map { AskAiPick(candidates.ref(it), "reason") })
    }
}

internal class FakeSubscription(var status: SubscriptionStatus = SubscriptionStatus.NoPlaylist) : AskAiSubscriptionReader {
    val reads = mutableListOf<Boolean>()
    override suspend fun read(online: Boolean): SubscriptionStatus {
        reads += online
        return status
    }
}

internal fun movie(title: String, id: Long = title.hashCode().toLong(), year: Int? = null, addedAt: Long? = null) =
    AskAiCard(key = "movie:1:$id", type = AskAiMediaType.MOVIE, id = id, title = title, year = year, addedAt = addedAt)

internal fun series(title: String, id: Long = title.hashCode().toLong(), addedAt: Long? = null) =
    AskAiCard(key = "series:1:$id", type = AskAiMediaType.SERIES, id = id, title = title, addedAt = addedAt, addedIsUpdate = true)

internal fun channel(title: String, id: Long = title.hashCode().toLong()) =
    AskAiCard(key = "live:1:$id", type = AskAiMediaType.LIVE, id = id, title = title)
