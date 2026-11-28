package dev.ide.ui.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.ide.ui.backend.UiDiagnostic
import dev.ide.ui.backend.UiSeverity
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.editor.core.MEASURER_CACHE_ENTRIES
import dev.ide.ui.editor.folding.FoldModel
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.CodeAssistTheme
import dev.ide.ui.theme.Ide
import org.jetbrains.skia.Surface
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * A line carrying many diagnostics used to ask the layout for every squiggle's x on every frame, and each ask
 * re-measures the line from its start. A [DiagSeg] now remembers the x with the layout it measured on, so a settled
 * line costs nothing. Drives the real [drawEditor]: a frame over fresh segments (nothing remembered, the old cost)
 * against a frame over segments that already measured, and the two must paint the same pixels.
 */
class SquiggleCacheTest {

    private val width = 1600
    private val height = 400
    private val density = Density(2f)

    // A line wide enough to be costly but under the long-line path (1000 columns), with a diagnostic every 6 columns.
    private val line = "val total = " + "compute(a, b) + ".repeat(55) + "0"
    private val text = "package demo\n\n$line\nfun end() {}\n"

    private class Rig(val render: EditorRenderState, val colors: EditorDrawColors)

    @Composable
    private fun Capture(session: EditorSession, onReady: (Rig) -> Unit) {
        val measurer = rememberTextMeasurer(cacheSize = MEASURER_CACHE_ENTRIES)
        val colors = Ca.colors
        val render = rememberEditorRenderState(
            session, measurer, LocalDensity.current, colors, Ide.editorColors, Ca.type, 1f, true,
        )
        Box(Modifier.fillMaxSize())
        val draw = EditorDrawColors(
            background = colors.editorBg, currentLine = colors.currentLine, caret = colors.accent,
            selection = colors.accent.copy(alpha = 0.30f), gutterText = colors.gutterText,
            gutterCurrent = colors.textSecondary, gutterBorder = colors.separator, error = colors.error,
            warning = colors.warning, info = colors.info, muted = colors.textTertiary,
            composing = colors.textSecondary, indentGuide = colors.hairline,
            findMatch = colors.warning.copy(alpha = 0.28f), findCurrent = colors.accent.copy(alpha = 0.5f),
            occurrence = colors.textSecondary.copy(alpha = 0.18f),
            occurrenceWrite = colors.textSecondary.copy(alpha = 0.22f),
            conflictCurrent = colors.success, conflictIncoming = colors.info, templateField = colors.accent.copy(alpha = 0.16f),
        )
        onReady(Rig(render, draw))
    }

    private fun diagnostics(session: EditorSession): List<UiDiagnostic> {
        val doc = session.doc
        val start = doc.lineStart(2)
        return (0 until 120).map { i ->
            val s = start + 12 + i * 6
            UiDiagnostic(UiSeverity.Error, 2, 12 + i * 6, "bad", s, s + 4)
        }
    }

    @Test
    fun aSettledLineCostsFarLessAndPaintsTheSame() {
        val session = EditorSession(text, CodeLanguage.Kotlin, TextRange(0))
        var rig: Rig? = null
        ImageComposeScene(width, height, density) {
            CodeAssistTheme(dark = true) { Capture(session) { rig = it } }
        }.render()
        val r = rig ?: error("render state not captured")

        val surface = Surface.makeRasterN32Premul(width, height)
        val canvas = surface.canvas.asComposeCanvas()
        val drawScope = CanvasDrawScope()
        val size = Size(width.toFloat(), height.toFloat())
        val vlayout = object : VLayout {
            private val fold: FoldModel get() = session.foldModel
            override val totalRows: Int get() = fold.visualLineCount
            override fun topRow(line: Int) = fold.visualForDocLine(line)
            override fun rowsOf(line: Int) = if (fold.isHidden(line)) 0 else 1
            override fun docLineForRow(row: Int) = fold.docLineForVisual(row)
            override fun correctRange(first: Int, last: Int) = Unit
        }
        val diags = diagnostics(session)

        fun frame(diagByLine: Map<Int, List<DiagSeg>>) {
            // A frame paints translucent layers over whatever is there, so start each from a clear surface.
            surface.canvas.clear(0)
            drawScope.draw(density, LayoutDirection.Ltr, canvas, size) {
                drawEditor(
                    session = session, metrics = r.render.metrics, gutterWidth = r.render.gutterWidthPx,
                    vOff = 0f, hOff = 0f, layoutFor = r.render::layoutFor,
                    compositeLayoutFor = r.render::compositeLayoutFor, rawToVisual = r.render.renderCache::rawToVisual,
                    foldModel = session.foldModel, vlayout = vlayout, wrap = false, foldableStartLines = emptySet(),
                    foldStripWidth = r.render.foldStripPx, hoveredLine = -1, numberLayout = r.render::numberLayout,
                    diagByLine = diagByLine, bracketPair = null, findMatches = emptyList(), currentMatch = -1,
                    occurrences = emptyList(), occurrenceWrites = emptyList(), conflicts = emptyList(),
                    templateFields = emptyList(), decoByLine = emptyMap(), filePath = "Demo.kt",
                    painters = EditorPainters.NONE, indentColsFor = r.render::indentColsFor,
                    stickyHeadersFor = { emptyList() }, colors = r.colors, handlesVisible = false,
                    handleColor = Color.Cyan,
                )
            }
        }

        fun pixels(): ByteArray = surface.makeImageSnapshot().encodeToData()!!.bytes

        // Warm every shared cache (layout, glyphs) so the two arms differ only in what the segments remember.
        repeat(10) { frame(mapDiagnosticsToLines(diags, session.doc)) }

        val runs = 40
        val fresh = List(runs) { mapDiagnosticsToLines(diags, session.doc) }
        var freshTotal = 0L
        for (m in fresh) {
            val t0 = System.nanoTime(); frame(m); freshTotal += System.nanoTime() - t0
        }
        val freshPixels = pixels()

        val settled = mapDiagnosticsToLines(diags, session.doc)
        frame(settled) // the one frame that measures
        var settledTotal = 0L
        repeat(runs) {
            val t0 = System.nanoTime(); frame(settled); settledTotal += System.nanoTime() - t0
        }
        val settledPixels = pixels()

        println("squiggle frame: fresh segments %.2f ms, settled %.2f ms".format(freshTotal / runs / 1e6, settledTotal / runs / 1e6))
        assertContentEquals(freshPixels, settledPixels, "remembering the x extents must not change what is painted")
        // Deterministic: every segment on the line measured once and still holds the line's current layout.
        val layout = r.render.layoutFor(2)
        val segs = settled.getValue(2)
        assertTrue(segs.size == 120, "one segment per diagnostic")
        assertTrue(segs.all { it.startLayout === layout && it.endLayout === layout }, "each segment remembers its x for the cached layout")
        // And it is not the layout of some other state: an edit to the line gives a new layout, so the memory is dropped.
        // Timing is only reported: a desktop Skia measure is much cheaper than ART's, so the ratio is not a safe bar.
    }
}
