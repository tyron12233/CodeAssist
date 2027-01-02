package dev.ide.ui.editor

import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.foundation.gestures.Scrollable2DState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.rememberScrollable2DState
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import dev.ide.ui.backend.UiFileSymbol
import dev.ide.ui.editor.core.EditorCaretGeometry
import dev.ide.ui.editor.core.EditorImeHandle
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.editor.core.WrapModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.floor
import kotlin.math.max

/**
 * The editor's viewport geometry: the scroll offsets, the word-wrap projection ([WrapModel] + [VLayout]), and
 * the coordinate helpers that map between viewport pixels and document offsets (caret placement, tap → offset,
 * fold hit-testing, sticky-header hit-testing). Pulled out of [CodeEditor] to keep its emission composable under
 * ART's per-method instruction limit.
 *
 * Reads its render inputs (metrics, gutter width, the render cache) LIVE through [render], which
 * [rememberEditorGeometry] re-points every recomposition — so a zoom (which rebuilds [EditorRenderState]) is
 * picked up without recreating this holder, keeping the scroll offset put across a zoom.
 */
@Stable
internal class EditorGeometry(private val session: EditorSession) {
    lateinit var render: EditorRenderState
    lateinit var viewport: MutableState<IntSize>
    /** The editor content's offset within the IME root view, for CursorAnchorInfo in view-pixel space. */
    lateinit var contentInWindow: MutableState<Offset>
    lateinit var vOffset: MutableFloatState
    lateinit var hOffset: MutableFloatState
    lateinit var vScroll: ScrollableState
    lateinit var hScroll: ScrollableState
    lateinit var scroll2D: Scrollable2DState
    /** The file's declarations, fetched debounced by the host; drives sticky headers + their hit-testing. */
    lateinit var editorStructure: MutableState<List<UiFileSymbol>>

    /** Furthest right edge (content-space px, gutter excluded) reached by an inline diagnostic chip that sticks
     *  out past the end of its line — folded into [contentWidth] so horizontal scrolling can reveal the whole
     *  chip. The chips overlay writes it after measuring; 0 when no chip overhangs the text. */
    val chipExtent: MutableFloatState = mutableFloatStateOf(0f)

    private lateinit var wrapModel: WrapModel

    // ---- per-frame inputs, refreshed by rememberEditorGeometry ----
    var wordWrap: Boolean = false
    /** The gutter scrolls sideways with the code instead of staying pinned (Settings → Editor). */
    var gutterScrolls: Boolean by mutableStateOf(false)
    var wrapActive: Boolean = false
    var wrapWidthPx: Int = 0
    var wrapCols: Int = 0
    var wrapIndentActive: Boolean = false
    var wrapMaxIndentCols: Int = 0
    var wrapExtraIndentCols: Int = 4

    private val metrics get() = render.metrics
    private val gutterWidthPx get() = render.gutterWidthPx

    // The vertical projection the renderer + geometry share. `correctRange` shapes the on-screen lines and
    // records their exact wrapped height (the draw calls it before positioning), so what's visible is
    // pixel-aligned while off-screen rows ride the estimate.
    // IMPORTANT: read the fold model LIVE (`session.foldModel`), not a captured snapshot — the gesture
    // detectors hold this object across recompositions, so a captured fold model would map taps through a stale
    // line count after an edit. The session + wrapModel are stable instances; their mutable state is read fresh.
    val vlayout: VLayout = object : VLayout {
        private val fold get() = session.foldModel
        override val totalRows: Int
            get() = if (wrapActive) {
                wrapModel.ensure(fold); wrapModel.totalRows
            } else fold.visualLineCount

        override fun topRow(line: Int): Int =
            if (wrapActive) {
                wrapModel.ensure(fold); wrapModel.topRow(line)
            } else fold.visualForDocLine(line)

        override fun rowsOf(line: Int): Int {
            val f = fold
            return when {
                wrapActive -> {
                    wrapModel.ensure(f); wrapModel.rowsOf(line)
                }

                f.isHidden(line) -> 0
                else -> 1
            }
        }

        override fun docLineForRow(row: Int): Int =
            if (wrapActive) {
                wrapModel.ensure(fold); wrapModel.docLineForRow(row)
            } else fold.docLineForVisual(row)

        override fun correctRange(first: Int, last: Int) {
            if (!wrapActive) return
            val f = fold
            var ln = first.coerceAtLeast(0)
            val end = last.coerceAtMost(session.doc.lineCount - 1)
            while (ln <= end) {
                if (!f.isHidden(ln) && f.foldStartingAt(ln) == null)
                    wrapModel.setRows(ln, render.layoutFor(ln).lineCount)
                ln++
            }
            wrapModel.ensure(f)
        }
    }

