package dev.ide.core.services

import dev.ide.android.support.AndroidVariants
import dev.ide.android.support.NativeLibraries
import dev.ide.android.support.gms.GoogleServices
import dev.ide.android.support.tools.AarExtractor
import dev.ide.core.EngineContext
import dev.ide.deps.impl.DependencyPartition
import dev.ide.model.impl.rootPath
import dev.ide.vfs.local.fileFor
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import dev.ide.deps.ArtifactKind
import dev.ide.deps.ConflictPolicy
import dev.ide.deps.Repository
import dev.ide.deps.ResolutionResult
import dev.ide.deps.impl.DEFAULT_REPOSITORIES
import dev.ide.deps.impl.MavenDependencyResolver
import dev.ide.deps.impl.ResolverCache
import dev.ide.deps.impl.VariantRequest
import dev.ide.lang.jdt.JdtSourceAnalyzer
import dev.ide.model.BuildSystemId
import dev.ide.model.Coordinate
import dev.ide.model.DependencyScope
import dev.ide.model.Exclusion
import dev.ide.model.LibraryDependency
import dev.ide.model.LibraryKind
import dev.ide.model.LibraryRef
import dev.ide.model.Module
import dev.ide.model.ModuleDependency
import dev.ide.model.ModuleId
import dev.ide.model.PlatformDependency
import dev.ide.model.Project
import dev.ide.model.SdkDependency
import dev.ide.model.module
import dev.ide.model.sanitizeCoordinate
import dev.ide.model.sync.BUILD_FILE_WRITER_EP
import dev.ide.model.sync.BuildFileWriter
import dev.ide.model.sync.WriteOutcome
import dev.ide.model.Library
import dev.ide.model.LibraryVariants
import dev.ide.platform.Disposable
import dev.ide.platform.ProgressReporter
import dev.ide.platform.log.Log
import dev.ide.ui.backend.DepsResolveState
import dev.ide.ui.backend.UiAddResult
import dev.ide.ui.backend.UiArtifactHit
import dev.ide.ui.backend.UiArtifactSearch
import dev.ide.ui.backend.UiDepKind
import dev.ide.ui.backend.UiDepModule
import dev.ide.ui.backend.UiDependencyNode
import dev.ide.ui.backend.UiModuleDeps
import dev.ide.ui.backend.UiRepository
import dev.ide.ui.backend.UiDependencyWarning
import dev.ide.ui.backend.UiUnresolvedDependency
import dev.ide.ui.backend.UiVersionConflict
import dev.ide.vfs.VirtualFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * WORKSPACE-scoped engine service: Maven dependency management — add/resolve/conflict, BOM platforms,
 * one-click Firebase/GMS, local libraries, repositories, module-on-module deps, and the per-project conflict
 * policy. Carved out of [dev.ide.core.IdeServices]. Owns the Maven resolver + the background resolve scope
 * (Disposable: its scope is cancelled when the workspace container disposes). Resolution results are
 * persisted to the model (the LibraryTable), which the build/editor read — so consumers stay decoupled from
 * the resolver. Reaches shared infrastructure (model, prefs, caches) through [EngineContext].
 */
internal class DependencyService(private val ctx: EngineContext) : Disposable {

    /** Per-project settings key (in `.platform/settings.properties`) for the dependency conflict policy. */
    private val CONFLICT_POLICY_PREF = "build.conflictPolicy"

    // ---- dependency management ----

    /**
     * The Maven resolver, caching resolved-deps under the shared caches root when the host supplies one (so
     * every project shares one download store) or the workspace itself otherwise. Downloaded jars/
     * classes-from-aars are wrapped as the store's [VirtualFile]s (which handle any absolute path, in or
     * out of the workspace) so they flow straight into the model's [LibraryTable] →
     * [dev.ide.model.ClasspathSnapshot] → build + analysis, like any other library.
     */
    /** The shared download store (also the resolver's negative cache, cleared on explicit Retry). */
    private val depsCache = ResolverCache(ctx.sharedCachesRoot ?: ctx.store.rootPath)

    private val depsResolver = MavenDependencyResolver(
        cache = depsCache,
        fileFor = { p -> ctx.store.vfs.fileFor(p) },
    )

    /**
     * The JVM-consumer resolver for non-Android (`java-lib` / Kotlin console) modules: it negotiates GMM
     * variants with a [VariantRequest.JVM] request, so a KMP library resolves to its `-jvm` (standard-jvm)
     * variant instead of its `-android` one. Shares the on-disk [depsCache] with [depsResolver] (the disk
     * store keys artifacts by their resolved coordinate, which differs between the two only when the variant
     * redirects to a differently-named platform module, e.g. `foo-android` vs `foo-jvm`, so they never
     * collide). [resolverFor] picks between the two per consuming module.
     */
    private val jvmDepsResolver = MavenDependencyResolver(
        cache = depsCache,
        fileFor = { p -> ctx.store.vfs.fileFor(p) },
        variantRequest = VariantRequest.JVM,
    )

    /** The resolver whose GMM variant selection matches [module]'s target: the Android request for an Android
     *  module (facet or `android-*` type), the JVM request for a plain Java/Kotlin console/library module. */
    private fun resolverFor(module: Module): MavenDependencyResolver =
        if (acceptsAar(module)) depsResolver else jvmDepsResolver

    private val _depsState = MutableStateFlow(DepsResolveState())
    val depsState: StateFlow<DepsResolveState> get() = _depsState

    /** Upper bound on the resolve log kept in [depsState] (the expandable detail in the editor's resolve bar). */
    private val MAX_DEPS_LOG = 300

    /** Append [line] to a resolve log, dropping a consecutive duplicate and capping length so a large
     *  transitive closure can't grow it without bound. */
    private fun appendDepsLog(log: List<String>, line: String?): List<String> {
        if (line.isNullOrBlank() || line == log.lastOrNull()) return log
        val next = log + line
        return if (next.size > MAX_DEPS_LOG) next.subList(
            next.size - MAX_DEPS_LOG, next.size
        ) else next
    }

    private fun depsProgress(): ProgressReporter = object : ProgressReporter {
        override fun report(fraction: Double, message: String?) {
            _depsState.update {
                it.copy(
                    fraction = fraction,
                    message = message ?: it.message,
                    log = appendDepsLog(it.log, message)
                )
            }
        }

        override fun checkCanceled() {}
        override val isCanceled: Boolean get() = false
    }

    /** Like [depsProgress] but leaves the fraction to the caller — the template batch owns the overall
     *  i/size progress while the resolver's per-artifact messages still stream into the message line + log. */
    private fun depsLogProgress(): ProgressReporter = object : ProgressReporter {
        override fun report(fraction: Double, message: String?) {
            if (message != null) _depsState.update {
                it.copy(
                    message = message, log = appendDepsLog(it.log, message)
                )
            }
        }

        override fun checkCanceled() {}
        override val isCanceled: Boolean get() = false
    }

    private val NoProgress = object : ProgressReporter {
        override fun report(fraction: Double, message: String?) {}
        override fun checkCanceled() {}
        override val isCanceled: Boolean get() = false
    }

    // --- deferred template-dependency resolution (project-scoped, started after the project is opened) ---

    /** A project-scoped scope for background resolution, cancelled in [close] (so leaving a project stops it). */
    private val depsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Template-declared deps to resolve after open (e.g. the Compose AAR graph), set by [createProjectAt]. */
    @Volatile
    private var pendingDeps: List<dev.ide.model.template.TemplateDependency> = emptyList()
    private val pendingStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val reconcileStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Fingerprint marker recording the declared-dependency set last fully reconciled — so reconciliation
     *  runs once per dep-set change, not on every open. */
    private val reconcileMarker: java.nio.file.Path get() = ctx.store.rootPath.resolve(".platform/.deps-reconciled")

    private val depsLog = Log.logger("deps")

    /** Why each currently-unresolved declared coordinate failed, from the most recent resolve. The KEY SET is
     *  the authoritative "unresolved declared deps" — populated only from the resolver's
     *  [ResolutionResult.unresolved] (a coordinate it genuinely couldn't fetch), so a variant dep that
     *  resolves without its own artifact is never wrongly listed. Read by [computeUnresolved]/[declaredUnresolved]. */
    private val unresolvedReasons = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Fallback reason when no resolve has run yet this session (e.g. just opened a project with a missing
     *  closure). Still actionable: the user can Retry once the network is back. */
    private val DEFAULT_UNRESOLVED_REASON =
        "Not resolved. Check your internet connection, then tap Retry."

    /** Why each declared coordinate that resolved to NOTHING contributes nothing, keyed by declared library
     *  name, from the most recent resolve ([ResolutionResult.artifactless]). Deliberately separate from
     *  [unresolvedReasons]: nothing failed, so this must not reach the build's unresolved-dependency gate or
     *  keep reconciliation retrying forever. Read by [computeWarnings]. */
    private val artifactlessReasons = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Modules carrying at least one Maven-coordinate library dependency — the reconcilable set. */
    private fun mavenDepModules(): List<Module> = ctx.modules().filter { m ->
        m.dependencies.any { it is LibraryDependency && parseCoordinate(it.library.name) != null }
    }

    /** Fingerprint of the declared library-dependency set (the reconcile marker's contents). Two resolver
     *  versions are folded in so that bumping either invalidates every marker → a one-time reconcile re-resolves
     *  on the next open: the AAR-explosion layout (a change to WHAT the resolver unpacks from an AAR, e.g. its
     *  `res/`, re-extracting any stale exploded dir that would otherwise be reused missing its resources), and
     *  the graph semantics (a change to WHICH artifacts the same declared set resolves to, e.g. honouring a
     *  managed `provided` scope, where a project resolved under the old rules keeps the wrong closure). */
    private fun reconcileFingerprint(mods: List<Module>): String =
        "v=${dev.ide.deps.impl.AAR_EXPLODE_VERSION}\n" +
            "g=${dev.ide.deps.impl.RESOLVER_GRAPH_VERSION}\n" +
            // WHERE a dependency resolves from is as much a part of the resolved picture as WHAT is declared:
            // the same coordinate against a different repository set is a different resolve. Without this, a
            // project whose declared set hadn't changed kept its "already reconciled" marker after a repo was
            // added, so the re-walk was skipped and the new repository was never consulted. Order is included,
            // not sorted — repositories are searched in order, so a reorder is a real change.
            "repos=${currentRepositories().joinToString(",") { it.url.trimEnd('/') }}\n" +
            mods.flatMap { m ->
                m.dependencies.filterIsInstance<LibraryDependency>()
                    .map { "${m.id.value}|${it.library.name}|${it.variant ?: ""}" }
            }.sorted().joinToString("\n")

    /** Record that the current declared set has been fully resolved, so the next open skips the re-walk. */
    private fun markReconciled(fingerprint: String) = runCatching {
        java.nio.file.Files.createDirectories(reconcileMarker.parent)
        reconcileMarker.writeText(fingerprint)
    }

    /** Sidecar mirroring the last resolve's unresolved declared coordinates (name → reason). The in-memory
     *  [unresolvedReasons] is the authoritative verdict but starts empty each session, so without this a
     *  project opened with a known-bad closure would show "unresolved symbol" errors with a blank resolve bar
     *  until the background reconcile re-failed. Persisting it lets the banner appear the instant such a
     *  project opens, before any resolve runs (seeded into [unresolvedReasons] by [loadPersistedUnresolved]). */
    private val unresolvedMarker: java.nio.file.Path get() = ctx.store.rootPath.resolve(".platform/.deps-unresolved")

    /** Persist the currently-displayed unresolved set ([computeUnresolved], so it's already declared-filtered:
     *  a removed dep's stale reason drops out). Deletes the sidecar when nothing is unresolved, so a healthy
     *  project carries no banner state. Called wherever the verdict changes: every resolve via
     *  [recordResolveReasons], and the remove/refresh path via [publishDependencyHealth]. */
    private fun persistUnresolved() = runCatching {
        val byName = computeUnresolved()
            .associate { it.coordinate to it.reason.replace('\t', ' ').replace('\n', ' ') }
        if (byName.isEmpty()) {
            java.nio.file.Files.deleteIfExists(unresolvedMarker)
        } else {
            java.nio.file.Files.createDirectories(unresolvedMarker.parent)
            unresolvedMarker.writeText(byName.entries.joinToString("\n") { "${it.key}\t${it.value}" })
        }
    }

    /** Seed [unresolvedReasons] from the sidecar at open, so the first [publishDependencyHealth] reflects the
     *  last-known unresolved set immediately. A still-broken closure keeps its banner; a since-healed one is
     *  cleared by the reconcile that always runs when unresolved deps were persisted (its marker is absent in
     *  that case, so it isn't gated). Best-effort: a missing/garbled sidecar just means "nothing seeded". */
    private fun loadPersistedUnresolved() = runCatching {
        if (!java.nio.file.Files.exists(unresolvedMarker)) return@runCatching
        unresolvedMarker.readText().lineSequence().forEach { line ->
            val tab = line.indexOf('\t')
            if (tab > 0) unresolvedReasons[line.substring(0, tab)] = line.substring(tab + 1)
        }
    }

