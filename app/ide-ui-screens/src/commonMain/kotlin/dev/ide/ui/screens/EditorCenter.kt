package dev.ide.ui.screens

import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.widthIn
import dev.ide.ui.generated.resources.run
import dev.ide.ui.generated.resources.buildc_tab_debug
import dev.ide.ui.backend.RunTaskOption
import dev.ide.ui.backend.UiActionItem
import dev.ide.ui.LocalBackendText
import dev.ide.ui.platform.excludeSystemGestures
import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.TestOutput
import dev.ide.ui.LocalPluginFileOpener
import dev.ide.ui.LocalPluginNavigator
import dev.ide.ui.theme.Ide
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import dev.ide.ui.platform.transientStatusBarHeight
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextRange
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import dev.ide.ui.EditorViewMode
import dev.ide.ui.IdeUiState
import dev.ide.ui.OpenFile
import dev.ide.ui.EditorPane
import dev.ide.ui.actions.dispatchAction
import dev.ide.ui.backend.IndexUiStatus
import dev.ide.ui.backend.UiActionContext
import dev.ide.ui.backend.UiActionPlaces
import dev.ide.ui.backend.UiCompatibilityInfo
import dev.ide.ui.components.DepsProgressBar
import dev.ide.ui.components.EditorTopBar
import org.jetbrains.compose.resources.stringResource
import dev.ide.ui.generated.resources.toolchain_warning_many
import dev.ide.ui.generated.resources.show_details
import dev.ide.ui.generated.resources.gradle_mode_title
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.components.NoOpenFilesView
import dev.ide.ui.components.RecentFileEntry
import dev.ide.ui.components.TabsStrip
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.generated.resources.zen_exit
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.platform.touchInput
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.ui.unit.dp
import dev.ide.ui.editor.BlockEditor
import dev.ide.ui.editor.CaretStyle
import dev.ide.ui.editor.CodeEditor
import dev.ide.ui.editor.engine.DaemonPass
import dev.ide.ui.editor.core.isLarge
import dev.ide.ui.editor.engine.EditorEngineDaemon
import dev.ide.ui.editor.folding.FoldRegion
import dev.ide.ui.editor.preview.ComposePreviewPane
import dev.ide.ui.editor.preview.MarkdownPreviewPane
import dev.ide.ui.editor.preview.PluginPreviewPane
import dev.ide.ui.editor.preview.ResourcePreviewPane
import dev.ide.ui.ext.EditorPreviewRegistry
import dev.ide.ui.ext.ViewModeContext
import dev.ide.ui.ext.ViewModeRegistry
import dev.ide.ui.editor.preview.isMarkdownPreviewable
import dev.ide.ui.editor.preview.isPreviewable
import dev.ide.ui.ext.ToolWindowAnchor
import dev.ide.ui.ext.ToolWindowRegistry
import dev.ide.ui.ext.UiPluginHost
import dev.ide.ui.platform.isMobilePlatform
import dev.ide.ui.theme.Motion
import kotlinx.coroutines.launch
import dev.ide.ui.actions.applyWorkspaceEdits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/**
 * Top bar + deps progress + tabs + breadcrumb row + the code canvas — the editor column shared by both
 * layouts. The wide layout frames everything below the bar with its stripes and panes (see [frame]). When no file is open it shows a placeholder; otherwise it runs the per-file analysis + breadcrumb
 * effects and renders the active [EditorViewMode] (code / blocks / preview / split).
 */
/** The Learn task banner while a lesson runs in this project, provided by [EditorScreen]; null otherwise. */
internal val LocalLessonBanner = androidx.compose.runtime.staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

/** The open project's notice about a plugin it needs and does not have, provided by [EditorScreen]; null otherwise. */
internal val LocalProjectNotice = androidx.compose.runtime.staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

