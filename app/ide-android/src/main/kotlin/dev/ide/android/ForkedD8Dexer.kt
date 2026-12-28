package dev.ide.android

import android.content.Context
import dev.ide.android.support.tasks.DexConcurrency
import dev.ide.android.support.tools.D8Dexer
import dev.ide.android.support.tools.D8InProcessDexer
import dev.ide.android.support.tools.Dexer
import dev.ide.android.support.tools.ForkedDexPolicy
import dev.ide.android.support.tools.MergePlan
import dev.ide.android.support.tools.OffHeapArchiveDexer
import dev.ide.android.support.tools.TieredForkDexer
import dev.ide.android.support.tools.ToolResult
import dev.ide.platform.log.Log
import java.nio.file.Path
import java.nio.file.Paths

/**
 * On-device D8 dexer for the dex MERGE step ([dex]), run in a FORKED command-line VM so the merge gets a heap
 * above the app cap — the merge (finalizing all class-dex at once) is the debug-path memory peak.
 *
 * The per-class archive step ([dexArchive]) stays in-process for the common incremental case (a few changed
 * classes / small library jars): forking that costs more in VM-spawn overhead than it saves. But a LARGE
 * archive invocation — a clean build's whole-project jar, or a big library — is itself a meaningful in-process
 * peak (it parses android.jar and touches its desugaring classpath), so above [ARCHIVE_FORK_BYTES] of input it
 * is routed through the same forked VM. D8's `--file-per-class-file --intermediate` archive mode works
 * identically in the subprocess, so the merge still finalizes the intermediates.
 *
 * Shares the R8 fork machinery ([R8ForkSupport]) and the same "R8 execution" / "R8 forked-VM heap" settings
 * as [ForkedR8Shrinker], so In-process mode keeps the merge in-process too. Resolved lazily; self-falls-back
 * to in-process D8 when forking isn't usable here.
 */
