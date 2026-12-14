package tv.own.owntv.features.sports.live

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.theme.AccentColor
import tv.own.owntv.ui.theme.OwnTVTheme
import kotlin.math.cos
import kotlin.math.sin
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure fallback rules for Sports artwork (artwork design 4.5; unit-tested). The same in every brand: no brand
 * resources, no brand checks. Fallbacks are drawn whenever an image is missing, still loading or failed.
 */
internal object SportsArtworkStyle {
    const val PALETTE_SIZE = 12

    /** Fixed 12-colour fallback palette (mid/dark tones: white text stays readable; [textOn] decides anyway). */
    val PALETTE: List<Long> = listOf(
        0xFF1E4E8C, 0xFFB3261E, 0xFF2E7D32, 0xFF6A1B9A, 0xFFE65100, 0xFF00695C,
        0xFF283593, 0xFF8D6E63, 0xFFAD1457, 0xFF37474F, 0xFF9E7700, 0xFF0277BD,
    )

    /** Deterministic slot for [key] (stable across runs, devices and brands: no String.hashCode seed issues). */
    fun paletteIndex(key: String): Int {
        var h = 0x811C9DC5.toInt()
        for (ch in key.trim().lowercase()) { h = h xor ch.code; h *= 0x01000193 }
        return ((h % PALETTE_SIZE) + PALETTE_SIZE) % PALETTE_SIZE
    }

    /** The team's fallback slot: the backend's `art.palette` when sent, else from its id (or its name). */
    fun teamPalette(team: SportsTeam): Int =
        team.paletteIndex?.takeIf { it in 0 until PALETTE_SIZE } ?: paletteIndex(team.id ?: team.name)

    /** Badge text: `art.abbr`, else the abbreviation, else the first letters of the short name / name; at most 4. */
    fun teamBadge(team: SportsTeam): String {
        val raw = team.artAbbreviation ?: team.abbreviation ?: (team.shortName ?: team.name).let { n ->
            val words = n.split(Regex("\\s+")).filter { w -> w.any { it.isLetterOrDigit() } }
            if (words.size >= 2) words.take(3).joinToString("") { w -> w.first { it.isLetterOrDigit() }.toString() } else n
        }
        return raw.filter { it.isLetterOrDigit() }.take(4).uppercase() // empty: the colour alone
    }

    /** Name beside a badge: the full team name when it fits [roomChars], else the short name (never blank). */
    fun displayName(team: SportsTeam, roomChars: Int): String {
        val full = team.name.trim()
        val short = team.shortName?.trim()?.takeIf { it.isNotEmpty() }
        return if (full.length <= roomChars || short == null) full.ifEmpty { short.orEmpty() } else short
    }

    private val CHANNEL_NOISE =setOf("hd", "fhd", "uhd", "sd", "4k", "us", "uk", "ca", "hevc", "raw")

