package dev.ide.analytics.impl

import dev.ide.analytics.AnalyticsEvent
import dev.ide.analytics.AnalyticsService
import dev.ide.analytics.AnalyticsSink
import dev.ide.analytics.DeviceInfo
import dev.ide.analytics.EventBatch
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * The default [AnalyticsService]: a bounded, durable event buffer drained to an [AnalyticsSink] by a single
 * daemon thread.
 *
 *  - **Consent-gated.** [track] and [flush] no-op unless [enabled]; flipping [enabled] to false discards the
 *    buffer (and rewrites the on-disk queue empty) so revoking consent leaves nothing pending.
 *  - **Durable.** After each enqueue/drain [queueFile] (NDJSON-ish, see [EventQueueCodec]) is rewritten
 *    atomically, so events survive an app kill or an offline stretch and ship on the next run. Loaded on
 *    construction. The rewrite runs on its own thread, never the caller's: [track] is called from the UI thread
 *    (ad callbacks, preview timings), and rewriting up to [maxBuffer] events there per event took seconds on a
 *    phone whose storage was busy. Changes made while a rewrite waits share the next one.
 *  - **Bounded.** The buffer is capped at [maxBuffer]; once full the oldest events are dropped (analytics is
 *    never allowed to grow without limit). A drop is silent — losing telemetry must never affect the IDE.
 *  - **Batched.** Events flush when the buffer reaches [batchSize] or every [flushIntervalMs]; a failed send
 *    is retried on the next tick (the batch is returned to the front of the buffer).
 *  - **Spaced.** With [minSendGapMs] set, a partial batch is sent at most that often, counted from the last send
 *    (or from construction, so a short session's events ride along with a later one). A full batch goes at
 *    once. Every request is a metered line on the backend's plan, and the queue is on disk, so waiting loses
 *    nothing. After a failed send the gap doubles per failure, up to [maxBackoffMs], so an outage is not met
 *    with a retry every tick from every device.
 *
 * Network I/O happens off the monitor lock, so [track] from the UI/engine threads never blocks on the wire.
 */
class DefaultAnalyticsService(
    private val installId: String,
    private val sessionId: String,
    private val device: DeviceInfo,
    private val sink: AnalyticsSink,
    initialConsent: Boolean,
    private val queueFile: Path? = null,
    private val batchSize: Int = 20,
    private val maxBuffer: Int = 500,
    private val flushIntervalMs: Long = 30_000,
    private val minSendGapMs: Long = 0,
    private val maxBackoffMs: Long = 60 * 60_000,
    private val clock: () -> Long = System::currentTimeMillis,
) : AnalyticsService {

    private val lock = Any()
    private val buffer = ArrayDeque<AnalyticsEvent>()

    /** When the last send was attempted, successful or not. Starts at construction: see the class doc. */
    @Volatile
    private var lastAttemptAt: Long = clock()

    @Volatile
    private var consecutiveFailures = 0

    /** How long after [lastAttemptAt] the next send may go: the configured gap, widened after failures. */
    private fun currentGapMs(): Long {
        // Without spacing configured, sending stays immediate and a failure is simply retried on the next tick.
        if (consecutiveFailures == 0 || minSendGapMs <= 0L) return minSendGapMs
        val base = maxOf(minSendGapMs, flushIntervalMs, 1L)
        val shift = (consecutiveFailures - 1).coerceAtMost(20)
        return minOf(maxBackoffMs, base shl shift)
    }

    @Volatile
    private var enabledFlag: Boolean = initialConsent

    @Volatile
    private var closed = false

    private val wakeMonitor = Object()

    private val worker = Thread({ runLoop() }, "analytics-flush").apply { isDaemon = true }

    /** Set while a rewrite of [queueFile] is queued and has not yet read the buffer. */
    private val persistQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    private val persistThread = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "analytics-queue").apply { isDaemon = true }
    }

    init {
        // Restore anything that didn't ship last run (best-effort; a corrupt buffer is dropped, not fatal).
        queueFile?.let { f ->
            runCatching {
                if (Files.exists(f)) {
                    Files.readAllLines(f).forEach { line -> EventQueueCodec.decode(line)?.let { buffer.addLast(it) } }
                }
            }
        }
        // Consent was revoked, and the process may have ended before that rewrite landed: what is still on disk
        // is not to be sent, now or after consent is given again.
        if (!initialConsent && buffer.isNotEmpty()) synchronized(lock) { buffer.clear(); persistLocked() }
        worker.start()
    }

    override var enabled: Boolean
        get() = enabledFlag
        set(value) {
            synchronized(lock) {
                enabledFlag = value
                if (!value) { buffer.clear(); persistLocked() } // revoke → drop everything pending
            }
        }

    override fun track(event: AnalyticsEvent) {
        if (!enabledFlag) return
        val shouldFlushNow = synchronized(lock) {
            buffer.addLast(event)
            while (buffer.size > maxBuffer) buffer.removeFirst() // drop oldest beyond the cap
            persistLocked()
            buffer.size >= batchSize
        }
        if (shouldFlushNow) wake()
    }

    override fun flush() {
        if (!enabledFlag || closed) return
        while (!closed) {
            val batch = synchronized(lock) {
                if (buffer.isEmpty()) return
                val due = clock() - lastAttemptAt >= currentGapMs()
                // A full batch skips the gap, but never the backoff after a failure.
                val full = buffer.size >= batchSize && consecutiveFailures == 0
                if (!due && !full) return
                val n = minOf(buffer.size, batchSize)
                val take = ArrayList<AnalyticsEvent>(n)
                repeat(n) { take.add(buffer.removeFirst()) }
                persistLocked()
                take
            }
            val ok = runCatching { sink.send(EventBatch(installId, sessionId, device, batch)) }.getOrDefault(false)
            lastAttemptAt = clock()
            consecutiveFailures = if (ok) 0 else consecutiveFailures + 1
            if (!ok) {
                // Couldn't ship: return the batch to the front (preserving order) and stop until the next tick.
                synchronized(lock) {
                    for (i in batch.indices.reversed()) buffer.addFirst(batch[i])
                    while (buffer.size > maxBuffer) buffer.removeLast()
                    persistLocked()
                }
                return
            }
        }
    }

    override fun close() {
        closed = true
        wake()
        runCatching { worker.join(2_000) }
        // The last change to the buffer reaches the disk before the service is let go.
        runCatching { persistThread.submit { writeQueue() }.get(2, java.util.concurrent.TimeUnit.SECONDS) }
        persistThread.shutdown()
    }

    /** Wait until every change made so far is on disk. For tests. */
    internal fun awaitPersisted() {
        persistThread.submit {}.get()
    }

    private fun wake() = synchronized(wakeMonitor) { wakeMonitor.notifyAll() }

    private fun runLoop() {
        while (!closed) {
            synchronized(wakeMonitor) { runCatching { wakeMonitor.wait(flushIntervalMs) } }
            if (closed) break
            runCatching { flush() }
        }
    }

    /** Queue a rewrite of the queue file from the buffer (see the class doc). Caller holds [lock]. */
    private fun persistLocked() {
        if (queueFile == null || !persistQueued.compareAndSet(false, true)) return
        try {
            persistThread.execute { writeQueue() }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            persistQueued.set(false) // closed: close() wrote the last state
        }
    }

    /** Rewrite the queue file from the current buffer, atomically via a temp + move. On [persistThread]. */
    private fun writeQueue() {
        val f = queueFile ?: return
        persistQueued.set(false) // a change after this point queues another rewrite
        val events = synchronized(lock) { buffer.toList() }
        runCatching {
            Files.createDirectories(f.parent)
            val tmp = f.resolveSibling(f.fileName.toString() + ".tmp")
            Files.write(tmp, events.map { EventQueueCodec.encode(it) })
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
