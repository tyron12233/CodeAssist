package dev.ide.ui.editor

import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.invalidateSemantics
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.insertTextAtCursor
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.setSelection
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.textSelectionRange
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import dev.ide.ui.editor.core.EditorSession
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * What a screen reader is told about the code editor: the document as an edit box's text, the caret or
 * selection in it, and the actions it can take (move the caret, select, type, activate). The editor draws its
 * text on a canvas, so without this TalkBack found an empty box.
 *
 * Only while [enabled], i.e. a screen reader is on: describing the editor builds the whole document as one
 * string after every edit, which nobody else should pay for.
 *
 * Each code line ends in a line break, so a reader's paragraph steps go line by line. Its line steps need a
 * text layout the canvas editor does not have, and are not offered. Replacing the whole text (the reader's
 * "set text") is left out too: it would swap the buffer in one undo step and lose the caret.
 */
/** Describe the editor to accessibility services even without a screen reader on (tests, and hosts that know better). */
internal val LocalDescribeEditor = staticCompositionLocalOf { false }

internal fun Modifier.editorSemantics(session: EditorSession, enabled: Boolean, onActivate: () -> Unit): Modifier =
    if (!enabled) this else this then EditorSemanticsElement(session, onActivate)

private data class EditorSemanticsElement(
    val session: EditorSession,
    val onActivate: () -> Unit,
) : ModifierNodeElement<EditorSemanticsNode>() {
    override fun create() = EditorSemanticsNode(session, onActivate)
    override fun update(node: EditorSemanticsNode) = node.update(session, onActivate)
}

private class EditorSemanticsNode(
    private var session: EditorSession,
    private var onActivate: () -> Unit,
) : Modifier.Node(), SemanticsModifierNode {
    private var watcher: Job? = null

    override fun onAttach() = watch()

    override fun onDetach() {
        watcher = null // the node's scope is cancelled with it
    }

    fun update(session: EditorSession, onActivate: () -> Unit) {
        this.onActivate = onActivate
        if (session === this.session) return
        this.session = session
        if (isAttached) watch()
        invalidateSemantics()
    }

    /** Re-describe the editor after each edit or caret move; the document and selection are snapshot state. */
    private fun watch() {
        watcher?.cancel()
        val watched = session
        watcher = coroutineScope.launch {
            snapshotFlow { watched.doc to watched.selection }
                .distinctUntilChanged()
                .drop(1)
                .collect { invalidateSemantics() }
        }
    }

    override fun SemanticsPropertyReceiver.applySemantics() {
        val s = session
        val text = AnnotatedString(s.doc.text)
        if (s.editable) {
            editableText = text
            insertTextAtCursor { typed ->
                s.commitText(typed.text)
                true
            }
        } else {
            this.text = text
        }
        val sel = s.selection
        textSelectionRange = TextRange(sel.start, sel.end)
        setSelection { start, end, _ ->
            val length = s.doc.length
            if (start !in 0..length || end !in 0..length) return@setSelection false
            s.setSelectionRange(start, end)
            true
        }
        onClick {
            onActivate()
            true
        }
    }
}
