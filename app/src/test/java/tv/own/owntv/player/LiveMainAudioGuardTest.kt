package tv.own.owntv.player

import tv.own.owntv.core.brand.BrandFeatureManifest
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * AUDIO-010: Live TV and Multiscreen opened on whatever track Media3 scored highest, so a channel whose
 * commentary or audio-description track carries the default flag (or comes first) started on it. These tests
 * pin the reused [MainAudioGuard] rules for live playback, and when the guard may — and may not — act.
 */
class LiveMainAudioGuardTest {

    // ---- Track fixtures (one rendition per group, the usual HLS/TS shape) ----

    private data class T(
        val lang: String?,
        val label: String? = null,
        val channels: Int = 2,
        val role: Int = 0,
        val default: Boolean = false,
        val supported: Boolean = true,
        val selected: Boolean = false,
    )

    private fun tracks(vararg t: T): Tracks = Tracks(
        t.map {
            val f = Format.Builder()
                .setSampleMimeType(MimeTypes.AUDIO_AC3)
                .setLanguage(it.lang)
                .setLabel(it.label)
                .setChannelCount(it.channels)
                .setRoleFlags(it.role)
                .setSelectionFlags(if (it.default) C.SELECTION_FLAG_DEFAULT else 0)
                .build()
            Tracks.Group(
                TrackGroup(f),
                false,
                intArrayOf(if (it.supported) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE),
                booleanArrayOf(it.selected),
            )
        },
    )

    private fun decide(vararg t: T, pref: String? = null, ad: Boolean = false) =
        LiveMainAudio.decide(LiveMainAudio.infos(tracks(*t)), pref, ad)

    // ---- Main vs commentary / descriptive ----

    @Test fun `a default commentary track in the same language moves to the main audio`() {
        val d = decide(T("en", "Commentary", default = true, selected = true), T("en", "English"))
        assertEquals(GuardReason.COMMENTARY_TO_MAIN, d.reason)
        assertEquals(1, d.to)
    }

    @Test fun `commentary identified by Media3 role flags moves too`() {
        val d = decide(T("en", role = C.ROLE_FLAG_COMMENTARY, selected = true), T("en"))
        assertEquals(1, d.to)
    }

    @Test fun `an audio-description start moves to the main audio`() {
        val d = decide(T("en", role = C.ROLE_FLAG_DESCRIBES_VIDEO, selected = true), T("en", "English"))
        assertEquals(GuardReason.AUDIO_DESCRIPTION_TO_MAIN, d.reason)
        assertEquals(1, d.to)
        assertEquals(1, decide(T("en", "English (AD)", selected = true), T("en", "English")).to)
    }

    @Test fun `customers who ask the system for audio description keep it - commentary still moves`() {
        val ad = decide(T("en", "Audio Description", selected = true), T("en", "English"), ad = true)
        assertEquals(GuardReason.KEPT_FOR_ACCESSIBILITY, ad.reason)
        assertNull(ad.to)
        assertEquals(1, decide(T("en", "Commentary", selected = true), T("en", "English"), ad = true).to)
    }

    // ---- Language ----

    @Test fun `the preferred language is kept - commentary moves to main within it`() {
        val d = decide(
            T("en", "English"),
            T("fr", "Commentaire", default = true, selected = true),
            T("fr", "Français"),
            pref = "fra",
        )
        assertEquals(2, d.to)
    }

    @Test fun `never trades the customer's language for a main track in another one`() {
        val d = decide(T("fr", "Commentaire", selected = true), T("en", "English"), pref = "fr")
        assertEquals(GuardReason.NO_SUITABLE_ALTERNATIVE, d.reason)
        assertNull(d.to)
        // No preference: the pick's own language rules, so an English commentary does not become French.
        assertNull(decide(T("en", "Commentary", selected = true), T("fr", "Français")).to)
    }

    @Test fun `several same-language tracks - default flag, then a main title, then list order`() {
        assertEquals(
            2,
            decide(T("en", "Commentary", selected = true), T("en", "Stereo"), T("en", "Dolby", default = true)).to,
        )
        assertEquals(
            2,
            decide(T("en", "Commentary", selected = true), T("en", "Alt"), T("en", "Original mix")).to,
        )
        assertEquals(1, decide(T("en", "Commentary", selected = true), T("en"), T("en")).to)
    }

    // ---- Shape is not meaning; missing metadata is left alone ----

