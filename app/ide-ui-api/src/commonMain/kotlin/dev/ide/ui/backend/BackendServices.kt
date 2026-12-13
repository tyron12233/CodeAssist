package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The concern-segmented services that make up [IdeBackend]. Each groups one area of the UI/engine boundary
 * and owns its own observable [StateFlow]s. The UI reaches them through the aggregator, e.g.
 * `backend.editor.complete(...)`, `backend.build.runBuild()`. Method defaults preserve the historical
 * "unsupported" behaviour so a partial backend (or a test fake) only overrides what it implements.
 */

// ---------------------------------------------------------------------------
// Files / VFS
// ---------------------------------------------------------------------------

/** The workspace file tree and file/directory operations. */
interface FileService {
    /** The workspace as a tree, shaped by [mode] (curated project view or the raw filesystem). */
    fun fileTree(mode: TreeViewMode = TreeViewMode.Project): TreeNode

    /**
     * The tree-node ids the user last left expanded for [mode], persisted per project, or null if none has
     * been persisted yet (the caller then applies the default expansion). Ids are the stable, path-based
     * [TreeNode.id]s from [fileTree], so they survive restarts and refreshes.
     */
    fun expandedTreeState(mode: TreeViewMode = TreeViewMode.Project): List<String>? = null

    /** Persist the expanded tree-node [ids] for [mode] (per project) so [fileTree] reopens the same way. */
    fun saveExpandedTreeState(mode: TreeViewMode, ids: List<String>) {}

    /** Read a file's current on-disk text. */
    fun readFile(path: String): String

    /** Name of the module owning [path], or null if outside the project. */
    fun moduleNameForFile(path: String): String?

    /** Create `[dirPath]/[fileName]` with [content]; returns the new path or null. Bumps [fileSystemEpoch]. */
    fun createFile(dirPath: String, fileName: String, content: String): String? = null

    /** Like [createFile] but writes raw [bytes] (for binary imports). */
    fun createFileBytes(dirPath: String, fileName: String, bytes: ByteArray): String? = null

    /** Create a file under [dirPath] where [name] may include nested folders; content scaffolded by extension. */
    fun createFileSmart(dirPath: String, name: String): String? = null

    /** Create a typed source file [name] under [dirPath] from [template]; package resolved from the location. */
    fun createSourceFile(dirPath: String, name: String, template: UiNewFileTemplate): String? = null

    /** Create `[parentPath]/[name]` (intermediate dirs included). Bumps [fileSystemEpoch]. */
    fun createDirectory(parentPath: String, name: String): String? = null

    /** Delete a file or directory/package (recursively). Bumps [fileSystemEpoch]. */
    fun deletePath(path: String): Boolean = false

    /** Immediate children of [dirPath] for the move/copy directory browser. */
    fun listDirectory(dirPath: String): List<UiDirEntry> = emptyList()

    /** Rename a file/dir in place to [newName] (for a Java public type, renames the type + references). */
    suspend fun renamePath(path: String, newName: String): UiRenameResult =
        UiRenameResult(false, "Rename is not supported by this backend")

    /** Move a file/dir into [destDir]; returns the new path or null. Bumps [fileSystemEpoch]. */
    fun movePath(path: String, destDir: String): String? = null

    /** Copy a file/dir into [destDir]; returns the new path or null. Bumps [fileSystemEpoch]. */
    fun copyPath(path: String, destDir: String): String? = null

    /**
     * The [paths] whose names are already taken in [destDir], so the UI can ask what to do before
     * [transferPaths]. A move into the folder an item is already in is no conflict (it is skipped); a copy there
     * is (it lands next to itself).
     */
    fun conflictsIn(kind: UiTransferKind, paths: List<String>, destDir: String): List<String> {
        val existing = listDirectory(destDir).map { it.path }.toSet()
        val names = existing.map(::pathLeafName).toSet()
        return paths.filter { p ->
            pathLeafName(p) in names && !(kind == UiTransferKind.Move && p in existing)
        }
    }

    /**
     * Move or copy every item into [destDir] in one call: one reindex, one import sweep for the moved sources,
     * and one undo step for the lot. Each item's [UiTransferItem.onConflict] says what happens when its name is
     * taken. Bumps [fileSystemEpoch] once when anything changed.
     *
     * The default goes item by item through [movePath]/[copyPath]: Replace deletes the existing item for good,
     * and Keep both is not available.
     */
    fun transferPaths(kind: UiTransferKind, items: List<UiTransferItem>, destDir: String): UiTransferResult {
        val done = LinkedHashMap<String, String>()
        val skipped = ArrayList<String>()
        val failed = LinkedHashMap<String, String>()
        for (item in items) {
            val existing = listDirectory(destDir).firstOrNull { it.name == pathLeafName(item.path) }
            if (existing != null && existing.path == item.path && kind == UiTransferKind.Move) {
                skipped += item.path; continue
            }
            if (existing != null) when (item.onConflict) {
                UiConflictChoice.Skip -> { skipped += item.path; continue }
                UiConflictChoice.KeepBoth -> { failed[item.path] = "Keep both is not supported here."; continue }
                UiConflictChoice.Replace -> if (existing.path == item.path || !deletePath(existing.path)) {
                    failed[item.path] = "Could not replace '${existing.name}'."; continue
                }
            }
            val landed = if (kind == UiTransferKind.Move) movePath(item.path, destDir) else copyPath(item.path, destDir)
            if (landed != null) done[item.path] = landed else failed[item.path] = "Could not transfer it."
        }
        return UiTransferResult(done, skipped, failed)
    }

    /**
     * Delete every path, recoverably where the backend can (the result's undo token restores them). Bumps
     * [fileSystemEpoch] once. The default deletes each one for good through [deletePath].
     */
    fun deletePaths(paths: List<String>): UiDeleteResult {
        val deleted = ArrayList<String>()
        val failed = LinkedHashMap<String, String>()
        for (p in paths) if (deletePath(p)) deleted += p else failed[p] = "Could not delete it."
        return UiDeleteResult(deleted, failed)
    }

    /** True when [deletePaths] keeps what it deletes in a trash, so [undoFileOperation] can bring it back. */
    val supportsUndo: Boolean get() = false

    /** Reverse the [transferPaths] or [deletePaths] call that returned [token]. A token undoes once. */
    fun undoFileOperation(token: String): UiUndoResult = UiUndoResult(false, "Undo is not supported here.")

    /** Bumps whenever a file is created/imported/removed, so the UI re-reads [fileTree]. */
    val fileSystemEpoch: StateFlow<Int> get() = MutableStateFlow(0)
}

// ---------------------------------------------------------------------------
// Editor language services
// ---------------------------------------------------------------------------

/** Editor-time language services for the active buffer: completion, analysis, hints, navigation, rename. */
interface EditorService {
    /** Register/refresh the live editor buffer so cross-file analysis sees in-progress edits. */
    fun updateDocument(path: String, text: String)

    /** The buffer for [path] was just (re)loaded from disk: [text] is what the file holds, with no unsaved edit,
     *  so a build's flush of unsaved buffers must leave the file alone. */
    fun documentLoaded(path: String, text: String) = updateDocument(path, text)

    /** Persist the buffer [text] for [path] to disk (and keep it as the live buffer). */
    fun saveFile(path: String, text: String)

    /**
     * Bumped when the engine was asked to analyze the open files again (a plugin's findings depend on state
     * that changed outside any file: `dev.ide.analysis.Reanalysis`). The editor answers each change with one
     * pass over its tabs. Conflating, so a burst of requests is one pass. A backend with no such requests
     * never bumps it.
     */
    val reanalysisRequests: StateFlow<Int> get() = MutableStateFlow(0)

    // --- Editor-session lifecycle notifications (fire-and-forget; default no-op like completionAccepted) -----
    // Pure notifications the UI pushes so the engine can publish editor-lifecycle events on the message bus for
    // plugins; nothing is awaited. A backend that doesn't care (test fakes, previews) inherits the no-op default.

    /** The user opened [path] in a new editor tab (not fired when re-focusing an already-open tab). */
    fun onFileOpened(path: String) {}

    /** The user closed [path]'s editor tab. */
    fun onFileClosed(path: String) {}

    /** The focused editor changed; [path] is null when the last tab closed (nothing focused). */
    fun onActiveEditorChanged(path: String?) {}

    /** The selection/caret in [path] settled at `[start, end)` (a bare caret has `start == end`). The UI
     *  debounces this, so it fires on settle rather than on every keystroke. */
    fun onSelectionChanged(path: String, start: Int, end: Int) {}

    /** Enclosing declarations at [offset] in [text] (type/method names, outer→inner) for the breadcrumb. */
    suspend fun breadcrumbAt(path: String, text: String, offset: Int): List<String> = emptyList()

    /** The file's declarations in document order (with nesting depth) for the structure/outline view and
     *  sticky scroll headers. Empty when the backend can't enumerate declarations for [path]. */
    suspend fun fileStructure(path: String, text: String): List<UiFileSymbol> = emptyList()

    /** Code completion for the live buffer [text] at [offset]. */
    suspend fun complete(path: String, text: String, offset: Int): UiCompletionResult

    /** Notify that the user ACCEPTED a completion item — feeds the backend's acceptance-frequency
     *  ranking (frequently picked items float up on later completions). Fire-and-forget; default no-op. */
    suspend fun completionAccepted(path: String, label: String) {}

    /** Diagnostics for the live buffer [text]. May throw [AnalysisPreempted] when completion took priority. */
    suspend fun analyze(path: String, text: String): List<UiDiagnostic>

    /**
     * Paths whose diagnostics changed outside a per-file [analyze] call: the project-wide sweep that runs
     * after a settled pass reports findings for files it did not start from. The editor re-runs [analyze]
     * for an open file named here to pick them up. Empty on a backend with no project-wide analysis.
     */
    val diagnosticsInvalidated: kotlinx.coroutines.flow.Flow<Set<String>>
        get() = kotlinx.coroutines.flow.emptyFlow()

    /**
     * Edits something outside the editor asked to make, by absolute path: a language server's
     * `workspace/applyEdit` sent on its own. The editor applies each batch like a multi-file quick fix (an open
     * file through its tab, so the edit is undoable). Empty on a backend with no such source.
     */
    val externalEdits: kotlinx.coroutines.flow.Flow<Map<String, List<UiTextEdit>>>
        get() = kotlinx.coroutines.flow.emptyFlow()

    /** Inlay hints for `[startOffset, endOffset)`. May throw [AnalysisPreempted]. */
    suspend fun hintsAt(path: String, text: String, startOffset: Int, endOffset: Int): List<UiInlayHint> = emptyList()

    /** Parameter-info / signature help for the call surrounding [offset], or null. */
    suspend fun signatureHelp(path: String, text: String, offset: Int): UiSignatureHelp? = null

    /** The saved versions of [path] kept in local history, newest first. */
    suspend fun localHistory(path: String): List<UiHistoryVersion> = emptyList()

    /** The text of [path]'s local-history version [id], or null when it is gone. */
    suspend fun localHistoryText(path: String, id: Long): String? = null

    /** Type-aware semantic-highlight tokens. May throw [AnalysisPreempted]. */
    suspend fun semanticTokens(path: String, text: String): List<UiSemanticToken> = emptyList()

    /**
     * The names in [path]'s buffer that refer to the symbol under [offset], resolved (so a same-named symbol
     * elsewhere in the file is left out), for the highlight-usages-at-caret tint. Null when the backend has no
     * resolved answer here, and the editor falls back to its textual whole-word scan.
     */
    suspend fun usageHighlights(path: String, text: String, offset: Int): List<UiUsageHighlight>? = null

    /** Foldable regions for the live buffer. May throw [AnalysisPreempted]. */
    suspend fun codeFolds(path: String, text: String): List<UiFoldRegion> = emptyList()

    /**
     * What the plugin tier marks on this file: tinted ranges, gutter glyphs and inlays, collected from the
     * `platform.editorDecoration` providers.
     *
     * Empty is the overwhelmingly common answer (most files have no decorating plugin), so this is cheap to
     * call on every pass run. Unlike the language passes it does not throw [AnalysisPreempted]: a provider
     * that was preempted contributes nothing rather than asking the daemon to retry the whole pass, because
     * a plugin's marks are not worth a second trip through the engine worker.
     */
    suspend fun decorations(path: String, text: String): UiEditorDecorations = UiEditorDecorations.EMPTY

    /** Code actions at the selection `[selStart, selEnd)`: analysis quick-fixes and intentions merged with
     *  the plugin actions placed on [UiActionPlaces.EDITOR] (those carry a [UiAction.actionId]). */
    suspend fun actionsAt(path: String, text: String, selStart: Int, selEnd: Int): List<UiAction> = emptyList()

    /**
     * What the caret is on at [offset] in [path]'s live buffer: the flat snapshot an editor action is
     * resolved against. Null when the file has no language backend or is not parseable.
     *
     * The UI needs this to build a [UiActionContext] for the editor places, since it has no parse tree of
     * its own. Cheap (syntax-only), but it is a backend round-trip, so fetch it when a surface that needs
     * it opens rather than on every caret move.
     */
    suspend fun caretContext(path: String, text: String, offset: Int): UiCaretContext? = null

    /**
     * Compute the edits for the code action [actionId] from [actionsAt] over the same buffer + selection.
     *
     * Returns the focal buffer's edits and any it makes to other files separately, because the two are
     * applied by different paths; see [UiActionEdits].
     */
    suspend fun applyAction(
        path: String, text: String, selStart: Int, selEnd: Int, actionId: Int,
    ): UiActionEdits = UiActionEdits()

    /** Reformat the whole buffer to the active code style. Empty if unsupported / already formatted. */
    suspend fun formatDocument(path: String, text: String): List<UiTextEdit> = emptyList()

    /** Reformat only the text overlapping the selection `[selStart, selEnd)`. */
    suspend fun formatRange(path: String, text: String, selStart: Int, selEnd: Int): List<UiTextEdit> = emptyList()

    /** Reorder + de-duplicate + wildcard-collapse + drop-unused the file's imports ("Optimize Imports").
     *  Empty if unsupported / already optimal. */
    suspend fun optimizeImports(path: String, text: String): List<UiTextEdit> = emptyList()

    /** Go-to-definition for the symbol/reference at [offset], or null. */
    suspend fun definitionAt(path: String, text: String, offset: Int): UiDefinition? = null

    /** Go-to targets for the symbol at [offset] ([kind]: declaration / implementation / type / super / usages /
     *  related). 0 → nothing found; 1 → navigate; >1 → the caller shows a picker. Kotlin source, and Android
     *  resources / XML. */
    suspend fun navigationTargets(path: String, text: String, offset: Int, kind: UiNavKind): List<UiNavTarget> = emptyList()

    /** The navigation actions APPLICABLE at [offset] (each with its resolved targets) — so the Go-to menu shows
     *  only usable actions. Empty when nothing applies. Kotlin source, and Android resources / XML. */
    suspend fun navigationOptions(path: String, text: String, offset: Int): List<UiNavOption> = emptyList()

    /** The read-only content for a `library://<fqn>` target: attached source, else a decompiled view (full-body
     *  Java, or a Kotlin declaration stub). [forceJava] runs the Java decompiler on any class ("Decompile to
     *  Java"). Resolved against [contextPath]'s module classpath. Null when the class isn't found. */
    suspend fun libraryContent(contextPath: String, fqn: String, forceJava: Boolean = false): UiLibraryContent? = null

    /** Gutter inheritor ("implementations") markers for [text] — one per inheritable type with direct subtypes.
     *  Empty for languages/files without the subtype relation indexed. */
    suspend fun inheritorMarkers(path: String, text: String): List<UiInheritorMarker> = emptyList()

    /** Resolve an inheritor [fqn] (from an [inheritorMarkers] target) to its source location for
     *  go-to-implementation, relative to [contextPath]'s module. Null when it's classpath-only (no source). */
    suspend fun implementationLocationOf(contextPath: String, fqn: String): UiDefinition? = null

    /** Quick documentation (signature + doc comment) for the symbol at [offset], or null. */
    suspend fun quickDocAt(path: String, text: String, offset: Int): UiQuickDoc? = null

