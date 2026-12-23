package dev.ide.ui.editor.core

import dev.ide.ui.backend.UiArgumentTail
import dev.ide.ui.backend.UiArgumentTail.CloseParen
import dev.ide.ui.backend.UiArgumentTail.Comma
import kotlin.test.Test
import kotlin.test.assertEquals

class ArgumentTailTest {

    /** [marked] with the argument ending at `|`, moved on from: the text with the caret as `|`; null = no edit. */
    private fun moved(marked: String, tail: UiArgumentTail): String? {
        val from = marked.indexOf('|')
        val text = marked.removeRange(from, from + 1)
        val edit = argumentTailEdit(text, from, tail) ?: return null
        return text.substring(0, from) + edit.text + "|" + text.substring(edit.end)
    }

    @Test
    fun typesWhatIsMissing() {
        assertEquals("f(a, |)", moved("f(a|)", Comma))
        assertEquals("f(a, |", moved("f(a|", Comma))
        assertEquals("f(a)|", moved("f(a|", CloseParen))
        assertEquals("f(a)|\ng()", moved("f(a|\ng()", CloseParen))
    }

    @Test
    fun stepsOverWhatIsThere() {
        assertEquals("f(a, |b)", moved("f(a|, b)", Comma))
        assertEquals("f(a, |b)", moved("f(a|,b)", Comma))
        assertEquals("f(a , |b)", moved("f(a| , b)", Comma))
        assertEquals("f(\n  a,\n  |b\n)", moved("f(\n  a|,\n  b\n)", Comma))
        assertEquals("f(\n  a, |\n)", moved("f(\n  a|,\n)", Comma), "a trailing comma has no next argument to go to")
        assertEquals("f(a)|", moved("f(a|)", CloseParen))
        assertEquals("f(\n  a\n)|", moved("f(\n  a|\n)", CloseParen))
        assertEquals("f(\n  a,\n)|", moved("f(\n  a|,\n)", CloseParen))
        assertEquals("f(a /* ) */ )|", moved("f(a| /* ) */ )", CloseParen))
        assertEquals("f(a // )\n)|", moved("f(a| // )\n)", CloseParen))
    }

    @Test
    fun leavesACallThatGoesOnAlone() {
        assertEquals(null, moved("f(a|, b)", CloseParen))
    }
}
