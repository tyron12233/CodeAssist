package dev.ide.lang.kotlin

import dev.ide.lang.kotlin.compile.BundledJar
import dev.ide.lang.kotlin.compile.BundledKotlinStdlib
import dev.ide.testkit.withTempDir
import java.nio.file.Files
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the app ships has to be what gets used, on a device that already extracted an older version's copy. */
class BundledJarTest {

    @Test
    fun theStdlibVersionIsTheOneInTheJar() {
        val jar = assertNotNull(BundledKotlinStdlib.cached())
        val actual = JarFile(jar.toFile()).use { it.manifest.mainAttributes.getValue("Implementation-Version") }
        assertEquals(actual, BundledKotlinStdlib.VERSION, "BundledKotlinStdlib.VERSION has to move with `kotlin` in libs.versions.toml")
    }

    @Test
    fun aCopyLeftByAnotherAppVersionIsNotUsed() = withTempDir("bundled-jar") { temp ->
        val name = "kotlin-serialization-compiler-plugin.jar"
        val shipped = assertNotNull(javaClass.getResourceAsStream("/$name")).use { it.readBytes() }
        val cache = temp.resolve("codeassist/serialization-plugin")
        // Where earlier versions put it, and another version's content-named copy.
        for (old in listOf(cache.resolve(name), cache.resolve("0011223344556677").resolve(name))) {
            Files.createDirectories(old.parent)
            Files.write(old, "old".toByteArray())
        }
        val jar = assertNotNull(BundledJar("/$name", name, "serialization-plugin").cached(temp))
        assertContentEquals(shipped, Files.readAllBytes(jar))
        val again = BundledJar("/$name", name, "serialization-plugin").cached(temp)
        assertEquals(jar, again, "the same jar is extracted once")
        assertTrue(jar.fileName.toString() == name)
    }
}
