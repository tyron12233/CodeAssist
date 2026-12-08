package dev.ide.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.text.TextRange

/** Which way a split divides its room: [Row] puts its two sides next to each other, [Column] stacks them. */
enum class SplitAxis { Row, Column }

/** A side of an editor pane: where a split puts the new pane, or where a dragged tab is dropped. */
enum class PaneEdge {
    Left, Right, Top, Bottom;

    val axis: SplitAxis get() = if (this == Left || this == Right) SplitAxis.Row else SplitAxis.Column

    /** Whether the new pane comes before the one it splits (left of it, or above it). */
    val newFirst: Boolean get() = this == Left || this == Top
}

/** The ready-made arrangements the layout picker offers. */
enum class PaneLayoutPreset(val paneCount: Int) { Single(1), TwoColumns(2), TwoRows(2), ThreeColumns(3), Grid(4) }

/**
 * How the editor area is divided: a binary tree whose leaves are panes. It is immutable, and [EditorPanes] swaps
 * the root on every change; the dividers' positions live apart from it ([EditorPanes.fractions]) so dragging one
 * does not rebuild the tree.
 */
sealed interface PaneLayout {
    data class Leaf(val paneId: Int) : PaneLayout
    data class Split(val id: Int, val axis: SplitAxis, val first: PaneLayout, val second: PaneLayout) : PaneLayout
}

/** One editor pane: its own tab strip and active tab. Tabs are [OpenFile.tabId]s, so a tab re-pointed in place
 *  (a rename, a reload) stays in its pane. */
class EditorPane internal constructor(val id: Int) {
    /** The pane's tabs, in strip order. */
    val tabIds: SnapshotStateList<Long> = mutableStateListOf()

    /** The tab the pane shows; null only while the pane has no tabs. */
    var activeTabId by mutableStateOf<Long?>(null)
        internal set
}

/**
 * The editor split into panes, IntelliJ-style: each pane has its own tabs, panes divide right or down and nest,
 * and one file can show in several panes at once.
 *
 * A file has ONE [OpenFile] (one buffer, one undo history) however many panes show it; panes hold tab ids. Only
 * one view of a file edits at a time, through the session's own caret: the pane that last had the focus with
 * the file in front. Every other view keeps its caret in [EditorSession.parkedSelections], which edits shift,
 * and gets it back when it takes the focus ([claim]).
 *
 * There is always at least one pane. A pane whose last tab closes goes away while others remain; the last pane
 * stays, empty.
 */
class EditorPanes(private val files: SnapshotStateList<OpenFile>) {
    private var nextId = 1
    private val paneMap = mutableStateMapOf(0 to EditorPane(0))

    var root by mutableStateOf<PaneLayout>(PaneLayout.Leaf(0))
        private set

    /** Each split's divider position: the first side's share of the split, keyed by [PaneLayout.Split.id]. */
    val fractions = mutableStateMapOf<Int, Float>()

    var focusedId by mutableIntStateOf(0)
        private set

    /** Which pane's caret each file's session holds now, by tab id. Unset while one pane shows the file. */
    private val owner = HashMap<Long, Int>()

    val focused: EditorPane get() = paneMap[focusedId] ?: panes().first()

    val isSplit: Boolean get() = root is PaneLayout.Split

    fun pane(id: Int): EditorPane? = paneMap[id]

    /** The panes in reading order: the tree walked first side first. */
    fun panes(): List<EditorPane> = leafIds(root).mapNotNull { paneMap[it] }

    fun fileOf(tabId: Long?): OpenFile? = tabId?.let { id -> files.firstOrNull { it.tabId == id } }

    fun filesOf(pane: EditorPane): List<OpenFile> = pane.tabIds.mapNotNull(::fileOf)

    fun activeFile(pane: EditorPane): OpenFile? = fileOf(pane.activeTabId)

    fun panesShowing(tabId: Long): List<EditorPane> = panes().filter { tabId in it.tabIds }

    /** The pane a command on [file] acts in: the focused one when it has the file, else the first that does. */
    fun paneFor(file: OpenFile): EditorPane =
        focused.takeIf { file.tabId in it.tabIds } ?: panes().firstOrNull { file.tabId in it.tabIds } ?: focused

