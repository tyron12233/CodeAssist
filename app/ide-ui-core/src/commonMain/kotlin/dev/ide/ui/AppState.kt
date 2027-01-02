package dev.ide.ui

import dev.ide.ui.backend.UiDebugStatus
import dev.ide.ui.backend.UiBreakpoint
import dev.ide.ui.backend.UiFeatures
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.text.TextRange
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.NodeKind
import dev.ide.ui.backend.defaultExpandedTreeIds
import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.RunStatus
import dev.ide.ui.backend.RunTaskOption
import dev.ide.ui.backend.TreeNode
import dev.ide.ui.backend.TreeViewMode
import dev.ide.ui.ext.ViewModeRegistry
import dev.ide.ui.ext.ToolWindowRegistry
import dev.ide.ui.ext.ToolWindowAnchor
import dev.ide.ui.backend.UiRenameResult
import dev.ide.ui.backend.UiConflictChoice
import dev.ide.ui.backend.UiTransferItem
import dev.ide.ui.backend.UiTransferKind
import dev.ide.ui.backend.UiSymbolKey
import dev.ide.ui.backend.UiSourceRootRole
import dev.ide.ui.backend.UiSourceSetScope
import dev.ide.ui.backend.UiNewFileTemplate
import dev.ide.ui.backend.UiOpenTab
import dev.ide.ui.backend.UiOpenTabs
import dev.ide.ui.backend.UiSettings
import dev.ide.ui.backend.UiTextEdit
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.editor.core.RangeEdit
import dev.ide.ui.editor.core.mapOffsetThroughEdits
import dev.ide.ui.editor.languageFor
import dev.ide.ui.editor.preview.PreviewKind
import dev.ide.ui.editor.preview.previewKindOf
import dev.ide.ui.platform.ioDispatcher as platformIoDispatcher
import dev.ide.ui.platform.isMobilePlatform
import kotlin.jvm.JvmInline
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

/**
 * Top-level screens, ordered by depth so the transition helper can infer direction: a move to a
 * higher-ordinal screen animates "forward" (deeper), a lower one "back".
 */
enum class Screen { Projects, CreateProject, ImportProject, ExportProject, Editor, Hub, Run, ModuleConfig, SdkManager, KeystoreManager, KeystoreCreate, KeystoreImport, IconManager, AppIconStudio, Settings, CodeStyle, ColorScheme, EditorSymbols, LanguageServers, Plugins, Storage, LearnPath, LessonTrack, LessonPlayer, LearnDiscussion, LearnThread, LearnAsk, LearnSolutions, ChallengePlayer, ChallengeBoard, PreviewMatch, Countdown, StoreItem, SubmitProject, PublishingGuide, PublisherProfile, You, Moderation, PluginScreen }

/**
 * The home screen's bottom-navigation destinations (the landing surface shown on [Screen.Projects]): the
 * project picker, the Projects Store (browse/install templates + samples), the AI agent (create an app or chat
 * about a project; shown only when the agent plugin contributes it), Learn (docs + tutorials), and the daily
 * challenge. Declared in display order.
 */
enum class HomeTab { Projects, Store, Ai, Learn, Challenges }

/**
 * The phone bottom-nav slots (the compact counterpart to the desktop activity rail). Each maps to opening a
 * left sidebar panel (Files/Search/Source) or the More menu — see [IdeUiState.onBottomNav]. The desktop rail
 * itself is now data-driven (a `SidebarPanel` list of built-in + plugin tool windows), so it no longer uses
 * this enum. Kept as the fixed mobile slot model.
 */
enum class RailDestination { Files, Search, Source, More }

/** Stable ids of the built-in LEFT sidebar panels (peers of plugin-contributed LEFT tool windows). These
 *  double as the persisted "which panel is open" key and the bottom-nav → panel mapping. */
object LeftPanelId {
    const val FILES = "files"
    const val SEARCH = "search"
    const val STRUCTURE = "structure"
    const val SOURCE = "source"
    const val BOOKMARKS = "bookmarks"
}

/**
 * Editor surface for a tab: the plain text editor, the projectional block editor over the same AST, a
 * full-pane preview, [Split] (code and its preview together, the one layout that works on a phone where the
 * panes cannot otherwise share the screen), or a mode a plugin contributed.
 *
 * An open value over the persisted id rather than an enum, for the same reason the project model's
 * vocabularies stopped being enums: a plugin can contribute a surface (`dev.ide.ui.ext.ViewModeRegistry`),
 * and an enum leaves no way to name one. The four built-ins keep the ids they have always been persisted
 * under, so this is not a format change. A `when` over a mode therefore needs an `else`, which is correct:
 * the surface for an id nothing claims is the code editor.
 */
@JvmInline
value class EditorViewMode(val id: String) {
    companion object {
        val Text = EditorViewMode("text")
        val Blocks = EditorViewMode("blocks")
        val Preview = EditorViewMode("preview")
        val Split = EditorViewMode("split")

        /** The surfaces the IDE ships, in the order the toggle offers them. */
        val BUILT_IN: List<EditorViewMode> = listOf(Text, Blocks, Preview, Split)
    }
}

/** Stable persisted id for a tab's [EditorViewMode] (see `UiOpenTab.viewMode`). */
internal fun EditorViewMode.persistId(): String = id

/**
 * Parse a persisted [EditorViewMode] id, or null for a blank one.
 *
 * An id this build does not recognize is kept rather than rejected: it may belong to a plugin that is simply
 * not loaded yet, and a tab restored into a mode nothing claims falls through to the code editor, which is
 * the same place an unknown id used to land.
 */
internal fun editorViewModeOf(id: String?): EditorViewMode? =
    id?.trim()?.takeIf { it.isNotEmpty() }?.let { EditorViewMode(it) }

/**
 * One open editor tab. Its buffer-of-record is the [EditorSession] (the rope-backed model both the text
 * and block editors edit in place) — there is **no** mirrored `TextFieldValue`, so a keystroke never
 * materializes the document `String`. The host observes the session's snapshot state ([EditorSession.textRevision],
 * selection) and pulls [text] lazily, only in debounced effects (analyze/breadcrumb/project/save).
 */
/** The synthetic tab-path scheme for a compiled library class opened read-only (decompiled / attached source).
 *  A path with this prefix has no disk file — it never participates in save / disk-sync / persistence. */
internal const val LIBRARY_SCHEME = "library://"


/** Counts edits across every tab, so the most recently edited one can be told apart. Main thread only. */
private var editClock = 0L
/** Largest file (in chars) the block editor will open; bigger ones stay in the code editor. */
const val BLOCKS_MAX_CHARS = 60_000

class OpenFile(
    val path: String,
    val name: String,
    initial: String,
    val readOnly: Boolean = false,
    /** For a `library://…` tab: how its text was obtained (`source`/`decompiled_java`/`decompiled_kotlin`),
     *  driving the read-only banner + the "Decompile to Java" affordance. Null for a normal disk file. */
    val libraryKind: String? = null,
    /** Stable, unique tab id — the editor tab strip keys its `LazyRow` on this, NOT on [path]. Two tabs can
     *  momentarily hold the same path (a re-point after a rename/move, or a concurrent open on a slow device),
     *  and a duplicate LazyList key hard-crashes the measure pass (`measureLazyList` precondition). A per-tab
     *  id makes that impossible by construction; [AppState.dedupeTabsByPath] still reconciles the logical
     *  duplicate. Defaults to a fresh id; re-point sites that replace a tab's OpenFile in place for the SAME
     *  logical tab pass the old id so the tab keeps its strip identity (no crossfade) across the swap. Assigned
     *  on the UI thread (every OpenFile is built inside a Main-dispatched launch), so the counter needs no sync. */
    val tabId: Long = nextTabId(),
) {
    val session = EditorSession(initial, languageFor(name), editable = !readOnly)
    var modified by mutableStateOf(false)
        private set

    /**
     * The backing file changed on disk while this tab held unsaved edits, so
     * [IdeUiState.syncOpenTabsFromDisk] left the buffer alone rather than clobber them: the tab and the file
     * have diverged. Set by that sync (the only writer) and cleared by a save, which resolves the divergence
     * by overwriting the file.
     */
    var staleOnDisk by mutableStateOf(false)
        internal set

    /**
     * Which surface this tab shows: text, blocks, resource preview, or a mode a plugin claimed for this file
     * kind (text and blocks edit the one [session]).
     *
     * A plugin's claim is checked FIRST, before the image rule, so a plugin can take over a kind the IDE
     * already has an opinion about (its own image editor over the built-in bitmap preview). Image resources
     * otherwise open straight into Preview, since their bytes are not editable text.
     */
    var viewMode by mutableStateOf(
        ViewModeRegistry.defaultFor(path)?.let { EditorViewMode(it.id) }
            ?: if (previewKindOf(path) == PreviewKind.BITMAP) EditorViewMode.Preview else EditorViewMode.Text,
    )
    /** Which `@Preview` composable the Compose preview should render — set when the user taps a preview
     *  gutter icon next to a specific function. Null falls back to the file's first `@Preview`. */
    var previewTarget by mutableStateOf<String?>(null)
    /** The content this tab was opened/last-saved with — [modified] tracks divergence from it. */
    var savedText: String = initial
        private set

    init {
        // The session owns the buffer and its diagnostics (it shifts them on every edit). The tab only needs
        // the edit signal for save-state: mark dirty in O(1); the precise revert-to-saved check is deferred.
        session.onTextEdit = { edit ->
            modified = true
            lastEditOffset = edit.start + edit.added
            lastEditOrder = ++editClock
        }
    }

    /** Where this tab's buffer was last changed (the end of the inserted text), or -1 when it never was. */
    var lastEditOffset: Int = -1
        private set

    /** Orders [lastEditOffset] against the other tabs': the highest belongs to the most recent edit. */
    var lastEditOrder: Long = 0
        private set

    /** The current buffer text, materialized lazily from the rope. Debounce reads — don't call per keystroke. */
    val text: String get() = session.doc.text

    /**
     * Precise dirty recompute against the saved baseline — catches a revert-to-saved. Off the hot path (call
     * on the analysis debounce): the O(1) length check short-circuits the O(n) content compare in the common
     * "lengths differ" case, and reuses the text the debounced analysis already materialized.
     */
    fun recomputeDirty() {
        modified = session.doc.length != savedText.length || text != savedText
    }

    /**
     * [recomputeDirty] for the editor's analysis callback, which runs on the main thread: building the buffer's
     * text and comparing it with the saved one is O(n), and on a large file that held the main thread for seconds
     * (`main_stall` reports). Both run on a background thread here, and the answer is dropped if the buffer or
     * the saved baseline changed meanwhile. A clean tab is left alone: every edit marks it modified at once.
     */
    suspend fun recomputeDirtyInBackground() {
        if (!modified) return
        val doc = session.doc
        val saved = savedText
        if (doc.length != saved.length) return
        val text = doc.awaitText()
        val same = withContext(Dispatchers.Default) { text == saved }
        if (session.doc === doc && savedText === saved) modified = !same
    }

    /** Rebase the saved baseline after a successful save. The save just wrote this buffer over whatever was
     *  on disk, so any divergence from it is resolved. */
    fun onSaved(text: String) { savedText = text; modified = false; staleOnDisk = false }

    /** [onSaved] for a write that ran in the background: an edit typed while it ran leaves the tab modified. */
    fun onSavedInBackground(text: String, editedSince: Boolean) {
        onSaved(text)
        if (editedSince) modified = true
    }

    /**
     * Bring the buffer up to [text], which something other than this editor wrote to the file (the AI agent, a
     * tool outside the IDE). Applied as one edit over only the span that differs, so the caret and the rest of
     * the tab's state survive, the change is a single undo step, and the edit bumps the revision the
     * highlighting daemon re-runs on. Replacing the tab instead built a fresh session whose revision matched the
     * old one's when the tab had never been typed in, so nothing re-analyzed it. [text] becomes the saved
     * baseline, since it is what the file now holds.
     */
    fun applyExternalText(text: String) {
        val current = session.doc.text
        if (current != text) {
            var start = 0
            val shorter = minOf(current.length, text.length)
            while (start < shorter && current[start] == text[start]) start++
            var oldEnd = current.length
            var newEnd = text.length
            while (oldEnd > start && newEnd > start && current[oldEnd - 1] == text[newEnd - 1]) { oldEnd--; newEnd-- }
            val inserted = text.substring(start, newEnd)
            val delta = inserted.length - (oldEnd - start)
            // A caret before the change stays put, one after it moves with the text, one inside it lands after
            // the new text.
            fun map(offset: Int): Int = when {
                offset <= start -> offset
                offset >= oldEnd -> offset + delta
                else -> start + inserted.length
            }
            val selection = session.selection
            session.beginBatch()
            session.replaceRange(start, oldEnd, inserted, TextRange(map(selection.start), map(selection.end)))
            session.endBatch()
        }
        onSaved(text)
    }

    companion object {
        // Monotonic tab-id source. Bumped only from OpenFile construction, which always happens on the UI
        // thread (see [tabId]), so a plain counter is race-free without atomics.
        private var tabIdSeq = 0L
        private fun nextTabId(): Long = ++tabIdSeq
    }
}

/** The open-tab session bits that, when any change, should reschedule the debounced tab save (so the persisted
 *  session tracks the caret / scroll / view surface, not just which files are open). */
private data class TabSessionKey(val path: String, val caret: Int, val scrollLine: Int, val viewMode: EditorViewMode)

/** Placeholder root shown until the real tree finishes building off the main thread — renders as an empty pane. */
private val EMPTY_TREE = TreeNode(id = "loading", name = "", kind = NodeKind.Workspace, filePath = null, iconId = "workspace")

/**
 * App-wide UI state, hoisted so it survives screen switches. Holds the workspace tree, the open tabs,
 * and the overlay/pane toggles. Editor text lives per [OpenFile]; edits are pushed to the backend's
 * document overlay so cross-file analysis stays live.
 */
