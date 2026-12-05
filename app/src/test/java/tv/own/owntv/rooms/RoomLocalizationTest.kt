package tv.own.owntv.rooms

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.text.format.DateFormat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import tv.own.owntv.features.rooms.RoomTimes
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory

/**
 * ROOMS-007: Rooms and pairing text comes from string resources, translated into every supported language, and opening
 * times follow the app's language and the device's 12/24-hour clock and time zone. The time tests are BEHAVIOURAL on
 * the real formatting code; only Android's pattern lookup is faked (unit tests have no Android ICU), with patterns
 * CLDR defines for those skeletons. The resource tests read the XML; Compose layout is on the device checklist.
 */
class RoomLocalizationTest {

    // ---- dates and times ----

    private val startsAt = 1_796_410_800_000L // 2026-12-04 19:00 UTC, a Friday
    private val zoneBefore = TimeZone.getDefault()
    private val context = mockk<Context>()
    private val asked = mutableListOf<String>()

    /** The pattern Android returns for each (language, skeleton) these tests use. */
    private val patterns = mapOf(
        ("en" to "EEEhm") to "EEE h:mm a",
        ("en" to "EEEHm") to "EEE HH:mm",
        ("en" to "EEEMMMdhm") to "EEE, MMM d, h:mm a",
        ("de" to "EEEHm") to "EEE, HH:mm",
        ("de" to "EEEMMMdHm") to "EEE, d. MMM, HH:mm",
        ("ja" to "EEEMMMdHm") to "M月d日(EEE) H:mm",
    )

