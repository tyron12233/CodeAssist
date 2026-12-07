package dev.ide.android

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The feature trail (`screen_editor>tool_build`, see `FeatureTrail`) kept on disk, so an ANR reported on the next
 * launch can say which screen was showing. A crash report reads the trail from memory as it is thrown, but an ANR
 * kill runs no code of ours, and its `app_anr` row is written by the NEXT process from the exit record.
 *
 * Holds the writing process's pid, so a report matches it to the exit record of the process that wrote it and
 * never to another process's death. Write-behind: [update] may be called on the main thread, and only the latest
 * trail is written, on one background thread.
 */
class TrailFile(private val file: File) {

    /** A trail as the previous process left it. */
    data class Saved(val pid: Int, val trail: String)

    private val latest = AtomicReference<String?>(null)
    private val scheduled = AtomicBoolean(false)

    /** Read what the previous process left. Call before the first [update] of this process overwrites it. */
    fun readLast(): Saved? = runCatching {
        val parts = file.readText(Charsets.UTF_8).split('\t', limit = 2)
        Saved(parts[0].toInt(), parts[1].trim()).takeIf { it.trail.isNotEmpty() }
    }.getOrNull()

    /** Record [trail] as this process's current trail. Never blocks on the disk. */
    fun update(trail: String?) {
        latest.set(trail)
        if (scheduled.compareAndSet(false, true)) writer.execute {
            scheduled.set(false)
            val value = latest.get()
            runCatching {
                if (value == null) file.delete()
                else file.writeText("${android.os.Process.myPid()}\t$value", Charsets.UTF_8)
            }
        }
    }

    private companion object {
        val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "trail-file").apply { isDaemon = true } }
    }
}
