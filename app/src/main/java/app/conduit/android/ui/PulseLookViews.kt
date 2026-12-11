package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Event
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import app.conduit.android.data.PulseBetter
import app.conduit.android.data.PulseLook
import app.conduit.android.data.PulseLookBody
import app.conduit.android.data.PulseLookState
import app.conduit.android.data.PulseText
import app.conduit.android.data.formattingLocale
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.RichCard
import app.conduit.android.ui.cards.CardBoardView
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ConduitColors
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class PulseLookPlace { SIDE, BAND, LEAD, UNDER, NONE }

internal enum class PulseLookMove { GOOD, BAD, UNSAID }

internal data class PulseLookVisual(
    val tint: Color,
    val place: PulseLookPlace,
    val washesCard: Boolean = false,
)

@Composable
internal fun rememberPulseLookVisual(
    body: PulseLookBody,
    hasDrawnBoard: Boolean = false,
    nowEpochMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): PulseLookVisual {
    val isDark = AppearanceSettings.isDark
    val danger = ConduitColors.Error
    return when (body) {
        is PulseLookBody.Date -> PulseLookVisual(ConduitColors.Aura, PulseLookPlace.SIDE)
        is PulseLookBody.Due -> {
            val by = if (body.hasTime) body.due else PulseText.endOfDay(body.due, zone)
            val late = by < nowEpochMs
            PulseLookVisual(if (late) danger else ConduitColors.Attention, PulseLookPlace.LEAD)
        }
        is PulseLookBody.Runs -> PulseLookVisual(
            tint = if (body.results.any { !it }) danger else ConduitColors.Success,
            place = PulseLookPlace.BAND,
        )
        is PulseLookBody.Promise -> PulseLookVisual(ConduitColors.Scheduled, PulseLookPlace.LEAD)
        is PulseLookBody.Status -> {
            val tint = when (body.state) {
                PulseLookState.OK -> ConduitColors.Success
                PulseLookState.WARN -> ConduitColors.Attention
                PulseLookState.FAIL -> danger
            }
            PulseLookVisual(tint = tint, place = PulseLookPlace.LEAD, washesCard = true)
        }
        is PulseLookBody.Steps -> PulseLookVisual(
            tint = if (isDark) Color(0xFF38B3BF) else Color(0xFF0A7382),
            place = PulseLookPlace.UNDER,
        )
        is PulseLookBody.Number -> PulseLookVisual(
            tint = if (isDark) Color(0xFF818CF8) else Color(0xFF4338CA),
            place = PulseLookPlace.LEAD,
        )
        is PulseLookBody.Waiting -> PulseLookVisual(
            tint = if (isDark) Color(0xFFED6BA3) else Color(0xFFC23070),
            place = PulseLookPlace.LEAD,
        )
        is PulseLookBody.Found -> PulseLookVisual(
            tint = if (isDark) Color(0xFF5CE1C6) else Color(0xFF007A6E),
            place = PulseLookPlace.LEAD,
        )
        is PulseLookBody.Brief -> PulseLookVisual(ConduitColors.Accent, PulseLookPlace.NONE)
        PulseLookBody.Plain -> PulseLookVisual(
            tint = ConduitColors.Accent,
            place = if (hasDrawnBoard) PulseLookPlace.UNDER else PulseLookPlace.NONE,
        )
    }
}

/**
 * Renders the native visual body for every variant of [PulseLookBody], plus [CardBoardView]
 * when a drawn/board payload is supplied alongside a [PulseLookBody.Plain] look.
 */