    init {
        // Seed the last session's unresolved verdict so an open with a bad closure shows its banner at once.
        loadPersistedUnresolved()
    }

    // --- dependency-health (resolved vs unresolved) error state ----------------------------------

    /** True if any resolved library's jar is missing on disk (a cleared cache / partial write) — the signal
     *  that a "reconciled" marker is stale and the closure must be re-resolved. Variant-safe: it inspects the
     *  libraries that actually exist, never a declared coordinate that legitimately has no library of its own. */
    private fun hasMissingLibraryFiles(): Boolean {
        val tables =
            listOf(ctx.store.workspace.libraryTable) + ctx.store.workspace.projects.map { it.libraryTable }
        return tables.flatMap { it.libraries }.any { lib ->
            lib.classesRoots.any {
                runCatching { !Files.exists(Paths.get(it.path)) }.getOrDefault(
                    true
                )
            }
        }
    }

    /** The declared Maven coordinates of [module] the LAST resolve could not resolve (the build-blocking set).
     *  Driven by the resolver's own verdict ([unresolvedReasons] ← [ResolutionResult.unresolved]), NOT by
     *  per-coordinate library presence: a Gradle-variant dependency (e.g. `androidx.compose.ui:ui`, whose code
     *  ships in `ui-android`) resolves with no library of its own and must NOT be treated as unresolved. */
    fun declaredUnresolved(module: Module): List<String> =
        module.dependencies.filterIsInstance<LibraryDependency>().map { it.library.name }
            .filter { unresolvedReasons.containsKey(it) }

    /** Every unresolved declared dependency across the workspace, with its module + best-effort reason. */
    private fun computeUnresolved(): List<UiUnresolvedDependency> = ctx.modules().flatMap { m ->
        declaredUnresolved(m).map { coord ->
            UiUnresolvedDependency(
                m.name, coord, unresolvedReasons[coord] ?: DEFAULT_UNRESOLVED_REASON
            )
        }
    }

    /** Every declared dependency across the workspace that resolved to nothing useful, with its module. */
    private fun computeWarnings(): List<UiDependencyWarning> = ctx.modules().flatMap { m ->
        m.dependencies.filterIsInstance<LibraryDependency>().map { it.library.name }
            .mapNotNull { coord -> artifactlessReasons[coord]?.let { UiDependencyWarning(m.name, coord, it) } }
    }

    /** Publish the current dependency-health into [depsState] (the persistent project error state), and mirror
     *  it to the sidecar so the next open can show the banner before re-resolving. */
    private fun publishDependencyHealth() {
        val unresolved = computeUnresolved()
        _depsState.update { it.copy(unresolved = unresolved, warnings = computeWarnings()) }
        persistUnresolved()
    }

    /** Heuristic reason for an unresolved coordinate, from one resolve's outcome: nothing resolved at all
     *  reads as a connectivity failure; a partial resolve points at the coordinate/repository. */
    private fun unresolvedReasonFor(anyResolved: Boolean): String =
        if (!anyResolved) "Couldn't reach the repositories. Check your internet connection, then tap Retry."
        else "Couldn't download from the configured repositories. Check the version/coordinate or your connection, then tap Retry."

    /** Fold one module-graph resolve into [unresolvedReasons], keyed by declared library NAME. A declared
     *  coordinate is unresolved IFF the resolver itself reported it in [ResolutionResult.unresolved] (a POM
     *  or download that genuinely failed). A coordinate that resolved without an artifact of its own (a
     *  Gradle variant like `compose.ui:ui` → `ui-android`) is NOT in `unresolved`, so it is correctly cleared
     *  — the previous "is its own artifact in `resolved`" test wrongly flagged such variants. */
    private fun recordResolveReasons(
        declared: List<Pair<String, Coordinate>>, result: ResolutionResult
    ) {
        val failedGAs = result.unresolved.map { "${it.group}:${it.name}" }.toSet()
        val anyResolved = result.resolved.isNotEmpty()
        for ((name, c) in declared) {
            if ("${c.group}:${c.name}" in failedGAs) unresolvedReasons[name] =
                unresolvedReasonFor(anyResolved)
            else unresolvedReasons.remove(name)
        }
        // A declaration that resolved to no artifact and no transitives: a warning, not a failure, so it
        // rides its own channel. Keyed by declared library name, like the reasons above.
        val artifactless = result.artifactless.associateBy { "${it.coordinate.group}:${it.coordinate.name}" }
        for ((name, c) in declared) {
            val hit = artifactless["${c.group}:${c.name}"]
            if (hit != null) artifactlessReasons[name] = hit.reason else artifactlessReasons.remove(name)
        }
        // Mirror the fresh verdict to disk so the banner survives a restart and shows before any re-resolve.
        persistUnresolved()
    }


    /**
     * Heal stale/incomplete persisted dependency closures in the background, once per open. A project's
     * `libraries.json` can hold an INCOMPLETE closure: an artifact that failed to download during the
     * original resolve was historically dropped silently, so e.g. base `androidx.activity:activity`
     * (`ComponentActivity`'s home) could be absent from `activity-compose`'s closure, and nothing
     * re-resolved on open — completion then can't resolve the type. This re-resolves each declared Maven
     * dependency (cache-first, so cheap when already healthy) and rebuilds any closure that differs from a
     * fully-successful fresh resolve. Bounded by a fingerprint marker so the graph isn't re-walked on every
     * open; only marks done when *every* dependency resolved completely, so an offline open retries next
     * time instead of locking in a partial state. Never clobbers a good closure with an incomplete one.
     */
    fun startDependencyReconciliation() {
        if (!reconcileStarted.compareAndSet(false, true)) {
            depsLog.info("reconcile: already started this session → skip"); return
        }
        val mods = mavenDepModules()
        if (mods.isEmpty()) {
            depsLog.info("reconcile: no modules with Maven deps → skip"); return
        }
        val fingerprint = reconcileFingerprint(mods)
        // Trust the marker only when the declared deps are ACTUALLY satisfied on disk. A marker can go stale
        // (the dep cache was cleared, a partial write) — then the closure is missing yet the marker says
        // "done", so reconciliation must re-resolve despite it or the project never heals.
        if (runCatching { reconcileMarker.readText() }.getOrNull() == fingerprint && !hasMissingLibraryFiles()) {
            depsLog.info("reconcile: ${mods.size} module(s) already reconciled, all present → skip")
            return
        }
        depsLog.info("reconcile: ${mods.size} module(s) with Maven deps → resolving")

        depsScope.launch {
            // The reconcile is a background heal. It does NOT pre-show the resolve bar: a re-walk that's fully
            // served from the disk cache (the common reopen case) should be invisible. [reconcileProgress]
            // flips `resolving` on only when the resolver reports a real network download, so the bar appears
            // strictly when something is actually being fetched (honest progress).
            try {
                var changedAny = false
                var allComplete = true
                var anyRetriable = false
                for (m in mods) {
                    // finalize=false: defer the one save/invalidate/reindex to after the whole batch.
                    val asm = runCatching {
                        assembleModuleClasspath(
                            m, reconcileProgress(), finalize = false
                        )
                    }.onFailure { depsLog.warn("reconcile ${m.name} aborted: ${it.javaClass.simpleName}: ${it.message}") }
                        .getOrNull()
                    if (asm == null || asm.unresolved.isNotEmpty()) allComplete =
                        false // partial → maybe retry next open
                    // An aborted module (exception) is treated as transient → keep retrying.
                    if (asm == null || asm.retriable) anyRetriable = true
                    if (asm?.changed == true) changedAny = true
                }
                if (changedAny) {
                    // Publish rather than invalidate directly: resolution artifacts (libraries.json, jars)
                    // are all on disk now, and the hub's LibrariesChanged reaction runs the coalesced
                    // invalidate + re-sync (and feeds the out-of-process engines' hints).
                    ctx.store.save(); ctx.events.librariesChanged()
                }
                // Mark reconciled when fully resolved OR when the only failures are hard 404s (not transient):
                // re-walking won't help those, so don't re-resolve every open. A genuine offline/transient
                // failure leaves the marker absent, so the next open retries — preserving offline auto-recovery.
                if (allComplete || !anyRetriable) markReconciled(fingerprint)
            } finally {
                // Clear the resolving flag and refresh the project error state from what's now on disk
                // (reasons stamped during the resolves), so any genuinely-unresolved dep keeps its banner.
                _depsState.update {
                    it.copy(resolving = false, message = "", unresolved = computeUnresolved(), warnings = computeWarnings())
                }
            }
        }
    }

    /** Progress for the background reconcile: shows the resolve bar ONLY once the resolver reports real activity
     *  (its messages are non-null only for a real walk/fetch — see [MavenDependencyResolver]); a fully-cached
     *  re-walk that produces no message keeps the bar hidden. A message flips [DepsResolveState.resolving] on;
     *  the byte-level [fraction] (reported with a null message during a download) then advances the bar so it's
     *  a real determinate download bar rather than a blank spinner. A null message never shows the bar on its
     *  own — it only moves one already surfaced by a message. */
    private fun reconcileProgress(): ProgressReporter = object : ProgressReporter {
        override fun report(fraction: Double, message: String?) {
            val inRange = fraction in 0.0..1.0
            if (message != null) {
                _depsState.update {
                    it.copy(
                        resolving = true,
                        message = message,
                        fraction = if (inRange) fraction else it.fraction,
                        log = appendDepsLog(it.log, message),
                    )
                }
            } else if (inRange) {
                _depsState.update { it.copy(fraction = fraction) }
            }
        }

        override fun checkCanceled() {}
        override val isCanceled: Boolean get() = false
    }

    private data class ModuleAssembly(
        val changed: Boolean, val unresolved: List<Coordinate>, val resolvedCount: Int,
        /** True if a failure was transient (network) rather than a hard 404 — see [ResolutionResult.retriable].
         *  When false, re-walking on the next open won't help, so the reconcile marker can be written despite
         *  the unresolved entries (negative cache + explicit Retry recover the hard-404 case). */
        val retriable: Boolean = false,
    )

    /**
     * Resolve a module's ENTIRE declared Maven-dependency set as ONE graph (not each dependency in isolation),
     * so conflict resolution spans the whole graph: one version per `group:name`, and a transitive that only a
     * superseded version pulled in is pruned — exactly what `gradle`/`maven` produce. The single unified closure
     * is partitioned back across the declared dependencies (each artifact assigned to the first declarer, in
     * order, whose `dependsOn` chain reaches it), so the per-library model is preserved while the UNION of the
     * libraries is precisely the whole-graph closure — no duplication, no independent-resolution drift. A
     * library is rewritten only when its partition actually changes; a dependency whose primary didn't resolve
     * (offline) is left intact rather than emptied. Returns the unresolved coordinates so a partial resolve is
     * surfaced and never treated as complete.
     */
    private suspend fun assembleModuleClasspath(
        module: Module, progress: ProgressReporter, finalize: Boolean
    ): ModuleAssembly {
        val libDeps = module.dependencies.filterIsInstance<LibraryDependency>().mapNotNull { dep ->
            parseInputCoordinate(dep.library.name)?.let {
                Triple(
                    dep.library.name, it, dep.exclusions
                )
            }
        }.distinctBy { it.first }
        val directs = libDeps.map { it.first to it.second }
        if (directs.isEmpty()) return ModuleAssembly(false, emptyList(), 0)

        // Per-declaration exclusions, keyed by the (parsed) coordinate the resolver is seeded with, so each
        // declaration's excludes prune only its own subtree (Gradle/Maven per-declaration semantics).
        val exclusions =
            libDeps.filter { it.third.isNotEmpty() }.associate { it.second to it.third }
        val result = resolverFor(module).resolve(
            directs.map { it.second },
            currentRepositories(),
            conflictPolicy,
            progress,
            platforms = declaredPlatforms(module),
            exclusions = exclusions,
        )
        // Keyed by the FULL coordinate (classifier included), so a declaration naming a secondary artifact
        // reads its own kind rather than a sibling classifier's.
        val byCoordinate = result.resolved.associateBy { it.coordinate }
        val byGa = result.resolved.associateBy { it.coordinate.group to it.coordinate.name }
        // A build variant's declaration (`releaseImplementation`) is claimed against its own variant's share only.
        val variants = module.dependencies.filterIsInstance<LibraryDependency>().associate { it.library.name to it.variant }
        val partition = DependencyPartition.partition(directs, result.resolved, variants)
        // Stamp a why-it-failed on each declared coordinate that didn't resolve (cleared if it did), so the
        // project error state can explain itself; keyed by the declared library name.
        recordResolveReasons(directs, result)
        // "unresolved" = what the resolver itself couldn't resolve, NOT a declared coord with an empty
        // partition (a Gradle-variant dep is shared with an earlier declarer and resolves fine).
        val failedGAs = result.unresolved.map { "${it.group}:${it.name}" }.toSet()
        val unresolvedDeclared =
            directs.filter { (_, c) -> "${c.group}:${c.name}" in failedGAs }.map { it.first }
        depsLog.info(
            "assemble ${module.name}: ${directs.size} declared, ${result.resolved.size} resolved" + if (unresolvedDeclared.isNotEmpty()) ", UNRESOLVED ${unresolvedDeclared.joinToString()}" else "",
        )

        var changed = false
        // Each module's resolution gets its own table entry, so two modules declaring one coordinate (on two
        // platforms, or with different shares of their graphs) cannot overwrite each other (see LibraryVariants).
        for ((declaredName, coord) in directs) {
            val libName = LibraryVariants.scopedName(declaredName, module.id.value)
            val artifacts = partition[declaredName].orEmpty()
            // Primary didn't resolve (offline) → keep any existing closure. A primary that resolved with an empty
            // share (an earlier declaration reached all of it) still gets its entry, written empty: it shadows a
            // shared entry from before entries were per module, which may hold another module's closure, or
            // another platform's.
            if (artifacts.isEmpty() && "${coord.group}:${coord.name}" in failedGAs) continue
            val freshClasses = artifacts.flatMap { listOf(it.classesRoot.path) + it.extraClassesRoots.map { r -> r.path } }.toSet()
            // The whole closure's `-sources.jar`s — direct AND transitive — so go-to-source, real parameter
            // names, and javadoc/KDoc resolve for every type the library can reach, not just the declared
            // coordinate. (`sourceAttachments` → JdtSourceAnalyzer's resolver + the source-doc index.) Included
            // in the up-to-date check so an existing library whose classes already match but is missing the
            // transitive sources (the prior behavior, or an offline first resolve) heals on reconcile.
            val freshSources = artifacts.mapNotNull { it.sourcesRoot?.path }.toSet()
            val existing = findLibrary(libName)
            if (existing?.classesRoots?.map { it.path }
                    ?.toSet() == freshClasses && existing.sourcesRoots.map { it.path }
                    .toSet() == freshSources) continue // already correct
            val primary = byCoordinate[coord] ?: byGa[coord.group to coord.name]
            ctx.store.workspace.libraryTable.create(libName).apply {
                kind = if (primary?.kind == ArtifactKind.AAR) LibraryKind.AAR else LibraryKind.JAR
                artifacts.forEach { a ->
                    addClassesRoot(a.classesRoot)
                    a.extraClassesRoots.forEach { addClassesRoot(it) }
                    a.sourcesRoot?.let { addSourcesRoot(it) }
                }
                commit()
            }
            changed = true
        }
        if (changed && finalize) {
            ctx.store.save(); ctx.events.librariesChanged()
        }
        return ModuleAssembly(changed, result.unresolved, result.resolved.size, retriable = result.retriable)
    }

