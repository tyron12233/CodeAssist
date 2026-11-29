package dev.ide.plugin

/**
 * A plugin's own performance numbers, for the IDE's opt-in performance report: how long its slow operations take
 * and how much memory its processes use. Reached through [PluginRegistration.metrics]. Since SPI 3.11.0.
 *
 * Only numbers leave the device, and only for users who agreed to share performance data. The host stamps each
 * value with the plugin that recorded it (a plugin cannot report for another), summarises them in windows
 * (count, mean, p50, p95, max) rather than sending each one, and drops anything that does not fit these rules:
 *
 *  - [metric] is a lowercase snake_case name of at most 32 characters ending in its unit: `_ms` for a duration,
 *    `_mb` for a size (`preview_compile_ms`, `compiler_rss_mb`).
 *  - [tags] split a metric into separately summarised series. At most 4, each key snake_case (at most 16
 *    characters) and each value at most 24 characters of `a-z 0-9 _ . -`: a closed set of words the plugin
 *    chose (`start=cold`), never a file name, project name or anything the user typed.
 *  - [value] is not negative.
 *
 * Cheap enough to call on every operation; never blocks, never throws. On a host older than 3.11.0 the property
 * does not exist: a plugin that also supports those hosts reads it inside `runCatching` (or checks
 * [PluginRegistration.hostVersion]) and records nothing when it is missing.
 */
interface PluginMetrics {
    fun record(metric: String, value: Long, tags: Map<String, String> = emptyMap())

    /** Records nothing: a host or a test with no performance report. */
    object None : PluginMetrics {
        override fun record(metric: String, value: Long, tags: Map<String, String>) {}
    }
}