@Composable
internal fun PulseLookBodyView(
    look: PulseLook,
    framed: Boolean,
    modifier: Modifier = Modifier,
    drawnCards: List<RichCard> = emptyList(),
    drawnTabs: Boolean = false,
    nowEpochMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val visual = rememberPulseLookVisual(
        body = look.body,
        hasDrawnBoard = drawnCards.isNotEmpty(),
        nowEpochMs = nowEpochMs,
        zone = zone,
    )
    Box(modifier = modifier.fillMaxWidth()) {
        when (val body = look.body) {
            is PulseLookBody.Date -> DateLineView(body, visual.tint, framed, nowEpochMs, zone)
            is PulseLookBody.Due -> DueCountdownView(body, visual.tint, nowEpochMs, zone)
            is PulseLookBody.Runs -> RunsBandView(body, visual.tint)
            is PulseLookBody.Promise -> PromiseLookView(body, visual.tint)
            is PulseLookBody.Status -> StatusStripView(body, visual.tint)
            is PulseLookBody.Steps -> StepsChecklistView(body, visual.tint)
            is PulseLookBody.Number -> NumberMetricView(body, visual.tint)
            is PulseLookBody.Waiting -> WaitingLookView(body, visual.tint, nowEpochMs, zone)
            is PulseLookBody.Found -> FoundLookView(body, visual.tint)
            is PulseLookBody.Brief -> PulseBriefPartsView(body)
            PulseLookBody.Plain -> if (drawnCards.isNotEmpty()) {
                PulseDrawnBoardView(cards = drawnCards, tabs = drawnTabs)
            }
        }
    }
}

/** Renders a drawn rich-card board payload inside a Pulse card via [CardBoardView]. */
@Composable
internal fun PulseDrawnBoardView(
    cards: List<RichCard>,
    modifier: Modifier = Modifier,
    tabs: Boolean = false,
) {
    if (cards.isEmpty()) return
    CardBoardView(cards = cards, tabs = tabs, modifier = modifier.fillMaxWidth())
}

/** Tinted calendar badge column down the leading edge of a framed `date` card. */
@Composable
internal fun PulseDateColumn(
    dayEpochMs: Long,
    tint: Color,
    modifier: Modifier = Modifier,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = formattingLocale(),
) {
    val zdt = Instant.ofEpochMilli(dayEpochMs).atZone(zone)
    val weekday = DateTimeFormatter.ofPattern("EEE", locale).format(zdt).uppercase(locale)
    val dayNum = zdt.dayOfMonth.toString()
    val month = DateTimeFormatter.ofPattern("MMM", locale).format(zdt).uppercase(locale)
    val fullDate = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", locale).format(zdt)
    val darkerStop = Color(
        red = (tint.red * 0.80f).coerceIn(0f, 1f),
        green = (tint.green * 0.80f).coerceIn(0f, 1f),
        blue = (tint.blue * 0.80f).coerceIn(0f, 1f),
        alpha = 1f,
    )

    Column(
        modifier = modifier
            .widthIn(min = 74.dp)
            .background(Brush.verticalGradient(listOf(tint, darkerStop)))
            .padding(horizontal = 10.dp, vertical = 14.dp)
            .clearAndSetSemantics { contentDescription = fullDate },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = weekday,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = Color.White.copy(alpha = 0.88f),
        )
        Text(
            text = dayNum,
            style = MaterialTheme.typography.headlineMedium.tabularNumbers(),
            fontWeight = FontWeight.Bold,
            color = Color.White,
        )
        Text(
            text = month,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = Color.White.copy(alpha = 0.88f),
        )
    }
}

@Composable
private fun DateLineView(
    body: PulseLookBody.Date,
    tint: Color,
    framed: Boolean,
    nowEpochMs: Long,
    zone: ZoneId,
) {
    val locale = formattingLocale()
    val title = listOf(body.whose, body.what).filter { it.isNotEmpty() }.joinToString(" · ")
    val datePart = if (framed) {
        ""
    } else {
        DateTimeFormatter.ofPattern("EEE, MMM d", locale)
            .format(Instant.ofEpochMilli(body.day).atZone(zone))
    }
    val rel = PulseText.relativeDay(body.day, nowEpochMs, zone)
    val combined = listOf(datePart, title, rel).filter { it.isNotEmpty() }.joinToString(" · ")
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Event,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = combined,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = tint,
        )
    }
}

