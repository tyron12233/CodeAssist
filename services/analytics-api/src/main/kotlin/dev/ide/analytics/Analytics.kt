package dev.ide.analytics

/**
 * Coarse classification of an event. Mirrors the consent categories the user agreed to, and lets the
 * backend keep crash/performance telemetry distinguishable from plain feature usage. Stored as a column
 * so it's queryable without parsing the event name.
 */
enum class EventCategory { ENVIRONMENT, USAGE, PERFORMANCE, CRASH, ADS }

/**
 * A single analytics event: a stable [name] (snake_case, from [Events]), its [category], and string-only
 * [props]. Props are intentionally `Map<String, String>` — no nested objects, no numbers-as-objects, and
 * absolutely no user content (source, file/project names, paths). A perf metric goes in as `"duration_ms"
 * -> "1234"`. The hard "never collect" line is enforced at the call sites, not here.
 */
data class AnalyticsEvent(
    val name: String,
    val category: EventCategory,
    val props: Map<String, String> = emptyMap(),
)

/**
 * Device/environment facts attached to every shipped batch (stored as columns, not inside an event).
 * Gathered once per launch by the host. Carries nothing that identifies a person — no ad id, no IMEI,
 * no account, no precise location.
 *
 * [appId] and [signer] say which build sent the row: the application id, and [Signers.short] of the
 * certificate that signed the installed package. Anyone can build this repo with the default endpoint, so
 * without them a fork that keeps our version names is indistinguishable from a release. Blank = unknown.
 */
data class DeviceInfo(
    val appVersion: String,
    val appBuild: Int,
    val osApi: Int,
    val deviceModel: String,
    val deviceManufacturer: String,
    val abi: String,
    val locale: String,
    val appId: String = "",
    val signer: String = "",
)

/**
 * Signing-certificate fingerprints, as the analytics backend stores and compares them: the first
 * [SHORT_LENGTH] hex characters of the certificate's SHA-256, lowercase. 64 bits is far more than enough to
 * tell a handful of signers apart, and keeps the column small on a table that takes a row per perf window.
 */
object Signers {
    const val SHORT_LENGTH = 16

    /** [sha256Hex] (any case, colons allowed, as `apksigner` or Play Console print it) in the stored form. */
    fun short(sha256Hex: String): String =
        sha256Hex.filter { it != ':' && !it.isWhitespace() }.lowercase().take(SHORT_LENGTH)

    /**
     * True when this build may report: [allowed] is empty (the build set no restriction, e.g. a fork pointed at
     * its own endpoint), or [signer] is one of them. An unknown signer (blank) never matches a non-empty list.
     */
    fun mayReport(signer: String, allowed: Collection<String>): Boolean {
        if (allowed.isEmpty()) return true
        val mine = short(signer)
        return mine.isNotEmpty() && allowed.any { short(it) == mine }
    }
}

/**
 * A batch of events ready to ship, with the shared identity/device context the backend stores as columns.
 * [installId] is a random per-install UUID (not tied to any account); [sessionId] is per-launch.
 */
data class EventBatch(
    val installId: String,
    val sessionId: String,
    val device: DeviceInfo,
    val events: List<AnalyticsEvent>,
)

/**
 * The transport seam: deliver one [batch] to wherever events go (Supabase, a generic HTTP endpoint, a
 * test double). Returns true when the batch was accepted (the service drops it); false → the service
 * keeps it and retries later. Implementations must be synchronous and must never block indefinitely
 * (use timeouts), and must not throw for a routine "couldn't reach the server" — return false instead.
 */
fun interface AnalyticsSink {
    fun send(batch: EventBatch): Boolean
}

/**
 * Records and ships usage analytics — but only while the user has granted consent ([enabled]). Every
 * entry point is a no-op when [enabled] is false, so call sites can [track] freely without guarding.
 * Implementations are thread-safe; [track] returns immediately (delivery is async/batched).
 */
interface AnalyticsService {
    /**
     * Whether collection is allowed (the user granted consent). The host flips this when the user answers
     * the consent prompt or toggles the setting. Setting it to false immediately discards any buffered,
     * not-yet-sent events so revoking consent leaves nothing behind.
     */
    var enabled: Boolean

    /** Record an event. No-op unless [enabled]. */
    fun track(event: AnalyticsEvent)

    /** Best-effort: ship anything buffered right now (e.g. before shutdown or on a crash). */
    fun flush()

    /** Stop background work and release resources. */
    fun close()
}

/** A do-nothing service for hosts without analytics (desktop) or when no transport is configured. */
object NoopAnalyticsService : AnalyticsService {
    override var enabled: Boolean = false
    override fun track(event: AnalyticsEvent) {}
    override fun flush() {}
    override fun close() {}
}

/**
 * Canonical event names, so call sites don't hand-spell strings. Keep these stable — renaming one splits
 * the metric in the backend. The device/environment payload rides on every row, so there's no separate
 * "environment" event; [SESSION_START] is the per-launch anchor.
 */