    @Test fun `a stereo track is not assumed to be commentary`() {
        val d = decide(T("en", channels = 2, selected = true), T("en", channels = 6))
        assertEquals(GuardReason.SELECTED_NOT_SECONDARY, d.reason)
        assertNull(d.to)
    }

    @Test fun `a 5_1 track is not assumed to be main - a 5_1 commentary moves to the stereo main`() {
        val d = decide(T("en", "Commentary", channels = 6, selected = true), T("en", "English", channels = 2))
        assertEquals(1, d.to)
    }

    @Test fun `tracks with no labels, roles or language are left exactly as Media3 picked`() {
        val d = decide(T(null, selected = true), T(null), T(null))
        assertEquals(GuardReason.SELECTED_NOT_SECONDARY, d.reason)
        assertNull(d.to)
    }

    @Test fun `the only track is never rejected, even when it is commentary or descriptive`() {
        assertEquals(GuardReason.NO_SUITABLE_ALTERNATIVE, decide(T("en", "Commentary", selected = true)).reason)
        assertNull(decide(T("en", "Audio Description", selected = true)).to)
        // ...nor replaced by another secondary track or an unplayable main.
        assertNull(decide(T("en", "Commentary", selected = true), T("en", "Audio Description")).to)
        assertNull(decide(T("en", "Commentary", selected = true), T("en", "English", supported = false)).to)
    }

    @Test fun `nothing selected yet (a muted preview or an unfocused tile) waits for the next report`() {
        assertEquals(GuardReason.NO_SELECTION, decide(T("en", "Commentary"), T("en", "English")).reason)
    }

    // ---- Ordinals and overrides ----

    @Test fun `ordinals follow the HUD order and map back to the right group`() {
        val t = tracks(T("en", selected = true), T("fr"), T("de"))
        assertEquals(listOf(0, 1, 2), LiveMainAudio.infos(t).map { it.index })
        val o = LiveMainAudio.overrideFor(t, 2)!!
        assertEquals("de", o.mediaTrackGroup.getFormat(0).language)
        assertEquals(listOf(0), o.trackIndices)
        assertNull(LiveMainAudio.overrideFor(t, 3))
    }

    // ---- When the Live engine may act ----

    @Test fun `decides once per tune`() {
        val s = LiveAudioGuardSession(enabled = true)
        s.onTune("ch1")
        assertTrue(s.mayGuard)
        s.markDecided()
        assertFalse("later track reports on the same tune (reconnects) are left alone", s.mayGuard)
    }

    @Test fun `a manual pick is never overridden on that channel, across reopens and player rebuilds`() {
        val s = LiveAudioGuardSession(enabled = true)
        s.onTune("ch1")
        s.onManualPick()
        assertFalse(s.mayGuard)
        s.onTune("ch1") // retry, restore after standby, stereo recovery / setting rebuild
        assertFalse(s.mayGuard)
    }

    @Test fun `a new channel starts clean, and a rebuilt player of the same channel is looked at again`() {
        val s = LiveAudioGuardSession(enabled = true)
        s.onTune("ch1"); s.onManualPick()
        s.onTune("ch2")
        assertTrue("the pick belonged to ch1", s.mayGuard)
        s.markDecided()
        s.onTune("ch2") // a rebuilt player starts from Media3's default again
        assertTrue(s.mayGuard)
    }

    @Test fun `off for brands without the flag`() {
        val s = LiveAudioGuardSession(enabled = false)
        s.onTune("ch1")
        assertFalse(s.mayGuard)
    }

    // ---- Phase 3C: the customer's pick survives a same-channel rebuild ----

    private fun cands(vararg t: T) = LiveMainAudio.candidates(tracks(*t))

    private fun pickedSession(channel: String, pickIndex: Int, vararg t: T): LiveAudioGuardSession {
        val s = LiveAudioGuardSession(enabled = true)
        s.onTune(channel)
        val all = cands(*t)
        s.onManualPick(AudioTrackMatcher.choiceOf("live", all[pickIndex], all))
        return s
    }

    @Test fun `a rebuilt player of the same channel gets the customer's track back`() {
        val s = pickedSession("ch1", 1, T("en", "English", selected = true), T("en", "Commentary"))
        assertNull("the pick is the current selection on that player", s.restoreTarget(cands(T("en", "English", selected = true), T("en", "Commentary"))))
        s.onTune("ch1") // stereo recovery / setting / audio-output rebuild: Media3 picks its default again
        val target = s.restoreTarget(cands(T("en", "English", selected = true), T("en", "Commentary")))
        assertEquals(1, target?.engineId)
        assertNull("once per tune", s.restoreTarget(cands(T("en", "English", selected = true), T("en", "Commentary"))))
        assertFalse("and the guard never overrides it", s.mayGuard)
    }

