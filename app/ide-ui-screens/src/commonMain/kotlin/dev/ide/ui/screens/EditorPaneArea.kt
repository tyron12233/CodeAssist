package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import dev.ide.ui.EditorPane
import dev.ide.ui.IdeUiState
import dev.ide.ui.OpenFile
import dev.ide.ui.PaneEdge
import dev.ide.ui.PaneLayout
import dev.ide.ui.PaneLayoutPreset
import dev.ide.ui.SplitAxis
import dev.ide.ui.components.CaDropdownMenu
import dev.ide.ui.components.CaMenuItem
import dev.ide.ui.components.EditorPaneDropPreview
import dev.ide.ui.components.EditorTabDragGhost
import dev.ide.ui.components.EditorTabDragState
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.components.LocalEditorTabDrag
import dev.ide.ui.components.TabMenuAction
import dev.ide.ui.icons.actionIcon
import dev.ide.ui.backend.UiActionPlaces
import kotlinx.coroutines.CoroutineScope
import dev.ide.ui.components.editorPaneDropArea
import dev.ide.ui.ext.AppCommands
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.split_down
import dev.ide.ui.generated.resources.split_layout
import dev.ide.ui.generated.resources.split_move_to_other_pane
import dev.ide.ui.generated.resources.split_preset_grid
import dev.ide.ui.generated.resources.split_preset_single
import dev.ide.ui.generated.resources.split_preset_three_columns
import dev.ide.ui.generated.resources.split_preset_two_columns
import dev.ide.ui.generated.resources.split_preset_two_rows
import dev.ide.ui.generated.resources.split_right
import dev.ide.ui.generated.resources.split_unsplit
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.platform.horizontalResizeCursor
import dev.ide.ui.platform.touchInput
import dev.ide.ui.platform.verticalResizeCursor
import org.jetbrains.compose.resources.stringResource

/**
 * The editor area of a wide layout, split into panes ([IdeUiState.panes]): the pane tree laid out with a
 * draggable divider in each split, every pane drawn by [paneContent] (its tab strip and editor). A tab dragged
 * out of a strip can be dropped on another pane, or by a pane's edge to split it (see [EditorTabDragState]).
 *
 * Pressing anywhere in a pane focuses it before the press reaches the editor, so a split pane showing the same
 * file has its own caret back in place by the time the tap moves it.
 */
@Composable
internal fun EditorPaneArea(
    state: IdeUiState,
    modifier: Modifier,
    paneContent: @Composable ColumnScope.(EditorPane) -> Unit,
) {
    val panes = state.panes
    val drag = remember(state) {
        EditorTabDragState { tab, drop ->
            val file = panes.fileOf(tab.tabId) ?: return@EditorTabDragState
            val from = panes.pane(tab.fromPane) ?: return@EditorTabDragState
            val to = panes.pane(drop.paneId) ?: return@EditorTabDragState
            val edge = drop.edge
            when {
                edge != null -> panes.split(to, edge, file, from = from)
                to !== from -> panes.moveTab(file, from, to)
            }
            state.editorFocusEpoch++
        }
    }
    CompositionLocalProvider(LocalEditorTabDrag provides drag) {
        Box(modifier) {
            PaneNode(state, panes.root, Modifier.fillMaxSize(), paneContent)
            EditorTabDragGhost()
        }
    }
}

@Composable
private fun PaneNode(
    state: IdeUiState,
    node: PaneLayout,
    modifier: Modifier,
    paneContent: @Composable ColumnScope.(EditorPane) -> Unit,
) {
    when (node) {
        is PaneLayout.Leaf -> {
            val pane = state.panes.pane(node.paneId) ?: return
            // Keyed by pane, so siblings don't trade editors when one closes. A pane that moves to another parent
            // (its pane split) is composed afresh: its horizontal scroll and find bar reset; the caret and the
            // top line are the session's, so they come back.
            key(pane.id) { PaneLeaf(state, pane, modifier, paneContent) }
        }
        is PaneLayout.Split -> PaneSplit(state, node, modifier, paneContent)
    }
}

