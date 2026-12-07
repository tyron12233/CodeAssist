package dev.ide.ui.screens

import kotlinx.coroutines.CoroutineDispatcher
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.vector.ImageVector
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiAddResult
import dev.ide.ui.backend.UiArtifactHit
import dev.ide.ui.backend.UiArtifactSearch
import dev.ide.ui.backend.UiCachedVersion
import dev.ide.ui.backend.UiDependencyNode
import dev.ide.ui.backend.UiModuleDeps
import dev.ide.ui.backend.UiRepository
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.dep_moved_to
import dev.ide.ui.generated.resources.dep_undo
import dev.ide.ui.icons.CaIcons
import org.jetbrains.compose.resources.getString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

/** Top-level split: what the module DECLARES (the roots you added) vs the RESOLVED transitive closure. The
 *  Declared tab is the place a declared-but-unresolved dependency stays visible (with a red badge) instead of
 *  silently vanishing from the resolved graph. */
internal enum class DepTab(val icon: ImageVector) {
    Declared(CaIcons.resources), Resolved(CaIcons.gitBranch)
}

/** Sub-views of the Resolved tab: the transitive closure as an expandable tree or a flat listing. */
internal enum class DepView(val icon: ImageVector) {
    Tree(CaIcons.layers), Graph(CaIcons.gitBranch)
}

/** The Add flow can add a library/AAR, import a BOM as a platform (Gradle `platform(...)`), depend on
 *  another module, or attach a local jar/aar file. */
internal enum class AddMode { Library, Platform, Module, Local }

/** A transient confirmation/result toast, with an optional action (Undo) the snackbar offers beside it. */
internal data class ToastMsg(val text: String, val error: Boolean, val actionLabel: String? = null, val onAction: (() -> Unit)? = null)

/** The Gradle configurations a declaration can go into, in the order the chips are offered. `natives` is
 *  last because it is the narrow one: it packages an artifact's prebuilt `.so` files into the APK and puts
 *  it on no classpath, which is what a per-ABI native library (`gdx-platform:…:natives-arm64-v8a`) needs. */
internal val DEP_CONFIGURATIONS =
    listOf("implementation", "api", "compileOnly", "runtimeOnly", "testImplementation", "natives")

/** AGP's configuration for the core-library desugaring runtime (`desugar_jdk_libs` or a flavour such as
 *  `desugar_jdk_libs_nio`), which only an Android module has. */
internal const val DESUGARING_CONFIGURATION = "coreLibraryDesugaring"

/** The configurations to offer [android] modules or not, plus [current] so an existing declaration's own stays
 *  selectable whatever the module is. */
internal fun depConfigurations(android: Boolean, current: String? = null): List<String> =
    if (android || current == DESUGARING_CONFIGURATION) DEP_CONFIGURATIONS + DESUGARING_CONFIGURATION else DEP_CONFIGURATIONS

/**
 * A typed string is treated as a direct coordinate when it carries a `:`:
 * `group:name[:version[:classifier]]`.
 *
 * The four-part form addresses a module's secondary artifact, and for some modules is the only artifact
 * there is: `com.badlogicgames.gdx:gdx-platform` publishes no main jar, only one per ABI. Rejecting it left
 * the search with nothing to show and no way to add the coordinate at all.
 */
internal fun looksLikeCoordinate(s: String): Boolean =
    s.split(":").let { it.size in 2..4 && it.all { p -> p.isNotBlank() } }

/**
 * Drop what a `group:name:version` can never contain: whitespace and any zero-width, bidi-mark or control
 * character. A coordinate copied out of a documentation code block often carries a `U+200B ZERO WIDTH
 * SPACE` line-break hint, which is invisible in the field yet makes the artifact URL 404. `trim()` leaves
 * it, since U+200B is not whitespace. The backend normalizes the declaration it persists as well; this
 * keeps the row the user is about to tap showing the coordinate that will actually be added.
 */
internal fun sanitizeCoordinateInput(s: String): String =
    s.filterNot { it.isWhitespace() || it.category == CharCategory.FORMAT || it.category == CharCategory.CONTROL }

