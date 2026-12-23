package dev.ide.ui.editor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiFileSymbol
import dev.ide.ui.editor.core.EditorDocument
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.editor.core.LineRenderCache
import dev.ide.ui.editor.folding.FoldModel
import dev.ide.ui.editor.folding.FoldedLineInfo
import dev.ide.ui.theme.CaTypography
import dev.ide.ui.theme.CodeAssistColors
import dev.ide.ui.theme.colors.ResolvedColorScheme

/**
 * The editor's text-metrics + per-line render state: the code/gutter [TextStyle]s, the measured
 * [EditorMetrics], the syntax [palette], the [LineRenderCache], and the on-demand fold-composite / gutter-number
 * layout caches. Pulled out of [CodeEditor] so its emission composable stays under ART's per-method instruction
 * limit (see the note at the bottom of CodeEditor.kt).
 *
 * The holder instance is stable per tab ([rememberEditorRenderState] keys it on the [EditorSession]); each field
 * is assigned every recomposition from a `remember` that keeps its ORIGINAL key, so a zoom rebuilds the styles /
 * metrics / render cache exactly as before while the scroll geometry (owned by [EditorGeometry]) is untouched.
 */
@Stable
internal class EditorRenderState(private val session: EditorSession) {
    lateinit var codeStyle: TextStyle
    lateinit var gutterStyle: TextStyle
    lateinit var metrics: EditorMetrics
    lateinit var palette: Array<SpanStyle?>
    lateinit var renderCache: LineRenderCache
    lateinit var foldPlaceholderStyle: SpanStyle

    /** Reserved width for the ▸/▾ fold chevrons on the inner edge of the gutter. */
    var foldStripPx: Float = 0f
    /** Gutter width in px (line-number digits + padding + [foldStripPx]); recomputed on line-count change. */
    var gutterWidthPx: Float = 0f
    /** Document lines that begin ANY fold region (collapsed or open) — drives the gutter chevrons. */
    var foldableStartLines: Set<Int> = emptySet()

    /**
     * A plugin's geometric decorations (background/underline/box) binned per document line, resolved to theme
     * colors. Kept here rather than recomputed in the draw phase because a decoration set changes only when
     * the daemon's decoration pass lands or the document shifts, while the draw runs every frame of a fling.
     */
    var decoByLine: Map<Int, List<DecoSeg>> = emptyMap()

    /** Keeps the render cache's semantic / inlay / decoration overlays in step with the session. */
    internal val overlays = OverlayBinner()

    /**
     * Moves each time [overlays] re-bins into the render cache, and the canvas reads it while drawing.
     *
     * The render cache is a plain object. When the daemon lands new semantic tokens or inlay hints with no edit
     * to go with them, composition re-bins them into it, but nothing the canvas observes has changed, so the
     * canvas is not redrawn until something else invalidates it (a keystroke, a pointer over it). A caret blink
     * or typing usually does, which is why this went unseen; an editor that is unfocused when its first results
     * arrive shows plain text until the pointer moves over it. Reading this in the draw makes the cache's
     * change an invalidation of its own.
     */
    var overlayEpoch by mutableIntStateOf(0)

    internal lateinit var measurer: TextMeasurer
    internal lateinit var compositeCache: HashMap<Int, CompositeEntry>
    internal lateinit var gutterNumberCache: HashMap<Int, TextLayoutResult>

    /**
     * Per-line indent-guide cache: `line -> [styleRevision, indentColumns]` (indentColumns == -1 for a blank
     * line). The indent-guide layer in [drawEditor] used to re-walk the rope (`doc.charAt`) for every visible
     * line — and again for the up/down neighbours it bridges blank lines with — on EVERY frame, so a fling paid
     * that cost per frame. A line's indent is a pure function of its text, and [dev.ide.ui.editor.core.LineStyles]
     * already stamps a unique-forever revision per line that changes exactly when the line's text does, so we
     * validate a cached value with one int compare (identical to how [LineRenderCache] validates layouts). Stale
     * entries after a line splice self-correct: the revision is globally unique, so a moved line's key can never
     * hold another line's value without the compare catching it. Cleared wholesale past a size cap (indent
     * recompute is cheap) so the map can't grow without bound on a huge file.
     */
    private val indentCache = HashMap<Int, IntArray>()

    /** Leading-indent columns of [line] (tabs → 4 cols each, matching the guide layer), or -1 for a blank line.
     *  Cached by the line's [dev.ide.ui.editor.core.LineStyles] revision so a fling reads it without rope walks. */
    fun indentColsFor(line: Int): Int {
        val doc = session.doc
        if (line < 0 || line >= doc.lineCount) return -1
        val rev = session.styles.revOf(line)
        indentCache[line]?.let { if (it[0] == rev) return it[1] }
        val cols = leadingIndentCols(doc, line, INDENT_GUIDE_TAB_WIDTH)
        if (indentCache.size > INDENT_CACHE_MAX) indentCache.clear()
        indentCache[line] = intArrayOf(rev, cols)
        return cols
    }

