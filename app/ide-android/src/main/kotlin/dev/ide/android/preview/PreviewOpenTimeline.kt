package dev.ide.android.preview

import android.os.SystemClock
import android.util.Log
import dev.ide.ui.editor.preview.PreviewOpenClock

/** Logcat tag for preview timing lines from both the IDE and the `:preview` process (the app's own log facade
 *  doesn't reach logcat, and a device benchmark reads these lines with `adb logcat -s`). */
internal const val PREVIEW_TIMING_TAG = "CAPreviewTiming"

/**
 * The steps of one Compose preview host mount (a file's preview opening, or a switch to another variant) up to
 * its first frame. Finished once: the first frame, a fallback, or a not-interpretable answer ends it, writes one
 * logcat line with every step, and reports the split to analytics through [record].
 *
 * Marks are milliseconds since this mount; the pane's own steps (variants detected, index ready) come from
 * [PreviewOpenClock], measured from the pane opening, which is what the user waits on for a first open.
 */
internal class PreviewOpenTimeline(
    private val path: String,
    private val variant: String,
    /** The `:preview` process was already running when this mount began. */
    private val procWarm: Boolean,
    private val record: (event: String, ms: Long, dims: Map<String, String>) -> Unit,
) {
    private val t0 = SystemClock.elapsedRealtime()

    /** Why the remote renderer was given up on (see `RemoteComposePreview`'s `onUnavailable`), when it was. */
    @Volatile
    var fallbackCause: String? = null

    /** Why this preview was never going to use the remote renderer, when it wasn't (see `inProcessReason`). */
    @Volatile
    var inProcessReason: String? = null
    private val marks = LinkedHashMap<String, Long>()
    private var finished = false

    fun mark(name: String) {
        synchronized(marks) { if (!finished && name !in marks) marks[name] = SystemClock.elapsedRealtime() - t0 }
    }

    /**
     * End the timeline: [outcome] is `remote`, `inprocess` or `notInterpretable`. [reasonCode] is the
     * [dev.ide.core.services.PreviewRefusalCategory] of a `notInterpretable` (never the reason text: it quotes source), and
     * [detail] the kind of code behind an `unsupported` one.
     */
    fun finish(outcome: String, reasonCode: String? = null, detail: String? = null) {
        val snapshot: Map<String, Long>
        synchronized(marks) {
            if (finished) return
            finished = true
            marks["done"] = SystemClock.elapsedRealtime() - t0
            snapshot = LinkedHashMap(marks)
        }
        // Only a picture counts as "rendered": a refused open leaves the file's first real render still `first`.
        val first = synchronized(rendered) { if (outcome == "notInterpretable") path !in rendered else rendered.add(path) }
        val sincePane = PreviewOpenClock.sincePaneOpened(path)
        val done = snapshot.getValue("done")
        // Why it ended where it did: the refusal category, or for an in-process render the fallback cause. An
        // in-process render that was the plan says why (isolation off, app not compiled yet, a parameterized preview).
        val cause = when (outcome) {
            "notInterpretable" -> reasonCode ?: "unknown"
            "inprocess" -> fallbackCause ?: inProcessReason ?: "direct"
            else -> null
        }
        Log.i(
            PREVIEW_TIMING_TAG,
            "open file=${path.substringAfterLast('/')} variant=$variant outcome=$outcome${cause?.let { " cause=$it" } ?: ""}${detail?.let { " detail=$it" } ?: ""} " +
                "kind=${if (first) "first" else "again"} proc=${if (procWarm) "warm" else "cold"} " +
                "host=[${snapshot.entries.joinToString(" ") { "${it.key}=+${it.value}" }}] " +
                "pane=[${PreviewOpenClock.describe(path)}] sincePane=${sincePane ?: -1}",
        )
        val kind = if (first) "first" else "again"
        val proc = if (procWarm) "warm" else "cold"
        if (outcome == "notInterpretable") {
            // Counted, not just timed: without this the field data held only the opens that worked.
            record(EVENT, sincePane ?: done, listOfNotNull(
                "phase" to "total", "kind" to kind, "proc" to proc, "renderer" to "none",
                "outcome" to "not_interpretable", "cause" to (cause ?: "unknown"), detail?.let { "detail" to it },
            ).toMap())
            return
        }
        if (outcome != "remote" && outcome != "inprocess") return
        val dims = buildMap {
            put("kind", kind)
            put("proc", proc)
            put("renderer", outcome)
            put("outcome", "rendered")
            cause?.let { put("cause", it) }
        }
        val total = if (first) sincePane ?: done else done
        record(EVENT, total, dims + ("phase" to "total"))
        val lowered = snapshot["lowered"]
        val openStart = snapshot["openStart"]
        val openDone = snapshot["openDone"]
        if (lowered != null) record(EVENT, lowered, dims + ("phase" to "lower"))
        if (openStart != null && openDone != null) record(EVENT, openDone - openStart, dims + ("phase" to "session"))
        if (openDone != null) record(EVENT, done - openDone, dims + ("phase" to "frame"))
    }

    private companion object {
        const val EVENT = dev.ide.analytics.Events.PREVIEW_OPEN_PERF

        /** Files that already reached a first frame in this process: a later open of one is `again`, not `first`. */
        val rendered = HashSet<String>()
    }
}
