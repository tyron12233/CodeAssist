package dev.ide.core

import dev.ide.build.DebugPauseReason
import dev.ide.build.DebugState
import dev.ide.build.DebugStatus
import dev.ide.core.project.ProjectManager
import dev.ide.debug.jdwp.Jdwp
import dev.ide.testkit.withTempDir
import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.RunPhase
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A debug session over a real Java console project: a breakpoint set before the run pauses it with the frames and
 * variables in the debugger's state, a step moves one line, breakpoints change while paused, and resuming runs the
 * program to its end.
 */
class DebugSessionTest {
    private val source = """
        package com.acme.dbg;

        public class Main {
            public static void main(String[] args) {
                Point p = new Point(3, 4);
                int total = 0;
                for (int i = 1; i <= 3; i++) {
                    total += square(i); // LINE:call
                }
                String label = "sum";
                System.out.println(label + " " + total + " " + p.x); // LINE:print
            }

            static int square(int x) {
                int r = x * x; // LINE:square
                return r; // LINE:return
            }

            static class Point {
                final int x;
                final int y;

                Point(int x, int y) {
                    this.x = x;
                    this.y = y;
                }
            }
        }
    """.trimIndent()

    private fun line(marker: String) = source.lines().indexOfFirst { "LINE:$marker" in it } + 1

    @Test
    fun breakpointsStepsFramesAndVariables() = withTempDir("ide-debug-session") { root ->
        ProjectManager.desktop(root.resolve("projects"))
            .create("java-console", mapOf("name" to "Debug Session", "packageName" to "com.acme.dbg")).use { ide ->
                val main = mainFile(ide.workspaceRoot)
                Files.writeString(main, source)
                val path = main.toString()
                val debug = ide.debugSessions
                debug.toggleBreakpoint(path, line("square"))

                ide.build.runTask(RunGutter.debugOf("run:app"))
                var state = awaitPaused(ide)
                assertEquals(DebugPauseReason.Breakpoint, state.reason)
                val top = state.frames.first()
                assertEquals("square", top.function)
                assertEquals(line("square"), top.line)
                assertEquals(path, top.path, "the frame is found in the project's source")
                assertEquals("1", state.variables.single { it.name == "x" }.value)
                assertEquals("main", state.frames[1].function)
                assertEquals(line("call"), state.frames[1].line)

                // The caller's locals, and an object's fields.
                debug.selectFrame(1)
                state = debug.state.value
                assertEquals(1, state.selectedFrame)
                assertEquals("0", state.variables.single { it.name == "total" }.value)
                val p = state.variables.single { it.name == "p" }
                assertEquals("Point", p.type)
                val fields = runBlocking { debug.children(assertNotNull(p.ref)) }.associate { it.name to it.value }
                assertEquals(mapOf("x" to "3", "y" to "4"), fields)

                // One line over.
                debug.step(Jdwp.STEP_OVER)
                state = awaitPaused(ide)
                assertEquals(DebugPauseReason.Step, state.reason)
                assertEquals(line("return"), state.frames.first().line)
                assertEquals("1", state.variables.single { it.name == "r" }.value)

                // Swap breakpoints while paused: square's goes, the print line's comes.
                debug.toggleBreakpoint(path, line("square"))
                debug.toggleBreakpoint(path, line("print"))
                debug.resume()
                state = awaitPaused(ide)
                assertEquals(line("print"), state.frames.first().line)
                assertEquals("14", state.variables.single { it.name == "total" }.value)
                assertEquals("\"sum\"", state.variables.single { it.name == "label" }.value)

                debug.resume()
                await(30_000) { ide.build.runConsole.value?.phase == RunPhase.Finished }
                val text = ide.build.runConsole.value?.transcript.orEmpty().joinToString("") { it.text }
                assertTrue("sum 14 3" in text, text)
                await(5_000) { debug.state.value.status == DebugStatus.Ended }
                assertEquals(DebugStatus.Ended, debug.state.value.status)
            }
    }

    /** Kotlin's top-level functions compile into a `MainKt` facade: breakpoints in them resolve by the source file. */
    @Test
    fun breakpointInAKotlinTopLevelFunction() = withTempDir("ide-debug-kotlin") { root ->
        ProjectManager.desktop(root.resolve("projects"))
            .create("kotlin-console", mapOf("name" to "Debug Kt", "packageName" to "com.acme.kt")).use { ide ->
                val main = Files.walk(ide.workspaceRoot).use { paths -> paths.filter { it.fileName.toString() == "Main.kt" }.findFirst().get() }
                val kotlin = """
                    package com.acme.kt

                    fun twice(n: Int): Int {
                        val doubled = n * 2 // LINE:twice
                        return doubled
                    }

                    fun main() {
                        val words = listOf("a", "b")
                        println("twice " + twice(words.size))
                    }
                """.trimIndent()
                Files.writeString(main, kotlin)
                val at = kotlin.lines().indexOfFirst { "LINE:twice" in it } + 1
                ide.debugSessions.toggleBreakpoint(main.toString(), at)
                ide.build.runTask(RunGutter.debugOf("run:app"))
                val state = awaitPaused(ide)
                assertEquals("twice", state.frames.first().function)
                assertEquals(at, state.frames.first().line)
                assertEquals(main.toString(), state.frames.first().path)
                assertEquals("2", state.variables.single { it.name == "n" }.value)
                ide.debugSessions.resume()
                await(30_000) { ide.build.runConsole.value?.phase == RunPhase.Finished }
                val text = ide.build.runConsole.value?.transcript.orEmpty().joinToString("") { it.text }
                assertTrue("twice 4" in text, text)
            }
    }

    private fun mainFile(root: Path): Path = Files.walk(root).use { paths ->
        paths.filter { it.fileName.toString() == "Main.java" }.findFirst().get()
    }

    private fun awaitPaused(ide: IdeServices): DebugState {
        await(60_000) { ide.debugSessions.state.value.status == DebugStatus.Paused || ide.build.runConsole.value?.phase == RunPhase.Finished }
        val state = ide.debugSessions.state.value
        if (state.status != DebugStatus.Paused) {
            fail("never paused: $state; console: " + ide.build.runConsole.value?.transcript.orEmpty().joinToString("") { it.text })
        }
        return state
    }

    private fun await(timeoutMs: Long, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < deadline) Thread.sleep(40)
    }
}
