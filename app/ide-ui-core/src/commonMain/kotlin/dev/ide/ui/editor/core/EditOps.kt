package dev.ide.ui.editor.core

import dev.ide.ui.editor.CodeLanguage
import dev.ide.ui.editor.XmlEditing
import dev.ide.ui.ext.SyntaxFamily

/**
 * Smart-editing rules as **range edits** — the same behaviors `applySmartEdit` (EditorEdits.kt)
 * produced by rewriting whole strings, reshaped so the session can splice the document incrementally:
 * auto-close brackets/quotes, skip over an auto-inserted closer, smart Enter (indent continuation +
 * empty-pair expansion), and pair-aware backspace. Pure functions over the raw text; compose-free.
 */
class RangeEdit(
    val start: Int,
    val end: Int,
    val text: String,
    /** Caret offset after the edit, in post-edit coordinates. */
    val caret: Int,
)

/**
 * Map a pre-edit document [offset] to where it lands after [edits] (each given in pre-edit coordinates, as a
 * whole-buffer source transform like Reformat returns) are applied. Used to keep the caret on its logical spot
 * across a reformat.
 *
 * An edit that ends at or before [offset] shifts it by that edit's length delta. An edit that *spans* [offset]
 * (its replaced range contains the caret — at most one can, since a transform's edits don't overlap) keeps the
 * caret its same distance into the replacement, clamped to the replacement's length — so shortening the run the
 * caret sits in (a dedent, or a normalized indent/newline run just before the caret) lands it at that run's new
 * end, NOT the line start. An edit starting at or after [offset] leaves it untouched. Order-independent.
 */
fun mapOffsetThroughEdits(offset: Int, edits: List<RangeEdit>): Int {
    var result = offset
    for (e in edits) when {
        e.end <= offset -> result += e.text.length - (e.end - e.start)   // entirely before the caret
        e.start < offset -> result += (offset - e.start).coerceAtMost(e.text.length) - (offset - e.start)
        // e.start >= offset: the edit is at or after the caret → no shift.
    }
    return result.coerceAtLeast(0)
}

/**
 * A single contiguous text change in pre-edit coordinates: the [removed] chars at [start] became [added]
 * chars. The [EditorSession] emits one per mutation so consumers (diagnostic re-mapping) can shift offsets
 * in O(items) — no whole-string diff, the editor already knows exactly what changed.
 */
class EditSpan(val start: Int, val removed: Int, val added: Int) {
    val delta: Int get() = added - removed
    val isNoOp: Boolean get() = removed == 0 && added == 0
}

private val OPEN_TO_CLOSE = mapOf('(' to ')', '[' to ']', '{' to '}')
private val CLOSE_TO_OPEN = OPEN_TO_CLOSE.entries.associate { (k, v) -> v to k }
private val QUOTES = setOf('"', '\'')

/** Bounded random access for the rope-backed buffer — `null` outside `[0, length)`, never materializes. */
private fun CharSequence.charOrNull(index: Int): Char? =
    if (index in indices) this[index] else null

private fun shouldAutoClose(nextChar: Char?): Boolean =
    nextChar == null || nextChar.isWhitespace() || nextChar in ")]},;"

private fun isIdentChar(c: Char?) = c != null && (c.isLetterOrDigit() || c == '_')

/** Cap on the balance scan so an unmatched bracket in a huge file can't cost O(N) per keystroke. */
private const val BRACKET_SCAN_LIMIT = 50_000

/**
 * Whether typing [open] should also insert its closing partner, given the surrounding [text]. Counts
 * the document-wide balance of that bracket type (bounded by [BRACKET_SCAN_LIMIT]): when the closers
 * already outnumber the openers, the just-typed opener will be matched by one of those stray closers
 * (e.g. typing `{` on `fun main() <caret>\n  …\n}` — the trailing `}` is its partner), so inserting
 * another closer would leave a dangling one. Over the limit we fall back to always auto-closing.
 */
private fun shouldInsertClosingBracket(text: CharSequence, open: Char): Boolean {
    val close = OPEN_TO_CLOSE.getValue(open)
    val n = text.length
    if (n > BRACKET_SCAN_LIMIT) return true
    var opens = 0
    var closes = 0
    text.scanForward(0, n) { _, c ->
        if (c == open) opens++ else if (c == close) closes++
        false
    }
    return opens >= closes
}

