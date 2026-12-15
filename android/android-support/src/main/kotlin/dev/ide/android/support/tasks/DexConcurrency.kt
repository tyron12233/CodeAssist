package dev.ide.android.support.tasks

import java.util.concurrent.Semaphore

/**
 * Picks how many dex invocations to run at once and how many threads each may use. Dexing many library jars
 * is embarrassingly parallel (independent per-jar archives), but each in-process D8 invocation holds
 * `android.jar` + its input in the *app's* heap — so on a phone (a small, fixed ART heap) running several at
 * once risks OOM, while on a desktop JVM (a large heap + many cores) serial dexing wastes the machine.
 *
 * The plan is therefore bounded by BOTH cores and available heap: workers ≈ min(cores, heap-budget), and each
 * worker gets `cores / workers` D8 threads so `workers × threadsPerInvocation` stays near the core count
 * instead of oversubscribing. On a 256 MB ART heap this collapses to 1 worker with a few D8 threads (safe,
 * still uses cores within the one invocation); on an 8-core desktop with GBs of heap it fans out to ~8.
 */
object DexConcurrency {
    data class Plan(val workers: Int, val threadsPerInvocation: Int)

    /**
     * Rough per-invocation heap budget: android.jar parse + the library desugaring classpath (now passed to
     * each archive) + the input's working set. Deliberately generous so a phone fans out cautiously — peak
     * heap, not cores, is what OOMs an in-process dexer.
     */
    private const val PER_WORKER_BYTES = 512L * 1024 * 1024
    private const val MAX_WORKERS = 8

    /** Archive-step heap model (see [archivePlan]): the shared, once-parsed classpath index (android.jar etc.)
     *  reserved off the top, plus one library's D8 working set per concurrent worker. Sized from on-device
     *  measurement (peak ~156 MB with one worker over a ~70 MB base). Far below [PER_WORKER_BYTES] because the
     *  bootclasspath is no longer loaded per worker — the reason the archive can now fan out across cores. */
    private const val ARCHIVE_SHARED_BASE_BYTES = 96L * 1024 * 1024
    private const val ARCHIVE_PER_WORKER_BYTES = 96L * 1024 * 1024
    private const val ARCHIVE_HEAP_FRACTION = 0.85

    /** The share of the heap that is still FREE which in-process dexing may plan against when the heap is the
     *  host's too ([heapSharedWithHost]). The rest stays with the IDE, which keeps allocating on the main thread
     *  for as long as the build runs. */
    internal const val SHARED_HEAP_FRACTION = 0.5

    /**
     * True when this process's heap is not the build's alone: it is the IDE's own process, running a build
     * because the `:build` daemon could not be used. The host sets it once at startup, before any build.
     *
     * Every budget here otherwise reads `maxMemory()` as if the build owned all of it. In the IDE process the
     * indexes, the editor and the UI already hold a large part of that, so the same budget filled the heap and
     * the main thread stalled waiting on collections D8 kept triggering (a third of the app's ANRs, Dec 2026).
     * With this set, the archive plans against the heap that is actually free ([sharedArchivePlanFor]) and the
     * process-wide gate mints its credits from the smaller [SHARED_HEAP_FRACTION].
     */
    @Volatile
    var heapSharedWithHost: Boolean = false

    /** At or below this max heap (ART `largeHeap` territory; a desktop JVM is far above), each D8/merge
     *  invocation runs SINGLE-THREADED. Device measurement (docs/build-process-isolation.md) showed a clean
     *  build pegging a 384 MB heap at ~365 MB during dexBuilder/merge with `workers` already collapsed to 1 —
     *  so the remaining lever is D8's INTERNAL thread pool, where every extra thread holds another working set
     *  of classes being desugared/dexed. Trading dex speed for a smaller peak is the right call on a phone. */
    private const val TIGHT_HEAP_BYTES = 640L * 1024 * 1024

    /** A plan for dexing [taskCount] independent inputs. Reads live cores + max heap each call (cheap). */
    fun plan(taskCount: Int, runtime: Runtime = Runtime.getRuntime()): Plan {
        if (taskCount <= 1) return Plan(1, threadsFor(1, runtime))
        val cores = runtime.availableProcessors().coerceAtLeast(1)
        // Leave headroom: only ~half of max heap is fair game for concurrent dexers (the rest is the IDE,
        // any concurrent compile, and GC slack).
        val heapWorkers = ((runtime.maxMemory().toDouble() * 0.5) / PER_WORKER_BYTES).toInt().coerceAtLeast(1)
        val workers = minOf(cores, heapWorkers, taskCount, MAX_WORKERS).coerceAtLeast(1)
        return Plan(workers, threadsFor(workers, runtime))
    }

