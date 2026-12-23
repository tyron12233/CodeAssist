package dev.ide.ui.editor

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import dev.ide.ui.backend.EditorService
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiArgumentTail
import dev.ide.ui.backend.UiCaret
import dev.ide.ui.backend.UiCompletionItem
import dev.ide.ui.backend.UiCompletionKind
import dev.ide.ui.backend.UiCompletionResult
import dev.ide.ui.backend.UiTextEdit
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.theme.CodeAssistTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Tab and Enter on an open completion list, and Tab out of the call completion inserted, in a real editor. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class CompletionTabTest {

    private class Offering(val item: UiCompletionItem) : IdeBackend by PreviewBackend {
        override val editor: EditorService = object : EditorService by PreviewBackend {
            override suspend fun complete(path: String, text: String, offset: Int): UiCompletionResult {
                var start = offset
                while (start > 0 && text[start - 1].isLetterOrDigit()) start--
                return UiCompletionResult(listOf(item), start, offset)
            }
        }
    }

    private fun value(tail: UiArgumentTail?, edits: List<UiTextEdit> = emptyList()) =
        UiCompletionItem("count", "count", "Int", null, null, UiCompletionKind.Variable, 0, edits, argumentTail = tail)

    private fun call(edits: List<UiTextEdit> = emptyList()) =
        UiCompletionItem("cost", "cost()", "Int", null, null, UiCompletionKind.Method, 0, edits, caret = UiCaret(5))

    private inner class Editor(before: String, after: String, item: UiCompletionItem, enterAccepts: Boolean = true) {
        val session = EditorSession(before + after, languageFor("Main.kt"), TextRange(before.length))
        private var t = 0L
        val scene = ImageComposeScene(width = 1000, height = 500, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                CodeEditor("Main.kt", session, Offering(item), Modifier.fillMaxSize(), completionEnterAccepts = enterAccepts)
            }
        }

        fun pump(ms: Long) {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) { Thread.sleep(16); t += 16_000_000L; scene.render(t) }
        }

        fun type(text: String) { text.forEach { session.commitText(it.toString()) }; pump(700) }

        fun press(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, 0))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, 0))
            pump(60)
        }

        fun marked(): String = session.doc.text.let { it.substring(0, session.selection.start) + "|" + it.substring(session.selection.end) }
    }

    private fun editor(
        before: String, after: String, item: UiCompletionItem, enterAccepts: Boolean = true, block: Editor.() -> Unit,
    ) {
        val e = Editor(before, after, item, enterAccepts)
        try {
            e.pump(150)
            val at = Offset(600f, 400f)
            e.scene.sendPointerEvent(PointerEventType.Press, at, type = PointerType.Mouse, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            e.scene.sendPointerEvent(PointerEventType.Release, at, type = PointerType.Mouse, buttons = PointerButtons(), button = PointerButton.Primary)
            e.pump(50)
            e.session.setCaret(before.length)
            e.block()
        } finally {
            e.scene.close()
        }
    }

    @Test
    fun tabMovesOnToTheNextArgumentAndEnterStays() {
        editor("f(", ")", value(UiArgumentTail.Comma)) {
            type("co"); press(Key.Tab)
            assertEquals("f(count, |)", marked())
            session.undo()
            assertEquals("f(co)", session.doc.text, "one undo takes the item and its comma back")
        }
        editor("f(", ")", value(UiArgumentTail.Comma)) {
            type("co"); press(Key.Enter)
            assertEquals("f(count|)", marked())
        }
    }

    @Test
    fun tabAfterTheLastArgumentLeavesTheCall() {
        editor("f", "", value(UiArgumentTail.CloseParen)) {
            type("(co"); press(Key.Tab)
            assertEquals("f(count)|", marked())
        }
    }

    @Test
    fun aFullyTypedNameMovesOnWithoutAnExtraSpace() {
        editor("f(", ")", value(UiArgumentTail.CloseParen)) {
            type("count"); press(Key.Tab)
            assertEquals("f(count)|", marked())
        }
    }

    @Test
    fun anItemThatFinishesNoArgumentIsPlainlyAccepted() {
        editor("f(", ")", value(null)) {
            type("co"); press(Key.Tab)
            assertEquals("f(count|)", marked())
        }
    }

    @Test
    fun whereEnterDoesNotAcceptTabOnlyAccepts() {
        editor("f(", ")", value(UiArgumentTail.Comma), enterAccepts = false) {
            type("co"); press(Key.Tab)
            assertEquals("f(count|)", marked())
        }
    }

    @Test
    fun theTouchBarsTabMovesOnToo() {
        editor("f(", ")", value(UiArgumentTail.Comma)) {
            type("co")
            assertEquals(true, session.acceptCompletionIfShowing?.invoke())
            assertEquals("f(count, |)", marked())
        }
    }

    @Test
    fun tabStepsOutOfACompletedCallAndTheCallAroundIt() {
        val import = UiTextEdit(0, 0, "import a.cost\n")
        editor("\nf", "", call(listOf(import))) {
            type("(co"); press(Key.Enter)
            assertEquals("import a.cost\n\nf(cost(|))", marked())
            type("1"); press(Key.Escape) // once the list has opened
            press(Key.Tab)
            assertEquals("import a.cost\n\nf(cost(1)|)", marked())
            press(Key.Tab)
            assertEquals("import a.cost\n\nf(cost(1))|", marked(), "the import didn't make the outer call forgotten")
        }
    }
}
