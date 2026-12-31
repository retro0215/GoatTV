package tv.own.owntv.features.askai

import kotlinx.coroutines.async

/**
 * One question, end to end (contract §6), free of Android so it is tested directly:
 *
 * 1. a fast path: a question that is exactly a title or channel this customer has needs no assistant at all;
 * 2. the assistant's interpretation (call 1);
 * 3. device answers for recently added, subscription, Sports, support and title lookups;
 * 4. for discovery, the device keeps only proposed titles it has, then the assistant ranks those (call 2) and only
 *    refs it was sent survive.
 *
 * Throws [AskAiEngineException] when the assistant fails; the caller shows the error state.
 */
class AskAiSession(
    private val engine: AskAiEngine,
    private val catalog: AskAiCatalog,
    private val subscription: AskAiSubscriptionReader,
    private val now: () -> Long = System::currentTimeMillis,
    private val deviceFacts: () -> AskAiDeviceFacts = { AskAiDeviceFacts(appVersion = "", androidSdk = 0) },
    /** The app actions this screen can run (Ask AI 2.0 Phase 1: navigation only). */
    private val runnable: Set<AskAiActionKind> = AskAiActionCheck.SCREEN_ACTIONS,
) {
    suspend fun ask(
        question: String, scope: AskAiScope, online: Boolean, context: List<AskAiContextTurn> = emptyList(),
        place: AskAiPlace = AskAiPlace.SCREEN,
    ): AskAiAnswer {
        val text = question.trim().take(AskAiEngine.MAX_QUESTION_CHARS)
        // Over the player a plain command comes first: "pause" or "channel 205" must never open a title called that.
        if (place.playing) AskAiCommandRouter.parse(text)?.let { return action(it, scope, APP_CONTROL in engine.capabilities(), place) }
        // "Something newer", "I've already seen that": answered on the device from the last picks, no assistant call.
        followUp(text, scope)?.let { return it }
        fastPath(text)?.let { return it }
        AskAiLocalRouter.subscriptionTopic(text)?.let { return subscriptionAnswer(it, online) }
        // Plain commands ("pause", "subtitles off", "abre deportes") never reach the assistant (roadmap: local first).
        AskAiCommandRouter.parse(text)?.let { return action(it, scope, APP_CONTROL in engine.capabilities(), place) }
        return answer(engine.interpret(text, scope.isKids, context), scope, online, text, place)
    }

    /** Try again: the next question repeats the failed request (see [AskAiEngine.repeatLastFailed]). */
    fun repeatLastFailed() = engine.repeatLastFailed()

    /** The authorized support contact, decided by the service (or the neutral message), as for "who do I contact?". */
    suspend fun supportContact(online: Boolean): AskAiAnswer = subscriptionAnswer(SubscriptionTopic.CONTACT, online)

    /** One-click steps follow the brand's app control switch, like every other action. */
    suspend fun mayAct(): Boolean = APP_CONTROL in engine.capabilities()

    /** The Ask AI 2.0 capabilities the brand has switched on (cached by the engine). */
    suspend fun capabilities(): Set<String> = engine.capabilities()

    /** Premium AI Voice from the Ask AI service, or null (simulated assistant, no service). */
    val premiumVoice: AskAiPremiumVoiceSource? get() = engine as? AskAiPremiumVoiceSource

    /** Whether an action may run, from the brand's switch, the profile and the screen; the app runs READY ones. */
    private suspend fun action(a: AskAiAction, scope: AskAiScope, appControl: Boolean, place: AskAiPlace = AskAiPlace.SCREEN): AskAiAnswer {
        // A channel asked for by name is never tuned blind: the customer picks it from cards (no unexpected changes).
        if (a.kind == AskAiActionKind.TUNE_CHANNEL && a.number == null && !a.target.isNullOrBlank()) {
            val cards = catalog.searchChannels(a.target, AskAiEngine.MAX_PICKS)
            return if (cards.isEmpty()) AskAiAnswer.NothingFound() else AskAiAnswer.Channels(cards)
        }
        val run = if (place.playing) place.runnable else runnable
        return AskAiAnswer.Action(a, AskAiActionCheck.decide(a, appControl, scope.isKids, playing = place.playing, runnable = run))
    }

    /** "More like this" on a card: the assistant proposes similar titles, the device keeps those it has. */
    suspend fun moreLikeThis(seed: AskAiCard, scope: AskAiScope): AskAiAnswer {
        catalog.liked(seed)
        val proposal = engine.interpret("more like ${seed.title}", scope.isKids)
        val suggested = (proposal as? AskAiIntent.Discover)?.suggestedTitles.orEmpty()
        val intent = AskAiIntent.MoreLikeThis(seed, suggested)
        return discover(intent, suggested, setOf(seed.type).filter { it != AskAiMediaType.LIVE }.toSet(), scope, exclude = seed)
    }

    private suspend fun fastPath(text: String): AskAiAnswer? {
        val sig = AskAiTitles.signature(text)
        if (sig.length < 3) return null
        val prefs = AskAiTitlePrefs.from(text)
        val exact = catalog.search(text, emptySet(), FAST_PATH_ROWS, prefs).filter { AskAiTitles.signature(it.title) == sig }.wished(prefs)
        return if (exact.isEmpty()) null else AskAiAnswer.TitleMatches(text, exact.take(AskAiEngine.MAX_PICKS))
    }

    internal suspend fun answer(
        intent: AskAiIntent, scope: AskAiScope, online: Boolean, question: String = "", place: AskAiPlace = AskAiPlace.SCREEN,
    ): AskAiAnswer = when (intent) {
        is AskAiIntent.TitleLookup -> {
            // The question decides the copy and the order ("the new Dune movie", "Dune in 4K"); the assistant's query
            // is only the title.
            val asked = AskAiTitlePrefs.from(question)
            val prefs = asked.copy(year = intent.year ?: asked.year)
            // Customers describe titles ("DeLorean 1981 documentary"): if the query as given finds nothing, the same
            // query without its descriptive words and year.
            val bare = AskAiTitles.bareTitle(intent.query)
            var query = intent.query
            var cards = catalog.search(query, intent.mediaTypes, AskAiEngine.MAX_PICKS, prefs)
            if (cards.isEmpty() && bare != null) {
                query = bare
                cards = catalog.search(bare, intent.mediaTypes, AskAiEngine.MAX_PICKS, prefs)
            }
            if (cards.isEmpty()) AskAiAnswer.NothingFound() else AskAiAnswer.TitleMatches(query, cards.wished(prefs))
        }
        is AskAiIntent.Channel -> {
            val cards = catalog.searchChannels(intent.name, AskAiEngine.MAX_PICKS)
            if (cards.isEmpty()) AskAiAnswer.NothingFound() else AskAiAnswer.Channels(cards)
        }
        is AskAiIntent.Discover ->
            discover(intent, intent.suggestedTitles, intent.mediaTypes, scope, exclude = null, prefs = AskAiTitlePrefs.from(question))
        is AskAiIntent.MoreLikeThis -> discover(intent, intent.suggestedTitles, emptySet(), scope, exclude = intent.seed)
        is AskAiIntent.RecentlyAdded -> {
            val cards = catalog.recentlyAdded(intent.window, intent.mediaTypes, now(), RECENT_CARDS)
            if (cards.isEmpty()) AskAiAnswer.NothingFound(forRecent = intent.window) else AskAiAnswer.RecentlyAdded(intent.window, cards)
        }
        is AskAiIntent.Subscription -> subscriptionAnswer(intent.topic, online)
        is AskAiIntent.Sports -> AskAiAnswer.Sports(intent.team ?: intent.league)
        is AskAiIntent.LiveNow -> liveNow(intent)
        is AskAiIntent.Support -> support(question, intent.area)
        is AskAiIntent.Unsupported -> AskAiAnswer.Unsupported(intent.reason)
        is AskAiIntent.Action -> action(intent.action, scope, intent.available, place)
    }

    /**
     * Steps from the brand's help articles. If the brand has support switched off (or the build has no service),
     * the general help message is shown instead of an error: the rest of Ask AI keeps working.
     */
    private suspend fun support(question: String, area: SupportArea): AskAiAnswer {
        val reply = try {
            engine.support(question, area, deviceFacts())
        } catch (e: AskAiEngineException) {
            if (e.problem != AskAiProblem.SERVICE_UNAVAILABLE) throw e
            return AskAiAnswer.Support(area, available = false)
        }
        return AskAiAnswer.Support(area, reply.steps?.let(::wholeSteps), reply.contact, neutralContact = reply.neutralContact, technicalContact = reply.technicalContact)
    }

    /**
     * Expiry, days left and connections come from the customer's own provider (checked live when online). Renewal,
     * upgrade and "who do I contact" also show the authorized support contact, which only the service decides after a
     * fresh ownership check; when it cannot be verified (or the call fails) the neutral message is shown, never a
     * remembered contact. A renewal answer shows the provider-checked subscription too (both checks run together).
     */
    private suspend fun subscriptionAnswer(topic: SubscriptionTopic, online: Boolean): AskAiAnswer {
        if (!topic.needsContact) return AskAiAnswer.Subscription(topic, subscription.read(online))
        return kotlinx.coroutines.coroutineScope {
            val status = if (topic == SubscriptionTopic.RENEW) async { subscription.read(online) } else null
            val contact = try {
                engine.supportContact(topic).contact
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            AskAiAnswer.ContactInfo(topic, contact, status?.await())
        }
    }

    /** Live now lands in the Guide for this milestone; a named channel is searched like a channel command. */
    private suspend fun liveNow(intent: AskAiIntent.LiveNow): AskAiAnswer {
        val q = intent.query ?: return AskAiAnswer.LiveGuide
        val cards = catalog.searchChannels(q, AskAiEngine.MAX_PICKS)
        return if (cards.isEmpty()) AskAiAnswer.NothingFound() else AskAiAnswer.Channels(cards)
    }

    private suspend fun discover(
        intent: AskAiIntent,
        suggested: List<SuggestedTitle>,
        types: Set<AskAiMediaType>,
        scope: AskAiScope,
        exclude: AskAiCard?,
        prefs: AskAiTitlePrefs = AskAiTitlePrefs(),
    ): AskAiAnswer {
        val found = catalog.findSuggested(suggested, types, AskAiEngine.MAX_CANDIDATES + 1, prefs).wished(prefs)
            .filter { exclude == null || it.key != exclude.key }
            .take(AskAiEngine.MAX_CANDIDATES)
        // On the device when the catalog can: the profile's taste and what it already saw, no second assistant call.
        val asked = intent as? AskAiIntent.Discover
        val wish = AskAiWish(
            genres = AskAiGenres.canonical(asked?.genres.orEmpty()),
            types = types,
            yearFrom = asked?.yearFrom,
            yearTo = asked?.yearTo,
            like = exclude,
        )
        localPicks(wish, found, scope, setOfNotNull(exclude?.pickSignature))
            ?.let { return it }
        if (found.isEmpty()) return AskAiAnswer.NothingFound()
        val candidates = AskAiCandidates(found)
        val ranking = engine.rank(intent, candidates, scope.isKids)
        val byRef = candidates.byRef
        // Only refs sent in this request, each once, at most six: the assistant can never add a title.
        val picks = ranking.picks
            .distinctBy { it.ref }
            .mapNotNull { p -> byRef[p.ref]?.copy(reason = p.reason.take(REASON_CHARS).ifBlank { null }) }
            .take(AskAiEngine.MAX_PICKS)
        return if (picks.isEmpty()) AskAiAnswer.NothingFound() else AskAiAnswer.Picks(ranking.message?.take(MESSAGE_CHARS), picks)
    }

    /** The last on-device picks of this conversation, for follow-ups ("something newer", "more"). */
    private data class LastPicks(
        val profileId: Long,
        val wish: AskAiWish,
        val suggested: List<AskAiCard>,
        val picks: List<AskAiRecommender.Scored>,
        /** Every title shown in this conversation: a follow-up never repeats one. */
        val shown: Set<String>,
    )

    private var last: LastPicks? = null
    private var asked = 0L

    /** A new conversation (profile change, the screen reset): follow-ups start over. */
    fun forgetConversation() {
        last = null
    }

    /** RI stage 5: a playlist change; see [AskAiEngine.forgetSubscription]. */
    fun forgetSubscription() {
        last = null
        engine.forgetSubscription()
    }

    private suspend fun localPicks(wish: AskAiWish, suggested: List<AskAiCard>, scope: AskAiScope, exclude: Set<String>): AskAiAnswer? {
        val nowMs = now()
        val seed = nowMs / 60_000 + (++asked) * 7_919
        val pool = catalog.recommendationPool(wish, suggested, nowMs, seed) ?: return null
        val before = last?.takeIf { it.profileId == scope.profileId }
        val shown = before?.shown.orEmpty() + exclude
        val nowYear = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneOffset.UTC).year
        val picked = AskAiRecommender.rank(pool, wish, nowMs, nowYear, seed, AskAiEngine.MAX_PICKS, shown)
        if (picked.isEmpty()) return AskAiAnswer.NothingFound()
        val cards = AskAiRecommender.cards(picked)
        catalog.rememberShown(cards, nowMs)
        last = LastPicks(scope.profileId, wish, suggested, picked, shown + cards.map { it.pickSignature })
        return AskAiAnswer.Picks(null, cards)
    }

    private suspend fun followUp(text: String, scope: AskAiScope): AskAiAnswer? {
        val prev = last?.takeIf { it.profileId == scope.profileId } ?: return null
        val kind = AskAiFollowUp.parse(text) ?: return null
        val nowYear = java.time.Instant.ofEpochMilli(now()).atZone(java.time.ZoneOffset.UTC).year
        val years = prev.picks.mapNotNull { it.candidate.card.year }.sorted()
        val middle = years.getOrNull(years.size / 2)
        val pickGenres = prev.picks.mapNotNull { it.candidate.genres.firstOrNull() }.toSet()
        val wish = when (kind) {
            AskAiFollowUp.NEWER -> prev.wish.copy(
                yearFrom = maxOf(prev.wish.yearFrom ?: 0, (middle ?: (nowYear - 10)) + 1).coerceAtMost(nowYear - 1),
                yearTo = null,
            )
            AskAiFollowUp.OLDER -> prev.wish.copy(yearTo = (middle ?: nowYear) - 1, yearFrom = null)
            AskAiFollowUp.DIFFERENT -> AskAiWish(types = prev.wish.types, avoidGenres = prev.wish.genres.ifEmpty { pickGenres })
            AskAiFollowUp.MORE, AskAiFollowUp.SEEN_FIRST, AskAiFollowUp.SEEN_ALL -> prev.wish
        }
        when (kind) {
            AskAiFollowUp.SEEN_FIRST -> prev.picks.firstOrNull()?.let { catalog.feedback(it.candidate.card, AskAiFeedback.SEEN) }
            AskAiFollowUp.SEEN_ALL -> prev.picks.forEach { catalog.feedback(it.candidate.card, AskAiFeedback.SEEN) }
            else -> Unit
        }
        // A different kind of title is not one of the assistant's suggestions for the last question.
        val suggested = if (kind == AskAiFollowUp.DIFFERENT) emptyList() else prev.suggested
        return localPicks(wish, suggested, scope, emptySet())
    }

    /** Cards carry the question's version wish to Watch now (the version picker's highlight). */
    private fun List<AskAiCard>.wished(prefs: AskAiTitlePrefs): List<AskAiCard> =
        if (prefs.wish == VersionWish.STANDARD) this else map { if (it.type == AskAiMediaType.LIVE) it else it.copy(wish = prefs.wish) }

    private companion object {
        const val FAST_PATH_ROWS = 12
        const val APP_CONTROL = "appControl"
        const val RECENT_CARDS = 12
        const val REASON_CHARS = 120
        const val MESSAGE_CHARS = 160
        /** Far above what the service sends (about 1,800): only a guard, and it never cuts inside a step. */
        const val SUPPORT_CHARS = 6_000

        /** The service's steps as sent. The panel scrolls, so a sequence and its safety warning are never cut short. */
        fun wholeSteps(steps: String): String? =
            (if (steps.length <= SUPPORT_CHARS) steps else steps.take(SUPPORT_CHARS).substringBeforeLast('\n')).ifBlank { null }
    }
}

/** Where a question is asked: the Ask AI screen (nothing playing) or over the player (Phase 3), with what may run there. */
data class AskAiPlace(val playing: Boolean, val runnable: Set<AskAiActionKind>) {
    companion object {
        val SCREEN = AskAiPlace(playing = false, runnable = AskAiActionCheck.SCREEN_ACTIONS)
        val PLAYER = AskAiPlace(playing = true, runnable = AskAiActionCheck.PLAYER_ACTIONS)
    }
}