/** `name:version` for a row label, keeping a classifier so two secondary artifacts of one module read
 *  apart (`gdx-platform:1.14.2:natives-arm64-v8a` vs `…:natives-armeabi-v7a`). */
internal fun shortCoord(coord: String): String =
    coord.split(":").let {
        when {
            it.size >= 4 -> "${it[1]}:${it[2]}:${it[3]}"
            it.size == 3 -> "${it[1]}:${it[2]}"
            else -> coord
        }
    }

/**
 * State and intents for the per-module dependency manager ([DependenciesPane]): which tab/view is showing,
 * the loaded model, the open overlays, and the edit/remove/exclude operations against [IdeBackend].
 *
 * Loading and every mutation run in [scope], so the pane composable renders and reports events only.
 */
@Stable
internal class DependenciesPaneState(
    val backend: IdeBackend,
    val moduleName: String,
    private val scope: CoroutineScope,
    /** Where model changes run: off the main thread. Tests pass their own. */
    private val work: CoroutineDispatcher = Dispatchers.Default,
) {
    var tab: DepTab by mutableStateOf(DepTab.Declared)
        private set
    var resolvedView: DepView by mutableStateOf(DepView.Tree)
        private set
    var deps: UiModuleDeps? by mutableStateOf(null)
        private set
    var loading: Boolean by mutableStateOf(false)
        private set
    var addOpen: Boolean by mutableStateOf(false)
        private set
    var reposOpen: Boolean by mutableStateOf(false)
        private set

    /** The coordinate awaiting remove confirmation, and the dependency open in the edit sheet. */
    var pendingRemove: String? by mutableStateOf(null)
        private set
    var pendingEdit: UiDependencyNode? by mutableStateOf(null)
        private set

    var toast: ToastMsg? by mutableStateOf(null)
        private set

    private var loadJob: Job? = null
    private var toastJob: Job? = null

    init {
        reload()
    }

    fun selectTab(value: DepTab) { tab = value }

    fun selectResolvedView(value: DepView) { resolvedView = value }

    fun openAdd() { addOpen = true }

    fun closeAdd() { addOpen = false }

    fun openRepositories() { reposOpen = true }

    fun closeRepositories() { reposOpen = false }

    fun askRemove(coordinate: String) { pendingRemove = coordinate }

    fun cancelRemove() { pendingRemove = null }

    fun startEdit(node: UiDependencyNode) { pendingEdit = node }

    fun cancelEdit() { pendingEdit = null }

    /** Re-read the module's declared + resolved dependencies, replacing any load already in flight. */
    fun reload() {
        loadJob?.cancel()
        loadJob = scope.launch {
            loading = true
            val loaded = runCatching { backend.deps.moduleDependencies(moduleName) }
            // A cancelled load (a reload, or the pane leaving composition) must leave the current model
            // alone: swallowing it here would blank the pane to "couldn't load" on the way to a reload.
            loaded.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            deps = loaded.getOrNull()
            loading = false
        }
    }

    /** Force a fresh resolve of the declared deps, then re-read the model. */
    fun retryResolution() {
        scope.launch {
            backend.deps.retryDependencyResolution()
            reload()
        }
    }

    /**
     * Exclude a transitive dependency: append its `group:name` to the exclusions of the direct dependency it
     * came from, then re-resolve. Reuses the same exclusion mechanism as the per-dependency editor.
     */
    fun excludeTransitive(root: UiDependencyNode, transitive: UiDependencyNode) {
        scope.launch {
            val gn = "${transitive.group}:${transitive.name}"
            val result = backend.deps.setDependencyExclusions(
                moduleName, root.coordinate, (root.exclusions + gn).distinct(),
            )
            report(result, success = "Excluded $gn from ${root.name}")
        }
    }

    /** Re-include a previously-excluded entry: drop it from the direct dependency's exclusions and re-resolve. */
    fun removeExclusion(root: UiDependencyNode, exclusion: String) {
        scope.launch {
            val result = backend.deps.setDependencyExclusions(moduleName, root.coordinate, root.exclusions - exclusion)
            report(result, success = "Re-included $exclusion")
        }
    }

    /** Remove the dependency the confirmation dialog is up for. */
    fun confirmRemove() {
        val coordinate = pendingRemove
        pendingRemove = null
        if (coordinate == null) return
        // Removing rewrites the build files and the project model and drops the analyzers: off the main thread.
        scope.launch {
            val removed = withContext(work) { backend.deps.removeDependency(moduleName, coordinate) }
            if (removed) {
                showToast("Removed ${shortCoord(coordinate)}", error = false)
                reload()
            }
        }
    }

    /**
     * A local jar/aar's configuration, applied the moment it is picked (its sheet has nothing else to save), with
     * Undo on the snackbar. Picking the one it already has just closes the sheet.
     */
    fun applyLocalConfiguration(node: UiDependencyNode, configuration: String) {
        pendingEdit = null
        val previous = node.scope ?: return
        if (configuration == previous) return
        scope.launch {
            val result = backend.deps.updateDependency(moduleName, node.coordinate, "", configuration, emptyList())
            if (!result.success) { report(result, success = result.message); return@launch }
            reload()
            showToast(
                getString(Res.string.dep_moved_to, node.name, configuration), error = false,
                actionLabel = getString(Res.string.dep_undo),
            ) {
                scope.launch {
                    val undone = backend.deps.updateDependency(moduleName, node.coordinate, "", previous, emptyList())
                    report(undone, success = getString(Res.string.dep_moved_to, node.name, previous))
                }
            }
        }
    }

    /** "Remove from module" in the edit sheet: close it and ask the usual confirmation. */
    fun removeFromEdit(node: UiDependencyNode) {
        pendingEdit = null
        pendingRemove = node.coordinate
    }

    /** Apply the edit sheet's version / configuration / exclusions to [node] and close the sheet. */
    fun saveEdit(node: UiDependencyNode, version: String, configuration: String, exclusions: List<String>) {
        scope.launch {
            val result = backend.deps.updateDependency(moduleName, node.coordinate, version, configuration, exclusions)
            report(result, success = result.message)
        }
        pendingEdit = null
    }

    /** A dependency was added through the Add flow: close it, re-read, and confirm. */
    fun onDependencyAdded(result: UiAddResult) {
        if (!result.success) return
        addOpen = false
        reload()
        showToast(result.message, error = false)
    }

    fun showToast(text: String, error: Boolean, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
        toast = ToastMsg(text, error, actionLabel, onAction)
        toastJob?.cancel()
        toastJob = scope.launch {
            // One with an action stays long enough to reach for it (Material's long snackbar duration).
            delay(if (onAction != null) 8000 else 2600)
            toast = null
        }
    }

    /** The toast's action was taken: run it and dismiss the toast. */
    fun takeToastAction() {
        val action = toast?.onAction ?: return
        toastJob?.cancel()
        toast = null
        action()
    }

    /** Toast the outcome of a mutation, re-reading the model when it stuck. */
    private fun report(result: UiAddResult, success: String) {
        showToast(if (result.success) success else result.message, error = !result.success)
        if (result.success) reload()
    }
}

