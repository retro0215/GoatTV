package tv.own.owntv.core.player

import tv.own.owntv.core.brand.BrandFeatureManifest
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.BuildConfig
import tv.own.owntv.player.AudioTitleClass
import java.io.File

/**
 * Series audio memory: a language picked in a series is preferred on every later episode (any track order, codec or
 * channel layout), never as commentary or audio description unless that is what was picked, kept when an episode
 * lacks it, and never carried to another series, a movie, Live TV, another profile or another playlist.
 */
@androidx.media3.common.util.UnstableApi
class SeriesAudioMemoryTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun src(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf(File::exists) ?: File("app/src/main/java/tv/own/owntv/$name")).readText()

    private fun gradle(): String = (File("build.gradle.kts").takeIf { it.readTextOrNull()?.contains("buildConfigField") == true } ?: File("app/build.gradle.kts")).readText()

    private fun File.readTextOrNull() = if (exists()) readText() else null

    private fun t(
        index: Int, lang: String?, codec: String? = "aac", ch: Int? = 2, title: String? = null,
        cls: AudioTitleClass = AudioTitleClass.UNKNOWN, def: Boolean? = false, playable: Boolean? = true, sel: Boolean = false,
    ) = SeriesAudioTrack(index, engineId = 100 + index, language = lang, codec = codec, channels = ch, title = title,
        titleClass = cls, isDefault = def, playable = playable, selected = sel)

    private val english = SeriesAudioPref("en", "eng", AudioRole.MAIN, "aac", 2, null, 1L)

    // ---------- matching ----------

    @Test fun `English chosen in a Japanese-default anime is found again whatever the track order`() {
        val episode1 = listOf(t(0, "jpn", def = true, sel = true), t(1, "eng"))
        val episode2 = listOf(t(0, "eng"), t(1, "jpn", def = true, sel = true))
        val pref = SeriesAudioMatch.prefOf(episode1[1], 5L)!!
        assertEquals("en", pref.language)
        assertEquals(101, SeriesAudioMatch.pick(pref, episode1)?.engineId)
        assertEquals("not the same position: the same language", 100, SeriesAudioMatch.pick(pref, episode2)?.engineId)
    }

    @Test fun `a different codec or channel layout never costs the language`() {
        val tracks = listOf(t(0, "jpn", codec = "aac", ch = 2, def = true), t(1, "en", codec = "eac3", ch = 6))
        assertEquals(101, SeriesAudioMatch.pick(english, tracks)?.engineId)
    }

    @Test fun `eng, en and en-US are the same language, the remembered region is preferred`() {
        listOf("eng", "en", "en-US", "EN").forEach { tag ->
            assertEquals(tag, 101, SeriesAudioMatch.pick(english, listOf(t(0, "jpn"), t(1, tag)))?.engineId)
        }
        val gb = english.copy(languageTag = "en-GB")
        assertEquals(102, SeriesAudioMatch.pick(gb, listOf(t(0, "jpn"), t(1, "en-US"), t(2, "en-GB")))?.engineId)
    }

    @Test fun `missing English - nothing changes and the memory is not touched`() {
        assertNull(SeriesAudioMatch.pick(english, listOf(t(0, "jpn", def = true), t(1, "spa"))))
        val session = SeriesAudioSession(enabled = true)
        session.newItem(SeriesAudioScope(1, "7:SERIES:9"), english)
        assertEquals(english, session.preference())
        session.newItem(SeriesAudioScope(1, "7:SERIES:9"), english) // the next episode has English again
        assertTrue(session.mayApply("mpv"))
    }

    @Test fun `dialogue never lands on commentary or audio description, even when listed first`() {
        val tracks = listOf(
            t(0, "eng", title = "Director's commentary", cls = AudioTitleClass.COMMENTARY, def = true),
            t(1, "eng", cls = AudioTitleClass.AUDIO_DESCRIPTION),
            t(2, "jpn"),
            t(3, "eng", cls = AudioTitleClass.OTHER),
        )
        assertEquals(103, SeriesAudioMatch.pick(english, tracks)?.engineId)
        val commentary = english.copy(role = AudioRole.COMMENTARY)
        assertEquals("a commentary pick stays a commentary pick", 100, SeriesAudioMatch.pick(commentary, tracks)?.engineId)
        assertNull("no normal English track: leave it", SeriesAudioMatch.pick(english, tracks.take(3)))
    }

    @Test fun `several English tracks - the remembered layout, then the file default, then the main title`() {
        val tracks = listOf(t(0, "eng", codec = "aac", ch = 2), t(1, "eng", codec = "eac3", ch = 6), t(2, "jpn", def = true))
        assertEquals(101, SeriesAudioMatch.pick(english.copy(codecFamily = "eac3", channels = 6), tracks)?.engineId)
        assertEquals(100, SeriesAudioMatch.pick(english, tracks)?.engineId)
        val twins = listOf(t(0, "eng", codec = "ac3", ch = 6), t(1, "eng", codec = "ac3", ch = 6, def = true))
        assertEquals(101, SeriesAudioMatch.pick(english.copy(codecFamily = null, channels = null), twins)?.engineId)
    }

    @Test fun `missing language metadata - only a title that plainly names the language counts, and only as a fallback`() {
        assertEquals(101, SeriesAudioMatch.pick(english, listOf(t(0, "jpn"), t(1, null, title = "English 5.1")))?.engineId)
        assertNull(SeriesAudioMatch.pick(english, listOf(t(0, "jpn"), t(1, null, title = "Track 2"))))
        assertEquals("a tagged track beats a title guess", 102,
            SeriesAudioMatch.pick(english, listOf(t(0, "jpn"), t(1, "und", title = "English"), t(2, "eng")))?.engineId)
        assertEquals("a native-language title", 101,
            SeriesAudioMatch.pick(english.copy(language = "ja"), listOf(t(0, "eng"), t(1, null, title = "日本語")))?.engineId)
        assertNull("an untagged pick is not remembered (nothing reliable)", SeriesAudioMatch.prefOf(t(0, null, title = "English"), 1L))
        assertNull(SeriesAudioMatch.pick(english, listOf(t(0, "eng", playable = false))))
    }

    @Test fun `Use default language picks what a fresh start would - global language, else default, never commentary`() {
        val tracks = listOf(
            t(0, "jpn", def = true), t(1, "eng", cls = AudioTitleClass.COMMENTARY), t(2, "eng"), t(3, "spa"),
        )
        assertEquals(102, SeriesAudioMatch.defaultTrack("eng", tracks)?.engineId)
        assertEquals("no global preference: the file default", 100, SeriesAudioMatch.defaultTrack("", tracks)?.engineId)
        assertEquals(103, SeriesAudioMatch.defaultTrack("spa", tracks)?.engineId)
    }

    @Test fun `mpv gets every code a file may use`() {
        assertEquals("en,eng", SeriesAudioMatch.mpvLanguageList("en"))
        assertEquals("fr,fra,fre", SeriesAudioMatch.mpvLanguageList("fr"))
        assertEquals("ja,jpn", SeriesAudioMatch.mpvLanguageList("ja"))
    }

    // ---------- the player's session ----------

    @Test fun `no memory for movies or Live TV, and none at all with the brand flag off`() {
        val s = SeriesAudioSession(enabled = true)
        s.newItem(null, english)
        assertNull(s.preference())
        assertEquals("a movie after a series is back on the global language", "spa", s.mpvLanguage("spa"))
        assertEquals("spa", s.exoLanguage("spa"))
        val off = SeriesAudioSession(enabled = false)
        off.newItem(SeriesAudioScope(1, "7:SERIES:9"), english)
        assertNull(off.preference())
        assertNull(off.scope())
    }

    @Test fun `applied once per engine start, never after the customer picked, again after an ExoPlayer restart`() {
        val s = SeriesAudioSession(enabled = true)
        s.newItem(SeriesAudioScope(1, "7:SERIES:9"), english)
        assertEquals("en,eng", s.mpvLanguage("spa"))
        assertTrue(s.mayApply("exo")); s.markApplied("exo")
        assertFalse(s.mayApply("exo"))
        s.engineStarted("exo")
        assertTrue("a fresh ExoPlayer start drops its overrides", s.mayApply("exo"))
        assertEquals(SeriesAudioScope(1, "7:SERIES:9"), s.customerPicked(english.copy(language = "ja")))
        assertFalse(s.mayApply("mpv"))
        assertEquals("ja", s.preference()?.language)
    }

    @Test fun `a pick with no language keeps the previous memory and stores nothing`() {
        val s = SeriesAudioSession(enabled = true)
        s.newItem(SeriesAudioScope(1, "7:SERIES:9"), english)
        assertNull(s.customerPicked(null))
        assertEquals(english, s.preference())
    }

    @Test fun `rapid episode switching - a late read for a previous episode is ignored`() {
        val s = SeriesAudioSession(enabled = true)
        val first = s.newItem(SeriesAudioScope(1, "7:SERIES:9"), null)
        s.newItem(SeriesAudioScope(1, "7:SERIES:10"), null)
        assertFalse(s.preferenceLoaded(first, english))
        assertNull(s.preference())
        assertTrue(s.preferenceLoaded(s.generation(), english))
    }

    @Test fun `profile switching during the read - the new profile's item never receives it`() {
        val s = SeriesAudioSession(enabled = true)
        val parent = s.newItem(SeriesAudioScope(1, "7:SERIES:9"), null)
        s.newItem(SeriesAudioScope(2, "7:SERIES:9"), null) // the Kids profile starts the same series
        assertFalse(s.preferenceLoaded(parent, english))
        assertNull(s.preference())
    }

    @Test fun `Use default language forgets it for this item - global language from then on, nothing recreates it`() {
        val s = SeriesAudioSession(enabled = true)
        s.newItem(SeriesAudioScope(1, "7:SERIES:9"), english)
        assertEquals(SeriesAudioScope(1, "7:SERIES:9"), s.forget())
        assertEquals("spa", s.mpvLanguage("spa"))
        assertFalse(s.mayApply("mpv"))
        assertFalse("an automatic read cannot bring it back", s.preferenceLoaded(s.generation(), english))
    }

    // ---------- bound ----------

    @Test fun `the store keeps 1,000 series and drops the least recently chosen first, deterministically`() {
        val entries = (0 until 1_000).associate { "sa:1|7:SERIES:$it" to english.copy(updatedAt = (it % 500).toLong()) }
        val evict = SeriesAudioTable.evictions(entries, "sa:1|7:SERIES:new")
        assertEquals(listOf("sa:1|7:SERIES:0"), evict)
        assertEquals("replacing an existing series evicts nothing", emptyList<String>(), SeriesAudioTable.evictions(entries, "sa:1|7:SERIES:3"))
        assertEquals(1L, SeriesAudioTable.profileOf("sa:1|7:SERIES:3"))
        assertEquals(7L, SeriesAudioTable.sourceOf("sa:1|7:SERIES:3"))
        assertEquals("7:SERIES:3", SeriesAudioTable.seriesKeyOf("sa:1|7:SERIES:3"))
        assertEquals(SeriesAudioScope(4, "7:SERIES:abc"), SeriesAudioScope.of(4, 7, "abc"))
        assertNull("no stable identity, nothing remembered", SeriesAudioScope.of(4, 7, null))
    }

    // ---------- the store, on a real DataStore file ----------

    /**
     * DataStore's JVM file storage cannot rename its temp file over an existing one on Windows (the build host), so the
     * store runs on an in-memory DataStore here; [disk] stands for the file, and a "restart" is a new store over it.
     */
    private class MemoryDataStore(private val disk: MutableMap<String, Preferences>, private val name: String) : DataStore<Preferences> {
        private val state = MutableStateFlow(disk[name] ?: emptyPreferences())
        private val lock = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = lock.withLock {
            transform(state.value).toPreferences().also { state.value = it; disk[name] = it }
        }
    }

    private val disk = HashMap<String, Preferences>()

    private fun <T> withStore(file: File, block: suspend (SeriesAudioPrefsStore) -> T): T = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ds = MemoryDataStore(disk, file.name)
        val store = SeriesAudioPrefsStore(ds, scope = scope)
        try {
            withTimeout(10_000) { store.entries.filterNotNull().first() }
            block(store)
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
        }
    }

    private suspend fun SeriesAudioPrefsStore.settled(n: Int) = withTimeout(10_000) { entries.filterNotNull().first { it.size == n } }

    @Test fun `remembered across an app or device restart, per profile, playlist and series`() {
        val file = File(tmp.root, "series_audio.preferences_pb")
        val a = SeriesAudioScope(1, "7:SERIES:9")
        withStore(file) { it.remember(a, english); it.settled(1) }
        withStore(file) { store ->
            assertEquals("en", store.peek(a)?.language)
            assertNull("another profile", store.peek(SeriesAudioScope(2, "7:SERIES:9")))
            assertNull("the same series in another playlist", store.peek(SeriesAudioScope(1, "8:SERIES:9")))
            assertNull("another series", store.peek(SeriesAudioScope(1, "7:SERIES:10")))
        }
    }

    @Test fun `forget one series, delete a profile, delete a playlist, clear everything`() {
        withStore(File(tmp.root, "s.preferences_pb")) { store ->
            val p1s7 = SeriesAudioScope(1, "7:SERIES:9")
            val p1s7b = SeriesAudioScope(1, "7:SERIES:10")
            val p2s7 = SeriesAudioScope(2, "7:SERIES:9")
            val p1s8 = SeriesAudioScope(1, "8:SERIES:9")
            listOf(p1s7, p1s7b, p2s7, p1s8).forEach { store.remember(it, english) }
            store.settled(4)
            assertEquals(4, store.count.first())
            store.forget(p1s7); store.settled(3)
            assertNull(store.peek(p1s7)); assertNotNull("other series untouched", store.peek(p1s7b)); assertNotNull("other profile untouched", store.peek(p2s7))
            store.removeProfile(2); store.settled(2)
            assertNull(store.peek(p2s7))
            store.removePlaylist(8); store.settled(1)
            assertNull(store.peek(p1s8)); assertNotNull(store.peek(p1s7b))
            store.clearAll(); store.settled(0)
            assertEquals(0, store.count.first())
        }
    }

    @Test fun `backup carries only the chosen profiles' entries on the playlists in the backup, and restores them`() {
        val exported = withStore(File(tmp.root, "b.preferences_pb")) { store ->
            store.remember(SeriesAudioScope(1, "7:SERIES:9"), english)
            store.remember(SeriesAudioScope(2, "7:SERIES:9"), english)
            store.remember(SeriesAudioScope(1, "8:SERIES:9"), english)
            store.settled(3)
            store.export(profileIds = setOf(1), sourceIds = setOf(7))
        }
        assertEquals(1, exported.length())
        assertEquals("7:SERIES:9", exported.getJSONObject(0).getString("k"))
        withStore(File(tmp.root, "r.preferences_pb")) { store ->
            val pref = SeriesAudioPref.fromJson(exported.getJSONObject(0).getString("v"))!!
            store.import(listOf(SeriesAudioScope(5, "11:SERIES:9") to pref)) // remapped profile and playlist
            store.settled(1)
            assertEquals("en", store.peek(SeriesAudioScope(5, "11:SERIES:9"))?.language)
        }
    }

    // ---------- wiring ----------

    @Test fun `brand flag - on for all four brands, and this build has it on`() {
        // Central brand configuration (BP2): a shared feature, on for all four brands, generated into BuildConfig.
        BrandFeatureManifest.assertSharedOn("SERIES_AUDIO_MEMORY")
        BrandFeatureManifest.assertNotHandWritten("SERIES_AUDIO_MEMORY")
        assertTrue(BuildConfig.SERIES_AUDIO_MEMORY)
        // BP1: the carry and the guard it works with are shared by all four brands too.
        BrandFeatureManifest.assertSharedOn("VOD_AUDIO_SELECTION_CARRY", "VOD_MAIN_AUDIO_GUARD")
    }

    @Test fun `wiring - set before the stream opens, chosen before the commentary guard, saved only from the menu`() {
        val p = src("player/OwnTVPlayer.kt")
        assertTrue(p.contains("setPropertyString(\"alang\", seriesAudioSession.mpvLanguage(prefAudioLang))"))
        assertTrue(p.contains("if (aidReset || seriesAudioSession.preference() != null) setPropertyString(\"aid\", \"auto\")"))
        assertTrue(p.contains("seriesAudioSession.exoLanguage(prefAudioLang)"))
        val mpv = p.substringAfter("private fun recordMpvAudioDiagnostics()").substringBefore("private fun guardMainAudio(")
        assertTrue(mpv.indexOf("applySeriesAudio(\"mpv\"") in 0 until mpv.indexOf("guardMainAudio(\"mpv\""))
        val exo = p.substringAfter("override fun onAudioCandidates(").substringBefore("override fun onAudioCarry(")
        assertTrue(exo.indexOf("applySeriesAudio(\"exo\"") in 0 until exo.indexOf("guardMainAudio(\"exo\""))
        assertEquals("only the menu pick stores", 1, Regex("rememberSeriesAudioPick\\(").findAll(p).count() - 1)
        assertTrue(p.contains("if (!isLiveContent) rememberSeriesAudioPick(mpvId)"))
        assertTrue(p.contains("if (resetRetries) startSeriesAudio(if (isLive) null else meta.audioScope)"))
        assertTrue("retries keep the scope", p.contains("currentRewindStartMs, currentAudioScope)"))
        val vm = src("features/series/SeriesViewModel.kt")
        assertTrue(vm.contains("audioScope = tv.own.owntv.core.player.SeriesAudioScope.of(pid, show.sourceId, show.remoteId)"))
        assertTrue(src("features/profiles/ProfilesViewModel.kt").contains("seriesAudio?.removeProfile(profile.id)"))
        assertTrue(src("core/repository/SourceRepository.kt").contains("seriesAudio?.removePlaylist(source.id)"))
        val backup = src("core/backup/BackupManager.kt")
        assertTrue(backup.contains("put(\"seriesAudio\", store.export(ticked, linkedSourceIds))"))
        assertTrue(backup.contains("root.optJSONArray(\"seriesAudio\")"))
        val engine = src("player/PlaybackEngine.kt")
        assertTrue("other engines keep an unchanged menu", engine.contains("fun seriesAudioUi(): tv.own.owntv.core.player.SeriesAudioUi = tv.own.owntv.core.player.SeriesAudioUi()"))
        val hud = src("player/PlayerHud.kt")
        assertTrue(hud.contains("onUseDefaultLanguage = if (seriesAudio.hasPreference)"))
        val settings = src("features/settings/VideoPlayerSettingsScreen.kt")
        assertTrue(settings.contains("Dialog.RESET_SERIES_AUDIO -> ConfirmResetDialog("))
        assertTrue(settings.contains("pluralStringResource(R.plurals.settings_reset_player_choices_count, savedSeriesAudio, savedSeriesAudio)"))
    }
}
