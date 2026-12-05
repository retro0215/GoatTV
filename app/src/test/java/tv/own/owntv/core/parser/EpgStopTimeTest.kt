package tv.own.owntv.core.parser

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * EPG-001: programmes without a stop time were all dropped. BEHAVIOURAL: the stop-time policy on its own and through the
 * real streaming parser, with synthetic XMLTV (ids *.example, no provider). One measurement prints the recovered rows and
 * the parse time for identical feeds with and without stop times.
 */
class EpgStopTimeTest {

    private val h = 3_600_000L
    private val t0 = 1_800_000_000_000L

    private fun st() = XmltvStopTimes()

    private data class P(val ch: String, val start: Long, val stop: Long, val title: String = "")

    /** Feeds [listing] in order and ends the feed; returns every programme stored, by channel and start. */
    private fun run(vararg listing: P, s: XmltvStopTimes = st()): List<P> {
        val out = ArrayList<XmltvStopTimes.Programme>()
        for (p in listing) out += s.accept(p.ch, p.start, p.stop, p.title, null)
        out += s.finish()
        return out.map { P(it.channelId, it.startMs, it.stopMs, it.title) }.sortedWith(compareBy({ it.ch.lowercase() }, { it.start }))
    }

    private fun at(hhmm: Int) = t0 + (hhmm / 100) * h + (hhmm % 100) * 60_000L
    private fun open(ch: String, hhmm: Int, title: String = "$hhmm") = P(ch, at(hhmm), 0, title)

    @Test fun `a valid stop passes through at once, unchanged`() {
        val r = st().accept("news.example", t0, t0 + h, "A", null)
        assertEquals(listOf(XmltvStopTimes.Programme("news.example", t0, t0 + h, "A", null)), r)
    }

    @Test fun `in order - each ends at the next start on the SAME channel, never another channel's`() {
        val r = run(open("news.example", 800), open("sport.example", 810), open("news.example", 900), open("news.example", 1000), open("sport.example", 1100))
        assertEquals(
            listOf(P("news.example", at(800), at(900), "800"), P("news.example", at(900), at(1000), "900"), P("sport.example", at(810), at(1100), "810")),
            r,
        )
    }

    @Test fun `08 00, 10 00, 09 00 - 08 00 ends at 09 00, no overlap`() {
        val r = run(open("news.example", 800), open("news.example", 1000), open("news.example", 900))
        assertEquals(listOf(P("news.example", at(800), at(900), "800"), P("news.example", at(900), at(1000), "900")), r)
    }

    @Test fun `10 00, 08 00, 09 00 - the earlier ones end at the nearest later start`() {
        val r = run(open("news.example", 1000), open("news.example", 800), open("news.example", 900))
        assertEquals(listOf(P("news.example", at(800), at(900), "800"), P("news.example", at(900), at(1000), "900")), r)
    }

    @Test fun `mixed explicit and missing stops - an explicit programme's start ends the open one, explicit ones unchanged`() {
        val r = run(
            open("news.example", 1000), open("news.example", 800), P("news.example", at(900), at(930), "explicit"),
            P("news.example", at(1100), at(1200), "explicit2"), open("news.example", 1300),
        )
        assertEquals(
            listOf(
                P("news.example", at(800), at(900), "800"), P("news.example", at(900), at(930), "explicit"),
                P("news.example", at(1000), at(1100), "1000"), P("news.example", at(1100), at(1200), "explicit2"),
            ),
            r,
        )
    }

    @Test fun `no overlaps between inferred programmes when listings are out of order within the window`() {
        val starts = listOf(800, 830, 900, 1000, 1030, 1100, 1200, 1300, 1330)
        for (seed in 0 until 60) {
            // Neighbouring listings swapped at random: a programme and its successor are then at most WINDOW (3)
            // listings apart, which is what the window covers.
            val rnd = java.util.Random(seed.toLong())
            val shuffled = starts.chunked(2).flatMap { it.shuffled(rnd) }
            val r = run(*shuffled.map { open("news.example", it) }.toTypedArray())
            assertEquals("seed $seed $shuffled", starts.zipWithNext(), r.map { (it.start to it.stop) }.map { (s, e) -> starts.first { at(it) == s } to starts.first { at(it) == e } })
        }
    }

