package dev.ide.core.debug

import dev.ide.build.DebugLaunch
import dev.ide.build.DebugLauncher
import dev.ide.build.InterpretRunRequest
import dev.ide.build.JdwpListenLine
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Debugs a console program on the JVM the desktop IDE runs on: `java -agentlib:jdwp` over the module's runtime
 * classpath, suspended until the debugger attaches.
 */
class JvmDebugLauncher(private val java: Path) : DebugLauncher {

    override fun launch(request: InterpretRunRequest): DebugLaunch {
        if (request.instanceMain) {
            throw IllegalStateException("Debugging a main() that is not static is not supported yet.")
        }
        val command = listOf(
            java.toString(),
            "-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:0",
            "-cp", request.classpath.joinToString(File.pathSeparator),
            request.mainClass,
        ) + request.args
        val process = ProcessBuilder(command).start()
        val stdout = process.inputStream.bufferedReader()
        val first = stdout.readLine()
        val port = first?.let(JdwpListenLine::portOf)
        if (port == null) {
            process.destroyForcibly()
            val err = runCatching { process.errorStream.bufferedReader().readText() }.getOrDefault("")
            throw IllegalStateException("The debug VM did not start: ${first ?: err.ifBlank { "no output" }}")
        }
        return DebugLaunch(process, port, stdout)
    }

    companion object {
        /** The launcher for the JVM this IDE runs on, or null where there is none to start (a device). */
        fun forThisJvm(): JvmDebugLauncher? {
            val home = System.getProperty("java.home") ?: return null
            val exe = if (System.getProperty("os.name").orEmpty().startsWith("Windows")) "java.exe" else "java"
            val java = Paths.get(home, "bin", exe)
            return if (Files.isExecutable(java)) JvmDebugLauncher(java) else null
        }
    }
}
