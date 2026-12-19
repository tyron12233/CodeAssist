package dev.ide.core.debug

/** A line breakpoint: [line] is 1-based, [path] the source file's absolute path. */
data class Breakpoint(val path: String, val line: Int)

/** Where a debug session stands. */
enum class DebugStatus { Idle, Running, Paused, Ended }

/** Why the program is paused. */
enum class PauseReason { Breakpoint, Step, Exception, Pause }

/** One frame of the paused thread, innermost first. [path] is null for code with no source in the project. */
data class DebugFrame(
    val className: String,
    val methodName: String,
    val sourceFile: String?,
    val path: String?,
    val line: Int?,
)

/**
 * A variable or a field, element or `this`. [value] is shown as text; [ref] is set when it has children
 * (an object's fields, an array's elements), fetched with [DebugSessions.children].
 */
data class DebugVariable(val name: String, val type: String, val value: String, val ref: Long? = null)

/** What the debugger shows: the session's [status], and while paused the thread's frames and the selected one's variables. */
data class DebugState(
    val status: DebugStatus = DebugStatus.Idle,
    val reason: PauseReason? = null,
    val threadName: String? = null,
    val frames: List<DebugFrame> = emptyList(),
    val selectedFrame: Int = 0,
    val variables: List<DebugVariable> = emptyList(),
    /** For [PauseReason.Exception]: the exception's type and message. */
    val exception: String? = null,
)
