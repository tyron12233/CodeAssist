package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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

    /**
     * The function at [offset] that Change Signature can work on: [UiRenameTarget.oldName] is its parameter
     * list as text, for the user to edit, and [UiRenameTarget.kind] its name. Null when there is none.
     */
    suspend fun prepareChangeSignature(path: String, text: String, offset: Int): UiRenameTarget? = null

    /** Give the function at [offset] the parameter list [newParameters] and rearrange its calls to match. */
    suspend fun changeSignature(path: String, text: String, offset: Int, newParameters: String): UiRenameResult =
        UiRenameResult(false, "Change Signature is not supported by this backend")

    /** Rename the symbol under [offset] to [newName] project-wide. Bumps [FileService.fileSystemEpoch]. */
    suspend fun rename(path: String, text: String, offset: Int, newName: String): UiRenameResult =
        UiRenameResult(false, "Rename is not supported by this backend")
}
