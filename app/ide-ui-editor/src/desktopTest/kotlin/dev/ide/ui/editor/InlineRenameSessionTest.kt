package dev.ide.ui.editor

import androidx.compose.ui.text.TextRange
import dev.ide.ui.editor.core.EditorSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The in-place rename session over a real [EditorSession]: the edited name is mirrored into every other
 * occurrence, the caret stays in the edited name, the old name can be put back after any number of edits, and
 * typing outside every occurrence reads as the user moving on.
 */
class InlineRenameSessionTest {

    private val code = "fun greet() {}\nfun main() {\n    greet()\n    val g = ::greet\n}\n"

    private fun occurrences(text: String, name: String): List<IntRange> =
        Regex("""\b${Regex.escape(name)}\b""").findAll(text).map { it.range }.toList()

    /** A session with the caret on the declaration's name, wired the way the editor wires it. */
    private fun start(): Pair<EditorSession, InlineRenameSession> {
        val caret = code.indexOf("greet") + 2
        val editor = EditorSession(code, CodeLanguage.Kotlin, TextRange(caret))
        val session = assertNotNull(
            InlineRenameSession.startOrNull(editor, occurrences(code, "greet"), caret, code, "greet", "function"),
        )
        editor.onSnippetEdit = { span -> session.onEdit(span) }
        session.selectPrimary()
        return editor to session
    }

    private fun occurrenceSession(text: String, selection: TextRange, all: Boolean): Pair<EditorSession, InlineRenameSession> {
        val editor = EditorSession(text, CodeLanguage.Kotlin, selection)
        val session = assertNotNull(InlineRenameSession.occurrencesOrNull(editor, text, all))
        editor.onSnippetEdit = { span -> session.onEdit(span) }
        session.selectPrimary()
        return editor to session
    }

    @Test
    fun everyOccurrenceOfTheWordAtTheCaretIsEditedTogether() {
        val text = "val total = 1\nprintln(total)\nval subtotal = total"
        val (editor, session) = occurrenceSession(text, TextRange(text.indexOf("total") + 1), all = true)
        assertEquals(3, session.count) // `subtotal` is another word
        editor.commitText("sum")
        session.mirror()
        assertEquals("val sum = 1\nprintln(sum)\nval subtotal = sum", editor.doc.text)
        session.restore()
        assertEquals(text, editor.doc.text)
    }

    @Test
    fun aBracketTypedOverOccurrencesWrapsEachButReplacesARenamedSymbol() {
        val (editor, session) = occurrenceSession("a.x = b.x", TextRange(2, 3), all = true)
        editor.commitText("(")
        session.mirror()
        assertEquals("a.(x) = b.(x)", editor.doc.text)

        val (renamed, _) = start()
        renamed.commitText("`")
        assertTrue(renamed.doc.text.startsWith("fun `() {}"), renamed.doc.text)
    }

    @Test
    fun addNextTakesInTheFollowingOccurrence() {
        val text = "a.x = b.x + c.x"
        val first = text.indexOf("x")
        val (editor, session) = occurrenceSession(text, TextRange(first, first + 1), all = false)
        assertEquals(2, session.count)
        assertTrue(session.addNextOccurrence())
        assertEquals(3, session.count)
        assertFalse(session.addNextOccurrence())
        editor.commitText("yy")
        session.mirror()
        assertEquals("a.yy = b.yy + c.yy", editor.doc.text)
    }

    @Test
    fun textThatOccursOnceStartsNothing() {
        val editor = EditorSession("val only = 1", CodeLanguage.Kotlin, TextRange(5))
        assertNull(InlineRenameSession.occurrencesOrNull(editor, "val only = 1", all = true))
    }

    private fun columnSession(text: String, selection: TextRange, delta: Int = 1): Pair<EditorSession, InlineRenameSession> {
        val editor = EditorSession(text, CodeLanguage.Kotlin, selection)
        val session = assertNotNull(InlineRenameSession.columnOrNull(editor, text, delta))
        editor.onSnippetEdit = { span -> session.onEdit(span) }
        session.selectPrimary()
        return editor to session
    }

