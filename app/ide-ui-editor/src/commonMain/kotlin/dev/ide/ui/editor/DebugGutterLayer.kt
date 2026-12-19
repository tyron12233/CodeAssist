package dev.ide.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableFloatState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import dev.ide.ui.editor.core.EditorSession

/**
 * The debugger's marks: a filled circle in the gutter on each breakpoint line, and on the line the program is
 * paused at a band across the editor with an arrow in the gutter. One canvas reading the scroll in the draw
 * phase, like [BookmarksGutterLayer].
 */
@Composable
internal fun DebugGutterLayer(
    session: EditorSession,
    metrics: EditorMetrics,
    vlayout: VLayout,
    vOffset: MutableFloatState,
    gutterWidthPx: Float,
    breakpointColor: Color,
    executionColor: Color,
    gutterShift: () -> Float = { 0f },
) {
    val lines = session.breakpoints
    val paused = session.executionLine
    if (lines.isEmpty() && paused == null) return
    Canvas(Modifier.fillMaxSize()) {
        val doc = session.doc
        val shift = gutterShift()
        fun topOf(line: Int): Float? {
            if (line !in 0 until doc.lineCount || session.foldModel.isHidden(line)) return null
            val top = metrics.padTop + vlayout.topRow(line) * metrics.lineHeight - vOffset.floatValue
            return top.takeIf { it + metrics.lineHeight >= 0f && it <= size.height }
        }
        if (paused != null) {
            topOf(paused)?.let { top ->
                drawRect(executionColor.copy(alpha = 0.22f), Offset(0f, top), Size(size.width, metrics.lineHeight))
            }
        }
        clipRect(right = gutterWidthPx - shift) {
            val radius = minOf(metrics.lineHeight * 0.30f, 6.dp.toPx())
            val cx = 4.dp.toPx() + radius - shift
            for (line in lines) {
                val top = topOf(line) ?: continue
                drawCircle(breakpointColor, radius, Offset(cx, top + metrics.lineHeight / 2f))
            }
            if (paused != null) {
                topOf(paused)?.let { top ->
                    // A right-pointing arrow over the breakpoint's spot: the line about to run.
                    val h = metrics.lineHeight * 0.56f
                    val left = 3.dp.toPx() - shift
                    val mid = top + metrics.lineHeight / 2f
                    val arrow = Path().apply {
                        moveTo(left, mid - h / 2f)
                        lineTo(left + h * 0.6f, mid - h / 2f)
                        lineTo(left + h * 1.05f, mid)
                        lineTo(left + h * 0.6f, mid + h / 2f)
                        lineTo(left, mid + h / 2f)
                        close()
                    }
                    drawPath(arrow, executionColor)
                }
            }
        }
    }
}