@Composable
private fun DueCountdownView(
    body: PulseLookBody.Due,
    tint: Color,
    nowEpochMs: Long,
    zone: ZoneId,
) {
    val locale = formattingLocale()
    val by = if (body.hasTime) body.due else PulseText.endOfDay(body.due, zone)
    val late = by < nowEpochMs
    val dueZdt = Instant.ofEpochMilli(body.due).atZone(zone)
    val noticed = body.noticed?.takeIf { n ->
        val noticedDate = Instant.ofEpochMilli(n).atZone(zone).toLocalDate()
        by > n && noticedDate != dueZdt.toLocalDate()
    }
    val progress = when {
        noticed != null && by > noticed -> ((nowEpochMs - noticed).toFloat() / (by - noticed).toFloat()).coerceIn(0f, 1f)
        late -> 1f
        else -> 0.5f
    }
    val dueText = DateTimeFormatter.ofPattern(
        if (body.hasTime) "EEE, MMM d, HH:mm" else "EEE, MMM d",
        locale,
    ).format(dueZdt)
    val rel = PulseText.relativeDay(body.due, nowEpochMs, zone)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(tint.copy(alpha = 0.14f))
                    .border(0.5.dp, tint.copy(alpha = 0.34f), RoundedCornerShape(50))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = if (late) Icons.Rounded.WarningAmber else Icons.Rounded.Schedule,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = rel,
                    style = MaterialTheme.typography.titleSmall.tabularNumbers(),
                    fontWeight = FontWeight.Bold,
                    color = tint,
                )
            }
            Text(
                text = dueText,
                style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                color = ConduitColors.TextSecondary,
            )
        }
        if (noticed != null) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape),
                color = tint,
                trackColor = tint.copy(alpha = 0.18f),
            )
        }
    }
}

@Composable
private fun RunsBandView(body: PulseLookBody.Runs, tint: Color) {
    val shown = body.results.takeLast(10)
    val failed = body.results.count { !it }
    val summary = listOf(
        body.job,
        trf("Runs: %s", body.results.size),
        trf("Failed: %s", failed),
    ).filter { it.isNotEmpty() }.joinToString(" · ")

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clearAndSetSemantics {},
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            shown.forEach { ok ->
                val dotColor = if (ok) ConduitColors.Success else ConduitColors.Error
                Box(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .widthIn(min = 16.dp, max = 32.dp)
                        .height(16.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(dotColor.copy(alpha = 0.22f))
                        .border(1.dp, dotColor.copy(alpha = 0.65f), RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                }
            }
        }
        Text(
            text = summary,
            style = MaterialTheme.typography.labelMedium.tabularNumbers(),
            fontWeight = FontWeight.SemiBold,
            color = tint,
        )
    }
}

@Composable
private fun PromiseLookView(body: PulseLookBody.Promise, tint: Color) {
    val details = listOf(body.person, body.place, body.whenSaid)
        .filter { it.isNotEmpty() }
        .joinToString(" · ")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(14.dp))
            .background(tint.copy(alpha = 0.08f))
            .padding(end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(3.5.dp)
                .fillMaxHeight()
                .background(tint),
        )
        Column(
            modifier = Modifier.weight(1f).padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.FormatQuote,
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(18.dp).clearAndSetSemantics {},
                )
                Text(
                    text = body.said,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = ConduitColors.TextPrimary,
                )
            }
            if (details.isNotEmpty()) {
                Text(
                    text = details,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = tint,
                )
            }
        }
    }
}

