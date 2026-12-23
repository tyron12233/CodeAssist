package dev.ide.ui.editor.core

import androidx.compose.ui.text.TextRange
import dev.ide.ui.ext.EditorControl
import dev.ide.ui.ext.EditorControlChange
import dev.ide.ui.ext.Registration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.coroutines.EmptyCoroutineContext

/**
 * An [EditorControl] over one tab's [session]: what a plugin's editor handle drives. Built over the buffer rather
 * than the composed editor, so a tab that is open but not on screen can still be read and edited; scrolling,
 * focus and commands go through [EditorSession.view], which only a shown editor sets.
 *
 * A change made off the main thread is posted to [mainDispatcher] (see [onMain]), so a plugin's background job can
 * call it directly. Where the dispatcher has no notion of a main thread (a test's `Unconfined`), everything runs in
 * place.
 */
class SessionEditorControl(
    override val path: String,
    private val session: EditorSession,
    override val readOnly: Boolean,
    private val open: () -> Boolean,
    mainDispatcher: CoroutineDispatcher? = null,
    /** Brings this tab forward, for [focus] on a tab that is not on screen. */
    private val showTab: () -> Unit = {},
) : EditorControl {

    private val immediate = (mainDispatcher as? MainCoroutineDispatcher)?.let { runCatching { it.immediate }.getOrNull() }
    private val postScope by lazy { CoroutineScope(SupervisorJob() + (immediate ?: kotlinx.coroutines.Dispatchers.Unconfined)) }

    /**
     * Run [block] now when on the main thread (true), else post it there (false). What a posted block found out is
     * not an answer to give: it may or may not have run by the time this returns.
     */
    private fun onMain(block: () -> Unit): Boolean {
        val main = immediate
        if (main == null || !main.isDispatchNeeded(EmptyCoroutineContext)) {
            block()
            return true
        }
        postScope.launch { block() }
        return false
    }

    override val isOpen: Boolean get() = open()
    override val text: String get() = session.doc.text
    override val revision: Int get() = session.textRevision
    override val caretOffset: Int get() = session.selection.end
    override val anchorOffset: Int get() = session.selection.start
    override val visibleLines: IntRange get() = session.viewportLines

    override fun setSelection(anchor: Int, caret: Int) {
        onMain { if (isOpen) session.setSelectionRange(anchor, caret) }
    }

    override fun replaceText(start: Int, end: Int, newText: String) {
        onMain {
            if (!isOpen || readOnly) return@onMain
            val length = session.doc.length
            val s = start.coerceIn(0, length)
            val e = end.coerceIn(s, length)
            session.replaceRange(s, e, newText, TextRange(s + newText.length))
        }
    }

    override fun editGroup(block: () -> Unit) {
        onMain {
            if (!isOpen) return@onMain
            session.beginBatch()
            try {
                block()
            } finally {
                session.endBatch()
            }
        }
    }

    override fun undo(): Boolean {
        var done = false
        return onMain { if (isOpen) done = session.undo() } && done
    }

    override fun redo(): Boolean {
        var done = false
        return onMain { if (isOpen) done = session.redo() } && done
    }

    override fun runCommand(id: String): Boolean {
        var ran = false
        return onMain { if (isOpen) ran = session.view?.runCommand(id) ?: false } && ran
    }

    override fun scrollToLine(line: Int) {
        onMain { if (isOpen) session.view?.scrollToLine(line.coerceIn(0, (session.doc.lineCount - 1).coerceAtLeast(0))) }
    }

    override fun focus() {
        onMain {
            if (!isOpen) return@onMain
            val view = session.view
            if (view != null) view.focus() else showTab()
        }
    }

    override fun addChangeListener(listener: (EditorControlChange) -> Unit): Registration {
        val adapted: (SessionChange) -> Unit = { change ->
            listener(
                when (change) {
                    SessionChange.Text -> EditorControlChange.Text
                    SessionChange.Selection -> EditorControlChange.Selection
                    SessionChange.Closed -> EditorControlChange.Closed
                },
            )
        }
        onMain { session.changeListeners.add(adapted) }
        return Registration { onMain { session.changeListeners.remove(adapted) } }
    }
}
