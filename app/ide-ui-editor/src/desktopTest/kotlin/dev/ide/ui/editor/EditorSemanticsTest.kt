package dev.ide.ui.editor

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import dev.ide.ui.editor.core.EditorSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class EditorSemanticsTest {
    private val code = "fun main() {\n    println(1)\n}\n"

    private val editorNode = SemanticsMatcher("has the editor's text") {
        it.config.getOrNull(SemanticsProperties.EditableText) != null || it.config.getOrNull(SemanticsProperties.Text) != null
    }

    @Test
    fun aScreenReaderReadsTheCodeAndMovesTheCaret() = runComposeUiTest {
        val session = EditorSession(code, CodeLanguage.Kotlin, TextRange(0))
        var activated = 0
        setContent {
            Box(Modifier.size(200.dp).focusable().editorSemantics(session, enabled = true) { activated++ })
        }
        val node = onNode(editorNode)
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(code)))
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(0)))

        // The reader moves the caret to the start of the second line.
        node.performTextInputSelection(TextRange(13))
        assertEquals(TextRange(13), session.selection)

        // Typing in the editor reaches the reader.
        runOnIdle { session.commitText("x") }
        waitForIdle()
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(session.doc.text)))
        node.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange(14)))

        node.performSemanticsAction(SemanticsActions.OnClick) // what a reader's double-tap sends
        assertEquals(1, activated, "double-tap with the reader activates the editor")
        // No whole-buffer replacement: the reader can't swap the text out from under undo.
        assertNull(node.fetchSemanticsNode().config.getOrNull(SemanticsActions.SetText))
    }

    @Test
    fun aReadOnlyViewIsTextNotAnEditBox() = runComposeUiTest {
        val session = EditorSession(code, CodeLanguage.Kotlin, TextRange(0), editable = false)
        setContent { Box(Modifier.size(200.dp).focusable().editorSemantics(session, enabled = true) {}) }
        val config = onNode(editorNode).fetchSemanticsNode().config
        assertNull(config.getOrNull(SemanticsProperties.EditableText))
        assertEquals(code, config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text })
    }

    @Test
    fun withoutAScreenReaderTheEditorDescribesNothing() = runComposeUiTest {
        val session = EditorSession(code, CodeLanguage.Kotlin, TextRange(0))
        setContent { Box(Modifier.size(200.dp).focusable().editorSemantics(session, enabled = false) {}) }
        assertTrue(onAllNodes(editorNode).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty())
    }
}
