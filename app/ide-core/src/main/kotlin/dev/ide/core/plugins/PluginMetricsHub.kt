package dev.ide.core.plugins

import dev.ide.plugin.PluginMetrics

/**
 * Where plugins' [PluginMetrics] end up: each plugin gets its own [forPlugin] view, stamped with its id here and
 * never by the plugin, and the values are summarised per (plugin, metric, tags) in windows of [windowSize]
 * (count, mean, p50, p95, max) before anything leaves, the way the editor's own latency samples are.
 *
 * Everything a plugin passes is checked against the rules [PluginMetrics] documents and dropped when it does not
 * fit, so a plugin cannot turn this into a channel for file names or anything else a user typed. Each plugin may
 * keep at most [maxSeriesPerPlugin] open series, so one recording a new tag value per call cannot grow memory.
 *
 * [sink] is where a full window goes; until the backend sets it (and for a user who did not opt in, where it
 * stays null) windows are summarised and dropped. Thread-safe.
 */
class PluginMetricsHub(
    private val windowSize: Int = 20,
    private val maxSeriesPerPlugin: Int = 32,
) {
    /** Receives one summary per full window: the plugin's id and the summary's props. */
    @Volatile var sink: ((plugin: String, props: Map<String, String>) -> Unit)? = null

    private class Series(val plugin: String, val metric: String, val tags: Map<String, String>) {
        val values = ArrayList<Long>()
    }

    private val lock = Any()
    private val series = LinkedHashMap<String, Series>()

    /** [plugin]'s own view: everything it records is attributed to it. */
    fun forPlugin(plugin: String): PluginMetrics = object : PluginMetrics {
        override fun record(metric: String, value: Long, tags: Map<String, String>) =
            this@PluginMetricsHub.record(plugin, metric, value, tags)
    }

    fun record(plugin: String, metric: String, value: Long, tags: Map<String, String>) {
        if (!accepts(metric, value, tags)) return
        val key = plugin + "|" + metric + tags.entries.sortedBy { it.key }.joinToString("") { "|${it.key}=${it.value}" }
        val full = synchronized(lock) {
            val open = series[key] ?: run {
                if (series.values.count { it.plugin == plugin } >= maxSeriesPerPlugin) return
                Series(plugin, metric, tags.toMap()).also { series[key] = it }
            }
            open.values += value
            if (open.values.size >= windowSize) series.remove(key) else null
        }
        if (full != null) emit(full)
    }

    /** Sends every partial window (the app is leaving the screen, or closing). */
    fun flushAll() {
        val pending = synchronized(lock) {
            val all = series.values.filter { it.values.isNotEmpty() }
            series.clear()
            all
        }
        pending.forEach(::emit)
    }

    private fun emit(s: Series) {
        val out = sink ?: return
        val sorted = s.values.sorted()
        fun pct(p: Double) = sorted[((sorted.size - 1) * p).toInt().coerceIn(0, sorted.lastIndex)]
        val props = LinkedHashMap<String, String>()
        props["metric"] = s.metric
        s.tags.forEach { (k, v) -> props["t_$k"] = v }
        props["count"] = sorted.size.toString()
        props["mean"] = (sorted.sum() / sorted.size).toString()
        props["p50"] = pct(0.50).toString()
        props["p95"] = pct(0.95).toString()
        props["max"] = sorted.last().toString()
        runCatching { out(s.plugin, props) }
    }

    companion object {
        private val METRIC = Regex("[a-z][a-z0-9_]{0,28}_(ms|mb)")
        private val TAG_KEY = Regex("[a-z][a-z0-9_]{0,15}")
        private val TAG_VALUE = Regex("[a-z0-9_.-]{1,24}")
        private const val MAX_TAGS = 4

        /** Whether a value fits the rules [PluginMetrics] states. */
        fun accepts(metric: String, value: Long, tags: Map<String, String>): Boolean =
            value >= 0 && METRIC.matches(metric) && tags.size <= MAX_TAGS &&
                tags.all { (k, v) -> TAG_KEY.matches(k) && TAG_VALUE.matches(v) }
    }
}