@Composable
internal fun EditorCenter(
    state: IdeUiState,
    indexStatus: IndexUiStatus,
    compact: Boolean,
    modifier: Modifier,
    /** The top bar's back arrow: asks to close the project. */
    onCloseProject: () -> Unit,
    /** Live navigator-open fraction from the compact layout's push drawer (gesture-accurate); null on
     *  layouts without one — the top-bar icon then eases 0↔1 off [IdeUiState.leftOpen] instead. */
    navFraction: (() -> Float)? = null,
    /** Lays out the editor body below the top bar. The wide layout passes one that places the body between its
     *  stripes and panes; null renders the body directly under the bar. */
    frame: (@Composable (editorBody: @Composable () -> Unit) -> Unit)? = null,
) {
    val project = state.backend.project
    // A language server's own edits (workspace/applyEdit outside a command): applied like a multi-file fix.
    LaunchedEffect(state.backend) {
        state.backend.editor.externalEdits.collect { edits -> state.applyWorkspaceEdits(edits) }
    }
    // Local history for the active tab, opened from the top bar's ⋯ menu.
    if (state.localHistoryOpen) {
        val file = state.active
        if (file == null) state.localHistoryOpen = false
        else LocalHistorySheet(state, file, onDismiss = { state.localHistoryOpen = false })
    }
    val depsState by state.backend.deps.depsState.collectAsState()
    val depsScope = rememberCoroutineScope()
    // "Report a false error" on a diagnostic: the report is built, shown in full, then shared or copied.
    var falseErrorReport by remember { mutableStateOf<FalseErrorReportState?>(null) }
    falseErrorReport?.let { report ->
        val hostFiles = dev.ide.ui.LocalHostFileActions.current
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        FalseErrorReportDialog(
            state = report,
            onShare = if (hostFiles.canShare) ({ text ->
                depsScope.launch { state.backend.diagnostics.saveFalseErrorReport(text)?.let(hostFiles::share) }
            }) else null,
            onCopy = { text -> clipboard.setText(androidx.compose.ui.text.AnnotatedString(text)) },
            onDismiss = { falseErrorReport = null },
        )
    }
    // A `main`'s run mark, while debugging is possible, asks Run or Debug (IntelliJ's gutter menu).
    var runOrDebug by remember { mutableStateOf<RunTaskOption?>(null) }
    RunOrDebugDialog(
        option = runOrDebug,
        onRun = { runOrDebug?.let { state.startRun(it, fromGutter = true) }; runOrDebug = null },
        onDebug = {
            runOrDebug?.let { o -> state.startRun(RunTaskOption(RunGutter.debugOf(o.id), o.label, "debug"), fromGutter = true) }
            runOrDebug = null
        },
        onDismiss = { runOrDebug = null },
    )
    val pluginNavigator = LocalPluginNavigator.current
    val pluginFileOpener = LocalPluginFileOpener.current
    // Compatibility mode: non-null only for a project whose model a foreign build system's files own (Gradle,
    // Amper, a plugin's importer). Drives the top-bar compat chip + the details banner below the toolbar; the
    // chip toggles the banner. `compatEpoch` re-keys
    // the disk read so a convert/revert (which drops/re-adds the marker without changing rootPath) refreshes it
    // — otherwise the cached non-null value would leave a ghost banner/chip after converting.
    var compatEpoch by remember(project.rootPath) { mutableStateOf(0) }
    // Read off the main thread: its sync-staleness check walks the project tree, which ANR'd the editor open
    // on large projects and slow storage. `compatLoaded` gates what must wait for the first read.
    var compatInfo by remember(project.rootPath) { mutableStateOf<UiCompatibilityInfo?>(null) }
    var compatLoaded by remember(project.rootPath) { mutableStateOf(false) }
    var showCompatBanner by remember(project.rootPath) { mutableStateOf(false) }
    // Closed by the user for this project: then only the top bar's chip shows the mode (it toggles the banner),
    // not even the one-line notice. A project shared with Android Studio over git stays in compatibility mode
    // for good, and the row was in its way on every open (#1752). Remembered with the notes the user saw, so a
    // sync that reads something new brings the notice back, as does a build file changed since the last sync.
    var compatHidden by remember(project.rootPath) { mutableStateOf(false) }
    val compatHiddenKey = remember(project.rootPath) { "gradleCompat.hidden." + project.rootPath.hashCode().toUInt().toString(16) }
    fun compatSeen(info: UiCompatibilityInfo) = info.notes.joinToString("\n").hashCode().toString()
    LaunchedEffect(project.rootPath, compatEpoch) {
        val (info, hiddenFor) = withContext(Dispatchers.Default) {
            state.backend.projects.compatibilityInfo() to state.backend.settings.preference(compatHiddenKey)
        }
        compatInfo = info
        compatHidden = info != null && !info.syncNeeded && hiddenFor == compatSeen(info)
        if (!compatLoaded) {
            showCompatBanner = info != null && !compatHidden
            compatLoaded = true
        }
    }
    fun hideCompatBanner() {
        showCompatBanner = false
        val info = compatInfo ?: return
        compatHidden = true
        depsScope.launch(Dispatchers.Default) { state.backend.settings.setPreference(compatHiddenKey, compatSeen(info)) }
    }
    var showConvertDialog by remember(project.rootPath) { mutableStateOf(false) }
    // A project adopted from a folder nothing recognized (a clone). Read once per project: the marker only
    // changes when the project gains a module, which re-opens the editor anyway.
    val unrecognizedInfo = remember(project.rootPath) { state.backend.projects.unrecognizedProjectInfo() }
    var showUnrecognizedBanner by remember(project.rootPath) { mutableStateOf(unrecognizedInfo != null) }
    // One-shot: an import where "Convert to CodeAssist project" was chosen at the picker. Now that the editor
    // is open (so the reader's notes are known), run the convert flow — the confirm dialog is the gate when
    // `gradle.convert.warnUnresolved` is on (default); otherwise convert straight away. Waits for the first
    // compat read, so a compat project isn't mistaken for a native one.
    LaunchedEffect(project.rootPath, compatLoaded) {
        if (!compatLoaded || !state.pendingGradleConvertPrompt) return@LaunchedEffect
        state.pendingGradleConvertPrompt = false
        if (compatInfo == null) return@LaunchedEffect
        val warn = state.backend.settings.preference("gradle.convert.warnUnresolved")?.toBooleanStrictOrNull() != false
        if (warn) showConvertDialog = true
        else if (state.backend.projects.convertToNative().ok) { compatEpoch++; showCompatBanner = false }
    }
    // @Preview presence (enables the Design view-mode toggle + top-bar shortcut) is set by the editor daemon's
    // PREVIEWS pass below — no separate detection effect.
    var hasPreview by remember(state.active?.path) { mutableStateOf(false) }
    LaunchedEffect(state.active?.path, hasPreview) {
        if (!hasPreview) return@LaunchedEffect
        delay(PREVIEW_PREPARE_DELAY_MS) // not for a tab only passed through
        state.composePreviewHost?.prepare()
    }
    val active = state.active
    // Bumped by the Find button (top bar) to open the editor's in-file find bar (Ctrl/⌘-F is the keyboard path).
    var findEpoch by remember(active?.path) { mutableStateOf(0) }
    // Bumped by the Reformat button (top bar) to reformat the active file (Ctrl/⌘-Alt-L is the keyboard path).
    var formatEpoch by remember(active?.path) { mutableStateOf(0) }
    // Bumped by the Optimize Imports menu item to reorganize the active file's imports (Ctrl/⌘-Alt-O too).
    var optimizeImportsEpoch by remember(active?.path) { mutableStateOf(0) }
    // Plugin-contributed toolbar actions (empty until a plugin registers; enablement re-evaluated per file).
    // Evaluated in the background: each action's visibility check is plugin code.
    val toolbarActions by produceState(emptyList<UiActionItem>(), active?.path) {
        val path = active?.path
        value = withContext(Dispatchers.Default) {
            runCatching {
                state.backend.actions.actionsFor(UiActionContext(place = UiActionPlaces.MAIN_TOOLBAR, activeFilePath = path))
            }.getOrDefault(emptyList())
        }
    }
    // What plugins placed in the ⋯ menu (`mainToolbar.overflow`); resolved the same way, per active file.
    val overflowActions = rememberPlacedActions(state, UiActionPlaces.MAIN_OVERFLOW, active?.path)
    // The active build variant shown in the switcher chip. It targets the Android-app module being run
    // (derived from the run-task ids), so a non-Android project leaves it null and the chip is hidden. A
    // `variantEpoch` bump recomputes the label + re-analyzes open files after a switch.
    var variantEpoch by remember { mutableStateOf(0) }
    // Off the main thread: runTasks() looks for runnable mains, and while the index is still building (exactly
    // when the editor first opens) that is a direct scan of every source file that also waits on the Kotlin
    // parser lock the indexer holds. Read in composition it froze the UI: a Play ANR on 3.39.0
    // (KotlinMainScan.parse under EditorCenter). The chip appears once the answer lands.
    val variantModule by produceState<String?>(null, project.name, variantEpoch) {
        value = withContext(Dispatchers.Default) {
            runCatching {
                state.backend.build.runTasks().firstNotNullOfOrNull { t ->
                    listOf("androidRun:", "assemble:", "bundle:").firstOrNull { t.id.startsWith(it) }
                        ?.let { p -> t.id.removePrefix(p).substringBefore(":") }
                }
            }.getOrNull()
        }
    }
    val activeVariant = remember(project.name, variantEpoch, variantModule) {
        variantModule?.let { state.backend.build.activeVariant(it) }
    }

    val easedNav by animateFloatAsState(
        if (state.leftOpen) 1f else 0f,
        tween(Motion.BASE, easing = Motion.quiet),
        label = "navIconFraction",
    )
    // The primary RIGHT tool window (if any). On a phone the top bar shows one button to open its swipe-in
    // drawer (the desktop uses the right activity rail instead); the compact branch of EditorTopBar renders it.
    UiPluginHost.ensureLoaded()
    val rightPrimary = ToolWindowRegistry.forAnchor(ToolWindowAnchor.RIGHT).firstOrNull()
    val claudeLink = dev.ide.ui.components.rememberClaudeLinkState(state.backend)
    val density = androidx.compose.ui.platform.LocalDensity.current
    var topInWindow by remember { mutableStateOf(0.dp) }
    Box(
        modifier.onGloballyPositioned { topInWindow = with(density) { it.positionInWindow().y.toDp() } },
    ) {
        // Zen mode hid the status bar, and a swipe in from the top shows it again floating over the window, on top of
        // the tabs strip and its controls. The strip moves down for as long as it is there.
        // Only what the window does not already give: with the bar back for good (the app resumed in zen mode) the
        // root pads for it and this view starts below it, so it adds nothing; over a transient bar it starts at 0.
        val barPad by androidx.compose.animation.core.animateDpAsState(
            if (state.zenMode) (transientStatusBarHeight() - topInWindow).coerceAtLeast(0.dp) else 0.dp,
            tween(Motion.BASE, easing = Motion.quiet),
            label = "zenStatusBar",
        )
        Column(Modifier.fillMaxSize().background(Ide.colors.editorBg).padding(top = barPad)) {
            // Zen mode drops the bar; the tabs strip carries its way out.
            ChromeSlide(!state.zenMode) { EditorTopBar(
                projectName = project.name,
                indexStatus = indexStatus,
                onToggleNav = { state.toggleLeftSidebar() },
                onBack = onCloseProject,
                navFraction = navFraction ?: { easedNav },
                onOpenPalette = { state.paletteOpen = true },
                runTasks = { state.backend.build.runTasks() },
                onPickTask = { state.startRun(it) },
                selectedRunTask = state.selectedRunTask,
                currentFileRunTask = state.currentFileRunTask(),
                activeVariant = activeVariant,
                variants = {
                    variantModule?.let { state.backend.build.listVariants(it) } ?: emptyList()
                },
                onPickVariant = { v ->
                    // Switching drops the analyzers and the synthetic classes: off the main thread, then re-analyze.
                    depsScope.launch {
                        variantModule?.let { m -> withContext(Dispatchers.Default) { state.backend.build.setActiveVariant(m, v) } }
                        variantEpoch++
                        state.reanalyzeOpenFiles()
                    }
                },
                onSave = { state.saveActive() },
                hasUnsavedChanges = active?.modified == true,
                hasActiveFile = active != null,
                canUndo = active?.session?.canUndo == true,
                canRedo = active?.session?.canRedo == true,
                onUndo = { active?.session?.undo() },
                onRedo = { active?.session?.redo() },
                onFind = { if (active != null) findEpoch++ },
                onReformat = { if (active != null) formatEpoch++ },
                onOptimizeImports = { if (active != null) optimizeImportsEpoch++ },
                onLocalHistory = if (active != null && !active.readOnly) ({ state.localHistoryOpen = true }) else null,
                onToggleConsole = { state.consoleOpen = !state.consoleOpen },
                consoleOpen = state.consoleOpen,
                rightToolIconId = rightPrimary?.iconId,
                rightToolTitle = rightPrimary?.title?.let { LocalBackendText.current.tr(it) } ?: "",
                rightToolBusy = rightPrimary?.busy?.invoke(state.backend) == true,
                rightToolOpen = state.selectedRightPanel != null,
                onToggleRightTool = { rightPrimary?.let { state.toggleRightPanel(it.id) } },
                rightToolInBar = !state.rightStripeVisible,
                inlayHintsOn = state.inlayHintsEnabled,
                onToggleInlayHints = { state.inlayHintsEnabled = !state.inlayHintsEnabled },
                showPreview = hasPreview,
                previewBusy = active?.viewMode == EditorViewMode.Preview,
                onPreview = { active?.let { it.viewMode = EditorViewMode.Preview } },
                onIndexClick = { state.indexDetailOpen = true },
                compatibilityMode = compatInfo != null,
                onCompatClick = { if (showCompatBanner) hideCompatBanner() else showCompatBanner = true },
                pluginActions = toolbarActions,
                onPluginAction = { id ->
                    depsScope.launch {
                        state.dispatchAction(
                            id,
                            UiActionContext(
                                place = UiActionPlaces.MAIN_TOOLBAR,
                                activeFilePath = active?.path
                            ),
                            navigate = pluginNavigator,
                        )
                    }
                },
                overflowPluginActions = overflowActions,
                onOverflowPluginAction = { id ->
                    state.launchPlacedAction(depsScope, id, UiActionPlaces.MAIN_OVERFLOW, active?.path, navigate = pluginNavigator)
                },
                compact = compact,
                onZenMode = { state.setZen(true) },
                claudeLink = claudeLink.status,
                onUseWithClaude = if (claudeLink.available) {
                    { pluginNavigator(dev.ide.ui.backend.AgentService.SCREEN_USE_WITH_CLAUDE) }
                } else null,
            ) }
            // Everything under the top bar: the editor proper. A wide layout lays it out between its tool-window
            // stripes and panes (via [frame]) so the bar spans the whole window above them, IntelliJ-style.
            val editorBody: @Composable () -> Unit = {
                Column(Modifier.fillMaxSize().background(Ide.colors.editorBg)) {
                    // A running lesson's task banner: under the top bar, above the notices and the file tabs.
                    LocalLessonBanner.current?.invoke()
                    LocalProjectNotice.current?.invoke()
                    DepsProgressBar(depsState) { depsScope.launch { state.backend.deps.retryDependencyResolution() } }
                    // Hoisted so the notice strip can report the count and the banner can render the cards from the
                    // same state; two holders would disagree about which warnings had been dismissed.
                    val toolchain = rememberToolchainWarningState(state)
                    // ONE bar for every project notice.
                    //
                    // Collected here rather than each rendering its own strip: these are independent conditions that
                    // happen to co-occur, and ten of them stacked is half a phone screen of chrome above the code.
                    // The three that are a single sentence live in the strip; the three that need a card of their own
                    // contribute a summary line whose action reveals that card, so at most one card is ever open.
                    val notices = buildList {
                        val compat = compatInfo
                        if (compat != null && !showCompatBanner && !compatHidden) {
                            add(
                                EditorNotice(
                                    id = "gradle-compat",
                                    level = NoticeLevel.Warning,
                                    summary = stringResource(Res.string.gradle_mode_title, compat.buildSystem),
                                    actionLabel = stringResource(Res.string.show_details),
                                    onAction = { showCompatBanner = true },
                                ),
                            )
                        }
                        if (unrecognizedInfo != null && !showUnrecognizedBanner) {
                            add(
                                EditorNotice(
                                    id = "unrecognized",
                                    level = NoticeLevel.Warning,
                                    summary = unrecognizedInfo.summary,
                                    actionLabel = stringResource(Res.string.show_details),
                                    onAction = { showUnrecognizedBanner = true },
                                ),
                            )
                        }
                        // Only a RUN of warnings becomes a count here; a lone one shows its card directly, because
                        // that card carries the fix and accept actions and a one-line summary cannot.
                        if (toolchain.shown.size > 1 && !toolchain.listOpen) {
                            add(
                                EditorNotice(
                                    id = "toolchain",
                                    level = NoticeLevel.Warning,
                                    summary = stringResource(Res.string.toolchain_warning_many, toolchain.shown.size),
                                    actionLabel = stringResource(Res.string.show_details),
                                    onAction = toolchain::toggleList,
                                    onDismiss = toolchain::dismissAll,
                                ),
                            )
                        }
                        autoDisabledInspectionsNotice(state)?.let(::add)
                        androidSourcesNotice(state)?.let(::add)
                        active?.let { file ->
                            staleOnDiskNotice(state, file)?.let(::add)
                            kotlinNotConfiguredNotice(state, file)?.let(::add)
                            missingLibrariesNotice(state, file)?.let(::add)
                            readOnlyNotice(state, file)?.let(::add)
                            largeFileNotice(file)?.let(::add)
                        }
                    }
                    EditorNoticeStrip(notices)
                    compatInfo?.let { info ->
                        GradleCompatBanner(
                            state = state,
                            info = info,
                            visible = showCompatBanner,
                            compact = compact,
                            onDismiss = { hideCompatBanner() },
                            onConvert = { showConvertDialog = true },
                            // Re-read the notes (and the multiplatform target) the sync just rewrote.
                            onSynced = { compatEpoch++ },
                        )
                    }
                    // Hosted outside the compatInfo guard so it survives the marker being dropped on convert (which
                    // nulls compatInfo) and can still show its Undo/Done result step.
                    if (showConvertDialog) {
                        ConvertToNativeDialog(
                            notes = compatInfo?.notes ?: emptyList(),
                            backend = state.backend,
                            onConverted = { compatEpoch++; showCompatBanner = false },
                            onReverted = { compatEpoch++; showCompatBanner = true },
                            onClose = { showConvertDialog = false },
                        )
                    }
                    if (unrecognizedInfo != null) {
                        UnrecognizedProjectBanner(
                            info = unrecognizedInfo,
                            visible = showUnrecognizedBanner,
                            onDismiss = { showUnrecognizedBanner = false },
                        )
                    }
                    // A toolchain problem that will break a module's build (a bundled KSP processor whose generated code
                    // needs a newer runtime than the module declares): said here, with its fix, rather than left to
                    // appear as unresolved symbols in generated code after a build. Project-scoped and above the tabs,
                    // so it shows on open even with no file open, and even when the offending module (typically a `di/`
                    // one) is never opened at all.
                    ToolchainWarningBanner(toolchain, compact)
                    // One editor pane: its tab strip, breadcrumb and editor. The wide layout draws one per pane of
                    // [IdeUiState.panes]; a phone draws one for the focused pane, with every open file in its strip.
                    val paneBody: @Composable ColumnScope.(EditorPane?) -> Unit = { pane ->
                    // [pane] null: the phone, which shows every open file in one strip and the focused pane's file.
                    val panes = state.panes
                    val focusedPane = pane == null || pane === panes.focused
                    val active: OpenFile? = if (pane == null) state.active else panes.activeFile(pane)
                    val stripTabs = if (pane == null) state.openFiles else panes.filesOf(pane)
                    // A file shown in two panes is edited through one of them at a time; the other draws its own
                    // parked caret (see EditorPanes).
                    val passiveSelection: (() -> TextRange)? =
                        if (pane == null || active == null || panes.isPrimaryView(pane, active.tabId)) null
                        else ({ active.session.parkedSelections[pane.id] ?: TextRange(0) })
                    // One daemon per file, in the first pane that shows it, however many panes do.
                    val runsDaemon = pane == null || active == null || panes.daemonPane(active.tabId) === pane
                    var daemonHasPreview by remember(active?.path) { mutableStateOf(false) }
                    val hasPreviewHere = if (runsDaemon) daemonHasPreview else active?.session?.previewMarkers?.isNotEmpty() == true
                    if (focusedPane) androidx.compose.runtime.SideEffect { hasPreview = hasPreviewHere }
                    val paneFindEpoch = paneEpoch(findEpoch, focusedPane)
                    val paneFormatEpoch = paneEpoch(formatEpoch, focusedPane)
                    val paneOptimizeImportsEpoch = paneEpoch(optimizeImportsEpoch, focusedPane)
                    val paneFocusEpoch = paneEpoch(state.editorFocusEpoch, focusedPane)
                    TabsStrip(
                        openFiles = stripTabs,
                        activeIndex = stripTabs.indexOf(active),
                        onSelect = { i ->
                            val f = stripTabs.getOrNull(i)
                            if (f != null) { if (pane == null) state.selectTab(state.openFiles.indexOf(f)) else state.selectTab(pane, f) }
                        },
                        // A phone's strip is every open file, so its close actions close files outright.
                        onClose = { if (pane == null) state.closeFiles(listOf(it)) else state.close(it, pane) },
                        onCloseOthers = { keep ->
                            if (pane == null) state.closeFiles(state.openFiles.filter { it !== keep }) else state.closeOthers(keep, pane)
                        },
                        onCloseToRight = { f ->
                            if (pane == null) state.closeFiles(stripTabs.drop(stripTabs.indexOf(f) + 1)) else state.closeToRight(f, pane)
                        },
                        onCloseToLeft = { f ->
                            if (pane == null) state.closeFiles(stripTabs.take(stripTabs.indexOf(f).coerceAtLeast(0))) else state.closeToLeft(f, pane)
                        },
                        onCloseAll = { if (pane == null) state.closeAll() else state.closeAllIn(pane) },
                        backend = state.backend,
                        focused = focusedPane || !panes.isSplit,
                        dragPaneId = pane?.id,
                        tabMenuActions = { f ->
                            pane?.let { p -> splitTabActions(state, p, f) }.orEmpty() +
                                placedTabActions(state, f, depsScope, pluginNavigator)
                        },
                        trailing = if (state.zenMode && focusedPane) ({
                            // The breadcrumb row went with the rest of the chrome; its view switch stays, so a tab
                            // can still change between code, blocks and preview.
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (active != null) ActiveViewModeToggle(state, active, hasPreviewHere)
                                if (pane != null) PaneLayoutMenu(state, pane)
                                ZenExitButton { state.setZen(false) }
                            }
                        }) else pane?.let { p -> { PaneLayoutMenu(state, p) } },
                    )
                    if (active != null) {
                        if (runsDaemon) EditorDaemonEffect(state, active, indexStatus) { daemonHasPreview = it }
                        ChromeSlide(!state.zenMode) { BreadcrumbBar(state, active, hasPreviewHere) }
                        // The code editor and the preview, each as a Modifier-parameterized slot, so the single-pane modes
                        // and the Split layout can place the SAME surfaces without duplicating their (long) wiring.
                        // The editor is covered when an app-level overlay sits on top of it: the command palette or a
                        // destination sheet (either layout), or — on a phone — the file-tree / build-console bottom sheets
                        // (on desktop those are docked side panes that leave the editor interactive). A covered editor
                        // dismisses its floating popups so they don't hang over the overlay.
                        val editorObscured = state.paletteOpen || state.moreOpen ||
                                (compact && (state.leftOpen || state.consoleOpen))
                        val codeSurface: @Composable (Modifier) -> Unit = { mod ->
                            CodeEditor(
                                path = active.path,
                                session = active.session,
                                backend = state.backend,
                                modifier = mod,
                                obscured = editorObscured,
                                onSave = { state.save(active) },
                                onNavigate = { p, o -> state.openAt(p, o) },
                                onRenamed = { newPath -> state.reloadAfterRename(active.path, newPath) },
                                findEpoch = paneFindEpoch,
                                formatEpoch = paneFormatEpoch,
                                optimizeImportsEpoch = paneOptimizeImportsEpoch,
                                focusEpoch = paneFocusEpoch,
                                passiveSelection = passiveSelection,
                                // Only the pane the user is in takes the keys when a file opens.
                                focusOnOpen = focusedPane,
                                onFocused = { if (pane != null && panes.focused !== pane) panes.focus(pane) },
                                fontScale = state.editorFontScale,
                                onFontScaleChange = { state.editorFontScale = it },
                                completionAutoPopup = state.completionAutoPopup,
                                completionEnterAccepts = state.completionEnterAccepts,
                                completionDelayMs = state.completionDelayMs,
                                // scrollable2D has no wheel handling, so the free-pan mode is touch-only.
                                twoAxisScroll = state.twoAxisScrollEnabled && isMobilePlatform,
                                pinchZoom = state.pinchZoomEnabled,
                                softKeyboardSuggestions = state.softKeyboardSuggestions,
                                wordWrap = state.wordWrapEnabled,
                                wrapIndent = state.wrapIndentEnabled,
                                methodSeparators = state.methodSeparatorsEnabled,
                                importOnPaste = state.importOnPasteEnabled,
                                horizontalScrollbar = state.horizontalScrollbarEnabled,
                                scrollGutter = state.scrollGutterEnabled,
                                inlineBlame = state.inlineBlameEnabled,
                                fontLigatures = state.fontLigaturesEnabled,
                                caretStyle = CaretStyle.fromId(state.caretStyle),
                                // Tapping a @Preview gutter icon switches this tab to the Preview surface, rendering that
                                // specific composable. The editor tools (incl. the Code/Blocks/Preview switch) are pinned
                                // to the breadcrumb row, so they're already visible — making the view change easy to undo.
                                onPreview = { fn ->
                                    active.previewTarget = fn
                                    if (active.viewMode != EditorViewMode.Preview) state.countViewMode(active.path, EditorViewMode.Preview)
                                    active.viewMode = EditorViewMode.Preview
                                },
                                // A plugin editor action goes through the same dispatcher as the toolbar's, so its
                                // effects (edit, move the caret, open a file, navigate) behave identically. The caret
                                // snapshot is fetched at invoke time rather than kept on hand: it is only needed when
                                // an action actually runs, and refetching it guarantees it matches this buffer.
                                // A fix that reaches past this buffer (an import added in another file, a
                                // declaration moved) goes through the multi-file writer, which edits an open tab in
                                // place and writes a closed file through. Dropped here until it was wired up.
                                onOtherFileEdits = { edits -> state.applyWorkspaceEdits(edits) },
                                onEditorAction = { actionId, selStart, selEnd ->
                                    // A run mark (a test, a `main`) carries its Run task: start it like a pick from
                                    // Run, which also makes it the Run button's task.
                                    val runTask = when {
                                        actionId.startsWith(TestOutput.GUTTER_ACTION_PREFIX) ->
                                            actionId.removePrefix(TestOutput.GUTTER_ACTION_PREFIX)
                                        actionId.startsWith(RunGutter.ACTION_PREFIX) -> actionId.removePrefix(RunGutter.ACTION_PREFIX)
                                        else -> null
                                    }
                                    val falseError = dev.ide.ui.backend.FalseErrorReportAction.parse(actionId)
                                    if (falseError != null) {
                                        falseErrorReport = FalseErrorReportState.Building
                                        val built = runCatching {
                                            state.backend.diagnostics.falseErrorReport(
                                                active.path, active.session.doc.text, selStart, selEnd, falseError.second, falseError.first,
                                            )
                                        }.getOrNull()
                                        // Closed while it was building: leave it closed.
                                        if (falseErrorReport != null) {
                                            falseErrorReport = built?.let { FalseErrorReportState.Ready(it) } ?: FalseErrorReportState.Failed
                                        }
                                    } else if (runTask != null) {
                                        // A plugin's run mark names a task its provider lists: run it under
                                        // the provider's label. Looked up only then, and off the main thread,
                                        // because listing tasks scans sources.
                                        val option = RunGutter.option(runTask)
                                        val listed = if (!RunGutter.isUnnamed(option)) null else withContext(Dispatchers.Default) {
                                            runCatching { state.backend.build.runTasks().firstOrNull { it.id == runTask } }.getOrNull()
                                        }
                                        val picked = listed ?: option
                                        if (actionId.startsWith(RunGutter.ACTION_PREFIX) && state.backend.debug.canDebugTask(picked.id)) runOrDebug = picked
                                        else state.startRun(picked, fromGutter = true)
                                    }
                                    else state.dispatchAction(
                                        actionId,
                                        UiActionContext(
                                            place = UiActionPlaces.EDITOR,
                                            activeFilePath = active.path,
                                            selectionStart = selStart,
                                            selectionEnd = selEnd,
                                            caret = runCatching {
                                                state.backend.editor.caretContext(
                                                    active.path, active.session.doc.text, selStart,
                                                )
                                            }.getOrNull(),
                                            documentText = active.session.doc.text,
                                        ),
                                        navigate = pluginNavigator,
                                    )
                                },
                            )
                        }
                        // The plugin-contributed pane claiming this file, if any (see PluginPreviewPane).
                        val pluginPreview = EditorPreviewRegistry.forPath(active.path)
                        // `split` is true only in the Split view (editor + preview together): the Compose preview then
                        // hides its chrome bars and fits to width so dragging the divider doesn't rescale it.
                        val previewSurface: @Composable (Modifier, Boolean) -> Unit = { mod, split ->
                            when {
                                isMarkdownPreviewable(active.path) -> MarkdownPreviewPane(
                                    path = active.path,
                                    text = active.text,
                                    modifier = mod,
                                )

                                isPreviewable(active.path) -> ResourcePreviewPane(
                                    path = active.path,
                                    text = active.text,
                                    backend = state.backend,
                                    modifier = mod,
                                )

                                // A plugin's own pane, for a file kind the built-ins do not cover: a game scene, a
                                // shader, and the Android layout editor (itself a plugin). Consulted AFTER the
                                // built-ins on purpose, so a plugin cannot take a drawable or Markdown away from them.
                                pluginPreview != null -> PluginPreviewPane(
                                    preview = pluginPreview,
                                    path = active.path,
                                    text = active.text,
                                    backend = state.backend,
                                    dark = Ide.colors.isDark,
                                    onOpenFile = pluginFileOpener,
                                    onOpenScreen = pluginNavigator,
                                    modifier = mod,
                                    session = active.session,
                                    split = split,
                                )

                                else -> ComposePreviewPane(
                                    path = active.path,
                                    text = active.text,
                                    backend = state.backend,
                                    host = state.composePreviewHost,
                                    modifier = mod,
                                    selected = active.previewTarget,
                                    split = split,
                                )
                            }
                        }
                        when (active.viewMode) {
                            // Guard: only render blocks while the `blocks` plugin is enabled; otherwise fall through to
                            // the code surface (the toggle omits Blocks when disabled, so this is defence-in-depth).
                            // The Blocks model is the file's (its edit target, its selection), so a second view of
                            // the file shows the code instead of a second Blocks editor fighting over it.
                            EditorViewMode.Blocks -> if (state.blocksEnabled && passiveSelection == null &&
                                state.blocksFit(active.session.doc.chars.length)) BlockEditor(
                                path = active.path,
                                session = active.session,
                                backend = state.backend,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                previewHost = state.composePreviewHost,
                            ) else codeSurface(Modifier.weight(1f).fillMaxWidth())

                            EditorViewMode.Preview -> previewSurface(Modifier.weight(1f).fillMaxWidth(), false)
                            // Edit + watch at once: stacked on a phone (the only way both fit), side-by-side when wide.
                            EditorViewMode.Split -> SplitEditorPreview(
                                stacked = compact,
                                editor = codeSurface,
                                preview = { previewSurface(it, true) },
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                            )

                            // A mode a plugin contributed for this file. Resolved by id, so a tab restored into a
                            // mode whose plugin is no longer installed falls through to the code editor below rather
                            // than showing an empty pane.
                            else -> {
                                val contributed = ViewModeRegistry.find(active.viewMode.id)
                                    ?.takeIf { runCatching { it.appliesTo(active.path) }.getOrDefault(false) }
                                if (contributed == null) {
                                    codeSurface(Modifier.weight(1f).fillMaxWidth())
                                } else {
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        contributed.content(rememberViewModeContext(state, active))
                                    }
                                }
                            }
                        }
                    } else {
                        // The files used this session, newest first, so closing every tab is one tap from undone.
                        val root = state.backend.project.rootPath.replace('\\', '/').trimEnd('/')
                        val recent = state.recentPaths.take(5).map { path ->
                            val rel = path.replace('\\', '/').let { if (root.isNotEmpty() && it.startsWith("$root/")) it.removePrefix("$root/") else it }
                            RecentFileEntry(path, state.recentName(path), rel.substringBeforeLast('/', ""))
                        }
                        NoOpenFilesView(
                            Modifier.weight(1f).fillMaxWidth(),
                            recentFiles = recent,
                            onOpenRecent = { state.open(it.path, it.name) },
                        )
                    }
                    }
                    if (compact) {
                        Column(Modifier.weight(1f).fillMaxWidth()) { paneBody(null) }
                    } else {
                        EditorPaneArea(state, Modifier.weight(1f).fillMaxWidth()) { pane -> paneBody(pane) }
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (frame != null) frame(editorBody) else editorBody()
            }
        }
    }
}

