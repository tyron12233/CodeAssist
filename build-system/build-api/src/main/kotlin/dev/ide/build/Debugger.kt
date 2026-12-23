package dev.ide.build

import dev.ide.model.Module
import dev.ide.model.Project
import dev.ide.platform.ExtensionPoint
import kotlinx.coroutines.flow.StateFlow

/** A breakpoint on a line: [line] is 1-based, [path] the source file's absolute path. */
data class LineBreakpoint(val path: String, val line: Int)

/** Where a debug session stands. */
enum class DebugStatus { Idle, Running, Paused, Ended }

/** Why the program is paused. */
enum class DebugPauseReason { Breakpoint, Step, Exception, Pause }

/**
 * One frame of the paused thread. [function] is what the frame runs and [owner] what declares it (a class or a
 * module), empty when there is nothing to add. [path] is null for code with no source in the project.
 */
data class DebugFrame(
    val function: String,
    val owner: String,
    val sourceFile: String?,
    val path: String?,
    val line: Int?,
)

/**
 * A variable, or a field or element of one. [value] is shown as text; [ref] is set when it has children, fetched
 * with [DebugSession.children].
 */
data class DebugVariable(val name: String, val type: String, val value: String, val ref: Long? = null)

/** What the debugger shows: the [status], and while paused the thread's [frames] and the selected one's [variables]. */
data class DebugState(
    val status: DebugStatus = DebugStatus.Idle,
    val reason: DebugPauseReason? = null,
    val threadName: String? = null,
    /** Innermost first. */
    val frames: List<DebugFrame> = emptyList(),
    val selectedFrame: Int = 0,
    val variables: List<DebugVariable> = emptyList(),
    /** For [DebugPauseReason.Exception]: the exception's type and message. */
    val exception: String? = null,
)

/**
 * One program under a debugger. The IDE shows [state] in the Debug tab and the editor, and sends the user's
 * commands here: off the UI thread, one at a time and in the order they were given. A command that does not apply
 * to the session's present state does nothing.
 */
interface DebugSession {
    val state: StateFlow<DebugState>

    /** Replace every breakpoint. Called before the program starts, and again on each change while it runs. */
    fun setBreakpoints(breakpoints: Set<LineBreakpoint>)

    fun resume()
    fun stepOver()
    fun stepInto()
    fun stepOut()

    /** Pause the running program where it is. */
    fun pause()

    /** End the program. */
    fun stop()

    /** Show the variables of the frame at [index] of [DebugState.frames]. */
    fun selectFrame(index: Int)

    /** The fields or elements of the value a [DebugVariable.ref] names. Valid until the program runs on. */
    suspend fun children(ref: Long): List<DebugVariable>
}

/** A program to debug: the [action] that runs it, as a [RunTaskProvider] would give it, and its [session]. */
class DebugRun(val action: RunAction, val session: DebugSession)

/**
 * Debugs the programs of a language the IDE has no debugger of its own for.
 *
 * A plugin that lists Run rows ([RunTaskProvider]) registers one of these at [DEBUGGER_EP] to have them offered
 * under Debug as well: in the Run picker, and beside the run mark in the editor.
 */
interface Debugger {
    /** Files breakpoints can be set in, by extension without the dot (`py`). */
    val fileExtensions: Set<String>

    /** Whether the Run row [taskId] can be debugged. Asked on the UI thread, so decide from the id alone. */
    fun canDebug(taskId: String): Boolean

    /** The debugged form of the Run row [taskId], or null when it is not one of [module]'s. */
    fun debug(taskId: String, project: Project, module: Module, ctx: BuildContext): DebugRun?
}

/** Debuggers plugins bring for their own languages ([Debugger]). */
val DEBUGGER_EP = ExtensionPoint<Debugger>("platform.debugger")
