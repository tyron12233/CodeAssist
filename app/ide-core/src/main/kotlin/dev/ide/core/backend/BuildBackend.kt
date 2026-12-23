package dev.ide.core.backend

import dev.ide.ui.backend.RunGutter
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import dev.ide.core.BackendContext
import dev.ide.core.build.BuildRunner
import dev.ide.core.IdeServices
import dev.ide.ui.backend.AppLogUi
import dev.ide.ui.backend.BuildService
import dev.ide.ui.backend.BuildState
import dev.ide.ui.backend.RunConsoleUi
import dev.ide.ui.backend.RunTaskOption
import dev.ide.ui.backend.UiPermissionDecision
import dev.ide.ui.backend.UiPermissionRequest
import dev.ide.platform.log.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** [BuildService] over the engine: build/run state, the run-task list, interactive console I/O, and the
 *  run-sandbox permission prompts. The observable flows re-point to the live engine on each project swap. */
internal class BuildBackend(private val ctx: BackendContext) : BuildService {
    /** The single point where the build/run engine is chosen — in-process or the `:build` daemon, decided by
     *  whether the host injected a remote-runner factory. See docs/build-process-isolation.md. */
    private fun runner(s: IdeServices): BuildRunner = if (debugging.value) s.buildRunner else ctx.buildRunnerFor(s)

    /**
     * True while the run last started is a Debug run. A Debug run always runs in this process, where the
     * debugger and its UI are, even where builds otherwise go to the `:build` daemon, so the console follows
     * whichever runner the last run went to.
     */
    private val debugging = MutableStateFlow(false)
    private val followScopes = java.util.concurrent.ConcurrentHashMap<IdeServices, CoroutineScope>()

    /** [services] is closing: end what [follow] started for it, which would keep it in memory otherwise. */
    fun engineClosed(services: IdeServices) {
        followScopes.remove(services)?.cancel()
    }

    /** [pick]'s flow from the runner the last run went to: the in-process one during a Debug run. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> follow(s: IdeServices, pick: (BuildRunner) -> StateFlow<T>): StateFlow<T> {
        val chosen = ctx.buildRunnerFor(s)
        if (chosen === s.buildRunner) return pick(chosen)
        return debugging.flatMapLatest { if (it) pick(s.buildRunner) else pick(chosen) }
            .stateIn(followScopes.computeIfAbsent(s) { CoroutineScope(SupervisorJob() + Dispatchers.Default) }, SharingStarted.Eagerly, pick(chosen).value)
    }

    override val buildState: StateFlow<BuildState> = ctx.engineFlow(BuildState()) { follow(it) { r -> r.buildState } }
    /**
     * The Run picker's tasks. Detection parses the module's sources, so a failure there (a 3.51.2 Run tap died in
     * the Kotlin main scan) is logged at ERROR, which analytics counts as `error_logged`, and gives an empty list
     * instead of reaching the UI.
     */
    override fun runTasks(): List<RunTaskOption> = try {
        withDebugRows(ctx.buildRunnerFor(ctx.services).runTasks())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.logger("ide.run").error("listing run tasks failed", e)
        emptyList()
    }
    // The UI's entry: start, never block the main thread while the run is prepared (see BuildService.startTask).
    override fun runTask(id: String) {
        debugging.value = RunGutter.isDebug(id) && ctx.services.debuggers.canDebugTask(RunGutter.runOf(id))
        beforeBuild { it.startTask(id) }
    }

    override fun runBuild() {
        debugging.value = false
        beforeBuild { it.startBuild() }
    }

    /** Each module's own Run row followed by its Debug row, where the program can be debugged here. */
    private fun withDebugRows(tasks: List<RunTaskOption>): List<RunTaskOption> {
        val debuggers = ctx.services.debuggers
        if (!debuggers.supported()) return tasks
        return tasks.flatMap { task ->
            // `<kind>:<module>`; a longer id is one file or class of the module, whose run mark offers Debug.
            val module = RunGutter.moduleOf(task.id)?.takeIf { task.id.endsWith(":$it") }
            if (module != null && debuggers.canDebugTask(task.id)) {
                listOf(task, RunTaskOption(RunGutter.debugOf(task.id), "Debug $module", "debug"))
            } else listOf(task)
        }
    }

    /** Where a build waits for its project to sync first; see [beforeBuild]. */
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Start a build with [start], syncing the project first when its importer asks for that and is out of date
     * ([IdeServices.syncBeforeBuildIfNeeded]): a Flutter app whose `pub get` brought in a plugin builds with the
     * plugin's module in place. Here, in the IDE's process, because the `:build` daemon reads the model from
     * disk. A project whose importer does not ask starts at once, on the caller's thread, as it always has.
     */
    private fun beforeBuild(start: (BuildRunner) -> Unit) {
        val services = ctx.services
        // Preferences and project settings are written in the background, and the `:build` process reads the
        // build settings (the variant among them) from those files: a setting changed just before Run must be in
        // them before the build starts.
        val manager = ctx.manager
        val flushPrefs = manager?.preferencesPending() == true
        val flushProjectPrefs = services.projectPrefsPending()
        val sync = services.syncsBeforeBuild()
        if (!flushPrefs && !flushProjectPrefs && !sync) return start(runner(services))
        syncScope.launch {
            if (flushPrefs) runCatching { manager?.flushPreferences() }
            if (flushProjectPrefs) runCatching { services.flushProjectPrefs() }
            if (sync) runCatching { services.syncBeforeBuildIfNeeded() }
                .onFailure { log.warn("sync before build failed; building with the model as it is", it) }
            start(runner(services))
        }
    }
    override fun stopBuild() = runner(ctx.services).stopBuild()

    override val runConsole: StateFlow<RunConsoleUi?> = ctx.engineFlow<RunConsoleUi?>(null) { follow(it) { r -> r.runConsole } }
    override fun sendRunInput(text: String) = runner(ctx.services).sendRunInput(text)
    override fun closeRunInput() = runner(ctx.services).closeRunInput()
    override fun sendRunPointer(action: Int, x: Float, y: Float) = runner(ctx.services).sendRunPointer(action, x, y)
    override fun sendRunKey(action: Int, keyCode: Int, keyChar: Char) = runner(ctx.services).sendRunKey(action, keyCode, keyChar)
    override fun sendRunScroll(x: Float, y: Float, notches: Int) = runner(ctx.services).sendRunScroll(x, y, notches)
    override fun setRunSurfaceSize(widthPx: Int, heightPx: Int) = runner(ctx.services).setRunSurfaceSize(widthPx, heightPx)

    override val permissionRequest: StateFlow<UiPermissionRequest?> =
        ctx.engineFlow<UiPermissionRequest?>(null) { follow(it) { r -> r.permissionRequest } }
    override fun answerPermission(id: Int, decision: UiPermissionDecision) = runner(ctx.services).answerPermission(id, decision)

    override val appLog: StateFlow<AppLogUi> = ctx.engineFlow(AppLogUi()) { runner(it).appLog }
    override fun clearAppLog() = runner(ctx.services).clearAppLog()

    override fun listVariants(moduleName: String): List<String> = ctx.services.listVariants(moduleName)
    override fun activeVariant(moduleName: String): String? = ctx.services.activeVariant(moduleName)
    override fun setActiveVariant(moduleName: String, variant: String) = ctx.services.setActiveVariant(moduleName, variant)

    private companion object {
        val log = Log.logger("ide.build")
    }
}
