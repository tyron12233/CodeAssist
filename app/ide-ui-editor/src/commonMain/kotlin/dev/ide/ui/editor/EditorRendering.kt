package dev.ide.ui.editor

import dev.ide.ui.editor.core.MergeConflict
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.drawText
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiDecorationStyle
import dev.ide.ui.backend.UiDiagnostic
import dev.ide.ui.backend.UiFileSymbol
import dev.ide.ui.backend.UiSeverity
import dev.ide.ui.editor.core.EditorDocument
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.editor.folding.FoldModel
import dev.ide.ui.theme.Season
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

// The pure canvas-drawing layer of the code editor: it owns NO state — given the session, the resolved
// metrics/colors, and the per-line layout lambdas, it paints one frame (gutter + text + decorations) onto the
// single editor canvas. Split out of CodeEditor.kt so the (large, hot) draw path reads on its own.

internal class EditorMetrics(
    val lineHeight: Float,
    val charWidth: Float,
    val padTop: Float,
    val padLeft: Float,
    val padRight: Float,
    val padBottom: Float,
)

internal class EditorDrawColors(
    val background: Color,
    val currentLine: Color,
    val caret: Color,
    val selection: Color,
    val gutterText: Color,
    val gutterCurrent: Color,
    val gutterBorder: Color,
    val error: Color,
    val warning: Color,
    val info: Color,
    val muted: Color,
    val composing: Color,
    val indentGuide: Color,
    val findMatch: Color,
    val findCurrent: Color,
    val occurrence: Color,
    /** Occurrence tint for a name the symbol is assigned or declared at (IntelliJ's "under caret (write)"). */
    val occurrenceWrite: Color,
    /** Merge-conflict sides: the current one (`<<<<<<<` to `=======`) and the incoming one, as opaque roles the
     *  renderer tints down (bands lightly, the marker lines more). */
    val conflictCurrent: Color,
    val conflictIncoming: Color,
    /** Background box for a live template (snippet) field while stepping through tab stops. */
    val templateField: Color,
)

/** Alpha a plugin's [UiDecorationStyle.Background] fill is drawn at, matching the editor's own whole-range
 *  fills (occurrence 0.18, template field 0.16): the theme roles are opaque foreground colors, and a fill at
 *  full strength would bury the code it is marking. */
private const val DECORATION_FILL_ALPHA = 0.18f

internal class DiagSeg(val startCol: Int, val endCol: Int, val severity: UiSeverity, val unused: Boolean) {
    // The segment's x extent on an unwrapped line, in layout coordinates, remembered with the layout it was measured
    // on. `getHorizontalPosition` re-measures the line from its start, so asking again for the same column of the
    // same layout on every frame is what made a line with many diagnostics cost (segments x line length) per frame.
    // A segment lives only as long as its diagnostics list, and a layout is a new instance whenever its line (or
    // its fold) changes, so the identity check is the whole invalidation.
    var startLayout: TextLayoutResult? = null
    var startX = 0f
    var endLayout: TextLayoutResult? = null
    var endX = 0f
}

internal fun mapDiagnosticsToLines(diagnostics: List<UiDiagnostic>, doc: EditorDocument): Map<Int, List<DiagSeg>> {
    if (diagnostics.isEmpty()) return emptyMap()
    val out = HashMap<Int, MutableList<DiagSeg>>()
    for (d in diagnostics) {
        // all severities get a squiggle (coloured per severity in the draw phase); the gutter glyph
        // below still only lights for Error/Warning.
        val s = d.startOffset.coerceIn(0, doc.length)
        val e = d.endOffset.coerceIn(s, doc.length)
        if (e <= s) continue
        val startLine = doc.lineForOffset(s)
        val endLine = min(doc.lineForOffset(e), startLine + 200) // bound degenerate whole-file spans
        for (ln in startLine..endLine) {
            val segS = if (ln == startLine) s - doc.lineStart(ln) else 0
            val segE = if (ln == endLine) e - doc.lineStart(ln) else doc.lineLength(ln)
            if (segE <= segS) continue
            out.getOrPut(ln) { ArrayList(2) }.add(DiagSeg(segS, segE, d.severity, d.unused))
        }
    }
    return out
}

/**
 * The vertical projection the editor + renderer share: document lines ⇄ visual rows. When not wrapping it is
 * the [FoldModel]'s one-row-per-visible-line mapping; when wrapping, a line spans
 * several rows ([rowsOf]) and [topRow] is the cumulative-row offset. [correctRange] shapes the on-screen lines
 * and records their exact wrapped height so the frame is pixel-aligned (a no-op when not wrapping).
 */
internal interface VLayout {
    val totalRows: Int
    fun topRow(line: Int): Int
    fun rowsOf(line: Int): Int
    fun docLineForRow(row: Int): Int
    fun correctRange(first: Int, last: Int)
}

