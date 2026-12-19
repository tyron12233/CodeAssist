package dev.ide.core

import dev.ide.build.engine.buildDir
import dev.ide.core.project.ProjectManager
import dev.ide.testkit.withTempDir
import dev.ide.ui.backend.RunGutter
import dev.ide.ui.backend.RunStatus
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CleanProjectTest {

    @Test
    fun cleanDeletesBuildOutputAndTaskFingerprintsButKeepsSources() = withTempDir("ide-clean") { root ->
        ProjectManager.desktop(root.resolve("projects"))
            .create("java-console", mapOf("name" to "Clean Me", "packageName" to "com.acme.clean")).use { ide ->
                val module = ide.modules().single()
                val sources = Paths.get(module.dir.path).resolve("src")
                assertTrue(Files.isDirectory(sources), "the template has sources")
                val classFile = touch(buildDir(module).resolve("classes/com/acme/clean/Main.class"))
                val fingerprint = touch(ide.workspaceRoot.resolve(".platform/caches/build/compileJava_app.fp"))

                val tasks = ide.build.runTasks()
                assertEquals(RunGutter.CLEAN_PROJECT, tasks.last().id, "Clean is listed last: ${tasks.map { it.id }}")
                ide.build.runTask(RunGutter.CLEAN_PROJECT)

                assertEquals(RunStatus.Succeeded, ide.build.buildState.value.status, ide.build.buildState.value.log.toString())
                assertFalse(Files.exists(classFile))
                assertFalse(Files.exists(buildDir(module)))
                assertFalse(Files.exists(fingerprint))
                assertTrue(Files.isDirectory(sources), "sources survive a clean")
            }
    }

    @Test
    fun aBuildDirectoryThatHoldsTheModulesSourcesIsLeftAlone() = withTempDir("ide-clean-guard") { root ->
        ProjectManager.desktop(root.resolve("projects"))
            .create("java-console", mapOf("name" to "Odd Output", "packageName" to "com.acme.odd")).use { ide ->
                // Output at `<module>/classes` makes the module directory itself the build directory.
                val project = ide.store.workspace.projects.single()
                project.beginModification().apply {
                    module(project.modules.single().id).outputRelPath = "classes"
                    commit()
                }
                val module = ide.modules().single()
                assertEquals(Paths.get(module.dir.path).toAbsolutePath().normalize(), buildDir(module).toAbsolutePath().normalize())

                ide.build.runTask(RunGutter.CLEAN_PROJECT)

                assertTrue(Files.isDirectory(Paths.get(module.dir.path).resolve("src")), "sources survive")
                assertTrue(ide.build.buildState.value.log.any { "Skipped" in it.message }, ide.build.buildState.value.log.toString())
            }
    }

    @Test
    fun theDefaultBuildNeverPicksClean() = withTempDir("ide-clean-default") { root ->
        ProjectManager.desktop(root.resolve("projects"))
            .create("java-console", mapOf("name" to "Default", "packageName" to "com.acme.def")).use { ide ->
                assertTrue(ide.build.runTasks().first().id != RunGutter.CLEAN_PROJECT)
            }
    }

    private fun touch(file: Path): Path {
        Files.createDirectories(file.parent)
        Files.write(file, byteArrayOf(1, 2, 3))
        return file
    }
}
