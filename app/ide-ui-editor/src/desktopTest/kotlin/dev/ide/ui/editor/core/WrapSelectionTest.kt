package dev.ide.ui.editor.core

import androidx.compose.ui.text.TextRange
import dev.ide.ui.editor.CodeLanguage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A bracket or quote typed over a selection wraps it, by key and by soft keyboard; everything else replaces it. */
class WrapSelectionTest {

    private fun session(text: String, start: Int, end: Int) =
        EditorSession(text, CodeLanguage.Kotlin, TextRange(start, end))

    @Test
    fun eachPairWrapsTheSelectionAndKeepsItSelected() {
        val pairs = mapOf('(' to "(name)", '[' to "[name]", '{' to "{name}", '<' to "<name>", '"' to "\"name\"", '\'' to "'name'", '`' to "`name`")
        for ((typed, expected) in pairs) {
            val s = session("a name b", 2, 6)
            s.commitText(typed.toString())
            assertEquals("a $expected b", s.doc.text)
            assertEquals(TextRange(3, 7), s.selection)
        }
    }

    @Test
    fun aBackwardSelectionStaysBackward() {
        val s = session("a name b", 6, 2)
        s.commitText("(")
        assertEquals(TextRange(7, 3), s.selection)
    }

    @Test
    fun pairsNestAndUndoInOneStepEach() {
        val s = session("name", 0, 4)
        s.commitText("\"")
        s.commitText("(")
        assertEquals("\"(name)\"", s.doc.text)
        s.undo()
        assertEquals("\"name\"", s.doc.text)
        s.undo()
        assertEquals("name", s.doc.text)
        assertEquals(TextRange(0, 4), s.selection)
    }

    @Test
    fun aPairOfTheSameFamilyIsTraded() {
        assertEquals("[a]", wrapSelection("(a)", '['))
        assertEquals("'a'", wrapSelection("\"a\"", '\''))
        assertEquals("\"a\"", wrapSelection("\"a\"", '"'))
        assertEquals("((a))", wrapSelection("(a)", '('))
        assertEquals("\"(a)\"", wrapSelection("(a)", '"'))
        assertEquals("[(a) + (b)]", wrapSelection("(a) + (b)", '['))
    }

    @Test
    fun whatOpensNoPairReplaces() {
        assertNull(wrapSelection("name", ')'))
        assertNull(wrapSelection("name", 'x'))
        assertNull(wrapSelection(">=", '<'))
        assertNull(wrapSelection("\"", '\''))
        val s = session("a >= b", 2, 4)
        s.commitText("<")
        assertEquals("a < b", s.doc.text)
        assertEquals(TextRange(3), s.selection)
    }

    @Test
    fun theSoftKeyboardWrapsToo() {
        val s = session("a name b", 2, 6)
        s.imeCommitText("(", 1)
        assertEquals("a (name) b", s.doc.text)
        assertEquals(TextRange(3, 7), s.selection)
        s.imeCommitText("x", 1)
        assertEquals("a (x) b", s.doc.text)
    }

    @Test
    fun theSoftKeyboardsAutomaticSpaceDoesNotReplaceTheSelection() {
        val split = session("a name b", 2, 6)
        split.beginBatch()
        split.imeCommitText("\"", 1)
        split.imeCommitText(" ", 1)
        split.endBatch()
        assertEquals("a \"name\" b", split.doc.text)
        assertEquals(TextRange(3, 7), split.selection)

        val bundled = session("a name b", 2, 6)
        bundled.imeCommitText("( ", 1)
        assertEquals("a (name) b", bundled.doc.text)
    }

    @Test
    fun aPastedBracketReplaces() {
        val s = session("a name b", 2, 6)
        s.paste("(")
        assertEquals("a ( b", s.doc.text)
    }

    @Test
    fun aPlaceholderIsTypedOverUntilTheSelectionMoves() {
        val s = session("f(value)", 2, 7)
        s.markSelectionAsPlaceholder()
        s.replaceRange(0, 0, "x.", TextRange(4, 9)) // an edit elsewhere
        s.commitText("\"")
        assertEquals("x.f(\")", s.doc.text)

        val moved = session("f(value)", 2, 7)
        moved.markSelectionAsPlaceholder()
        moved.setCaret(0)
        moved.setSelectionRange(2, 7)
        moved.commitText("\"")
        assertEquals("f(\"value\")", moved.doc.text)
    }

    @Test
    fun aReadOnlyBufferKeepsItsText() {
        val s = EditorSession("name", CodeLanguage.Kotlin, TextRange(0, 4), editable = false)
        s.commitText("(")
        assertEquals("name", s.doc.text)
    }
}
