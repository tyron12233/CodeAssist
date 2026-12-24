package dev.ide.core.perf

import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/**
 * Phase-0 instrumentation for the build-process-isolation investigation (see
 * `docs/build-process-isolation.md`). Before splitting the build/run into its own OS process we need to
 * know WHERE the device's memory pressure actually peaks — the project-open warm-up storm (index + the two
 * retained Kotlin warm-ups) or a build/run — because the separate process only addresses the latter.
 *
 * Deliberately Java-heap only. The compile/dex/R8 workload is Java-heap-bound: on ART `largeHeap` raises
 * the Java-heap ceiling, and a compiler growing that heap is what pushes total process RSS past the system
 * limit into the low-memory killer. So `maxMemory - used` headroom is a faithful proxy for this workload.
 * If the data later shows the heap sitting far from its ceiling at an OOM, native/PSS sampling (an injected
 * Android `Debug` probe) is the next refinement.
 */

internal const val MB_BYTES = 1024L * 1024L

/** How often the build/open peak trackers sample the heap, in ms (catches a long task's intra-task peak). */
internal const val MEM_SAMPLE_INTERVAL_MS = 200L

/**
 * Emit a heap "heartbeat" log line every this-many samples during a build (≈ every
 * [MEM_SAMPLE_INTERVAL_MS] × this ms). The build's peak summary is logged only on the `finally` exit path,
 * which never runs when the OS low-memory-killer kills the process mid-task (the classic whole-program R8
 * OOM). A periodic heartbeat naming the running task leaves a logcat trail whose LAST line before the kill
 * pins which task was at the ceiling and how high it had climbed — the closest proxy to the OOM peak.
 */
internal const val MEM_HEARTBEAT_EVERY_SAMPLES = 8

/** A point-in-time Java-heap reading in MB. [headroomMb] is `max - used`: the room left before an OOM. */
internal data class MemSample(
    val usedMb: Long,
    val maxMb: Long,
    val headroomMb: Long,
    /** Sample count when this is a peak summary (1 for a single reading). */
    val samples: Int = 1,
    /** What was still in use after recent garbage collections ([LiveHeap]); null before the first of them. */
    val liveMb: Long? = null,
) {
    fun fmt(): String =
        "used=${usedMb}MB / max=${maxMb}MB (headroom=${headroomMb}MB)" +
            (liveMb?.let { " live=${it}MB" } ?: "") + if (samples > 1) " [$samples samples]" else ""

    /** String-only props for an analytics event — heap numbers only, never user content. */
    fun props(): Map<String, String> = mapOf(
        "heap_used_mb" to usedMb.toString(),
        "heap_max_mb" to maxMb.toString(),
        "heap_headroom_mb" to headroomMb.toString(),
    ) + (liveMb?.let { mapOf("heap_live_mb" to it.toString()) } ?: emptyMap())

    companion object {
        fun now(): MemSample {
            val rt = Runtime.getRuntime()
            val max = rt.maxMemory()
            val used = rt.totalMemory() - rt.freeMemory()
            return MemSample(used / MB_BYTES, max / MB_BYTES, (max - used) / MB_BYTES, liveMb = LiveHeap.bytes?.let { it / MB_BYTES })
        }
    }
}

/**
 * How much of the Java heap is really in use, as opposed to garbage nobody has collected yet.
 *
 * `totalMemory - freeMemory` counts both, and ART lets garbage pile up to the ceiling before it collects: a build
 * that needed under 300 MB read 576 of 576 MB. Right after a collection the same reading is close to the truth,
 * and a weak reference to an otherwise unreachable object says when that is. This only listens; it never asks
 * for a collection.
 */
internal object LiveHeap {
    private val estimate = LiveHeapEstimate()

    /** In use after the recent collections, or null before the first one seen. */
    val bytes: Long? get() = estimate.bytes

    /** Collections seen so far, so a window can tell a reading of its own from one left by earlier work. */
    @Volatile var collections = 0L
        private set

    @Volatile private var started = false

    fun start() {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
        }
        // Never let a measurement fail its caller, a refused thread included.
        runCatching {
            Thread(::listen, "live-heap").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        }
    }

    private fun listen() {
        val queue = ReferenceQueue<Any>()
        while (true) {
            val sentinel = sentinel(queue)
            try {
                while (queue.remove() !== sentinel) Unit
            } catch (_: InterruptedException) {
                return
            }
            val rt = Runtime.getRuntime()
            estimate.collected(rt.totalMemory() - rt.freeMemory())
            collections++
        }
    }

    /** In a function of its own, so no register of [listen]'s frame keeps the watched object reachable. */
    private fun sentinel(queue: ReferenceQueue<Any>): WeakReference<Any> = WeakReference(Any(), queue)
}

/**
 * Turns after-collection readings into [bytes]: the lower of the last two. A young collection leaves garbage in
 * the old generation behind, so one reading alone can be far too high; the next collection exposes it. Memory
 * really in use survives both.
 */
internal class LiveHeapEstimate {
    private var last = -1L

    @Volatile var bytes: Long? = null
        private set

    fun collected(usedBytes: Long) {
        bytes = if (last < 0) usedBytes else minOf(last, usedBytes)
        last = usedBytes
    }
}

/**
 * Tracks the peak Java-heap usage (and the tightest headroom) seen across a window. Sampled periodically
 * during a build/run so the true peak of a long whole-program pass (R8) is caught, not just the value at
 * task boundaries. Thread-safe: readings arrive from the sampler coroutine and the executor's task-status
 * callback concurrently.
 */
internal class PeakHeap {
    private val lock = Any()
    private var maxUsed = 0L
    private var minHeadroom = Long.MAX_VALUE
    private var maxSeen = 0L
    private var maxLive = -1L
    private var count = 0

    init { LiveHeap.start() }

    private val collectionsBefore = LiveHeap.collections

    fun record() {
        val rt = Runtime.getRuntime()
        val max = rt.maxMemory()
        val used = rt.totalMemory() - rt.freeMemory()
        val headroom = max - used
        val live = if (LiveHeap.collections > collectionsBefore) LiveHeap.bytes else null
        synchronized(lock) {
            if (live != null && live > maxLive) maxLive = live
            if (used > maxUsed) maxUsed = used
            if (headroom < minHeadroom) minHeadroom = headroom
            if (max > maxSeen) maxSeen = max
            count++
        }
    }

    fun peak(): MemSample = synchronized(lock) {
        MemSample(
            usedMb = maxUsed / MB_BYTES,
            maxMb = maxSeen / MB_BYTES,
            headroomMb = (if (minHeadroom == Long.MAX_VALUE) 0L else minHeadroom).coerceAtLeast(0) / MB_BYTES,
            samples = count.coerceAtLeast(1),
            liveMb = if (maxLive < 0) null else maxLive / MB_BYTES,
        )
    }
}
