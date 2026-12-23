package dev.ide.ui.editor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import dev.ide.ui.editor.core.EditSpan
import dev.ide.ui.editor.core.EditorSession

/**
 * In-place rename: the symbol's name is edited right in the editor, and every other place this file names the
 * same symbol follows as you type. The project-wide rename runs once the name is confirmed; this file is already
 * done by then, which is what makes the rename read as instant.
 *
 * The edited occurrence is the [primary] one, the name under the caret. The others are mirrored to it after each
 * edit ([mirror], driven by the host on every text revision), never inside the edit callback, so a mirror edit is
 * an ordinary edit the session re-anchors like any other.
 *
 * Offsets live in document space and are re-anchored on every edit ([onEdit], wired to
 * [EditorSession.onSnippetEdit]): an edit before a name shifts it, an edit touching a name grows or shrinks it.
 * An edit that touches no name is the user typing somewhere else, and is reported through [strayEdit] so the host
 * can end the session the way clicking away ends one in IntelliJ.
 *
 * [originalText] is the buffer as it was when the rename began, and [offset] the caret in it: what the
 * project-wide rename resolves the symbol from, since by the time it runs this buffer already has the new name.
 */
internal class InlineRenameSession(
    private val editor: EditorSession,
    ranges: List<IntRange>,
    primaryIndex: Int,
    val originalText: String,
    val offset: Int,
    val oldName: String,
    val kind: String,
    /**
     * Editing the occurrences of a piece of text rather than renaming a symbol: confirming only ends the
     * session, since this buffer is all there is to change. [wholeWord] is how [addNextOccurrence] matches.
     */
    val local: Boolean = false,
    private val wholeWord: Boolean = false,
    /**
     * A column of text across lines rather than occurrences of one text (column selection): the ranges start
     * out reading differently, so each remembers its own text for a cancel to put back.
     */
    val column: Boolean = false,
) {
    private class MutRange(var start: Int, var end: Int, var original: String = "")

    private val ranges: MutableList<MutRange> = ranges.mapTo(ArrayList()) {
        MutRange(it.first, it.last + 1, originalText.substring(it.first.coerceIn(0, originalText.length), (it.last + 1).coerceIn(0, originalText.length)))
    }
    private val primary: MutRange = this.ranges[primaryIndex]
    private var mirroring = false

    /** How many occurrences are being edited together; state, so the bar that shows it follows. */
    var count by mutableIntStateOf(this.ranges.size)
        private set

    /**
     * Take in the next piece of text that still reads like the occurrences did when the session began, searching
     * on from the last one and around to the top. False when there is none left.
     */
    /**
     * Extend a column by one line, below the last one ([delta] 1) or above the first (-1), at the column the
     * ranges sit at. A line too short to reach that column is passed over. False when there is no such line.
     */
    fun addColumnLine(delta: Int): Boolean {
        if (!column) return false
        val doc = editor.doc
        val edge = if (delta > 0) ranges.maxBy { it.start } else ranges.minBy { it.start }
        val edgeLine = doc.lineForOffset(edge.start.coerceIn(0, doc.length))
        val col = edge.start - doc.lineStart(edgeLine)
        val current = currentName()
        var line = edgeLine + delta
        var looked = 0
        while (line in 0 until doc.lineCount && looked++ < MAX_SKIPPED_LINES) {
            val start = doc.lineStart(line) + col
            if (start <= doc.lineEnd(line)) {
                ranges.add(MutRange(start, start))
                count = ranges.size
                // The new line takes what the others already read.
                if (current.isNotEmpty()) setAll(includePrimary = false) { current }
                return true
            }
            line += delta
        }
        return false
    }

    fun addNextOccurrence(): Boolean {
        val current = currentName()
        if (current.isEmpty()) return false
        val text = editor.doc.text
        val from = ranges.maxOf { it.end }
        val next = (occurrencesOf(text, current, wholeWord, from) + occurrencesOf(text, current, wholeWord, 0))
            .firstOrNull { o -> ranges.none { o.first < it.end && o.last + 1 > it.start } } ?: return false
        ranges.add(MutRange(next.first, next.last + 1))
        count = ranges.size
        return true
    }

    /** An edit landed outside every occurrence: the user moved on and typed somewhere else. */
    var strayEdit: Boolean = false
        private set

    /** Re-anchor every occurrence to survive [span]. */
    fun onEdit(span: EditSpan) {
        val es = span.start
        val ee = span.start + span.removed
        val d = span.delta
        var touched = false
        for (r in ranges) {
            when {
                ee < r.start -> { r.start += d; r.end += d }                    // entirely before
                es > r.end -> Unit                                              // entirely after
                else -> {                                                       // touches it (typing at its edges too)
                    // Only the edited name is the user's to type in; the others change through [mirror]. Typing
                    // against one of them by hand is typing somewhere else.
                    if (r === primary || mirroring) touched = true else strayEdit = true
                    r.end = maxOf(r.end + d, es)
                    if (es < r.start) r.start = es
                    if (r.end < r.start) r.end = r.start
                }
            }
        }
        if (!touched && !mirroring) strayEdit = true
    }

    /** The name as typed so far. */
    fun currentName(): String = text(primary)

    /** Every occurrence, for the editor to box while the rename is live. */
    fun fieldRanges(): List<IntRange> = ranges.map { it.start until it.end }

    /**
     * Select the edited name, so typing replaces it. A bracket typed over it wraps every occurrence of a piece of
     * text, but not a symbol's name, nor a column, whose lines read differently and would all take the first's text.
     */
    fun selectPrimary() {
        editor.setSelectionRange(primary.start.coerceIn(0, editor.doc.length), primary.end.coerceIn(0, editor.doc.length))
        if (!local || column) editor.markSelectionAsPlaceholder()
    }

    /** Copy the edited name into every other occurrence that does not already read the same. */
    fun mirror() {
        val name = currentName()
        setAll(includePrimary = false) { name }
    }

    /** Put the old text back everywhere: a cancelled rename or edit, or a rename the project refused. */
    fun restore() = setAll(includePrimary = true) { if (column) it.original else oldName }

    private fun setAll(includePrimary: Boolean, textFor: (MutRange) -> String) {
        if (mirroring) return
        val stale = ranges.filter { (includePrimary || it !== primary) && inBounds(it) && text(it) != textFor(it) }
        if (stale.isEmpty()) return
        mirroring = true
        try {
            editor.beginBatch()
            // Descending, so a replacement never moves an occurrence still to be replaced; [onEdit] re-anchors the
            // rest as each one lands. The caret and an IME composition (the word the keyboard is still composing,
            // in the edited name) ride along with the text before them.
            for (r in stale.sortedByDescending { it.start }) {
                val start = r.start
                val end = r.end
                val name = textFor(r)
                val delta = name.length - (end - start)
                fun map(p: Int): Int = if (p >= end) p + delta else if (p > start) start + name.length else p
                val sel = editor.selection
                val comp = editor.composing
                editor.replaceRange(
                    start, end, name,
                    TextRange(map(sel.start), map(sel.end)),
                    comp?.let { TextRange(map(it.start), map(it.end)) },
                )
            }
            editor.endBatch()
        } finally {
            mirroring = false
        }
    }

    private fun inBounds(r: MutRange): Boolean = r.start in 0..editor.doc.length && r.end in r.start..editor.doc.length

    private fun text(r: MutRange): String = if (inBounds(r)) editor.doc.substring(r.start, r.end) else ""

    companion object {
        /** How many too-short lines a column steps over before giving up. */
        private const val MAX_SKIPPED_LINES = 50

        /**
         * A column session from the editor's selection. A selection over several lines becomes the block
         * between its two corners' columns on each of those lines, and a collapsed caret becomes an empty
         * column on its line and the next ([delta] 1) or previous (-1). Typing then goes into every line.
         * Null when fewer than two lines can take part.
         */
        fun columnOrNull(editor: EditorSession, text: String, delta: Int = 1): InlineRenameSession? {
            val doc = editor.doc
            val selection = editor.selection
            val ranges = ArrayList<IntRange>()
            if (selection.collapsed) {
                val line = doc.lineForOffset(selection.min)
                val col = selection.min - doc.lineStart(line)
                ranges += selection.min until selection.min
                var other = line + delta
                var looked = 0
                while (other in 0 until doc.lineCount && looked++ < MAX_SKIPPED_LINES) {
                    val start = doc.lineStart(other) + col
                    if (start <= doc.lineEnd(other)) { ranges += start until start; break }
                    other += delta
                }
            } else {
                val first = doc.lineForOffset(selection.min)
                var last = doc.lineForOffset(selection.max)
                if (last > first && selection.max == doc.lineStart(last)) last--
                val a = selection.min - doc.lineStart(first)
                val b = (selection.max - doc.lineStart(last)).coerceAtLeast(0)
                val left = minOf(a, b)
                val right = maxOf(a, b)
                for (line in first..last) {
                    val length = doc.lineEnd(line) - doc.lineStart(line)
                    if (length < left) continue
                    ranges += (doc.lineStart(line) + left) until (doc.lineStart(line) + minOf(right, length))
                }
            }
            if (ranges.size < 2) return null
            val sorted = ranges.sortedBy { it.first }
            val primary = if (selection.collapsed) sorted.indexOfFirst { it.first == selection.min } else 0
            return InlineRenameSession(
                editor, sorted, primary.coerceAtLeast(0), text, sorted[primary.coerceAtLeast(0)].first, oldName = "", kind = "",
                local = true, column = true,
            )
        }

        /** Where [word] occurs in [text] from [from] on, whole words only when [wholeWord]. */
        fun occurrencesOf(text: String, word: String, wholeWord: Boolean, from: Int = 0): List<IntRange> {
            if (word.isEmpty()) return emptyList()
            fun wordChar(c: Char) = c.isLetterOrDigit() || c == '_'
            val out = ArrayList<IntRange>()
            var at = text.indexOf(word, from.coerceAtLeast(0))
            while (at >= 0) {
                val end = at + word.length
                val bounded = !wholeWord || ((at == 0 || !wordChar(text[at - 1])) && (end == text.length || !wordChar(text[end])))
                if (bounded) out += at until end
                at = text.indexOf(word, if (bounded) end else at + 1)
            }
            return out
        }

        /**
         * A session over the occurrences of the selected text in [text], or of the word at a collapsed caret
         * (then matched as a whole word). With [all] every occurrence joins at once; otherwise only the one
         * at the caret and the next, and [addNextOccurrence] takes in the rest one at a time. Null when there
         * is nothing to match, the selection spans lines, or the text occurs only once.
         */
        fun occurrencesOrNull(editor: EditorSession, text: String, all: Boolean): InlineRenameSession? {
            val selection = editor.selection
            var start = selection.min
            var end = selection.max
            val wholeWord = selection.collapsed
            if (wholeWord) {
                fun wordChar(c: Char) = c.isLetterOrDigit() || c == '_'
                while (start > 0 && wordChar(text[start - 1])) start--
                while (end < text.length && wordChar(text[end])) end++
            }
            if (start >= end || end > text.length) return null
            val word = text.substring(start, end)
            if ('\n' in word) return null
            val every = occurrencesOf(text, word, wholeWord)
            val primary = every.indexOfFirst { it.first == start }.takeIf { it >= 0 } ?: return null
            if (every.size < 2) return null
            val ranges = if (all) every else listOf(every[primary], every[(primary + 1) % every.size]).sortedBy { it.first }
            return InlineRenameSession(
                editor, ranges, ranges.indexOfFirst { it.first == start }, text, start, word, kind = "", local = true, wholeWord = wholeWord,
            )
        }

        /**
         * A session over [highlights] (this file's occurrences of the symbol, as the usage highlighter resolved
         * them), with the one at [caret] as the edited name; null when there is no occurrence at the caret or an
         * occurrence does not read [oldName] (a backticked or otherwise odd spelling the popup handles better).
         */
        fun startOrNull(
            editor: EditorSession, highlights: List<IntRange>, caret: Int, text: String, oldName: String, kind: String,
        ): InlineRenameSession? {
            val ranges = highlights.distinctBy { it.first }.sortedBy { it.first }
            if (ranges.isEmpty()) return null
            if (ranges.any { it.first < 0 || it.last >= text.length || text.substring(it.first, it.last + 1) != oldName }) return null
            if (ranges.zipWithNext().any { (a, b) -> b.first <= a.last }) return null
            val primary = ranges.indexOfFirst { caret >= it.first && caret <= it.last + 1 }.takeIf { it >= 0 } ?: return null
            return InlineRenameSession(editor, ranges, primary, text, caret, oldName, kind)
        }
    }
}

/**
 * Whether [name] can be an identifier at all (letters, digits, `_` and `$`, not starting with a digit). Checked
 * before the project-wide rename starts so a stray character is pointed out in place; keywords and the language's
 * own rules are the backend's to judge.
 */
internal fun isRenameableIdentifier(name: String): Boolean =
    name.isNotEmpty() && !name[0].isDigit() && name.all { it.isLetterOrDigit() || it == '_' || it == '$' }
