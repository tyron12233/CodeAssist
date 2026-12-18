package dev.ide.agent.impl

import dev.ide.agent.ContentPart
import dev.ide.agent.LlmMessage
import dev.ide.agent.LlmRole

/**
 * Trims the conversation the agent loop re-sends to the model each iteration. An agentic turn re-sends the
 * whole growing history on every step, and tool results (file reads, searches, diagnostics) are by far the
 * largest and most repeated payload.
 *
 * Trimming fights prompt caching, and caching usually wins. A cached prefix is re-billed at a fraction of the
 * input rate, so re-sending a stale tool result verbatim is nearly free — whereas *rewriting* it changes the
 * prompt bytes at a position the whole rest of the conversation sits behind, and every turn after it falls out
 * of cache at full price. Eliding a little more on every step would therefore invalidate the cache on every
 * step, spending far more than it saves.
 *
 * So compaction runs on hysteresis instead of continuously, and its decisions are permanent:
 * - Nothing is elided until the transcript crosses [triggerChars]; below that the re-sent prefix is
 *   byte-identical from one step to the next and the provider serves it from cache.
 * - When it does trigger, it elides the oldest stale tool results in one pass until the transcript is back
 *   under [targetChars], so the next trigger is many steps away rather than one.
 * - An elided result stays elided ([elidedCallIds]) even once it is no longer the oldest, so the prefix only
 *   ever changes at a trigger and never drifts back.
 *
 * The [keepRecentToolMessages] most recent tool results — the model's active working set — are never elided,
 * and user and assistant text is never touched. Compaction produces a fresh message list per call; the loop's
 * stored history is left intact so a retry re-derives the same view.
 */
class HistoryCompactor(
    /** A stale tool result longer than this many characters is truncated; shorter ones are left alone. */
    private val maxToolResultChars: Int = 4_000,
    /** How many of the most-recent tool-result messages to keep verbatim. */
    private val keepRecentToolMessages: Int = 4,
    /** Transcript size (characters) that triggers a compaction pass. */
    private val triggerChars: Int = 120_000,
    /** A triggered pass elides stale results until the transcript is back under this. */
    private val targetChars: Int = 60_000,
    /**
     * Base64 the images in the transcript may take before the oldest tool results that carry one are elided. An
     * image is priced by the model at about the same however large its file is, so [size] counts it flat, but the
     * request still has to carry every byte, and a proxy caps how many it takes. The newest tool result keeps its
     * images whatever their size.
     */
    private val maxImageBytes: Int = Int.MAX_VALUE,
) {
    /** Tool calls whose result has been elided. The decision is permanent, so the prefix never drifts back. */
    private val elidedCallIds = HashSet<String>()

    companion object {
        /**
         * A compactor that never elides, for a provider that trims context itself ([LlmProvider.managesContext]
         * [dev.ide.agent.LlmProvider.managesContext]). Two trimmers rewriting the same prompt prefix would each
         * invalidate what the other had just cached.
         */
        fun serverManaged(): HistoryCompactor = HistoryCompactor(triggerChars = Int.MAX_VALUE)

        /** What an image costs in the size budget: roughly its token price (~1.5K tokens) in characters. */
        const val IMAGE_CHARS = 6_000
    }

    /** Forgets past elisions. Call when the conversation itself is reset. */
    fun reset() {
        elidedCallIds.clear()
    }

    fun compact(history: List<LlmMessage>): List<LlmMessage> {
        if (size(history) > triggerChars) elideUntilUnderTarget(history)
        if (imageBytes(history) > maxImageBytes) elideImagesUntilUnderBudget(history)
        if (elidedCallIds.isEmpty()) return history.toList()
        return history.map { m -> if (m.role == LlmRole.TOOL) elide(m) else m }
    }

    /**
     * Marks the oldest stale, oversized tool results as elided until the projected transcript size is back
     * under [targetChars] (or there is nothing left that is worth eliding).
     */
    private fun elideUntilUnderTarget(history: List<LlmMessage>) {
        val toolIndices = history.indices.filter { history[it].role == LlmRole.TOOL }
        if (toolIndices.size <= keepRecentToolMessages) return
        val stale = toolIndices.subList(0, toolIndices.size - keepRecentToolMessages)
        var projected = size(history)
        for (index in stale) {
            if (projected <= targetChars) return
            for (part in history[index].content) {
                if (part !is ContentPart.ToolResultPart) continue
                if (part.toolCallId in elidedCallIds) continue
                if (part.content.length <= maxToolResultChars && part.images.isEmpty()) continue
                elidedCallIds += part.toolCallId
                projected -= (part.content.length - maxToolResultChars).coerceAtLeast(0) + part.images.size * IMAGE_CHARS
            }
        }
    }

    /**
     * Marks the oldest tool results that carry images as elided until the images left fit in half of
     * [maxImageBytes], or only the newest tool result's are left. Half, for the same reason text trims to
     * [targetChars]: the next few pictures then fit without rewriting the cached prefix again.
     */
    private fun elideImagesUntilUnderBudget(history: List<LlmMessage>) {
        val toolIndices = history.indices.filter { history[it].role == LlmRole.TOOL }
        var bytes = imageBytes(history)
        for (index in toolIndices.dropLast(1)) {
            if (bytes <= maxImageBytes / 2) return
            for (part in history[index].content) {
                if (part !is ContentPart.ToolResultPart || part.images.isEmpty()) continue
                if (part.toolCallId in elidedCallIds) continue
                elidedCallIds += part.toolCallId
                bytes -= part.images.sumOf { it.data.length }
            }
        }
    }

    /** The base64 of every image the transcript would send, leaving out those in elided tool results. */
    private fun imageBytes(history: List<LlmMessage>): Long = history.sumOf { m ->
        m.content.sumOf { part ->
            when (part) {
                is ContentPart.Image -> part.data.length.toLong()
                is ContentPart.ToolResultPart ->
                    if (part.toolCallId in elidedCallIds) 0L else part.images.sumOf { it.data.length.toLong() }
                else -> 0L
            }
        }
    }

    /** The transcript's size as this compactor counts it: characters, an image as [IMAGE_CHARS]. */
    fun size(history: List<LlmMessage>): Int = history.sumOf { m ->
        m.content.sumOf { part ->
            when (part) {
                is ContentPart.Text -> part.text.length
                is ContentPart.Thinking -> part.text.length
                is ContentPart.ToolUse -> part.arguments.length + part.name.length
                is ContentPart.ToolResultPart ->
                    if (part.toolCallId in elidedCallIds) minOf(part.content.length, maxToolResultChars)
                    else part.content.length + part.images.size * IMAGE_CHARS
                is ContentPart.Image -> IMAGE_CHARS
            }
        }
    }

    private fun elide(message: LlmMessage): LlmMessage {
        val content = message.content.map { part ->
            if (part !is ContentPart.ToolResultPart || part.toolCallId !in elidedCallIds) return@map part
            var text = if (part.content.length > maxToolResultChars) truncate(part.content) else part.content
            if (part.images.isNotEmpty()) {
                text += "\n… [${part.images.size} image(s) elided to save context; call the tool again to see them.]"
            }
            part.copy(content = text, images = emptyList())
        }
        return message.copy(content = content)
    }

    private fun truncate(text: String): String {
        val head = text.take(maxToolResultChars)
        val elided = text.length - head.length
        return "$head\n… [$elided characters elided to save context; call the tool again if you need the full result.]"
    }
}
