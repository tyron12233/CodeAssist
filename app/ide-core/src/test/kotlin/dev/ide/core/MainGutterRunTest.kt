package dev.ide.core

import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.FacetTemplate
import dev.ide.model.ModuleType
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.SourceSetTemplate
import dev.ide.model.impl.ProjectModel
import dev.ide.model.impl.open
import dev.ide.platform.PluginId
import dev.ide.platform.impl.PlatformCore
import dev.ide.testkit.withTempDir
import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.RunPhase
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The editor's run marks beside each `main`: one per entry point in a console module's main sources, each
 * carrying the `run:<module>:<class>` task that launches THAT class, not the module's default main.
 */
class MainGutterRunTest {

    private class JavaLib : ModuleType {
        override val id = "java-lib"
        override val displayName = "Java Library"
        override fun defaultSourceSets(): List<SourceSetTemplate> = emptyList()
        override fun defaultFacets(): List<FacetTemplate> = emptyList()
        override fun supportedBuildSystems(): Set<BuildSystemId> = setOf(BuildSystemId.NATIVE)
    }

    private fun createWorkspace(dir: Path) {
        val platform = PlatformCore()
        try {
            ModuleTypeRegistry(platform.extensions).register(JavaLib(), PluginId("java-support"))
            val store = ProjectModel.open(dir, platform, FacetCodecRegistry())
            val javaLib = ModuleTypeRegistry(platform.extensions).resolve("java-lib")
            store.workspace.beginModification().apply { addProject("mains", BuildSystemId.NATIVE, store.vfs.root()); commit() }
            store.workspace.projects.single().beginModification().apply {
                addModule("app", javaLib).apply {
                    addSourceSet(SourceSetTemplate("main", DependencyScope.IMPLEMENTATION, mapOf("src/main/kotlin" to setOf(ContentRole.SOURCE))))
                    addSourceSet(SourceSetTemplate("test", DependencyScope.TEST_IMPLEMENTATION, mapOf("src/test/kotlin" to setOf(ContentRole.SOURCE))))
                }
                commit()
            }
            write(dir.resolve("app/src/main/kotlin/com/example/App.kt"), "package com.example\n\nfun main() {\n    println(\"from app\")\n}\n")
            write(
                dir.resolve("app/src/main/kotlin/com/example/Tool.kt"),
                "package com.example\n\nobject Tool {\n    @JvmStatic\n    fun main(args: Array<String>) {\n        println(\"from tool\")\n    }\n}\n",
            )
            write(dir.resolve("app/src/test/kotlin/com/example/Scratch.kt"), "package com.example\n\nfun main() {}\n")
            store.save()
        } finally {
            platform.dispose()
        }
    }

    @Test
    fun marksEachMainAndRunsTheOneTapped() {
        withTempDir("main-gutter") { dir ->
            createWorkspace(dir)
            IdeServices.open(dir).use { ide ->
                val tool = dir.resolve("app/src/main/kotlin/com/example/Tool.kt")
                val marks = runBlocking { ide.editorDecorations(tool, Files.readString(tool)) }.gutter
                    .filter { it.actionId?.startsWith(RunGutter.ACTION_PREFIX) == true }
                val mark = marks.single()
                assertTrue("fun main" in Files.readAllLines(tool)[mark.line], "the mark sits on main's line")
                val task = mark.actionId!!.removePrefix(RunGutter.ACTION_PREFIX)
                assertEquals("run:app:com.example.Tool", task)
                assertEquals("Run Tool", RunGutter.option(task).label)

                // A main in a test root is left to the test marks.
                val scratch = dir.resolve("app/src/test/kotlin/com/example/Scratch.kt")
                assertTrue(runBlocking { ide.editorDecorations(scratch, Files.readString(scratch)) }.gutter
                    .none { it.actionId?.startsWith(RunGutter.ACTION_PREFIX) == true })

                // The module's default would be AppKt; the tapped mark runs Tool.
                ide.build.runTask(task)
                await(120_000) { ide.build.runConsole.value?.phase == RunPhase.Finished }
                val rc = ide.build.runConsole.value
                val text = rc?.transcript?.joinToString("") { it.text } ?: ""
                assertEquals(0, rc?.exitCode, "the program should exit 0; transcript:\n$text")
                assertTrue("from tool" in text && "from app" !in text, "Tool's main should have run:\n$text")
            }
        }
    }

    private fun write(path: Path, text: String) {
        Files.createDirectories(path.parent)
        Files.writeString(path, text)
    }

    private fun await(timeoutMs: Long, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond() && System.currentTimeMillis() < deadline) Thread.sleep(40)
    }

    @Test
    fun aRememberedRunTaskIsKeptOnlyForAModuleOfThisProject() {
        val listed = listOf(
            dev.ide.ui.backend.RunTaskOption("flutterRun:my_app", "Run Flutter app · my_app", "run"),
            dev.ide.ui.backend.RunTaskOption("dartPub:my_app:get", "pub get · my_app", "build"),
        )
        fun task(id: String) = dev.ide.ui.backend.RunTaskOption(id, id, "run")
        // Listed: plainly still applies.
        assertTrue(RunGutter.stillApplies(task("flutterRun:my_app"), listed))
        // A gutter run or a plugin's test of one of this project's modules: never listed, still applies.
        assertTrue(RunGutter.stillApplies(task("run:my_app:bin.Main"), listed))
        assertTrue(RunGutter.stillApplies(task("dartTest:my_app:test/a_test.dart"), listed))
        // Remembered for the Android project that used to be at this path: its module is not here.
        assertEquals(false, RunGutter.stillApplies(task("androidRun:app:debug"), listed))
        // With nothing listed (no modules yet), nothing remembered applies.
        assertEquals(false, RunGutter.stillApplies(task("run:my_app:bin.Main"), emptyList()))
    }

    @Test
    fun currentFileRunsTheFilesFirstRunMark() {
        val main = RunGutter.ACTION_PREFIX + RunGutter.mainTaskId("app", "cn.happy.day.Practice")
        val other = RunGutter.ACTION_PREFIX + RunGutter.mainTaskId("app", "cn.happy.day.Other")
        // Marks that run nothing (a plugin's, one with no action) are passed over; the first `main` wins.
        assertEquals("run:app:cn.happy.day.Practice", RunGutter.currentFileTask(listOf(null, "plugin.action", main, other)))
        // A test file: its class mark, above the marks of its tests.
        val testClass = dev.ide.ui.backend.TestOutput.GUTTER_ACTION_PREFIX + "test:app:FooTest"
        assertEquals("test:app:FooTest", RunGutter.currentFileTask(listOf(testClass, "$testClass#bar")))
        // Nothing to run.
        assertEquals(null, RunGutter.currentFileTask(listOf(null, "plugin.action")))
        // The row is not a task: never mistaken for a main's run, and not kept as a leftover gutter run.
        assertTrue(RunGutter.isCurrentFile(dev.ide.ui.backend.RunTaskOption(RunGutter.CURRENT_FILE, "Current File", "run")))
        assertEquals(null, RunGutter.mainClassOf(RunGutter.CURRENT_FILE))
    }
}