    // Sticky-header memo: `stickyHeaderItems` filters + sorts the whole structure list, and the draw phase asked
    // for it every frame. Cache the last result keyed on the inputs that actually change it — the top visible
    // line, the structure list instance, and the document instance (a new doc per edit shifts line positions).
    private var stickyKey = Int.MIN_VALUE
    private var stickyStructure: List<UiFileSymbol> = emptyList()
    private var stickyDoc: EditorDocument? = null
    private var stickyResult: List<UiFileSymbol> = emptyList()

    /** Whether a line is drawn above each function (Settings, Editor). State, so a change repaints. */
    var methodSeparators by mutableStateOf(false)
    private var separatorStructure: List<UiFileSymbol>? = null
    private var separatorDoc: EditorDocument? = null
    private var separatorLines: IntArray = NO_LINES

    /** The lines a method separator is drawn above, sorted; memoized like the sticky headers. */
    fun separatorLinesFor(structure: List<UiFileSymbol>): IntArray {
        if (!methodSeparators || structure.isEmpty()) return NO_LINES
        val doc = session.doc
        if (structure === separatorStructure && doc === separatorDoc) return separatorLines
        separatorStructure = structure
        separatorDoc = doc
        separatorLines = methodSeparatorLines(
            structure,
            lineCount = doc.lineCount,
            lineOf = { doc.lineForOffset(it.coerceIn(0, doc.length)) },
            lineText = { doc.substring(doc.lineStart(it), doc.lineEnd(it)) },
        )
        return separatorLines
    }

    /** Declarations enclosing [firstVisibleLine], pinned as sticky headers — memoized across frames (see above). */
    fun stickyHeadersFor(structure: List<UiFileSymbol>, firstVisibleLine: Int): List<UiFileSymbol> {
        if (firstVisibleLine == stickyKey && structure === stickyStructure && session.doc === stickyDoc) {
            return stickyResult
        }
        stickyKey = firstVisibleLine
        stickyStructure = structure
        stickyDoc = session.doc
        stickyResult = if (structure.isEmpty() || firstVisibleLine <= 0) emptyList()
        else stickyHeaderItems(structure, firstVisibleLine, session.doc, STICKY_MAX)
        return stickyResult
    }

    /** The shaped layout for [line] straight off the render cache (re-tokenizes/re-shapes only if it changed). */
    fun layoutFor(line: Int): TextLayoutResult =
        renderCache.layoutFor(line, session.doc, session.styles)

    /**
     * Per-number gutter layout, cached by the actual line number so real numbers render (not "0"/"00"/…). Bounded:
     * it used to keep one layout per line number ever drawn until a zoom or theme change, so scrolling a 20k-line
     * file held 20k Paragraphs. Past [GUTTER_NUMBER_CACHE_MAX] it starts over, which costs re-shaping the ~60
     * visible numbers (about a millisecond) once per [GUTTER_NUMBER_CACHE_MAX] new numbers scrolled past.
     */
    fun numberLayout(n: Int): TextLayoutResult {
        gutterNumberCache[n]?.let { return it }
        if (gutterNumberCache.size >= GUTTER_NUMBER_CACHE_MAX) gutterNumberCache.clear()
        return measurer.measure(AnnotatedString(n.toString()), style = gutterStyle, softWrap = false, maxLines = 1)
            .also { gutterNumberCache[n] = it }
    }

    /** A measured composite plus what it was built from, so an entry survives edits to other lines. */
    internal class CompositeEntry(
        val startRev: Int,
        val endRev: Int,
        val endLine: Int,
        val prefixCol: Int,
        val suffixCol: Int,
        val placeholder: String,
        val layout: TextLayoutResult,
    )

    /**
     * A collapsed fold-start line renders its composite "prefix + placeholder + suffix" on one row (e.g.
     * `fun f() {...}`). Measured on demand (only the handful of visible fold-start lines) and cached against the
     * [dev.ide.ui.editor.core.LineStyles] revisions of its start and end lines plus the fold's columns, so typing
     * elsewhere keeps it; the placeholder run is dimmed + chip-tinted so it reads as foldable. The real lexical
     * coloring is carried onto the composite so a folded line reads in the same syntax colors.
     */
    fun compositeLayoutFor(line: Int): TextLayoutResult {
        val fm = session.foldModel
        val info = fm.foldStartingAt(line)
        val doc = session.doc
        if (info == null) return renderCache.layoutFor(line, doc, session.styles)
        val startRev = session.styles.revOf(line)
        val endRev = session.styles.revOf(info.endLine)
        val prefixCol = info.prefixEnd - doc.lineStart(line)
        val suffixCol = info.suffixStart - doc.lineStart(info.endLine)
        compositeCache[line]?.let { e ->
            if (e.startRev == startRev && e.endRev == endRev && e.endLine == info.endLine &&
                e.prefixCol == prefixCol && e.suffixCol == suffixCol && e.placeholder == info.placeholder
            ) return e.layout
        }
        val layout = measureComposite(line, info, fm, doc)
        if (compositeCache.size >= COMPOSITE_CACHE_MAX) compositeCache.clear()
        compositeCache[line] = CompositeEntry(startRev, endRev, info.endLine, prefixCol, suffixCol, info.placeholder, layout)
        return layout
    }

