package dev.ide.ui.components

import dev.ide.ui.itemsIndexedKeyed
import dev.ide.ui.platform.claimWindowTitleBar
import dev.ide.ui.platform.isMobilePlatform
import dev.ide.ui.platform.touchInput
import dev.ide.ui.ext.AppCommands
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextAlign
import dev.ide.ui.ext.AppCommandHost
import dev.ide.ui.generated.resources.edview_action_search
import dev.ide.ui.generated.resources.edview_action_go_to_file
import dev.ide.ui.generated.resources.edview_action_recent
import dev.ide.ui.generated.resources.edview_action_find
import dev.ide.ui.generated.resources.edview_action_new_file
import dev.ide.ui.generated.resources.edview_action_project
import dev.ide.ui.generated.resources.edview_recent_title
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.ide.ui.OpenFile
import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.DepsResolveState
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.IndexUiStatus
import dev.ide.ui.backend.RunTaskOption
import dev.ide.ui.backend.UiActionItem
import dev.ide.ui.backend.UiSeverity
import dev.ide.ui.ext.TabDecoration
import dev.ide.ui.ext.TabDecorationContext
import dev.ide.ui.ext.TabDecorationRegistry
import dev.ide.ui.ext.TabDotStyle
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.close
import dev.ide.ui.generated.resources.edchrome_build_console
import dev.ide.ui.generated.resources.edchrome_build_variant
import dev.ide.ui.generated.resources.edchrome_command_palette
import dev.ide.ui.generated.resources.edchrome_compose_preview
import dev.ide.ui.generated.resources.zen_mode
import dev.ide.ui.generated.resources.edchrome_empty_dependencies
import dev.ide.ui.generated.resources.edchrome_find_replace
import dev.ide.ui.generated.resources.edchrome_gradle_compat
import dev.ide.ui.generated.resources.edchrome_gradle_compatibility_mode
import dev.ide.ui.generated.resources.edchrome_hide_inlay_hints
import dev.ide.ui.generated.resources.edchrome_hide_resolution_details
import dev.ide.ui.generated.resources.edchrome_hide_unresolved_dependencies
import dev.ide.ui.generated.resources.edchrome_indexed
import dev.ide.ui.generated.resources.edchrome_indexing
import dev.ide.ui.generated.resources.edchrome_indexing_percent
import dev.ide.ui.generated.resources.edchrome_more_actions
import dev.ide.ui.generated.resources.edchrome_no_matching_tasks
import dev.ide.ui.generated.resources.edchrome_no_variants
import dev.ide.ui.generated.resources.edchrome_nothing_to_run
import dev.ide.ui.generated.resources.edchrome_optimize_imports
import dev.ide.ui.generated.resources.edchrome_local_history
import dev.ide.ui.generated.resources.edchrome_reformat_code
import dev.ide.ui.generated.resources.edchrome_resolving_dependencies
import dev.ide.ui.generated.resources.edchrome_search_tasks
import dev.ide.ui.generated.resources.edchrome_show_inlay_hints
import dev.ide.ui.generated.resources.edchrome_show_resolution_details
import dev.ide.ui.generated.resources.edchrome_show_unresolved_dependencies
import dev.ide.ui.generated.resources.edchrome_toggle_inlay_hints
import dev.ide.ui.generated.resources.edchrome_toggle_navigator
import dev.ide.ui.generated.resources.action_close_project
import dev.ide.ui.generated.resources.edchrome_unresolved_dependencies
import dev.ide.ui.generated.resources.edview_no_file_open_hint
import dev.ide.ui.generated.resources.edview_no_file_open_title
import dev.ide.ui.generated.resources.redo
import dev.ide.ui.generated.resources.retry
import dev.ide.ui.generated.resources.run
import dev.ide.ui.generated.resources.run_choose_task
import dev.ide.ui.generated.resources.run_clean_project
import dev.ide.ui.generated.resources.run_clean_project_hint
import dev.ide.ui.generated.resources.run_current_file
import dev.ide.ui.generated.resources.save
import dev.ide.ui.generated.resources.tab_close_all
import dev.ide.ui.generated.resources.tab_close_others
import dev.ide.ui.generated.resources.tab_close_to_the_left
import dev.ide.ui.generated.resources.tab_close_to_the_right
import dev.ide.ui.generated.resources.tab_open_files
import dev.ide.ui.generated.resources.undo
import dev.ide.ui.generated.resources.edchrome_use_with_claude
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.icons.TreeIcon
import dev.ide.ui.icons.TreeIcons
import dev.ide.ui.icons.fileIconId
import dev.ide.ui.theme.resolveTint
import dev.ide.ui.platform.secondaryClickable
import dev.ide.ui.icons.actionIcon
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.CodeAssistTheme
import dev.ide.ui.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Top bar (a solid Material `surfaceContainer` toolbar), pared back to the essentials: sidebar toggle · project name · index status ·
 * save · command palette · console · Run. The project tile lives in the side rail; theme toggle and
 * re-index moved to the command palette (and rail Settings) — they were redundant here.
 *
 * Responsive: the project name takes the flexible middle (truncating instead of pushing the right cluster
 * off-screen), and in [compact] width the Run button collapses to an icon and the idle index chip hides —
 * so the controls never squeeze on a phone.
 */
