package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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