    /**
     * Persist a change to a module's DECLARED dependencies (→ `module.toml`), right after the model commit
     * that made it.
     *
     * The declared set is the durable source of truth and has to reach disk on its own: [assembleModuleClasspath]
     * saves only when the LIBRARY TABLE changed, and a declaration can change without changing any library —
     * [DependencyPartition.partition] claims each artifact for the FIRST declarer that reaches it, so a
     * coordinate an earlier declarer already pulls in transitively (`kotlinx-coroutines-core` under almost any
     * Kotlin dependency) gets an empty partition and rewrites nothing. Leaning on that save left an edit in
     * memory only, and the next open read the old declaration back.
     */
    private fun persistDeclaredDependencies() = ctx.store.save()

    /**
     * Resolve the template's declared dependencies in the background — started by the host **once the project
     * is open** (not during creation), so a large/slow closure never blocks creation and the user can use the
     * rest of the app while it streams in.
     *
     * The declarations themselves are NOT written here — [createProjectAt] already persisted them to
     * `module.toml` (the source of truth for what the project requires), independent of resolution. This step
     * only assembles the declared set into `libraries.json`, as ONE whole-graph resolve per affected module
     * (transitives conflict-resolved across the whole graph, like gradle/maven). A module that fails to
     * resolve fully keeps its declarations intact, so the next open's [startDependencyReconciliation] retries
     * it — a transient (offline) failure never silently drops a declared dependency. Idempotent; progress is
     * published on [depsState] (the same flow the Dependencies screen and the editor's resolve bar observe).
     */
    fun startPendingDependencyResolution() {
        val deps = pendingDeps
        depsLog.info("startPendingDependencyResolution: ${deps.size} pending template dep(s)${if (deps.isEmpty()) " → reconcile" else ""}")
        // No template deps to resolve (the normal case for an already-created project that's just been
        // opened) → instead reconcile the persisted closures, which heals an incomplete one baked by an
        // earlier partial resolve (see [startDependencyReconciliation]).
        if (deps.isEmpty()) {
            // Reflect the persisted library state immediately (so a project opened with a missing closure
            // shows the error banner at once), then heal/refine in the background.
            // The banner state at once (it is computed in memory), and everything that touches the disk in the
            // background: the editor screen calls this from the UI thread each time it opens, and the sidecar
            // write and the reconcile's stat of every library file held it there.
            _depsState.update { it.copy(unresolved = computeUnresolved(), warnings = computeWarnings()) }
            depsScope.launch {
                persistUnresolved()
                // Heal local libraries first, so the reconcile's "any library file missing?" check doesn't see a
                // stale local entry and re-walk the whole Maven closure on every open.
                if (localHealStarted.compareAndSet(false, true)) {
                    if (runCatching { healLocalLibraries() }.getOrDefault(false)) publishDependencyHealth()
                }
                startDependencyReconciliation()
            }
            return
        }
        if (!pendingStarted.compareAndSet(false, true)) return
        pendingDeps = emptyList()
        val moduleNames = deps.map { it.module }.distinct()
        depsScope.launch {
            _depsState.value = DepsResolveState(
                resolving = true,
                message = "Resolving project dependencies…",
                fraction = 0.0,
                log = listOf("Resolving project dependencies…")
            )
            var changedAny = false
            var allComplete = true
            var anyRetriable = false
            try {
                moduleNames.forEachIndexed { i, name ->
                    val module = ctx.modules().firstOrNull { it.name == name } ?: return@forEachIndexed
                    _depsState.update {
                        val m = "Resolving dependencies for $name  (${i + 1}/${moduleNames.size})"
                        it.copy(
                            message = m,
                            fraction = i.toDouble() / moduleNames.size,
                            log = appendDepsLog(it.log, m)
                        )
                    }
                    // finalize=false: defer the save/invalidate/reindex; do it once after the whole batch.
                    // depsLogProgress streams the resolver's per-artifact detail into the log.
                    val asm = runCatching {
                        assembleModuleClasspath(module, depsLogProgress(), finalize = false)
                    }.onFailure { depsLog.warn("pending resolve $name aborted: ${it.javaClass.simpleName}: ${it.message}") }
                        .getOrNull()
                    if (asm == null || asm.unresolved.isNotEmpty()) allComplete = false
                    if (asm == null || asm.retriable) anyRetriable = true
                    if (asm?.changed == true) changedAny = true
                }
                if (changedAny) {
                    ctx.store.save()
                    ctx.events.librariesChanged()
                }
                // Mark the declared set reconciled when it resolved completely OR the only failures are hard
                // 404s (not transient): a transient/offline partial leaves the marker absent so the next open
                // retries, while a permanent miss won't trigger a futile re-walk every open.
                if (allComplete || !anyRetriable) markReconciled(reconcileFingerprint(mavenDepModules()))
            } finally {
                // Publish the final dependency-health alongside resolving=false: any dep that didn't resolve
                // stays as the persistent error state (with the reason recorded during the resolve).
                _depsState.update {
                    it.copy(
                        resolving = false,
                        fraction = 1.0,
                        message = "Dependencies resolved",
                        log = appendDepsLog(it.log, "Dependencies resolved"),
                        unresolved = computeUnresolved(),
                        warnings = computeWarnings(),
                    )
                }
            }
        }
    }

    /**
     * Re-attempt resolving every declared dependency — the action behind the editor's unresolved-deps banner.
     * Re-walks each declared Maven dependency cache-first, rebuilds `libraries.json`, and refreshes the
     * [depsState] error state, so a project that failed to resolve (offline) recovers once the network is
     * back, without reopening. Always runs (unlike the once-per-open background paths).
     */
    suspend fun retryDependencyResolution() {
        // Explicit user retry: forget every recorded absence so known-missing artifacts (and absent sources)
        // are re-probed — the user may have just added the repo that carries them, or come back online. This
        // used to clear only the on-disk 404s, leaving the resolvers' in-memory "no POM" memos to keep the
        // retry off the network for the rest of the session.
        forgetNegativeResolutionCaches()
        runCatching { healLocalLibraries() }
        val mods = mavenDepModules()
        depsLog.info("retryDependencyResolution: ${mods.size} module(s) with Maven deps")
        if (mods.isEmpty()) {
            publishDependencyHealth(); return
        }
        _depsState.value = DepsResolveState(
            resolving = true,
            message = "Resolving project dependencies…",
            fraction = 0.0,
            log = listOf("Retrying dependency resolution…"),
        )
        var changedAny = false
        var allComplete = true
        var anyRetriable = false
        try {
            mods.forEachIndexed { i, m ->
                _depsState.update {
                    val msg = "Resolving dependencies for ${m.name}  (${i + 1}/${mods.size})"
                    it.copy(
                        message = msg,
                        fraction = i.toDouble() / mods.size,
                        log = appendDepsLog(it.log, msg)
                    )
                }
                val asm = runCatching {
                    assembleModuleClasspath(m, depsLogProgress(), finalize = false)
                }.onFailure { depsLog.warn("retry resolve ${m.name} aborted: ${it.javaClass.simpleName}: ${it.message}") }
                    .getOrNull()
                if (asm == null || asm.unresolved.isNotEmpty()) allComplete = false
                if (asm == null || asm.retriable) anyRetriable = true
                if (asm?.changed == true) changedAny = true
            }
            if (changedAny) {
                ctx.store.save(); ctx.events.librariesChanged()
            }
            // As elsewhere: a transient failure leaves the marker absent (retry next open); a hard-404-only
            // result is marked so it won't re-walk every open (the user can Retry again to force a re-probe).
            if (allComplete || !anyRetriable) markReconciled(reconcileFingerprint(mavenDepModules()))
        } finally {
            _depsState.update {
                it.copy(
                    resolving = false,
                    fraction = 1.0,
                    message = "Dependencies resolved",
                    log = appendDepsLog(it.log, "Dependencies resolved"),
                    unresolved = computeUnresolved(),
                    warnings = computeWarnings(),
                )
            }
        }
    }

    /**
     * Persist the template's declared Maven dependencies into the model (→ `module.toml`) at creation, so the
     * declared set is the durable source of truth INDEPENDENT of resolution. Resolution (→ `libraries.json`)
     * runs later in the background ([startPendingDependencyResolution]); a resolution failure no longer drops
     * the declaration — it stays declared and the next open's reconciliation retries it. Dedup-guarded so a
     * dep the template's [generate] (or [ensureKotlinStdlib]) already declared isn't doubled.
     */
    private fun declareTemplateDependencies(deps: List<dev.ide.model.template.TemplateDependency>) {
        if (deps.isEmpty()) return
        var changed = false
        for ((moduleName, forModule) in deps.groupBy { it.module }) {
            val module = ctx.modules().firstOrNull { it.name == moduleName } ?: continue
            val project = ctx.projectOf(module) ?: continue
            val toAdd = forModule.filter { d ->
                module.dependencies.none { it is LibraryDependency && it.library.name == d.coordinate }
            }
            if (toAdd.isEmpty()) continue
            project.beginModification().apply {
                toAdd.forEach { d ->
                    module(module.id).addDependency(
                        LibraryDependency(LibraryRef(d.coordinate), parseScope(d.scope))
                    )
                }
                commit()
            }
            changed = true
        }
        if (changed) ctx.store.save()
    }

    /**
     * `natives` when [coordinate] addresses a per-ABI native artifact of an ANDROID module
     * (`com.badlogicgames.gdx:gdx-platform:1.14.2:natives-arm64-v8a`), else null to keep the caller's scope.
     *
     * Such a jar holds one bare `.so` and defines no class, so on a classpath it compiles against nothing,
     * dexes to nothing and packages nothing: the app builds clean and dies on `System.loadLibrary`. There is
     * no configuration other than `natives` where the declaration does anything, and the add flow offers
     * `implementation` first, so the scope is corrected here rather than left to fail silently at run time.
     *
     * Android only. A JVM module DOES consume such a jar from its runtime classpath, since a desktop loader
     * extracts the library out of the classpath itself.
     */
    private fun nativesScopeFor(moduleName: String, coordinate: String): String? {
        val classifier = parseInputCoordinate(coordinate)?.classifier?.takeIf { it.isNotBlank() } ?: return null
        if (NativeLibraries.abiFromClassifier(classifier) == null) return null
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return null
        if (!acceptsAar(module)) return null
        return scopeLabel(DependencyScope.NATIVES)
    }

    /** A module can consume an Android archive (`.aar`) iff it's an Android module — facet or type. */
    private fun acceptsAar(module: Module): Boolean =
        module.facets.get(dev.ide.android.support.AndroidFacet.KEY) != null || module.type.id.startsWith(
            "android"
        )

    private fun aarReason(module: Module): String =
        "Android archives (.aar) need an Android module; '${module.name}' is a ${module.type.displayName.lowercase()}"