    /** Gutter previews of the colors and drawables the buffer's resource references resolve to, at most one per
     *  line. Empty for files without Android resources. */
    suspend fun resourceSwatches(path: String, text: String): List<UiResourceSwatch> = emptyList()

    /** Expand the selection `[selStart, selEnd)` to the smallest enclosing structural node — one step of a walk
     *  UP the tolerant DOM (word → expression → statement → block → method → class …). Returns that node's
     *  range, or null when nothing larger encloses the selection (or the backend can't parse [path]). Because it
     *  re-derives from the passed selection, repeated calls climb the tree one level at a time. Drives the
     *  editor's "expand selection" gesture (multi-click / triple-tap). */
    suspend fun expandSelection(path: String, text: String, selStart: Int, selEnd: Int): UiTextRange? = null

    /** The renameable symbol under the caret at [offset], or null. */
    suspend fun prepareRename(path: String, text: String, offset: Int): UiRenameTarget? = null

    /** Rename the symbol under [offset] to [newName] project-wide. Bumps [FileService.fileSystemEpoch]. */
    suspend fun rename(path: String, text: String, offset: Int, newName: String): UiRenameResult =
        UiRenameResult(false, "Rename is not supported by this backend")
}

// ---------------------------------------------------------------------------
// Block-based editing (projectional editor)
// ---------------------------------------------------------------------------

/** The projectional (block) editor projection + edit compilation. */
interface BlockService {
    /**
     * Whether the block editor is available at all — false when the `blocks` plugin is disabled (no block
     * mapping is registered). The shell reads this once to decide whether to offer the Blocks view-mode
     * segment; when false the toggle omits it and a persisted `blocks` tab restores as plain text. Defaults to
     * false so a backend that wires no block editor never shows the toggle.
     */
    fun blocksEnabled(): Boolean = false

    /**
     * Whether [path] is in a language the block editor can show. The Blocks segment is offered per file on
     * this, so a file with no block form (a layout, a manifest) does not lead to an empty view.
     */
    fun blocksSupport(path: String): Boolean = blocksEnabled()

    /** Project the live buffer [text] of [path] into a block tree, or null when unsupported. */
    suspend fun projectBlocks(path: String, text: String): UiBlockNode? = null

    /** Compile a block edit against [path]'s current buffer [text] into surgical text edits. */
    suspend fun applyBlockEdit(path: String, text: String, edit: UiBlockEdit): List<UiTextEdit> = emptyList()

    /**
     * The block view's scratch stacks for [path]: blocks left loose on the canvas, kept beside the file
     * rather than in it, in the editor's own serialized form. Null when there are none or nothing is stored.
     */
    suspend fun loadScratchStacks(path: String): String? = null

    /** Persist [path]'s scratch stacks ([data] from the block view); null or blank removes them. */
    suspend fun saveScratchStacks(path: String, data: String?) {}
}

// ---------------------------------------------------------------------------
// Preview (drawables / colors / images / Compose)
// ---------------------------------------------------------------------------

/** Resource + Compose preview rendering for the Preview view. */
interface PreviewService {
    /** Live state of the real-view layout-render pipeline, for the floating status chip — non-null while a
     *  render is in progress (e.g. "Merging resources", "Linking resources", "Dexing", "Rendering"), null when
     *  idle/done. Drives a small spinner + label like the build/index status indicators. */
    val previewProgress: StateFlow<PreviewProgress?> get() = MutableStateFlow(null)

    /** A render-ready model of the drawable XML in [path] (live buffer [text]), or null. */
    suspend fun drawablePreview(path: String, text: String): UiDrawable? = null

    /** The `<color>` swatches of a `res/values` color file. */
    suspend fun colorResources(path: String, text: String): List<UiColorEntry> = emptyList()

    /** Raw bytes of an image resource at [path] for bitmap preview; null if unreadable. */
    suspend fun resourceImageBytes(path: String): ByteArray? = null

    /** The `@Preview @Composable` functions in [path]'s live buffer [text]. */
    suspend fun composePreviews(path: String, text: String): List<UiComposePreview> = emptyList()

    /** Run the `@Preview` composable [functionName] through the on-device interpreter. */
    suspend fun runComposePreview(path: String, text: String, functionName: String): UiPreviewResult =
        UiPreviewResult(ok = false, message = "Compose preview is not available")

    /** Whether [path]'s module can resolve library composables yet (the workspace index has finished building).
     *  The preview pane gates rendering on this: interpreting a preview while the index is still building resolves
     *  library calls (e.g. material3's `lightColorScheme`) to zero candidates and would latch a permanent
     *  "unresolved call" failure that never self-heals. Defaults to true so stub/non-indexing backends render
     *  immediately (unchanged behavior). */
    suspend fun composePreviewReady(path: String): Boolean = true

    /** Whether [text] differs from the last lowered buffer of a `@Preview` in [path] only inside one literal
     *  (a number, string, char or boolean). Such an edit is applied to the rendered preview directly, so the
     *  pane renders it at once instead of waiting out its typing debounce. False when unsure. */
    suspend fun isLiveLiteralEdit(path: String, text: String): Boolean = false
}

/** A stage of the real-view layout-render pipeline, shown in the floating status chip. [stage] is a short
 *  human label (e.g. "Linking resources", "Rendering"); a non-null value means that stage is in progress. */
data class PreviewProgress(val stage: String)

// ---------------------------------------------------------------------------
// Indexing & search
// ---------------------------------------------------------------------------

/** The workspace index status + symbol/member/text search. */
interface SearchService {
    /** Live indexing status, for the status chip + console detail. */
    val indexStatus: StateFlow<IndexUiStatus>

    /** Go-to-symbol over project declarations (navigable: filePath + offset). */
    suspend fun searchSymbols(query: String, limit: Int = 50): List<SymbolHit>

    /** Member search across the classpath (informational; owner in [SymbolHit.detail]). */
    suspend fun searchMembers(query: String, limit: Int = 50): List<SymbolHit>

    /** Full-text find-in-files across the workspace's source/resource files. */
    suspend fun findInFiles(query: String, options: UiSearchOptions = UiSearchOptions(), limit: Int = 200): List<UiTextMatch> = emptyList()

    /** Re-invalidate and rebuild the workspace indexes from scratch (the "Re-index" action). */
    fun reindex() {}
}

// ---------------------------------------------------------------------------
// Build / run / console / sandbox
// ---------------------------------------------------------------------------

/** Build & run: the build console state, run tasks, interactive console I/O, and the run-sandbox prompts. */
interface BuildService {
    /** Live build/run state for the console pane. */
    val buildState: StateFlow<BuildState>

    /** The tasks the Run picker can launch. */
    fun runTasks(): List<RunTaskOption> = emptyList()

    /** Launch the task with [id] (from [runTasks]); streams into [buildState]. */
    fun runTask(id: String) {}

    /** Run the default task (the plain Run button). */
    /**
     * Whether this host can build and run at all. False hides every run affordance.
     *
     * Defaults to true, because a build is what an IDE does and every host that implements [runBuild]
     * would otherwise have to remember to say so. A host that cannot build says so by overriding --
     * [dev.ide.ui.StubBackend] does, and the iOS host inherits it. Mirrors `VcsService.supported()`.
     *
     * It exists because the alternative is worse than a missing feature: the Run button called [runBuild]
     * unconditionally, and a host whose implementation is empty answered by doing nothing at all, with no
     * error and no explanation.
     */
    fun supported(): Boolean = true

    fun runBuild()

    /** Cancel an in-progress build/run. */
    fun stopBuild()

    /** Live program I/O + lifecycle for an interactive console run, or null when none has started. */
    val runConsole: StateFlow<RunConsoleUi?> get() = MutableStateFlow(null)

    /** Feed one line of standard input to the running program. */
    fun sendRunInput(text: String) {}

    /** Signal end-of-input (EOF / Ctrl-D) to the running program's stdin. */
    fun closeRunInput() {}

    /** Forward a pointer event into a windowed program's UI; [x] and [y] are in the frame's pixel space and
     *  [action] is a `RunPointer` constant. No-op for a console run, which has no window. */
    fun sendRunPointer(action: Int, x: Float, y: Float) {}

    /** Forward a key event into a windowed program's UI. No-op for a console run. */
    fun sendRunKey(action: Int, keyCode: Int, keyChar: Char) {}

    /** Forward a scroll into a windowed program's UI; [notches] is positive when the content should move
     *  down. No-op for a console run. */
    fun sendRunScroll(x: Float, y: Float, notches: Int) {}

    /** Tell a windowed program the pixel size its window is drawn at, so it paints at that size rather than
     *  being scaled to fit. No-op for a console run. */
    fun setRunSurfaceSize(widthPx: Int, heightPx: Int) {}

    /** The pending permission a running program is asking for (the run sandbox), or null. */
    val permissionRequest: StateFlow<UiPermissionRequest?> get() = MutableStateFlow(null)

    /** Answer the pending [permissionRequest] [id] with [decision]. */
    fun answerPermission(id: Int, decision: UiPermissionDecision) {}

    /** Live logcat-style logs forwarded by the running (debug) app, for the "Logcat" console tab. Empty off
     *  device / when app-log forwarding is unavailable. */
    val appLog: StateFlow<AppLogUi> get() = MutableStateFlow(AppLogUi())

    /** Clear the app-log buffer shown in the Logcat tab. */
    fun clearAppLog() {}

    /** Selectable build-variant names for [moduleName] (e.g. `freeDebug`), empty for a non-Android module. */
    fun listVariants(moduleName: String): List<String> = emptyList()

    /** The active build variant for [moduleName] — what the editor analyzes against and Run/assemble targets. */
    fun activeVariant(moduleName: String): String? = null

    /** Select [variant] as [moduleName]'s active variant (re-analyzes the editor + re-indexes). */
    fun setActiveVariant(moduleName: String, variant: String) {}
}

// ---------------------------------------------------------------------------
// Dependencies (Maven + local libraries + repositories)
// ---------------------------------------------------------------------------

/** A library a file uses that its module has not added ([DependencyService.missingLibraries]). */
data class UiMissingLibrary(
    /** `group:name`. */
    val coordinate: String,
    /** A display name, e.g. "Gson". */
    val label: String,
)

/** Dependency management: declared/resolved graph, add/remove, local libraries, repositories. */
interface DependencyService {
    /** Live resolution progress (a spinner/message while downloading + walking transitives). */
    val depsState: StateFlow<DepsResolveState> get() = MutableStateFlow(DepsResolveState())

    /** Kick off resolving a newly-created project's template dependencies in the background. */
    fun startPendingDependencyResolution() {}

    /** Re-attempt resolving every declared dependency (e.g. after the network comes back). */
    suspend fun retryDependencyResolution() {}

    /** Modules that can declare dependencies. */
    fun dependencyModules(): List<UiDepModule> = emptyList()

    /** The full dependency picture for [moduleName] (declared + resolved graph, conflicts, cycles). */
    suspend fun moduleDependencies(moduleName: String): UiModuleDeps? = null

    /** Search repositories for [query]; hits flagged compatible with [moduleName]. */
    suspend fun searchArtifacts(query: String, moduleName: String): List<UiArtifactHit> = emptyList()

    /**
     * [searchArtifacts], and whether the repository indexes could be read at all.
     *
     * An index that cannot be reached returns no hits, and so does a query that matches nothing. The picker
     * has to tell them apart: reporting "no results" for a search host that never answered tells the user
     * their artifact does not exist, which is not something the app found out.
     */
    suspend fun artifactSearch(query: String, moduleName: String): UiArtifactSearch =
        UiArtifactSearch(searchArtifacts(query, moduleName))

    /** Resolve and add [coordinate] to [moduleName] at [scope], bundling its transitive closure.
     *  [variant] scopes the declaration to a build variant (e.g. `debug` → `debugImplementation`); null = shared. */
    suspend fun addDependency(moduleName: String, coordinate: String, scope: String, exclusions: List<String> = emptyList(), variant: String? = null): UiAddResult =
        UiAddResult(false, "Dependency management not supported by this backend")

    /** Import a Maven BOM as a platform of [moduleName] (Gradle `platform(...)`); [variant] scopes it to a build variant. */
    suspend fun addPlatform(moduleName: String, coordinate: String, variant: String? = null): UiAddResult =
        UiAddResult(false, "Dependency management not supported by this backend")

    /** One-click Firebase setup (BoM + [artifacts]). */
    suspend fun addFirebase(moduleName: String, artifacts: List<String> = listOf("firebase-analytics")): UiAddResult =
        UiAddResult(false, "Dependency management not supported by this backend")

    /** One-click Google Play Services: add each fully-qualified [coordinates] entry. */
    suspend fun addGooglePlayServices(moduleName: String, coordinates: List<String>): UiAddResult =
        UiAddResult(false, "Dependency management not supported by this backend")

    /** Remove the declared dependency or platform [coordinate] from [moduleName]. */
    fun removeDependency(moduleName: String, coordinate: String): Boolean = false

    /** Replace the transitive exclusions on a declared library [coordinate], then re-resolve. */
    suspend fun setDependencyExclusions(moduleName: String, coordinate: String, exclusions: List<String>): UiAddResult =
        UiAddResult(false, "Dependency management not supported by this backend")

    /** Published versions of the declared library [coordinate]'s artifact, newest-first (the version picker). */
    suspend fun availableVersions(moduleName: String, coordinate: String): List<String> = emptyList()

    /**
     * The libraries the open file [path] (live buffer [text]) uses but its module has not added: imports that do
     * not resolve, classes typed by name, layout tags naming a library view. Read off the file's current
     * diagnostics, so ask again when they change. Empty when nothing is missing.
     */
    suspend fun missingLibraries(path: String, text: String): List<UiMissingLibrary> = emptyList()

    /** Add every library [missingLibraries] lists for [path], each at the newest version its module can build with. */
    suspend fun addMissingLibraries(path: String, text: String): UiAddResult =
        UiAddResult(false, "Dependency management not supported by this backend")

    /**
     * How the last library add started from an editor fix ended, so the editor can say when it failed; null
     * when there is nothing to report. [clearMissingLibraryOutcome] once shown.
     */
    val missingLibraryOutcome: StateFlow<UiAddResult?> get() = MutableStateFlow(null)

    fun clearMissingLibraryOutcome() {}

    /** Ticks when an online lookup learns which library an import comes from: a reason to ask [missingLibraries] again. */
    val missingLibraryLookups: StateFlow<Int> get() = MutableStateFlow(0)

    /** Versions of the library [group]:[name] currently downloaded to the shared cache, each with its size
     *  on disk (newest-first) — the Dependencies editor's downloaded-versions cleanup list. */
    suspend fun cachedVersions(group: String, name: String): List<UiCachedVersion> = emptyList()

    /** Delete the cached [version] of [group]:[name] from the shared download store to reclaim disk; a later
     *  build re-downloads it if needed. Returns true when the version was present. */
    suspend fun deleteCachedVersion(group: String, name: String, version: String): Boolean = false

    /** Update a declared library [coordinate] — change its version/scope/exclusions in one re-resolve. */
    suspend fun updateDependency(moduleName: String, coordinate: String, version: String, scope: String, exclusions: List<String>): UiAddResult =
        UiAddResult(false, "Dependency management not supported by this backend")

    /** Other modules [moduleName] may depend on (no self/cycle/duplicate). */
    fun moduleDependencyTargets(moduleName: String): List<String> = emptyList()

    /** Add a module-on-module dependency from [moduleName] onto [targetModule] at [scope]; [variant] scopes it. */
    suspend fun addModuleDependency(moduleName: String, targetModule: String, scope: String, variant: String? = null): UiAddResult =
        UiAddResult(false, "Dependency management not supported by this backend")

    /** The directory a picked local library should be copied into, or null. */
    fun localLibraryDropDir(moduleName: String): String? = null

    /** Existing `.jar`/`.aar` files under the project that [moduleName] could depend on. */
    fun localLibraryCandidates(moduleName: String): List<String> = emptyList()

    /** Attach the local library at [path] to [moduleName] at [scope]. */
    suspend fun addLocalLibrary(moduleName: String, path: String, scope: String): UiAddResult =
        UiAddResult(false, "Dependency management not supported by this backend")

    /** The Maven repositories libraries resolve from. */
    fun repositories(): List<UiRepository> = emptyList()

    /** Add a custom Maven repository. */
    fun addRepository(name: String, url: String): Boolean = false

