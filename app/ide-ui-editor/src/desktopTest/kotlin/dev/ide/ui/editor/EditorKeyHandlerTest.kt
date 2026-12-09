package dev.ide.ui.editor

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.ext.EditorKeyCaret
import dev.ide.ui.ext.EditorKeyHandlerContribution
import dev.ide.ui.ext.EditorKeyHandlerRegistry
import dev.ide.ui.ext.EditorKeyHost
import dev.ide.ui.ext.EditorKeyInput
import dev.ide.ui.ext.Registration
import dev.ide.ui.theme.CodeAssistTheme
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A plugin's key handler in a real editor, fed real key events: what a Vim plugin is built on. The handler here
 * is a tiny modal editor (Normal: `l` right, `x` delete, `dd` delete line, `u` undo, `i` insert; Insert: Escape
 * back to Normal, everything else types).
 */
@OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
class EditorKeyHandlerTest {

    private val registrations = mutableListOf<Registration>()

    @AfterTest
    fun cleanUp() {
        registrations.forEach { it.dispose() }
        EditorKeyHandlerRegistry.retired.clear()
    }

    private class MiniVim {
        var insert by mutableStateOf(false)
        var pendingD = false

        fun onKey(key: EditorKeyInput, editor: EditorKeyHost): Boolean {
            if (insert) {
                if (key.key == "Escape") { insert = false; return true }
                return false
            }
            val text = editor.text
            val at = editor.caretOffset
            when (key.text) {
                "l" -> editor.setSelection(at + 1, at + 1)
                "i" -> insert = true
                "x" -> if (at < text.length) editor.replaceText(at, at + 1, "")
                "u" -> editor.undo()
                "d" -> if (!pendingD) pendingD = true else {
                    pendingD = false
                    val start = text.lastIndexOf('\n', at - 1) + 1
                    val end = text.indexOf('\n', at).let { if (it < 0) text.length else it + 1 }
                    editor.editGroup {
                        editor.replaceText(start, end, "")
                        editor.setSelection(start, start)
                    }
                }
            }
            return true // Normal mode types nothing
        }
    }

