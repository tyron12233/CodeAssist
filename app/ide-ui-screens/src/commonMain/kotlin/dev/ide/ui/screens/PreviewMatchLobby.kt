package dev.ide.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.match_cancel
import dev.ide.ui.generated.resources.match_find
import dev.ide.ui.generated.resources.match_first_round
import dev.ide.ui.generated.resources.match_hero_title
import dev.ide.ui.generated.resources.match_how_title
import dev.ide.ui.generated.resources.match_no_targets
import dev.ide.ui.generated.resources.match_played
import dev.ide.ui.generated.resources.match_rank_builder
import dev.ide.ui.generated.resources.match_rank_crafter
import dev.ide.ui.generated.resources.match_rank_doodler
import dev.ide.ui.generated.resources.match_rank_next
import dev.ide.ui.generated.resources.match_rank_pixel_perfect
import dev.ide.ui.generated.resources.match_rank_sketcher
import dev.ide.ui.generated.resources.match_rank_top
import dev.ide.ui.generated.resources.match_rating
import dev.ide.ui.generated.resources.match_retry
import dev.ide.ui.generated.resources.match_search_elapsed
import dev.ide.ui.generated.resources.match_search_ghost_in
import dev.ide.ui.generated.resources.match_search_ghost_now
import dev.ide.ui.generated.resources.match_searching
import dev.ide.ui.generated.resources.match_sign_in
import dev.ide.ui.generated.resources.match_step_build
import dev.ide.ui.generated.resources.match_step_build_detail
import dev.ide.ui.generated.resources.match_step_match
import dev.ide.ui.generated.resources.match_step_match_detail
import dev.ide.ui.generated.resources.match_step_study
import dev.ide.ui.generated.resources.match_step_study_detail
import dev.ide.ui.generated.resources.match_target
import dev.ide.ui.generated.resources.match_tip_1
import dev.ide.ui.generated.resources.match_tip_2
import dev.ide.ui.generated.resources.match_tip_3
import dev.ide.ui.generated.resources.match_tip_4
import dev.ide.ui.generated.resources.match_tip_label
import dev.ide.ui.generated.resources.match_unsupported
import dev.ide.ui.generated.resources.match_vs
import dev.ide.ui.generated.resources.match_win_rate
import dev.ide.ui.generated.resources.match_won
import dev.ide.ui.generated.resources.match_you
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.platform.nowMillis
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Symbol
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** The ladder's named steps: where a rating sits, and how far the next step is. */
internal enum class MatchRank(val from: Int, val label: StringResource) {
    DOODLER(0, Res.string.match_rank_doodler),
    SKETCHER(900, Res.string.match_rank_sketcher),
    BUILDER(1100, Res.string.match_rank_builder),
    CRAFTER(1300, Res.string.match_rank_crafter),
    PIXEL_PERFECT(1500, Res.string.match_rank_pixel_perfect);

    val next: MatchRank? get() = entries.getOrNull(ordinal + 1)

    /** How far [rating] is through this rank, 0..1 (1 at the top rank). */
    fun progress(rating: Int): Float {
        val to = next?.from ?: return 1f
        return ((rating - from).toFloat() / (to - from)).coerceIn(0f, 1f)
    }

    companion object {
        fun of(rating: Int): MatchRank = entries.last { rating >= it.from }
    }
}

/**
 * The lobby: what the game is, shown rather than said (an attempt filling in beside its target), where the
 * player stands, and one button.
 */