    /** Remove the user-added repository at [url]. */
    fun removeRepository(url: String): Boolean = false
}

// ---------------------------------------------------------------------------
// Modules (config + management + source roots)
// ---------------------------------------------------------------------------

/** Module configuration + management: source sets/roots, language level, facets, add/remove modules. */
interface ModuleService {
    /** Source-set names declared on [moduleName]. */
    fun moduleSourceSets(moduleName: String): List<String> = emptyList()

    /** Add a typed source root named [dirName] to [sourceSetName] of [moduleName]. */
    fun addSourceRoot(moduleName: String, sourceSetName: String, dirName: String, role: UiSourceRootRole): String? = null

    /** Unmark the content root at [rootPath] from [sourceSetName] of [moduleName] (model-only). */
    fun removeSourceRoot(moduleName: String, sourceSetName: String, rootPath: String): Boolean = false

    /** Create an empty source set [name] on [moduleName]. */
    fun addSourceSet(moduleName: String, name: String): Boolean = false

    /** Make [sourceSetName] of [moduleName] hold main code or tests. True when the model changed. */
    fun setSourceSetScope(moduleName: String, sourceSetName: String, scope: UiSourceSetScope): Boolean = false

    /** Modules whose configuration can be edited. */
    fun configurableModules(): List<UiModuleRef> = emptyList()

    /** The editable configuration of [moduleName] (type, language level, source sets, facet panels). */
    suspend fun getModuleConfig(moduleName: String): UiModuleConfig? = null

    /** Persist [edit] to [moduleName] (language level + facet values) through a model transaction. */
    suspend fun updateModuleConfig(moduleName: String, edit: UiModuleConfigEdit): UiConfigResult =
        UiConfigResult(false, "Module configuration not supported by this backend")

    /** The Android `buildFeatures` toggles for [moduleName], or null when it is not an Android module. */
    suspend fun getBuildFeatures(moduleName: String): UiBuildFeatures? = null

    /** What the rename-package-and-app-name refactor starts from for [moduleName], or null where this backend
     *  can't run it. */
    suspend fun appIdentity(moduleName: String): UiAppIdentity? = null

    /** The files [request] would change, without changing anything. */
    suspend fun previewAppRename(request: UiAppRenameRequest): UiAppRenamePreview =
        UiAppRenamePreview(error = "Renaming is not supported by this backend")

    /** Rename the package and/or app name across the workspace as [request] says (see [previewAppRename]). */
    suspend fun applyAppRename(request: UiAppRenameRequest): UiAppRenameResult =
        UiAppRenameResult(false, "Renaming is not supported by this backend")

    /**
     * Turn an Android build feature ([feature] = `viewBinding`/`compose`) on or off for [moduleName].
     * Enabling a feature also adds the dependencies it needs (the ViewBinding/Compose runtime), like AGP.
     */
    suspend fun setBuildFeature(moduleName: String, feature: String, enabled: Boolean): UiConfigResult =
        UiConfigResult(false, "Build features not supported by this backend")

    /**
     * Whether the module owning the source file [path] has Kotlin set up: kotlin-stdlib on its classpath. True
     * when [path] is in no module, or the backend can't tell, so a host never prompts for what it can't do.
     */
    suspend fun isKotlinConfigured(path: String): Boolean = true

    /** Set Kotlin up for the module owning the source file [path]: add kotlin-stdlib to its dependencies. */
    suspend fun configureKotlin(path: String): UiConfigResult =
        UiConfigResult(false, "Configuring Kotlin is not supported by this backend")

    /** The Kotlin compiler plugins available to [moduleName] (Compose, Serialization, Parcelize) with their
     *  enable-state, or null when it is not an Android module. */
    suspend fun getCompilerPlugins(moduleName: String): UiCompilerPlugins? = null

    /**
     * Turn a Kotlin compiler plugin ([pluginId] = the plugin's `pluginId`) on or off for [moduleName]. Enabling
     * persists the enable-state and adds the plugin's runtime dependency, which is what activates it at build
     * time (the plugin auto-applies once its runtime is on the classpath) and in the editor.
     */
    suspend fun setCompilerPlugin(moduleName: String, pluginId: String, enabled: Boolean): UiConfigResult =
        UiConfigResult(false, "Compiler plugins not supported by this backend")

    /** The Android packaging options (Java-resource + native-lib merge rules) for [moduleName], or null when
     *  it is not an Android module. */
    suspend fun getPackagingOptions(moduleName: String): UiPackagingOptions? = null

    /** Persist the Android packaging merge rules and the [noCompress] suffixes for [moduleName] (empty lists
     *  clear the block). */
    suspend fun updatePackagingOptions(
        moduleName: String, resources: UiPackagingRules, jniLibs: UiPackagingRules, noCompress: List<String>,
    ): UiConfigResult = UiConfigResult(false, "Packaging options not supported by this backend")

    /**
     * Toolchain problems that will break the build, across EVERY module of the open project (a bundled KSP
     * processor whose generated code needs a newer runtime than the module declares). Drives the editor banner.
     *
     * Project-wide, not per file: the problem belongs to a module's configuration, so it is knowable the moment
     * the project opens and should not wait for someone to open a file from the offending module (typically a
     * `di/` module nobody edits). Empty for a healthy project, so the banner costs nothing when there is nothing
     * to say. The probe short-circuits on modules that declare none of the bundled processors.
     */
    suspend fun toolchainWarnings(): List<UiToolchainWarning> = emptyList()

    /** Apply [warningId]'s fix on [moduleName]: set the declared runtime to the version the IDE bundles. */
    suspend fun fixToolchainWarning(moduleName: String, warningId: String): UiConfigResult =
        UiConfigResult(false, "Toolchain warnings not supported by this backend")

    /**
     * Record that the user accepts [warningId] on [moduleName]: source generation stops refusing to run and the
     * problem is reported once per build instead. Persisted on the module, and NOT a fix (the compile is still
     * expected to fail on the generated code).
     */
    suspend fun acceptToolchainWarning(moduleName: String, warningId: String): UiConfigResult =
        UiConfigResult(false, "Toolchain warnings not supported by this backend")

    /** For an Android module, the referenced-but-missing module-relative keep-rule files. */
    suspend fun missingProguardFiles(moduleName: String): List<UiMissingProguardFile> = emptyList()

    /** Create the referenced-but-missing keep-rule file [entry] for [moduleName]. */
    suspend fun createProguardFile(moduleName: String, entry: String): String? = null

    /** The module types a new module can be created as. */
    fun availableModuleTypes(): List<UiModuleTypeOption> = emptyList()

    /**
     * Create a new module [name] of [typeId] with [languageLevel] and [facetValues], in the directory
     * [parentDir]`/`[name] under the project root ([name] alone when [parentDir] is blank).
     */
    suspend fun createModule(
        name: String,
        typeId: String,
        languageLevel: String?,
        facetValues: Map<String, Map<String, Any?>>,
        parentDir: String = "",
    ): UiConfigResult =
        UiConfigResult(false, "Module management not supported by this backend")

    /** Remove the module [name] from the project model (its files are left on disk). */
    fun removeModule(name: String): Boolean = false

    /**
     * Turn on one of the [UiModuleConfig.addableFeatures] for [moduleName] (Compose resources, a Kotlin
     * `BuildConfig`, Kotlin Multiplatform): the facet with sensible defaults, its source roots, and the
     * dependencies it needs.
     */
    suspend fun addModuleFeature(moduleName: String, featureId: String): UiConfigResult =
        UiConfigResult(false, "Adding features is not supported by this backend")
}

// ---------------------------------------------------------------------------
// Signing keystores
// ---------------------------------------------------------------------------

/**
 * Signing-keystore management: the global registry (create/import/validate/delete) plus per-module
 * assignment of a keystore to a build type. Keystores + their passwords live in the app-home registry, never
 * in a project; a build type stores only the keystore's id.
 */
interface SigningService {
    /** Every registered keystore, with a best-effort certificate summary. */
    suspend fun keystores(): List<UiKeystore> = emptyList()

    /** Generate a new keystore (keypair + self-signed cert) and register it. */
    suspend fun createKeystore(spec: UiKeystoreSpec): UiKeystoreResult = UiKeystoreResult(false, "Not supported by this backend")

    /** Import the keystore at [filePath] after verifying [storePass]; register it under [name]. */
    suspend fun importKeystore(filePath: String, name: String, storePass: String, keyAlias: String, keyPass: String): UiKeystoreResult =
        UiKeystoreResult(false, "Not supported by this backend")

    /** Open [filePath] with [storePass] and report its aliases + certs, or the error. */
    suspend fun validateKeystore(filePath: String, storePass: String): UiKeystoreValidation =
        UiKeystoreValidation(false, emptyList(), emptyList(), "Not supported by this backend")

    /** Remove keystore [id] from the registry (and delete its file). */
    fun deleteKeystore(id: String): Boolean = false

    /** The names of modules that produce a signed APK (android-app) — the modules whose signing is meaningful. */
    fun signableModules(): List<String> = emptyList()

    /** Per-build-type signing assignments for [moduleName] + the assignable keystores. Null ⇒ not Android. */
    suspend fun signingAssignments(moduleName: String): UiSigningAssignments? = null

    /** Assign [keystoreId] (null ⇒ the default debug keystore) to sign [moduleName]'s [buildType]. */
    suspend fun assignSigning(moduleName: String, buildType: String, keystoreId: String?): UiConfigResult =
        UiConfigResult(false, "Not supported by this backend")
}

// ---------------------------------------------------------------------------
// Projects (the picker + create/open + session)
// ---------------------------------------------------------------------------

/** Project management: the picker, create/open/delete, templates, storage roots, open-tab session. */
interface ProjectService {
    /** Every project the host knows about (for the picker). */
    fun projects(): List<ProjectInfo> = emptyList()

    /**
     * The launcher icon for the Android project rooted at [rootPath] — raster bytes or a render-ready
     * drawable (see [UiProjectIcon]) — or null when the project is not Android or has no resolvable icon.
     * Resolved off the main thread so the picker stays responsive; the UI renders/decodes it per card.
     */
    suspend fun projectIcon(rootPath: String): UiProjectIcon? = null

    /**
     * Whether the Android project at [rootPath] still launches with the new-project template's robot icon,
     * which the store rejects. False when it is not Android, has its own icon, or cannot be read.
     */
    suspend fun projectUsesTemplateIcon(rootPath: String): Boolean = false

    /** The on-disk directory that holds every project, or null. */
    fun projectsRootPath(): String? = null

    /** The whole app storage root (projects + SDK + caches + sibling data). Defaults to [projectsRootPath]. */
    fun storageRootPath(): String? = projectsRootPath()

    /**
     * Whether an earlier version of the app left data on this device. The notices about older projects are
     * for someone who has some; on a fresh install they describe a problem the reader does not have. True
     * when the host cannot tell.
     */
    fun hasLegacyData(): Boolean = true

    /** The templates the Create-Project gallery offers. */
    fun projectTemplates(): List<UiProjectTemplate> = emptyList()

    /** Create a new project from [templateId] with [args]; becomes active (bumps [projectEpoch]). */
    suspend fun createProject(templateId: String, args: Map<String, String>): UiProjectResult =
        UiProjectResult(false, "Project creation not supported by this backend")

    /** Open the existing project rooted at [rootPath]; becomes active (bumps [projectEpoch]). */
    suspend fun openProject(rootPath: String): Boolean = false

    /**
     * The plugins the project at [rootPath] needs that are not working for it on this device, read before it is
     * opened (so the picker can offer them first) or for the open project (its editor notice). Nothing missing,
     * or a host that cannot tell, is [UiProjectPluginCheck.ok].
     */
    suspend fun projectPluginCheck(rootPath: String): UiProjectPluginCheck = UiProjectPluginCheck()

    /** Close the open project and open it again, so it takes up a plugin that arrived since it was opened. */
    suspend fun reopenProject(): Boolean = false

    /** Permanently delete the project rooted at [rootPath] from disk. */
    suspend fun deleteProject(rootPath: String): Boolean = false

    /** Whether [renameProject] is implemented here; the picker hides Rename where it is not. */
    val projectRenameSupported: Boolean get() = false

    /** Give the project rooted at [rootPath] the display name [name]. Its directory, id, modules and settings
     *  stay as they are. False when the name is blank or the model could not be written. */
    suspend fun renameProject(rootPath: String, name: String): Boolean = false

    /** Bumps whenever the active project changes (create/open). The UI keys per-project state on this. */
    val projectEpoch: StateFlow<Int> get() = MutableStateFlow(0)

    /** Back up the user's projects into a single `.zip`, returning its path, or null. */
    suspend fun backupProjects(): String? = null

    /**
     * A breakdown of what's using disk under the app storage root — total plus per-category sizes and
     * per-project sizes — for the Storage screen's usage graph. Walks the managed storage, so it suspends
     * off the main thread. Null when the backend has no project manager.
     */
    suspend fun storageReport(): UiStorageReport? = null

    /**
     * Delete the regenerable storage the category [id] owns (see [UiStorageCategory.id]) — caches, or the
     * app-owned SDK/toolchain dirs. A no-op returning false for a read-only category (project source, other
     * files) or an unknown id; never removes source, config, or keystores. Suspends off the main thread.
     */
    suspend fun clearStorageCategory(id: String): Boolean = false

    /** The editor tabs open the last time the active project was used. */
    fun openTabs(): UiOpenTabs = UiOpenTabs()

    /** Whether a tab session was ever persisted for the active project (the open-tabs file exists) — true even
     *  when it recorded ZERO tabs. Lets the UI tell a genuine first open (auto-open a default file) from a
     *  project the user deliberately left with no tabs open (respect the empty editor on return). */
    fun hasSavedSession(): Boolean = false

    /** Persist the open editor tabs for the active project. */
    fun saveOpenTabs(tabs: UiOpenTabs) {}

    /**
     * Compatibility details for the currently-open project, or null when it is a native project (one whose
     * model the IDE owns). Drives the editor's compatibility-mode notice, see [UiCompatibilityInfo].
     */
    fun compatibilityInfo(): UiCompatibilityInfo? = null

    /**
     * Details for the currently-open project when it was adopted from a folder nothing recognized, or null
     * for any project the IDE or an importer authored. Drives the editor's "opened for editing only" notice,
     * see [UiUnrecognizedProject].
     */
    fun unrecognizedProjectInfo(): UiUnrecognizedProject? = null

    /**
     * Re-read the open project's build files into the model (modules, dependencies, Android config), then
     * re-resolve dependencies and re-index. Slow (parses plus network resolution), so it suspends off the main
     * thread. No-op returning `ok = false` for a project whose model the IDE itself owns.
     */
    suspend fun syncProject(): UiSyncResult = UiSyncResult(false, "This project has no build files to sync from.")

    /**
     * Import the open project's Kotlin Multiplatform modules for [target] (`"android"` or `"jvm"`, see
     * [UiCompatibilityInfo.kmpTarget]) and re-sync, re-resolving and re-indexing like [syncProject]. The
     * choice is kept with the project. No-op returning `ok = false` when the project has no such choice.
     */
    suspend fun setKmpTarget(target: String): UiSyncResult =
        UiSyncResult(false, "This project has no multiplatform target to choose.")

    /**
     * Convert the open Gradle compatibility-mode project to a native CodeAssist project: the leftover Gradle
     * build files are MOVED to a backup folder and the compatibility marker is dropped, so `module.toml`
     * becomes the sole source of truth (Re-sync no longer applies). The model is unchanged — no re-resolve or
     * re-index needed. No-op returning `ok = false` when the project isn't a compatibility-mode import.
     */
    suspend fun convertToNative(): UiConvertResult = UiConvertResult(false, "Not a Gradle project")

    /** Undo a [convertToNative]: restore the backed-up Gradle build files and re-enter compatibility mode. */
    suspend fun revertToGradle(): UiConvertResult = UiConvertResult(false, "Nothing to revert")

    /**
     * What kind of project, if any, the folder at [path] holds — so the picker can ask the questions that
     * actually apply to it. A CodeAssist workspace is adopted as-is and has no compatibility/convert choice
     * to make; only a foreign build system does.
     */
    suspend fun inspectProjectFolder(path: String): UiProjectFolderKind = UiProjectFolderKind.UNKNOWN