/**
 * Slides a piece of editor chrome (the top bar, the breadcrumb row) away and back as zen mode turns on and off,
 * so the editor grows into its room instead of the whole screen jumping.
 */
@Composable
private fun ColumnScope.ChromeSlide(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(tween(Motion.BASE, easing = Motion.quiet)) + fadeIn(tween(Motion.BASE, easing = Motion.soft)),
        exit = shrinkVertically(tween(Motion.BASE, easing = Motion.quiet)) + fadeOut(tween(Motion.FAST, easing = Motion.soft)),
    ) { content() }
}

/** Zen mode's way out, at the end of the tabs strip. It opts out of the screen edge's back-gesture zone, which
 *  would otherwise take the tap once the system bars are hidden, instead of being inset clear of it (an empty strip). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ZenExitButton(onExit: () -> Unit) {
    val label = stringResource(Res.string.zen_exit)
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(label, style = MaterialTheme.typography.labelMedium) } },
        state = rememberTooltipState(),
        enableUserInput = !touchInput,
        modifier = Modifier.excludeSystemGestures().padding(end = 6.dp),
    ) {
        IconButtonCa(CaIcons.collapse, label, onExit, boxSize = 30, iconSize = 16)
    }
}

/**
 * The [ViewModeContext] a contributed pane renders against.
 *
 * It is a view OF the tab, not a copy: [ViewModeContext.text] reads the same [EditorSession] the code editor
 * edits, and [ViewModeContext.replaceText] writes through it, so a pane's edit is undoable, is analysed, and
 * marks the tab dirty exactly as typing does. Remembered on what a pane can observe rather than on the tab,
 * since the text changes on every keystroke.
 */
