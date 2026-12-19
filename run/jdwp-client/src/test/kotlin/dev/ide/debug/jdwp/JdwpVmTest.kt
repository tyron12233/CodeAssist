package dev.ide.debug.jdwp

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Drives a real JVM started with `-agentlib:jdwp` through the client: a breakpoint set when the class is
 * prepared, locals and `this`-free frames read at it, a line step, then a second breakpoint where objects,
 * strings, arrays and statics are read. The same protocol libjdwp speaks in a forked dalvikvm.
 */
class JdwpVmTest {
    private val targetClass = "dev.ide.debug.jdwp.fixtures.DebugTarget"
    private val source = File("src/test/java/dev/ide/debug/jdwp/fixtures/DebugTarget.java").readLines()
    private fun line(marker: String): Int = source.indexOfFirst { "LINE:$marker" in it } + 1

    @Test
    fun breakpointsStepsAndValues() {
        val java = ProcessHandle.current().info().command().orElse("java")
        val proc = ProcessBuilder(
            java,
            "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:0",
            "-cp", System.getProperty("java.class.path"),
            targetClass,
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader()
        try {
            val listening = out.readLine().orEmpty()
            val port = Regex("address: .*?(\\d+)\\s*$").find(listening)?.groupValues?.get(1)?.toInt()
                ?: fail("no JDWP address in: $listening")
            JdwpVm.attach(JdwpConnection.connect("127.0.0.1", port)).use { vm ->
                assertTrue(vm.description().isNotBlank())
                vm.requestClassPrepare(targetClass)
                vm.resumeAll()

                var squareBreakpoint = -1
                var squareHits = 0
                var stepped = false
                var reported = false
                while (!reported) {
                    val set = vm.nextEvents(10_000) ?: fail("no event before the program ended")
                    for (event in set.events) when (event) {
                        is JdwpEvent.ClassPrepare -> {
                            val methods = vm.methods(event.loaded.id)
                            fun at(method: String, marker: String): Location {
                                val m = methods.first { it.name == method }
                                val index = assertNotNull(vm.lineTable(event.loaded.id, m.id)?.firstCodeIndexOf(line(marker)))
                                return Location(event.loaded.typeTag, event.loaded.id, m.id, index)
                            }
                            assertEquals("DebugTarget.java", vm.sourceFile(event.loaded.id))
                            squareBreakpoint = vm.requestBreakpoint(at("square", "square-entry"))
                            vm.requestBreakpoint(at("report", "report-entry"))
                        }
                        is JdwpEvent.Breakpoint -> {
                            val frames = vm.frames(event.thread)
                            val top = frames.first()
                            val method = vm.methods(top.location.classId).first { it.id == top.location.methodId }
                            val table = assertNotNull(vm.lineTable(top.location.classId, method.id))
                            val vars = vm.variableTable(top.location.classId, method.id).filter { it.isLiveAt(top.location.codeIndex) }
                            val values = vm.frameValues(event.thread, top.id, vars.map { it.slot to it.signature })
                            val locals = vars.map { it.name }.zip(values).toMap()
                            if (method.name == "square") {
                                squareHits++
                                assertEquals(line("square-entry"), table.lineAt(top.location.codeIndex))
                                assertEquals(Value.Primitive('I'.code, 1L), locals["x"], "first call squares 1")
                                assertTrue(frames.size >= 2, "main is below square")
                                vm.clearRequest(Jdwp.EVENT_BREAKPOINT, squareBreakpoint)
                                vm.requestStep(event.thread, Jdwp.STEP_OVER)
                            } else {
                                assertEquals("report", method.name)
                                val label = locals["label"] as Value.Object
                                assertEquals("origin", vm.stringValue(label.id))
                                val values2 = locals["values"] as Value.Object
                                assertEquals(3, vm.arrayLength(values2.id))
                                assertEquals(
                                    listOf(1L, 4L, 9L),
                                    vm.arrayValues(values2.id, 0, 3).map { (it as Value.Primitive).value },
                                )
                                val p = locals["p"] as Value.Object
                                val pointType = vm.typeOf(p.id)
                                assertEquals("L$targetClass\$Point;".replace('.', '/'), pointType.signature)
                                val fields = vm.fields(pointType.id).filter { !it.isStatic }
                                val xy = fields.map { it.name }.zip(vm.fieldValues(p.id, fields.map { it.id })).toMap()
                                assertEquals(Value.Primitive('I'.code, 3L), xy["x"])
                                assertEquals(Value.Primitive('I'.code, 4L), xy["y"])
                                val calls = vm.fields(top.location.classId).first { it.name == "calls" }
                                assertEquals(Value.Primitive('I'.code, 3L), vm.staticValues(top.location.classId, listOf(calls.id)).single())
                                reported = true
                            }
                        }
                        is JdwpEvent.Step -> {
                            val top = vm.frames(event.thread).first()
                            val table = assertNotNull(vm.lineTable(top.location.classId, top.location.methodId))
                            assertEquals(line("square-body"), table.lineAt(top.location.codeIndex), "a line step lands on the next line")
                            stepped = true
                        }
                        else -> {}
                    }
                    // VmStart reports the start-up suspension the explicit resume above already released; resuming
                    // for it again would release the next event's suspension too.
                    if (set.suspendPolicy != Jdwp.SUSPEND_NONE && set.events.none { it is JdwpEvent.VmStart }) vm.resumeAll()
                }
                assertEquals(1, squareHits, "the breakpoint was cleared after its first hit")
                assertTrue(stepped)
            }
            val rest = out.readText()
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, proc.exitValue(), rest)
            assertTrue("origin 3,4 sum=14" in rest, rest)
        } finally {
            proc.destroyForcibly()
        }
    }
}