    /**
     * Import the project at [sourceRootPath] into a new workspace under the projects root and open it (bumps
     * [projectEpoch]). A CodeAssist workspace is copied verbatim; a foreign build system (Gradle today) is
     * read statically and opened in compatibility mode. Returns a failure result when the folder is neither,
     * or when no project manager is available.
     */
    suspend fun importExternalProject(sourceRootPath: String): UiProjectResult =
        UiProjectResult(false, "Project import not supported by this backend")

    /**
     * Unpack the `.zip` at [archivePath] for import and list the projects in it, shallowest first (a download
     * wraps its project in a folder; a samples repository holds several). Each one's path then goes to
     * [importExternalProject] like a picked folder. Null when the file is not a zip.
     */
    suspend fun extractProjectArchive(archivePath: String): UiProjectArchive? = null

    /** Drop what [extractProjectArchive] unpacked, when its import is abandoned. */
    suspend fun discardProjectArchive() {}

    /**
     * Export the project at [rootPath] to a shareable `.caproj` package and return its path (under the app's
     * exports dir), or null when packaging failed. The UI then hands the path to [FileActions.share] /
     * [FileActions.exportFile]. Runs off the main thread.
     */
    suspend fun exportProject(rootPath: String, options: UiExportOptions): String? = null

    /**
     * Export the project at [rootPath] as a Gradle project (sources plus generated build scripts, zipped
     * under the app exports dir) so it can be opened in Android Studio or built with `gradle`. Best effort:
     * the scripts are derived from the project model, and whatever has no Gradle equivalent comes back in
     * [UiGradleExport.notes]. Null when the export failed. Runs off the main thread.
     */
    suspend fun exportGradleProject(rootPath: String): UiGradleExport? = null

    /**
     * What the export screen can offer for the project at [rootPath]: its modules (with the share of the
     * package each accounts for) and what bundling the resolved dependencies would cost. Walks the project
     * tree, so it suspends. Null when [rootPath] holds no readable project.
     */
    suspend fun exportPlan(rootPath: String): UiExportPlan? = null

    /**
     * Read the `.caproj` at [archivePath] for the import preview (manifest, contents, icon) without
     * extracting it. Returns null when the file isn't a readable package.
     */
    suspend fun previewImportPackage(archivePath: String): UiImportPreview? = null

    /**
     * Import the `.caproj` at [archivePath] into a new workspace and open it (bumps [projectEpoch]). A
     * non-blank [projectName] overrides the name in the package, for both the project and the directory it
     * lands in. Returns a failure result when the package is invalid or its format is unsupported.
     */
    suspend fun importPackage(archivePath: String, projectName: String? = null): UiProjectResult =
        UiProjectResult(false, "Project import not supported by this backend")

    /** Where [importPackage] would put a project imported under [projectName], so the import preview can show
     *  the destination before committing. Checks the projects directory for name collisions, so it suspends.
     *  Null when this backend has no projects directory. */
    suspend fun importDestination(projectName: String): String? = null

    /** Raw bytes of the image at [path], for previewing a file the user picked outside any project (the
     *  export screen's screenshots). Null when it isn't a readable image of a sane size. */
    suspend fun imageBytes(path: String): ByteArray? = null
}

/** Why a plugin a project needs is not working for it. */
enum class UiProjectPluginState {
    /** Not on this device: it has to be downloaded. */
    NOT_INSTALLED,

    /** On this device, turned off. */
    TURNED_OFF,

    /** Installed, and not allowed to run yet. */
    NEEDS_PERMISSION,

    /** On this device and allowed, but it did not load. */
    FAILED,

    /** Running, but it arrived after the open project was opened: opening the project again takes it up. */
    NOT_LOADED,
}

/** A plugin a project needs: [name] as it was when the project last had it. */
data class UiProjectPlugin(val id: String, val name: String, val state: UiProjectPluginState)

/**
 * What a project needs from this device's plugins and does not get: the plugins it was last opened with that are
 * missing ([plugins]), or, for a project with no such record, the module types nothing here provides
 * ([unknownModuleTypes]).
 */
data class UiProjectPluginCheck(
    val plugins: List<UiProjectPlugin> = emptyList(),
    val unknownModuleTypes: List<String> = emptyList(),
) {
    val ok: Boolean get() = plugins.isEmpty() && unknownModuleTypes.isEmpty()
}

/**
 * The Storage screen's usage report: a total plus per-category and per-project sizes, all in bytes so the
 * UI can draw proportional segments and format the numbers itself. Titles/descriptions are NOT carried here
 * — the UI resolves them (and each category's color) from [UiStorageCategory.id], keeping user-facing text
 * in the localized resource bundle. [openProjectRootPath] is the currently-open project (so the screen can
 * refuse to delete it), or null when none is open.
 */
data class UiStorageReport(
    val storageRootPath: String,
    val totalBytes: Long,
    val categories: List<UiStorageCategory>,
    val projects: List<UiStorageProject>,
    val openProjectRootPath: String?,
)

/**
 * One slice of storage. [id] is a stable key (e.g. `"dependencies"`, `"sdk"`, `"projects"`) the UI maps to a
 * title, description, and color. [clearable] shows a Clear action; [destructive] means it needs a
 * confirmation first (the SDK/toolchain). Read-only categories (project source, other files) have both false.
 */
data class UiStorageCategory(
    val id: String,
    val bytes: Long,
    val colorId: String,
    val clearable: Boolean,
    val destructive: Boolean,
)

/** One managed project in the Storage screen's delete list. [bytes] is the full size freed by deleting it. */
data class UiStorageProject(
    val name: String,
    val rootPath: String,
    val bytes: Long,
    val isAndroid: Boolean,
)

// ---------------------------------------------------------------------------
// Projects Store (the featured/searchable catalog of templates + sample projects)
// ---------------------------------------------------------------------------

/**
 * The Projects Store: a featured, searchable catalog of starter templates and sample projects, browsed from
 * the home screen's Store tab. Today a host serves the bundled project templates through this seam; the same
 * contract is what a remote (submission-backed) catalog later implements, so the UI never changes. A backend
 * that wires no store inherits [StoreService.Unsupported] (the store tab then shows an unavailable state).
 */
/**
 * How many results a search asks for at a time.
 *
 * Large enough that the first page fills a phone screen and most searches never ask for a second, small
 * enough that scrolling pays for what it reads. The backend caps the request at 100 whatever is sent.
 */
const val STORE_SEARCH_PAGE: Int = 30

interface StoreService {
    /** Whether a catalog source is configured. False ⇒ the Store tab renders an unavailable placeholder. */
    fun storeAvailable(): Boolean = false

    /** The store landing payload: featured carousel + filter categories + section shelves. */
    suspend fun catalog(): UiStoreCatalog = UiStoreCatalog()

    /** The first page of [searchPage], for a caller that wants one answer and not a scroll. */
    suspend fun search(query: String, category: String? = null): List<UiStoreItem> =
        searchPage(query, category).items

    /**
     * One page of the store's search, blank [query] meaning "everything".
     *
     * A blank query is the store's browse-all route, not a special case: the backend orders an unranked
     * search by quality, so scrolling an empty query is how a reader reaches a project no shelf happens to
     * carry. Which is why this pages at all. The curated feed is bounded by design, and before this the
     * catalogue behind it had no route in the app that could reach past the shelves.
     *
     * [offset] counts within the remote result set. Bundled templates, which have no offset of their own,
     * ride on the first page only.
     */
    suspend fun searchPage(
        query: String,
        category: String? = null,
        offset: Int = 0,
        limit: Int = STORE_SEARCH_PAGE,
    ): UiStoreSearchPage = UiStoreSearchPage()

    /**
     * The categories a search may filter by, as the store defines them.
     *
     * The store's own list when there is one, so a tile filters on the slug the backend stores rather than
     * on the title a reader sees; the bundled catalog's own categories otherwise.
     */
    suspend fun searchCategories(): List<UiStoreCategory> = emptyList()

    /**
     * Install the store item [id] into the workspace. A [UiStoreItemKind.Template] item is created through the
     * normal template flow (the UI passes the configure-form [args]); a sample/community item downloads its
     * ready-made project. A successful create/install bumps [ProjectService.projectEpoch].
     */
    suspend fun install(id: String, args: Map<String, String> = emptyMap()): UiStoreInstallResult =
        UiStoreInstallResult(false, "Explore is not available in this build")

    /**
     * The server-driven Explore feed: the mode, the store's state, and the ordered sections.
     *
     * Null means no feed is available at all (no remote store configured, and nothing cached), which is
     * different from an empty store — the caller falls back to [catalog]'s bundled shelves rather than
     * rendering the zero-data screen, because "we cannot reach the store" and "nobody has published
     * anything" are opposite claims.
     *
     * [seedItemId] is the locally most-recently-installed item, supplied by the caller because under the
     * anonymous personalization model only the device knows its own install history.
     *
     * The app's build number is NOT a parameter: it belongs to the backend's store source, which knows
     * the installation it is part of. The UI has no way to know it and should not have to pass it.
     *
     * The answer is memoized for a short while, because the Store tab is a tab: leaving it and coming back
     * is a composition away and used to be a full request every time. [refresh] is what a deliberate
     * reload passes to go past that.
     */
    suspend fun feed(seedItemId: String? = null, refresh: Boolean = false): UiStoreFeed? = null

    /**
     * Home's server-driven announcements for a UI showing [localeTag] (`en`, `pt-BR`), highest priority
     * first, with their text resolved for that language and the expired ones already left out. Dismissals are
     * the UI's to apply (see [UiAnnouncement.dismissKey]).
     *
     * With [allowNetwork] false this answers from what is kept on disk and never makes a request, so Home can
     * draw it on its first frame. With it true the backend asks the server, but only when the kept answer is
     * older than a few hours or was asked for a different language or sign-in state; otherwise it is the
     * same answer. Empty when nothing is live, nothing is kept, or this build has no store.
     */
    suspend fun homeAnnouncements(localeTag: String, allowNetwork: Boolean = false): List<UiAnnouncement> = emptyList()

    /**
     * A local file holding an announcement image, fetched once and kept: [src] is a path in the store's
     * public media bucket (served from the mirror first) or an `https` URL. Null when it cannot be had.
     */
    suspend fun announcementImage(src: String): String? = null

    /**
     * Live install progress, keyed by item id.
     *
     * Keyed rather than singular so concurrent installs each report their own progress; the UI must not
     * share one value across rows.
     */
    fun installProgress(): kotlinx.coroutines.flow.StateFlow<Map<String, UiInstallProgress>> =
        kotlinx.coroutines.flow.MutableStateFlow(emptyMap())

    /**
     * Count one install of [id].
     *
     * Called by the engine **after** an install actually succeeds, never by the UI on a button press —
     * counting on intent rather than completion inflates the very numbers the charts rank on. [install]
     * already does it, so no UI code should need this; it also blocks briefly on the network, so a caller
     * would have to be off the main thread.
     */
    fun recordInstall(id: String) {}

    // ---- accounts (publishing only; browsing and installing never need one) ----

    /**
     * Which providers this build can sign in with, as their wire names ("github").
     *
     * Empty means sign-in is unavailable and the UI must not offer it: a provider needs an OAuth app
     * registered on the backend, and a button that cannot succeed is worse than no button.
     */
    fun authProviders(): List<String> = emptyList()

    /**
     * Ask the backend which providers to offer, and return the result.
     *
     * [authProviders] answers from cache so it can be read during composition; this is the call that
     * refreshes it. A provider turned on server-side therefore appears the next time a sign-in surface
     * opens, with no app release — which is how a provider awaiting external approval ships disabled.
     */
    suspend fun refreshAuthProviders(): List<String> = authProviders()

    /** The live sign-in state. Safe to collect during composition. */
    fun authState(): kotlinx.coroutines.flow.StateFlow<UiStoreAuthState> =
        kotlinx.coroutines.flow.MutableStateFlow(UiStoreAuthState())

    /**
     * Start a sign-in and return the URL the caller must open in a browser, or null if it cannot start.
     *
     * The engine does not open the browser itself: on Android that is a custom tab owned by the activity,
     * and on desktop it is the system handler, neither of which the engine can reach.
     */
    fun beginSignIn(provider: String): String? = null

    /**
     * Finish a sign-in from the redirect the provider sent back to the app.
     *
     * Called by the host that receives the deep link, not by a screen. Returns immediately and reports
     * through [authState], because the token exchange is a network call and the redirect can arrive while
     * no store screen is on top, or before the UI exists at all.
     */
    fun completeSignIn(redirect: String) {}

    fun signOut() {}

    /**
     * Make the saved account [userId] (one of [UiStoreAuthState.saved]) the one in use, without the browser. Null
     * on success, else a message to show; the account that was in use stays in use then. While it runs,
     * [authState] reports no account, so every screen showing the old account's data reloads.
     */
    suspend fun switchAccount(userId: String): String? = "Switching accounts is not available in this build"

    /**
     * Forget the saved account [userId] on this device and end its session here; its other devices stay signed
     * in. For the account in use this is [signOut].
     */
    fun removeSavedAccount(userId: String) {}

    /**
     * Stop showing a browser sign-in as under way, for a sheet closed while it waited. A redirect that arrives
     * later still completes it.
     */
    fun cancelSignIn() {}

    /** Whether this build can delete the signed-in account (the store sign-in is configured). */
    fun accountDeletionAvailable(): Boolean = false

    /**
     * Permanently delete the signed-in account and everything stored with it, then sign out. Null on success,
     * otherwise a message to show. A network call; the backend runs it off the main thread.
     */
    suspend fun deleteAccount(): String? = "Account deletion is not available in this build"

    // ---- submitting ----

    /**
     * Whether this build can publish at all. False hides every publish entry point.
     *
     * Separate from [authProviders] because they fail differently: no provider means nobody can sign in,
     * while no submission service means a signed-in user still cannot upload.
     */
    fun submissionsAvailable(): Boolean = false

    /**
     * Zip a project for submission, without uploading anything.
     *
     * Deliberately its own step: packaging is local and cheap to redo, and its result is what the submit
     * screen shows before the user commits to publishing. That is what makes "here is exactly what will be
     * uploaded, and here is what was left out" possible.
     */
    suspend fun packProject(rootPath: String): UiPackagedProject? = null

    /**
     * Why the last [packProject] of [rootPath] failed, or null if it succeeded.
     *
     * Separate from [packProject]'s null so the screen can explain an empty result. Packaging fails for
     * specific, actionable reasons ("too large", "every file was excluded") and dropping them would leave
     * the user with a blank panel.
     */
    suspend fun packFailure(rootPath: String): String? = null

    /**
     * The categories a submission may declare, as (slug, title).
     *
     * Read from the backend rather than hardcoded: the slug is what it stores, and the list is content the
     * store owns. Not taken from the Explore feed, because an empty store has no category shelf and an
     * empty store is exactly when the first submission happens.
     */
    suspend fun submitCategories(): List<Pair<String, String>> = emptyList()

    /** Upload a packaged project and create the pending submission. Requires a signed-in account. */
    suspend fun submit(draft: UiSubmissionDraft, packaged: UiPackagedProject): UiSubmitResult =
        UiSubmitResult(false, "Publishing is not available in this build")

    /** The signed-in account's own submissions, newest first. Empty when signed out. */
    suspend fun mySubmissions(): List<UiStoreSubmission> = emptyList()

    /**
     * The listings this account publishes, so a submission can be sent as a new version of one.
     *
     * Empty when signed out, when the build has no store, or when nothing has been published yet: all
     * three mean the same thing to the screen, which is that there is nothing to update.
     */
    suspend fun myPublishedItems(): List<UiPublishedItem> = emptyList()

    /**
     * The listing this project was last published as, by project root, or null.
     *
     * Recorded by [submit] and read by the publish form, so publishing a project a second time offers an
     * update to the listing it already has instead of defaulting to a second listing of the same app.
     * Getting that default wrong is expensive: the publisher retypes the whole listing, and what they get
     * for it is a duplicate that has to be refused.
     */
    suspend fun listingSlugForProject(rootPath: String): String? = null

    /** Withdraw a still-pending submission; [reason] is a [UiWithdrawReason.wire] value, or null when skipped. */
    suspend fun withdrawSubmission(itemId: String, version: String, reason: String? = null): Boolean = false