    /**
     * Concurrency for the IN-PROCESS library ARCHIVE step (per-class-file dexing of many independent jars) once
     * the bootclasspath + desugaring classpath are shared, once-parsed resource providers (see `SharedDexClasspath`)
     * rather than re-loaded per invocation. That collapses each worker's footprint from "android.jar + classpath in
     * its own heap" (the [plan]/[PER_WORKER_BYTES] model, which forced a single worker on a phone) to just the ONE
     * library's D8 working set on top of the shared, one-time index — measured at ~85 MB per worker over a ~70 MB
     * shared base. So the archive can fan out across cores on a heap where [plan] would serialize it: workers ≈
     * min(cores, (heap·0.85 − sharedBase) / perWorker). Still collapses to 1 on a genuinely tiny heap.
     */
    fun archivePlan(taskCount: Int, runtime: Runtime = Runtime.getRuntime()): Plan {
        val cores = runtime.availableProcessors().coerceAtLeast(1)
        if (!heapSharedWithHost) return archivePlanFor(taskCount, cores, runtime.maxMemory())
        // Read live, per plan: what the IDE holds changes between builds.
        val used = runtime.totalMemory() - runtime.freeMemory()
        return sharedArchivePlanFor(taskCount, cores, runtime.maxMemory(), used)
    }

    /**
     * The [archivePlan] for a heap shared with the IDE ([heapSharedWithHost]): workers come from
     * [SHARED_HEAP_FRACTION] of what is free right now ([maxMemoryBytes] less [usedBytes]) rather than from most
     * of the maximum, and each runs D8 single-threaded, since every extra D8 thread holds another working set.
     * On a phone this is usually one worker: a slower build, in exchange for a main thread that keeps running.
     */
    internal fun sharedArchivePlanFor(taskCount: Int, cores: Int, maxMemoryBytes: Long, usedBytes: Long): Plan {
        if (taskCount <= 1) return Plan(1, 1)
        val free = (maxMemoryBytes - usedBytes).coerceAtLeast(0)
        val forWorkers = free.toDouble() * SHARED_HEAP_FRACTION - ARCHIVE_SHARED_BASE_BYTES
        val heapWorkers = (forWorkers / ARCHIVE_PER_WORKER_BYTES).toInt().coerceAtLeast(1)
        return Plan(minOf(cores.coerceAtLeast(1), heapWorkers, taskCount, MAX_WORKERS).coerceAtLeast(1), 1)
    }

    /** Pure [archivePlan] math over explicit cores + max heap (testable without a real [Runtime]). */
    internal fun archivePlanFor(taskCount: Int, cores: Int, maxMemoryBytes: Long): Plan {
        // NB: DON'T add D8-internal threads to squeeze a lone/big input on ART. Dexing on ART's small heap is
        // GC-bound, not CPU-bound — extra D8 threads each hold another working set of classes being desugared, so
        // more threads means more GC, not more speed (measured: R.jar 3.4s at 1 thread → 5.5s at 4). Prefer
        // worker-level fan-out (independent inputs) and 1 thread each.
        if (taskCount <= 1) return Plan(1, 1)
        val forWorkers = (maxMemoryBytes.toDouble() * ARCHIVE_HEAP_FRACTION) - ARCHIVE_SHARED_BASE_BYTES
        val heapWorkers = (forWorkers / ARCHIVE_PER_WORKER_BYTES).toInt().coerceAtLeast(1)
        val workers = minOf(cores.coerceAtLeast(1), heapWorkers, taskCount, MAX_WORKERS).coerceAtLeast(1)
        val threads = (cores.coerceAtLeast(1) / workers).coerceIn(1, 2)
        return Plan(workers, threads)
    }

    /** Split the cores across the workers so the product stays ~= cores; cap so a lone worker doesn't spawn 32.
     *  On a tight ART heap, force single-threaded — fewer D8 threads = a smaller peak heap (see [TIGHT_HEAP_BYTES]). */
    private fun threadsFor(workers: Int, runtime: Runtime): Int {
        if (heapSharedWithHost || runtime.maxMemory() <= TIGHT_HEAP_BYTES) return 1
        val cores = runtime.availableProcessors().coerceAtLeast(1)
        return (cores / workers).coerceIn(1, 4)
    }
}

/**
 * A PROCESS-WIDE budget for IN-PROCESS D8 invocations (archives + merges) sharing the ONE app heap on ART.
 *
 * [DexConcurrency.plan]/[DexConcurrency.archivePlan] bound the fan-out WITHIN a single dex task, each sized
 * against the full heap. But the Android build runs the three scope-merge tasks (`mergeProjectDex`/
 * `mergeLibDex`/`mergeExtDex`) as independent DAG nodes at the SAME level (each only `dependsOn dexBuilder`),
 * so the executor can run them at once — and each plans as if it alone owns the heap, over-committing 2-3x
 * exactly where memory is scarcest: the RAM-starved device where the merge can't fork off-heap and falls back
 * in-process. Forked work is already bounded by `R8ForkSupport.withForkPermit`; this is the missing equivalent
 * for the in-process path.
 *
 * A count of "[UNIT_BYTES] heap credits" ([permits], sized ONCE off max heap) is shared across every
 * in-process D8 call regardless of which task issued it: a per-class ARCHIVE worker (small — one library over
 * the shared android.jar index) draws one credit; a final/MERGE pass (a larger working set finalizing many
 * class-dex at once) draws several. The archive step (`dexBuilder`) completes before any merge starts, so the
 * two phases never contend — the credits simply admit as many concurrent archives, then as many concurrent
 * merges, as the heap actually backs. Because [permits] is derived from the same heap model as [archivePlan],
 * it is >= any single task's own worker count, so a lone task is never throttled below its plan; the cap only
 * bites when independent tasks would otherwise sum past the heap. On a desktop JVM the heap is large,
 * [permits] is high, and nothing is throttled.
 *
 * Deadlock-free: an invocation acquires its credits ONCE (it never holds credits while awaiting more), and a
 * lone invocation whose estimate exceeds the whole pool is clamped to the pool size so it always proceeds. The
 * blocking [Semaphore] is acquired on `Dispatchers.IO` worker threads (designed for blocking), never on a
 * thread another in-process D8 call needs to make progress.
 */