@Composable
internal fun MatchLobby(state: PreviewMatchState, supported: Boolean, signedIn: Boolean, onSignIn: () -> Unit, onFind: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        VersusHero()
        if (signedIn && state.standing.error == null) RankCard(state.standing.rating, state.standing.played, state.standing.won)
        HowItGoes()

        val blocked = when {
            !supported -> stringResource(Res.string.match_unsupported)
            signedIn && state.standing.error == null && state.standing.targets == 0 -> stringResource(Res.string.match_no_targets)
            else -> null
        }
        (blocked ?: state.error)?.let {
            Text(
                it, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
                color = if (blocked != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            )
        }
        when {
            !supported -> Unit
            !signedIn -> Button(onClick = onSignIn, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(stringResource(Res.string.match_sign_in)) }
            state.warmFailed -> OutlinedButton(onClick = state::open, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(stringResource(Res.string.match_retry)) }
            else -> Button(onClick = onFind, enabled = state.canSearch && blocked == null, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                Symbol(CaSymbols.bolt, contentDescription = null, size = 22.dp, filled = true)
                Text(stringResource(Res.string.match_find), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** Two little phones: an attempt that keeps building itself toward the target next to it, and a score that climbs. */
@Composable
private fun VersusHero() {
    val loop = rememberInfiniteTransition()
    // Builds for most of the cycle, then holds the finished screen for a beat before starting over.
    val t by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(5200, easing = LinearEasing), RepeatMode.Restart))
    val built = (t / 0.72f).coerceIn(0f, 1f)
    val bob by loop.animateFloat(-1f, 1f, infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Reverse))
    val shape = RoundedCornerShape(Ca.radius.xl)
    val primary = MaterialTheme.colorScheme.primary
    val tertiary = MaterialTheme.colorScheme.tertiary

    Column(
        Modifier.fillMaxWidth().clip(shape)
            .background(Brush.verticalGradient(listOf(primary.copy(alpha = 0.16f), MaterialTheme.colorScheme.surfaceContainerLow)))
            .padding(horizontal = 20.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            stringResource(Res.string.match_hero_title),
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            HeroPhone(stringResource(Res.string.match_you), "${(built * 96).toInt()}%", primary, Modifier.graphicsLayer { translationY = bob * 4.dp.toPx(); rotationZ = -4f }) {
                miniScreen(built, Color(0xFF3F51B5))
            }
            Box(Modifier.size(44.dp).clip(CircleShape).background(primary), contentAlignment = Alignment.Center) {
                Text(stringResource(Res.string.match_vs), color = MaterialTheme.colorScheme.onPrimary, fontWeight = FontWeight.Black, fontSize = 15.sp)
            }
            HeroPhone(stringResource(Res.string.match_target), "100%", tertiary, Modifier.graphicsLayer { translationY = -bob * 4.dp.toPx(); rotationZ = 4f }) {
                miniScreen(1f, Color(0xFF3F51B5))
            }
        }
    }
}

@Composable
private fun HeroPhone(label: String, score: String, accent: Color, modifier: Modifier, screen: DrawScope.() -> Unit) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Canvas(
            Modifier.size(width = 104.dp, height = 150.dp).clip(RoundedCornerShape(14.dp)).background(Color.White),
            onDraw = screen,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                score,
                Modifier.clip(RoundedCornerShape(Ca.radius.pill)).background(accent.copy(alpha = 0.22f)).padding(horizontal = 8.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = accent,
            )
        }
    }
}

/**
 * A profile card in miniature, drawn up to [built] (0..1): the avatar, two lines of text, a card and a button
 * arrive one after another, each growing in as its turn comes.
 */
private fun DrawScope.miniScreen(built: Float, accent: Color) {
    val w = size.width
    val pad = w * 0.12f
    /** How far piece [index] of [of] has grown, 0..1. */
    fun grown(index: Int, of: Int = 5): Float = ((built * of) - index).coerceIn(0f, 1f)
    val ink = Color(0xFF1B1B1F)
    val soft = Color(0xFFB9BBC6)
    val avatar = w * 0.11f
    val top = pad + avatar

    grown(0).let { g -> if (g > 0f) drawCircle(accent, avatar * g, Offset(pad + avatar, top)) }
    grown(1).let { g -> if (g > 0f) drawRoundRect(ink, Offset(pad + avatar * 2 + w * 0.06f, top - w * 0.07f), Size(w * 0.40f * g, w * 0.055f), CornerRadius(w * 0.03f)) }
    grown(2).let { g -> if (g > 0f) drawRoundRect(soft, Offset(pad + avatar * 2 + w * 0.06f, top + w * 0.03f), Size(w * 0.28f * g, w * 0.045f), CornerRadius(w * 0.03f)) }
    val cardTop = top + avatar + w * 0.10f
    grown(3).let { g -> if (g > 0f) drawRoundRect(Color(0xFFE8EAF6), Offset(pad, cardTop), Size((w - pad * 2) * g, w * 0.36f), CornerRadius(w * 0.07f)) }
    val buttonTop = cardTop + w * 0.36f + w * 0.09f
    grown(4).let { g -> if (g > 0f) drawRoundRect(accent, Offset(pad, buttonTop), Size((w - pad * 2) * g, w * 0.15f), CornerRadius(w * 0.075f)) }
}

/** Where the player stands: the rank's name, the number behind it, and the distance to the next rank. */
@Composable
private fun RankCard(rating: Int, played: Int, won: Int) {
    val rank = MatchRank.of(rating)
    val primary = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceContainerHighest
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.lg)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // The rating inside a ring that fills as the next rank gets closer.
        Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.fillMaxSize()) {
                val stroke = Stroke(8.dp.toPx(), cap = StrokeCap.Round)
                val inset = stroke.width / 2
                val arc = Size(size.width - stroke.width, size.height - stroke.width)
                drawArc(track, -90f, 360f, false, Offset(inset, inset), arc, style = stroke)
                drawArc(primary, -90f, 360f * rank.progress(rating).coerceAtLeast(0.02f), false, Offset(inset, inset), arc, style = stroke)
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(rating.toString(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(Res.string.match_rating), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Symbol(CaSymbols.star, contentDescription = null, size = 20.dp, tint = primary, filled = true)
                Text(stringResource(rank.label), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
            }
            val next = rank.next
            Text(
                if (next == null) stringResource(Res.string.match_rank_top)
                else stringResource(Res.string.match_rank_next, next.from - rating, stringResource(next.label)),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (played == 0) {
                Text(stringResource(Res.string.match_first_round), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                    Chip("$played ${stringResource(Res.string.match_played).lowercase()}")
                    Chip("$won ${stringResource(Res.string.match_won).lowercase()}")
                    Chip(stringResource(Res.string.match_win_rate, won * 100 / played), strong = true)
                }
            }
        }
    }
}

@Composable
private fun Chip(text: String, strong: Boolean = false) {
    Text(
        text,
        Modifier.clip(RoundedCornerShape(Ca.radius.pill))
            .background(if (strong) MaterialTheme.colorScheme.primary.copy(alpha = 0.20f) else MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelMedium,
        color = if (strong) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
    )
}

@Composable
private fun HowItGoes() {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(Res.string.match_how_title), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.outline)
        // As tall as the tallest of the three, so a shorter line of text does not leave one card stubby.
        Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Step(1, CaSymbols.visibility, stringResource(Res.string.match_step_study), stringResource(Res.string.match_step_study_detail), Modifier.weight(1f))
            Step(2, CaSymbols.edit, stringResource(Res.string.match_step_build), stringResource(Res.string.match_step_build_detail), Modifier.weight(1f))
            Step(3, CaSymbols.checkCircle, stringResource(Res.string.match_step_match), stringResource(Res.string.match_step_match_detail), Modifier.weight(1f))
        }
    }
}