/** The per-frame geometry the layers of [drawEditor] share: which lines are on screen, where a line or an offset sits, and the range fill. */
private class FrameGeo(
    val session: EditorSession,
    val sel: TextRange,
    val metrics: EditorMetrics,
    val colors: EditorDrawColors,
    val wrap: Boolean,
    val vlayout: VLayout,
    val foldModel: FoldModel,
    val layoutFor: (Int) -> TextLayoutResult,
    val rawToVisual: (Int, Int) -> Int,
    val gutterWidth: Float,
    val gutterEdge: Float,
    val vOff: Float,
    val textLeft: Float,
    val firstVisible: Int,
    val lastVisible: Int,
    val visibleLines: List<Int>,
) {
    val doc = session.doc
    val lineH = metrics.lineHeight
    val caretLine = doc.lineForOffset(sel.end)
    val caretSubRow = if (wrap) {
        val l = layoutFor(caretLine)
        l.getLineForOffset(l.clampColumn(rawToVisual(caretLine, sel.end - doc.lineStart(caretLine))))
    } else 0

    fun lineTop(line: Int) = metrics.padTop + vlayout.topRow(line) * lineH - vOff
    fun xOf(line: Int, offset: Int): Float {
        val l = layoutFor(line)
        // Clamp into the laid-out text. Callers (the bracket-pair box, touch handles) pass offsets remembered
        // against the document, which can momentarily lag a fresh edit and land a column past the line's end;
        // getHorizontalPosition throws on an out-of-range offset, so a one-frame-stale highlight must not crash.
        val col = rawToVisual(line, offset - doc.lineStart(line)).coerceIn(0, l.layoutInput.text.length)
        return textLeft + l.getHorizontalPosition(col, usePrimaryDirection = true)
    }
    // Viewport-Y of the TOP of the wrapped sub-row holding [offset] on [line] (== lineTop when not wrapping).
    fun yTopOf(line: Int, offset: Int): Float {
        if (!wrap) return lineTop(line)
        val l = layoutFor(line)
        return lineTop(line) + l.getLineTop(l.getLineForOffset(l.clampColumn(rawToVisual(line, offset - doc.lineStart(line)))))
    }
    // Fill the visual columns [vStart, vEnd] on [line] with [color], one rect per wrapped sub-row. vEnd == -1
    // means "to the end of the line" (interior lines of a multi-line selection/match); [trailingMarker] adds a
    // sliver past the last row's end to mark a selected line break. Reduces to one rect when not wrapping.
    /**
     * Returns true when, unwrapped, the range starts past the viewport's right edge: nothing was drawn, and on
     * left-to-right text every later range starting on the same line is off-screen too, so a caller walking a
     * line's ranges in order can stop measuring them (see [drawHighlights]).
     */
    fun DrawScope.fillRange(line: Int, vStart: Int, vEnd: Int, color: Color, trailingMarker: Boolean): Boolean {
        val l = layoutFor(line)
        val top = lineTop(line)
        val marker = if (trailingMarker) metrics.charWidth * 0.6f else 0f
        // Callers pass columns derived from offsets remembered against the document (selection, find/occurrence
        // matches, template fields). A one-frame-stale offset can land a column past the freshly laid-out line's
        // end, and getHorizontalPosition/getLineForOffset throw on an out-of-range column (seen in the wild as an
        // IllegalArgumentException from this draw path). Clamp into the layout like xOf does; vEnd == -1 is the
        // "to end of line" sentinel and must survive the clamp.
        val maxCol = l.layoutInput.text.length
        val startCol = vStart.coerceIn(0, maxCol)
        val endCol = if (vEnd < 0) -1 else vEnd.coerceIn(0, maxCol)
        // The clamp covers the common stale-offset case, but a one-frame layout/offset mismatch can still make
        // Compose's getHorizontalPosition/getLineForOffset throw an internal IllegalArgumentException on some
        // budget-device layouts. This is pure decoration (selection / occurrence / template-field highlight) that
        // re-renders next frame, so degrade to skipping this line rather than crashing the whole editor.
        var pastRight = false
        runCatching {
            if (!wrap) {
                val x0 = textLeft + l.getHorizontalPosition(startCol, usePrimaryDirection = true)
                // Off-screen to the right: skip the end's measurement, which re-measures the line from its start.
                if (x0 > size.width) {
                    pastRight = true
                    return@runCatching
                }
                val x1 = if (endCol >= 0) textLeft + l.getHorizontalPosition(endCol, usePrimaryDirection = true)
                else textLeft + l.size.width + marker
                if (x1 > x0) drawRect(color, Offset(x0, top), Size(x1 - x0, lineH))
            } else {
                val firstSub = l.getLineForOffset(startCol)
                val lastSub = if (endCol >= 0) l.getLineForOffset(endCol) else (l.lineCount - 1).coerceAtLeast(0)
                for (s in firstSub..lastSub) {
                    val x0 = textLeft + (if (s == firstSub) l.getHorizontalPosition(startCol, usePrimaryDirection = true) else l.getLineLeft(s))
                    val x1 = textLeft + when {
                        s == lastSub && endCol >= 0 -> l.getHorizontalPosition(endCol, usePrimaryDirection = true)
                        else -> l.getLineRight(s) + if (s == lastSub) marker else 0f
                    }
                    if (x1 > x0) drawRect(color, Offset(x0, top + s * lineH), Size(x1 - x0, lineH))
                }
            }
        }
        return pastRight
    }
}

