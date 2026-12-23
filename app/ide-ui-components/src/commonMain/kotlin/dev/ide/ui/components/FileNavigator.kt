package dev.ide.ui.components

import dev.ide.ui.generated.resources.expand
import dev.ide.ui.generated.resources.collapse
import dev.ide.ui.ext.NewFileTemplateRegistry
import dev.ide.ui.ext.NewFileTemplateRequest
import dev.ide.ui.expandedCaretTurn
import dev.ide.ui.itemsKeyed
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.draw.scale
import dev.ide.ui.theme.Motion
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import dev.ide.ui.platform.isMobilePlatform
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.GitStatus
import dev.ide.ui.backend.NodeKind
import dev.ide.ui.backend.PackageSegment
import dev.ide.ui.backend.TreeNode
import dev.ide.ui.backend.TreeViewMode
import dev.ide.ui.backend.defaultExpandedTreeIds
import dev.ide.ui.backend.UiMenuGroup
import dev.ide.ui.backend.UiMenuNode
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.icons.actionIcon
import dev.ide.ui.icons.TreeIcon
import dev.ide.ui.icons.TreeIcons
import dev.ide.ui.theme.resolveTint
import dev.ide.ui.platform.touchInput
import dev.ide.ui.platform.secondaryClickable
import dev.ide.ui.theme.Ca
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.modules
import dev.ide.ui.generated.resources.filetree_open_in_file_manager
import dev.ide.ui.generated.resources.filetree_import_files
import dev.ide.ui.generated.resources.filetree_change_view
import dev.ide.ui.generated.resources.filetree_scope_project
import dev.ide.ui.generated.resources.filetree_scope_all_files
import dev.ide.ui.generated.resources.filetree_more_actions
import dev.ide.ui.generated.resources.filetree_new_file
import dev.ide.ui.generated.resources.filetree_new_folder
import dev.ide.ui.generated.resources.filetree_expand_all
import dev.ide.ui.generated.resources.filetree_collapse_all
import dev.ide.ui.generated.resources.filetree_refresh
import dev.ide.ui.generated.resources.filetree_sort_by
import dev.ide.ui.generated.resources.filetree_sort_name
import dev.ide.ui.generated.resources.filetree_sort_type
import dev.ide.ui.generated.resources.filetree_settings_of
import dev.ide.ui.generated.resources.filetree_dependencies_of
import dev.ide.ui.generated.resources.filetree_share_node
import dev.ide.ui.generated.resources.filetree_actions_for
import dev.ide.ui.generated.resources.filetree_module_settings
import dev.ide.ui.generated.resources.filetree_dependencies
import dev.ide.ui.generated.resources.filetree_add_source_root
import dev.ide.ui.generated.resources.filetree_new
import dev.ide.ui.generated.resources.filetree_import_from_file_manager
import dev.ide.ui.generated.resources.filetree_export
import dev.ide.ui.generated.resources.filetree_reveal_in_file_manager
import dev.ide.ui.generated.resources.filetree_rename
import dev.ide.ui.generated.resources.filetree_move
import dev.ide.ui.generated.resources.filetree_convert_to_kotlin
import dev.ide.ui.generated.resources.filetree_copy
import dev.ide.ui.generated.resources.filetree_delete
import dev.ide.ui.generated.resources.filetree_aidl_file
import dev.ide.ui.generated.resources.filetree_java_class
import dev.ide.ui.generated.resources.filetree_kotlin_file
import dev.ide.ui.generated.resources.filetree_image_asset
import dev.ide.ui.generated.resources.filetree_resource_file
import dev.ide.ui.generated.resources.filetree_file
import dev.ide.ui.generated.resources.filetree_directory
import dev.ide.ui.generated.resources.filetree_new_in
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.isShiftPressed
import dev.ide.ui.backend.pathLeafName
import dev.ide.ui.generated.resources.filetree_cut
import dev.ide.ui.generated.resources.filetree_paste
import dev.ide.ui.generated.resources.filetree_duplicate
import dev.ide.ui.generated.resources.filetree_copy_path
import dev.ide.ui.generated.resources.filetree_copy_path_absolute
import dev.ide.ui.generated.resources.filetree_copy_path_relative
import dev.ide.ui.generated.resources.filetree_copy_name
import dev.ide.ui.generated.resources.filetree_copy_paths
import dev.ide.ui.generated.resources.filetree_move_to
import dev.ide.ui.generated.resources.filetree_copy_to
import dev.ide.ui.generated.resources.filetree_select_all
import dev.ide.ui.generated.resources.filetree_select
import dev.ide.ui.generated.resources.filetree_group_file_manager
import dev.ide.ui.generated.resources.filetree_group_organize
import dev.ide.ui.generated.resources.filetree_group_edit
import dev.ide.ui.generated.resources.filetree_drag_items
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dev.ide.ui.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * File navigator content: header + a module → source folder → package → file tree (caret toggles).
 * Surface-agnostic — it draws no background of its own so it reads correctly either as a persistent
 * pane (wrapped in a regular-glass [GlassSurface]) or as the left [PushDrawer] on phone. The caller
 * sizes it via [modifier] (e.g. `fillMaxSize()`).
 *
 * Icons come from the extensible [TreeIcons] registry keyed by [TreeNode.iconId]. Any directory row reveals
 * a `+` on hover (desktop) that creates a file there via [onNewFile]; on touch (and right-click) the row's
 * long-press menu carries a context-aware **New ▸** submenu — New File ([onNewFile]), New Directory
 * ([onNewFolder]), New Java Class / Kotlin File ([onNewSource], on Java/Kotlin source roots & packages), and
 * New Resource File ([onNewResource], on `res/`) — so you can create anything anywhere. The header carries the IntelliJ-style scope
 * dropdown (Project ⇄ All files, [mode]/[onModeChange]) and an overflow `⋮` menu with tree-wide actions
 * (New file/folder at the workspace root, Expand/Collapse all, Sort by name/type). The tree pane is also
 * pull-to-refresh: dragging it down re-reads the workspace from disk via [onRefreshTree].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileNavigator(
    root: TreeNode,
    moduleCount: Int,
    activePath: String?,
    onOpen: (TreeNode) -> Unit,
    modifier: Modifier = Modifier,
    /** Create a new file in [dirPath] (smart-scaffolded by extension; the name may be a nested path).
     *  [segments] is the package chain [dirPath] belongs to (empty outside a compacted package) so the
     *  dialog can offer a middle-level chip. */
    onNewFile: (dirPath: String, segments: List<PackageSegment>) -> Unit = { _, _ -> },
    /** Create a new folder in [dirPath] (the name may be a nested path); [segments] as in [onNewFile]. */
    onNewFolder: (dirPath: String, segments: List<PackageSegment>) -> Unit = { _, _ -> },
    /** Create a new Android XML resource for a `res/` node (the templated dialog). */
    onNewResource: (TreeNode) -> Unit = {},
    /** Open the Icon Manager scoped to a `res/` node, to add an image or vector asset there. */
    onNewImageAsset: (TreeNode) -> Unit = {},
    /** Create a new typed source file (Java class / Kotlin file) in [dirPath]; [segments] as in [onNewFile]. */
    onNewSource: (dirPath: String, lang: NewSourceLang, segments: List<PackageSegment>) -> Unit = { _, _, _ -> },
    onViewDependencies: (TreeNode) -> Unit = {},
    onConfigureModule: (TreeNode) -> Unit = {},
    /** Open the Add-Source-Root dialog for a module node. */
    onAddSourceRoot: (TreeNode) -> Unit = {},
    canImport: Boolean = false,
    onImport: () -> Unit = {},
    /** Import external file(s) from the system file manager into a specific directory ([dirPath]); wired into
     *  each directory row's context menu. Gated by [canImport]. */
    onImportInto: (dirPath: String) -> Unit = {},
    canShare: Boolean = false,
    onShare: (TreeNode) -> Unit = {},
    /** Save a copy of a file out to a user-chosen location ("Save As"); wired to [dev.ide.ui.backend.FileActions.exportFile]. */
    canExport: Boolean = false,
    onExport: (TreeNode) -> Unit = {},
    /** Convert a Java source file to Kotlin; offered on `.java` files when set. */
    onConvertToKotlin: ((TreeNode) -> Unit)? = null,
    canModify: Boolean = false,
    onRename: (TreeNode) -> Unit = {},
    onMove: (TreeNode) -> Unit = {},
    onCopy: (TreeNode) -> Unit = {},
    onDelete: (TreeNode) -> Unit = {},
    canReveal: Boolean = false,
    onReveal: (TreeNode) -> Unit = {},
    /** Plugin-contributed context-menu items for a tree node (the `fileContext` place). Resolved when a row's
     *  menu opens; empty by default. Rendered under a divider below the built-in file ops. */
    contextMenuFor: (TreeNode) -> UiMenuGroup = { UiMenuGroup() },
    onContextAction: (String, TreeNode) -> Unit = { _, _ -> },
    /** Open the whole project folder in the system file manager (the DocumentsProvider root). Null hides the button. */
    onOpenInFiles: (() -> Unit)? = null,
    /** Re-read the workspace tree from disk (the overflow menu's "Refresh"). */
    onRefreshTree: () -> Unit = {},
    mode: TreeViewMode = TreeViewMode.Project,
    onModeChange: (TreeViewMode) -> Unit = {},
    /** The expansion state (keyed by [TreeNode.id]), hoisted by the host so it survives navigation and is
     *  persisted per project + mode. Null falls back to a local, default-seeded map (used by previews/tests). */
    expandedState: androidx.compose.runtime.snapshots.SnapshotStateMap<String, Boolean>? = null,
    /** The tree's scroll position. Hoistable like [expandedState]; the default is saved and restored with the
     *  rest of the panel's state, so the tree reopens where the user left it (see [PanelContent]). */
    listState: LazyListState = rememberLazyListState(),
    /** The batch file operations. Given, the tree offers multi-select (Ctrl/Shift+click, or long-press then tap
     *  on touch), Cut / Copy / Paste, Duplicate, Copy Path, drag and drop to move, and keyboard commands. */
    fileOps: TreeFileOps? = null,
) {
    // Host-owned expansion (persisted, survives navigation) when provided; else a local default-seeded map
    // re-seeded when the view mode flips (the two modes shape the tree with different node ids).
    val expanded = expandedState ?: remember(mode) { mutableSetExpandedDefaults(root) }

    var sort by remember { mutableStateOf(TreeSort.Name) }
    val ctx = FileRowActions(
        canModify,
        onRename,
        onMove,
        onCopy,
        onDelete,
        canReveal,
        onReveal,
        canImport,
        onImportInto,
        contextMenuFor,
        onContextAction,
        canExport,
        onExport,
        onConvertToKotlin,
    )
    val rootDir = root.dirPath
    val selection = LocalTreeStateSeed.current?.selection ?: remember { TreeSelection() }
    val drag = LocalTreeStateSeed.current?.drag ?: remember { TreeDrag() }
    val nodeById = remember(root) {
        HashMap<String, TreeNode>().also { m ->
            fun walk(n: TreeNode) { m[n.id] = n; n.children.forEach(::walk) }
            walk(root)
        }
    }
    // A reload drops rows that are gone (moved, deleted) from the selection.
    LaunchedEffect(nodeById) {
        selection.ids.keys.filter { it !in nodeById }.forEach { selection.ids.remove(it) }
        if (selection.ids.isEmpty()) selection.mode = false
    }
    val cb = TreeRowCallbacks(
        onOpen, onNewFile, onNewFolder, onNewResource, onNewImageAsset, onNewSource, onViewDependencies,
        onConfigureModule, onAddSourceRoot, canShare, onShare, ctx, fileOps, rootDir,
    )
    // The header's actions: reveal, import, and the overflow menu. Sized for whichever header shows them.
    val headerActions: @Composable (Int, Int) -> Unit = { box, icon ->
        if (onOpenInFiles != null) IconButtonCa(
            CaIcons.folderOpen,
            stringResource(Res.string.filetree_open_in_file_manager),
            onClick = onOpenInFiles,
            boxSize = box,
            iconSize = icon
        )
        if (canImport) IconButtonCa(
            CaIcons.download,
            stringResource(Res.string.filetree_import_files),
            onClick = onImport,
            boxSize = box,
            iconSize = icon
        )
        HeaderOverflowMenu(
            onNewFile = { rootDir?.let { onNewFile(it, emptyList()) } },
            onNewFolder = { rootDir?.let { onNewFolder(it, emptyList()) } },
            onRefresh = onRefreshTree,
            onExpandAll = { expandAll(root, expanded) },
            onCollapseAll = { expanded.clear() },
            sort = sort,
            onSort = { sort = it },
            boxSize = box,
            iconSize = icon,
        )
    }
    // In a tool window, the scope dropdown sits beside the title and the actions before the hide button, as in
    // IntelliJ's Project view; the project's name and tile are in the top bar.
    val hostedActions = ToolWindowHeaderActions(
        leading = { ScopeDropdown(mode, onModeChange, Modifier.padding(start = 4.dp)) },
        actions = { headerActions(28, 16) },
    )
    Column(modifier) {
        // Without a tool window header (a test, a sheet): the panel's own header, project identity over the scope
        // dropdown, with import + an overflow ⋮ menu.
        if (!hostedActions) Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ProjectTile(root.name, size = 32.dp, radius = Ca.radius.sm)
            Column(Modifier.weight(1f)) {
                Text(
                    root.name,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    pluralStringResource(Res.plurals.modules, moduleCount, moduleCount),
                    color = MaterialTheme.colorScheme.outline,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            headerActions(34, 18)
        }
        // The scope selector (Project ⇄ All files) — a dropdown button, like IntelliJ's view chooser.
        if (!hostedActions) ScopeDropdown(mode, onModeChange, Modifier.padding(start = 12.dp, bottom = 8.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
        // The tree is virtualized: only the currently-visible (expanded-into) rows are flattened and handed to
        // a LazyColumn, so a project with thousands of files composes just what's on screen instead of the whole
        // tree at once. Flattening reacts to `expanded`/`sort` via derivedStateOf; each row animates in/out and
        // slides into place (animateItem) as branches open and close.
        val rows by remember(root, sort, expanded) {
            derivedStateOf { flattenVisible(root.children, 0, expanded, sort) }
        }
        val visibleNodes = { rows.map { it.node } }
        fun selectedNodes(): List<TreeNode> = selection.nodes(visibleNodes(), nodeById)
        fun selectedPaths(): List<String> = selectedNodes().mapNotNull { it.selectablePath() }.distinct()
        // Where a paste lands: the one selected folder (or a selected file's folder), else the focused row's.
        fun pasteTarget(): String? {
            val sel = selectedNodes()
            val pick = sel.singleOrNull() ?: selection.focusId?.let(nodeById::get)
            return pick?.newTargetDir() ?: rootDir
        }
        val showBar = fileOps != null && (selection.mode || selection.size > 1)
        // Follow the editor: a file opened anywhere else (a search hit, a jump to a declaration, a file just
        // created) scrolls its row into view, so the tree shows what is being edited rather than wherever it
        // was left. Each file is revealed once, and that is remembered across the pane closing, so reopening
        // the tree on the same file keeps the scroll position instead of jumping back to the active row. A
        // file whose branch is collapsed has no row to scroll to and leaves the tree alone.
        var revealed by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(activePath, rows) {
            val path = activePath
            if (path == null || path == revealed || rows.isEmpty()) return@LaunchedEffect
            revealed = path
            val index = rows.indexOfFirst { it.node.filePath == path }
            if (index >= 0) listState.revealItem(index)
        }
        // Pull-to-refresh re-reads the tree from disk. `refreshTree` is synchronous, so hold the spinner up
        // for a short beat afterwards purely so the gesture registers visually.
        val refreshScope = rememberCoroutineScope()
        var isRefreshing by remember { mutableStateOf(false) }
        val focusRequester = remember { FocusRequester() }
        var treeFocused by remember { mutableStateOf(false) }
        val touch = touchInput
        val requestTreeFocus = { if (!touch) runCatching { focusRequester.requestFocus() } }

        // ---- drag and drop ----
        fun rowAt(pos: Offset): TreeNode? {
            val info = listState.layoutInfo.visibleItemsInfo
                .firstOrNull { pos.y >= it.offset && pos.y < it.offset + it.size } ?: return null
            return rows.getOrNull(info.index)?.node
        }
        val hover = remember { DragHover() }
        fun retarget(pos: Offset) {
            val node = rowAt(pos)
            // A file row drops into its folder; a folder row (package, source root, module) into itself.
            val dir = node?.let { if (it.kind == NodeKind.File) it.newTargetDir() else it.dirPath ?: it.newTargetDir() }
            val folderRow = node?.takeIf { it.kind != NodeKind.File }
            // Over a file, the folder it would land in lights up instead (when that folder has a row on screen).
            val id = folderRow?.id ?: dir?.let { d -> rows.firstOrNull { it.node.kind != NodeKind.File && it.node.dirPath == d }?.node?.id }
            if (id != drag.targetId) { drag.targetId = id; hover.restart() }
            drag.targetDir = dir
            // Holding over a closed folder opens it, so a drag can reach anywhere in the tree.
            if (folderRow != null && id != null && folderRow.children.isNotEmpty() && expanded[id] != true && hover.elapsedMillis() > 700) {
                expanded[id] = true
            }
        }
        LaunchedEffect(drag.active) {
            if (!drag.active) return@LaunchedEffect
            // Near the top or bottom edge, scroll toward it, faster the closer the pointer is.
            while (drag.active) {
                withFrameNanos { }
                val height = listState.layoutInfo.viewportSize.height
                val edge = 64f
                val y = drag.pointer.y
                val dy = when {
                    y < edge -> -(edge - y) / 4f
                    y > height - edge -> (y - (height - edge)) / 4f
                    else -> 0f
                }
                if (dy != 0f) listState.scrollBy(dy)
                retarget(drag.pointer)
            }
        }
        val keyScope = rememberCoroutineScope()
        fun focusIndex(): Int = rows.indexOfFirst { it.node.id == selection.focusId }
        fun focusRow(i: Int, extend: Boolean) {
            val node = rows.getOrNull(i)?.node ?: return
            if (fileOps != null && extend) selection.selectRange(visibleNodes(), i)
            else if (fileOps != null && node.selectablePath() != null) selection.selectOnly(node.id)
            else { selection.ids.clear(); selection.focusId = node.id; selection.anchorId = node.id }
            keyScope.launch { listState.revealItem(i) }
        }
        val keys = TreeKeyCommands(
            move = { d, extend ->
                val i = focusIndex()
                focusRow(if (i < 0) 0 else (i + d).coerceIn(0, rows.lastIndex), extend)
            },
            collapseOrParent = {
                val i = focusIndex()
                val row = rows.getOrNull(i)
                if (row != null) {
                    if (row.node.children.isNotEmpty() && expanded[row.node.id] == true) expanded[row.node.id] = false
                    else (i - 1 downTo 0).firstOrNull { rows[it].depth < row.depth }?.let { focusRow(it, false) }
                }
            },
            expandOrChild = {
                val i = focusIndex()
                val row = rows.getOrNull(i)
                if (row != null && row.node.children.isNotEmpty()) {
                    if (expanded[row.node.id] != true) expanded[row.node.id] = true else focusRow(i + 1, false)
                }
            },
            activate = {
                rows.getOrNull(focusIndex())?.node?.let { n ->
                    when {
                        n.filePath != null && n.moduleConfigName != null -> onConfigureModule(n)
                        n.filePath != null -> onOpen(n)
                        n.children.isNotEmpty() -> expanded[n.id] = expanded[n.id] != true
                    }
                }
            },
            delete = { selectedNodes().takeIf { it.isNotEmpty() }?.let { fileOps?.onDelete(it) } },
            rename = { selectedNodes().singleOrNull()?.let { if (ctx.enabled) ctx.onRename(it) } },
            cut = { selectedPaths().takeIf { it.isNotEmpty() }?.let { fileOps?.onCut(it) } },
            copy = { selectedPaths().takeIf { it.isNotEmpty() }?.let { fileOps?.onCopy(it) } },
            paste = { if (fileOps?.clipboard != null) pasteTarget()?.let(fileOps.onPaste) },
            duplicate = { selectedPaths().takeIf { it.isNotEmpty() }?.let { fileOps?.onDuplicate(it) } },
            selectAll = { visibleNodes().filter { it.selectablePath() != null }.forEach { selection.ids[it.id] = true } },
            copyPath = { selectedPaths().takeIf { it.isNotEmpty() }?.let { fileOps?.onCopyText(it.joinToString("\n")) } },
            moveTo = { selectedNodes().takeIf { it.isNotEmpty() }?.let { fileOps?.onMoveTo(it) } },
            copyTo = { selectedNodes().takeIf { it.isNotEmpty() }?.let { fileOps?.onCopyTo(it) } },
            undo = fileOps?.onUndo,
            escape = { if (selection.hasSelection()) { selection.clear(); true } else false },
        )
        RefreshableBox(
            isRefreshing = isRefreshing,
            onRefresh = {
                refreshScope.launch {
                    isRefreshing = true
                    onRefreshTree()
                    delay(500)
                    isRefreshing = false
                }
            },
            modifier = Modifier.fillMaxWidth()
                .weight(1f)
                .padding(vertical = 6.dp),
        ) {
            Box(Modifier.fillMaxSize()) {
                LazyColumn(
                    Modifier.fillMaxSize()
                        .treeDragGestures(
                            enabled = fileOps != null,
                            selection = selection,
                            drag = drag,
                            rowAt = ::rowAt,
                            onStart = { node ->
                                if (!selection.isSelected(node.id)) {
                                    if (touch) { selection.ids[node.id] = true; selection.mode = true }
                                    else selection.selectOnly(node.id)
                                }
                                selectedPaths()
                            },
                            onMove = { pos, copy -> drag.pointer = pos; drag.copy = copy; retarget(pos) },
                            onDrop = {
                                val dir = drag.targetDir
                                if (drag.canDrop && dir != null) fileOps?.onDrop(drag.paths, dir, drag.copy)
                            },
                        )
                        .onFocusChanged { treeFocused = it.isFocused }
                        .onKeyEvent { handleTreeKey(it, keys) }
                        .focusRequester(focusRequester)
                        .focusable(),
                    state = listState,
                ) {
                    itemsKeyed(rows, key = { it.node.id }) { row ->
                        TreeRowContent(
                            row.node,
                            row.depth,
                            expanded,
                            activePath,
                            cb,
                            selection,
                            drag,
                            treeFocused,
                            requestTreeFocus,
                            visibleNodes,
                            ::selectedNodes,
                            Modifier.animateItem(),
                        )
                    }
                }
                // Drawn over the top of the list rather than above it: the list keeps its bounds, so no row moves
                // when the bar comes and goes, and the row under a finger that just long-pressed it stays under it.
                // The count it showed last, so it does not read "0 selected" while sliding away.
                var barCount by remember { mutableStateOf(0) }
                if (selection.size > 0) barCount = selection.size
                SelectionBarSlot(showBar) {
                        SelectionBar(
                        modifier = Modifier,
                        count = barCount,
                        onClear = { selection.clear() },
                        onCut = { fileOps!!.onCut(selectedPaths()); selection.clear() },
                        onCopy = { fileOps!!.onCopy(selectedPaths()); selection.clear() },
                        onDelete = { fileOps!!.onDelete(selectedNodes()) },
                    ) { close ->
                        val nodes = selectedNodes()
                        val one = nodes.singleOrNull()
                        if (one != null) RowMenuItems(one, cb, selection, nodes, close)
                        else BatchMenuItems(nodes, cb, close, onSelectAll = {
                            visibleNodes().filter { it.selectablePath() != null }.forEach { selection.ids[it.id] = true }
                        })
                    }
                }
                if (drag.active) DragChip(drag, drag.targetDir?.let(::pathLeafName))
            }
        }
        val clip = fileOps?.clipboard
        if (clip != null) {
            val target = pasteTarget()
            ClipboardBanner(
                clipboard = clip,
                targetName = target?.let { t -> if (t == rootDir) root.name else pathLeafName(t) },
                onPaste = { target?.let(fileOps.onPaste) },
                onClear = fileOps.onClearClipboard,
            )
        }
    }
}

/** Slides the selection bar in from the top edge of the list and back out, over the list rather than in its flow. */
@Composable
private fun BoxScope.SelectionBarSlot(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.align(Alignment.TopCenter),
        enter = fadeIn(tween(Motion.FAST)) + slideInVertically(tween(Motion.BASE, easing = Motion.quiet)) { -it / 2 },
        exit = fadeOut(tween(Motion.FAST)) + slideOutVertically(tween(Motion.FAST, easing = Motion.soft)) { -it / 2 },
    ) { content() }
}

/** When the drag's pointer settled on its current row, for opening a folder held over. */
private class DragHover {
    private var mark = TimeSource.Monotonic.markNow()
    fun restart() { mark = TimeSource.Monotonic.markNow() }
    fun elapsedMillis(): Long = mark.elapsedNow().inWholeMilliseconds
}

/** One visible tree row after flattening: the [node] and its nesting [depth] (drives the row's indent). */
private data class FlatRow(val node: TreeNode, val depth: Int)

/**
 * Flatten the tree into the list of rows that are currently visible — every node, plus the children of any
 * node the user has expanded, in display (sorted) order. Descent stops at collapsed nodes, so the result is
 * O(visible rows), not O(all files): this is what makes the LazyColumn cheap on a large project.
 */
private fun flattenVisible(
    nodes: List<TreeNode>,
    depth: Int,
    expanded: androidx.compose.runtime.snapshots.SnapshotStateMap<String, Boolean>,
    sort: TreeSort,
): List<FlatRow> {
    val out = ArrayList<FlatRow>()
    fun walk(siblings: List<TreeNode>, d: Int) {
        siblings.sortedForTree(sort).forEach { n ->
            out.add(FlatRow(n, d))
            if (n.children.isNotEmpty() && expanded[n.id] == true) walk(n.children, d + 1)
        }
    }
    walk(nodes, depth)
    return out
}

/** The directory a New action targets for this node: a directory node's own dir, or a file's parent. */
private fun TreeNode.newTargetDir(): String? =
    dirPath ?: filePath?.substringBeforeLast('/')?.takeIf { it.isNotEmpty() && it != filePath }

/** Recursively mark every node with children as expanded (the "Expand all" action). */
private fun expandAll(
    root: TreeNode,
    expanded: androidx.compose.runtime.snapshots.SnapshotStateMap<String, Boolean>
) {
    fun walk(n: TreeNode) {
        if (n.children.isNotEmpty()) expanded[n.id] = true
        n.children.forEach(::walk)
    }
    root.children.forEach(::walk)
}

/** How the tree orders siblings: by name (folders first, alphabetical — the backend default) or grouped by file type. */
enum class TreeSort { Name, Type }

/** Apply the chosen [sort] to a sibling list. Name keeps the backend order (folders first, alpha); Type groups
 *  folders first, then files bucketed by extension. */
private fun List<TreeNode>.sortedForTree(sort: TreeSort): List<TreeNode> = when (sort) {
    TreeSort.Name -> this
    TreeSort.Type -> sortedWith(
        compareBy(
            { if (it.kind == NodeKind.File) 1 else 0 },
            {
                if (it.kind == NodeKind.File) it.name.substringAfterLast('.', "")
                    .lowercase() else ""
            },
            { it.name.lowercase() },
        ),
    )
}

/** The delete/rename/move/copy callbacks the per-row context menu invokes (bundled to avoid threading five
 *  parameters through [TreeRowContent]). [enabled] gates whether the menu is offered at all. */
private class FileRowActions(
    val enabled: Boolean,
    val onRename: (TreeNode) -> Unit,
    val onMove: (TreeNode) -> Unit,
    val onCopy: (TreeNode) -> Unit,
    val onDelete: (TreeNode) -> Unit,
    val canReveal: Boolean,
    val onReveal: (TreeNode) -> Unit,
    val canImport: Boolean = false,
    val onImportInto: (dirPath: String) -> Unit = {},
    val contextMenu: (TreeNode) -> UiMenuGroup = { UiMenuGroup() },
    val onContextAction: (String, TreeNode) -> Unit = { _, _ -> },
    val canExport: Boolean = false,
    val onExport: (TreeNode) -> Unit = {},
    val onConvertToKotlin: ((TreeNode) -> Unit)? = null,
)

/** The label shown in the scope dropdown for a view mode. */
@Composable
private fun TreeViewMode.label(): String = when (this) {
    TreeViewMode.Project -> stringResource(Res.string.filetree_scope_project)
    TreeViewMode.AllFiles -> stringResource(Res.string.filetree_scope_all_files)
}

/** IntelliJ-style scope chooser: a small button showing the current view, opening a menu to switch. */
@Composable
private fun ScopeDropdown(
    mode: TreeViewMode,
    onModeChange: (TreeViewMode) -> Unit,
    modifier: Modifier = Modifier
) {
    var open by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    Box(modifier) {
        Row(
            Modifier
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                .clickable(interaction, indication = null) { open = true }
                .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // One line, shortened when a narrow pane's header has no room for all of it, so the chip keeps its
            // shape and its chevron.
            Text(
                mode.label(),
                Modifier.weight(1f, fill = false),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                CaIcons.chevronDown,
                stringResource(Res.string.filetree_change_view),
                Modifier.size(15.dp),
                tint = MaterialTheme.colorScheme.outline
            )
        }
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            TreeViewMode.entries.forEach { m ->
                CheckableMenuItem(m.label(), checked = m == mode) { open = false; onModeChange(m) }
            }
        }
    }
}

/** The header's overflow (⋮) menu: tree-wide actions that don't warrant a permanent button. */
@Composable
private fun HeaderOverflowMenu(
    onNewFile: () -> Unit,
    onNewFolder: () -> Unit,
    onRefresh: () -> Unit,
    onExpandAll: () -> Unit,
    onCollapseAll: () -> Unit,
    sort: TreeSort,
    onSort: (TreeSort) -> Unit,
    boxSize: Int = 34,
    iconSize: Int = 18,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButtonCa(
            CaIcons.ellipsis,
            stringResource(Res.string.filetree_more_actions),
            onClick = { open = true },
            boxSize = boxSize,
            iconSize = iconSize
        )
        // The sort rows below the divider carry no icon of their own, so the menu holds the slot for them.
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }, iconsTrailing = true) {
            FileActionItem(CaIcons.plus, stringResource(Res.string.filetree_new_file)) { open = false; onNewFile() }
            FileActionItem(CaIcons.folder, stringResource(Res.string.filetree_new_folder)) { open = false; onNewFolder() }
            FileActionItem(CaIcons.refresh, stringResource(Res.string.filetree_refresh)) { open = false; onRefresh() }
            FileActionItem(CaIcons.chevronDown, stringResource(Res.string.filetree_expand_all)) { open = false; onExpandAll() }
            FileActionItem(CaIcons.chevronUp, stringResource(Res.string.filetree_collapse_all)) { open = false; onCollapseAll() }
            Box(
                Modifier.fillMaxWidth().height(1.dp).padding(vertical = 4.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant)
            )
            MenuSectionLabel(stringResource(Res.string.filetree_sort_by))
            CheckableMenuItem(stringResource(Res.string.filetree_sort_name), checked = sort == TreeSort.Name) {
                open = false; onSort(
                TreeSort.Name
            )
            }
            CheckableMenuItem(stringResource(Res.string.filetree_sort_type), checked = sort == TreeSort.Type) {
                open = false; onSort(
                TreeSort.Type
            )
            }
        }
    }
}

