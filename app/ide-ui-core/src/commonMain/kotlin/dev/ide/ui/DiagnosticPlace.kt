package dev.ide.ui

import dev.ide.ui.editor.core.EditorDocument

/**
 * Where a build problem reported at 1-based [line] and [column] is in [doc] as it stands now.
 *
 * The numbers describe the file the compiler read. By the time a problem is tapped the file has often moved on:
 * the error above it was fixed first, a line went in or came out, and every problem below it now points a few
 * lines away from the code it is about. [snippet] is the source line the compiler quoted with the problem (see
 * `BuildDiagnosticUi.detail`). When the reported line no longer reads like it, the nearest line that does is
 * taken, so the jump follows the code and not the old line number. A snippet that matches nothing (the line
 * itself was rewritten, or the detail is a raw tool line, not source) leaves the reported line as it is.
 *
 * The column is kept inside its line. A column past the end, which a tool counting a tab as several columns
 * reports on a tab-indented line, would otherwise carry the caret into the lines below.
 */
fun diagnosticOffset(doc: EditorDocument, line: Int, column: Int, snippet: String? = null): Int {
    val reported = (line - 1).coerceIn(0, doc.lineCount - 1)
    val target = movedLine(doc, reported, snippet) ?: reported
    val text = doc.lineText(target)
    val indent = text.length - text.trimStart().length
    val inLine = when {
        column <= 0 -> indent // no column known: the start of the code, not of its indentation
        // On a line found again under other indentation the old column counts from the wrong margin.
        target != reported -> (column - 1).coerceAtLeast(indent)
        else -> column - 1
    }
    return doc.lineStart(target) + inLine.coerceIn(0, text.length)
}

/** The line nearest [reported] that reads as [snippet], or null when [reported] still does or nothing does. */
private fun movedLine(doc: EditorDocument, reported: Int, snippet: String?): Int? {
    val wanted = snippet?.trim().orEmpty()
    // A line of one or two characters (`}`, `);`) is everywhere: the nearest one says nothing about where the code went.
    if (wanted.length < MIN_SNIPPET || '\n' in wanted) return null
    fun reads(l: Int) = doc.lineLength(l) >= wanted.length && doc.lineText(l).trim() == wanted
    if (reads(reported)) return null
    val last = doc.lineCount - 1
    for (distance in 1..maxOf(reported, last - reported).coerceAtMost(MAX_DRIFT)) {
        // Below first: fixing an earlier error more often adds a line than removes one.
        val below = reported + distance
        if (below <= last && reads(below)) return below
        val above = reported - distance
        if (above >= 0 && reads(above)) return above
    }
    return null
}

private const val MIN_SNIPPET = 3

/** How far a line is looked for. Past this an equal line is more likely other code than the same code moved. */
private const val MAX_DRIFT = 400
