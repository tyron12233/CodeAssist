package dev.ide.lsp

import java.io.File

/**
 * Finding a child process's id from `/proc`, for a platform whose `java.lang.Process` has no `pid()` (Android's).
 * Reads only this app's own processes' `stat` and `cmdline`, which Linux and Android let an app see; no hidden API.
 */
internal object ChildProcesses {
    /** The id of this process's child whose command line is exactly [command]; the newest when several; -1 when none. */
    fun find(command: List<String>): Long {
        val self = selfPid() ?: return -1
        val want = command.joinToString("\u0000")
        val dirs = File("/proc").listFiles { f -> f.name.all(Char::isDigit) } ?: return -1
        return dirs.mapNotNull { d ->
            runCatching {
                // `pid (comm) state ppid ...`: comm may hold spaces and parentheses, so read after the last `)`.
                val ppid = File(d, "stat").readText().substringAfterLast(')').trim().split(' ')[1].toLong()
                if (ppid == self && File(d, "cmdline").readText().trimEnd('\u0000') == want) d.name.toLong() else null
            }.getOrNull()
        }.maxOrNull() ?: -1
    }

    private fun selfPid(): Long? =
        runCatching { File("/proc/self/stat").readText().substringBefore(' ').toLong() }.getOrNull()
}
