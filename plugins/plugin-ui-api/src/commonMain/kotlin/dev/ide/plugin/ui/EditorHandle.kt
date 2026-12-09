// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.plugin.ui

/**
 * An open code editor, to read and drive directly: from a panel's button, from a job applying a collaborator's
 * edits, from an assistant streaming text in, or from a key handler ([EditorKeyContext] is one). Since SPI 3.12.0.
 *
 * Get one from any [UiContext]: [UiContext.activeEditor] for the focused editor, [UiContext.editorFor] for an open
 * tab by path. Declare `dev.ide.plugin.PluginCapabilities.UI_EDITOR_CONTROL`: the user is told the plugin can read
 * and change the code in their open editors.
 *
 * ```kotlin
 * Button(onClick = {
 *     val editor = ctx.activeEditor() ?: return@Button
 *     val start = minOf(editor.anchorOffset, editor.caretOffset)
 *     val end = maxOf(editor.anchorOffset, editor.caretOffset)
 *     val upper = editor.text.substring(start, end).uppercase()
 *     editor.editGroup {
 *         editor.replaceText(start, end, upper)
 *         editor.select(start, start + upper.length)
 *     }
 * }) { Text("UPPERCASE") }
 * ```
 *
 * How it behaves:
 *  - **Through the editor, like typing.** An edit is undoable, re-analysed, marks the tab modified, and is
 *    ignored in a read-only editor ([readOnly]). There is no way around the editor to its storage, on purpose.
 *  - **Bound to one tab.** A handle keeps working while its tab is open, on screen or not, and goes quiet when it
 *    closes: [isOpen] turns false, every change is ignored, and [onChange] listeners hear [EditorChange.Closed]
 *    once and are dropped. Holding a handle never keeps a tab open. [scrollToLine] and [runCommand] need the tab
 *    on screen and do nothing for one that is not; [focus] brings it forward.
 *  - **Any thread.** Reads are safe anywhere. A change made off the main thread is posted to it and applied in
 *    order, so a background job needs no dispatcher of its own; [undo], [redo] and [runCommand] can only report
 *    what happened on the main thread, and answer false elsewhere.
 *  - **Offsets are character indices into [text]**, which is the live buffer and may differ from disk. Text
 *    moves under a handle as the user types, so compute an edit from a fresh read (compare [revision] to tell
 *    whether it moved since you last looked) rather than from offsets kept across a suspension.
 */
interface EditorHandle {
    /** Path of the file this editor shows. */
    val path: String

    /** False once the tab has closed; every change is then ignored. */
    val isOpen: Boolean

    /** The live buffer. Built when read: read it once per operation, not per character. */
    val text: String

    /** Goes up with every edit (typing, undo, a reload from disk), so a holder can tell the text moved on. */
    val revision: Int

    /** Where the caret is: the moving end of the selection. */
    val caretOffset: Int

    /** The fixed end of the selection; equal to [caretOffset] when nothing is selected. */
    val anchorOffset: Int

    /** The document lines on screen, first to last inclusive, 0-based. Empty-ish for a tab that is not shown. */
    val visibleLines: IntRange

    /** True for an editor that refuses edits: a library source, a file the user cannot write. */
    val readOnly: Boolean

    /** Put the caret at [offset] with nothing selected, scrolling it into view. */
    fun moveCaret(offset: Int)

    /** Select from [anchor] to [caret]; [caret] may be before [anchor]. Scrolls the caret into view. */
    fun select(anchor: Int, caret: Int)

    /**
     * Replace `[start, end)` with [newText] and put the caret after the new text. An insertion is `start == end`,
     * a deletion an empty [newText].
     */
    fun replaceText(start: Int, end: Int, newText: String)

    /** Run [block]'s edits as one undo step, so one undo takes back the whole change and not its parts. */
    fun editGroup(block: () -> Unit)

    /** Undo the last edit. False when there was nothing to undo (or when called off the main thread). */
    fun undo(): Boolean

    /** Redo the last undone edit. False when there was nothing to redo (or when called off the main thread). */
    fun redo(): Boolean

    /**
     * Run an editor or IDE command by its keymap id, as its shortcut would: `"editor.find"`, `"editor.save"`,
     * `"editor.goToDeclaration"`, `"app.nextTab"`. False when no command has that id, or the tab is not shown.
     */
    fun runCommand(id: String): Boolean

    /** Scroll so [line] (0-based) is at the top, leaving the caret where it is. Needs the tab on screen. */
    fun scrollToLine(line: Int)

    /** Give this editor the keyboard, bringing its tab forward first if it is not the one shown. */
    fun focus()

    /**
     * Be told when the text changes, the selection moves, or the tab closes, until the returned handle is
     * disposed (or the tab closes, after [EditorChange.Closed]). Called on the main thread, right after the change,
     * once per change; keep it quick, as it runs on the typing path.
     */
    fun onChange(listener: (EditorChange) -> Unit): UiHandle
}

/** What changed in an [EditorHandle]'s editor. */
enum class EditorChange {
    /** The text was edited: typing, a paste, an undo, a reload from disk, or another plugin's edit. */
    Text,

    /** The caret or the selection moved. */
    Selection,

    /** The tab closed. Sent once and last; the handle is then inert. */
    Closed,
}
