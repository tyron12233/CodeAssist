package dev.ide.core.plugins

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a plugin's numbers may look like before they leave the device, and how they are summarised. */
class PluginMetricsHubTest {
    private val sent = ArrayList<Pair<String, Map<String, String>>>()

    private fun hub(window: Int = 3, maxSeries: Int = 32) =
        PluginMetricsHub(windowSize = window, maxSeriesPerPlugin = maxSeries).also { h -> h.sink = { p, props -> sent += p to props } }

    @Test
    fun onlyNumbersUnderClosedNamesAreAccepted() {
        assertTrue(PluginMetricsHub.accepts("preview_compile_ms", 640, mapOf("start" to "cold")))
        assertTrue(PluginMetricsHub.accepts("compiler_rss_mb", 360, emptyMap()))
        // No unit, a capital, a space, too long.
        assertFalse(PluginMetricsHub.accepts("preview_compile", 1, emptyMap()))
        assertFalse(PluginMetricsHub.accepts("Preview_ms", 1, emptyMap()))
        assertFalse(PluginMetricsHub.accepts("preview compile_ms", 1, emptyMap()))
        assertFalse(PluginMetricsHub.accepts("a".repeat(40) + "_ms", 1, emptyMap()))
        assertFalse(PluginMetricsHub.accepts("x_ms", -1, emptyMap()))
        // A tag that could carry a file name or something typed is refused whole.
        assertFalse(PluginMetricsHub.accepts("x_ms", 1, mapOf("file" to "/sdcard/MyApp/main.dart")))
        assertFalse(PluginMetricsHub.accepts("x_ms", 1, mapOf("project" to "My Secret App")))
        assertFalse(PluginMetricsHub.accepts("x_ms", 1, (1..5).associate { "k$it" to "v" }))
    }

    @Test
    fun aFullWindowIsSentAsOneSummaryStampedWithThePlugin() {
        val h = hub(window = 3)
        val dart = h.forPlugin("codeassist-dart")
        dart.record("preview_compile_ms", 100, mapOf("start" to "warm"))
        dart.record("preview_compile_ms", 300, mapOf("start" to "warm"))
        assertTrue(sent.isEmpty())
        dart.record("preview_compile_ms", 200, mapOf("start" to "warm"))
        val (plugin, props) = sent.single()
        assertEquals("codeassist-dart", plugin)
        assertEquals("preview_compile_ms", props["metric"])
        assertEquals("warm", props["t_start"])
        assertEquals("3", props["count"])
        assertEquals("200", props["mean"])
        assertEquals("200", props["p50"])
        assertEquals("300", props["max"])
    }

    @Test
    fun tagsSplitSeriesAndFlushSendsPartialWindows() {
        val h = hub(window = 10)
        val p = h.forPlugin("p")
        p.record("x_ms", 1, mapOf("start" to "cold"))
        p.record("x_ms", 2, mapOf("start" to "warm"))
        p.record("bad name", 3)
        h.flushAll()
        assertEquals(setOf("cold", "warm"), sent.map { it.second["t_start"] }.toSet())
        sent.clear()
        h.flushAll()
        assertTrue(sent.isEmpty(), "a flush sends each window once")
    }

    @Test
    fun aPluginCannotOpenSeriesWithoutBound() {
        val h = hub(window = 100, maxSeries = 2)
        val p = h.forPlugin("p")
        repeat(10) { p.record("x_ms", 1, mapOf("n" to "v$it")) }
        h.forPlugin("q").record("x_ms", 1)
        h.flushAll()
        assertEquals(2, sent.count { it.first == "p" })
        assertEquals(1, sent.count { it.first == "q" }, "one plugin's cap does not starve another")
    }

    @Test
    fun noSinkMeansNothingLeaves() {
        val h = PluginMetricsHub(windowSize = 1)
        h.forPlugin("p").record("x_ms", 1)
        h.flushAll()
        assertTrue(sent.isEmpty())
    }
}
