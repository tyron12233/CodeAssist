package dev.ide.android

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import dev.ide.core.IdeServicesBackend
import dev.ide.platform.DeviceMemory
import dev.ide.platform.MemoryTier
import dev.ide.platform.log.Log

/**
 * The Android half of [DeviceMemory]: classifies the device once per process, and releases the editor's
 * rebuildable caches when the system asks for memory back.
 */
object AndroidMemory {
    private val log = Log.logger("ide.mem")

    /** Physical RAM below which a device counts as [MemoryTier.LOW]. A "4 GB" phone reports about 3.6 GiB
     *  of `totalMem`; a "3 GB" one about 2.8 GiB. */
    private const val LOW_TOTAL_MEM_BYTES = 3_500L * 1024 * 1024

    /** `largeMemoryClass` (the heap a `largeHeap` app gets, in MB) at or below which the device is LOW. */
    private const val LOW_LARGE_MEMORY_CLASS_MB = 256

    /**
     * The device is short of PHYSICAL memory: the system's low-RAM flag, or under [LOW_TOTAL_MEM_BYTES] of RAM
     * (a "3 GB" phone or smaller). Narrower than [DeviceMemory.isLow], which also counts a small Java heap
     * (`largeMemoryClass`) because that is what bounds the IDE's caches.
     *
     * What decides whether the system kills an app is physical RAM, not the Java heap cap, and many 4 to 8 GB
     * phones ship a 256 MB `largeMemoryClass` from their OEM build config. Using the heap rule for ads skipped
     * the full-screen build ad on those phones: more "low_memory" skips than ads shown on 3.34.1, nearly all
     * from installs reporting a 256 MB heap.
     */
    @Volatile
    var lowPhysicalMemory: Boolean = false
        private set

    /** Whether the system is short of memory right now, close to killing processes for it. */
    fun underPressure(context: Context): Boolean = runCatching {
        val am = context.getSystemService(ActivityManager::class.java)
        ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.lowMemory
    }.getOrDefault(false)

    /** Classify this device and publish it as [DeviceMemory.detected]. Cheap; safe in every process. */
    fun detect(context: Context) {
        val am = context.getSystemService(ActivityManager::class.java) ?: return
        val totalMem = runCatching {
            ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.totalMem
        }.getOrDefault(0L)
        lowPhysicalMemory = am.isLowRamDevice || (totalMem in 1 until LOW_TOTAL_MEM_BYTES)
        val low = lowPhysicalMemory || am.largeMemoryClass <= LOW_LARGE_MEMORY_CLASS_MB
        DeviceMemory.detected = if (low) MemoryTier.LOW else MemoryTier.NORMAL
        log.info(
            "device memory: tier=${DeviceMemory.detected} lowPhysical=$lowPhysicalMemory lowRam=${am.isLowRamDevice} " +
                "largeMemoryClass=${am.largeMemoryClass}MB totalMem=${totalMem / (1024 * 1024)}MB",
        )
    }

    /**
     * Release the active engine's rebuildable caches when the system signals memory pressure, in the UI
     * process. Most system kills in the field land while the IDE sits in the background (typically while the
     * user runs the app they just built), and a process holding a smaller heap is both less likely to be
     * chosen and cheaper to keep. Two levels:
     *  - leaving the screen ([ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN]) releases on a low-memory device
     *    only, since on a roomy one it would just make the return to the editor re-resolve for nothing;
     *  - entering the background list ([ComponentCallbacks2.TRIM_MEMORY_BACKGROUND] and above), or critical
     *    pressure while visible, releases everywhere. Lesser pressure while visible never does.
     *
     * Close the result when [backend] closes: the application holds the handler, and so the backend, until then.
     */
    fun registerTrimHandler(context: Context, backend: IdeServicesBackend): AutoCloseable {
        val app = context.applicationContext
        val callbacks = object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                // Leaving the screen: the last point the process is sure to be alive, so pending telemetry goes now.
                if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) backend.flushTelemetry()
                if (!shouldRelease(level)) return
                log.info("onTrimMemory($level) tier=${DeviceMemory.tier}: releasing editor caches")
                backend.releaseMemory(collect = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = backend.releaseMemory(collect = true)
        }
        app.registerComponentCallbacks(callbacks)
        return AutoCloseable { app.unregisterComponentCallbacks(callbacks) }
    }

    @Suppress("DEPRECATION") // RUNNING_* levels are only delivered before API 34; harmless after.
    private fun shouldRelease(level: Int): Boolean = when {
        level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> true
        level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> DeviceMemory.isLow
        // While the IDE is on screen, only critical pressure releases: the caches are what keep the next
        // completion and highlight warm, and a device that merely runs low reports that constantly.
        level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> true
        else -> false
    }
}
