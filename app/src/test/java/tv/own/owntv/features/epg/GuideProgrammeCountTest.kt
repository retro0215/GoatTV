package tv.own.owntv.features.epg

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Phase 10O: the Guide's programme count is observed only while no bulk guide write runs ([guideProgrammeCount]).
 * [Room] stands in for Room's observed query: it runs the COUNT once when collected and again after every committed
 * batch ([commit]), as long as it is collected.
 */
class GuideProgrammeCountTest {

    private val scope = TestScope(StandardTestDispatcher())

    private inner class Room {
        private val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 64)
        var rows = 0
        var counts = 0
        var observers = 0
        fun commit(n: Int = 100) { rows += n; invalidations.tryEmit(Unit); scope.runCurrent() }
        fun countForSource(@Suppress("UNUSED_PARAMETER") id: Long): Flow<Int> = flow {
            observers++
            try {
                counts++; emit(rows)
                invalidations.collect { counts++; emit(rows) }
            } finally { observers-- }
        }
    }

    private val room = Room()
    private val idle = MutableStateFlow(true)
    private val ids = MutableStateFlow(listOf(-1L))
    private val seen = mutableListOf<Int>()

    private fun observe() {
        scope.launch { guideProgrammeCount(ids, idle, room::countForSource).collect { seen += it } }
        scope.runCurrent()
    }

    @Test fun `no count runs while the guide is pruned and imported, one runs when it ends`() {
        observe()
        assertEquals(listOf(0), seen)
        idle.value = false; scope.runCurrent()
        val before = room.counts
        repeat(50) { room.commit() }
        assertEquals("nothing observed during the writes", 0, room.observers)
        assertEquals("no COUNT after any of the 50 batches", before, room.counts)
        idle.value = true; scope.runCurrent()
        assertEquals("counted once at the end", before + 1, room.counts)
        assertEquals(listOf(0, 5_000), seen)
    }

    @Test fun `the count still follows changes while no bulk write runs`() {
        observe()
        room.commit(); room.commit()
        assertEquals(listOf(0, 100, 200), seen)
        assertEquals(1, room.observers)
    }

    @Test fun `a write that starts stops the observation at once`() {
        observe()
        assertEquals(1, room.observers)
        idle.value = false; scope.runCurrent()
        assertEquals(0, room.observers)
    }

    @Test fun `no guide ids count as zero without any query`() {
        ids.value = emptyList()
        observe()
        assertEquals(listOf(0), seen)
        assertEquals(0, room.counts)
    }

    @Test fun `wiring - the Guide and the playlist row observe the count only while guide writes are idle (source check)`() {
        fun read(path: String) = listOf("src/main/java/tv/own/owntv/$path", "app/src/main/java/tv/own/owntv/$path").map(::File).first { it.exists() }.readText()
        val guide = read("features/epg/EpgViewModel.kt")
        assertEquals(1, Regex("""guideProgrammeCount\(\s*ids = epgSourceStore\.sources[^)]*writesIdle = epgRepository\.guideWritesIdle,\s*count = epgDao::countForSource,""").findAll(guide).count())
        assertEquals("the Guide counts nowhere else", 1, Regex("""countForSource\b""").findAll(guide).count())
        val settings = read("features/settings/SettingsViewModel.kt")
        val epgCount = settings.substringAfter("fun epgCount(sourceId: Long)").substringBefore("\n\n")
        assertEquals(epgCount, true, epgCount.contains("epgRepository.guideWritesIdle.flatMapLatest { idle ->") &&
            epgCount.contains("if (idle) epgDao.countForSource(sourceId).throttleLatest() else kotlinx.coroutines.flow.emptyFlow()"))
        assertEquals("the row counts nowhere else", 1, Regex("""countForSource\b""").findAll(settings).count())
    }

    @Test fun `several guides are summed`() {
        ids.value = listOf(-1L, -2L)
        room.rows = 7
        observe()
        assertEquals(listOf(14), seen)
    }
}