    fun contentHeight() = metrics.padTop + vlayout.totalRows * metrics.lineHeight + metrics.padBottom

    fun contentWidth() = if (wrapActive) viewport.value.width.toFloat()
    else max(
        metrics.padLeft + max(
            render.renderCache.measuredMaxWidth,
            session.maxLineChars * metrics.charWidth,
        ),
        chipExtent.floatValue, // a diagnostic chip overhanging its line extends the scrollable width
    ) + metrics.padRight

    fun maxV() = (contentHeight() - viewport.value.height).coerceAtLeast(0f)
    fun maxH() =
        if (wrapActive) 0f else (contentWidth() - (viewport.value.width - gutterWidthPx)).coerceAtLeast(0f)

    // Cheap monospace estimate of a line's wrap-row count — count display columns (tabs to 4-col stops); the
    // first row holds `wrapCols`, continuation rows hold `wrapCols - indent`. No text shaping; on-screen lines
    // are corrected to the exact lineCount in [VLayout.correctRange], so this only sizes the OFF-screen extent.
    fun estimateWrapRows(line: Int): Int {
        if (wrapCols <= 0) return 1
        val d = session.doc
        val end = d.lineEnd(line)
        var cols = 0
        var leading = -1
        var i = d.lineStart(line)
        while (i < end) {
            val ch = d.charAt(i)
            if (leading < 0 && ch != ' ' && ch != '\t') leading = cols
            cols += if (ch == '\t') 4 - (cols % 4) else 1
            i++
        }
        if (cols <= wrapCols) return 1
        val indent =
            if (wrapIndentActive) ((if (leading < 0) cols else leading) + wrapExtraIndentCols).coerceAtMost(wrapMaxIndentCols)
            else 0
        val contCols = (wrapCols - indent).coerceAtLeast(1)
        return 1 + (cols - wrapCols + contCols - 1) / contCols
    }

    // ---- geometry helpers (viewport coordinates ↔ document offsets) — routed through [vlayout] so a collapsed
    // region occupies one visual row and a wrapped line occupies several; within a line, the line's own
    // TextLayoutResult resolves the wrapped sub-row (getLineForOffset/getLineTop) and the x position ----
    fun lineTop(line: Int) =
        metrics.padTop + vlayout.topRow(line) * metrics.lineHeight - vOffset.floatValue

    fun textLeft() = gutterWidthPx + metrics.padLeft - hOffset.floatValue

    /** How far the gutter has slid off the left edge: 0 while it is pinned, else the horizontal scroll up to
     *  the gutter's own width. Reads the scroll, so call it in a draw, layout or gesture, not in composition. */
    fun gutterShift(): Float =
        if (gutterScrolls) hOffset.floatValue.coerceIn(0f, gutterWidthPx) else 0f

    /** The x where the gutter ends and the code area begins on screen. [gutterWidthPx] stays the origin the
     *  text is laid out from; this is the edge to clip and hit-test against. */
    fun gutterEdge(): Float = gutterWidthPx - gutterShift()

    /** line, xInViewport, topInViewport (of the sub-row). */
    fun caretGeometry(offset: Int): Triple<Int, Float, Float> {
        val doc = session.doc
        val line = doc.lineForOffset(offset)
        val layout = render.layoutFor(line)
        val vcol = layout.clampColumn(render.renderCache.rawToVisual(line, offset - doc.lineStart(line)))
        val x = layout.getHorizontalPosition(vcol, usePrimaryDirection = true)
        val subTop = if (wordWrap) layout.getLineTop(layout.getLineForOffset(vcol)) else 0f
        return Triple(line, textLeft() + x, lineTop(line) + subTop)
    }

