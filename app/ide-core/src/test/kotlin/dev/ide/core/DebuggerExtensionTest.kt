package dev.ide.core

import dev.ide.build.AlwaysRun
import dev.ide.build.BuildContext
import dev.ide.build.DEBUGGER_EP
import dev.ide.build.DebugFrame
import dev.ide.build.DebugPauseReason
import dev.ide.build.DebugRun
import dev.ide.build.DebugSession
import dev.ide.build.DebugState
import dev.ide.build.DebugStatus
import dev.ide.build.DebugVariable
import dev.ide.build.Debugger
import dev.ide.build.LineBreakpoint
import dev.ide.build.RunAction
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskGraph
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.model.Module
import dev.ide.model.Project
import dev.ide.platform.PluginId
import dev.ide.testkit.withTempDir
import dev.ide.ui.backend.RunGutter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A plugin's [Debugger]: offered for its own rows and files only, and driven through the project's debuggers. */
class DebuggerExtensionTest {

    /** Pauses at the first breakpoint it was given, and ends when resumed. */
    private class ScriptSession : DebugSession {
        override val state = MutableStateFlow(DebugState())
        val resumed = CompletableDeferred<Unit>()
        var given: Set<LineBreakpoint> = emptySet()

        override fun setBreakpoints(breakpoints: Set<LineBreakpoint>) { given = breakpoints }
        fun hit() {
            val at = given.single()
            state.value = DebugState(
                DebugStatus.Paused, DebugPauseReason.Breakpoint, frames = listOf(DebugFrame("greet", "", "a.script", at.path, at.line)),
            )
        }
        override fun resume() { resumed.complete(Unit) }
        override fun stepOver() {}
        override fun stepInto() {}
        override fun stepOut() {}
        override fun pause() {}
        override fun stop() {}
        override fun selectFrame(index: Int) {}
        override suspend fun children(ref: Long): List<DebugVariable> = emptyList()
    }

    private class ScriptDebugger : Debugger {
        val session = ScriptSession()
        override val fileExtensions = setOf("script")
        override fun canDebug(taskId: String) = taskId.startsWith("script:")
        override fun debug(taskId: String, project: Project, module: Module, ctx: BuildContext): DebugRun? {
            if (taskId.substringAfter(':') != module.name) return null
            val task = object : Task, AlwaysRun {
                override val name = TaskName(":${module.name}:debugScript")
                override val inputs: TaskInputs get() = TaskInputsImpl()
                override val outputs: TaskOutputs get() = TaskOutputsImpl()
                override suspend fun execute(ctx: TaskContext): TaskResult {
                    session.hit()
                    session.resumed.await()
                    return TaskResult.Success
                }
            }
            val graph = object : TaskGraph {
                override val tasks: List<Task> = listOf(task)
                override fun dependencies(t: Task): List<Task> = emptyList()
                override fun topologicalLevels(): List<List<Task>> = listOf(tasks)
            }
            return DebugRun(RunAction("> debug ${module.name}", graph), session)
        }
    }

    @Test
    fun aPluginsProgramIsDebugged(): Unit = withTempDir("debugger-ep") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            val debugger = ScriptDebugger()
            ide.platform.extensions.register(DEBUGGER_EP, debugger, PluginId("test-plugin"))
            val module = ide.modules().first().name
            val at = LineBreakpoint("/p/a.script", 3)
            ide.debuggers.setBreakpoints(setOf(at))

            ide.build.runTask(RunGutter.debugOf("script:$module"))
            val paused = await(ide) { it.status == DebugStatus.Paused }
            assertEquals(at.path to at.line, paused.frames.single().let { it.path to it.line })

            // A change while it runs reaches it too.
            ide.debuggers.setBreakpoints(emptySet())
            assertTrue(debugger.session.given.isEmpty())

            // The session never reports its own end: the end of its run is enough.
            ide.debuggers.current.resume()
            assertEquals(DebugStatus.Ended, await(ide) { it.status == DebugStatus.Ended }.status)
        }
    }

    @Test
    fun onlyAPluginsOwnRowsAndFilesAreItsToDebug(): Unit = withTempDir("debugger-ep-rows") { dir ->
        IdeServices.bootstrapJavaDemo(dir).use { ide ->
            assertFalse(ide.debuggers.canDebugTask("script:app"), "nothing debugs a plugin's row without its debugger")
            ide.platform.extensions.register(DEBUGGER_EP, ScriptDebugger(), PluginId("test-plugin"))
            assertTrue(ide.debuggers.canDebugTask("script:app"))
            assertFalse(ide.debuggers.canDebugTask("lint:app"))
            assertTrue(ide.debuggers.canDebugFile("/p/a.script"))
            assertFalse(ide.debuggers.canDebugFile("/p/a.txt"))
        }
    }

    @Test
    fun debugIdsNameTheRunTheyDebug() {
        for (run in listOf("run:app", "run:app:com.acme.Main", "script:app", "script:app:dir/a.script")) {
            val debug = RunGutter.debugOf(run)
            assertTrue(RunGutter.isDebug(debug))
            assertEquals(run, RunGutter.runOf(debug))
            assertEquals("app", RunGutter.moduleOf(debug))
        }
        assertFalse(RunGutter.isDebug("script:app"))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun await(ide: IdeServices, condition: (DebugState) -> Boolean): DebugState =
        runBlocking { withTimeout(30_000) { ide.debuggers.session.flatMapLatest { it.state }.first(condition) } }
}
