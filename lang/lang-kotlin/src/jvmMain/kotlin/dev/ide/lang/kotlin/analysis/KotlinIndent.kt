package dev.ide.lang.kotlin.analysis

import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtStringTemplateExpression
import dev.ide.kotlin.syntax.psi.collectDescendantsOfType
import dev.ide.lang.incremental.DocumentEdit

/** The leading whitespace of the line containing [offset]. */
internal fun lineIndentAt(text: CharSequence, offset: Int): String {
    val start = lineStartAt(text, offset)
    var end = start
    while (end < text.length && (text[end] == ' ' || text[end] == '\t')) end++
    return text.subSequence(start, end).toString()
}

internal fun lineStartAt(text: CharSequence, offset: Int): Int {
    var start = offset.coerceIn(0, text.length)
    while (start > 0 && text[start - 1] != '\n') start--
    return start
}

/** One indentation level in code indented like [indent]. */
internal fun indentStep(indent: String): String = if ('\t' in indent) "\t" else "    "

/**
 * The edits that take the lines of `[start, end)` from the indent [from] to the indent [to], the first line
 * excluded, since what precedes it is not in the range. Blank lines stay blank, a line indented less than [from]
 * stays where it is, and so does one that begins inside a string of [within], whose whitespace is content.
 */
internal fun reindentEdits(
    text: CharSequence,
    start: Int,
    end: Int,
    from: String,
    to: String,
    within: KtElement,
): List<DocumentEdit> {
    if (from == to) return emptyList()
    val strings = within.collectDescendantsOfType<KtStringTemplateExpression>()
        .map { it.textRange.startOffset to it.textRange.endOffset }
        .filter { (s, e) -> text.subSequence(s, e).contains('\n') }
    val edits = ArrayList<DocumentEdit>()
    for (i in start until end) {
        if (text[i] != '\n') continue
        val line = i + 1
        if (strings.any { (s, e) -> line > s && line < e }) continue
        var code = line
        while (code < end && (text[code] == ' ' || text[code] == '\t')) code++
        if (code >= end || text[code] == '\n' || text[code] == '\r') continue
        if (!text.subSequence(line, code).startsWith(from)) continue
        edits += DocumentEdit(line, from.length, to)
    }
    return edits
}

/** The text of `[start, end)` after [edits], which are in document offsets, lie inside the range and do not overlap. */
internal fun editedText(text: CharSequence, start: Int, end: Int, edits: List<DocumentEdit>): String = buildString {
    var at = start
    for (e in edits.sortedBy { it.offset }) {
        append(text, at, e.offset)
        append(e.newText)
        at = e.offset + e.oldLength
    }
    append(text, at, end)
}