/** A small muted header inside a dropdown (e.g. "Sort by"). */
@Composable
private fun MenuSectionLabel(text: String) {
    Text(
        text,
        color = MaterialTheme.colorScheme.outline,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 2.dp),
    )
}

/** A dropdown item marked when [checked] (radio/toggle semantics). */
@Composable
private fun CheckableMenuItem(label: String, checked: Boolean, onClick: () -> Unit) {
    CaMenuItem(
        label = label,
        onClick = onClick,
        selected = checked,
        trailing = if (checked) ({ CaMenuCheck() }) else null,
    )
}


/** Fallback default-expanded set for the [expandedState]-less path (previews/tests): see [defaultExpandedTreeIds].
 *  In the real app the host owns this map ([IdeUiState.treeExpanded], persisted). */
private fun mutableSetExpandedDefaults(root: TreeNode): androidx.compose.runtime.snapshots.SnapshotStateMap<String, Boolean> {
    val map = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()
    defaultExpandedTreeIds(root).forEach { map[it] = true }
    return map
}

/** Everything a tree row (and its menus) calls out to, bundled so the row and the selection bar share it. */
private class TreeRowCallbacks(
    val onOpen: (TreeNode) -> Unit,
    val onNewFile: (dirPath: String, segments: List<PackageSegment>) -> Unit,
    val onNewFolder: (dirPath: String, segments: List<PackageSegment>) -> Unit,
    val onNewResource: (TreeNode) -> Unit,
    val onNewImageAsset: (TreeNode) -> Unit,
    val onNewSource: (dirPath: String, lang: NewSourceLang, segments: List<PackageSegment>) -> Unit,
    val onViewDependencies: (TreeNode) -> Unit,
    val onConfigureModule: (TreeNode) -> Unit,
    val onAddSourceRoot: (TreeNode) -> Unit,
    val canShare: Boolean,
    val onShare: (TreeNode) -> Unit,
    val ctx: FileRowActions,
    val fileOps: TreeFileOps?,
    val rootDir: String?,
)

