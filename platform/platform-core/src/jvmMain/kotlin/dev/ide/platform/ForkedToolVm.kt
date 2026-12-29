// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.platform

/**
 * Facts about the command-line ART VM this app forks to run a build tool (R8/D8) with a heap above the app's
 * `largeHeap` cap — see `dev.ide.android.R8ForkSupport`.
 *
 * Both helpers here exist because a forked VM that cannot get its heap does not fail politely. ART aborts
 * inside `Runtime::Init` (`Check failed: main_mem_map_1.IsValid() Failed anonymous mmap(…)`, or
 * `region_space_mem_map.IsValid() No region space mem map`), which is a SIGABRT: the OS writes a tombstone and
 * files the death in this package's `ActivityManager.getHistoricalProcessExitReasons` history. So the app has
 * to both stop asking for heaps the device visibly cannot back, and recognise the resulting death as a tool
 * VM's rather than its own.
 */
object ForkedToolVm {

    /**
     * ART's concurrent-copying collector reserves TWICE `-Xmx` of address space for the region space when the
     * runtime starts, so a 2048MB `-Xmx` asks the kernel for one 4GB anonymous mapping. That reservation, not
     * `-Xmx` itself, is what fails on a phone.
     *
     * What it runs out of is address space, not memory. The heap of a 64-bit ART has to sit below 4GB (object
     * references are 32 bits wide) in one piece, and the boot image sits in the middle of that range. Measured
     * on an Android 12 image: the region space is asked for at 300MB, the boot image starts near 1776MB, and so
     * `-Xmx736m` (a 1472MB reservation) starts on every launch and `-Xmx752m` on none, with 3GB of RAM and with
     * 8GB alike (the few MB between vary with the boot image's load address). That x86-64 runtime only takes
     * the gap below the image; an arm64 one can also use the ~1.9GB above it, and a collector that does not
     * copy between two halves needs the heap once, not twice, which is where a phone's "1536MB starts, 2048MB
     * does not" comes from, whatever its RAM (#1818). So the ceiling belongs to the device's runtime, it does not
     * move with load, and a heap that failed to start once will fail again: see [ForkHeapRecord].
     */
    const val HEAP_RESERVATION_FACTOR: Int = 2

    /** Share of device RAM the region-space reservation may claim. Half leaves the running IDE, the tool's own
     *  working set and the rest of the system the other half; above it the mapping is refused or the fork is
     *  killed shortly after, so probing it costs a VM launch and buys nothing. */
    const val RESERVATION_BUDGET_FRACTION: Double = 0.5

    /**
     * The `-Xmx` values (MB) from [candidates] whose region-space reservation this device can back, in the
     * order given. A device with unknown RAM (`totalMemMb <= 0`) keeps the whole list: with nothing to reason
     * from, the device itself is still the authority.
     *
     * An empty result means forking is not usable here at any offered heap — the caller should stay
     * in-process rather than launch a VM that will abort.
     */
    fun affordableHeaps(
        candidates: List<Int>,
        totalMemMb: Long,
        budgetFraction: Double = RESERVATION_BUDGET_FRACTION,
    ): List<Int> {
        if (totalMemMb <= 0L) return candidates
        val budgetMb = totalMemMb * budgetFraction
        return candidates.filter { it.toLong() * HEAP_RESERVATION_FACTOR <= budgetMb }
    }

    /**
     * Names ART gives the main thread of a command-line VM (the basename of `argv[0]`). Keep in sync with the
     * launcher paths in `R8ForkSupport.LAUNCHERS`; they are the only VMs this app forks.
     */
    val LAUNCHER_THREAD_NAMES: Set<String> = setOf("dalvikvm", "dalvikvm32", "dalvikvm64")

