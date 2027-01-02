package dev.ide.ui.editor

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.theme.CodeAssistTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A jump to a place in a file (a build error, a definition, a search hit) ends with that place on screen, in the
 * middle of the editor, whatever the tab was showing before.
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class JumpRevealTest {

    private val text = (1..400).joinToString("\n") { "val line$it = $it" }

    private fun session() = EditorSession(text, languageFor("Main.kt"), TextRange(0))

    private fun scene(session: EditorSession, shown: () -> Boolean = { true }) =
        ImageComposeScene(width = 600, height = 300, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                if (shown()) CodeEditor("Main.kt", session, PreviewBackend, Modifier.fillMaxSize())
            }
        }

    private fun ImageComposeScene.frames(from: Long = 0L, count: Int = 6): Long {
        var t = from
        repeat(count) { t += 16_000_000L; render(t) }
        return t
    }

    /** How far [line] sits from the middle of what is shown, in lines. */
    private fun EditorSession.offCentre(line: Int): Int = kotlin.math.abs(line - (viewportLines.first + viewportLines.last) / 2)

    @Test
    fun aJumpInAShownEditorPutsTheLineInTheMiddle() {
        val session = session()
        val scene = scene(session)
        try {
            var t = scene.frames()
            assertEquals(0, session.viewportLines.first)

            session.navigateTo(session.doc.lineStart(200))
            t = scene.frames(t)
            assertTrue(200 in session.viewportLines, "the line is shown: ${session.viewportLines}")
            assertTrue(session.offCentre(200) <= 2, "and in the middle, not on the last row: ${session.viewportLines}")

            // Back up the file: the same, from the other side.
            session.navigateTo(session.doc.lineStart(60))
            scene.frames(t)
            assertTrue(session.offCentre(60) <= 2, "a jump upwards is centred too: ${session.viewportLines}")
        } finally {
            scene.close()
        }
    }

    @Test
    fun aJumpIntoATabThatWasScrolledElsewhereShowsTheLine() {
        // The tab was left scrolled to line 300 and is not on screen; the jump brings it forward.
        val session = session().apply { viewportTopLine = 300 }
        var shown by mutableStateOf(false)
        val scene = scene(session) { shown }
        try {
            var t = scene.frames()
            session.navigateTo(session.doc.lineStart(20))
            shown = true
            t = scene.frames(t)
            assertTrue(20 in session.viewportLines, "the jump wins over the tab's saved scroll: ${session.viewportLines}")
            assertTrue(session.offCentre(20) <= 2, "in the middle: ${session.viewportLines}")
        } finally {
            scene.close()
        }
    }

    @Test
    fun aTabThatIsOnlyShownAgainKeepsItsScroll() {
        // No jump: the saved scroll is what comes back, as before.
        val session = session().apply { viewportTopLine = 300 }
        val scene = scene(session)
        try {
            scene.frames()
            assertTrue(session.viewportLines.first in 298..302, "the saved scroll is restored: ${session.viewportLines}")
        } finally {
            scene.close()
        }
    }

    @Test
    fun aJumpToALineAlreadyWellInViewDoesNotMoveTheCode() {
        val session = session()
        val scene = scene(session)
        try {
            var t = scene.frames()
            val before = session.viewportLines
            session.navigateTo(session.doc.lineStart(before.first + 3))
            scene.frames(t)
            assertEquals(before, session.viewportLines, "nothing scrolls for a line that is already in view")
        } finally {
            scene.close()
        }
    }

    @Test
    fun movingTheCaretByHandStillOnlyNudgesTheView() {
        // Typing and arrow keys keep the old behaviour: the caret is brought just into view, the code does not leap.
        val session = session()
        val scene = scene(session)
        try {
            var t = scene.frames()
            val last = session.viewportLines.last
            session.setCaret(session.doc.lineStart(last + 2))
            scene.frames(t)
            assertTrue(last + 2 in session.viewportLines, "the caret is in view: ${session.viewportLines}")
            assertTrue(session.viewportLines.first <= 6, "by a small scroll: ${session.viewportLines}")
        } finally {
            scene.close()
        }
    }
}