@Composable
fun EditorTopBar(
    projectName: String,
    indexStatus: IndexUiStatus,
    onToggleNav: () -> Unit,
    /** Leaves the project for the project list. Null hides the back arrow. */
    onBack: (() -> Unit)? = null,
    /** Live navigator-open fraction (0 closed → 1 open) driving the sidebar icon's miniature-screen
     *  animation — the drawer's gesture fraction on phone, an eased toggle on desktop. Deferred read. */
    navFraction: () -> Float = { 0f },
    onOpenPalette: () -> Unit,
    runTasks: () -> List<RunTaskOption> = { emptyList() },
    onPickTask: (RunTaskOption) -> Unit = {},
    /** What a plain Run starts (the last task picked or run from the gutter); null makes Run open the picker. */
    selectedRunTask: RunTaskOption? = null,
    /** What the Run picker's "Current File" row would run for the focused file, or null when it runs nothing. */
    currentFileRunTask: RunTaskOption? = null,
    /** The active build variant to show in the switcher chip, or null to hide it (non-Android project). */
    activeVariant: String? = null,
    variants: () -> List<String> = { emptyList() },
    onPickVariant: (String) -> Unit = {},
    onSave: () -> Unit = {},
    hasUnsavedChanges: Boolean = false,
    hasActiveFile: Boolean = false,
    canUndo: Boolean = false,
    canRedo: Boolean = false,
    onUndo: () -> Unit = {},
    onRedo: () -> Unit = {},
    onFind: () -> Unit = {},
    onReformat: () -> Unit = {},
    onOptimizeImports: () -> Unit = {},
    /** Opens the active file's local history; null leaves the item out. */
    onLocalHistory: (() -> Unit)? = null,
    onToggleConsole: () -> Unit = {},
    consoleOpen: Boolean = false,
    /** Compact (phone) top bar only: a single button opening the RIGHT tool-window drawer — the phone has no
     *  right activity rail (that's the desktop surface), so this is the entry point. Null icon = no plugin
     *  contributes a RIGHT tool window, so nothing shows. On desktop the right rail owns this instead. */
    rightToolIconId: String? = null,
    rightToolTitle: String = "",
    rightToolOpen: Boolean = false,
    onToggleRightTool: () -> Unit = {},
    /** Wide layout only: show the right tool window toggle in the bar, because the user hid the right stripe. */
    rightToolInBar: Boolean = false,
    /** The right tool window's work is running (the agent mid-reply): its bar button animates. */
    rightToolBusy: Boolean = false,
    inlayHintsOn: Boolean = true,
    onToggleInlayHints: () -> Unit = {},
    showPreview: Boolean = false,
    onPreview: () -> Unit = {},
    previewBusy: Boolean = false,
    onIndexClick: () -> Unit = {},
    /** True when the project was imported from Gradle (compatibility mode) — shows the amber compat chip. */
    compatibilityMode: Boolean = false,
    /** Tapped on the compat chip: re-opens the compatibility-mode details banner. */
    onCompatClick: () -> Unit = {},
    /** Plugin-contributed toolbar actions (the `mainToolbar` place), rendered just before Run. Empty by
     *  default — built-in chrome stays native; this is the seam a plugin adds a button through. */
    pluginActions: List<UiActionItem> = emptyList(),
    onPluginAction: (String) -> Unit = {},
    /** Plugin actions for the ⋯ menu (the `mainToolbar.overflow` place), in both the compact and the wide bar. */
    overflowPluginActions: List<UiActionItem> = emptyList(),
    onOverflowPluginAction: (String) -> Unit = {},
    compact: Boolean = false,
    /** Enters zen mode from the ⋯ menu; null leaves the item out. */
    onZenMode: (() -> Unit)? = null,
    /** Whether Claude is connected to the project over the MCP link; anything but Off shows a chip. */
    claudeLink: ClaudeLinkStatus = ClaudeLinkStatus.Off,
    /** Opens the "Use with Claude" screen, from the ⋯ menu and the chip; null where this build has no such screen. */
    onUseWithClaude: (() -> Unit)? = null,
) {
    val dim = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
    // On a desktop window with a custom title bar, the wide bar IS the title bar (IntelliJ's main toolbar):
    // its empty space drags the window, and it leaves room for the native window controls.
    val titleBar = if (compact) null else claimWindowTitleBar(TopBarHeight)
    Surface(
        modifier = Modifier.fillMaxWidth().then(titleBar?.run { Modifier.titleBarArea() } ?: Modifier),
        color = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 2.dp,
    ) {
        Row(
            Modifier.fillMaxWidth().height(TopBarHeight).padding(
                start = when {
                    compact -> 12.dp
                    titleBar != null && titleBar.startInset > 0.dp -> titleBar.startInset
                    else -> 0.dp
                },
                end = 12.dp + (titleBar?.endInset ?: 0.dp),
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
        ) {
            // The back arrow leads, then the sidebar toggle. Whichever comes first is centred over the left
            // tool-window stripe below, so the bar's first button caps that column.
            val firstButton: @Composable () -> Unit = {
                if (onBack != null) BackButton(onBack) else SidebarToggleButton(navFraction, onToggleNav)
            }
            if (compact || (titleBar != null && titleBar.startInset > 0.dp)) {
                // After the traffic lights the button can no longer sit over the stripe; it just follows them.
                firstButton()
            } else {
                Box(Modifier.width(ToolStripeWidth), contentAlignment = Alignment.Center) { firstButton() }
            }
            if (onBack != null) SidebarToggleButton(navFraction, onToggleNav)
            // IntelliJ's project widget: the project's tile beside its name. The phone's bar has no room for it.
            if (!compact) ProjectTile(projectName, size = 24.dp, radius = 6.dp)
            // The name takes the flexible middle and truncates — the right-hand cluster keeps its size.
            Text(
                projectName,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (compatibilityMode) CompatModeChip(compact = compact, onClick = onCompatClick)
            if (onUseWithClaude != null) ClaudeLinkChip(claudeLink, compact = compact, onClick = onUseWithClaude)
            IndexStatusChip(indexStatus, compact = compact, onClick = onIndexClick)
            // Save/undo/redo stay inline wherever a keyboard can't be assumed. A desktop window has one, so the
            // shortcuts and the tab's unsaved dot cover them there. A phone or tablet keeps them even while a
            // mouse drives it (DeX, an external display): the pointer says nothing about a keyboard, and keying
            // this off the last pointer event made the buttons blink out on every mouse move (#1735).
            val inlineEditActions = compact || isMobilePlatform || touchInput
            // Accent-tinted while there are unsaved changes; saves the active tab (Cmd/Ctrl-S also works).
            if (inlineEditActions) {
                IconButtonCa(CaIcons.save, stringResource(Res.string.save), onSave, active = hasUnsavedChanges)
            }
            if (compact) {
                // Save · Undo · Redo · Run are the prioritized inline actions even on a phone — one tap away,
                // never buried. Everything else (find, reformat, palette, inlay hints, console, preview, the AI
                // panel, and the build-variant switcher) collapses into the single ⋯ overflow menu.
                if (hasActiveFile) {
                    IconButtonCa(CaIcons.undo, stringResource(Res.string.undo), onUndo, tint = if (canUndo) null else dim)
                    IconButtonCa(CaIcons.redo, stringResource(Res.string.redo), onRedo, tint = if (canRedo) null else dim)
                }
                PluginToolbarActions(pluginActions, dim, onPluginAction)
                RunControl(runTasks, onPickTask, selectedRunTask, currentFileRunTask, compact = true)
                EditorOverflowMenu(
                    onOpenPalette = onOpenPalette,
                    hasActiveFile = hasActiveFile,
                    onFind = onFind,
                    onReformat = onReformat,
                    onOptimizeImports = onOptimizeImports,
                    onLocalHistory = onLocalHistory,
                    inlayHintsOn = inlayHintsOn,
                    onToggleInlayHints = onToggleInlayHints,
                    consoleOpen = consoleOpen,
                    onToggleConsole = onToggleConsole,
                    showPreview = showPreview,
                    onPreview = onPreview,
                    rightToolIconId = rightToolIconId,
                    rightToolTitle = rightToolTitle,
                    rightToolOpen = rightToolOpen,
                    onToggleRightTool = onToggleRightTool,
                    activeVariant = activeVariant,
                    variants = variants,
                    onPickVariant = onPickVariant,
                    onZenMode = onZenMode,
                    onUseWithClaude = onUseWithClaude,
                    pluginActions = overflowPluginActions,
                    onPluginAction = onOverflowPluginAction,
                )
            } else {
                // IntelliJ-lean: the bar keeps what has no other home. Undo/redo stay inline only where there may
                // be no keyboard (see inlineEditActions); the console and preview toggles live on the left stripe
                // and the breadcrumb row; find, reformat, imports and inlay hints move into the ⋯ menu below.
                if (inlineEditActions && hasActiveFile) {
                    IconButtonCa(CaIcons.undo, stringResource(Res.string.undo), onUndo, tint = if (canUndo) null else dim)
                    IconButtonCa(CaIcons.redo, stringResource(Res.string.redo), onRedo, tint = if (canRedo) null else dim)
                }
                IconButtonCa(CaIcons.command, stringResource(Res.string.edchrome_command_palette), onOpenPalette)
                PluginToolbarActions(pluginActions, dim, onPluginAction)
                RunCluster(activeVariant, variants, onPickVariant, runTasks, onPickTask, selectedRunTask, currentFileRunTask)
                if (rightToolInBar && rightToolIconId != null) {
                    IconButtonCa(actionIcon(rightToolIconId), rightToolTitle, onToggleRightTool, Modifier.busyRing(rightToolBusy), active = rightToolOpen)
                }
                if (hasActiveFile || overflowPluginActions.isNotEmpty()) {
                    EditorOverflowMenu(
                        onOpenPalette = onOpenPalette,
                        hasActiveFile = hasActiveFile,
                        onFind = onFind,
                        onReformat = onReformat,
                        onOptimizeImports = onOptimizeImports,
                    onLocalHistory = onLocalHistory,
                        inlayHintsOn = inlayHintsOn,
                        onToggleInlayHints = onToggleInlayHints,
                        consoleOpen = consoleOpen,
                        onToggleConsole = onToggleConsole,
                        showPreview = showPreview,
                        onPreview = onPreview,
                        rightToolIconId = null,
                        rightToolTitle = rightToolTitle,
                        rightToolOpen = rightToolOpen,
                        onToggleRightTool = onToggleRightTool,
                        activeVariant = null,
                        variants = variants,
                        onPickVariant = onPickVariant,
                        editOnly = true,
                        onZenMode = onZenMode,
                        onUseWithClaude = onUseWithClaude,
                        pluginActions = overflowPluginActions,
                        onPluginAction = onOverflowPluginAction,
                    )
                }
            }
        }
    }
}

/** Height of the editor's top bar (and, on a desktop window with a custom title bar, of the title bar). */
private val TopBarHeight = 52.dp

/** The top bar's back arrow: leaves the project for the project list (the host confirms first). */
@Composable
private fun BackButton(onClick: () -> Unit) {
    IconButtonCa(CaIcons.arrowLeft, stringResource(Res.string.action_close_project), onClick)
}

/**
 * The navigator toggle: a **miniature of the screen** whose drawer pane grows and tints accent exactly in
 * step with the real drawer ([fraction] 0→1) — the divider is the drawer's edge, so a swipe drags the icon
 * live and a toggle glides it. Drawn in the draw phase off a deferred [fraction] read: per-frame drawer
 * movement invalidates only this canvas, never recomposing the bar.
 */
@Composable
fun SidebarToggleButton(fraction: () -> Float, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interaction = remember { MutableInteractionSource() }
    val outline = MaterialTheme.colorScheme.onSurfaceVariant
    val accent = MaterialTheme.colorScheme.primary
    val toggleNavLabel = stringResource(Res.string.edchrome_toggle_navigator)
    Box(
        modifier
            .size(34.dp)
            .pressScale(interaction)
            .clickable(interaction, indication = null, onClick = onClick)
            .semantics { contentDescription = toggleNavLabel },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(width = 19.dp, height = 15.dp)) {
            val f = fraction().coerceIn(0f, 1f)
            val stroke = 1.5.dp.toPx()
            val inset = stroke / 2f
            val corner = CornerRadius(3.5.dp.toPx())
            // The divider = the drawer's edge: rides right as the drawer opens (a stylized travel, not
            // the literal screen ratio, so the glyph stays legible at 19px).
            val divider = inset + (size.width - 2 * inset) * (0.34f + 0.30f * f)
            val frame = Path().apply {
                addRoundRect(
                    RoundRect(
                        inset,
                        inset,
                        size.width - inset,
                        size.height - inset,
                        corner
                    )
                )
            }
            clipPath(frame) {
                drawRect(
                    color = lerp(outline.copy(alpha = 0.32f), accent, f),
                    topLeft = Offset(inset, inset),
                    size = Size(divider - inset, size.height - 2 * inset),
                )
            }
            drawRoundRect(
                color = outline,
                topLeft = Offset(inset, inset),
                size = Size(size.width - 2 * inset, size.height - 2 * inset),
                cornerRadius = corner,
                style = Stroke(stroke),
            )
            drawLine(outline, Offset(divider, inset), Offset(divider, size.height - inset), stroke)
        }
    }
}

/** Renders the plugin-contributed toolbar actions (the `mainToolbar` action place). Disabled actions are
 *  tinted muted; clicking routes the action id back to the host, which runs it through the registry. */
@Composable
private fun PluginToolbarActions(
    actions: List<UiActionItem>,
    dim: Color,
    onAction: (String) -> Unit
) {
    actions.forEach { a ->
        IconButtonCa(
            actionIcon(a.iconId),
            a.text,
            onClick = { if (a.enabled) onAction(a.id) },
            tint = if (a.enabled) null else dim,
        )
    }
}

/**
 * The compact-bar overflow: a ⋯ button opening a dropdown of the secondary controls that don't fit inline on
 * a phone (find, reformat, optimize imports, command palette, the AI panel, inlay-hint toggle, build console,
 * Compose preview, and the build-variant/flavor switcher). The primary edit actions (save · undo · redo · run)
 * stay inline, so they aren't here. Toggled items show their on-state in the accent color; the build variant
 * opens a flyout submenu of the module's variants.
 */
@Composable
private fun EditorOverflowMenu(
    onOpenPalette: () -> Unit,
    hasActiveFile: Boolean,
    onFind: () -> Unit,
    onReformat: () -> Unit,
    onOptimizeImports: () -> Unit,
    onLocalHistory: (() -> Unit)?,
    inlayHintsOn: Boolean,
    onToggleInlayHints: () -> Unit,
    consoleOpen: Boolean,
    onToggleConsole: () -> Unit,
    showPreview: Boolean,
    onPreview: () -> Unit,
    /** The AI panel (a RIGHT-anchored tool window). Null icon = no such plugin, so the item is omitted. */
    rightToolIconId: String?,
    rightToolTitle: String,
    rightToolOpen: Boolean,
    onToggleRightTool: () -> Unit,
    /** Active build variant, or null for a non-Android project (then the variant submenu is omitted). */
    activeVariant: String?,
    variants: () -> List<String>,
    onPickVariant: (String) -> Unit,
    /** The wide bar's menu: only the file's edit actions and inlay hints, since everything else is inline there
     *  or has its own place (the stripe's console toggle, the breadcrumb row's view switch). */
    editOnly: Boolean = false,
    onZenMode: (() -> Unit)? = null,
    /** Opens the "Use with Claude" screen. Kept in the wide menu too: the editor has no other way there. */
    onUseWithClaude: (() -> Unit)? = null,
    /** What plugins placed in this menu (`mainToolbar.overflow`), as their own group after the tools. */
    pluginActions: List<UiActionItem> = emptyList(),
    onPluginAction: (String) -> Unit = {},
) {
    var open by remember { mutableStateOf(false) }
    // The variant list scans the module, so it's fetched only when its submenu opens. Both the menu and the
    // submenu reset closed whenever the ⋯ menu is re-opened (`remember(open)`).
    var variantsOpen by remember(open) { mutableStateOf(false) }
    var variantItems by remember(open) { mutableStateOf(emptyList<String>()) }
    Box {
        IconButtonCa(CaIcons.ellipsis, stringResource(Res.string.edchrome_more_actions), { open = true })
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }, iconsTrailing = true) {
            if (hasActiveFile) {
                OverflowItem(CaIcons.search, stringResource(Res.string.edchrome_find_replace)) { open = false; onFind() }
                OverflowItem(CaIcons.braces, stringResource(Res.string.edchrome_reformat_code)) { open = false; onReformat() }
                OverflowItem(CaIcons.layers, stringResource(Res.string.edchrome_optimize_imports)) { open = false; onOptimizeImports() }
                if (onLocalHistory != null) {
                    OverflowItem(CaIcons.clock, stringResource(Res.string.edchrome_local_history)) { open = false; onLocalHistory() }
                }
            }
            // Three groups, set apart by dividers: what acts on the code, the tools around it, and the view.
            val toolsShown = !editOnly || rightToolIconId != null || onUseWithClaude != null
            if (hasActiveFile && toolsShown) OverflowMenuDivider()
            if (!editOnly) OverflowItem(CaIcons.command, stringResource(Res.string.edchrome_command_palette)) { open = false; onOpenPalette() }
            // The AI assistant panel — a toggle, its on-state accented like the other tool windows.
            if (rightToolIconId != null) {
                OverflowItem(actionIcon(rightToolIconId), rightToolTitle, active = rightToolOpen) {
                    open = false; onToggleRightTool()
                }
            }
            if (onUseWithClaude != null) OverflowItem(CaIcons.share, stringResource(Res.string.edchrome_use_with_claude)) {
                open = false; onUseWithClaude()
            }
            if (pluginActions.isNotEmpty()) {
                if (hasActiveFile || toolsShown) OverflowMenuDivider()
                pluginActions.forEach { a ->
                    OverflowItem(actionIcon(a.iconId), a.text, enabled = a.enabled) { open = false; onPluginAction(a.id) }
                }
            }
            if (hasActiveFile || toolsShown) OverflowMenuDivider()
            OverflowItem(
                CaIcons.eye,
                if (inlayHintsOn) stringResource(Res.string.edchrome_hide_inlay_hints) else stringResource(Res.string.edchrome_show_inlay_hints),
                active = inlayHintsOn,
            ) { open = false; onToggleInlayHints() }
            if (!editOnly) OverflowItem(CaIcons.terminal, stringResource(Res.string.edchrome_build_console), active = consoleOpen) {
                open = false; onToggleConsole()
            }
            if (showPreview && !editOnly) OverflowItem(CaIcons.image, stringResource(Res.string.edchrome_compose_preview)) {
                open = false; onPreview()
            }
            if (hasActiveFile && onZenMode != null) OverflowItem(CaIcons.expand, stringResource(Res.string.zen_mode)) {
                open = false; onZenMode()
            }
            // The build-variant (flavor) switcher — a flyout submenu of the module's variants, shown only for an
            // Android module (a non-null active variant). Picking one closes the whole menu.
            if (activeVariant != null) {
                OverflowMenuDivider()
                CaSubmenuItem(
                    label = "${stringResource(Res.string.edchrome_build_variant)}: $activeVariant",
                    icon = CaIcons.layers,
                    expanded = variantsOpen,
                    onExpandedChange = { want -> variantsOpen = want; if (want) variantItems = variants() },
                ) {
                    if (variantItems.isEmpty()) {
                        CaMenuItem(stringResource(Res.string.edchrome_no_variants), onClick = {}, enabled = false)
                    }
                    variantItems.forEach { v ->
                        CaMenuItem(
                            label = v,
                            onClick = { open = false; onPickVariant(v) },
                            selected = v == activeVariant,
                            trailing = if (v == activeVariant) ({ CaMenuCheck() }) else null,
                        )
                    }
                }
            }
        }
    }
}

