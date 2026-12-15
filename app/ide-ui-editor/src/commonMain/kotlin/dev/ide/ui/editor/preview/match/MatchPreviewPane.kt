package dev.ide.ui.editor.preview.match

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ide.ui.ComposePreviewHost
import dev.ide.ui.editor.preview.PreviewIssue
import dev.ide.ui.editor.preview.PreviewIssueLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** What a [MatchPreviewPane] last drew, as the pixels a round is scored on. */
class MatchCapture(val frame: PixelFrame)

/**
 * One side of a Preview Match round: [code]'s `@Preview` rendered on a canvas of exactly [widthDp] x [heightDp],
 * scaled down to whatever room the pane is given, and handed back as pixels through [onCapture].
 *
 * The canvas size is the round's, not the device's, and the font scale is pinned to 1, so the target and the
 * attempt are laid out identically on any one phone. The capture is brought down to one pixel a dp, which makes
 * the score independent of the screen's density and keeps a comparison cheap enough to repeat as the player types.
 *
 * It is captured from what was actually drawn (the layer the content records into), on a short interval while the
 * pane is composed: an interpreted preview settles over a few frames, and there is no "finished rendering" signal
 * to wait for.
 */
@Composable
fun MatchPreviewPane(
    code: String,
    host: ComposePreviewHost,
    widthDp: Int,
    heightDp: Int,
    /**
     * The pane's latest picture, or null when what it shows is not the code's screen at all: the preview refused
     * the code or failed to render it and is showing its message instead. A message must never be scored, least
     * of all against the other pane showing the same message.
     */
    onCapture: (MatchCapture?) -> Unit,
    modifier: Modifier = Modifier,
    /** Why the code is not rendering, for showing to the player; empty when it is. */
    onProblems: (List<PreviewIssue>) -> Unit = {},
    /** How often the drawing is read back. The target never changes, so it can be read rarely. */
    captureEveryMs: Long = 450,
) {
    val layer = rememberGraphicsLayer()
    val deliver by rememberUpdatedState(onCapture)
    var busy by remember { mutableStateOf(false) }
    var last by remember { mutableStateOf<IntArray?>(null) }
    var pending by remember { mutableStateOf<IntArray?>(null) }
    val report by rememberUpdatedState(onProblems)
    var broken by remember(code) { mutableStateOf(false) }
    // A refusal is final for the preview, and not always deserved: the same code has been refused in a round's
    // first second and rendered a moment later. So the same code is put to it again a few times before the
    // refusal is believed.
    var retry by remember(code) { mutableStateOf(0) }
    LaunchedEffect(code, broken, retry) {
        if (!broken) return@LaunchedEffect
        last = null
        pending = null
        deliver(null)
        if (retry < MAX_RETRIES) { delay(RETRY_AFTER_MS); retry++ }
    }

    LaunchedEffect(layer, widthDp, heightDp, captureEveryMs) {
        while (isActive) {
            delay(captureEveryMs)
            if (busy || broken) continue
            val shot = runCatching { layer.toImageBitmap() }.getOrNull() ?: continue
            if (shot.width <= 1 || shot.height <= 1) continue
            // Read the pixels out and shrink them here, rather than draw the image smaller: on Android the layer
            // comes back as a hardware bitmap, which a software canvas refuses to draw (it crashed the first
            // round played on a device), while reading its pixels is supported everywhere.
            val full = IntArray(shot.width * shot.height)
            runCatching { shot.readPixels(full) }.getOrNull() ?: continue
            val pixels = withContext(Dispatchers.Default) { shrink(full, shot.width, shot.height, widthDp, heightDp) }
            // Nothing new drawn since the last look: nothing to score again.
            if (last?.contentEquals(pixels) == true) continue
            // A new picture is held for one more look before it is handed over. The preview draws its refusal a
            // moment before it reports one, so the first picture after a change can be of the error message; in
            // a live round that was scored (2%) and stuck, since a refusal then stops further pictures.
            if (pending?.contentEquals(pixels) != true) { pending = pixels; continue }
            pending = null
            last = pixels
            deliver(MatchCapture(PixelFrame(widthDp, heightDp, pixels)))
        }
    }

    val density = LocalDensity.current
    Box(modifier.clipToBounds()) {
        Box(
            Modifier
                // Laid out at the round's size whatever room there is, then drawn scaled to the width given:
                // the pane takes up the scaled size, so what sits below it is not pushed down by the full one.
                .layout { measurable, constraints ->
                    val w = widthDp.dp.roundToPx()
                    val h = heightDp.dp.roundToPx()
                    val placeable = measurable.measure(Constraints.fixed(w, h))
                    // Fitted inside whatever room there is, both ways, and never enlarged.
                    val byWidth = if (constraints.hasBoundedWidth) constraints.maxWidth.toFloat() / w else 1f
                    val byHeight = if (constraints.hasBoundedHeight) constraints.maxHeight.toFloat() / h else 1f
                    val scale = minOf(byWidth, byHeight, 1f)
                    layout((w * scale).roundToInt(), (h * scale).roundToInt()) {
                        placeable.placeWithLayer(0, 0) {
                            scaleX = scale; scaleY = scale; transformOrigin = TransformOrigin(0f, 0f)
                        }
                    }
                }
                .background(Color.White)
                .drawWithContent {
                    layer.record { this@drawWithContent.drawContent() }
                    drawLayer(layer)
                },
        ) {
            // A round is always a light phone screen, whatever theme the IDE is in, at the system's default
            // font size: a player with large text enabled would otherwise never match the target.
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1f)) {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    CompositionLocalProvider(LocalContentColor provides Color(0xFF1C1B1F)) {
                        key(code, retry) {
                        host.LessonPreview(
                            code = code,
                            dark = false,
                            onProblems = { issues ->
                                val failed = issues.filter { it.level == PreviewIssueLevel.ERROR || it.title == NOT_INTERPRETABLE }
                                broken = failed.isNotEmpty()
                                report(failed)
                            },
                            onBusy = { busy = it },
                            // From the top-left corner, like a screen: the host centres whatever it is given,
                            // which put an attempt that did not fill the width in the middle of the canvas, away
                            // from a target that did, so identical code could score differently.
                            modifier = Modifier.fillMaxSize().wrapContentSize(Alignment.TopStart),
                        )
                        }
                    }
                }
            }
        }
    }
}

/** The title the preview hosts give the issues of a snippet they would not render. */
private const val NOT_INTERPRETABLE = "Preview not interpretable"
private const val MAX_RETRIES = 4
private const val RETRY_AFTER_MS = 1_500L

/**
 * [src] ([sw] x [sh], `0xAARRGGBB`) averaged down to [dw] x [dh]: each output pixel is the mean of the block of
 * input pixels it covers, which is what keeps thin text and edges from flickering between two captures.
 */
internal fun shrink(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
    if (sw == dw && sh == dh) return src
    val out = IntArray(dw * dh)
    for (y in 0 until dh) {
        val y0 = y * sh / dh
        val y1 = maxOf(y0 + 1, (y + 1) * sh / dh).coerceAtMost(sh)
        for (x in 0 until dw) {
            val x0 = x * sw / dw
            val x1 = maxOf(x0 + 1, (x + 1) * sw / dw).coerceAtMost(sw)
            var a = 0; var r = 0; var g = 0; var b = 0; var n = 0
            for (sy in y0 until y1) {
                val row = sy * sw
                for (sx in x0 until x1) {
                    val p = src[row + sx]
                    a += p ushr 24; r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF
                    n++
                }
            }
            out[y * dw + x] = if (n == 0) 0 else ((a / n) shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
        }
    }
    return out
}