    @Before fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        mockkStatic(DateFormat::class)
        every { DateFormat.getBestDateTimePattern(any(), any()) } answers {
            val skeleton = secondArg<String>().also { asked += it }
            patterns.getValue(firstArg<Locale>().language to skeleton)
        }
    }

    @After fun tearDown() {
        unmockkStatic(DateFormat::class)
        TimeZone.setDefault(zoneBefore)
    }

    private fun device(locale: Locale, is24Hour: Boolean) {
        val locales = mockk<LocaleList> { every { get(0) } returns locale }
        val config = mockk<Configuration> { every { getLocales() } returns locales }
        every { context.resources } returns mockk { every { configuration } returns config }
        every { DateFormat.is24HourFormat(context) } returns is24Hour
        every { DateFormat.getTimeFormat(context) } answers { SimpleDateFormat(if (is24Hour) "HH:mm" else "h:mm a", locale) }
    }

    @Test fun `the device's clock decides between 12 and 24 hours, in the same language`() {
        device(Locale.US, is24Hour = false)
        assertEquals("Fri 7:00 PM", plain(RoomTimes.listStart(context, startsAt)))
        assertEquals("7:00 PM", plain(RoomTimes.opensAt(context, startsAt)))
        device(Locale.US, is24Hour = true)
        assertEquals("Fri 19:00", plain(RoomTimes.listStart(context, startsAt)))
        assertEquals("19:00", plain(RoomTimes.opensAt(context, startsAt)))
        assertEquals(listOf("EEEhm", "EEEHm"), asked)
    }

    @Test fun `the app's language decides the words and their order`() {
        device(Locale.US, is24Hour = false)
        assertEquals("Fri, Dec 4, 7:00 PM", plain(RoomTimes.fullStart(context, startsAt)))
        device(Locale.GERMANY, is24Hour = true)
        val german = plain(RoomTimes.fullStart(context, startsAt))
        assertTrue(german, german.startsWith("Fr") && german.contains("4. Dez") && german.endsWith("19:00"))
        device(Locale.JAPAN, is24Hour = true)
        assertEquals("12月4日(金) 19:00", plain(RoomTimes.fullStart(context, startsAt)))
        verify { DateFormat.getBestDateTimePattern(Locale.GERMANY, "EEEMMMdHm") }
    }

    @Test fun `the same instant is shown in the device's time zone, and its day follows`() {
        device(Locale.US, is24Hour = true)
        assertEquals("Fri 19:00", plain(RoomTimes.listStart(context, startsAt)))
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
        assertEquals("Fri 14:00", plain(RoomTimes.listStart(context, startsAt)))
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
        assertEquals("Sat 04:00", plain(RoomTimes.listStart(context, startsAt)))
        assertEquals("04:00", plain(RoomTimes.opensAt(context, startsAt)))
    }

    @Test fun `timestamps sent to the server do not depend on the language or time zone`() {
        val localeBefore = Locale.getDefault()
        try {
            for (tag in listOf("en-US", "ar-EG", "th-TH-u-ca-buddhist", "hi-IN")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
                assertEquals(tag, "2026-12-04T19:00:00.000Z", formatCreatedAt(startsAt))
                assertEquals(tag, startsAt, parseTimestamp("2026-12-04T19:00:00Z"))
            }
        } finally {
            Locale.setDefault(localeBefore)
        }
    }

    /** Newer JDKs put a narrow no-break space before AM/PM. */
    private fun plain(s: String) = s.replace(' ', ' ').replace(' ', ' ')

    // ---- resources ----

    private val main = File("src/main").takeIf(File::exists) ?: File("app/src/main")
    private fun screen(path: String) = File(main, "java/tv/own/owntv/features/$path").readText()
    private val screens by lazy {
        listOf("rooms/SocialRoomsScreen.kt", "rooms/RoomExperienceScreen.kt", "pairing/ConnectPhoneScreen.kt").associateWith(::screen)
    }

    private fun strings(dir: String): Map<String, String> = File(main, "res/$dir").listFiles()!!
        .filter { it.name.startsWith("strings") || it.name == "donottranslate.xml" }
        .flatMap { file ->
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("string")
            (0 until nodes.length).map { nodes.item(it) as Element }.map { it.getAttribute("name") to it.textContent }
        }.toMap()

    private val english by lazy { strings("values") }
    private val locales = listOf(
        "ar", "bn", "cs", "da", "de", "es", "es-rUS", "fr", "hi", "it", "ja", "ko", "ml", "nb", "nl", "pl", "pt", "pt-rPT",
        "ru", "sv", "tr", "zh-rCN", "zh-rTW",
    )

    private val used by lazy {
        screens.values.flatMap { Regex("""R\.string\.(\w+)""").findAll(it).map { m -> m.groupValues[1] } }.toSet()
    }

    private fun placeholders(s: String) = Regex("""%\d+\$0?\d*[a-z]""").findAll(s).map { it.value }.toList().sorted()

    @Test fun `no Rooms or pairing screen shows literal text or a fixed-locale time`() {
        val shown = Regex("""(?:Text\(\s*(?:text\s*=\s*)?|label\s*=\s*|contentDescription\s*=\s*|noticeMessage\s*=\s*)"""")
        for ((name, code) in screens) {
            assertEquals(name, emptyList<String>(), shown.findAll(code).map { it.value }.toList())
            assertFalse(name, code.contains("SimpleDateFormat") || code.contains("Locale.US") || code.contains("String.format"))
        }
        assertFalse("raw technical errors stay in the log", screens.getValue("pairing/ConnectPhoneScreen.kt").contains("Text(state.message"))
    }

    @Test fun `every string the screens use exists, and is translated in all 23 languages with its placeholders`() {
        assertEquals(23, locales.size)
        assertTrue("found ${used.size}", used.size >= 40)
        val needed = used - "pairing_address" + "common_nav_social_rooms" // and the sidebar label
        for (locale in locales) {
            val translated = strings("values-$locale")
            for (key in needed) {
                val text = translated[key]
                assertTrue("$locale: $key", !text.isNullOrBlank())
                assertEquals("$locale: $key", placeholders(english.getValue(key)), placeholders(text!!))
                assertEquals("$locale: $key line breaks", english.getValue(key).split("\\n").size, text.split("\\n").size)
            }
        }
    }

    @Test fun `the pairing address shown is the page the QR code opens, and the same in every language`() {
        val info = TvPairingInfo(id = "x", pairingCode = "123456", qrToken = "t", expiresAtMs = 0L, status = PairingStatus.ACTIVE)
        assertEquals("https://${english.getValue("pairing_address")}?token=t", info.qrUrl())
        for (locale in locales) assertFalse(locale, "pairing_address" in strings("values-$locale"))
    }

    @Test fun `right-to-left - the arrow follows the reading direction and the code and countdown keep their order`() {
        assertTrue(english.getValue("room_select").endsWith("→"))
        assertTrue(strings("values-ar").getValue("room_select").endsWith("←"))
        assertTrue(
            "\"123 456\" must not become \"456 123\"",
            screens.getValue("pairing/ConnectPhoneScreen.kt").contains("displayMedium.copy(textDirection = TextDirection.Ltr)"),
        )
        for (locale in locales) {
            assertTrue(locale, strings("values-$locale").getValue("pairing_code_expires").contains("%1\$02d:%2\$02d"))
        }
    }

    @Test fun `the database repair text has the same two paragraphs in English and every language`() {
        for (dir in listOf("values") + locales.map { "values-$it" }) {
            val text = strings(dir).getValue("recovery_damaged_body")
            assertEquals(dir, 2, text.split("\\n\\n").size)
            assertFalse("$dir: Android collapses a raw line break to a space", text.contains('\n'))
        }
        assertEquals(
            "Part of the database file is damaged, which can happen after a power cut. Nothing has been deleted.\\n\\n" +
                "Repair copies your profiles, playlists, favorites, history and settings into a new database. The TV guide " +
                "and some cached information are downloaded again if needed. This can take a few minutes.",
            english.getValue("recovery_damaged_body"),
        )
    }
}