    /** Whether [pane]'s view of [tabId] is the one whose caret is live in the session (the one that edits). */
    fun isPrimaryView(pane: EditorPane, tabId: Long): Boolean =
        (owner[tabId] ?: panesShowing(tabId).firstOrNull()?.id ?: pane.id) == pane.id

    /**
     * The pane that runs [tabId]'s analysis daemon: the first, in reading order, with the file in front. Only a
     * pane's active file is composed, so a pane that merely has the file as a background tab cannot run it.
     */
    fun daemonPane(tabId: Long): EditorPane? = panes().firstOrNull { it.activeTabId == tabId }

    fun dividerFraction(split: PaneLayout.Split): Float = fractions[split.id] ?: 0.5f

    fun setDividerFraction(split: PaneLayout.Split, fraction: Float) {
        fractions[split.id] = fraction.coerceIn(MIN_FRACTION, 1f - MIN_FRACTION)
    }

    // ---- focus and showing ----

    fun focus(pane: EditorPane) {
        if (paneMap[pane.id] !== pane) return
        focusedId = pane.id
        pane.activeTabId?.let { claim(pane, it) }
    }

    /** Show [file] in [pane], adding its tab when the pane lacks one, and focus it there. */
    fun show(file: OpenFile, pane: EditorPane = focused) {
        if (paneMap[pane.id] !== pane) return
        if (file.tabId !in pane.tabIds) pane.tabIds.add(file.tabId)
        setActive(pane, file.tabId)
        focus(pane)
    }

    /** Put [tabId] in front in [pane], and let the file it hid follow the views still showing it. */
    private fun setActive(pane: EditorPane, tabId: Long?) {
        val previous = pane.activeTabId
        pane.activeTabId = tabId
        if (previous != null && previous != tabId) followVisible(previous)
    }

    /**
     * The view that edits [tabId] should be one the user can see. When its owner no longer has the file in
     * front (another tab was picked there) and another pane does, that pane takes it, so its editor follows the
     * caret, feeds the viewport and the IME again instead of sitting passive while it is the only one shown.
     */
    private fun followVisible(tabId: Long) {
        val current = owner[tabId] ?: return
        if (paneMap[current]?.activeTabId == tabId) return
        val visible = focused.takeIf { it.activeTabId == tabId } ?: panes().firstOrNull { it.activeTabId == tabId } ?: return
        claim(visible, tabId)
    }

    /** The user asked to see an open [file]: in the focused pane when it has it, else in a pane that does, else
     *  as a new tab in the focused pane. */
    fun reveal(file: OpenFile) {
        val target = focused.takeIf { file.tabId in it.tabIds }
            ?: panes().firstOrNull { file.tabId in it.tabIds }
            ?: focused
        show(file, target)
    }

    /**
     * Make [pane]'s view of [tabId] the one the session's caret belongs to: the view that held it parks its
     * caret, and [pane]'s parked caret (if it has one) comes back.
     */
    private fun claim(pane: EditorPane, tabId: Long) {
        val current = owner[tabId] ?: panesShowing(tabId).firstOrNull { it.id != pane.id }?.id
        if (current == pane.id) return
        val session = fileOf(tabId)?.session ?: return
        if (current != null && paneMap[current]?.tabIds?.contains(tabId) == true) {
            session.parkedSelections[current] = session.selection
        }
        session.parkedSelections.remove(pane.id)?.let { session.setSelectionRange(it.start, it.end) }
        owner[tabId] = pane.id
    }

    // ---- removing ----

    /** Take [tabId] out of [pane] only (the file stays open when another pane shows it). A pane left with no tabs
     *  goes away unless it is the last. */
    fun removeFromPane(pane: EditorPane, tabId: Long) {
        val i = pane.tabIds.indexOf(tabId)
        if (i < 0) return
        pane.tabIds.removeAt(i)
        val session = fileOf(tabId)?.session
        session?.parkedSelections?.remove(pane.id)
        if (owner[tabId] == pane.id) {
            owner.remove(tabId)
            // The session's caret was this pane's; another view of the file takes it back.
            panesShowing(tabId).firstOrNull()?.let { claim(it, tabId) }
        }
        if (panesShowing(tabId).size <= 1) owner.remove(tabId)
        if (pane.activeTabId == tabId) setActive(pane, pane.tabIds.getOrNull(i.coerceAtMost(pane.tabIds.lastIndex)))
        if (pane.tabIds.isEmpty() && isSplit) removePane(pane)
        else if (focusedId == pane.id) pane.activeTabId?.let { claim(pane, it) }
    }