    /**
     * Delete a submission that was rejected or withdrawn, and the files it uploaded.
     *
     * Returns null when it went, or the reason it did not, which the screen shows as it was written: the
     * refusals here are "that one is still in review" and "that one is published", and both name the next
     * step. A project whose only submission this was goes with it, so the caller reloads both lists.
     */
    suspend fun deleteSubmission(itemId: String, version: String): String? =
        "Publishing is not available in this build"

    /**
     * Hide one of your live listings from the store, or show one you hid again.
     *
     * Returns null when it worked, or a sentence to show as it is (for example that a moderator took the
     * listing down, so it cannot be put back from here).
     */
    suspend fun setListingHidden(itemId: String, hidden: Boolean): String? =
        "Publishing is not available in this build"

    /**
     * Delete one of your listings for good, with every version and the files behind them.
     *
     * Returns null when it went, or a sentence to show as it is. The project on the device is untouched.
     */
    suspend fun deleteListing(itemId: String): String? =
        "Publishing is not available in this build"

    // ---- your own profile ----

    /**
     * The signed-in account's profile, created from the identity provider the first time it is asked for.
     *
     * Null when signed out, when the build has no store, or when the backend could not be reached, which
     * the screen renders as "not signed in" rather than as an error: none of the three has a profile to
     * show and only one of them is worth a message.
     */
    suspend fun myProfile(): UiMyProfile? = null

    /**
     * Save the editable fields. Returns null on success, or a message to show as it stands.
     *
     * A taken handle and a bio that is too long come back through here, because the backend is what knows
     * both, and a form that guessed at the rules would eventually disagree with it.
     */
    suspend fun saveProfile(
        handle: String,
        displayName: String,
        bio: String?,
        location: String?,
        linkUrl: String?,
    ): String? = "Editing a profile is not available in this build"

    /** Whether [handle] is free, for the edit form to answer while it is being typed. */
    suspend fun handleAvailable(handle: String): Boolean? = null

    // ---- ratings and reviews ----

    // ---- launch notification ----

    /**
     * Whether this install asked to be told when projects arrive in the store.
     *
     * Local, so the switch renders correctly offline and on first paint; the server side is a broadcast
     * topic on the device row.
     */
    fun launchNotificationEnabled(): Boolean = false

    /**
     * Turn the "tell me when projects arrive" subscription on or off.
     *
     * Returns null on success, or a message to show. It can fail for a mundane reason — no network, or push
     * never configured — and a switch that silently flips back is worse than one that says why.
     */
    suspend fun setLaunchNotification(enabled: Boolean): String? =
        "Notifications are not available in this build"

    /** Whether reviews can be read at all. False hides the tab rather than showing an empty one. */
    fun reviewsAvailable(): Boolean = false

    /**
     * The reviews panel for an item.
     *
     * Signed out still returns a page: reviews are part of the catalog, and only [UiReviewPage.mine] and
     * the per-review `votedByMe` flags need a session.
     */
    suspend fun reviews(
        itemId: String,
        sort: UiReviewSort = UiReviewSort.HELPFUL,
        limit: Int = 20,
        offset: Int = 0,
    ): UiReviewPage = UiReviewPage()

    /**
     * Leave or replace the reader's review. One per account per project, so this edits rather than adds.
     *
     * Returns null on success, or a message to show. A signed-out caller gets the sign-in message rather
     * than silence, because the UI's next move is to offer sign-in.
     */
    suspend fun rate(itemId: String, stars: Int, review: String? = null): String? =
        "Reviews are not available in this build"

    suspend fun deleteMyReview(itemId: String): Boolean = false

    /**
     * The newer version of [itemId], if this device has it installed and the store has moved past it. Null
     * when it is not installed, is current, or the store cannot be reached.
     */
    suspend fun updateFor(itemId: String): UiStoreUpdate? = null

    /**
     * [itemId]'s published versions with their release notes, newest first. Empty when the store cannot be
     * reached or the item is a bundled one with no versions, which the page answers with the live version's
     * notes alone.
     */
    suspend fun versionHistory(itemId: String): List<UiVersionNote> = emptyList()

    /** Every installed store project the store has a newer version of: Home's Updates segment. */
    suspend fun availableUpdates(): List<UiStoreUpdate> = emptyList()

    /** What the user changed in [itemId]'s installed project; null when it is not installed. */
    suspend fun localChanges(itemId: String): UiLocalChanges? = null

    /**
     * Update [itemId] to the store's current version. [asCopy] installs it as a separate project beside the
     * existing one, which is left exactly as it is; otherwise the existing project is updated in place, which
     * is refused when [localChanges] says it would overwrite the user's work.
     */
    suspend fun update(itemId: String, asCopy: Boolean): UiStoreInstallResult =
        UiStoreInstallResult(false, "Updates are not available in this build")

    /**
     * Update [itemId] in place while keeping what the user changed: their edits and the new version are
     * merged file by file. Possible when [UiLocalChanges.canMerge]; overlapping changes come back as
     * [UiStoreMergeResult.conflicts].
     */
    suspend fun mergeUpdate(itemId: String): UiStoreMergeResult =
        UiStoreMergeResult(false, "Updates are not available in this build")

    /** Whether the Translate buttons can do anything in this build. False hides them. */
    fun translationAvailable(): Boolean = false

    /**
     * A listing's summary and description in [target] (a language tag such as "es" or "pt-BR"). Keyed
     * "summary" and "description"; a field the listing does not have is absent.
     */
    suspend fun translateListing(itemId: String, target: String): UiTranslation =
        UiTranslation(error = "Translation is not available in this build")

    /**
     * The owner's own [lang] translation of listing [itemId], description included, or null when it has none
     * (or this build cannot ask). Cards already carry the title and summary; the detail screen asks for this
     * when [UiStoreItem.translations] says there is a description.
     */
    suspend fun listingTranslation(itemId: String, lang: String): UiListingText? = null

    /** One review and the publisher's reply to it in [target], keyed "review" and "reply". */
    suspend fun translateReview(itemId: String, authorId: String, target: String): UiTranslation =
        UiTranslation(error = "Translation is not available in this build")

    /** Mark a review useful, or take it back. Returns null on success or a message to show. */
    suspend fun voteReview(itemId: String, authorId: String, helpful: Boolean): String? =
        "Reviews are not available in this build"

    /**
     * Answer a review as the project's publisher. Returns null on success, or a message to show.
     *
     * Only offered when [UiReviewPage.canReply]; the backend refuses anyone else and says why.
     */
    suspend fun replyToReview(itemId: String, authorId: String, body: String): String? =
        "Reviews are not available in this build"

    suspend fun deleteReply(itemId: String, authorId: String): String? =
        "Reviews are not available in this build"

    /**
     * Flag a review for a moderator. Returns null on success, or a message to show.
     *
     * Reporting the same thing twice succeeds quietly: a reporter cannot read the queue, so telling them it
     * was already reported would only invite them to try again.
     */
    suspend fun reportReview(
        itemId: String,
        authorId: String,
        reason: UiReportReason,
        detail: String? = null,
    ): String? = "Reviews are not available in this build"

    /** Flag a publisher (a spam account, someone pretending to be someone else). Quiet when repeated. */
    suspend fun reportPublisher(
        handle: String,
        reason: UiReportReason,
        detail: String? = null,
    ): String? = "Reporting is not available in this build"

    /** Flag a whole project rather than one of its reviews. */
    suspend fun reportItem(
        itemId: String,
        reason: UiReportReason,
        detail: String? = null,
    ): String? = "Reviews are not available in this build"

    /** Hide or restore a review. Only offered when [UiReviewPage.canModerate]. */
    suspend fun setReviewHidden(itemId: String, authorId: String, hidden: Boolean): String? =
        "Reviews are not available in this build"

    // ---- likes ----

    /**
     * Like a project, or take it back. Returns null on success, or a message to show.
     *
     * The like and the saved-for-later bookmark are one thing: saving a project is the signal that you rate
     * it, so the store counts saves publicly rather than asking twice for one opinion.
     */
    suspend fun setLike(itemId: String, liked: Boolean): String? =
        "Likes are not available in this build"

    /**
     * Every project the reader has liked.
     *
     * Answers from the device first so the Saved shelf paints offline, then reconciles with the account —
     * likes made on another device belong here too.
     */
    suspend fun likedItems(): Set<String> = emptySet()

    /** Whether [itemId] is liked, from the local list. Safe to read during composition. */
    fun isLiked(itemId: String): Boolean = false

    /**
     * A remote screenshot as a local file path, downloading and caching it on first use.
     *
     * The galleries decode files rather than URLs, so this is what turns a published screenshot into
     * something they can render. Null when it could not be fetched, and the gallery shows what it has.
     */
    suspend fun screenshotFile(storagePath: String): String? = null

    /**
     * An avatar as a local file path, downloading and caching it on first use.
     *
     * Separate from [screenshotFile] because an avatar is not in the store's own bucket: it is the URL the
     * identity provider serves, carried on the publisher row. Null when it could not be fetched, and the
     * caller draws initials instead.
     */
    suspend fun avatarFile(url: String): String? = null

    // ---- publisher profiles ----

    /** A publisher's page, or null when there is no such publisher. */
    suspend fun publisherProfile(handle: String): UiPublisherProfile? = null

    /** Follow or unfollow a publisher. Returns null on success, or a message to show. */
    suspend fun setFollowing(handle: String, following: Boolean): String? =
        "Following is not available in this build"

    // ---- moderation ----

    /**
     * Whether this build has a moderation transport. False hides every moderation surface outright.
     *
     * Separate from [isModerator] because they fail differently: a build with no moderation service can
     * never show the screen, while one that has it shows it only to the accounts allowed to use it.
     */
    fun moderationAvailable(): Boolean = false

    /**
     * Whether the signed-in account moderates the store. Safe to read during composition.
     *
     * Answers from what the profile read already learned, so it costs nothing; false while signed out,
     * for a build with no store, and for every account that is not a moderator. It decides what to DRAW —
     * the backend re-checks every moderator call against `store_admins` regardless of what this says.
     */
    fun isModerator(): Boolean = false

    /** What is waiting for a decision, and the last few decisions. */
    suspend fun reviewQueue(): UiModerationQueue =
        UiModerationQueue(error = "Moderation is not available in this build")

    /**
     * Approve a submission and publish it.
     *
     * Returns null on success, or the reason it did not go, which is shown as it was written: "was already
     * approved" is what a second moderator sees, and it is the useful thing to say.
     *
     * [clearIconIfMissing] answers the one question the engine cannot: a version that ships no app icon
     * usually means the publisher took theirs off, but a client too old to upload one, or an icon a
     * moderator set by hand, would be lost without anyone deciding that. The screen asks.
     */
    suspend fun approveSubmission(
        versionId: String,
        note: String? = null,
        clearIconIfMissing: Boolean = false,
    ): String? = "Moderation is not available in this build"

    /**
     * Refuse a submission, with the reason its publisher is sent.
     *
     * The note is required. It is the whole of what a rejection tells the person who receives it, and the
     * backend refuses one without it too.
     */
    suspend fun rejectSubmission(versionId: String, note: String): String? =
        "Moderation is not available in this build"

    /** Open reports, oldest first. */
    suspend fun openReports(): List<UiReportedContent> = emptyList()

    /**
     * Close a report. [actioned] when something was done about it.
     *
     * Separate from hiding the review it flagged: a moderator may hide one and still want the flag in the
     * queue while they decide about the account behind it.
     */
    suspend fun resolveReport(reportId: String, actioned: Boolean): String? =
        "Moderation is not available in this build"

    /**
     * A moderator's view of project [slug]: its listing state, whether it is an Editor's Choice, its publisher,
     * the versions it can be rolled back to and its open reports. Null for anyone who is not a moderator, or
     * when it could not be read.
     */
    suspend fun moderatedItem(slug: String): UiModeratedItem? = null

    /** Put project [slug] in Editor's Choice, or take it out. Null when it went, else why not. */
    suspend fun setEditorsChoice(slug: String, on: Boolean): String? = "Moderation is not available in this build"

    /**
     * Archive project [slug]: off Explore, search and shelves, while its page, its link and the copies people
     * installed stay. [reason] is sent to its publisher and is required. With [archived] false, an archived,
     * held or removed project goes back in the listings.
     */
    suspend fun archiveItem(slug: String, archived: Boolean, reason: String?): String? =
        "Moderation is not available in this build"

    /** Remove project [slug] from the store at once; it is deleted for good after 30 days unless restored. */
    suspend fun removeItem(slug: String, reason: String): String? = "Moderation is not available in this build"

    /** Serve project [slug]'s earlier approved version [versionCode] from now on, telling its publisher [reason]. */
    suspend fun rollbackItem(slug: String, versionCode: Int, reason: String): String? =
        "Moderation is not available in this build"

    /** Ban or unban publisher [handle]: a banned publisher's projects leave the store. */
    suspend fun setPublisherBanned(handle: String, banned: Boolean): String? = "Moderation is not available in this build"

    /** Give or take the verified tick of publisher [handle]. */
    suspend fun setPublisherVerified(handle: String, verified: Boolean): String? =
        "Moderation is not available in this build"

    /**
     * A file from a submission under review, as a local path, or null.
     *
     * The twin of [screenshotFile] for content that is NOT public yet: a pending submission's screenshots
     * live in the private bucket and need the moderator's session, so the anonymous media cache cannot
     * reach them.
     */
    suspend fun submissionImageFile(storagePath: String): String? = null

    /** Whether [checkOutSubmission] works on this host. False hides the moderator's Download button. */
    fun canCheckOutSubmissions(): Boolean = false

    /**
     * Download a PENDING submission and unpack it into the workspace as `review-{slug}-{version}`, so a
     * moderator can open and read the project before deciding.
     *
     * Verified against its recorded sha256 and unpacked through the same extractor an install uses (which
     * drops executables and build output). It is never built or run from here: opening it and building are
     * separate steps the moderator takes. It does not count an install.
     */
    suspend fun checkOutSubmission(versionId: String): UiSubmissionCheckout =
        UiSubmissionCheckout(message = "Moderation is not available in this build")

    companion object {
        /** A store that advertises nothing — the default for backends that wire no catalog. */
        val Unsupported: StoreService = object : StoreService {}
    }
}

// ---------------------------------------------------------------------------
// Learn (interactive lesson tracks + auto-checked exercises)
// ---------------------------------------------------------------------------

/**
 * The interactive Learn experience: lesson tracks (Kotlin Basics, Java Basics, …), step-by-step content, and
 * exercises the app compiles + runs + auto-checks. Content is bundled today; the same contract is what a
 * remote (submission-backed) lesson catalog later implements, so the UI never changes. Progress is persisted
 * locally through this seam. A backend that wires no content inherits [LearnService.Unsupported] (the Learn
 * tab then shows only its jumping-off links).
 *
 * Exercise answers are checked here, on the backend ([check]) — they never cross to the UI. Quiz correctness
 * travels in the DTO ([UiLessonStep.Quiz.correctIndex]) and is graded client-side.
 */
interface LearnService {
    /** Whether a lesson catalog is configured. False ⇒ the Learn tab shows only its link cards. */
    fun learnAvailable(): Boolean = false

    /** The Learn landing payload: the ordered tracks with their lesson summaries. */
    suspend fun catalog(): UiLearnCatalog = UiLearnCatalog()

    /** The fully-loaded lesson [id] (its ordered steps), or null if unknown. */
    suspend fun lesson(id: String): UiLesson? = null

    /**
     * Ask the server for a newer lesson catalog than the one being served. True when one arrived, so the
     * caller should read [catalog] again; false when already current, offline, or not configured. Cheap to
     * call: the request names the version already held and the answer is empty when nothing changed.
     */
    suspend fun refreshCatalog(): Boolean = false

    /**
     * Open the real project lesson [lessonId]'s exercises are done in, as the active project, creating it
     * the first time. One workspace per exercise language, hidden from the project list. False when the
     * lesson has no exercises or the workspace could not be opened (the caller stays in the lesson player).
     */
    suspend fun openWorkspace(lessonId: String): Boolean = false