    private fun parseCoordinate(name: String): Coordinate? =
        Coordinate.parseOrNull(name)?.takeIf { it.version.isNotBlank() }

    /**
     * Parse a user-entered dependency coordinate. Accepts:
     *  - `group:name:version` — a full coordinate.
     *  - `group:name:version:classifier`: a SECONDARY artifact of that module (the Gradle four-part
     *    notation), which for some modules is the only artifact there is: `gdx-platform` publishes no main
     *    jar, only `natives-arm64-v8a`, `natives-armeabi-v7a`, … Dropping the fourth segment resolved the
     *    declaration to nothing at all.
     *  - `group:name` (2nd segment NOT version-like) — the versionless form, whose version an imported
     *    platform BOM fills in at resolve time (blank version here).
     *  - `name:version` (2nd segment version-like, e.g. `kotlinx-coroutines-core:1.10.2`) — a real version
     *    with the group omitted; the blank group is inferred from a repository search at resolve time.
     */
    private fun parseInputCoordinate(name: String): Coordinate? =
        sanitizeCoordinate(name).split(":").let {
            when {
                it.size == 2 && looksLikeVersion(it[1]) -> Coordinate("", it[0], it[1])
                it.size == 2 -> Coordinate(it[0], it[1], "")
                it.size == 3 -> Coordinate(it[0], it[1], it[2])
                it.size == 4 && it.none(String::isBlank) -> Coordinate(it[0], it[1], it[2], it[3])
                else -> null
            }
        }

    /** A coordinate segment "looks like a version" when it starts with a digit (`1.10.2`, `2.0.0-alpha01`) —
     *  the cue that a 2-part `a:b` is `name:version` (group omitted) rather than a versionless `group:name`. */
    private fun looksLikeVersion(s: String): Boolean = s.isNotEmpty() && s[0].isDigit()

    /** Resolve the Maven group for a `name:version` coordinate the user typed without its group (e.g.
     *  `kotlinx-coroutines-core:1.10.2`), by searching the repositories for an artifact whose name matches
     *  exactly (Central preferred, then Google Maven). Returns the completed `group:name:version`, or null
     *  when no matching artifact is found. */
    private suspend fun inferGroup(name: String, version: String): Coordinate? {
        val hit = runCatching { depsResolver.search(name) }.getOrDefault(emptyList())
            .firstOrNull { it.coordinate.name.equals(name, ignoreCase = true) } ?: return null
        return Coordinate(hit.coordinate.group, name, version)
    }

    /** The BOM coordinates [module] imports as platforms — the version source for its versionless deps. */
    private fun declaredPlatforms(module: Module): List<Coordinate> =
        module.dependencies.filterIsInstance<PlatformDependency>().map { it.bom }

    /**
     * The workspace library name for a local file called [fileName] whose classes roots are [rootPaths]: the
     * file name itself, unless a workspace library of that name already holds DIFFERENT files, in which case
     * the first free `name (2).ext`, `name (3).ext`, … A library already registered for these exact files keeps
     * its name, so adding the same file to a second module shares the one library.
     */
    private fun localLibraryName(fileName: String, rootPaths: List<String>): String {
        val table = ctx.store.workspace.libraryTable
        val stem = fileName.substringBeforeLast('.')
        val ext = fileName.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var n = 1
        while (true) {
            val candidate = if (n == 1) fileName else "$stem ($n)$ext"
            val existing = table.byName(candidate) ?: return candidate
            if (existing.classesRoots.map { it.path } == rootPaths) return candidate
            n++
        }
    }

    /** [name]'s table entry as [module] resolved it, else the shared one (see LibraryVariants). */
    private fun findLibrary(module: Module, name: String): Library? =
        LibraryVariants.lookupOrder(name, module.id.value).firstNotNullOfOrNull { findLibrary(it) }

    private fun findLibrary(name: String) = ctx.store.workspace.libraryTable.byName(name)
        ?: ctx.store.workspace.projects.firstNotNullOfOrNull { it.libraryTable.byName(name) }

    private fun scopeLabel(scope: DependencyScope): String = scope.id

    /** The scope a UI configuration chip (or an API caller's label) names. The spellings below are matched
     *  loosely because they arrive from several places; anything else is looked up among the registered
     *  scopes by configuration id then persisted name, so a plugin-defined one resolves to the real scope
     *  with its real classpath semantics instead of being silently read as `implementation`. */
    private fun parseScope(label: String): DependencyScope =
        when (label.lowercase().replace("_", "").replace("-", "")) {
            "api" -> DependencyScope.API
            "compileonly" -> DependencyScope.COMPILE_ONLY
            "runtimeonly" -> DependencyScope.RUNTIME_ONLY
            "testimplementation", "test" -> DependencyScope.TEST_IMPLEMENTATION
            "natives" -> DependencyScope.NATIVES
            else -> DependencyScope.byId(label)
                ?: DependencyScope.registered().firstOrNull { it.name == label }
                ?: DependencyScope.IMPLEMENTATION
        }

    /** Dependency-declaring modules + their build system + AAR compatibility (the screen's module switcher). */
    fun dependencyModules(): List<UiDepModule> = ctx.modules().map { m ->
        UiDepModule(
            name = m.name,
            buildSystem = ctx.projectOf(m)?.buildSystemId?.value ?: "native",
            acceptsAar = acceptsAar(m),
            dependencyCount = m.dependencies.count { it is LibraryDependency },
        )
    }

    /**
     * Resolve [moduleName]'s full dependency picture: declared entries, the transitive graph (from the
     * resolver's `dependsOn` edges), version conflicts, cycles, and per-artifact compatibility. Network
     * resolution is cached on disk; on failure it degrades to declared-only with everything unresolved.
     */
    suspend fun moduleDependencies(moduleName: String): UiModuleDeps? {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return null
        val accepts = acceptsAar(module)
        val buildSystem = ctx.projectOf(module)?.buildSystemId?.value ?: "native"

        // Declared library coordinates → resolve them together so cross-dep version conflicts surface.
        val declaredGAs = LinkedHashSet<String>()
        val scopeByGa = HashMap<String, DependencyScope>()
        val externalCoords = ArrayList<Coordinate>()
        // Per-declaration exclusions, keyed by the seeded coordinate — passed to resolve so the displayed
        // tree reflects exclusions (an excluded transitive is pruned from the closure, not shown as a node).
        val exclusionsByCoord = HashMap<Coordinate, List<Exclusion>>()
        for (entry in module.dependencies) if (entry is LibraryDependency) {
            parseCoordinate(entry.library.name)?.let { c ->
                val ga = "${c.group}:${c.name}"
                declaredGAs += ga
                scopeByGa[ga] = entry.scope
                externalCoords += c
                if (entry.exclusions.isNotEmpty()) exclusionsByCoord[c] = entry.exclusions
            }
        }

        val result = if (externalCoords.isEmpty()) null else {
            _depsState.value =
                DepsResolveState(resolving = true, message = "Resolving ${module.name}…")
            try {
                resolverFor(module).resolve(
                    externalCoords,
                    currentRepositories(),
                    conflictPolicy,
                    depsProgress(),
                    platforms = declaredPlatforms(module),
                    exclusions = exclusionsByCoord,
                )
            } catch (cancel: CancellationException) {
                // The screen's resolve is cancelled whenever the pane leaves composition or reloads (adding a
                // dependency, enabling a Hilt/Room processor, tapping refresh). Rethrow instead of swallowing:
                // the caller's `LaunchedEffect` then simply dies, leaving the last good model on screen. Turning
                // cancellation into a RESULT here published a graph-less model, which the loop below read as
                // "every declared dependency is unresolved": a red "N unresolved" banner listing the whole
                // module, with nothing actually wrong.
                throw cancel
            } catch (e: Exception) {
                depsLog.warn("moduleDependencies(${module.name}) resolve failed: ${e.javaClass.simpleName}: ${e.message}")
                null
            } finally {
                _depsState.update { s -> s.copy(resolving = false) }
            }
        }
        // Whether a resolve actually produced a graph. When it didn't (it failed above, or there was nothing to
        // resolve), the absence of a node proves nothing about a declared coordinate, so the display falls back
        // to the authoritative verdict (the one the resolver recorded, which the editor's banner shows) instead
        // of inventing one per declared dependency.
        val resolveRan = result != null
        val recordedUnresolved = declaredUnresolved(module).toSet()

        val conflictGAs = result?.conflicts?.map { it.coordinate }?.toSet().orEmpty()
        val edges = LinkedHashMap<String, List<String>>()
        val nodes = LinkedHashMap<String, UiDependencyNode>()
        result?.resolved?.forEach { art ->
            val coordStr = art.coordinate.toString()
            val ga = "${art.coordinate.group}:${art.coordinate.name}"
            val kind = if (art.kind == ArtifactKind.AAR) UiDepKind.Aar else UiDepKind.Jar
            val compatible = kind != UiDepKind.Aar || accepts
            val declared = ga in declaredGAs
            edges[coordStr] = art.dependsOn.map { it.toString() }
            nodes[coordStr] = UiDependencyNode(
                coordinate = coordStr,
                group = art.coordinate.group,
                name = art.coordinate.name,
                version = art.coordinate.version,
                kind = kind,
                declared = declared,
                scope = if (declared) scopeByGa[ga]?.let(::scopeLabel) else null,
                compatible = compatible,
                incompatibleReason = if (!compatible) aarReason(module) else null,
                inConflict = ga in conflictGAs,
                children = art.dependsOn.map { it.toString() },
            )
        }

        // Declared roots, in declaration order — library coords (matched by group:name), module + sdk deps.
        val unresolved = result?.unresolved?.map { it.toString() }?.toMutableSet() ?: mutableSetOf()
        val declaredRoots = ArrayList<UiDependencyNode>()
        for (entry in module.dependencies) when (entry) {
            is LibraryDependency -> {
                val excl = entry.exclusions.map { it.toString() }
                val coord = parseCoordinate(entry.library.name)
                if (coord != null) {
                    val ga = "${coord.group}:${coord.name}"
                    val resolvedNode = nodes.values.firstOrNull { "${it.group}:${it.name}" == ga }
                    if (resolvedNode != null) declaredRoots += resolvedNode.copy(exclusions = excl, scope = scopeLabel(entry.scope), variant = entry.variant)
                    else {
                        // No node for a declared coordinate means "unresolved" only if a resolve actually ran;
                        // with no graph to compare against, defer to the recorded verdict (see `resolveRan`).
                        if (resolveRan || entry.library.name in recordedUnresolved) unresolved += entry.library.name
                        val lib = findLibrary(module, entry.library.name)
                        val kind =
                            if (lib?.kind == LibraryKind.AAR) UiDepKind.Aar else UiDepKind.Jar
                        val compatible = kind != UiDepKind.Aar || accepts
                        val node = UiDependencyNode(
                            coordinate = entry.library.name,
                            group = coord.group,
                            name = coord.name,
                            version = coord.version,
                            kind = kind,
                            declared = true,
                            scope = scopeLabel(entry.scope),
                            compatible = compatible,
                            incompatibleReason = if (!compatible) aarReason(module) else null,
                            exclusions = excl,
                            variant = entry.variant,
                        )
                        declaredRoots += node
                        nodes.putIfAbsent(node.coordinate, node)
                    }
                } else {
                    // A local/file-based library (non-coordinate name) — show it, no transitive resolution.
                    val lib = findLibrary(module, entry.library.name)
                    val kind = if (lib?.kind == LibraryKind.AAR) UiDepKind.Aar else UiDepKind.Jar
                    val compatible = kind != UiDepKind.Aar || accepts
                    val node = UiDependencyNode(
                        coordinate = entry.library.name,
                        group = "",
                        name = entry.library.name,
                        version = "",
                        kind = kind,
                        declared = true,
                        scope = scopeLabel(entry.scope),
                        compatible = compatible,
                        incompatibleReason = if (!compatible) aarReason(module) else null,
                        local = true,
                        variant = entry.variant,
                    )
                    declaredRoots += node
                    nodes.putIfAbsent(node.coordinate, node)
                }
            }

            is ModuleDependency -> {
                val node = UiDependencyNode(
                    coordinate = entry.target.value,
                    group = "",
                    name = entry.target.value,
                    version = "",
                    kind = UiDepKind.Module,
                    declared = true,
                    scope = scopeLabel(entry.scope),
                    variant = entry.variant,
                )
                declaredRoots += node
                nodes.putIfAbsent(node.coordinate, node)
            }

            is PlatformDependency -> {
                // A BOM contributes no artifact — show it as a declared root so the user sees the
                // version source for their versionless dependencies.
                val node = UiDependencyNode(
                    coordinate = entry.bom.toString(),
                    group = entry.bom.group, name = entry.bom.name, version = entry.bom.version,
                    kind = UiDepKind.Platform, declared = true, scope = "platform",
                    variant = entry.variant,
                )
                declaredRoots += node
                nodes.putIfAbsent(node.coordinate, node)
            }

            is SdkDependency -> { /* the SDK is shown by the project tree, not as a managed dependency */
            }
        }

        return UiModuleDeps(
            moduleName = moduleName,
            buildSystem = buildSystem,
            acceptsAar = accepts,
            // Dedup by (coordinate, variant): two declared coordinates that share a group:name (e.g. two
            // versions of the same artifact) collapse to the SAME resolved node after conflict resolution, so
            // the same node would otherwise appear twice — which crashes the LazyColumn (duplicate item key).
            // The variant is part of the key so the SAME coordinate scoped to two variants both survive.
            declared = declaredRoots.distinctBy { it.coordinate to it.variant },
            nodes = nodes.values.toList(),
            conflicts = result?.conflicts?.map {
                UiVersionConflict(
                    it.coordinate, it.requested, it.chosen
                )
            }.orEmpty(),
            cycles = detectCycles(edges),
            unresolved = unresolved.toList(),
        )
    }

