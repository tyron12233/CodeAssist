package dev.ide.android

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import dev.ide.android.support.tools.InstalledAppFork
import dev.ide.platform.ForkedToolVm
import dev.ide.platform.log.Log
import java.io.File
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Shared on-device machinery for running R8 in a FORKED command-line VM (the release/minify OOM fix,
 * docs/build-process-isolation.md) — used by [ForkedR8Shrinker] (the build path) and the "Detect device
 * limit" settings action ([detectCeiling]).
 *
 * A forked `dalvikvm`/`art` VM is NOT a zygote app process, so its `-Xmx` can exceed the app's `largeHeap`
 * cap (576MB on the measured device, ceiling ~1.5GB). R8 rides on a dedicated asset (`r8.dex.zip`, the
 * `bundleR8DexAsset` build task) holding the tool's dex AND the jar's resources.
 *
 * A fork can load the app's own APK instead, which is what the persistent Kotlin compiler VM
 * (`dev.ide.android.fork`) does. R8 and D8 keep the asset because they fork PER INVOCATION: a 180MB APK
 * classpath measures ~800ms of class loading per fork against ~130ms for the asset, and the dex merge forks
 * several times per build. The resources matter for the same reason the APK works and a bare dex does not:
 * without `resources/new_api_database.ser` R8 warns that it cannot find its API database and emits different
 * code than the same version run from the jar.
 */
object R8ForkSupport {
    private val log = Log.logger("ide.mem")
    const val R8_DEX_ASSET = "r8.dex.zip"

    /** VM binaries that take `-cp <dexes> <class>` and build a multidex-aware classloader, inheriting
     *  BOOTCLASSPATH from this app process. First existing wins. `app_process` is unusable here (it resolves
     *  the start class via the system loader, which misses an app class in a large multidex apk).
     *  Their basenames are what a tombstone reports as the faulting thread of a fork, so they are mirrored in
     *  [ForkedToolVm.LAUNCHER_THREAD_NAMES] — keep the two lists in step. */
    val LAUNCHERS = listOf(
        "/apex/com.android.art/bin/dalvikvm64",
        "/apex/com.android.art/bin/dalvikvm32",
        "/apex/com.android.art/bin/dalvikvm",
        "/system/bin/dalvikvm",
    )

    fun launcher(): String? = LAUNCHERS.firstOrNull { File(it).exists() }