/** Whether typing [ch] over a selection wraps the selected text in it instead of replacing the text. */
internal fun wrapsSelection(ch: Char): Boolean = ch in WRAP_PAIRS

private val WRAP_PAIRS = OPEN_TO_CLOSE + mapOf('<' to '>', '"' to '"', '\'' to '\'', '`' to '`')

/**
 * [selected] wrapped in the pair [ch] opens, as IntelliJ does when a bracket or quote is typed over a selection:
 * `name` and `(` give `(name)`. A selection already in a pair of the same family trades it for the typed one
 * (`(a)` and `[` give `[a]`, `"a"` and `'` give `'a'`). Null when the typed character replaces the selection: it
 * opens no pair, it is `<` over a comparison operator, or one quote is typed over another.
 */
fun wrapSelection(selected: String, ch: Char): String? {
    val close = WRAP_PAIRS[ch] ?: return null
    if (selected.isEmpty()) return null
    if (ch == '<' && selected.length <= 3 && selected.all { it in "<>=!" }) return null
    fun isQuote(c: Char) = WRAP_PAIRS[c] == c
    if (selected.length == 1 && isQuote(selected[0]) && isQuote(ch)) return null
    val first = selected.first()
    val last = selected.last()
    val traded = selected.length > 1 && first in WRAP_PAIRS && isQuote(first) == isQuote(ch) &&
        last == WRAP_PAIRS[first] && (isQuote(first) || first != ch) && selected.indexOf(last, 1) == selected.length - 1
    val inner = if (traded) selected.substring(1, selected.length - 1) else selected
    return "$ch$inner$close"
}

/**
 * The edit for typing [ch] with the caret/selection at `[selStart, selEnd)`. A selection is replaced
 * plainly (parity with the old path, where smart rules only applied to collapsed single-char inserts).
 *
 * Takes a [CharSequence] (the rope) and touches only a handful of chars around the caret, so the per-key
 * smart-edit decision is O(log N) and never copies the whole document.
 */
