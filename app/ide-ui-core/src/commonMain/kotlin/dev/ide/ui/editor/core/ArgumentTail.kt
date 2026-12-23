package dev.ide.ui.editor.core

import dev.ide.ui.backend.UiArgumentTail

/** Replace the text from the end of an argument up to [end] with [text]; the caret goes after it. */
class ArgumentTailEdit(val end: Int, val text: String)

/**
 * What moving on from a finished call argument ending at [from] does to [text]: type the `, ` or `)` the call
 * needs next, or step over the one already there (past whitespace and comments, and past a trailing comma before
 * a `)`), as IntelliJ's smart completion does. Null when the call already goes on in a way that doesn't match.
 */
fun argumentTailEdit(text: CharSequence, from: Int, tail: UiArgumentTail): ArgumentTailEdit? {
    fun charAt(i: Int): Char? = if (i in 0 until text.length) text[i] else null
    fun keep(end: Int) = ArgumentTailEdit(end, text.subSequence(from, end).toString())
    val next = skipBlanksAndComments(text, from)
    return when (tail) {
        UiArgumentTail.Comma -> when {
            charAt(next) != ',' -> ArgumentTailEdit(from, ", ")
            charAt(next + 1) == ' ' -> keep(next + 2)
            // The next argument is on a line of its own: go to it rather than leave a space at the line's end.
            (charAt(next + 1) == '\n' || charAt(next + 1) == '\r') && charAt(skipBlanks(text, next + 1)) != ')' ->
                keep(skipBlanks(text, next + 1))
            else -> ArgumentTailEdit(next + 1, text.subSequence(from, next + 1).toString() + " ")
        }
        UiArgumentTail.CloseParen -> when (charAt(next)) {
            ')' -> keep(next + 1)
            ',' -> skipBlanksAndComments(text, next + 1).let { if (charAt(it) == ')') keep(it + 1) else null }
            else -> ArgumentTailEdit(from, ")")
        }
    }
}

private fun skipBlanks(text: CharSequence, from: Int): Int {
    var i = from
    while (i < text.length && text[i].isWhitespace()) i++
    return i
}

private fun skipBlanksAndComments(text: CharSequence, from: Int): Int {
    var i = from
    while (i < text.length) {
        when {
            text[i].isWhitespace() -> i++
            text[i] == '/' && i + 1 < text.length && text[i + 1] == '/' -> while (i < text.length && text[i] != '\n') i++
            text[i] == '/' && i + 1 < text.length && text[i + 1] == '*' -> {
                i += 2
                while (i < text.length && !(text[i] == '*' && i + 1 < text.length && text[i + 1] == '/')) i++
                i = minOf(i + 2, text.length)
            }
            else -> return i
        }
    }
    return i
}