@Composable
internal fun rememberDependenciesPaneState(
    backend: IdeBackend,
    moduleName: String,
    scope: CoroutineScope = rememberCoroutineScope(),
): DependenciesPaneState = remember(backend, moduleName, scope) {
    DependenciesPaneState(backend, moduleName, scope)
}

/**
 * State and intents for the Add-dependency flow: the mode, the debounced artifact search, the target lists
 * each mode needs, and the add itself. A successful add is reported to [pane], which closes the flow and
 * re-reads the module.
 */
@Stable
internal class AddDependencyState(
    private val pane: DependenciesPaneState,
    private val fileActions: FileActions,
    private val scope: CoroutineScope,
) {
    private val backend: IdeBackend get() = pane.backend
    private val moduleName: String get() = pane.moduleName

    /** Whether the module takes Android-only configurations (`coreLibraryDesugaring`). */
    val androidModule: Boolean get() = pane.deps?.acceptsAar == true

    var mode: AddMode by mutableStateOf(AddMode.Library)
        private set
    var query: String by mutableStateOf("")
        private set
    var results: List<UiArtifactHit> by mutableStateOf(emptyList())
        private set
    var searching: Boolean by mutableStateOf(false)
        private set

    /** True when the last search found nothing because no repository index answered, not because nothing
     *  matched. The empty state says which, since the two need different things from the user. */
    var indexUnavailable: Boolean by mutableStateOf(false)
        private set

    /** The Gradle configuration the declaration goes into (`implementation`, `api`, …). */
    var configuration: String by mutableStateOf("implementation")
        private set

    /** The build variant this declaration is scoped to (null = shared / all variants, a plain `implementation`). */
    var variant: String? by mutableStateOf(null)
        private set
    var variants: List<String> by mutableStateOf(emptyList())
        private set

    /** Whether the scope/variant options are expanded. Collapsed by default — the summary line carries the
     *  current values, and almost every add takes the defaults, so the chips shouldn't cost a row each. */
    var optionsOpen: Boolean by mutableStateOf(false)
        private set

    var moduleTargets: List<String> by mutableStateOf(emptyList())
        private set
    var localCandidates: List<String> by mutableStateOf(emptyList())
        private set

    var busy: Boolean by mutableStateOf(false)
        private set
    var error: String? by mutableStateOf(null)
        private set

    /** What is being added right now, for the progress panel's label. */
    var adding: String? by mutableStateOf(null)
        private set

    /** Whether the host can hand over a local jar/aar to copy into the module's `libs/`. */
    val canPickLocalFile: Boolean
        get() = fileActions.canImport && backend.deps.localLibraryDropDir(moduleName) != null

    init {
        scope.launch {
            variants = runCatching { backend.build.listVariants(moduleName) }.getOrDefault(emptyList())
        }
        // Debounced artifact search. `collectLatest` cancels an in-flight search when the query moves on.
        scope.launch {
            snapshotFlow { sanitizeCoordinateInput(query) to mode }.collectLatest { (typed, current) ->
                if (typed.length < 2 || current == AddMode.Module || current == AddMode.Local) {
                    results = emptyList()
                    indexUnavailable = false
                    searching = false
                    return@collectLatest
                }
                searching = true
                delay(320)
                // distinctBy coordinate: the same GAV can come back from more than one repo; duplicate keys
                // crash the list.
                val found = runCatching { backend.deps.artifactSearch(typed, moduleName) }
                    .getOrDefault(UiArtifactSearch(emptyList()))
                results = found.hits.distinctBy { it.coordinate }
                indexUnavailable = found.indexUnavailable
                searching = false
            }
        }
        // Load candidate modules / project-local jars when their tab is selected. Both calls block (the jar scan
        // walks the project's files), so they run off the main thread.
        scope.launch {
            snapshotFlow { mode }.collectLatest { current ->
                if (current == AddMode.Module) {
                    moduleTargets = withContext(Dispatchers.Default) {
                        runCatching { backend.deps.moduleDependencyTargets(moduleName) }.getOrDefault(emptyList())
                    }
                }
                if (current == AddMode.Local) {
                    localCandidates = withContext(Dispatchers.Default) {
                        runCatching { backend.deps.localLibraryCandidates(moduleName) }.getOrDefault(emptyList())
                    }
                }
            }
        }
    }

    fun selectMode(value: AddMode) {
        if (busy) return
        mode = value
        error = null
    }

    fun updateQuery(value: String) {
        query = value
        error = null
    }

    fun selectConfiguration(value: String) {
        if (!busy) configuration = value
    }

    fun selectVariant(value: String?) {
        if (!busy) variant = value
    }

    fun toggleOptions() {
        if (!busy) optionsOpen = !optionsOpen
    }

    /**
     * Add a versioned library/AAR, a BOM platform, a module-on-module dependency, or a local file.
     *
     * [asPlatform] imports the coordinate as a platform (Gradle `platform(...)`) regardless of the current
     * mode. Search no longer has a separate BOM mode: a hit is recognised as a BOM from its POM-only
     * packaging and adds itself as one, so the caller says what this coordinate is rather than the user
     * having to pick the right mode before searching.
     */
    fun add(coordinate: String, asPlatform: Boolean = false) {
        start(coordinate)
        scope.launch {
            val result = when {
                asPlatform || mode == AddMode.Platform -> backend.deps.addPlatform(moduleName, coordinate, variant = variant)
                mode == AddMode.Module -> backend.deps.addModuleDependency(moduleName, coordinate, configuration, variant = variant)
                mode == AddMode.Local -> backend.deps.addLocalLibrary(moduleName, coordinate, configuration)
                else -> backend.deps.addDependency(moduleName, coordinate, configuration, variant = variant)
            }
            finish(result)
        }
    }

    /**
     * One-click add of a common Google library (Library mode). Firebase imports the BoM plus
     * firebase-analytics; Play Services adds the named artifacts. The backend rejects them on a non-Android
     * module, which surfaces as the same inline error as any other failed add.
     */
    fun quickAdd(label: String, action: suspend () -> UiAddResult) {
        if (busy) return
        start(label)
        scope.launch { finish(action()) }
    }

    /** Pick a jar/aar through the platform file picker; it is copied into the module's `libs/`, then attached. */
    fun pickLocalFile() {
        val dropDir = backend.deps.localLibraryDropDir(moduleName) ?: return
        fileActions.importInto(dropDir) { imported ->
            if (imported.isEmpty()) return@importInto
            start(imported.first().substringAfterLast('/').substringAfterLast('\\'))
            scope.launch {
                var last: UiAddResult? = null
                for (path in imported) {
                    val result = backend.deps.addLocalLibrary(moduleName, path, configuration)
                    last = result
                    if (!result.success) break
                }
                last?.let { finish(it) } ?: run { busy = false; adding = null }
            }
        }
    }

    private fun start(what: String) {
        busy = true
        error = null
        adding = what
    }

    private fun finish(result: UiAddResult) {
        busy = false
        adding = null
        if (result.success) pane.onDependencyAdded(result) else error = result.message
    }
}