fun smartInsert(
    text: CharSequence,
    selStart: Int,
    selEnd: Int,
    ch: Char,
    language: CodeLanguage
): RangeEdit {
    if (selStart != selEnd) return RangeEdit(selStart, selEnd, ch.toString(), selStart + 1)
    val pos = selStart
    val nextChar = text.charOrNull(pos)

    // 0. A Java `;` typed at the end of a call ends the statement instead of landing inside the parentheses.
    if (ch == ';' && language == CodeLanguage.Java) javaSemicolon(text, pos)?.let { return it }
    // 1. Skip-over: typing the closing char that's already there just moves past it.
    if ((ch in CLOSE_TO_OPEN || ch in QUOTES) && nextChar == ch) {
        return RangeEdit(pos, pos, "", pos + 1)
    }
    // 1a. A `.` typed to start a line continues a call chain: move the line to the chain's indent.
    if (ch == '.' && (language == CodeLanguage.Kotlin || language == CodeLanguage.Java)) {
        chainDotIndent(text, pos, language)?.let { return it }
    }
    // 1b. Dedent a typed closing bracket to its opener's indent when it's the first thing on its line — the
    // classic auto-align (typing `}` under `fun foo() {\n    …\n    ` snaps it to the opener's column).
    if (ch in CLOSE_TO_OPEN) {
        val ls = lineStartOf(text, pos)
        if (isBlankBefore(text, ls, pos)) {
            // A `}` that closes lines written before their block existed (a `Row {` typed above three calls, then
            // closed below them) also moves those lines one level in, as IntelliJ does on the closing brace.
            if (ch == '}' && language != CodeLanguage.Plain && language != CodeLanguage.Xml &&
                language.profile.syntax != SyntaxFamily.INDENT_BLOCK
            ) {
                reindentBlockOnClose(text, ls, pos)?.let { return it }
            }
            val openerIndent = matchingOpenerIndent(text, pos, ch)
            if (openerIndent != null && openerIndent != text.subSequence(ls, pos).toString()) {
                val replacement = openerIndent + ch
                return RangeEdit(ls, pos, replacement, ls + replacement.length)
            }
        }
    }
    // 1c. An indentation language's `else:` / `except E:` snaps back to its header's level as its `:` is typed.
    if (language.profile.syntax == SyntaxFamily.INDENT_BLOCK) {
        indentBlockDedentOnType(text, pos, ch, language.profile)?.let { return it }
    }
    // 2. Auto-close brackets — but only when a matching closer doesn't already exist further on.
    if (ch in OPEN_TO_CLOSE && shouldAutoClose(nextChar)) {
        return if (shouldInsertClosingBracket(text, ch)) {
            RangeEdit(pos, pos, "$ch${OPEN_TO_CLOSE.getValue(ch)}", pos + 1)
        } else {
            RangeEdit(pos, pos, ch.toString(), pos + 1)
        }
    }
    // 3a. The third quote in a row. Opening a Kotlin raw string or a Java text block, it closes the triple and
    // parks the caret inside, as Android Studio does: `""|` → `"""|"""` (Enter then lays it out, see
    // BraceNewlineHandler). Closing one, or in another language, it goes in alone: pairing it, as 3 would,
    // leaves a stray quote after the caret (`""|` → `"""|"`).
    if (ch in QUOTES && text.charOrNull(pos - 1) == ch && text.charOrNull(pos - 2) == ch) {
        val opensRawString = ch == '"' && (language == CodeLanguage.Kotlin || language == CodeLanguage.Java) &&
            text.charOrNull(pos - 3) != '"' && shouldAutoClose(nextChar) && !insideRawString(text, pos)
        // Python's `"""` and `'''` alike, judged by the indentation family's own scanner.
        val opensTriple = language.profile.syntax == SyntaxFamily.INDENT_BLOCK && shouldAutoClose(nextChar) &&
            indentBlockOpensTripleQuote(text, pos, ch, language.profile)
        return RangeEdit(pos, pos, if (opensRawString || opensTriple) "$ch$ch$ch$ch" else ch.toString(), pos + 1)
    }
    // 3. Auto-close quotes (not when finishing an identifier, not in plain text files).
    if (ch in QUOTES && language != CodeLanguage.Plain && shouldAutoClose(nextChar) && !isIdentChar(
            text.charOrNull(pos - 1)
        )
    ) {
        return RangeEdit(pos, pos, "$ch$ch", pos + 1)
    }
    // 3b. Auto-close XML tags — typing `>` on an open `<Tag …` inserts its matching `</Tag>` and parks the
    // caret between them, atomically (one undo). Fires only here, on the real keystroke (never on a caret
    // move / deletion / IME re-commit), and only when the element isn't already closed ahead.
    if (ch == '>' && language == CodeLanguage.Xml) {
        val tag = XmlEditing.tagToCloseOnType(text, pos)
        if (tag != null) return RangeEdit(pos, pos, "></$tag>", pos + 1)
    }
    // 4. Smart Enter — per-language (indent continuation, deeper after openers, comment continuation, …).
    if (ch == '\n') return newlineHandlerFor(language).onEnter(text, pos)

    return RangeEdit(pos, pos, ch.toString(), pos + 1)
}

/**
 * The edit for pasting [pasted] over `[selStart, selEnd)`: a block of lines is fitted to where it lands, the way
 * IntelliJ's "indent block" paste does, instead of arriving with the indentation it had where it was copied.
 *
 *  - On a line that is blank up to the caret, the whole block is re-indented: its first line to the indent a
 *    new line would get here, the rest keeping their shape relative to it.
 *  - After code on the line, the first pasted line joins it as it is and the rest are shifted so the block's
 *    own base lands on this line's indent.
 *
 * What the block's base was is read from the block: a copy usually starts at the first word of a line, so that
 * line has lost its indent while the others kept theirs. The last line closing what the first opened (`}`)
 * gives the base exactly; failing that, the shallowest later line does, less one level when the first line
 * opened a block.
 *
 * Pasted as it is (null): a single line, plain text, a caret inside a string or comment, and a block holding a
 * raw string, whose lines are content rather than layout.
 */