    private fun press(scene: ImageComposeScene, key: Key, char: Char? = null, frame: Long) {
        scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, char?.code ?: 0))
        scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, char?.code ?: 0))
        scene.render(frame)
    }

    private fun focusedEditor(session: EditorSession, path: String = "Main.kt"): ImageComposeScene {
        val scene = ImageComposeScene(width = 600, height = 300, density = Density(2f)) {
            CodeAssistTheme(dark = true) { CodeEditor(path, session, PreviewBackend, Modifier.fillMaxSize()) }
        }
        scene.render()
        val at = Offset(300f, 20f)
        scene.sendPointerEvent(PointerEventType.Press, at, type = PointerType.Mouse, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
        scene.sendPointerEvent(PointerEventType.Release, at, type = PointerType.Mouse, buttons = PointerButtons(), button = PointerButton.Primary)
        scene.render(16_000_000L)
        return scene
    }

    @Test
    fun aModalHandlerMovesEditsAndLetsInsertModeType() {
        val session = EditorSession("abc\ndef\n", languageFor("Main.kt"), TextRange(0))
        val vim = MiniVim()
        registrations += EditorKeyHandlerRegistry.register(
            EditorKeyHandlerContribution(
                id = "test.vim",
                caretShape = { if (vim.insert) null else EditorKeyCaret.Block },
                onKey = vim::onKey,
            ),
        )
        val scene = focusedEditor(session)
        try {
            session.setCaret(0)
            var frame = 32_000_000L
            fun key(k: Key, c: Char? = null) { press(scene, k, c, frame); frame += 16_000_000L }

            key(Key.L, 'l')
            assertEquals(1, session.selection.end, "l moves the caret right")
            assertEquals("abc\ndef\n", session.doc.text, "and types nothing")

            key(Key.X, 'x')
            assertEquals("ac\ndef\n", session.doc.text, "x deletes the character under the caret")

            key(Key.U, 'u')
            assertEquals("abc\ndef\n", session.doc.text, "u undoes it")

            assertEquals(EditorKeyCaret.Block, EditorKeyHandlerRegistry.caretShapeFor("Main.kt"))
            key(Key.I, 'i')
            assertNull(EditorKeyHandlerRegistry.caretShapeFor("Main.kt"), "Insert mode keeps the user's caret")
            val before = session.doc.text
            key(Key.Z, 'z')
            assertEquals(before.length + 1, session.doc.text.length, "Insert mode types: ${session.doc.text}")
            assertTrue('z' in session.doc.text)

            key(Key.Escape)
            session.setText("abc\ndef\n", TextRange(1))
            key(Key.D, 'd')
            key(Key.D, 'd')
            assertEquals("def\n", session.doc.text, "dd deletes the line")
            assertEquals(0, session.selection.end)
            key(Key.U, 'u')
            assertEquals("abc\ndef\n", session.doc.text, "one u undoes the whole dd")
        } finally {
            scene.close()
        }
    }

    @Test
    fun aHandlerThatThrowsIsRetiredAndTheKeyStillTypes() {
        val session = EditorSession("", languageFor("Main.kt"), TextRange(0))
        registrations += EditorKeyHandlerRegistry.register(
            EditorKeyHandlerContribution(id = "test.broken") { _, _ -> error("boom") },
        )
        val scene = focusedEditor(session)
        try {
            press(scene, Key.Q, 'q', 32_000_000L)
            assertEquals("q", session.doc.text)
            assertTrue("test.broken" in EditorKeyHandlerRegistry.retired)
            assertTrue(EditorKeyHandlerRegistry.forFile("Main.kt").none { it.id == "test.broken" })
        } finally {
            scene.close()
        }
    }

    @Test
    fun aHandlerIsOnlyAskedAboutTheFilesItClaims() {
        val session = EditorSession("", languageFor("Main.kt"), TextRange(0))
        var asked = 0
        registrations += EditorKeyHandlerRegistry.register(
            EditorKeyHandlerContribution(id = "test.md", appliesTo = { it.endsWith(".md") }) { _, _ -> asked++; true },
        )
        val scene = focusedEditor(session)
        try {
            press(scene, Key.Q, 'q', 32_000_000L)
            assertEquals(0, asked)
            assertEquals("q", session.doc.text)
        } finally {
            scene.close()
        }
    }

    @Test
    fun eachPressIsOfferedOnceWithItsText() {
        val session = EditorSession("", languageFor("Main.kt"), TextRange(0))
        val seen = mutableListOf<String>()
        registrations += EditorKeyHandlerRegistry.register(
            EditorKeyHandlerContribution(id = "test.log") { key, _ -> seen += "${key.key}:${key.text}:${key.shift}"; false },
        )
        val scene = focusedEditor(session)
        try {
            scene.sendKeyEvent(KeyEvent(Key.Four, KeyEventType.KeyDown, '$'.code, isShiftPressed = true))
            scene.sendKeyEvent(KeyEvent(Key.Four, KeyEventType.KeyUp, '$'.code, isShiftPressed = true))
            scene.render(32_000_000L)
            assertEquals(listOf("4:$:true"), seen, "one offer per press, with the text the key types")
            assertEquals("$", session.doc.text, "a key the handler declined types as usual")
        } finally {
            scene.close()
        }
    }

    @Test
    fun systemKeysAreNeverOffered() {
        val session = EditorSession("", languageFor("Main.kt"), TextRange(0))
        val seen = mutableListOf<String?>()
        registrations += EditorKeyHandlerRegistry.register(
            EditorKeyHandlerContribution(id = "test.greedy") { key, _ -> seen += key.key; true },
        )
        val scene = focusedEditor(session)
        try {
            var frame = 32_000_000L
            for (k in listOf(Key.Back, Key.VolumeUp, Key.MediaPlayPause)) {
                press(scene, k, null, frame); frame += 16_000_000L
            }
            assertEquals(emptyList(), seen, "Back and the media keys stay the system's")
            press(scene, Key.Escape, null, frame)
            assertEquals(listOf<String?>("Escape"), seen, "Escape is a key a modal scheme needs")
        } finally {
            scene.close()
        }
    }

    /** A rename in place owns the keys while it is open, even against a handler that takes every typed key. */
    @Test
    fun anInlineRenameIsTypedIntoEvenUnderAGreedyHandler() {
        val text = "val abc = abc\n"
        val session = EditorSession(text, languageFor("Main.kt"), TextRange(5))
        val backend = object : dev.ide.ui.StubBackend() {
            override suspend fun prepareRename(path: String, text: String, offset: Int) =
                dev.ide.ui.backend.UiRenameTarget("abc", "variable")
            override suspend fun usageHighlights(path: String, text: String, offset: Int) = listOf(
                dev.ide.ui.backend.UiUsageHighlight(4, 7, write = true),
                dev.ide.ui.backend.UiUsageHighlight(10, 13, write = false),
            )
        }
        registrations += EditorKeyHandlerRegistry.register(
            // Takes every key with text, as Vim's Normal mode does, and lets the rest (F6) through.
            EditorKeyHandlerContribution(id = "test.normal") { key, _ -> key.text != null },
        )
        val scene = ImageComposeScene(width = 600, height = 300, density = Density(2f)) {
            CodeAssistTheme(dark = true) { CodeEditor("Main.kt", session, backend, Modifier.fillMaxSize()) }
        }
        try {
            scene.render()
            val at = Offset(300f, 20f)
            scene.sendPointerEvent(PointerEventType.Press, at, type = PointerType.Mouse, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, at, type = PointerType.Mouse, buttons = PointerButtons(), button = PointerButton.Primary)
            scene.render(16_000_000L)
            session.setCaret(5)
            var frame = 32_000_000L
            press(scene, Key.X, 'x', frame); frame += 16_000_000L
            assertEquals(text, session.doc.text, "before the rename, the handler takes the key")

            scene.sendKeyEvent(KeyEvent(Key.F6, KeyEventType.KeyDown, 0, isShiftPressed = true))
            scene.sendKeyEvent(KeyEvent(Key.F6, KeyEventType.KeyUp, 0, isShiftPressed = true))
            repeat(20) { Thread.sleep(10); scene.render(frame); frame += 16_000_000L }

            press(scene, Key.Z, 'z', frame)
            assertTrue("z" in session.doc.text, "the rename got the key: ${session.doc.text}")
        } finally {
            scene.close()
        }
    }
}