    /** A file closed: its tab leaves every pane. */
    fun documentClosed(tabId: Long) {
        for (p in panes()) removeFromPane(p, tabId)
        owner.remove(tabId)
    }

    /** Two tabs for one file were merged ([old] dropped for [kept]): every pane showing [old] shows [kept]. */
    fun replaceTab(old: Long, kept: Long) {
        for (p in panes()) {
            val i = p.tabIds.indexOf(old)
            if (i < 0) continue
            val wasActive = p.activeTabId == old
            if (kept in p.tabIds) removeFromPane(p, old)
            else {
                p.tabIds[i] = kept
                if (wasActive) p.activeTabId = kept
            }
            if (wasActive && paneMap[p.id] != null) p.activeTabId = kept
        }
        owner.remove(old)
    }

    private fun removePane(pane: EditorPane) {
        val sibling = siblingOf(root, pane.id)
        root = removeLeaf(root, pane.id) ?: PaneLayout.Leaf(pane.id)
        paneMap.remove(pane.id)
        val live = splitIds(root)
        fractions.keys.retainAll(live)
        if (focusedId == pane.id) {
            val next = sibling?.let { leafIds(it).firstOrNull() } ?: leafIds(root).first()
            paneMap[next]?.let(::focus)
        }
    }

    // ---- splitting and moving ----

    /**
     * Split [target] at [edge] with a new pane showing [file], and focus it. [from] is the pane the tab is dragged
     * out of (it leaves there); null keeps it where it is, so both panes show the file (Split Right / Down).
     * Returns the new pane, or null when nothing would change: a pane's only tab dropped on its own edge.
     */
    fun split(target: EditorPane, edge: PaneEdge, file: OpenFile, from: EditorPane? = null): EditorPane? {
        if (paneMap[target.id] !== target) return null
        if (from === target && target.tabIds.size == 1 && file.tabId in target.tabIds) return null
        val created = EditorPane(nextId++)
        paneMap[created.id] = created
        val splitId = nextId++
        root = replaceLeaf(root, target.id) { leaf ->
            val added = PaneLayout.Leaf(created.id)
            if (edge.newFirst) PaneLayout.Split(splitId, edge.axis, added, leaf)
            else PaneLayout.Split(splitId, edge.axis, leaf, added)
        }
        created.tabIds.add(file.tabId)
        created.activeTabId = file.tabId
        if (from != null) removeFromPane(from, file.tabId)
        focus(created)
        return created
    }

    /** Move [file]'s tab from [from] into [to] (at [index], else at the end), and focus it there. */
    fun moveTab(file: OpenFile, from: EditorPane, to: EditorPane, index: Int = -1) {
        if (paneMap[to.id] !== to) return
        if (from === to) {
            val i = to.tabIds.indexOf(file.tabId)
            if (i < 0) return
            val dest = if (index < 0) to.tabIds.lastIndex else index.coerceIn(0, to.tabIds.lastIndex)
            if (dest != i) { to.tabIds.removeAt(i); to.tabIds.add(dest, file.tabId) }
            show(file, to)
            return
        }
        if (file.tabId !in to.tabIds) {
            if (index < 0) to.tabIds.add(file.tabId) else to.tabIds.add(index.coerceIn(0, to.tabIds.size), file.tabId)
        }
        setActive(to, file.tabId)
        removeFromPane(from, file.tabId)
        focus(to)
    }

    /** The pane after [pane] in reading order, wrapping; null with one pane. */
    fun nextPane(pane: EditorPane, delta: Int = 1): EditorPane? {
        val all = panes()
        if (all.size < 2) return null
        val i = all.indexOf(pane).coerceAtLeast(0)
        return all[((i + delta) % all.size + all.size) % all.size]
    }