fun smartPaste(text: CharSequence, selStart: Int, selEnd: Int, pasted: String, language: CodeLanguage): RangeEdit? {
    if (language == CodeLanguage.Plain || '\n' !in pasted || "\"\"\"" in pasted) return null
    val block = pasted.replace("\r\n", "\n").replace('\r', '\n')
    val lineStart = lineStartOf(text, selStart)
    if (inLiteralOrComment(text, lineStart, selStart) || insideRawString(text, selStart)) return null
    val lines = block.split('\n')
    fun indentOf(line: String) = line.takeWhile { it == ' ' || it == '\t' }
    val unit = detectIndentUnit(text)

    val first = lines.first()
    val rest = lines.drop(1)
    val restIndents = rest.filter { it.isNotBlank() }.map(::indentOf)
    val shallowestRest = restIndents.minByOrNull { it.length }.orEmpty()
    val lastCode = rest.lastOrNull { it.isNotBlank() }
    // The indent the block's first line had where it was copied from.
    val base: String = when {
        first.isNotBlank() && indentOf(first).isNotEmpty() ->
            (restIndents + indentOf(first)).minByOrNull { it.length }.orEmpty()
        lastCode != null && lastCode.trimStart().firstOrNull() in CLOSE_TO_OPEN -> indentOf(lastCode)
        first.trimEnd().lastOrNull() in OPEN_TO_CLOSE -> shallowestRest.dropLast(unit.length.coerceAtMost(shallowestRest.length))
        else -> shallowestRest
    }
    fun moved(line: String, to: String): String =
        if (line.isBlank()) "" else to + indentOf(line).drop(base.length) + line.trimStart()

    val blankBefore = isBlankBefore(text, lineStart, selStart)
    return if (blankBefore) {
        // The indent a new line would be given here: what Enter after the line above produces.
        val target = if (lineStart == 0) "" else {
            val enter = newlineHandlerFor(language).onEnter(text.subSequence(0, lineStart - 1), lineStart - 1)
            enter.text.substringAfterLast('\n')
        }
        // A block that starts by closing something (`}` first) sits one level out from where a new line would.
        val to = if (first.trimStart().firstOrNull() in CLOSE_TO_OPEN) target.dropLast(unit.length.coerceAtMost(target.length)) else target
        val replacement = (listOf(to + first.trimStart()) + rest.map { moved(it, to) }).joinToString("\n")
        RangeEdit(lineStart, selEnd, replacement, lineStart + replacement.length)
    } else {
        var k = lineStart
        while (k < text.length && (text[k] == ' ' || text[k] == '\t')) k++
        val to = text.subSequence(lineStart, k).toString()
        val replacement = (listOf(first) + rest.map { moved(it, to) }).joinToString("\n")
        RangeEdit(selStart, selEnd, replacement, selStart + replacement.length)
    }
}

/** The most a closing brace will re-indent: past this the block is left as it is (and the keystroke stays cheap). */
private const val REINDENT_MAX_CHARS = 20_000

/**
 * The edit for a `}` typed at [pos], the first thing on the line starting at [lineStart], when the lines it
 * closes are not indented as a block's body: they are all shifted, together and keeping their shape, so the
 * shallowest sits one level inside the line that opened the block, and the brace goes under that line. Null when
 * the body is already where it belongs (the plain align-the-brace rule then applies), when there is no body, or
 * when it is not safe to move: a raw string among the lines (its content is the program's, not layout), or lines
 * that do not share an indent to shift by (tabs against spaces).
 */
private fun reindentBlockOnClose(text: CharSequence, lineStart: Int, pos: Int): RangeEdit? {
    var depth = 0
    val opener = text.scanBackward(pos - 1, maxOf(0, pos - BRACKET_SCAN_LIMIT)) { _, c ->
        when (c) {
            '}' -> { depth++; false }
            '{' -> if (depth == 0) true else { depth--; false }
            else -> false
        }
    }
    if (opener < 0) return null
    val openerLine = lineStartOf(text, opener)
    val bodyStart = lineEndOf(text, openerLine) + 1
    // The opener is on the closer's own line, or right above it: nothing in between to move.
    if (bodyStart >= lineStart || lineStart - bodyStart > REINDENT_MAX_CHARS) return null
    var k = openerLine
    while (k < text.length && (text[k] == ' ' || text[k] == '\t')) k++
    val openerIndent = text.subSequence(openerLine, k).toString()
    val body = text.subSequence(bodyStart, lineStart).toString()
    if ("\"\"\"" in body) return null

    val lines = body.removeSuffix("\n").split('\n')
    val indents = lines.filter { it.isNotBlank() }.map { line -> line.takeWhile { it == ' ' || it == '\t' } }
    val shallowest = indents.minByOrNull { it.length } ?: return null
    if (indents.any { !it.startsWith(shallowest) }) return null
    val unit = if (openerIndent.contains('\t') || shallowest.contains('\t')) "\t" else detectIndentUnit(text)
    val wanted = openerIndent + unit
    if (shallowest == wanted) return null

    val moved = lines.joinToString("\n") { line -> if (line.isBlank()) line else wanted + line.substring(shallowest.length) }
    val replacement = moved + "\n" + openerIndent + "}"
    return RangeEdit(bodyStart, pos, replacement, bodyStart + replacement.length)
}