    @Test
    fun aMultiLineSelectionIsEditedAsABlock() {
        val text = "val aa = 1\nval bb = 2\nval cc = 3"
        // From `aa` on the first line to the end of `cc` on the last: columns 4..6 on each line.
        val (editor, session) = columnSession(text, TextRange(4, text.lastIndexOf("cc") + 2))
        assertEquals(3, session.count)
        editor.commitText("x")
        session.mirror()
        assertEquals("val x = 1\nval x = 2\nval x = 3", editor.doc.text)
        session.restore()
        assertEquals(text, editor.doc.text)
    }

    @Test
    fun aCaretIsClonedDownTheLinesAndTypesOnEach() {
        val text = "a = 1\nb = 2\nc = 3"
        val (editor, session) = columnSession(text, TextRange(1))
        assertEquals(2, session.count)
        assertTrue(session.addColumnLine(1))
        assertEquals(3, session.count)
        editor.commitText("x")
        session.mirror()
        assertEquals("ax = 1\nbx = 2\ncx = 3", editor.doc.text)
    }

    @Test
    fun aColumnPassesOverLinesTooShortToReachIt() {
        val text = "long line\n\nlong line"
        val (editor, session) = columnSession(text, TextRange(5))
        editor.commitText("_")
        session.mirror()
        assertEquals("long _line\n\nlong _line", editor.doc.text)
    }

    @Test
    fun typingTheNameRenamesEveryOccurrence() {
        val (editor, session) = start()
        editor.commitText("welcome") // replaces the selected name, as typing over a selection does
        session.mirror()
        assertEquals("welcome", session.currentName())
        assertEquals(code.replace("greet", "welcome"), editor.doc.text)
        assertFalse(session.strayEdit)
        assertEquals(code, session.originalText, "the text the project-wide rename resolves from is unchanged")
    }

    @Test
    fun theCaretStaysInTheEditedName() {
        val (editor, session) = start()
        editor.commitText("hi")
        session.mirror()
        val declStart = editor.doc.text.indexOf("hi")
        assertEquals(TextRange(declStart + 2), editor.selection, "the caret follows the typed text, not the copies")
    }

    @Test
    fun restorePutsTheOldNameBackAfterSeveralEdits() {
        val (editor, session) = start()
        editor.commitText("abc")
        session.mirror()
        editor.commitText("d")
        session.mirror()
        assertEquals("abcd", session.currentName())
        session.restore()
        assertEquals(code, editor.doc.text)
    }

    @Test
    fun anEditOutsideEveryOccurrenceIsAStrayEdit() {
        val (editor, session) = start()
        val end = editor.doc.length
        editor.replaceRange(end, end, "// later\n", TextRange(end + 9))
        assertTrue(session.strayEdit)
    }

    @Test
    fun typingAgainstAnotherOccurrenceIsAStrayEditNotPartOfIt() {
        val (editor, session) = start()
        val second = editor.doc.text.indexOf("greet()", editor.doc.text.indexOf("main"))
        editor.replaceRange(second, second, "x", TextRange(second + 1))
        assertTrue(session.strayEdit, "only the edited name is the user's to type in")
    }

    @Test
    fun noSessionWithoutAnOccurrenceAtTheCaretOrWithAMismatchedSpelling() {
        val editor = EditorSession(code, CodeLanguage.Kotlin, TextRange(0))
        assertNull(InlineRenameSession.startOrNull(editor, occurrences(code, "greet"), 0, code, "greet", "function"))
        val caret = code.indexOf("greet")
        val wrong = listOf(caret until caret + 5, code.indexOf("main") until code.indexOf("main") + 4)
        assertNull(InlineRenameSession.startOrNull(editor, wrong, caret, code, "greet", "function"))
    }

    @Test
    fun identifiersAreCheckedBeforeTheProjectWideRename() {
        assertTrue(isRenameableIdentifier("welcome_2"))
        assertTrue(isRenameableIdentifier("\$x"))
        assertFalse(isRenameableIdentifier("2fast"))
        assertFalse(isRenameableIdentifier("a b"))
        assertFalse(isRenameableIdentifier("a("))
    }
}
