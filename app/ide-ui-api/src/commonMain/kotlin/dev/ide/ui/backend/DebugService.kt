package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A line breakpoint: [line] is 1-based. */
data class UiBreakpoint(val path: String, val line: Int)

/** A breakpoint the agent set or cleared; [line] is 1-based and [seq] grows by one with each. */
data class UiBreakpointChange(val seq: Long, val path: String, val line: Int, val on: Boolean)

enum class UiDebugStatus { Idle, Running, Paused, Ended }

enum class UiPauseReason { Breakpoint, Step, Exception, Pause }

/** One frame of the paused thread. [path] is null for code with no source in the project; [line] is 1-based. */
data class UiDebugFrame(val className: String, val methodName: String, val sourceFile: String?, val path: String?, val line: Int?)

/** A variable, field or element; [ref] is set when it expands (see [DebugService.children]). */
data class UiDebugVariable(val name: String, val type: String, val value: String, val ref: Long? = null)

data class UiDebugState(
    val status: UiDebugStatus = UiDebugStatus.Idle,
    val reason: UiPauseReason? = null,
    val threadName: String? = null,
    val frames: List<UiDebugFrame> = emptyList(),
    val selectedFrame: Int = 0,
    val variables: List<UiDebugVariable> = emptyList(),
    val exception: String? = null,
)

/**
 * The debugger: line breakpoints, and the session a Debug run starts (see the Run picker's Debug rows). While the
 * program is paused, [state] carries the paused thread's frames and the selected frame's variables.
 */
interface DebugService {
    /** Whether programs can be debugged here; false hides breakpoints and Debug. */
    fun supported(): Boolean = false

    /** Whether breakpoints can be set in the file at [path]. */
    fun canDebugFile(path: String): Boolean = false

    /** Whether the Run task [taskId] can be started under the debugger. */
    fun canDebugTask(taskId: String): Boolean = false

    val state: StateFlow<UiDebugState>

    /** The latest breakpoint changes made outside the editor, oldest first; the host takes them into its own set. */
    val breakpointChanges: StateFlow<List<UiBreakpointChange>> get() = MutableStateFlow(emptyList())

    /** Replace every breakpoint (the host keeps them, per project). */
    fun setBreakpoints(breakpoints: Set<UiBreakpoint>) {}

    fun resume() {}
    fun stepOver() {}
    fun stepInto() {}
    fun stepOut() {}
    fun pause() {}
    fun stop() {}
    fun selectFrame(index: Int) {}

    /** The fields or elements of the value a [UiDebugVariable.ref] names. */
    suspend fun children(ref: Long): List<UiDebugVariable> = emptyList()

    /** A host with no debugger. */
    object Unsupported : DebugService {
        override val state: StateFlow<UiDebugState> = MutableStateFlow(UiDebugState())
    }
}
