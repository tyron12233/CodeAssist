package dev.ide.ui.editor

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import dev.ide.ui.IdeUiState
import dev.ide.ui.InstallEditorControls
import dev.ide.ui.editorControl
import dev.ide.ui.OpenFile
import dev.ide.ui.StubBackend
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.editor.core.SessionEditorControl
import dev.ide.ui.ext.EditorControlChange
import dev.ide.ui.ext.EditorControls
import dev.ide.ui.theme.CodeAssistTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A plugin's direct handle on an editor (`UiContext.activeEditor()`), over the host's [SessionEditorControl]. */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class EditorHandleTest {

    private fun control(session: EditorSession, readOnly: Boolean = false, open: () -> Boolean = { true }) =
        SessionEditorControl("Main.kt", session, readOnly, open)

    @Test
    fun editsSelectsAndUndoesAGroupAsOneStep() {
        val session = EditorSession("hello world", languageFor("Main.kt"), TextRange(0))
        val editor = control(session)
        val revision = editor.revision

        editor.setSelection(0, 5)
        assertEquals(0, editor.anchorOffset)
        assertEquals(5, editor.caretOffset)

        editor.editGroup {
            editor.replaceText(0, 5, "HELLO")
            editor.replaceText(6, 11, "WORLD")
        }
        assertEquals("HELLO WORLD", editor.text)
        assertTrue(editor.revision > revision, "the revision moves with the text")
        assertTrue(editor.undo())
        assertEquals("hello world", editor.text, "one undo takes back the whole group")
        assertTrue(editor.redo())
        assertEquals("HELLO WORLD", editor.text)
    }

    @Test
    fun listenersHearTextAndSelectionUntilDisposed() {
        val session = EditorSession("abc", languageFor("Main.kt"), TextRange(0))
        val editor = control(session)
        val heard = mutableListOf<EditorControlChange>()
        val registration = editor.addChangeListener { heard += it }

        editor.replaceText(3, 3, "d")
        assertEquals(listOf(EditorControlChange.Text, EditorControlChange.Selection), heard, "an insert moves the caret too")
        heard.clear()
        editor.setSelection(1, 1)
        assertEquals(listOf(EditorControlChange.Selection), heard)
        heard.clear()
        session.commitText("x") // the user typing reaches the listener the same way
        assertTrue(EditorControlChange.Text in heard)

        registration.dispose()
        heard.clear()
        editor.replaceText(0, 0, "z")
        assertTrue(heard.isEmpty(), "a disposed listener hears nothing")
    }

    @Test
    fun aReadOnlyOrClosedEditorRefusesChanges() {
        val readOnly = control(EditorSession("abc", languageFor("Main.kt"), TextRange(0), editable = false), readOnly = true)
        readOnly.replaceText(0, 3, "x")
        assertEquals("abc", readOnly.text)

        var open = true
        val session = EditorSession("abc", languageFor("Main.kt"), TextRange(0))
        val closing = control(session) { open }
        open = false
        assertFalse(closing.isOpen)
        closing.replaceText(0, 3, "x")
        closing.setSelection(1, 2)
        assertEquals("abc", closing.text)
        assertEquals(0, closing.caretOffset)
    }

    /** A main thread of the test's own: a single thread, and an `immediate` that runs in place only on it. */
    private class TestMain(
        /** The posted block has always finished by the time the poster goes on, as on a main thread with nothing to do. */
        private val idle: Boolean = false,
    ) : MainCoroutineDispatcher() {
        @Volatile var thread: Thread? = null
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main").also { thread = it } }
        override val immediate: MainCoroutineDispatcher = object : MainCoroutineDispatcher() {
            override val immediate: MainCoroutineDispatcher get() = this
            override fun isDispatchNeeded(context: CoroutineContext) = Thread.currentThread() !== thread
            override fun dispatch(context: CoroutineContext, block: Runnable) = post(block)
        }
        override fun dispatch(context: CoroutineContext, block: Runnable) = post(block)
        private fun post(block: Runnable) {
            val posted = executor.submit(block)
            if (idle) posted.get()
        }
        fun flush() = executor.submit { }.get()
    }

    @Test
    fun anUndoFromAnotherThreadNeverSaysWhatItDid() {
        val main = TestMain(idle = true)
        main.flush()
        try {
            val session = EditorSession("abc", languageFor("Main.kt"), TextRange(0))
            val editor = SessionEditorControl("Main.kt", session, false, { true }, main)
            editor.replaceText(0, 0, ">")
            assertEquals(false, editor.undo())
            assertEquals("abc", session.doc.text)
            assertEquals(false, editor.redo())
            assertEquals(">abc", session.doc.text)
        } finally {
            main.executor.shutdownNow()
        }
    }

    @Test
    fun aChangeFromAnotherThreadIsPostedToTheMainThread() {
        val main = TestMain()
        main.flush() // starts the thread
        try {
            val session = EditorSession("abc", languageFor("Main.kt"), TextRange(0))
            val editor = SessionEditorControl("Main.kt", session, false, { true }, main)

            val worker = Thread { editor.replaceText(0, 0, ">") }
            worker.start()
            worker.join()
            main.flush()
            assertEquals(">abc", session.doc.text, "posted, and applied on the main thread")

            var undone: Boolean? = null
            val off = Thread { undone = editor.undo() }
            off.start()
            off.join()
            assertEquals(false, undone, "off the main thread an undo cannot say what it did")
            main.flush()
            assertEquals("abc", session.doc.text, "but it still happens")

            var onMain: Boolean? = null
            main.executor.submit { onMain = editor.redo() }.get()
            assertEquals(true, onMain, "on the main thread it runs in place and answers")
        } finally {
            main.executor.shutdownNow()
        }
    }

    @Test
    fun aShownEditorScrollsRunsCommandsAndStopsWhenItLeaves() {
        val text = (1..200).joinToString("\n") { "val line$it = $it" }
        val session = EditorSession(text, languageFor("Main.kt"), TextRange(0))
        val editor = control(session)
        var shown by androidx.compose.runtime.mutableStateOf(true)
        val scene = ImageComposeScene(width = 600, height = 300, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                if (shown) CodeEditor("Main.kt", session, PreviewBackend, Modifier.fillMaxSize())
            }
        }
        try {
            scene.render()
            scene.render(16_000_000L)
            assertEquals(0, session.viewportLines.first)

            editor.scrollToLine(120)
            scene.render(32_000_000L)
            scene.render(48_000_000L)
            assertTrue(session.viewportLines.first in 115..125, "scrolled to the line: ${session.viewportLines}")
            assertEquals(0, editor.caretOffset, "the caret stays where it was")

            assertTrue(editor.runCommand(EditorCommands.TOGGLE_COMMENT), "an editor command runs through the shown view")
            assertTrue(session.doc.text.startsWith("//"), session.doc.text.take(30))

            shown = false
            scene.render(64_000_000L)
            assertFalse(editor.runCommand(EditorCommands.TOGGLE_COMMENT), "a tab not on screen has no view to run it")
        } finally {
            scene.close()
        }
    }

    @Test
    fun theOpenTabsAreFoundAndAClosedOneSaysSoOnce() {
        val state = IdeUiState(StubBackend(), mainDispatcher = Dispatchers.Unconfined, ioDispatcher = Dispatchers.Unconfined)
        val a = OpenFile("/p/A.kt", "A.kt", "class A")
        val b = OpenFile("/p/B.kt", "B.kt", "class B")
        state.openFiles.add(a)
        state.openFiles.add(b)
        state.activeIndex = 0
        val scene = ImageComposeScene(width = 100, height = 100, density = Density(1f)) { InstallEditorControls(state) }
        try {
            scene.render()
            assertNotNull(EditorControls.active(), "the focused tab is reachable")
            val handle = EditorControls.forPath("/p/B.kt")
            assertNotNull(handle)
            assertEquals("class B", handle.text)
            assertNull(EditorControls.forPath("/p/C.kt"))

            val heard = mutableListOf<EditorControlChange>()
            handle.addChangeListener { heard += it }
            state.openFiles.remove(b)
            scene.render(16_000_000L)
            scene.render(32_000_000L)
            assertEquals(listOf(EditorControlChange.Closed), heard)
            assertFalse(handle.isOpen)
            handle.replaceText(0, 0, "x")
            assertEquals("class B", b.session.doc.text, "a closed tab's handle changes nothing")
            assertTrue(b.session.changeListeners.isEmpty(), "and holds no listener on the buffer")
        } finally {
            scene.close()
        }
        assertNull(EditorControls.active(), "the screen leaving takes the provider with it")
    }

    @Test
    fun closingTheProjectQuietsEveryHandle() {
        val state = IdeUiState(StubBackend(), mainDispatcher = Dispatchers.Unconfined, ioDispatcher = Dispatchers.Unconfined)
        val a = OpenFile("/p/A.kt", "A.kt", "class A")
        state.openFiles.add(a)
        val handle = state.editorControl(a)
        val heard = mutableListOf<EditorControlChange>()
        handle.addChangeListener { heard += it }
        state.dispose()
        assertEquals(listOf(EditorControlChange.Closed), heard)
        assertFalse(handle.isOpen)
        handle.replaceText(0, 0, "x")
        assertEquals("class A", a.session.doc.text)
    }

    /** A listener that edits in response to an edit (auto-format, a collaborator's echo) sees a settled buffer. */
    @Test
    fun aListenerMayEditInResponseToTyping() {
        val session = EditorSession("", languageFor("Main.kt"), TextRange(0))
        val editor = control(session)
        editor.addChangeListener { change ->
            // Close every opening brace the user types, once.
            if (change == EditorControlChange.Text && editor.text.endsWith("{")) {
                val at = editor.caretOffset
                editor.replaceText(at, at, "}")
                editor.setSelection(at, at)
            }
        }
        session.commitText("f")
        session.commitText("{")
        assertEquals("f{}", session.doc.text)
        assertEquals(2, session.selection.end, "the caret sits between the braces")
        session.commitText("x")
        assertEquals("f{x}", session.doc.text)
        assertTrue(editor.undo())
    }
}