    /** Back to one pane: the focused pane keeps its tabs, and every other pane's tabs join it. */
    fun unsplit() {
        if (!isSplit) return
        val keep = focused
        for (p in panes()) if (p !== keep) for (id in p.tabIds) if (id !in keep.tabIds) keep.tabIds.add(id)
        for (id in keep.tabIds) claim(keep, id)
        for (f in files) f.session.parkedSelections.clear()
        paneMap.keys.retainAll(setOf(keep.id))
        owner.clear()
        fractions.clear()
        root = PaneLayout.Leaf(keep.id)
        if (keep.activeTabId == null) keep.activeTabId = keep.tabIds.firstOrNull()
        focusedId = keep.id
    }

    /**
     * Arrange the editor as [preset]. The panes there are now keep their tabs, in reading order; when there are
     * more than the preset holds, the extra ones' tabs join the last pane kept, and when there are fewer, each new
     * pane shows the focused file. Needs an open file for that, so with none open only [PaneLayoutPreset.Single]
     * does anything.
     */
    fun applyPreset(preset: PaneLayoutPreset) {
        if (preset == PaneLayoutPreset.Single) { unsplit(); return }
        val focusedFile = activeFile(focused) ?: return
        val existing = panes()
        val kept = existing.take(preset.paneCount).toMutableList()
        val last = kept.last()
        for (p in existing.drop(preset.paneCount)) for (id in p.tabIds) if (id !in last.tabIds) last.tabIds.add(id)
        for (p in existing.drop(preset.paneCount)) {
            for (id in p.tabIds.toList()) {
                fileOf(id)?.session?.parkedSelections?.remove(p.id)
                if (owner[id] == p.id) owner.remove(id)
            }
            paneMap.remove(p.id)
        }
        while (kept.size < preset.paneCount) {
            val created = EditorPane(nextId++)
            paneMap[created.id] = created
            created.tabIds.add(focusedFile.tabId)
            created.activeTabId = focusedFile.tabId
            kept += created
        }
        fun leaf(i: Int) = PaneLayout.Leaf(kept[i].id)
        fun split(axis: SplitAxis, a: PaneLayout, b: PaneLayout) = PaneLayout.Split(nextId++, axis, a, b)
        fractions.clear()
        root = when (preset) {
            PaneLayoutPreset.TwoColumns -> split(SplitAxis.Row, leaf(0), leaf(1))
            PaneLayoutPreset.TwoRows -> split(SplitAxis.Column, leaf(0), leaf(1))
            PaneLayoutPreset.ThreeColumns -> split(SplitAxis.Row, leaf(0), split(SplitAxis.Row, leaf(1), leaf(2)))
                .also { fractions[it.id] = 1f / 3f }
            // Reading order across the grid: top-left, top-right, bottom-left, bottom-right.
            PaneLayoutPreset.Grid -> split(
                SplitAxis.Column,
                split(SplitAxis.Row, leaf(0), leaf(1)),
                split(SplitAxis.Row, leaf(2), leaf(3)),
            )
            PaneLayoutPreset.Single -> leaf(0)
        }
        if (focusedId !in paneMap) focusedId = kept.first().id
        focus(focused)
    }

    /** Which preset the current arrangement is, or null for one the user built by hand. */
    fun currentPreset(): PaneLayoutPreset? {
        val r = root
        if (r is PaneLayout.Leaf) return PaneLayoutPreset.Single
        r as PaneLayout.Split
        val a = r.first
        val b = r.second
        return when {
            a is PaneLayout.Leaf && b is PaneLayout.Leaf -> if (r.axis == SplitAxis.Row) PaneLayoutPreset.TwoColumns else PaneLayoutPreset.TwoRows
            r.axis == SplitAxis.Row && a is PaneLayout.Leaf && b is PaneLayout.Split && b.axis == SplitAxis.Row &&
                b.first is PaneLayout.Leaf && b.second is PaneLayout.Leaf -> PaneLayoutPreset.ThreeColumns
            r.axis == SplitAxis.Column && a is PaneLayout.Split && b is PaneLayout.Split && a.axis == SplitAxis.Row &&
                b.axis == SplitAxis.Row && leafIds(r).size == 4 -> PaneLayoutPreset.Grid
            else -> null
        }
    }

