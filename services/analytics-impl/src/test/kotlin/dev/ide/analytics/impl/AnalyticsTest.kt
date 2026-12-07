package dev.ide.analytics.impl

import dev.ide.analytics.AnalyticsEvent
import dev.ide.analytics.AnalyticsSink
import dev.ide.analytics.DeviceInfo
import dev.ide.analytics.EventBatch
import dev.ide.analytics.EventCategory
import dev.ide.analytics.Events
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnalyticsTest {

    private val device = DeviceInfo("3.0.2", 33, 34, "Pixel 8", "Google", "arm64-v8a", "en-US")

    /** A sink that records what it received and can be told to "fail" (simulate offline). */
    private class FakeSink(var accept: Boolean = true) : AnalyticsSink {
        val received = CopyOnWriteArrayList<AnalyticsEvent>()
        override fun send(batch: EventBatch): Boolean {
            if (!accept) return false
            received.addAll(batch.events)
            return true
        }
    }

    private fun ev(name: String) = AnalyticsEvent(name, EventCategory.USAGE, mapOf("k" to "v"))

    @Test
    fun queueCodecRoundTripsTrickyValues() {
        val e = AnalyticsEvent(
            "build_result",
            EventCategory.PERFORMANCE,
            mapOf("msg" to "a\tb\nc%d", "key=with=eq" to "x"),
        )
        val decoded = EventQueueCodec.decode(EventQueueCodec.encode(e))
        assertEquals(e, decoded)
    }

    @Test
    fun garbledQueueLineDecodesToNull() {
        assertEquals(null, EventQueueCodec.decode(""))
        assertEquals(null, EventQueueCodec.decode("onlyonefield"))
    }

    /** The queue file is written off the tracking thread, and what it holds still comes back the next run. */
    @Test
    fun queuedEventsSurviveARestart() {
        val dir = java.nio.file.Files.createTempDirectory("analytics-queue")
        val file = dir.resolve("queue.txt")
        try {
            val offline = FakeSink(accept = false)
            val first = DefaultAnalyticsService("i", "s", device, offline, initialConsent = true, queueFile = file, batchSize = 100)
            first.track(ev("a"))
            first.track(ev("b"))
            first.awaitPersisted()
            assertEquals(2, java.nio.file.Files.readAllLines(file).size)
            first.track(ev("c"))
            first.close() // writes the last change

            val sink = FakeSink()
            val next = DefaultAnalyticsService("i", "s", device, sink, initialConsent = true, queueFile = file, batchSize = 100)
            next.flush()
            assertEquals(listOf("a", "b", "c"), sink.received.map { it.name })
            next.close()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun disabledServiceCollectsNothing() {
        val sink = FakeSink()
        val svc = DefaultAnalyticsService("i", "s", device, sink, initialConsent = false, flushIntervalMs = 50, batchSize = 1)
        svc.track(ev("project_open"))
        svc.flush()
        assertTrue(sink.received.isEmpty(), "no events should ship while consent is denied")
        svc.close()
    }

    @Test
    fun enabledServiceShipsBatches() {
        val sink = FakeSink()
        val svc = DefaultAnalyticsService("i", "s", device, sink, initialConsent = true, batchSize = 100)
        svc.track(ev("a"))
        svc.track(ev("b"))
        svc.flush()
        assertEquals(listOf("a", "b"), sink.received.map { it.name })
        svc.close()
    }

    @Test
    fun revokingConsentDropsBufferedEvents() {
        val sink = FakeSink(accept = false) // can't ship → events stay buffered
        val svc = DefaultAnalyticsService("i", "s", device, sink, initialConsent = true, batchSize = 100)
        svc.track(ev("a"))
        svc.flush() // fails → retained
        svc.enabled = false // revoke
        sink.accept = true
        svc.enabled = true
        svc.flush()
        assertTrue(sink.received.isEmpty(), "revoking consent must discard buffered events")
        svc.close()
    }

    @Test
    fun failedSendKeepsEventsForRetry() {
        val sink = FakeSink(accept = false)
        val svc = DefaultAnalyticsService("i", "s", device, sink, initialConsent = true, batchSize = 100)
        svc.track(ev("a"))
        svc.flush() // fails, retained
        sink.accept = true
        svc.flush() // succeeds now
        assertEquals(listOf("a"), sink.received.map { it.name })
        svc.close()
    }

    @Test
    fun crashReportIsScrubbed() {
        val boom = IllegalStateException("secret path /Users/bob/project/Main.java leaked here")
        val props = dev.ide.analytics.CrashScrub.scrub(boom)
        assertEquals("java.lang.IllegalStateException", props["exception"])
        val frames = props["frames"] ?: ""
        assertFalse(frames.contains("/Users/"), "no file paths in frames")
        assertFalse((props.values.joinToString(" ")).contains("secret path"), "no exception message anywhere")
        assertTrue(frames.lines().all { it.startsWith("dev.ide.") || it.startsWith("… (") }, "only dev.ide.* frames: $frames")
    }

    @Test
    fun crashWithoutOwnTopFrameStillPinsACauseFrame() {
        // A deep framework crash: the thrown exception's own trace is all foreign (Compose/Android), but our
        // code is on the cause chain. The scrubber must still surface that own frame (was empty before).
        val cause = RuntimeException("root").apply {
            stackTrace = arrayOf(StackTraceElement("dev.ide.core.Foo", "bar", "Foo.kt", 42))
        }
        val top = RuntimeException("wrap", cause).apply {
            stackTrace = arrayOf(
                StackTraceElement("androidx.compose.runtime.Recomposer", "run", "Recomposer.kt", 1),
                StackTraceElement("android.os.Handler", "dispatchMessage", "Handler.java", 99),
            )
        }
        assertEquals("dev.ide.core.Foo.bar:42", dev.ide.analytics.CrashScrub.ownFrames(top))
    }

    @Test
    fun crashWithNoOwnFrameAnywhereFallsBackToPlatformFrames() {
        // A crash buried ENTIRELY in framework/stdlib code (e.g. NoSuchElementException from an empty-list
        // access inside a Compose lambda that R8 inlined our frame out of): no dev.ide.* frame anywhere. The
        // scrubber must surface the top platform frames of the deepest cause instead of an empty report.
        val boom = NoSuchElementException("List is empty.").apply {
            stackTrace = arrayOf(
                StackTraceElement("kotlin.collections.CollectionsKt___CollectionsKt", "first", "_Collections.kt", 233),
                StackTraceElement("androidx.compose.runtime.ComposerImpl", "recompose", "Composer.kt", 3210),
                StackTraceElement("android.os.Handler", "dispatchMessage", "Handler.java", 99),
            )
        }
        val frames = dev.ide.analytics.CrashScrub.ownFrames(boom)
        assertTrue(frames.isNotEmpty(), "must not be empty when only platform frames exist")
        assertTrue(frames.startsWith("kotlin.collections.CollectionsKt___CollectionsKt.first:233"), "surfaces the origin: $frames")
        // still no messages leaked
        val props = dev.ide.analytics.CrashScrub.scrub(boom)
        assertFalse((props.values.joinToString(" ")).contains("List is empty"), "no exception message: $props")
    }

    @Test
    fun analyticsLogSinkForwardsErrorsScrubbedAndThrottled() {
        val sink = FakeSink()
        val svc = DefaultAnalyticsService("i", "s", device, sink, initialConsent = true, batchSize = 100)
        val logSink = AnalyticsLogSink(svc, throttleMs = 60_000, trail = { "screen_editor>tool_build" })
        val boom = IllegalStateException("/Users/bob/secret.kt blew up")
        fun rec(level: dev.ide.platform.log.LogLevel) =
            dev.ide.platform.log.LogRecord(level, "engine", "boom", boom, 0L, "t")

        logSink.log(rec(dev.ide.platform.log.LogLevel.WARN))   // not ERROR → ignored
        logSink.log(rec(dev.ide.platform.log.LogLevel.ERROR))  // sent
        logSink.log(rec(dev.ide.platform.log.LogLevel.ERROR))  // same type within window → throttled
        svc.flush()

        assertEquals(1, sink.received.size)
        val e = sink.received.single()
        assertEquals(Events.ERROR_LOGGED, e.name)
        assertEquals(EventCategory.CRASH, e.category)
        assertFalse(e.props.values.joinToString(" ").contains("/Users/"), "no paths forwarded")
        assertEquals("screen_editor>tool_build", e.props["trail"])
        svc.close()
    }

    @Test
    fun signerFingerprintsCompareInTheStoredForm() {
        // apksigner prints lowercase hex, Play Console uppercase with colons; both name the same certificate.
        val play = "13:61:A1:AB:FB:B2:42:8B:27:1F:2A:69:8F:F5:95:24:E1:F1:5F:68:D1:6B:56:83:93:43:B1:4B:20:5A:92:F0"
        assertEquals("1361a1abfbb2428b", dev.ide.analytics.Signers.short(play))
        val allowed = listOf("1361a1abfbb2428b", "a81bf1e053d77f4d")
        assertTrue(dev.ide.analytics.Signers.mayReport("1361a1abfbb2428b271f2a698ff59524", allowed))
        assertFalse(dev.ide.analytics.Signers.mayReport("0123456789abcdef0123", allowed), "another signer")
        assertFalse(dev.ide.analytics.Signers.mayReport("", allowed), "an unknown signer never matches a list")
        assertTrue(dev.ide.analytics.Signers.mayReport("", emptyList()), "no list = no restriction")
    }

    /** A long tick so only explicit flush() calls send; the clock is the test's. */
    private fun spaced(sink: FakeSink, clock: () -> Long) = DefaultAnalyticsService(
        "i", "s", device, sink, initialConsent = true,
        batchSize = 3, flushIntervalMs = 60_000, minSendGapMs = 600_000, maxBackoffMs = 3_600_000, clock = clock,
    )

    @Test
    fun aPartialBatchWaitsForTheGapCountedFromStart() {
        var now = 1_000_000L
        val sink = FakeSink()
        val svc = spaced(sink) { now }
        svc.track(ev("a"))
        svc.flush()
        assertTrue(sink.received.isEmpty(), "a partial batch right after start waits")
        now += 600_000
        svc.flush()
        assertEquals(listOf("a"), sink.received.map { it.name })
        svc.track(ev("b"))
        now += 599_999
        svc.flush()
        assertEquals(1, sink.received.size, "the next partial batch waits a full gap after the last send")
        now += 1
        svc.flush()
        assertEquals(listOf("a", "b"), sink.received.map { it.name })
        svc.close()
    }

    @Test
    fun aFullBatchGoesAtOnceButTheRemainderWaits() {
        val now = 1_000_000L
        val sink = FakeSink()
        val svc = spaced(sink) { now }
        listOf("a", "b", "c", "d").forEach { svc.track(ev(it)) }
        svc.flush()
        assertEquals(listOf("a", "b", "c"), sink.received.map { it.name }, "one full batch, the rest waits")
        svc.close()
    }

    @Test
    fun failuresBackOffAndASuccessResetsTheGap() {
        var now = 1_000_000L
        val sink = FakeSink(accept = false)
        val svc = spaced(sink) { now }
        listOf("a", "b", "c").forEach { svc.track(ev(it)) }
        svc.flush() // full batch, fails: 1 failure → gap 600s
        now += 600_000
        svc.flush() // due, fails again: 2 failures → gap 1200s
        sink.accept = true
        now += 600_000
        svc.flush()
        assertTrue(sink.received.isEmpty(), "still backing off after two failures, even with a full batch")
        now += 600_000
        svc.flush()
        assertEquals(listOf("a", "b", "c"), sink.received.map { it.name })
        svc.track(ev("d"))
        now += 600_000
        svc.flush()
        assertEquals(4, sink.received.size, "a success puts the gap back to the configured one")
        svc.close()
    }

    @Test
    fun theInsertBodyCarriesTheOriginAndNullWhenUnknown() {
        val event = AnalyticsEvent(Events.COLD_START, EventCategory.PERFORMANCE, mapOf("duration_ms" to "5"))
        val labelled = device.copy(appId = "com.tyron.code", signer = "1361a1abfbb2428b")
        val body = SupabaseSink.body(EventBatch("i", "s", labelled, listOf(event)))
        assertTrue(body.contains("\"app_id\":\"com.tyron.code\""), body)
        assertTrue(body.contains("\"signer\":\"1361a1abfbb2428b\""), body)
        val unknown = SupabaseSink.body(EventBatch("i", "s", device, listOf(event)))
        assertTrue(unknown.contains("\"app_id\":null") && unknown.contains("\"signer\":null"), unknown)
    }
}