    /**
     * Channel initials: first letters of the first two significant words, skipping quality / country tokens and
     * country prefixes ("US: ESPN 2 HD" → "E2", "Sky Sports Main Event" → "SS", "TSN1" → "TS").
     */
    fun channelInitials(name: String): String {
        val cleaned = name.substringAfter(':', name).substringAfter('|', name.substringAfter(':', name))
        val words = cleaned.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() && it.lowercase() !in CHANNEL_NOISE }
        val out = when {
            words.isEmpty() -> name.filter { it.isLetterOrDigit() }.take(2)
            words.size == 1 -> words[0].take(2)
            else -> words[0].take(1) + words[1].take(1)
        }
        return out.uppercase() // empty: the colour alone
    }

    /** White or near-black text, whichever contrasts better with [argb] (relative luminance). */
    fun textOn(argb: Long): Long {
        fun ch(shift: Int): Double {
            val c = ((argb shr shift) and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        val l = 0.2126 * ch(16) + 0.7152 * ch(8) + 0.0722 * ch(0)
        return if (l > 0.40) 0xFF111111 else 0xFFFFFFFF
    }

    /** Coil failure → a reason class (never the URL). */
    fun reasonOf(t: Throwable?): String {
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth < 4) {
            when {
                c is java.net.UnknownHostException -> return "dns"
                c is javax.net.ssl.SSLException -> return "tls"
                c is java.net.SocketTimeoutException || c is java.io.InterruptedIOException -> return "timeout"
                c.javaClass.simpleName == "HttpException" -> {
                    val code = Regex("\\b([1-5]\\d\\d)\\b").find(c.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                    return when (code) { null -> "http"; in 400..499 -> "http4xx"; in 500..599 -> "http5xx"; else -> "http" }
                }
                c is java.io.IOException -> return "network"
            }
            c = c.cause
            depth++
        }
        return "decode"
    }
}

/** What an artwork image is (failure counters are kept per kind). */
enum class SportsArtworkKind { TEAM, LEAGUE, CHANNEL, FIGHTER, HEADSHOT }

/**
 * In-memory artwork failure accounting (artwork design 4.6): counts per kind and reason class, at most [MAX_KEYS]
 * keys, reset with the process. URLs are never logged, stored as text or sent anywhere: a failed URL is remembered
 * only as a 64-bit hash so it is not retried for the rest of the session (no retry storms on a TV box).
 */
internal object SportsArtworkFailures {
    const val MAX_KEYS = 50
    const val MAX_SUPPRESSED = 2_000

    private val counts = ConcurrentHashMap<String, Int>()
    private val suppressed = ConcurrentHashMap.newKeySet<Long>()

    fun record(kind: SportsArtworkKind, reason: String, url: String) {
        val key = kind.name.lowercase() + "/" + reason
        if (counts.containsKey(key) || counts.size < MAX_KEYS) counts.merge(key, 1, Int::plus)
        if (suppressed.size < MAX_SUPPRESSED) suppressed += hash(url)
    }

    fun isSuppressed(url: String): Boolean = hash(url) in suppressed

    /** Counts only (for diagnostics): "team/http4xx" → 3. */
    fun snapshot(): Map<String, Int> = HashMap(counts)

    /** Tests only. */
    internal fun reset() { counts.clear(); suppressed.clear() }

    private fun hash(url: String): Long {
        var h = -0x340d631b7bdddcdbL // FNV-1a 64
        for (ch in url) { h = h xor ch.code.toLong(); h *= 0x100000001b3L }
        return h
    }
}

/**
 * Which artwork URLs the app may request (owner, 14 Dec 2026: GoatTV is authorized to use ESPN data and artwork; real
 * team and league logos are the primary artwork again in all four brands, custom badges only the fallback). A runtime
 * switch, not a build flag, so it is identical in every brand.
 *
 * Default [Mode.SERVED]: the logo URL the backend (or the team directory) serves is requested, as before the
 * December outage; the badge stays visible until it loads and remains when there is no URL or the image fails
 * ([SportsArtworkLoad]). [Mode.APPROVED_ONLY] / [Mode.BADGE_ONLY] are kept as switches. The customer's own channel
 * logos (their playlist / EPG) are always allowed.
 */
internal object SportsArtworkPolicy {
    enum class Mode {
        /** Never request team / league / fighter images (badges only). */
        BADGE_ONLY,
        /** Only images whose source the backend marks approved (`logoApproved` / `art.source: "approved"`). */
        APPROVED_ONLY,
        /** Default: every served logo / fighter image (ESPN artwork authorized); badges as the fallback. */
        SERVED,
    }

    @Volatile var mode: Mode = Mode.SERVED

    private fun allowed(approved: Boolean): Boolean = when (mode) {
        Mode.SERVED -> true
        Mode.APPROVED_ONLY -> approved
        Mode.BADGE_ONLY -> false
    }

    fun teamLogoUrl(team: SportsTeam?): String? = team?.logoUrl?.takeIf { allowed(team.logoApproved) }

    /**
     * The backend's league logo; when the backend serves none, the league logo of the device feed's own ESPN scoreboard
     * ([SportsDeviceLeagueLogos]: a.espncdn.com only, loaded on the device), in [Mode.SERVED] only.
     */
    fun leagueLogoUrl(league: SportsLeague?): String? {
        if (league == null) return null
        league.logoUrl?.takeIf { it.isNotBlank() }?.let { return it.takeIf { allowed(league.logoApproved) } }
        return SportsDeviceLeagueLogos.forLeague(league.id)?.takeIf { mode == Mode.SERVED }
    }

    /** Fighter flags (as before the outage) and leader headshots (Game Center keeps its own host rule). */
    fun personImageUrl(url: String?): String? = url.takeIf { mode == Mode.SERVED }
}

/**
 * League logos read from the device feed's ESPN scoreboards (`leagues[0].logos`), per GoatTV league id: the fallback for
 * a league the backend serves without `logoUrl`. In memory only; only [EspnScoreboard.LEAGUE_LOGO_HOST] URLs; cleared when
 * the feed is refused or switched off. Snapshot state, so a badge drawn before the first scoreboard updates once it lands.
 */
internal object SportsDeviceLeagueLogos {
    private val logos = androidx.compose.runtime.mutableStateMapOf<String, String>()

    fun record(leagueId: String, url: String) {
        if (!url.startsWith(EspnScoreboard.LEAGUE_LOGO_HOST)) return
        if (logos[leagueId] != url) logos[leagueId] = url
    }

    fun forLeague(leagueId: String): String? = logos[leagueId]

    fun clear() { if (logos.isNotEmpty()) logos.clear() }
}

/** An http(s) URL worth asking Coil for (not blank, not suppressed after a failure this session). */
internal fun sportsArtworkUrl(url: String?): String? =
    url?.trim()?.takeIf { (it.startsWith("https://") || it.startsWith("http://")) && !SportsArtworkFailures.isSuppressed(it) }

/**
 * Pure load rule shared by every Sports image (unit-tested): the fallback is visible until a Success; an Error hides
 * the image for good (and suppresses the URL for the session); nothing is attempted without a usable [model].
 */
internal object SportsArtworkLoad {
    data class State(val loaded: Boolean = false, val failed: Boolean = false)

    fun fallbackVisible(s: State): Boolean = !s.loaded

    fun imageAttempted(model: String?, s: State): Boolean = model != null && !s.failed

    fun onSuccess(s: State): State = s.copy(loaded = true)

    fun onError(s: State, kind: SportsArtworkKind, error: Throwable?, model: String): State {
        SportsArtworkFailures.record(kind, SportsArtworkStyle.reasonOf(error), model)
        return s.copy(loaded = false, failed = true)
    }
}

/**
 * The one Sports artwork primitive: [fallback] is drawn first and stays until the image has actually loaded; the
 * image (with its optional [imageBackground], e.g. the light logo disc) is shown only on success. Missing, loading,
 * failed and empty results all show the fallback, so no empty disc or blank square can appear. A failure is counted
 * by kind and reason ([SportsArtworkFailures]) and the URL is not retried this session.
 */
@Composable
internal fun SportsArtworkImage(
    url: String?,
    kind: SportsArtworkKind,
    modifier: Modifier = Modifier,
    shape: Shape = CircleShape,
    contentScale: ContentScale = ContentScale.Fit,
    imagePadding: Dp = 0.dp,
    imageBackground: Color? = null,
    fallback: @Composable () -> Unit,
) {
    val model = sportsArtworkUrl(url)
    var state by remember(model) { mutableStateOf(SportsArtworkLoad.State()) }
    val loaded = state.loaded
    Box(modifier = modifier.clip(shape), contentAlignment = Alignment.Center) {
        if (SportsArtworkLoad.fallbackVisible(state)) fallback()
        if (model != null && SportsArtworkLoad.imageAttempted(model, state)) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = if (loaded) 1f else 0f }
                    .then(if (imageBackground != null && loaded) Modifier.background(imageBackground, shape) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                AsyncImage(
                    model = model,
                    contentDescription = null,
                    contentScale = contentScale,
                    modifier = Modifier.padding(imagePadding).fillMaxSize(),
                    onState = { s ->
                        when (s) {
                            is AsyncImagePainter.State.Success -> state = SportsArtworkLoad.onSuccess(state)
                            is AsyncImagePainter.State.Error -> state = SportsArtworkLoad.onError(state, kind, s.result.throwable, model)
                            else -> Unit
                        }
                    },
                )
            }
        }
    }
}