@Composable
private fun Step(number: Int, glyph: Char, title: String, detail: String, modifier: Modifier) {
    Column(
        modifier.fillMaxHeight().clip(RoundedCornerShape(Ca.radius.lg)).background(MaterialTheme.colorScheme.surfaceContainerLow).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(22.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                Text(number.toString(), color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Black)
            }
            Symbol(glyph, contentDescription = null, size = 18.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/**
 * Looking for an opponent: the player on one side sending out a pulse, an empty seat on the other, how long it
 * has been, when a recorded run takes the seat, and something to read meanwhile.
 */
@Composable
internal fun MatchSearching(state: PreviewMatchState) {
    val loop = rememberInfiniteTransition()
    val pulse by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(1700, easing = LinearEasing), RepeatMode.Restart))
    val spin by loop.animateFloat(0f, 360f, infiniteRepeatable(tween(6000, easing = LinearEasing), RepeatMode.Restart))
    val march by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart))
    val primary = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.outline

    // A clock for the two countdowns, and a tip that changes every few seconds.
    var now by remember { mutableStateOf(nowMillis()) }
    LaunchedEffect(Unit) { while (true) { now = nowMillis(); delay(250) } }
    val elapsed = if (state.searchingSinceMs == 0L) 0L else (now - state.searchingSinceMs).coerceAtLeast(0)
    val toGhost = state.msToGhost(now)
    val tips = listOf(Res.string.match_tip_1, Res.string.match_tip_2, Res.string.match_tip_3, Res.string.match_tip_4)
    val tip = tips[((elapsed / 4000) % tips.size).toInt()]

    Column(
        Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
    ) {
        Row(Modifier.fillMaxWidth().height(170.dp), verticalAlignment = Alignment.CenterVertically) {
            // You: a solid seat, with rings going out from it.
            Box(Modifier.size(130.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    for (ring in 0 until 3) {
                        val p = (pulse + ring / 3f) % 1f
                        drawCircle(primary.copy(alpha = (1f - p) * 0.45f), radius = 34.dp.toPx() + p * 30.dp.toPx(), style = Stroke(2.dp.toPx()))
                    }
                }
                Box(Modifier.size(68.dp).clip(CircleShape).background(primary), contentAlignment = Alignment.Center) {
                    Symbol(CaSymbols.person, contentDescription = null, size = 34.dp, tint = MaterialTheme.colorScheme.onPrimary, filled = true)
                }
            }
            // The line between the seats, its dashes walking toward the empty one.
            Canvas(Modifier.weight(1f).height(4.dp)) {
                val dash = 10.dp.toPx()
                drawLine(
                    outline, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), strokeWidth = 3.dp.toPx(), cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(dash, dash), -march * dash * 2),
                )
            }
            // Them: an empty seat, its dashed edge turning while it waits to be filled.
            Box(Modifier.size(130.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(72.dp).rotate(spin)) {
                    drawCircle(outline, style = Stroke(3.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(9.dp.toPx(), 7.dp.toPx()))))
                }
                Symbol(CaSymbols.search, contentDescription = null, size = 30.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Text(stringResource(Res.string.match_searching), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.onSurface)
        Text(
            stringResource(Res.string.match_search_elapsed, "${elapsed / 60_000}:${((elapsed / 1000) % 60).toString().padStart(2, '0')}"),
            style = MaterialTheme.typography.labelLarge, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            if (toGhost > 0) stringResource(Res.string.match_search_ghost_in, ((toGhost + 999) / 1000).toInt()) else stringResource(Res.string.match_search_ghost_now),
            Modifier.clip(RoundedCornerShape(Ca.radius.pill)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(horizontal = 14.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface,
        )

        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.lg)).background(MaterialTheme.colorScheme.surfaceContainerLow).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Symbol(CaSymbols.bolt, contentDescription = null, size = 16.dp, tint = primary, filled = true)
                Text(stringResource(Res.string.match_tip_label), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = primary)
            }
            Text(stringResource(tip), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }

        TextButton(onClick = state::cancel) { Text(stringResource(Res.string.match_cancel)) }
    }
}
