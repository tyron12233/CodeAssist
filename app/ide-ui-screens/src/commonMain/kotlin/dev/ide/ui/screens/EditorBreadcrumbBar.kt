package dev.ide.ui.screens

import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import dev.ide.ui.platform.excludeSystemGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.ide.ui.EditorViewMode
import dev.ide.ui.IdeUiState
import dev.ide.ui.LeftPanelId
import dev.ide.ui.OpenFile
import dev.ide.ui.components.Breadcrumb
import dev.ide.ui.ext.EditorPreviewRegistry
import dev.ide.ui.ext.EditorViewModeContribution
import dev.ide.ui.ext.ViewModeRegistry
import dev.ide.ui.icons.actionIcon
import dev.ide.ui.editor.preview.isMarkdownPreviewable
import dev.ide.ui.editor.preview.isPreviewable
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.breadcrumb_blocks
import dev.ide.ui.generated.resources.breadcrumb_code
import dev.ide.ui.generated.resources.breadcrumb_nav_back
import dev.ide.ui.generated.resources.breadcrumb_nav_forward
import dev.ide.ui.generated.resources.breadcrumb_preview
import dev.ide.ui.generated.resources.breadcrumb_split
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Duration.Companion.milliseconds

/**
 * The breadcrumb row: the caret-tracking location line on the left and the view-mode switch pinned to the
 * right (IntelliJ-style). The breadcrumb tracks the caret (module › enclosing type(s) › method, debounced
 * via a reparse, falling back to the file path outside any declaration). The edit actions (undo/redo/find)
 * live in the editor's top bar beside Run, so this row reads as just location + view.
 */