    @Test fun `the documented limit - a listing displaced beyond the window ends at the nearest start known by then`() {
        // 10:30 arrives six listings after 10:00; with bounded memory 10:00 has already been ended at 11:00.
        val r = run(*listOf(1000, 800, 1100, 830, 900, 1200, 1030).map { open("news.example", it) }.toTypedArray())
        assertEquals(at(1100), r.first { it.start == at(1000) }.stop)
        assertTrue("every programme still ends after it starts", r.all { it.stop > it.start })
    }

    @Test fun `within the window the stored result is the same as for the sorted feed`() {
        val sorted = run(*listOf(800, 900, 1000, 1100, 1200, 1300).map { open("news.example", it) }.toTypedArray())
        val nearlySorted = run(*listOf(900, 800, 1000, 1200, 1100, 1300).map { open("news.example", it) }.toTypedArray())
        assertEquals(sorted.map { it.start to it.stop }, nearlySorted.map { it.start to it.stop })
    }

    @Test fun `duplicate starts with different details - the first open one is kept, an explicit one wins`() {
        val r = run(open("news.example", 800, "first"), open("news.example", 800, "second"), open("news.example", 900))
        assertEquals(listOf(P("news.example", at(800), at(900), "first")), r)
        val e = run(open("news.example", 800, "open"), P("news.example", at(800), at(845), "explicit"), open("news.example", 900))
        assertEquals(listOf(P("news.example", at(800), at(845), "explicit")), e)
        val e2 = run(P("news.example", at(800), at(845), "explicit"), open("news.example", 800, "open"), open("news.example", 900))
        assertEquals(listOf(P("news.example", at(800), at(845), "explicit")), e2)
    }

    @Test fun `channel ids differing only in case or spaces are one channel - different ids never share`() {
        val r = run(open("News.Example", 800), open(" news.example ", 900), open("news.example", 1000), open("news2.example", 830), open("news2.example", 930))
        assertEquals(at(900), r.first { it.start == at(800) }.stop)
        assertEquals(at(1000), r.first { it.start == at(900) && it.ch.trim().lowercase() == "news.example" }.stop)
        assertEquals(at(930), r.first { it.ch == "news2.example" }.stop)
    }

    @Test fun `the last programme of a channel has no reliable end - dropped, never an invented duration`() {
        val s = st()
        val r = run(open("news.example", 800), open("news.example", 900), s = s)
        assertEquals(listOf(P("news.example", at(800), at(900), "800")), r)
        assertEquals(1, s.inferred)
        assertEquals(1, s.dropped)
    }

    @Test fun `invalid starts, reversed ranges and over-long gaps`() {
        val s = st()
        assertTrue("no start: dropped as before", s.accept("news.example", 0, t0 + h, "X", null).isEmpty())
        val r = run(open("news.example", 800), P("news.example", at(900), at(800) - 10, "reversed"), open("news.example", 2200), s = s)
        // The reversed stop is treated as missing: it still ends 08:00, but its own next start is 13 h away (dropped),
        // and 22:00 is the last programme (dropped).
        assertEquals(listOf(P("news.example", at(800), at(900), "800")), r)
    }

    @Test fun `memory is bounded - at most WINDOW held per channel whatever the feed size`() {
        val s = st()
        var maxHeld = 0
        repeat(10_000) { i ->
            s.accept("ch${i % 50}.example", t0 + (i / 50) * h / 4, 0, "P$i", null)
            maxHeld = maxOf(maxHeld, s.heldNow)
        }
        assertTrue("held $maxHeld", maxHeld <= 50 * XmltvStopTimes.WINDOW)
        val tail = s.finish()
        assertEquals(10_000 - 50, s.inferred)
        assertTrue(tail.size <= 50 * XmltvStopTimes.WINDOW)
    }