@Composable
internal fun rememberAddDependencyState(
    pane: DependenciesPaneState,
    fileActions: FileActions,
    scope: CoroutineScope = rememberCoroutineScope(),
): AddDependencyState = remember(pane, fileActions, scope) {
    AddDependencyState(pane, fileActions, scope)
}

/** Why the Repositories manager refused an add. */
internal sealed interface RepositoryError {
    /** Nothing in the field reads as a web address. */
    data object NotAnAddress : RepositoryError

    /** The address is already listed, as the repository named [name]. */
    data class Duplicate(val name: String) : RepositoryError

    /** The backend would not store it (the project's repository file could not be written). */
    data object Rejected : RepositoryError
}

/** State and intents for the custom-Maven-repository manager. */
@Stable
internal class RepositoriesState(
    private val backend: IdeBackend,
    private val scope: CoroutineScope,
    /** Where the list is read and written: off the main thread. Tests pass their own. */
    private val work: CoroutineDispatcher = Dispatchers.Default,
) {
    // Read and written in the background: the list is a file, and a change also clears the cache of failed
    // lookups, which can be hundreds of files.
    var repositories: List<UiRepository> by mutableStateOf(emptyList())
        private set

    init {
        scope.launch { repositories = withContext(work) { backend.deps.repositories() } }
    }
    var name: String by mutableStateOf("")
        private set
    var url: String by mutableStateOf("")
        private set

    /** Why the last add was refused, or null. The host renders the localized reason. */
    var error: RepositoryError? by mutableStateOf(null)
        private set

    /** The typed address is plain http: allowed, but shown with a warning before it is added. */
    val insecure: Boolean
        get() = (parseRepositoryInput(name, url, repositories) as? RepositoryInput.Ok)?.insecure == true

    /** The well-known repositories not in the list yet, offered as one-tap adds. */
    val suggestions: List<SuggestedRepository>
        get() = SUGGESTED_REPOSITORIES.filter { s -> repositories.none { sameRepositoryUrl(it.url, s.url) } }

    fun updateName(value: String) {
        name = value
        error = null
    }

    fun updateUrl(value: String) {
        url = value
        error = null
    }

    fun add() {
        when (val input = parseRepositoryInput(name, url, repositories)) {
            RepositoryInput.NotAnAddress -> error = RepositoryError.NotAnAddress
            is RepositoryInput.Duplicate -> error = RepositoryError.Duplicate(input.name)
            is RepositoryInput.Ok -> scope.launch {
                val added = withContext(work) {
                    if (backend.deps.addRepository(input.name, input.url)) backend.deps.repositories() else null
                }
                if (added == null) {
                    error = RepositoryError.Rejected
                    return@launch
                }
                repositories = added
                name = ""
                url = ""
                error = null
            }
        }
    }

    /** Add a suggested repository as it stands, leaving whatever is being typed alone. */
    fun addSuggestion(suggestion: SuggestedRepository) {
        scope.launch {
            withContext(work) {
                if (backend.deps.addRepository(suggestion.name, suggestion.url)) backend.deps.repositories() else null
            }?.let { repositories = it }
        }
    }

    fun remove(url: String) {
        scope.launch {
            withContext(work) {
                if (backend.deps.removeRepository(url)) backend.deps.repositories() else null
            }?.let { repositories = it }
        }
    }
}