@Composable
private fun PaneLeaf(
    state: IdeUiState,
    pane: EditorPane,
    modifier: Modifier,
    paneContent: @Composable ColumnScope.(EditorPane) -> Unit,
) {
    val latestPane by rememberUpdatedState(pane)
    Box(
        modifier
            .editorPaneDropArea(pane.id)
            // Watch every press on its way down (Initial pass, never consumed): the pane is focused before the
            // editor, a tab or a button inside handles it.
            .pointerInput(state) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val p = latestPane
                    if (state.panes.focused !== p) state.panes.focus(p)
                }
            },
    ) {
        Column(Modifier.fillMaxSize()) { paneContent(pane) }
        EditorPaneDropPreview(pane.id)
    }
}

@Composable
private fun PaneSplit(
    state: IdeUiState,
    split: PaneLayout.Split,
    modifier: Modifier,
    paneContent: @Composable ColumnScope.(EditorPane) -> Unit,
) {
    val panes = state.panes
    val share = panes.dividerFraction(split)
    val density = LocalDensity.current
    BoxWithConstraints(modifier) {
        val extentPx = with(density) { (if (split.axis == SplitAxis.Row) maxWidth else maxHeight).toPx() }
        val latestSplit by rememberUpdatedState(split)
        val onDrag: (Float) -> Unit = { delta ->
            if (extentPx > 0f) panes.setDividerFraction(latestSplit, panes.dividerFraction(latestSplit) + delta / extentPx)
        }
        if (split.axis == SplitAxis.Row) {
            Row(Modifier.fillMaxSize()) {
                PaneNode(state, split.first, Modifier.weight(share).fillMaxHeight(), paneContent)
                PaneDivider(vertical = true, onDrag)
                PaneNode(state, split.second, Modifier.weight(1f - share).fillMaxHeight(), paneContent)
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                PaneNode(state, split.first, Modifier.weight(share).fillMaxWidth(), paneContent)
                PaneDivider(vertical = false, onDrag)
                PaneNode(state, split.second, Modifier.weight(1f - share).fillMaxWidth(), paneContent)
            }
        }
    }
}

/** The line between two panes, dragged to share the room differently. Wider to grab on touch. */
@Composable
private fun PaneDivider(vertical: Boolean, onDrag: (Float) -> Unit) {
    val grab = if (touchInput) 12.dp else 5.dp
    // A drag's delta is physical, and the first pane of a side-by-side split is on the right under RTL: a delta
    // toward the row's end grows it either way.
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val drag = Modifier.draggable(
        orientation = if (vertical) Orientation.Horizontal else Orientation.Vertical,
        state = rememberDraggableState { onDrag(it) },
        reverseDirection = vertical && rtl,
    )
    val line = MaterialTheme.colorScheme.outlineVariant
    if (vertical) {
        Box(
            Modifier.width(grab).fillMaxHeight().horizontalResizeCursor().then(drag),
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.width(1.dp).fillMaxHeight().background(line)) }
    } else {
        Box(
            Modifier.height(grab).fillMaxWidth().verticalResizeCursor().then(drag),
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.height(1.dp).fillMaxWidth().background(line)) }
    }
}

/**
 * A tab's split actions, for its context menu: split it off right or down (both panes then show the file),
 * move it to the other pane, and unsplit.
 */
@Composable
internal fun splitTabActions(state: IdeUiState, pane: EditorPane, file: OpenFile): List<TabMenuAction> {
    val panes = state.panes
    val right = stringResource(Res.string.split_right)
    val down = stringResource(Res.string.split_down)
    val move = stringResource(Res.string.split_move_to_other_pane)
    val unsplit = stringResource(Res.string.split_unsplit)
    return buildList {
        add(TabMenuAction(CaIcons.split, right, AppCommands.SPLIT_RIGHT) { panes.split(pane, PaneEdge.Right, file) })
        add(TabMenuAction(CaIcons.splitDown, down, AppCommands.SPLIT_DOWN) { panes.split(pane, PaneEdge.Bottom, file) })
        // With one pane, "move" splits the tab off on its own, which only makes sense when the pane keeps others.
        if (panes.isSplit || pane.tabIds.size > 1) {
            add(TabMenuAction(CaIcons.panelRight, move, AppCommands.MOVE_TO_OTHER_PANE) { state.moveToOtherPane(file, pane) })
        }
        if (panes.isSplit) add(TabMenuAction(CaIcons.splitNone, unsplit, AppCommands.UNSPLIT) { panes.unsplit() })
    }
}