    // ---- through the real parser ----

    private fun feed(channels: Int, perChannel: Int, withStop: Boolean, interleaved: Boolean = true): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv>\n")
        for (c in 0 until channels) append("<channel id=\"ch$c.example\"><display-name>Channel $c</display-name></channel>\n")
        val order = if (interleaved) (0 until perChannel).flatMap { p -> (0 until channels).map { c -> c to p } }
        else (0 until channels).flatMap { c -> (0 until perChannel).map { p -> c to p } }
        for ((c, p) in order) {
            val start = xmltv(t0 + p * 30 * 60_000L)
            val stop = if (withStop) " stop=\"${xmltv(t0 + (p + 1) * 30 * 60_000L)}\"" else ""
            append("<programme channel=\"ch$c.example\" start=\"$start\"$stop><title>Show $c-$p</title><desc>Synthetic description $p</desc></programme>\n")
        }
        append("</tv>\n")
    }

    private fun xmltv(ms: Long): String {
        val f = java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        return f.format(java.util.Date(ms)) + " +0000"
    }

    private data class Row(val channel: String, val start: Long, val stop: Long)

    private fun parse(xml: String, filter: Set<String>? = null): List<Row> = runBlocking {
        val rows = ArrayList<Row>()
        XmltvParser.parse(ByteArrayInputStream(xml.toByteArray()), { _, _, _ -> }, { ch, s, e, _, _ -> rows += Row(ch, s, e) }, filter)
        rows
    }

    @Test fun `a feed without stop times now fills the guide - all but each channel's last programme (was none)`() {
        val rows = parse(feed(channels = 3, perChannel = 5, withStop = false))
        assertEquals(3 * 4, rows.size)
        rows.forEach { assertEquals("ends at that channel's next start", 30 * 60_000L, it.stop - it.start) }
        assertEquals(setOf("ch0.example", "ch1.example", "ch2.example"), rows.map { it.channel }.toSet())
        val withStops = parse(feed(3, 5, withStop = true))
        assertEquals("explicit stops unchanged", 15, withStops.size)
        assertEquals("channel filter still applies", 4, parse(feed(3, 5, withStop = false), filter = setOf("ch1.example")).size)
    }

    @Test fun `through the parser - out-of-order listings per channel end at the nearest later start`() {
        val xml = buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<tv>\n")
            for ((ch, hhmm) in listOf("a.example" to 800, "b.example" to 800, "a.example" to 1000, "b.example" to 900, "a.example" to 900, "b.example" to 1000)) {
                append("<programme channel=\"$ch\" start=\"${xmltv(at(hhmm))}\"><title>T</title></programme>\n")
            }
            append("</tv>\n")
        }
        val rows = parse(xml).sortedWith(compareBy({ it.channel }, { it.start }))
        assertEquals(
            listOf(Row("a.example", at(800), at(900)), Row("a.example", at(900), at(1000)), Row("b.example", at(800), at(900)), Row("b.example", at(900), at(1000))),
            rows,
        )
    }

    @Test fun `measurement - identical synthetic feeds, rows recovered and parse time`() {
        val channels = 300
        val per = 200
        val noStop = feed(channels, per, withStop = false)
        val withStop = feed(channels, per, withStop = true)
        parse(withStop.take(10_000) + "</tv>") // warm-up
        val t1 = System.nanoTime(); val a = parse(withStop); val withMs = (System.nanoTime() - t1) / 1_000_000
        val t2 = System.nanoTime(); val b = parse(noStop); val noMs = (System.nanoTime() - t2) / 1_000_000
        println("EPG-001 MEASURE programmes=${channels * per} withStop rows=${a.size} ms=$withMs | withoutStop rows=${b.size} " +
            "(before the fix: 0) ms=$noMs | held at most ${channels * XmltvStopTimes.WINDOW} open programmes")
        assertEquals(channels * per, a.size)
        assertEquals(channels * (per - 1), b.size)
    }
}
