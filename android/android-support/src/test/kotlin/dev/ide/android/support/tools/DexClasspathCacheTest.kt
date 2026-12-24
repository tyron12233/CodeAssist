package dev.ide.android.support.tools

import com.android.tools.r8.ClassFileResourceProvider
import com.android.tools.r8.ProgramResource
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The jars a build's dex invocations share. A project can have more libraries than the cache keeps between
 * builds, and then a jar must neither close under the invocation reading it nor be re-opened for every library.
 */
class DexClasspathCacheTest {
    private class FakeProvider : ClassFileResourceProvider, Closeable {
        var closed = false
        override fun getClassDescriptors(): MutableSet<String> = mutableSetOf()
        override fun getProgramResource(descriptor: String): ProgramResource? = null
        override fun close() { closed = true }
    }

    private val dir: Path = Files.createTempDirectory("dex-classpath-cache")
    private val opened = ArrayList<FakeProvider>()
    private val cache = DexClasspathCache(keep = 3) { FakeProvider().also(opened::add) }

    @AfterTest fun cleanUp() { dir.toFile().deleteRecursively() }

    private fun jars(n: Int, prefix: String = "lib"): List<Path> =
        (0 until n).map { i -> dir.resolve("$prefix$i.jar").also { if (!Files.exists(it)) Files.write(it, byteArrayOf(1)) } }

    private fun stillOpen() = opened.count { !it.closed }

    @Test
    fun aJarInUseStaysOpenHoweverManyOthersAreAskedFor() {
        val reading = cache.lease()
        val mine = jars(5).map { reading.provider(it) as FakeProvider }
        cache.lease().use { other -> jars(8, "other").forEach { other.provider(it) } }
        assertTrue(mine.none { it.closed }, "a jar was closed under the invocation reading it")
        reading.close()
    }

    @Test
    fun everyLibraryOfABigBuildReusesTheSameOpenedJars() {
        val classpath = jars(10)
        repeat(4) { cache.lease().use { lease -> classpath.forEach { lease.provider(it) } } }
        assertEquals(10, opened.size, "each jar is opened once for the whole build")
    }

    @Test
    fun aSmallerSetAfterwardsBringsTheCacheBackDown() {
        cache.lease().use { lease -> jars(10).forEach { lease.provider(it) } }
        assertEquals(10, stillOpen())
        cache.lease().use { it.provider(jars(1)[0]) }
        assertEquals(3, stillOpen())
        assertFalse(opened[0].closed, "the jar just used is the one to keep")
    }

    @Test
    fun clearingLeavesAJarInUseOpen() {
        cache.lease().use { lease -> jars(3).forEach { lease.provider(it) } }
        val reading = cache.lease()
        val held = reading.provider(jars(1)[0])
        assertSame(opened[0], held)
        cache.clear()
        assertEquals(1, stillOpen())
        assertFalse(opened[0].closed)
        reading.close()
        cache.clear()
        assertEquals(0, stillOpen())
    }
}