/**
 * Where a `;` typed at [pos] belongs in Java, after IntelliJ's typed handler, or null to insert it as typed:
 *  - right before an existing `;` (`foo(x)|;`): move over it;
 *  - followed by only closing parentheses to the end of the line (`foo(x|)`): put it after the last one, ending
 *    the statement (`foo(x);|`);
 *  - followed by closing parentheses and the statement's `;` (`foo(x|);`): move past that `;`. IntelliJ inserts
 *    a stray `;` inside the parentheses here, which is never what was meant.
 * Not inside a string, character literal or comment, and not in the header of a `for` (whose `;`s are its
 * own), `try (` resources, or `if`/`while`/`switch`/`catch`/`synchronized` (where `if (x);` would be a bug).
 */
private fun javaSemicolon(text: CharSequence, pos: Int): RangeEdit? {
    val lineStart = lineStartOf(text, pos)
    if (inLiteralOrComment(text, lineStart, pos)) return null
    if (text.charOrNull(pos) == ';') return RangeEdit(pos, pos, "", pos + 1)
    var i = pos
    var afterLastParen = -1
    while (i < text.length && text[i] != '\n') {
        when (text[i]) {
            ')' -> afterLastParen = i + 1
            ' ', '\t', '\r' -> Unit
            ';' -> {
                if (afterLastParen < 0 || !isBlankToLineEnd(text, i + 1)) return null
                return if (opensControlHeader(text, lineStart)) null else RangeEdit(pos, pos, "", i + 1)
            }
            else -> return null
        }
        i++
    }
    if (afterLastParen < 0 || opensControlHeader(text, lineStart)) return null
    return RangeEdit(afterLastParen, afterLastParen, ";", afterLastParen + 1)
}

/** Whether the line at [lineStart] begins a control statement whose parentheses a `;` must not close. */
private fun opensControlHeader(text: CharSequence, lineStart: Int): Boolean {
    var i = lineStart
    while (i < text.length && (text[i] == ' ' || text[i] == '\t' || text[i] == '}')) i++
    val wordStart = i
    while (i < text.length && text[i].isLetter()) i++
    val word = text.subSequence(wordStart, i).toString()
    if (word == "else") return opensControlHeader(text, i)
    return word in CONTROL_HEADERS
}

private val CONTROL_HEADERS = setOf("for", "try", "if", "while", "switch", "catch", "synchronized")

/** Whether [pos] sits inside a string or character literal, or after a `//`, on the line from [lineStart]. */
private fun inLiteralOrComment(text: CharSequence, lineStart: Int, pos: Int): Boolean {
    var quote: Char? = null
    var i = lineStart
    while (i < pos) {
        val c = text[i]
        when {
            quote != null && c == '\\' -> i++
            quote != null && c == quote -> quote = null
            quote == null && (c == '"' || c == '\'') -> quote = c
            quote == null && c == '/' && text.charOrNull(i + 1) == '/' -> return true
        }
        i++
    }
    return quote != null
}

/**
 * The edit for Backspace: deletes the selection; on a collapsed caret deletes the char before it —
 * taking an auto-inserted partner with it when the caret sits inside an empty pair. Null at offset 0.
 */