@Composable
private fun StatusStripView(body: PulseLookBody.Status, tint: Color) {
    val stateTitle = when (body.state) {
        PulseLookState.OK -> tr("OK")
        PulseLookState.WARN -> tr("Warning")
        PulseLookState.FAIL -> tr("Failing")
    }
    val icon = when (body.state) {
        PulseLookState.OK -> Icons.Rounded.CheckCircle
        PulseLookState.WARN -> Icons.Rounded.WarningAmber
        PulseLookState.FAIL -> Icons.Rounded.Cancel
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.16f))
                .border(1.dp, tint.copy(alpha = 0.36f), CircleShape)
                .clearAndSetSemantics {},
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stateTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = tint,
            )
            if (body.label.isNotEmpty()) {
                Text(
                    text = body.label,
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun StepsChecklistView(body: PulseLookBody.Steps, tint: Color) {
    val currentName = body.names.getOrElse(body.at) { "" }
    val spoken = trf("Step %s of %s · %s", body.at + 1, body.names.size, currentName)
    val progress = if (body.names.isEmpty()) 0f else ((body.at + 1).toFloat() / body.names.size.toFloat()).coerceIn(0f, 1f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(ConduitColors.CardFill)
            .border(0.5.dp, ConduitColors.CardStroke, RoundedCornerShape(14.dp))
            .padding(12.dp)
            .clearAndSetSemantics { contentDescription = spoken },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .clip(CircleShape),
                color = tint,
                trackColor = tint.copy(alpha = 0.16f),
            )
            Text(
                text = "${(body.at + 1).coerceAtMost(body.names.size)}/${body.names.size}",
                style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                color = tint,
            )
        }
        body.names.forEachIndexed { index, name ->
            val done = index < body.at
            val active = index == body.at
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = when {
                        done -> Icons.Rounded.CheckCircle
                        active -> Icons.Rounded.PlayCircle
                        else -> Icons.Rounded.RadioButtonUnchecked
                    },
                    contentDescription = null,
                    tint = if (index <= body.at) tint else ConduitColors.TextTertiary,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    textDecoration = if (done) TextDecoration.LineThrough else TextDecoration.None,
                    color = when {
                        active -> ConduitColors.TextPrimary
                        done -> ConduitColors.TextTertiary
                        else -> ConduitColors.TextSecondary
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NumberMetricView(body: PulseLookBody.Number, tint: Color) {
    val locale = formattingLocale()
    val danger = ConduitColors.Error
    val move = numberMove(body.value, body.was, body.better)
    val movedColor = when (move) {
        PulseLookMove.GOOD -> ConduitColors.Success
        PulseLookMove.BAD -> danger
        PulseLookMove.UNSAID, null -> ConduitColors.TextSecondary
    }
    val past = isPastLimit(body.value, body.limit, body.better)

    Column(
        modifier = Modifier.semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formatPulseAmount(body.value, body.unit, locale),
                style = MaterialTheme.typography.headlineMedium.tabularNumbers(),
                fontWeight = FontWeight.Bold,
                color = tint,
            )
            val prev = body.was
            if (prev != null && prev != body.value) {
                val spoken = spokenNumberChange(body.value, prev, body.unit, move ?: PulseLookMove.UNSAID, locale)
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(movedColor.copy(alpha = 0.14f))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                        .clearAndSetSemantics { contentDescription = spoken },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = if (body.value > prev) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                        contentDescription = null,
                        tint = movedColor,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = formatPulseAmount(prev, body.unit, locale),
                        style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                        fontWeight = FontWeight.SemiBold,
                        color = movedColor,
                    )
                }
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = body.label,
                style = MaterialTheme.typography.bodySmall,
                color = ConduitColors.TextSecondary,
            )
            val limit = body.limit
            if (limit != null) {
                val formattedLimit = formatPulseAmount(limit, body.unit, locale)
                val spokenLim = if (past) {
                    trf("Past the limit of %s", formattedLimit)
                } else {
                    trf("Limit %s", formattedLimit)
                }
                val badgeColor = if (past) danger else ConduitColors.TextSecondary
                Text(
                    text = trf("Limit %s", formattedLimit),
                    style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                    color = badgeColor,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(badgeColor.copy(alpha = 0.12f))
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                        .clearAndSetSemantics { contentDescription = spokenLim },
                )
            }
        }
    }
}

