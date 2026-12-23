package dev.ide.ui

import androidx.compose.runtime.staticCompositionLocalOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * How long the preview pane waits after a keystroke before it hands the buffer to its [ComposePreviewHost].
 *
 * The wait follows what a pass costs here: it starts at [MIN_DELAY], and on a slow device or a big file, where most
 * passes would be cancelled by the next keystroke, backs off to [MAX_DELAY]. The host reports each pass through
 * [onPass]; one that never does (iOS paces itself) keeps [MIN_DELAY].
 *
 * It stays below what a pass costs, because the editor's own analysis starts 300 ms after a keystroke: a preview
 * that waits until then shares the engine with it, takes twice as long, and would push the wait up further.
 *
 * Main thread only.
 */
class PreviewPacing {
    private var average: Duration? = null

    /** The wait before the next pass. */
    val delay: Duration
        get() = average?.let { (it * COST_FACTOR).coerceIn(MIN_DELAY, MAX_DELAY) } ?: MIN_DELAY

    /**
     * A pass over an edited buffer took [took]. When the next keystroke cut it short ([completed] false), [took] is
     * only the least it would have cost, so it counts when it is above the average and says nothing otherwise.
     */
    fun onPass(took: Duration, completed: Boolean) {
        // One pass stuck behind other work must not hold the wait up for many edits after it.
        val sample = took.coerceAtMost(MAX_DELAY / COST_FACTOR)
        val old = average
        if (!completed && (old == null || sample <= old)) return
        average = if (old == null) sample else (old + sample) / 2
    }

    companion object {
        val MIN_DELAY = 120.milliseconds
        val MAX_DELAY = 400.milliseconds
        private const val COST_FACTOR = 0.75
    }
}

/**
 * Where a [ComposePreviewHost] reports its passes over an edited buffer (see [whileBufferCurrent]): how long one
 * took, whether it ran to completion, and whether the edited program can be drawn (false for a buffer that doesn't
 * lower, such as half-typed code, where the last good picture stays). The first pass of a mount is not reported, since it pays for much more
 * than an edit does. A no-op outside the preview pane.
 */
val LocalPreviewPassReport = staticCompositionLocalOf<(took: Duration, completed: Boolean, drawable: Boolean) -> Unit> { { _, _, _ -> } }
