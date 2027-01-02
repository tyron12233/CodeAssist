package dev.ide.ui.components

import androidx.compose.runtime.collectAsState
import dev.ide.ui.generated.resources.buildc_tab_debug
import dev.ide.ui.backend.UiDebugStatus
import dev.ide.ui.backend.UiDebugState
import dev.ide.ui.LocalBackendText
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.key
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import dev.ide.ui.LtrContent
import dev.ide.ui.itemsKeyed
import dev.ide.ui.clipForClipboard
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import dev.ide.ui.dialog.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import dev.ide.ui.backend.AdPlacement
import dev.ide.ui.backend.AppLogLineUi
import dev.ide.ui.backend.AppLogUi
import dev.ide.ui.backend.BuildDiagnosticUi
import dev.ide.ui.backend.BuildLogLine
import dev.ide.ui.backend.BuildState
import dev.ide.ui.backend.BuildStepUi
import dev.ide.ui.backend.ConsoleChunk
import dev.ide.ui.backend.ConsoleChunkKind
import dev.ide.ui.backend.consoleLines
import dev.ide.ui.backend.consoleText
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.IndexUiStatus
import dev.ide.ui.backend.RunStatus
import dev.ide.ui.backend.StepStatus
import dev.ide.ui.backend.UiLogLevel
import dev.ide.ui.backend.UiSeverity
import dev.ide.ui.ext.ToolWindowAnchor
import dev.ide.ui.LocalHostFileActions
import dev.ide.ui.LocalPluginFileOpener
import dev.ide.ui.LocalPluginNavigator
import dev.ide.ui.ext.ToolWindowContext
import dev.ide.ui.ext.ToolWindowContribution
import dev.ide.ui.ext.ToolWindowRegistry
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Motion
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.buildc_build
import dev.ide.ui.generated.resources.buildc_notice_dismiss
import dev.ide.ui.generated.resources.buildc_notice_details
import dev.ide.ui.generated.resources.buildc_notice_less
import dev.ide.ui.generated.resources.stop
import dev.ide.ui.generated.resources.run
import dev.ide.ui.generated.resources.buildc_status_idle
import dev.ide.ui.generated.resources.buildc_status_running
import dev.ide.ui.generated.resources.buildc_status_succeeded
import dev.ide.ui.generated.resources.buildc_status_failed
import dev.ide.ui.generated.resources.run_stopped
import dev.ide.ui.generated.resources.buildc_copied
import dev.ide.ui.generated.resources.buildc_copy
import dev.ide.ui.generated.resources.buildc_working
import dev.ide.ui.generated.resources.buildc_tab_problems
import dev.ide.ui.generated.resources.buildc_tab_log
import dev.ide.ui.generated.resources.buildc_tab_steps
import dev.ide.ui.generated.resources.buildc_tab_logcat
import dev.ide.ui.generated.resources.buildc_exit_fullscreen
import dev.ide.ui.generated.resources.buildc_fullscreen
import dev.ide.ui.generated.resources.buildc_logcat_empty
import dev.ide.ui.generated.resources.buildc_logcat_connected
import dev.ide.ui.generated.resources.buildc_logcat_waiting
import dev.ide.ui.generated.resources.buildc_logcat_idle
import dev.ide.ui.generated.resources.buildc_filter_all
import dev.ide.ui.generated.resources.buildc_filter_errors
import dev.ide.ui.generated.resources.buildc_filter_warnings
import dev.ide.ui.generated.resources.buildc_no_problems
import dev.ide.ui.generated.resources.buildc_no_problems_match
import dev.ide.ui.generated.resources.buildc_ungroup
import dev.ide.ui.generated.resources.buildc_verbose_hidden
import dev.ide.ui.generated.resources.buildc_verbose_off
import dev.ide.ui.generated.resources.buildc_verbose_on
import dev.ide.ui.generated.resources.buildc_group_by_task
import dev.ide.ui.generated.resources.buildc_empty_log
import dev.ide.ui.generated.resources.buildc_no_log_match
import dev.ide.ui.generated.resources.buildc_general
import dev.ide.ui.generated.resources.buildc_no_steps
import dev.ide.ui.generated.resources.buildc_indexing
import dev.ide.ui.generated.resources.buildc_filter_log
import dev.ide.ui.generated.resources.buildc_loglevel_all
import dev.ide.ui.generated.resources.buildc_loglevel_warnings
import dev.ide.ui.generated.resources.buildc_loglevel_errors
import dev.ide.ui.generated.resources.buildc_step_up_to_date
import dev.ide.ui.generated.resources.buildc_step_no_source
import dev.ide.ui.generated.resources.buildc_step_skipped
import dev.ide.ui.generated.resources.clear
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * Build & run console: a persistent header (live status pill, error/warning counts, elapsed time, a
 * Run/Stop control + Copy), a thin running-progress strip, and three tabs over the build's output —
 *  - **Problems**: the structured diagnostics a build streamed, grouped by file with a severity filter and
 *    the captured source snippet; each row jumps to its `file:line` in the editor ([onOpenDiagnostic]).
 *  - **Log**: the raw transcript, grouped by the task that produced each line (collapsible), with a level
 *    filter and a text search.
 *  - **Steps**: the task-engine graph with real per-task status.
 * Surface-agnostic — it draws no background of its own, so it reads correctly both as a persistent right
 * pane and as a phone bottom-sheet. The caller sizes it via [modifier]; the active tab fills the rest.
 *
 * The console is taken off screen whenever it is collapsed, and each tab whenever another is picked. What the
 * user had set up (the tab, the filters, where each list was scrolled to) lives in [memory], so a caller that
 * keeps one [BuildConsoleMemory] for as long as the project is open gives the console back as it was left.
 */