@Composable
internal fun BreadcrumbBar(
    state: IdeUiState,
    active: OpenFile,
    hasPreview: Boolean,
) {
    var crumbs by remember(active.path) { mutableStateOf(breadcrumbFor(state, active)) }
    val caretOffset = active.session.selection.start
    LaunchedEffect(active.path, active.session.textRevision, caretOffset) {
        delay(200.milliseconds)
        val structure = runCatching {
            state.backend.editor.breadcrumbAt(
                active.path,
                // Built off the main thread (and shared with the analysis pass that needs it next).
                active.session.doc.awaitText(),
                caretOffset
            )
        }.getOrDefault(emptyList())
        crumbs = if (structure.isEmpty()) breadcrumbFor(state, active)
        else listOfNotNull(state.backend.files.moduleNameForFile(active.path)) + structure
    }
    Row(
        Modifier.fillMaxWidth()
            .background(Ide.colors.editorBg)
            .padding(start = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Back / Forward lead the location line once there is a jump to return from: on a phone with no keyboard
        // they are the only way back after Go to Declaration.
        val history = state.navHistory
        if (history.canGoBack || history.canGoForward) {
            Row(horizontalArrangement = Arrangement.spacedBy(0.dp), verticalAlignment = Alignment.CenterVertically) {
                NavArrow(CaIcons.chevronLeft, stringResource(Res.string.breadcrumb_nav_back), history.canGoBack) { state.navigateBack() }
                NavArrow(CaIcons.chevronRight, stringResource(Res.string.breadcrumb_nav_forward), history.canGoForward) { state.navigateForward() }
            }
        }
        // Tapping the location line opens the Structure panel in the left sidebar (IntelliJ-style outline).
        Box(Modifier.weight(1f).clickable { state.selectLeftPanel(LeftPanelId.STRUCTURE) }) { Breadcrumb(crumbs) }
        ActiveViewModeToggle(state, active, hasPreview)
    }
}

/**
 * The view-mode switch for [active] (Code / Blocks / Preview / Split), with whichever of those the file has. In
 * the breadcrumb row, and in the tabs strip while zen mode has no row, so a tab can still change surface.
 */
@Composable
internal fun ActiveViewModeToggle(state: IdeUiState, active: OpenFile, hasPreview: Boolean) {
    val blocksHere = remember(active.path) { state.blocksEnabled && state.backend.blocks.blocksSupport(active.path) }
    val canPreview = isPreviewable(active.path) ||
            isMarkdownPreviewable(active.path) || hasPreview ||
            // A plugin's contributed pane counts as previewable too, or the toggle would omit Preview for
            // exactly the files a plugin added it for.
            EditorPreviewRegistry.forPath(active.path) != null
    ViewModeToggle(
        mode = active.viewMode,
        canPreview = canPreview,
        // A huge file stays in the code editor, and so does a file reopened in Block View after a restart.
        blocksEnabled = blocksHere && (state.blocksFit(active.session.doc.chars.length) || active.viewMode == EditorViewMode.Blocks),
        contributed = ViewModeRegistry.forFile(active.path),
    ) {
        if (it != active.viewMode) state.countViewMode(active.path, it)
        active.viewMode = it
    }
}

/** Shared height for the editor view-mode toggle pill. */
private val EditorToolbarHeight = 34.dp

/**
 * The `Code / Blocks / Preview / Split` segmented control switching the active tab between editor surfaces.
 * Icon-only segments (the labels survive as content descriptions) so it stays narrow on every width.
 */
@Composable
private fun ViewModeToggle(
    mode: EditorViewMode,
    canPreview: Boolean,
    blocksEnabled: Boolean,
    contributed: List<EditorViewModeContribution>,
    onSelect: (EditorViewMode) -> Unit,
) {
    Row(
        Modifier.height(EditorToolbarHeight)
            // Edge-to-edge (enableEdgeToEdge + a safeDrawing root inset, which does NOT cover systemGestures)
            // anchors this control against the right screen edge, where the system back-gesture zone consumes
            // the down event on the last segment (Split) before its clickable ever sees it. The pill opts out of
            // the gesture zone rather than being inset clear of it: an inset left an empty strip at the end of
            // the row. A no-op on desktop and iOS.
            .excludeSystemGestures()
            .background(
                Ide.colors.editorBg,
                androidx.compose.foundation.shape.RoundedCornerShape(Ca.radius.sm)
            )
            .padding(horizontal = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SegmentItem(
            CaIcons.code,
            stringResource(Res.string.breadcrumb_code),
            mode == EditorViewMode.Text
        ) { onSelect(EditorViewMode.Text) }
        // The Blocks segment is present only when the `blocks` plugin is enabled (see IdeUiState.blocksEnabled)
        // and the file is in a language it has blocks for.
        if (blocksEnabled) {
            SegmentItem(CaIcons.layers, stringResource(Res.string.breadcrumb_blocks), mode == EditorViewMode.Blocks) {
                onSelect(
                    EditorViewMode.Blocks
                )
            }
        }
        if (canPreview) {
            SegmentItem(CaIcons.image, stringResource(Res.string.breadcrumb_preview), mode == EditorViewMode.Preview) {
                onSelect(
                    EditorViewMode.Preview
                )
            }
            // Split = code + preview together, so you can edit and watch it update (the phone-friendly path).
            SegmentItem(CaIcons.split, stringResource(Res.string.breadcrumb_split), mode == EditorViewMode.Split) {
                onSelect(
                    EditorViewMode.Split
                )
            }
        }
        // Contributed surfaces, after the built-ins and only for the files their own predicate claims. Keyed
        // by id so adding or disposing one does not re-key the segments beside it.
        for (contribution in contributed) {
            key(contribution.id) {
                val contributedMode = EditorViewMode(contribution.id)
                SegmentItem(
                    actionIcon(contribution.iconId),
                    contribution.label,
                    mode == contributedMode,
                ) { onSelect(contributedMode) }
            }
        }
    }
}

/** One of the Back / Forward arrows: muted and inert when there is nowhere to go that way. */
@Composable
private fun NavArrow(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(EditorToolbarHeight)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(Ca.radius.xs))
            .clickable(enabled = enabled, onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.material3.Icon(
            icon,
            label,
            Modifier.size(17.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.35f),
        )
    }
}

@Composable
private fun SegmentItem(icon: ImageVector, label: String, active: Boolean, onClick: () -> Unit) {
    // Icon-only; the label rides along as the icon's content description (accessibility) but is never drawn.
    Box(
        Modifier.clip(androidx.compose.foundation.shape.RoundedCornerShape(Ca.radius.xs))
            .background(
                if (active) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                androidx.compose.foundation.shape.RoundedCornerShape(Ca.radius.xs)
            )
            .clickable(
                remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                null,
                onClick = onClick
            )
            .padding(horizontal = 7.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.material3.Icon(
            icon,
            label,
            Modifier.size(15.dp),
            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
