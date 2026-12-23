package dev.ide.buildcli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `dexrepo` deletes each line's scratch project and its temp work directory, but never a user's `--cache`. */
class DexRepoCleanupTest {
    @Test
    fun scratchDirectoriesAreDeletedAndUserCacheKept() {
        val userCache = Files.createTempDirectory("dexrepo-user-cache")
        try {
            val roots = ArrayList<Path>()
            val (written, failed) = DexRepoCommand.publishAll(listOf("a", "b", "c"), userCache) { line, root, caches ->
                roots.forEach { assertFalse(Files.exists(it), "previous line's project $it still exists") }
                roots.add(root)
                Files.writeString(Files.createDirectories(root.resolve("app/build")).resolve("out.jar"), line)
                Files.writeString(caches.resolve("$line.dex"), line)
                if (line == "b") error("boom")
                1
            }
            assertEquals(2, written)
            assertEquals(listOf("b: boom"), failed)
            roots.forEach { assertFalse(Files.exists(it)) }
            assertFalse(Files.exists(roots.first().parent), "work directory not deleted")
            assertTrue(listOf("a", "b", "c").all { Files.exists(userCache.resolve("$it.dex")) }, "user cache was touched")
        } finally {
            userCache.toFile().deleteRecursively()
        }
    }

    @Test
    fun defaultCachesAreDeletedWithTheWorkDirectory() {
        var caches: Path? = null
        DexRepoCommand.publishAll(listOf("a"), cache = null) { _, _, c ->
            caches = c
            Files.writeString(Files.createDirectories(c).resolve("lib.dex"), "x")
            0
        }
        assertFalse(Files.exists(caches!!))
        assertFalse(Files.exists(caches!!.parent))
    }
}
