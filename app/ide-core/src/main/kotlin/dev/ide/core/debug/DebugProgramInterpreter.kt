package dev.ide.core.debug

import dev.ide.build.DebugLauncher
import dev.ide.build.InterpretRunRequest
import dev.ide.build.ProgramInterpreter
import dev.ide.build.ProgramIo
import dev.ide.debug.jdwp.JdwpConnection
import dev.ide.debug.jdwp.JdwpVm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.io.Reader
import kotlin.concurrent.thread

/**
 * A console run under the debugger. Instead of interpreting the program, [launcher] starts it in a VM of its own
 * suspended under a JDWP agent; this attaches to it, hands the session to [sessions] (which sets breakpoints
 * and resumes it), and carries the program's standard streams to and from the run console until it exits.
 * Used through the same run graph as a plain Run, so the program is compiled exactly the same way.
 */
class DebugProgramInterpreter(
    private val launcher: DebugLauncher,
    private val sessions: DebugSessions,
) : ProgramInterpreter {

    override suspend fun run(request: InterpretRunRequest, io: ProgramIo): Int = withContext(Dispatchers.IO) {
        val launch = try {
            launcher.launch(request)
        } catch (e: Exception) {
            io.stderr("${e.message ?: e.javaClass.simpleName}\n")
            io.exited(1)
            return@withContext 1
        }
        val process = launch.process
        val output = listOf(
            thread(name = "debug-stdout", isDaemon = true) { pump(launch.stdout, io::stdout) },
            thread(name = "debug-stderr", isDaemon = true) { pump(process.errorStream.reader(), io::stderr) },
        )
        thread(name = "debug-stdin", isDaemon = true) { feed(io.stdin, process.outputStream) }
        var vm: JdwpVm? = null
        var code = 1
        try {
            vm = JdwpVm.attach(JdwpConnection.connect("127.0.0.1", launch.port))
            io.started()
            sessions.attached(vm, request)
            code = runInterruptible { process.waitFor() }
            output.forEach { it.join(OUTPUT_DRAIN_MS) }
            code
        } catch (e: java.io.IOException) {
            io.stderr("The debugger could not attach: ${e.message}\n")
            code
        } finally {
            if (process.isAlive) process.destroyForcibly()
            vm?.let { sessions.detached(it); it.close() }
            io.exited(code)
        }
    }

    private fun pump(from: Reader, to: (String) -> Unit) {
        val buffer = CharArray(4096)
        runCatching {
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                if (n > 0) to(String(buffer, 0, n))
            }
        }
    }

    private fun feed(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(1024)
        runCatching {
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                to.write(buffer, 0, n)
                to.flush()
            }
        }
        runCatching { to.close() }
    }

    private companion object {
        /** How long to let the output readers finish after the program exits, for its last lines. */
        const val OUTPUT_DRAIN_MS = 2_000L
    }
}
