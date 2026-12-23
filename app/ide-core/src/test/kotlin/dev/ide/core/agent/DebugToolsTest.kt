package dev.ide.core.agent

import dev.ide.core.IdeServicesBackend
import dev.ide.core.project.ProjectManager
import dev.ide.testkit.withTempDir
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The agent debugs a real console program from a breakpoint to its end. */
class DebugToolsTest {
    private val source = """
        package com.acme.dbg;

        public class Main {
            public static void main(String[] args) {
                int total = 0;
                int[] parts = {2, 3};
                for (int p : parts) {
                    total += p;
                }
                System.out.println("total " + total);
            }
        }
    """.trimIndent()

    @Test
    fun `it stops at a breakpoint, looks, steps, and runs to the end`(): Unit = withTempDir("agent-debug") { root ->
        val manager = ProjectManager.desktop(root.resolve("projects"))
        manager.create("java-console", mapOf("name" to "Agent Debug", "packageName" to "com.acme.dbg")).use { ide ->
            val main = Files.walk(ide.workspaceRoot).use { all -> all.filter { it.fileName.toString() == "Main.java" }.findFirst().get() }
            Files.writeString(main, source)
            val path = ide.workspaceRoot.relativize(main).toString()
            val line = source.lines().indexOfFirst { "total +=" in it } + 1
            val backend = IdeServicesBackend(ide)
            val tools = DebugTools({ ide }) { backend.build.runTask(it) }.tools
            runBlocking {
                assertTrue(tools.call("debug_step", "action" to "resume").isError, "nothing is running")
                assertTrue(tools.call("debug_breakpoints", "action" to "set", "path" to "../x.java", "line" to 1).isError)
                assertTrue("$line" in tools.call("debug_breakpoints", "action" to "set", "path" to path, "line" to line).content)
                assertEquals(listOf(true), ide.debugSessions.changes.value.map { it.on }, "the editor is told")

                val stop = tools.call("debug_start").content
                assertTrue("Paused (breakpoint)" in stop && "> $line:" in stop && "total: int = 0" in stop, stop)
                val ref = Regex("""parts: .*\[ref (\d+)]""").find(stop)!!.groupValues[1].toInt()
                assertTrue("= 3" in tools.call("debug_inspect", "ref" to ref).content)
                assertTrue(tools.call("debug_start").isError, "one session at a time")

                assertTrue("total: int = 2" in tools.call("debug_step", "action" to "over").content)
                tools.call("debug_breakpoints", "action" to "clear", "path" to path, "line" to line)
                val end = tools.call("debug_step", "action" to "resume")
                assertFalse(end.isError, end.content)
                assertTrue("ended" in end.content, end.content)

                // With no breakpoint left it runs through.
                val whole = tools.call("debug_start").content
                assertTrue("ended" in whole && "total 5" in whole, whole)

                Files.writeString(main, source.replace("int total = 0;", "int total = nope;"))
                val broken = tools.call("debug_start")
                assertTrue(broken.isError && "build failed" in broken.content, broken.content)
            }
        }
    }
}