    /** Repository search (Maven Central), each hit pre-judged against [moduleName]'s AAR compatibility. */
    suspend fun searchArtifacts(query: String, moduleName: String): List<UiArtifactHit> =
        artifactSearch(query, moduleName).hits

    /** [searchArtifacts], carrying whether any index answered — the picker says something different when
     *  the search found nothing because nothing could be reached. */
    suspend fun artifactSearch(query: String, moduleName: String): UiArtifactSearch {
        val module = ctx.modules().firstOrNull { it.name == moduleName }
        val accepts = module?.let { acceptsAar(it) } ?: true
        val found = depsResolver.searchWithStatus(query)
        return UiArtifactSearch(
            hits = found.hits.map { hit ->
                val isAar = hit.packaging.equals("aar", ignoreCase = true)
                UiArtifactHit(
                    coordinate = hit.coordinate.toString(),
                    packaging = hit.packaging,
                    compatible = !isAar || accepts,
                    incompatibleReason = if (isAar && !accepts && module != null) aarReason(module) else null,
                )
            },
            indexUnavailable = found.indexUnavailable,
        )
    }

    /**
     * Resolve [coordinate] and attach its full closure to [moduleName] as one [LibraryDependency] whose
     * library bundles every resolved jar/aar-classes root. Blocked when incompatible (e.g. an `.aar` on a
     * Java module). Re-indexes so completion/analysis pick up the new classpath.
     */
    suspend fun addDependency(
        moduleName: String,
        rawCoordinate: String,
        scope: String,
        exclusions: List<String> = emptyList(),
        variant: String? = null,
    ): UiAddResult {
        // A pasted coordinate can carry invisible characters that no repository path can contain; drop them
        // before the string becomes the declared library name. See [sanitizeCoordinate].
        val coordinate = sanitizeCoordinate(rawCoordinate)
        // A per-ABI native artifact is declared in `natives` whichever configuration was asked for: see
        // [nativesScopeFor]. One effective scope for the model, `module.toml` and the build file, so all
        // three read the same.
        val effective = nativesScopeFor(moduleName, coordinate) ?: scope
        // The standalone "add" (Dependencies screen): owns the resolve-state flag; the resolution core is
        // shared with the deferred template-dependency loop ([startPendingDependencyResolution]).
        _depsState.value = DepsResolveState(
            resolving = true,
            message = "Resolving $coordinate…",
            log = listOf("Resolving $coordinate…")
        )
        return try {
            val added = resolveAndAttach(
                moduleName,
                coordinate,
                effective,
                depsProgress(),
                exclusions = exclusions.mapNotNull(Exclusion::parse),
                variant = variant,
            )
            if (!added.success) added
            else declareInBuildFiles(moduleName, coordinate, effective, added).let { outcome ->
                if (effective == scope) outcome else outcome.copy(
                    message = outcome.message + " Declared in `natives`: a per-ABI native artifact is " +
                        "unpacked into the APK's lib/<abi>/ instead of going on a classpath.",
                )
            }
        } finally {
            // resolveAndAttach → assembleModuleClasspath already stamped reasons; refresh the error state.
            _depsState.update { it.copy(resolving = false, unresolved = computeUnresolved(), warnings = computeWarnings()) }
        }
    }

    /**
     * Add several [coordinates] (each a full `group:name:version`) to [moduleName] as ONE change: one resolve of
     * them all, one commit of the declarations, one whole-graph assembly, one save and reindex. [addDependency] in
     * a loop resolves every coordinate twice (alone, then with the whole graph), starts each one's downloads only
     * after the previous finished, and reindexes after each. A coordinate already declared counts as success; one
     * that doesn't resolve, or is an `.aar` this module can't take, is named in the message and the rest are
     * still added. Success means every coordinate is now declared.
     */
    suspend fun addDependencies(moduleName: String, coordinates: List<String>, scope: String): UiAddResult {
        val module = ctx.modules().firstOrNull { it.name == moduleName }
            ?: return UiAddResult(false, "No module '$moduleName'.")
        val declared = module.dependencies.filterIsInstance<LibraryDependency>()
            .filter { it.variant == null }.map { it.library.name }.toSet()
        val notes = ArrayList<String>()
        var failed = false
        val wanted = LinkedHashMap<String, Coordinate>()
        for (raw in coordinates) {
            val c = sanitizeCoordinate(raw)
            val parsed = parseInputCoordinate(c)
            when {
                parsed == null || parsed.group.isBlank() || parsed.version.isBlank() -> {
                    failed = true; notes += "$c: expected group:name:version"
                }
                c in declared -> notes += "$c already present"
                else -> wanted[c] = parsed
            }
        }
        if (wanted.isEmpty()) return UiAddResult(!failed, notes.joinToString("; "))

        val start = "Resolving ${wanted.keys.joinToString()}…"
        _depsState.value = DepsResolveState(resolving = true, message = start, log = listOf(start))
        return try {
            val progress = depsProgress()
            val result = try {
                resolverFor(module).resolve(
                    wanted.values.toList(), currentRepositories(), conflictPolicy, progress,
                    platforms = declaredPlatforms(module),
                )
            } catch (e: Exception) {
                // A cancelled caller (the Learn card left mid-download) is not a failed resolution.
                if (e is kotlinx.coroutines.CancellationException) throw e
                return UiAddResult(false, "Resolution failed: ${e.message}")
            }
            val toDeclare = ArrayList<String>()
            for ((c, coord) in wanted) {
                val ofModule = result.resolved.filter { it.coordinate.group == coord.group && it.coordinate.name == coord.name }
                val primary = ofModule.firstOrNull { it.coordinate.classifier == coord.classifier } ?: ofModule.firstOrNull()
                when {
                    primary == null -> {
                        failed = true
                        notes += "failed $c: " + (
                            result.artifactless.firstOrNull { it.coordinate.group == coord.group && it.coordinate.name == coord.name }?.reason
                                ?: "couldn't find it in the configured repositories"
                            )
                    }
                    primary.kind == ArtifactKind.AAR && !acceptsAar(module) -> {
                        failed = true; notes += "failed $c: an Android library (.aar) — ${aarReason(module)}"
                    }
                    // Declared as asked, not as resolved: every coordinate here carries its version, and the shared
                    // resolve may have moved one up to meet another's requirement, which the next assembly redoes.
                    else -> toDeclare += c
                }
            }
            if (toDeclare.isEmpty()) return UiAddResult(false, notes.joinToString("; "))

            val project = ctx.projectOf(module) ?: return UiAddResult(false, "No project owns '$moduleName'.")
            project.beginModification().apply {
                toDeclare.forEach { c -> module(module.id).addDependency(LibraryDependency(LibraryRef(c), parseScope(scope))) }
                commit()
            }
            persistDeclaredDependencies()
            val updated = ctx.modules().firstOrNull { it.name == moduleName }
                ?: return UiAddResult(false, "Module '$moduleName' disappeared during resolution.")
            val asm = assembleModuleClasspath(updated, progress, finalize = true)
            runCatching { java.nio.file.Files.deleteIfExists(reconcileMarker) }
            toDeclare.forEach { c -> notes += declareInBuildFiles(moduleName, c, scope, UiAddResult(true, "added $c")).message }
            if (asm.unresolved.isNotEmpty()) {
                notes += "${asm.unresolved.size} artifact(s) failed to download and are missing from the classpath — " +
                    "re-resolve to complete it: " + asm.unresolved.joinToString(", ") { "${it.group}:${it.name}:${it.version}" }
            }
            UiAddResult(!failed, notes.joinToString("; "), result.resolved.size)
        } finally {
            _depsState.update { it.copy(resolving = false, unresolved = computeUnresolved(), warnings = computeWarnings()) }
        }
    }

    /** Resolve [coordinate] (with its transitive closure) and attach it to [moduleName]. Does NOT touch
     *  [depsState] — the caller owns the progress reporting (so a batch can show one continuous bar). When
     *  [finalize] is false, the save/analyzer-invalidate/reindex is skipped so a batch can do it once at the
     *  end (see [startPendingDependencyResolution]). */
    private suspend fun resolveAndAttach(
        moduleName: String,
        coordinate: String,
        scope: String,
        progress: ProgressReporter,
        finalize: Boolean = true,
        exclusions: List<Exclusion> = emptyList(),
        variant: String? = null,
    ): UiAddResult {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return UiAddResult(
            false, "No module '$moduleName'."
        )
        val parsed = parseInputCoordinate(coordinate) ?: return UiAddResult(
            false, "Invalid coordinate. Expected group:name[:version[:classifier]]."
        )
        // A `name:version` typed without its group (e.g. `kotlinx-coroutines-core:1.10.2`): discover the
        // group from a repository search so the user doesn't have to know it.
        val coord = if (parsed.group.isBlank() && parsed.version.isNotBlank())
            inferGroup(parsed.name, parsed.version) ?: return UiAddResult(
                false,
                "Couldn't find the group for ${parsed.name}:${parsed.version} — type the full group:name:version."
            )
        else parsed
        val versionless = coord.version.isBlank()
        val platforms = declaredPlatforms(module)
        if (versionless && platforms.isEmpty()) return UiAddResult(
            false,
            "$coordinate has no version — import a platform (BOM) first, or give an explicit version."
        )
        if (module.dependencies.any { it is LibraryDependency && it.library.name == coordinate && it.variant == variant }) return UiAddResult(
            false, "$coordinate is already a dependency of '$moduleName'."
        )

        val result = try {
            resolverFor(module).resolve(
                listOf(coord),
                currentRepositories(),
                conflictPolicy,
                progress,
                platforms = platforms,
                exclusions = if (exclusions.isEmpty()) emptyMap() else mapOf(coord to exclusions),
            )
        } catch (e: Exception) {
            return UiAddResult(false, "Resolution failed: ${e.message}")
        }

        // The declared artifact: the one matching the requested classifier when there is one, since a module
        // can contribute several files under one `group:name`.
        val ofModule = result.resolved.filter { it.coordinate.group == coord.group && it.coordinate.name == coord.name }
        val primary = ofModule.firstOrNull { it.coordinate.classifier == coord.classifier }
            ?: ofModule.firstOrNull()
            ?: return UiAddResult(
                false,
                // "Couldn't find it" would be a lie for a coordinate that resolved and simply gave nothing
                // back: the repository answered, and the reason names what to declare instead.
                result.artifactless.firstOrNull { it.coordinate.group == coord.group && it.coordinate.name == coord.name }?.reason
                    ?: if (versionless) "No imported platform provides a version for ${coord.group}:${coord.name}."
                    else "Couldn't find $coordinate in the configured repositories."
            )
        if (primary.kind == ArtifactKind.AAR && !acceptsAar(module)) return UiAddResult(
            false, "$coordinate is an Android library (.aar) — ${aarReason(module)}."
        )

        // Persist with the resolved, concrete coordinate — a versionless declaration is pinned to the
        // version the platform supplied at add time (a later BOM bump won't move it; re-add to update).
        val libraryName = primary.coordinate.toString()
        if (libraryName != coordinate && module.dependencies.any { it is LibraryDependency && it.library.name == libraryName && it.variant == variant }) return UiAddResult(
            false, "$libraryName is already a dependency of '$moduleName'."
        )

        // Record the declaration; its closure is assembled below as part of the WHOLE module graph (so the new
        // dependency's transitives are conflict-resolved against the existing ones, not unioned independently).
        val project =
            ctx.projectOf(module) ?: return UiAddResult(false, "No project owns '$moduleName'.")
        project.beginModification().apply {
            module(module.id).addDependency(
                LibraryDependency(
                    LibraryRef(libraryName), parseScope(scope), exclusions = exclusions, variant = variant
                )
            )
            commit()
        }
        if (finalize) persistDeclaredDependencies()
        val updated = ctx.modules().firstOrNull { it.name == moduleName } ?: return UiAddResult(
            false, "Module '$moduleName' disappeared during resolution."
        )
        val asm = assembleModuleClasspath(updated, progress, finalize)
        // A fresh marker is now stale (the declared set changed) — let the next open re-verify cheaply.
        runCatching { java.nio.file.Files.deleteIfExists(reconcileMarker) }

        val transitiveCount = result.resolved.size - 1
        val suffix = if (transitiveCount > 0) " (+$transitiveCount transitive)" else ""
        // A non-empty `unresolved` means part of the graph failed to download (surfaced, not silently dropped):
        // the classpath is incomplete — warn so the user re-resolves instead of hitting "unresolved type" later.
        if (asm.unresolved.isNotEmpty()) {
            val missing =
                asm.unresolved.joinToString(", ") { "${it.group}:${it.name}:${it.version}" }
            return UiAddResult(
                true,
                "Added $libraryName$suffix, but ${asm.unresolved.size} artifact(s) failed to download and are missing from the classpath — re-resolve to complete it: $missing",
                result.resolved.size
            )
        }
        return UiAddResult(true, "Added $libraryName$suffix", result.resolved.size)
    }