/** A thin separator inside the overflow dropdown, grouping the build-variant switcher off from the actions. */
@Composable
private fun OverflowMenuDivider() {
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

@Composable
private fun OverflowItem(
    icon: ImageVector,
    label: String,
    active: Boolean = false,
    enabled: Boolean = true,
    /** The app command this row runs, for its shortcut hint. */
    shortcutFor: String? = null,
    onClick: () -> Unit,
) {
    CaMenuItem(
        label = label, onClick = onClick, icon = icon, enabled = enabled, selected = active,
        trailing = shortcutFor?.let { id -> { ShortcutHint(id) } },
    )
}

/**
 * A thin strip under the top bar driven by the shared `depsState`. While resolution runs it shows progress
 * (a newly-created project's template deps, an add, or a Retry); when resolution is idle but declared
 * dependencies are still unresolved it shows a persistent error banner with the reason + a Retry action —
 * the project-level error state (builds of the affected modules are blocked until it's cleared). Shows
 * everywhere in the app, so the user needn't stay on the Dependencies screen.
 */
@Composable
fun DepsProgressBar(state: DepsResolveState, onRetry: () -> Unit) {
    if (!state.resolving) {
        if (state.unresolved.isNotEmpty()) UnresolvedDepsBanner(state, onRetry)
        // Only when nothing actually failed: a real failure is the more urgent thing to say, and the
        // warning stays visible on the Dependencies screen either way.
        else if (state.warnings.isNotEmpty()) ArtifactlessDepsBanner(state)
        return
    }
    var expanded by remember { mutableStateOf(false) }
    GlassSurface(modifier = Modifier.fillMaxWidth(), material = GlassMaterial.Regular) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(CaIcons.pkg, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                Text(
                    state.message.ifBlank { stringResource(Res.string.edchrome_resolving_dependencies) },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(bottom = 4.dp),
                )
                // Expand to a live log of what the resolver is doing (POMs walked, artifacts downloaded).
                if (state.log.isNotEmpty()) {
                    IconButtonCa(
                        if (expanded) CaIcons.caretDown else CaIcons.caretRight,
                        if (expanded) stringResource(Res.string.edchrome_hide_resolution_details) else stringResource(Res.string.edchrome_show_resolution_details),
                        { expanded = !expanded }, boxSize = 24, iconSize = 14,
                    )
                }
            }
            if (state.fraction in 0.0..1.0) {
                LinearProgressIndicator(
                    progress = { state.fraction.toFloat() },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                )
            } else {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth().height(3.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
                )
            }
            AnimatedVisibility(expanded && state.log.isNotEmpty()) {
                val scroll = rememberScrollState()
                // Follow the tail as new lines stream in.
                LaunchedEffect(state.log.size) { scroll.scrollTo(scroll.maxValue) }
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 160.dp).padding(top = 8.dp)
                        .verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    for (line in state.log) {
                        Text(
                            line,
                            color = MaterialTheme.colorScheme.outline,
                            style = Ide.type.codeSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

/**
 * The counterpart to [UnresolvedDepsBanner] for declarations that resolved and gave nothing back: a
 * `pom`-packaged module with no artifact and no dependencies, whose real files hang off a Maven classifier.
 * Nothing failed, so there is no Retry to offer and no build to block; the point is simply that the
 * declaration reads as healthy while contributing nothing, which the user has no other way to notice.
 */
@Composable
private fun ArtifactlessDepsBanner(state: DepsResolveState) {
    var expanded by remember { mutableStateOf(false) }
    val n = state.warnings.size
    GlassSurface(modifier = Modifier.fillMaxWidth(), material = GlassMaterial.Regular) {
        Column(
            Modifier.fillMaxWidth()
                .background(Ide.colors.warning.copy(alpha = 0.08f))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(CaIcons.warning, null, Modifier.size(16.dp), tint = Ide.colors.warning)
                Column(Modifier.weight(1f)) {
                    Text(
                        pluralStringResource(Res.plurals.edchrome_empty_dependencies, n, n),
                        color = Ide.colors.warning,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        state.warnings.first().coordinate,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = Ide.type.codeSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButtonCa(
                    if (expanded) CaIcons.caretDown else CaIcons.caretRight,
                    if (expanded) stringResource(Res.string.edchrome_hide_unresolved_dependencies) else stringResource(Res.string.edchrome_show_unresolved_dependencies),
                    { expanded = !expanded }, boxSize = 24, iconSize = 14,
                )
            }
            AnimatedVisibility(expanded) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 200.dp).padding(top = 8.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (w in state.warnings) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(
                                w.coordinate,
                                color = MaterialTheme.colorScheme.onSurface,
                                style = Ide.type.codeSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${w.message}  ·  ${w.module}",
                                color = MaterialTheme.colorScheme.outline,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * The persistent "dependencies couldn't be resolved" banner — the project error state. Surfaces the count
 * and the (heuristic) reason inline, expands to the per-dependency list, and offers Retry (re-resolve once
 * the network is back). Builds of the affected modules are refused by the engine while this is showing.
 */
@Composable
private fun UnresolvedDepsBanner(state: DepsResolveState, onRetry: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val n = state.unresolved.size
    GlassSurface(modifier = Modifier.fillMaxWidth(), material = GlassMaterial.Regular) {
        Column(
            Modifier.fillMaxWidth()
                .background(MaterialTheme.colorScheme.error.copy(alpha = 0.08f))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(CaIcons.error, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                Column(Modifier.weight(1f)) {
                    Text(
                        pluralStringResource(Res.plurals.edchrome_unresolved_dependencies, n, n),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        state.unresolved.first().reason, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                // Retry: re-resolve the declared set (cache-first; recovers once the network is back).
                Row(
                    Modifier.background(
                        MaterialTheme.colorScheme.error.copy(alpha = 0.16f),
                        RoundedCornerShape(Ca.radius.pill)
                    )
                        .clickable(onClick = onRetry).padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(CaIcons.refresh, stringResource(Res.string.retry), Modifier.size(13.dp), tint = MaterialTheme.colorScheme.error)
                    Text(
                        stringResource(Res.string.retry),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                IconButtonCa(
                    if (expanded) CaIcons.caretDown else CaIcons.caretRight,
                    if (expanded) stringResource(Res.string.edchrome_hide_unresolved_dependencies) else stringResource(Res.string.edchrome_show_unresolved_dependencies),
                    { expanded = !expanded }, boxSize = 24, iconSize = 14,
                )
            }
            AnimatedVisibility(expanded) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 200.dp).padding(top = 8.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (u in state.unresolved) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(
                                u.coordinate,
                                color = MaterialTheme.colorScheme.onSurface,
                                style = Ide.type.codeSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${u.reason}  ·  ${u.module}",
                                color = MaterialTheme.colorScheme.outline,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The Run button + a dropdown to pick which task to run/assemble (with a search box once the list grows). */
/**
 * The wide bar's run group, IntelliJ's run widget: the build variant (Android modules only) and Run in one
 * container, split by a hairline, so they read as one control instead of two loose buttons.
 */
@Composable
private fun RunCluster(
    activeVariant: String?,
    variants: () -> List<String>,
    onPickVariant: (String) -> Unit,
    runTasks: () -> List<RunTaskOption>,
    onPickTask: (RunTaskOption) -> Unit,
    selected: RunTaskOption?,
    currentFile: RunTaskOption?,
) {
    Row(
        Modifier.clip(RoundedCornerShape(Ca.radius.sm)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (activeVariant != null) {
            VariantChip(activeVariant, variants, onPickVariant, compact = false)
            Box(Modifier.width(1.dp).height(18.dp).background(MaterialTheme.colorScheme.outlineVariant))
        }
        RunControl(runTasks, onPickTask, selected, currentFile, compact = false)
    }
}

/**
 * Run, and the picker of what to run. With nothing [selected] yet the button opens the picker; once a task has run
 * (picked here or started from an editor run mark) the button runs it again, IntelliJ's selected configuration, and
 * a chevron beside it opens the picker.
 *
 * The picker leads with a "Current File" row while the focused file runs something ([currentFile], its `main` or
 * its tests). Selected, it stays the button's task from file to file, each Run starting the file then open.
 */
@Composable
private fun RunControl(
    tasks: () -> List<RunTaskOption>,
    onPickTask: (RunTaskOption) -> Unit,
    selected: RunTaskOption?,
    currentFile: RunTaskOption?,
    compact: Boolean = false,
) {
    val currentFileSelected = RunGutter.isCurrentFile(selected)
    // The row is built here, under a label in the user's language; a remembered one keeps only its id.
    val currentFileRow = RunTaskOption(RunGutter.CURRENT_FILE, stringResource(Res.string.run_current_file), "run")
    val selectedLabel = if (currentFileSelected) currentFileRow.label else selected?.label
    var open by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var items by remember { mutableStateOf(emptyList<RunTaskOption>()) }
    val interaction = remember { MutableInteractionSource() }
    val keyboard = LocalSoftwareKeyboardController.current
    Box {
        // The task list is resolved lazily here (it scans sources), not on every recomposition. `keyboard.hide()`
        // drops any editor keyboard so the task list isn't covered; the search field stays unfocusable until
        // tapped (below) so the menu's focusable popup can't auto-focus it and pop the keyboard on open. A
        // selected task the picker does not list (a gutter run of one `main`) stays on top, so it can be re-picked;
        // one remembered for a project that was at this path before is dropped (RunGutter.stillApplies).
        // tasks() runs on Dispatchers.Default: right after a project opens it scans every source file for a `main`
        // and can wait on the Kotlin parser lock the indexer holds, which froze the UI when it ran on the tap.
        val scope = rememberCoroutineScope()
        // Detection parses the module's sources; whatever goes wrong there leaves an empty menu, never a crash
        // (an exception here is rethrown on the main thread by the launch below).
        suspend fun listTasks(): List<RunTaskOption> = withContext(Dispatchers.Default) {
            try {
                tasks()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            }
        }
        fun showMenu(listed: List<RunTaskOption>) {
            val pinned = when {
                // Offered while the focused file runs something, and kept (disabled) while it is the selection.
                currentFile != null || currentFileSelected -> listOf(currentFileRow)
                selected == null || listed.any { it.id == selected.id } || !RunGutter.stillApplies(selected, listed) -> emptyList()
                else -> listOf(selected)
            }
            // A gutter run stays re-pickable under "Current File" too, unless that row already runs the same thing.
            val gutterRun = selected?.takeIf {
                currentFile != null && !currentFileSelected && it.id != currentFile.id &&
                    listed.none { l -> l.id == it.id } && RunGutter.stillApplies(it, listed)
            }
            items = pinned + listOfNotNull(gutterRun) + listed
            open = true
        }
        val openMenu: () -> Unit = {
            keyboard?.hide(); query = ""
            scope.launch { showMenu(listTasks()) }
        }
        // A remembered task that no longer applies would only fail ("No module 'app'"): pick from the list instead.
        val runSelected: () -> Unit = {
            keyboard?.hide()
            // "Current File" needs no task list to know it applies: the focused file runs something or it doesn't.
            if (currentFileSelected && currentFile != null) onPickTask(currentFileRow)
            else scope.launch {
                val listed = listTasks()
                if (selected != null && !currentFileSelected && RunGutter.stillApplies(selected, listed)) onPickTask(selected)
                else { query = ""; showMenu(listed) }
            }
        }
        val runLabel = stringResource(Res.string.run)
        val chooseLabel = stringResource(Res.string.run_choose_task)
        val cleanLabel = stringResource(Res.string.run_clean_project)
        val cleanHint = stringResource(Res.string.run_clean_project_hint)
        if (compact) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButtonCa(
                    CaIcons.play,
                    if (selectedLabel != null) "$runLabel $selectedLabel" else runLabel,
                    onClick = runSelected,
                    tint = MaterialTheme.colorScheme.primary,
                )
                if (selected != null) {
                    IconButtonCa(CaIcons.chevronDown, chooseLabel, onClick = openMenu, iconSize = 14, boxSize = 34,
                        modifier = Modifier.width(18.dp))
                }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.height(34.dp)
                        .clip(RoundedCornerShape(Ca.radius.sm))
                        .pressScale(interaction)
                        .clickable(interaction, indication = null, onClick = runSelected)
                        .padding(start = 10.dp, end = if (selected != null) 4.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(CaIcons.play, runLabel, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(
                        selectedLabel ?: runLabel,
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 180.dp),
                    )
                }
                if (selected != null) {
                    IconButtonCa(CaIcons.chevronDown, chooseLabel, onClick = openMenu, iconSize = 16, boxSize = 34,
                        modifier = Modifier.width(26.dp), tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        CaDropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
        ) {
            if (items.size > 3) {
                val searchFocus = remember { FocusRequester() }
                // The field is NOT focusable until the user taps it (`canFocus = searchTapped`), so the
                // menu's focusable popup can't auto-focus it on open and raise the keyboard. Reset each time
                // the menu opens. Tapping the box activates it and requests focus → the keyboard shows then.
                var searchTapped by remember(open) { mutableStateOf(false) }
                LaunchedEffect(searchTapped) { if (searchTapped) runCatching { searchFocus.requestFocus() } }
                Box(
                    Modifier.padding(horizontal = 10.dp, vertical = 6.dp).width(240.dp)
                        .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(Ca.radius.sm))
                        .clickable { searchTapped = true }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    if (query.isEmpty()) Text(
                        stringResource(Res.string.edchrome_search_tasks),
                        color = MaterialTheme.colorScheme.outline,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth()
                            .focusRequester(searchFocus)
                            .focusProperties { canFocus = searchTapped },
                    )
                    // Until activated the field can't take focus, yet it still swallows the tap, so the box's
                    // clickable never saw a tap on the text itself. This shield catches it instead.
                    if (!searchTapped) Box(Modifier.matchParentSize().clickable { searchTapped = true })
                }
            }
            val filtered = items.filter {
                query.isBlank() || it.label.contains(query, ignoreCase = true) || it.group.contains(
                    query,
                    ignoreCase = true
                )
            }
            if (items.isEmpty()) {
                CaMenuItem(stringResource(Res.string.edchrome_nothing_to_run), onClick = {}, enabled = false)
            }
            if (filtered.isEmpty()) {
                CaMenuItem(stringResource(Res.string.edchrome_no_matching_tasks), onClick = {}, enabled = false)
            }
            // The list scrolls on its own under the pinned search box. Without this the capped Column squeezed the
            // rows past 320dp to zero height, and the menu's own scroll never saw them.
            val listScroll = rememberScrollState()
            LaunchedEffect(query) { listScroll.scrollTo(0) }
            Box(Modifier.heightIn(max = 320.dp)) {
                Column(Modifier.verticalScroll(listScroll)) {
                    filtered.forEach { task ->
                        val isCurrentFile = RunGutter.isCurrentFile(task)
                        val isClean = task.id == RunGutter.CLEAN_PROJECT
                        CaMenuItem(
                            label = if (isClean) cleanLabel else task.label,
                            onClick = { open = false; onPickTask(task) },
                            // The group is a lowercase task category ("run", "build"). Under "Run app" it only
                            // repeats the label's first word, so it shows when it says something the label does not.
                            // "Current File" says what it would run now.
                            supporting = when {
                                isCurrentFile -> currentFile?.takeUnless(RunGutter::isUnnamed)?.label
                                isClean -> cleanHint
                                else -> task.group.takeUnless { task.label.startsWith(it, ignoreCase = true) }
                            },
                            enabled = !isCurrentFile || currentFile != null,
                            selected = task.id == selected?.id,
                            // Accented rather than the usual row tint: the glyph is what says "this runs".
                            leading = {
                                Icon(
                                    if (isClean) CaIcons.trash else CaIcons.play,
                                    null,
                                    Modifier.size(CaMenuDefaults.IconSize),
                                    tint = if (isClean) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                                )
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * The active build-variant switcher: a `⌥ layers` chip showing the current variant (e.g. `debug`), opening a
 * dropdown of the module's variants. Picking one re-points the editor's analysis classpath and the Run/assemble
 * default. Shown only for an Android module (a non-empty [variants]); [label] is the current active variant.
 */
@Composable
private fun VariantChip(
    label: String,
    variants: () -> List<String>,
    onPick: (String) -> Unit,
    compact: Boolean = false,
) {
    var open by remember { mutableStateOf(false) }
    var items by remember { mutableStateOf(emptyList<String>()) }
    val interaction = remember { MutableInteractionSource() }
    val keyboard = LocalSoftwareKeyboardController.current
    val openMenu = { keyboard?.hide(); items = variants(); open = true }
    Box {
        Row(
            Modifier.height(34.dp)
                .clip(RoundedCornerShape(Ca.radius.sm))
                .pressScale(interaction)
                .clickable(interaction, indication = null, onClick = openMenu)
                .padding(horizontal = if (compact) 6.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                CaIcons.layers,
                stringResource(Res.string.edchrome_build_variant),
                Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!compact) Text(
                label,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Icon(CaIcons.caretDown, null, Modifier.size(12.dp), tint = MaterialTheme.colorScheme.outline)
        }
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (items.isEmpty()) {
                CaMenuItem(stringResource(Res.string.edchrome_no_variants), onClick = {}, enabled = false)
            }
            items.forEach { v ->
                CaMenuItem(
                    label = v,
                    onClick = { open = false; onPick(v) },
                    selected = v == label,
                    trailing = if (v == label) ({ CaMenuCheck() }) else null,
                )
            }
        }
    }
}

/**
 * An amber pill marking that the project was imported from Gradle and runs in compatibility mode. Always
 * present while such a project is open (so the limitation is never out of sight); tapping it re-opens the
 * details banner. Collapses to an icon-only chip on a phone.
 */
@Composable
private fun CompatModeChip(compact: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Ca.radius.pill)
    Row(
        Modifier.clip(shape).clickable(onClick = onClick)
            .background(Ide.colors.warning.copy(alpha = 0.16f), shape)
            .padding(horizontal = if (compact) 6.dp else 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            CaIcons.warning,
            stringResource(Res.string.edchrome_gradle_compatibility_mode),
            Modifier.size(13.dp),
            tint = Ide.colors.warning
        )
        if (!compact) Text(
            stringResource(Res.string.edchrome_gradle_compat),
            color = Ide.colors.warning,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold
        )
    }
}

/**
 * A compact indexing indicator: accent spinner + percent while building, a faint check when ready. When
 * [onClick] is supplied the chip is tappable, opening the index-status dialog (what's being indexed).
 */
@Composable
fun IndexStatusChip(
    status: IndexUiStatus,
    compact: Boolean = false,
    onClick: (() -> Unit)? = null
) {
    val shape = RoundedCornerShape(Ca.radius.pill)
    // On a phone the idle "Indexed" chip is just clutter that crowds the Run button — show only while building.
    if (compact && !status.building) return
    val base = Modifier.clip(shape)
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
    if (status.building) {
        Row(
            base.background(MaterialTheme.colorScheme.primaryContainer, shape)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CircularProgressIndicator(
                Modifier.size(13.dp),
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 2.dp
            )
            val label =
                if (status.fraction in 0.0..1.0) stringResource(Res.string.edchrome_indexing_percent, (status.fraction * 100).toInt()) else stringResource(Res.string.edchrome_indexing)
            Text(
                label,
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium
            )
        }
    } else {
        Row(
            base.background(MaterialTheme.colorScheme.surfaceContainerHigh, shape).padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(CaIcons.check, null, Modifier.size(12.dp), tint = Ide.colors.success)
            Text(stringResource(Res.string.edchrome_indexed), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * Tabs strip (solid editor-bg): active tab gets an accent tint + border, a status dot (unsaved changes, or
 * whatever a [TabDecorationRegistry] contribution reports, such as the built-in error dot), a close icon. Each
 * tab opens a close-operations context menu on right-click (desktop) / long-press (touch). Rendered in a
 * [LazyRow] so a session with many open files only composes the tabs that are actually on screen.
 *
 * When the tabs overflow the strip a pinned down-chevron appears at the trailing edge (IntelliJ-style): it
 * opens a dropdown listing every open file so any of them — including those scrolled off-screen — can be
 * jumped to; picking one also scrolls its tab into view.
 */
@Composable
fun TabsStrip(
    openFiles: List<OpenFile>,
    activeIndex: Int,
    onSelect: (Int) -> Unit,
    onClose: (OpenFile) -> Unit,
    onCloseOthers: (OpenFile) -> Unit = {},
    onCloseToRight: (OpenFile) -> Unit = {},
    onCloseToLeft: (OpenFile) -> Unit = {},
    onCloseAll: () -> Unit = {},
    /** Handed to the tab-decoration producers, which read their state through it. Null draws the tabs with
     *  no decorations (the `@Preview` below, which has no engine to hand them). */
    backend: IdeBackend? = null,
    /** The strip's scroll position, hoistable by the host; it is also what the active tab is scrolled into
     *  view on. */
    state: LazyListState = rememberLazyListState(),
    /** Controls pinned at the strip's trailing end, after the overflow chevron (zen mode's exit). */
    trailing: (@Composable RowScope.() -> Unit)? = null,
    /** Whether this strip's pane is the one the user is in. With the editor split, the other panes' active
     *  tabs are drawn quieter, so the one that takes the keys stands out. */
    focused: Boolean = true,
    /** The editor pane this strip belongs to: its tabs can be dragged out to another pane or a pane's edge
     *  (see [LocalEditorTabDrag]). Null: no dragging. */
    dragPaneId: Int? = null,
    /** More rows for a tab's context menu after the close ones (the editor's split actions). */
    tabMenuActions: (@Composable (OpenFile) -> List<TabMenuAction>)? = null,
) {
    if (openFiles.isEmpty()) {
        // An empty pane still shows its trailing controls (the layout menu), on a strip of the usual height.
        if (trailing != null) {
            Row(
                Modifier.fillMaxWidth().height(40.dp).padding(vertical = 4.dp).background(Ide.colors.editorBg)
                    .then(if (dragPaneId != null) Modifier.editorPaneStripDropArea(dragPaneId) else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Spacer(Modifier.weight(1f))
                trailing()
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
        }
        return
    }

    // The chevron only earns its place when the tabs actually spill past the strip's width.
    val overflowing = state.canScrollForward || state.canScrollBackward
    // Keep the active tab on screen: a newly opened file's tab is appended past the trailing edge, and
    // activating a file that is already open (a jump to a declaration, the overflow menu, closing the tab in
    // front) can select one scrolled well out of view. A tab that is already fully visible is left alone, so
    // tapping a tab never shifts the strip under the finger.
    LaunchedEffect(activeIndex, openFiles.size) {
        if (activeIndex in openFiles.indices) state.revealItem(activeIndex)
    }

    Row(
        Modifier
            .fillMaxWidth()
            .height(40.dp)
            .padding(vertical = 4.dp)
            .background(Ide.colors.editorBg)
            .then(if (dragPaneId != null) Modifier.editorPaneStripDropArea(dragPaneId) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LazyRow(
            Modifier.weight(1f).fillMaxHeight(),
            state = state,
            contentPadding = PaddingValues(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Keyed by the tab's stable unique id, NOT its path: two tabs can transiently share a path
            // (a re-point after rename/move, or a concurrent open on a slow device), and a duplicate LazyRow
            // key hard-crashes the measure pass — an id per tab makes that impossible (see OpenFile.tabId).
            itemsIndexedKeyed(openFiles, key = { _, f -> f.tabId }) { index, file ->
                EditorTab(
                    // Fade a newly-opened tab in, fade a closed one out, and slide the rest into place — so
                    // opening/closing tabs animates instead of snapping (LazyRow item animation, keyed by tab id).
                    modifier = Modifier.animateItem(),
                    file = file,
                    active = index == activeIndex,
                    focusedStrip = focused,
                    dragPaneId = dragPaneId,
                    extraActions = tabMenuActions,
                    backend = backend,
                    canCloseOthers = openFiles.size > 1,
                    canCloseRight = index < openFiles.lastIndex,
                    canCloseLeft = index > 0,
                    onSelect = { onSelect(index) },
                    onClose = { onClose(file) },
                    onCloseOthers = { onCloseOthers(file) },
                    onCloseToRight = { onCloseToRight(file) },
                    onCloseToLeft = { onCloseToLeft(file) },
                    onCloseAll = onCloseAll,
                )
            }
        }
        if (overflowing) {
            // A hairline separates the pinned chevron from the scrolling tabs.
            Box(Modifier.fillMaxHeight(0.55f).width(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
            TabsOverflowMenu(openFiles, activeIndex, backend, onSelect)
        }
        trailing?.invoke(this)
    }
    // a hairline under the tabs
    Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
}

/**
 * The trailing overflow affordance: a down-chevron that drops a menu of every open file (file-type icon +
 * name, the active one accented, its status dot). [onSelect] jumps to the picked file by index.
 */
@Composable
private fun TabsOverflowMenu(
    openFiles: List<OpenFile>,
    activeIndex: Int,
    backend: IdeBackend?,
    onSelect: (Int) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.padding(horizontal = 4.dp)) {
        IconButtonCa(
            CaIcons.chevronDown,
            stringResource(Res.string.tab_open_files),
            onClick = { open = true },
            active = open,
            boxSize = 28,
            iconSize = 18,
        )
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            openFiles.forEachIndexed { index, file ->
                OpenFileMenuItem(file, active = index == activeIndex, backend = backend) {
                    open = false
                    onSelect(index)
                }
            }
        }
    }
}

/** One row of the open-files overflow menu: leading file-type glyph, name (accented + bold when active), and
 *  a trailing status dot, mirroring how the tab itself reads. */
@Composable
private fun OpenFileMenuItem(file: OpenFile, active: Boolean, backend: IdeBackend?, onClick: () -> Unit) {
    val decoration = tabDecoration(file, active, backend)
    DropdownMenuItem(
        text = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    file.name,
                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (file.modified || decoration != null) {
                    Spacer(Modifier.width(10.dp))
                    StatusDot(
                        dotColor(decoration),
                        decoration?.style ?: TabDotStyle.Filled,
                        decoration?.description,
                    )
                }
            }
        },
        leadingIcon = { TabFileIcon(file.name) },
        onClick = onClick,
    )
}

/** One tab. The row selects on click; right-click (desktop) or long-press (touch) opens the close menu. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EditorTab(
    file: OpenFile,
    active: Boolean,
    focusedStrip: Boolean,
    dragPaneId: Int?,
    extraActions: (@Composable (OpenFile) -> List<TabMenuAction>)?,
    backend: IdeBackend?,
    canCloseOthers: Boolean,
    canCloseRight: Boolean,
    canCloseLeft: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
    onCloseOthers: () -> Unit,
    onCloseToRight: () -> Unit,
    onCloseToLeft: () -> Unit,
    onCloseAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = MaterialTheme.colorScheme.primary
    var menuOpen by remember { mutableStateOf(false) }
    Box(modifier) {
        Row(
            Modifier
                .fillMaxHeight()
                .background(
                    color = when {
                        !active -> Color.Transparent
                        focusedStrip -> MaterialTheme.colorScheme.secondaryContainer
                        else -> MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    shape = RoundedCornerShape(Ca.radius.md)
                )
                .editorTabDragSource(dragPaneId?.let { DraggedTab(file.tabId, it, file.name) }) { menuOpen = false }
                .combinedClickable(onClick = onSelect, onLongClick = { menuOpen = true })
                .secondaryClickable { menuOpen = true }
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Leading file-type icon (same glyph/badge as the file tree), so a tab is identifiable at a glance.
            TabFileIcon(file.name)
            Spacer(Modifier.width(8.dp))
            Text(
                file.name,
                color = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            )
            TabStatusDot(file, active, backend)
            Box(
                Modifier.padding(start = 8.dp).size(16.dp).clickable { onClose() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    CaIcons.close,
                    stringResource(Res.string.close),
                    Modifier.size(12.dp),
                    tint = MaterialTheme.colorScheme.outline
                )
            }
        }
        CaDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            OverflowItem(CaIcons.close, stringResource(Res.string.close), shortcutFor = AppCommands.CLOSE_TAB) {
                menuOpen = false; onClose()
            }
            OverflowItem(
                CaIcons.close, stringResource(Res.string.tab_close_others), enabled = canCloseOthers,
                shortcutFor = AppCommands.CLOSE_OTHER_TABS,
            ) {
                menuOpen = false; onCloseOthers()
            }
            OverflowItem(CaIcons.chevronRight, stringResource(Res.string.tab_close_to_the_right), enabled = canCloseRight) {
                menuOpen = false; onCloseToRight()
            }
            OverflowItem(CaIcons.chevronLeft, stringResource(Res.string.tab_close_to_the_left), enabled = canCloseLeft) {
                menuOpen = false; onCloseToLeft()
            }
            OverflowItem(CaIcons.close, stringResource(Res.string.tab_close_all), shortcutFor = AppCommands.CLOSE_ALL_TABS) {
                menuOpen = false; onCloseAll()
            }
            val extra = extraActions?.invoke(file).orEmpty()
            if (extra.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
                for (action in extra) {
                    OverflowItem(action.icon, action.label, enabled = action.enabled, shortcutFor = action.shortcutFor) {
                        menuOpen = false; action.onClick()
                    }
                }
            }
        }
    }
}

/** One more row for a tab's context menu (see [TabsStrip]'s tabMenuActions). */
class TabMenuAction(
    val icon: ImageVector,
    val label: String,
    val shortcutFor: String? = null,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** Leading file-type icon for a tab (and the file switcher's rows): the same glyph/badge the file tree shows,
 *  resolved from the file name ([fileIconId]). Files are always leaves, so a Folder-shaped id collapses to its
 *  closed glyph. */
@Composable
fun TabFileIcon(name: String) {
    TreeIconImage(TreeIcons.resolve(fileIconId(name)), 15)
}

/**
 * A tab's status dot: the color and shape a contributed [TabDecoration] asks for (the built-in ones turn it
 * red while analysis left errors behind, cyan while the file changed on disk), amber while the file has
 * unsaved edits, absent otherwise.
 *
 * One dot covers every state rather than one dot each: a second colored dot in a 40dp tab reads as noise, so
 * a decoration takes the slot while it applies. The dot fades + scales while its slot (the dot *and* its
 * leading gap, so the tab smoothly grows/shrinks) expands/collapses, instead of the tab jumping to a new
 * width.
 */
@Composable
private fun TabStatusDot(file: OpenFile, active: Boolean, backend: IdeBackend?) {
    val decoration = tabDecoration(file, active, backend)
    val visible = file.modified || decoration != null
    val target = dotColor(decoration)
    val style = decoration?.style ?: TabDotStyle.Filled
    // Latched rather than read straight through: by the time the dot animates out its decoration is already
    // gone, and a red dot must not flick to the unsaved amber on its way off the tab.
    var drawn by remember { mutableStateOf(target to style) }
    LaunchedEffect(target, style, visible) { if (visible) drawn = target to style }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + expandHorizontally() + scaleIn(initialScale = 0.4f),
        exit = fadeOut() + shrinkHorizontally() + scaleOut(targetScale = 0.4f),
    ) {
        StatusDot(drawn.first, drawn.second, decoration?.description, Modifier.padding(start = 8.dp))
    }
}

/** The dot itself, filled for a state to act on and a ring for a standing one ([TabDotStyle]). [description]
 *  labels it for accessibility (a decoration supplies one; the unsaved dot is already conveyed by the save
 *  affordance in the top bar). */
@Composable
private fun StatusDot(
    color: Color,
    style: TabDotStyle,
    description: String?,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(Ca.radius.pill)
    Box(
        modifier
            .size(7.dp)
            .then(
                if (style == TabDotStyle.Outlined) Modifier.border(1.5.dp, color, shape)
                else Modifier.background(color, shape)
            )
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier)
    )
}

/** A decoration's themed tint, or the unsaved-changes amber when no decoration applies. */
@Composable
private fun dotColor(decoration: TabDecoration?): Color =
    if (decoration != null) resolveTint(decoration.tint) else Ide.colors.gitModified

/** The decoration for one tab, or null when the strip was given no backend to hand the producers. */
@Composable
private fun tabDecoration(file: OpenFile, active: Boolean, backend: IdeBackend?): TabDecoration? {
    if (backend == null) return null
    val ctx = remember(file, active, backend) { OpenTabDecorationContext(file, active, backend) }
    return TabDecorationRegistry.decorationFor(ctx)
}

/**
 * One open tab as its decoration producers see it. Every member reads through to the live [OpenFile], so the
 * counts follow the tab's session as analysis refreshes it (and shifts it in place between passes): the strip
 * re-decorates as diagnostics land, without observing the analysis daemon itself.
 */
internal class OpenTabDecorationContext(
    private val file: OpenFile,
    override val active: Boolean,
    override val backend: IdeBackend,
) : TabDecorationContext {
    override val path get() = file.path
    override val name get() = file.name
    override val modified get() = file.modified
    override val staleOnDisk get() = file.staleOnDisk
    override val diagnostics get() = file.session.diagnostics
    override val errorCount get() = diagnostics.count { it.severity == UiSeverity.Error }
    override val warningCount get() = diagnostics.count { it.severity == UiSeverity.Warning }
}

/** A recently used file offered on the empty editor: its [path], display [name], and [folder] relative to the project. */
class RecentFileEntry(val path: String, val name: String, val folder: String)

/**
 * The editor's empty state, shown in place of the code canvas when no tab is open: a start page with the ways
 * into the project (search everywhere, go to file, recent files, find in files, a new file, the project tree),
 * each with its shortcut, and the files used recently this session. The actions run the same app commands
 * their shortcuts do, so a tap on a phone and a key on a desktop go through one path.
 *
 * A rightward swipe anywhere here opens the navigator: the view is a horizontal scroll that consumes nothing
 * (same `reverseDirection` config the editor uses), so the drag leaks to the compact layout's [PushDrawer]
 * nested-scroll exactly as swiping the editor at its horizontal start does — finger-following, then settling.
 * Where there's no drawer (the expanded layout) it's an inert no-op.
 */
@Composable
fun NoOpenFilesView(
    modifier: Modifier = Modifier,
    recentFiles: List<RecentFileEntry> = emptyList(),
    onOpenRecent: (RecentFileEntry) -> Unit = {},
) {
    val drawerSwipe = rememberScrollableState { 0f }
    Box(
        modifier
            .background(Ide.colors.editorBg)
            .scrollable(drawerSwipe, Orientation.Horizontal, reverseDirection = true),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 32.dp).widthIn(max = 440.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.size(56.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(18.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(CaIcons.docText, null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(Res.string.edview_no_file_open_title),
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(Res.string.edview_no_file_open_hint),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(24.dp))
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                StartAction(CaIcons.search, stringResource(Res.string.edview_action_search), AppCommands.SEARCH_EVERYWHERE)
                StartAction(CaIcons.file, stringResource(Res.string.edview_action_go_to_file), AppCommands.GO_TO_FILE)
                StartAction(CaIcons.clock, stringResource(Res.string.edview_action_recent), AppCommands.RECENT_FILES)
                StartAction(CaIcons.code, stringResource(Res.string.edview_action_find), AppCommands.FIND_IN_FILES)
                StartAction(CaIcons.plus, stringResource(Res.string.edview_action_new_file), AppCommands.NEW_FILE)
                StartAction(CaIcons.folder, stringResource(Res.string.edview_action_project), AppCommands.TOGGLE_PROJECT)
            }
            if (recentFiles.isNotEmpty()) {
                Spacer(Modifier.height(20.dp))
                Text(
                    stringResource(Res.string.edview_recent_title),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                )
                recentFiles.forEach { f ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(RoundedCornerShape(Ca.radius.md))
                            .clickable { onOpenRecent(f) }.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                            TemplateGlyph(fileIconId(f.name), 16.dp, fallbackTint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(f.name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            f.folder, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/** One way into the project: a glyph, its name, and its shortcut; tapping it runs the app command [actionId]. */
@Composable
private fun StartAction(icon: ImageVector, label: String, actionId: String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(RoundedCornerShape(Ca.radius.md))
            .clickable { AppCommandHost.run(actionId) }.padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        ShortcutHint(actionId)
    }
}

@Preview
@Composable
fun TabsStripPreview() {
    val openFiles = listOf(
        OpenFile("Test", "Test.kt", ""),
        OpenFile("Second", "Second.kt", "")
    )
    CodeAssistTheme {
        TabsStrip(
            openFiles = openFiles,
            activeIndex = 0,
            onSelect = {},
            onClose = {}
        )
    }
}

/** Scope breadcrumb (solid): path segments; the last is primary/600, earlier ones secondary. As the caret
 *  moves the segments change — the row crossfades (and resizes) between states rather than snapping. */
@Composable
fun Breadcrumb(segments: List<String>) {
    // Rest at the END: the deepest segment (the file, the symbol at the caret) is the one worth reading, and in a
    // narrow bar beside the view-mode buttons it was the one cut off ("activity_main.xm"). The leading folders
    // scroll off instead, a swipe away.
    val scroll = rememberScrollState()
    LaunchedEffect(segments, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(
        Modifier
            .fillMaxWidth()
            .height(32.dp)
            .background(Ide.colors.editorBg)
            .horizontalScroll(scroll)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedContent(
            targetState = segments,
            transitionSpec = { fadeIn() togetherWith fadeOut() },
            label = "breadcrumb",
        ) { segs ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                segs.forEachIndexed { index, seg ->
                    val last = index == segs.lastIndex
                    Text(
                        seg,
                        color = if (last) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (last) FontWeight.SemiBold else FontWeight.Normal,
                    )
                    if (!last) Icon(
                        CaIcons.chevronRight,
                        null,
                        Modifier.size(13.dp),
                        tint = MaterialTheme.colorScheme.outline
                    )
                }
            }
        }
    }
}