@Composable
private fun WaitingLookView(
    body: PulseLookBody.Waiting,
    tint: Color,
    nowEpochMs: Long,
    zone: ZoneId,
) {
    val locale = formattingLocale()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.HourglassTop,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = body.person,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = tint,
            )
            Text(
                text = body.what,
                style = MaterialTheme.typography.bodyMedium,
                color = ConduitColors.TextPrimary,
            )
            val since = body.since
            if (since != null) {
                val formatted = DateTimeFormatter.ofPattern("EEE, MMM d", locale)
                    .format(Instant.ofEpochMilli(since).atZone(zone))
                val rel = PulseText.relativeDay(since, nowEpochMs, zone)
                Text(
                    text = trf("Since %s · %s", formatted, rel),
                    style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                    fontWeight = FontWeight.SemiBold,
                    color = tint,
                )
            }
        }
    }
}

@Composable
private fun FoundLookView(body: PulseLookBody.Found, tint: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = body.answer,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = tint,
            )
            Text(
                text = trf("You asked: %s · %s", body.asked, body.place),
                style = MaterialTheme.typography.bodySmall,
                color = ConduitColors.TextSecondary,
            )
        }
    }
}

/** Structured morning/daily brief sections (`summary`, `Today`, `Still open`, `held`). */
@Composable
internal fun PulseBriefPartsView(
    brief: PulseLookBody.Brief,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (brief.summary.isNotEmpty()) {
            Text(
                text = brief.summary,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = ConduitColors.TextPrimary,
            )
        }
        if (brief.today.isNotEmpty()) {
            BriefBulletSection(title = tr("Today"), count = brief.today.size, lines = brief.today)
        }
        if (brief.open.isNotEmpty()) {
            BriefBulletSection(title = tr("Still open"), count = brief.open.size, lines = brief.open)
        }
        if (brief.held > 0) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(ConduitColors.Scheduled.copy(alpha = 0.12f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.NightsStay,
                    contentDescription = null,
                    tint = ConduitColors.Scheduled,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = trf("Held for this morning: %s", brief.held),
                    style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                    color = ConduitColors.Scheduled,
                )
            }
        }
    }
}

@Composable
private fun BriefBulletSection(title: String, count: Int, lines: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = ConduitColors.Accent,
                modifier = Modifier.semantics { heading() },
            )
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                color = ConduitColors.Accent,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(ConduitColors.Accent.copy(alpha = 0.14f))
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
        lines.forEach { line ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 8.dp)
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(ConduitColors.Accent.copy(alpha = 0.70f)),
                )
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ConduitColors.TextPrimary,
                )
            }
        }
    }
}

private fun numberMove(value: Double, was: Double?, better: PulseBetter?): PulseLookMove? {
    val prev = was ?: return null
    if (prev == value) return null
    val dir = better ?: return PulseLookMove.UNSAID
    return if ((value > prev) == (dir == PulseBetter.UP)) PulseLookMove.GOOD else PulseLookMove.BAD
}

private fun isPastLimit(value: Double, limit: Double?, better: PulseBetter?): Boolean {
    val lim = limit ?: return false
    val dir = better ?: return false
    return if (dir == PulseBetter.DOWN) value > lim else value < lim
}

private fun formatPulseAmount(value: Double, unit: String, locale: Locale): String {
    val fmt = NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 0
        maximumFractionDigits = 2
    }
    val num = fmt.format(value)
    if (unit.isEmpty()) return num
    return if (unit == "%" || unit.startsWith("°")) "$num$unit" else "$num $unit"
}

private fun spokenNumberChange(
    value: Double,
    was: Double,
    unit: String,
    move: PulseLookMove,
    locale: Locale,
): String {
    val from = formatPulseAmount(was, unit, locale)
    return if (value > was) {
        when (move) {
            PulseLookMove.GOOD -> trf("Up from %s, better", from)
            PulseLookMove.BAD -> trf("Up from %s, worse", from)
            PulseLookMove.UNSAID -> trf("Up from %s", from)
        }
    } else {
        when (move) {
            PulseLookMove.GOOD -> trf("Down from %s, better", from)
            PulseLookMove.BAD -> trf("Down from %s, worse", from)
            PulseLookMove.UNSAID -> trf("Down from %s", from)
        }
    }
}
