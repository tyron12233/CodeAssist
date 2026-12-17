package dev.ide.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ide.ui.backend.UiMatchOutcome
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.match_again
import dev.ide.ui.generated.resources.match_draw_detail
import dev.ide.ui.generated.resources.match_draw_title
import dev.ide.ui.generated.resources.match_hide_their_code
import dev.ide.ui.generated.resources.match_lost_buzzer
import dev.ide.ui.generated.resources.match_lost_knockout
import dev.ide.ui.generated.resources.match_lost_title
import dev.ide.ui.generated.resources.match_rank_next
import dev.ide.ui.generated.resources.match_rank_top
import dev.ide.ui.generated.resources.match_rank_up
import dev.ide.ui.generated.resources.match_friendly
import dev.ide.ui.generated.resources.match_rating
import dev.ide.ui.generated.resources.match_show_their_code
import dev.ide.ui.generated.resources.match_won_buzzer
import dev.ide.ui.generated.resources.match_won_knockout
import dev.ide.ui.generated.resources.match_won_title
import dev.ide.ui.generated.resources.match_you
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide
import dev.ide.ui.theme.Symbol
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * How the round ended, played out rather than stated: the verdict lands, the two scores race up to where they
 * finished, the rating rolls to its new value, and a win throws confetti. Everything here is drawn from the
 * finished round as the server settled it; nothing is decided on this screen.
 */
@Composable
internal fun MatchResult(state: PreviewMatchState, opponent: String) {
    val match = state.match
    val outcome = match.outcome
    val won = outcome == UiMatchOutcome.YOU
    val knockout = maxOf(match.you.percent, match.opponent.percent) >= match.winAt

    // One timeline for the whole reveal: the verdict first, then the scores, then the rating.
    val verdict = remember(match.matchId) { Animatable(0f) }
    val scores = remember(match.matchId) { Animatable(0f) }
    val rating = remember(match.matchId) { Animatable(0f) }
    LaunchedEffect(match.matchId) {
        launch { verdict.animateTo(1f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow)) }
        delay(250)
        scores.animateTo(1f, tween(1100, easing = FastOutSlowInEasing))
        rating.animateTo(1f, tween(900, easing = FastOutSlowInEasing))
    }

    Box(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Verdict(outcome, knockout, opponent, verdict.value)
            ScoreDuel(
                you = match.you.percent, them = match.opponent.percent, winAt = match.winAt,
                opponent = opponent, progress = scores.value, youWon = won, theyWon = outcome == UiMatchOutcome.OPPONENT,
            )
            val before = match.you.rating
            val after = match.you.ratingAfter
            if (!match.rated) {
                Text(
                    stringResource(Res.string.match_friendly), Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (before != null && after != null) {
                RatingRoll(before, after, rating.value)
            }
            match.opponent.source?.takeIf { it.isNotBlank() }?.let { TheirCode(it) }
            Button(onClick = state::rematch, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Symbol(CaSymbols.bolt, contentDescription = null, size = 22.dp, filled = true)
                Text(stringResource(Res.string.match_again), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
        }
        if (won) Confetti(match.matchId, Modifier.matchParentSize())
    }
}

/** The headline, arriving with a bounce, and one line on how it was decided. */
@Composable
private fun Verdict(outcome: UiMatchOutcome?, knockout: Boolean, opponent: String, shown: Float) {
    val won = outcome == UiMatchOutcome.YOU
    val lost = outcome == UiMatchOutcome.OPPONENT
    val tone = when {
        won -> MaterialTheme.colorScheme.primary
        lost -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Row(
        Modifier.graphicsLayer { alpha = shown.coerceIn(0f, 1f); scaleX = 0.7f + 0.3f * shown; scaleY = 0.7f + 0.3f * shown },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(56.dp).clip(CircleShape).background(tone.copy(alpha = 0.20f)), contentAlignment = Alignment.Center) {
            Symbol(
                when { won -> CaSymbols.star; lost -> CaSymbols.rocketLaunch; else -> CaSymbols.checkCircle },
                contentDescription = null, size = 30.dp, tint = tone, filled = true,
            )
        }
        Column {
            Text(
                stringResource(when { won -> Res.string.match_won_title; lost -> Res.string.match_lost_title; else -> Res.string.match_draw_title }),
                style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Black, color = tone,
            )
            Text(
                when {
                    won -> stringResource(if (knockout) Res.string.match_won_knockout else Res.string.match_won_buzzer)
                    lost -> stringResource(if (knockout) Res.string.match_lost_knockout else Res.string.match_lost_buzzer, opponent)
                    else -> stringResource(Res.string.match_draw_detail)
                },
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Both final scores counting up side by side, each over a bar racing to the same number. */
@Composable
private fun ScoreDuel(you: Int, them: Int, winAt: Int, opponent: String, progress: Float, youWon: Boolean, theyWon: Boolean) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.lg)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ScoreColumn(stringResource(Res.string.match_you), you, winAt, progress, MaterialTheme.colorScheme.primary, youWon, Modifier.weight(1f))
        ScoreColumn(opponent, them, winAt, progress, MaterialTheme.colorScheme.tertiary, theyWon, Modifier.weight(1f))
    }
}

@Composable
private fun ScoreColumn(name: String, percent: Int, winAt: Int, progress: Float, color: Color, winner: Boolean, modifier: Modifier) {
    val shown = (percent * progress).roundToInt()
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val mark = MaterialTheme.colorScheme.outline
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            // The winner's mark appears once their number has finished climbing.
            if (winner && progress >= 1f) Symbol(CaSymbols.star, contentDescription = null, size = 16.dp, tint = color, filled = true)
        }
        Text("$shown%", fontSize = 40.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, color = if (winner) color else MaterialTheme.colorScheme.onSurface)
        Canvas(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(Ca.radius.pill))) {
            drawRect(track)
            drawRect(color, size = Size(size.width * shown.coerceIn(0, 100) / 100f, size.height))
            val x = size.width * winAt / 100f
            drawLine(mark, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2.dp.toPx())
        }
    }
}