    // ---- persistence ----

    /**
     * The arrangement as text, to be stored with the project: the tree on the first line (`L<pane>` for a pane,
     * `R(<share>,<a>,<b>)` / `C(...)` for a side-by-side / stacked split), then one line per pane in reading
     * order: its active file, a tab, and its files separated by tabs. Panes are numbered by reading order, so
     * the text does not depend on the ids this session handed out. Files without a disk path are left out.
     */
    fun encode(persistable: (OpenFile) -> Boolean): String {
        val order = leafIds(root)
        fun enc(node: PaneLayout): String = when (node) {
            is PaneLayout.Leaf -> "L" + order.indexOf(node.paneId)
            is PaneLayout.Split -> (if (node.axis == SplitAxis.Row) "R(" else "C(") +
                ((dividerFraction(node) * 1000).toInt() / 1000f) + "," + enc(node.first) + "," + enc(node.second) + ")"
        }
        return buildString {
            append(FORMAT).append('\n')
            append(enc(root))
            for (id in order) {
                val p = paneMap[id] ?: continue
                val tabs = filesOf(p).filter(persistable)
                append('\n')
                append(activeFile(p)?.takeIf(persistable)?.path.orEmpty())
                for (f in tabs) append('\t').append(f.path)
            }
        }
    }

    /**
     * Rebuild the arrangement [encode] wrote, onto the files open now ([byPath] finds them). A file no longer open
     * drops out, a pane left empty goes, and an open file no pane names joins the first pane. False (and nothing
     * changed) when the text is not a layout this version reads.
     */
    fun restore(text: String, byPath: (String) -> OpenFile?): Boolean {
        val lines = text.split('\n')
        if (lines.size < 2 || lines[0] != FORMAT) return false
        val parsedFractions = HashMap<Int, Float>()
        var splitSeq = 0
        val tree = runCatching { TreeParser(lines[1]).parse { parsedFractions[splitSeq] = it; splitSeq++ } }.getOrNull()
            ?: return false
        val count = leafIds(tree).size
        if (count != lines.size - 2) return false
        // New ids for this session; the encoded tree numbers its panes 0..count-1 in reading order.
        val ids = List(count) { nextId++ }
        val newPanes = ids.map(::EditorPane)
        for ((i, line) in lines.drop(2).withIndex()) {
            val parts = line.split('\t')
            val p = newPanes[i]
            for (path in parts.drop(1)) byPath(path)?.let { f -> if (f.tabId !in p.tabIds) p.tabIds.add(f.tabId) }
            p.activeTabId = byPath(parts[0])?.tabId?.takeIf { it in p.tabIds } ?: p.tabIds.firstOrNull()
        }
        val placed = newPanes.flatMapTo(HashSet()) { it.tabIds }
        val strays = files.filter { it.tabId !in placed }
        val firstNonEmpty = newPanes.firstOrNull { it.tabIds.isNotEmpty() } ?: newPanes.first()
        for (f in strays) firstNonEmpty.tabIds.add(f.tabId)
        if (firstNonEmpty.activeTabId == null) firstNonEmpty.activeTabId = firstNonEmpty.tabIds.firstOrNull()

        // Renumber: leaf i -> ids[i]; split k (pre-order) -> a fresh id carrying its parsed share.
        var leafSeq = 0
        var splitSeq2 = 0
        val newFractions = HashMap<Int, Float>()
        fun renumber(node: PaneLayout): PaneLayout = when (node) {
            is PaneLayout.Leaf -> PaneLayout.Leaf(ids[leafSeq++])
            is PaneLayout.Split -> {
                val id = nextId++
                parsedFractions[splitSeq2++]?.let { newFractions[id] = it.coerceIn(MIN_FRACTION, 1f - MIN_FRACTION) }
                PaneLayout.Split(id, node.axis, renumber(node.first), renumber(node.second))
            }
        }
        var newRoot: PaneLayout? = renumber(tree)
        // Drop the panes nothing reopened into.
        for (p in newPanes) if (p.tabIds.isEmpty() && leafIds(newRoot!!).size > 1) newRoot = removeLeaf(newRoot, p.id)
        val finalRoot = newRoot ?: PaneLayout.Leaf(firstNonEmpty.id)
        val live = leafIds(finalRoot).toSet()

        for (f in files) f.session.parkedSelections.clear()
        owner.clear()
        paneMap.clear()
        for (p in newPanes) if (p.id in live) paneMap[p.id] = p
        fractions.clear()
        val liveSplits = splitIds(finalRoot)
        for ((k, v) in newFractions) if (k in liveSplits) fractions[k] = v
        root = finalRoot
        focusedId = firstNonEmpty.id.takeIf { it in live } ?: live.first()
        // Each file shown twice starts with its other views on the same caret as the focused one.
        focus(focused)
        return true
    }

