package dev.ide.build.jvm.run

import dev.ide.build.InterpretRunRequest
import dev.ide.build.ProgramIo
import dev.ide.build.jvm.run.programs.ThreadPrograms
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What a run does with an exception on a thread the PROGRAM started. Such a thread is a real host thread, so
 * anything escaping it reaches the process-wide uncaught handler (on Android the system killer), which took
 * `com.tyron.code:build` down with the user's program (an interpreted `thread { Thread.sleep(...) }` whose
 * sleep the teardown interrupted, surfacing as an `UndeclaredThrowableException` from the lambda's proxy).
 *
 * So every test here asserts, on top of the behaviour, that NOTHING reached the default handler: that is the
 * process-death path, and it is invisible in a test JVM, where the default handler only prints.
 */
@Timeout(60, unit = TimeUnit.SECONDS)
class ProgramThreadFailureTest {

    @Test fun anExceptionOnAProgramThreadIsReportedToTheConsoleAndTheRunSurvives() {
        val (code, out) = run("WorkerThrows")

        assertEquals(0, code, "main returned normally, so the run's exit code is 0 as it is on a real JVM")
        assertTrue("main finished" in out, "the program must keep running after its worker died: $out")
        assertTrue("""Exception in thread "worker"""" in out, "the worker's failure belongs in the console: $out")
        assertTrue("boom on a worker" in out, "with the exception the program actually threw: $out")
    }

    @Test fun theTeardownInterruptOfASleepingThreadIsNotReportedAsAProgramFailure() {
        // The reported crash. The daemon is still in `Thread.sleep` when the run ends and the group is
        // interrupted; that interrupt is the run stopping, not something the program did wrong.
        val (code, out) = run("SleepingDaemon")

        assertEquals(0, code)
        assertTrue("main finished" in out)
        assertTrue("Exception in thread" !in out, "the teardown's own interrupt is not a program failure: $out")
    }

    @Test fun systemExitOnAProgramThreadEndsTheWholeRunWithThatCode() {
        // As on a real JVM: exit(7) from a worker ends the program, including a `main` blocked in a long sleep.
        val (code, _) = run("WorkerExits")

        assertEquals(7, code)
    }

    @Test fun anExceptionFromTheProgramOnAHostPoolThreadIsReportedToTheConsole() {
        // Play's top 3.58.1 crash: a program lambda failed on a ThreadPoolExecutor worker that was not in the
        // run's thread group, so nothing of the run's caught it and the process handler killed the IDE.
        val (code, out) = withHostPool { run("HostPoolThrows") }

        assertEquals(0, code)
        assertTrue("main finished" in out, "the program must keep running after the host thread died: $out")
        assertTrue("""Exception in thread "host-pool"""" in out, "the failure belongs in the run console: $out")
        assertTrue("boom on a host pool" in out, "with the exception the program actually threw: $out")
    }

    @Test fun systemExitOnAHostPoolThreadEndsTheRunWithThatCode() {
        // A host thread follows the program threads' rules: exit(5) there ends the program, it is not a crash.
        val (code, out) = withHostPool { run("HostPoolExits") }

        assertEquals(5, code)
        assertTrue("Exception in thread" !in out, "an exit is not a failure to report: $out")
    }

    @Test fun theIdesOwnFailureOnAHostThreadStillReachesTheProcessHandler() {
        // The handler a run puts in front of the process's must only take what the program threw, and it stays
        // installed after the run: anything else is the IDE's own bug and still reaches the handler behind it.
        val escaped = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> escaped += t }
        try {
            runBlocking {
                VmProgramInterpreter().run(
                    InterpretRunRequest(listOf(programClasses()), "${ThreadPrograms::class.java.name}\$WorkerThrows"),
                    Recorder(),
                )
            }
            val ide = Thread({ throw IllegalStateException("the IDE's own") }, "ide-worker")
            ide.start(); ide.join()
            assertEquals(listOf("the IDE's own"), escaped.map { it.message })
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }

    // ---- harness -----------------------------------------------------------------------------------

    /** Run [body] with a pool in [ThreadPrograms.HOST_POOL] whose one thread the test (not the run) started, so
     *  it is outside the run's thread group, as a pool the IDE or a bridged library owns would be. */
    private fun <T> withHostPool(body: () -> T): T {
        val pool = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, java.util.concurrent.LinkedBlockingQueue(),
        ) { r -> Thread(r, "host-pool").apply { isDaemon = true } }
        pool.prestartAllCoreThreads()
        System.getProperties()[ThreadPrograms.HOST_POOL] = pool
        return try {
            body()
        } finally {
            System.getProperties().remove(ThreadPrograms.HOST_POOL)
            pool.shutdownNow()
        }
    }

    // ---- program runs -----------------------------------------------------------------------------------

    /** Interpret [program] (a nested class of [ThreadPrograms]) to completion, returning its exit code and
     *  everything it wrote to the console. Fails if any throwable reached the process-wide handler. */
    private fun run(program: String): Pair<Int, String> {
        val escaped = CopyOnWriteArrayList<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, t -> escaped += t }
        val io = Recorder()
        val code = try {
            runBlocking {
                VmProgramInterpreter().run(
                    InterpretRunRequest(listOf(programClasses()), "${ThreadPrograms::class.java.name}\$$program"),
                    io,
                )
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        assertTrue(escaped.isEmpty(), "a program thread's $escaped reached the process handler, which kills the IDE")
        return code to io.text()
    }

    /** The test's own class output, which holds the compiled programs. */
    private fun programClasses(): Path =
        Path.of(ThreadPrograms::class.java.protectionDomain.codeSource.location.toURI())

    private class Recorder : ProgramIo {
        private val out = StringBuilder()
        override val stdin: InputStream = ByteArrayInputStream(ByteArray(0))
        override fun stdout(text: String) { synchronized(out) { out.append(text) } }
        fun text(): String = synchronized(out) { out.toString() }
    }
}