/** The rating rolling from what it was to what it is, the change beside it, and the rank it now sits in. */
@Composable
private fun RatingRoll(before: Int, after: Int, progress: Float) {
    val shown = before + ((after - before) * progress).roundToInt()
    val delta = after - before
    val up = delta > 0
    val tone = when { up -> MaterialTheme.colorScheme.primary; delta < 0 -> MaterialTheme.colorScheme.error; else -> MaterialTheme.colorScheme.outline }
    val rank = MatchRank.of(shown)
    val rankedUp = MatchRank.of(after).ordinal > MatchRank.of(before).ordinal
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    val primary = MaterialTheme.colorScheme.primary

    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.lg)).background(MaterialTheme.colorScheme.surfaceContainerLow).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(Res.string.match_rating), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
                Text(shown.toString(), fontSize = 30.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface)
            }
            Text(
                (if (delta > 0) "+" else "") + delta.toString(),
                Modifier.graphicsLayer { val pop = 0.8f + 0.2f * progress; scaleX = pop; scaleY = pop }
                    .clip(RoundedCornerShape(Ca.radius.pill)).background(tone.copy(alpha = 0.20f)).padding(horizontal = 14.dp, vertical = 6.dp),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace, color = tone,
            )
        }
        // The rank's own bar, moving with the number, so a point gained is seen as ground gained.
        Canvas(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(Ca.radius.pill))) {
            drawRect(track)
            drawRect(primary, size = Size(size.width * rank.progress(shown), size.height))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Symbol(CaSymbols.star, contentDescription = null, size = 16.dp, tint = primary, filled = true)
            val next = rank.next
            Text(
                when {
                    rankedUp && progress >= 1f -> stringResource(Res.string.match_rank_up, stringResource(rank.label))
                    next == null -> "${stringResource(rank.label)} · ${stringResource(Res.string.match_rank_top)}"
                    else -> "${stringResource(rank.label)} · ${stringResource(Res.string.match_rank_next, next.from - shown, stringResource(next.label))}"
                },
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (rankedUp && progress >= 1f) FontWeight.Bold else FontWeight.Normal,
                color = if (rankedUp && progress >= 1f) primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The other side's final code, folded away until asked for: the result comes first. */
@Composable
private fun TheirCode(code: String) {
    var open by remember { mutableStateOf(false) }
    Column {
        TextButton(onClick = { open = !open }) {
            Text(stringResource(if (open) Res.string.match_hide_their_code else Res.string.match_show_their_code))
        }
        AnimatedVisibility(open) {
            Text(
                code,
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.md)).background(Ide.colors.editorBg).padding(12.dp),
                style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

/**
 * A burst of paper from the top of the result, for a win: thrown outward, slowed by the air, falling and turning,
 * gone after a few seconds. The pieces are worked out from their index, so there is no random state to keep and
 * the burst is the same every time.
 */
@Composable
private fun Confetti(key: Any?, modifier: Modifier) {
    var seconds by remember(key) { mutableFloatStateOf(0f) }
    LaunchedEffect(key) {
        val start = withFrameNanos { it }
        while (seconds < CONFETTI_SECONDS) seconds = (withFrameNanos { it } - start) / 1_000_000_000f
    }
    if (seconds >= CONFETTI_SECONDS) return
    val colors = listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.secondary, Color.White)
    Canvas(modifier) {
        val fade = ((CONFETTI_SECONDS - seconds) / 0.8f).coerceIn(0f, 1f)
        for (i in 0 until CONFETTI_PIECES) {
            // A cheap, fixed scatter: each piece gets its own direction, speed, size and spin from its index.
            val a = frac(sin(i * 12.9898f) * 43758.547f)
            val b = frac(sin(i * 78.233f) * 12543.123f)
            val c = frac(sin(i * 39.425f) * 96321.871f)
            val angle = (-PI / 2 + (a - 0.5f) * PI * 0.9f).toFloat()
            val speed = size.width * (0.55f + b * 0.75f)
            // Thrown hard, slowed quickly: most of the distance is covered in the first half second.
            val thrown = 1f - (1f / (1f + seconds * 3.2f))
            val x = size.width / 2 + cos(angle) * speed * thrown + sin(seconds * 2.4f + i) * 10.dp.toPx()
            val y = size.height * 0.10f + sin(angle) * speed * 0.55f * thrown + (seconds * seconds) * size.height * 0.11f * (0.6f + c * 0.8f)
            val w = (5f + c * 6f).dp.toPx()
            rotate(degrees = (a * 360f + seconds * (180f + b * 360f)), pivot = Offset(x, y)) {
                drawRoundRect(colors[i % colors.size].copy(alpha = fade), Offset(x - w / 2, y - w * 0.3f), Size(w, w * 0.6f), CornerRadius(w * 0.15f))
            }
        }
    }
}

private fun frac(v: Float): Float = v - kotlin.math.floor(v)

private const val CONFETTI_PIECES = 70
private const val CONFETTI_SECONDS = 3.6f
