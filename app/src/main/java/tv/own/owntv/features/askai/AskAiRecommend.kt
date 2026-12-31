package tv.own.owntv.features.askai

import kotlin.math.max
import kotlin.math.min

/** What the customer asked for, as the device understands it (from the assistant's reading or a local follow-up). */
data class AskAiWish(
    val genres: Set<String> = emptySet(),
    val types: Set<AskAiMediaType> = emptySet(),
    val yearFrom: Int? = null,
    val yearTo: Int? = null,
    /** Genres to stay away from ("something different" after comedy picks). */
    val avoidGenres: Set<String> = emptySet(),
    /** "More like this": the title the picks should resemble (its category's genres when no genre was asked). */
    val like: AskAiCard? = null,
)

/** Where a candidate came from: a title the assistant named, or the profile's catalog. */
enum class AskAiPickSource { SUGGESTED, NEW_IN_GENRE, GENRE_SAMPLE, NEW_RELEASE, LIKE_YOURS }

/** Why a pick is shown, said on its card ("Because you watch comedy", "New this week"). */
enum class AskAiWhy { YOUR_GENRE, NEW_TO_APP, NEW_RELEASE, WELL_KNOWN, MATCHES }

data class AskAiCandidate(
    val card: AskAiCard,
    val signature: String,
    val genres: Set<String>,
    /** The provider's language for it (category "FR | Movies", provider tag); null: the catalog's default. */
    val language: String?,
    val source: AskAiPickSource,
    /** Position among the assistant's suggestions (well-known titles), when it named it. */
    val suggestedRank: Int? = null,
)

/** One profile's taste, read on the device from its own viewing; never sent to the service. */
data class AskAiTaste(
    /** Genre -> 0..1 (the profile's most watched genre is 1). */
    val genres: Map<String, Double> = emptyMap(),
    /** Languages the profile watches in (besides the catalog default). */
    val languages: Set<String> = emptySet(),
    /** Titles the profile finished or is watching (signatures): not offered as new picks. */
    val watched: Set<String> = emptySet(),
    val favorites: Set<String> = emptySet(),
    val historySize: Int = 0,
) {
    val isNew: Boolean get() = historySize == 0 && favorites.isEmpty()
}

/** Everything the ranker needs, gathered by the catalog for one question. */
data class AskAiPool(
    val candidates: List<AskAiCandidate>,
    val taste: AskAiTaste,
    val learned: AskAiLearned,
    val personalized: Boolean,
)

/**
 * Local ranking of picks (replaces the assistant's second call for recommendations): relevance to the question first,
 * then the profile's taste, with titles the profile has seen, dismissed or was recently shown kept back, and a little
 * seeded variety among close scores so the same question does not always give the same six. Then a diverse six:
 * not all one genre, one decade or one franchise.
 */
object AskAiRecommender {
    const val REPEAT_DAYS = 14
    /** Days a shown pick rests completely before it may come back (then held back less each day until [REPEAT_DAYS]). */
    const val REST_DAYS = 3
    private const val DAY_MS = 86_400_000L

    data class Scored(val candidate: AskAiCandidate, val score: Double, val why: AskAiWhy)

    fun rank(
        pool: AskAiPool,
        wish: AskAiWish,
        nowMs: Long,
        nowYear: Int,
        seed: Long,
        limit: Int,
        /** Titles shown in this conversation already: never again in it ("more", "something different"). */
        exclude: Set<String> = emptySet(),
    ): List<Scored> {
        val all = score(pool, wish, nowMs, nowYear, seed, exclude)
        // Shown in the last few days: not offered again while anything else fits (variety never brings them back).
        val recent = pool.learned.shown.filter { nowMs - it.atMs in 0 until REST_DAYS * DAY_MS }.map { it.signature }.toSet()
        val picked = diverse(all.filter { it.candidate.signature !in recent }, limit)
        if (picked.size >= limit) return picked
        return picked + diverse(all.filter { it.candidate.signature in recent }, limit - picked.size)
    }

    fun cards(picked: List<Scored>): List<AskAiCard> = picked.map { s -> s.candidate.card.copy(why = s.why, reason = null) }