@Composable
fun BuildConsole(
    buildState: BuildState,
    indexStatus: IndexUiStatus,
    onRun: () -> Unit,
    onStop: () -> Unit,
    onCollapse: () -> Unit,
    modifier: Modifier = Modifier,
    /** Whether the host can build; false hides Run rather than offering a button that does nothing. */
    canRun: Boolean = true,
    onOpenDiagnostic: (BuildDiagnosticUi) -> Unit = {},
    /** Backend for plugin BOTTOM tool-window tabs; null hides them (e.g. backends/tests without one). */
    backend: IdeBackend? = null,
    activeFilePath: String? = null,
    /** Live logcat-style logs from the running (debug) app, shown in the Logcat tab. */
    appLog: AppLogUi = AppLogUi(),
    /**
     * The large-screen layout (the docked bottom pane): the tabs sit in the header row, each tab's filters fit on
     * one row, and the log fills the pane edge to edge. The caller then passes no padding; the console pads its
     * own controls. False is the phone sheet's stacked layout.
     */
    wide: Boolean = false,
    /** What the console keeps while it is off screen. The default lasts only as long as this composition. */
    memory: BuildConsoleMemory = remember { BuildConsoleMemory() },
) {
    val running = buildState.status == RunStatus.Running
    val errors = buildState.diagnostics.count { it.severity == UiSeverity.Error }
    val warnings = buildState.diagnostics.count { it.severity == UiSeverity.Warning }
    val done = buildState.steps.count { it.status.isSettled }

    // Plugin-contributed BOTTOM tool windows appear as extra tabs after the built-in three. Additive: the
    // built-in tabs are unchanged. Needs a backend for the tool-window context, so gated on it.
    val pluginTabs = if (backend != null) ToolWindowRegistry.forAnchor(ToolWindowAnchor.BOTTOM) else emptyList()

    var tab by memory::tab
    var activePluginTab by memory::pluginTab
    // The debugger's tab, once a Debug run has started; it comes forward whenever the program pauses.
    val debug = backend?.debug
    val debugState by (debug?.state ?: remember { kotlinx.coroutines.flow.MutableStateFlow(UiDebugState()) }).collectAsState()
    val showDebug = debug != null && debugState.status != UiDebugStatus.Idle
    LaunchedEffect(debugState.status, debugState.frames) {
        if (debugState.status == UiDebugStatus.Paused) {
            tab = BuildTab.Debug
            activePluginTab = null
        }
    }
    // Pull the errors front-and-center the moment a build fails (but never override the user otherwise). Once
    // per failed build: the console coming back on screen is not the build failing again, and it returns to the
    // tab it was left on.
    val run = buildRunOf(buildState.log)
    LaunchedEffect(buildState.status, run) {
        if (buildState.status == RunStatus.Failed && memory.failureShown != run) {
            memory.failureShown = run
            if (errors > 0 || warnings > 0) {
                tab = BuildTab.Problems
                activePluginTab = null
            }
        }
    }

    // A notice the user hid stays hidden for this project until its text changes (a different minSdk, say).
    val bannerKey = buildState.banner?.let { "buildc.bannerDismissed." + (backend?.project?.rootPath + "|" + it).hashCode() }
    var bannerDismissed by remember(bannerKey) {
        mutableStateOf(bannerKey != null && backend?.settings?.preference(bannerKey) == "true")
    }
    val tabs: @Composable () -> Unit = {
        ConsoleTabs(
            tab, errors, warnings, done, buildState.steps.size, appLog, pluginTabs, activePluginTab,
            debugTab = if (showDebug) debugState.status else null,
            onSelect = { tab = it; activePluginTab = null },
            onSelectPlugin = { activePluginTab = it },
            inline = wide,
        )
    }
    CompositionLocalProvider(LocalWideConsole provides wide) {
    BoxWithConstraints(modifier) {
    val paneHeight = maxHeight
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (wide) 6.dp else 10.dp)) {
        Header(
            buildState, errors, warnings, tab, activePluginTab != null, canRun, onRun, onStop, onCollapse,
            inlineTabs = if (wide) tabs else null,
        )
        if (wide) Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
        if (indexStatus.building) Box(Modifier.chromePadding()) { IndexingSection(indexStatus) }
        val banner = buildState.banner
        if (banner != null && !bannerDismissed) {
            NoticeStrip(banner, Modifier.chromePadding()) {
                bannerDismissed = true
                bannerKey?.let { backend?.settings?.setPreference(it, "true") }
            }
        }
        if (running) Box(Modifier.chromePadding()) { RunningStrip(buildState.steps) }
        if (!wide) tabs()
        Box(Modifier.fillMaxWidth().weight(1f)) {
            val plugin = pluginTabs.firstOrNull { it.id == activePluginTab }
            if (plugin != null && backend != null) {
                val ctxBackend: IdeBackend = backend
                val hostFileActions = LocalHostFileActions.current
                val navigate = LocalPluginNavigator.current
                val openInEditor = LocalPluginFileOpener.current
                val ctx = remember(ctxBackend, activeFilePath, hostFileActions, navigate, openInEditor) {
                    object : ToolWindowContext {
                        override val backend = ctxBackend
                        override val activeFilePath = activeFilePath
                        override val fileActions = hostFileActions
                        override fun openScreen(id: String) = navigate(id)
                        override fun openFile(path: String, offset: Int) = openInEditor(path, offset)
                    }
                }
                plugin.content(ctx)
            } else when (tab) {
                // Problems / Log / Logcat show compiler and runtime output verbatim: `file:line`, timestamps,
                // level and tag columns, indented snippets and stack traces. An RTL locale would mirror those
                // columns and strand each line's indent on the wrong edge, so they opt out of RTL while the
                // console's own chrome (tabs, filters, header) stays mirrored with the rest of the app.
                BuildTab.Problems -> LtrContent { Box(Modifier.chromePadding()) { ProblemsTab(buildState.diagnostics, memory, onOpenDiagnostic) } }
                BuildTab.Log -> LtrContent { LogTab(buildState.log, running, memory.log) }
                BuildTab.Steps -> Box(Modifier.chromePadding()) { StepsTab(buildState.steps) }
                BuildTab.Logcat -> LtrContent { LogcatTab(appLog, memory.logcat) { backend?.build?.clearAppLog() } }
                BuildTab.Debug -> if (debug != null) LtrContent { Box(Modifier.chromePadding()) { DebugPanel(debug, debugState) } }
            }
        }
        // The console footer's ad: a compact native card while nothing is building (a natural pause), and a
        // banner a few seconds into a running build, while the log is being watched rather than tapped. Each only
        // in a console tall enough to spare the room; neither renders unless ads are active.
        if (running) BuildRunningBannerSlot(paneHeight, Modifier.chromePadding())
        else FooterAdSlot(AdPlacement.BUILD_CONSOLE, paneHeight)
    }
    }
    }
}

/** Whether the console is in its large-screen layout (see [BuildConsole]'s `wide`). */
private val LocalWideConsole = staticCompositionLocalOf { false }

/** In the wide console, the horizontal inset of the controls; the log lists themselves run edge to edge. */
@Composable
private fun Modifier.chromePadding(): Modifier = if (LocalWideConsole.current) padding(horizontal = 12.dp) else this

/** The surface of the Log and Logcat lists: a bordered card on the phone sheet, flush with the pane when wide. */
@Composable
private fun Modifier.consoleListSurface(): Modifier =
    if (LocalWideConsole.current) {
        background(Ide.colors.consoleBg).padding(horizontal = 12.dp, vertical = 6.dp)
    } else {
        background(Ide.colors.consoleBg, RoundedCornerShape(Ca.radius.md))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
            .padding(10.dp)
    }

/** The filter field's width in a wide toolbar, where filling the row would leave a search box ~1,700px long. */
private val WideSearchWidth = 260.dp

internal enum class BuildTab { Problems, Log, Steps, Logcat, Debug }

/**
 * What a [BuildConsole] keeps while it is not on screen: the tab that was open, each tab's filters, and where its
 * lists were scrolled to. The console is removed from the screen when it is collapsed (and on a phone it covers
 * the editor, so it is collapsed often); with one of these kept by the host for as long as the project is open, it
 * comes back as it was left and not on the top of a fresh Log tab.
 */
@Stable
class BuildConsoleMemory {
    internal var tab by mutableStateOf(BuildTab.Log)
    internal var pluginTab by mutableStateOf<String?>(null)

    /** The failed build whose problems were already brought forward (see [buildRunOf]). */
    internal var failureShown: Any? = null

    internal var problemFilter by mutableStateOf(ProblemFilter.All)
    internal val problems = LazyListState()
    internal val log = LogTabMemory()
    internal val logcat = LogcatMemory()
}

/** The Log tab's part of a [BuildConsoleMemory]. */
@Stable
internal class LogTabMemory {
    var level by mutableStateOf(LogLevelFilter.All)
    var query by mutableStateOf("")
    var grouped by mutableStateOf(true)
    var verbose by mutableStateOf(false)
    val collapsed = mutableStateMapOf<String, Boolean>()
    val list = TailedList()

    /** The build the scroll position belongs to, and how much of its log has been seen. */
    var run: Any? = null
    var seen = 0
}

/** The Logcat tab's part of a [BuildConsoleMemory]. */
@Stable
internal class LogcatMemory {
    var level by mutableStateOf(LogLevelFilter.All)
    var query by mutableStateOf("")
    val list = TailedList()
}

/**
 * A growing list's scroll, and whether it is [following] its end.
 *
 * The scroll state is the object itself, handed to whichever `LazyColumn` shows the list next, so the position
 * outlives the list leaving the screen. [following] is what tailing asks before it moves anything: true while the
 * reader is at the end, false from the moment they scroll back to read, true again when they return to the end.
 */
@Stable
internal class TailedList {
    val state = LazyListState()
    var following by mutableStateOf(true)
}

/**
 * Something that is the same for every state of one build and different for the next: its first log line. A new
 * build starts a new log, which is what tells a console that was off screen that its old scroll position is about
 * another build's output.
 */
private fun buildRunOf(log: List<BuildLogLine>): Any? = log.firstOrNull()?.let { it.timestampMs to it.message }

private fun LazyListState.showsItsEnd(): Boolean {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull() ?: return true
    return last.index >= info.totalItemsCount - 1
}

/**
 * Keeps [list] on its last row while [tailing] (a build is running, an app is connected), unless the reader has
 * scrolled away from the end. Before, every new line scrolled to the end whatever the reader was doing, so a log
 * could not be read while it grew.
 */
@Composable
private fun FollowTail(list: TailedList, count: Int, tailing: Boolean) {
    val state = list.state
    // A finger on the list stops the tailing at once, so the next line does not pull the list from under it.
    val dragged by state.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(dragged) { if (dragged) list.following = false }
    LaunchedEffect(state) {
        // The first value is only the state when this list came on screen, not a scroll that ended.
        snapshotFlow { state.isScrollInProgress }.drop(1).collect { scrolling ->
            if (scrolling) return@collect
            // Ending on the last row follows again. Ending anywhere else stops following only when the scroll went
            // backwards: our own scroll to the end, cut short by the next line arriving, also ends short of it.
            if (state.showsItsEnd()) list.following = true
            else if (state.lastScrolledBackward) list.following = false
        }
    }
    LaunchedEffect(count, tailing) {
        if (tailing && list.following && count > 0) runCatching { state.animateScrollToItem(count - 1) }
    }
}

/** The tab's display name, shared by its tab chip and its copy button's label/tooltip. */
private val BuildTab.label: StringResource
    get() = when (this) {
        BuildTab.Problems -> Res.string.buildc_tab_problems
        BuildTab.Log -> Res.string.buildc_tab_log
        BuildTab.Steps -> Res.string.buildc_tab_steps
        BuildTab.Logcat -> Res.string.buildc_tab_logcat
        BuildTab.Debug -> Res.string.buildc_tab_debug
    }

