package tv.own.owntv.features.askai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskAiRecommenderTest {
    private val day = 86_400_000L
    private val now = 1_766_200_000_000L // 20 Dec 2025 (any fixed time)
    private val nowYear = 2025

    private var nextId = 1L
    private fun c(
        title: String,
        genres: Set<String> = setOf("comedy"),
        year: Int = 2015,
        source: AskAiPickSource = AskAiPickSource.GENRE_SAMPLE,
        rank: Int? = null,
        rating: Double? = 7.0,
        added: Long? = null,
        language: String? = null,
        type: AskAiMediaType = AskAiMediaType.MOVIE,
    ): AskAiCandidate {
        val card = AskAiCard(key = "movie:1:${nextId}", type = type, id = nextId++, title = title, year = year, rating = rating, addedAt = added)
        return AskAiCandidate(card, card.pickSignature, genres, language, source, rank)
    }

    private fun pool(vararg cs: AskAiCandidate, taste: AskAiTaste = AskAiTaste(), learned: AskAiLearned = AskAiLearned(), personalized: Boolean = true) =
        AskAiPool(cs.toList(), taste, learned, personalized)

    private fun titles(p: AskAiPool, wish: AskAiWish = AskAiWish(genres = setOf("comedy")), seed: Long = 1, exclude: Set<String> = emptySet(), limit: Int = 6) =
        AskAiRecommender.cards(AskAiRecommender.rank(p, wish, now, nowYear, seed, limit, exclude)).map { it.title }

    @Test
    fun newArrivalsMixWithEstablishedTitles() {
        val words = "Apple Banjo Cactus Dolphin Ember Falcon Garnet Harbor Igloo Jasper Kettle Lantern".split(' ')
        val fresh = words.take(6).mapIndexed { i, w -> c("$w Fresh", year = 2000 + i * 4, source = AskAiPickSource.NEW_IN_GENRE, added = now - 86_400_000L) }
        val known = words.drop(6).mapIndexed { i, w -> c("$w Known", year = 1982 + i * 7) }
        for (seed in 1L..5L) {
            val picks = titles(pool(*(fresh + known).toTypedArray()), seed = seed)
            assertTrue("seed $seed: $picks", picks.count { it.endsWith("Known") } >= 2)
            assertTrue("seed $seed: $picks", picks.count { it.endsWith("Fresh") } >= 2)
        }
    }

    @Test
    fun watchedSeenAndDismissedTitlesAreNeverPicked() {
        val p = pool(
            c("Superbad"), c("Step Brothers"), c("Anchorman"), c("Game Night"),
            taste = AskAiTaste(watched = setOf("superbad")),
            learned = AskAiLearned(seen = setOf("stepbrothers"), disliked = setOf("anchorman")),
        )
        assertEquals(listOf("Game Night"), titles(p))
    }

    @Test
    fun recentlyShownPicksStepBack_andComeBackAfterTwoWeeks() {
        val shown = AskAiLearned(shown = listOf(AskAiShownPick("superbad", now - day)))
        val p1 = pool(c("Superbad", source = AskAiPickSource.SUGGESTED, rank = 0), c("Game Night"), learned = shown)
        assertEquals("Game Night", titles(p1).first())
        val old = AskAiLearned(shown = listOf(AskAiShownPick("superbad", now - 15 * day)))
        val p2 = pool(c("Superbad", source = AskAiPickSource.SUGGESTED, rank = 0), c("Game Night"), learned = old)
        assertEquals("Superbad", titles(p2).first())
    }

    @Test
    fun askingTheSameQuestionTwiceInAConversationNeverRepeatsATitle() {
        val cs = (1..20).map { c("Comedy $it") }.toTypedArray()
        val first = titles(pool(*cs), seed = 1)
        val second = titles(pool(*cs), seed = 2, exclude = first.map { AskAiTitles.signature(it) }.toSet())
        assertEquals(6, first.size)
        assertEquals(6, second.size)
        assertTrue(first.intersect(second.toSet()).isEmpty())
    }

    @Test
    fun anotherSeedVariesCloseScores_butKeepsTheStrongestFirst() {
        val cs = (listOf(c("The Hangover", source = AskAiPickSource.SUGGESTED, rank = 0)) + (1..30).map { c("Comedy $it") }).toTypedArray()
        val a = titles(pool(*cs), seed = 11)
        val b = titles(pool(*cs), seed = 12)
        assertEquals("The Hangover", a.first())
        assertEquals("The Hangover", b.first())
        assertFalse(a == b)
    }

    @Test
    fun catalogTitlesOutsideTheAskedGenreAreLeftOut_theAssistantsSuggestionsAreTrusted() {
        val p = pool(
            c("Saw", genres = setOf("horror")),
            c("Shaun of the Dead", genres = setOf("horror"), source = AskAiPickSource.SUGGESTED, rank = 2),
            c("Game Night"),
        )
        assertEquals(setOf("Shaun of the Dead", "Game Night"), titles(p).toSet())
    }

    @Test
    fun theProfilesTasteRaisesItsGenres_andOffIgnoresIt() {
        val taste = AskAiTaste(genres = mapOf("crime" to 1.0), historySize = 30)
        val wish = AskAiWish()
        val p = pool(c("Funny One", genres = setOf("comedy"), rating = 7.2), c("Heist Night", genres = setOf("crime"), rating = 6.5), taste = taste)
        assertEquals("Heist Night", titles(p, wish).first())
        val picks = AskAiRecommender.rank(p, wish, now, nowYear, 1, 6)
        assertEquals(AskAiWhy.YOUR_GENRE, picks.first().why)
        val off = p.copy(personalized = false)
        assertTrue(AskAiRecommender.rank(off, wish, now, nowYear, 1, 6).none { it.why == AskAiWhy.YOUR_GENRE })
    }

    @Test
    fun aNewProfileStillGetsPicks_wellKnownAndNewFirst() {
        val p = pool(
            c("Obscure 1952", year = 1952, rating = 10.0),
            c("Barbie", year = 2023, source = AskAiPickSource.SUGGESTED, rank = 0),
            c("Fresh One", year = 2025, source = AskAiPickSource.NEW_IN_GENRE, added = now - 3 * day),
        )
        val picks = AskAiRecommender.rank(p, AskAiWish(genres = setOf("comedy")), now, nowYear, 1, 6)
        assertEquals(listOf("Barbie", "Fresh One", "Obscure 1952"), picks.map { it.candidate.card.title })
        assertEquals(AskAiWhy.NEW_TO_APP, picks[1].why)
    }

    @Test
    fun onePerFranchise_andAMixOfDecades() {
        val p = pool(
            c("John Wick", genres = setOf("action"), year = 2014, source = AskAiPickSource.SUGGESTED, rank = 0),
            c("John Wick: Chapter 2", genres = setOf("action"), year = 2017, source = AskAiPickSource.SUGGESTED, rank = 1),
            c("John Wick: Chapter 3", genres = setOf("action"), year = 2019, source = AskAiPickSource.SUGGESTED, rank = 2),
            c("Nobody", genres = setOf("action"), year = 2021, source = AskAiPickSource.SUGGESTED, rank = 3),
            c("Die Hard", genres = setOf("action"), year = 1988, source = AskAiPickSource.SUGGESTED, rank = 4),
        )
        val three = titles(p, AskAiWish(genres = setOf("action")), limit = 3)
        assertEquals(1, three.count { it.startsWith("John Wick") })
        assertTrue("Die Hard" in three)
    }

    @Test
    fun anotherLanguageThanTheProfileWatchesStepsBack() {
        val p = pool(
            c("Le Dîner", language = "fr", source = AskAiPickSource.SUGGESTED, rank = 0),
            c("Game Night", source = AskAiPickSource.SUGGESTED, rank = 1),
            taste = AskAiTaste(languages = setOf("en")),
        )
        assertEquals("Game Night", titles(p).first())
        fun scoreOf(pool: AskAiPool, title: String) =
            AskAiRecommender.score(pool, AskAiWish(genres = setOf("comedy")), now, nowYear, 1).first { it.candidate.card.title == title }.score
        val fr = p.copy(taste = AskAiTaste(languages = setOf("en", "fr")))
        assertEquals(1.5, scoreOf(fr, "Le Dîner") - scoreOf(p, "Le Dîner"), 1e-9)
    }

    @Test
    fun yearsAndAvoidedGenresAreHardLimits() {
        val p = pool(c("Old", year = 1999), c("New", year = 2024), c("Scary", genres = setOf("horror", "comedy"), year = 2024))
        assertEquals(listOf("New"), titles(p, AskAiWish(genres = setOf("comedy"), yearFrom = 2010, avoidGenres = setOf("horror"))))
    }

    @Test
    fun sameFranchiseNeedsALongSharedStart() {
        assertTrue(AskAiRecommender.sameFranchise("johnwick", "johnwickchapter2"))
        assertTrue(AskAiRecommender.sameFranchise("thedarkknight", "thedarkknightrises"))
        assertFalse(AskAiRecommender.sameFranchise("thegodfather", "thegoonies"))
        assertFalse(AskAiRecommender.sameFranchise("up", "us"))
    }

    // ---- genres and follow-ups

    @Test
    fun providerCategoriesGiveGenresLanguagesAndReleaseYears() {
        assertEquals(setOf("comedy"), AskAiGenres.ofCategory("Comedy").genres)
        assertEquals(setOf("action", "adventure"), AskAiGenres.ofCategory("Action & Adventure").genres)
        assertEquals(setOf("sci-fi", "fantasy"), AskAiGenres.ofCategory("Sci-Fi & Fantasy").genres)
        assertEquals("fr", AskAiGenres.ofCategory("FR | Movies").language)
        assertEquals("hi", AskAiGenres.ofCategory("Bollywood").language)
        assertEquals("ko", AskAiGenres.ofCategory("Korean Drama").language)
        assertEquals(setOf("drama"), AskAiGenres.ofCategory("Korean Drama").genres)
        assertEquals(2026, AskAiGenres.ofCategory("2026 Releases").releaseYear)
        assertTrue(AskAiGenres.ofCategory("18+ | Nutflix 🔞").adult)
        assertFalse(AskAiGenres.ofCategory("Comedy").adult)
        assertNull(AskAiGenres.ofCategory("4K Movies").language)
        assertTrue(AskAiGenres.ofCategory("4K Movies").genres.isEmpty())
    }

    @Test
    fun theAssistantsGenreNamesMapOntoOurs() {
        assertEquals(setOf("sci-fi"), AskAiGenres.canonical(listOf("science fiction")))
        assertEquals(setOf("comedy", "horror"), AskAiGenres.canonical(listOf("comedy", "horror", "nonsense")))
    }

    @Test
    fun followUpsInThreeLanguages_andOnlyAsWholeReplies() {
        assertEquals(AskAiFollowUp.NEWER, AskAiFollowUp.parse("Something newer"))
        assertEquals(AskAiFollowUp.NEWER, AskAiFollowUp.parse("ok, something newer?"))
        assertEquals(AskAiFollowUp.DIFFERENT, AskAiFollowUp.parse("Something different."))
        assertEquals(AskAiFollowUp.DIFFERENT, AskAiFollowUp.parse("algo diferente"))
        assertEquals(AskAiFollowUp.DIFFERENT, AskAiFollowUp.parse("Autre chose"))
        assertEquals(AskAiFollowUp.SEEN_FIRST, AskAiFollowUp.parse("I’ve already seen that"))
        assertEquals(AskAiFollowUp.SEEN_FIRST, AskAiFollowUp.parse("ya lo vi"))
        assertEquals(AskAiFollowUp.SEEN_ALL, AskAiFollowUp.parse("I've seen those"))
        assertEquals(AskAiFollowUp.MORE, AskAiFollowUp.parse("show me more"))
        assertEquals(AskAiFollowUp.NEWER, AskAiFollowUp.parse("plus récent"))
        assertNull(AskAiFollowUp.parse("something newer with Tom Hanks"))
        assertNull(AskAiFollowUp.parse("Déjà Vu"))
        assertNull(AskAiFollowUp.parse("find me something funny"))
    }
}