/**
 * The one badge surface shared by every Sports badge (team, league, channel, fighter): the colour as a soft vertical
 * gradient (subtle depth), a thin border in the brand's own accent ([OwnTVTheme] primary: GoatTV / AllAccess /
 * 5Star Ultra / Supreme TV each use their theme) and a faint inner highlight. Never empty, never a broken-image icon.
 */
@Composable
internal fun SportsBadgeSurface(base: Color, shape: Shape, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val brand = OwnTVTheme.colors.primary
    Box(
        modifier = modifier
            .clip(shape)
            .background(Brush.verticalGradient(listOf(base.lighten(0.16f), base, base.darken(0.22f))), shape)
            .border(1.5.dp, brand.copy(alpha = 0.60f), shape)
            .border(3.dp, Color.White.copy(alpha = 0.06f), shape),
        contentAlignment = Alignment.Center,
    ) { content() }
}

private fun Color.lighten(f: Float) = Color(red + (1 - red) * f, green + (1 - green) * f, blue + (1 - blue) * f, alpha)
private fun Color.darken(f: Float) = Color(red * (1 - f), green * (1 - f), blue * (1 - f), alpha)

/** Badge text sized for the badge, so 2-4 characters stay legible from the sofa (10-foot UI). */
@Composable
private fun BadgeText(text: String, size: Dp, color: Color) {
    val factor = when (text.length) { 0, 1, 2 -> 0.42f; 3 -> 0.34f; else -> 0.27f }
    val sp = with(LocalDensity.current) { (size * factor).toSp() }
    Text(
        text = text,
        style = TextStyle(fontSize = sp, fontWeight = FontWeight.Black, letterSpacing = (sp.value * 0.02f).sp, lineHeight = sp),
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
    )
}