    /** The document line shown at viewport [y] (the fold-start line when [y] is on a collapsed row). */
    fun lineAtY(y: Float): Int {
        val row = floor((y + vOffset.floatValue - metrics.padTop) / metrics.lineHeight)
            .toInt().coerceIn(0, (vlayout.totalRows - 1).coerceAtLeast(0))
        return vlayout.docLineForRow(row)
    }

    /**
     * The inclusive document-line range currently on screen, as the plugin editor layers see it.
     *
     * Derived from [lineAtY] at both edges of the viewport rather than from a line count and a height, so it
     * is correct under soft wrap and collapsed folds. One extra line at each end, so a widget anchored to a
     * line that is half-scrolled into view is placed before it is needed rather than popping in.
     */
    fun visibleLineRange(): IntRange {
        val height = viewport.value.height.toFloat()
        val first = (lineAtY(0f) - 1).coerceAtLeast(0)
        val last = (lineAtY(height) + 1).coerceAtMost((session.doc.lineCount - 1).coerceAtLeast(0))
        return first..last.coerceAtLeast(first)
    }

    /** If [pos] lands on a pinned sticky-header row, the declaration it stands for (to jump to); else null.
     *  Mirrors the renderer's [stickyHeaderItems] so the hit-test and the drawn rows always agree. */
    fun stickyHeaderHit(pos: Offset): UiFileSymbol? {
        val structure = editorStructure.value
        if (structure.isEmpty()) return null
        val firstVisibleLine = lineAtY(0f)
        if (firstVisibleLine <= 0) return null
        val sticky = stickyHeaderItems(structure, firstVisibleLine, session.doc, STICKY_MAX)
        if (sticky.isEmpty()) return null
        return sticky.getOrNull(floor(pos.y / metrics.lineHeight).toInt())
    }

    /** Handle a tap that targets folding: the gutter fold strip toggles the line's fold; tapping a collapsed
     *  line's placeholder (the dimmed `...` past the visible prefix) expands it. Returns true when handled. */
    fun foldActionAt(pos: Offset): Boolean {
        val doc = session.doc
        val line = lineAtY(pos.y)
        val startsFold = session.foldRegions.any { doc.lineForOffset(it.start) == line }
        if (startsFold && pos.x >= gutterEdge() - render.foldStripPx && pos.x < gutterEdge()) {
            return session.toggleFoldAtLine(line)
        }
        val info = session.foldModel.foldStartingAt(line)
        if (info != null && pos.x >= textLeft()) {
            val prefixCols = (info.prefixEnd - doc.lineStart(line)).coerceAtLeast(0)
            val composite = render.compositeLayoutFor(line)
            val prefixX = textLeft() + composite.getHorizontalPosition(composite.clampColumn(prefixCols), usePrimaryDirection = true)
            if (pos.x >= prefixX) return session.toggleFoldAtLine(line)
        }
        return false
    }

    fun offsetAt(pos: Offset): Int {
        val doc = session.doc
        val line = lineAtY(pos.y)
        val xInLine = pos.x - textLeft()
        val layout = render.layoutFor(line)
        // y within the line's paragraph picks the wrapped sub-row; mid-row when not wrapping (single row).
        val yInLine = if (wrapActive)
            ((pos.y + vOffset.floatValue - metrics.padTop) - vlayout.topRow(line) * metrics.lineHeight)
                .coerceIn(0f, (layout.size.height - 1f).coerceAtLeast(0f))
        else metrics.lineHeight / 2f
        val visualCol = layout.getOffsetForPosition(Offset(xInLine.coerceAtLeast(0f), yInLine))
        val col = render.renderCache.visualToRaw(line, visualCol)
        // On a collapsed fold-start line only the prefix (text before the fold) is real; clamp the caret there.
        val maxCol = session.foldModel.foldStartingAt(line)?.let { it.prefixEnd - doc.lineStart(line) }
            ?: doc.lineLength(line)
        return doc.lineStart(line) + col.coerceAtMost(maxCol)
    }

