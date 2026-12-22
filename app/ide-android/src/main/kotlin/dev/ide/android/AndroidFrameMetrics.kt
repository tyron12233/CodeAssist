package dev.ide.android

import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import dev.ide.core.IdeServicesBackend
import dev.ide.ui.theme.DeviceEffects

/**
 * Feeds the window's frame durations to the backend's frame-time summary ([IdeServicesBackend.recordFrame]),
 * so jank while editing is visible in the field and not only in a profiler.
 *
 * Only frames that arrive in a BURST are counted: one drawn within [BURST_GAP_NS] of the previous frame, as
 * typing, scrolling and animations produce. The editor draws nothing while idle except the caret blink, twice
 * a second, and those isolated cheap frames would otherwise bury the frames a user actually feels.
 *
 * **A frame is janky when it misses its deadline, not when it takes longer than one vsync interval.**
 * [FrameMetrics.TOTAL_DURATION] runs from the intended vsync to the frame being done, and that span includes
 * blocking in `swapBuffers` for a free buffer: ordinary back-pressure in a pipelined renderer, not a dropped
 * frame. Judging it against `1000/refreshRate` therefore calls almost everything janky: on a two-core
 * emulator a smooth editor scroll scored 96-100% "janky" that way against 2-12% by the platform's own test,
 * and on a 120 Hz panel an 8 ms budget condemns frames no user could tell from perfect.
 * [FrameMetrics.DEADLINE] is the time the system actually allocated for this frame, and the platform states
 * the rule outright: below it, the app hit its deadline and there was no jank visible to the user. It arrives
 * in API 31; older devices keep the refresh-rate budget, which is the best they can offer.
 *
 * Two durations are reported per frame. The whole frame is what the user feels. The other (everything except
 * the wait for the display) is the part this app is responsible for, and is the one to read when asking
 * whether a change made the IDE slower, since it cannot be flattered by a fast panel or blamed by a slow one.
 */
object AndroidFrameMetrics {
    /** Longest gap between two frames that still counts them as one burst of drawing. */
    private const val BURST_GAP_NS = 100_000_000L

    /**
     * Frames reporting a longer duration than this are dropped as nonsense rather than averaged in.
     *
     * Not hypothetical: 2.6% of shipped frame windows (3 installs over 30 days) carried a `max_ms` of about
     * 9.2e12 (`Long.MAX_VALUE` nanoseconds expressed in milliseconds), which is some devices' way of saying
     * they have no number for this frame. One such sample ruins the window it lands in: it poisons the mean,
     * takes the max, and counts as a miss.
     */
    private const val MAX_PLAUSIBLE_FRAME_NS = 10_000_000_000L

    private val thread by lazy { HandlerThread("frame-metrics").apply { start() } }

    /** Close the result with [activity]: its window otherwise leads to [backend] for as long as anything holds it. */
    fun register(activity: Activity, backend: IdeServicesBackend): AutoCloseable {
        val window: Window = activity.window ?: return AutoCloseable {}
        val refreshHz = runCatching {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay.refreshRate
        }.getOrDefault(60f).takeIf { it >= 30f } ?: 60f
        // Pre-31 fallback only: one vsync interval, the closest thing to a deadline those devices expose.
        val fallbackDeadlineNs = (1_000_000_000.0 / refreshHz).toLong().coerceAtLeast(1L)
        var lastVsync = 0L
        // Watch this device's first frames for whether decorations should hold still (AndroidDeviceEffects);
        // nothing to watch when they already do. Touched only on the frame-metrics thread.
        val appContext = activity.applicationContext
        var evaluating = !DeviceEffects.reduced
        var seen = 0
        var overran = 0
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            val inBurst = lastVsync != 0L && vsync - lastVsync in 0..BURST_GAP_NS
            lastVsync = vsync
            if (!inBurst) return@OnFrameMetricsAvailableListener
            val totalNs = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            if (totalNs <= 0L || totalNs > MAX_PLAUSIBLE_FRAME_NS) return@OnFrameMetricsAvailableListener
            val platformDeadlineNs = platformDeadlineOf(metrics)
            val deadlineNs = platformDeadlineNs.takeIf { it > 0L } ?: fallbackDeadlineNs
            // Waiting for the display is the one span we neither cause nor can shorten; the rest is ours.
            val swapNs = metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION).coerceAtLeast(0L)
            val cpuNs = (totalNs - swapNs).coerceAtLeast(0L)
            val cpuOverran = cpuNs > deadlineNs
            backend.recordFrame(
                totalMs = totalNs / 1_000_000,
                cpuMs = cpuNs / 1_000_000,
                missedDeadline = totalNs > deadlineNs,
                cpuOverran = cpuOverran,
                platformDeadline = platformDeadlineNs > 0L,
                reducedMotion = DeviceEffects.reduced,
            )
            if (evaluating) {
                seen++
                if (cpuOverran) overran++
                if (seen >= AndroidDeviceEffects.EVAL_FRAMES) {
                    evaluating = false
                    if (overran >= seen * AndroidDeviceEffects.SLOW_SHARE) AndroidDeviceEffects.markSlow(appContext, overran, seen)
                }
            }
        }
        window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
        // Throws when the window has already let its listeners go.
        return AutoCloseable { runCatching { window.removeOnFrameMetricsAvailableListener(listener) } }
    }

    /**
     * The frame's own deadline, or 0 where the platform reports none (before API 31): the caller then judges it
     * against one vsync interval and tags the window `deadline=vsync`. That fallback counts far more frames as
     * late than the platform's own jank test does. Measured on an API 30 emulator against `dumpsys gfxinfo`:
     * scrolling Explore, 28% by the fallback against the platform's 8%, scrolling Home 7.8% against 2.4%. Leaving
     * out the wait for the display undercounts by about as much the other way, and nothing else FrameMetrics
     * offers before API 31 reproduces the platform's number, so the fallback stays and the tag keeps it apart.
     */
    private fun platformDeadlineOf(metrics: FrameMetrics): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return 0L
        return runCatching { metrics.getMetric(FrameMetrics.DEADLINE) }.getOrDefault(0L).coerceAtLeast(0L)
    }
}
