package tv.own.owntv.features.askai

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AskAiSessionTest {
    private val scope = AskAiScope(1, isKids = false, hasMovies = true, hasSeries = true, hasLive = true)
    private val now = 1_800_000_000_000L

    private fun session(engine: FakeEngine, catalog: FakeCatalog, sub: FakeSubscription = FakeSubscription()) =
        AskAiSession(engine, catalog, sub, now = { now })

    @Test
    fun anExactTitleNeedsNoAssistantCall() = runTest {
        val engine = FakeEngine()
        val catalog = FakeCatalog(library = listOf(movie("John Wick", 1), movie("John Wick: Chapter 2", 2)))
        val a = session(engine, catalog).ask("john wick", scope, online = true)
        assertTrue(a is AskAiAnswer.TitleMatches)
        assertEquals(listOf(1L), a.cards.map { it.id })
        assertTrue("no model call for an exact title", engine.interpreted.isEmpty())
    }

    @Test
    fun discoveryShowsOnlyProposedTitlesThatAreOnTheDevice() = runTest {
        val engine = FakeEngine(
            intent = AskAiIntent.Discover(
                listOf(SuggestedTitle("The Dark Knight", 2008), SuggestedTitle("Not In Library"), SuggestedTitle("The Equalizer", 2014)),
            ),
        )
        val catalog = FakeCatalog(library = listOf(movie("The Equalizer", 3), movie("The Dark Knight", 1), movie("Unrelated", 9)))
        val a = session(engine, catalog).ask("find me an action movie with a great story", scope, true)
        assertTrue(a is AskAiAnswer.Picks)
        assertEquals(listOf("The Dark Knight", "The Equalizer"), a.cards.map { it.title })
        assertEquals("only device titles are sent for ranking", 2, engine.ranked.single().cards.size)
    }

    @Test
    fun theAssistantCanNeverAddATitle_unknownAndRepeatedRefsAreDropped() = runTest {
        val engine = FakeEngine(
            intent = AskAiIntent.Discover(listOf(SuggestedTitle("A"), SuggestedTitle("B"))),
            ranking = { AskAiRanking("x", listOf(AskAiPick("c99", "invented"), AskAiPick("c02", "b"), AskAiPick("c02", "dup"), AskAiPick("Dark Knight", "title"))) },
        )
        val catalog = FakeCatalog(library = listOf(movie("A", 1), movie("B", 2)))
        val a = session(engine, catalog).ask("something good please now", scope, true)
        assertEquals(listOf(2L), a.cards.map { it.id })
        assertEquals("b", a.cards.single().reason)
    }

    @Test
    fun atMostFortyCandidatesAndSixPicks() = runTest {
        val titles = (1..60).map { "Film $it" }
        val engine = FakeEngine(intent = AskAiIntent.Discover(titles.map { SuggestedTitle(it) }))
        val catalog = FakeCatalog(library = titles.mapIndexed { i, t -> movie(t, i.toLong() + 1) })
        val a = session(engine, catalog).ask("recommend me something to watch", scope, true)
        assertEquals(AskAiEngine.MAX_CANDIDATES, engine.ranked.single().cards.size)
        assertEquals(AskAiEngine.MAX_PICKS, a.cards.size)
    }

    @Test
    fun nothingOnTheDevice_noRankCallAndAnHonestAnswer() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.Discover(listOf(SuggestedTitle("Missing"))))
        val a = session(engine, FakeCatalog()).ask("an obscure film request here", scope, true)
        assertEquals(AskAiAnswer.NothingFound(), a)
        assertTrue(engine.ranked.isEmpty())
    }

    @Test
    fun moreLikeThisNeverRepeatsTheSeed() = runTest {
        val seed = movie("John Wick", 1)
        val engine = FakeEngine(intent = AskAiIntent.Discover(listOf(SuggestedTitle("John Wick"), SuggestedTitle("Nobody"))))
        val catalog = FakeCatalog(library = listOf(seed, movie("Nobody", 2)))
        val a = session(engine, catalog).moreLikeThis(seed, scope)
        assertEquals(listOf(2L), a.cards.map { it.id })
    }

    @Test
    fun recentlyAddedUsesTheCatalogAdditionDateAndWindow() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.RecentlyAdded(RecentWindow.WEEK))
        val catalog = FakeCatalog(recent = listOf(movie("New", 1, year = 1994, addedAt = now - 86_400_000L), movie("Old", 2, addedAt = now - 20 * 86_400_000L)))
        val a = session(engine, catalog).ask("what's new this week?", scope, true)
        assertTrue(a is AskAiAnswer.RecentlyAdded)
        assertEquals(listOf("New"), a.cards.map { it.title })
        assertEquals(RecentWindow.WEEK, catalog.lastRecentWindow)
        assertTrue("one model call only", engine.ranked.isEmpty())

        engine.intent = AskAiIntent.RecentlyAdded(RecentWindow.TODAY)
        assertEquals(AskAiAnswer.NothingFound(forRecent = RecentWindow.TODAY), session(engine, FakeCatalog()).ask("anything added today?", scope, true))
    }

    @Test
    fun subscriptionIsAnsweredOnTheDevice_theAssistantNeverSeesAccountData() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.Subscription(SubscriptionTopic.EXPIRY))
        val verified = SubscriptionStatus.Verified("My TV", expiryMs = now + 10 * 86_400_000L, maxConnections = 2, checkedAtMs = now)
        val sub = FakeSubscription(verified)
        val a = session(engine, FakeCatalog(), sub).ask("when does my subscription expire", scope, online = false)
        assertEquals(AskAiAnswer.Subscription(SubscriptionTopic.EXPIRY, verified), a)
        assertEquals(listOf(false), sub.reads)
        assertTrue(engine.ranked.isEmpty())
        assertTrue("recognised on the device: no AI question used", engine.interpreted.isEmpty())
        // A phrasing the device does not recognise still reaches the assistant (the service gives that question back).
        assertEquals(AskAiAnswer.Subscription(SubscriptionTopic.EXPIRY, verified), session(engine, FakeCatalog(), sub).ask("is my thing still good", scope, online = false))
        assertEquals(listOf("is my thing still good"), engine.interpreted)
    }

    @Test
    fun sportsSupportAndLiveNowAreRoutedNotInvented() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.Sports(team = null, league = "NBA"))
        assertEquals(AskAiAnswer.Sports("NBA"), session(engine, FakeCatalog()).ask("nba scores tonight", scope, true))
        engine.intent = AskAiIntent.Support(SupportArea.FREEZING)
        assertEquals(AskAiAnswer.Support(SupportArea.FREEZING), session(engine, FakeCatalog()).ask("my picture is freezing", scope, true))
        engine.intent = AskAiIntent.LiveNow(null)
        assertEquals(AskAiAnswer.LiveGuide, session(engine, FakeCatalog()).ask("what's on right now", scope, true))
    }

    @Test
    fun titleLookupSearchesAllTypes() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.TitleLookup("espn"))
        val a = session(engine, FakeCatalog(library = listOf(channel("ESPN 2", 7)))).ask("put on espn please", scope, true)
        assertTrue(a is AskAiAnswer.TitleMatches)
        assertEquals(AskAiMediaType.LIVE, a.cards.single().type)
    }

    @Test
    fun longQuestionsAreCut() = runTest {
        val engine = FakeEngine()
        session(engine, FakeCatalog()).ask("x".repeat(1000) + " y", scope, true)
        assertEquals(AskAiEngine.MAX_QUESTION_CHARS, engine.interpreted.single().length)
    }

    @Test
    fun supportStepsComeFromTheServiceWithTheQuestionAndDeviceFacts() = runTest {
        val contact = SupportContact("GoatTV support", whatsapp = "+1 555 010 0200")
        val engine = FakeEngine(intent = AskAiIntent.Support(SupportArea.BUFFERING), supportReply = AskAiSupportReply("1. Restart your router.", contact))
        val facts = AskAiDeviceFacts("4.6.7", 30, "wifi")
        val s = AskAiSession(engine, FakeCatalog(), FakeSubscription(), deviceFacts = { facts })
        assertEquals(AskAiAnswer.Support(SupportArea.BUFFERING, "1. Restart your router.", contact), s.ask("it keeps buffering", scope, true))
        assertEquals(Triple("it keeps buffering", SupportArea.BUFFERING, facts), engine.supported.single())
    }

    @Test
    fun longSupportStepsAreNeverCutShort() = runTest {
        // Found in the 30 Dec review: everything after 900 characters was dropped, a safety warning included.
        val steps = (1..10).joinToString("\n") { "$it. " + "Open the settings of the device and look for the app. ".repeat(3) } + "\n11. Do not select Clear data."
        assertTrue(steps.length > 1_600)
        suspend fun shown(s: String) = (session(FakeEngine(intent = AskAiIntent.Support(SupportArea.OTHER), supportReply = AskAiSupportReply(s, null)), FakeCatalog())
            .ask("it is broken", scope, true) as AskAiAnswer.Support).steps
        assertEquals(steps, shown(steps))
        val absurd = (1..200).joinToString("\n") { "$it. " + "x".repeat(60) }
        assertTrue("only whole steps, even past the guard", absurd.startsWith(shown(absurd)!! + "\n"))
    }

    @Test
    fun aTallAnswerScrollsToBothEndsAndThenLetsTheRemoteMoveOn() {
        assertEquals("all of it fits", 0, answerScrollStep(0, 0, 600, down = true))
        assertEquals("not measured yet", 0, answerScrollStep(0, Int.MAX_VALUE, 600, down = true))
        assertEquals(400, answerScrollStep(0, 500, 600, down = true))
        assertEquals("the last lines are reached", 100, answerScrollStep(400, 500, 600, down = true))
        assertEquals(0, answerScrollStep(500, 500, 600, down = true))
        assertEquals(-400, answerScrollStep(500, 500, 600, down = false))
        assertEquals(0, answerScrollStep(0, 500, 600, down = false))
    }

    @Test
    fun supportSwitchedOffShowsTheGeneralHelpButOtherFailuresStillShow() = runTest {
        val engine = FakeEngine(
            intent = AskAiIntent.Support(SupportArea.AUDIO),
            supportFailure = AskAiEngineException(AskAiProblem.SERVICE_UNAVAILABLE, retryable = false),
        )
        // Support switched off is its own answer ("can't help with app problems here yet"), not "no article found".
        assertEquals(AskAiAnswer.Support(SupportArea.AUDIO, available = false), session(engine, FakeCatalog()).ask("no sound", scope, true))
        engine.supportFailure = AskAiEngineException(AskAiProblem.DAILY_LIMIT, retryable = false)
        val e = runCatching { session(engine, FakeCatalog()).ask("no sound", scope, true) }.exceptionOrNull()
        assertEquals(AskAiProblem.DAILY_LIMIT, (e as AskAiEngineException).problem)
    }

    @Test
    fun theQuestionDecidesTheCopyAndTheOrderNotOnlyTheAssistantsQuery() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.TitleLookup("Dune", setOf(AskAiMediaType.MOVIE)))
        val catalog = FakeCatalog()
        session(engine, catalog).ask("the new Dune movie", scope, true)
        session(engine, catalog).ask("Dune in 4K", scope, true)
        session(engine, catalog).ask("play Dune", scope, true)
        // Each question: the fast-path lookup, then the assistant's title lookup with the question's preferences.
        assertEquals(
            listOf(AskAiTitlePrefs(newest = true), AskAiTitlePrefs(want4k = true), AskAiTitlePrefs()),
            catalog.prefsSeen.filterIndexed { i, _ -> i % 2 == 1 },
        )
    }

    @Test
    fun cardsCarryTheVersionTheQuestionAskedFor() = runTest {
        val dune = AskAiCard(key = "movie:1:d", type = AskAiMediaType.MOVIE, id = 1, title = "Dune", year = 2021)
        val engine = FakeEngine(intent = AskAiIntent.TitleLookup("Dune", setOf(AskAiMediaType.MOVIE)))
        val s = session(engine, FakeCatalog(library = listOf(dune)))
        assertEquals(VersionWish.UHD, (s.ask("Dune in 4K", scope, true) as AskAiAnswer.TitleMatches).cards.single().wish)
        assertEquals(VersionWish.DOLBY_VISION, (s.ask("Dune in Dolby Vision", scope, true) as AskAiAnswer.TitleMatches).cards.single().wish)
        assertEquals(VersionWish.STANDARD, (s.ask("Dune", scope, true) as AskAiAnswer.TitleMatches).cards.single().wish)
    }

    @Test
    fun aDescribedTitleIsFoundWithoutItsDescriptiveWords() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.TitleLookup("DeLorean 1981 documentary", setOf(AskAiMediaType.MOVIE)))
        val catalog = FakeCatalog(library = listOf(movie("DeLorean", 7)))
        val a = session(engine, catalog).ask("DeLorean 1981 documentary", scope, true)
        assertTrue(a is AskAiAnswer.TitleMatches)
        assertEquals(listOf(7L), a.cards.map { it.id })
        assertEquals("DeLorean", catalog.searches.last())
        assertEquals(1981, catalog.prefsSeen.last().year)
    }

    @Test
    fun theServicesYearIsUsedWhenTheQuestionHasNone() = runTest {
        val engine = FakeEngine(intent = AskAiIntent.TitleLookup("DeLorean", setOf(AskAiMediaType.MOVIE), year = 1981))
        val catalog = FakeCatalog(library = listOf(movie("DeLorean", 7)))
        session(engine, catalog).ask("that documentary about John DeLorean from the early eighties", scope, true)
        assertEquals(1981, catalog.prefsSeen.last().year)
    }
}
