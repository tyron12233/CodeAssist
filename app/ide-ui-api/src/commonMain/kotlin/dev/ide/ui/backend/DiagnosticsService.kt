package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The non-fatal error dialog, the in-app logs viewer, and opt-in usage analytics. */
interface DiagnosticsService {
    /** The current unexpected error to surface as a non-fatal dialog, or null. */
    val errorEvents: StateFlow<UiError?> get() = MutableStateFlow(null)

    /** Dismiss the shown error [id]; surfaces the next queued error. */
    fun dismissError(id: Int) {}

    /** A snapshot of the most recent in-memory log records, oldest first. */
    fun recentLogs(): List<UiLogEntry> = emptyList()

    /** Write the current logs to a shareable text file and return its path, or null. */
    suspend fun exportLogs(): String? = null

    /**
     * The report a user shares when the editor flags correct code: the diagnostic ([message], [severity], its
     * range in [text]), the flagged file, and what the editor resolved it against (module, platform, classpath,
     * and which entries declare the classes the file imports). Markdown, meant to be read before it is sent.
     * Null when the host cannot build one.
     */
    suspend fun falseErrorReport(
        path: String, text: String, startOffset: Int, endOffset: Int, message: String, severity: UiSeverity,
    ): String? = null

    /** Write [report] to a file the host can share (see [FileActions.share]) and return its path, or null. */
    suspend fun saveFalseErrorReport(report: String): String? = null

    /** Whether this backend actually has analytics wired (a transport is configured). */
    fun analyticsAvailable(): Boolean = false

    /** The user's analytics-consent decision: true/false/null (not yet asked). */
    fun analyticsConsent(): Boolean? = null

    /** Record the user's analytics decision. */
    fun setAnalyticsConsent(granted: Boolean) {}

    /**
     * Whether to show the consent sheet: the user hasn't answered, or agreed to an older wording that didn't
     * cover everything collected now (feature usage). Answering it again records consent to the current wording.
     */
    fun analyticsNeedsAsking(): Boolean = analyticsConsent() == null

    /** Record an analytics [event] (performance metrics only; never user content). */
    fun track(event: String, props: Map<String, String> = emptyMap()) {}

    /** Record one [ms] sample of a latency metric ([dev.ide.analytics.Events] `*_perf`), summarized with the
     *  others in its window. [dims] split the metric; they must come from closed sets, never user content. */
    fun recordPerf(event: String, ms: Long, dims: Map<String, String> = emptyMap()) {}

    /** Count one use of [feature] (a [dev.ide.analytics.Features] id). Kept only with consent to usage data. */
    fun countFeature(feature: String) {}
}