internal fun DrawScope.drawEditor(
    session: EditorSession,
    metrics: EditorMetrics,
    gutterWidth: Float,
    vOff: Float,
    hOff: Float,
    layoutFor: (Int) -> TextLayoutResult,
    compositeLayoutFor: (Int) -> TextLayoutResult,
    rawToVisual: (Int, Int) -> Int,
    foldModel: FoldModel,
    vlayout: VLayout,
    wrap: Boolean,
    foldableStartLines: Set<Int>,
    foldStripWidth: Float,
    hoveredLine: Int,
    numberLayout: (Int) -> TextLayoutResult,
    diagByLine: Map<Int, List<DiagSeg>>,
    bracketPair: Pair<Int, Int>?,
    findMatches: List<Match>,
    currentMatch: Int,
    occurrences: List<Match>,
    /** The occurrences that write the symbol (assignment targets, `++`/`--`, its declaration), tinted apart.
     *  Sorted and non-overlapping like [occurrences], and disjoint from it. */
    occurrenceWrites: List<Match>,
    /** Merge-conflict blocks, banded by side under everything else in the text area. */
    conflicts: List<MergeConflict>,
    /** Live template (snippet) field ranges to box while stepping through tab stops; empty when not in a template. */
    templateFields: List<IntRange>,
    /** A plugin's geometric decorations binned per document line, already resolved to theme colors. */
    decoByLine: Map<Int, List<DecoSeg>>,
    /** The path this canvas is drawing, for the painter contributions' own gating and diagnostics. */
    filePath: String,
    /** Plugin painters for this file, resolved once per frame by the caller and split by depth. */
    painters: EditorPainters,
    /** Leading-indent columns of a line (blank ⇒ -1), cached by the caller so the guide layer never walks the rope per frame. */
    indentColsFor: (Int) -> Int,
    /** Sticky-header declarations enclosing the given top visible line — memoized by the caller across frames. */
    stickyHeadersFor: (Int) -> List<UiFileSymbol>,
    /** The lines a method separator is drawn above, sorted; empty when the setting is off. */
    separatorLines: IntArray = IntArray(0),
    colors: EditorDrawColors,
    handlesVisible: Boolean,
    handleColor: Color,
    /** When non-null, draw the selection background over this `(min, max)` range instead of the live selection —
     *  the interpolated span of an in-progress expand animation. The logical selection is already the final
     *  range (caret/handles reflect it); this only grows the highlight. */
    animatedSelection: Pair<Int, Int>? = null,
    /** The season the editor is dressed for: Halloween hangs slime drips under error squiggles ([slimeDrips]),
     *  winter hangs icicles there ([icicles]) and strings lights down the gutter's edge ([gutterLights]). All
     *  static: this is the code layer, which must not animate. */
    season: Season? = null,
    /** The x where the code area begins on screen. [gutterWidth] remains the origin the text is laid out from;
     *  a gutter that scrolls with the code (Settings → Editor) passes a smaller edge here, down to 0 once it is
     *  off screen. */
    gutterEdge: Float = gutterWidth,
    /** The selection to draw in place of the session's: a split pane's other view of this file passes its own
     *  parked caret, since the session's belongs to the view that edits. */
    selectionOverride: TextRange? = null,
): Float {
    val doc = session.doc
    val sel = selectionOverride ?: session.selection
    val lineH = metrics.lineHeight
    // Viewport bounds are visual ROWS (folds compress, wrap expands); map back to the doc lines they show.
    // When wrapping, shape the on-screen lines first so their exact wrapped heights feed the row map before we
    // position anything this frame (off-screen rows keep their cheap estimate).
    if (wrap) {
        val aTop = floor((vOff - metrics.padTop) / lineH).toInt().coerceAtLeast(0)
        val aBot = ((vOff + size.height - metrics.padTop) / lineH).toInt().coerceAtMost((vlayout.totalRows - 1).coerceAtLeast(0))
        vlayout.correctRange(vlayout.docLineForRow(aTop), vlayout.docLineForRow(aBot) + 2)
    }
    val topRow = floor((vOff - metrics.padTop) / lineH).toInt().coerceAtLeast(0)
    val botRow = ((vOff + size.height - metrics.padTop) / lineH).toInt().coerceAtMost((vlayout.totalRows - 1).coerceAtLeast(0))
    val firstVisible = vlayout.docLineForRow(topRow)
    val lastVisible = vlayout.docLineForRow(botRow)
    // The DISTINCT document lines actually ON SCREEN — iterated by the per-line draw loops. With wrap (or
    // folds) several rows map to one line, so dedupe consecutive repeats. `botRow` is clamped to the current
    // row count while `topRow` follows the raw scroll offset, so a shrunk document under a stale scroll can
    // leave botRow < topRow for a frame: treat it as nothing visible.
    val visibleLines = when {
        botRow < topRow -> emptyList()
        !wrap && !foldModel.hasFolds -> (firstVisible..lastVisible).toList()
        else -> {
            val out = ArrayList<Int>(botRow - topRow + 1)
            var prev = -1
            var r = topRow
            while (r <= botRow) { val ln = vlayout.docLineForRow(r); if (ln != prev) { out.add(ln); prev = ln }; r++ }
            out
        }
    }
    val textLeft = gutterWidth + metrics.padLeft - hOff
    val f = FrameGeo(session, sel, metrics, colors, wrap, vlayout, foldModel, layoutFor, rawToVisual, gutterWidth, gutterEdge, vOff, textLeft, firstVisible, lastVisible, visibleLines)
    val caretLine = f.caretLine
    val caretSubRow = f.caretSubRow
    fun lineTop(line: Int) = f.lineTop(line)

    // current-line band across the full width (incl. gutter; gutter bg repaints its slice below) — on the
    // caret's wrapped sub-row when wrapping.
    if (sel.collapsed) {
        drawRect(colors.currentLine, Offset(0f, lineTop(caretLine) + caretSubRow * lineH), Size(size.width, lineH))
    }

    // Plugin painters. The context closes over this frame's layout closures, so it is built only when a
    // painter is actually registered: on every other frame this is one null check.
    val paintCtx = if (painters.isEmpty) null else CanvasPaintContext(
        path = filePath,
        visible = firstVisible..lastVisible,
        doc = doc,
        metrics = metrics,
        gutterWidthPx = gutterWidth,
        textLeftPx = textLeft,
        foldModel = foldModel,
        lineTopOf = f::lineTop,
        xAt = { off -> f.xOf(doc.lineForOffset(off), off) },
    )

    clipRect(left = gutterEdge, top = 0f, right = size.width, bottom = size.height) {
        drawBackdrop(f, conflicts, decoByLine)

        if (paintCtx != null) runPainters(painters.belowText, paintCtx)

        drawHighlights(f, templateFields, occurrences, occurrenceWrites, findMatches, currentMatch, animatedSelection)
        drawIndentGuides(f, indentColsFor)
        if (separatorLines.isNotEmpty()) drawMethodSeparators(f, separatorLines)
        drawTextLines(f, compositeLayoutFor)
        drawSquiggles(f, diagByLine, season)
        drawMarkDecorations(f, decoByLine)
        drawBracketBoxes(f, bracketPair)

        // Plugin painters, over the text and over every decoration the editor drew. The caret is drawn over
        // them by [drawCaret]: it is where the user is, and no plugin gets to hide it.
        if (paintCtx != null) runPainters(painters.aboveText, paintCtx)
    }

    drawGutter(f, diagByLine, foldableStartLines, hoveredLine, numberLayout, foldStripWidth, season)
    drawHandles(f, handlesVisible, handleColor)
    val codeTop = drawStickyHeaders(f, stickyHeadersFor, numberLayout, foldStripWidth)
    // Overlay painters, last and unclipped: the sticky headers mask the full width of their rows, so viewport
    // chrome (a minimap) drawn any earlier lost its top to them.
    if (paintCtx != null) runPainters(painters.overlay, paintCtx)
    return codeTop
}

private fun DrawScope.drawBackdrop(f: FrameGeo, conflicts: List<MergeConflict>, decoByLine: Map<Int, List<DecoSeg>>) {
    with(f) {
        // Merge-conflict bands, lowest of all: each side of a block tinted by its own color across the text area,
        // the marker lines stronger so the block's edges read at a glance, a diff3 base section left plain.
        for (c in conflicts) {
            if (c.endLine < firstVisible || c.startLine > lastVisible) continue
            for (line in max(c.startLine, firstVisible)..min(c.endLine, lastVisible)) {
                if (foldModel.isHidden(line)) continue
                val base = c.baseLine
                val inBase = base != null && line > base && line < c.separatorLine
                val color = when {
                    line == c.startLine || line == base -> colors.conflictCurrent.copy(alpha = 0.30f)
                    line == c.separatorLine -> colors.muted.copy(alpha = 0.22f)
                    line == c.endLine -> colors.conflictIncoming.copy(alpha = 0.30f)
                    inBase -> continue
                    line < c.separatorLine -> colors.conflictCurrent.copy(alpha = 0.12f)
                    else -> colors.conflictIncoming.copy(alpha = 0.12f)
                }
                val rows = if (wrap) vlayout.rowsOf(line).coerceAtLeast(1) else 1
                drawRect(color, Offset(gutterEdge, lineTop(line)), Size(size.width - gutterEdge, rows * lineH))
            }
        }
        // Plugin background decorations, BELOW every other fill: a coverage tint or a diff band is a property
        // of the text, so the selection, the find highlights and a template field all have to read as being
        // on top of it. Tinted down to the alpha the editor's other whole-range fills use, because the theme
        // roles are opaque foreground colors and a fill at full strength would bury the code.
        if (decoByLine.isNotEmpty()) {
            for (line in visibleLines) {
                val segs = decoByLine[line] ?: continue
                val maxCol = doc.lineLength(line)
                for (seg in segs) {
                    if (seg.style != UiDecorationStyle.Background) continue
                    val c0 = seg.startCol.coerceIn(0, maxCol)
                    val c1 = seg.endCol.coerceIn(c0, maxCol)
                    // A zero-width segment is a multi-line range crossing a blank line. Filling to the row's
                    // end (the -1 sentinel) keeps a marked block reading as one block instead of gapping.
                    val vEnd = if (c1 > c0) rawToVisual(line, c1) else -1
                    fillRange(line, rawToVisual(line, c0), vEnd, seg.color.copy(alpha = DECORATION_FILL_ALPHA), trailingMarker = false)
                }
            }
        }
    }
}