fun smartBackspace(
    text: CharSequence,
    selStart: Int,
    selEnd: Int,
    language: CodeLanguage
): RangeEdit? {
    if (selStart != selEnd) return RangeEdit(selStart, selEnd, "", selStart)
    val pos = selStart
    if (pos <= 0) return null
    val deleted = text[pos - 1]
    val next = text.charOrNull(pos)
    val emptyPair = (deleted in OPEN_TO_CLOSE && next == OPEN_TO_CLOSE[deleted]) ||
            (deleted in QUOTES && next == deleted)
    if (emptyPair) return RangeEdit(pos - 1, pos + 1, "", pos - 1)
    // Smart backspace across blank lines: when the caret sits in the leading indent of a line that still has
    // content, and one or more fully-blank lines sit directly above, remove that whole blank gap in ONE press
    // and re-indent this line. The base is the previous non-blank line's indent; when that line OPENS a block
    // (a trailing opener, a Kotlin `->`, a brace-less header, or an XML start tag) the collapsed line lands one
    // level deeper — `Column {\n\n   |Text(…)` → `Column {\n        Text(…)` — unless the line is itself the
    // matching closer, which stays at the opener's indent: `Column(\n\n|) {` → `Column(\n) {`. (A truly blank
    // current line falls through to the per-line case below.)
    run {
        val lineStart = lineStartOf(text, pos)
        if (isBlankBefore(text, lineStart, pos) && !isBlankToLineEnd(text, pos)) {
            var p = lineStart
            while (p > 0 && (text[p - 1] == '\n' || text[p - 1] == ' ' || text[p - 1] == '\t')) p--
            if (p > 0 && countCharIn(text, p, lineStart, '\n') >= 2) {
                val prevLineStart = lineStartOf(text, p - 1)
                var k = prevLineStart
                while (k < text.length && (text[k] == ' ' || text[k] == '\t')) k++
                val prevIndent = text.subSequence(prevLineStart, k).toString()
                // A line that is itself a closer aligns to its MATCHING OPENER's indent, not the previous line's
                // (`fun f() {\n    body()\n\n    |}` → `}` under `fun f()`, not under `body()`). Other lines take
                // the previous line's indent, one level deeper when that line opens a block.
                val closerIndent = if (startsWithCloser(text, pos, language)) matchingOpenerIndent(
                    text,
                    firstNonBlankFrom(text, pos)
                ) else null
                val base = closerIndent ?: prevIndent
                val deeper =
                    closerIndent == null && lineOpensBlock(text, prevLineStart, p, language)
                val ins = "\n" + base + (if (deeper) detectIndentUnit(text) else "")
                return RangeEdit(p, pos, ins, p + ins.length)
            }
        }
    }
    // Smart closing-bracket indent: the caret sits in a line's leading whitespace, immediately before a
    // closer (`}`/`)`/`]`). Backspace aligns the closer to its MATCHING OPENER's indent and never below it:
    //   • over-indented → snap to the opener in one press (`fun f() {\n    body()\n        |}` → `    }`);
    //   • already aligned → no-op, so the brace KEEPS the opener's indent instead of de-indenting past it
    //     (`fun onCreate() {\n    …\n    |}` stays at 4, aligned with `onCreate`, rather than jumping to col 0).
    // Brace languages only; a caret mid-indent (not right before the closer) falls through to a plain delete.
    if ((deleted == ' ' || deleted == '\t') && language != CodeLanguage.Xml) {
        val closer = text.charOrNull(pos)
        val lineStart = lineStartOf(text, pos)
        if (closer != null && closer in CLOSE_TO_OPEN && isBlankBefore(text, lineStart, pos)) {
            val openerIndent = matchingOpenerIndent(text, pos)
            if (openerIndent != null) {
                val curIndent = pos - lineStart
                if (openerIndent.length < curIndent) return RangeEdit(
                    lineStart,
                    pos,
                    openerIndent,
                    lineStart + openerIndent.length
                )
                if (openerIndent.length == curIndent) return null // already at the opener's indent — keep it
            }
        }
    }
    // Smart backspace to the proper indent (IntelliJ "Unindent"): when the caret sits at a proper indent stop
    // in a line's leading whitespace (a column that's a multiple of the indent unit) with real content after
    // it, one Backspace removes a whole level — `\n        |Text` (4-space unit) → `\n    |Text`. A caret at a
    // misaligned column deletes a single space (fine-tuning), as before. Space indents only (a tab is already
    // one level); all-space prefix only; the closer-before case is handled above.
    if (deleted == ' ') {
        val lineStart = lineStartOf(text, pos)
        val col = pos - lineStart
        val unitLen = detectIndentUnit(text).length
        if (unitLen > 1 && col > 0 && col % unitLen == 0 &&
            spacesOnly(text, lineStart, pos) && !isBlankToLineEnd(text, pos)
        ) {
            return RangeEdit(pos - unitLen, pos, "", pos - unitLen)
        }
    }
    // Smart-indent backspace (IntelliJ-style): on a blank, whitespace-only line, a single Backspace
    // removes the whole line (all of its whitespace, including any after the caret) together with the
    // preceding line break, hopping the caret to the end of the previous line — rather than peeling off
    // one space/tab at a time. Deleting through the trailing whitespace (e.g. the caret sitting amid the
    // tabs of an auto-inserted `{\n    \n}` block) leaves no trailing run, so the caret lands cleanly at
    // the end of the joined line.
    if ((deleted == ' ' || deleted == '\t') && pos > 1) {
        val lineStart = lineStartOf(text, pos)
        if (lineStart > 0 && isBlankLine(text, lineStart)) {
            return RangeEdit(lineStart - 1, lineEndOf(text, lineStart), "", lineStart - 1)
        }
    }
    // don't split a surrogate pair (emoji in string literals)
    val start =
        if (deleted.isLowSurrogate() && pos >= 2 && text[pos - 2].isHighSurrogate()) pos - 2 else pos - 1
    return RangeEdit(start, pos, "", start)
}