/**
 * The team badge: its abbreviation (from the team record) on a stable colour from the verified team id (two clubs
 * sharing an abbreviation get their own colours), on [SportsBadgeSurface]. The served team logo
 * ([SportsArtworkPolicy]) covers it only once it has loaded.
 */
@Composable
fun SportsTeamBadge(team: SportsTeam, size: Dp) {
    val bg = SportsArtworkStyle.PALETTE[SportsArtworkStyle.teamPalette(team)]
    SportsArtworkImage(
        url = SportsArtworkPolicy.teamLogoUrl(team),
        kind = SportsArtworkKind.TEAM,
        modifier = Modifier.size(size),
        imagePadding = size / 8,
        imageBackground = LogoDisc, // light disc behind official marks that vanish on dark cards
    ) {
        SportsBadgeSurface(Color(bg), CircleShape, Modifier.fillMaxSize()) {
            BadgeText(SportsArtworkStyle.teamBadge(team), size, Color(SportsArtworkStyle.textOn(bg)))
        }
    }
}

/** Fighters and leaders: their initials on the same badge (colour from the id, else the name). */
@Composable
fun SportsPersonBadge(id: String?, name: String, initials: String, imageUrl: String?, size: Dp, kind: SportsArtworkKind = SportsArtworkKind.FIGHTER) {
    val bg = SportsArtworkStyle.PALETTE[SportsArtworkStyle.paletteIndex(id ?: name)]
    SportsArtworkImage(
        url = SportsArtworkPolicy.personImageUrl(imageUrl),
        kind = kind,
        modifier = Modifier.size(size),
        contentScale = ContentScale.Crop,
    ) {
        SportsBadgeSurface(Color(bg), CircleShape, Modifier.fillMaxSize()) {
            BadgeText(initials, size, Color(SportsArtworkStyle.textOn(bg)))
        }
    }
}

/**
 * Channel artwork: the customer's OWN playlist / EPG icon when it loads; otherwise the generic channel badge (TV icon
 * + initials) in the brand's colours. Channel icon URLs are never logged (some sit on private IPs / panel ports).
 */
@Composable
fun SportsChannelArtwork(name: String, logoUrl: String?, size: Dp, shape: Shape, modifier: Modifier = Modifier) {
    val colors = OwnTVTheme.colors
    SportsArtworkImage(url = logoUrl, kind = SportsArtworkKind.CHANNEL, modifier = modifier.size(size), shape = shape) {
        SportsBadgeSurface(colors.primaryContainer, shape, Modifier.fillMaxSize()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                OwnTVIcon(icon = OwnTVIcon.LIVE_TV, tint = colors.onPrimaryContainer.copy(alpha = 0.85f), modifier = Modifier.size(size * 0.30f))
                val initials = SportsArtworkStyle.channelInitials(name)
                if (initials.isNotEmpty()) BadgeText(initials, size * 0.78f, colors.onPrimaryContainer)
            }
        }
    }
}

/** Pure league badge rules (unit-tested): label and sport glyph for any league record or id. */
internal object SportsLeagueBadgeStyle {
    fun label(league: SportsLeague?, leagueId: String): String =
        SportsEventPresentation.competitionLabel(league) ?: leagueId.substringAfterLast('.').uppercase().ifEmpty { leagueId.uppercase() }

