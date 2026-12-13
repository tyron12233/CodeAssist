package dev.ide.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import dev.ide.ui.IdeUiState
import dev.ide.ui.actions.dispatchAction
import dev.ide.ui.backend.UiActionContext
import dev.ide.ui.backend.UiActionItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The engine-side actions (`UI_ACTION_EP`, `plugin-api`) a plugin placed at [place], for a surface that also
 * shows the UI-side registry's rows: the More sheet, the wide layout's stripe menu, the ⋯ overflow and a tab's
 * context menu.
 *
 * Resolved off the main thread, because each action's visibility check is plugin code. Empty until resolved
 * and whenever nothing is placed there. Re-resolved when [activeFilePath] or [refreshKey] changes, so a surface
 * that opens and closes passes its open flag to see enablement as of that opening.
 */
@Composable
internal fun rememberPlacedActions(
    state: IdeUiState,
    place: String,
    activeFilePath: String?,
    refreshKey: Any? = Unit,
): List<UiActionItem> {
    val items by produceState(emptyList<UiActionItem>(), state, place, activeFilePath, refreshKey) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                state.backend.actions.actionsFor(UiActionContext(place = place, activeFilePath = activeFilePath))
            }.getOrDefault(emptyList())
        }
    }
    return items
}

/**
 * Runs a placed action and applies its effects. [scope] has to outlive the menu the row sat in: every one of
 * these surfaces closes as the row is tapped, and a scope remembered inside it would cancel the invocation.
 */
internal fun IdeUiState.launchPlacedAction(
    scope: CoroutineScope,
    id: String,
    place: String,
    activeFilePath: String?,
    contextPath: String? = null,
    navigate: (String) -> Unit,
) {
    scope.launch {
        dispatchAction(
            id,
            UiActionContext(place = place, activeFilePath = activeFilePath, contextPath = contextPath),
            navigate = navigate,
        )
    }
}