    /** The caret's target position in CONTENT space (scroll-independent) for the caret glide animation. Uses the
     *  VISUAL row (folds above it shrink Y) plus the wrapped sub-row within the line. */
    fun caretTargetContent(): Offset {
        val off = session.selection.end
        val d = session.doc
        val ln = d.lineForOffset(off)
        val layout = render.layoutFor(ln)
        val vcol = layout.clampColumn(render.renderCache.rawToVisual(ln, off - d.lineStart(ln)))
        val x = gutterWidthPx + metrics.padLeft + layout.getHorizontalPosition(vcol, usePrimaryDirection = true)
        val subTop = if (wordWrap) layout.getLineTop(layout.getLineForOffset(vcol)) else 0f
        return Offset(x, metrics.padTop + vlayout.topRow(ln) * metrics.lineHeight + subTop)
    }

    internal fun setWrapModel(m: WrapModel) {
        wrapModel = m
    }
}

@Composable
internal fun rememberEditorGeometry(
    session: EditorSession,
    render: EditorRenderState,
    editorIme: EditorImeHandle,
    wordWrap: Boolean,
    wrapIndent: Boolean,
    /** A split pane's other view of this buffer (see `CodeEditor`'s passiveSelection): it neither follows the
     *  editing view's caret nor writes the session's scroll anchor or IME geometry. */
    passive: Boolean = false,
): EditorGeometry {
    val density = LocalDensity.current
    val state = remember(session) { EditorGeometry(session) }
    state.render = render
    state.wordWrap = wordWrap

    state.viewport = remember { mutableStateOf(IntSize.Zero) }
    state.contentInWindow = remember { mutableStateOf(Offset.Zero) }
    state.vOffset = remember(session) { mutableFloatStateOf(0f) }
    state.hOffset = remember(session) { mutableFloatStateOf(0f) }
    state.editorStructure = remember(session) { mutableStateOf(emptyList()) }

    // ---- soft wrap: a variable-height vertical projection, engaged only when [wordWrap] is on ----
    // Off, the editor keeps its O(1) one-row-per-line geometry (the [FoldModel] path); on, [WrapModel] turns
    // per-line wrap-row counts into a fold-aware row prefix sum.
    val wrapModel = remember(session) { WrapModel() }
    state.setWrapModel(wrapModel)
    val metrics = render.metrics
    val gutterWidthPx = render.gutterWidthPx
    val viewportWidth = state.viewport.value.width
    val wrapWidthPx = if (wordWrap && viewportWidth > 0)
        (viewportWidth - gutterWidthPx - metrics.padLeft - metrics.padRight).toInt()
            .coerceAtLeast(maxOf(1, (metrics.charWidth * 8f).toInt()))
    else 0
    render.renderCache.setWrapWidth(wrapWidthPx)
    val wrapCols = if (wrapWidthPx > 0) (wrapWidthPx / metrics.charWidth).toInt().coerceAtLeast(1) else 0
    // Smart wrap indent (IntelliJ-style): continuation rows align under the line's own indent. Capped at half
    // the wrap width so wrapped text always keeps room. The indent is applied during measurement in the line
    // cache (TextIndent.restLine), so all caret/tap/selection geometry tracks it automatically.
    val wrapIndentActive = wordWrap && wrapIndent && wrapWidthPx > 0
    val wrapMaxIndentCols = if (wrapCols > 0) wrapCols / 2 else 0
    val wrapExtraIndentCols = 4
    render.renderCache.setWrapIndent(
        wrapIndentActive,
        with(density) { metrics.charWidth.toSp() },
        wrapMaxIndentCols,
        wrapExtraIndentCols,
    )
    state.wrapWidthPx = wrapWidthPx
    state.wrapCols = wrapCols
    state.wrapIndentActive = wrapIndentActive
    state.wrapMaxIndentCols = wrapMaxIndentCols
    state.wrapExtraIndentCols = wrapExtraIndentCols
    // Wrap geometry is "active" only once the viewport has been measured (wrapWidthPx > 0). Until then — the
    // first frame after open/rotate — fall back to the fold model's one-row-per-line mapping.
    state.wrapActive = wrapWidthPx > 0

    // (Re-)seed estimates on width / indent change and on STRUCTURAL edits (line add/remove → indices shift, so
    // a fresh estimate realigns them). Deliberately NOT keyed on textRevision: a same-line edit must NOT
    // re-estimate, because that would overwrite the exact wrap heights `correctRange` recorded for the visible
    // lines. The edited line's own height is re-corrected by the next draw (it's visible); lines above the caret
    // are untouched, so the caret's row stays exact.
    //
    // A line added or removed by an edit is followed by splicing the counts (the listener below) and estimating
    // only the new lines, not by re-estimating the file: that walked every character of every line on the main
    // thread on each Enter in a wrapped file. A full estimate still runs when the width or indent changes, or when
    // the line count moved without an edit the listener saw (the buffer replaced wholesale).
    val wrapEstimateSig = remember(session) { mutableStateOf<Any?>(null) }
    val wrapLive = rememberUpdatedState(wordWrap && wrapWidthPx > 0)
    DisposableEffect(session, wrapModel) {
        val listener: (Int, Int) -> Unit = { from, delta ->
            if (wrapLive.value && wrapModel.lineCount + delta == session.doc.lineCount) {
                wrapModel.shiftLines(from, delta)
                if (delta > 0) for (ln in from until from + delta) wrapModel.setRows(ln, state.estimateWrapRows(ln))
            }
        }
        session.linesShiftedListeners += listener
        onDispose { session.linesShiftedListeners -= listener }
    }
    if (wordWrap && wrapWidthPx > 0) {
        val sig = Pair(wrapWidthPx, wrapIndentActive)
        if (wrapEstimateSig.value != sig || wrapModel.lineCount != session.doc.lineCount) {
            wrapEstimateSig.value = sig
            wrapModel.resize(session.doc.lineCount)
            for (ln in 0 until session.doc.lineCount) wrapModel.setRows(ln, state.estimateWrapRows(ln))
        }
    }

    // ---- scrolling: plain offsets read in the draw phase (a fling never recomposes) ----
    val vOffset = state.vOffset
    val hOffset = state.hOffset
    state.vScroll = rememberScrollableState { delta ->
        val old = vOffset.floatValue
        val new = (old + delta).coerceIn(0f, state.maxV())
        vOffset.floatValue = new
        new - old
    }
    state.hScroll = rememberScrollableState { delta ->
        val old = hOffset.floatValue
        val mH = state.maxH()
        val new = (old + delta).coerceIn(0f, mH)
        hOffset.floatValue = new
        session.hScrollOffsetPx = new
        session.hScrollMaxPx = mH
        new - old
    }
    // Two-axis (free) scrolling: one state pans both offsets from a single drag, so a diagonal swipe moves
    // vertically and horizontally at once. `scrollable2D` has no `reverseDirection`, so the natural-scroll sign
    // is applied here; the consumed Offset is reported back in the input frame for fling/nested-scroll.
    state.scroll2D = rememberScrollable2DState { delta ->
        val oldV = vOffset.floatValue
        val newV = (oldV - delta.y).coerceIn(0f, state.maxV())
        vOffset.floatValue = newV
        val oldH = hOffset.floatValue
        val mH = state.maxH()
        val newH = (oldH - delta.x).coerceIn(0f, mH)
        hOffset.floatValue = newH
        session.hScrollOffsetPx = newH
        session.hScrollMaxPx = mH
        Offset(oldH - newH, oldV - newV)
    }

    // A zoom rescales the line metrics (hence the content size), and the viewport changes on resize/rotate; re-
    // clamp the scroll so a zoom-out can't strand the viewport past the document end. Re-clamp on fold changes
    // too: collapsing a region shrinks the content height without changing the line count.
    LaunchedEffect(
        render.codeStyle,
        session.doc.lineCount,
        session.maxLineChars,
        state.chipExtent.floatValue,
        session.foldRegions,
        state.viewport.value,
        wordWrap,
        wrapWidthPx,
        wrapIndentActive,
    ) {
        if (wordWrap) hOffset.floatValue = 0f // wrapped: there is no horizontal scroll
        vOffset.floatValue = vOffset.floatValue.coerceIn(0f, state.maxV())
        val mH = state.maxH()
        hOffset.floatValue = hOffset.floatValue.coerceIn(0f, mH)
        // Seed the extent mirror so an outside gesture (the right tool-window swipe) can defer to the editor
        // even before the first scroll — otherwise a leftward swipe on a just-opened long-line file would be
        // grabbed by the drawer instead of scrolling the code.
        session.hScrollOffsetPx = hOffset.floatValue
        session.hScrollMaxPx = mH
    }

    // If the caret lands inside a collapsed fold (go-to-definition, rename, programmatic navigation), reveal it.
    LaunchedEffect(session.selection, passive) {
        if (!passive) session.expandFoldAt(session.selection.end)
    }

    // Feed the platform IME bridge the caret's pixel geometry for CursorAnchorInfo (the keyboard positions its
    // floating UI / handwriting box from it). Viewport coordinates are offset by the content's window position so
    // they land in view-pixel space; best-effort (null when layout isn't ready) and only read by the Android node.
    DisposableEffect(editorIme, passive) {
        if (passive) return@DisposableEffect onDispose { }
        editorIme.caretGeometryProvider = {
            runCatching {
                val (_, x, top) = state.caretGeometry(session.selection.min)
                val base = state.contentInWindow.value
                val lineHeight = state.render.metrics.lineHeight // read live: a zoom rescales metrics
                EditorCaretGeometry(
                    horizontalPosition = base.x + x,
                    top = base.y + top,
                    baseline = base.y + top + lineHeight,
                    bottom = base.y + top + lineHeight,
                )
            }.getOrNull()
        }
        onDispose { editorIme.caretGeometryProvider = null }
    }

    // ---- bring the caret into view after every edit/caret move ----
    // While the symbol bar's trackpad floats a cursor, that cursor is what the user is steering, and it can be
    // past a line's end or between lines where the snapped caret is not: follow it instead.
    LaunchedEffect(session.editCount, state.viewport.value, session.floatingCaret, passive) {
        if (state.viewport.value == IntSize.Zero || passive) return@LaunchedEffect
        val doc = session.doc
        val floating = session.floatingCaret
        val line: Int
        val offsetInLine: Int
        var beyondText = 0f // a floating cursor's distance past the text it is beside, in px
        var lineFraction = 0f
        if (floating != null) {
            line = kotlin.math.floor(floating.line).toInt().coerceIn(0, doc.lineCount - 1)
            offsetInLine = floating.column.toInt().coerceAtMost(doc.lineLength(line))
            beyondText = (floating.column - offsetInLine) * metrics.charWidth
            lineFraction = floating.line - line
        } else {
            line = doc.lineForOffset(session.selection.end)
            offsetInLine = session.selection.end - doc.lineStart(line)
        }
        val layout = render.layoutFor(line)
        val vcol = layout.clampColumn(render.renderCache.rawToVisual(line, offsetInLine))
        val subTop = if (wordWrap) layout.getLineTop(layout.getLineForOffset(vcol)) else 0f
        val top = metrics.padTop + state.vlayout.topRow(line) * metrics.lineHeight + subTop + lineFraction * metrics.lineHeight
        val bottom = top + metrics.lineHeight
        val vh = state.viewport.value.height.toFloat()
        if (top < vOffset.floatValue) vOffset.floatValue = (top - metrics.lineHeight).coerceIn(0f, state.maxV())
        else if (bottom > vOffset.floatValue + vh) vOffset.floatValue =
            (bottom - vh + metrics.lineHeight).coerceIn(0f, state.maxV())
        // Horizontal follow only when not wrapping — a wrapped buffer never scrolls sideways.
        if (!wordWrap) {
            val caretX = layout.getHorizontalPosition(vcol, usePrimaryDirection = true) + beyondText
            val textViewW = state.viewport.value.width - gutterWidthPx - metrics.padLeft
            val margin = metrics.charWidth * 3
            // A scrolling gutter gives its width back to the code: the caret may sit anywhere right of the
            // screen's left edge, so following it does not drag the gutter back into view.
            val leftSlack = if (state.gutterScrolls) gutterWidthPx + metrics.padLeft else 0f
            if (caretX + leftSlack < hOffset.floatValue + margin) {
                hOffset.floatValue = (caretX + leftSlack - margin).coerceIn(0f, state.maxH())
            }
            else if (caretX > hOffset.floatValue + textViewW - margin) {
                hOffset.floatValue = (caretX - textViewW + margin).coerceIn(0f, state.maxH())
            }
        }
    }

    // ---- restore + track the persisted scroll position (see EditorSession.viewportTopLine) ----
    // The restore target is captured ONCE at first composition, so the live tracker below can't clobber it
    // before it's applied. Once the viewport is first measured, scroll so that saved first-visible line sits at
    // the top. Declared AFTER the bring-caret-into-view effect so, in the rare case the caret was off-screen, it
    // wins the tie and honors the saved viewport. Best-effort — folds/wrap can shift it a little.
    val restoreScrollLine = remember(session) { session.viewportTopLine }
    val scrollRestored = remember(session) { mutableStateOf(false) }
    LaunchedEffect(session, state.viewport.value) {
        if (scrollRestored.value || state.viewport.value == IntSize.Zero) return@LaunchedEffect
        // A tab brought forward by a jump shows the jump's line, not where it was left (the effect below).
        if (restoreScrollLine > 0 && !(session.revealPending && !passive)) {
            val top = metrics.padTop + state.vlayout.topRow(restoreScrollLine) * metrics.lineHeight
            vOffset.floatValue = top.coerceIn(0f, state.maxV())
        }
        scrollRestored.value = true
    }

    // ---- a jump (EditorSession.navigateTo) ends with its line in the middle of the view ----
    // The into-view effect above stops as soon as the caret is on the edge of the viewport, which is right for
    // typing and wrong for arriving from a build error: the line sat on the last row, under whatever covers the
    // bottom of the editor. A line already well inside the view is left where it is. Declared after the restore
    // so that a tab first shown by the jump ends on the jump's line.
    LaunchedEffect(session, session.revealRequest, state.viewport.value, passive) {
        if (!session.revealPending || passive || state.viewport.value == IntSize.Zero) return@LaunchedEffect
        val doc = session.doc
        val line = doc.lineForOffset(session.selection.end)
        val subTop = if (wordWrap) {
            val layout = render.layoutFor(line)
            val vcol = layout.clampColumn(render.renderCache.rawToVisual(line, session.selection.end - doc.lineStart(line)))
            layout.getLineTop(layout.getLineForOffset(vcol))
        } else 0f
        val top = metrics.padTop + state.vlayout.topRow(line) * metrics.lineHeight + subTop
        val vh = state.viewport.value.height.toFloat()
        val margin = minOf(REVEAL_MARGIN_LINES * metrics.lineHeight, (vh - metrics.lineHeight) / 2f).coerceAtLeast(0f)
        val inView = top >= vOffset.floatValue + margin && top + metrics.lineHeight <= vOffset.floatValue + vh - margin
        if (!inView) vOffset.floatValue = (top - (vh - metrics.lineHeight) / 2f).coerceIn(0f, state.maxV())
        session.revealPending = false
    }
    // Keep the session's scroll anchor current as the user scrolls, so the next session save persists it. A
    // fling changes vOffset every frame; debounce to the settled top line (a plain snapshot Int write, no
    // per-frame cost, and it only re-emits the host's save when the top line actually changes).
    LaunchedEffect(session, passive) {
        if (passive) return@LaunchedEffect
        snapshotFlow { vOffset.floatValue }.collectLatest {
            delay(200)
            if (state.viewport.value != IntSize.Zero) {
                session.viewportTopLine = state.lineAtY(0f).coerceAtLeast(0)
            }
        }
    }

    // Warm the text just outside the viewport once the scroll settles, so the next flick finds it shaped. See
    // the note above [prefetchOrder] for why this deliberately does not run during a fling. `collectLatest`
    // cancels it at the first suspension point when the user moves, and the reach is a fraction of the render
    // cache's capacity so warming can never evict what is actually on screen.
    LaunchedEffect(session, wrapWidthPx) {
        snapshotFlow { vOffset.floatValue }.collectLatest {
            delay(PREFETCH_IDLE_MS)
            if (state.viewport.value == IntSize.Zero) return@collectLatest
            val visible = state.visibleLineRange()
            val reach = ((state.viewport.value.height / metrics.lineHeight).toInt() + 1).coerceAtLeast(1)
            val order = prefetchOrder(visible.first, visible.last, session.doc.lineCount, reach)
            var i = 0
            while (i < order.size) {
                val end = minOf(i + PREFETCH_CHUNK, order.size)
                while (i < end) {
                    // Shaping a line is what warms it; the result goes straight into the render cache. A line
                    // hidden in a collapsed fold is skipped -- it has no row to be scrolled onto.
                    val line = order[i]
                    if (!session.foldModel.isHidden(line)) runCatching { render.layoutFor(line) }
                    i++
                }
                delay(PREFETCH_CHUNK_PAUSE_MS) // a cancellation point, and room for anything else to run
            }
        }
    }
    return state
}

