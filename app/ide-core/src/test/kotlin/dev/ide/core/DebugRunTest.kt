package dev.ide.core

import dev.ide.core.project.ProjectManager
import dev.ide.testkit.withTempDir
import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.RunPhase
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A Debug run compiles the program as a Run does, then starts it in a JVM of its own under a JDWP agent, attaches
 * the debugger, and carries its standard streams to the run console both ways.
 */
class DebugRunTest {

    @Test
    fun aDebugRunStartsTheProgramUnderTheDebuggerAndCarriesItsStreams() = withTempDir("ide-debug-run") { root ->
        ProjectManager.desktop(root.resolve("projects"))
            .create("java-console", mapOf("name" to "Debug Me", "packageName" to "com.acme.dbg")).use { ide ->
                val main = Files.walk(ide.workspaceRoot).use { paths ->
                    paths.filter { it.fileName.toString() == "Main.java" }.findFirst().get()
                }
                Files.writeString(
                    main,
                    """
                    package com.acme.dbg;

                    public class Main {
                        public static void main(String[] args) throws Exception {
                            System.out.print("name? ");
                            String name = new java.io.BufferedReader(new java.io.InputStreamReader(System.in)).readLine();
                            System.out.println("hello " + name);
                            System.err.println("to stderr");
                        }
                    }
                    """.trimIndent(),
                )
                assertTrue(ide.debuggers.supported(), "a desktop debugs on its own JVM")

                ide.build.runTask(RunGutter.debugOf("run:app"))
                await(60_000) { ide.build.runConsole.value?.phase == RunPhase.Running || ide.build.runConsole.value?.phase == RunPhase.Finished }
                await(10_000) { ide.debugSessions.active != null || ide.build.runConsole.value?.phase == RunPhase.Finished }
                assertTrue(ide.debugSessions.active != null, "the debugger attached: ${transcript(ide)}")

                ide.build.sendRunInput("debugger")
                await(30_000) { ide.build.runConsole.value?.phase == RunPhase.Finished }
                val text = transcript(ide)
                assertEquals(0, ide.build.runConsole.value?.exitCode, text)
                assertTrue("name? " in text, text)
                assertTrue("hello debugger" in text, text)
                assertTrue("to stderr" in text, text)
                assertTrue(ide.debugSessions.active == null, "the session ends with the program")
            }
    }

    private fun transcript(ide: IdeServices): String = ide.build.runConsole.value?.transcript.orEmpty().joinToString("") { it.text }

    private fun await(timeoutMs: Long, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < deadline) Thread.sleep(40)
    }
}
