package dev.ide.build

import java.io.Reader

/**
 * Starts a console program for the debugger: a separate VM, suspended before the program's first instruction,
 * with a JDWP agent listening on loopback until a debugger attaches. On a desktop that is a JVM started with
 * `-agentlib:jdwp`; on a device, a forked `dalvikvm` over the dexed program with ART's libjdwp as its agent.
 */
fun interface DebugLauncher {
    /** Launch [request]'s `main`. Throws with a message for the run console when it can't be started. */
    fun launch(request: InterpretRunRequest): DebugLaunch
}

/**
 * A launched program waiting for its debugger at [port] on 127.0.0.1. [stdout] continues the process's standard
 * output after the agent's "Listening" line, which the launcher read to learn the port.
 */
class DebugLaunch(val process: Process, val port: Int, val stdout: Reader)

/** Reads the JDWP agent's "Listening for transport dt_socket at address: N" line off a launched VM. */
object JdwpListenLine {
    private val pattern = Regex("Listening for transport dt_socket at address:\\s*(?:[^\\s:]+:)?(\\d+)")

    /** The port in [line], or null when [line] isn't the agent's announcement. */
    fun portOf(line: String): Int? = pattern.find(line)?.groupValues?.get(1)?.toIntOrNull()
}