// ---- idle layout prefetch ----------------------------------------------------------------------------
//
// Shaping a line is the expensive part of putting it on screen: on device one `TextMeasurer.measure` costs
// tens of microseconds and builds a whole `Paragraph`, and it is ~96% of what a line entering the viewport
// pays. A viewport holds enough lines that a jump into cold text (open a file, go to a line, land on a search
// hit) shapes them all in one frame.
//
// What this does NOT try to do is run ahead of an active fling. During a fling the scroll offset changes every
// frame, and the lines a prefetch would shape are exactly the ones the next frame is about to ask for — the
// same work, one frame earlier, for no gain. So the prefetch waits for the scroll to settle and then warms the
// text just outside the viewport, in chunks that yield between them, cancelled the instant the user moves
// again. It costs nothing while anything is happening and leaves the first flick with its lines already shaped.

/** A jump leaves a line where it is when at least this many lines show on either side of it; otherwise it is centred. */
internal const val REVEAL_MARGIN_LINES = 2

/** How long the scroll must be still before warming anything — long enough that a fling never triggers it. */
internal const val PREFETCH_IDLE_MS = 150L

/** Lines shaped per chunk before yielding the thread back. */
internal const val PREFETCH_CHUNK = 8

/** Pause between chunks, so warming never occupies more than a fraction of any one frame. */
internal const val PREFETCH_CHUNK_PAUSE_MS = 4L