    /** The league's sport glyph; an unknown sport gets the generic trophy. */
    fun glyph(league: SportsLeague?, leagueId: String): SportsVisualKind {
        val known = SportsEventPresentation.visualKind(league, leagueId)
        if (known != SportsVisualKind.GENERIC || league?.sport != null) return known
        return SportsEventPresentation.visualKind(SportsGameExpiry.sportOf(leagueId, emptyList())?.let { sport ->
            SportsLeague(leagueId, leagueId, leagueId, 0, sport, null)
        }, leagueId)
    }

    /** Tile colours from the brand theme's accent: (container, content). */
    fun colors(accent: AccentColor, isDark: Boolean): Pair<Color, Color> = accent.primaryContainer(isDark) to accent.onPrimaryContainer(isDark)
}

/**
 * The league badge, the default league artwork on every Sports screen (row headers, competition chips, Where to watch):
 * a sport glyph and the league short name on a tile in the brand's own theme colours. An approved league logo from
 * the backend ([SportsArtworkPolicy.leagueLogoUrl]) replaces the tile only once it has loaded.
 */
@Composable
fun SportsLeagueBadge(
    label: String,
    glyph: SportsVisualKind,
    modifier: Modifier = Modifier,
    logoUrl: String? = null,
    height: Dp = 26.dp,
    large: Boolean = false,
) {
    val colors = OwnTVTheme.colors
    val shape = RoundedCornerShape(height / 4)
    val model = sportsArtworkUrl(logoUrl)
    var state by remember(model) { mutableStateOf(SportsArtworkLoad.State()) }
    val loaded = state.loaded
    Box(modifier = modifier.height(height), contentAlignment = Alignment.Center) {
        SportsBadgeSurface(colors.primaryContainer, shape, Modifier.graphicsLayer { alpha = if (SportsArtworkLoad.fallbackVisible(state)) 1f else 0f }) {
            Row(
                modifier = Modifier.padding(horizontal = height / 3),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(height / 5),
            ) {
                SportsGlyph(glyph, colors.onPrimaryContainer, Modifier.size(height * 0.62f))
                Text(
                    text = label,
                    style = if (large) MaterialTheme.typography.titleLarge else MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = colors.onPrimaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (model != null && SportsArtworkLoad.imageAttempted(model, state)) {
            AsyncImage(
                model = model,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.matchParentSize().graphicsLayer { alpha = if (loaded) 1f else 0f },
                onState = { s ->
                    when (s) {
                        is AsyncImagePainter.State.Success -> state = SportsArtworkLoad.onSuccess(state)
                        is AsyncImagePainter.State.Error -> state = SportsArtworkLoad.onError(state, SportsArtworkKind.LEAGUE, s.result.throwable, model)
                        else -> Unit
                    }
                },
            )
        }
    }
}

/** [SportsLeagueBadge] for a league record (or just its id). */
@Composable
fun SportsLeagueBadge(league: SportsLeague?, leagueId: String, modifier: Modifier = Modifier, height: Dp = 26.dp, large: Boolean = false) {
    SportsLeagueBadge(
        label = SportsLeagueBadgeStyle.label(league, leagueId),
        glyph = SportsLeagueBadgeStyle.glyph(league, leagueId),
        modifier = modifier,
        logoUrl = SportsArtworkPolicy.leagueLogoUrl(league),
        height = height,
        large = large,
    )
}

/** Generic in-app sport glyphs (drawn here; no external or third-party art). */
@Composable
internal fun SportsGlyph(kind: SportsVisualKind, tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.minDimension
        val c = Offset(size.width / 2, size.height / 2)
        val r = w * 0.42f
        val st = Stroke(width = w * 0.09f, cap = StrokeCap.Round)
        when (kind) {
            SportsVisualKind.BASKETBALL -> {
                drawCircle(tint, r, c, style = st)
                drawLine(tint, Offset(c.x, c.y - r), Offset(c.x, c.y + r), st.width)
                drawLine(tint, Offset(c.x - r, c.y), Offset(c.x + r, c.y), st.width)
                drawArc(tint, -60f, 120f, false, Offset(c.x - r * 1.9f, c.y - r), Size(r * 2f, r * 2f), style = st)
                drawArc(tint, 120f, 120f, false, Offset(c.x - r * 0.1f, c.y - r), Size(r * 2f, r * 2f), style = st)
            }
            SportsVisualKind.FOOTBALL, SportsVisualKind.COLLEGE_FOOTBALL -> rotate(-35f, c) {
                drawOval(tint, Offset(c.x - r, c.y - r * 0.58f), Size(r * 2, r * 1.16f), style = st)
                drawLine(tint, Offset(c.x - r * 0.38f, c.y), Offset(c.x + r * 0.38f, c.y), st.width)
                for (k in -1..1) drawLine(tint, Offset(c.x + k * r * 0.19f, c.y - r * 0.15f), Offset(c.x + k * r * 0.19f, c.y + r * 0.15f), st.width * 0.8f)
            }
            SportsVisualKind.BASEBALL -> {
                drawCircle(tint, r, c, style = st)
                drawArc(tint, -50f, 100f, false, Offset(c.x - r * 1.75f, c.y - r), Size(r * 2f, r * 2f), style = st)
                drawArc(tint, 130f, 100f, false, Offset(c.x - r * 0.25f, c.y - r), Size(r * 2f, r * 2f), style = st)
            }
            SportsVisualKind.HOCKEY -> {
                drawLine(tint, Offset(c.x + r * 0.55f, c.y - r), Offset(c.x - r * 0.15f, c.y + r * 0.55f), st.width)
                drawLine(tint, Offset(c.x - r * 0.15f, c.y + r * 0.55f), Offset(c.x - r * 0.75f, c.y + r * 0.55f), st.width)
                drawOval(tint, Offset(c.x + r * 0.05f, c.y + r * 0.45f), Size(r * 0.85f, r * 0.42f))
            }
            SportsVisualKind.SOCCER -> {
                drawCircle(tint, r, c, style = st)
                val pent = Path()
                for (i in 0 until 5) {
                    val a = Math.toRadians(-90.0 + i * 72.0)
                    val p = Offset(c.x + r * 0.42f * cos(a).toFloat(), c.y + r * 0.42f * sin(a).toFloat())
                    if (i == 0) pent.moveTo(p.x, p.y) else pent.lineTo(p.x, p.y)
                    drawLine(tint, p, Offset(c.x + r * cos(a).toFloat(), c.y + r * sin(a).toFloat()), st.width * 0.7f)
                }
                pent.close()
                drawPath(pent, tint)
            }
            SportsVisualKind.MMA -> {
                val oct = Path()
                for (i in 0..8) {
                    val a = Math.toRadians(22.5 + i * 45.0)
                    val p = Offset(c.x + r * cos(a).toFloat(), c.y + r * sin(a).toFloat())
                    if (i == 0) oct.moveTo(p.x, p.y) else oct.lineTo(p.x, p.y)
                }
                drawPath(oct, tint, style = st)
                drawCircle(tint, r * 0.2f, c)
            }
            SportsVisualKind.BOXING -> {
                drawRoundRect(tint, Offset(c.x - r * 0.62f, c.y - r * 0.85f), Size(r * 1.24f, r * 1.25f), CornerRadius(r * 0.5f))
                drawCircle(tint, r * 0.3f, Offset(c.x - r * 0.72f, c.y - r * 0.05f))
                drawRect(tint, Offset(c.x - r * 0.5f, c.y + r * 0.5f), Size(r * 1.0f, r * 0.42f))
            }
            SportsVisualKind.GENERIC -> {
                // Trophy: bowl, handles, stem and base.
                drawArc(tint, 0f, 180f, true, Offset(c.x - r * 0.7f, c.y - r * 1.1f), Size(r * 1.4f, r * 1.4f))
                drawArc(tint, 90f, 180f, false, Offset(c.x - r * 1.0f, c.y - r * 0.8f), Size(r * 0.6f, r * 0.7f), style = st)
                drawArc(tint, -90f, 180f, false, Offset(c.x + r * 0.4f, c.y - r * 0.8f), Size(r * 0.6f, r * 0.7f), style = st)
                drawLine(tint, Offset(c.x, c.y - r * 0.4f), Offset(c.x, c.y + r * 0.55f), st.width * 1.3f)
                drawRect(tint, Offset(c.x - r * 0.55f, c.y + r * 0.55f), Size(r * 1.1f, r * 0.3f))
            }
        }
    }
}