    /**
     * True when [tombstone] describes a VM this app forked to run a build tool, not one of its own processes.
     *
     * Such a death is not an app crash: the fork is a capability probe or a tool run that self-falls back
     * in-process, and reporting it as a crash makes a working device look broken (it dominated the 3.9.5/3.9.6
     * crash counts). Two signals say so without doubt. The faulting thread is named after a VM launcher, which
     * no thread in an IDE process is. Or the stack is inside the runtime's own creation: an app process is
     * forked from the zygote with its runtime already built, so `Runtime::Create` or `Runtime::Init` can only be
     * on the stack of a VM started from the command line. Some ROMs name that VM's thread `main`, which the
     * thread name alone let through (vivo and nubia on 3.46.0, dying in `JniIdManager::Init` with no heap).
     * A tombstone with neither is treated as the app's own, which keeps a real crash reportable at the cost of
     * leaving a probe abort in the numbers on ROMs that hand out no tombstone.
     */
    fun isToolVmCrash(tombstone: NativeTombstone?): Boolean {
        if (tombstone == null) return false
        val thread = tombstone.faultingThread?.trim()?.lowercase()
        if (thread != null && thread in LAUNCHER_THREAD_NAMES) return true
        return tombstone.frames.any { frame -> RUNTIME_STARTUP_FRAMES.any { it in frame } }
    }

    /** Frames only a VM that is still starting has: the zygote ran them long before any app process existed. */
    private val RUNTIME_STARTUP_FRAMES = listOf("art::Runtime::Create(", "art::Runtime::Init(")
}

/**
 * What this device has shown about the heaps a forked VM will start with, kept across sessions.
 *
 * A fork asked for more heap than the runtime can place does not report an error: it aborts, and Android files
 * that abort under this app as a native crash. The limit is a property of the runtime's address space
 * ([ForkedToolVm.HEAP_RESERVATION_FACTOR]), so asking again gives the same abort. Without a record every start
 * of a long-lived worker repeated it: a "Kotlin compiler VM heap" of 2048MB on a phone whose runtime stops near
 * 1.9GB aborted one VM each time the compiler VM was started, before settling on 1536MB.
 *
 * The record is two numbers under a [deviceKey] (the OS build: an update can move the limit, and then the
 * record starts over): the largest heap seen to start and the smallest seen to abort while a smaller one then
 * started. A heap at or above the latter is not tried again.
 */
class ForkHeapRecord(private val file: java.io.File, private val deviceKey: String) {
    private var loaded = false
    private var largestStarted = 0
    private var smallestRefused = Int.MAX_VALUE

    /** Whether a VM of [xmxMb] is known not to start here. */
    @Synchronized
    fun refuses(xmxMb: Int): Boolean { load(); return xmxMb >= smallestRefused }

    /** The smallest heap known not to start, or null when none is. */
    @get:Synchronized
    val smallestRefusedMb: Int? get() { load(); return smallestRefused.takeIf { it != Int.MAX_VALUE } }

    /** A VM of [xmxMb] started. A record that says it could not have is wrong (another OS build) and is dropped. */
    @Synchronized
    fun started(xmxMb: Int) {
        load()
        if (xmxMb <= largestStarted && xmxMb < smallestRefused) return
        largestStarted = maxOf(largestStarted, xmxMb)
        if (xmxMb >= smallestRefused) smallestRefused = Int.MAX_VALUE
        save()
    }

    /** A VM of [xmxMb] aborted while starting, and a smaller one then started: the heap was the reason. */
    @Synchronized
    fun refused(xmxMb: Int) {
        load()
        if (xmxMb >= smallestRefused || xmxMb <= largestStarted) return
        smallestRefused = xmxMb
        save()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        runCatching {
            val p = java.util.Properties()
            file.inputStream().use { p.load(it) }
            if (p.getProperty("device") != deviceKey) return
            largestStarted = p.getProperty("started")?.toIntOrNull() ?: 0
            smallestRefused = p.getProperty("refused")?.toIntOrNull() ?: Int.MAX_VALUE
        }
    }

    private fun save() {
        runCatching {
            val p = java.util.Properties()
            p.setProperty("device", deviceKey)
            p.setProperty("started", largestStarted.toString())
            if (smallestRefused != Int.MAX_VALUE) p.setProperty("refused", smallestRefused.toString())
            file.parentFile?.mkdirs()
            val tmp = java.io.File(file.path + ".tmp")
            tmp.outputStream().use { p.store(it, null) }
            if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        }
    }
}