    private fun measureComposite(line: Int, info: FoldedLineInfo, fm: FoldModel, doc: EditorDocument): TextLayoutResult {
        val text = fm.compositeText(line, doc)
        val prefixLen = fm.compositePrefixLength(line, doc).coerceAtMost(text.length)
        val phEnd = (prefixLen + info.placeholder.length).coerceAtMost(text.length)
        val ranges = ArrayList<AnnotatedString.Range<SpanStyle>>()
        for (sp in session.styles.spansFor(line)) {
            val st = palette[sp.type.ordinal] ?: continue
            val s = sp.start.coerceIn(0, prefixLen)
            val e = sp.end.coerceIn(0, prefixLen)
            if (e > s) ranges.add(AnnotatedString.Range(st, s, e))
        }
        val suffixCol0 = info.suffixStart - doc.lineStart(info.endLine) // suffix's start column on the end line
        val base = phEnd
        for (sp in session.styles.spansFor(info.endLine)) {
            val st = palette[sp.type.ordinal] ?: continue
            val cs = maxOf(sp.start, suffixCol0)
            val ce = sp.end
            if (ce > cs) ranges.add(
                AnnotatedString.Range(
                    st,
                    (base + cs - suffixCol0).coerceAtMost(text.length),
                    (base + ce - suffixCol0).coerceAtMost(text.length),
                ),
            )
        }
        ranges.add(AnnotatedString.Range(foldPlaceholderStyle, prefixLen, phEnd))
        return measurer.measure(AnnotatedString(text, spanStyles = ranges), style = codeStyle, softWrap = false, maxLines = 1)
    }

    private companion object {
        /** Collapsed folds visible at once are few; this only bounds a file with a great many of them. */
        const val COMPOSITE_CACHE_MAX = 256
    }
}