    fun score(pool: AskAiPool, wish: AskAiWish, nowMs: Long, nowYear: Int, seed: Long, exclude: Set<String> = emptySet()): List<Scored> {
        val learned = if (pool.personalized) pool.learned else AskAiLearned(shown = pool.learned.shown)
        val taste = if (pool.personalized) pool.taste else AskAiTaste()
        val shownAt = learned.shown.associate { it.signature to it.atMs }
        val out = ArrayList<Scored>()
        for (c in pool.candidates.distinctBy { it.signature }) {
            val sig = c.signature
            if (sig.isEmpty() || sig in exclude || sig in learned.seen || sig in learned.disliked || sig in taste.watched) continue
            if (wish.types.isNotEmpty() && c.card.type !in wish.types) continue
            val year = c.card.year
            if (wish.yearFrom != null && (year == null || year < wish.yearFrom)) continue
            if (wish.yearTo != null && (year == null || year > wish.yearTo)) continue
            if (c.genres.any { it in wish.avoidGenres }) continue
            val genreHit = wish.genres.isNotEmpty() && c.genres.any { it in wish.genres }
            // A catalog title outside the asked genres is not a pick (the assistant's own suggestions are trusted).
            if (wish.genres.isNotEmpty() && !genreHit && c.source != AskAiPickSource.SUGGESTED) continue

            var s = when (c.source) {
                AskAiPickSource.SUGGESTED -> 3.0 - 0.08 * (c.suggestedRank ?: 10)
                AskAiPickSource.LIKE_YOURS -> 1.8
                AskAiPickSource.NEW_IN_GENRE -> 1.6
                AskAiPickSource.NEW_RELEASE -> 1.5
                AskAiPickSource.GENRE_SAMPLE -> 1.2
            }
            if (genreHit) s += 1.0
            val affinity = c.genres.maxOfOrNull { taste.genres[it] ?: 0.0 } ?: 0.0
            s += 1.2 * affinity
            if (c.genres.any { it in learned.likedGenres }) s += 0.6
            if (c.genres.any { it in learned.dislikedGenres }) s -= 2.0
            // Another language than the profile watches in, when the catalog has its own language copy.
            if (c.language != null && c.language !in taste.languages) s -= 1.5
            val rating = c.card.rating
            if (rating != null) {
                // Provider ratings are noisy (obscure titles at 10.0): a mild nudge in the believable range only.
                if (rating in 6.0..9.4) s += 0.3 * (rating - 6.0) / 3.4
                if (rating > 9.5 || rating < 4.0) s -= 0.4
            }
            val added = c.card.addedAt
            val newToApp = added != null && nowMs - added in 0..(30 * DAY_MS)
            val newRelease = year != null && year >= nowYear - 1
            if (newToApp) s += 0.4
            if (newRelease) s += 0.3
            // Shown recently: held back, less so as the days pass (it may come back after two weeks).
            shownAt[sig]?.let { at ->
                val days = (nowMs - at).coerceAtLeast(0) / DAY_MS.toDouble()
                if (days < REPEAT_DAYS) s -= 3.0 * (1.0 - days / REPEAT_DAYS)
            }
            s += 0.6 * jitter(sig, seed)
            val why = when {
                // "Like what you watch" says something only when the customer did not name the genre themselves.
                pool.personalized && affinity >= 0.5 && !taste.isNew && wish.genres.isEmpty() -> AskAiWhy.YOUR_GENRE
                newToApp -> AskAiWhy.NEW_TO_APP
                newRelease -> AskAiWhy.NEW_RELEASE
                c.source == AskAiPickSource.SUGGESTED -> AskAiWhy.WELL_KNOWN
                else -> AskAiWhy.MATCHES
            }
            out += Scored(c, s, why)
        }
        return out.sortedByDescending { it.score }
    }

    /** Greedy: the best remaining title, less a penalty for each pick already sharing its genre, decade or franchise. */
    fun diverse(scored: List<Scored>, limit: Int): List<Scored> {
        val left = scored.take(MAX_CONSIDERED).toMutableList()
        val picked = ArrayList<Scored>()
        while (picked.size < limit && left.isNotEmpty()) {
            val best = left.maxBy { s -> s.score - penalty(s.candidate, picked) }
            picked += best
            left.remove(best)
        }
        return picked
    }

    private fun penalty(c: AskAiCandidate, picked: List<Scored>): Double {
        var p = 0.0
        val primary = c.genres.firstOrNull()
        val decade = c.card.year?.div(10)
        for (o in picked) {
            val oc = o.candidate
            if (primary != null && primary == oc.genres.firstOrNull()) p += 0.35
            if (decade != null && decade == oc.card.year?.div(10)) p += 0.25
            if (sameFranchise(c.signature, oc.signature)) p += 2.0
            // A mix of new arrivals and established titles, not six of one kind (the assistant's picks are exempt).
            if (c.source != AskAiPickSource.SUGGESTED && c.source == oc.source) p += 0.3
            if (c.card.type != oc.card.type) p -= 0.05
        }
        return p
    }

    /** "harrypotterandthe…" twice, "johnwick" / "johnwickchapter2": one of a franchise is enough. */
    internal fun sameFranchise(a: String, b: String): Boolean {
        val n = min(a.length, b.length)
        if (n < 5) return a == b
        var i = 0
        while (i < n && a[i] == b[i]) i++
        return i >= max(5, min(10, n - 1))
    }

    /** 0..1, fixed for a title and a seed: the same question asked again reshuffles close scores, not the whole list. */
    internal fun jitter(signature: String, seed: Long): Double {
        var h = seed xor -0x61c8864680b583ebL
        for (ch in signature) h = (h xor ch.code.toLong()) * 0x100000001b3L
        h = h xor (h ushr 29)
        return ((h ushr 11) and 0xFFFFF).toDouble() / 0xFFFFF
    }

    private const val MAX_CONSIDERED = 120
}