/** What a row's menu can offer, worked out once from the node (shared by the row and the selection bar). */
private class RowMenuFacts(node: TreeNode, cb: TreeRowCallbacks) {
    // New File / New Folder can target ANY directory (or a file's parent) — create anything, anywhere.
    val targetDir = node.newTargetDir()
    // Android res nodes additionally offer the templated "New resource" flow.
    val canNewResource = node.resDirPath != null
    // A Java/Kotlin source root or package additionally offers typed "New Java class / Kotlin file".
    val isSourceContext = targetDir != null && node.sourceRootPath != null
    // The "New ▸" submenu appears whenever there's anything to create here.
    val canNew = targetDir != null || canNewResource
    // Long-press / right-click opens delete/rename/move/copy for files, packages, and any directory
    // (res/ folders, build output, and plain folders all resolve a path now).
    val canContext = cb.ctx.enabled && node.selectablePath() != null
    // The menu is the only touch path to these (the hover `+`/gear/layers are invisible on a phone): New
    // File/Folder for any dir, New resource for res/, module settings/deps, reveal, and the file ops.
    val canModuleMenu = node.kind == NodeKind.Module
    val canRevealHere = cb.ctx.canReveal && node.fileOpPath() != null
    // Export ("Save As") applies to a concrete file — e.g. a built APK/AAB under the dimmed build-outputs node.
    val canExportHere = cb.ctx.canExport && node.kind == NodeKind.File && node.filePath != null
    // Import external file(s) from the system file manager into this row's directory (a file's parent dir).
    val canImportHere = cb.ctx.canImport && targetDir != null
    val canPasteHere = cb.fileOps?.clipboard != null && targetDir != null
    val hasMenu = canNew || canContext || canModuleMenu || canRevealHere || canImportHere || canExportHere || canPasteHere
}