    /**
     * Import a Maven BOM ([coordinate], `group:name:version`) as a platform of [moduleName] — the Gradle
     * `platform(...)` semantics. It contributes no artifact; it supplies versions to versionless
     * dependencies added afterwards. Verified resolvable before it's persisted.
     */
    suspend fun addPlatform(moduleName: String, rawCoordinate: String, variant: String? = null): UiAddResult {
        val coordinate = sanitizeCoordinate(rawCoordinate)
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return UiAddResult(
            false, "No module '$moduleName'."
        )
        val bom = parseCoordinate(coordinate) ?: return UiAddResult(
            false, "A platform BOM needs a version — expected group:name:version."
        )
        if (module.dependencies.any { it is PlatformDependency && it.bom == bom && it.variant == variant }) return UiAddResult(
            false, "$coordinate is already a platform of '$moduleName'."
        )

        _depsState.value = DepsResolveState(
            resolving = true,
            message = "Importing BOM $coordinate…",
            log = listOf("Importing BOM $coordinate…")
        )
        val result = try {
            depsResolver.resolve(
                emptyList(),
                currentRepositories(),
                conflictPolicy,
                depsProgress(),
                platforms = listOf(bom)
            )
        } catch (e: Exception) {
            return UiAddResult(false, "Couldn't import BOM: ${e.message}")
        } finally {
            _depsState.update { it.copy(resolving = false) }
        }
        if (bom in result.unresolved) return UiAddResult(
            false, "Couldn't find the BOM $coordinate in the configured repositories."
        )

        val project =
            ctx.projectOf(module) ?: return UiAddResult(false, "No project owns '$moduleName'.")
        project.beginModification().apply {
            module(module.id).addDependency(PlatformDependency(bom, variant = variant))
            commit()
        }
        ctx.store.save()
        return UiAddResult(true, "Imported platform $coordinate", 0)
    }

    /**
     * One-click Firebase setup: import the Firebase BoM as a platform, then add [artifacts] versionless
     * (the BoM supplies the version), and report whether a `google-services.json` is present (the user
     * downloads it from the Firebase console). No Gradle plugin is needed — the native build merges the
     * libraries' manifests (so `FirebaseInitProvider` lands) and processes `google-services.json` itself.
     * Idempotent: an already-imported BoM or already-added artifact is tolerated.
     */
    suspend fun addFirebase(
        moduleName: String,
        artifacts: List<String> = listOf("firebase-analytics"),
        bomVersion: String = "33.7.0",
    ): UiAddResult {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return UiAddResult(
            false,
            "No module '$moduleName'."
        )
        if (!acceptsAar(module)) return UiAddResult(
            false, "Firebase libraries are Android (.aar) — ${aarReason(module)}."
        )

        // The Firebase BoM aligns every firebase-* artifact's version; versionless artifacts resolve against it.
        val bom = addPlatform(moduleName, "com.google.firebase:firebase-bom:$bomVersion")
        if (!bom.success && "already a platform" !in bom.message) return UiAddResult(
            false,
            "Couldn't import the Firebase BoM: ${bom.message}"
        )

        val (added, notes, failed) = addEach(
            moduleName, artifacts.map { if (':' in it) it else "com.google.firebase:$it" })
        val reminder = if (hasGoogleServicesJson(module)) emptyList()
        else listOf("add google-services.json to '$moduleName' (Firebase console → Project settings) to finish setup")
        return UiAddResult(!failed, "Firebase — " + (notes + reminder).joinToString("; "), added)
    }

    /** One-click Google Play Services: add each fully-qualified [coordinates] entry (e.g.
     *  `com.google.android.gms:play-services-maps:18.2.0`). GMS has no BoM, so versions are explicit. */
    suspend fun addGooglePlayServices(moduleName: String, coordinates: List<String>): UiAddResult {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return UiAddResult(
            false,
            "No module '$moduleName'."
        )
        if (!acceptsAar(module)) return UiAddResult(
            false, "Play Services libraries are Android (.aar) — ${aarReason(module)}."
        )
        val (added, notes, failed) = addEach(moduleName, coordinates)
        return UiAddResult(!failed, "Play Services — " + notes.joinToString("; "), added)
    }

    /** Add a batch of coordinates, collecting per-item notes; tolerates already-present ones. */
    private suspend fun addEach(
        moduleName: String, coordinates: List<String>
    ): Triple<Int, List<String>, Boolean> {
        val notes = ArrayList<String>();
        var added = 0;
        var failed = false
        for (c in coordinates) {
            val r = addDependency(moduleName, c, "implementation")
            when {
                r.success -> {
                    added++; notes += "added $c"
                }

                "already a dependency" in r.message -> notes += "$c already present"
                else -> {
                    failed = true; notes += "failed $c: ${r.message}"
                }
            }
        }
        return Triple(added, notes, failed)
    }

    /** True if the module already ships a `google-services.json` (any variant-specific dir or the module root). */
    private fun hasGoogleServicesJson(module: Module): Boolean {
        val variant = AndroidVariants.defaultVariant(module) ?: return false
        val moduleDir = java.nio.file.Paths.get(module.dir.path)
        return GoogleServices.findJson(moduleDir, variant) != null
    }

    /**
     * Mirror a just-added dependency into the project's build files when a foreign build system owns the
     * model, so the declaration survives the next sync instead of being re-derived away. Native projects have
     * no writer and no build files to mirror into, so this is a pass-through for them.
     *
     * The model edit has already happened, so a failed write is reported in the result rather than rolled
     * back: the classpath works now, and the message says where the declaration still has to be made.
     */
    private fun declareInBuildFiles(
        moduleName: String,
        coordinate: String,
        scope: String,
        result: UiAddResult,
    ): UiAddResult {
        if (!ctx.store.workspace.projects.any { isExternallyOwned(it) }) return result
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return result
        val parsed = parseInputCoordinate(coordinate) ?: return result
        val writer = buildFileWriter()
            ?: return result.copy(
                message = result.message +
                    ". The build files declare this project's dependencies, so add it there too or it will be " +
                    "dropped on the next sync."
            )
        val outcome = runCatching { writer.addDependency(module, parsed, parseScope(scope)) }
            .getOrElse { WriteOutcome.failed(it.message ?: it.javaClass.simpleName) }
        if (!outcome.ok) {
            depsLog.warn("Couldn't declare $coordinate in the build files: ${outcome.message}")
            return result.copy(message = result.message + ". Couldn't update the build files: ${outcome.message}")
        }
        return result
    }

    /** True when [project] is bound to a build system whose files own the model (an imported project). */
    private fun isExternallyOwned(project: Project): Boolean =
        project.buildSystemId != BuildSystemId.NATIVE

    /** The writer for the build system this workspace is bound to, or null when nothing can be written back. */
    private fun buildFileWriter(): BuildFileWriter? {
        val bound = ctx.store.workspace.projects.map { it.buildSystemId }.filter { it != BuildSystemId.NATIVE }
        if (bound.isEmpty()) return null
        return ctx.platform.extensions.extensions(BUILD_FILE_WRITER_EP).lastOrNull { it.id in bound }
    }

    /** Remove the declared library dependency or platform BOM [coordinate] from [moduleName] (false if absent). */
    fun removeDependency(moduleName: String, coordinate: String): Boolean {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return false
        val entry = module.dependencies.firstOrNull {
            (it is LibraryDependency && it.library.name == coordinate) || (it is PlatformDependency && it.bom.toString() == coordinate) || (it is ModuleDependency && it.target.value == coordinate)
        } ?: return false
        val project = ctx.projectOf(module) ?: return false
        // For a project whose build files own the model, drop the declaration there too; otherwise the next
        // sync re-derives it from those files and the dependency comes back.
        if (entry is LibraryDependency) {
            parseCoordinate(coordinate)?.let { parsed ->
                buildFileWriter()?.let { writer ->
                    runCatching { writer.removeDependency(module, parsed) }.getOrNull()
                        ?.takeIf { !it.ok }
                        ?.let { depsLog.warn("Couldn't remove $coordinate from the build files: ${it.message}") }
                }
            }
        }
        project.beginModification().apply {
            module(module.id).removeDependency(entry)
            commit()
        }
        // The commit above published DependenciesChanged; the hub's reaction already invalidated + re-synced.
        ctx.store.save()
        // The removed dep is no longer declared → drop any stale reason and refresh the error state.
        unresolvedReasons.remove(coordinate)
        publishDependencyHealth()
        // Removing a library changes the declared set, so the whole-graph partition must be recomputed: a
        // transitive the removed dep had claimed may still be needed by a remaining dep, and one only it pulled
        // in must now be pruned. Re-assemble in the background (cache-first → cheap).
        if (entry is LibraryDependency) {
            reconcileStarted.set(false)
            runCatching { java.nio.file.Files.deleteIfExists(reconcileMarker) }
            depsScope.launch {
                runCatching {
                    ctx.modules().firstOrNull { it.name == moduleName }
                        ?.let { assembleModuleClasspath(it, NoProgress, finalize = true) }
                }
                publishDependencyHealth()
            }
        }
        return true
    }

    /**
     * Replace the transitive exclusions on an already-declared library dependency [coordinate] of [moduleName],
     * then re-resolve the module so the closure reflects the change (a newly-excluded transitive is pruned; a
     * previously-excluded one comes back). A no-op (success) when the parsed set is unchanged.
     */
    suspend fun setExclusions(
        moduleName: String, coordinate: String, exclusions: List<String>
    ): UiAddResult {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return UiAddResult(
            false,
            "No module '$moduleName'."
        )
        val entry = module.dependencies.filterIsInstance<LibraryDependency>()
            .firstOrNull { it.library.name == coordinate } ?: return UiAddResult(
            false, "$coordinate is not a library dependency of '$moduleName'."
        )
        val parsed = exclusions.mapNotNull(Exclusion::parse)
        if (parsed == entry.exclusions) return UiAddResult(true, "No change to exclusions.")
        val project =
            ctx.projectOf(module) ?: return UiAddResult(false, "No project owns '$moduleName'.")

        // Replace the declaration (remove + re-add carrying the new exclusions). Order among library deps
        // doesn't affect the resolved set — the whole graph is conflict-resolved newest-wins regardless.
        project.beginModification().apply {
            module(module.id).removeDependency(entry)
            module(module.id).addDependency(entry.copy(exclusions = parsed))
            commit()
        }
        persistDeclaredDependencies()
        _depsState.value = DepsResolveState(
            resolving = true,
            message = "Updating exclusions for $coordinate…",
            log = listOf("Updating exclusions for $coordinate…"),
        )
        return try {
            val updated = ctx.modules().firstOrNull { it.name == moduleName } ?: return UiAddResult(
                false,
                "Module '$moduleName' disappeared."
            )
            val asm = assembleModuleClasspath(updated, depsProgress(), finalize = true)
            // The declared set changed → let the next open re-verify the persisted closure.
            runCatching { java.nio.file.Files.deleteIfExists(reconcileMarker) }
            if (asm.unresolved.isNotEmpty()) UiAddResult(
                true,
                "Exclusions updated, but ${asm.unresolved.size} artifact(s) failed to download — re-resolve to complete the classpath.",
                asm.resolvedCount,
            ) else UiAddResult(true, "Exclusions updated for $coordinate", asm.resolvedCount)
        } catch (e: Exception) {
            UiAddResult(false, "Re-resolution failed: ${e.message}")
        } finally {
            _depsState.update { it.copy(resolving = false, unresolved = computeUnresolved(), warnings = computeWarnings()) }
        }
    }

    /**
     * Published versions of the declared library [coordinate]'s artifact (`group:name`), newest-first —
     * for the Dependencies screen's version picker. [coordinate] is the declared library name
     * (`group:name:version`); only its `group:name` is used. Network-backed (uncached metadata); empty
     * when offline, not a Maven coordinate, or the artifact has no published metadata.
     */
    suspend fun availableVersions(moduleName: String, coordinate: String): List<String> {
        val coord = parseInputCoordinate(coordinate) ?: return emptyList()
        if (coord.group.isBlank() || coord.name.isBlank()) return emptyList()
        return runCatching { depsResolver.availableVersions(coord.group, coord.name, currentRepositories()) }
            .getOrDefault(emptyList())
    }

    /** Published versions of `group:name`, newest first; empty offline. For [MissingLibraries]. */
    internal suspend fun publishedVersions(group: String, name: String): List<String> =
        runCatching { depsResolver.availableVersions(group, name, currentRepositories()) }.getOrDefault(emptyList())

    /** The Maven Central artifacts containing class [fqn]; null when no search host answered. */
    internal suspend fun artifactsWithClass(fqn: String): List<Coordinate>? =
        depsResolver.searchByClass(fqn)?.map { it.coordinate }