    @Test fun `the pick is re-found by its metadata when the list order changes`() {
        val s = pickedSession("ch1", 1, T("en", "English", selected = true), T("fr", "Français"))
        s.onTune("ch1")
        assertEquals(0, s.restoreTarget(cands(T("fr", "Français"), T("en", "English", selected = true)))?.engineId)
    }

    @Test fun `a track that is gone is not applied - and is looked for again in the next report`() {
        val s = pickedSession("ch1", 1, T("en", "English", selected = true), T("fr", "Français"))
        s.onTune("ch1")
        assertNull(s.restoreTarget(cands(T("en", "English", selected = true))))
        assertEquals(1, s.restoreTarget(cands(T("en", "English", selected = true), T("fr", "Français")))?.engineId)
    }

    @Test fun `ambiguous tracks leave Media3's choice alone`() {
        val s = pickedSession("ch1", 1, T("en", selected = true), T("en"))
        s.onTune("ch1")
        assertNull(s.restoreTarget(cands(T("en", selected = true), T("en"), T("en"))))
    }

    @Test fun `an unrelated channel never gets the pick`() {
        val s = pickedSession("ch1", 1, T("en", "English", selected = true), T("fr", "Français"))
        s.onTune("ch2")
        assertNull(s.manualChoice)
        assertNull(s.restoreTarget(cands(T("en", "English", selected = true), T("fr", "Français"))))
        assertTrue(s.mayGuard)
    }

    @Test fun `with the flag off nothing is remembered`() {
        val s = LiveAudioGuardSession(enabled = false)
        s.onTune("ch1")
        val all = cands(T("en", selected = true), T("fr"))
        s.onManualPick(AudioTrackMatcher.choiceOf("live", all[1], all))
        assertNull(s.manualChoice)
    }

    @Test fun `the Live engine records the pick's metadata and restores it on new track reports`() {
        val live = source("player/LivePreviewEngine.kt")
        val select = live.substringAfter("    override fun selectAudio(id: Int) {").substringBefore("    private fun applyAudioSelection(")
        assertTrue(select.contains("AudioTrackMatcher.choiceOf(\"live\", it, all)"))
        assertTrue(select.contains("audioGuard.onManualPick(choice)"))
        val rebuild = live.substringAfter("    private fun rebuildTracks(").substringBefore("    private fun guardMainAudio(")
        assertTrue(rebuild.contains("restoreManualAudio(tracks)"))
        val restore = live.substringAfter("    private fun restoreManualAudio(").substringBefore("\n    }\n")
        assertTrue("restoring is not a new customer pick", restore.contains("applyAudioSelection(target.engineId)") && !restore.contains("selectAudio("))
    }

    /** BP1: the guards are shared by all four brands (app/brand-features.json), so every brand has them on. */
    private val goat get() = BrandFeatureManifest.assertSharedOn("LIVE_MAIN_AUDIO_GUARD", "VOD_MAIN_AUDIO_GUARD", "VOD_AUDIO_SELECTION_CARRY")

    @Test fun `the live guard is on for every brand, and acts that way in this build`() {
        assertTrue(goat)

        // The real sessions with this brand's own settings (the tests above choose them).
        val live = LiveAudioGuardSession(tv.own.owntv.BuildConfig.LIVE_MAIN_AUDIO_GUARD)
        live.onTune("ch1")
        assertEquals(goat, live.mayGuard)
        val liveOnMpv = brandSession().apply { newItem(isLive = true) }
        assertEquals(goat, liveOnMpv.mayGuard("mpv"))
    }

    /** OwnTVPlayer's audio session with this brand's own settings. */
    private fun brandSession() = VodAudioSelectionSession(
        enabled = tv.own.owntv.BuildConfig.VOD_AUDIO_SELECTION_CARRY,
        guardEnabled = tv.own.owntv.BuildConfig.VOD_MAIN_AUDIO_GUARD,
        liveEnabled = tv.own.owntv.BuildConfig.LIVE_MAIN_AUDIO_GUARD,
    )

    // ---- Multiscreen tile ----

