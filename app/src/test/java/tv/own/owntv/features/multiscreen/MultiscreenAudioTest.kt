package tv.own.owntv.features.multiscreen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** WP-C (MULTISCREEN-FAILED-AUDIO-FOCUS-001): a failed focused tile hands the sound to a playing tile. */
class MultiscreenAudioTest {
    private val order = listOf(1L, 2L, 3L, 4L)
    private val all = order.toSet()

    private fun pick(focused: Long?, failed: Set<Long> = emptySet(), parked: Set<Long> = emptySet(), muted: Set<Long> = emptySet(), started: Set<Long> = all) =
        MultiscreenAudio.audibleTile(focused, order, failed, parked, muted, started)

    @Test fun `a healthy focused tile keeps the sound`() = assertEquals(2L, pick(2L, failed = setOf(3L)))

    @Test fun `a failed focused tile hands it to the first playing tile in screen order`() =
        assertEquals(1L, pick(2L, failed = setOf(2L)))

    @Test fun `never to another failed, parked, muted or not-started tile`() =
        assertEquals(4L, pick(1L, failed = setOf(1L, 2L), muted = setOf(3L)))

    @Test fun `parked tiles behind fullscreen never take it`() =
        assertEquals(1L, pick(1L, failed = setOf(1L), parked = setOf(2L, 3L, 4L)))

    @Test fun `with nothing else playing the focused tile keeps the (silent) focus`() =
        assertEquals(3L, pick(3L, failed = all))

    @Test fun `no focus, no sound`() = assertNull(pick(null))

    @Test fun `tiles not yet started are skipped`() = assertEquals(4L, pick(1L, failed = setOf(1L), started = setOf(1L, 4L)))
}
