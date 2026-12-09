package dev.ide.ui.ext

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import dev.ide.ui.backend.IdeBackend

/**
 * Keys typed in the code editor, offered to plugins before the editor acts on them: what a modal editing scheme
 * such as Vim needs, where `j` moves the caret in one mode and types a `j` in the other.
 *
 * A keymap binding cannot do this. It maps a key to a command once and for all, and the text-input path is not
 * on it by design. A handler decides per key, with the buffer and the selection in hand, and answers whether it
 * took the key; one it did not take goes on to the editor as if no handler existed.
 *
 * Handlers run on the main thread, synchronously, inside the editor's key dispatch, so they must be quick. One
 * that throws is retired for the session (see [EditorKeyHandlerRegistry.retire]) and the key goes on to the
 * editor: a broken handler costs its plugin the keyboard, not the user.
 */

/** One key press in the editor, as a handler sees it. */
class EditorKeyInput(
    /** The key's canonical keymap name (`"H"`, `"Escape"`, `"Semicolon"`), or null for a key that has none. */
    val key: String?,
    /** The text the key types with the modifiers held (`"$"` for Shift+4 on a US layout), or null for none. */
    val text: String?,
    val ctrl: Boolean,
    val shift: Boolean,
    val alt: Boolean,
    val meta: Boolean,
)

/** The caret shapes a handler can ask for. The editor maps them onto its own caret styles. */
enum class EditorKeyCaret { Bar, Block, Underline }

/** The editor a handler acts on. Implemented by the code editor, for the file it shows. */
interface EditorKeyHost {
    val path: String

    /** The live buffer, which may differ from disk. Built when read, so read it once per key. */
    val text: String

    /** Where the caret is: the moving end of the selection. */
    val caretOffset: Int

    /** The fixed end of the selection; equal to [caretOffset] when nothing is selected. */
    val anchorOffset: Int

    /** The document lines on screen, inclusive. */
    val visibleLines: IntRange

    val backend: IdeBackend

    /** Select from [anchor] to [caret] (equal for a bare caret), scrolling the caret into view. */
    fun setSelection(anchor: Int, caret: Int)

    /** Replace `[start, end)` with [newText]; the caret lands after the new text. Undoable, like typing. */
    fun replaceText(start: Int, end: Int, newText: String)

    /** Run [block]'s edits as one undo step. */
    fun editGroup(block: () -> Unit)

    fun undo(): Boolean

    fun redo(): Boolean

    /** Run an editor or IDE command by its keymap id (`"editor.find"`). False when nothing ran it. */
    fun runCommand(id: String): Boolean

    fun openFile(path: String, offset: Int)
}

/**
 * A plugin's key handler. [onKey] answers true when it took the key, which then reaches nothing else. [caretShape]
 * is read in composition, so a handler that keeps its mode in Compose state gets its caret redrawn when the mode
 * changes; null leaves the user's own caret style.
 */
class EditorKeyHandlerContribution(
    val id: String,
    val order: Int = 1000,
    val appliesTo: (filePath: String) -> Boolean = { true },
    val caretShape: (filePath: String) -> EditorKeyCaret? = { null },
    val onKey: (EditorKeyInput, EditorKeyHost) -> Boolean,
)

/** The process-global registry of editor key handlers. Compose-observable, like the rest of `dev.ide.ui.ext`. */
object EditorKeyHandlerRegistry {
    private val ordering = compareBy<EditorKeyHandlerContribution>({ it.order }, { it.id })
    private val items = mutableStateListOf<EditorKeyHandlerContribution>()

    /** Why a retired handler was retired, by id, for a surface that reports it. */
    val retired = mutableStateMapOf<String, Throwable>()

    fun register(handler: EditorKeyHandlerContribution): Registration {
        val after = items.indexOfFirst { ordering.compare(it, handler) > 0 }
        items.add(if (after < 0) items.size else after, handler)
        return Registration { items.remove(handler) }
    }

    /** The handlers claiming [filePath], in the order they are asked. A predicate that throws skips its handler. */
    fun forFile(filePath: String): List<EditorKeyHandlerContribution> =
        items.filter { runCatching { it.appliesTo(filePath) }.getOrDefault(false) }

    val isEmpty: Boolean get() = items.isEmpty()

    /**
     * Offer [input] to the handlers for [host]'s file, in order, until one takes it. A handler that throws is
     * retired and the next one is asked, so the key still reaches the editor if nobody else wants it.
     */
    fun dispatch(input: EditorKeyInput, host: EditorKeyHost): Boolean {
        for (handler in forFile(host.path)) {
            val took = try {
                handler.onKey(input, host)
            } catch (e: Throwable) {
                retire(handler.id, e)
                false
            }
            if (took) return true
        }
        return false
    }

    /** The caret shape the first handler that names one asks for [filePath], or null. Read in composition. */
    fun caretShapeFor(filePath: String): EditorKeyCaret? {
        for (handler in forFile(filePath)) {
            val shape = try {
                handler.caretShape(filePath)
            } catch (e: Throwable) {
                retire(handler.id, e)
                null
            }
            if (shape != null) return shape
        }
        return null
    }

    /** Take [id] out for the session, keeping [error]. */
    fun retire(id: String, error: Throwable) {
        retired[id] = error
        items.removeAll { it.id == id }
    }
}
