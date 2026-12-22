package dev.ide.android.daemon

import android.content.Context
import dev.ide.platform.log.Log

/**
 * Whether ART has compiled output for this app's APK that it accepts.
 *
 * Without it, every process start opens the APK's dex straight from the zip and verifies all of it on the main
 * thread before any of our code runs. The APK carries close to 200 MB of dex, so on a slow phone that takes
 * long enough for the system to call the start an ANR (Play: "Executing service ... BuildDaemonService", main
 * thread in `DexFileVerifier` under `ApplicationLoaders.getClassLoader`). It happens right after an update,
 * before background dexopt has run, or when the phone was too short of storage to compile.
 *
 * The files under `oat/<isa>` being there is not enough. dex2oat creates `base.odex` when it starts, minutes
 * before it is done on a slow phone, and one that ran out of storage can leave a partial file. ART rejects both and
 * goes to the zip. So this asks ART.
 */
object ArtCompiledCode {

    private val log = Log.logger("ide.daemon")

    /** The last answer from disk, null before the first. Compiled code never goes away while this process runs. */
    @Volatile private var known: Boolean? = null

    /**
     * Whether to treat the APK as compiled when deciding to start another process (`:build`, `:preview`): a start
     * while it is not compiled re-verifies all of its dex. Never reads the disk on the main thread: there it
     * returns the last answer, or true before any (the behaviour before this check existed), so [warm] it early.
     * Off the main thread a "not compiled" answer is checked again, because background dexopt can finish any time.
     */
    fun compiled(context: Context): Boolean {
        val last = known
        if (last == true) return true
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return last ?: true
        return present(context).also { known = it }
    }

    /** Reads the answer from disk so later [compiled] calls on the main thread have it. Call off the main thread. */
    fun warm(context: Context) {
        known = present(context).also { log.info("app compiled by ART: $it") }
    }

    /**
     * `isDexOptNeeded` runs the validity check ART makes when a process starts: false only when the compiled
     * output is complete and matches both the APK and the system's boot image. It reads file headers, a few
     * milliseconds at most. A wrong "not compiled" costs a warm first build, not correctness, so anything
     * unexpected counts as that.
     */
    @Suppress("DEPRECATION")
    private fun present(context: Context): Boolean = runCatching {
        !dalvik.system.DexFile.isDexOptNeeded(context.applicationInfo.sourceDir)
    }.getOrDefault(false)
}
