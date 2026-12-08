package dev.ide.android.support.apilevels

import dev.ide.lang.resolve.ApiLevel
import dev.ide.lang.resolve.PlatformApiLevels
import dev.ide.testkit.TestJars
import dev.ide.testkit.withTempDir
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** With desugaring on, what the runtime carries answers as desugared, so the minSdk check leaves it alone. */
class DesugaredApiLevelsTest {

    private val base = object : PlatformApiLevels {
        override val platformLevel = 36
        override fun classLevel(className: String) = ApiLevel(26)
        override fun methodLevel(ownerClass: String, name: String, descriptor: String?, arity: Int) = ApiLevel(26)
        override fun fieldLevel(ownerClass: String, name: String) = ApiLevel(26)
    }

    @Test
    fun whatTheRuntimeCarriesIsDesugaredInEverySpelling() = withTempDir("desugared-levels") { dir ->
        val runtime = TestJars.buildJar(Files.createDirectories(dir.resolve("libs")).resolve("desugar_jdk_libs_nio-2.1.5.jar")) {
            entry("java/time/LocalDate.class", ByteArray(0))
            entry("java/util/Map\$Entry.class", ByteArray(0))
            entry("java/nio/file/Files.class", ByteArray(0))
        }
        val levels = DesugaredApiLevels.of(base, runtime)
        assertEquals(true, levels.methodLevel("java.time.LocalDate", "now", null)?.desugared)
        assertEquals(true, levels.classLevel("java/time/LocalDate")?.desugared)
        assertEquals(true, levels.methodLevel("java.util.Map.Entry", "comparingByKey", null)?.desugared, "dotted nested name")
        assertEquals(true, levels.fieldLevel("java.nio.file.Files", "x")?.desugared)
        assertEquals(false, levels.methodLevel("java.net.http.HttpClient", "newHttpClient", null)?.desugared, "not carried")
        assertEquals(false, levels.methodLevel("android.app.Activity", "x", null)?.desugared)
        assertEquals(26, levels.methodLevel("java.time.LocalDate", "now", null)?.since, "the level itself is kept")
        assertEquals(levels, DesugaredApiLevels.of(base, runtime), "equal contexts stay equal across reads")
    }

    @Test
    fun aJarWithNoJavaClassesLeavesTheTableAsItIs() = withTempDir("desugared-levels-empty") { dir ->
        val jar = TestJars.buildJar(Files.createDirectories(dir.resolve("libs")).resolve("empty.jar")) { entry("a/B.class", ByteArray(0)) }
        assertSame(base, DesugaredApiLevels.of(base, jar))
    }
}