/** Offset of the start of the line containing [pos] (just after the previous '\n', or 0). */
private fun lineStartOf(text: CharSequence, pos: Int): Int {
    var i = pos
    while (i > 0 && text[i - 1] != '\n') i--
    return i
}

/** True when `[lineStart, pos)` is only spaces/tabs (the typed closer is the first non-blank on its line). */
private fun isBlankBefore(text: CharSequence, lineStart: Int, pos: Int): Boolean {
    var i = lineStart
    while (i < pos) {
        val c = text[i]; if (c != ' ' && c != '\t') return false; i++
    }
    return true
}

/** True when `[lineStart, pos)` is only spaces (no tabs) — the precondition for space-based unindent. */
private fun spacesOnly(text: CharSequence, lineStart: Int, pos: Int): Boolean {
    var i = lineStart
    while (i < pos) { if (text[i] != ' ') return false; i++ }
    return true
}

/**
 * True when the first non-blank char at/after [pos] begins a closer that pairs back to an opener on a
 * preceding line — `)`/`]`/`}` in brace languages, `</` in XML. Such a line lines up with its opener rather
 * than indenting one level deeper into the block.
 */
/** Index of the first non-space/-tab char at or after [pos] (clamped to the text length). */
private fun firstNonBlankFrom(text: CharSequence, pos: Int): Int {
    var i = pos
    while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
    return i
}

/**
 * The leading-whitespace STRING of the line containing the opener that matches the closing bracket at
 * [closerPos] — so a closer can be re-indented to align with its opener (`}` under the `fun`/`{` that opened
 * it). A bounded backward depth scan (ignores strings/comments, like [matchingBracket]); null when the
 * closer isn't a bracket or its opener isn't found within the scan window.
 */
private fun matchingOpenerIndent(text: CharSequence, closerPos: Int): String? {
    val closer = text.charOrNull(closerPos) ?: return null
    val opener = CLOSE_TO_OPEN[closer] ?: return null
    var depth = 0
    val found = text.scanBackward(closerPos, maxOf(0, closerPos - CLOSER_SCAN_LIMIT)) { _, c ->
        if (c == closer) depth++
        else if (c == opener) depth--
        c == opener && depth == 0
    }
    if (found < 0) return null
    val ls = lineStartOf(text, found)
    var k = ls
    while (k < text.length && (text[k] == ' ' || text[k] == '\t')) k++
    return text.subSequence(ls, k).toString()
}

private const val CLOSER_SCAN_LIMIT = 100_000

private fun startsWithCloser(text: CharSequence, pos: Int, language: CodeLanguage): Boolean {
    var i = pos
    while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
    val c = text.charOrNull(i) ?: return false
    return if (language == CodeLanguage.Xml) c == '<' && text.charOrNull(i + 1) == '/'
    else c == ')' || c == ']' || c == '}'
}