/** True for a step that has settled (won't change again this build) — for the running-progress fraction. */
private val StepStatus.isSettled: Boolean
    get() = this == StepStatus.Done || this == StepStatus.UpToDate ||
            this == StepStatus.NoSource || this == StepStatus.Skipped || this == StepStatus.Failed

// ---------------------------------------------------------------------------
// Header + running strip
// ---------------------------------------------------------------------------

@Composable
private fun Header(
    state: BuildState,
    errors: Int,
    warnings: Int,
    tab: BuildTab,
    pluginActive: Boolean,
    canRun: Boolean,
    onRun: () -> Unit,
    onStop: () -> Unit,
    onCollapse: () -> Unit,
    /** The wide layout's tabs, placed after the title instead of on a row of their own. */
    inlineTabs: (@Composable () -> Unit)? = null,
) {
    val running = state.status == RunStatus.Running
    Row(
        Modifier.chromePadding().then(if (inlineTabs != null) Modifier.padding(top = 6.dp) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        SeasonalBuildGlyph(state.status, size = 18.dp) {
            Icon(CaIcons.terminal, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            stringResource(Res.string.buildc_build),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold
        )
        if (state.moduleName.isNotEmpty()) {
            Text(
                state.moduleName,
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // On the phone the name takes the slack and gives way first, so the controls on the right
                // (down to the hide button) never get pushed off a narrow sheet.
                modifier = if (inlineTabs == null) Modifier.weight(1f) else Modifier,
            )
        }
        if (inlineTabs != null) {
            Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(16.dp).background(MaterialTheme.colorScheme.outlineVariant))
            // Offset by the tab underline's height, so the tab labels line up with the title, not above it.
            Box(Modifier.weight(1f).padding(top = 7.dp)) { inlineTabs() }
        } else if (state.moduleName.isEmpty()) {
            Spacer(Modifier.weight(1f))
        }
        if (errors > 0) MiniCount(CaIcons.error, errors, MaterialTheme.colorScheme.error)
        if (warnings > 0) MiniCount(CaIcons.warning, warnings, Ide.colors.warning)
        if (state.elapsedMs > 0 && !running) {
            Text(
                "${state.elapsedMs / 1000.0}s",
                color = MaterialTheme.colorScheme.outline,
                style = Ide.type.codeSmall,
                maxLines = 1,
                softWrap = false
            )
        }
        StatusPill(state.status, state.stopped)
        // The window's actions fade when the console is idle and not hovered (see ToolWindowFrame); the
        // build's own status above stays.
        Row(
            Modifier.toolWindowActionsAlpha(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
        val (copyTab, copyProvide) = copyForTab(state, tab, pluginActive)
        if (copyProvide != null) CopyButton(stringResource(copyTab.label), copyProvide)
        if (running) IconButtonCa(
            CaIcons.stop,
            stringResource(Res.string.stop),
            onStop,
            boxSize = 28,
            iconSize = 16,
            tint = MaterialTheme.colorScheme.error
        )
        else if (canRun) IconButtonCa(
            CaIcons.play,
            stringResource(Res.string.run),
            onRun,
            boxSize = 28,
            iconSize = 16,
            tint = Ide.colors.run
        )
        ToolWindowPaneButtons()
        HideToolWindowButton(onCollapse)
        }
    }
}

/** A small icon + count pill for the header's error/warning summary. */
@Composable
private fun MiniCount(icon: ImageVector, count: Int, color: Color) {
    Row(
        Modifier.background(color.copy(alpha = 0.16f), RoundedCornerShape(Ca.radius.pill))
            .padding(horizontal = 7.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(icon, null, Modifier.size(12.dp), tint = color)
        Text("$count", color = color, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun StatusPill(status: RunStatus, stopped: Boolean = false) {
    val (text, color) = when (status) {
        RunStatus.Failed if stopped -> stringResource(Res.string.run_stopped) to MaterialTheme.colorScheme.onSurfaceVariant
        RunStatus.Idle -> stringResource(Res.string.buildc_status_idle) to MaterialTheme.colorScheme.onSurfaceVariant
        RunStatus.Running -> stringResource(Res.string.buildc_status_running) to MaterialTheme.colorScheme.primary
        RunStatus.Succeeded -> stringResource(Res.string.buildc_status_succeeded) to Ide.colors.run
        RunStatus.Failed -> stringResource(Res.string.buildc_status_failed) to MaterialTheme.colorScheme.error
    }
    Chip(text, fill = color.copy(alpha = 0.16f), textColor = color)
}

/**
 * The copy target for the active tab: the whole Problems / Log / Steps transcript as pasteable text. Copying
 * the full set (not just the filtered view) is deliberate — it's the only practical way to capture a build off
 * a device with no `adb`/logcat. Returns a null provider when there's nothing to copy (or a plugin tab owns
 * the pane), which hides the button. The text is built on demand so an empty tap never pays for it.
 */
private fun copyForTab(
    state: BuildState,
    tab: BuildTab,
    pluginActive: Boolean,
): Pair<BuildTab, (() -> String)?> {
    if (pluginActive) return tab to null
    return when (tab) {
        BuildTab.Problems -> tab to (
            if (state.diagnostics.isEmpty()) null
            else fun(): String = renderProblemsForCopy(state.diagnostics))
        BuildTab.Log -> tab to (
            if (state.log.isEmpty()) null
            else fun(): String = state.log.joinToString("\n", transform = ::renderLogForCopy))
        BuildTab.Steps -> tab to (
            if (state.steps.isEmpty()) null
            else fun(): String = renderStepsForCopy(state.steps))
        // The Logcat tab's buffer isn't in BuildState, and its copy-all button lives in its own toolbar (so
        // it's reachable full-screen too), so nothing to copy from the header — no provider hides it.
        BuildTab.Logcat, BuildTab.Debug -> tab to null
    }
}

/**
 * Copies [provide]'s text to the clipboard in one tap and flips to a check for ~1.5s as confirmation. The
 * text is built lazily on click, so a large transcript costs nothing until the user actually copies it.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun CopyButton(label: String, provide: () -> String, boxSize: Int = 28) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500.milliseconds); copied = false
        }
    }
    IconButtonCa(
        if (copied) CaIcons.check else CaIcons.copy,
        if (copied) stringResource(Res.string.buildc_copied) else stringResource(Res.string.buildc_copy, label),
        onClick = {
            // Rendering a long build's whole transcript is too slow for the main thread.
            scope.launch {
                val text = withContext(Dispatchers.Default) { clipForClipboard(provide()) }
                clipboard.setText(AnnotatedString(text))
            }
            copied = true
        },
        boxSize = boxSize,
        iconSize = 16,
        tint = if (copied) Ide.colors.run else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun renderLogForCopy(l: BuildLogLine): String = buildString {
    if (l.timeLabel.isNotEmpty()) {
        append(l.timeLabel); append(' ')
    }
    if (!l.task.isNullOrEmpty()) {
        append('['); append(l.task); append("] ")
    }
    append(plainMessage(l.message))
}

/** One compiler-style line per diagnostic — `severity: file:line:col: message [source]` + any snippet. */
private fun renderProblemsForCopy(diagnostics: List<BuildDiagnosticUi>): String =
    diagnostics.joinToString("\n", transform = ::renderProblemForCopy)

private fun renderProblemForCopy(d: BuildDiagnosticUi): String = buildString {
    append(
        when (d.severity) {
            UiSeverity.Error -> "error"
            UiSeverity.Warning -> "warning"
            UiSeverity.Info -> "info"
            UiSeverity.Hint -> "hint"
        }
    )
    append(": ")
    d.file?.let { f ->
        append(f)
        if (d.line > 0) {
            append(':'); append(d.line)
            if (d.column > 0) {
                append(':'); append(d.column)
            }
        }
        append(": ")
    }
    append(d.message)
    val source = d.source.ifEmpty { d.kind }
    if (source.isNotEmpty()) {
        append(" ["); append(source); append(']')
    }
    d.detail?.takeIf { it.isNotBlank() }?.let {
        append('\n'); append(it.trimEnd())
    }
}

/** One line per build step — `name  STATUS` — mirroring the Steps tab. */
private fun renderStepsForCopy(steps: List<BuildStepUi>): String =
    steps.joinToString("\n") { "${it.name}  ${stepStatusLabel(it.status)}" }

private fun stepStatusLabel(status: StepStatus): String = when (status) {
    StepStatus.Pending -> "PENDING"
    StepStatus.Running -> "RUNNING"
    StepStatus.Done -> "DONE"
    StepStatus.UpToDate -> "UP-TO-DATE"
    StepStatus.NoSource -> "NO-SOURCE"
    StepStatus.Skipped -> "SKIPPED"
    StepStatus.Failed -> "FAILED"
}

/** A live progress bar over the step graph while a build runs: the current step + a done/total fraction. */
@Composable
private fun RunningStrip(steps: List<BuildStepUi>) {
    if (steps.isEmpty()) return
    val total = steps.size
    val done = steps.count { it.status.isSettled }
    val runningCount = steps.count { it.status == StepStatus.Running }
    val current = steps.firstOrNull { it.status == StepStatus.Running }?.name
    // Count an in-flight step as half-complete so the bar nudges forward the instant a step starts —
    // the running step is represented in the fill, not only in the label. Then tween between targets so
    // the bar glides smoothly instead of snapping each time a step settles.
    val target = ((done + runningCount * 0.5f) / total).coerceIn(0f, 1f)
    val progress by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(durationMillis = Motion.BASE, easing = Motion.soft),
        label = "buildProgress",
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                current?.let(::shortTask) ?: stringResource(Res.string.buildc_working),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            Text("$done/$total", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall)
        }
        if (isHalloween()) {
            PumpkinProgress(progress = { progress }, modifier = Modifier.fillMaxWidth().height(12.dp))
        } else if (isWinter()) {
            StarlightProgress(progress = { progress }, modifier = Modifier.fillMaxWidth().height(12.dp))
        } else {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().height(3.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Tab bar
// ---------------------------------------------------------------------------

@Composable
private fun ConsoleTabs(
    tab: BuildTab,
    errors: Int,
    warnings: Int,
    stepsDone: Int,
    stepsTotal: Int,
    appLog: AppLogUi,
    pluginTabs: List<ToolWindowContribution>,
    activePluginTab: String?,
    /** The debug session's status while there is one to show; null hides the Debug tab. */
    debugTab: UiDebugStatus?,
    onSelect: (BuildTab) -> Unit,
    onSelectPlugin: (String) -> Unit,
    /** In the wide header: no full-width rule under the tabs (the header draws one across the pane). */
    inline: Boolean = false,
) {
    // A built-in tab reads as selected only while no plugin tab is active.
    val builtInActive = activePluginTab == null
    Column {
        // Horizontally scrollable so the tabs never clip on a narrow sheet / pane.
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            TabItem(
                stringResource(Res.string.buildc_tab_problems),
                builtInActive && tab == BuildTab.Problems,
                badge = (errors + warnings).takeIf { it > 0 }?.toString(),
                badgeColor = if (errors > 0) MaterialTheme.colorScheme.error else Ide.colors.warning
            ) { onSelect(BuildTab.Problems) }
            TabItem(stringResource(Res.string.buildc_tab_log), builtInActive && tab == BuildTab.Log) { onSelect(BuildTab.Log) }
            TabItem(
                stringResource(Res.string.buildc_tab_steps),
                builtInActive && tab == BuildTab.Steps,
                badge = stepsTotal.takeIf { it > 0 }?.let { "$stepsDone/$it" },
                badgeColor = MaterialTheme.colorScheme.outline
            ) { onSelect(BuildTab.Steps) }
            // A green dot when a debug app is connected, else the line count once any logs have arrived.
            TabItem(
                stringResource(Res.string.buildc_tab_logcat),
                builtInActive && tab == BuildTab.Logcat,
                badge = if (appLog.connected) "●" else appLog.lines.size.takeIf { it > 0 }?.toString(),
                badgeColor = if (appLog.connected) Ide.colors.success else MaterialTheme.colorScheme.outline,
            ) { onSelect(BuildTab.Logcat) }
            if (debugTab != null) {
                TabItem(
                    stringResource(Res.string.buildc_tab_debug),
                    builtInActive && tab == BuildTab.Debug,
                    badge = if (debugTab == UiDebugStatus.Paused) "●" else null,
                    badgeColor = Ide.colors.warning,
                ) { onSelect(BuildTab.Debug) }
            }
            // Plugin-contributed BOTTOM tool windows.
            pluginTabs.forEach { tw ->
                TabItem(LocalBackendText.current.tr(tw.title), activePluginTab == tw.id) { onSelectPlugin(tw.id) }
            }
        }
        if (!inline) Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
    }
}

@Composable
private fun TabItem(
    label: String,
    selected: Boolean,
    badge: String? = null,
    badgeColor: Color = MaterialTheme.colorScheme.primary,
    onClick: () -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    Column(
        // IntrinsicSize.Max gives the column a concrete content width (it sits in a horizontally-scrollable
        // row, so the incoming max width is unbounded) — the selected underline then matches the tab's width.
        Modifier.width(IntrinsicSize.Max)
            .clickable(interactionSource, indication = null, onClick = onClick)
            .padding(top = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                label,
                color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            )
            badge?.let {
                Box(
                    Modifier.background(
                        badgeColor.copy(alpha = 0.18f),
                        RoundedCornerShape(Ca.radius.pill)
                    ).padding(horizontal = 6.dp, vertical = 1.dp)
                ) {
                    Text(
                        it,
                        color = badgeColor,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Box(
            Modifier.fillMaxWidth().height(2.dp).background(
                if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                RoundedCornerShape(Ca.radius.pill)
            )
        )
    }
}

// ---------------------------------------------------------------------------
// Problems tab
// ---------------------------------------------------------------------------

@Composable
private fun ProblemsTab(diagnostics: List<BuildDiagnosticUi>, memory: BuildConsoleMemory, onOpen: (BuildDiagnosticUi) -> Unit) {
    var filter by memory::problemFilter
    // Counting, filtering and sorting by file walk every diagnostic, and a build can stream thousands: in the
    // background, one pass at a time, as the log tab does.
    val inputs by rememberUpdatedState(diagnostics to filter)
    val view by produceState<ProblemsView?>(null) {
        snapshotFlow { inputs }.conflate().collect { (all, f) ->
            value = withContext(Dispatchers.Default) { problemsView(all, f) }
        }
    }
    val errors = view?.errors ?: 0
    val warnings = view?.warnings ?: 0
    val shown = view?.shown.orEmpty()

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ConsoleChip(stringResource(Res.string.buildc_filter_all, diagnostics.size), filter == ProblemFilter.All) {
                filter = ProblemFilter.All
            }
            if (errors > 0) ConsoleChip(stringResource(Res.string.buildc_filter_errors, errors), filter == ProblemFilter.Errors) {
                filter = ProblemFilter.Errors
            }
            if (warnings > 0) ConsoleChip(
                stringResource(Res.string.buildc_filter_warnings, warnings),
                filter == ProblemFilter.Warnings
            ) { filter = ProblemFilter.Warnings }
            Spacer(Modifier.weight(1f))
            // In-tab copy-all so Problems can be copied without hunting the header control (#1599).
            if (diagnostics.isNotEmpty()) {
                CopyButton(
                    stringResource(BuildTab.Problems.label),
                    provide = { renderProblemsForCopy(diagnostics) },
                    boxSize = 30,
                )
            }
        }
        if (view == null && diagnostics.isNotEmpty()) {
            Spacer(Modifier.weight(1f)) // the first pass is still running
        } else if (shown.isEmpty()) {
            EmptyState(
                if (diagnostics.isEmpty()) stringResource(Res.string.buildc_no_problems) else stringResource(Res.string.buildc_no_problems_match),
                Modifier.weight(1f).fillMaxWidth()
            )
        } else {
            val groups = view?.groups.orEmpty()
            // Selectable so a problem message / captured snippet can be lifted out by hand; the header's
            // Copy button grabs the whole set. Row taps still jump to file:line (tap = click, long-press /
            // drag = select).
            // Selection is scoped PER ROW (each item wraps its own SelectionContainer) rather than one
            // container around the LazyColumn: a selected row that scrolls out of view is disposed and
            // unregistered, after which the outer SelectionManager dereferences its stale selectable id and
            // throws NoSuchElementException in getSelectionLayout (a top on-device crash). Per-item selection
            // ties the selectable to the item's own composition lifecycle, so there is never a stale id.
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = memory.problems,
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                for ((file, items) in groups) {
                    if (file.isNotEmpty()) item { key(file, items.size) { SelectionContainer { ProblemFileHeader(file, items.size) } } }
                    items(items) { d -> key(d) { SelectionContainer { ProblemRow(d, indented = file.isNotEmpty(), onOpen) } } }
                }
            }
        }
    }
}

internal enum class ProblemFilter { All, Errors, Warnings }

private fun ProblemFilter.keep(s: UiSeverity): Boolean = when (this) {
    ProblemFilter.All -> true
    ProblemFilter.Errors -> s == UiSeverity.Error
    ProblemFilter.Warnings -> s == UiSeverity.Warning
}

/** The Problems tab's counts and rows for one filter. */
private class ProblemsView(
    val errors: Int,
    val warnings: Int,
    val shown: List<BuildDiagnosticUi>,
    val groups: List<Pair<String, List<BuildDiagnosticUi>>>,
)

private fun problemsView(diagnostics: List<BuildDiagnosticUi>, filter: ProblemFilter): ProblemsView {
    val shown = diagnostics.filter { filter.keep(it.severity) }
    return ProblemsView(
        errors = diagnostics.count { it.severity == UiSeverity.Error },
        warnings = diagnostics.count { it.severity == UiSeverity.Warning },
        shown = shown,
        groups = groupByFile(shown),
    )
}

/** Stable grouping: located diagnostics by file (errors-first within), then the un-located bucket last. */
private fun groupByFile(diagnostics: List<BuildDiagnosticUi>): List<Pair<String, List<BuildDiagnosticUi>>> =
    diagnostics.withIndex()
        .sortedWith(compareBy({ it.value.severity != UiSeverity.Error }, { it.index }))
        .groupBy { it.value.file ?: "" }
        .map { (file, items) -> file to items.map { it.value } }
        .sortedBy { it.first.isEmpty() } // "" (General) sinks to the bottom

@Composable
private fun ProblemFileHeader(file: String, count: Int) {
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(CaIcons.file, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.outline)
        Text(
            file.substringAfterLast('/').substringAfterLast('\\'),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
        Text("$count", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ProblemRow(
    d: BuildDiagnosticUi,
    indented: Boolean,
    onOpen: (BuildDiagnosticUi) -> Unit
) {
    val clickable = d.file != null
    Column(
        Modifier.fillMaxWidth()
            .then(if (clickable) Modifier.clickable { onOpen(d) } else Modifier)
            .padding(start = if (indented) 19.dp else 0.dp, top = 3.dp, bottom = 3.dp),
    ) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                severityIcon(d.severity),
                null,
                Modifier.size(14.dp).padding(top = 1.dp),
                tint = severityColor(d.severity)
            )
            Text(
                d.message,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f)
            )
            if (d.line > 0) Text(
                ":${d.line}",
                color = MaterialTheme.colorScheme.outline,
                style = Ide.type.codeSmall
            )
            Text(
                d.source.ifEmpty { d.kind },
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.bodySmall
            )
        }
        // The captured source snippet / caret context (the compiler's offending line), if any.
        d.detail?.takeIf { it.isNotBlank() }?.let { snippet ->
            Text(
                snippet.trimEnd(),
                color = MaterialTheme.colorScheme.outline,
                style = Ide.type.codeSmall,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 22.dp, top = 2.dp),
            )
        }
    }
}

@Composable
private fun severityIcon(s: UiSeverity) = when (s) {
    UiSeverity.Error -> CaIcons.error
    UiSeverity.Warning -> CaIcons.warning
    else -> CaIcons.info
}

@Composable
private fun severityColor(s: UiSeverity): Color = when (s) {
    UiSeverity.Error -> MaterialTheme.colorScheme.error
    UiSeverity.Warning -> Ide.colors.warning
    else -> MaterialTheme.colorScheme.primary
}

// ---------------------------------------------------------------------------
// Log tab
// ---------------------------------------------------------------------------

@Composable
private fun LogTab(log: List<BuildLogLine>, running: Boolean, memory: LogTabMemory) {
    var level by memory::level
    var query by memory::query
    var grouped by memory::grouped
    // Off by default: the build's own bookkeeping (cache hits, per-class dex accounting, a crashed tool's
    // stack frames) is logged at DEBUG and stays out of the way until someone is actually diagnosing the
    // build rather than their code. The header's Copy always takes the whole log, verbose or not, so a bug
    // report carries the detail without the user having to find this switch first.
    var verbose by memory::verbose
    val collapsed = memory.collapsed

    // A new build starts a new log. Where the last one was being read says nothing about this one: back to its
    // end, following it. (The log of one build only grows, so a shorter one is also a new build.)
    val run = buildRunOf(log)
    LaunchedEffect(run, log.size) {
        if (memory.run != run || log.size < memory.seen) {
            if (memory.run != null || memory.seen > 0) {
                memory.list.following = true
                memory.list.state.requestScrollToItem(0)
            }
            memory.run = run
        }
        memory.seen = log.size
    }

    val q = query.trim()
    // Filtering and grouping walk the whole log, and a build appends to it many times a second: done on the
    // main thread for every line, a long build's log made the console stall. One computation at a time runs in
    // the background; lines that arrive meanwhile are taken together by the next one.
    val inputs by rememberUpdatedState(LogTabInputs(log, level, q, verbose, grouped, collapsed.toMap()))
    val view by produceState<LogTabView?>(null) {
        snapshotFlow { inputs }.conflate().collect { value = withContext(Dispatchers.Default) { logTabView(it) } }
    }
    val hiddenByVerbose = view?.hidden ?: 0

    val wide = LocalWideConsole.current
    val levelChips: @Composable () -> Unit = {
        LogLevelFilter.entries.forEach { f -> ConsoleChip(stringResource(f.label), f == level) { level = f } }
        // Says the quiet log is a choice, not the whole story, and where the rest went.
        if (hiddenByVerbose > 0) {
            Text(
                stringResource(Res.string.buildc_verbose_hidden, hiddenByVerbose),
                color = MaterialTheme.colorScheme.outline,
                style = Ide.type.codeSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 2.dp),
            )
        }
    }
    Column(Modifier.fillMaxSize()) {
        // Wide: one row, filters on the left and a capped search field with the actions on the right. Phone: the
        // search row above the filter row.
        Row(
            Modifier.fillMaxWidth().chromePadding().padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (wide) 6.dp else 8.dp)
        ) {
            if (wide) {
                levelChips()
                Spacer(Modifier.weight(1f))
                SearchField(query, { query = it }, Modifier.width(WideSearchWidth))
            } else {
                SearchField(query, { query = it }, Modifier.weight(1f))
            }
            if (log.isNotEmpty()) {
                CopyButton(
                    stringResource(BuildTab.Log.label),
                    provide = { log.joinToString("\n", transform = ::renderLogForCopy) },
                    boxSize = 30,
                )
            }
            IconButtonCa(
                CaIcons.layers, if (grouped) stringResource(Res.string.buildc_ungroup) else stringResource(Res.string.buildc_group_by_task),
                onClick = { grouped = !grouped }, boxSize = 30, iconSize = 16,
                tint = if (grouped) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            IconButtonCa(
                CaIcons.eye,
                if (verbose) stringResource(Res.string.buildc_verbose_off) else stringResource(Res.string.buildc_verbose_on),
                onClick = { verbose = !verbose }, boxSize = 30, iconSize = 16,
                tint = if (verbose) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!wide) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) { levelChips() }
        }
        Box(Modifier.weight(1f).fillMaxWidth().consoleListSurface()) {
            val v = view
            if (v == null) {
                // The first pass over the log is still running.
            } else if (!v.anyShown) {
                // A sentence in the UI's language, not log output: UI type, and its own reading side.
                Text(
                    if (log.isEmpty()) stringResource(Res.string.buildc_empty_log) else stringResource(Res.string.buildc_no_log_match),
                    color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else if (v.grouped) {
                LogList(v.items, running, memory.list) { task -> collapsed[task] = !(collapsed[task] ?: false) }
            } else {
                LogList(v.items, running, memory.list) {}
            }
        }
    }
}

/** What the log tab shows is computed from; equal inputs show the same thing. */
private data class LogTabInputs(
    val log: List<BuildLogLine>,
    val level: LogLevelFilter,
    val query: String,
    val verbose: Boolean,
    val grouped: Boolean,
    val collapsed: Map<String, Boolean>,
)

/** The log tab's rows for one [LogTabInputs], and how many DEBUG lines the quiet view leaves out. */
private class LogTabView(val anyShown: Boolean, val grouped: Boolean, val items: List<LogDisplay>, val hidden: Int)

private fun logTabView(inputs: LogTabInputs): LogTabView {
    val q = inputs.query
    val hidden = if (inputs.verbose) 0 else inputs.log.count { it.level == UiLogLevel.Debug }
    // With each line's place in the whole log: what the list knows the row by (see [LogDisplay.key]).
    val filtered = inputs.log.withIndex().filter { (_, it) ->
        (inputs.verbose || it.level != UiLogLevel.Debug) && inputs.level.keep(it.level) &&
            (q.isEmpty() || plainMessage(it.message).contains(q, true) || (it.task?.contains(q, true) == true))
    }
    val items = if (inputs.grouped) buildGroups(filtered, inputs.collapsed)
    else filtered.map { LogDisplay.Line(it.value, showTask = true, showTime = true, index = it.index) }
    return LogTabView(filtered.isNotEmpty(), inputs.grouped, items, hidden)
}

internal enum class LogLevelFilter(val label: StringResource, val keep: (UiLogLevel) -> Boolean) {
    All(Res.string.buildc_loglevel_all, { true }),
    Warnings(Res.string.buildc_loglevel_warnings, { it == UiLogLevel.Warn || it == UiLogLevel.Error }),
    Errors(Res.string.buildc_loglevel_errors, { it == UiLogLevel.Error }),
}

private sealed interface LogDisplay {
    /**
     * What the list knows this row by, the same for as long as the build runs: a line's place in the whole log
     * (which only grows), a group's task. A row the reader is on then stays put when lines are added above it,
     * as they are all the time in the grouped log, where a task's new output joins its group and not the end.
     */
    val key: Any

    data class Header(val task: String, val count: Int, val expanded: Boolean) : LogDisplay {
        override val key: Any get() = "task:$task"
    }

    data class Line(val line: BuildLogLine, val showTask: Boolean, val showTime: Boolean, val index: Int) : LogDisplay {
        override val key: Any get() = index
    }
}

/** Group lines by the task that produced them (first-appearance order); a collapsed group shows only its header. */
private fun buildGroups(
    lines: List<IndexedValue<BuildLogLine>>,
    collapsed: Map<String, Boolean>
): List<LogDisplay> {
    val groups = LinkedHashMap<String, MutableList<IndexedValue<BuildLogLine>>>()
    for (l in lines) groups.getOrPut(l.value.task ?: "") { ArrayList() }.add(l)
    return buildList {
        for ((task, ls) in groups) {
            val expanded = collapsed[task] != true
            add(LogDisplay.Header(task, ls.size, expanded))
            if (expanded) ls.forEach {
                add(LogDisplay.Line(it.value, showTask = false, showTime = false, index = it.index))
            }
        }
    }
}

@Composable
private fun LogList(items: List<LogDisplay>, running: Boolean, list: TailedList, onToggle: (String) -> Unit) {
    val listState = list.state
    // Tail the output while a build runs, for as long as the reader stays at its end; once it settles, leave the
    // scroll where the user put it. The state is the console's own (see [TailedList]), so it is also where the
    // list opens the next time it is shown.
    FollowTail(list, items.size, tailing = running)
    // Mobile hides the timestamp to reclaim width; drag the rows sideways to peek it (it snaps back).
    // Desktop keeps it inline. See [PeekTimestampReveal].
    PeekTimestampReveal(TimeSlotWidth, Modifier.fillMaxSize()) { reveal, slotPx ->
        LogColumn(items, listState, onToggle, reveal, slotPx)
    }
}

@Composable
private fun LogColumn(
    items: List<LogDisplay>,
    listState: LazyListState,
    onToggle: (String) -> Unit,
    reveal: (() -> Float)?,
    slotPx: Float,
) {
    // Per-row SelectionContainer (not one around the LazyColumn): a selected line disposed by auto-tail
    // scrolling would otherwise leave the outer SelectionManager with a stale selectable id -> NoSuchElement
    // crash. Whole-log copy is the tab's Copy button.
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        itemsKeyed(items, key = { it.key }) { item ->
            // Keyed by the row's content as well: a slot reused for another line (a new build's log, a group
            // toggled) gets a fresh SelectionContainer. Changing the text under a live selection fails Compose's
            // "miss-crossed selection" check and crashes mid-drag.
            key(item) { SelectionContainer {
                when (item) {
                    is LogDisplay.Header -> LogGroupHeader(
                        item.task,
                        item.count,
                        item.expanded
                    ) { onToggle(item.task) }

                    is LogDisplay.Line -> LogLineRow(
                        item.line,
                        item.showTask,
                        item.showTime,
                        reveal,
                        slotPx
                    )
                }
            } }
        }
    }
}

@Composable
private fun LogGroupHeader(task: String, count: Int, expanded: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            if (expanded) CaIcons.caretDown else CaIcons.caretRight,
            null,
            Modifier.size(12.dp),
            tint = MaterialTheme.colorScheme.outline
        )
        Text(
            task.ifEmpty { stringResource(Res.string.buildc_general) },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = Ide.type.codeSmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        // Right after the task name rather than at the far edge, where on a wide pane it lost its row.
        Text("$count", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
    }
}

/** Width reserved for the peek-on-drag timestamp gutter (mobile). */
private val TimeSlotWidth = 84.dp

@Composable
private fun LogLineRow(
    line: BuildLogLine,
    showTask: Boolean,
    showTime: Boolean,
    reveal: (() -> Float)?,
    slotPx: Float,
) {
    if (reveal != null) {
        // Mobile: the timestamp is parked off the left edge and slides in as the row is dragged right,
        // so it costs no horizontal space at rest. [showTime] is moot here — the drag is the reveal.
        Box(Modifier.fillMaxWidth().padding(start = 14.dp, top = 1.dp, bottom = 1.dp)) {
            Row(
                Modifier.fillMaxWidth().graphicsLayer { translationX = reveal() },
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showTask && !line.task.isNullOrEmpty()) Text(
                    shortTask(line.task!!),
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                )
                LogMessage(line, Modifier.weight(1f))
            }
            if (line.timeLabel.isNotEmpty()) Text(
                line.timeLabel,
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                modifier = Modifier.align(Alignment.TopStart)
                    .graphicsLayer {
                        val r = reveal()
                        translationX = r - slotPx
                        // Parked, it sits one slot to the left of the row's start, but the row is padded on
                        // that side and a label wider than the slot minus the padding showed its last digits
                        // there at rest ("8 > Task :app:..."). Hidden until a drag brings it in.
                        alpha = (r / slotPx).coerceIn(0f, 1f)
                    },
            )
        }
        return
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, top = 1.dp, bottom = 1.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (showTime && line.timeLabel.isNotEmpty()) Text(
            line.timeLabel,
            color = MaterialTheme.colorScheme.outline,
            style = MaterialTheme.typography.labelSmall
        )
        if (showTask && !line.task.isNullOrEmpty()) {
            Text(
                shortTask(line.task!!),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1
            )
        }
        LogMessage(line, Modifier.weight(1f))
    }
}

/**
 * A log line's message. Most are plain and drawn as they are; one a tool wrote with ANSI colors, or with carriage
 * returns redrawing a progress bar, is drawn the way a terminal would show it, each line on its own (the log is
 * filtered and grouped, so a color can't carry from one line to the next).
 */
@Composable
private fun LogMessage(line: BuildLogLine, modifier: Modifier) {
    val color = logColor(line.level, line.message)
    // A tool can log one enormous line (a classpath, a dump); laying all of it out held the main thread. The
    // row shows the start, and Copy still takes the whole line.
    val message = line.message.let { if (it.length > MAX_LOG_LINE_SHOWN) it.take(MAX_LOG_LINE_SHOWN) + " …" else it }
    if (!hasTerminalControls(message)) {
        Text(message, color = color, style = Ide.type.codeSmall, modifier = modifier)
        return
    }
    val ansi = ConsoleAnsiColors(Ide.colors.isDark, Ide.colors.consoleBg)
    val text = remember(message, color, ansi) {
        val lines = consoleLines(listOf(ConsoleChunk(message, ConsoleChunkKind.OUTPUT)), Int.MAX_VALUE)
        buildAnnotatedString {
            lines.forEachIndexed { i, l ->
                if (i > 0) append('\n')
                append(ansi.annotate(l) { color })
            }
        }
    }
    Text(text, style = Ide.type.codeSmall, modifier = modifier)
}

private fun hasTerminalControls(s: String): Boolean {
    for (c in s) if (c == '\u001b' || c == '\r' || c == '\b') return true
    return false
}

/** [message] as plain text, as the log shows it: for searching and copying. */
private fun plainMessage(message: String): String =
    if (hasTerminalControls(message)) consoleText(listOf(ConsoleChunk(message, ConsoleChunkKind.OUTPUT))) else message

@Composable
private fun logColor(level: UiLogLevel, message: String): Color = when (level) {
    UiLogLevel.Error -> MaterialTheme.colorScheme.error
    UiLogLevel.Warn -> Ide.colors.warning
    UiLogLevel.Debug -> MaterialTheme.colorScheme.outline
    UiLogLevel.Info -> if (message.startsWith("> ")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
}

/** ":app:compileJava" → "compileJava" — the leaf step name, for compact line/strip labels. */
private fun shortTask(task: String): String = task.substringAfterLast(':').ifEmpty { task }

// ---------------------------------------------------------------------------
// Logcat tab (live logs forwarded from the running debug app)
// ---------------------------------------------------------------------------

@Composable
private fun LogcatTab(appLog: AppLogUi, memory: LogcatMemory, onClear: () -> Unit) {
    // Filter/search + full-screen state are hoisted so the inline view and the full-screen overlay share them
    // (same active filter, same query, same live buffer) — toggling full-screen never loses the user's context.
    var level by memory::level
    var query by memory::query
    var fullScreen by remember { mutableStateOf(false) }

    LogcatBody(appLog, level, { level = it }, query, { query = it }, onClear, fullScreen, memory.list) { fullScreen = !fullScreen }

    // Full-screen overlay: the same live Logcat filling the whole window. Back / scrim tap dismisses.
    if (fullScreen) {
        Dialog(
            onDismissRequest = { fullScreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                Box(Modifier.fillMaxSize().padding(14.dp)) {
                    // Its own scroll: two lists on screen at once cannot share one position.
                    val overlayList = remember { TailedList() }
                    LogcatBody(appLog, level, { level = it }, query, { query = it }, onClear, fullScreen = true, overlayList) { fullScreen = false }
                }
            }
        }
    }
}

/** The Logcat tab body — status, search, the full-screen toggle, level filters, and the list — shared by the
 *  inline and full-screen views (state is hoisted by [LogcatTab]). */
@Composable
private fun LogcatBody(
    appLog: AppLogUi,
    level: LogLevelFilter,
    onLevel: (LogLevelFilter) -> Unit,
    query: String,
    onQuery: (String) -> Unit,
    onClear: () -> Unit,
    fullScreen: Boolean,
    list: TailedList,
    onToggleFullScreen: () -> Unit,
) {
    val q = query.trim()
    val filtered = remember(appLog.lines, level, q) {
        appLog.lines.filter {
            level.keep(it.level) && (q.isEmpty() || it.message.contains(q, true) || it.tag.contains(q, true))
        }
    }

    val wide = LocalWideConsole.current && !fullScreen
    Column(Modifier.fillMaxSize()) {
        // Wide: status and level filters on the left, a capped search field with the actions on the right.
        Row(
            Modifier.fillMaxWidth().then(if (wide) Modifier.chromePadding() else Modifier).padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LogcatStatus(appLog)
            if (wide) {
                LogLevelFilter.entries.forEach { f -> ConsoleChip(stringResource(f.label), f == level) { onLevel(f) } }
                Spacer(Modifier.weight(1f))
                SearchField(query, onQuery, Modifier.width(WideSearchWidth))
            } else {
                SearchField(query, onQuery, Modifier.weight(1f))
            }
            // Copy-all: the WHOLE buffer, not the filtered view (same rule as the other tabs' copy — the
            // point is capturing a run off a device with no `adb`). Hidden while there's nothing to copy.
            if (appLog.lines.isNotEmpty()) {
                val lines = appLog.lines
                CopyButton(
                    stringResource(BuildTab.Logcat.label),
                    provide = { renderLogcatForCopy(lines) },
                    boxSize = 30,
                )
            }
            IconButtonCa(
                if (fullScreen) CaIcons.collapse else CaIcons.expand,
                stringResource(if (fullScreen) Res.string.buildc_exit_fullscreen else Res.string.buildc_fullscreen),
                onClick = onToggleFullScreen,
                boxSize = 30, iconSize = 16, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            IconButtonCa(
                CaIcons.close, stringResource(Res.string.clear), onClick = onClear,
                boxSize = 30, iconSize = 16, tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!wide) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LogLevelFilter.entries.forEach { f -> ConsoleChip(stringResource(f.label), f == level) { onLevel(f) } }
            }
        }
        Box(
            if (wide) Modifier.weight(1f).fillMaxWidth().consoleListSurface()
            else Modifier.weight(1f).fillMaxWidth()
                .background(Ide.colors.consoleBg, RoundedCornerShape(Ca.radius.md))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md))
                .padding(10.dp),
        ) {
            if (filtered.isEmpty()) {
                Text(
                    if (appLog.lines.isEmpty()) stringResource(Res.string.buildc_logcat_empty)
                    else stringResource(Res.string.buildc_no_log_match),
                    color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LogcatList(filtered, appLog.connected, list)
            }
        }
    }
}

/** A colored dot + a short status: connected (green, package name) / waiting / idle. */
@Composable
private fun LogcatStatus(appLog: AppLogUi) {
    val color = if (appLog.connected) Ide.colors.success else MaterialTheme.colorScheme.outline
    val text = when {
        appLog.connected -> appLog.packageName ?: stringResource(Res.string.buildc_logcat_connected)
        appLog.packageName != null -> stringResource(Res.string.buildc_logcat_waiting)
        else -> stringResource(Res.string.buildc_logcat_idle)
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1)
    }
}

@Composable
private fun LogcatList(lines: List<AppLogLineUi>, connected: Boolean, list: TailedList) {
    val listState = list.state
    val hScroll = rememberScrollState()
    // Tail while an app is connected and the reader is at the end; once it disconnects, leave the scroll where the
    // user put it.
    FollowTail(list, lines.size, tailing = connected)
    // Android-Studio Logcat behavior: soft-wrap OFF. Each entry stays on ONE line; a long line extends to the
    // right and the whole list scrolls horizontally (swipe sideways) instead of wrapping onto extra rows.
    // Per-row selection (see LogColumn): auto-tailing disposes selected rows, so an outer SelectionContainer
    // would throw NoSuchElement from a stale selectable id. Whole-log copy is the tab's Copy button.
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().horizontalScroll(hScroll)) {
        items(lines) { key(it) { SelectionContainer { LogcatRow(it) } } }
    }
}

/**
 * One Android-Studio-style Logcat row: `time  PID-TID  <level chip>  tag  message`, the message tinted by level.
 * Long lines don't wrap — they overflow to the right (the list scrolls horizontally). A MULTI-LINE message (a
 * forwarded crash: `FATAL EXCEPTION` + its full stack trace arrives as ONE record whose message contains `\n`)
 * keeps every line: the message renders all its lines (still un-wrapped), and the metadata top-aligns with the
 * first one. A normal single-line record is unchanged.
 */
@Composable
private fun LogcatRow(line: AppLogLineUi) {
    Row(
        Modifier.padding(start = 14.dp, top = 1.dp, bottom = 1.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (line.timeLabel.isNotEmpty()) Text(
            line.timeLabel, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, softWrap = false, maxLines = 1,
        )
        if (line.pid > 0) Text(
            "${line.pid}-${line.tid}", color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, softWrap = false, maxLines = 1,
        )
        LevelChip(line.level)
        if (line.tag.isNotEmpty()) Text(
            line.tag, color = MaterialTheme.colorScheme.onSurfaceVariant, style = Ide.type.codeSmall, softWrap = false, maxLines = 1,
        )
        // No maxLines cap: explicit `\n`s in a crash stack trace each render as their own line (softWrap stays
        // off, so a single long line still overflows horizontally rather than wrapping).
        Text(line.message, color = logcatColor(line.level), style = Ide.type.codeSmall, softWrap = false)
    }
}

/** The single-letter level indicator on a tinted rounded chip (Android Studio Logcat style). */
@Composable
private fun LevelChip(level: UiLogLevel) {
    val c = logcatColor(level)
    Box(
        Modifier.size(16.dp).background(c.copy(alpha = 0.18f), RoundedCornerShape(3.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(logLevelLetter(level).toString(), color = c, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
    }
}

/** Android-Studio-faithful message tint per level: error red, warn amber, info default, debug/verbose muted. */
@Composable
private fun logcatColor(level: UiLogLevel): Color = when (level) {
    UiLogLevel.Error -> MaterialTheme.colorScheme.error
    UiLogLevel.Warn -> Ide.colors.warning
    UiLogLevel.Info -> MaterialTheme.colorScheme.onSurface
    UiLogLevel.Debug -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun logLevelLetter(level: UiLogLevel): Char = when (level) {
    UiLogLevel.Debug -> 'D'
    UiLogLevel.Info -> 'I'
    UiLogLevel.Warn -> 'W'
    UiLogLevel.Error -> 'E'
}

/**
 * The whole Logcat buffer as pasteable text — one `time  PID-TID  L/tag: message` line per record, in the
 * same shape as the on-screen row. Missing metadata is left out, and a multi-line message (a forwarded crash
 * trace arrives as ONE record) keeps its own line breaks.
 */
internal fun renderLogcatForCopy(lines: List<AppLogLineUi>): String =
    lines.joinToString("\n", transform = ::renderLogcatLineForCopy)

private fun renderLogcatLineForCopy(line: AppLogLineUi): String = buildString {
    if (line.timeLabel.isNotEmpty()) {
        append(line.timeLabel); append("  ")
    }
    if (line.pid > 0) {
        append(line.pid); append('-'); append(line.tid); append("  ")
    }
    append(logLevelLetter(line.level))
    if (line.tag.isNotEmpty()) {
        append('/'); append(line.tag)
    }
    append(": ")
    append(line.message)
}

// ---------------------------------------------------------------------------
// Steps tab
// ---------------------------------------------------------------------------

@Composable
private fun StepsTab(steps: List<BuildStepUi>) {
    if (steps.isEmpty()) {
        EmptyState(stringResource(Res.string.buildc_no_steps), Modifier.fillMaxSize())
        return
    }
    // Open on the step that is running, not the top of a long task graph: the list starts there on its first
    // frame (the tab is composed fresh each time it is selected), then follows each new running step.
    val anchor = runningStepAnchor(steps)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = anchor ?: 0)
    val runningIndex by rememberUpdatedState(steps.indexOfFirst { it.status == StepStatus.Running })
    // Cleared when the user scrolls the running step out of view, so following never fights their reading;
    // set again once a scroll ends with it back in view (or with nothing running, which covers the next build).
    // Our own animateScrollToItem ends with the running step in view, so it never clears this by itself.
    var following by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) {
                val running = runningIndex
                following = running < 0 || listState.layoutInfo.visibleItemsInfo.any { it.index == running }
            }
        }
    }
    LaunchedEffect(anchor) {
        if (anchor != null && following) runCatching { listState.animateScrollToItem(anchor) }
    }
    // Per-row selection (see LogColumn): keeps a scrolled-off selected step from crashing the outer
    // SelectionManager with a stale selectable id. Whole-list copy is the tab's Copy button.
    LazyColumn(Modifier.fillMaxSize(), state = listState, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        // Keyed by content (see LogColumn): a running step's status changes while it may be selected.
        items(steps) { key(it) { SelectionContainer { StepRow(it) } } }
    }
}

/**
 * The index the Steps list scrolls to so the running step is in view: the first running step (the earliest of
 * parallel ones, so the others show below it), with [context] settled steps above it to show where the build
 * came from. Null when nothing is running, which leaves the list where it is.
 */
internal fun runningStepAnchor(steps: List<BuildStepUi>, context: Int = 2): Int? {
    val running = steps.indexOfFirst { it.status == StepStatus.Running }
    return if (running < 0) null else (running - context).coerceAtLeast(0)
}

@Composable
internal fun StepRow(step: BuildStepUi) {
    val running = step.status == StepStatus.Running
    // A slow breathing accent tint marks the row that's executing right now (the spinner icon already
    // turns); together they make the active step unmistakable in the list.
    val tint = if (running) runningPulseAlpha() else 0f
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.primary.copy(alpha = tint), RoundedCornerShape(Ca.radius.sm))
            .padding(horizontal = 6.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StatusIcon(step.status)
        val tag = statusTag(step.status)
        NameWithTag(
            Modifier.weight(1f),
            name = {
                Text(
                    // A name too long for the row breaks after its module (`:core-ui:` then the task), where a
                    // zero-width space is put for the purpose, in preference to mid-word.
                    remember(step.name) { step.name.replace(":", ":\u200B") },
                    color = when {
                        running -> MaterialTheme.colorScheme.onSurface
                        step.status == StepStatus.Pending -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium.takeIf { running },
                )
            },
            // The "why it didn't run" tag, Gradle-style: UP-TO-DATE / NO-SOURCE / SKIPPED, dimmed.
            tag = tag?.let { { Text(stringResource(it), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall, maxLines = 1, softWrap = false) } },
        )
    }
}

/**
 * A step's name with its tag: the tag at the right edge of the same line while the two fit side by side, and
 * under the name when they do not.
 *
 * In a plain row the name took the width it wanted and the tag got what was left, so a long task name at a
 * large font size left the tag a sliver and it wrapped a letter to a line. Here neither is squeezed: the tag is
 * measured at its full width first, and the name either fits beside it on one line or has the whole row to
 * itself, wrapping there if it must.
 */
@Composable
private fun NameWithTag(modifier: Modifier, name: @Composable () -> Unit, tag: (@Composable () -> Unit)?) {
    Layout(
        content = { name(); tag?.invoke() },
        modifier = modifier,
    ) { measurables, constraints ->
        val gap = 10.dp.roundToPx()
        val width = constraints.maxWidth
        val nameBox = measurables[0]
        val tagBox = measurables.getOrNull(1)
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (tagBox == null) {
            val n = nameBox.measure(loose)
            return@Layout layout(width, n.height) { n.placeRelative(0, 0) }
        }
        val t = tagBox.measure(loose.copy(maxWidth = Constraints.Infinity))
        val sideBySide = nameBox.maxIntrinsicWidth(Constraints.Infinity) + gap + t.width <= width
        if (sideBySide) {
            val n = nameBox.measure(loose.copy(maxWidth = width - gap - t.width))
            val height = maxOf(n.height, t.height)
            layout(width, height) {
                n.placeRelative(0, (height - n.height) / 2)
                t.placeRelative(width - t.width, (height - t.height) / 2)
            }
        } else {
            val n = nameBox.measure(loose)
            layout(width, n.height + t.height) {
                n.placeRelative(0, 0)
                t.placeRelative(0, n.height)
            }
        }
    }
}

/** A slow breathing alpha (~0.05 ↔ 0.15) for the currently-running step's row tint. */
@Composable
private fun runningPulseAlpha(): Float {
    val transition = rememberInfiniteTransition(label = "stepPulse")
    val alpha by transition.animateFloat(
        initialValue = 0.05f,
        targetValue = 0.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 950, easing = Motion.soft),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "stepPulseAlpha",
    )
    return alpha
}

private fun statusTag(status: StepStatus): StringResource? = when (status) {
    StepStatus.UpToDate -> Res.string.buildc_step_up_to_date
    StepStatus.NoSource -> Res.string.buildc_step_no_source
    StepStatus.Skipped -> Res.string.buildc_step_skipped
    else -> null
}

@Composable
private fun StatusIcon(status: StepStatus) {
    when (status) {
        StepStatus.Pending ->
            Box(
                Modifier.size(15.dp)
                    .border(1.5.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(Ca.radius.pill))
            )

        StepStatus.Running ->
            CircularProgressIndicator(
                Modifier.size(14.dp),
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 2.dp
            )

        StepStatus.Done -> Icon(CaIcons.check, null, Modifier.size(15.dp), tint = Ide.colors.run)
        // up-to-date = real (cached) result, a muted check; no-source/skipped = no work, a faint dot.
        StepStatus.UpToDate -> Icon(
            CaIcons.check,
            null,
            Modifier.size(15.dp),
            tint = MaterialTheme.colorScheme.outline
        )

        StepStatus.NoSource, StepStatus.Skipped ->
            Icon(CaIcons.dot, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.outline)

        StepStatus.Failed -> Icon(CaIcons.error, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.error)
    }
}

// ---------------------------------------------------------------------------
// Shared bits
// ---------------------------------------------------------------------------

/**
 * An informational notice above the tabs (the first-build and minSdk dexing notes), on one line: the text
 * truncates, with Details to read it in full, and ✕ hides it ([onDismiss] remembers that). Quiet accent styling:
 * it's reassurance, not an error.
 */
@Composable
private fun NoticeStrip(text: String, modifier: Modifier = Modifier, onDismiss: () -> Unit) {
    var expanded by remember(text) { mutableStateOf(false) }
    var overflows by remember(text) { mutableStateOf(false) }
    Row(
        modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f), RoundedCornerShape(Ca.radius.sm))
            .padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = if (expanded) Alignment.Top else Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            CaIcons.info, null,
            Modifier.padding(top = if (expanded) 7.dp else 0.dp).size(14.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Text(
            text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            maxLines = if (expanded) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) overflows = it.hasVisualOverflow },
            modifier = Modifier.weight(1f).padding(vertical = 6.dp),
        )
        if (overflows || expanded) {
            Text(
                stringResource(if (expanded) Res.string.buildc_notice_less else Res.string.buildc_notice_details),
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(Ca.radius.sm))
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            )
        }
        IconButtonCa(CaIcons.close, stringResource(Res.string.buildc_notice_dismiss), onDismiss, boxSize = 26, iconSize = 14)
    }
}

