package tv.own.owntv.features.shell.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import tv.own.owntv.ui.theme.LocalGlass
import tv.own.owntv.ui.theme.OwnTVTheme

/**
 * Setup-wizard-style radiance for the solid shell. It is a single lightweight Canvas overlay: no
 * blur, bitmap, or per-card work. Glass mode already gets depth from its wallpaper/frost and skips
 * this layer entirely.
 */
@Composable
fun SolidAmbientBackdrop(
    glowEnabled: Boolean,
    pulseEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val glass = LocalGlass.current
    val colors = OwnTVTheme.colors
    if (!glowEnabled || glass.enabled || !colors.isDark) return

    val primary = colors.primary
    val transition = if (pulseEnabled) rememberInfiniteTransition(label = "solidAmbientPulse") else null
    val ringScale = transition?.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 6_000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "solidAmbientRingScale",
    )
    val ringPresence = transition?.animateFloat(
        initialValue = 0.38f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 6_000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "solidAmbientRingPresence",
    )
    val scale by ringScale ?: androidx.compose.runtime.remember { androidx.compose.runtime.mutableFloatStateOf(1f) }
    val presence by ringPresence ?: androidx.compose.runtime.remember { androidx.compose.runtime.mutableFloatStateOf(1f) }

    Canvas(modifier = modifier) {
        val center = Offset(size.width * 0.54f, size.height * 0.45f)
        val glowRadius = size.minDimension * 0.46f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    primary.copy(alpha = 0.14f),
                    primary.copy(alpha = 0.052f),
                    Color.Transparent,
                ),
                center = center,
                radius = glowRadius,
            ),
            radius = glowRadius,
            center = center,
        )
        if (pulseEnabled) {
            drawCircle(
                color = primary.copy(alpha = 0.20f * presence),
                radius = size.minDimension * 0.34f * scale,
                center = center,
                style = Stroke(width = 1.dp.toPx()),
            )
        }
    }
}

/**
 * PERF-011: when the ambient pulse may run. Off behind full-screen playback and Multiscreen, where the backdrop is
 * covered; it resumes the moment the shell is shown again (the transition restarts with the composition). In the
 * background the frame clock is stopped anyway.
 */
object AmbientPulse {
    fun active(pulseSetting: Boolean, animationsOff: Boolean, fullscreen: Boolean, multiscreen: Boolean): Boolean =
        pulseSetting && !animationsOff && !fullscreen && !multiscreen
}