private fun DrawScope.drawHighlights(f: FrameGeo, templateFields: List<IntRange>, occurrences: List<Match>, occurrenceWrites: List<Match>, findMatches: List<Match>, currentMatch: Int, animatedSelection: Pair<Int, Int>?) {
    with(f) {
        // live template fields (lowest layer): each snippet tab stop tinted so the user sees the fields to
        // fill; the active field also carries the selection, painted on top. Single-line ranges only (a
        // template placeholder never spans a line break).
        if (templateFields.isNotEmpty()) {
            for (r in templateFields) {
                val line = doc.lineForOffset(r.first.coerceIn(0, doc.length))
                if (line < firstVisible || line > lastVisible || foldModel.isHidden(line)) continue
                if (r.isEmpty()) {
                    // An empty field is a place text will go on this line: one of a column edit's carets.
                    val x = xOf(line, r.first.coerceIn(doc.lineStart(line), doc.lineEnd(line)))
                    if (x >= gutterEdge) drawRect(colors.caret, Offset(x, lineTop(line)), Size(EXTRA_CARET_WIDTH, lineH))
                    continue
                }
                val vStart = rawToVisual(line, r.first - doc.lineStart(line))
                val vEnd = rawToVisual(line, (r.last + 1) - doc.lineStart(line))
                fillRange(line, vStart, vEnd, colors.templateField, trailingMarker = false)
            }
        }

        // occurrence highlights (lowest layer): every use of the symbol under the caret (resolved where the
        // language can, else textual), tinted subtly, writes in their own tint. The selection / find layers
        // paint over the current one.
        // The match lists are sorted and non-overlapping, so only the visible slice is walked, not the file's.
        // Within a line they come left to right, and each fill re-measures the line from its start, so a long line
        // with many matches cost (matches x line length) per frame: a Play ANR on 3.51.2 (fillRange under here).
        // Once a match starts past the right edge, the line's later single-line matches are skipped unmeasured.
        val visibleFrom = doc.lineStart(firstVisible)
        val visibleTo = doc.lineEnd(lastVisible)
        for ((list, tint) in arrayOf(occurrences to colors.occurrence, occurrenceWrites to colors.occurrenceWrite)) {
            if (list.isEmpty()) continue
            var offscreenLine = -1
            for (idx in visibleMatchIndices(list, visibleFrom, visibleTo)) {
                val m = list[idx]
                val sLine = doc.lineForOffset(m.start)
                val eLine = doc.lineForOffset(m.end)
                if (eLine < firstVisible || sLine > lastVisible) continue
                if (sLine == offscreenLine && eLine == sLine) continue
                for (line in max(sLine, firstVisible)..min(eLine, lastVisible)) {
                    if (foldModel.isHidden(line)) continue
                    val vStart = if (line == sLine) rawToVisual(line, m.start - doc.lineStart(line)) else 0
                    val vEnd = if (line == eLine) rawToVisual(line, m.end - doc.lineStart(line)) else -1
                    if (fillRange(line, vStart, vEnd, tint, trailingMarker = false) && line == sLine) offscreenLine = sLine
                }
            }
        }

        // find-match highlights (under the selection/text): every match tinted, the current one stronger.
        if (findMatches.isNotEmpty()) {
            var offscreenLine = -1
            for (idx in visibleMatchIndices(findMatches, visibleFrom, visibleTo)) {
                val m = findMatches[idx]
                val sLine = doc.lineForOffset(m.start)
                val eLine = doc.lineForOffset(m.end)
                if (eLine < firstVisible || sLine > lastVisible) continue
                if (sLine == offscreenLine && eLine == sLine) continue
                val color = if (idx == currentMatch) colors.findCurrent else colors.findMatch
                for (line in max(sLine, firstVisible)..min(eLine, lastVisible)) {
                    if (foldModel.isHidden(line)) continue
                    val vStart = if (line == sLine) rawToVisual(line, m.start - doc.lineStart(line)) else 0
                    val vEnd = if (line == eLine) rawToVisual(line, m.end - doc.lineStart(line)) else -1
                    if (fillRange(line, vStart, vEnd, color, trailingMarker = false) && line == sLine) offscreenLine = sLine
                }
            }
        }

        // selection background — an in-progress expand animation overrides the drawn range (see [animatedSelection]).
        val selMin = (animatedSelection?.first ?: sel.min).coerceIn(0, doc.length)
        val selMax = (animatedSelection?.second ?: sel.max).coerceIn(selMin, doc.length)
        if (selMax > selMin) {
            val sLine = doc.lineForOffset(selMin)
            val eLine = doc.lineForOffset(selMax)
            for (line in max(sLine, firstVisible)..min(eLine, lastVisible)) {
                if (foldModel.isHidden(line)) continue
                val vStart = if (line == sLine) rawToVisual(line, selMin - doc.lineStart(line)) else 0
                val vEnd = if (line == eLine) rawToVisual(line, selMax - doc.lineStart(line)) else -1
                fillRange(line, vStart, vEnd, colors.selection, trailingMarker = true) // marker = selected line break
            }
        }
    }
}

/**
 * A hairline across the text area above each line in [lines] (sorted). In the line numbers' colour, thinned:
 * the indent guides' own colour is meant to be barely there, and a separator has to be found at a glance.
 */
private fun DrawScope.drawMethodSeparators(f: FrameGeo, lines: IntArray) {
    with(f) {
        for (line in visibleLines) {
            if (!lines.containsSorted(line)) continue
            val y = lineTop(line)
            drawLine(colors.gutterText.copy(alpha = SEPARATOR_ALPHA), Offset(gutterEdge, y), Offset(size.width, y), strokeWidth = 1f)
        }
    }
}

/** Whether the sorted [IntArray] holds [value]. `IntArray.binarySearch` is JVM-only, and this file is common. */
private fun IntArray.containsSorted(value: Int): Boolean {
    var lo = 0
    var hi = size - 1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val at = this[mid]
        when {
            at < value -> lo = mid + 1
            at > value -> hi = mid - 1
            else -> return true
        }
    }
    return false
}

