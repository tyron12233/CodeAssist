package dev.ide.android.support.tools

import java.nio.file.Path

/** Runs an external tool, merging stdout/stderr and capturing it as [ToolResult.log] for the build console. */
internal object Subprocess {
    /**
     * [fatalLine] marks output after which the tool cannot succeed (an `OutOfMemoryError` in a forked VM). The
     * process normally exits on its own right after printing it, but a VM whose worker thread died that way can
     * sit forever on a lock nobody will release, and this call would then never return: so once such a line is
     * seen the process gets [fatalGraceMs] to exit and is killed if it has not.
     */
    fun run(
        command: List<String>,
        workingDir: Path? = null,
        fatalLine: ((String) -> Boolean)? = null,
        fatalGraceMs: Long = 20_000,
    ): ToolResult {
        val pb = ProcessBuilder(command).redirectErrorStream(true)
        workingDir?.let { pb.directory(it.toFile()) }
        val proc = try {
            pb.start()
        } catch (t: Throwable) {
            return ToolResult(false, listOf("could not launch ${command.firstOrNull()}: ${t.message}"), processFailed = true)
        }
        // Read to EOF first (drains the merged stream), then await exit — no pipe-buffer deadlock.
        val out = ArrayList<String>()
        var reaper: Thread? = null
        proc.inputStream.bufferedReader().useLines { lines ->
            for (line in lines) {
                out.add(line)
                if (reaper == null && fatalLine != null && fatalLine(line)) {
                    reaper = Thread({
                        try {
                            if (!proc.waitFor(fatalGraceMs, java.util.concurrent.TimeUnit.MILLISECONDS)) proc.destroyForcibly()
                        } catch (_: InterruptedException) {
                        }
                    }, "tool-reaper").apply { isDaemon = true; start() }
                }
            }
        }
        val code = proc.waitFor()
        reaper?.interrupt()
        if (code == 0) return ToolResult.ok(out)
        val tool = command.first().substringAfterLast('/')
        // A process killed by signal N exits with 128+N. Decode it: a bare "code 139" is opaque, but
        // "SIGSEGV" tells the reader the native tool crashed (vs. a clean non-zero error exit), which on a
        // bundled aapt2/zipalign prebuilt usually means an ABI/page-size/kernel mismatch on this device.
        val signal = signalName(code)
        val detail = signal?.let { "$it (code $code), the native binary crashed" } ?: "code $code"
        return ToolResult(false, out + "$tool exited with $detail", processFailed = signal != null || mainClassNotLoaded(out) || toolLinkageFailure(out))
    }

    /**
     * Whether a VM launch failed before the tool ran at all, because its main class could not be loaded:
     * ART's `Unable to locate class '…'` and the JVM's `Could not find or load main class …`. That is a broken
     * launch (a tool classpath that went missing under the process), not a verdict about the inputs, so like a
     * signal death it lets the caller run the same work another way. Reported by a user as
     * `ClassNotFoundException: com.android.tools.r8.D8` failing dexExtLibs outright, where an in-process dex
     * would have succeeded.
     */
    internal fun mainClassNotLoaded(out: List<String>): Boolean =
        out.any { it.startsWith("Unable to locate class '") || it.startsWith("Error: Could not find or load main class") }

    /**
     * Whether a tool VM failed to LINK the tool's own code: an `IncompatibleClassChangeError`, `NoSuchMethodError`,
     * `VerifyError` and the like. D8 and R8 never load the classes they compile, so such an error says nothing
     * about the inputs; it says this copy of the tool does not run on this device's runtime. Two reports of it:
     * Android 12's ART dispatching an interface call inside R8 to the wrong method (`Class '…r8.internal.a73' does
     * not implement interface 'java.util.Iterator'`, failing every dex merge on that device), and R8 calling a JDK
     * method Android does not have (`No static method readString(…) in class Ljava/nio/file/Files;`). The app's own
     * copy of the tool is dexed and instrumented separately, so the caller may run the work in-process instead.
     */
    internal fun toolLinkageFailure(out: List<String>): Boolean = out.any { LINKAGE_ERROR.containsMatchIn(it) }

    private val LINKAGE_ERROR = Regex(
        """(?:^\s*|Error: |Caused by: |Exception in thread "[^"]*" )java\.lang\.(?:IncompatibleClassChangeError|""" +
            """NoSuchMethodError|NoSuchFieldError|NoClassDefFoundError|VerifyError|AbstractMethodError|IllegalAccessError)\b"""
    )

    /** Map a 128+N shell exit status to its POSIX signal name, or null if [code] is not a signal death. */
    private fun signalName(code: Int): String? = when (code - 128) {
        4 -> "SIGILL"; 6 -> "SIGABRT"; 7 -> "SIGBUS"; 8 -> "SIGFPE"; 9 -> "SIGKILL"; 11 -> "SIGSEGV"
        else -> null
    }
}
