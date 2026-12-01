package dev.ide.core

import dev.ide.model.ClasspathEntryKind
import dev.ide.model.DependencyScope
import dev.ide.model.LibraryDependency
import dev.ide.testkit.withTempDir
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A local `.jar`'s configuration can be changed after it was added, like a Maven dependency's. */
class LocalLibraryScopeTest {

    @Test
    fun aLocalJarMovesToAnotherConfiguration() {
        withTempDir("local-lib-scope") { dir ->
            val jar = jar(dir.resolve("libs/tool.jar"))
            val root = dir.resolve("proj")
            IdeServices.bootstrapJavaDemo(root).use { ide ->
                assertTrue(runBlocking { ide.dependencies.addLocalLibrary("app", jar.toString(), "implementation") }.success)
                assertTrue(onRuntime(ide), "implementation puts it on the runtime classpath")

                val moved = runBlocking { ide.dependencies.updateDependency("app", "tool.jar", "", "compileOnly", emptyList()) }
                assertTrue(moved.success, moved.message)
                assertEquals(DependencyScope.COMPILE_ONLY, declared(ide).scope)
                assertFalse(onRuntime(ide), "compileOnly keeps it off the runtime classpath")
                assertTrue(onCompile(ide), "and on the compile classpath")
                // What the Dependencies screen shows.
                val node = runBlocking { ide.dependencies.moduleDependencies("app") }!!.declared.first { it.coordinate == "tool.jar" }
                assertEquals("compileOnly", node.scope)
                assertTrue(node.local)

                val same = runBlocking { ide.dependencies.updateDependency("app", "tool.jar", "", "compileOnly", emptyList()) }
                assertEquals("No changes.", same.message)
            }
            // Persisted: a reopened project has the new configuration.
            IdeServices.open(root).use { reopened -> assertEquals(DependencyScope.COMPILE_ONLY, declared(reopened).scope) }
        }
    }

    private fun declared(ide: IdeServices): LibraryDependency =
        ide.modules().first { it.name == "app" }.dependencies.filterIsInstance<LibraryDependency>().first { it.library.name == "tool.jar" }

    private fun onRuntime(ide: IdeServices) = libs(ide, DependencyScope.RUNTIME_ONLY).any { it.endsWith("tool.jar") }
    private fun onCompile(ide: IdeServices) = libs(ide, DependencyScope.IMPLEMENTATION).any { it.endsWith("tool.jar") }
    private fun libs(ide: IdeServices, scope: DependencyScope) = ide.modules().first { it.name == "app" }.classpath(scope).entries
        .filter { it.kind == ClasspathEntryKind.LIBRARY }.map { it.root.path }

    private fun jar(path: Path): Path {
        Files.createDirectories(path.parent)
        ZipOutputStream(Files.newOutputStream(path)).use { z ->
            z.putNextEntry(ZipEntry("t/T.class")); z.write(byteArrayOf(0xCA.toByte(), 0xFE.toByte())); z.closeEntry()
        }
        return path.toAbsolutePath().normalize()
    }
}