@Composable
internal fun rememberRepositoriesState(
    backend: IdeBackend,
    scope: CoroutineScope = rememberCoroutineScope(),
): RepositoriesState = remember(backend, scope) { RepositoriesState(backend, scope) }

/**
 * State for the per-dependency edit sheet: the editable version / configuration / exclusions, the versions
 * offered by the repositories, and the copies already in the shared download cache.
 */
@Stable
internal class EditDependencyState(
    private val backend: IdeBackend,
    private val moduleName: String,
    val node: UiDependencyNode,
    private val scope: CoroutineScope,
) {
    var versionText: String by mutableStateOf(node.version)
        private set
    var configuration: String by mutableStateOf(node.scope ?: "implementation")
        private set
    var exclusionsText: String by mutableStateOf(node.exclusions.joinToString(", "))
        private set

    var versions: List<String> by mutableStateOf(emptyList())
        private set
    var loadingVersions: Boolean by mutableStateOf(!node.local)
        private set

    /** Versions of this artifact already downloaded to the shared cache, so old ones can be pruned to free
     *  disk. Only meaningful for a Maven artifact (a local jar has no coordinate). */
    var cached: List<UiCachedVersion> by mutableStateOf(emptyList())
        private set

    val showDownloaded: Boolean = node.group.isNotBlank() && node.name.isNotBlank() && !node.local

    /** The newest release the repositories offer, and whether it is ahead of the declared version. The list
     *  is newest-first, so an update exists when the current version is not at the top of it. */
    val newest: String? get() = versions.firstOrNull()
    val updateAvailable: Boolean
        get() = newest != null && node.version in versions && newest != node.version

    val trimmedVersion: String get() = sanitizeCoordinateInput(versionText)

    /** Whether anything differs from the dependency as declared, which is when Save has something to do. */
    val changed: Boolean
        get() = trimmedVersion != node.version || configuration != (node.scope ?: "implementation") ||
            parsedExclusions != node.exclusions
    val parsedExclusions: List<String>
        get() = exclusionsText.split(',', ' ', '\n', '\t').map { it.trim() }.filter { it.isNotEmpty() }

    init {
        // A local jar/aar has no coordinate, so there are no repository versions to look up.
        if (!node.local) scope.launch {
            loadingVersions = true
            versions = runCatching { backend.deps.availableVersions(moduleName, node.coordinate) }
                .getOrDefault(emptyList())
            loadingVersions = false
        }
        reloadCached()
    }

    fun updateVersion(value: String) { versionText = value }

    fun selectConfiguration(value: String) { configuration = value }

    fun updateExclusions(value: String) { exclusionsText = value }

    /** Delete one downloaded copy from the shared cache, then re-read what is left. */
    fun deleteCached(version: String) {
        scope.launch {
            backend.deps.deleteCachedVersion(node.group, node.name, version)
            reloadCached()
        }
    }

    private fun reloadCached() {
        scope.launch {
            cached = if (showDownloaded) {
                runCatching { backend.deps.cachedVersions(node.group, node.name) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        }
    }
}

@Composable
internal fun rememberEditDependencyState(
    backend: IdeBackend,
    moduleName: String,
    node: UiDependencyNode,
    scope: CoroutineScope = rememberCoroutineScope(),
): EditDependencyState = remember(backend, moduleName, node.coordinate, scope) {
    EditDependencyState(backend, moduleName, node, scope)
}
