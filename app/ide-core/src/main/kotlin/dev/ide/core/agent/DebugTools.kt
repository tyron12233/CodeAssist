package dev.ide.core.agent

import dev.ide.agent.AgentTool
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import dev.ide.agent.toolSchema
import dev.ide.build.DebugState
import dev.ide.build.DebugStatus
import dev.ide.build.DebugVariable
import dev.ide.core.IdeServices
import dev.ide.debug.jdwp.Jdwp
import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.RunPhase
import dev.ide.ui.backend.RunStatus
import dev.ide.ui.backend.consoleText
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The debugger for the agent: the breakpoints and the session the editor's gutter and Debug tab show, so the user
 * can follow along and take over.
 *
 * Every tool that lets the program run answers at its next stop: a breakpoint, a finished step, an uncaught
 * exception or the program's end. A program that does neither within [RUN_TIMEOUT_MS] is reported as running.
 */
internal class DebugTools(
    private val engine: () -> IdeServices?,
    /** Starts a task as the Run button would, which is what puts a Debug run in this process with its console. */
    private val startTask: (String) -> Unit,
) {
    val tools: List<AgentTool> = listOf(breakpoints(), start(), step(), inspect())

    private fun breakpoints() = tool(
        name = "debug_breakpoints",
        description = "List, set or clear line breakpoints in the project's Java and Kotlin files. They are the ones the " +
            "user sees in the editor's gutter: leave theirs alone, and clear your own when you are done.",
        parameters = toolSchema {
            string("action", "What to do.", enum = listOf("list", "set", "clear"))
            string("path", "The source file.", required = false)
            integer("line", "1-based line, one with code on it.", required = false)
        },
        mutating = false,
        summary = { "${it.optString("action")} breakpoint ${it.optString("path")?.substringAfterLast('/').orEmpty()}:${it.optInt("line") ?: ""}".trimEnd(':', ' ') },
    ) { svc, args ->
        val sessions = svc.debugSessions
        when (val action = args.string("action")) {
            "list" -> Unit
            "set", "clear" -> {
                val file = args.optString("path")?.let { resolve(svc.workspaceRoot, it) }
                    ?: return@tool error("$action needs path, a file of the project.")
                val line = args.optInt("line") ?: return@tool error("$action needs line.")
                if (!file.toString().endsWith(".java") && !file.toString().endsWith(".kt")) return@tool error("Breakpoints go in Java and Kotlin files.")
                val lines = Files.readAllLines(file).size
                if (line !in 1..lines) return@tool error("${file.fileName} has $lines lines.")
                sessions.setBreakpoint(file.toString(), line, on = action == "set")
            }
            else -> return@tool error("Unknown action \"$action\".")
        }
        val all = sessions.breakpoints.value.sortedWith(compareBy({ it.path }, { it.line }))
        ok(if (all.isEmpty()) "No breakpoints." else all.joinToString("\n", "Breakpoints:\n") { "${it.path}:${it.line}" })
    }

    private fun start() = tool(
        name = "debug_start",
        description = "Build a console module and run its main() under the debugger, returning when it first stops (a " +
            "breakpoint, an uncaught exception) or ends. Set breakpoints first. Android apps cannot be debugged here.",
        parameters = toolSchema { string("module", "The module to run. Defaults to the first that can run.", required = false) },
        mutating = true,
        summary = { "debug ${it.optString("module") ?: "program"}" },
    ) { svc, args ->
        val sessions = svc.debugSessions
        if (sessions.active != null) return@tool error("A program is already being debugged. Use debug_step stop first.")
        val build = svc.buildRunner
        if (build.buildState.value.status == RunStatus.Running) return@tool error("A build is already running. Try again once it finishes.")
        val runnable = build.runTasks().map { it.id }.filter { it.startsWith("run:") }.map { it.removePrefix("run:") }
        val module = args.optString("module")?.takeIf { it.isNotBlank() } ?: runnable.firstOrNull()
            ?: return@tool error("No module of this project has a main() to debug.")
        if (module !in runnable) return@tool error("\"$module\" cannot be run. Modules that can: ${runnable.joinToString()}.")
        val before = build.runConsole.value?.id
        startTask(RunGutter.debugOf("run:$module"))
        var building = false
        var attached = false
        val stopped = withTimeoutOrNull(BUILD_TIMEOUT_MS) {
            while (true) {
                val status = build.buildState.value.status
                if (status == RunStatus.Running) building = true
                val console = build.runConsole.value?.takeIf { it.id != before }
                if (sessions.active != null && sessions.state.value.status == DebugStatus.Paused) {
                    attached = true
                    break
                }
                if (console?.phase == RunPhase.Finished) break
                if (building && status == RunStatus.Failed && console == null) break
                // Attached and running on: the build is over, so only the program is still to be waited for.
                if (sessions.active != null) {
                    attached = true
                    withTimeoutOrNull(RUN_TIMEOUT_MS) { sessions.state.first { it.status != DebugStatus.Running } }
                    break
                }
                delay(POLL_MS)
            }
        } != null
        if (!stopped) return@tool error("The program did not start within ${BUILD_TIMEOUT_MS / 1000}s.")
        // A console opens before the build, so one with no exit code is a program that never ran.
        if (!attached && build.runConsole.value?.takeIf { it.id != before }?.exitCode == null) {
            withTimeoutOrNull(SETTLE_MS) { build.buildState.first { it.status != RunStatus.Running } }
            val state = build.buildState.value
            val problems = state.diagnostics.joinToString("\n") { d -> "${d.severity} ${d.message}" + if (d.file != null && d.line >= 0) " (${d.file}:${d.line})" else "" }
            return@tool error("The build failed.\n" + problems.ifBlank { state.log.takeLast(40).joinToString("\n") { it.message } })
        }
        ok(report(svc))
    }

    private fun step() = tool(
        name = "debug_step",
        description = "Move the debugged program: over, into or out (one line), resume (to the next stop), pause it where " +
            "it is, or stop (end it). Returns where it stopped, with the frames and variables there.",
        parameters = toolSchema { string("action", "How to move.", enum = listOf("over", "into", "out", "resume", "pause", "stop")) },
        // It runs the project's code, as run_program does. That also keeps it out of the parallel batch.
        mutating = true,
        summary = { "debugger: ${it.optString("action").orEmpty()}" },
    ) { svc, args ->
        val sessions = svc.debugSessions
        if (sessions.active == null) return@tool error("No program is being debugged. Use debug_start.")
        val paused = sessions.state.value.status == DebugStatus.Paused
        val action = args.string("action")
        if (action in RESUMES && !paused) return@tool error("The program is running, not paused. Use debug_step pause, or set a breakpoint.")
        when (action) {
            "over" -> sessions.step(Jdwp.STEP_OVER)
            "into" -> sessions.step(Jdwp.STEP_INTO)
            "out" -> sessions.step(Jdwp.STEP_OUT)
            "resume" -> sessions.resume()
            "pause" -> sessions.pause()
            "stop" -> sessions.stop()
            else -> return@tool error("Unknown action \"$action\".")
        }
        withTimeoutOrNull(RUN_TIMEOUT_MS) {
            sessions.state.first { if (action == "stop") it.status == DebugStatus.Ended else it.status != DebugStatus.Running }
        }
        ok(report(svc))
    }

    private fun inspect() = tool(
        name = "debug_inspect",
        description = "Look at the paused program: its position, frames and the variables of one frame. Pass ref (shown " +
            "beside an object or array) to see its fields or elements instead.",
        parameters = toolSchema {
            integer("frame", "Which frame's variables, 0 being the innermost.", required = false)
            integer("ref", "The object or array to open.", required = false)
        },
        mutating = false,
        summary = { "inspect ${it.optInt("ref")?.let { r -> "#$r" } ?: "frame ${it.optInt("frame") ?: 0}"}" },
    ) { svc, args ->
        val sessions = svc.debugSessions
        if (sessions.state.value.status != DebugStatus.Paused) return@tool error("The program is not paused.")
        val ref = args.optString("ref")?.toLongOrNull() ?: args.optInt("ref")?.toLong()
        if (ref != null) {
            val children = sessions.children(ref)
            return@tool ok(if (children.isEmpty()) "Nothing inside #$ref." else children.joinToString("\n", limit = MAX_VARIABLES, transform = ::describe))
        }
        args.optInt("frame")?.let { sessions.selectFrame(it) }
        ok(report(svc))
    }

    // --- shared ---

    private suspend fun report(svc: IdeServices): String {
        // The debugger lets go of a program a moment before the run is over: its last output and exit code are
        // still to come, and until then the next run would be refused as one too many.
        if (svc.debugSessions.active == null) {
            withTimeoutOrNull(SETTLE_MS) { svc.buildRunner.buildState.first { it.status != RunStatus.Running } }
            withTimeoutOrNull(SETTLE_MS) { svc.buildRunner.runConsole.first { it == null || it.phase == RunPhase.Finished } }
        }
        val state = svc.debugSessions.state.value
        val output = consoleText(svc.buildRunner.runConsole.value?.transcript.orEmpty()).trim()
        return buildString {
            when (state.status) {
                DebugStatus.Paused -> paused(state)
                DebugStatus.Running -> append(
                    "The program is still running after ${RUN_TIMEOUT_MS / 1000}s. It may be waiting for input in the " +
                        "user's console, or busy: debug_step pause shows where it is.",
                )
                else -> append("The program has ended")
                    .append(svc.buildRunner.runConsole.value?.exitCode?.let { " with exit code $it" } ?: "").append('.')
            }
            if (output.isNotEmpty()) append("\n\nOutput so far:\n").append(output.takeLast(OUTPUT_CHARS))
        }
    }

    private fun StringBuilder.paused(state: DebugState) {
        append("Paused (").append(state.reason?.name?.lowercase() ?: "stopped").append(") in thread ").append(state.threadName ?: "?")
        state.exception?.let { append("\nException: ").append(it) }
        append("\nFrames:")
        state.frames.take(MAX_FRAMES).forEachIndexed { i, f ->
            append("\n").append(if (i == state.selectedFrame) "> " else "  ").append(i).append(' ')
                .append(f.owner).append('.').append(f.function).append(" (").append(f.sourceFile ?: "?").append(':').append(f.line ?: "?").append(')')
        }
        if (state.frames.size > MAX_FRAMES) append("\n  and ${state.frames.size - MAX_FRAMES} more")
        val at = state.frames.getOrNull(state.selectedFrame)
        val path = at?.path
        val line = at?.line
        if (path != null && line != null) {
            append("\n\n").append(path).append(':')
            val source = runCatching { Files.readAllLines(Paths.get(path)) }.getOrDefault(emptyList())
            for (n in (line - 3).coerceAtLeast(1)..(line + 3).coerceAtMost(source.size)) {
                append("\n").append(if (n == line) "> " else "  ").append(n).append(": ").append(source[n - 1])
            }
        }
        append("\n\nVariables:")
        if (state.variables.isEmpty()) append(" none")
        state.variables.take(MAX_VARIABLES).forEach { append("\n  ").append(describe(it)) }
    }

    private fun describe(v: DebugVariable): String =
        "${v.name}: ${v.type} = ${v.value.take(VALUE_CHARS)}" + (v.ref?.let { "  [ref $it]" } ?: "")

    private fun resolve(root: Path, path: String): Path? {
        val file = runCatching { root.resolve(path).normalize() }.getOrNull() ?: return null
        return file.takeIf { it.startsWith(root) && Files.isRegularFile(it) }
    }

    private fun tool(
        name: String,
        description: String,
        parameters: String,
        mutating: Boolean,
        summary: (ToolArgs) -> String,
        run: suspend (IdeServices, ToolArgs) -> ToolExecutionResult,
    ): AgentTool = object : AgentTool {
        override val spec = ToolSpec(name = name, description = description, parameters = parameters)
        override val mutating = mutating
        override fun summarize(args: ToolArgs) = summary(args)

        // A command to the debugged program is a round trip that can wait, so never on the caller's thread.
        override suspend fun execute(args: ToolArgs): ToolExecutionResult = withContext(Dispatchers.IO) {
            val svc = engine() ?: return@withContext error("No project is open.")
            if (!svc.debuggers.canDebugTask("run:")) return@withContext error("Programs cannot be debugged on this device.")
            run(svc, args)
        }
    }

    private companion object {
        val RESUMES = setOf("over", "into", "out", "resume")
        const val BUILD_TIMEOUT_MS = 600_000L
        const val RUN_TIMEOUT_MS = 30_000L
        const val POLL_MS = 50L
        const val SETTLE_MS = 5_000L
        const val MAX_FRAMES = 20
        const val MAX_VARIABLES = 60
        const val VALUE_CHARS = 400
        const val OUTPUT_CHARS = 3_000

        fun ok(text: String) = ToolExecutionResult.ok(text)
        fun error(text: String) = ToolExecutionResult.error(text)
    }
}
