package dev.ide.android

import android.content.Context
import dev.ide.android.support.tools.ForkedDexPolicy
import dev.ide.android.support.tools.L8Request
import dev.ide.android.support.tools.R8InProcessShrinker
import dev.ide.android.support.tools.R8Subprocess
import dev.ide.android.support.tools.ShrinkRequest
import dev.ide.android.support.tools.TieredForkShrinker
import dev.ide.android.support.tools.Shrinker
import dev.ide.android.support.tools.ToolMemory
import dev.ide.android.support.tools.ToolResult
import dev.ide.platform.log.Log
import java.nio.file.Paths

/**
 * On-device R8 shrinker that runs R8 in a FORKED command-line VM (`dalvikvm64 -Xmx<n>m`) instead of
 * in-process — the fix for the release/minify OOM (docs/build-process-isolation.md).
 *
 * R8's whole-program pass peaks ~548MB, but an app process's managed heap is capped at the device's
 * `dalvik.vm.heapsize` (576MB on the measured device) no matter the physical RAM — so the in-process
 * [R8InProcessShrinker] OOMs on tighter devices. A VM launched from the command line is NOT a zygote app
 * process, so its `-Xmx` can exceed that cap (measured ~1.5GB on a 12GB device). The fork machinery (launcher
 * discovery, R8 dex asset, capability check) lives in [R8ForkSupport].
 *
 * Resolved lazily on first use; self-falls-back to in-process R8 when forking isn't usable (no launcher,
 * missing asset, or no grantable `-Xmx` at which R8 loads) — so a device where this can't work behaves
 * exactly as before. The actual invocation reuses [R8Subprocess] (same CLI arg-building as the desktop path),
 * with the `dalvikvm64` launcher, the bundled R8 asset as the `-cp`, and a big `-Xmx`.
 */
