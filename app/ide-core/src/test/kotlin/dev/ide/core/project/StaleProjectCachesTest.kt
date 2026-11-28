package dev.ide.core.project

import dev.ide.testkit.withTempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [StaleProjectCaches] deletes the per-project cache folders that moved to the shared root, and must never take
 * a project's own downloads that its library table still points into (an imported `.caproj` bundles them there).
 */
class StaleProjectCachesTest {

    @Test
    fun movedCachesAndAnUnreferencedDownloadCacheAreDeleted() {
        withTempDir("stale-caches") { home ->
            val project = home.resolve("projects/app")
            val caches = project.resolve(".platform/caches")
            for (name in listOf("index", "kotlin-ext", "preview-aar", "resolved-deps", "resolved-deps-misses", "source-index")) {
                write(caches.resolve("$name/some/file.bin"), 1024)
            }
            // Points at the SHARED download cache, relative to the project root, as libraries.json writes it.
            libraries(project, "../../.platform/caches/resolved-deps/g/a/1.0/a-1.0.jar")

            val freed = StaleProjectCaches.prune(listOf(project))

            for (name in listOf("index", "kotlin-ext", "preview-aar", "resolved-deps", "resolved-deps-misses")) {
                assertFalse(Files.exists(caches.resolve(name)), "$name should be deleted")
            }
            assertTrue(Files.exists(caches.resolve("source-index/some/file.bin")), "the project's own source index stays")
            assertTrue(Files.exists(project.resolve(".platform/libraries.json")), "the library table stays")
            assertTrue(freed >= 5 * 1024, "freed $freed bytes")
        }
    }

    @Test
    fun aDownloadCacheTheLibraryTablePointsIntoIsKept() {
        withTempDir("stale-caches-bundled") { home ->
            val relative = home.resolve("projects/relative")
            write(relative.resolve(".platform/caches/resolved-deps/g/a/1.0/a-1.0.jar"), 64)
            libraries(relative, ".platform/caches/resolved-deps/g/a/1.0/a-1.0.jar")

            val absolute = home.resolve("projects/absolute")
            val jar = absolute.resolve(".platform/caches/resolved-deps/g/b/1.0/b-1.0.jar")
            write(jar, 64)
            write(absolute.resolve(".platform/caches/resolved-deps-misses/g/b/1.0/b-1.0.pom.miss"), 8)
            libraries(absolute, jar.toAbsolutePath().toString())

            StaleProjectCaches.prune(listOf(relative, absolute))

            assertTrue(Files.exists(relative.resolve(".platform/caches/resolved-deps/g/a/1.0/a-1.0.jar")), "relative reference keeps it")
            assertTrue(Files.exists(jar), "absolute reference keeps it")
            assertTrue(Files.exists(absolute.resolve(".platform/caches/resolved-deps-misses")), "and its negative cache")
        }
    }

    private fun libraries(project: Path, classesRoot: String) {
        val json = """{"version": 1, "libraries": [{"name": "g:a:1.0", "kind": "JAR", "classes": ["${classesRoot.replace("\\", "\\\\")}"], "sources": []}]}"""
        Files.createDirectories(project.resolve(".platform"))
        Files.write(project.resolve(".platform/libraries.json"), json.toByteArray())
    }

    private fun write(file: Path, size: Int) {
        Files.createDirectories(file.parent)
        Files.write(file, ByteArray(size))
    }
}
