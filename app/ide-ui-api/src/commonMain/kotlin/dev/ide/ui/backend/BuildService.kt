package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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
