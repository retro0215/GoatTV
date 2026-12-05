package tv.own.owntv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.PlaybackProgressEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.features.series.EpisodeQueues
import tv.own.owntv.features.settings.data.SettingsRepository.ResumeMode
import tv.own.owntv.core.player.ResumeStart.Plan

/**
 * BUG-011 / BUG-012 (Phase 10C): one start rule for movies and episodes — 3 Resume modes x not started / in progress
 * / finished / Mark-watched sentinel / another title's progress — and BUG-013's next-season choice.
 */
class ResumeStartTest {

    private fun progress(item: Long, pos: Long, dur: Long) =
        PlaybackProgressEntity(profileId = 1, mediaType = MediaType.MOVIE, itemId = item, positionMs = pos, durationMs = dur)

    private val inProgress = progress(7, 1_800_000, 6_000_000)
    private val finished = progress(7, 5_900_000, 6_000_000) // in the credits: 98 %
    private val markedWatched = progress(7, 1, 1)             // Mark watched's sentinel
    private val fewSeconds = progress(7, 4_000, 6_000_000)

    @Test fun `Always resumes, Never starts at 0, Ask asks - the original defect ignored all three`() {
        assertEquals(Plan.Play(1_800_000), ResumeStart.plan(ResumeMode.AUTO, 7, inProgress))
        assertEquals(Plan.Play(0), ResumeStart.plan(ResumeMode.NEVER, 7, inProgress))
        assertEquals(Plan.Ask(1_800_000), ResumeStart.plan(ResumeMode.ASK, 7, inProgress))
    }

    @Test fun `a finished title starts over in every mode, never in the credits`() {
        for (mode in ResumeMode.values()) {
            assertEquals(mode.name, Plan.Play(0), ResumeStart.plan(mode, 7, finished))
            assertEquals("Mark watched never asks to resume at 0:00 ($mode)", Plan.Play(0), ResumeStart.plan(mode, 7, markedWatched))
        }
    }

    @Test fun `nothing saved, or progress of another title, starts at 0`() {
        for (mode in ResumeMode.values()) {
            assertEquals(Plan.Play(0), ResumeStart.plan(mode, 7, null))
            assertEquals("never another title's position", Plan.Play(0), ResumeStart.plan(mode, 8, inProgress))
            assertEquals(Plan.Play(0), ResumeStart.plan(mode, 7, progress(7, 0, 6_000_000)))
        }
    }

    @Test fun `Ask does not ask about a few seconds, Always still resumes them`() {
        assertEquals(Plan.Play(0), ResumeStart.plan(ResumeMode.ASK, 7, fewSeconds))
        assertEquals(Plan.Ask(ResumeStart.ASK_MIN_MS), ResumeStart.forPosition(ResumeMode.ASK, ResumeStart.ASK_MIN_MS))
        assertEquals(Plan.Play(4_000), ResumeStart.plan(ResumeMode.AUTO, 7, fewSeconds))
    }

    @Test fun `the completion threshold is unchanged at 95 percent`() {
        assertEquals(false, ResumeStart.isCompleted(5_699_999, 6_000_000))
        assertEquals(true, ResumeStart.isCompleted(5_700_000, 6_000_000))
        assertEquals("unknown duration is never finished", false, ResumeStart.isCompleted(5_700_000, 0))
    }

    // ---- BUG-013: the next season ----

    private fun ep(id: Long, series: Long, season: Int, number: Int) =
        EpisodeEntity(id = id, seriesId = series, seasonNumber = season, episodeNumber = number, name = "E$id", streamUrl = "u$id", remoteId = "r$id")

    @Test fun `a season gap continues into the next existing season - the original required exactly n+1`() {
        val all = listOf(ep(1, 10, 1, 1), ep(2, 10, 2, 1), ep(3, 10, 2, 2), ep(5, 10, 4, 2), ep(4, 10, 4, 1))
        assertEquals(4L, EpisodeQueues.nextSeasonFirst(all, all[2])?.id) // after S2E2: S4E1, the lowest episode
        assertEquals(2L, EpisodeQueues.nextSeasonFirst(all, all[0])?.id)
        assertNull("the final season ends the series", EpisodeQueues.nextSeasonFirst(all, all[3]))
    }

    @Test fun `the next season never comes from another version's series row`() {
        val all = listOf(ep(1, 10, 1, 1), ep(20, 99, 2, 1)) // season 2 exists only in the 4K row
        assertNull(EpisodeQueues.nextSeasonFirst(all, all[0]))
    }
}