@Composable
internal fun rememberEditorRenderState(
    session: EditorSession,
    measurer: TextMeasurer,
    density: Density,
    colors: CodeAssistColors,
    editorColors: ResolvedColorScheme,
    typography: CaTypography,
    zoom: Float,
    fontLigatures: Boolean,
): EditorRenderState {
    val state = remember(session) { EditorRenderState(session) }
    state.measurer = measurer

    // Zoom scales the code + gutter text size; the metrics/render-cache below key on these styles, so a zoom
    // recomputes line metrics and re-shapes lines at the new size (the cache is rebuilt — expected on zoom).
    val codeStyle = remember(editorColors, typography, zoom, fontLigatures) {
        // Drop the theme's explicit lineHeight: the editor stacks visual rows itself at `metrics.lineHeight`,
        // and an explicit lineHeight makes a soft-wrapped paragraph space its MIDDLE rows differently from its
        // (trimmed) first/last rows — non-uniform spacing that the row model can't track. Unspecified ⇒ the
        // font's uniform natural advance, so a wrapped line's rows are evenly spaced and match the model.
        // Ligatures: programming ligatures (-> != >= …) come from the font's calt/liga OpenType features, which
        // the shaper enables by default — so OFF must disable them explicitly; ON leaves the defaults. They
        // keep the monospace advance, so column geometry (charWidth, caret, tap) is unaffected.
        typography.code.copy(
            color = editorColors.textColor,
            fontSize = typography.code.fontSize * zoom,
            lineHeight = TextUnit.Unspecified,
            fontFeatureSettings = if (fontLigatures) null else "liga off, calt off, clig off, dlig off",
        )
    }
    state.codeStyle = codeStyle
    state.gutterStyle = remember(typography, zoom) {
        typography.codeSmall.copy(fontSize = typography.codeSmall.fontSize * zoom)
    }
    state.metrics = remember(measurer, codeStyle, density) {
        val probe = measurer.measure(AnnotatedString("MMMMMMMMMM"), style = codeStyle, softWrap = false, maxLines = 1)
        // Row height = the SOFT-WRAP inter-row advance, measured from a probe that actually wraps — not the
        // single-line box height nor a hard-newline advance (both differ by ~1px from how wrapped rows lay out).
        // The editor positions every visual row by `lineHeight`, so it MUST equal the advance `drawText` uses
        // for a wrapped paragraph's rows, or stacked lines drift (overlap / gap) under word wrap.
        val cw = probe.size.width / 10
        val wrapProbe = measurer.measure(
            AnnotatedString("M".repeat(240)), style = codeStyle, softWrap = true,
            constraints = Constraints(maxWidth = (cw * 40).coerceAtLeast(cw + 1)),
        )
        val rowAdvance =
            if (wrapProbe.lineCount > 1) wrapProbe.getLineTop(1) - wrapProbe.getLineTop(0)
            else probe.size.height.toFloat()
        with(density) {
            EditorMetrics(
                lineHeight = rowAdvance,
                charWidth = probe.size.width / 10f,
                padTop = 6.dp.toPx(),
                padLeft = 8.dp.toPx(),
                padRight = 24.dp.toPx(),
                padBottom = 200.dp.toPx(),
            )
        }
    }
    val palette = remember(editorColors, session.language) { paletteFor(editorColors, session.language) }
    state.palette = palette
    state.renderCache = remember(session, measurer, codeStyle, palette) {
        LineRenderCache(measurer, codeStyle, palette)
    }

    // Inlay hints, semantic tokens, folds and @Preview markers are produced by the highlighting daemon and live
    // on the session (shifted in place between passes); the render cache re-shapes only the lines whose spans
    // actually changed (per-line stamp). The binner pushes a fresh pass over the whole file and an edit over
    // just the lines it touched (see [OverlayBinner]). The language backend's hints and the plugin tier's are
    // held separately on the session and render as one run of phantom text; a plugin's recoloring and
    // strikethrough decorations layer OVER the semantic tokens (see mergeSpanLayers), and its geometric ones
    // go to the canvas as `decoByLine`.
    val inlayStyle = remember(editorColors, colors) { editorColors.inlayHintStyle(colors.textTertiary) }
    if (state.overlays.sync(session, state.renderCache, editorColors, colors, inlayStyle)) state.overlayEpoch++
    state.decoByLine = state.overlays.decoByLine

    val foldPlaceholderStyle = remember(editorColors, colors) {
        // A faint chip behind `...` — a low-alpha overlay (NOT hairline.copy(alpha=…), which would replace the
        // hairline's alpha and paint a near-opaque white box in dark mode).
        val chipBg = if (colors.isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.06f)
        editorColors.foldPlaceholderStyle(colors.textTertiary, chipBg)
    }
    state.foldPlaceholderStyle = foldPlaceholderStyle
    // Entries validate themselves against the lines they were built from, so only a style change drops them.
    state.compositeCache = remember(measurer, codeStyle, foldPlaceholderStyle, palette) { HashMap() }
    state.foldableStartLines = remember(session.foldRegions, session.doc) {
        session.foldRegions.mapTo(HashSet()) { session.doc.lineForOffset(it.start) }
    }
    state.gutterNumberCache = remember(measurer, state.gutterStyle) { HashMap() }

    val foldStripPx = with(density) { 14.dp.toPx() }
    state.foldStripPx = foldStripPx
    state.gutterWidthPx = remember(session.doc.lineCount, density, foldStripPx) {
        with(density) {
            (session.doc.lineCount.toString().length * 9 + 22).coerceAtLeast(44).dp.toPx() + foldStripPx
        }
    }
    return state
}

/** Most gutter line-number layouts [EditorRenderState.numberLayout] keeps (a few screens' worth). */
internal const val GUTTER_NUMBER_CACHE_MAX = 512

private val NO_LINES = IntArray(0)

private val CALLABLE_SYMBOL_KINDS = setOf("method", "constructor", "function")

/**
 * The lines a method separator goes above: the first line of each function or constructor in [structure],
 * counting the annotations and doc comment directly above it as part of it. The first member of a class
 * gets none, since the class's own opening line already sets it apart.
 */
internal fun methodSeparatorLines(
    structure: List<UiFileSymbol>,
    lineCount: Int,
    lineOf: (Int) -> Int,
    lineText: (Int) -> String,
): IntArray {
    val out = ArrayList<Int>()
    for (symbol in structure) {
        if (symbol.kind !in CALLABLE_SYMBOL_KINDS) continue
        var line = lineOf(symbol.nameOffset)
        if (line !in 0 until lineCount) continue
        while (line > 0) {
            val above = lineText(line - 1).trim()
            val belongs = above.startsWith("@") || above.startsWith("//") || above.startsWith("/*") ||
                above.startsWith("*")
            if (!belongs) break
            line--
        }
        var previous = line - 1
        while (previous >= 0 && lineText(previous).isBlank()) previous--
        if (previous < 0 || lineText(previous).trimEnd().endsWith("{")) continue
        out += line
    }
    return out.distinct().sorted().toIntArray()
}