class IdeUiState(
    val backend: IdeBackend,
    val composePreviewHost: ComposePreviewHost? = null,
    // Injected so tests can drive opens synchronously (both `Unconfined`); production uses the UI thread for
    // state mutations and the JVM `Dispatchers.IO` pool for the blocking disk read.
    /** Where Compose-state mutations run. Also what a plugin's editor handle posts an off-thread change to. */
    val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
    private val ioDispatcher: CoroutineDispatcher = platformIoDispatcher,
    initialGradleConvertPrompt: Boolean = false,
) {
    /**
     * One-shot: the project was just imported with "Convert to CodeAssist project" chosen at the picker, so
     * the editor should open the convert-confirmation dialog once. Consumed (set false) by `EditorCenter` on
     * first show. Held here (not a param through EditorScreen) so it rides the per-project state rebuild.
     */
    var pendingGradleConvertPrompt by mutableStateOf(initialGradleConvertPrompt)

    private val viewMemories = HashMap<String, Any>()

    /**
     * What a panel keeps between being closed and shown again: the object [create] makes the first time [key] is
     * asked for, the same one from then on for as long as the project is open. A panel that is removed from the
     * screen while it is hidden (the build console under the phone's editor, a tool window that is switched
     * away from) loses everything it `remember`s; what it puts here it finds again. Main thread only.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> viewMemory(key: String, create: () -> T): T = viewMemories.getOrPut(key, create) as T
    /** Which shape the file tree takes — curated Project view vs the raw All-Files view (IntelliJ-style). */
    var treeMode by mutableStateOf(TreeViewMode.Project)
        private set
    // Starts empty (cheap) and is filled by the first [ensureTreeLoaded]; building the real tree walks the
    // filesystem recursively (both modes), so it runs off the main thread — inline it stalled project-open and
    // every refresh on device (FUSE storage) → ANR.
    var tree: TreeNode by mutableStateOf(EMPTY_TREE)
        private set
    // Tree builds run one at a time, and every request made while one runs is covered by a single follow-up
    // build ([loadTree]). Each file event used to start a full build of its own, so a burst of them (an agent
    // edit, a checkout, a template scaffold) held several whole trees at once on the IO pool, which ran phones
    // with a small heap out of memory. Generations count requests; [treeBuilt] is the newest one published.
    private val treeBuildLock = kotlinx.coroutines.sync.Mutex()
    private var treeRequested = 0L
    private var treeBuilt = 0L
    private var treeBuiltMode: TreeViewMode? = null
    // Whether the real tree has been built at least once (gates the one-time initial load + default seed).
    private var treeEverLoaded = false

    /**
     * Which file-tree branches are expanded, keyed by [TreeNode.id]. Held here (not inside `FileNavigator`)
     * so it survives navigating away, toggling the pane/drawer, tree refreshes, and view-mode flips — and is
     * persisted per project + view mode by the host (so the tree reopens the same way next launch). Seeded in
     * [loadTreeExpansion] from the persisted set, or the defaults when the project has none yet.
     */
    val treeExpanded: SnapshotStateMap<String, Boolean> = mutableStateMapOf()

    /** The open files: one per file, however many editor panes show it. Strip order lives in each pane. */
    val openFiles = mutableStateListOf<OpenFile>()

    /** The editor split into panes, each with its own tabs; see [EditorPanes]. */
    val panes = EditorPanes(openFiles)

    /**
     * The focused pane's active file, as an index into [openFiles] (-1 with none). Kept as the one "active tab"
     * the rest of the IDE reads, so the editor's commands, the daemon and plugins act on the file the user is in.
     * Setting it shows that file the way [EditorPanes.reveal] does.
     */
    var activeIndex: Int
        get() = panes.focused.activeTabId?.let { id -> openFiles.indexOfFirst { it.tabId == id } } ?: -1
        set(value) {
            val file = openFiles.getOrNull(value)
            if (file != null) panes.reveal(file) else panes.focused.activeTabId = null
        }

    /**
     * Scope for this state's own async work — chiefly reading a tapped file off the main thread (see [open]).
     * Launched on [mainDispatcher] so Compose-state mutations stay on the UI thread; the blocking disk read
     * hops to [ioDispatcher] inside. Cancelled by [dispose] when the project/backend changes and this state is
     * replaced, so a slow read for an abandoned project can't complete against the new one.
     */
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)

    /** Cancel in-flight async work (file opens). Call when this state leaves composition. */
    fun dispose() {
        scope.cancel()
        disposed = true
        // The project closed (or this state was replaced): every plugin handle on its tabs goes quiet, and its
        // listeners hear so, exactly as when one tab closes.
        for (file in openFiles) {
            file.session.fireChange(dev.ide.ui.editor.core.SessionChange.Closed)
            file.session.changeListeners.clear()
        }
    }

    /** True once [dispose] ran: this state's tabs are no longer the project's, whatever [openFiles] still holds. */
    var disposed: Boolean = false
        private set

    /**
     * The per-project bridges between this state and the backend, running for as long as the caller's
     * coroutine lives (the host launches one per project, so they all stop together when the project is
     * swapped out): restore the last tab session and keep it persisted, publish the editor-lifecycle events
     * plugins listen for, persist the file-tree expansion, and re-read files written outside the editor.
     */
    suspend fun runSessionEffects(): Unit = coroutineScope {
        launch { restoreAndPersistTabs() }
        launch { publishActiveEditor() }
        launch { publishSelection() }
        launch { persistTreeExpansion() }
        launch { syncExternalWrites() }
        launch { reanalyzeWhenInspectionsReturn() }
        launch { reanalyzeOnRequest() }
        launch { syncBookmarks() }
        launch { syncBreakpoints() }
        launch { takeAgentBreakpoints() }
        launch { followDebugger() }
    }

    // ---- bookmarks ----

    /** Bookmarked lines per file path, closed files included, newest state of each open tab's [EditorSession]. */
    val bookmarks: SnapshotStateMap<String, Set<Int>> = mutableStateMapOf()

    /** The app preference this project's bookmarks are kept under (one per project root); null while no project
     *  is open. The session effects start on the home screen, before any project, where asking the backend for
     *  the project throws. */
    private fun bookmarksKey(): String? =
        runCatching { backend.project.rootPath }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?.let { "bookmarks." + it.hashCode().toUInt().toString(16) }

    private fun persistBookmarks(key: String) {
        runCatching {
            backend.settings.setPreference(key, bookmarks.entries.joinToString("\n") { (p, l) -> p + "\t" + l.sorted().joinToString(",") })
        }
    }

    /**
     * Keep bookmarks and the open tabs in step: a tab that opens gets its file's stored bookmarks, and a change in a
     * tab (a toggle, or an edit that moved one) is stored and persisted. A tab's bookmarks are read from it only
     * once they have been given to it, so a just-opened tab's empty set never wipes the stored one. The stored set
     * is loaded once a project is open (tabs only open after one is), and again if the project changes.
     */
    private suspend fun syncBookmarks() {
        val attached = HashSet<EditorSession>()
        var loadedKey: String? = null
        snapshotFlow { openFiles.map { Triple(it.path, it.session, it.session.bookmarks) } }.collect { tabs ->
            val key = bookmarksKey() ?: return@collect
            if (key != loadedKey) {
                loadedKey = key
                bookmarks.clear()
                attached.clear()
                runCatching { backend.settings.preference(key) }.getOrNull()?.lineSequence()?.forEach { row ->
                    val path = row.substringBefore('\t')
                    val lines = row.substringAfter('\t', "").split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
                    if (path.isNotEmpty() && lines.isNotEmpty()) bookmarks[path] = lines
                }
            }
            var changed = false
            for ((path, session, lines) in tabs) {
                if (attached.add(session)) {
                    session.bookmarks = bookmarks[path].orEmpty()
                } else if (lines != bookmarks[path].orEmpty()) {
                    if (lines.isEmpty()) bookmarks.remove(path) else bookmarks[path] = lines
                    changed = true
                }
            }
            attached.retainAll(tabs.mapTo(HashSet()) { it.second })
            if (changed) persistBookmarks(key)
        }
    }

    // ---- breakpoints and the debugger ----

    /** Breakpoint lines (0-based) per file path, closed files included; kept like [bookmarks], per project. */
    val breakpoints: SnapshotStateMap<String, Set<Int>> = mutableStateMapOf()

    private fun breakpointsKey(): String? =
        runCatching { backend.project.rootPath }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?.let { "breakpoints." + it.hashCode().toUInt().toString(16) }

    /** Hand the debugger every breakpoint, as 1-based lines. */
    private fun pushBreakpoints() {
        runCatching {
            backend.debug.setBreakpoints(
                breakpoints.flatMapTo(HashSet()) { (path, lines) -> lines.map { UiBreakpoint(path, it + 1) } },
            )
        }
    }

    /**
     * Keep breakpoints, the open tabs and the debugger in step, as [syncBookmarks] does for bookmarks: a tab that
     * opens gets its file's breakpoints, a change in a tab (a gutter tap, or an edit that moved one) is stored,
     * persisted and handed to the debugger, which installs it in a running program too.
     */
    private suspend fun syncBreakpoints() {
        if (!runCatching { backend.debug.supported() }.getOrDefault(false)) return
        val attached = HashSet<EditorSession>()
        var loadedKey: String? = null
        snapshotFlow { openFiles.map { Triple(it.path, it.session, it.session.breakpoints) } }.collect { tabs ->
            val key = breakpointsKey() ?: return@collect
            if (key != loadedKey) {
                loadedKey = key
                breakpoints.clear()
                attached.clear()
                runCatching { backend.settings.preference(key) }.getOrNull()?.lineSequence()?.forEach { row ->
                    val path = row.substringBefore('\t')
                    val lines = row.substringAfter('\t', "").split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
                    if (path.isNotEmpty() && lines.isNotEmpty()) breakpoints[path] = lines
                }
                pushBreakpoints()
            }
            var changed = false
            for ((path, session, lines) in tabs) {
                if (attached.add(session)) {
                    session.breakpointsEnabled = runCatching { backend.debug.canDebugFile(path) }.getOrDefault(false)
                    session.breakpoints = breakpoints[path].orEmpty()
                } else if (lines != breakpoints[path].orEmpty()) {
                    if (lines.isEmpty()) breakpoints.remove(path) else breakpoints[path] = lines
                    changed = true
                }
            }
            attached.retainAll(tabs.mapTo(HashSet()) { it.second })
            if (changed) {
                persistBreakpoints(key)
                pushBreakpoints()
            }
        }
    }

    private fun persistBreakpoints(key: String) {
        runCatching {
            backend.settings.setPreference(key, breakpoints.entries.joinToString("\n") { (p, l) -> p + "\t" + l.sorted().joinToString(",") })
        }
    }

    /** Show the breakpoints the agent sets and clears in the gutter, and keep them with the user's own. */
    private suspend fun takeAgentBreakpoints() {
        if (!runCatching { backend.debug.supported() }.getOrDefault(false)) return
        val changes = backend.debug.breakpointChanges
        var project = breakpointsKey()
        var seen = changes.value.lastOrNull()?.seq ?: 0L
        changes.collect { all ->
            val key = breakpointsKey() ?: return@collect
            // Another project counts from one again.
            if (key != project) { project = key; seen = 0L }
            val fresh = all.filter { it.seq > seen }
            if (fresh.isEmpty()) return@collect
            seen = fresh.last().seq
            for (change in fresh) {
                val line = change.line - 1
                val open = openFiles.firstOrNull { it.path == change.path }?.session
                val old = open?.breakpoints ?: breakpoints[change.path].orEmpty()
                val lines = if (change.on) old + line else old - line
                open?.breakpoints = lines
                if (lines.isEmpty()) breakpoints.remove(change.path) else breakpoints[change.path] = lines
            }
            persistBreakpoints(key)
            pushBreakpoints()
        }
    }

    /**
     * Follow the debugger: when the program pauses, open the file of the selected frame at its line, mark that line
     * in its tab, and open the console, whose Debug tab shows the frames and variables. The mark goes when the
     * program runs on.
     */
    private suspend fun followDebugger() {
        if (!runCatching { backend.debug.supported() }.getOrDefault(false)) return
        var shown: Pair<String, Int>? = null
        var marked: EditorSession? = null
        var consoleShownThisSession = false
        backend.debug.state.collect { st ->
            val frame = if (st.status == UiDebugStatus.Paused) st.frames.getOrNull(st.selectedFrame) else null
            val target = frame?.path?.let { path -> frame.line?.let { path to it } }
            if (target == null) {
                shown = null
                marked?.executionLine = null
                marked = null
            } else if (target != shown) {
                shown = target
                val (path, line) = target
                // The tab is the one this open lands on, whatever spelling of the path it was opened under.
                openSuspend(path, path.substringAfterLast('/').substringAfterLast('\\'))
                val session = active?.session
                if (marked !== session) marked?.executionLine = null
                marked = session
                session?.let {
                    it.executionLine = line - 1
                    it.navigateTo(it.doc.lineStart((line - 1).coerceIn(0, it.doc.lineCount - 1)))
                }
            }
            // The console opens once a session, at its first pause: after that it stays as the user leaves it.
            when (st.status) {
                UiDebugStatus.Paused -> if (!consoleShownThisSession) { consoleShownThisSession = true; consoleOpen = true }
                UiDebugStatus.Ended, UiDebugStatus.Idle -> consoleShownThisSession = false
                UiDebugStatus.Running -> {}
            }
        }
    }

    /** Remove [path]'s bookmark on [line], whether or not the file is open. */
    fun removeBookmark(path: String, line: Int) {
        val open = openFiles.firstOrNull { it.path == path }
        if (open != null) { open.session.bookmarks = open.session.bookmarks - line; return }
        val left = bookmarks[path].orEmpty() - line
        if (left.isEmpty()) bookmarks.remove(path) else bookmarks[path] = left
        bookmarksKey()?.let(::persistBookmarks)
    }

    /**
     * Notices about auto-disabled inspections the user closed, keyed by inspection and drop (`id#times`), so a
     * later drop of the same one is news again. Held here rather than in the editor's composition, which is left
     * every time Settings opens.
     */
    var dismissedInspectionNotices by mutableStateOf(emptySet<String>())

    // An inspection CodeAssist switched off has no findings in the open tabs. When one is turned back on (from the
    // editor notice, or from Settings while the editor is not even on screen) or the user switches it off or on,
    // it leaves the list; re-run analysis then, so its findings come back without waiting for the next edit.
    private suspend fun reanalyzeWhenInspectionsReturn() {
        var previous = emptySet<String>()
        backend.settings.autoDisabledInspections.collect { list ->
            val ids = list.mapTo(HashSet()) { it.id }
            if ((previous - ids).isNotEmpty()) reanalyzeOpenFiles()
            previous = ids
        }
    }

    // Something the engine cannot see a file change for asked for the open files to be analyzed again (a plugin
    // whose findings hang off its own settings or tooling). One generation of [analysisEpoch] covers it: the
    // focused tab's daemon and the background-tab sweep both run again. `drop(1)` skips the value collection
    // starts on, which is not a request.
    private suspend fun reanalyzeOnRequest() {
        backend.editor.reanalysisRequests.drop(1).collect { analysisEpoch++ }
    }

    // Reopen the tabs from the last session with this project. A first open starts on the empty editor, which
    // offers the ways in, rather than on whichever file a walk of the tree happened to reach first. Then persist
    // tab changes (debounced) so they reopen next launch: `drop(1)` skips the just-restored state, and
    // `collectLatest` cancels the pending write when another tab change lands within the debounce window.
    private suspend fun restoreAndPersistTabs() {
        ensureTreeLoaded() // build the real file tree off the main thread before it's shown / walked
        restoreTabs()
        restorePaneLayout()
        coroutineScope {
            launch { persistPaneLayout() }
            persistTabs()
        }
    }

    /** The preference this project's editor split is kept under; null while no project is open. */
    private fun paneLayoutKey(): String? =
        runCatching { backend.project.rootPath }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?.let { "editor.panes." + it.hashCode().toUInt().toString(16) }

    /** Put the reopened tabs back into the panes they were in last time with this project. */
    private fun restorePaneLayout() {
        val key = paneLayoutKey() ?: return
        val saved = runCatching { backend.settings.preference(key) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return
        panes.restore(saved) { path -> openFiles.firstOrNull { it.path == path } }
    }

    // Persist the split (debounced, like the tabs): which tabs each pane holds, and the dividers. `drop(1)` skips
    // the just-restored state.
    private suspend fun persistPaneLayout() {
        snapshotFlow { panes.encode { !it.readOnly } }.drop(1).collectLatest { text ->
            delay(600.milliseconds)
            val key = paneLayoutKey() ?: return@collectLatest
            runCatching { backend.settings.setPreference(key, text) }
        }
    }

    private suspend fun persistTabs() {
        snapshotFlow {
            // Re-emit when the tab set, the active tab, OR any tab's caret / scroll / view mode changes, so the
            // persisted session records where the user is, not only which files are open.
            openFiles.map {
                TabSessionKey(it.path, it.session.selection.start, it.session.viewportTopLine, it.viewMode)
            } to activeIndex
        }.drop(1).collectLatest {
            delay(600.milliseconds)
            val snapshot = tabsSnapshot() // read the Compose session state on the main thread,
            withContext(ioDispatcher) { backend.projects.saveOpenTabs(snapshot) } // then write off it
        }
    }

    // Editor-lifecycle events for plugins: the engine republishes these on the message bus
    // (EditorTopics.EDITOR) and they are no-ops when nothing subscribes. The focused file, whenever it
    // changes (null once the last tab closes):
    private suspend fun publishActiveEditor() {
        snapshotFlow { active?.path }
            .distinctUntilChanged()
            .collect {
                backend.editor.onActiveEditorChanged(it)
                if (it != null) noteRecent(it)
            }
    }

    // The caret/selection, debounced so it fires on settle rather than on every keystroke (collectLatest
    // cancels the pending delay when the selection moves again).
    private suspend fun publishSelection() {
        snapshotFlow {
            active?.let { Triple(it.path, it.session.selection.start, it.session.selection.end) }
        }.distinctUntilChanged().collectLatest { sel ->
            if (sel == null) return@collectLatest
            delay(150.milliseconds)
            backend.editor.onSelectionChanged(sel.first, sel.second, sel.third)
        }
    }

    // Persist the file-tree expansion (debounced) so the tree reopens the same way next launch, keyed per
    // project + view mode. `drop(1)` skips the seeded initial state; `collectLatest` coalesces rapid toggles.
    private suspend fun persistTreeExpansion() {
        snapshotFlow { treeMode to expandedTreeSnapshot() }.drop(1).collectLatest { (mode, ids) ->
            delay(300.milliseconds)
            backend.files.saveExpandedTreeState(mode, ids.toList())
        }
    }

    // External file writes (e.g. an agent edit, or an "Open with" import the UI didn't drive) re-read the tree
    // AND re-sync any clean open editor tab whose file changed on disk.
    private suspend fun syncExternalWrites() {
        backend.files.fileSystemEpoch.collect { fsEpoch ->
            if (fsEpoch > 0) {
                refreshTree()
                syncOpenTabsFromDisk()
            }
        }
    }

    // ---- tool windows ----
    // Every tool window (the built-in Files/Search/Structure, the plugin ones, and Build/Run/Logs) sits on one
    // side of the editor: Left, Right or Bottom. Each has a natural side and may be moved to another, IntelliJ
    // style, and each side shows one window at a time. The per-group properties below (selectedLeftPanel,
    // consoleOpen, ...) are views over that, so the phone layout and the commands keep their own vocabulary.

    /** The window showing on each side; a side with no entry is collapsed. */
    private val shownAt = mutableStateMapOf<ToolWindowSide, String>()
    /** Windows the user moved off their natural side. */
    private val movedTo = mutableStateMapOf<String, ToolWindowSide>()

    /** Where a window lives when nobody moved it: the console windows at the bottom, a plugin's RIGHT tool
     *  window on the right, everything else on the left. */
    fun naturalSide(id: String): ToolWindowSide = when {
        id in ToolWindowIds.BOTTOM -> ToolWindowSide.Bottom
        ToolWindowRegistry.forAnchor(ToolWindowAnchor.RIGHT).any { it.id == id } -> ToolWindowSide.Right
        else -> ToolWindowSide.Left
    }

    /** The side [id] docks on: where the user moved it, else its natural side. */
    fun sideOf(id: String): ToolWindowSide = movedTo[id] ?: naturalSide(id)

    /** The window showing on [side], or null when that side is collapsed. */
    fun shownOn(side: ToolWindowSide): String? = shownAt[side]

    fun isToolWindowShown(id: String): Boolean = shownAt[sideOf(id)] == id

    /** Show [id] on its side, in place of whichever window was showing there. */
    fun showToolWindow(id: String) {
        if (shownAt[sideOf(id)] != id) backend.diagnostics.countFeature(UiFeatures.toolWindow(id))
        shownAt[sideOf(id)] = id
        if (naturalSide(id) == ToolWindowSide.Left && id !in ToolWindowIds.BOTTOM) rememberLeft(id)
    }

    fun hideToolWindow(id: String) {
        val side = sideOf(id)
        if (shownAt[side] == id) shownAt.remove(side)
    }

    /** A stripe button: show [id], or hide it when it is the one showing. */
    fun toggleToolWindow(id: String) = if (isToolWindowShown(id)) hideToolWindow(id) else showToolWindow(id)

    fun hideSide(side: ToolWindowSide) { shownAt.remove(side) }

    /** Dock [id] on [side] from now on (remembered across launches) and show it there. */
    fun moveToolWindow(id: String, side: ToolWindowSide) {
        hideToolWindow(id)
        if (side == naturalSide(id)) movedTo.remove(id) else movedTo[id] = side
        backend.settings.setPreference(
            TOOL_WINDOW_SIDES_PREF,
            movedTo.entries.joinToString(",") { (k, v) -> "$k=${v.name}" },
        )
        if (maximizedSide != null && maximizedSide != side) maximizedSide = null
        shownAt[side] = id
    }

    /** What is showing on each side, to put back later with [restoreToolWindows]. */
    fun shownToolWindows(): Map<ToolWindowSide, String> = shownAt.toMap()

    fun hideAllToolWindows() {
        shownAt.clear()
        maximizedSide = null
    }

    /** Put back what [shownToolWindows] returned, on the sides that are still empty and for windows that have
     *  not moved since. */
    fun restoreToolWindows(saved: Map<ToolWindowSide, String>) {
        saved.forEach { (side, id) -> if (shownAt[side] == null && sideOf(id) == side) shownAt[side] = id }
    }

    /** The side whose pane fills the room the editor shares with the panes, or null. Not remembered. */
    var maximizedSide by mutableStateOf<ToolWindowSide?>(null)

    /** The showing window of a natural group (the left panels, the right panels), wherever it docks now. */
    private fun shownOfGroup(group: ToolWindowSide): String? =
        shownAt[group]?.takeIf { naturalSide(it) == group } ?: shownAt.values.firstOrNull { naturalSide(it) == group }

    private fun hideGroup(group: ToolWindowSide) {
        shownAt.entries.filter { naturalSide(it.value) == group }.map { it.key }.forEach { shownAt.remove(it) }
    }

    /** Which LEFT panel is open (a [LeftPanelId] or a plugin tool-window id), or null when none is. On a phone
     *  it is the panel in the push drawer. Starts collapsed; [init] only remembers the persisted last panel for
     *  the next time the side is opened. */
    var selectedLeftPanel: String?
        get() = shownOfGroup(ToolWindowSide.Left)
        set(value) { if (value == null) hideGroup(ToolWindowSide.Left) else showToolWindow(value) }
    /** The panel to reopen when the left sidebar is toggled back on (survives a collapse). */
    private var lastLeftPanel: String = LeftPanelId.FILES
    /** Which RIGHT panel is open (a plugin tool-window id, e.g. the AI chat), or null when none is. Right
     *  panels are fully plugin-derived; a disabled plugin contributes nothing and leaves no rail icon. */
    var selectedRightPanel: String?
        get() = shownOfGroup(ToolWindowSide.Right)
        set(value) { if (value == null) hideGroup(ToolWindowSide.Right) else showToolWindow(value) }

    /** True while the left sidebar is showing a panel (drives the top-bar toggle glyph, the compact push
     *  drawer's open state, and the back handler). */
    val leftOpen: Boolean get() = selectedLeftPanel != null

    /** Open (and switch to) a LEFT panel — the mobile segmented switcher, bottom nav, and breadcrumb use this. */
    fun selectLeftPanel(id: String) = rememberAndSelectLeft(id)
    /** The top-bar sidebar button: reopen the last panel, or collapse if one is already open. */
    fun toggleLeftSidebar() { if (leftOpen) selectedLeftPanel = null else rememberAndSelectLeft(lastLeftPanel) }
    /** Open the left sidebar to its last panel (the compact push-drawer's swipe-open). No-op if already open. */
    fun openLeftSidebar() { if (!leftOpen) rememberAndSelectLeft(lastLeftPanel) }

    private fun rememberAndSelectLeft(id: String) {
        showToolWindow(id)
    }

    private fun rememberLeft(id: String) {
        if (lastLeftPanel == id) return
        lastLeftPanel = id
        backend.settings.setPreference(LEFT_PANEL_PREF, id)
    }

    /** RIGHT rail: tap an icon to open/switch; tap the selected one to collapse (the phone swipe routes here too). */
    fun toggleRightPanel(id: String) { selectedRightPanel = if (selectedRightPanel == id) null else id }

    /**
     * Count the user switching [path]'s tab to [mode], as the feature that view is: the Compose, layout or resource
     * preview, the block editor, or split. Called where the user picks a view (the view switch, a preview gutter
     * icon), not where a tab is restored into one, so a reopened session doesn't count as a use.
     */
    fun countViewMode(path: String, mode: EditorViewMode) {
        val feature = when (mode) {
            EditorViewMode.Preview -> previewFeatureOf(path)
            EditorViewMode.Blocks -> UiFeatures.VIEW_BLOCKS
            EditorViewMode.Split -> UiFeatures.VIEW_SPLIT
            else -> null
        } ?: return
        backend.diagnostics.countFeature(feature)
    }

    private fun previewFeatureOf(path: String): String {
        val p = path.replace('\\', '/').lowercase()
        return when {
            p.endsWith(".kt") -> UiFeatures.PREVIEW_COMPOSE
            p.endsWith(".xml") && p.substringBeforeLast('/').substringAfterLast('/').substringBefore('-') == "layout" ->
                UiFeatures.PREVIEW_LAYOUT
            else -> UiFeatures.PREVIEW_RESOURCE
        }
    }
    /** Open (and switch to) a RIGHT panel — the mobile right-overlay switcher uses this. */
    fun selectRightPanel(id: String) { selectedRightPanel = id }

    /** Whether the wide layout shows the RIGHT tool-window stripe. When hidden, the top bar carries a toggle for
     *  the primary right tool window instead. The Settings > Appearance switch, also flipped from the stripe's
     *  own context menu; read straight from the preference so a project opened later never sees a stale copy. */
    var rightStripeVisible by mutableStateOf(true)
        private set
    fun setRightStripeShown(shown: Boolean) {
        rightStripeVisible = shown
        backend.settings.setSetting("appearance", "rightToolWindowBar", shown.toString())
    }
    private fun readRightStripe(): Boolean = backend.settings.preference(RIGHT_STRIPE_PREF) != "false"

    /** The docked LEFT / RIGHT pane widths in dp, as last dragged. The layout clamps them to the space it has,
     *  so a width saved on a large monitor still leaves the editor room in a smaller window. */
    var leftPaneWidth by mutableStateOf(DEFAULT_LEFT_PANE_WIDTH)
    var rightPaneWidth by mutableStateOf(DEFAULT_RIGHT_PANE_WIDTH)
    /** The tool window being worked in: a left/right panel id, or [CONSOLE_TOOL_WINDOW]. Set by a press inside
     *  it and cleared by a press in the editor; drives IntelliJ's "actions show on the active tool window". */
    var activeToolWindow by mutableStateOf<String?>(null)

    /** Keep tool window header actions visible even while idle (the Appearance setting). */
    var alwaysShowToolWindowActions by mutableStateOf(false)
        private set

    /** Persist the pane sizes (called when a splitter drag ends, not per frame). */
    fun savePaneWidths() {
        backend.settings.setPreference(LEFT_PANE_WIDTH_PREF, leftPaneWidth.toString())
        backend.settings.setPreference(RIGHT_PANE_WIDTH_PREF, rightPaneWidth.toString())
        backend.settings.setPreference(BOTTOM_PANE_HEIGHT_PREF, bottomPaneHeight.toString())
    }

    /** The bottom pane's height in dp, as last dragged. The layout clamps it to the room it has. */
    var bottomPaneHeight by mutableStateOf(DEFAULT_BOTTOM_PANE_HEIGHT)

    /** Open a run's terminal full screen even where the wide layout could dock it (the Appearance setting). */
    var runFullScreen by mutableStateOf(false)
        private set

    /**
     * Zen mode: the editor alone, its tabs kept. The top bar, the tool window stripes and the breadcrumb row go,
     * and on a phone the system bars and the bottom nav too. The tool windows open when it starts are hidden
     * and come back when it ends. Not remembered across launches.
     */
    /**
     * True while a coding lesson runs in this editor: its banner hides the bottom bar (Search, Source, AI) so
     * the exercise has the screen. A lesson that teaches the IDE itself turns it off, since those panels are
     * what it is about.
     */
    var learnFocus by mutableStateOf(true)
    var zenMode by mutableStateOf(false)
        private set
    private var beforeZen: Map<ToolWindowSide, String> = emptyMap()

    fun setZen(on: Boolean) {
        if (on == zenMode) return
        if (on) {
            beforeZen = shownToolWindows()
            hideAllToolWindows()
        } else {
            // A window opened during zen mode keeps its side; the others come back.
            restoreToolWindows(beforeZen)
            beforeZen = emptyMap()
        }
        zenMode = on
    }

    /** The bottom-nav slot that reflects the current state (or null when none of its slots is active). */
    fun bottomNavSelection(): RailDestination? = when {
        moreOpen -> RailDestination.More
        selectedLeftPanel == LeftPanelId.SEARCH -> RailDestination.Search
        selectedLeftPanel == LeftPanelId.SOURCE -> RailDestination.Source
        else -> null
    }
    /** Route a bottom-nav tap: open the left drawer to the matching panel, or open the More menu. */
    fun onBottomNav(dest: RailDestination) = when (dest) {
        RailDestination.Files -> selectLeftPanel(LeftPanelId.FILES)
        RailDestination.Search -> selectLeftPanel(LeftPanelId.SEARCH)
        RailDestination.Source -> selectLeftPanel(LeftPanelId.SOURCE)
        RailDestination.More -> { moreOpen = true }
    }

    // Starts closed everywhere: the editor opens with nothing docked around it, and starting a build or run
    // opens the console when there is output to show.
    var consoleOpen: Boolean
        get() = isToolWindowShown(ToolWindowIds.BUILD)
        set(value) { if (value) showToolWindow(ToolWindowIds.BUILD) else hideToolWindow(ToolWindowIds.BUILD) }

    private var paletteOpenState by mutableStateOf(false)
    var paletteOpen: Boolean
        get() = paletteOpenState
        set(value) {
            if (value && !paletteOpenState) backend.diagnostics.countFeature(UiFeatures.COMMAND_PALETTE)
            paletteOpenState = value
        }

    /** The scope tab the palette opens on (a `PaletteFilter` name: Files, Symbols, ...); null = All. Set by the
     *  go-to shortcuts just before they open it. */
    var paletteFilter by mutableStateOf<String?>(null)

    /** Bumped to make the active editor take keyboard focus (an app shortcut that returns to the editor). */
    var editorFocusEpoch by mutableIntStateOf(0)

    /** Bumped to open Find in Files with [findInFilesSeed] (the editor's selection) as the query. */
    var findInFilesEpoch by mutableIntStateOf(0)
    var findInFilesSeed: String? = null

    // ---- recently used files and closed tabs: the Ctrl+Tab switcher, Recent Files, Reopen Closed Tab ----

    /** Paths in most-recently-active order, newest first, open or since closed. Fed by [publishActiveEditor]. */
    val recentPaths = mutableStateListOf<String>()
    private val recentNames = HashMap<String, String>()
    private val closedTabs = ArrayDeque<Pair<String, String>>()

    private fun noteRecent(path: String) {
        openFiles.firstOrNull { it.path == path }?.let { recentNames[path] = it.name }
        recentPaths.remove(path)
        recentPaths.add(0, path)
        while (recentPaths.size > RECENT_LIMIT) recentNames.remove(recentPaths.removeAt(recentPaths.lastIndex))
    }

    /** The display name of a recent [path]: its tab's name when it had one, else the file name. */
    fun recentName(path: String): String =
        recentNames[path] ?: path.substringAfterLast('/').substringAfterLast('\\')

    /** The open tabs, most recently active first; a tab never activated this session follows in strip order. */
    fun openTabsByRecency(): List<OpenFile> {
        val byPath = openFiles.associateBy { it.path }
        val recent = recentPaths.mapNotNull { byPath[it] }
        return recent + openFiles.filter { it !in recent }
    }

    /** Activate the tab [delta] places along the strip from the active one, wrapping at the ends. */
    fun cycleTab(delta: Int) {
        val ids = panes.focused.tabIds
        if (ids.isEmpty()) return
        val n = ids.size
        val at = ids.indexOf(panes.focused.activeTabId).coerceAtLeast(0)
        val next = ids[((at + delta) % n + n) % n]
        selectTab(openFiles.indexOfFirst { it.tabId == next })
    }

    /** The focused pane's tabs, in strip order (Go to tab N counts these). */
    val focusedTabs: List<OpenFile> get() = panes.filesOf(panes.focused)

    /** A tab picked in [pane]'s own strip: show it there, as the user's choice Back returns from. */
    fun selectTab(pane: EditorPane, file: OpenFile) {
        if (panes.focused === pane && pane.activeTabId == file.tabId) return
        recordPlace()
        panes.show(file, pane)
    }

    // ---- editor splits ----

    /** Split [pane] (the focused one by default) toward [edge], the new pane showing its active file too. */
    fun splitPane(edge: PaneEdge, pane: EditorPane = panes.focused, file: OpenFile? = panes.activeFile(pane)) {
        panes.split(pane, edge, file ?: return)
    }

    /** Move [file]'s tab out of [from] into the next pane, or split one off to the right when there is none. */
    fun moveToOtherPane(file: OpenFile, from: EditorPane = panes.paneFor(file)) {
        val to = panes.nextPane(from)
        if (to == null) panes.split(from, PaneEdge.Right, file, from = from) else panes.moveTab(file, from, to)
    }

    /** Move the focus to the next (or previous) editor pane. */
    fun focusNextPane(delta: Int = 1) { panes.nextPane(panes.focused, delta)?.let(panes::focus) }


    /** Reopen the most recently closed tab that is not open again already. False when there is none. */
    fun reopenClosedTab(): Boolean {
        while (closedTabs.isNotEmpty()) {
            val (path, name) = closedTabs.removeLast()
            if (openFiles.any { it.path == path }) continue
            if (path.startsWith(LIBRARY_SCHEME)) openLibrary(path) else open(path, name)
            return true
        }
        return false
    }
    /** Whether the "More" actions sheet is showing (rail footer / bottom-nav More). */
    var moreOpen by mutableStateOf(false)

    /**
     * The Run button's task, IntelliJ's selected configuration: the last one started from the Run picker or from
     * an editor run mark, so the plain Run (button or shortcut) starts it again. Null until something has run in
     * this project; remembered per project across launches.
     */
    var selectedRunTask by mutableStateOf(readSelectedRunTask())
        private set

    /** Make [task] the Run button's task (see [selectedRunTask]). */
    fun selectRunTask(task: RunTaskOption) {
        selectedRunTask = task
        // A multi-target test id holds newlines; such a run came from the Run screen, not a pick worth keeping.
        if ('\n' !in task.id) runCatching {
            backend.settings.setPreference(selectedRunTaskPref(), listOf(task.id, task.label, task.group).joinToString("\t"))
        }
    }

    /**
     * What "Current File" ([RunGutter.CURRENT_FILE]) runs now: the focused editor's first run mark (its `main`, or
     * its test class). Null when no file is focused or it has nothing to run.
     */
    fun currentFileRunTask(): RunTaskOption? {
        val marks = active?.session?.gutterMarks.orEmpty().sortedBy { it.line }
        return RunGutter.currentFileTask(marks.map { it.actionId })?.let { RunGutter.option(it) }
    }

    /** The task Run starts now: [selectedRunTask], with "Current File" resolved to the focused file's run. */
    fun runnableSelectedTask(): RunTaskOption? =
        selectedRunTask?.let { if (RunGutter.isCurrentFile(it)) currentFileRunTask() else it }

    /**
     * Start [task], picked from Run or tapped in the gutter: it becomes [selectedRunTask], and the console opens.
     * "Current File" is selected as itself and starts the focused file's run, or nothing when that file has none.
     * [fromGutter], a run mark's tap, leaves a selected "Current File" in place: the mark is in the current file.
     * "Clean project" is a one-off and never becomes the Run button's task.
     */
    fun startRun(task: RunTaskOption, fromGutter: Boolean = false) {
        // A Debug from a run mark is one-off too: kept, the Run button would read the class's name and debug.
        val oneOff = task.id == RunGutter.CLEAN_PROJECT || (fromGutter && RunGutter.isDebug(task.id))
        if (!oneOff && !(fromGutter && RunGutter.isCurrentFile(selectedRunTask))) selectRunTask(task)
        val run = if (RunGutter.isCurrentFile(task)) currentFileRunTask() ?: return else task
        consoleOpen = true
        requestRun { backend.build.runTask(run.id) }
    }

    private fun selectedRunTaskPref() = SELECTED_RUN_TASK_PREF_PREFIX + backend.project.rootPath

    private fun readSelectedRunTask(): RunTaskOption? = runCatching {
        val parts = backend.settings.preference(selectedRunTaskPref())?.split('\t') ?: return@runCatching null
        if (parts.size == 3 && parts[0].isNotEmpty()) RunTaskOption(parts[0], parts[1], parts[2]) else null
    }.getOrNull()

    // ---- run-conflict gate: guard a new Run while a build/program is already running ----

    /** Non-null while the "a build/program is already running" confirmation is up; holds the run the user
     *  is trying to start. `RunConflictDialog` renders it; null = no conflict pending. */
    var runConflict by mutableStateOf<PendingRun?>(null)
        private set

    /** Non-null while the first-build notification-permission gate is deciding; holds the run waiting behind
     *  it. `BuildNotificationGate` renders the prompt/explanation and resolves it via [resolveNotifGate]. */
    var notifGate by mutableStateOf<PendingRun?>(null)
        private set

    /**
     * Funnel every Run/task launch through this. On the very first build (mobile only, until
     * [NOTIF_BUILD_PROMPT_RESOLVED_PREF] is set) it defers to `BuildNotificationGate`, which asks for the
     * notification permission the isolated build process needs; the gate then re-enters via [resolveNotifGate]
     * → [proceedRun]. Otherwise it proceeds straight to [proceedRun].
     */
    fun requestRun(action: () -> Unit) {
        // Save edited tabs as the run starts, whichever gate it waits on first. The build would flush them
        // anyway, but behind the tabs' backs: they stayed marked unsaved over a file that matched them.
        // The writes run off the main thread (one file on slow storage took seconds there), then the run starts.
        val saveThenRun = { scope.launch { saveAllInBackground(); action() }; Unit }
        if (isMobilePlatform && !notifPromptResolved) { notifGate = PendingRun(saveThenRun); return }
        proceedRun(saveThenRun)
    }

    /**
     * Start [action] once the notification gate is clear. If nothing is running, it fires immediately. If a
     * build or program is already in progress, the user must confirm — either automatically (they earlier
     * chose "don't ask again", which remembers Stop-and-Run) or via the confirmation dialog. This guards a
     * runaway program (e.g. an infinite loop) from being silently shadowed by a second run that can never
     * start (the engine drops a run request while one is already Running).
     */
    private fun proceedRun(action: () -> Unit) {
        if (backend.build.buildState.value.status != RunStatus.Running) {
            action(); return
        }
        if (backend.settings.preference(RUN_CONFLICT_ALWAYS_STOP_PREF)?.toBooleanStrictOrNull() == true) {
            stopThenRun(action); return
        }
        runConflict = PendingRun(action)
    }

    /**
     * Ask for the notification permission now, with nothing waiting on the answer. Called once a project has
     * been open for a moment. The prompt used to come only with the first build, so someone who never got as far
     * as building was never asked, and a reminder about the project they left could not be shown to them. It is
     * the same one-time prompt: whoever answers it here is not asked again at their first build.
     */
    fun offerNotifications() {
        if (isMobilePlatform && !notifPromptResolved && notifGate == null) notifGate = PendingRun {}
    }

    /** Whether the one-time first-build notification prompt has already run (persisted app-globally). */
    private val notifPromptResolved: Boolean
        get() = backend.settings.preference(NOTIF_BUILD_PROMPT_RESOLVED_PREF)?.toBooleanStrictOrNull() == true

    /** `BuildNotificationGate` calls this once it has prompted (granted, denied, or dismissed): remember that
     *  the one-time prompt is done, then start the deferred run (which now runs in-process when notifications
     *  were declined — see IdeServicesBackend.separateBuildProcessEnabled). */
    fun resolveNotifGate() {
        backend.settings.setPreference(NOTIF_BUILD_PROMPT_RESOLVED_PREF, "true")
        val pending = notifGate
        notifGate = null
        pending?.let { proceedRun(it.action) }
    }

    /** The user chose "Stop and Run" in the conflict dialog. [remember] persists that choice so future runs
     *  skip the prompt and stop-and-run automatically. */
    fun confirmStopAndRun(remember: Boolean) {
        if (remember) backend.settings.setPreference(RUN_CONFLICT_ALWAYS_STOP_PREF, "true")
        val pending = runConflict
        runConflict = null
        pending?.let { stopThenRun(it.action) }
    }

    /** The user dismissed the conflict dialog — keep the current run going, start nothing new. */
    fun dismissRunConflict() {
        runConflict = null
    }

    /** Stop the in-progress build/run, then start [action]. The engine flips its status out of Running
     *  synchronously on stop, so the queued run isn't dropped — equivalent to tapping Stop then Run. */
    private fun stopThenRun(action: () -> Unit) {
        backend.build.stopBuild()
        action()
    }
    // ---- live editor preferences (seeded from persisted settings in init; the Settings screen updates them
    // via [applySettings] so open editors react immediately) ----

    /** Editor inlay hints (inferred types, parameter names); also quick-toggled from the editor top bar. */
    var inlayHintsEnabled by mutableStateOf(true)
    /** Editor text zoom (pinch / Ctrl-+ / Ctrl--), 1.0 = the theme's default code size. Shared across tabs. */
    var editorFontScale by mutableStateOf(1f)
    /** Render programming ligatures (`->`, `!=`, …) in the code editor when the font provides them (default on). */
    var fontLigaturesEnabled by mutableStateOf(true)
    /** Type-aware semantic highlighting layered over the lexer. */
    var semanticHighlightingEnabled by mutableStateOf(true)
    /** Code folding (imports, bodies, block comments). */
    var codeFoldingEnabled by mutableStateOf(true)
    /** Pop completion up automatically while typing (off = explicit Ctrl-Space only). */
    var completionAutoPopup by mutableStateOf(true)
    var completionEnterAccepts by mutableStateOf(true)
    /** Debounce (ms) after a keystroke before the completion popup requests suggestions. */
    var completionDelayMs by mutableStateOf(110)
    /** Run diagnostics as you type (off = the highlighting daemon skips the diagnostics pass). */
    var analyzeOnTheFly by mutableStateOf(true)

    /**
     * Bumped when files changed other than through the editor in front of the user, so the open tabs re-analyze
     * although their own text did not change: a quick fix that writes the C++ function a `native` method was
     * missing changes what the method's own file reports, and an agent's edit to one file can break another.
     */
    var analysisEpoch by mutableStateOf(0)
    /** Quiet period (ms) after the last edit before the highlighting daemon runs. */
    var reparseDelayMs by mutableStateOf(300)
    /** Soft-wrap long lines at the viewport edge (off = one row per line + horizontal scroll). */
    var wordWrapEnabled by mutableStateOf(false)
    /** Indent wrapped continuation rows to the line's own indent (IntelliJ-style); only when wrapping. */
    var wrapIndentEnabled by mutableStateOf(true)
    var methodSeparatorsEnabled by mutableStateOf(false)
    var importOnPasteEnabled by mutableStateOf(true)
    /** Draggable bar along the editor's bottom edge while a line runs past the view; none while wrapping. */
    var horizontalScrollbarEnabled by mutableStateOf(true)
    /** The line-number gutter scrolls sideways with the code instead of staying pinned at the left edge. */
    var scrollGutterEnabled by mutableStateOf(false)
    /** How the editor draws its caret, as a `CaretStyle` id ("line", "block", "underline", "candle"). */
    var caretStyle by mutableStateOf("line")
    /** Free (two-axis) touch scrolling: a single drag pans both axes at once (off = orientation-locked). */
    var twoAxisScrollEnabled by mutableStateOf(true)
    /** Two-finger pinch zooms the code font (Ctrl-+/-/0 always works regardless). */
    var pinchZoomEnabled by mutableStateOf(true)
    /** Volume up / down move the caret while typing on a phone (see [dev.ide.ui.platform.VolumeKeyCaret]). */
    var volumeKeysMoveCaret by mutableStateOf(false)
    var inlineBlameEnabled by mutableStateOf(true)
    /** The local-history sheet for the active file is showing. */
    var localHistoryOpen by mutableStateOf(false)
    /** Allow the soft keyboard's autocorrect / suggestions / auto-space (off = raw code input). */
    var softKeyboardSuggestions by mutableStateOf(true)
    /** The coding-symbol bar that sits on the soft keyboard while typing, on the phone and the wide layout alike. */
    var symbolBarEnabled by mutableStateOf(true)

    /** The keyboard symbol-bar keys, from the effective customization set (project ▸ global ▸ shipped defaults).
     *  Seeded in [init]; re-read via [refreshSymbolKeys] after the Symbols editor saves. */
    var symbolKeys by mutableStateOf<List<UiSymbolKey>>(emptyList())
        private set

    /** The Symbols &amp; Macros editor overlay (hosted in EditorScreen); opened from the symbol bar's gear key. */
    var symbolEditorOpen by mutableStateOf(false)

    /** Re-read the effective symbol-bar keys from the backend (after an edit, or on project change). */
    fun refreshSymbolKeys() { symbolKeys = backend.customize.symbolKeys() }

    init {
        applySettings(backend.settings.settings())
        refreshSymbolKeys()
        loadTreeExpansion()
        // Remember the last-open left panel for the next time the side is toggled on. The editor itself opens
        // with the side collapsed, on desktop as on a phone.
        backend.settings.preference(LEFT_PANEL_PREF)?.let { lastLeftPanel = it }
        // The switch used to live under `sidebar.rightStripe`; carry a hidden stripe over to the Settings key.
        if (backend.settings.preference(RIGHT_STRIPE_PREF) == null && backend.settings.preference(LEGACY_RIGHT_STRIPE_PREF) == "false") {
            setRightStripeShown(false)
        }
        rightStripeVisible = readRightStripe()
        backend.settings.preference(LEFT_PANE_WIDTH_PREF)?.toFloatOrNull()?.let { leftPaneWidth = it }
        backend.settings.preference(RIGHT_PANE_WIDTH_PREF)?.toFloatOrNull()?.let { rightPaneWidth = it }
        backend.settings.preference(BOTTOM_PANE_HEIGHT_PREF)?.toFloatOrNull()?.let { bottomPaneHeight = it }
        backend.settings.preference(TOOL_WINDOW_SIDES_PREF)?.split(',')?.forEach { entry ->
            val id = entry.substringBefore('=', "")
            val side = ToolWindowSide.entries.firstOrNull { it.name == entry.substringAfter('=', "") }
            if (id.isNotEmpty() && side != null) movedTo[id] = side
        }
    }

    /**
     * (Re)seed [treeExpanded] for the current [treeMode]: the persisted expanded set if this project has one,
     * otherwise the defaults (each module, source root and the folders leading to it, and the workspace). Called on creation and on a
     * view-mode flip (the two modes shape the tree differently, so each remembers its own expansion).
     */
    private fun loadTreeExpansion() {
        // Apply only the persisted set here — the tree isn't built yet at construction, so the default seed
        // (which reads [tree]) happens after the first off-thread build (see [loadTree]/[ensureTreeLoaded]).
        treeExpanded.clear()
        backend.files.expandedTreeState(treeMode)?.forEach { treeExpanded[it] = true }
    }

    /** Expand the workspace, modules, source roots and the folders leading to them by default
     *  ([defaultExpandedTreeIds]). Additive (doesn't clear user toggles), so it's safe to (re)run once the real
     *  tree lands. Reads [tree], so it must run after a tree build. */
    private fun seedDefaultExpansion() {
        defaultExpandedTreeIds(tree).forEach { treeExpanded[it] = true }
    }

    /** The currently-expanded tree-node ids — the host persists this (debounced) whenever it changes. */
    fun expandedTreeSnapshot(): Set<String> = treeExpanded.filterValues { it }.keys.toSet()

    /** Push persisted IDE settings into the live editor-pref fields (called on creation + on each settings change). */
    fun applySettings(s: UiSettings) {
        alwaysShowToolWindowActions = s.alwaysShowToolWindowActions
        runFullScreen = s.runFullScreen
        rightStripeVisible = readRightStripe()
        inlayHintsEnabled = s.inlayHints
        editorFontScale = s.editorFontScale
        fontLigaturesEnabled = s.fontLigatures
        semanticHighlightingEnabled = s.semanticHighlighting
        codeFoldingEnabled = s.codeFolding
        completionAutoPopup = s.completionAutoPopup
        completionEnterAccepts = s.completionEnterAccepts
        completionDelayMs = s.completionDelayMs
        analyzeOnTheFly = s.analyzeOnTheFly
        reparseDelayMs = s.reparseDelayMs
        wordWrapEnabled = s.wordWrap
        wrapIndentEnabled = s.wrapIndent
        methodSeparatorsEnabled = s.methodSeparators
        importOnPasteEnabled = s.importOnPaste
        horizontalScrollbarEnabled = s.horizontalScrollbar
        scrollGutterEnabled = s.scrollGutter
        caretStyle = s.caretStyle
        twoAxisScrollEnabled = s.twoAxisScroll
        pinchZoomEnabled = s.pinchZoom
        volumeKeysMoveCaret = s.volumeKeysMoveCaret
        inlineBlameEnabled = s.inlineBlame
        softKeyboardSuggestions = s.softKeyboardSuggestions
        symbolBarEnabled = s.symbolBar
    }

    /**
     * Whether the projectional block editor is available (the `blocks` plugin is enabled). Read once from the
     * backend at construction — the plugin set is app-global and restart-applied, so it can't change within a
     * session. Gates the Code/Blocks view-mode toggle and the restore of a persisted `blocks` tab.
     */
    val blocksEnabled: Boolean = backend.blocks.blocksEnabled()

    /**
     * Whether a file of [length] chars is small enough for the block editor. Projecting and laying out a huge
     * file's AST can run the process out of memory, and since the Blocks mode is persisted with the tab the
     * crash repeats on every launch — so a larger file stays in the code editor.
     */
    fun blocksFit(length: Int): Boolean = length <= BLOCKS_MAX_CHARS

    /** Whether the Logs viewer (editor & analysis logs) is showing: a bottom tool window in the wide layout,
     *  sharing the bottom pane with the build console, and a sheet on the phone. */
    var logsOpen: Boolean
        get() = isToolWindowShown(ToolWindowIds.LOGS)
        set(value) { if (value) showToolWindow(ToolWindowIds.LOGS) else hideToolWindow(ToolWindowIds.LOGS) }

    /** The plugin id the Logs viewer should open filtered to, set when it is opened from a plugin's row.
     *  Cleared when the viewer closes, so opening Logs again shows everything. */
    var logsSource: String? by mutableStateOf(null)

    fun closeLogs() {
        logsOpen = false
        logsSource = null
    }

    /** Whether a console run's terminal (its output and stdin) is showing in the wide layout's bottom pane, which
     *  it shares with the build console and the logs. A phone opens the full-screen Run terminal instead. */
    var runOpen: Boolean
        get() = isToolWindowShown(ToolWindowIds.RUN)
        set(value) { if (value) showToolWindow(ToolWindowIds.RUN) else hideToolWindow(ToolWindowIds.RUN) }

    /** Bring the docked Run terminal to the front of the bottom pane. */
    fun showRunOutput() {
        closeLogs()
        runOpen = true
    }

    /** Whether the indexing-status detail dialog (opened by tapping the top-bar index chip) is showing. */
    var indexDetailOpen by mutableStateOf(false)

    /** The module whose Add-Source-Root dialog is open, or null when closed. */
    var addSourceRootModule by mutableStateOf<String?>(null)

    val active: OpenFile? get() = openFiles.getOrNull(activeIndex)

    /** Fire-and-forget open for UI callbacks — the file is read off the main thread ([openSuspend]). */
    fun open(path: String, name: String) {
        recordPlace()
        scope.launch { openSuspend(path, name) }
    }

    // ---- Navigate Back / Forward ----

    /** Where the user was before each jump; see [NavigationHistory]. */
    val navHistory = NavigationHistory()

    /** The place the caret is at in the active tab, or null with no tab open. */
    private fun currentPlace(): NavPlace? = active?.let { tab ->
        val offset = tab.session.selection.start
        NavPlace(tab.path, offset, tab.session.doc.lineForOffset(offset.coerceIn(0, tab.session.doc.length)))
    }

    /** A jump is about to leave the current place: remember it for Navigate Back. */
    private fun recordPlace() = navHistory.record(currentPlace())

    /** Activate tab [index] as the user's choice (a tab click, the switcher, Go to tab N), which Back returns from. */
    fun selectTab(index: Int) {
        if (index !in openFiles.indices || index == activeIndex) return
        recordPlace()
        activeIndex = index
    }

    /**
     * Go to where text was last changed, in whichever open tab that was (IntelliJ's Last Edit Location).
     * False when no open tab has been edited, or the caret is already on that line.
     */
    fun goToLastEdit(): Boolean {
        val tab = openFiles.filter { it.lastEditOffset >= 0 }.maxByOrNull { it.lastEditOrder } ?: return false
        val offset = tab.lastEditOffset.coerceIn(0, tab.session.doc.length)
        val here = currentPlace()
        if (here != null && here.path == tab.path && here.line == tab.session.doc.lineForOffset(offset)) return false
        recordPlace()
        panes.reveal(tab)
        tab.session.navigateTo(offset)
        return true
    }

    /**
     * Where the user has been, most recent first: the places Back would return to. The current line is left out,
     * since being offered where one already is reads as a mistake.
     */
    fun recentPlaces(): List<NavPlace> {
        val here = currentPlace()
        return navHistory.recent().filter { here == null || it.path != here.path || it.line != here.line }
    }

    /** The line of code at [place], for showing beside it, when its file is open (no disk read for a list). */
    fun placeSnippet(place: NavPlace): String? {
        val doc = openFiles.firstOrNull { it.path == place.path }?.session?.doc ?: return null
        val line = doc.lineForOffset(place.offset.coerceIn(0, doc.length))
        return doc.substring(doc.lineStart(line), doc.lineEnd(line)).trim().take(80)
    }

    /** Return to where the user was before the last jump. False when there is nowhere to go back to. */
    fun navigateBack(): Boolean = goTo(navHistory.back(currentPlace()))

    /** Undo a [navigateBack]. False when there is nowhere to go forward to. */
    fun navigateForward(): Boolean = goTo(navHistory.forward(currentPlace()))

    /** Show [place] without recording it: the history itself is moving. A closed file is opened again. */
    private fun goTo(place: NavPlace?): Boolean {
        if (place == null) return false
        if (place.path.startsWith(LIBRARY_SCHEME) && openFiles.none { it.path == place.path }) {
            openLibrary(place.path)
            return true
        }
        val name = place.path.substringAfterLast('/').substringAfterLast('\\')
        scope.launch {
            openSuspend(place.path, name)
            active?.takeIf { it.path == place.path }?.session?.navigateTo(place.offset) // coerced into the buffer
        }
        return true
    }

    /**
     * Open [path] as a tab: focus an already-open tab, else read the file **off the main thread** and add it.
     * The disk read is the ANR risk (a tap on a tree row must never block the UI thread on device), so it runs
     * on [ioDispatcher]; the resulting Compose-state mutations resume on the launching (main) dispatcher.
     */
    suspend fun openSuspend(requested: String, name: String) {
        // A path from a tool (a build error, a stack trace) may name an open file in another spelling; opened as
        // it came, it became a second tab whose saves went nowhere the project knew.
        val path = inProjectSpelling(requested)
        if (focusOpenTab(path)) {
            // Re-opening is the user saying "show me this file", so give them what is on disk now: a write from
            // outside the IDE (a file manager copying over it) raises no event, and the tab would keep the old
            // text until the file was deleted.
            active?.let { if (syncTabsFromDisk(listOf(it))) analysisEpoch++ }
            return
        }
        val text = withContext(ioDispatcher) { backend.files.readFile(path) }
        // A second tap on the same row may have opened it while we were reading — focus it, don't duplicate.
        if (focusOpenTab(path)) return
        backend.editor.documentLoaded(path, text)
        openFiles.add(OpenFile(path, name, text))
        activeIndex = openFiles.lastIndex
        backend.editor.onFileOpened(path) // a genuinely new tab (focus path returned above), for plugin events
    }

    /** Focus the already-open tab for [path] if there is one; returns true when it existed. */
    private fun focusOpenTab(path: String): Boolean {
        val key = filePathKey(path)
        val existing = openFiles.firstOrNull { it.path == path || filePathKey(it.path) == key } ?: return false
        panes.reveal(existing)
        return true
    }

    /** [path] in the spelling the project uses for it when it lies inside the project, else as it came. */
    private fun inProjectSpelling(path: String): String {
        if (path.startsWith(LIBRARY_SCHEME)) return path
        val root = runCatching { backend.project.rootPath }.getOrNull()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return path
        if (path.startsWith("$root/")) return path
        val key = filePathKey(path)
        val rootKey = filePathKey(root)
        return if (key.startsWith("$rootKey/")) root + key.removePrefix(rootKey) else path
    }

    /** Open [path] and move the caret to [offset] (go-to-symbol). A `library://…` path routes through
     *  [openLibrary] (fetch decompiled/attached-source content, open read-only) instead of a disk read. */
    fun openAt(path: String, offset: Int) {
        if (path.startsWith(LIBRARY_SCHEME)) { openLibrary(path); return }
        recordPlace()
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        scope.launch {
            openSuspend(path, name)
            active?.session?.navigateTo(offset) // coerced into the buffer
        }
    }

    /**
     * Open a compiled LIBRARY class in a read-only tab. [libPath] is `library://<fqn>[#member]`; the content
     * (attached source, else a decompiled view) is fetched from the backend off the main thread against the
     * active tab's module, then shown read-only with the caret on [member] (searched in the fetched text), or
     * the top. [forceJava] runs the Java decompiler on any class ("Decompile to Java"). Re-opening focuses the
     * existing tab (keyed by the canonical `library://<fqn>[?java]` path the backend returns).
     */
    fun openLibrary(libPath: String, forceJava: Boolean = false) {
        val raw = libPath.removePrefix(LIBRARY_SCHEME).substringBefore("?")
        val fqn = raw.substringBefore('#')
        val member = raw.substringAfter('#', "").ifEmpty { null }
        val contextPath = active?.path?.takeUnless { it.startsWith(LIBRARY_SCHEME) }
        recordPlace()
        scope.launch {
            val content = withContext(ioDispatcher) {
                runCatching { backend.editor.libraryContent(contextPath ?: fqn, fqn, forceJava) }.getOrNull()
            } ?: return@launch
            if (focusOpenTab(content.path)) {
                active?.session?.let { placeLibraryCaret(it, member ?: fqn.substringAfterLast('.')) }
                return@launch
            }
            val tab = OpenFile(content.path, content.name, content.text, readOnly = true, libraryKind = content.kind)
            openFiles.add(tab)
            activeIndex = openFiles.lastIndex
            placeLibraryCaret(tab.session, member ?: fqn.substringAfterLast('.'))
            backend.editor.onFileOpened(content.path)
        }
    }

    /** Move [session]'s caret to the first occurrence of [name] as a whole word (a best-effort landing on the
     *  declaration in decompiled/library text), else leave it at the top. */
    private fun placeLibraryCaret(session: EditorSession, name: String) {
        val text = session.doc.text
        var from = 0
        while (true) {
            val i = text.indexOf(name, from)
            if (i < 0) break
            val before = if (i > 0) text[i - 1] else ' '
            val after = if (i + name.length < text.length) text[i + name.length] else ' '
            if (!before.isLetterOrDigit() && before != '_' && !after.isLetterOrDigit() && after != '_') {
                session.navigateTo(i); return
            }
            from = i + name.length
        }
    }

    /**
     * Apply [edits] to the active tab, returning false when there is no editable tab. This is how a
     * full-screen tool (the Icon Manager) contributes source to the editor: it drives the same session the
     * editor is showing, so undo and the caret behave as if the text had been typed.
     *
     * Edits land back to front so an earlier one cannot shift a later one's offsets, and the caret ends up
     * after the highest-offset insertion (the snippet at the cursor) rather than after whichever import was
     * written last.
     */
    fun applyEdits(edits: List<UiTextEdit>): Boolean {
        val session = active?.session ?: return false
        val ordered = edits.filter { it.newText.isNotEmpty() || it.end > it.start }.sortedByDescending { it.start }
        if (ordered.isEmpty()) return false

        var caret = ordered.first().let { it.start + it.newText.length }
        ordered.forEachIndexed { index, edit ->
            val end = edit.end.coerceAtLeast(edit.start)
            session.replaceRange(edit.start, end, edit.newText, TextRange(edit.start + edit.newText.length))
            // Every edit after the first sits earlier in the file, so it shifts the caret by its own delta.
            if (index > 0) caret += edit.newText.length - (end - edit.start)
        }
        session.setCaret(caret)
        return true
    }

    /**
     * Open [path] and move the caret to 1-based [line]/[column]: the build console's jump to a problem.
     * [snippet] is the source line the tool quoted with it; when the file changed since the build, the jump
     * follows that line to where it is now (see [diagnosticOffset]).
     */
    fun openAtLine(path: String, line: Int, column: Int, snippet: String? = null) {
        recordPlace()
        val name = path.substringAfterLast('/').substringAfterLast('\\')
        scope.launch {
            openSuspend(path, name)
            val session = active?.session ?: return@launch
            session.navigateTo(diagnosticOffset(session.doc, line, column, snippet))
        }
    }

    /** Close [file]'s tab (the tab's close button, Ctrl/Cmd-W, the switcher), in [pane] (where the user is
     *  by default). Unsaved edits ask first, unless another pane still shows the file. */
    fun close(file: OpenFile, pane: EditorPane = panes.paneFor(file)) = closeInPane(pane, listOf(file))

    /** Close every tab of [pane] except [keep] (tab context menu). */
    fun closeOthers(keep: OpenFile, pane: EditorPane = panes.paneFor(keep)) =
        closeInPane(pane, panes.filesOf(pane).filter { it !== keep })

    /** Close every open file, in every pane. */
    fun closeAll() = requestClose(openFiles.toList())

    /** Close [files] outright, whichever panes show them (a phone's strip, which lists every open file). */
    fun closeFiles(files: List<OpenFile>) = requestClose(files)

    /** Close all of [pane]'s tabs (its strip's Close All). */
    fun closeAllIn(pane: EditorPane) = closeInPane(pane, panes.filesOf(pane))

    /** Close the tabs after [file] in its pane's strip. */
    fun closeToRight(file: OpenFile, pane: EditorPane = panes.paneFor(file)) {
        val tabs = panes.filesOf(pane)
        val i = tabs.indexOf(file)
        if (i < 0) return
        closeInPane(pane, tabs.drop(i + 1))
    }

    /** Close the tabs before [file] in its pane's strip. */
    fun closeToLeft(file: OpenFile, pane: EditorPane = panes.paneFor(file)) {
        val tabs = panes.filesOf(pane)
        val i = tabs.indexOf(file)
        if (i <= 0) return
        closeInPane(pane, tabs.take(i))
    }

    /**
     * Close [tabs] in [pane]. A file another pane also shows just leaves this pane: it stays open, edits and all,
     * so nothing asks. The rest close for real, through the unsaved-edits gate.
     */
    private fun closeInPane(pane: EditorPane, tabs: List<OpenFile>) {
        val (elsewhere, last) = tabs.partition { f -> panes.panesShowing(f.tabId).any { it !== pane } }
        elsewhere.forEach { panes.removeFromPane(pane, it.tabId) }
        requestClose(last)
    }

    // ---- unsaved-close gate: closing a tab with unsaved edits asks before the edits are lost ----

    /** Non-null while the "save before closing?" confirmation is up; holds the tabs it is about.
     *  `UnsavedCloseDialog` renders it and answers through [resolveUnsavedClose] / [dismissUnsavedClose]. */
    var unsavedClose by mutableStateOf<PendingClose?>(null)
        private set

    /**
     * The one way a user closes tabs. Clean tabs close at once. Tabs with unsaved edits follow the
     * [CLOSE_UNSAVED_PREF] choice: saved, discarded, or (the default) held for the confirmation dialog.
     * A request made while the dialog is already up joins it, so a second Ctrl/Cmd-W can't drop the first.
     */
    private fun requestClose(tabs: List<OpenFile>) {
        val (unsaved, clean) = tabs.partition { it.modified && !it.readOnly }
        clean.forEach(::closeNow)
        if (unsaved.isEmpty()) return
        when (backend.settings.preference(CLOSE_UNSAVED_PREF)) {
            CLOSE_UNSAVED_SAVE -> saveThenClose(unsaved)
            CLOSE_UNSAVED_DISCARD -> unsaved.forEach(::closeNow)
            else -> unsavedClose = PendingClose(((unsavedClose?.files ?: emptyList()) + unsaved).distinct())
        }
    }

    /** The user chose Save ([save]) or Don't Save in the dialog. [remember] persists that choice as the
     *  [CLOSE_UNSAVED_PREF] setting, so later closes skip the dialog (Settings ▸ Editor sets it back to Ask). */
    fun resolveUnsavedClose(save: Boolean, remember: Boolean) {
        val pending = unsavedClose ?: return
        unsavedClose = null
        if (remember) backend.settings.setPreference(CLOSE_UNSAVED_PREF, if (save) CLOSE_UNSAVED_SAVE else CLOSE_UNSAVED_DISCARD)
        if (save) saveThenClose(pending.files) else pending.files.forEach(::closeNow)
    }

    /** The user cancelled the dialog: the tabs stay open with their edits. */
    fun dismissUnsavedClose() {
        unsavedClose = null
    }

    /**
     * Save [files] the way [save] does (reformatting first when "Reformat on save" is on), then close them.
     * A tab whose write failed is still dirty and stays open: its edits are not on disk, and closing it would
     * throw them away after the user asked to keep them.
     */
    private fun saveThenClose(files: List<OpenFile>) {
        val closeSaved = { files.filterNot { it.modified }.forEach(::closeNow) }
        val format = runCatching { backend.settings.settings().formatOnSave }.getOrDefault(false)
        // The writes run off the main thread (see writeInBackground); the tabs close once they are on disk.
        scope.launch {
            for (file in files) {
                if (format) reformatBuffer(file)
                writeInBackground(file)
            }
            closeSaved()
        }
    }

    /** Close [file]'s tab now, whatever its buffer holds. Unsaved edits are dropped with it. */
    private fun closeNow(file: OpenFile) {
        val idx = openFiles.indexOf(file)
        if (idx < 0) return
        panes.documentClosed(file.tabId)
        openFiles.removeAt(idx)
        closedTabs.addLast(file.path to file.name)
        while (closedTabs.size > CLOSED_TAB_LIMIT) closedTabs.removeFirst()
        backend.editor.onFileClosed(file.path)
    }

    /** Persist [file]'s buffer to disk, rebase its saved baseline, and clear the dirty flag. No-op if clean.
     *  When "Reformat on save" (Settings ▸ Code Style) is on, the buffer is reformatted first — for EVERY save
     *  path (toolbar button, Cmd/Ctrl-S, autosave), not just the editor's key handler, so it works on-device
     *  too and for every language with a formatter (Kotlin included). The write runs off the main thread: a
     *  save stats, sniffs and writes the file, then tells the engine, which can wait on a Kotlin analysis. */
    fun save(file: OpenFile) {
        if (file.readOnly || !file.modified) return
        val format = runCatching { backend.settings.settings().formatOnSave }.getOrDefault(false)
        scope.launch {
            if (format) reformatBuffer(file)
            writeInBackground(file)
        }
    }

    /** [writeToDisk] with the disk work on [ioDispatcher]. */
    private suspend fun writeInBackground(file: OpenFile) {
        if (file.readOnly || !file.modified) return
        val text = file.text
        val revision = file.session.textRevision
        // Failure leaves the tab dirty, for the reasons given in writeToDisk. One write at a time: two saves of
        // one file (Ctrl-S twice, or a save and a Run) must not interleave their writes.
        val written = saveLock.withLock {
            withContext(ioDispatcher) {
                try {
                    backend.editor.saveFile(file.path, text)
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
        if (written) file.onSavedInBackground(text, editedSince = file.session.textRevision != revision)
    }

    /** Held while a background save writes. */
    private val saveLock = kotlinx.coroutines.sync.Mutex()

    /** Write every modified tab, off the main thread, and return once they are on disk (or failed). */
    suspend fun saveAll() = saveAllInBackground()

    /** Every modified tab, written in the background, one after another. */
    private suspend fun saveAllInBackground() {
        for (file in openFiles.toList()) writeInBackground(file)
    }

    private fun writeToDisk(file: OpenFile) {
        if (file.readOnly || !file.modified) return
        val text = file.text // one lazy materialization, on save (not per keystroke)
        // A save can fail on the device for reasons the app does not control: the project sits on a tree this
        // process may not write, or the volume is full. The backend logs the reason (which raises the non-fatal
        // error dialog) and rethrows; here the throw must stop at the save, because the alternatives are both
        // wrong — letting it escape kills the process (it did, in the field, on every save attempt of an
        // unwritable project), and marking the buffer saved would tell the user their work is on disk when it
        // is not. Leaving the tab DIRTY is the honest outcome: the next save, or "save all", tries again.
        try {
            backend.editor.saveFile(file.path, text)
        } catch (_: Exception) {
            return
        }
        file.onSaved(text)
    }

    /** Reformat [file]'s live buffer in place (whole-document) before a save. Works with or without a mounted
     *  editor, so a non-active tab formats too. Best-effort: a formatter failure or an already-formatted buffer
     *  leaves it untouched. Mirrors CodeEditor.applyBufferEdits' caret shift; the editor (if mounted) brings the
     *  caret back into view via its editCount effect. */
    private suspend fun reformatBuffer(file: OpenFile) {
        val session = file.session
        val text = session.doc.text
        val caretBefore = session.selection.start.coerceIn(0, session.doc.length)
        val raw = runCatching { backend.editor.formatDocument(file.path, text) }.getOrNull().orEmpty()
        if (raw.isEmpty()) return
        val len = session.doc.length
        val edits = raw.map { e ->
            val st = e.start.coerceIn(0, len)
            RangeEdit(st, e.end.coerceIn(st, len), e.newText, st + e.newText.length)
        }
        session.applyEdits(edits, TextRange(mapOffsetThroughEdits(caretBefore, edits)))
    }

    /**
     * Settle [file]'s divergence from disk by taking the file, for a tab flagged [OpenFile.staleOnDisk]. Applied
     * as one edit, so undo puts the user's discarded edits back.
     */
    fun reloadFromDisk(file: OpenFile) {
        scope.launch {
            val disk = readTabText(file.path) ?: return@launch
            if (file !in openFiles) return@launch
            file.applyExternalText(disk)
            backend.editor.documentLoaded(file.path, disk)
            analysisEpoch++
        }
    }

    /** Save the active tab (Cmd/Ctrl-S, toolbar). */
    fun saveActive() { active?.let(::save) }

    /**
     * Write every modified buffer to disk before the app goes down (the Plugins screen's restart).
     *
     * Deliberately not [save]: with "Reformat on save" on, that path formats through a suspending backend
     * call and writes from a coroutine, which the process death would cut off. Here the write has to have
     * happened by the time this returns, so the reformat is skipped rather than the save.
     */
    fun saveAllNow() { openFiles.toList().forEach(::writeToDisk) }

    /**
     * Reopen the tabs persisted from a previous session with this project (in tab order + the active tab),
     * each restored to where the user left it: its view mode, caret, and scroll position. Files that no longer
     * exist on disk are skipped. Returns true when the previous session was HANDLED — either tabs were
     * restored, or the project was opened before and deliberately left with no tabs (a persisted-but-empty
     * session); false on a genuine first open (no session yet).
     */
    suspend fun restoreTabs(): Boolean {
        // Both read the session file, and this runs on main while the project opens.
        val saved = withContext(ioDispatcher) { backend.projects.openTabs() }
        // No tabs to restore: respect an intentionally-empty reopen (session file exists → stay empty), and
        // only fall through to a default file on a first open (no session file yet).
        if (saved.tabs.isEmpty()) return withContext(ioDispatcher) { backend.projects.hasSavedSession() }
        for (tab in saved.tabs) {
            val name = tab.path.substringAfterLast('/').substringAfterLast('\\')
            runCatching {
                openSuspend(tab.path, name) // a deleted file throws in readFile — skip it
                // Reapply the saved per-tab view state to the tab we just opened. setCaret + the scroll anchor
                // coerce into the (possibly changed) buffer, so a shrunken file can't strand the caret/scroll.
                openFiles.firstOrNull { it.path == tab.path }?.let { f ->
                    // Never restore into Blocks: projecting and laying out a big AST can run the process out of
                    // memory, and since the mode is persisted with the tab that crash would repeat on every
                    // launch. The tab reopens as text and the user switches to Blocks again if they want it.
                    editorViewModeOf(tab.viewMode)
                        ?.takeUnless { it == EditorViewMode.Blocks }
                        ?.let { f.viewMode = it }
                    f.session.setCaret(tab.caret)
                    f.session.viewportTopLine = tab.scrollLine.coerceAtLeast(0)
                }
            }
        }
        // Every saved tab's file is gone now, but the project WAS opened before — treat it as handled (leave
        // the editor empty) rather than surprising the user with an unrelated default file.
        if (openFiles.isEmpty()) return true
        activeIndex = saved.activeIndex.coerceIn(0, openFiles.lastIndex)
        return true
    }

    /** The current open tabs as a persistable snapshot: each tab's path, caret, scroll line, and view mode,
     *  plus the active index. */
    fun tabsSnapshot(): UiOpenTabs {
        // Read-only library tabs (`library://…`) have no disk file — never persist them (they'd fail to reopen).
        val persistable = openFiles.filter { !it.readOnly }
        val newActive = active?.takeUnless { it.readOnly }?.let { persistable.indexOf(it) } ?: 0
        return UiOpenTabs(
            persistable.map { f ->
                UiOpenTab(
                    path = f.path,
                    caret = f.session.selection.start,
                    scrollLine = f.session.viewportTopLine.coerceAtLeast(0),
                    viewMode = f.viewMode.persistId(),
                )
            },
            newActive.coerceAtLeast(0),
        )
    }

    /** Re-read the workspace tree from the backend (after a file is created/removed), off the main thread. */
    fun refreshTree() { scope.launch { loadTree() } }

    /**
     * Build the current-mode tree **off the main thread** and publish it on the UI thread. One build runs at a
     * time ([treeBuildLock]); a request that waited behind a build which started after it returns without
     * building again, since that build already saw everything the request was about. A build overtaken by a
     * mode flip is dropped; the flip requested its own. When [seedExpansionIfDefault] and this mode has no
     * persisted expansion, expands the modules/roots once the tree is in place.
     */
    private suspend fun loadTree(seedExpansionIfDefault: Boolean = false) {
        val wanted = ++treeRequested
        treeBuildLock.withLock {
            if (treeBuilt >= wanted && treeBuiltMode == treeMode) return@withLock
            val mode = treeMode
            val covers = treeRequested
            val built = withContext(ioDispatcher) { backend.files.fileTree(mode) }
            if (mode != treeMode) return@withLock
            tree = built
            treeBuilt = covers
            treeBuiltMode = mode
            treeEverLoaded = true
        }
        if (seedExpansionIfDefault && treeBuiltMode == treeMode && backend.files.expandedTreeState(treeMode) == null) {
            seedDefaultExpansion()
        }
    }

    /** Build the real tree the first time it's needed (project open). No-op once loaded — refreshes go via [refreshTree]. */
    suspend fun ensureTreeLoaded() {
        if (!treeEverLoaded) loadTree(seedExpansionIfDefault = true)
    }

    /** Switch the tree view mode (Project ↔ All Files), rebuild the tree, and restore that mode's expansion. */
    fun selectTreeMode(mode: TreeViewMode) {
        if (mode == treeMode) return
        treeMode = mode
        // Apply the persisted expansion for the new mode now; the default seed happens after the tree lands.
        treeExpanded.clear()
        backend.files.expandedTreeState(mode)?.forEach { treeExpanded[it] = true }
        scope.launch { loadTree(seedExpansionIfDefault = true) }
    }

    /**
     * Reflect a completed project-wide rename in the open tabs. The rename wrote every reference site to
     * disk, so each clean tab is re-read (a no-op for files it didn't touch — those keep their session, undo
     * and caret). The active tab follows the backing-file rename to [newPath] when the file itself was
     * renamed. A tab with unsaved edits is reloaded only when its file is exactly its buffer with one name
     * renamed (see [isIdentifierRenameOf]), so a rename never clobbers in-progress work.
     */
    fun reloadAfterRename(activePath: String?, newPath: String?) {
        scope.launch {
            for (f in openFiles.toList()) {
                if (f.readOnly) continue
                val followsFileRename = newPath != null && f.path == activePath
                val diskPath = if (followsFileRename) newPath!! else f.path
                val text = readTabText(diskPath) ?: continue
                if (!followsFileRename && text == f.savedText) continue // untouched → preserve session/undo/caret
                // A tab with unsaved edits is taken from disk only when the file is exactly its buffer with one
                // name renamed: the rename computed its edits over that buffer and wrote the result, so nothing of
                // the user's is lost. Anything else is a divergence that stays theirs to resolve.
                if (!followsFileRename && f.modified && !isIdentifierRenameOf(f.text, text)) continue
                // The read suspends, and a tab closed meanwhile shifts every index after it.
                val i = openFiles.indexOfFirst { it.tabId == f.tabId }.takeIf { it >= 0 } ?: continue
                val name = diskPath.substringAfterLast('/').substringAfterLast('\\')
                openFiles[i] = OpenFile(diskPath, name, text, tabId = f.tabId)
                backend.editor.documentLoaded(diskPath, text)
            }
            dedupeTabsByPath()
            loadTree()
        }
    }

    /**
     * Re-read any clean open tab whose backing file changed on disk since it was loaded (e.g. the agent, or
     * any external tool, wrote it). Runs on every file-system-epoch bump. Modified tabs are left untouched so
     * an external write never clobbers in-progress user edits; unchanged tabs keep their session/undo/caret.
     *
     * A modified tab whose file changed anyway is marked [OpenFile.staleOnDisk] instead, which is what the
     * tab strip's "changed on disk" dot reports: the tab cannot be reloaded without losing the user's edits,
     * so the divergence is theirs to resolve (save over it, or close the tab and reopen the file).
     */
    fun syncOpenTabsFromDisk() {
        scope.launch {
            syncTabsFromDisk(openFiles.toList())
            // The write can change what other files report as well as its own (an agent renaming a function
            // breaks its callers), so every open tab is re-analyzed, the focused one included.
            analysisEpoch++
        }
    }

    /**
     * The app is back in front (the user returns from another app, or to the desktop window). Nothing watches
     * the project directory, so a file copied over from a file manager or written by a terminal raised no
     * event while the IDE was away; catch the open tabs and the tree up now. Unlike [syncOpenTabsFromDisk],
     * this re-analyzes only when a tab actually changed, since most returns change nothing.
     */
    fun syncWithDiskOnReturn() {
        scope.launch {
            if (syncTabsFromDisk(openFiles.toList())) analysisEpoch++
            loadTree()
        }
    }

    /**
     * Bring each of [tabs] up to its file on disk; true when any buffer took new text. A clean tab reloads in
     * place (one undoable edit); an edited one is only marked [OpenFile.staleOnDisk], so outside writes never
     * clobber the user's work.
     *
     * openFiles can be mutated (a tab opened/closed) while this suspends on disk I/O, so a captured index goes
     * stale — re-indexing it threw IndexOutOfBounds in the field. Each tab is re-checked after its read and
     * skipped if it is gone or has since been edited.
     */
    private suspend fun syncTabsFromDisk(tabs: List<OpenFile>): Boolean {
        var changed = false
        for (f in tabs) {
            if (f.readOnly) continue
            if (f.modified) {
                // Reading it costs one file read per edited tab per sync, which buys the only signal the user
                // has that their buffer and the file underneath it have parted ways.
                val disk = readTabText(f.path)
                if (disk != null && disk != f.savedText && disk == f.text) {
                    // The file already holds the buffer: a build flushed it. That is a save, not a divergence.
                    f.onSaved(disk)
                    backend.editor.documentLoaded(f.path, disk)
                } else {
                    f.staleOnDisk = disk != null && disk != f.savedText
                }
                continue
            }
            val text = readTabText(f.path) ?: continue
            if (text == f.savedText) continue // untouched → preserve session/undo/caret
            if (f !in openFiles || f.modified) continue
            f.applyExternalText(text)
            backend.editor.documentLoaded(f.path, text)
            changed = true
        }
        return changed
    }

    /** Read [path]'s disk text off the main thread; null on any I/O error (a deleted/renamed file). */
    private suspend fun readTabText(path: String): String? =
        withContext(ioDispatcher) { runCatching { backend.files.readFile(path) }.getOrNull() }

    /** Re-push every open buffer to the editor backend so it re-analyzes against the current classpath — used
     *  after switching the active build variant (the engine has already invalidated the per-module analyzers). */
    fun reanalyzeOpenFiles() {
        for (f in openFiles) if (!f.readOnly) backend.editor.updateDocument(f.path, f.text)
    }

    /** Create a new file through the backend (off the main thread), refresh the tree, and open it in the editor. */
    fun createFile(dirPath: String, fileName: String, content: String) {
        scope.launch {
            val path = withContext(ioDispatcher) { backend.files.createFile(dirPath, fileName, content) } ?: return@launch
            loadTree()
            openSuspend(path, fileName)
        }
    }

    /**
     * Create several files under [dirPath] at once ([files] = relative path to text, `/`-separated), as a
     * plugin's New-file template produces them, then open the first one created. A file already on disk is
     * skipped rather than replaced.
     */
    fun createFiles(dirPath: String, files: List<Pair<String, String>>) {
        scope.launch {
            val created = withContext(ioDispatcher) {
                files.mapNotNull { (relative, text) ->
                    val rel = relative.replace('\\', '/').trim('/')
                    val dir = if ('/' in rel) "$dirPath/${rel.substringBeforeLast('/')}" else dirPath
                    backend.files.createFile(dir, rel.substringAfterLast('/'), text)
                }
            }
            loadTree()
            created.firstOrNull()?.let { openSuspend(it, it.substringAfterLast('/')) }
        }
    }

    /** Create a new directory through the backend (off the main thread) and refresh the tree (nothing to open). */
    fun createDirectory(parentPath: String, name: String) {
        scope.launch {
            if (withContext(ioDispatcher) { backend.files.createDirectory(parentPath, name) } != null) loadTree()
        }
    }

    // ---- file & package operations (delete / rename / move / copy) ----

    /** Delete a file or directory/package (into the trash, undoable): see [deletePaths]. */
    fun deletePath(path: String) = deletePaths(listOf(path))

    /** Rename a file/directory to [newName]; rebase open tabs onto the new path + refresh. Returns the result. */
    suspend fun renamePath(path: String, newName: String): UiRenameResult {
        val r = backend.files.renamePath(path, newName)
        if (r.success) { rebaseTabs(path, r.newPath ?: path); refreshCleanTabs(); loadTree() }
        return r
    }

    /**
     * Convert the Java file at [path] to Kotlin and show the result: the new `.kt` opens and the Java file is
     * deleted the undoable way, so a conversion that disappoints can be taken back.
     */
    fun requestConvertToKotlin(path: String) {
        scope.launch { convertToKotlin(path) }
    }

    /** [requestConvertToKotlin], awaited. False when the backend could not convert the file. */
    suspend fun convertToKotlin(path: String): Boolean {
        val converted = backend.files.convertJavaToKotlin(path) ?: return false
        // The Java file goes the way any deleted file does: to the trash, with the notice that offers Undo.
        deletePaths(listOf(path))
        loadTree()
        openSuspend(converted, converted.substringAfterLast('/').substringAfterLast('\\'))
        return true
    }

    /** After a refactoring elsewhere moved files ([moved]: old → new absolute path) and rewrote others: open
     *  tabs follow their files, unedited tabs re-read, and the tree reloads. */
    fun afterFilesRelocated(moved: Map<String, String>) {
        scope.launch {
            for ((from, to) in moved) rebaseTabs(from, to)
            refreshCleanTabs()
            loadTree()
        }
    }

    /** Move a file/directory into [destDir]: see [requestTransfer]. */
    fun movePath(path: String, destDir: String) = requestTransfer(UiTransferKind.Move, listOf(path), destDir)

    /** Copy a file/directory into [destDir]: see [requestTransfer]. */
    fun copyPath(path: String, destDir: String) = requestTransfer(UiTransferKind.Copy, listOf(path), destDir)

    // ---- the file tree's clipboard, batch operations, and their undo ----

    /** What Cut or Copy in the file tree put aside: [paths], to move ([cut]) or copy on the next paste. */
    data class FileClipboard(val paths: List<String>, val cut: Boolean)

    /** The file tree's clipboard (inside the IDE only); null when empty. */
    var fileClipboard by mutableStateOf<FileClipboard?>(null)

    /** A transfer waiting on the user: [conflicts] are the [paths] whose names are taken in [destDir]. */
    data class PendingTransfer(
        val kind: UiTransferKind,
        val paths: List<String>,
        val destDir: String,
        val conflicts: List<String>,
        val clearsClipboard: Boolean,
    )

    /** Set while the name-conflict dialog asks what to do; [resolveTransfer] or [cancelTransfer] clears it. */
    var pendingTransfer by mutableStateOf<PendingTransfer?>(null)

    /** What a finished file operation reports in the tree's snackbar. */
    enum class FileOpKind { Moved, Copied, Deleted, Undone }

    /**
     * The snackbar's report of the last file operation: [count] items [kind] (into [target], a folder's name, for a
     * transfer), [failures] by path with the backend's reason, and the [undoTokens] that reverse it (empty when it
     * can't be undone). [id] tells two equal reports apart, so the snackbar restarts its timer.
     */
    data class FileOpNotice(
        val id: Long,
        val kind: FileOpKind,
        val count: Int,
        val target: String? = null,
        val failures: Map<String, String> = emptyMap(),
        val undoTokens: List<String> = emptyList(),
        val message: String = "",
    )

    var fileOpNotice by mutableStateOf<FileOpNotice?>(null)
        private set
    private var noticeIds = 0L

    /** The undo of the newest file operation (what Ctrl+Z in the tree reverses); null when there is none. */
    private var lastFileOpUndo: List<String> = emptyList()

    private fun notify(kind: FileOpKind, count: Int, target: String?, failures: Map<String, String>, undo: List<String>, message: String = "") {
        if (undo.isNotEmpty()) lastFileOpUndo = undo
        fileOpNotice = FileOpNotice(++noticeIds, kind, count, target, failures, undo, message)
    }

    fun dismissFileOpNotice() { fileOpNotice = null }

    /** Put [paths] on the file clipboard, to be moved by the next paste. */
    fun cutToClipboard(paths: List<String>) { if (paths.isNotEmpty()) fileClipboard = FileClipboard(paths, cut = true) }

    /** Put [paths] on the file clipboard, to be copied by the next paste. */
    fun copyToClipboard(paths: List<String>) { if (paths.isNotEmpty()) fileClipboard = FileClipboard(paths, cut = false) }

    fun clearClipboard() { fileClipboard = null }

    /** Paste the file clipboard into [destDir]: a cut moves (and empties the clipboard), a copy copies. */
    fun pasteInto(destDir: String) {
        val clip = fileClipboard ?: return
        requestTransfer(if (clip.cut) UiTransferKind.Move else UiTransferKind.Copy, clip.paths, destDir, clearsClipboard = clip.cut)
    }

    /** Copy each of [paths] next to itself under a free name ("Foo copy"), as one undoable step. */
    fun duplicatePaths(paths: List<String>) {
        scope.launch {
            val byParent = paths.groupBy { parentOf(it) }
            val done = LinkedHashMap<String, String>()
            val failed = LinkedHashMap<String, String>()
            val tokens = ArrayList<String>()
            withContext(ioDispatcher) {
                for ((dir, items) in byParent) {
                    val r = backend.files.transferPaths(UiTransferKind.Copy, items.map { UiTransferItem(it, UiConflictChoice.KeepBoth) }, dir)
                    done += r.done; failed += r.failed; r.undoToken?.let(tokens::add)
                }
            }
            loadTree()
            notify(FileOpKind.Copied, done.size, null, failed, tokens)
        }
    }

    /**
     * Move or copy [paths] into [destDir]. When some names are taken there, [pendingTransfer] asks first (a copy
     * into an item's own folder needs no question: it lands next to itself under a free name).
     */
    fun requestTransfer(kind: UiTransferKind, paths: List<String>, destDir: String, clearsClipboard: Boolean = false) {
        if (paths.isEmpty()) return
        scope.launch {
            val conflicts = withContext(ioDispatcher) { backend.files.conflictsIn(kind, paths, destDir) }
                .filterNot { kind == UiTransferKind.Copy && parentOf(it) == destDir }
            if (conflicts.isEmpty()) runTransfer(kind, paths, destDir, emptyMap(), clearsClipboard)
            else pendingTransfer = PendingTransfer(kind, paths, destDir, conflicts, clearsClipboard)
        }
    }

    /** Run the [pendingTransfer] with the user's [choices] for its conflicts (unlisted ones are skipped). */
    fun resolveTransfer(choices: Map<String, UiConflictChoice>) {
        val p = pendingTransfer ?: return
        pendingTransfer = null
        scope.launch { runTransfer(p.kind, p.paths, p.destDir, choices, p.clearsClipboard) }
    }

    fun cancelTransfer() { pendingTransfer = null }

    private suspend fun runTransfer(
        kind: UiTransferKind, paths: List<String>, destDir: String, choices: Map<String, UiConflictChoice>, clearsClipboard: Boolean,
    ) {
        val items = paths.map { p ->
            val self = kind == UiTransferKind.Copy && parentOf(p) == destDir
            UiTransferItem(p, if (self) UiConflictChoice.KeepBoth else choices[p] ?: UiConflictChoice.Skip)
        }
        val r = withContext(ioDispatcher) { backend.files.transferPaths(kind, items, destDir) }
        if (kind == UiTransferKind.Move) {
            for ((from, to) in r.done) rebaseTabs(from, to) // open tabs follow their files
            refreshCleanTabs() // a move rewrites importers' package/import lines; show that in open tabs
        }
        loadTree()
        if (clearsClipboard && r.failed.isEmpty()) fileClipboard = null
        notify(
            if (kind == UiTransferKind.Move) FileOpKind.Moved else FileOpKind.Copied,
            r.done.size, leafOf(destDir), r.failed, listOfNotNull(r.undoToken),
        )
    }

    /** Delete [paths] (and everything under them) into the trash: their tabs close, and the snackbar can undo it. */
    fun deletePaths(paths: List<String>) {
        if (paths.isEmpty()) return
        scope.launch {
            val r = withContext(ioDispatcher) { backend.files.deletePaths(paths) }
            r.deleted.forEach(::closeTabsUnder)
            fileClipboard = fileClipboard?.let { c -> c.copy(paths = c.paths.filterNot { p -> r.deleted.any { underPath(p, it) } }) }
                ?.takeIf { it.paths.isNotEmpty() }
            loadTree()
            notify(FileOpKind.Deleted, r.deleted.size, null, r.failed, listOfNotNull(r.undoToken))
        }
    }

    /** True when there is a file operation Ctrl+Z in the tree can reverse. */
    val canUndoFileOp: Boolean get() = lastFileOpUndo.isNotEmpty()

    /** Reverse the newest file operation (Ctrl+Z in the tree). */
    fun undoLastFileOp() { undoFileOps(lastFileOpUndo) }

    /** Reverse the file operation the [tokens] belong to (newest first); open tabs follow moved files back. */
    fun undoFileOps(tokens: List<String>) {
        if (tokens.isEmpty()) return
        if (tokens == lastFileOpUndo) lastFileOpUndo = emptyList()
        fileOpNotice = null
        scope.launch {
            val results = withContext(ioDispatcher) { tokens.asReversed().map { backend.files.undoFileOperation(it) } }
            for (r in results) {
                for ((from, to) in r.moved) rebaseTabs(from, to)
                r.removed.forEach(::closeTabsUnder)
            }
            refreshCleanTabs()
            loadTree()
            val count = results.sumOf { it.moved.size + it.removed.size + it.restored.size }
            val message = results.map { it.message }.filter { it.isNotBlank() }.joinToString(" ")
            notify(FileOpKind.Undone, count, null, emptyMap(), emptyList(), message)
        }
    }

    private fun parentOf(path: String): String {
        val cut = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
        return if (cut <= 0) path else path.substring(0, cut)
    }

    private fun leafOf(path: String): String = path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')

    /** True if [p] is [root] or lives under it (matching on either path separator). */
    private fun underPath(p: String, root: String): Boolean =
        p == root || p.startsWith("$root/") || p.startsWith("$root\\")

    /** Close every open tab at [path] or under it (after a delete). The file is gone, so nothing to save. */
    private fun closeTabsUnder(path: String) {
        openFiles.filter { underPath(it.path, path) }.forEach(::closeNow)
        navHistory.forget { underPath(it, path) }
    }

    /** Re-point open tabs at [oldPath] (or under it, for a directory) to [newPath], re-reading from disk. */
    private suspend fun rebaseTabs(oldPath: String, newPath: String) {
        navHistory.repath { p ->
            when {
                p == oldPath -> newPath
                underPath(p, oldPath) -> newPath + p.substring(oldPath.length)
                else -> null
            }
        }
        for (f in openFiles.toList()) {
            val p = f.path
            val rebased = when {
                p == oldPath -> newPath
                underPath(p, oldPath) -> newPath + p.substring(oldPath.length)
                else -> continue
            }
            val text = readTabText(rebased) ?: continue
            // The read suspends, and a tab closed meanwhile shifts every index after it, so a captured index
            // threw IndexOutOfBounds in the field. Find the tab again by its id.
            val i = openFiles.indexOfFirst { it.tabId == f.tabId }.takeIf { it >= 0 } ?: continue
            val name = rebased.substringAfterLast('/').substringAfterLast('\\')
            openFiles[i] = OpenFile(rebased, name, text, tabId = f.tabId)
            backend.editor.documentLoaded(rebased, text)
        }
        dedupeTabsByPath()
    }

    /**
     * Collapse tabs that have ended up pointing at the same file, keeping the first.
     *
     * Re-pointing a tab after a rename or move ([rebaseTabs], [reloadAfterRename]) can land it on a path that
     * another tab already holds: renaming `a/Foo.kt` over an open `a/Bar.kt`, or moving a directory into one
     * whose files are already open. Two tabs for one path are wrong (edits/saves would fight over one file), so
     * they are collapsed here. The tab strip itself no longer crashes on the transient duplicate — it keys its
     * lazy row by [OpenFile.tabId], not path — but the logical duplicate must still be reconciled. The backend
     * is NOT told the file closed, because the kept tab still has it open.
     */
    private fun dedupeTabsByPath() {
        val seen = HashSet<String>()
        val duplicates = openFiles.indices.filter { !seen.add(openFiles[it].path) }
        if (duplicates.isEmpty()) return
        // Every pane showing a dropped duplicate shows the tab that kept its path instead (the active one
        // included), then the duplicates go. Remove from the end so the lower indices stay valid as it shrinks.
        for (i in duplicates) {
            val dropped = openFiles[i]
            val kept = openFiles.first { it.path == dropped.path }
            panes.replaceTab(dropped.tabId, kept.tabId)
        }
        duplicates.asReversed().forEach { openFiles.removeAt(it) }
    }

    /** Re-read clean (unmodified) tabs whose disk content changed — e.g. references rewritten by a rename. */
    private suspend fun refreshCleanTabs() {
        for (f in openFiles.toList()) {
            if (f.modified || f.readOnly) continue
            val text = readTabText(f.path) ?: continue
            if (text == f.savedText) continue
            if (f !in openFiles || f.modified) continue
            f.applyExternalText(text)
            backend.editor.documentLoaded(f.path, text)
        }
    }

    /** Create a smart-scaffolded, nested-path-aware file under [dirPath] (off the main thread), refresh, and open. */
    fun createFileSmart(dirPath: String, name: String) {
        scope.launch {
            val path = withContext(ioDispatcher) { backend.files.createFileSmart(dirPath, name) } ?: return@launch
            loadTree()
            openSuspend(path, name.substringAfterLast('/').substringAfterLast('\\'))
        }
    }

    /** Create a typed source file ([template]) named [name] under [dirPath] (off the main thread), refresh, open. */
    fun createSourceFile(dirPath: String, name: String, template: UiNewFileTemplate) {
        scope.launch {
            val path = withContext(ioDispatcher) { backend.files.createSourceFile(dirPath, name, template) } ?: return@launch
            loadTree()
            openSuspend(path, path.substringAfterLast('/').substringAfterLast('\\'))
        }
    }

    // ---- source-set / content-root management ----

    /** Source-set names declared on [moduleName] (for the Add-Source-Root selector). */
    fun moduleSourceSets(moduleName: String): List<String> = backend.modules.moduleSourceSets(moduleName)

    /**
     * Add a typed source root to [moduleName], then refresh the tree. [newSetScope] is what a set the root
     * creates contains (a new set is main code until told otherwise); null leaves the set as it is. The model
     * change runs on [ioDispatcher]: it saves the project model and drops the analyzers.
     */
    fun addSourceRoot(
        moduleName: String, sourceSetName: String, dirName: String, role: UiSourceRootRole,
        newSetScope: UiSourceSetScope? = null,
    ) {
        scope.launch {
            val created = withContext(ioDispatcher) {
                val made = backend.modules.addSourceRoot(moduleName, sourceSetName, dirName, role) != null
                if (made && newSetScope != null) backend.modules.setSourceSetScope(moduleName, sourceSetName, newSetScope)
                made
            }
            if (created) refreshTree()
        }
    }

    /** Unmark a content root (model-only) and refresh the tree. Returns true on success. */
    fun removeSourceRoot(moduleName: String, sourceSetName: String, rootPath: String): Boolean {
        val ok = backend.modules.removeSourceRoot(moduleName, sourceSetName, rootPath)
        if (ok) refreshTree()
        return ok
    }

    /** Create an empty source set on [moduleName] and refresh the tree. Returns true on success. */
    fun addSourceSet(moduleName: String, name: String): Boolean {
        val ok = backend.modules.addSourceSet(moduleName, name)
        if (ok) refreshTree()
        return ok
    }

    companion object {
        /** App preference: "true" once the user checks "don't ask again" on the run-conflict dialog — future
         *  runs then stop the current build/program and start automatically, without prompting. */
        const val RUN_CONFLICT_ALWAYS_STOP_PREF = "run.conflict.alwaysStop"

        /** App preference: what closing a tab with unsaved edits does — [CLOSE_UNSAVED_ASK] (the default, also
         *  when unset), [CLOSE_UNSAVED_SAVE] or [CLOSE_UNSAVED_DISCARD]. It is the Editor settings page's
         *  `closeUnsaved` choice (`BuiltInSettingsPages.CLOSE_UNSAVED_KEY`), and the dialog's "Don't ask again"
         *  writes it. */
        const val CLOSE_UNSAVED_PREF = "settings.editor.closeUnsaved"
        const val CLOSE_UNSAVED_ASK = "ask"
        const val CLOSE_UNSAVED_SAVE = "save"
        const val CLOSE_UNSAVED_DISCARD = "discard"

        /** App preference, suffixed with a project's root path: its [selectedRunTask] as `id\tlabel\tgroup`. */
        const val SELECTED_RUN_TASK_PREF_PREFIX = "run.selected."

        /** App preference: "true" once the first-build notification-permission prompt has been shown (see
         *  `BuildNotificationGate`), so later builds don't re-prompt. Re-request from Settings → Build Runtime. */
        const val NOTIF_BUILD_PROMPT_RESOLVED_PREF = "notif.buildPromptResolved"

        /** App preference: the last-open LEFT sidebar panel id ([LeftPanelId] or a plugin tool-window id), so
         *  the activity rail reopens to the same panel next launch. */
        const val LEFT_PANEL_PREF = "sidebar.leftPanel"

        /** App preference: "false" once the user hides the right tool-window stripe on the wide layout. */
        const val RIGHT_STRIPE_PREF = "settings.appearance.rightToolWindowBar"
        private const val LEGACY_RIGHT_STRIPE_PREF = "sidebar.rightStripe"

        /** [activeToolWindow]'s id for the bottom build console. */
        const val CONSOLE_TOOL_WINDOW = "console"
        private const val RECENT_LIMIT = 50
        private const val CLOSED_TAB_LIMIT = 30

        /** App preferences: the docked left / right pane widths in dp, as last dragged. */
        const val LEFT_PANE_WIDTH_PREF = "sidebar.leftWidth"
        const val RIGHT_PANE_WIDTH_PREF = "sidebar.rightWidth"
        const val DEFAULT_LEFT_PANE_WIDTH = 280f
        const val DEFAULT_RIGHT_PANE_WIDTH = 380f

        /** App preference: the bottom pane's height in dp, as last dragged. */
        const val BOTTOM_PANE_HEIGHT_PREF = "sidebar.bottomHeight"
        const val DEFAULT_BOTTOM_PANE_HEIGHT = 300f

        /** App preference: the tool windows moved off their natural side, as `id=Side` pairs. */
        const val TOOL_WINDOW_SIDES_PREF = "sidebar.toolWindowSides"
    }
}

/** The side of the editor a tool window docks on. Left and Right follow the tool window stripes, so they are
 *  the start and end sides and swap in a right-to-left layout. */
enum class ToolWindowSide { Left, Right, Bottom }

/** The ids of the tool windows that are not sidebar panels: the console windows, which start at the bottom. */
object ToolWindowIds {
    const val BUILD = "build"
    const val RUN = "run"
    const val LOGS = "logs"
    val BOTTOM: Set<String> = setOf(BUILD, RUN, LOGS)
}

/** A run the user is trying to start while a build/program is already running (see [IdeUiState.requestRun]). */
class PendingRun(val action: () -> Unit)

/** Tabs the user is closing while they hold unsaved edits (see [IdeUiState.unsavedClose]). */
class PendingClose(val files: List<OpenFile>)

/**
 * Whether [after] is [before] with one identifier replaced by another at some of its occurrences, and nothing
 * else changed: what a rename applied over a tab's unsaved edits leaves on disk.
 */
internal fun isIdentifierRenameOf(before: String, after: String): Boolean {
    if (before == after) return false
    val a = IDENTIFIER_RUNS.findAll(before).map { it.value }.toList()
    val b = IDENTIFIER_RUNS.findAll(after).map { it.value }.toList()
    if (a.size != b.size) return false
    var pair: Pair<String, String>? = null
    for (i in a.indices) {
        if (a[i] == b[i]) continue
        val p = a[i] to b[i]
        if (!IDENTIFIER.matches(p.first) || !IDENTIFIER.matches(p.second)) return false
        if (pair == null) pair = p else if (pair != p) return false
    }
    return pair != null
}

/** Identifier runs and single other characters: the tokens [isIdentifierRenameOf] compares. */
private val IDENTIFIER_RUNS = Regex("""[\p{L}_][\p{L}\p{N}_]*|[\s\S]""")
private val IDENTIFIER = Regex("""[\p{L}_][\p{L}\p{N}_]*""")
