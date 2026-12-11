package app.conduit.android.ui.theme

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.EaseInOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlin.math.cos

private const val DRIFT_CYCLE_MS = 26_000L
private const val DRIFT_FRAME_MS = 100L // 10 fps: 72-84 dp soft glows move <3 dp/tick
private const val GLOW_TRANSITION_MS = 600

/**
 * iOS ConduitBackdrop (Theme.swift:591-677): the navy/alabaster base, the warm
 * accent glow over the upper half and the blue aura along the bottom, then a
 * dark bottom vignette in dark mode (or a 5% accent wash in light mode).
 *
 * Pass [drifts] = true only for main surfaces (chat, sessions, sign-in); sheets
 * and pushed screens keep the still composition. Drift pauses automatically when
 * animations are disabled or Power Save mode is active.
 *
 * Pass [glowTint] to tint the upper glow (e.g. a bot's extracted avatar hue);
 * defaults to [ConduitColors.Accent] and cross-fades over 600 ms when motion is allowed.
 */
@Composable
fun ConduitBackdrop(
    modifier: Modifier = Modifier,
    drifts: Boolean = false,
    glowTint: Color? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val isDark = AppearanceSettings.isDark
    val context = LocalContext.current
    val motionAllowed = remember(context) { isBackdropMotionAllowed(context) }
    val animatedAccent = animateColorAsState(
        targetValue = glowTint ?: ConduitColors.Accent,
        animationSpec = tween(
            durationMillis = if (motionAllowed) GLOW_TRANSITION_MS else 0,
            easing = EaseInOut,
        ),
        label = "conduitBackdropGlow",
    )
    val aura = ConduitColors.Aura
    val drift = rememberBackdropDrift(drifts)
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(ConduitColors.Background),
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val t = drift.value
            val accent = animatedAccent.value
            if (!isDark) drawRect(accent.copy(alpha = 0.05f))
            drawGlow(
                color = accent,
                alpha = if (isDark) 0.20f else 0.24f,
                diameter = minOf(size.width * 0.92f, size.height),
                blurPx = 72.dp.toPx(),
                center = Offset(
                    size.width * (0.32f + 0.48f * t),
                    size.height * (0.26f - 0.10f * t),
                ),
                intensities = WarmProfile,
            )
            drawGlow(
                color = aura,
                alpha = if (isDark) 0.14f else 0.10f,
                diameter = minOf(size.width * 0.84f, size.height),
                blurPx = 84.dp.toPx(),
                center = Offset(
                    size.width * (0.76f - 0.58f * t),
                    size.height * (0.78f + 0.08f * t),
                ),
                intensities = AuraProfile,
            )
            // LinearGradient black.opacity(0.18) → clear, bottom → center.
            if (isDark) drawRect(
                brush = Brush.verticalGradient(
                    0.5f to Color.Transparent,
                    1f to Color.Black.copy(alpha = 0.18f),
                ),
            )
        }
        CompositionLocalProvider(LocalContentColor provides ConduitColors.TextPrimary) {
            content()
        }
    }
}

/** Smooth 0..1..0 out-and-back drift over 26 s (iOS `ConduitBackdropMotionPolicy.progress`). */
internal fun backdropDriftProgress(elapsedMs: Long): Float {
    val phase = ((elapsedMs % DRIFT_CYCLE_MS) + DRIFT_CYCLE_MS) % DRIFT_CYCLE_MS
    val radians = 2.0 * Math.PI * phase / DRIFT_CYCLE_MS
    return ((1.0 - cos(radians)) / 2.0).toFloat()
}

@Composable
private fun rememberBackdropDrift(drifts: Boolean): State<Float> {
    val drift = remember { mutableFloatStateOf(0f) }
    if (!drifts) {
        drift.floatValue = 0f
        return drift
    }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(drifts, lifecycle) {
        var elapsedMs = 0L
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (!isBackdropMotionAllowed(context)) return@repeatOnLifecycle
            var lastTick = SystemClock.uptimeMillis()
            while (true) {
                delay(DRIFT_FRAME_MS)
                val now = SystemClock.uptimeMillis()
                elapsedMs += (now - lastTick).coerceAtLeast(0L)
                lastTick = now
                drift.floatValue = backdropDriftProgress(elapsedMs)
            }
        }
    }
    return drift
}

private fun isBackdropMotionAllowed(context: Context): Boolean {
    if (isReduceMotionEnabled(context)) return false
    val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    return power?.isPowerSaveMode != true
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGlow(
    color: Color,
    alpha: Float,
    diameter: Float,
    blurPx: Float,
    center: Offset,
    intensities: List<Float>,
) {
    val radius = diameter / 2f
    val reach = radius + 3f * blurPx
    drawCircle(
        brush = Brush.radialGradient(
            colors = intensities.map { intensity ->
                color.copy(alpha = alpha * intensity)
            },
            center = center,
            radius = reach,
        ),
        radius = reach,
        center = center,
    )
}

/** The warm disc's brightness at 20 stops, radius 198.7 pt, blur 72. */
private val WarmProfile = listOf(
    0.978f, 0.974f, 0.961f, 0.937f, 0.898f, 0.84f, 0.762f, 0.665f, 0.554f, 0.438f,
    0.327f, 0.229f, 0.15f, 0.091f, 0.051f, 0.027f, 0.013f, 0.006f, 0.002f, 0.001f,
)

/** The aura's brightness at 20 stops, radius 181.4 pt, blur 84. */
private val AuraProfile = listOf(
    0.903f, 0.895f, 0.869f, 0.826f, 0.766f, 0.689f, 0.599f, 0.5f, 0.4f, 0.305f,
    0.221f, 0.152f, 0.098f, 0.06f, 0.034f, 0.019f, 0.009f, 0.004f, 0.002f, 0.001f,
)
