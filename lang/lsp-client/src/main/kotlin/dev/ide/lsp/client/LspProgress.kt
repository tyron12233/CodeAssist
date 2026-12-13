package dev.ide.lsp.client

import dev.ide.platform.notify.ProgressHandle
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * One session's `$/progress` work-done reports, turned into progress rows the user can see.
 *
 * A row appears only once a piece of work has run for [showAfterMs]: servers wrap routine requests in
 * begin/end pairs that finish in a few milliseconds, and showing those would flash a row per keystroke. Work
 * that ends sooner is never shown. Every row is finished when its `end` arrives, when the same token begins
 * again, or by [finishAll] when the session ends, since a server that crashes mid-index never sends `end`
 * and an unfinished [ProgressHandle] stays on screen forever.
 *
 * [start] opens a row (null when nobody is showing any) and is called with no lock held.
 */
internal class LspProgress(
    private val start: (title: String) -> ProgressHandle?,
    private val showAfterMs: Long = SHOW_AFTER_MS,
    private val scheduler: ScheduledExecutorService = SCHEDULER,
) {
    private class Work(val title: String) {
        @Volatile var detail: String? = null
        @Volatile var fraction: Float? = null
        var handle: ProgressHandle? = null
        var timer: ScheduledFuture<*>? = null
        var ended = false
    }

    private val works = HashMap<String, Work>() // guarded by this

    /** Set by [finishAll]: the session is over, and a report still queued behind it must not open a new row. */
    private var closed = false // guarded by this

    /** A `$/progress` notification's params. Anything that is not a work-done report is ignored. */
    fun onProgress(params: JsonObject) {
        val token = tokenKey(params["token"]) ?: return
        val value = params["value"] as? JsonObject ?: return
        val message = value.str("message")
        val fraction = value.int("percentage")?.let { it.coerceIn(0, 100) / 100f }
        when (value.str("kind")) {
            "begin" -> {
                val work = Work(value.str("title")?.takeIf { it.isNotBlank() } ?: "Working")
                work.detail = message
                work.fraction = fraction
                val replaced = synchronized(this) {
                    if (closed) return
                    val old = works.put(token, work)
                    work.timer = scheduler.schedule({ show(token, work) }, showAfterMs, TimeUnit.MILLISECONDS)
                    old
                }
                replaced?.let(::end)
            }
            "report" -> {
                val work = synchronized(this) { works[token] } ?: return
                if (message != null) work.detail = message
                if (fraction != null) work.fraction = fraction
                synchronized(this) { work.handle }?.let { push(it, work) }
            }
            "end" -> synchronized(this) { works.remove(token) }?.let(::end)
        }
    }

    /** How many pieces of work are running, shown or not. */
    val running: Int get() = synchronized(this) { works.size }

    /** End every row: the session is gone and no `end` will come. Later reports are ignored. */
    fun finishAll() {
        val all = synchronized(this) { closed = true; works.values.toList().also { works.clear() } }
        all.forEach(::end)
    }

    private fun show(token: String, work: Work) {
        synchronized(this) { if (works[token] !== work || work.ended) return }
        val handle = runCatching { start(work.title) }.getOrNull() ?: return
        val keep = synchronized(this) {
            if (work.ended) false else { work.handle = handle; true }
        }
        if (keep) push(handle, work) else runCatching { handle.finish() }
    }

    private fun push(handle: ProgressHandle, work: Work) {
        runCatching {
            handle.detail = work.detail
            handle.fraction = work.fraction
        }
    }

    private fun end(work: Work) {
        val handle = synchronized(this) {
            work.ended = true
            work.timer?.cancel(false)
            work.handle
        }
        handle?.let { runCatching { it.finish() } }
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()

    companion object {
        /** Work that ends sooner than this is never shown. */
        const val SHOW_AFTER_MS = 500L

        private val SCHEDULER: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "lsp-progress").apply { isDaemon = true }
        }

        /** A token is a string or an integer; both spellings of the same value are the same token. */
        internal fun tokenKey(token: JsonElement?): String? = (token as? JsonPrimitive)?.content
    }
}
