package dev.ide.ui.ext

import androidx.compose.runtime.mutableStateListOf

/**
 * An open editor, as a plugin may hold and drive it at any time: from a panel's button, a background job applying
 * a collaborator's edits, or a key handler. The published face is `dev.ide.plugin.ui.EditorHandle`; this is the
 * host's side of it, implemented over the tab's buffer (`dev.ide.ui.editor.core.EditorSession`), so it works for a
 * tab that is open but not on screen. Only [scrollToLine], [focus] and [runCommand] need the tab shown, and do
 * nothing (or answer false) when it is not.
 *
 * Changes go through the buffer's own editing path: undoable, analysed, marking the tab modified, refused in a
 * read-only editor. Called from a thread other than the main one, a change is posted to it rather than applied in
 * place, so a background job needs no dispatcher of its own; [undo], [redo] and [runCommand] then answer false.
 */
interface EditorControl {
    val path: String

    /** False once the tab has closed. Every call is then ignored, and reads answer what the buffer last held. */
    val isOpen: Boolean

    /** The live buffer. Built when read: read it once, not per character. */
    val text: String

    /** Goes up with every edit, so a holder can tell whether the text moved on since it last looked. */
    val revision: Int

    /** Where the caret is: the moving end of the selection. */
    val caretOffset: Int

    /** The fixed end of the selection; equal to [caretOffset] when nothing is selected. */
    val anchorOffset: Int

    /** The document lines on screen, inclusive. */
    val visibleLines: IntRange

    /** A read-only editor (a library source, a file the user cannot write) refuses edits. */
    val readOnly: Boolean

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

    /** Scroll so [line] is at the top, leaving the caret where it is. */
    fun scrollToLine(line: Int)

    /** Give this editor keyboard focus, bringing its tab forward if it is not. */
    fun focus()

    /** Be told about edits, selection moves and the tab closing, on the main thread, until disposed. */
    fun addChangeListener(listener: (EditorControlChange) -> Unit): Registration
}

/** What changed in an [EditorControl]. */
enum class EditorControlChange { Text, Selection, Closed }

/**
 * Where the open editors are found: the screen that owns the tabs installs a [Provider], and a plugin's context
 * asks it. Most recent installation wins until disposed, like [AppCommandHost].
 */
object EditorControls {
    interface Provider {
        /** The focused code editor, or null when no file is open. */
        fun active(): EditorControl?

        /** The open tab for [path], or null. */
        fun forPath(path: String): EditorControl?
    }

    // Snapshot state, so a body that asked before an editor screen installed its tabs recomposes once one does.
    private val providers = mutableStateListOf<Provider>()

    fun install(provider: Provider): Registration {
        providers.add(provider)
        return Registration { providers.remove(provider) }
    }

    fun active(): EditorControl? = providers.lastOrNull()?.active()

    fun forPath(path: String): EditorControl? = providers.lastOrNull()?.forPath(path)
}