private fun DrawScope.drawIndentGuides(f: FrameGeo, indentColsFor: (Int) -> Int) {
    with(f) {
        // indent guides ("bracket lines") — a faint vertical at each 4-column indent level, bridged across
        // blank lines so a guide spans a block's empty rows. Drawn under the text.
        run {
            val unit = 4
            for (line in visibleLines) {
                var cols = indentColsFor(line)
                if (cols < 0) { // blank: bridge with the shallower of the nearest non-blank neighbours
                    var up = line - 1
                    while (up >= 0 && indentColsFor(up) < 0) up--
                    var dn = line + 1
                    while (dn < doc.lineCount && indentColsFor(dn) < 0) dn++
                    val a = if (up >= 0) indentColsFor(up) else 0
                    val b = if (dn < doc.lineCount) indentColsFor(dn) else 0
                    cols = min(a, b)
                }
                val spanH = (if (wrap) vlayout.rowsOf(line).coerceAtLeast(1) else 1) * lineH
                var level = unit
                while (level < cols) {
                    val x = textLeft + level * metrics.charWidth
                    if (x >= gutterEdge) {
                        drawLine(colors.indentGuide, Offset(x, lineTop(line)), Offset(x, lineTop(line) + spanH), strokeWidth = 1f)
                    }
                    level += unit
                }
            }
        }
    }
}

