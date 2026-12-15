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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.match_card_action
import dev.ide.ui.generated.resources.match_promo_badge
import dev.ide.ui.generated.resources.match_promo_body
import dev.ide.ui.generated.resources.match_promo_dismiss
import dev.ide.ui.generated.resources.match_title
import org.jetbrains.compose.resources.stringResource

private val ArcadeTop = Color(0xFF3A1D7A)
private val ArcadeBottom = Color(0xFF12305C)
private val ArcadeGlow = Color(0xFFCFF24A)
private val ArcadeInk = Color(0xFFF4F1FF)
private val ArcadeSoft = Color(0xFFCBC3EA)

/**
 * Home's introduction to Preview Match: a new game mode, so it gets a look of its own (an arcade violet with a
 * pixel grid and a lime glow) rather than the home list's surface colours, and says "New" on it. The art is the
 * game in miniature: an attempt filling in next to its target.
 */
@Composable
fun PreviewMatchHomeCard(onPlay: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val loop = rememberInfiniteTransition()
    val built by loop.animateFloat(0f, 1f, infiniteRepeatable(tween(3600, easing = FastOutSlowInEasing), RepeatMode.Reverse))
    val sweep by loop.animateFloat(-0.3f, 1.3f, infiniteRepeatable(tween(4200, easing = LinearEasing), RepeatMode.Restart))

    Box(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(Brush.linearGradient(listOf(ArcadeTop, ArcadeBottom)))
            .drawBehind { arcadeBackdrop(sweep) }
            .clickable(onClick = onPlay),
    ) {
        Row(
            Modifier.padding(start = 12.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Canvas(Modifier.size(width = 104.dp, height = 84.dp)) { duel(built) }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(Res.string.match_promo_badge).uppercase(),
                        Modifier.clip(RoundedCornerShape(999.dp)).background(ArcadeGlow).padding(horizontal = 8.dp, vertical = 2.dp),
                        color = Color(0xFF1B2600), fontSize = 11.sp, fontWeight = FontWeight.Black,
                    )
                    Text(stringResource(Res.string.match_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = ArcadeInk)
                }
                Text(stringResource(Res.string.match_promo_body), style = MaterialTheme.typography.bodyMedium, color = ArcadeSoft)
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Surface(onClick = onPlay, shape = CircleShape, color = ArcadeGlow, contentColor = Color(0xFF1B2600), modifier = Modifier.height(36.dp)) {
                        Box(Modifier.padding(horizontal = 18.dp), contentAlignment = Alignment.Center) {
                            Text(stringResource(Res.string.match_card_action), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                        }
                    }
                    Text(
                        stringResource(Res.string.match_promo_dismiss),
                        Modifier.clip(RoundedCornerShape(999.dp)).clickable(onClick = onDismiss).padding(horizontal = 8.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.labelLarge, color = ArcadeInk,
                    )
                }
            }
        }
    }
}

/** A faint pixel grid, a lime glow in the far corner, and a band of light crossing now and then. */
private fun DrawScope.arcadeBackdrop(sweep: Float) {
    val cell = 18.dp.toPx()
    var x = 0f
    while (x < size.width) {
        drawLine(Color.White.copy(alpha = 0.045f), Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
        x += cell
    }
    var y = 0f
    while (y < size.height) {
        drawLine(Color.White.copy(alpha = 0.045f), Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
        y += cell
    }
    drawCircle(
        Brush.radialGradient(listOf(ArcadeGlow.copy(alpha = 0.30f), Color.Transparent), center = Offset(size.width, 0f), radius = size.height * 1.5f),
        radius = size.height * 1.5f, center = Offset(size.width, 0f),
    )
    val at = size.width * sweep
    drawRect(
        Brush.horizontalGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.07f), Color.Transparent), startX = at - 90.dp.toPx(), endX = at + 90.dp.toPx()),
    )
}

/** Two phones leaning toward each other: the near one's screen fills in up to [built], the far one is finished. */
private fun DrawScope.duel(built: Float) {
    val w = size.width * 0.40f
    val h = size.height * 0.86f
    val top = (size.height - h) / 2
    rotate(-6f, Offset(size.width * 0.27f, size.height / 2)) { phone(Offset(size.width * 0.07f, top), Size(w, h), built) }
    rotate(6f, Offset(size.width * 0.73f, size.height / 2)) { phone(Offset(size.width * 0.53f, top), Size(w, h), 1f) }
    drawCircle(ArcadeGlow, radius = size.width * 0.085f, center = Offset(size.width / 2, size.height / 2))
}

private fun DrawScope.phone(at: Offset, s: Size, built: Float) {
    drawRoundRect(Color.White, at, s, CornerRadius(s.width * 0.14f))
    val pad = s.width * 0.14f
    fun grown(index: Int): Float = ((built * 4) - index).coerceIn(0f, 1f)
    val accent = Color(0xFF3F51B5)
    val inner = s.width - pad * 2
    if (grown(0) > 0f) drawCircle(accent, s.width * 0.11f * grown(0), Offset(at.x + pad + s.width * 0.11f, at.y + pad + s.width * 0.11f))
    if (grown(1) > 0f) drawRoundRect(Color(0xFF1B1B1F), Offset(at.x + pad + s.width * 0.30f, at.y + pad + s.width * 0.06f), Size(inner * 0.55f * grown(1), s.width * 0.08f), CornerRadius(s.width * 0.04f))
    if (grown(2) > 0f) drawRoundRect(Color(0xFFE8EAF6), Offset(at.x + pad, at.y + pad + s.width * 0.34f), Size(inner * grown(2), s.height * 0.30f), CornerRadius(s.width * 0.08f))
    if (grown(3) > 0f) drawRoundRect(accent, Offset(at.x + pad, at.y + pad + s.width * 0.34f + s.height * 0.36f), Size(inner * grown(3), s.height * 0.13f), CornerRadius(s.height * 0.065f))
}