    /** [coordinate]'s `.aar`, downloaded into the shared cache (or found there); null for a jar library or offline. */
    internal suspend fun fetchAar(coordinate: Coordinate): Path? =
        depsResolver.fetchAar(coordinate, currentRepositories())?.let { Paths.get(it) }

    internal fun moduleNamed(name: String): Module? = ctx.modules().firstOrNull { it.name == name }

    /** Whether [module] builds against Android (takes `.aar`s). */
    internal fun isAndroidModule(module: Module): Boolean = acceptsAar(module)

    /** The editor's "add the missing library" fixes and banner. */
    internal val missingLibraries: MissingLibraries by lazy {
        val service = this
        MissingLibraries(object : MissingLibraries.Host {
            override suspend fun publishedVersions(group: String, name: String) = service.publishedVersions(group, name)
            override suspend fun artifactsWithClass(fqn: String) = service.artifactsWithClass(fqn)
            override suspend fun fetchAar(coordinate: Coordinate) = service.fetchAar(coordinate)
            override fun moduleNamed(name: String) = service.moduleNamed(name)
            override fun isAndroidModule(module: Module) = service.isAndroidModule(module)
            override fun declaredUnresolved(module: Module) = service.declaredUnresolved(module)
            override suspend fun addDependency(moduleName: String, coordinate: String, scope: String) =
                service.addDependency(moduleName, coordinate, scope)
            override suspend fun retryDependencyResolution() = service.retryDependencyResolution()
        }, depsScope)
    }

    /**
     * Versions of the library `group:name` currently downloaded to the shared cache, each with the disk space
     * it occupies (newest-first) — for the Dependencies screen's downloaded-versions cleanup list. Disk-only
     * (no network); empty when nothing is cached for the artifact.
     */
    fun cachedVersions(group: String, name: String): List<Pair<String, Long>> {
        if (group.isBlank() || name.isBlank()) return emptyList()
        return runCatching { depsCache.cachedVersions(group, name) }.getOrDefault(emptyList())
    }

    /**
     * Delete the cached [version] of `group:name` from the shared download store to reclaim disk. Returns true
     * when the version was present. Safe: a later build that needs it simply re-downloads it.
     */
    fun deleteCachedVersion(group: String, name: String, version: String): Boolean {
        if (group.isBlank() || name.isBlank() || version.isBlank()) return false
        return runCatching { depsCache.deleteVersion(group, name, version) }.getOrDefault(false)
    }

    /**
     * Update an already-declared library dependency of [moduleName] in ONE re-resolve: change its [version],
     * [scope], and/or transitive [exclusions]. [coordinate] identifies the declaration by its `group:name`
     * (the displayed/resolved coordinate may differ from the persisted one after a newest-wins bump, so the
     * match is on `group:name`, not the exact string). [version]/[scope]/[exclusions] are the DESIRED final
     * values. A version change is validated against the repositories before the model is touched, so a typo
     * can't silently break the classpath. A no-op (success) when nothing changed.
     */
    suspend fun updateDependency(
        moduleName: String,
        coordinate: String,
        version: String,
        scope: String,
        exclusions: List<String>,
    ): UiAddResult {
        val module = ctx.modules().firstOrNull { it.name == moduleName }
            ?: return UiAddResult(false, "No module '$moduleName'.")
        // A local `.jar`/`.aar` is declared by its file name, not a coordinate: only its scope can change.
        module.dependencies.filterIsInstance<LibraryDependency>()
            .firstOrNull { it.library.name == coordinate && parseCoordinate(it.library.name) == null }
            ?.let { return changeLocalLibraryScope(module, it, scope) }
        val target = parseInputCoordinate(coordinate)
            ?: return UiAddResult(false, "$coordinate is not a Maven coordinate.")
        // Match on group:name: the resolved coordinate shown in the tree can be a newest-wins bump of the
        // version actually persisted in module.toml.
        val entry = module.dependencies.filterIsInstance<LibraryDependency>().firstOrNull {
            parseCoordinate(it.library.name)?.let { c -> c.group == target.group && c.name == target.name } == true
        } ?: return UiAddResult(false, "$coordinate is not a declared library dependency of '$moduleName'.")
        val declared = parseCoordinate(entry.library.name)
            ?: return UiAddResult(false, "$coordinate is not a versioned Maven coordinate.")

        val newVersion = sanitizeCoordinate(version).ifBlank { declared.version }
        val newCoord = Coordinate(declared.group, declared.name, newVersion)
        val newLibraryName = newCoord.toString()
        val parsedExclusions = exclusions.mapNotNull(Exclusion::parse)
        val newScope = parseScope(scope)
        val versionChanged = newVersion != declared.version

        if (!versionChanged && newScope == entry.scope && parsedExclusions == entry.exclusions)
            return UiAddResult(true, "No changes.")
        if (newLibraryName != entry.library.name &&
            module.dependencies.any { it is LibraryDependency && it.library.name == newLibraryName })
            return UiAddResult(false, "$newLibraryName is already a dependency of '$moduleName'.")

        val project = ctx.projectOf(module) ?: return UiAddResult(false, "No project owns '$moduleName'.")
        _depsState.value = DepsResolveState(
            resolving = true,
            message = "Updating ${declared.name}…",
            log = listOf("Updating ${declared.name}…"),
        )
        return try {
            // Validate a new version resolves before mutating the model, so a bad version can't break the
            // classpath. (Scope/exclusion-only changes keep the same artifact, so no probe is needed.)
            if (versionChanged) {
                val check = runCatching {
                    resolverFor(module).resolve(
                        listOf(newCoord), currentRepositories(), conflictPolicy, depsProgress(),
                        platforms = declaredPlatforms(module),
                    )
                }.getOrNull()
                val found = check?.resolved?.any { it.coordinate.group == newCoord.group && it.coordinate.name == newCoord.name } == true
                if (!found) return UiAddResult(false, "Couldn't find $newLibraryName in the configured repositories.")
            }
            project.beginModification().apply {
                module(module.id).removeDependency(entry)
                // The variant stays: an edit of a `debugImplementation` declaration must not make it shared.
                module(module.id).addDependency(
                    LibraryDependency(LibraryRef(newLibraryName), newScope, exclusions = parsedExclusions, variant = entry.variant),
                )
                commit()
            }
            persistDeclaredDependencies()
            val updated = ctx.modules().firstOrNull { it.name == moduleName }
                ?: return UiAddResult(false, "Module '$moduleName' disappeared.")
            val asm = assembleModuleClasspath(updated, depsProgress(), finalize = true)
            // The declared set changed → drop any stale reason + let the next open re-verify the closure.
            unresolvedReasons.remove(entry.library.name)
            runCatching { java.nio.file.Files.deleteIfExists(reconcileMarker) }
            when {
                asm.unresolved.isNotEmpty() -> UiAddResult(
                    true,
                    "Updated, but ${asm.unresolved.size} artifact(s) failed to download — re-resolve to complete the classpath.",
                    asm.resolvedCount,
                )
                versionChanged -> UiAddResult(true, "Updated ${declared.name} to $newVersion", asm.resolvedCount)
                else -> UiAddResult(true, "Updated ${declared.name}", asm.resolvedCount)
            }
        } catch (e: Exception) {
            UiAddResult(false, "Update failed: ${e.message}")
        } finally {
            _depsState.update { it.copy(resolving = false, unresolved = computeUnresolved(), warnings = computeWarnings()) }
        }
    }

    // ---- local libraries (file-based jar/aar, no Maven coordinate) ----

    /** Where a picked local library is copied: a `libs/` folder under the module's directory. */
    fun localLibraryDropDir(moduleName: String): String? {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return null
        return ctx.moduleRoot(module)?.resolve("libs")?.toString()
    }

    /**
     * Existing `.jar`/`.aar` files under the project the module could attach — excluding build/platform dirs,
     * `.aar`s on a non-Android module, and ones already declared. Scans the project dir (so files imported
     * into any module/source root are offered).
     */
    fun localLibraryCandidates(moduleName: String): List<String> {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return emptyList()
        val accepts = acceptsAar(module)
        val declaredRoots = module.dependencies.filterIsInstance<LibraryDependency>()
            .mapNotNull { findLibrary(module, it.library.name) }
            .flatMap { it.classesRoots.map { r -> r.path } }.toSet()
        val base = ctx.moduleRoot(module)?.parent ?: ctx.store.rootPath
        if (!Files.isDirectory(base)) return emptyList()
        // Build output, git objects and the model's own dir are never offered, so they are not walked either: a
        // project's build/ alone can hold tens of thousands of files (observed as an ANR when this ran on main).
        val found = sortedSetOf<String>()
        runCatching {
            Files.walkFileTree(base, object : java.nio.file.SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
                    if (dir != base && dir.fileName?.toString() in SKIPPED_LOCAL_LIBRARY_DIRS) {
                        java.nio.file.FileVisitResult.SKIP_SUBTREE
                    } else {
                        java.nio.file.FileVisitResult.CONTINUE
                    }

                override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                    if (attrs.isRegularFile) {
                        val p = file.toAbsolutePath().normalize().toString()
                        val low = p.lowercase()
                        if ((low.endsWith(".jar") || (accepts && low.endsWith(".aar"))) && p !in declaredRoots) found += p
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                // An unreadable dir or file is left out rather than ending the scan.
                override fun visitFileFailed(file: Path, exc: java.io.IOException) = java.nio.file.FileVisitResult.CONTINUE
            })
        }
        return found.toList()
    }

    /**
     * Attach the local library at [path] (an absolute `.jar`/`.aar` already on disk) to [moduleName]. A jar is
     * registered as-is; an aar is exploded at add time into the Maven "exploded" form (classes.jar + res/ +
     * manifest siblings) so the editor reads its classes and the Android build routes its resources. No Maven
     * resolution — a local library has no transitive closure.
     */
    /**
     * Moves the local library [entry] of [module] to [scope]: the same declaration (its variant and exclusions
     * kept) in another configuration. Nothing to download or re-resolve, since the library is its own files; the
     * commit's DependenciesChanged re-syncs the classpaths.
     */
    private fun changeLocalLibraryScope(module: Module, entry: LibraryDependency, scope: String): UiAddResult {
        val newScope = parseScope(scope)
        if (newScope == entry.scope) return UiAddResult(true, "No changes.")
        if (newScope == DependencyScope.NATIVES && !acceptsAar(module)) return UiAddResult(
            false, "The natives configuration packages native libraries into an APK; '${module.name}' is not an Android module.",
        )
        val project = ctx.projectOf(module) ?: return UiAddResult(false, "No project owns '${module.name}'.")
        project.beginModification().apply {
            module(module.id).removeDependency(entry)
            module(module.id).addDependency(entry.copy(scope = newScope))
            commit()
        }
        ctx.store.save()
        return UiAddResult(true, "Moved ${entry.library.name} to ${scopeLabel(newScope)}", 1)
    }

    suspend fun addLocalLibrary(moduleName: String, path: String, scope: String): UiAddResult {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return UiAddResult(
            false, "No module '$moduleName'."
        )
        val src = runCatching { Paths.get(path).toAbsolutePath().normalize() }.getOrNull()
            ?: return UiAddResult(false, "Invalid file path.")
        if (!Files.isRegularFile(src)) return UiAddResult(false, "File not found: ${src.fileName}.")
        val low = src.toString().lowercase()
        val isAar = low.endsWith(".aar")
        if (!isAar && !low.endsWith(".jar")) return UiAddResult(
            false, "Only .jar and .aar files can be added as a local library."
        )
        if (isAar && !acceptsAar(module)) return UiAddResult(
            false, "${src.fileName} is an Android library (.aar) — ${aarReason(module)}."
        )

        val project =
            ctx.projectOf(module) ?: return UiAddResult(false, "No project owns '$moduleName'.")

        // The files this library's classes roots will be. A workspace library is identified by its NAME, and
        // `create` replaces a same-named one, so a second `core.aar` from another folder must not reuse the
        // name: it would repoint every module already depending on the first `core.aar` at this file.
        val roots = runCatching { localLibraryRoots(src, isAar) }
        roots.exceptionOrNull()?.let { return UiAddResult(false, "Couldn't read ${src.fileName}: ${it.message}") }
        val rootFiles = roots.getOrThrow()
        val libName = localLibraryName(src.fileName.toString(), rootFiles.map { it.path })
        if (module.dependencies.any { it is LibraryDependency && it.library.name == libName }) return UiAddResult(
            false, "$libName is already a dependency of '$moduleName'."
        )

        val registered = runCatching { registerLocalLibrary(libName, isAar, rootFiles) }
        registered.exceptionOrNull()
            ?.let { return UiAddResult(false, "Couldn't read ${src.fileName}: ${it.message}") }

        project.beginModification().apply {
            module(module.id).addDependency(
                LibraryDependency(
                    LibraryRef(libName), parseScope(scope)
                )
            )
            commit()
        }
        // The commit above published DependenciesChanged; the hub's reaction already invalidated + re-synced.
        ctx.store.save()
        return UiAddResult(true, "Added $libName", 1)
    }

