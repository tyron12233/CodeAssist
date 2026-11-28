package dev.ide.core

import dev.ide.model.LibraryDependency
import dev.ide.testkit.withTempDir
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [dev.ide.core.services.DependencyService.addDependencies] adds several coordinates as one change (the Learn
 * Compose scratch attaches five libraries this way instead of five resolves and five reindexes). The result has
 * to match adding them one by one: every coordinate declared in order, persisted to `module.toml`, and its
 * closure on the module's classpath. A second call finds them already present and still succeeds.
 *
 * Offline, like [DeclaredDependencyPersistenceTest]: the fixture coordinates are seeded into the resolver's
 * on-disk store.
 */
class BatchAddDependenciesTest {

    private val group = "com.example.batch"
    private val libA = "$group:lib-a:1.0.0"
    private val libB = "$group:lib-b:1.0.0"

    @Test
    fun aBatchDeclaresEveryCoordinateAndPersistsThem() {
        withTempDir("ide-dep-batch") { dir ->
            val root = dir.resolve("proj")
            IdeServices.bootstrapJavaDemo(root).use { ide ->
                seedOfflineRepository(root)
                val result = runBlocking { ide.dependencies.addDependencies("app", listOf(libA, libB), "implementation") }
                assertTrue(result.success, result.message)
                assertEquals(listOf(libA, libB), declaredLibraries(ide), "both declared in the open model, in order")
                val classpath = ide.store.workspace.libraryTable.libraries.flatMap { lib -> lib.classesRoots.map { it.path } }
                for (jar in listOf("lib-a-1.0.0.jar", "lib-b-1.0.0.jar", "shared-1.0.0.jar")) {
                    assertTrue(classpath.any { it.endsWith(jar) }, "$jar should be on the classpath; got $classpath")
                }

                val again = runBlocking { ide.dependencies.addDependencies("app", listOf(libA, libB), "implementation") }
                assertTrue(again.success, again.message)
                assertTrue("already present" in again.message, again.message)
                assertEquals(listOf(libA, libB), declaredLibraries(ide), "a repeat adds nothing")
            }
            IdeServices.open(root).use { ide ->
                assertEquals(listOf(libA, libB), declaredLibraries(ide), "and both were persisted")
            }
        }
    }

    private fun declaredLibraries(ide: IdeServices): List<String> =
        ide.modules().first { it.name == "app" }.dependencies.filterIsInstance<LibraryDependency>().map { it.library.name }

    // ---- offline fixture repository (same layout as DeclaredDependencyPersistenceTest) ----------------------

    private fun seedOfflineRepository(root: Path) {
        publish(root, "lib-a", "1.0.0", dependsOn = "shared" to "1.0.0")
        publish(root, "lib-b", "1.0.0")
        publish(root, "shared", "1.0.0")
    }

    private fun publish(root: Path, name: String, version: String, dependsOn: Pair<String, String>? = null) {
        val rel = "${group.replace('.', '/')}/$name/$version/$name-$version"
        write(root.resolve(CACHE).resolve("$rel.pom"), pom(name, version, dependsOn).toByteArray())
        write(root.resolve(CACHE).resolve("$rel.jar"), jar(name))
        val now = System.currentTimeMillis().toString().toByteArray()
        write(root.resolve(MISSES).resolve("$rel.module.miss"), now)
        write(root.resolve(MISSES).resolve("$rel-sources.jar.miss"), now)
    }

    private fun pom(name: String, version: String, dependsOn: Pair<String, String>?): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?><project>""")
        append("<groupId>$group</groupId><artifactId>$name</artifactId><version>$version</version>")
        dependsOn?.let { (depName, depVersion) ->
            append("<dependencies><dependency>")
            append("<groupId>$group</groupId><artifactId>$depName</artifactId><version>$depVersion</version>")
            append("</dependency></dependencies>")
        }
        append("</project>")
    }

    private fun jar(name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("${name.replace('-', '/')}/Marker.class"))
            zip.write(ByteArray(32))
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    private fun write(path: Path, bytes: ByteArray) {
        Files.createDirectories(path.parent)
        Files.write(path, bytes)
    }

    private companion object {
        const val CACHE = ".platform/caches/resolved-deps"
        const val MISSES = ".platform/caches/resolved-deps-misses"
    }
}