/** True when `[pos, end-of-line)` is only spaces/tabs — i.e. the caret has no real content after it. */
private fun isBlankToLineEnd(text: CharSequence, pos: Int): Boolean {
    var i = pos
    while (i < text.length && text[i] != '\n') {
        if (text[i] != ' ' && text[i] != '\t') return false; i++
    }
    return true
}

/** Count of [ch] in `[start, end)`. */
private fun countCharIn(text: CharSequence, start: Int, end: Int, ch: Char): Int {
    var n = 0
    var i = start
    while (i < end) {
        if (text[i] == ch) n++; i++
    }
    return n
}

/**
 * The leading-whitespace indent of the opener matching [close] at [pos], via a depth-tracked backward scan
 * (bounded by [BRACKET_SCAN_LIMIT]), or null when none is found. Best-effort: it does not skip brackets that
 * sit inside string/char literals or comments, which is acceptable for the on-type dedent.
 */
private fun matchingOpenerIndent(text: CharSequence, pos: Int, close: Char): String? {
    val open = CLOSE_TO_OPEN[close] ?: return null
    var depth = 0
    val found = text.scanBackward(pos - 1, maxOf(0, pos - BRACKET_SCAN_LIMIT)) { _, c ->
        when (c) {
            close -> { depth++; false }
            open -> if (depth == 0) true else { depth--; false }
            else -> false
        }
    }
    if (found < 0) return null
    val ls = lineStartOf(text, found)
    var k = ls
    while (k < text.length && (text[k] == ' ' || text[k] == '\t')) k++
    return text.subSequence(ls, k).toString()
}

/** Offset of the end of the line beginning at [lineStart] (the next '\n', or EOF). */
private fun lineEndOf(text: CharSequence, lineStart: Int): Int {
    var i = lineStart
    while (i < text.length && text[i] != '\n') i++
    return i
}

/** Whether the line beginning at [lineStart] holds only whitespace up to its end ('\n' or EOF). */
private fun isBlankLine(text: CharSequence, lineStart: Int): Boolean {
    var i = lineStart
    while (i < text.length && text[i] != '\n') {
        if (!text[i].isWhitespace()) return false
        i++
    }
    return true
}

// ---- word boundaries (caret navigation / word delete / double-tap selection) ----

private fun isWordChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == '$'

/** Offset of the previous word boundary left of [pos]: skip whitespace, then one homogeneous run. */
fun wordBoundaryLeft(text: CharSequence, pos: Int): Int {
    var i = pos.coerceIn(0, text.length)
    while (i > 0 && text[i - 1] != '\n' && text[i - 1].isWhitespace()) i--
    if (i > 0 && text[i - 1] == '\n') return i - 1
    if (i == 0) return 0
    val word = isWordChar(text[i - 1])
    while (i > 0 && text[i - 1] != '\n' && !text[i - 1].isWhitespace() && isWordChar(text[i - 1]) == word) i--
    return i
}

/** Offset of the next word boundary right of [pos]. */
fun wordBoundaryRight(text: CharSequence, pos: Int): Int {
    var i = pos.coerceIn(0, text.length)
    if (i < text.length && text[i] == '\n') return i + 1
    while (i < text.length && text[i] != '\n' && text[i].isWhitespace()) i++
    if (i >= text.length) return text.length
    if (text[i] == '\n') return i
    val word = isWordChar(text[i])
    while (i < text.length && text[i] != '\n' && !text[i].isWhitespace() && isWordChar(text[i]) == word) i++
    return i
}

/** The identifier-ish run containing [pos] (used by double-tap / long-press selection). */
fun wordRangeAt(text: CharSequence, pos: Int): IntRange {
    if (text.isEmpty()) return IntRange.EMPTY
    var p = pos.coerceIn(0, text.length)
    if (p == text.length || (!isWordChar(text[p]) && p > 0 && isWordChar(text[p - 1]))) p--
    if (p < 0 || p >= text.length) return IntRange.EMPTY
    if (!isWordChar(text[p])) return p..p // a single symbol char
    var s = p
    while (s > 0 && isWordChar(text[s - 1])) s--
    var e = p + 1
    while (e < text.length && isWordChar(text[e])) e++
    return s until e
}
