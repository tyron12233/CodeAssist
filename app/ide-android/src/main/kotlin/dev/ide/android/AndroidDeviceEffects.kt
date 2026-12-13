package dev.ide.android

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import dev.ide.platform.log.Log
import dev.ide.ui.theme.DeviceEffects
import kotlin.concurrent.thread

/**
 * Decides whether this device draws decorations still ([DeviceEffects]).
 *
 * Field frame data (3.54.1, 7 days) put the slow frames on older and low-end devices: Android 14+ missed 2-10% of
 * frames, Android 12-13 23-32%, Android 10-11 and 32-bit devices 50-60%. Home's snow alone draws a frame every
 * 80 ms, about 3 ms of work on a fast phone and close to the whole budget on those, for as long as Home is open.
 *
 * Two ways in. A device that is known to be slow before it draws anything: Android 11 or older, a 32-bit process,
 * a low-RAM device, or a large heap of 256 MB or less. And any other device whose own frames turn out slow: the
 * frame source ([AndroidFrameMetrics]) watches the first [EVAL_FRAMES] frames drawn in bursts and calls [markSlow]
 * when at least [SLOW_SHARE] of them overran on the app's own work. That verdict is kept for the app version it
 * was measured on, so a later release that draws faster gets measured again.
 */
object AndroidDeviceEffects {
    private val log = Log.logger("ide.fx")
    private const val PREFS = "device_effects"
    private const val KEY_SLOW_BUILD = "slow_frames_build"

    /** About half a minute of drawing at 60 fps: enough frames to judge, soon enough to matter in a session. */
    const val EVAL_FRAMES = 1800

    /** Share of those frames whose own work overran the budget that marks the device slow. */
    const val SLOW_SHARE = 0.25

    /**
     * Apply the verdict at launch. What the device is takes no disk and is applied before the first frame; what it
     * measured on an earlier launch is a preferences read, so it is read off the main thread and applied a moment
     * later.
     */
    fun decide(context: Context) {
        staticReason(context)?.let { reason ->
            DeviceEffects.setReduced(true)
            log.info("decorations held still: $reason")
            return
        }
        val app = context.applicationContext
        thread(name = "device-effects", isDaemon = true) {
            if (runCatching { measuredSlowThisBuild(app) }.getOrDefault(false)) {
                DeviceEffects.setReduced(true)
                log.info("decorations held still: measured slow on an earlier launch")
            }
        }
    }

    /** This device's own frames ran slow: hold decorations still now and on later launches of this version. */
    fun markSlow(context: Context, overran: Int, seen: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_SLOW_BUILD, BuildConfig.VERSION_CODE.toLong()).apply()
        DeviceEffects.setReduced(true)
        log.info("decorations held still: $overran of $seen frames overran")
    }

    private fun measuredSlowThisBuild(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_SLOW_BUILD, -1L) ==
            BuildConfig.VERSION_CODE.toLong()

    private fun staticReason(context: Context): String? {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R) return "api ${Build.VERSION.SDK_INT}"
        if (!Process.is64Bit()) return "32-bit"
        val am = context.getSystemService(ActivityManager::class.java) ?: return null
        if (am.isLowRamDevice) return "low-ram device"
        if (am.largeMemoryClass <= LOW_LARGE_HEAP_MB) return "large heap ${am.largeMemoryClass} MB"
        return null
    }

    private const val LOW_LARGE_HEAP_MB = 256
}
