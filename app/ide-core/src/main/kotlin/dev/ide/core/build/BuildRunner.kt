package dev.ide.core.build

import dev.ide.ui.backend.AppLogUi
import dev.ide.ui.backend.BuildState
import dev.ide.ui.backend.RunConsoleUi
import dev.ide.ui.backend.RunTaskOption
import dev.ide.ui.backend.UiPermissionDecision
import dev.ide.ui.backend.UiPermissionRequest
import kotlinx.coroutines.flow.StateFlow

/**
 * The swappable seam between the UI and the actual build/run engine. Mirrors the build/run subset of
 * [dev.ide.ui.backend.BuildService] exactly, so the backend ([dev.ide.core.backend.BuildBackend]) routes
 * every build/run call through it without knowing where the work runs.
 *
 * Today only [InProcessBuildRunner] exists — build/run in the IDE's own process. A future RemoteBuildRunner
 * (in :ide-android) will implement this same surface over IPC to a separate `:build` OS process, so a build
 * OOM or a user-program crash kills only that process, not the IDE. See `docs/build-process-isolation.md`.
 */
interface BuildRunner {
    val buildState: StateFlow<BuildState>
    val runConsole: StateFlow<RunConsoleUi?>
    val permissionRequest: StateFlow<UiPermissionRequest?>
    val appLog: StateFlow<AppLogUi>
    fun runTasks(): List<RunTaskOption>
    fun runTask(id: String)
    fun runBuild()

    /** [runTask] for a caller on the UI thread: returns at once. The default suits a runner whose [runTask]
     *  already does (the `:build` daemon's sends a request). */
    fun startTask(id: String) = runTask(id)

    /** [runBuild] for a caller on the UI thread; see [startTask]. */
    fun startBuild() = runBuild()
    fun stopBuild()
    fun sendRunInput(text: String)
    fun closeRunInput()
    fun sendRunPointer(action: Int, x: Float, y: Float)
    fun sendRunKey(action: Int, keyCode: Int, keyChar: Char)
    fun sendRunScroll(x: Float, y: Float, notches: Int)
    fun setRunSurfaceSize(widthPx: Int, heightPx: Int)
    fun answerPermission(id: Int, decision: UiPermissionDecision)
    fun clearAppLog()

    /** Warm the compiler this runner builds with, so the first Run does not pay its cold start. Called once,
     *  when the runner is chosen for a project; a runner whose compiler lives elsewhere forwards it there. */
    fun warmCompiler() {}

    /**
     * Facts about the last finished build that only this runner can see, for the `build_result` event: its heap
     * peak (`peak_heap_mb`, `min_headroom_mb`, `heap_max_mb`, `peak_live_mb`) in whichever process ran it,
     * and for a runner in another process how that process started for it (`daemon_start`). Keys and values from closed sets and
     * numbers only. Empty when there is nothing to say. May block briefly (a runner elsewhere asks over IPC), so
     * never call it on the main thread.
     */
    fun buildFacts(): Map<String, String> = emptyMap()

    /** Let go of what this runner holds outside the project's engine (a binding to another process). Called once
     *  the project is closed or replaced; nothing else is called on the runner after it. */
    fun close() {}
}

/**
 * Runs the build/run in the IDE's own process by delegating straight to the workspace [BuildService] — the
 * behavior that existed before the seam. No logic moved here; this is purely the in-process arm of
 * [BuildRunner].
 */
internal class InProcessBuildRunner(
    private val build: dev.ide.core.services.BuildService,
    private val warm: () -> Unit = {},
) : BuildRunner {
    override fun warmCompiler() = warm()
    override fun buildFacts(): Map<String, String> = build.lastBuildPeak?.let {
        mapOf(
            "peak_heap_mb" to it.usedMb.toString(),
            "min_headroom_mb" to it.headroomMb.toString(),
            "heap_max_mb" to it.maxMb.toString(),
        ) + (it.liveMb?.let { live -> mapOf("peak_live_mb" to live.toString()) } ?: emptyMap())
    } ?: emptyMap()
    override val buildState: StateFlow<BuildState> get() = build.buildState
    override val runConsole: StateFlow<RunConsoleUi?> get() = build.runConsole
    override val permissionRequest: StateFlow<UiPermissionRequest?> get() = build.permissionRequest
    override val appLog: StateFlow<AppLogUi> get() = build.appLog
    override fun clearAppLog() = build.clearAppLog()
    override fun runTasks(): List<RunTaskOption> = build.runTasks()
    override fun runTask(id: String) = build.runTask(id)
    override fun runBuild() = build.runBuild()
    override fun startTask(id: String) = build.startTask(id)
    override fun startBuild() = build.startBuild()
    override fun stopBuild() = build.stopBuild()
    override fun sendRunInput(text: String) = build.sendRunInput(text)
    override fun closeRunInput() = build.closeRunInput()
    override fun sendRunPointer(action: Int, x: Float, y: Float) = build.sendRunPointer(action, x, y)
    override fun sendRunKey(action: Int, keyCode: Int, keyChar: Char) = build.sendRunKey(action, keyCode, keyChar)
    override fun sendRunScroll(x: Float, y: Float, notches: Int) = build.sendRunScroll(x, y, notches)
    override fun setRunSurfaceSize(widthPx: Int, heightPx: Int) = build.setRunSurfaceSize(widthPx, heightPx)
    override fun answerPermission(id: Int, decision: UiPermissionDecision) = build.answerPermission(id, decision)
}
