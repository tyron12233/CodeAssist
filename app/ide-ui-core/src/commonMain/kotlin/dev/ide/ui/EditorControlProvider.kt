package dev.ide.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import dev.ide.ui.editor.core.SessionChange
import dev.ide.ui.editor.core.SessionEditorControl
import dev.ide.ui.ext.EditorControl
import dev.ide.ui.ext.EditorControls

/**
 * Makes [state]'s open tabs reachable as plugin editor handles ([EditorControls]) for as long as the screen that
 * shows them is composed, and tells a handle's listeners when its tab closes.
 */
@Composable
fun InstallEditorControls(state: IdeUiState) {
    DisposableEffect(state) {
        val registration = EditorControls.install(
            object : EditorControls.Provider {
                override fun active(): EditorControl? = state.active?.let { state.editorControl(it) }

                override fun forPath(path: String): EditorControl? =
                    state.openFiles.firstOrNull { it.path == path }?.let { state.editorControl(it) }
            },
        )
        onDispose { registration.dispose() }
    }
    // A tab that leaves the list has closed: its listeners hear so once, last, and are then dropped, so a handle a
    // plugin still holds no longer keeps them (or the buffer they close over) reachable through the session.
    LaunchedEffect(state) {
        var before: List<OpenFile> = emptyList()
        snapshotFlow { state.openFiles.toList() }.collect { now ->
            for (file in before) {
                if (now.none { it === file }) {
                    file.session.fireChange(SessionChange.Closed)
                    file.session.changeListeners.clear()
                }
            }
            before = now
        }
    }
}

/** An [EditorControl] over [file]'s buffer, open for as long as the tab is. */
fun IdeUiState.editorControl(file: OpenFile): EditorControl = SessionEditorControl(
    path = file.path,
    session = file.session,
    readOnly = file.readOnly,
    open = { !disposed && openFiles.any { it === file } },
    mainDispatcher = mainDispatcher,
    showTab = { selectTab(panes.paneFor(file), file) },
)