    /** The classes roots a local library at [src] contributes: the jar itself, or an AAR's exploded jars
     *  (classes.jar + libs/) under `.platform/libs`, beside the res/ and manifest the Android build reads. */
    private fun localLibraryRoots(src: Path, isAar: Boolean): List<VirtualFile> =
        (if (isAar) AarExtractor.explode(
            src, ctx.store.rootPath.resolve(".platform/libs").resolve(AarExtractor.explodeDirName(src))
        ).classesJars else listOf(src)).map { ctx.store.vfs.fileFor(it) }

    private fun registerLocalLibrary(libName: String, isAar: Boolean, roots: List<VirtualFile>) {
        ctx.store.workspace.libraryTable.create(libName).apply {
            kind = if (isAar) LibraryKind.AAR else LibraryKind.JAR
            roots.forEach { addClassesRoot(it) }
            commit()
        }
    }

    private val localHealStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Re-register every declared local `.jar`/`.aar` library whose workspace entry is missing, empty, of the
     * wrong kind, or points at files that no longer exist, from the file of that name in the project.
     *
     * A local library is the one dependency the model cannot rebuild by itself. A Maven coordinate re-resolves
     * from its name; a local library's name is only a file name, and where that file is lives solely in
     * `libraries.json`. That file does not travel with a Projects Store download (it is the submitter's
     * resolved state, see ProjectPackager), and in a backup or zip restored under a different path its roots
     * are absolute paths into the old location. Either way the module kept `SpoilerCardView.aar` as a
     * dependency with nothing behind it: listed as a "local jar" (the kind defaults to JAR when no library is
     * found), contributing no classes, so every view it provides went unresolved.
     *
     * The dependency keeps its name, so nothing that refers to it changes. Returns whether anything was healed.
     */
    fun healLocalLibraries(): Boolean {
        var healed = 0
        for (module in ctx.modules()) {
            for (entry in module.dependencies.filterIsInstance<LibraryDependency>()) {
                val name = entry.library.name
                val low = name.lowercase()
                val isAar = low.endsWith(".aar")
                if (!isAar && !low.endsWith(".jar")) continue
                if (parseCoordinate(name) != null) continue
                val lib = findLibrary(module, name)
                val healthy = lib != null && lib.classesRoots.isNotEmpty() &&
                    (lib.kind == LibraryKind.AAR) == isAar &&
                    lib.classesRoots.all { runCatching { Files.exists(Paths.get(it.path)) }.getOrDefault(false) }
                if (healthy) continue
                val src = locateLocalLibrary(module, name)
                if (src == null) {
                    depsLog.warn("local library $name of ${module.name}: no file of that name in the project")
                    continue
                }
                runCatching { registerLocalLibrary(name, isAar, localLibraryRoots(src, isAar)) }
                    .onSuccess { healed++; depsLog.info("local library $name of ${module.name} → $src") }
                    .onFailure { depsLog.warn("local library $name of ${module.name}: couldn't read $src: ${it.message}") }
            }
        }
        if (healed > 0) {
            ctx.store.save(); ctx.events.librariesChanged()
        }
        return healed > 0
    }

    /**
     * The project file a local library called [name] was added from. [localLibraryName] gives a second file
     * with the same name `name (2).ext`, so that suffix also matches the plain file name. Looked for in the
     * module's `libs/` first (where an imported file is copied), then anywhere in the module, then anywhere
     * in the project; never in `.platform`, a build directory or `.git`.
     */
    internal fun locateLocalLibrary(module: Module, name: String): Path? {
        val plain = Regex("""^(.*) \(\d+\)(\.[^.]+)$""").matchEntire(name)
            ?.let { it.groupValues[1] + it.groupValues[2] }
        val names = listOfNotNull(name, plain)
        val moduleDir = ctx.moduleRoot(module)
        moduleDir?.resolve("libs")?.let { libs ->
            names.map { libs.resolve(it) }.firstOrNull { Files.isRegularFile(it) }?.let { return it }
        }
        fun search(base: Path?): Path? {
            if (base == null || !Files.isDirectory(base)) return null
            val skip = setOf(".platform", "build", ".git", ".gradle", ".idea")
            return runCatching {
                Files.walk(base).use { s ->
                    s.filter { Files.isRegularFile(it) && it.fileName.toString() in names }
                        .filter { p -> base.relativize(p).none { it.toString() in skip } }
                        .collect(java.util.stream.Collectors.toList())
                }
            }.getOrDefault(emptyList())
                // The exact name first, then the shallowest file, then by path so the pick is stable.
                .minWithOrNull(compareBy<Path>({ names.indexOf(it.fileName.toString()) }, { it.nameCount }, { it.toString() }))
        }
        return search(moduleDir) ?: search(ctx.store.rootPath)
    }

    // ---- repositories (where libraries resolve from) ----

    /** User-added repositories, persisted one `name<TAB>url` per line; the built-ins are always prepended. */
    private val repositoriesFile: Path get() = ctx.store.rootPath.resolve(".platform/repositories.txt")

    private fun userRepositories(): List<Repository> =
        runCatching { repositoriesFile.readText() }.getOrNull()?.lineSequence()
            ?.mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size == 2 && parts[1].isNotBlank()) Repository(
                    parts[0].trim(), parts[1].trim()
                ) else null
            }?.toList().orEmpty()

    /** The repository list every resolve uses: the built-ins (Maven Central, Google) plus the user's. */
    private fun currentRepositories(): List<Repository> = DEFAULT_REPOSITORIES + userRepositories()

    /** Built-in repos (locked) + user-added repos (removable), for the Repositories manager. */
    fun repositories(): List<UiRepository> = DEFAULT_REPOSITORIES.map {
        UiRepository(
            it.name, it.url, builtin = true
        )
    } + userRepositories().map { UiRepository(it.name, it.url, builtin = false) }

    /** Add a custom repository. Rejects a blank/non-http URL or one already provided (built-in or user). */
    fun addRepository(name: String, url: String): Boolean {
        val u = url.trim()
        if (!(u.startsWith("http://") || u.startsWith("https://"))) return false
        if (currentRepositories().any { it.url.trimEnd('/') == u.trimEnd('/') }) return false
        val next = userRepositories() + Repository(name.trim().ifEmpty { u }, u)
        return writeRepositories(next).also { if (it) forgetNegativeResolutionCaches() }
    }

    /** Remove a user-added repository by URL (built-ins can't be removed). */
    fun removeRepository(url: String): Boolean {
        val u = url.trim().trimEnd('/')
        val current = userRepositories()
        val remaining = current.filterNot { it.url.trimEnd('/') == u }
        if (remaining.size == current.size) return false
        return writeRepositories(remaining).also { if (it) forgetNegativeResolutionCaches() }
    }

    /**
     * Drop every memoized "couldn't resolve this" verdict, so the next resolve genuinely re-probes. Three
     * caches record such a verdict keyed by coordinate ALONE, none of them knowing which repositories — or
     * which network conditions — produced it:
     *
     *  * the resolvers' in-memory effective-POM / Gradle-module memos hold `Optional.empty()` for a coordinate
     *    whose POM was absent — session-lived, so this one bites IMMEDIATELY, with no restart needed;
     *  * the on-disk negative cache remembers a confirmed 404 for a week, so the artifact is skipped without
     *    touching the network at all;
     *  * the reconcile marker says "this declared set is fully resolved", so with the declared set unchanged
     *    the whole re-walk is skipped.
     *
     * Called on the two events that invalidate all three: an explicit Retry, and a repository add/remove.
     * Leaving them stale on a repository edit is what made "add the repository, then re-add the dependency"
     * a no-op — the report that motivated this. Positive results are untouched (a released POM is immutable),
     * so this costs nothing beyond re-probing what genuinely wasn't found.
     */
    private fun forgetNegativeResolutionCaches() {
        depsResolver.forgetAbsentArtifacts()
        jvmDepsResolver.forgetAbsentArtifacts()
        depsCache.clearMisses()
        runCatching { java.nio.file.Files.deleteIfExists(reconcileMarker) }
    }

    private fun writeRepositories(repos: List<Repository>): Boolean = runCatching {
        Files.createDirectories(repositoriesFile.parent)
        repositoriesFile.writeText(repos.joinToString("") { "${it.name}\t${it.url}\n" })
    }.isSuccess


    // ---- module-on-module dependencies ----

    /** Modules [moduleName] may depend on: same project, not itself, not already a dep, and no cycle. */
    fun moduleDependencyTargets(moduleName: String): List<String> {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return emptyList()
        val project = ctx.projectOf(module) ?: return emptyList()
        val existing =
            module.dependencies.filterIsInstance<ModuleDependency>().map { it.target.value }.toSet()
        return project.modules.asSequence()
            .filter { it.id != module.id && it.id.value !in existing }.filterNot {
                dependsOnTransitively(
                    it, module.id, project
                )
            } // it depends on us → would cycle
            .map { it.name }.toList()
    }

    /** True if [from] depends on [targetId] directly or transitively (module-graph walk, cycle-guarded). */
    private fun dependsOnTransitively(from: Module, targetId: ModuleId, project: Project): Boolean {
        val byId = project.modules.associateBy { it.id }
        val seen = HashSet<ModuleId>()
        val stack = ArrayDeque<Module>().apply { add(from) }
        while (stack.isNotEmpty()) {
            val m = stack.removeLast()
            if (!seen.add(m.id)) continue
            for (dep in m.dependencies.filterIsInstance<ModuleDependency>()) {
                if (dep.target == targetId) return true
                byId[dep.target]?.let { stack.add(it) }
            }
        }
        return false
    }

    /** Add a module-on-module dependency from [moduleName] onto [targetModule]. An `api` scope is exported
     *  (Gradle semantics). Blocked on self/cycle/dup. */
    fun addModuleDependency(moduleName: String, targetModule: String, scope: String, variant: String? = null): UiAddResult {
        val module = ctx.modules().firstOrNull { it.name == moduleName } ?: return UiAddResult(
            false, "No module '$moduleName'."
        )
        if (targetModule == moduleName) return UiAddResult(
            false, "A module can't depend on itself."
        )
        val project =
            ctx.projectOf(module) ?: return UiAddResult(false, "No project owns '$moduleName'.")
        val target = project.modules.firstOrNull { it.name == targetModule } ?: return UiAddResult(
            false, "No module '$targetModule' in this project."
        )
        if (module.dependencies.any { it is ModuleDependency && it.target == target.id && it.variant == variant }) return UiAddResult(
            false, "'$moduleName' already depends on '$targetModule'."
        )
        if (dependsOnTransitively(target, module.id, project)) return UiAddResult(
            false, "That would create a cycle ('$targetModule' already depends on '$moduleName')."
        )
        val resolvedScope = parseScope(scope)
        try {
            project.beginModification().apply {
                module(module.id).addDependency(
                    ModuleDependency(
                        target.id, resolvedScope, exported = resolvedScope == DependencyScope.API, variant = variant
                    )
                )
                commit()
            }
        } catch (e: Exception) {
            return UiAddResult(false, "Couldn't add: ${e.message}")
        }
        // The commit above published DependenciesChanged; the hub's reaction already invalidated + re-synced.
        ctx.store.save()
        return UiAddResult(true, "Added module dependency on '$targetModule'", 0)
    }

    /** The dependency version-conflict policy every resolve in this project uses (loaded per project). */
    @Volatile
    var conflictPolicy: ConflictPolicy = loadConflictPolicy()
        private set

    fun setConflictPolicy(policy: ConflictPolicy) {
        if (policy == conflictPolicy) return
        conflictPolicy = policy
        ctx.setProjectPref(CONFLICT_POLICY_PREF, policy.name)
    }

    private fun loadConflictPolicy(): ConflictPolicy =
        ctx.projectPref(CONFLICT_POLICY_PREF)?.let { runCatching { ConflictPolicy.valueOf(it) }.getOrNull() }
            ?: ConflictPolicy.NEWEST

    /** Declare a freshly-created project's template dependencies and queue them for background resolution
     *  (called by the project factory right after the engine is built). */
    fun setPendingDependencies(deps: List<dev.ide.model.template.TemplateDependency>) {
        declareTemplateDependencies(deps)
        pendingDeps = deps
    }

    /** Tarjan-lite cycle detection over the resolved `dependsOn` [edges] — surfaces metadata cycles to the UI. */
    private fun detectCycles(edges: Map<String, List<String>>): List<List<String>> {
        val cycles = ArrayList<List<String>>()
        val done = HashSet<String>()
        val onStack = HashSet<String>()
        val stack = ArrayList<String>()
        fun dfs(node: String) {
            if (node in onStack) {
                val idx = stack.indexOf(node)
                if (idx >= 0) cycles += stack.subList(idx, stack.size).toList() + node
                return
            }
            if (node in done) return
            onStack += node; stack += node
            edges[node].orEmpty().forEach(::dfs)
            stack.removeAt(stack.lastIndex); onStack -= node; done += node
        }
        edges.keys.toList().forEach(::dfs)
        return cycles.distinctBy { it.toSet() }
    }

    override fun dispose() {
        depsScope.cancel()
    }
}

/** Directories [DependencyService.localLibraryCandidates] never descends into. */
private val SKIPPED_LOCAL_LIBRARY_DIRS = setOf("build", ".git", ".platform")
