package app.conduit.android.ui.theme

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.data.trf

/**
 * Palette & widest-gap hue generator for combined-dashboard badges, matching iOS Conduit's
 * `CombinedDashboardBadgeColors` 1:1.
 */
object CombinedDashboardBadgeColors {
    val PALETTE: List<Color> = listOf(
        Color(0.20f, 0.45f, 0.85f),
        Color(0.75f, 0.30f, 0.55f),
        Color(0.15f, 0.55f, 0.40f),
        Color(0.80f, 0.42f, 0.10f),
        Color(0.45f, 0.35f, 0.80f),
        Color(0.55f, 0.45f, 0.20f),
    )

    private val paletteHues = listOf(0.603, 0.907, 0.438, 0.076, 0.704, 0.119)

    fun color(index: Int): Color {
        if (index < PALETTE.size) return PALETTE[index.coerceAtLeast(0)]
        val hue = generatedHue(index)
        val isLight = hue > 0.10 && hue < 0.45
        return ProfileGlowRgb.fromHsb(
            hue = hue * 360.0,
            saturation = 0.70,
            brightness = if (isLight) 0.48 else 0.62,
        ).toColor()
    }

    fun generatedHue(index: Int): Double {
        val taken = paletteHues.toMutableList()
        var hue = 0.0
        for (i in PALETTE.size..index.coerceAtLeast(PALETTE.size)) {
            val sorted = taken.sorted()
            var bestGap = 0.0
            var bestMiddle = 0.0
            for (at in sorted.indices) {
                val start = sorted[at]
                val end = if (at + 1 < sorted.size) sorted[at + 1] else sorted[0] + 1.0
                val gap = end - start
                if (gap > bestGap) {
                    bestGap = gap
                    bestMiddle = (start + gap / 2.0) % 1.0
                }
            }
            hue = bestMiddle
            taken.add(hue)
        }
        return hue
    }
}

/** Small circular dashboard letter badge used when multiple dashboards are combined. */
@Composable
fun CombinedDashboardBadge(
    letter: String,
    colorIndex: Int,
    dashboardName: String,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
) {
    val density = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
        Box(
            modifier = modifier
                .size(size)
                .clip(CircleShape)
                .background(CombinedDashboardBadgeColors.color(colorIndex))
                .border(1.dp, Color.Black.copy(alpha = 0.35f), CircleShape)
                .semantics { contentDescription = dashboardName },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = letter,
                color = Color.White,
                fontSize = (size.value * 0.6f).sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
    }
}

/**
 * Capsule count badge (`16.dp` min pill, `1.dp` dark cutout rim, `10.sp` bold tabular numerals)
 * capped at `"$maxCount+"` (`"9+"` by default).
 */
@Composable
fun ConduitCountBadge(
    count: Int,
    modifier: Modifier = Modifier,
    containerColor: Color = ConduitColors.Attention,
    contentColor: Color? = null,
    maxCount: Int = 9,
    contentDescription: String? = null,
) {
    if (count <= 0) return
    val density = LocalDensity.current
    val resolvedContent = contentColor ?: ConduitColors.markColorOn(containerColor)
    val label = if (count > maxCount) "$maxCount+" else count.toString()
    val shape = RoundedCornerShape(50)
    CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 1f)) {
        Box(
            modifier = modifier
                .defaultMinSize(minWidth = 16.dp, minHeight = 16.dp)
                .clip(shape)
                .background(containerColor)
                .border(1.dp, Color.Black.copy(alpha = 0.35f), shape)
                .padding(horizontal = 4.dp)
                .semantics {
                    if (contentDescription != null) {
                        this.contentDescription = contentDescription
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = resolvedContent,
                style = TextStyle(
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
            )
        }
    }
}

/** Capsule count badge for chats waiting on user approval or input, capped at `9+`. */
@Composable
fun NeedsYouCountBadge(
    count: Int,
    modifier: Modifier = Modifier,
    contentDescription: String? = trf("%s waiting", count),
) {
    ConduitCountBadge(
        count = count,
        modifier = modifier,
        containerColor = ConduitColors.Attention,
        contentColor = Color.Black,
        maxCount = 9,
        contentDescription = contentDescription,
    )
}

/**
 * Live activity indicator dot (`9.dp` default with optional `1.dp` dark cutout border) that
 * pulses calmly when [pulsing] is true and Reduce Motion is disabled.
 */
@Composable
fun ConduitLiveDot(
    modifier: Modifier = Modifier,
    color: Color = ConduitColors.Success,
    size: Dp = 9.dp,
    pulsing: Boolean = true,
    bordered: Boolean = true,
) {
    val reduceMotion = rememberReduceMotion()
    val pulseAlpha = if (pulsing && !reduceMotion) {
        val transition = rememberInfiniteTransition(label = "liveDotPulse")
        val alpha by transition.animateFloat(
            initialValue = 1.0f,
            targetValue = 0.42f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "liveDotAlpha",
        )
        alpha
    } else {
        1.0f
    }

    Box(
        modifier = modifier
            .size(size)
            .graphicsLayer { alpha = pulseAlpha }
            .clip(CircleShape)
            .background(color)
            .then(
                if (bordered) Modifier.border(1.dp, Color.Black.copy(alpha = 0.35f), CircleShape)
                else Modifier,
            )
            .clearAndSetSemantics {},
    )
}

/** Amber status dot used on Needs You banner and rows (`9.dp` with `1.dp` border). */
@Composable
fun NeedsYouDot(
    modifier: Modifier = Modifier,
    size: Dp = 9.dp,
) {
    ConduitLiveDot(
        modifier = modifier,
        color = ConduitColors.Attention,
        size = size,
        pulsing = false,
        bordered = true,
    )
}

/** Accent unread dot used on profile strip chips and session rows (`9.dp` with `1.dp` border). */
@Composable
fun ConduitUnreadDot(
    modifier: Modifier = Modifier,
    size: Dp = 9.dp,
) {
    ConduitLiveDot(
        modifier = modifier,
        color = ConduitColors.Accent,
        size = size,
        pulsing = false,
        bordered = true,
    )
}

/**
 * Source-tinted circular icon disc (`38.dp` default, `14%` tint fill + `0.5.dp` `25%` tint border
 * + `19.dp` centered vector icon) used on session rows, project rows, and activity items.
 */
@Composable
fun ConduitSourceCircle(
    icon: ImageVector,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 38.dp,
    iconSize: Dp = 19.dp,
    contentDescription: String? = null,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.14f))
            .border(0.5.dp, tint.copy(alpha = 0.25f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(iconSize),
        )
    }
}

/**
 * Compact status pill badge supporting tinted translucent or solid filled styles with an optional
 * leading `12.dp` vector icon.
 */
@Composable
fun ConduitStatusBadge(
    label: String,
    tint: Color,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    filled: Boolean = false,
) {
    val background = if (filled) tint else tint.copy(alpha = 0.14f)
    val foreground = if (filled) ConduitColors.markColorOn(tint) else tint
    Row(
        modifier = modifier
            .clip(CircleShape)
            .background(background, CircleShape)
            .then(
                if (filled) Modifier else Modifier.border(0.5.dp, tint.copy(alpha = 0.35f), CircleShape),
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = foreground,
                modifier = Modifier.size(12.dp),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = foreground,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