    private fun tilePlayer(): Pair<Player, () -> TrackSelectionParameters?> {
        val player = mockk<Player>(relaxed = true)
        val set = slot<TrackSelectionParameters>()
        every { player.trackSelectionParameters } returns TrackSelectionParameters.DEFAULT
        every { player.trackSelectionParameters = capture(set) } returns Unit
        return player to { if (set.isCaptured) set.captured else null }
    }

    @Test fun `a focused tile on commentary moves to main once, and an unfocused one waits`() {
        val (player, applied) = tilePlayer()
        val decisions = mutableListOf<GuardDecision>()
        val guard = TileMainAudioGuard(player, { "en" }, { false }) { decisions += it }
        guard.onTracksChanged(tracks(T("en", "Commentary"), T("en", "English"))) // unfocused: audio disabled
        assertFalse(guard.decided)
        assertNull(applied())
        guard.onTracksChanged(tracks(T("en", "Commentary", selected = true), T("en", "English")))
        assertTrue(guard.decided)
        val override = applied()!!.overrides.values.single()
        assertEquals("English", override.mediaTrackGroup.getFormat(0).label)
        assertEquals(GuardReason.COMMENTARY_TO_MAIN, decisions.single().reason)
        // Park/resume, refocus: the tile is not re-decided.
        guard.onTracksChanged(tracks(T("en", "Commentary", selected = true), T("en", "English")))
        verify(exactly = 1) { player.trackSelectionParameters = any() }
    }

    @Test fun `a tile already on main audio is left alone`() {
        val (player, applied) = tilePlayer()
        val guard = TileMainAudioGuard(player, { null }, { false })
        guard.onTracksChanged(tracks(T("en", "English", selected = true), T("en", "Commentary")))
        assertTrue(guard.decided)
        assertNull(applied())
    }

    // ---- Wiring ----

    private fun source(name: String): String =
        (File("src/main/java/tv/own/owntv/$name").takeIf { it.exists() } ?: File("app/src/main/java/tv/own/owntv/$name"))
            .readText().replace("\r\n", "\n")

    @Test fun `the Live engine records customer picks and applies its own move without recording one`() {
        val live = source("player/LivePreviewEngine.kt")
        val select = live.substringAfter("    override fun selectAudio(id: Int) {").substringBefore("    private fun applyAudioSelection(")
        assertTrue(select.contains("audioGuard.onManualPick("))
        val guard = live.substringAfter("    private fun guardMainAudio(").substringBefore("\n    }\n")
        assertTrue(guard.contains("if (!audioGuard.mayGuard) return"))
        assertTrue(guard.contains("LiveMainAudio.decide(infos, prefAudioLang, LiveMainAudio.audioDescriptionRequested(context))"))
        assertTrue("never through selectAudio", guard.contains("applyAudioSelection(it)") && !guard.contains("selectAudio("))
        assertTrue("every tune resets the per-tune decision", live.contains("audioGuard.onTune(meta.contentKey ?: url)"))
        val rebuild = live.substringAfter("    private fun rebuildTracks(").substringBefore("    private fun guardMainAudio(")
        assertTrue("track reports reach the guard", rebuild.contains("guardMainAudio(tracks)"))
    }

    @Test fun `Multiscreen tiles get the preferred language and the guard, behind the brand flag`() {
        val ms = source("features/multiscreen/MultiscreenScreen.kt")
        val gated = ms.substringAfter("if (tv.own.owntv.BuildConfig.LIVE_MAIN_AUDIO_GUARD) {").substringBefore("\n            }\n        }")
        assertTrue(gated.contains("setPreferredAudioLanguage(lang)"))
        assertTrue(gated.contains("TileMainAudioGuard("))
        // Phase 10E: the state is built by multiscreenState(...), still handed the current preferred language.
        assertTrue(ms.contains(") { currentAudioLang }"))
        assertTrue(ms.contains("preferredAudioLanguage = preferredAudioLanguage,"))
    }

    @Test fun `Movies and Series keep their own guard and flag`() {
        assertTrue(source("player/OwnTVPlayer.kt").contains("MainAudioGuard.decide(infos, prefAudioLang.takeIf { it.isNotBlank() })"))
        assertEquals("on for every brand (BP1)", goat, tv.own.owntv.BuildConfig.VOD_MAIN_AUDIO_GUARD)
        for (engine in listOf("mpv", "exo")) {
            assertEquals(engine, goat, brandSession().apply { newItem(isLive = false) }.mayGuard(engine))
        }
    }
}