    /**
     * VM options every forked R8/D8/L8 needs on this device beyond its heap size, [sdkInt] being the device's
     * API level.
     *
     * Android 12 and 12L (API 31, 32): `-Xusejit:false`. With the JIT enabled, that release's ART sends some
     * interface calls to the wrong method. Inside R8 9.x the call `ObjectSet.iterator()` on a fastutil map's
     * entry set lands on `spliterator()`, and every dex merge of more than a few dozen classes fails with
     * `IncompatibleClassChangeError: Class '…r8.internal.a73' does not implement interface 'java.util.Iterator'`.
     * It is the runtime, not the device or the inputs: an Android 12 emulator image fails the same merge of
     * `androidx.activity` every time, and passes it every time with the JIT off (or with `-Xint`). Lowering or
     * raising the JIT threshold and turning inlining off do not help. Interpreting R8 is slower than compiling
     * it, which is the price of a build that finishes; other Android versions keep the JIT.
     *
     * Only code the runtime has to verify as it loads it is affected, which is why this is a property of the
     * FORK and not of R8 on Android 12. The asset is a zip in the app's files with no verification data, so a
     * fork verifies it at run time. The D8/R8 inside the app's own APK was verified when the app was installed:
     * on the same image the released APK's copy fails these merges when loaded raw, and completes them, and the
     * per-class dexing of a 2,000-class library, with the JIT on once the APK has been through `dex2oat
     * --compiler-filter=verify` as an install does. So in-process dexing needs no workaround, and stays the
     * fallback for a fork that could not run.
     */
    fun vmWorkarounds(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        if (sdkInt == 31 || sdkInt == 32) listOf("-Xusejit:false") else emptyList()

    /**
     * How a fork on this device starts a tool from the INSTALLED app, verified and with the JIT on, in place of
     * the asset with the JIT off: the arguments for [dev.ide.lang.jdt.compat.InstalledAppMain] (which the R8
     * asset also carries, so the asset stays the fork's `-cp`), or null to use the asset as it is.
     *
     * Only on Android 12 and 12L, where the asset has to give up the JIT ([vmWorkarounds]); elsewhere the asset
     * loads faster than a 180MB APK and nothing is wrong with it. And only when the app's install record for the
     * [launcher]'s instruction set is there and describes loaders that can be rebuilt. A caller pairs this with
     * the asset launch and falls back to it ([dev.ide.android.support.tools.TieredForkDexer]).
     */
    fun installedAppMain(context: Context, launcher: String, sdkInt: Int = Build.VERSION.SDK_INT): List<String>? {
        if (sdkInt != 31 && sdkInt != 32) return null
        return runCatching {
            val info = context.applicationContext.applicationInfo
            val base = info.sourceDir?.let(::File)?.takeIf { it.isFile } ?: return null
            val isa = instructionSetOf(launcher) ?: return null
            val odex = File(base.parentFile, "oat/$isa/${base.nameWithoutExtension}.odex")
            val dexPath = listOf(base.path) + (info.splitSourceDirs?.filter { File(it).isFile } ?: emptyList())
            InstalledAppFork.mainPrefix(dexPath, odex.toPath()).also {
                log.info("r8-fork: " + if (it != null) "forks run the installed app's tools (verified at install: ${odex.name})"
                    else "no usable install record at $odex; forks run the asset with the JIT off")
            }
        }.getOrNull()
    }

    /** ART's name for the instruction set [launcher] runs: `dalvikvm64` the device's 64-bit one, else its 32-bit. */
    private fun instructionSetOf(launcher: String): String? {
        val name = File(launcher).name
        val abi = when {
            name.endsWith("64") -> Build.SUPPORTED_64_BIT_ABIS.firstOrNull()
            name.endsWith("32") -> Build.SUPPORTED_32_BIT_ABIS.firstOrNull()
            else -> Build.SUPPORTED_ABIS.firstOrNull()
        }
        return when (abi) {
            "arm64-v8a" -> "arm64"
            "armeabi-v7a", "armeabi" -> "arm"
            "x86_64" -> "x86_64"
            "x86" -> "x86"
            "riscv64" -> "riscv64"
            else -> null
        }
    }

    /**
     * Copy `assets/$R8_DEX_ASSET` out to `noBackupFilesDir/r8-dex/` and return it, ready to put on a fork's `-cp`.
     *
     * The asset goes on the classpath AS A ZIP rather than being unpacked into loose `classes*.dex`, because
     * a classloader built over loose dex files sees code but no resources: R8 would lose its API database,
     * its `META-INF/services` provider and its version stamp. A zip is read like an APK, so both are visible.
     *
     * It is also made READ-ONLY. ART refuses a WRITABLE dex on a command-line VM's classpath (W^X:
     * `SecurityException: Writable dex file '…' is not allowed`, aborting the VM while it builds the system
     * classloader). A zip container is not subject to that check, but the extracted copy is immutable by
     * contract and the flag costs nothing.
     *
     * The returned file must stay put for as long as the process forks with it: the forked dexer and shrinker
     * resolve it ONCE and reuse the path. It used to live in `cacheDir`, guarded by a marker, and that broke
     * two ways, both seen as `Unable to locate class 'com/android/tools/r8/D8'` failing a build outright:
     *  - the IDE, `:build` and `:preview` processes each extract it, and after an app update every one of them
     *    found the marker stale, DELETED the directory and rewrote the zip, under a sibling that had already
     *    resolved it (or was forking while the copy was half written);
     *  - `cacheDir` is the directory Android empties when storage runs low, and "Clear cache" empties it while
     *    the app is running.
     * So now the file is named for the installed APK (`r8-<lastUpdateTime>.dex.zip`) in `noBackupFilesDir`, which
     * the system does not trim, and it only ever appears whole: the copy goes to a private temp file that is
     * renamed into place. A process never deletes the current version's file, only older versions'.
     */
    fun extractR8Zip(context: Context): File? {
        val ctx = context.applicationContext
        val stamp = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime }.getOrDefault(0L)
        val dir = File(ctx.noBackupFilesDir, "r8-dex")
        val zip = File(dir, "r8-$stamp.dex.zip")
        // Present means complete: the only writer is the rename below.
        if (zip.isFile && zip.length() > 0L) return zip
        return runCatching {
            dir.mkdirs()
            val tmp = File.createTempFile("r8-", ".part", dir)
            try {
                ctx.assets.open(R8_DEX_ASSET).use { ins -> tmp.outputStream().use { ins.copyTo(it) } }
                tmp.setReadOnly()
                // rename(2) is atomic within a directory and replaces a target another process published first,
                // with the same bytes, so a race between processes is harmless either way.
                if (!tmp.renameTo(zip) && !(zip.isFile && zip.length() > 0L)) error("could not publish ${zip.name}")
            } finally {
                if (tmp.exists()) { tmp.setWritable(true); tmp.delete() }
            }
            removeStaleR8Copies(ctx, dir, keep = zip)
            zip.takeIf { it.isFile && it.length() > 0L }
        }.onFailure { log.warn("r8-fork: failed to extract $R8_DEX_ASSET: ${it.message}") }.getOrNull()
    }