    private class TreeParser(private val s: String) {
        private var i = 0

        fun parse(onSplit: (Float) -> Unit): PaneLayout {
            val n = node(onSplit)
            require(i == s.length)
            return n
        }

        private fun node(onSplit: (Float) -> Unit): PaneLayout {
            val c = s[i++]
            return when (c) {
                'L' -> PaneLayout.Leaf(number().toInt())
                'R', 'C' -> {
                    expect('(')
                    onSplit(number().toFloat())
                    expect(',')
                    val a = node(onSplit)
                    expect(',')
                    val b = node(onSplit)
                    expect(')')
                    PaneLayout.Split(0, if (c == 'R') SplitAxis.Row else SplitAxis.Column, a, b)
                }
                else -> error("bad layout")
            }
        }

        private fun number(): String {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            require(i > start)
            return s.substring(start, i)
        }

        private fun expect(c: Char) { require(s[i++] == c) }
    }

    companion object {
        /** A divider never leaves a pane less than this share of its split. */
        const val MIN_FRACTION = 0.1f
        private const val FORMAT = "panes/1"

        fun leafIds(node: PaneLayout): List<Int> = when (node) {
            is PaneLayout.Leaf -> listOf(node.paneId)
            is PaneLayout.Split -> leafIds(node.first) + leafIds(node.second)
        }

        private fun splitIds(node: PaneLayout): Set<Int> = when (node) {
            is PaneLayout.Leaf -> emptySet()
            is PaneLayout.Split -> splitIds(node.first) + splitIds(node.second) + node.id
        }

        private fun removeLeaf(node: PaneLayout, paneId: Int): PaneLayout? = when (node) {
            is PaneLayout.Leaf -> node.takeUnless { it.paneId == paneId }
            is PaneLayout.Split -> {
                val a = removeLeaf(node.first, paneId)
                val b = removeLeaf(node.second, paneId)
                when {
                    a == null -> b
                    b == null -> a
                    else -> node.copy(first = a, second = b)
                }
            }
        }

        private fun siblingOf(node: PaneLayout, paneId: Int): PaneLayout? {
            if (node !is PaneLayout.Split) return null
            val a = node.first
            val b = node.second
            if (a is PaneLayout.Leaf && a.paneId == paneId) return b
            if (b is PaneLayout.Leaf && b.paneId == paneId) return a
            return siblingOf(a, paneId) ?: siblingOf(b, paneId)
        }

        private fun replaceLeaf(node: PaneLayout, paneId: Int, with: (PaneLayout.Leaf) -> PaneLayout): PaneLayout = when (node) {
            is PaneLayout.Leaf -> if (node.paneId == paneId) with(node) else node
            is PaneLayout.Split -> node.copy(first = replaceLeaf(node.first, paneId, with), second = replaceLeaf(node.second, paneId, with))
        }
    }
}

/** The parked caret of [pane]'s view of [file], or the live one when that view is the editing one. */
fun EditorPanes.selectionIn(pane: EditorPane, file: OpenFile): TextRange =
    if (isPrimaryView(pane, file.tabId)) file.session.selection
    else file.session.parkedSelections[pane.id] ?: file.session.selection