@Composable
private fun IndexingSection(status: IndexUiStatus) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(CaIcons.layers, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
            Text(
                status.message.ifEmpty { stringResource(Res.string.buildc_indexing) },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium
            )
            if (status.fraction in 0.0..1.0) {
                Spacer(Modifier.weight(1f))
                Text(
                    "${(status.fraction * 100).toInt()}%",
                    color = MaterialTheme.colorScheme.outline,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (status.fraction in 0.0..1.0) {
            LinearProgressIndicator(
                progress = { status.fraction.toFloat() },
                modifier = Modifier.fillMaxWidth().height(3.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(3.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHigh
            )
        }
    }
}

@Composable
private fun EmptyState(text: String, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium)
    }
}

/** A pill toggle for the Problems severity / Log level filters. */
@Composable
private fun ConsoleChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        Modifier
            .background(
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh,
                RoundedCornerShape(Ca.radius.pill)
            )
            .border(
                1.dp,
                if (selected) Color.Transparent else MaterialTheme.colorScheme.outlineVariant,
                RoundedCornerShape(Ca.radius.pill)
            )
            .clickable(interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(
            label,
            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** The Log tab's text filter. */
@Composable
private fun SearchField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(CaIcons.search, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(
                stringResource(Res.string.buildc_filter_log),
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.bodyMedium
            )
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (value.isNotEmpty()) {
            Icon(
                CaIcons.close,
                stringResource(Res.string.clear),
                Modifier.size(14.dp)
                    .clickable(interactionSource, indication = null) { onValueChange("") },
                tint = MaterialTheme.colorScheme.outline
            )
        }
    }
}

/** The most of one log line a row lays out. */
private const val MAX_LOG_LINE_SHOWN = 4_000
