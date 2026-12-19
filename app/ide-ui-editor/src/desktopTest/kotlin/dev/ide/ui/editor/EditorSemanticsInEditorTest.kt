package dev.ide.ui.editor

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextRange
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.theme.CodeAssistTheme
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
/** The whole editor, not just the modifier: its input chain and overlays leave the description in the tree. */
class EditorSemanticsInEditorTest {
    @Test
    fun theRealEditorExposesItsText() = runComposeUiTest {
        val text = "fun main() {\n    println(1)\n}\n"
        val session = EditorSession(text, languageFor("Main.kt"), TextRange(0))
        setContent {
            CompositionLocalProvider(LocalDescribeEditor provides true) {
                CodeAssistTheme(dark = true) { CodeEditor("Main.kt", session, PreviewBackend, Modifier.fillMaxSize()) }
            }
        }
        waitForIdle()
        val nodes = onAllNodes(SemanticsMatcher("editable") { it.config.getOrNull(SemanticsProperties.EditableText) != null })
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
        assertTrue(nodes.isNotEmpty(), "the editor's text reaches the semantics tree")
    }
}