@Composable
private fun rememberViewModeContext(state: IdeUiState, active: OpenFile): ViewModeContext {
    // Keyed on the revision, not the text: reading the text here built the whole buffer on every keystroke, and
    // comparing it as a key walked it again.
    val revision = active.session.textRevision
    val caret = active.session.selection.min
    val navigator = LocalPluginNavigator.current
    return remember(active.path, revision, caret, state.backend, navigator) {
        object : ViewModeContext {
            override val backend = state.backend
            override val filePath = active.path
            override val text by lazy { active.text }
            override val caretOffset = caret

            override fun replaceText(start: Int, end: Int, newText: String) {
                val length = active.session.doc.length
                val from = start.coerceIn(0, length)
                val to = end.coerceIn(from, length)
                active.session.replaceRange(from, to, newText, TextRange(from + newText.length))
            }

            override fun openFile(path: String, offset: Int) {
                state.openAt(path, offset)
            }

            override fun openScreen(id: String) = navigator(id)
        }
    }
}

/**
 * Drives the editor's highlighting daemon ([EditorEngineDaemon], modelled on IntelliJ's `DaemonCodeAnalyzer`)
 * for [active] — ONE restartable, prioritized, cancellable pass run per settled edit (diagnostics → semantic →
 * inlay → folds → @Preview markers → plugin decorations) with a unified preempt-retry, replacing the old per-channel debounced
 * effects scattered across this screen and [CodeEditor]. It lives HERE (not in CodeEditor) so it runs in every
 * view mode — diagnostics + dirty state keep updating while the user is in Blocks/Preview, not just code view.
 *
 * Every result lands on the session (which shifts the overlays in place between passes), so the code canvas
 * just reads them; diagnostics additionally drive the file's dirty state, and the PREVIEWS pass reports
 * @Preview presence via [onHasPreview] to gate the Design toggle.
 */