    /**
     * Put step [stepId]'s file in place in the open workspace and return its path for the editor to open.
     * The step's starter code is written when the step is new to the workspace; re-entering it keeps the
     * learner's edits. [content] replaces the file regardless (Copy solution). Null when the workspace for
     * that step is not the active project.
     */
    suspend fun prepareStep(lessonId: String, stepId: String, content: String? = null): String? = null

    /**
     * Code completion for an interactive exercise's editor: completes [code] at [offset] against the hidden
     * scratch project for [language] (`"kotlin"` | `"java"`), so a lesson buffer gets real member/keyword/
     * stdlib suggestions. Empty when no scratch engine is available.
     */
    suspend fun complete(language: String, code: String, offset: Int): UiCompletionResult =
        UiCompletionResult(emptyList(), offset, offset)

    /** Live diagnostics (errors/warnings) for an interactive exercise's [code], analyzed against the scratch
     *  project for [language] (`"kotlin"` | `"java"`). Empty when unavailable. */
    suspend fun analyze(language: String, code: String): List<UiDiagnostic> = emptyList()

    /** Inlay hints (inferred `val`/lambda types, parameter names, chained-call types) for an interactive
     *  exercise's [code] in `[startOffset, endOffset)`, computed against the scratch project for [language]
     *  (`"kotlin"` | `"java"`) — the same intelligence the project editor shows. Empty when unavailable. */
    suspend fun hints(language: String, code: String, startOffset: Int, endOffset: Int): List<UiInlayHint> = emptyList()

    /** Foldable regions for an interactive exercise's [code], computed against the scratch project for
     *  [language] — the same code-folding the project editor shows. Empty when unavailable. */
    suspend fun folds(language: String, code: String): List<UiFoldRegion> = emptyList()

    /**
     * Prepare the scratch project for [language] so a lesson's editor has real intelligence from the first
     * keystroke: create it (if needed) and wait until its index is built (bounded by a timeout). Returns true
     * once ready. Call before showing an interactive step.
     */
    suspend fun prepare(language: String): Boolean = true

    /** Whether the scratch project for [language] is still building its index (completion/diagnostics are
     *  limited until it finishes) — drives the lesson editor's "Indexing…" indicator + a re-analyze when done. */
    suspend fun indexing(language: String): Boolean = false

    /**
     * Compile + run the learner's [code] for the interactive step [stepId] of lesson [lessonId] and check it
     * against the exercise's expected result. Cold on the first call (compiler warm-up), fast afterwards.
     */
    suspend fun check(lessonId: String, stepId: String, code: String): UiExerciseResult =
        UiExerciseResult(passed = false, compiled = false, message = "Learning exercises are not available in this build")

    /** The locally-persisted progress (completed step ids per lesson). */
    fun progress(): UiLearnProgress = UiLearnProgress()

    /** Mark step [stepId] of lesson [lessonId] complete and record it as the resume point. */
    fun markStepComplete(lessonId: String, stepId: String) {}

    /** Record the learner's current place (for Resume) without marking it complete. */
    fun recordVisit(lessonId: String, stepIndex: Int) {}

    /** Where "Resume" on the Learn banner should go, or null if nothing has been started. */
    fun resume(): UiResumePoint? = null

    /**
     * Sync progress with the signed-in account: upload what this device did, merge in what was done
     * elsewhere. True when the device's progress changed, so the caller should re-read [progress].
     * A no-op returning false when signed out or offline.
     */
    suspend fun syncProgress(): Boolean = false

    /** The learner's account side (streak, badges), or null when this build has no accounts at all. */
    fun account(): UiLearnAccount? = null

    /** The Learn side of the public profile at [handle], or null when there is nothing to show. */
    suspend fun publicProfile(handle: String): UiLearnPublicProfile? = null

    // ---- community: lesson discussions and shared solutions ----

    /** Whether discussions and shared solutions are available in this build. */
    fun communityAvailable(): Boolean = false

    /** Questions asked about lesson [lessonId] (optionally one exercise [stepId]), newest activity first.
     *  Null when they could not be loaded (offline, not configured). */
    suspend fun threads(lessonId: String, stepId: String? = null): List<UiLearnThreadSummary>? = null

    /** How many questions lesson [lessonId] has, for the "Discussion (n)" entry. 0 when unknown. */
    suspend fun threadCount(lessonId: String): Int = 0

    /** One question with its answers, or null when it is gone, hidden or unreachable. */
    suspend fun thread(threadId: String): UiLearnThread? = null

    /** Ask a question. [code] and [errorText] are the learner's attempt and what went wrong, when attached. */
    suspend fun askQuestion(
        lessonId: String,
        stepId: String?,
        title: String,
        body: String,
        code: String?,
        errorText: String?,
    ): UiLearnWrite = UiLearnWrite(error = "Discussions are not available in this build")

    suspend fun answer(threadId: String, body: String, code: String?): UiLearnWrite =
        UiLearnWrite(error = "Discussions are not available in this build")

    /** Upvote (or take back an upvote on) an answer. Null on success, else why not. */
    suspend fun vote(answerId: String, up: Boolean): String? = "Not available"

    /** Mark [answerId] as the answer that solved the asker's question (null clears it). Asker only. */
    suspend fun accept(threadId: String, answerId: String?): String? = "Not available"

    /** Delete the caller's own question, answer or solution ([kind] `thread` | `post` | `solution`). */
    suspend fun deleteMine(kind: String, id: String): String? = "Not available"

    /** Report a question, answer or solution for a moderator to look at. */
    suspend fun report(kind: String, id: String, reason: String, detail: String?): String? = "Not available"

    /** Passing solutions to one exercise. Null when they could not be loaded. */
    suspend fun solutions(lessonId: String, stepId: String, sort: String = "top"): UiLearnSolutionPage? = null

    suspend fun likeSolution(solutionId: String, like: Boolean): String? = "Not available"

    /** Whether this learner's passing solutions are shared with others (on unless they turned it off). */
    fun shareSolutions(): Boolean = true

    suspend fun setShareSolutions(share: Boolean): String? = "Not available"

    /** Moderators: reported Learn content, oldest first. Null when not a moderator or unreachable. */
    suspend fun reportQueue(): List<UiLearnReport>? = null

    /** Moderators: hide the reported content, or dismiss the reports and leave it up. */
    suspend fun resolveReport(reportId: String, hide: Boolean): String? = "Not available"

    companion object {
        /** A Learn service with no content — the default for backends that wire none. */
        val Unsupported: LearnService = object : LearnService {}
    }
}

// ---------------------------------------------------------------------------
// SDK / toolchain manager
// ---------------------------------------------------------------------------

/** The SDK manager: download Android platforms, and editor sources/docs for the Android SDK + JDK. */
interface SdkService {
    /** Live download queue + progress. */
    val sdkManagerState: StateFlow<UiSdkManagerState> get() = MutableStateFlow(UiSdkManagerState())

    /** The installable Android SDK source packages. */
    suspend fun sdkPackages(): List<UiSdkPackage> = emptyList()

    /** The compileSdk levels of the open project's Android modules (empty with no project open), so the SDK
     *  Manager can put the platforms the project needs first. */
    suspend fun sdkProjectPlatformLevels(): Set<Int> = emptySet()

    /** Start downloading one Android package by id; returns immediately. */
    suspend fun installSdkPackage(path: String): String = "Not supported."

    /** The text of SDK license [id] (a package's [UiSdkPackage.license]), or null when unavailable. */
    suspend fun sdkLicenseText(id: String): String? = null

    /** Record that the user accepted SDK license [id]. */
    suspend fun acceptSdkLicense(id: String) {}

    /** Cancel an in-flight SDK/JDK download by id. */
    fun cancelSdkDownload(id: String) {}

    /** Drop the finished entries from the download queue. */
    fun clearSdkDownloads() {}

    /** Current JDK + whether sources are available, or null. */
    fun jdkInfo(): UiJdkInfo? = null

    /** Start downloading a JDK [feature] for its sources; desktop only. */
    suspend fun downloadJdkSources(feature: Int): String = "Not supported."

    /** Android platform-sources status, or null when there's no Android SDK. */
    fun androidSourcesInfo(): UiAndroidSourcesInfo? = null

    /** Download the Android platform sources; returns a status message. */
    suspend fun downloadAndroidSources(): String = "Not supported."
}

// ---------------------------------------------------------------------------
// Settings / inspections / preferences
// ---------------------------------------------------------------------------

/**
 * One built-in plugin in the Plugins settings screen. [essential] plugins are shown locked (the IDE can't run
 * without them). [enabled] is the user's persisted choice; changes apply on the next launch (restart-apply).
 */
/** What one uninstalled plugin left behind: [id] is its folder name, [name] its name when it was seen installed. */
data class UiPluginLeftover(val id: String, val name: String?, val sizeBytes: Long)

data class UiPluginInfo(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val essential: Boolean,
    val enabled: Boolean,
    val dependsOn: List<String> = emptyList(),
    /** True for a plugin shipped inside the IDE, false for one the user installed separately. The Plugins
     *  screen lists the two under separate tabs. */
    val builtIn: Boolean = true,
    /** Where an installed plugin came from (its package name), shown on its row. Empty for a built-in. */
    val origin: String = "",
    /** Why an installed plugin did not load this launch, or null if it loaded. */
    val error: String? = null,
    /** False when the plugin has no usable manifest, so there is no id to persist an enable/disable choice
     *  against. The row is informational and [error] says what is wrong with it. */
    val togglable: Boolean = true,

    /**
     * True for an installed plugin the user has not been asked about yet. It is not loaded, and the Plugins
     * screen asks before it ever runs: discovering a plugin app is not consent to execute it inside the IDE.
     */
    val needsConsent: Boolean = false,
    /** What the plugin's manifest declares it does. Unenforced, so it is shown as a claim. */
    val capabilities: List<String> = emptyList(),
    /**
     * Hex SHA-256 of the signing certificate of the installed package, read from the package manager rather
     * than from anything the plugin declares. Null when it could not be read.
     */
    val signature: String? = null,
    /** The oldest IDE this plugin loads in, from its manifest. */
    val minHostVersion: String? = null,
    /** The plugin API it was built for, from its manifest. */
    val apiVersion: Int? = null,
    /** What the package manager says about the installed plugin app, or null for a built-in (or no host support). */
    val app: UiPluginApp? = null,
    /** Plugins this one works with but does not need (its manifest's `optionalDependsOn`). */
    val optionalDependsOn: List<String> = emptyList(),
    /** The [dependsOn] ids not installed on this device: this plugin cannot load until they are. */
    val missingRequired: List<String> = emptyList(),
    /** The [optionalDependsOn] ids not installed on this device: what it does with them is unavailable. */
    val missingOptional: List<String> = emptyList(),
)

/** An installed plugin app's facts, read from the package manager rather than from anything it declares. */
data class UiPluginApp(
    val packageName: String,
    val appVersion: String?,
    val firstInstalledAt: Long,
    val lastUpdatedAt: Long,
    val sizeBytes: Long,
    /** Signed with the same certificate as this IDE: published by CodeAssist itself. */
    val signedLikeIde: Boolean,
    /** Who installed it: a store's package, or null for a direct (browser or adb) install. */
    val installer: String?,
    /** The app has a screen of its own to open (its about page and licenses). */
    val canOpen: Boolean = true,
)

/** The "Get plugins" page: [plugins], or why there are none ([unavailable]); [cached] when shown from the last fetch. */
data class UiPluginDownloads(
    val plugins: List<UiPluginDownload>,
    val unavailable: String? = null,
    val cached: Boolean = false,
)

/** One downloadable plugin, and where this device stands with it. */
data class UiPluginDownload(
    val id: String,
    val name: String,
    val tagline: String,
    val description: String,
    val publisher: String,
    val version: String,
    val sizeBytes: Long?,
    val downloadUrl: String,
    val pageUrl: String?,
    val capabilities: List<String>,
    val languages: String,
    /** The version installed on this device, or null when it is not. */
    val installedVersion: String? = null,
    /** Installed, and older than [version]. */
    val updateAvailable: Boolean = false,
    /** The oldest CodeAssist it loads in, when this one is older; null when this IDE is new enough. */
    val needsHost: String? = null,
)

/** What happened to a plugin that the IDE running now has not taken up. */
enum class UiPluginChangeKind { INSTALLED, UPDATED, UNINSTALLED, ENABLED, DISABLED }

/**
 * A change to this device's plugins that the running IDE has not applied.
 *
 * Plugins are loaded once, when the app starts, so installing, updating or uninstalling a plugin app (or
 * turning one on or off here) leaves the IDE running what it loaded. The Plugins screen lists these and
 * offers the restart that applies them.
 */
data class UiPluginChange(val name: String, val kind: UiPluginChangeKind)

/** IDE settings, the extensible settings pages, the inspection catalogue, and app preferences. */
interface SettingsService {
    /** App-global settings the editor applies live (theme, accent, font, inlay). */
    fun settings(): UiSettings = UiSettings()

    /** Every page to render in the Settings screen (built-in + plugin-contributed). */
    fun settingsPages(): List<UiSettingsPage> = emptyList()

    /** Write control [key] on page [pageId] and apply it. */
    fun setSetting(pageId: String, key: String, value: String) {}

    /** Press a settings action (e.g. "Clear caches") on page [pageId]; returns a status message. */
    suspend fun invokeSettingAction(pageId: String, key: String): String? = null

    /** The per-language code style profile for the Code Style screen ([languageId] = "java" | "kotlin"). */
    fun codeStyle(languageId: String): UiCodeStyle = UiCodeStyle()

    /** Persist the per-language code style profile (takes effect on the next reformat). */
    fun setCodeStyle(languageId: String, style: UiCodeStyle) {}

    /** Format the built-in preview sample for [languageId] with [style] (the in-progress, unsaved profile). */
    suspend fun formatStylePreview(languageId: String, style: UiCodeStyle): String = ""

    /** The per-project inspection catalogue (analyzer + enabled state + severity). */
    fun inspections(): List<UiInspection> = emptyList()

    /** Enable/disable inspection [id] and set its severity. */
    fun setInspection(id: String, enabled: Boolean, severity: UiSeverity) {}

    /** The installed plugins' inspections CodeAssist switched off this session, oldest first. */
    val autoDisabledInspections: StateFlow<List<UiAutoDisabledInspection>> get() = MutableStateFlow(emptyList())

    /** Turn the auto-disabled inspection [id] back on. Re-run analysis afterwards to bring its findings back. */
    fun reenableInspection(id: String) {}

    /** Read an app-global preference, or null if unset. */
    fun preference(key: String): String? = null

    /** Persist an app-global preference. */
    fun setPreference(key: String, value: String) {}

    /**
     * Write [content] to a file named [fileName] somewhere the host can hand to the platform share/save
     * flow, and return its path — or null when this host has nowhere to put it.
     *
     * Exists for small user-authored documents the IDE produces but does not keep in a project: an exported
     * editor color scheme is the first. The caller passes the path to
     * [dev.ide.ui.backend.FileActions.exportFile] or `share`; a null answer means the feature degrades to
     * the clipboard rather than disappearing.
     */
    fun writeSharedFile(fileName: String, content: String): String? = null

    /** The built-in plugins for the Plugins settings screen (all, with enabled/essential state). */
    fun pluginCatalog(): List<UiPluginInfo> = emptyList()

    /** Enable or disable built-in plugin [id]. Persisted app-globally and applied on the next launch; a no-op
     *  for an essential plugin. */
    fun setPluginEnabled(id: String, enabled: Boolean) {}

    /**
     * Record the user's answer for an installed plugin. Granting lets it load from the next launch; refusing
     * disables it, which is also what stops the question being asked again.
     */
    fun setPluginConsent(id: String, granted: Boolean) {}

    /**
     * Plugin changes made since the app started that are not in effect yet: a plugin app installed, updated
     * or uninstalled on the device, and the enable/consent answers given here. Empty means the IDE is running
     * exactly the plugins the device has, so nothing needs a restart.
     */
    fun pendingPluginChanges(): List<UiPluginChange> = emptyList()

    /**
     * The plugins on the "Get plugins" page, each with what this device already has of it. Network-bound (it is
     * read from the store backend), so call it off the main thread; falls back to the last list fetched.
     */
    suspend fun pluginDownloads(): UiPluginDownloads = UiPluginDownloads(emptyList(), unavailable = "Not available in this build")