    /**
     * Older APKs' copies, abandoned temp files, and the copy the old layout kept in `cacheDir`. A temp file younger than a
     * few minutes may be a sibling process's copy in flight, so it is left alone.
     */
    private fun removeStaleR8Copies(ctx: Context, dir: File, keep: File) {
        val cutoff = System.currentTimeMillis() - 5 * 60_000L
        dir.listFiles()?.forEach { f ->
            val stale = when {
                f == keep -> false
                f.name.endsWith(".part") -> f.lastModified() < cutoff
                else -> true
            }
            if (stale) runCatching { f.setWritable(true); f.delete() }
        }
        runCatching {
            File(ctx.cacheDir, "r8-dex").listFiles()?.forEach { it.setWritable(true); it.delete() }
            File(ctx.cacheDir, "r8-dex").delete()
        }
    }

    /** True if a forked `launcher -Xmx<n>m -cp <r8 asset> R8 --version` starts (heap granted + R8 loaded). */
    fun canFork(launcher: String, toolClasspath: File, xmxMb: Int): Boolean = runCatching {
        val proc = ProcessBuilder(
            listOf(launcher, "-Xmx${xmxMb}m") + vmWorkarounds() +
                listOf("-cp", toolClasspath.absolutePath, "com.android.tools.r8.R8", "--version"),
        ).redirectErrorStream(true).start()
        if (!proc.waitFor(30, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return false
        }
        proc.exitValue() == 0
    }.getOrDefault(false)

    /**
     * The largest heap (MB) a forked VM grants while loading R8, or null if forking is unavailable (no
     * launcher / missing asset / no heap this device can back). Scans the ladder ascending and stops at the
     * first rejection — heap reservation is monotonic in `-Xmx`, so the last accepted value is the ceiling.
     * Forks several VMs (~0.5s each), so call off the main thread.
     *
     * The ladder is first trimmed to what the device's RAM can back ([affordableHeaps]), because a rejection
     * is not a polite `false`: a VM that cannot reserve its region space ABORTS, and the OS files that abort
     * under this package. Trimming stops a small phone at a rung it can actually reach instead of walking up
     * into a certain abort, and a device that grants the whole trimmed ladder never aborts at all.
     */
    fun detectCeiling(context: Context): Int? {
        val launcher = launcher() ?: return null
        val toolClasspath = extractR8Zip(context) ?: return null
        val ladder = affordableHeaps(context, CEILING_LADDER)
        if (ladder.isEmpty()) {
            log.info("r8-fork: ${totalMemMb(context)}MB of device RAM can't back even a ${CEILING_LADDER.first()}MB fork — forking unavailable")
            return null
        }
        var ceiling: Int? = null
        for (mb in ladder) {
            if (canFork(launcher, toolClasspath, mb)) ceiling = mb else break
        }
        log.info("r8-fork: detected forked-VM ceiling = ${ceiling ?: "none"}MB (app cap ${Runtime.getRuntime().maxMemory() / (1024 * 1024)}MB)")
        return ceiling
    }

    private val CEILING_LADDER = listOf(768, 1024, 1536, 2048, 3072, 4096)

    /**
     * [candidates] (`-Xmx` values in MB) minus the ones this device's RAM visibly cannot back, order kept.
     * Every fork path filters through this so no path launches a VM whose only possible outcome is an ART
     * startup abort; see [ForkedToolVm.affordableHeaps] for why the bound is on 2× the heap.
     */
    fun affordableHeaps(context: Context, candidates: List<Int>): List<Int> =
        ForkedToolVm.affordableHeaps(candidates, totalMemMb(context))

    /** Device-wide physical RAM (MB) via [ActivityManager.MemoryInfo.totalMem]; 0 if unavailable. Unlike
     *  [availableMemMb] this doesn't move with load — it bounds what a heap RESERVATION can ever be. */
    fun totalMemMb(context: Context): Long = runCatching {
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        mi.totalMem / (1024 * 1024)
    }.getOrDefault(0L)

    // --- Concurrent-fork budget + process-wide gate ---------------------------------------------------------

    /** Hard cap on concurrent forked VMs regardless of how much RAM the device has — each fork still spawns a
     *  process and competes for cores, and the win over the old serial flood is mostly batching. */
    const val MAX_CONCURRENT_FORKS = 3

    /** Fraction of *available* device RAM budgeted per concurrent fork. Generous (a fork's `-Xmx` is an upper
     *  bound on its RSS, rarely the steady state) but leaves headroom so the low-memory killer stays away. */
    private const val FORK_RAM_FRACTION = 0.5

    /** Device-wide available RAM (MB) via [ActivityManager.MemoryInfo.availMem]; 0 if unavailable. */
    fun availableMemMb(context: Context): Long = runCatching {
        val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        mi.availMem / (1024 * 1024)
    }.getOrDefault(0L)

    /**
     * How many forked VMs of [xmxMb] this device can safely run at once. [override] (the user's "Max concurrent
     * dex forks" setting) wins when > 0; otherwise it's derived from available RAM ([FORK_RAM_FRACTION] of
     * availMem per fork), clamped to `[1, min(cores, MAX_CONCURRENT_FORKS)]`. Under memory pressure availMem
     * collapses this to 1 — one big fork, still far better than the old fork-per-library flood.
     */
    fun forkBudget(context: Context, xmxMb: Int, override: Int?): Int {
        if (override != null && override > 0) return override.coerceIn(1, 8)
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val availMb = availableMemMb(context)
        val byRam = if (availMb > 0 && xmxMb > 0) ((availMb * FORK_RAM_FRACTION) / xmxMb).toInt() else 1
        return byRam.coerceIn(1, minOf(cores, MAX_CONCURRENT_FORKS))
    }

    @Volatile
    private var forkGate: Semaphore? = null

    /** Process-wide gate sized once on first use (fair, FIFO). Init-once because resizing a live semaphore is
     *  racy and the budget (device RAM / fork heap) doesn't change within a build — a setting change applies on
     *  the next build-process start. */
    @Synchronized
    private fun gate(permits: Int): Semaphore =
        forkGate ?: Semaphore(permits.coerceAtLeast(1), true).also {
            forkGate = it
            log.info("fork gate: capped at $permits concurrent forked VM(s)")
        }

    /**
     * Run [body] (a forked-VM launch) holding one permit on the process-wide concurrent-fork gate, so the
     * sibling dex-merge tasks — `mergeProjectDex`/`mergeLibDex`/`mergeExtDex` run in parallel and each forks —
     * can't collectively spawn more big-heap VMs than the device affords. Blocking acquire (callers are on an
     * IO dispatcher). [permits] sizes the gate on first use only.
     */
    fun <T> withForkPermit(permits: Int, body: () -> T): T {
        val g = gate(permits)
        g.acquire()
        return try { body() } finally { g.release() }
    }
}