object Events {
    // performance
    const val COLD_START = "cold_start"          // app bootstrap time (per launch)
    const val INDEX_PERF = "index_perf"           // index build duration (per build/reindex)
    const val BUILD_RESULT = "build_result"       // build/run outcome + duration (per build)
    // A reminder to come back (see ReturnNudges): `phase` due (with `outcome` shown, withheld for the holdout, or
    // blocked by the system) and returned (the app was opened after one, `hours_after`). `kind` says which.
    const val RETURN_REMINDER = "return_reminder"
    // A daily-challenge notification (see ChallengeNudges): `phase` due (`outcome` shown, or blocked by the system)
    // and returned (the challenges were opened after one, `hours_after`). `kind` is `new` or `last`.
    const val CHALLENGE_REMINDER = "challenge_reminder"
    // Aggregated latency summaries (count + mean/p50/p95/max over a window), NOT one event per keystroke.
    // The `_perf` suffix is what [categoryOf] keys on, so new latency metrics classify as PERFORMANCE for free.
    const val COMPLETION_PERF = "completion_perf"
    const val ANALYSIS_PERF = "analysis_perf"     // the diagnostics pass (props `lang`, `queue_*`)
    const val PASS_PERF = "pass_perf"             // every other editor pass (props `pass`, `lang`, `queue_*`)
    const val FRAME_PERF = "frame_perf"           // whole frame, vsync to done (`over_count` = missed the deadline)
    const val FRAME_CPU_PERF = "frame_cpu_perf"   // the app's own share of that frame (`over_count` = ours alone overran)
    // A preview render, from asking for it to having it: props `kind` (`compose`/`layout`), `first` (the first
    // render of that file this session, which pays for lowering/linking, or a re-render after an edit), `ok`.
    const val PREVIEW_PERF = "preview_perf"
    // Opening a Compose preview until its first picture, split by step: props `phase` (`total`, `lower`, `session`
    // = starting the render in the preview process, `frame` = from there to the first frame), `kind` (`first` open of
    // that file this session or `again`), `proc` (`cold` = the preview process wasn't running yet, or `warm`) and
    // `renderer` (`remote` or `inprocess`).
    const val PREVIEW_OPEN_PERF = "preview_open_perf"
    // Plugins. `plugin` is the plugin's id when it is one of ours (its app is signed with the IDE's own key, or it
    // is built in), else `other`: a third-party plugin's name never leaves the device.
    // How long each plugin's `register` took at startup (`plugin`, `duration_ms`), once per launch.
    const val PLUGIN_LOAD_PERF = "plugin_load_perf"
    // A plugin's language server: `plugin`, `server` (named only for our installed plugins, else `other`), `phase`
    // `start` (`start_ms`, the handshake), `live` (`peak_rss_mb`, the process's peak memory so far, taken when the app
    // leaves the screen) or `end` (`ok`: shut down cleanly, not a crash).
    const val LSP_PERF = "lsp_perf"
    // A plugin's own numbers ([dev.ide.plugin.PluginMetrics]), summarised per window: `plugin`, `metric` (its unit
    // in the name, `_ms` or `_mb`), `t_*` tags, `count`, `mean`, `p50`, `p95`, `max`.
    const val PLUGIN_PERF = "plugin_perf"

    // usage: how often each feature is used, counted on the device and sent as one row per feature (`feature`,
    // `count`) when telemetry is flushed. Only once the user agreed to the wording that names it; ids per [Features].
    const val FEATURE_USED = "feature_used"
    // Which plugins a device has, at most once a day: one row per installed plugin (`plugin` as above, `version`
    // for ours, `enabled`, `loaded`, `suspended` after crashing), or one `plugin=none` row when there are none.
    // Usage, so only once the user agreed to the wording that names it.
    const val PLUGIN_INVENTORY = "plugin_inventory"

    // crash / stability
    const val APP_CRASH = "app_crash"       // uncaught exception (fatal path)
    const val ERROR_LOGGED = "error_logged"  // a caught ERROR-level failure (non-fatal, scrubbed)
    const val APP_ANR = "app_anr"            // a previous process killed for not responding (scrubbed thread dump)
    // The main thread blocked for seconds and then recovered (`duration_ms`, the scrubbed main stack sampled
    // while it was stuck, `in_plugin`). Play counts these as ANRs when input was waiting; [APP_ANR] only ever
    // sees the ones that ended the process.
    const val MAIN_STALL = "main_stall"

    // ads: how often full-screen ads show and how people respond to them (Android only). The `ad_` and `ads_`
    // prefixes are what [categoryOf] keys on.
    const val AD_SHOWN = "ad_shown"          // a full-screen ad was shown (`trigger`: `build` or `lesson`)
    const val AD_CLOSED = "ad_closed"        // it was closed (`trigger`, `duration_ms` on screen, `build_done`)
    const val AD_SKIPPED = "ad_skipped"      // a long build got no ad (`reason`)
    const val ADS_SETTING = "ads_setting"    // the user changed an ad setting (`setting`, `on`, `via`)

    /** The category an event name belongs to: PERFORMANCE unless it is a stability, usage or ad event. */
    fun categoryOf(name: String): EventCategory = when {
        name == APP_CRASH || name == ERROR_LOGGED || name == APP_ANR || name == MAIN_STALL -> EventCategory.CRASH
        name == FEATURE_USED || name == RETURN_REMINDER || name == PLUGIN_INVENTORY -> EventCategory.USAGE
        name.startsWith("ad_") || name.startsWith("ads_") -> EventCategory.ADS
        else -> EventCategory.PERFORMANCE
    }
}

/**
 * The ids [Events.FEATURE_USED] counts are snake_case names from a closed set the app defines (`UiFeatures` in the
 * UI port, which the shared UI can link and this module can't); never anything a user typed or named. [isValid]
 * is the gate the counter applies, so a malformed id can't reach the backend.
 */
object Features {
    private val VALID = Regex("[a-z][a-z0-9_]{1,47}")

    fun isValid(id: String): Boolean = VALID.matches(id)
}