@Composable
private fun EditorDaemonEffect(
    state: IdeUiState,
    active: OpenFile,
    indexStatus: IndexUiStatus,
    onHasPreview: (Boolean) -> Unit
) {
    val scope = rememberCoroutineScope()
    val daemon = remember(active.path) { EditorEngineDaemon(scope, state.backend, active.path) }
    daemon.onDiagnostics = { active.session.applyAnalysis(it); scope.launch { active.recomputeDirtyInBackground() } }
    daemon.onSemanticTokens = { active.session.applySemanticTokens(it) }
    daemon.onInlayHints = { active.session.applyInlayHints(it) }
    // Inlay hints for the visible lines plus one screen either side, rather than the whole file; scrolling
    // past that re-runs the inlay pass once the viewport settles.
    daemon.inlayWindow = {
        val session = active.session
        val doc = session.doc
        val visible = session.viewportLines
        val margin = visible.last - visible.first + 1
        val last = (visible.last + margin).coerceAtMost(doc.lineCount - 1).coerceAtLeast(0)
        val first = (visible.first - margin).coerceIn(0, last)
        doc.lineStart(first)..doc.lineEnd(last)
    }
    LaunchedEffect(daemon) {
        snapshotFlow { active.session.viewportLines }.collectLatest {
            delay(150)
            daemon.viewportMoved()
        }
    }
    daemon.onCodeFolds = codeFolds@{ folds ->
        val session = active.session
        val profile = session.language.profile
        // An indentation language with no backend folding still folds: by indentation, computed here from the
        // buffer. A backend that does answer (a language server's folding ranges) wins.
        if (
            folds.isEmpty() && profile.syntax == dev.ide.ui.ext.SyntaxFamily.INDENT_BLOCK &&
            state.codeFoldingEnabled && !session.doc.isLarge()
        ) {
            // A whole-file lex: on a background thread, applied only if the buffer is still the one it read.
            val doc = session.doc
            scope.launch {
                val computed = withContext(Dispatchers.Default) { dev.ide.ui.editor.core.indentBlockFolds(doc.chars, profile) }
                if (session.doc === doc) session.applyCodeFolds(computed)
            }
            return@codeFolds
        }
        val regions = run {
            folds.map {
                FoldRegion(
                    it.startOffset,
                    it.endOffset,
                    it.placeholder,
                    it.kind,
                    it.collapsedByDefault
                )
            }
        }
        session.applyCodeFolds(regions)
    }
    daemon.onComposePreviews =
        { active.session.applyComposePreviews(it); onHasPreview(it.isNotEmpty()) }
    daemon.onDecorations = { active.session.applyDecorations(it.ranges, it.gutter, it.inlays) }
    daemon.appliesTo = { pass ->
        when (pass) {
            // Semantic coloring is asked of every file's backend: Java and Kotlin have highlighters, and so do XML
            // and a plugin's language (the NDK plugin's C/C++), which this gate used to shut out by extension. A
            // backend with no highlighter answers empty at once, so the pass costs nothing for plain text.
            DaemonPass.SEMANTIC -> true
            // Folding likewise: XML and a plugin's language (a language server's folding ranges) have folds of
            // their own, and a backend without a folding service answers empty at once. @Preview markers are
            // Kotlin-only; diagnostics + inlay apply to every backend (they no-op where not provided).
            DaemonPass.FOLDS -> true

            DaemonPass.PREVIEWS -> active.path.endsWith(".kt") || active.path.endsWith(".kts")
            else -> true
        }
    }
    DisposableEffect(daemon) { onDispose { daemon.close() } }
    LaunchedEffect(
        active.path, active.session.textRevision,
        state.inlayHintsEnabled, state.semanticHighlightingEnabled, state.codeFoldingEnabled,
        state.analyzeOnTheFly, state.reparseDelayMs, state.analysisEpoch, active.session.engineSyncHeld,
    ) {
        // An in-place rename holds the engine's view of this buffer at its pre-rename text (see
        // EditorSession.engineSyncHeld): stop any run that would push it, and run again once released.
        if (active.session.engineSyncHeld) {
            daemon.close()
            return@LaunchedEffect
        }
        // Apply the user's editor/analysis prefs (Settings) to the daemon before each run. Above the large-file
        // threshold the four heavy passes are forced off regardless of the prefs: parsing + resolving a very
        // large file builds an AST and symbol index many times the source size, which OOMs a low-heap device
        // (a recurring on-device crash on budget hardware). Cheap line-based syntax highlighting is not a pass,
        // so it keeps running; a disabled pass clears its overlay via the daemon's applyEmpty.
        val large = active.session.doc.isLarge()
        daemon.inlayEnabled = state.inlayHintsEnabled && !large
        daemon.semanticEnabled = state.semanticHighlightingEnabled && !large
        daemon.foldingEnabled = state.codeFoldingEnabled && !large
        daemon.analyzeEnabled = state.analyzeOnTheFly && !large
        daemon.autoReparseDelayMs = state.reparseDelayMs
        // The document is an immutable snapshot; its text is materialized only if this run survives the delay.
        val doc = active.session.doc
        daemon.restart { doc.awaitText() }
    }
    // Re-run the daemon when the workspace index finishes building. A file opened (e.g. a restored tab) while
    // the index is still building is analyzed against an incomplete classpath/symbol index and can show stale
    // "unresolved symbol" diagnostics that resolve once indexing completes. The daemon is pull-based — it only
    // re-runs on a settled edit — so nothing re-triggers it on its own when the index catches up. Fire on the
    // building true→false transition only; a file opened in the already-built steady state is already analyzed
    // against the ready index by the edit/open effect above (the initial null state never fires).
    // Re-run when the project-wide sweep changed this file's findings. That sweep starts from whichever file
    // was edited and may report on any other, so nothing else would bring its results into an open tab.
    LaunchedEffect(daemon) {
        state.backend.editor.diagnosticsInvalidated.collect { paths ->
            if (active.path in paths && !active.session.engineSyncHeld) {
                val doc = active.session.doc
                daemon.restart { doc.awaitText() }
            }
        }
    }
    var wasIndexing by remember(active.path) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(active.path, indexStatus.building) {
        val prev = wasIndexing
        wasIndexing = indexStatus.building
        if (prev == true && !indexStatus.building && !active.session.engineSyncHeld) {
            val doc = active.session.doc
            daemon.restart { doc.awaitText() }
        }
    }
}

/** Run or Debug for a `main`'s run mark: two rows in a small centered card. */
@Composable
private fun RunOrDebugDialog(option: RunTaskOption?, onRun: () -> Unit, onDebug: () -> Unit, onDismiss: () -> Unit) {
    if (option == null) return
    // A window of its own, like the editor's other dialogs: drawn in the layout, the editor panes painted over it.
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        androidx.compose.material3.Surface(
            shape = androidx.compose.foundation.shape.RoundedCornerShape(dev.ide.ui.theme.Ca.radius.lg),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.widthIn(min = 220.dp, max = 320.dp),
        ) {
            Column(Modifier.padding(vertical = 8.dp)) {
                RunOrDebugRow(CaIcons.play, stringResource(Res.string.run), onRun)
                RunOrDebugRow(CaIcons.hammer, stringResource(Res.string.buildc_tab_debug), onDebug)
            }
        }
    }
}

@Composable
private fun RunOrDebugRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** How long a file with a `@Preview` stays open before the preview host is told to get ready for it. */
private const val PREVIEW_PREPARE_DELAY_MS = 1_000L