/** Renders a single already-flattened tree row (no recursion — the [LazyColumn] owns the child rows). The
 *  caret toggles this node's [expanded] entry; [modifier] carries the list's `animateItem()` placement.
 *
 *  With batch file operations on ([TreeRowCallbacks.fileOps]): a click selects the row (Ctrl/Cmd+click adds or
 *  removes it, Shift+click selects a range) and still opens a file; on touch a long press starts selection mode,
 *  where a tap toggles a row and the caret expands. A row being dragged over shows as the drop target, and a row
 *  on the clipboard by Cut is dimmed until the paste. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TreeRowContent(
    node: TreeNode,
    depth: Int,
    expanded: androidx.compose.runtime.snapshots.SnapshotStateMap<String, Boolean>,
    activePath: String?,
    cb: TreeRowCallbacks,
    selection: TreeSelection,
    drag: TreeDrag,
    treeFocused: Boolean,
    requestTreeFocus: () -> Unit,
    visibleNodes: () -> List<TreeNode>,
    selectedNodes: () -> List<TreeNode>,
    modifier: Modifier = Modifier,
) {
    val onOpen = cb.onOpen
    val onNewFile = cb.onNewFile
    val onNewFolder = cb.onNewFolder
    val onNewResource = cb.onNewResource
    val onNewImageAsset = cb.onNewImageAsset
    val onNewSource = cb.onNewSource
    val onViewDependencies = cb.onViewDependencies
    val onConfigureModule = cb.onConfigureModule
    val canShare = cb.canShare
    val onShare = cb.onShare
    val fileOps = cb.fileOps
    val isExpandable = node.children.isNotEmpty()
    val isOpen = expanded[node.id] == true
    val isActive = node.filePath != null && node.filePath == activePath
    val facts = RowMenuFacts(node, cb)
    val targetDir = facts.targetDir
    val canNewResource = facts.canNewResource
    val isSourceContext = facts.isSourceContext
    val canNew = facts.canNew
    val canContext = facts.canContext
    val canRevealHere = facts.canRevealHere
    val hasMenu = facts.hasMenu
    val selectablePath = if (fileOps != null) node.selectablePath() else null
    val isSelected = selectablePath != null && selection.isSelected(node.id)
    val touch = touchInput
    val inSelectionMode = touch && selection.mode && fileOps != null
    val isDropTarget = drag.active && drag.targetId == node.id && drag.canDrop
    val isCut = fileOps?.clipboard?.let { c -> c.cut && selectablePath != null && selectablePath in c.paths } == true
    var menuOpen by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    /** What a plain click on this row does: open the file, the module settings, or toggle the folder. */
    fun primaryAction() {
        when {
            // A module.toml (filePath set + moduleConfigName) opens the Module Settings editor.
            node.filePath != null && node.moduleConfigName != null -> onConfigureModule(node)
            node.filePath != null -> onOpen(node)
            else -> expanded[node.id] = !isOpen
        }
    }

    fun onClick() {
        if (fileOps == null) { primaryAction(); return }
        val mods = selection.pressModifiers
        when {
            inSelectionMode -> if (selectablePath != null) selection.toggle(node.id) else if (isExpandable) expanded[node.id] = !isOpen
            !touch && selectablePath != null && mods?.isShiftPressed == true ->
                visibleNodes().indexOfFirst { it.id == node.id }.takeIf { it >= 0 }?.let { selection.selectRange(visibleNodes(), it) }
            !touch && selectablePath != null && mods?.isCommandLike() == true -> selection.toggle(node.id)
            else -> {
                // A click selects the row with a pointer; a tap on touch only marks where a paste lands.
                if (selectablePath != null && !touch) selection.selectOnly(node.id)
                else { selection.ids.clear(); selection.focusId = node.id; selection.anchorId = node.id }
                primaryAction()
            }
        }
        requestTreeFocus()
    }

    val onLongClick: (() -> Unit)? = when {
        // On touch, a long press on a folder opens its menu, where Select starts a selection: a folder is as
        // often a place to act on (New, Import, Rename) as something to pick, so it is not picked outright.
        // Once selecting, a long press adds to the selection as it does for a file.
        fileOps != null && touch && selectablePath != null && node.kind != NodeKind.File && !selection.mode && hasMenu ->
            ({ menuOpen = true })
        // On touch, a long press starts (or adds to) a selection; the row's menu moves to the selection bar.
        fileOps != null && touch && selectablePath != null -> ({
            if (!selection.mode) { selection.ids.clear(); selection.mode = true }
            selection.ids[node.id] = true
            selection.anchorId = node.id
            selection.focusId = node.id
        })
        hasMenu -> ({ menuOpen = true })
        else -> null
    }

    // Taller, finger-friendly rows on touch; denser on desktop where pointer precision is higher.
    val rowHeight = if (touchInput) 40.dp else 30.dp
    val indentStep = treeIndentStep()
    val guideColor = MaterialTheme.colorScheme.outlineVariant
    val primary = MaterialTheme.colorScheme.primary
    val shape = RoundedCornerShape(Ca.radius.sm)
    Box(modifier.drawBehind { drawIndentGuides(depth, indentStep, guideColor) }) {
        // Rows read as inset rounded pills (the sidebar idiom of the design system) rather than
        // full-bleed stripes — the selection highlight is clipped to the pill.
        Row(
            Modifier
                .fillMaxWidth()
                .height(rowHeight)
                .padding(horizontal = 6.dp, vertical = 1.dp)
                .clip(shape)
                .background(
                    animateColorAsState(
                        targetValue = when {
                        isDropTarget -> primary.copy(alpha = 0.2f)
                        isSelected -> primary.copy(alpha = 0.16f)
                        // The selected file: the muted M3 "selected list item" tone (secondaryContainer),
                        // consistent with the nav bar + editor tabs — not a loud full-primary fill.
                        isActive -> MaterialTheme.colorScheme.secondaryContainer
                        hovered -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
                        else -> Color.Transparent
                        },
                        animationSpec = tween(Motion.FAST),
                        label = "rowHighlight",
                    ).value
                )
                .then(
                    when {
                        isDropTarget -> Modifier.border(1.5.dp, primary, shape)
                        // The keyboard's row, while the tree has focus.
                        treeFocused && selection.focusId == node.id -> Modifier.border(1.dp, primary.copy(alpha = 0.6f), shape)
                        else -> Modifier
                    }
                )
                .hoverable(interaction)
                .combinedClickable(onClick = ::onClick, onLongClick = onLongClick)
                .secondaryClickable(enabled = hasMenu) {
                    if (selectablePath != null && !selection.isSelected(node.id)) selection.selectOnly(node.id)
                    menuOpen = true
                }
                .alpha(if (isCut) 0.5f else 1f)
                .padding(start = TREE_ROW_INSET + indentStep * depth, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isExpandable) {
                // One caret glyph rotated a quarter turn so open/close reads as a smooth turn, not a swap.
                val open = expandedCaretTurn()
                val caretAngle by animateFloatAsState(if (isOpen) open else 0f, label = "caret")
                // In selection mode a tap on the row toggles it, so the caret takes its own taps to expand.
                Box(
                    if (inSelectionMode) Modifier.size(width = 18.dp, height = rowHeight).clickable { expanded[node.id] = !isOpen }
                    else Modifier.size(width = 18.dp, height = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Icon(
                        CaIcons.caretRight,
                        // Named only where it is a control of its own (selection mode); elsewhere the row is.
                        if (inSelectionMode) stringResource(if (isOpen) Res.string.collapse else Res.string.expand) else null,
                        Modifier.size(14.dp).rotate(caretAngle),
                        tint = MaterialTheme.colorScheme.outline,
                    )
                }
            } else {
                Spacer(Modifier.width(18.dp))
            }
            // The icon and the checkbox trade places as selection starts and ends, rather than snapping.
            Crossfade(inSelectionMode && selectablePath != null, animationSpec = tween(Motion.FAST), label = "rowMarker") { checking ->
                if (checking) SelectionCheck(isSelected) else NodeIcon(node, isOpen)
            }
            Spacer(Modifier.width(8.dp))
            // A compacted package (`com.example.compose`) renders as tappable segments so each middle level is
            // its own New-target; otherwise only the deepest level would be reachable. Only packages compact:
            // every folder outside a source root is a row of its own, as in IntelliJ.
            val labelSegments = if (node.kind == NodeKind.Package) node.packageSegments else emptyList()
            if (labelSegments.size > 1) {
                PackageSegmentsLabel(
                    node = node,
                    segments = labelSegments,
                    onNewFile = onNewFile,
                    onNewFolder = onNewFolder,
                    onNewResource = onNewResource,
                    onNewSource = onNewSource,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    node.displayName(),
                    color = when {
                        isActive -> MaterialTheme.colorScheme.onSecondaryContainer
                        // Derived build output, IntelliJ-style: dimmed so it reads as generated, not source.
                        node.styleHint == "excluded" -> MaterialTheme.colorScheme.outline
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    // Cut in the middle: siblings tend to share a prefix (`AnalysisManager`, `AnalysisReport`),
                    // so the end of the name is what tells them apart.
                    overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            when {
                node.kind == NodeKind.Module && hovered ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButtonCa(
                            CaIcons.gear,
                            stringResource(Res.string.filetree_settings_of, node.name),
                            onClick = { onConfigureModule(node) },
                            boxSize = 22,
                            iconSize = 14
                        )
                        IconButtonCa(
                            CaIcons.layers,
                            stringResource(Res.string.filetree_dependencies_of, node.name),
                            onClick = { onViewDependencies(node) },
                            boxSize = 22,
                            iconSize = 14
                        )
                    }

                canNew && hovered ->
                    NewHoverButton(
                        node,
                        targetDir,
                        isSourceContext,
                        canNewResource,
                        onNewFile,
                        onNewFolder,
                        onNewResource,
                        onNewImageAsset,
                        onNewSource
                    )
                // Share is shown for the active file (touch path) or any file on hover (desktop).
                node.filePath != null && canShare && (hovered || isActive) ->
                    IconButtonCa(
                        CaIcons.share,
                        stringResource(Res.string.filetree_share_node, node.name),
                        onClick = { onShare(node) },
                        boxSize = 22,
                        iconSize = 14
                    )

                node.gitStatus != null ->
                    Box(
                        Modifier.size(6.dp).background(
                            gitColor(node.gitStatus!!),
                            RoundedCornerShape(Ca.radius.pill)
                        )
                    )
            }
            // A visible overflow affordance on desktop hover — the file ops (rename/move/copy/delete/reveal)
            // otherwise have no on-screen entry point there (touch reaches them via long-press).
            if ((canContext || canRevealHere) && hovered)
                IconButtonCa(
                    CaIcons.ellipsis,
                    stringResource(Res.string.filetree_actions_for, node.name),
                    onClick = { menuOpen = true },
                    boxSize = 22,
                    iconSize = 14
                )
        }
        if (hasMenu) CaDropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            val selected = selectedNodes()
            if (fileOps != null && isSelected && selected.size > 1) BatchMenuItems(selected, cb, close = { menuOpen = false })
            else RowMenuItems(node, cb, selection, selected, close = { menuOpen = false })
        }
    }
}

/** The touch selection-mode marker in place of a row's icon: a filled check when [selected], else an empty ring. */
@Composable
private fun SelectionCheck(selected: Boolean) {
    val primary = MaterialTheme.colorScheme.primary
    val fill by animateColorAsState(if (selected) primary else Color.Transparent, tween(Motion.FAST), label = "checkFill")
    val ring by animateColorAsState(
        if (selected) primary else MaterialTheme.colorScheme.outline, tween(Motion.FAST), label = "checkRing",
    )
    // The tick pops in rather than appearing, and the ring settles as the fill arrives.
    val tick by animateFloatAsState(if (selected) 1f else 0f, tween(Motion.FAST, easing = Motion.quiet), label = "checkTick")
    Box(
        Modifier.size(17.dp)
            .background(fill, RoundedCornerShape(Ca.radius.pill))
            .border(1.5.dp, ring, RoundedCornerShape(Ca.radius.pill)),
        contentAlignment = Alignment.Center,
    ) {
        if (tick > 0f) Icon(
            CaIcons.check, null,
            Modifier.size(12.dp).scale(tick).alpha(tick),
            tint = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

/**
 * The full menu for one [node]: module actions, New ▸, import/export/reveal, the clipboard (Cut, Copy, Paste,
 * Duplicate, Copy Path ▸), then Rename, Move To…, Copy To… and Delete, and any plugin items. [close] dismisses
 * the hosting menu (the row's own, or the selection bar's overflow).
 */
@Composable
private fun RowMenuItems(
    node: TreeNode,
    cb: TreeRowCallbacks,
    selection: TreeSelection,
    selected: List<TreeNode>,
    close: () -> Unit,
) {
    val facts = RowMenuFacts(node, cb)
    val ctx = cb.ctx
    val fileOps = cb.fileOps
    val path = node.selectablePath()
    // The context menu is two-level: root actions plus flyout submenus (the "New ▸" create options, Copy Path ▸
    // and any plugin-contributed submenu). Only one flyout is open at a time — this holds its key (null = none).
    var openSubmenu by remember { mutableStateOf<String?>(null) }
    // On touch the long press opens this menu for a folder, so starting a selection is an item in it. Not
    // offered from the selection bar's overflow, where the row is already selected.
    if (touchInput && fileOps != null && path != null && !selection.isSelected(node.id)) {
        FileActionItem(CaIcons.check, stringResource(Res.string.filetree_select)) {
            close()
            selection.ids[node.id] = true
            selection.mode = true
            selection.anchorId = node.id
            selection.focusId = node.id
        }
    }
    if (facts.canModuleMenu) {
        FileActionItem(CaIcons.gear, stringResource(Res.string.filetree_module_settings)) {
            close(); cb.onConfigureModule(node)
        }
        FileActionItem(CaIcons.layers, stringResource(Res.string.filetree_dependencies)) {
            close(); cb.onViewDependencies(node)
        }
        FileActionItem(CaIcons.plus, stringResource(Res.string.filetree_add_source_root)) {
            close(); cb.onAddSourceRoot(node)
        }
    }
    if (facts.canNew) CaSubmenuItem(
        label = stringResource(Res.string.filetree_new),
        icon = CaIcons.plus,
        expanded = openSubmenu == "new",
        onExpandedChange = { openSubmenu = if (it) "new" else null },
    ) {
        NewActionItems(
            node,
            facts.targetDir,
            facts.isSourceContext,
            facts.canNewResource,
            cb.onNewFile,
            cb.onNewFolder,
            cb.onNewResource,
            cb.onNewImageAsset,
            cb.onNewSource,
            close,
        )
    }
    // Material keeps a menu short and groups the rest. A folder has a dozen actions, which on touch (48dp rows)
    // is taller than a phone, so there they sit in three groups that open as flyouts. A pointer menu stays flat:
    // its rows are dense and the actions are reached by hovering, not scrolling.
    val grouped = touchInput
    var pathOpen by remember { mutableStateOf(false) }
    val showFileManager = (facts.canImportHere && facts.targetDir != null) || facts.canExportHere || facts.canRevealHere ||
        (cb.canShare && node.kind == NodeKind.File && node.filePath != null && touchInput)
    val showClipboard = fileOps != null && (path != null || facts.canPasteHere)
    val fileManagerItems: @Composable () -> Unit = {
        if (facts.canImportHere) facts.targetDir?.let { dir ->
            FileActionItem(CaIcons.download, stringResource(Res.string.filetree_import_from_file_manager)) {
                close(); ctx.onImportInto(dir)
            }
        }
        if (facts.canExportHere) FileActionItem(CaIcons.save, stringResource(Res.string.filetree_export)) {
            close(); ctx.onExport(node)
        }
        if (cb.canShare && node.kind == NodeKind.File && node.filePath != null && touchInput) {
            FileActionItem(CaIcons.share, stringResource(Res.string.filetree_share_node, node.name)) { close(); cb.onShare(node) }
        }
        if (facts.canRevealHere) FileActionItem(CaIcons.share, stringResource(Res.string.filetree_reveal_in_file_manager)) {
            close(); ctx.onReveal(node)
        }
    }
    val clipboardItems: @Composable () -> Unit = {
        if (fileOps != null) {
            if (path != null) {
                FileActionItem(CaIcons.cut, stringResource(Res.string.filetree_cut)) { close(); fileOps.onCut(listOf(path)); selection.clear() }
                FileActionItem(CaIcons.copy, stringResource(Res.string.filetree_copy)) { close(); fileOps.onCopy(listOf(path)); selection.clear() }
            }
            if (facts.canPasteHere) facts.targetDir?.let { dir ->
                FileActionItem(CaIcons.paste, stringResource(Res.string.filetree_paste)) { close(); fileOps.onPaste(dir) }
            }
            if (path != null) {
                FileActionItem(CaIcons.copy, stringResource(Res.string.filetree_duplicate)) { close(); fileOps.onDuplicate(listOf(path)) }
                CaSubmenuItem(
                    label = stringResource(Res.string.filetree_copy_path),
                    icon = CaIcons.docText,
                    expanded = if (grouped) pathOpen else openSubmenu == "path",
                    onExpandedChange = { if (grouped) pathOpen = it else openSubmenu = if (it) "path" else null },
                ) {
                    FileActionItem(CaIcons.docText, stringResource(Res.string.filetree_copy_path_absolute)) {
                        close(); fileOps.onCopyText(path)
                    }
                    cb.rootDir?.takeIf { isUnderPath(path, it) && path != it }?.let { root ->
                        FileActionItem(CaIcons.docText, stringResource(Res.string.filetree_copy_path_relative)) {
                            close(); fileOps.onCopyText(path.substring(root.length).trimStart('/', '\\'))
                        }
                    }
                    FileActionItem(CaIcons.docText, stringResource(Res.string.filetree_copy_name)) {
                        close(); fileOps.onCopyText(pathLeafName(path))
                    }
                }
            }
        }
    }
    val organizeItems: @Composable () -> Unit = {
        FileActionItem(CaIcons.docText, stringResource(Res.string.filetree_rename)) { close(); ctx.onRename(node) }
        if (fileOps != null) {
            FileActionItem(CaIcons.arrowRight, stringResource(Res.string.filetree_move_to)) { close(); fileOps.onMoveTo(listOf(node)) }
            FileActionItem(CaIcons.copy, stringResource(Res.string.filetree_copy_to)) { close(); fileOps.onCopyTo(listOf(node)) }
        } else {
            FileActionItem(CaIcons.arrowRight, stringResource(Res.string.filetree_move)) { close(); ctx.onMove(node) }
            FileActionItem(CaIcons.copy, stringResource(Res.string.filetree_copy)) { close(); ctx.onCopy(node) }
        }
        val convert = ctx.onConvertToKotlin
        if (convert != null && node.kind == NodeKind.File && node.filePath?.endsWith(".java") == true) {
            FileActionItem(CaIcons.code, stringResource(Res.string.filetree_convert_to_kotlin)) { close(); convert(node) }
        }
    }
    if (grouped) {
        if (showClipboard) CaSubmenuItem(
            label = stringResource(Res.string.filetree_group_edit),
            icon = CaIcons.copy,
            expanded = openSubmenu == "edit",
            onExpandedChange = { openSubmenu = if (it) "edit" else null },
        ) { clipboardItems() }
        if (facts.canContext) CaSubmenuItem(
            label = stringResource(Res.string.filetree_group_organize),
            icon = CaIcons.arrowRight,
            expanded = openSubmenu == "organize",
            onExpandedChange = { openSubmenu = if (it) "organize" else null },
        ) { organizeItems() }
        if (showFileManager) CaSubmenuItem(
            label = stringResource(Res.string.filetree_group_file_manager),
            icon = CaIcons.folderOpen,
            expanded = openSubmenu == "files",
            onExpandedChange = { openSubmenu = if (it) "files" else null },
        ) { fileManagerItems() }
        if (facts.canContext) {
            MenuDivider()
            if (fileOps != null) FileActionItem(CaIcons.trash, stringResource(Res.string.filetree_delete), danger = true) {
                close(); fileOps.onDelete(listOf(node))
            } else FileActionItem(CaIcons.close, stringResource(Res.string.filetree_delete), danger = true) {
                close(); ctx.onDelete(node)
            }
        }
    } else {
        fileManagerItems()
        if (showClipboard) { MenuDivider(); clipboardItems() }
        if (facts.canContext) {
            MenuDivider()
            organizeItems()
            if (fileOps != null) FileActionItem(CaIcons.trash, stringResource(Res.string.filetree_delete), danger = true) {
                close(); fileOps.onDelete(listOf(node))
            } else FileActionItem(CaIcons.close, stringResource(Res.string.filetree_delete), danger = true) {
                close(); ctx.onDelete(node)
            }
        }
    }
    // Plugin-contributed file actions (the `fileContext` place). Resolved lazily when the menu
    // opens; nothing renders until a plugin contributes.
    val pluginItems = ctx.contextMenu(node).items
    if (pluginItems.isNotEmpty()) {
        MenuDivider()
        PluginMenuItems(pluginItems) { id -> close(); ctx.onContextAction(id, node) }
    }
}

/** The menu for several selected rows: the operations that apply to all of them at once. */
@Composable
private fun BatchMenuItems(
    nodes: List<TreeNode>,
    cb: TreeRowCallbacks,
    close: () -> Unit,
    onSelectAll: (() -> Unit)? = null,
) {
    val fileOps = cb.fileOps ?: return
    val paths = nodes.mapNotNull { it.selectablePath() }.distinct()
    MenuSectionLabel(pluralStringResource(Res.plurals.filetree_drag_items, paths.size, paths.size))
    if (onSelectAll != null) FileActionItem(CaIcons.check, stringResource(Res.string.filetree_select_all)) { close(); onSelectAll() }
    FileActionItem(CaIcons.cut, stringResource(Res.string.filetree_cut)) { close(); fileOps.onCut(paths) }
    FileActionItem(CaIcons.copy, stringResource(Res.string.filetree_copy)) { close(); fileOps.onCopy(paths) }
    FileActionItem(CaIcons.copy, stringResource(Res.string.filetree_duplicate)) { close(); fileOps.onDuplicate(paths) }
    FileActionItem(CaIcons.docText, stringResource(Res.string.filetree_copy_paths)) {
        close(); fileOps.onCopyText(paths.joinToString("\n"))
    }
    MenuDivider()
    FileActionItem(CaIcons.arrowRight, stringResource(Res.string.filetree_move_to)) { close(); fileOps.onMoveTo(nodes) }
    FileActionItem(CaIcons.copy, stringResource(Res.string.filetree_copy_to)) { close(); fileOps.onCopyTo(nodes) }
    FileActionItem(CaIcons.trash, stringResource(Res.string.filetree_delete), danger = true) {
        close(); fileOps.onDelete(nodes)
    }
}

/** Renders plugin-contributed [UiMenuNode]s in the file-tree dropdown. A submenu opens as a native flyout
 *  beside its row (recursing for arbitrary depth); separators map to dividers. Only one flyout at this level
 *  is open at a time. */
@Composable
private fun PluginMenuItems(items: List<UiMenuNode>, onAction: (String) -> Unit) {
    var openSubmenu by remember { mutableStateOf<String?>(null) }
    items.forEachIndexed { i, item ->
        when (item) {
            is UiMenuNode.Item -> FileActionItem(actionIcon(item.action.iconId), item.action.text) {
                if (item.action.enabled) onAction(item.action.id)
            }

            is UiMenuNode.Submenu -> {
                val key = "$i:${item.text}"
                CaSubmenuItem(
                    label = item.text,
                    icon = actionIcon(item.iconId),
                    expanded = openSubmenu == key,
                    onExpandedChange = { openSubmenu = if (it) key else null },
                ) {
                    PluginMenuItems(item.items, onAction)
                }
            }

            UiMenuNode.Separator -> MenuDivider()
        }
    }
}

@Composable
private fun FileActionItem(
    icon: ImageVector,
    label: String,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    CaMenuItem(label = label, onClick = onClick, icon = icon, danger = danger)
}

/** A thin separator inside a dropdown menu. */
@Composable
private fun MenuDivider() {
    Box(
        Modifier.fillMaxWidth().height(1.dp).padding(vertical = 4.dp)
            .background(MaterialTheme.colorScheme.outlineVariant)
    )
}

/** The context-aware create options, shared by the long-press "New ▸" page and the desktop hover `+` menu:
 *  typed Java/Kotlin source files (in a source context), an Android resource (in `res/`), and a plain
 *  File/Directory. [close] dismisses the hosting menu after an action fires. */
@Composable
private fun NewActionItems(
    node: TreeNode,
    targetDir: String?,
    isSourceContext: Boolean,
    canNewResource: Boolean,
    onNewFile: (dirPath: String, segments: List<PackageSegment>) -> Unit,
    onNewFolder: (dirPath: String, segments: List<PackageSegment>) -> Unit,
    onNewResource: (TreeNode) -> Unit,
    onNewImageAsset: (TreeNode) -> Unit,
    onNewSource: (dirPath: String, lang: NewSourceLang, segments: List<PackageSegment>) -> Unit,
    close: () -> Unit,
) {
    // The package chain is forwarded so the dialog can switch levels (`com` vs `com.example`); empty for a
    // plain folder / res context.
    val segs = if (node.kind == NodeKind.Package) node.packageSegments else emptyList()
    if (isSourceContext && targetDir != null) {
        // An `aidl/` root is a package context too, but a Java class does not belong in one, so it offers
        // the AIDL templates instead.
        if (node.aidlRootPath != null) {
            FileActionItem(CaIcons.code, stringResource(Res.string.filetree_aidl_file)) {
                close(); onNewSource(targetDir, NewSourceLang.Aidl, segs)
            }
        } else {
            FileActionItem(CaIcons.code, stringResource(Res.string.filetree_java_class)) {
                close(); onNewSource(
                targetDir,
                NewSourceLang.Java,
                segs
            )
            }
            FileActionItem(CaIcons.code, stringResource(Res.string.filetree_kotlin_file)) {
                close(); onNewSource(
                targetDir,
                NewSourceLang.Kotlin,
                segs
            )
            }
        }
    }
    if (canNewResource) {
        FileActionItem(
            CaIcons.image,
            stringResource(Res.string.filetree_resource_file)
        ) { close(); onNewResource(node) }
        // The Icon Manager, opened on this very res/ directory: an asset added here needs no target picking.
        FileActionItem(
            CaIcons.star,
            stringResource(Res.string.filetree_image_asset)
        ) { close(); onNewImageAsset(node) }
    }
    if (targetDir != null) {
        // Kinds of file plugins know how to start (a C++ class, a header). The name dialog is the screen's,
        // reached through the registry's pending slot rather than another callback down this tree.
        NewFileTemplateRegistry.forDirectory(targetDir).forEach { template ->
            FileActionItem(CaIcons.code, template.title) {
                close()
                NewFileTemplateRegistry.pending =
                    NewFileTemplateRequest(targetDir, targetDir.substringAfterLast('/'), template)
            }
        }
        FileActionItem(CaIcons.plus, stringResource(Res.string.filetree_file)) { close(); onNewFile(targetDir, segs) }
        FileActionItem(CaIcons.folder, stringResource(Res.string.filetree_directory)) { close(); onNewFolder(targetDir, segs) }
    }
}

/** The desktop hover `+` affordance: a button that drops the same context-aware [NewActionItems] menu, so
 *  the typed Java/Kotlin/resource templates are one click away (not just behind the long-press menu). */
@Composable
private fun NewHoverButton(
    node: TreeNode,
    targetDir: String?,
    isSourceContext: Boolean,
    canNewResource: Boolean,
    onNewFile: (dirPath: String, segments: List<PackageSegment>) -> Unit,
    onNewFolder: (dirPath: String, segments: List<PackageSegment>) -> Unit,
    onNewResource: (TreeNode) -> Unit,
    onNewImageAsset: (TreeNode) -> Unit,
    onNewSource: (dirPath: String, lang: NewSourceLang, segments: List<PackageSegment>) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButtonCa(CaIcons.plus, stringResource(Res.string.filetree_new), onClick = { open = true }, boxSize = 22, iconSize = 14)
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            NewActionItems(
                node,
                targetDir,
                isSourceContext,
                canNewResource,
                onNewFile,
                onNewFolder,
                onNewResource,
                onNewImageAsset,
                onNewSource
            ) { open = false }
        }
    }
}

/**
 * A compacted package's name (`com.example.compose`) drawn as individual segments. Each **prefix** segment is
 * tappable and opens a "New ▸" menu scoped to *that* package, so a class can be created at a middle level the
 * single row would otherwise hide. The final segment is plain text, so tapping it (like tapping the row
 * elsewhere) falls through to the row's expand/collapse.
 */
@Composable
private fun PackageSegmentsLabel(
    node: TreeNode,
    segments: List<PackageSegment>,
    onNewFile: (dirPath: String, segments: List<PackageSegment>) -> Unit,
    onNewFolder: (dirPath: String, segments: List<PackageSegment>) -> Unit,
    onNewResource: (TreeNode) -> Unit,
    onNewSource: (dirPath: String, lang: NewSourceLang, segments: List<PackageSegment>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val lastIndex = segments.lastIndex
    // A package reads left to right in every locale: a Row under RTL would lay the levels out backwards
    // (`budgetapp.example.com`). The menus each level opens are UI, so they get the outer direction.
    val outerDirection = androidx.compose.ui.platform.LocalLayoutDirection.current
    // Row measures unweighted children first, so the deepest level (unweighted) gets its width before the
    // prefix levels (weighted, not filling) share what is left and ellipsize. In a narrow drawer that keeps
    // `com.acme.feature` reading as `c….a….feature`, not a full prefix with the leaf squeezed out.
    dev.ide.ui.LtrContent {
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        // Still against the row's start edge, which is the right one under RTL, like every other row's name.
        horizontalArrangement = if (outerDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) {
            androidx.compose.foundation.layout.Arrangement.End
        } else {
            androidx.compose.foundation.layout.Arrangement.Start
        },
    ) {
        segments.forEachIndexed { i, seg ->
            if (i > 0) Text(".", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Left)
            // packageName carries the cumulative level (`com.example`); show just this leaf.
            val leaf = seg.packageName.substringAfterLast('.')
            if (i == lastIndex) {
                Text(
                    leaf,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Left,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            } else {
                var open by remember { mutableStateOf(false) }
                Box(Modifier.weight(1f, fill = false)) {
                    Text(
                        leaf,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.Left,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(Ca.radius.xs))
                            .clickable { open = true }
                            .padding(horizontal = 2.dp),
                    )
                    androidx.compose.runtime.CompositionLocalProvider(
                        androidx.compose.ui.platform.LocalLayoutDirection provides outerDirection,
                    ) {
                    CaDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        MenuSectionLabel(stringResource(Res.string.filetree_new_in, seg.packageName))
                        NewActionItems(
                            node,
                            seg.dirPath,
                            isSourceContext = true,
                            canNewResource = false,
                            onNewFile,
                            onNewFolder,
                            onNewResource,
                            onNewImageAsset = {},
                            onNewSource = onNewSource,
                        ) { open = false }
                    }
                    }
                }
            }
        }
    }
    }
}

/** The row's padding before its first level: the pill's 6dp inset is outside it, this is inside. */
private val TREE_ROW_INSET = 6.dp

/** Outer horizontal inset of a row's pill ([TreeRowContent]'s `padding(horizontal = 6.dp)`). */
private val TREE_PILL_INSET = 6.dp

/** Half the caret glyph's 14dp width: guides run under the caret of the level they belong to. */
private val CARET_CENTER = 7.dp

/**
 * How far each nesting level shifts a row. Tighter on touch, where the tree lives in a ~300dp drawer and a deep
 * package (`src/main/java/com/acme/feature`) would otherwise spend half the width on indent; the guide lines
 * carry the structure the smaller step no longer shows on its own.
 */
@Composable
private fun treeIndentStep(): Dp = if (touchInput) 12.dp else 16.dp

/**
 * One faint vertical line per ancestor level, under that ancestor's caret, as in VS Code and IntelliJ. They span
 * the row's full height so they join up across rows, which is what makes "inside this folder" versus "a sibling
 * of it" readable at a glance. Measured from the row's start edge, which is its right edge under RTL.
 */
private fun DrawScope.drawIndentGuides(depth: Int, step: Dp, color: Color) {
    if (depth <= 0) return
    val stroke = 1.dp.toPx()
    val rtl = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl
    for (level in 0 until depth) {
        val fromStart = (TREE_PILL_INSET + TREE_ROW_INSET + step * level + CARET_CENTER).toPx()
        val x = if (rtl) size.width - fromStart else fromStart
        drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = stroke)
    }
}