/**
 * What plugins placed in a tab's context menu (`ActionPlaces.EDITOR_TAB`), resolved for that tab's file as the
 * menu opens. [scope] is the editor's, not the menu's: the menu closes as a row runs.
 */
@Composable
internal fun placedTabActions(
    state: IdeUiState,
    file: OpenFile,
    scope: CoroutineScope,
    navigate: (String) -> Unit,
): List<TabMenuAction> =
    rememberPlacedActions(state, UiActionPlaces.EDITOR_TAB, file.path).map { a ->
        TabMenuAction(actionIcon(a.iconId), a.text, enabled = a.enabled) {
            state.launchPlacedAction(scope, a.id, UiActionPlaces.EDITOR_TAB, file.path, navigate = navigate)
        }
    }

/**
 * The layout picker at the end of a pane's tab strip: Split Right / Down for the pane's file, the ready-made
 * arrangements (the current one ticked), and Unsplit.
 */
@Composable
internal fun PaneLayoutMenu(state: IdeUiState, pane: EditorPane) {
    val panes = state.panes
    var open by remember { mutableStateOf(false) }
    val file = panes.activeFile(pane)
    Box(Modifier.padding(horizontal = 4.dp)) {
        IconButtonCa(
            if (panes.isSplit) CaIcons.split else CaIcons.splitNone,
            stringResource(Res.string.split_layout),
            onClick = { open = true },
            active = open,
            boxSize = 28,
            iconSize = 18,
        )
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            CaMenuItem(
                label = stringResource(Res.string.split_right), icon = CaIcons.split, enabled = file != null,
                onClick = { open = false; file?.let { panes.split(pane, PaneEdge.Right, it) } },
            )
            CaMenuItem(
                label = stringResource(Res.string.split_down), icon = CaIcons.splitDown, enabled = file != null,
                onClick = { open = false; file?.let { panes.split(pane, PaneEdge.Bottom, it) } },
            )
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
            val current = panes.currentPreset()
            for (preset in PaneLayoutPreset.entries) {
                CaMenuItem(
                    label = presetLabel(preset),
                    icon = presetIcon(preset),
                    selected = preset == current,
                    // Every arrangement but one pane fills its new panes with the file in front.
                    enabled = preset == PaneLayoutPreset.Single || file != null,
                    onClick = {
                        open = false
                        panes.focus(pane)
                        panes.applyPreset(preset)
                    },
                )
            }
        }
    }
}

@Composable
private fun presetLabel(preset: PaneLayoutPreset): String = stringResource(
    when (preset) {
        PaneLayoutPreset.Single -> Res.string.split_preset_single
        PaneLayoutPreset.TwoColumns -> Res.string.split_preset_two_columns
        PaneLayoutPreset.TwoRows -> Res.string.split_preset_two_rows
        PaneLayoutPreset.ThreeColumns -> Res.string.split_preset_three_columns
        PaneLayoutPreset.Grid -> Res.string.split_preset_grid
    },
)

private fun presetIcon(preset: PaneLayoutPreset) = when (preset) {
    PaneLayoutPreset.Single -> CaIcons.splitNone
    PaneLayoutPreset.TwoColumns -> CaIcons.split
    PaneLayoutPreset.TwoRows -> CaIcons.splitDown
    PaneLayoutPreset.ThreeColumns -> CaIcons.splitThree
    PaneLayoutPreset.Grid -> CaIcons.splitGrid
}

/**
 * A host-wide request counter (Find, Reformat, the focus request) narrowed to one pane: it advances only while
 * [focused], so a request reaches the editor the user is in and no other, and a pane that gains the focus later
 * does not replay an old one. The host's counter going back to 0 (it resets with the file) is not a request.
 */
@Composable
internal fun paneEpoch(global: Int, focused: Boolean): Int {
    val holder = remember { intArrayOf(global, 0) } // [last seen global, this pane's count]
    if (global != holder[0]) {
        if (focused && global > holder[0]) holder[1]++
        holder[0] = global
    }
    return holder[1]
}