class ForkedR8Shrinker(
    context: Context,
    /** The "R8 execution" setting: `auto` (fork when possible, else in-process), `forked` (require the forked
     *  VM — fail the build if it can't start), `inprocess` (never fork). Null/unknown → auto. */
    private val modeProvider: () -> String? = { null },
    /** The user's "R8 forked-VM heap" setting in MB, or null for the default. The forked VM tries this first,
     *  then steps down (auto) if the device can't grant it. */
    private val maxHeapMbProvider: () -> Int? = { null },
    private val fallback: Shrinker = R8InProcessShrinker(),
) : Shrinker {
    private val log = Log.logger("ide.mem")
    private val appContext = context.applicationContext

    /** A one-line note prepended to the build-console log (via [ToolResult]) so the chosen heap is VISIBLE in
     *  the UI, not just logcat. Set when [delegate] resolves. */
    @Volatile
    private var note: String? = null

    /** What to tell the user when R8 runs out of memory, given where it actually ran and with how much. The
     *  generic advice ("raise the heap setting") is wrong for a fork already at the device's limit and for an
     *  in-process run, where that setting does nothing. Set when [delegate] resolves. */
    @Volatile
    private var outOfMemoryAdvice: String? = null

    // Resolve once: the forked R8Subprocess if a launcher + asset + grantable heap line up, else the fallback.
    private val delegate: Shrinker by lazy { resolve() }

    /** Which VM and heap R8 gets on this device, so a heap change is noticed (see [Shrinker.heapProfile]). */
    @Volatile
    private var profile: String = ""
    override val heapProfile: String get() { delegate; return profile }

    /** Set once a forked run showed that this device's runtime cannot link the forked R8 (see [orInProcess]). */
    @Volatile
    private var forkUnusable = false

    override fun shrink(request: ShrinkRequest): ToolResult =
        withNote(if (forkUnusable) fallback.shrink(request) else orInProcess(delegate.shrink(request)) { fallback.shrink(request) })
    override fun l8(request: L8Request): ToolResult =
        withNote(if (forkUnusable) fallback.l8(request) else orInProcess(delegate.l8(request)) { fallback.l8(request) })

    /**
     * A forked run that failed because the VM could not LINK R8's own code ([ForkedDexPolicy.toolLinkageFailure])
     * is run again inside the app. Such an error is about this device's runtime and the forked copy of R8, not
     * about the project: Android 12's ART sends some of R8's interface calls to the wrong method, and an R8 built
     * for a desktop JDK can call a method Android lacks. The app's own copy is dexed and instrumented separately,
     * so it is worth the attempt, and from then on this process no longer forks R8. Any other failure (a keep-rule
     * error, running out of memory) is R8's verdict and is returned as it is.
     */
    private fun orInProcess(forked: ToolResult, inProcess: () -> ToolResult): ToolResult {
        if (delegate === fallback || !ForkedDexPolicy.toolLinkageFailure(forked)) return forked
        forkUnusable = true
        log.warn("forked-R8: this device's runtime cannot run the forked R8; running in-process. Tool output:\n" + forked.log.takeLast(20).joinToString("\n"))
        val reason = forked.log.lastOrNull { it.isNotBlank() && "exited with" !in it }?.trim() ?: "no output"
        val retry = inProcess()
        return retry.copy(log = listOf("R8: the forked VM could not run R8 on this device ($reason); ran in-process instead") + retry.log)
    }

    private fun withNote(result: ToolResult): ToolResult {
        val advice = outOfMemoryAdvice
        val log = if (result.success || advice == null) result.log else result.log.map {
            if (it.startsWith(ToolMemory.MESSAGE_PREFIX)) "${ToolMemory.MESSAGE_PREFIX} $advice" else it
        }
        return result.copy(log = listOfNotNull(note) + log)
    }

    private fun forkedAdvice(xmx: Int): String {
        val higher = R8ForkSupport.affordableHeaps(appContext, HEAP_STEPS.filter { it > xmx }).maxOrNull()
        return if (higher != null)
            "R8 ran with a ${xmx}MB heap. Raise the \"R8 forked-VM heap\" setting in Build Runtime settings " +
                "(this device can try up to ${higher}MB), or reduce the build's dependencies."
        else
            "R8 ran with a ${xmx}MB heap, the most this device's ${R8ForkSupport.totalMemMb(appContext)}MB of RAM " +
                "allows. Reduce the build's dependencies, or build the release on a device with more memory."
    }

    private fun resolve(): Shrinker {
        // Default is forked (only an explicit In-process opts out).
        if (modeProvider()?.lowercase() == MODE_INPROCESS) {
            note = "R8: in-process (set to In-process in Build Runtime settings)"
            profile = "inprocess-${Runtime.getRuntime().maxMemory() / MB}"
            outOfMemoryAdvice = "R8 ran inside the app (${Runtime.getRuntime().maxMemory() / MB}MB limit) because " +
                "\"R8 execution\" is set to In-process. Switch it to Forked VM in Build Runtime settings, or reduce the build's dependencies."
            log.info("forked-R8: mode=in-process → in-process R8")
            return fallback
        }
        val launcher = R8ForkSupport.launcher()
            ?: return forkUnavailable("no forked-VM launcher on this device")
        val toolClasspath = R8ForkSupport.extractR8Zip(appContext)
            ?: return forkUnavailable("R8 runtime asset unavailable")
        // The requested max heap, then a ladder of smaller heaps to step down to if the device can't grant it.
        // Per-candidate capability check (heap accepted AND R8 loads).
        val requested = (maxHeapMbProvider() ?: DEFAULT_XMX_MB).coerceAtLeast(MIN_XMX_MB)
        // Drop the heaps this device's RAM can't back before trying any: a VM that can't reserve its region
        // space ABORTS, and the OS files that abort under this package as a native crash.
        val candidates = R8ForkSupport.affordableHeaps(
            appContext, (listOf(requested) + FALLBACK_LADDER.filter { it < requested }).distinct()
        )
        if (candidates.isEmpty())
            return forkUnavailable("${R8ForkSupport.totalMemMb(appContext)}MB of device RAM can't back a forked VM heap")
        for (xmx in candidates) {
            if (R8ForkSupport.canFork(launcher, toolClasspath, xmx)) {
                note = if (xmx < requested) {
                    log.warn("forked-R8: requested ${requested}MB exceeds this device's limit; R8 runs at ${xmx}MB instead")
                    "R8: forked VM, ${xmx}MB heap (requested ${requested}MB exceeds the device limit)"
                } else {
                    log.info("forked-R8: R8 runs in a forked $launcher -Xmx${xmx}m (${toolClasspath.name}) — above the app heap cap")
                    "R8: forked VM, ${xmx}MB heap (vs the ${Runtime.getRuntime().maxMemory() / MB}MB app limit)"
                }
                outOfMemoryAdvice = forkedAdvice(xmx)
                profile = "forked-$xmx"
                val asset = R8Subprocess(listOf(toolClasspath.toPath()), Paths.get(launcher), listOf("-Xmx${xmx}m") + R8ForkSupport.vmWorkarounds())
                // Android 12: prefer the installed app's own R8 (verified at install, so the JIT can stay on),
                // with the asset as the way back. See [R8ForkSupport.installedAppMain].
                val viaApp = R8ForkSupport.installedAppMain(appContext, launcher) ?: return asset
                val installed = R8Subprocess(listOf(toolClasspath.toPath()), Paths.get(launcher), listOf("-Xmx${xmx}m"), mainPrefix = viaApp)
                return TieredForkShrinker(installed, asset) { failed ->
                    log.warn("forked-R8: the installed app's R8 did not run in a fork; using the R8 asset from now on. Tool output:\n" + failed.log.takeLast(20).joinToString("\n"))
                }
            }
        }
        return forkUnavailable("the device wouldn't start a forked VM at ${candidates.last()}MB+")
    }

    /** Forking isn't usable here — fall back to in-process R8 with a build-console note explaining why (the
     *  default Forked VM mode degrades gracefully rather than failing the build). */
    private fun forkUnavailable(reason: String): Shrinker {
        note = "R8: in-process ($reason)"
        profile = "inprocess-${Runtime.getRuntime().maxMemory() / MB}"
        outOfMemoryAdvice = "R8 ran inside the app (${Runtime.getRuntime().maxMemory() / MB}MB limit) because $reason. " +
            "Reduce the build's dependencies, or build the release on a device with more memory."
        log.warn("forked-R8: $reason → in-process R8")
        return fallback
    }

    private companion object {
        const val MB = 1024L * 1024L
        const val MODE_INPROCESS = "inprocess"
        // Heap (MB) the forked R8 falls back through if the user's requested value isn't grantable. R8 peaks
        // ~548MB, so the 768 floor still clears it; below that we'd rather just use in-process R8.
        const val DEFAULT_XMX_MB = 1536
        const val MIN_XMX_MB = 768
        val FALLBACK_LADDER = listOf(2048, 1536, 1024, 768)
        // The heaps the setting's slider can reach, to tell whether a higher one is worth suggesting.
        val HEAP_STEPS = listOf(1024, 1536, 2048, 3072, 4096)
    }
}
