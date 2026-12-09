// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.plugin.ui

/**
 * Keys typed in the code editor, handed to a plugin before the editor acts on them. Since SPI 3.12.0.
 *
 * This is the surface a modal editing scheme needs, Vim's above all: `j` moves the caret down in Normal mode and
 * types a `j` in Insert mode, `dd` deletes a line, `Escape` changes mode. A keymap binding
 * (`dev.ide.plugin.keymap.KeyBinding`) cannot express that, because it maps a key to one command for good and the
 * keys that type text are not on it. A handler decides per key, with the buffer and the selection in hand.
 *
 * ```kotlin
 * ui.editorKeyHandler(EditorKeyHandler(
 *     id = "com.example.vim",
 *     caretShape = { if (vim.mode == Mode.Normal) EditorCaretShape.Block else null },
 * ) { key, editor ->
 *     when {
 *         // Leave the IDE's shortcuts alone (Ctrl+S, Ctrl+Tab, Alt+Enter), in every mode.
 *         key.ctrl || key.meta || key.alt -> false
 *         vim.mode == Mode.Insert ->
 *             if (key.key == "Escape") { vim.mode = Mode.Normal; true } else false  // everything else types
 *         key.text == "l" -> { editor.moveCaret((editor.caretOffset + 1).coerceAtMost(editor.text.length)); true }
 *         key.text == "i" -> { vim.mode = Mode.Insert; true }
 *         key.text != null -> true   // a Normal-mode key types nothing, even one with no command yet
 *         else -> false              // arrows, Enter, Tab: the editor's own handling still applies
 *     }
 * })
 * ```
 *
 * How it behaves:
 *  - **Only key presses.** A hardware keyboard sends them; a touch keyboard sends text instead, which never comes
 *    here. On a phone without a keyboard attached, a handler sees nothing, so a scheme that needs keys should
 *    offer its own on-screen controls (an [EditorLayer], say) for touch.
 *  - **First, and synchronously.** Handlers are asked on the main thread, in [EditorKeyHandler.order], before the
 *    editor's own shortcuts, its completion list and its typing. The first that answers true takes the key and
 *    nothing else sees it (its release included). Keep [EditorKeyHandler.onKey] quick: the user is typing.
 *  - **A throw retires the handler** for the session, and the key goes on to the editor. A broken handler costs
 *    its plugin the keyboard, never the user's ability to type.
 *  - **Not every key, and not always.** Back and the system and media keys (volume, play) are never offered, so a
 *    handler cannot trap the user in the editor. Nor is anything offered while the editor's own modal UI owns
 *    the keys: the code-action menu (Alt+Enter), an inline rename, or a live template being filled in.
 *
 * Declare `dev.ide.plugin.PluginCapabilities.UI_EDITOR_KEYS`: the user is told that the plugin sees what they
 * type in the editor.
 */
class EditorKeyHandler(
    val id: String,
    /** Asked lowest first; ties broken by [id]. */
    val order: Int = 1000,
    /** The files this handler is asked about. Checked per key, so keep it cheap. */
    val appliesTo: (filePath: String) -> Boolean = { true },
    /**
     * The caret's shape for [filePath], or null for the user's own setting. Read while the editor composes,
     * so keep the mode it depends on in Compose state (`mutableStateOf`) and the caret follows a mode change.
     */
    val caretShape: (filePath: String) -> EditorCaretShape? = { null },
    /** Handle one key press. True takes the key; false lets the editor have it. */
    val onKey: (key: EditorKeyEvent, editor: EditorKeyContext) -> Boolean,
)

/** One key press in the editor. */
class EditorKeyEvent(
    /**
     * The key's name, in the keymap's vocabulary (`dev.ide.plugin.keymap.KeyStroke`): `"A"`..`"Z"` whatever the
     * case, `"0"`..`"9"`, `"Escape"`, `"Enter"`, `"Tab"`, `"Backspace"`, `"Left"`, `"Semicolon"` and so on. Null
     * for a key with no name there.
     */
    val key: String?,
    /**
     * The text this key types with the modifiers held, by the keyboard's own layout: `"j"`, `"J"` with Shift,
     * `"$"` for Shift+4 on a US layout. Null for a key that types nothing (an arrow, Escape) and usually when
     * Ctrl or Meta is held. This is what a Vim command reads; [key] is for keys that have no text.
     */
    val text: String?,
    val ctrl: Boolean,
    val shift: Boolean,
    val alt: Boolean,
    val meta: Boolean,
) {
    override fun toString(): String = buildString {
        if (ctrl) append("ctrl+")
        if (meta) append("meta+")
        if (alt) append("alt+")
        if (shift) append("shift+")
        append(key ?: "?")
        if (text != null) append(" '").append(text).append('\'')
    }
}

/** The caret shapes a handler can ask for. */
enum class EditorCaretShape {
    /** The thin vertical bar between two characters. */
    Bar,

    /** A box over the character after the caret, as in Vim's Normal mode. */
    Block,

    /** A bar under the character after the caret. */
    Underline,
}

/**
 * The editor a key arrived in: its buffer, its selection, and what a handler may do to them. Valid only during
 * the [EditorKeyHandler.onKey] call it is passed to.
 *
 * Offsets are character indices into [text]. A selection has an anchor (the end that stays put) and a caret
 * (the end that moves), which is what extending a Visual-mode selection in either direction needs.
 */
interface EditorKeyContext : UiContext {
    /** Path of the file this editor shows. */
    val path: String

    /** The live buffer, which may differ from disk. Built when read: read it once per key, not per character. */
    val text: String

    /** Where the caret is: the moving end of the selection. */
    val caretOffset: Int

    /** The fixed end of the selection; equal to [caretOffset] when nothing is selected. */
    val anchorOffset: Int

    /** The document lines on screen, first to last inclusive, 0-based. For Vim's `H`, `M`, `L` and paging. */
    val visibleLines: IntRange

    /** Put the caret at [offset] with nothing selected, scrolling it into view. */
    fun moveCaret(offset: Int)

    /** Select from [anchor] to [caret]; [caret] may be before [anchor]. Scrolls the caret into view. */
    fun select(anchor: Int, caret: Int)

    /**
     * Replace `[start, end)` with [newText] and put the caret after the new text. An insertion is `start == end`,
     * a deletion an empty [newText]. Goes through the editor like typing: undoable, analysed, marks the tab
     * modified. Ignored in a read-only editor.
     */
    fun replaceText(start: Int, end: Int, newText: String)

    /** Run [block]'s edits as one undo step, so `u` undoes a whole `dd` or `ciw` and not its parts. */
    fun editGroup(block: () -> Unit)

    /** Undo the last edit. False when there was nothing to undo. */
    fun undo(): Boolean

    /** Redo the last undone edit. False when there was nothing to redo. */
    fun redo(): Boolean

    /**
     * Run an editor or IDE command by its keymap id, as its shortcut would: `"editor.find"`, `"editor.save"`,
     * `"editor.goToDeclaration"`, `"app.nextTab"`. False when no command has that id here.
     */
    fun runCommand(id: String): Boolean
}