/**
 * The lines to warm around a viewport showing `[first, last]`, nearest edge first and alternating below/above,
 * bounded to [reach] lines on each side and clamped to the document.
 *
 * Below leads because reading and scrolling both go down, so the line most likely to be needed next is the one
 * just under the fold. Alternating rather than finishing one side first means a cancelled prefetch (the user
 * moved) still leaves both edges partly warm instead of one edge warm and the other untouched.
 *
 * Pure, so the policy is testable without a `TextMeasurer` — which cannot be constructed headlessly.
 */
internal fun prefetchOrder(first: Int, last: Int, lineCount: Int, reach: Int): IntArray {
    if (lineCount <= 0 || reach <= 0) return IntArray(0)
    val out = ArrayList<Int>(reach * 2)
    var below = last + 1
    var above = first - 1
    val belowEnd = (last + reach).coerceAtMost(lineCount - 1)
    val aboveEnd = (first - reach).coerceAtLeast(0)
    while (below <= belowEnd || above >= aboveEnd) {
        if (below <= belowEnd) out.add(below++)
        if (above >= aboveEnd) out.add(above--)
    }
    return out.toIntArray()
}

/**
 * [column] clamped into this layout's text. The column comes from an offset in the live document, and the
 * layout from a cache that can trail a fresh edit by a frame, so it can land past the laid-out line's end;
 * `getHorizontalPosition` / `getLineForOffset` throw an IllegalArgumentException on that, which crashed the
 * editor from these geometry paths the way it once did from the draw path (see `drawEditor`'s `xOf`).
 */
internal fun TextLayoutResult.clampColumn(column: Int): Int = column.coerceIn(0, layoutInput.text.length)