    /** Open the system page of the installed plugin app [id] (where it is also uninstalled). */
    fun openPluginAppInfo(id: String): Boolean = false

    /**
     * The data uninstalled plugins left behind (their data folders, public and private), largest first. Nothing
     * is deleted unasked: Android uninstalls a plugin from its own settings, so this is where the user decides.
     * Empty when the IDE could not tell which plugins are installed this launch. Walks the folders: call it off
     * the main thread.
     */
    suspend fun pluginLeftovers(): List<UiPluginLeftover> = emptyList()

    /** Deletes what the uninstalled plugin [id] left (an id from [pluginLeftovers]); true when anything went. */
    suspend fun deletePluginLeftover(id: String): Boolean = false

    /** Launch installed plugin app [id]'s own screen: what it is, and the licenses of what it carries. */
    fun openPluginApp(id: String): Boolean = false

    /** True when this host can restart itself, so the Plugins screen can offer it as a button. */
    fun canRestartApplication(): Boolean = false

    /** Restart the app to apply [pendingPluginChanges]. The caller saves anything unsaved first: on a host
     *  that really restarts, this does not return. */
    fun restartApplication() {}

    /**
     * Whether this host can run language servers the user configures (Settings > Language Servers): the
     * desktop. Not Android, where an app may only execute what an installed package ships, so a server the
     * user installed could never start; there a language server comes with a plugin.
     */
    fun languageServersSupported(): Boolean = false

    /** The language servers the user configured, in the order they were added. */
    fun languageServers(): List<UiLanguageServer> = emptyList()

    /** Ready-made entries for servers people commonly have installed (blank [UiLanguageServer.id]). */
    fun languageServerPresets(): List<UiLanguageServer> = emptyList()

    /**
     * Add [server] (blank id) or replace the one with its id. Returns why it was refused, or null once saved.
     * A server whose command changed is restarted; a new language applies to a project opened afterwards.
     */
    fun saveLanguageServer(server: UiLanguageServer): String? = "Language servers are not supported here."

    fun deleteLanguageServer(id: String) {}

    /** Whether [command]'s executable can be found, and a sentence saying where (or why not). */
    fun checkLanguageServerCommand(command: String): UiCommandCheck = UiCommandCheck(false, "Not supported here.")
}

/**
 * A language server the user configured: the [command] that starts it, the file [extensions] it serves
 * (`.go`), and the protocol's [languageId]. [status] is how it is doing in the open project ("Running",
 * "Not started", "Stopped: ..."), read when the list is.
 */
data class UiLanguageServer(
    val id: String,
    val name: String,
    val command: String,
    val extensions: List<String>,
    val languageId: String,
    val enabled: Boolean = true,
    val initializationOptions: String = "",
    val status: String = "",
)

/** The answer to [SettingsService.checkLanguageServerCommand]. */
data class UiCommandCheck(val found: Boolean, val message: String)

// ---------------------------------------------------------------------------
// Editor customizations: the keyboard symbol bar (+ macros, recorded macros)
// ---------------------------------------------------------------------------

/** One key on the editor's keyboard symbol bar: [label] shows on the key; [insert] is committed at the caret
 *  (a single-char insert goes through the editor's smart-insert, so brackets/quotes still auto-close). [pinned]
 *  keeps it in the fixed left group (not the scroll); [action] (a [CustomizationActions] id) makes it invoke a
 *  built-in editor op — Tab / comment / move-line — instead of inserting [insert]. */
data class UiSymbolKey(
    val label: String,
    val insert: String,
    val pinned: Boolean = false,
    val action: String? = null,
)

/** A user (or built-in) live-template macro: type [abbreviation] and accept in completion to expand [template]
 *  (`$1`/`${1:default}` tab stops, `$END$` final caret, `$FILE$`/`$DATE$`/`$USER$` variables). [languages] limits
 *  where it fires (LanguageId values; empty = all); [builtIn] marks a shipped, editable template. */
data class UiMacro(
    val abbreviation: String,
    val template: String,
    val description: String = "",
    val languages: List<String> = emptyList(),
    val enabled: Boolean = true,
    val builtIn: Boolean = false,
    /** When set (an FQN like `java.lang.String`), the macro is type-scoped: offered only at `receiver.abbrev`
     *  where the receiver matches this type. Null/blank = a plain statement macro. */
    val receiverType: String? = null,
    /** Type-scoped only: match a static reference to the type (`String.abbrev`) instead of an instance. */
    val static: Boolean = false,
)

/** Built-in editor-action ids a symbol-bar key can carry (mirror of ide-core's `SymbolActions`), so the UI can
 *  render/pick action keys and the layout can dispatch them without depending on ide-core. */
object CustomizationActions {
    const val TAB = "tab"
    const val COMMENT = "comment"
    const val MOVE_LINE_UP = "moveLineUp"
    const val MOVE_LINE_DOWN = "moveLineDown"
    const val DUPLICATE_LINE = "duplicateLine"
    const val NEXT_PROBLEM = "nextProblem"
    /** Opens Paste from History. */
    const val PASTE_HISTORY = "pasteHistory"
    /** Bookmarks the caret's line, or removes its bookmark. */
    const val TOGGLE_BOOKMARK = "toggleBookmark"
    val ALL: List<String> = listOf(TAB, COMMENT, MOVE_LINE_UP, MOVE_LINE_DOWN, DUPLICATE_LINE, NEXT_PROBLEM, PASTE_HISTORY, TOGGLE_BOOKMARK)
}

/**
 * User customization of the editor — the keyboard symbol bar today, live-template macros and recorded macros
 * later. Two scopes: "global" ([CustomizationService.GLOBAL], per-user, every project) and "project"
 * ([CustomizationService.PROJECT], checked into the open project, shareable). The symbol bar renders
 * [symbolKeys]; the editor screen reads/writes a scope's list and can reset / import / export / suggest.
 * Optional — a backend that wires no store inherits [Unsupported] (every method no-ops).
 */
interface CustomizationService {
    /** The effective symbol-bar keys (project ▸ global ▸ shipped defaults). Empty only if the user blanked it. */
    fun symbolKeys(): List<UiSymbolKey> = emptyList()

    /** The symbols DEFINED at [scope], or null when that scope defines none (so it falls through to the next). */
    fun scopedSymbols(scope: String): List<UiSymbolKey>? = null

    /** Replace [scope]'s symbol list (an empty list = an intentionally blank bar; see [clearScopedSymbols]). */
    fun setScopedSymbols(scope: String, symbols: List<UiSymbolKey>) {}

    /** Unset [scope]'s symbols so it falls through to the next scope / the shipped defaults. */
    fun clearScopedSymbols(scope: String) {}

    /** The shipped default symbol keys — the "Reset to defaults" target. */
    fun defaultSymbols(): List<UiSymbolKey> = emptyList()

    /** True when [scope] is writable ("project" needs a project open; "global" needs a shared config dir). */
    fun scopeAvailable(scope: String): Boolean = false

    /** Export [scope]'s whole customization set as shareable JSON. */
    fun exportScope(scope: String): String = ""

    /** Replace [scope]'s set from [json]; returns false if the payload was malformed (the set is left as-is). */
    fun importScope(scope: String, json: String): Boolean = false

    /** Symbols frequently typed in [filePath]'s current text that aren't already in [existing], most-frequent
     *  first — the "suggest from file" helper. */
    fun suggestSymbols(filePath: String, existing: List<UiSymbolKey>): List<UiSymbolKey> = emptyList()

    /** The live-template macros DEFINED at [scope] (not the built-ins; a scope's own additions/overrides). */
    fun scopedMacros(scope: String): List<UiMacro> = emptyList()

    /** The shipped built-in macros (`builtIn = true`), so the editor can list them as editable/disable-able
     *  alongside the user's own. Editing/disabling one writes an override into a scope. */
    fun defaultMacros(): List<UiMacro> = emptyList()

    /** Replace [scope]'s macros. */
    fun setScopedMacros(scope: String, macros: List<UiMacro>) {}

    /** Expand [template] with sample values (`$FILE$`→`Example.kt`, `$DATE$`→today, …) for the editor's live
     *  preview — placeholders render as their defaults; returns "" if the template is unparseable. */
    fun previewMacro(template: String): String = ""

    /** The macro-template variable names offered in the editor (inserted as `$NAME$`, resolved at expansion):
     *  FILE, CLASS, EXPR, DATE, USER, UUID, … */
    fun macroVariables(): List<String> = emptyList()

    /** No-op service for a backend that wires no customization store. */
    object Unsupported : CustomizationService

    companion object {
        const val GLOBAL = "global"
        const val PROJECT = "project"
    }
}

// ---------------------------------------------------------------------------
// UI actions (toolbar / menus / command palette)
// ---------------------------------------------------------------------------

/** The IntelliJ-style action surface: resolve/invoke contributed toolbar/menu/palette actions. */
interface ActionService {
    /** The visible actions for [ctx]'s place, ordered for display. */
    fun actionsFor(ctx: UiActionContext): List<UiActionItem> = emptyList()

    /** The resolved menu tree for [ctx]'s place (a context menu). */
    fun menuFor(ctx: UiActionContext): UiMenuGroup = UiMenuGroup()

    /** Run the action [id] and return its outcome (a message + effects to apply). */
    suspend fun invokeAction(id: String, ctx: UiActionContext): UiActionResult = UiActionResult()
}

// ---------------------------------------------------------------------------
// Diagnostics: critical errors, logs, analytics
// ---------------------------------------------------------------------------

/** The non-fatal error dialog, the in-app logs viewer, and opt-in usage analytics. */
interface DiagnosticsService {
    /** The current unexpected error to surface as a non-fatal dialog, or null. */
    val errorEvents: StateFlow<UiError?> get() = MutableStateFlow(null)

    /** Dismiss the shown error [id]; surfaces the next queued error. */
    fun dismissError(id: Int) {}

    /** A snapshot of the most recent in-memory log records, oldest first. */
    fun recentLogs(): List<UiLogEntry> = emptyList()

    /** Write the current logs to a shareable text file and return its path, or null. */
    suspend fun exportLogs(): String? = null

    /**
     * The report a user shares when the editor flags correct code: the diagnostic ([message], [severity], its
     * range in [text]), the flagged file, and what the editor resolved it against (module, platform, classpath,
     * and which entries declare the classes the file imports). Markdown, meant to be read before it is sent.
     * Null when the host cannot build one.
     */
    suspend fun falseErrorReport(
        path: String, text: String, startOffset: Int, endOffset: Int, message: String, severity: UiSeverity,
    ): String? = null

    /** Write [report] to a file the host can share (see [FileActions.share]) and return its path, or null. */
    suspend fun saveFalseErrorReport(report: String): String? = null

    /** Whether this backend actually has analytics wired (a transport is configured). */
    fun analyticsAvailable(): Boolean = false

    /** The user's analytics-consent decision: true/false/null (not yet asked). */
    fun analyticsConsent(): Boolean? = null

    /** Record the user's analytics decision. */
    fun setAnalyticsConsent(granted: Boolean) {}

    /**
     * Whether to show the consent sheet: the user hasn't answered, or agreed to an older wording that didn't
     * cover everything collected now (feature usage). Answering it again records consent to the current wording.
     */
    fun analyticsNeedsAsking(): Boolean = analyticsConsent() == null

    /** Record an analytics [event] (performance metrics only; never user content). */
    fun track(event: String, props: Map<String, String> = emptyMap()) {}

    /** Record one [ms] sample of a latency metric ([dev.ide.analytics.Events] `*_perf`), summarized with the
     *  others in its window. [dims] split the metric; they must come from closed sets, never user content. */
    fun recordPerf(event: String, ms: Long, dims: Map<String, String> = emptyMap()) {}

    /** Count one use of [feature] (a [dev.ide.analytics.Features] id). Kept only with consent to usage data. */
    fun countFeature(feature: String) {}
}

/**
 * The AI coding agent: a streamed chat transcript over a tool-using agent (see docs/agentic-coding.md). The
 * UI observes [chatState] and [permissionRequest], sends user turns, and answers write-permission prompts.
 * A backend that wires no agent inherits [Unsupported].
 */
interface AgentService {
    /** The live chat transcript (messages, streaming reasoning, per-tool-call status). */
    val chatState: StateFlow<UiAgentChatState>

    /** A pending write-permission prompt in ASK_EACH mode, or null. */
    val permissionRequest: StateFlow<UiAgentPermissionRequest?>

    /** Multiple-choice questions the agent is waiting on (its `ask_user` tool), or null. */
    val questionRequest: StateFlow<UiAgentQuestionRequest?> get() = QUESTION_NONE

    /**
     * Answer the pending [questionRequest]: per question, the chosen option labels plus any text typed for "Other".
     * Null dismisses the questions; the agent is told and carries on with defaults.
     */
    fun answerQuestion(id: Int, answers: List<List<String>>?) {}

    /** Providers, the current selection/model, whether a key is configured, and the permission mode. */
    fun config(): UiAgentConfig

    /** Models available from the current provider (fetched via [refreshModels]); falls back to the provider's
     *  known models until a live list arrives. */
    val models: StateFlow<List<UiAgentModel>>

    /** Fetch the current provider's model list with the configured key. */
    fun refreshModels()

    /** Set the active model (persisted). */
    fun setModel(model: String)

    /** The current provider's starred models, pinned to the top of the model picker. */
    fun favoriteModels(): Set<String> = emptySet()

    /** Star or unstar [model] for the current provider (persisted). */
    fun setModelFavorite(model: String, favorite: Boolean) {}

    /** The current provider's most recently chosen models, newest first (recorded by [setModel]). */
    fun recentModels(): List<String> = emptyList()

    /** Choose the active provider (a built-in id, or "gateway" for the custom OpenAI-compatible entry). */
    fun selectProvider(id: String)

    /** Store the API key for [providerId] (a built-in id or "gateway"). Blank clears it. */
    fun setProviderKey(providerId: String, key: String)

    /** Store [providerId]'s backup keys, in the order they are tried after the main key. Blank entries are dropped. */
    fun setProviderBackupKeys(providerId: String, keys: List<String>) {}

    /** Configure the custom OpenAI-compatible gateway (base URL + model name, and an optional extra CA
     *  certificate PEM to trust for an endpoint behind a private/regional CA — blank = system trust only). */
    fun setGateway(baseUrl: String, model: String, caCert: String)

    /**
     * The models the custom gateway reports serving, read with its saved base URL, key and certificate. Null
     * when the list could not be read: no base URL yet, the endpoint is unreachable, or it has no model list.
     */
    suspend fun fetchGatewayModels(): List<UiAgentModel>? = null

    /** Whether this backend can run "Sign in with OpenRouter" (a browser sign-in that returns a key). */
    fun openRouterSignInSupported(): Boolean = false

    /** Where the current OpenRouter sign-in stands. */
    val openRouterSignIn: StateFlow<UiOpenRouterSignIn> get() = OPEN_ROUTER_SIGN_IN_IDLE

    /**
     * Start an OpenRouter sign-in and return the URL to open in the browser, or null when it could not start (the
     * reason is in [openRouterSignIn]). On success the key is saved, OpenRouter is selected, and an account with
     * no credits is moved onto a free model.
     */
    fun beginOpenRouterSignIn(): String? = null

    /** Abandon a pending OpenRouter sign-in. */
    fun cancelOpenRouterSignIn() {}

    // --- Connections: MCP servers and skills the agent can use ---

    /** The configured MCP servers (app-wide and this project's) with their live state, and the installed skills. */
    val connections: StateFlow<UiAgentConnections> get() = CONNECTIONS_NONE

    /** Re-read the config files and skill folders (after the user edited them outside the app). */
    fun refreshConnections() {}

    /**
     * Add or change an MCP server in [scope]'s config ([previousName] is its old name when it was renamed).
     * Returns why it could not be saved, or null.
     */
    fun saveMcpServer(config: UiMcpServerConfig, scope: UiMcpScope, previousName: String? = null): String? =
        "MCP servers are not available in this build."

    fun removeMcpServer(name: String, scope: UiMcpScope) {}

    fun setMcpServerEnabled(name: String, scope: UiMcpScope, enabled: Boolean) {}

    /** Approve a server that came from the project's own config file; until then it is not started. */
    fun trustMcpServer(name: String) {}

    fun reconnectMcpServer(name: String) {}

