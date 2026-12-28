package dev.ide.android.support.tools

import dev.ide.lang.jdt.compat.InstalledAppMain
import dev.ide.testkit.withTempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * On Android 12 a fork runs the installed app's tools under the class-loader context ART recorded at install,
 * because only then does ART use its install-time verification, and that release's JIT mis-dispatches
 * interface calls in code verified at run time (see [InstalledAppMain]). These pin the parts that run off a
 * device: reading the context out of an `.odex`, rebuilding it, and falling back to the other launch.
 */
class InstalledAppForkTest {

    /** The context of the released app as installed on an Android 12 image. */
    private val recorded = "PCL[]{PCL[/system_ext/framework/androidx.window.sidecar.jar*3539530913]}"

    /** An oat header's key-value store as it sits in a file: NUL-terminated keys and values, sorted by key. */
    private fun odexBytes(context: String?): ByteArray {
        val store = buildString {
            append("apex-versions\u0000/////\u0000")
            append("bootclasspath\u0000/apex/com.android.art/javalib/core-oj.jar\u0000")
            if (context != null) append("classpath\u0000$context\u0000")
            append("compiler-filter\u0000verify\u0000")
        }
        return ByteArray(4096) + "oat\n199\u0000".toByteArray() + store.toByteArray() + ByteArray(8192)
    }

    @Test
    fun theRecordedContextIsReadOutOfAnOdex() {
        assertEquals(recorded, InstalledAppFork.recordedContext(odexBytes(recorded)))
        assertEquals("PCL[]", InstalledAppFork.recordedContext(odexBytes("PCL[]")))
        assertNull(InstalledAppFork.recordedContext(odexBytes(null)), "no classpath key")
        // `bootclasspath` ends in the same letters; only the key between two NULs counts.
        assertNull(InstalledAppFork.recordedContext("x\u0000bootclasspath\u0000PCL[]\u0000".toByteArray()))
        assertNull(InstalledAppFork.recordedContext(ByteArray(0)))
    }

    @Test
    fun aContextIsRebuiltAsNestedSharedLibraries() {
        assertTrue(InstalledAppMain.parse("PCL[]").isEmpty())

        val one = InstalledAppMain.parse(recorded)
        assertEquals(listOf("/system_ext/framework/androidx.window.sidecar.jar"), one.map { it.dexPath })

        val nested = InstalledAppMain.parse("PCL[]{PCL[/a.jar*1:/a2.jar*2]{PCL[/dep.jar*3]}#PCL[/b.jar*4]}")
        assertEquals(listOf("/a.jar:/a2.jar", "/b.jar"), nested.map { it.dexPath }, "checksums dropped, order kept")
        assertEquals(listOf("/dep.jar"), nested[0].libraries.map { it.dexPath })
        assertTrue(nested[1].libraries.isEmpty())
    }

    @Test
    fun aContextThatCannotBeRebuiltIsRefused() {
        for (unsupported in listOf(
            "DLC[]",                       // another loader type
            "PCL[];PCL[/parent.jar*1]",    // a parent chain
            "PCL[/before.jar*1]",          // something ahead of the app's own dex
            "PCL[]{PCL[/a.jar*1]",         // cut short
            "PCL[]{DLC[/a.jar*1]}",
            "",
        )) {
            assertFailsWith<IllegalArgumentException>(unsupported) { InstalledAppMain.parse(unsupported) }
        }
    }

    @Test
    fun theBootstrapArgumentsNeedAUsableInstallRecord() {
        withTempDir("installed-app-fork") { tmp ->
            val odex = tmp.resolve("base.odex")
            assertNull(InstalledAppFork.mainPrefix(listOf("/data/app/x/base.apk"), odex), "never verified: no odex")

            Files.write(odex, odexBytes(recorded))
            assertEquals(
                listOf(InstalledAppMain::class.java.name, "/data/app/x/base.apk:/data/app/x/split_config.arm64_v8a.apk", recorded),
                InstalledAppFork.mainPrefix(listOf("/data/app/x/base.apk", "/data/app/x/split_config.arm64_v8a.apk"), odex),
            )
            assertNull(InstalledAppFork.mainPrefix(emptyList(), odex))

            Files.write(odex, odexBytes("DLC[]"))
            assertNull(InstalledAppFork.mainPrefix(listOf("/data/app/x/base.apk"), odex), "a context the bootstrap would refuse")
        }
    }

    private class ScriptedDexer(private val result: (Path) -> ToolResult) : Dexer {
        var calls = 0
        override fun dex(inputs: List<Path>, androidJar: Path, minApi: Int, release: Boolean, outDir: Path, threads: Int, desugaredLibConfig: Path?): ToolResult {
            calls++; return result(outDir)
        }
        override fun dexArchive(inputs: List<Path>, classpath: List<Path>, androidJar: Path, minApi: Int, release: Boolean, outDir: Path, threads: Int, desugaredLibConfig: Path?): ToolResult {
            calls++; return result(outDir)
        }
    }

    private fun Dexer.merge(out: Path) = dex(emptyList(), out.resolve("android.jar"), 26, false, out, 1, null)

    @Test
    fun aPreferredForkThatDoesNotRunHandsOverForGood() {
        withTempDir("tiered-fork") { out ->
            val refusal = ToolResult(false, listOf("${InstalledAppMain.UNSUPPORTED_PREFIX} cannot rebuild the app's class loader", "dalvikvm64 exited with code 86"))
            val preferred = ScriptedDexer { dir -> Files.write(dir.resolve("classes.dex"), byteArrayOf(1)); refusal }
            val safe = ScriptedDexer { dir ->
                assertFalse(Files.exists(dir.resolve("classes.dex")), "what the failed launch left is cleared first")
                ToolResult.ok(listOf("merged"))
            }
            var demotions = 0
            val tiered = TieredForkDexer(preferred, safe) { demotions++ }

            assertTrue(tiered.merge(out).success)
            assertTrue(tiered.merge(out).success)
            assertEquals(1, preferred.calls, "not tried again once it has shown it does not work here")
            assertEquals(2, safe.calls)
            assertEquals(1, demotions)
        }
    }

    @Test
    fun aLinkageFailureOrADeadVmAlsoHandsOver() {
        withTempDir("tiered-fork") { out ->
            for (failure in listOf(
                ToolResult(false, listOf("Error: java.lang.IncompatibleClassChangeError: Class 'a' does not implement interface 'b'")),
                ToolResult(false, listOf("dalvikvm64 exited with SIGABRT (code 134), the native binary crashed"), processFailed = true),
            )) {
                val safe = ScriptedDexer { ToolResult.ok() }
                assertTrue(TieredForkDexer(ScriptedDexer { failure }, safe).merge(out).success)
                assertEquals(1, safe.calls)
            }
        }
    }

    @Test
    fun aToolThatReportsAnErrorOfItsOwnIsNotRetried() {
        withTempDir("tiered-fork") { out ->
            val verdict = ToolResult(false, listOf("error: Type a.B is defined multiple times"))
            val preferred = ScriptedDexer { verdict }
            val safe = ScriptedDexer { ToolResult.ok() }
            val tiered = TieredForkDexer(preferred, safe)

            assertEquals(verdict, tiered.merge(out))
            assertEquals(verdict, tiered.merge(out))
            assertEquals(2, preferred.calls, "still the preferred launch: it works, the input is at fault")
            assertEquals(0, safe.calls)
        }
    }
}
