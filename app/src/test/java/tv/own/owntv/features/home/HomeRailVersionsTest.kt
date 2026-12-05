package tv.own.owntv.features.home

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.content.AdultContentPolicy
import tv.own.owntv.core.database.entity.MovieEntity
import java.io.File

/**
 * BUG-038: two versions of a title (1080p and 4K) no longer both appear in Home's Top 10 or Recently Added.
 * BEHAVIOURAL on the folding rule and on Recently Added's fill (the real AdultContentPolicy.fillRail), plus a source
 * check that HomeViewModel uses it in all four rails (HomeViewModel cannot be built in a unit test).
 */
class HomeRailVersionsTest {

    private fun movie(id: Long, signature: String, year: Int?, cat: Long = 1, name: String = signature) = MovieEntity(
        id = id, sourceId = 1, categoryId = cat, name = name, streamUrl = "http://provider.invalid/$id.mp4",
        titleSignature = signature, parsedYear = year,
    )

    private fun fold(list: List<MovieEntity>) = HomeRailVersions.firstOfEachTitle(list, { it.titleSignature }, { it.parsedYear })

    @Test fun `versions of the same title fold to the first listed, order kept`() {
        val hd = movie(1, "dune", 2021, name = "Dune (2021) 1080p")
        val uhd = movie(2, "dune", 2021, name = "Dune (2021) 4K")
        val other = movie(3, "arrival", 2016)
        assertEquals(listOf(hd, other), fold(listOf(hd, other, uhd)))
        assertEquals(listOf(uhd, other), fold(listOf(uhd, other, hd)))
    }

    @Test fun `only certain matches fold - remakes, yearless, generic and unmatchable titles stay`() {
        val remake1 = movie(1, "dune", 1984)
        val remake2 = movie(2, "dune", 2021)
        val yearless1 = movie(3, "heat", null)
        val yearless2 = movie(4, "heat", null)
        val generic1 = movie(5, "movie", 2020)
        val generic2 = movie(6, "movie", 2020)
        val unmatchable1 = movie(7, "__unmatchable_7", 2020)
        val unmatchable2 = movie(8, "__unmatchable_7", 2020)
        val all = listOf(remake1, remake2, yearless1, yearless2, generic1, generic2, unmatchable1, unmatchable2)
        assertEquals(all, fold(all))
    }

    @Test fun `Recently Added still fills its row, and a refused version never hides an allowed one`() = runBlocking {
        // Newest first: the adult 4K version (refused for this profile), its allowed 1080p version, then others.
        val adult4k = movie(1, "dune", 2021, cat = 99)
        val hd = movie(2, "dune", 2021)
        val uhdLater = movie(3, "dune", 2021)
        val rest = (10L..30L).map { movie(it, "title$it", 2020) }
        val catalogue = listOf(adult4k, hd, uhdLater) + rest
        val seen = HomeRailVersions.Seen<MovieEntity>({ it.titleSignature }, { it.parsedYear })
        val allowed = { m: MovieEntity -> m.categoryId != 99L }
        val rail = AdultContentPolicy.fillRail(10, { m: MovieEntity -> !allowed(m) || seen.repeats(m) }, pageSize = 4) { offset, n ->
            catalogue.drop(offset).take(n)
        }
        assertEquals(10, rail.size)
        assertEquals(hd, rail.first())
        assertTrue(rail.none { it.id == 1L || it.id == 3L })
        assertEquals(rail.map { it.id }.distinct(), rail.map { it.id })
    }

    @Test fun `Top 10 - the best-ranked version stays and the rail still has ten different titles`() {
        val ranked = buildList {
            add(movie(1, "dune", 2021)); add(movie(2, "dune", 2021))
            for (i in 3L..12L) add(movie(i, "t$i", 2020))
            add(movie(13, "t3", 2020))
        }
        val top = fold(ranked).take(10)
        assertEquals(10, top.size)
        assertEquals(1L, top.first().id)
        assertEquals(10, top.map { it.titleSignature }.distinct().size)
    }

    private fun home() = (File("src/main/java/tv/own/owntv/features/home/HomeViewModel.kt").takeIf(File::exists)
        ?: File("app/src/main/java/tv/own/owntv/features/home/HomeViewModel.kt")).readText().filterNot(Char::isWhitespace)

    @Test fun `wiring - Top 10 folds before take(10), Recently Added folds after the rules (source check)`() {
        val s = home()
        assertEquals(2, Regex(Regex.escape(".let{ranked->HomeRailVersions.firstOfEachTitle(ranked,{it.titleSignature},{it.parsedYear})}.take(10)")).findAll(s).count())
        assertTrue(s.contains("!rules.allowsMovieInDiscovery(m)||recentMovieTitles.repeats(m)"))
        assertTrue(s.contains("!rules.allowsSeriesInDiscovery(s)||recentSeriesTitles.repeats(s)"))
    }
}
