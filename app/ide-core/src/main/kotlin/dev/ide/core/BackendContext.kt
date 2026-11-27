package dev.ide.core

import dev.ide.core.build.BuildRunner
import dev.ide.core.project.ProjectManager
import dev.ide.core.sdk.SdkManagerService
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiError
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow

/**
 * The shared engine-adapter core the per-service backend impl classes (Stage 2 of the [IdeBackend]
 * decomposition) run over. The aggregator ([IdeServicesBackend]) implements this, so the genuinely-shared
 * state — the swappable active engine, the serialized engine dispatcher + priority scheduler, the
 * epoch-keyed flow factory, the error/analytics surface — lives in one place and the service classes hold
 * only their own concern's methods.
 */
internal interface BackendContext {
    /** The active engine; throws when no project is open (only editor-reachable services use it). */
    val services: IdeServices

    /** The active engine, or null when no project is open (picker-safe services use this). */
    val servicesOrNull: IdeServices?

    /** The shared, APPLICATION-scoped SDK / toolchain download manager — resolved from the [manager] so it's
     *  reachable with no project open (the picker's Settings & Tools hub), falling back to the active engine
     *  on the manager-less (test) path. Null only when neither a manager nor an open project exists. */
    val sdkManager: dev.ide.core.sdk.SdkManagerService?

    /** The shared, APPLICATION-scoped signing-keystore registry — same resolution as [sdkManager], so keystore
     *  create/import/validate/delete work from the picker's hub before any project is open. */
    val keystoreRegistry: dev.ide.android.support.tools.KeystoreRegistry?


    /** The build/run engine for [services]: the in-process [IdeServices.buildRunner] by default, or a
     *  host-injected out-of-process runner (the `:build` daemon). The single seam the build service routes
     *  every build/run call through. See docs/build-process-isolation.md. */
    fun buildRunnerFor(services: IdeServices): BuildRunner

    /** Whether this host can run builds in a separate OS process (the `:build` daemon) — true only when a
     *  build-runner factory was injected (Android). Gates host-specific Build Runtime settings such as the
     *  build-notification permission action, which is meaningless where builds are always in-process. */
    val separateProcessBuildsSupported: Boolean

    /** Whether this host reminds someone who stopped using the app (it registered a `RETURN_NUDGE_HOST`).
     *  Gates the switch for it on the Privacy page. */
    val returnRemindersSupported: Boolean get() = false

    /** This device's Wireless debugging as an install route, when the host offers one (Android). Lists the
     *  Wireless debugging settings page. */
    val wirelessAdb: WirelessAdbPort? get() = null

    /** The single serialized worker the editor's language calls run on. */
    val engineDispatcher: CoroutineDispatcher

    /** Highest-priority editor lane (completion, and read-only requests the user is waiting on such as go to
     *  declaration): preempts background + preview. The block may suspend
     *  (a contributor may do out-of-process work off the worker); the worker frees while it waits. [op] is a
     *  fine-grained crash-breadcrumb label (see [dev.ide.platform.EngineBreadcrumb]); default → the lane name. */
    suspend fun <T> interactive(op: String = "", block: suspend () -> T): T

    /** Background editor lane (analysis/hints/semantic/folding): preempts preview, preempted by interactive.
     *  A preempted call does NOT fail: it waits for the interactive work to finish and runs again, so callers
     *  see either the result or their own cancellation. The block may suspend (a provider may do out-of-process work off the worker). [op] labels the crash
     *  breadcrumb — pass a distinct value per sub-op so a native death is not attributed to the whole lane. */
    suspend fun <T> background(op: String = "", block: suspend () -> T): T

    /** Lowest-priority editor lane (preview rendering/lowering): preempted by both, retries. [op] labels the
     *  crash breadcrumb; default → the lane name. */
    suspend fun <T> preview(op: String = "", block: suspend () -> T): T

    /** A [StateFlow] that re-points to the live engine's flow on each project swap (yields [default] with no
     *  project open). */
    fun <T> engineFlow(default: T, select: (IdeServices) -> StateFlow<T>): StateFlow<T>

    /** The project manager (preferences, project list, swap), or null for a single-project host. */
    val manager: ProjectManager?

    /** The application-wide message bus (for publishing plugin-facing lifecycle events), or null on a
     *  host with neither a manager nor an open project. See [dev.ide.plugin.editor.EditorTopics]. */
    val messageBus: dev.ide.platform.MessageBus?

    /** Bumps when the active project changes (the project service re-exposes it); 0 while none is open. */
    val projectEpoch: StateFlow<Int>

    /** Make [next] the active engine: swap it in, bump [projectEpoch], close the old one (lifecycle-owned by
     *  the aggregator). Called by the project service's open/create. */
    fun swapEngine(next: IdeServices)

    /** The plugins that were running when the open project was opened, each with its load generation
     *  ([ApplicationEnvironment.pluginLoadGeneration]): one running now that is not in here, or is a later load,
     *  arrived since, and the project takes it up only when it is opened again. */
    val pluginsAtOpen: Map<String, Int> get() = emptyMap()

    /** Close the active engine and leave no project open ([projectEpoch] back to 0). Called before the
     *  loaded project is deleted, so nothing it runs writes into the folder being removed. */
    fun closeEngine()

    /** Record an analytics event (gated on consent; no-op otherwise). */
    fun track(event: String, props: Map<String, String>)

    /** Surface an unexpected failure as the non-fatal error dialog. */
    fun showError(title: String, message: String, detail: String)

    /** The current non-fatal error to surface, or null (the diagnostics service re-exposes it). */
    val errorEvents: StateFlow<UiError?>

    /** Dismiss the shown error [id]; surfaces the next queued error. */
    fun dismissError(id: Int)

    /** The file-system epoch flow (bumped by [bumpFileSystemEpoch]); the file service re-exposes it. */
    val fileSystemEpoch: StateFlow<Int>

    /** Bump the file-system epoch so the UI re-reads the tree after a write. */
    fun bumpFileSystemEpoch()

    /** Host-formatted local time-of-day label (e.g. `14:03:21.482`). */
    fun timeLabel(): String

    // Analytics consent is cross-cutting (the settings Privacy page + the diagnostics service + the consent
    // sheet all touch it), so its manager-backed impl lives on the aggregator and is reached through here.
    fun analyticsAvailable(): Boolean
    fun analyticsConsent(): Boolean?
    fun setAnalyticsConsent(granted: Boolean)
    fun analyticsNeedsAsking(): Boolean
    fun countFeature(feature: String)

    /** Record an editor-latency sample (completion/analysis) into the aggregated perf sampler (flushed by the
     *  aggregator on close). */
    fun recordPerf(event: String, ms: Long, dims: Map<String, String> = emptyMap(), queuedMs: Long? = null)
}