    /**
     * Start a browser sign-in for [name] and return the URL to open, or null when it could not start (the server's
     * row then carries the reason). The server reconnects by itself when the sign-in completes.
     */
    suspend fun beginMcpSignIn(name: String): String? = null

    fun cancelMcpSignIn() {}

    /** Forget [name]'s stored sign-in. */
    fun signOutMcpServer(name: String) {}

    /** Turn an installed skill off (or back on) for the agent. */
    fun setSkillEnabled(name: String, enabled: Boolean) {}

    /**
     * Create a new skill folder with a starter SKILL.md in [scope] and return the file's path (to open in the
     * editor), or null when it could not be created.
     */
    fun createSkill(name: String, scope: UiMcpScope): String? = null

    /** The selected provider's usage against its limits, or null before the first read (see [refreshUsageLimits]). */
    val usageLimits: StateFlow<UiAgentUsageLimits?> get() = USAGE_LIMITS_NONE

    /** Re-read [usageLimits] from the provider. Also done by the backend after every turn. */
    fun refreshUsageLimits() {}

    /** The CodeAssist Free AI wallet: whether the tier exists in this build, the sign-in, and the points. */
    val freeAi: StateFlow<UiFreeAiState> get() = FREE_AI_NONE

    /** Re-read [freeAi] from the server. Also done by the backend after every free-tier turn. */
    fun refreshFreeAi() {}

    /** Read the usage summary into [UiFreeAiState.usage], for the Usage sheet. */
    fun refreshFreeAiUsage() {}

    /** Send a user message; streams the agent's response into [chatState]. Queued
     *  [UiAgentChatState.pendingAttachments] go with it. */
    fun send(text: String)

    /** Queue an attachment for the next message. */
    fun attach(attachment: UiAgentAttachment) {}

    /** Drop the queued attachment at [index]. */
    fun detach(index: Int) {}

    /** Project files matching [query], for `@` mentions in the composer. */
    suspend fun mentionCandidates(query: String): List<UiAgentMention> = emptyList()

    /** The slash commands the composer offers. */
    fun commands(): List<UiAgentCommand> = emptyList()

    /** Run slash command [name] (without the `/`) with its [args]; false when it is not a command. */
    fun runCommand(name: String, args: String = ""): Boolean = false

    /** Saved conversations for this project, newest first. */
    fun sessions(): List<UiAgentSessionSummary> = emptyList()

    /** Reopen a saved conversation, transcript and model context both. */
    fun resumeSession(id: String) {}

    /** Delete a saved conversation. */
    fun deleteSession(id: String) {}

    /**
     * Start a conversation that creates a NEW app. Until the agent creates the project it has only the tools to
     * choose a template and create it (whatever project is open in the background is left alone); from then on the
     * same conversation goes on in the new project with every tool.
     */
    fun startNewApp() {}

    /** Saved conversations across every project, newest first (for the AI home tab). */
    fun recentChats(): List<UiAgentRecentChat> = emptyList()

    /** Revert the files the agent changed while answering user message [messageId], and every later message. */
    fun undoTurn(messageId: Long) {}

    /** Switch to [model] and re-run the last failed turn (the one-tap fix for a model the account can't use). */
    fun switchModelAndRetry(model: String) {
        setModel(model)
        retry()
    }

    /** Re-run the last turn after a failure (rate limit, network). No-op if there's nothing to retry. */
    fun retry()

    /** Cancel the in-flight response. */
    fun stop()

    /** Clear the transcript and start a fresh conversation. */
    fun newSession()

    /** Set the write-permission mode (persisted). */
    fun setPermissionMode(mode: UiAgentPermissionMode)

    /** Answer a pending [permissionRequest]. */
    fun answerPermission(id: Int, decision: UiAgentPermissionDecision)

    /** Whether the backend hosts the local FTP asset server (the AI settings toggle + `ftp_server` tool). */
    fun ftpServerSupported(): Boolean = false

    /** Whether the local FTP asset server is currently running. */
    fun ftpServerEnabled(): Boolean = false

    /** Start or stop the local FTP asset server (persisted under `settings.ai.ftpServer`). */
    fun setFtpServerEnabled(enabled: Boolean) {}

    /**
     * The MCP server CodeAssist itself hosts, which gives another AI app (Claude Code, Claude Desktop) the agent's
     * tools over the open project. Off until the user turns it on: whoever reaches the port can edit the project.
     */
    val mcpHost: StateFlow<UiMcpHost> get() = MCP_HOST_NONE

    /** Start or stop the hosted MCP server now, and remember the choice (`settings.ai.mcpServer`). */
    fun setMcpHostEnabled(enabled: Boolean) {}

    /**
     * The hosted relay: a public address for [mcpHost]'s tools, so Claude on the web and on a phone (whose
     * connectors call from Anthropic's servers, and so cannot reach a device's loopback) can work on the open
     * project too. Needs a signed-in CodeAssist account.
     */
    val mcpRelay: StateFlow<UiMcpRelay> get() = MCP_RELAY_NONE

    /** Connect to or leave the relay now, and remember the choice. */
    fun setMcpRelayEnabled(enabled: Boolean) {}

    /** Replace the link with a new one. The old address stops working at once, wherever it was pasted. */
    fun resetMcpRelayLink() {}

    companion object {
        /**
         * The screen the agent UI contributes for connecting Claude to the IDE ([mcpHost] and [mcpRelay]), so
         * the shell's entry points (the editor menu, Settings, Home) and the plugin agree on the route.
         */
        const val SCREEN_USE_WITH_CLAUDE: String = "agent.claude"

        /** The agent UI's provider and key manager, reached from Settings (AI) and the chat. */
        const val SCREEN_PROVIDERS: String = "agent.providers"
    }

    /** A no-op agent for backends that wire none. */
    object Unsupported : AgentService {
        override val chatState: StateFlow<UiAgentChatState> =
            kotlinx.coroutines.flow.MutableStateFlow(UiAgentChatState())
        override val permissionRequest: StateFlow<UiAgentPermissionRequest?> =
            kotlinx.coroutines.flow.MutableStateFlow(null)
        override fun config(): UiAgentConfig = UiAgentConfig()
        override val models: StateFlow<List<UiAgentModel>> = kotlinx.coroutines.flow.MutableStateFlow(emptyList())
        override fun refreshModels() {}
        override fun setModel(model: String) {}
        override fun selectProvider(id: String) {}
        override fun setProviderKey(providerId: String, key: String) {}
        override fun setGateway(baseUrl: String, model: String, caCert: String) {}
        override fun send(text: String) {}
        override fun retry() {}
        override fun stop() {}
        override fun newSession() {}
        override fun setPermissionMode(mode: UiAgentPermissionMode) {}
        override fun answerPermission(id: Int, decision: UiAgentPermissionDecision) {}
    }
}

/** The state of "Sign in with OpenRouter" (see [AgentService.beginOpenRouterSignIn]). */
sealed interface UiOpenRouterSignIn {
    data object Idle : UiOpenRouterSignIn

    /** The browser is open; waiting for OpenRouter to send the user back. */
    data object Waiting : UiOpenRouterSignIn

    /** The key is saved. [freeModel] is the free model the account was moved onto, or null if it kept its own. */
    data class Connected(val freeModel: String?) : UiOpenRouterSignIn

    data class Failed(val message: String) : UiOpenRouterSignIn
}

private val OPEN_ROUTER_SIGN_IN_IDLE: StateFlow<UiOpenRouterSignIn> = MutableStateFlow(UiOpenRouterSignIn.Idle)

private val CONNECTIONS_NONE: StateFlow<UiAgentConnections> = MutableStateFlow(UiAgentConnections())

/** Where an MCP server or skill is configured: for every project, or for this one only. */
enum class UiMcpScope { APP, PROJECT }

enum class UiMcpTransport { HTTP, SSE, STDIO }

enum class UiMcpStatus {
    DISABLED,
    CONNECTING,
    CONNECTED,

    /** It wants a sign-in (or a token in its headers). */
    NEEDS_AUTH,
    FAILED,

    /** A local (command) server on a platform that cannot run one. */
    UNSUPPORTED,

    /** From the project's config file and not yet approved by the user, so not started. */
    UNTRUSTED,
}

/** A server as the user configures it; mirrors one entry of a `.mcp.json` `mcpServers` object. */
data class UiMcpServerConfig(
    val name: String,
    val transport: UiMcpTransport,
    val url: String = "",
    val headers: Map<String, String> = emptyMap(),
    val command: String = "",
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
)

data class UiMcpServer(
    val config: UiMcpServerConfig,
    val scope: UiMcpScope,
    val enabled: Boolean,
    val status: UiMcpStatus,
    val error: String? = null,
    /** The tools it offers (its own names), while connected. */
    val tools: List<String> = emptyList(),
    val signedIn: Boolean = false,
    /** A browser sign-in for it is waiting for the redirect. */
    val signInPending: Boolean = false,
    /** A project server with the same name hides an app-wide one; the hidden one is listed with this set. */
    val shadowed: Boolean = false,
)

data class UiAgentSkill(
    val name: String,
    val description: String,
    val scope: UiMcpScope,
    /** The skill's SKILL.md. */
    val path: String,
    val enabled: Boolean,
)

/**
 * The MCP server this app hosts for other AI apps (see [AgentService.mcpHost]). [url] is where a client on the
 * same machine reaches it; on a phone that is the phone's own loopback, reached from a computer by forwarding
 * [port] over adb. [error] says why turning it on did not start it (the port is usually taken).
 */
data class UiMcpHost(
    val supported: Boolean = false,
    val running: Boolean = false,
    val port: Int = 0,
    val url: String = "",
    val error: String? = null,
)

private val MCP_HOST_NONE: StateFlow<UiMcpHost> = MutableStateFlow(UiMcpHost())

/** Where the relay's connection stands. [REPLACED]: this account opened the same link in another CodeAssist. */
/** Appended to, never reordered: the remote backend sends it by ordinal. UNAVAILABLE: the relay server refused. */
enum class UiMcpRelayStatus { OFF, CONNECTING, CONNECTED, OFFLINE, SIGNED_OUT, IN_USE, REPLACED, UNAVAILABLE }

/**
 * The hosted relay (see [AgentService.mcpRelay]). [url] is the address to add to Claude as a custom connector
 * with no sign-in; it is a secret, since holding it is all it takes to use the link. Empty until turned on.
 */
data class UiMcpRelay(
    /** This build knows a relay to connect to. */
    val supported: Boolean = false,
    val signedIn: Boolean = false,
    val enabled: Boolean = false,
    val status: UiMcpRelayStatus = UiMcpRelayStatus.OFF,
    val url: String = "",
    /** Requests from Claude being answered right now: above zero, Claude is working on the project. */
    val inFlight: Int = 0,
)

private val MCP_RELAY_NONE: StateFlow<UiMcpRelay> = MutableStateFlow(UiMcpRelay())

data class UiAgentConnections(
    /** Whether this build can connect to MCP servers at all. */
    val mcpSupported: Boolean = false,
    /** Whether local (command) servers can run here: desktop only. */
    val stdioSupported: Boolean = false,
    val servers: List<UiMcpServer> = emptyList(),
    val skills: List<UiAgentSkill> = emptyList(),
    /** The folders skills are read from, to show the user where to put them. */
    val appSkillsDir: String? = null,
    val projectSkillsDir: String? = null,
    /** The config files servers are kept in. */
    val appConfigFile: String? = null,
    val projectConfigFile: String? = null,
    /** A project is open, so per-project servers and skills can be added. */
    val projectOpen: Boolean = false,
)

/**
 * The selected provider's usage against its limits, like Claude's usage meters. [reported] is false for a
 * provider that gives apps no way to read them (only OpenRouter does today), in which case [meters] is empty.
 */
data class UiAgentUsageLimits(
    val providerName: String,
    val reported: Boolean,
    val meters: List<UiUsageMeter> = emptyList(),
    val spentTodayUsd: Double? = null,
    val spentMonthUsd: Double? = null,
    /** Whether the selected model is a free one, so the free-request meter is the one that matters now. */
    val usingFreeModel: Boolean = false,
    /** Why the last read failed, or null. [meters] then hold the previous read, if any. */
    val error: String? = null,
)

/** One bar: [used] of [limit] (requests, or US dollars for [UiUsageMeterKind.SPEND]), resetting at [resetsAtMs]. */
data class UiUsageMeter(val kind: UiUsageMeterKind, val used: Double, val limit: Double, val resetsAtMs: Long?) {
    val fraction: Float get() = if (limit <= 0) 1f else (used / limit).toFloat().coerceIn(0f, 1f)
    val remaining: Double get() = (limit - used).coerceAtLeast(0.0)
}

enum class UiUsageMeterKind {
    /** Requests to free models today. */
    FREE_REQUESTS,

    /** Dollars spent against a spending cap. */
    SPEND,
}

private val USAGE_LIMITS_NONE: StateFlow<UiAgentUsageLimits?> = MutableStateFlow(null)

private val QUESTION_NONE: StateFlow<UiAgentQuestionRequest?> = MutableStateFlow(null)

/** Questions the agent asked together and is waiting on; answered with [AgentService.answerQuestion]. */
data class UiAgentQuestionRequest(val id: Int, val questions: List<UiAgentQuestion>)

data class UiAgentQuestion(
    val question: String,
    /** A very short label for the question, drawn as a chip. */
    val header: String,
    val options: List<UiAgentQuestionOption>,
    val multiSelect: Boolean,
)

data class UiAgentQuestionOption(val label: String, val description: String = "")

/**
 * The CodeAssist Free AI wallet as the chat shows it. One point is $0.001 of model usage. Points are spent from
 * today's free allowance first ([freePoints], resets at midnight UTC), then from [earnedPoints] (sign-up bonus
 * and watched ads, kept).
 */
data class UiFreeAiState(
    /** Whether this build can use the free tier at all (a Supabase config and sign-in exist). */
    val available: Boolean = false,
    val signedIn: Boolean = false,
    /** True while a read is in flight and nothing has been read yet. */
    val loading: Boolean = false,
    /** The account id; a rewarded ad carries it so the server can credit the right wallet. */
    val userId: String? = null,
    /** False when the tier is switched off or this month's budget is spent. */
    val enabled: Boolean = true,
    val points: Int = 0,
    val freePoints: Int = 0,
    val earnedPoints: Int = 0,
    val dailyFreePoints: Int = 0,
    val adPoints: Int = 0,
    val adsLeftToday: Int = 0,
    val adDailyCap: Int = 0,
    /** The last read's failure, for display; null when the last read worked. */
    val error: String? = null,
    /** What each model costs, for the model picker. Empty until the first wallet read. */
    val models: List<UiFreeAiModel> = emptyList(),
    /** The usage summary for the Usage sheet; null until [AgentService.refreshFreeAiUsage] has read it. */
    val usage: UiFreeAiUsage? = null,
)

/** The signed-in user's CodeAssist Free AI usage. Points are to one decimal. */
data class UiFreeAiUsage(
    val points: Double,
    val freePointsLeft: Double,
    val dailyFreePoints: Int,
    val dailyCapPoints: Int,
    val resetsAtMs: Long,
    val adPoints: Int,
    val adsToday: Int,
    val adDailyCap: Int,
    val spentToday: Double,
    val stepsToday: Int,
    val spentWeek: Double,
    val stepsWeek: Int,
    /** Last 7 days, most expensive model first: model id, points, steps. */
    val byModelWeek: List<Triple<String, Double, Int>> = emptyList(),
    val recent: List<UiFreeAiStep> = emptyList(),
)

/** One request to the model and what it cost. */
data class UiFreeAiStep(
    val atMs: Long,
    val model: String,
    val points: Double,
    val input: Int,
    val output: Int,
    val cacheRead: Int,
    val cacheWrite: Int,
    val webSearches: Int,
)

/** One CodeAssist Free AI model's price. [pointsPerStep] is per request to the model; a reply may take several. */
data class UiFreeAiModel(
    val id: String,
    val pointsPerStep: Double,
    /** The balance a request on this model needs before it may start. */
    val minPoints: Int,
    /** False when the budget guard has switched the model off for the rest of the month. */
    val available: Boolean,
)

private val FREE_AI_NONE: StateFlow<UiFreeAiState> = MutableStateFlow(UiFreeAiState())