private fun DrawScope.drawTextLines(f: FrameGeo, compositeLayoutFor: (Int) -> TextLayoutResult) {
    with(f) {
        // text — cached per-line layouts; only a cache miss (edited or newly-visible line) shapes text. A line
        // hidden inside a collapsed fold is skipped; the line that STARTS a collapsed fold draws its composite
        // (`prefix + placeholder + suffix`) instead of its raw text.
        for (line in visibleLines) {
            if (foldModel.foldStartingAt(line) != null) {
                drawText(compositeLayoutFor(line), topLeft = Offset(textLeft, lineTop(line)))
            } else if (doc.lineLength(line) != 0) {
                drawText(layoutFor(line), topLeft = Offset(textLeft, lineTop(line)))
            }
        }

        // IME composing underline
        session.composing?.let { comp ->
            val cs = doc.lineForOffset(comp.min)
            val ce = doc.lineForOffset(comp.max)
            for (line in max(cs, firstVisible)..min(ce, lastVisible)) {
                if (foldModel.isHidden(line)) continue
                val l = layoutFor(line)
                val vStart = if (line == cs) rawToVisual(line, comp.min - doc.lineStart(line)) else 0
                val vEnd = if (line == ce) rawToVisual(line, comp.max - doc.lineStart(line)) else -1
                val firstSub = if (wrap) l.getLineForOffset(vStart) else 0
                val lastSub = if (wrap) (if (vEnd >= 0) l.getLineForOffset(vEnd) else (l.lineCount - 1).coerceAtLeast(0)) else 0
                for (s in firstSub..lastSub) {
                    val x0 = textLeft + (if (s == firstSub) l.getHorizontalPosition(vStart, usePrimaryDirection = true) else l.getLineLeft(s))
                    val x1 = textLeft + when {
                        s == lastSub && vEnd >= 0 -> l.getHorizontalPosition(vEnd, usePrimaryDirection = true)
                        wrap -> l.getLineRight(s)
                        else -> l.size.width.toFloat()
                    }
                    if (x1 > x0) {
                        val y = lineTop(line) + s * lineH + lineH - 2f
                        drawLine(colors.composing, Offset(x0, y), Offset(x1, y), strokeWidth = 1.5f)
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawSquiggles(f: FrameGeo, diagByLine: Map<Int, List<DiagSeg>>, season: Season?) {
    with(f) {
        // diagnostic squiggles. Every getHorizontalPosition re-measures the line from its start, so on a long line
        // full of errors this loop cost (segments x line length) per frame: a Play ANR on 3.37-3.38 (drawEditor).
        // Long unwrapped lines visit their segments left to right and stop at the first one starting past the
        // viewport (positions only grow along LTR text, so the rest are off-screen too), and every squiggle path
        // is clipped to the viewport instead of being built across the whole off-screen width.
        val clipLeft = gutterEdge
        val clipRight = size.width
        for (line in visibleLines) {
            val segs = diagByLine[line] ?: continue
            val layout = layoutFor(line)
            val maxCol = doc.lineLength(line)
            val longLine = !wrap && maxCol > LONG_LINE_COLS
            for (seg in if (longLine) segs.sortedBy { it.startCol } else segs) {
                val color = when (seg.severity) {
                    UiSeverity.Error -> colors.error
                    UiSeverity.Warning -> if (seg.unused) colors.muted else colors.warning
                    UiSeverity.Info -> colors.info
                    UiSeverity.Hint -> colors.muted
                }
                val c0 = seg.startCol.coerceIn(0, maxCol)
                val c1 = seg.endCol.coerceIn(c0, maxCol)
                if (c1 <= c0) continue
                val drips = season == Season.Halloween && seg.severity == UiSeverity.Error
                val ice = season == Season.Winter && seg.severity == UiSeverity.Error
                if (!wrap) {
                    if (seg.startLayout !== layout) {
                        seg.startX = layout.getHorizontalPosition(rawToVisual(line, c0), usePrimaryDirection = true)
                        seg.startLayout = layout
                    }
                    val x0 = textLeft + seg.startX
                    if (longLine && x0 > clipRight) break
                    if (seg.endLayout !== layout) {
                        seg.endX = layout.getHorizontalPosition(rawToVisual(line, c1), usePrimaryDirection = true)
                        seg.endLayout = layout
                    }
                    val x1 = textLeft + seg.endX
                    if (x1 < clipLeft || x0 > clipRight) continue
                    wavyUnderline(color, x0, x1, lineTop(line) + lineH - 2f, clipLeft, clipRight)
                    if (drips) slimeDrips(slimeColor(color), max(x0, clipLeft), min(x1, clipRight), lineTop(line) + lineH - 1f, lineH, line * 31 + c0)
                    if (ice) icicles(iceColor(color), max(x0, clipLeft), min(x1, clipRight), lineTop(line) + lineH - 1f, lineH, line * 31 + c0)
                } else {
                    val v0 = rawToVisual(line, c0)
                    val v1 = rawToVisual(line, c1)
                    val firstSub = layout.getLineForOffset(v0)
                    val lastSub = layout.getLineForOffset(v1)
                    for (s in firstSub..lastSub) {
                        val x0 = textLeft + (if (s == firstSub) layout.getHorizontalPosition(v0, usePrimaryDirection = true) else layout.getLineLeft(s))
                        val x1 = textLeft + (if (s == lastSub) layout.getHorizontalPosition(v1, usePrimaryDirection = true) else layout.getLineRight(s))
                        wavyUnderline(color, x0, x1, lineTop(line) + s * lineH + lineH - 2f)
                        if (drips) slimeDrips(slimeColor(color), x0, x1, lineTop(line) + s * lineH + lineH - 1f, lineH, line * 31 + c0 + s)
                        if (ice) icicles(iceColor(color), x0, x1, lineTop(line) + s * lineH + lineH - 1f, lineH, line * 31 + c0 + s)
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawMarkDecorations(f: FrameGeo, decoByLine: Map<Int, List<DecoSeg>>) {
    with(f) {
        // Plugin decorations that mark rather than fill, drawn AFTER the diagnostic squiggles so a plugin's
        // line over the same text reads as the more specific claim. Same per-sub-row geometry as the squiggles.
        if (decoByLine.isNotEmpty()) {
            for (line in visibleLines) {
                val segs = decoByLine[line] ?: continue
                val layout = layoutFor(line)
                val maxCol = doc.lineLength(line)
                for (seg in segs) {
                    if (seg.style == UiDecorationStyle.Background) continue
                    val c0 = seg.startCol.coerceIn(0, maxCol)
                    val c1 = seg.endCol.coerceIn(c0, maxCol)
                    if (c1 <= c0) continue // nothing to underline on a line the range only crosses
                    val v0 = rawToVisual(line, c0)
                    val v1 = rawToVisual(line, c1)
                    // Same one-frame-stale-offset hazard as fillRange: this is decoration that re-renders next
                    // frame, so a layout mismatch skips the mark rather than taking the editor down.
                    runCatching {
                        val firstSub = if (wrap) layout.getLineForOffset(v0) else 0
                        val lastSub = if (wrap) layout.getLineForOffset(v1) else 0
                        for (sub in firstSub..lastSub) {
                            val x0 = textLeft + when {
                                sub == firstSub -> layout.getHorizontalPosition(v0, usePrimaryDirection = true)
                                else -> layout.getLineLeft(sub)
                            }
                            val x1 = textLeft + when {
                                sub == lastSub -> layout.getHorizontalPosition(v1, usePrimaryDirection = true)
                                else -> layout.getLineRight(sub)
                            }
                            if (x1 <= x0) continue
                            val top = lineTop(line) + sub * lineH
                            when (seg.style) {
                                UiDecorationStyle.Underline ->
                                    drawLine(seg.color, Offset(x0, top + lineH - 2f), Offset(x1, top + lineH - 2f), strokeWidth = 1f)
                                UiDecorationStyle.WavyUnderline ->
                                    wavyUnderline(seg.color, x0, x1, top + lineH - 2f)
                                UiDecorationStyle.DottedUnderline ->
                                    dottedUnderline(seg.color, x0, x1, top + lineH - 2f, metrics.charWidth)
                                UiDecorationStyle.Box ->
                                    drawRect(seg.color, Offset(x0, top + 1f), Size(x1 - x0, lineH - 2f), style = Stroke(1f))
                                // Background is filled in the layer above; Foreground/Strikethrough travel as
                                // span styles and never reach a DecoSeg.
                                else -> Unit
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawBracketBoxes(f: FrameGeo, bracketPair: Pair<Int, Int>?) {
    with(f) {
        // matching-bracket boxes
        bracketPair?.let { (open, close) ->
            for (off in intArrayOf(open, close)) {
                if (off < 0 || off >= doc.length) continue
                val line = doc.lineForOffset(off)
                if (line !in firstVisible..lastVisible) continue
                val x0 = xOf(line, off)
                val x1 = xOf(line, off + 1)
                drawRect(
                    color = colors.caret.copy(alpha = 0.45f),
                    topLeft = Offset(x0, yTopOf(line, off)),
                    size = Size(x1 - x0, lineH),
                    style = Stroke(width = 1f),
                )
            }
        }
    }
}

private fun DrawScope.drawGutter(f: FrameGeo, diagByLine: Map<Int, List<DiagSeg>>, foldableStartLines: Set<Int>, hoveredLine: Int, numberLayout: (Int) -> TextLayoutResult, foldStripWidth: Float, season: Season?) {
    with(f) {
        // gutter: opaque background over anything scrolled beneath it, then the band slice + numbers
        // A scrolling gutter is the same picture slid left by the horizontal scroll, until it is off screen.
        val dotR = 2.5.dp.toPx()
        // The fold strip occupies the inner [gutterWidth - foldStripWidth, gutterWidth) band; numbers right-align
        // just left of it so a chevron never overlaps a number.
        val numberRight = gutterWidth - foldStripWidth - 4.dp.toPx()
        val chevronCx = gutterWidth - foldStripWidth / 2f
        if (gutterEdge > 0f) translate(left = gutterEdge - gutterWidth) {
            drawRect(colors.background, Offset(0f, 0f), Size(gutterWidth, size.height))
            if (sel.collapsed && caretLine in firstVisible..lastVisible) {
                drawRect(colors.currentLine, Offset(0f, lineTop(caretLine) + caretSubRow * lineH), Size(gutterWidth, lineH))
            }
            for (line in visibleLines) {
                val segs = diagByLine[line]
                val hasError = segs?.any { it.severity == UiSeverity.Error } == true
                val hasWarning = !hasError && segs?.any { it.severity == UiSeverity.Warning } == true
                val numColor = when {
                    hasError -> colors.error
                    hasWarning -> colors.warning
                    line == caretLine -> colors.gutterCurrent
                    else -> colors.gutterText
                }
                if (hasError || hasWarning) {
                    drawCircle(
                        color = if (hasError) colors.error else colors.warning,
                        radius = dotR,
                        center = Offset(5.dp.toPx() + dotR, lineTop(line) + lineH / 2f),
                    )
                }
                // Fold chevron: a collapsed fold always shows ▸ (so it can be re-expanded); an open foldable line
                // shows ▾ on the caret line and on mouse hover (IntelliJ-style — hover is a no-op on touch).
                val collapsed = foldModel.foldStartingAt(line) != null
                val expandable = !collapsed && line in foldableStartLines
                if (collapsed || (expandable && (line == caretLine || line == hoveredLine))) {
                    drawFoldChevron(chevronCx, lineTop(line) + lineH / 2f, expanded = !collapsed, color = colors.gutterCurrent)
                }
                val num = numberLayout(line + 1)
                drawText(
                    num,
                    color = numColor,
                    topLeft = Offset(
                        numberRight - num.size.width,
                        lineTop(line) + (lineH - num.size.height) / 2f,
                    ),
                )
            }
            // A hairline at the gutter's right edge separates it from the code area; in winter, a string of fairy lights.
            if (season == Season.Winter) {
                gutterLights(gutterWidth, visibleLines.filter { it % LIGHT_EVERY_LINES == 0 }.map { it to lineTop(it) + lineH / 2f }, lineH, colors.gutterBorder)
            } else {
                drawLine(colors.gutterBorder, Offset(gutterWidth, 0f), Offset(gutterWidth, size.height), strokeWidth = 1f)
            }
        }
    }
}

private fun DrawScope.drawHandles(f: FrameGeo, handlesVisible: Boolean, handleColor: Color) {
    with(f) {
        // touch selection handles (under the selection edges / the caret)
        if (handlesVisible) {
            val r = 6.dp.toPx()
            val points = if (sel.collapsed) listOf(sel.start) else listOf(sel.min, sel.max)
            for (off in points) {
                val line = doc.lineForOffset(off)
                if (line !in firstVisible..lastVisible) continue
                val x = xOf(line, off)
                if (x < gutterEdge) continue
                drawCircle(handleColor, r, Offset(x, yTopOf(line, off) + lineH + r * 0.8f))
            }
        }
    }
}

private fun DrawScope.drawStickyHeaders(f: FrameGeo, stickyHeadersFor: (Int) -> List<UiFileSymbol>, numberLayout: (Int) -> TextLayoutResult, foldStripWidth: Float): Float {
    return with(f) {
        val numberRight = gutterWidth - foldStripWidth - 4.dp.toPx()
        // sticky scroll headers — the declarations enclosing the top visible line, pinned at the top. Drawn LAST
        // (over the scrolling code) and reads the live scroll offset in the draw phase, so it tracks a fling with
        // no recomposition. Pinned horizontally (ignores hOff) so a header stays anchored when scrolled sideways.
        var codeTop = 0f
        if (firstVisible > 0) {
            val sticky = stickyHeadersFor(firstVisible)
            if (sticky.isNotEmpty()) {
                val pinnedLeft = gutterEdge + metrics.padLeft
                for ((i, item) in sticky.withIndex()) {
                    val line = doc.lineForOffset(item.nameOffset.coerceIn(0, doc.length))
                    val y = i * lineH
                    drawRect(colors.background, Offset(0f, y), Size(size.width, lineH)) // mask scrolling code beneath
                    val num = numberLayout(line + 1)
                    if (gutterEdge > 0f) {
                        val numLeft = numberRight - num.size.width - (gutterWidth - gutterEdge)
                        drawText(num, color = colors.gutterText, topLeft = Offset(numLeft, y + (lineH - num.size.height) / 2f))
                    }
                    clipRect(left = gutterEdge, top = y, right = size.width, bottom = y + lineH) {
                        drawText(layoutFor(line), topLeft = Offset(pinnedLeft, y))
                    }
                }
                val bottom = sticky.size * lineH
                drawLine(colors.gutterBorder, Offset(0f, bottom), Offset(size.width, bottom), strokeWidth = 1f)
                codeTop = bottom
            }
        }
        codeTop
    }
}


/**
 * The caret, at its animated content position minus the scroll, so it glides to a new spot. It is drawn in a
 * layer of its own above [drawEditor]'s: a blink then changes only that layer's alpha, and a glide redraws only
 * this, instead of the whole editor. Clipped to the code area below [codeTop], the bottom of the sticky headers
 * [drawEditor] returned, since the headers cover the code scrolled under them.
 */
internal fun DrawScope.drawCaret(
    caretContent: Offset,
    vOff: Float,
    hOff: Float,
    gutterWidth: Float,
    codeTop: Float,
    lineHeight: Float,
    color: Color,
    style: CaretStyle = CaretStyle.Line,
    /** One monospace cell, which [CaretStyle.Block] and [CaretStyle.Underline] cover. */
    charWidth: Float = 0f,
    /** Seconds on a running clock, for [CaretStyle.Candle]'s flicker; ignored by the other styles. */
    flameTime: Float = 0f,
) {
    val cx = caretContent.x - hOff
    val cy = caretContent.y - vOff
    // The candle's flame rises above its own line, so its row can still show while the line itself is under
    // the sticky headers' bottom edge; the clip below is what keeps it off the headers.
    val rise = if (style == CaretStyle.Candle) lineHeight * 0.5f else 0f
    if (cy + lineHeight <= codeTop - rise || cy >= size.height) return
    clipRect(left = gutterWidth, top = codeTop, right = size.width, bottom = size.height) {
        val cell = if (charWidth > 0f) charWidth else lineHeight * 0.6f
        when (style) {
            CaretStyle.Line -> drawRect(color, Offset(cx - 1f, cy), Size(2.dp.toPx(), lineHeight))
            // Translucent, so the character under it stays readable without redrawing the text inverted.
            CaretStyle.Block -> drawRect(color.copy(alpha = color.alpha * 0.45f), Offset(cx, cy), Size(cell, lineHeight))
            CaretStyle.Underline -> {
                val h = 2.dp.toPx()
                drawRect(color, Offset(cx, cy + lineHeight - h), Size(cell, h))
            }
            CaretStyle.Candle -> drawCandle(cx, cy, lineHeight, color, flameTime)
        }
    }
}

/**
 * A wax candle in the caret's place: the stick spans the lower part of the line, in the caret color so it
 * still follows the scheme, and a two-tone flame sits on the wick. The flame's height and lean are a sum of
 * unrelated sines, so the flicker never visibly repeats.
 */
private fun DrawScope.drawCandle(cx: Float, cy: Float, lineHeight: Float, color: Color, t: Float) {
    val stickW = 3.dp.toPx()
    val stickTop = cy + lineHeight * 0.28f
    drawRect(color, Offset(cx - stickW / 2f, stickTop), Size(stickW, cy + lineHeight - stickTop))
    // A darker wick, so the flame reads as sitting on something rather than floating.
    val wickH = 1.5.dp.toPx()
    drawRect(Color(0xFF3A2A1E), Offset(cx - 0.5.dp.toPx(), stickTop - wickH), Size(1.dp.toPx(), wickH))

    val flicker = 1f + 0.09f * kotlin.math.sin(t * 11f) + 0.05f * kotlin.math.sin(t * 17.3f + 1f)
    val lean = 0.7.dp.toPx() * kotlin.math.sin(t * 7.1f)
    val base = stickTop - wickH * 0.4f
    val h = lineHeight * 0.48f * flicker
    val w = 4.2.dp.toPx()

    // A soft halo that fades to nothing, so it lights the text around the flame instead of sitting on it.
    val glowCenter = Offset(cx + lean * 0.5f, base - h * 0.45f)
    // Android's RadialGradient throws on a radius that is not positive (a zero line height gives exactly 0).
    if (h * 0.95f > 0f) drawCircle(
        Brush.radialGradient(listOf(Color(0xFFFF9A2E).copy(alpha = 0.28f), Color.Transparent), glowCenter, h * 0.95f),
        radius = h * 0.95f,
        center = glowCenter,
    )
    drawPath(flamePath(cx, base, w, h, lean), Color(0xFFFF8A1F))
    drawPath(flamePath(cx, base, w * 0.5f, h * 0.6f, lean * 0.6f), Color(0xFFFFE27A))
}

/** A teardrop standing on ([cx], [base]): round at the bottom, its tip [h] above and [lean] to the side. */
private fun flamePath(cx: Float, base: Float, w: Float, h: Float, lean: Float) = Path().apply {
    moveTo(cx, base)
    cubicTo(cx - w, base, cx - w * 0.7f, base - h * 0.55f, cx + lean, base - h)
    cubicTo(cx + w * 0.7f, base - h * 0.55f, cx + w, base, cx, base)
    close()
}

/** Cap on pinned sticky-header rows (deeper nesting drops the outermost), so they never eat the viewport. */
/**
 * The index range of [matches] (sorted by start, non-overlapping, so their ends are sorted too) that can touch
 * the document range `[from, to]`: every match ending at or after [from] and starting at or before [to]. Two
 * binary searches, so a frame over a file with thousands of matches visits only the visible handful.
 */
internal fun visibleMatchIndices(matches: List<Match>, from: Int, to: Int): IntRange {
    var lo = 0
    var hi = matches.size
    while (lo < hi) { // first match whose end reaches [from]
        val mid = (lo + hi) ushr 1
        if (matches[mid].end < from) lo = mid + 1 else hi = mid
    }
    val first = lo
    lo = first
    hi = matches.size
    while (lo < hi) { // first match starting past [to]
        val mid = (lo + hi) ushr 1
        if (matches[mid].start <= to) lo = mid + 1 else hi = mid
    }
    return first until lo
}

internal const val STICKY_MAX = 3

/** Tab width the indent-guide layer counts each `\t` as (a flat advance, matching the original guide code). */
internal const val INDENT_GUIDE_TAB_WIDTH = 4

/** Size cap on the per-line indent cache before it's cleared wholesale (indent recompute is cheap). */
internal const val INDENT_CACHE_MAX = 4096

/**
 * Leading-whitespace width of [line] in display columns — spaces count 1, tabs count [tabWidth] each (a flat
 * advance, not a tab-stop round, matching the indent-guide layer's long-standing behaviour). Returns -1 for a
 * blank line (no non-whitespace char), which the guide layer bridges from its nearest non-blank neighbours.
 * Pure and rope-only (no shaping), so it's unit-testable without a `TextMeasurer`.
 */
internal fun leadingIndentCols(doc: EditorDocument, line: Int, tabWidth: Int): Int {
    val end = doc.lineEnd(line)
    var i = doc.lineStart(line)
    var c = 0
    while (i < end) {
        when (doc.charAt(i)) {
            ' ' -> c++
            '\t' -> c += tabWidth
            else -> return c
        }
        i++
    }
    return -1
}

/**
 * The declarations enclosing [firstVisibleLine] — i.e. whose name line has scrolled above the viewport top but
 * whose body still spans it — outermost→innermost, capped to [max] (keeping the innermost). Pure, so the canvas
 * draw and the tap hit-test compute identical rows. Empty when nothing encloses the top line.
 */
internal fun stickyHeaderItems(
    structure: List<UiFileSymbol>,
    firstVisibleLine: Int,
    doc: EditorDocument,
    max: Int,
): List<UiFileSymbol> {
    if (structure.isEmpty()) return emptyList()
    val enclosing = structure.filter {
        val nameLine = doc.lineForOffset(it.nameOffset.coerceIn(0, doc.length))
        val endLine = doc.lineForOffset(it.endOffset.coerceIn(0, doc.length))
        firstVisibleLine in (nameLine + 1)..endLine
    }.sortedBy { doc.lineForOffset(it.nameOffset.coerceIn(0, doc.length)) }
    return if (enclosing.size <= max) enclosing else enclosing.subList(enclosing.size - max, enclosing.size)
}

/** A small fold chevron centered at ([cx], [cy]): ▾ when [expanded] (an open foldable line), ▸ when collapsed. */
private fun DrawScope.drawFoldChevron(cx: Float, cy: Float, expanded: Boolean, color: Color) {
    val r = 3.2.dp.toPx()
    val path = Path().apply {
        if (expanded) { // ▾ points down
            moveTo(cx - r, cy - r * 0.6f); lineTo(cx + r, cy - r * 0.6f); lineTo(cx, cy + r * 0.7f)
        } else {        // ▸ points right
            moveTo(cx - r * 0.6f, cy - r); lineTo(cx + r * 0.7f, cy); lineTo(cx - r * 0.6f, cy + r)
        }
        close()
    }
    drawPath(path, color.copy(alpha = 0.8f))
}

/** A squiggly underline from [x1] to [x2] at baseline [y] (a tight triangle wave reads as wavy). */
/**
 * A dotted rule under a range, for a mark weaker than a diagnostic. Drawn as short dashes about a third of a
 * character wide, so the dot spacing scales with the editor's font size rather than being fixed in pixels.
 */
private fun DrawScope.dottedUnderline(color: Color, x1: Float, x2: Float, y: Float, charWidth: Float) {
    val step = max(2f, charWidth / 3f)
    var x = x1
    while (x < x2) {
        val end = min(x + step * 0.5f, x2)
        drawLine(color, Offset(x, y), Offset(end, y), strokeWidth = 1f)
        x += step
    }
}

/** Squiggles longer than the long-line threshold take the bounded path in the diagnostic loop. */
private const val LONG_LINE_COLS = 1000

/**
 * A wavy underline from [x1] to [x2], drawn only inside [[clipLeft], [clipRight]]. Clipping starts on a whole
 * wave (an even number of steps past [x1]), so the pattern stays put under the text while scrolling sideways.
 */
private fun DrawScope.wavyUnderline(
    color: Color, x1: Float, x2: Float, y: Float,
    clipLeft: Float = Float.NEGATIVE_INFINITY, clipRight: Float = Float.POSITIVE_INFINITY,
) {
    val amplitude = 1.6f
    val step = 2.2f
    val start = if (x1 < clipLeft) x1 + floor((clipLeft - x1) / (2 * step)) * (2 * step) else x1
    val end = min(x2, clipRight)
    if (end <= start) return
    // One path, refilled per squiggle: every visible error and warning is drawn on every frame of a scroll.
    // The canvas copies the path as it records it, so refilling it after the draw is safe.
    val path = squigglePath
    path.reset()
    path.moveTo(start, y)
    var x = start
    var up = true
    while (x < end) {
        val nx = (x + step).coerceAtMost(end)
        path.lineTo(nx, if (up) y - amplitude else y + amplitude)
        x = nx
        up = !up
    }
    drawPath(path, color, style = SquiggleStroke)
}

/** [wavyUnderline]'s path, reused; drawing happens on the UI thread only. */
private val squigglePath = Path()

private val SquiggleStroke = Stroke(width = 1.4f)

/** How wide a column edit's extra carets are drawn, in pixels. */
private const val EXTRA_CARET_WIDTH = 3f

/** How strongly a method separator is drawn, as a share of the line-number colour. */
private const val SEPARATOR_ALPHA = 0.45f