class ForkedD8Dexer(
    context: Context,
    private val modeProvider: () -> String? = { null },
    private val maxHeapMbProvider: () -> Int? = { null },
    /** Input size (MB) at/above which the archive step forks (the "Off-heap dexing threshold" setting); null
     *  → [ARCHIVE_FORK_DEFAULT_MB]. Read per call so a settings change applies on the next build. */
    private val archiveForkMbProvider: () -> Int? = { null },
    /** The "Max concurrent dex forks" setting (0/null = auto, sized from device RAM). Read per call so a
     *  settings change applies on the next build. */
    private val forkConcurrencyProvider: () -> Int? = { null },
    private val fallback: Dexer = D8InProcessDexer(),
) : Dexer, OffHeapArchiveDexer {
    private val log = Log.logger("ide.mem")
    private val appContext = context.applicationContext

    @Volatile
    private var note: String? = null

    /** The `-Xmx` (MB) the forked merge VM was granted, captured in [resolve]; null until resolved or when the
     *  merge runs in-process. Sizes how many forks the device's available RAM allows in [mergePlan]. */
    @Volatile
    private var forkXmxMb: Int? = null
    private val delegate: Dexer by lazy { resolve() }

    override fun dex(
        inputs: List<Path>, androidJar: Path, minApi: Int, release: Boolean, outDir: Path,
        threads: Int, desugaredLibConfig: Path?,
    ): ToolResult {
        // Fork the merge ONLY when the device can back the fork heap ([forkAffordable]). On a RAM-starved device
        // (this is the merge equivalent of [runsOffHeap] for the one-pass) forking a big-heap VM to merge dex
        // thrashes GC / risks an LMK kill and, for a tiny scope like the project layer, pays a whole fork spawn +
        // R8-load for a few classes. In-process instead: [DexMergeTask]'s native-multidex path is bucketed
        // (fixed ≤8 buckets, each merged separately), so the working set stays bounded without a fork — and
        // [mergePlan] returns null in that case so the merge task sizes concurrency for the app heap.
        val inProcess = { fallback.dex(inputs, androidJar, minApi, release, outDir, threads, desugaredLibConfig) }
        if (!forkAffordable()) {
            if (delegate !== fallback) log.info("forked-D8 merge: in-process (available RAM below fork headroom, or a recent fork died)")
            return inProcess()
        }
        // A small merge stays in-process: the native-multidex merge runs one invocation per bucket (one per core),
        // so a small app would otherwise fork a big-heap VM per core to merge a few dozen classes each.
        val inputBytes = ForkedDexPolicy.inputBytes(inputs)
        if (!ForkedDexPolicy.worthForking(inputBytes, forkThresholdBytes())) return inProcess()
        // A merge that forks holds a global fork permit so the parallel merge tasks don't over-commit RAM, and is
        // re-run in-process if the forked VM dies before reaching a verdict (see [ForkedDexPolicy]).
        val r = ForkedDexPolicy.runWithFallback(
            outDir,
            forked = { onForkGate { delegate.dex(inputs, androidJar, minApi, release, outDir, threads, desugaredLibConfig) } },
            inProcess = inProcess,
            onProcessFailure = ::noteForkFailure,
        )
        return note?.let { r.copy(log = listOf(it) + r.log) } ?: r
    }

    // Small archives stay in-process; a large batch (clean-build project jar / big library) is the in-process
    // archive peak, so route it through the forked VM — but only when forking is actually available (else
    // [delegate] IS [fallback] and this is a plain in-process call).
    override fun dexArchive(
        inputs: List<Path>, classpath: List<Path>, androidJar: Path, minApi: Int, release: Boolean,
        outDir: Path, threads: Int, desugaredLibConfig: Path?,
    ): ToolResult {
        val inputBytes = ForkedDexPolicy.inputBytes(inputs)
        val thresholdBytes = forkThresholdBytes()
        val dexer = if (ForkedDexPolicy.worthForking(inputBytes, thresholdBytes) && delegate !== fallback && !forkRecentlyDied()) {
            log.info("forked-D8 archive: ${inputBytes / (1024 * 1024)}MB input ≥ ${thresholdBytes / (1024 * 1024)}MB → forked VM (off the app heap)")
            delegate
        } else {
            fallback
        }
        // Gate only the forked archive (dexer === delegate); an in-process archive is bounded by the app heap.
        val inProcess = { fallback.dexArchive(inputs, classpath, androidJar, minApi, release, outDir, threads, desugaredLibConfig) }
        if (dexer !== delegate) return inProcess()
        return ForkedDexPolicy.runWithFallback(
            outDir,
            forked = { onForkGate { delegate.dexArchive(inputs, classpath, androidJar, minApi, release, outDir, threads, desugaredLibConfig) } },
            inProcess = inProcess,
            onProcessFailure = ::noteForkFailure,
        )
    }

    /** Input size (bytes) at/above which a merge or archive forks: the "Off-heap dexing threshold" setting. */
    private fun forkThresholdBytes(): Long =
        (archiveForkMbProvider()?.takeIf { it > 0 } ?: ARCHIVE_FORK_DEFAULT_MB).toLong() * 1024 * 1024

    /** Wall-clock of the last forked VM that died without a verdict; 0 when none has. */
    @Volatile
    private var lastForkFailureMs = 0L

    /**
     * A forked VM died before reaching a verdict: almost always ART refusing the heap reservation on a device whose
     * memory is committed elsewhere (the IDE, the Kotlin compiler VM, sibling forks). The next launch a moment later
     * meets the same device, so forking pauses for [FORK_FAILURE_BACKOFF_MS] instead of paying another launch and
     * another abort for every remaining bucket of the build.
     */
    private fun noteForkFailure(result: ToolResult) {
        if (ForkedDexPolicy.toolLinkageFailure(result)) {
            // Not a memory dip that passes: this device's runtime cannot link the forked D8 (Android 12's ART sends
            // some of its interface calls to the wrong method). Every later fork would fail the same way after
            // paying for a launch, so the rest of this process dexes in-process.
            lastForkFailureMs = FORK_UNUSABLE
            log.warn(
                "forked-D8: this device's runtime cannot run the forked D8; dexing in-process from now on. Tool output:\n" +
                    result.log.takeLast(20).joinToString("\n")
            )
            return
        }
        lastForkFailureMs = System.currentTimeMillis()
        log.warn(
            "forked-D8: the forked VM died without a result (${result.log.lastOrNull()}); running in-process, and " +
                "not forking for ${FORK_FAILURE_BACKOFF_MS / 1000}s. Tool output:\n" + result.log.takeLast(20).joinToString("\n")
        )
    }

    private fun forkRecentlyDied(): Boolean {
        val at = lastForkFailureMs
        return at == FORK_UNUSABLE || (at != 0L && System.currentTimeMillis() - at < FORK_FAILURE_BACKOFF_MS)
    }

    /**
     * Whether a forked VM both RESOLVED and the device can back its heap RIGHT NOW: available RAM ≥
     * [FORK_HEADROOM_FACTOR] × the fork's `-Xmx`. `canFork` only proves a VM *starts* at that `-Xmx` (address
     * space is reserved lazily); it does NOT prove the device can keep the heap resident. Forking anyway on a
     * small phone/emulator thrashes GC or is LMK-killed mid-run. Both fork decisions consult this — the
     * whole-classpath one-pass ([runsOffHeap]) and the dex merge ([dex]/[mergePlan]) — so a RAM-starved device
     * uniformly falls back to the bounded in-process paths. Not memoised: available RAM fluctuates, and the
     * in-process fallback is safe (just slower on a big device), so a transient dip only affects one build.
     */
    private fun forkAffordable(): Boolean {
        if (delegate === fallback) return false        // resolves the one-time fork probe; fallback ⇒ never forks
        if (forkRecentlyDied()) return false
        val xmx = forkXmxMb ?: return false
        val avail = R8ForkSupport.availableMemMb(appContext)
        return avail <= 0L || avail >= (xmx * FORK_HEADROOM_FACTOR).toLong()   // avail unknown → allow (can't tell)
    }

    // The Android build asks this (at graph-build time, for a minSdk-21..25 debug external scope) to choose the
    // fast whole-classpath one-pass vs. bounded per-library archiving: the one-pass needs the fork's heap live,
    // so below the headroom bar per-library archiving wins (capped working set, and it banks each library to the
    // shared cache as it completes, so a killed build keeps its progress).
    override fun runsOffHeap(): Boolean {
        val ok = forkAffordable()
        if (!ok && delegate !== fallback)
            log.info("forked-D8: one-pass external dexing disabled — availMem ${R8ForkSupport.availableMemMb(appContext)}MB below headroom for a ${forkXmxMb}MB fork; using bounded per-library archiving")
        return ok
    }

    /** Run [body] holding a global fork permit when this dexer is actually forking; otherwise run it directly. */
    private fun onForkGate(body: () -> ToolResult): ToolResult =
        if (delegate === fallback) body() else R8ForkSupport.withForkPermit(forkBudget(), body)

    /** Concurrent-fork budget for this device + the resolved fork heap, honouring the user's setting. */
    private fun forkBudget(): Int =
        R8ForkSupport.forkBudget(appContext, forkXmxMb ?: DEFAULT_XMX_MB, forkConcurrencyProvider())

    private fun resolve(): Dexer {
        if (modeProvider()?.lowercase() == MODE_INPROCESS) {
            note = null
            log.info("forked-D8 merge: in-process (R8 execution = In-process)")
            return fallback
        }
        val launcher = R8ForkSupport.launcher() ?: return inProcess("no forked-VM launcher")
        val toolClasspath = R8ForkSupport.extractR8Zip(appContext) ?: return inProcess("R8 runtime asset unavailable")
        val requested = (maxHeapMbProvider() ?: DEFAULT_XMX_MB).coerceAtLeast(MIN_XMX_MB)
        // Drop the heaps this device's RAM can't back before trying any: a VM that can't reserve its region
        // space ABORTS, and the OS files that abort under this package as a native crash.
        val candidates = R8ForkSupport.affordableHeaps(
            appContext, (listOf(requested) + FALLBACK_LADDER.filter { it < requested }).distinct()
        )
        if (candidates.isEmpty())
            return inProcess("${R8ForkSupport.totalMemMb(appContext)}MB of device RAM can't back a forked VM heap")
        for (xmx in candidates) {
            if (R8ForkSupport.canFork(launcher, toolClasspath, xmx)) {
                note = "dex merge: forked VM, ${xmx}MB heap"
                forkXmxMb = xmx
                log.info("forked-D8 merge: runs in a forked $launcher -Xmx${xmx}m (${toolClasspath.name})")
                // The tool classpath is the bundled R8 asset, not a jar a version marker can be read from;
                // state its global-synthetics support (R8 8) rather than have it probed.
                val asset = D8Dexer(listOf(toolClasspath.toPath()), Paths.get(launcher), listOf("-Xmx${xmx}m") + R8ForkSupport.vmWorkarounds(), supportsGlobalSynthetics = true)
                // Android 12: the installed app's own D8, verified at install, runs with the JIT the asset has to
                // give up there. The asset stays the way back if that launch does not work on this device.
                val viaApp = R8ForkSupport.installedAppMain(appContext, launcher) ?: return asset
                val installed = D8Dexer(listOf(toolClasspath.toPath()), Paths.get(launcher), listOf("-Xmx${xmx}m"), supportsGlobalSynthetics = true, mainPrefix = viaApp)
                return TieredForkDexer(installed, asset) { failed ->
                    log.warn("forked-D8: the installed app's D8 did not run in a fork; using the D8 asset from now on. Tool output:\n" + failed.log.takeLast(20).joinToString("\n"))
                }
            }
        }
        return inProcess("the device wouldn't start a forked VM at ${candidates.last()}MB+")
    }

    private fun inProcess(reason: String): Dexer {
        note = "dex merge: in-process ($reason)"
        forkXmxMb = null
        log.warn("forked-D8 merge: $reason → in-process D8")
        return fallback
    }

    /**
     * Batch + cautious-parallel merge plan for the FORKED path. A forked merge VM runs off the app heap with
     * its own big `-Xmx` ([forkXmxMb]), so the app-heap-bounded `DexConcurrency` (which collapses to 1 worker
     * on a phone) is the wrong constraint — it forces N per-library merges to fork one VM at a time, the serial
     * flood. Instead:
     *  - **batch**: a 1.5 GB fork merges many libraries at once, so coalesce the [inputCount] buckets into one
     *    group per concurrent fork (collapsing N forks to a handful), and
     *  - **parallelize cautiously**: run as many forks at once as the device's *available* RAM affords each
     *    fork's `-Xmx`, capped low ([MAX_CONCURRENT_FORKS]) and by cores, with a safety margin so the
     *    low-memory killer doesn't take the app or the forks. availMem (not totalMem) keeps it honest under
     *    pressure → 1 fork merging everything, still far better than N sequential ones.
     *
     * Returns null (defer to the in-process app-heap-bounded default) when the merge isn't actually forking
     * here — no forked VM resolved, OR the device can't back the fork heap right now ([forkAffordable]), so
     * [dex] will run in-process and the plan must size concurrency for the app heap, not for big-heap forks.
     */
    override fun mergePlan(inputCount: Int): MergePlan? {
        if (!forkAffordable()) return null
        val xmx = forkXmxMb ?: return null
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val concurrency = forkBudget()
        // One batch per concurrent fork: collapses the per-library flood to `concurrency` forked invocations.
        val maxInvocations = concurrency.coerceAtMost(inputCount.coerceAtLeast(1))
        val threads = (cores / concurrency).coerceIn(1, 4)
        log.info("forked-D8 merge plan: $inputCount input(s) → $maxInvocations forked invocation(s), $concurrency concurrent @ ${xmx}MB ($cores cores)")
        return MergePlan(maxInvocations = maxInvocations, concurrency = concurrency, threadsPerInvocation = threads)
    }

    // --- OffHeapArchiveDexer: parallel, off-heap library archiving for dexBuilder -------------------------------

    override fun offHeapArchivePlan(jarCount: Int): MergePlan {
        // Library archiving now runs IN-PROCESS (see [dexArchiveOffHeap]) so it reuses the shared, once-parsed
        // android.jar + desugaring-classpath providers (AGP's ClassFileProviderFactory) instead of re-parsing
        // android.jar in a fresh forked VM for every library — the dominant cold-dexBuilder cost. The archive
        // step is not the memory peak (the dex MERGE is, and that still forks), so size the concurrency via
        // [DexConcurrency.archivePlan] — the light shared-provider footprint (~85 MB/worker), which fans out
        // across cores instead of the [plan] model that serialized to one worker on a phone.
        val p = DexConcurrency.archivePlan(jarCount)
        log.info("in-process archive plan: $jarCount library jar(s) → ${p.workers} worker(s) × ${p.threadsPerInvocation} thread(s) (shared classpath providers)")
        return MergePlan(maxInvocations = jarCount, concurrency = p.workers, threadsPerInvocation = p.threadsPerInvocation)
    }

    override fun dexArchiveOffHeap(
        jar: Path, classpath: List<Path>, androidJar: Path, minApi: Int, release: Boolean, outDir: Path,
        threads: Int, desugaredLibConfig: Path?,
    ): ToolResult {
        // In-process, NOT forked. A per-library archive is small and is not the memory peak, and running it in
        // process lets it reuse the shared android.jar/classpath providers (parsed once for the whole build)
        // rather than re-opening + re-indexing android.jar in a new VM for each of the dozens of libraries. The
        // forked VM stays reserved for the dex merge (the real peak, see [dex]).
        return fallback.dexArchive(listOf(jar), classpath, androidJar, minApi, release, outDir, threads, desugaredLibConfig)
    }

    private companion object {
        const val MODE_INPROCESS = "inprocess"
        // The merge peaks ~365MB; reuse R8's heap ladder (more than enough, one shared setting).
        const val DEFAULT_XMX_MB = 1536
        const val MIN_XMX_MB = 768
        val FALLBACK_LADDER = listOf(2048, 1536, 1024, 768)

        // Default archive-fork threshold (MB) when the setting is unset: archive inputs at/above this size fork
        // (clean-build project jar / big library); smaller ones (the incremental case) stay in-process.
        const val ARCHIVE_FORK_DEFAULT_MB = 8

        // A forked VM (one-pass dexing OR the dex merge) is worth it only when the device has this multiple of
        // the fork's heap actually available, so D8's working set stays resident instead of thrashing / being
        // LMK-killed. Below it, both fall back to the bounded in-process paths. ~1.5x a 1536MB fork ≈ 2.3GB
        // available — comfortably true on an 8GB emulator, false on a 1.5-2GB one (where forks thrashed).
        const val FORK_HEADROOM_FACTOR = 1.5

        // How long forking pauses after a forked VM died without a verdict (see [noteForkFailure]).
        const val FORK_FAILURE_BACKOFF_MS = 120_000L
        /** [lastForkFailureMs] once a fork has shown that this device's runtime cannot run the forked D8 at all. */
        const val FORK_UNUSABLE = -1L
    }
}
