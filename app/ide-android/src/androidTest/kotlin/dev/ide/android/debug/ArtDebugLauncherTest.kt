package dev.ide.android.debug

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ide.build.InterpretRunRequest
import dev.ide.build.ProgramIo
import dev.ide.core.debug.DebugProgramInterpreter
import dev.ide.core.debug.DebugSessions
import dev.ide.debug.jdwp.Jdwp
import dev.ide.debug.jdwp.JdwpConnection
import dev.ide.debug.jdwp.JdwpEvent
import dev.ide.debug.jdwp.JdwpVm
import dev.ide.debug.jdwp.Location
import dev.ide.debug.jdwp.Value
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * A console program debugged on ART the way a Debug run does it: its classes dexed, run in a forked dalvikvm
 * under libjdwp, and driven by the IDE's own JDWP client. The program is a small compiled class embedded below
 * (dbg/DebugHello.java: reads a name, sums square(1..3), prints "hello <name> 14"; square's first line is 12).
 */
@RunWith(AndroidJUnit4::class)
class ArtDebugLauncherTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun stage(): Pair<ArtDebugLauncher, Path> {
        val root = context.cacheDir.toPath().resolve("debug-launcher-test")
        root.toFile().deleteRecursively()
        val classes = root.resolve("classes/dbg")
        Files.createDirectories(classes)
        Files.write(classes.resolve("DebugHello.class"), Base64.getDecoder().decode(HELLO_CLASS))
        val androidJar = root.resolve("android.jar")
        context.assets.open("android.jar").use { Files.copy(it, androidJar) }
        val launcher = ArtDebugLauncher.forDevice(androidJar, root.resolve("dex-cache"), root.resolve("work"))
        assumeTrue("ART has no JDWP agent on this device", launcher != null)
        return launcher!! to root.resolve("classes")
    }

    @Test
    fun breaksInAMethodAndReadsALocalOnArt() {
        val (launcher, classes) = stage()
        val launch = launcher.launch(InterpretRunRequest(listOf(classes), "dbg.DebugHello"))
        val process = launch.process
        try {
            process.outputStream.use { it.write("art\n".toByteArray()) }
            JdwpVm.attach(JdwpConnection.connect("127.0.0.1", launch.port)).use { vm ->
                vm.requestClassPrepare("dbg.DebugHello")
                vm.resumeAll()
                var seenX: Value? = null
                while (seenX == null) {
                    val set = vm.nextEvents(20_000) ?: error("no event before the program ended")
                    for (event in set.events) when (event) {
                        is JdwpEvent.ClassPrepare -> {
                            val square = vm.methods(event.loaded.id).first { it.name == "square" }
                            val index = vm.lineTable(event.loaded.id, square.id)?.firstCodeIndexOf(12) ?: error("no line 12 in square")
                            vm.requestBreakpoint(Location(event.loaded.typeTag, event.loaded.id, square.id, index))
                        }
                        is JdwpEvent.Breakpoint -> {
                            val top = vm.frames(event.thread).first()
                            val vars = vm.variableTable(top.location.classId, top.location.methodId).filter { it.isLiveAt(top.location.codeIndex) }
                            val x = vars.first { it.name == "x" }
                            seenX = vm.frameValues(event.thread, top.id, listOf(x.slot to x.signature)).single()
                            vm.clearRequest(Jdwp.EVENT_BREAKPOINT, event.requestId)
                        }
                        else -> {}
                    }
                    // VmStart reports the start-up suspension the explicit resume above already released; resuming
                    // for it again would release the next event's suspension too.
                    if (set.suspendPolicy != Jdwp.SUSPEND_NONE && set.events.none { it is JdwpEvent.VmStart }) vm.resumeAll()
                }
                assertEquals(Value.Primitive('I'.code, 1L), seenX)
            }
            val out = launch.stdout.readText()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertTrue(out, "hello art 14" in out)
        } finally {
            process.destroyForcibly()
        }
    }

    @Test
    fun aDebugRunCarriesTheProgramsStreams() = runBlocking {
        val (launcher, classes) = stage()
        val output = StringBuilder()
        var exit = -1
        val io = object : ProgramIo {
            override fun stdout(text: String) { synchronized(output) { output.append(text) } }
            override val stdin = ByteArrayInputStream("phone\n".toByteArray())
            override fun exited(code: Int) { exit = code }
        }
        val sessions = DebugSessions { emptyList() }
        val code = DebugProgramInterpreter(launcher, sessions).run(InterpretRunRequest(listOf(classes), "dbg.DebugHello"), io)
        assertEquals(output.toString(), 0, code)
        assertEquals(0, exit)
        assertTrue(output.toString(), "hello phone 14" in output.toString())
    }

    private companion object {
        const val HELLO_CLASS = "yv66vgAAADQAVAoAAgADBwAEDAAFAAYBABBqYXZhL2xhbmcvT2JqZWN0AQAGPGluaXQ+AQADKClWBwAIAQAWamF2YS9pby9CdWZmZXJlZFJlYWRlcgcACgEAGWphdmEvaW8vSW5wdXRTdHJlYW1SZWFkZXIJAAwADQcADgwADwAQAQAQamF2YS9sYW5nL1N5c3RlbQEAAmluAQAVTGphdmEvaW8vSW5wdXRTdHJlYW07CgAJABIMAAUAEwEAGChMamF2YS9pby9JbnB1dFN0cmVhbTspVgoABwAVDAAFABYBABMoTGphdmEvaW8vUmVhZGVyOylWCgAHABgMABkAGgEACHJlYWRMaW5lAQAUKClMamF2YS9sYW5nL1N0cmluZzsKABwAHQcAHgwAHwAgAQAOZGJnL0RlYnVnSGVsbG8BAAZzcXVhcmUBAAQoSSlJCQAMACIMACMAJAEAA291dAEAFUxqYXZhL2lvL1ByaW50U3RyZWFtOwcAJgEAF2phdmEvbGFuZy9TdHJpbmdCdWlsZGVyCgAlAAMIACkBAAZoZWxsbyAKACUAKwwALAAtAQAGYXBwZW5kAQAtKExqYXZhL2xhbmcvU3RyaW5nOylMamF2YS9sYW5nL1N0cmluZ0J1aWxkZXI7CAAvAQABIAoAJQAxDAAsADIBABwoSSlMamF2YS9sYW5nL1N0cmluZ0J1aWxkZXI7CgAlADQMADUAGgEACHRvU3RyaW5nCgA3ADgHADkMADoAOwEAE2phdmEvaW8vUHJpbnRTdHJlYW0BAAdwcmludGxuAQAVKExqYXZhL2xhbmcvU3RyaW5nOylWAQAEQ29kZQEAD0xpbmVOdW1iZXJUYWJsZQEAEkxvY2FsVmFyaWFibGVUYWJsZQEABHRoaXMBABBMZGJnL0RlYnVnSGVsbG87AQAEbWFpbgEAFihbTGphdmEvbGFuZy9TdHJpbmc7KVYBAAFpAQABSQEABGFyZ3MBABNbTGphdmEvbGFuZy9TdHJpbmc7AQAEbmFtZQEAEkxqYXZhL2xhbmcvU3RyaW5nOwEABXRvdGFsAQANU3RhY2tNYXBUYWJsZQcATAEAEGphdmEvbGFuZy9TdHJpbmcBAApFeGNlcHRpb25zBwBPAQATamF2YS9sYW5nL0V4Y2VwdGlvbgEAAXgBAAFyAQAKU291cmNlRmlsZQEAD0RlYnVnSGVsbG8uamF2YQAhABwAAgAAAAAAAwABAAUABgABADwAAAAvAAEAAQAAAAUqtwABsQAAAAIAPQAAAAYAAQAAAAMAPgAAAAwAAQAAAAUAPwBAAAAACQBBAEIAAgA8AAAAuQAFAAQAAABOuwAHWbsACVmyAAu3ABG3ABS2ABdMAz0EPh0GowAQHB24ABtgPYQDAaf/8bIAIbsAJVm3ACcSKLYAKiu2ACoSLrYAKhy2ADC2ADO2ADaxAAAAAwA9AAAAFgAFAAAABQAVAAYAFwAHACsACABNAAkAPgAAACoABAAZABIAQwBEAAMAAABOAEUARgAAABUAOQBHAEgAAQAXADcASQBEAAIASgAAAA0AAv4AGQcASwEB+gARAE0AAAAEAAEATgAIAB8AIAABADwAAAA+AAIAAgAAAAYaGmg8G6wAAAACAD0AAAAKAAIAAAAMAAQADQA+AAAAFgACAAAABgBQAEQAAAAEAAIAUQBEAAEAAQBSAAAAAgBT"
    }
}