object InProcessDexGate {
    /** One heap credit ≈ one library archive worker's working set — the [DexConcurrency] `ARCHIVE_PER_WORKER_BYTES`
     *  unit, so the shared pool and [archivePlan] agree on how many concurrent archives a heap backs. */
    private const val UNIT_BYTES = 96L * 1024 * 1024
    private const val HEAP_FRACTION = 0.85
    /** Reserved off the top before dividing into credits — the once-parsed shared android.jar/classpath index
     *  that lives in the heap for the whole build regardless of concurrency ([archivePlan]'s `ARCHIVE_SHARED_
     *  BASE_BYTES`). Subtracting it makes [computePermits] equal [archivePlan]'s worker count on the same heap,
     *  so a lone archive task is never throttled below its plan while concurrent tasks still share one budget. */
    private const val SHARED_BASE_BYTES = 96L * 1024 * 1024
    /** Cap so a large desktop heap doesn't mint an absurd permit count (irrelevant, just tidy). */
    private const val MAX_PERMITS = 64
    /** A DexIndexed (merge/mono) pass finalizes many class-dex at once — a bigger peak than one per-class
     *  archive worker — so it draws more credits. Conservative so concurrent merges serialize on a tight heap. */
    private const val MERGE_PEAK_BYTES = 256L * 1024 * 1024

    private val permits: Int by lazy {
        computePermits(Runtime.getRuntime().maxMemory(), shared = DexConcurrency.heapSharedWithHost)
    }
    private val sem: Semaphore by lazy { Semaphore(permits, /* fair = */ true) }

    /** Run [block] as a per-class ARCHIVE invocation (one credit). */
    fun <T> withArchivePermit(block: () -> T): T = withCredits(1, block)

    /** Run [block] as a final/MERGE invocation (several credits — a larger working set). */
    fun <T> withMergePermit(block: () -> T): T = withCredits(unitsFor(MERGE_PEAK_BYTES), block)

    private inline fun <T> withCredits(want: Int, block: () -> T): T {
        val cost = want.coerceIn(1, permits)   // never demand more than the whole pool → no deadlock
        sem.acquire(cost)
        try {
            return block()
        } finally {
            sem.release(cost)
        }
    }

    /** Heap credits the in-process pool grants: (~[HEAP_FRACTION] of max heap, less the [SHARED_BASE_BYTES]
     *  index) in [UNIT_BYTES] units, in [1, [MAX_PERMITS]]. Mirrors [archivePlan]'s worker math. */
    internal fun computePermits(maxMemoryBytes: Long, shared: Boolean = false): Int {
        // Sized once, so on a heap shared with the IDE ([DexConcurrency.heapSharedWithHost]) it cannot follow
        // what is free; it takes the smaller fixed fraction instead, which is still >= any shared archive plan.
        val fraction = if (shared) DexConcurrency.SHARED_HEAP_FRACTION else HEAP_FRACTION
        return ((maxMemoryBytes.toDouble() * fraction - SHARED_BASE_BYTES) / UNIT_BYTES).toInt().coerceIn(1, MAX_PERMITS)
    }

    /** Credits an invocation with a [peakBytes] working set draws (>= 1). */
    internal fun unitsFor(peakBytes: Long): Int =
        Math.ceil(peakBytes.toDouble() / UNIT_BYTES).toInt().coerceAtLeast(1)

    /** The pool size in effect this process (test/introspection). */
    internal fun permitCount(): Int = permits

    /**
     * True when NO in-process D8 invocation is running right now (every credit free). This is the precise,
     * process-wide moment it is safe to release the shared classpath providers a running dex might be reading
     * (see `SharedDexClasspath.clear` / `AndroidSupport.releaseDexCaches`) — unlike a per-service "am I busy"
     * flag, it sees dexing issued by ANY task or service in the process (e.g. the `:preview` render + compose
     * services sharing one process). A forked dex never draws a credit, but a forked dex also never reads a
     * shared in-process provider, so it doesn't affect this signal's safety.
     */
    fun isIdle(): Boolean = sem.availablePermits() >= permits
}