/**
 * The name a row shows. A Java or Kotlin source file drops its extension, as IntelliJ does, because the J/K
 * badge beside it already says what it is and on a phone those five characters are part of the name that would
 * otherwise be cut. `.kts` scripts keep theirs (`build.gradle.kts` reads wrong without it).
 */
internal fun TreeNode.displayName(): String {
    if (kind != NodeKind.File) return name
    val ext = when (iconId) {
        "java" -> ".java"
        "kotlin" -> ".kt"
        else -> return name
    }
    return if (name.endsWith(ext) && name.length > ext.length) name.dropLast(ext.length) else name
}

@Composable
private fun NodeIcon(node: TreeNode, open: Boolean) {
    TreeIconImage(TreeIcons.resolve(node.iconId), 17, open)
}

@Composable
private fun gitColor(status: GitStatus): Color = when (status) {
    GitStatus.Added -> Ide.colors.gitAdded
    GitStatus.Modified -> Ide.colors.gitModified
    GitStatus.Deleted -> Ide.colors.gitDeleted
    GitStatus.Untracked -> Ide.colors.gitUntracked
}

/**
 * Pull-to-refresh where there is a finger to pull with; a plain [Box] elsewhere. On Compose for web the
 * Material3 [PullToRefreshBox] keeps showing the content it first composed: a later recomposition of its
 * `content` (a new row in the list, a moved highlight) never reaches the screen until the panel is rebuilt.
 * A mouse has no use for the gesture anyway (the tree's menu has Refresh).
 *
 * `inline` matters: the plain [Box] then composes [content] in the caller's own scope, so a changed row list or active
 * file reaches the screen with the caller's recomposition, as it would not through a scope of its own.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private inline fun RefreshableBox(
    isRefreshing: Boolean,
    noinline onRefresh: () -> Unit,
    modifier: Modifier,
    crossinline content: @Composable BoxScope.() -> Unit,
) {
    if (isMobilePlatform) PullToRefreshBox(isRefreshing = isRefreshing, onRefresh = onRefresh, modifier = modifier) { content() }
    else Box(modifier) { content() }
}
