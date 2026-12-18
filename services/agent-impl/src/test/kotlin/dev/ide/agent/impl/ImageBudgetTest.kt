package dev.ide.agent.impl

import dev.ide.agent.AgentEventSink
import dev.ide.agent.AllowAllGate
import dev.ide.agent.ContentPart
import dev.ide.agent.LlmClient
import dev.ide.agent.LlmMessage
import dev.ide.agent.LlmRequest
import dev.ide.agent.LlmStreamEvent
import dev.ide.agent.SimpleToolRegistry
import dev.ide.agent.StopReason
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImageBudgetTest {
    private fun image(bytes: Int) = ContentPart.Image("image/png", "A".repeat(bytes))

    /** Three `view` calls on pictures of [bytes] base64 each, as the loop stores them. */
    private fun viewedThree(bytes: Int): List<LlmMessage> = (1..3).flatMap { i ->
        listOf(
            LlmMessage.assistant(listOf(ContentPart.ToolUse("v$i", "view", """{"path":"p$i.png"}"""))),
            LlmMessage.toolResult("v$i", "Image p$i.png.", images = listOf(image(bytes))),
        )
    }

    private fun imagesSent(messages: List<LlmMessage>): Int = messages.sumOf { m ->
        m.content.sumOf { part ->
            when (part) {
                is ContentPart.Image -> 1
                is ContentPart.ToolResultPart -> part.images.size
                else -> 0
            }
        }
    }

    @Test
    fun theOldestImagesAreDroppedOnceTheyPassTheByteBudget() {
        val history = listOf(LlmMessage.user("make it festive")) + viewedThree(4_000)
        val sent = HistoryCompactor(maxImageBytes = 9_000).compact(history)

        assertEquals(1, imagesSent(sent), "the oldest pictures go until the rest fit in half the budget")
        val first = sent[2].content.single() as ContentPart.ToolResultPart
        assertTrue(first.images.isEmpty())
        assertTrue("call the tool again" in first.content)
    }

    @Test
    fun theNextPictureAfterATrimKeepsThePrefixAsItWas() {
        val compactor = HistoryCompactor(maxImageBytes = 9_000)
        val history = listOf(LlmMessage.user("make it festive")) + viewedThree(4_000)
        val before = compactor.compact(history)
        val more = history + LlmMessage.assistant(listOf(ContentPart.ToolUse("v4", "view", "{}"))) +
            LlmMessage.toolResult("v4", "Image p4.png.", images = listOf(image(4_000)))
        val after = compactor.compact(more)

        assertEquals(before, after.take(before.size), "nothing already sent is rewritten")
        assertEquals(2, imagesSent(after))
    }

    @Test
    fun theNewestImageIsKeptWhateverItsSize() {
        val history = listOf(LlmMessage.user("look")) + viewedThree(10_000)
        val sent = HistoryCompactor(maxImageBytes = 1_000).compact(history)

        assertEquals(1, imagesSent(sent))
        assertEquals(1, (sent.last().content.single() as ContentPart.ToolResultPart).images.size)
    }

    @Test
    fun imagesUnderTheBudgetAreLeftAlone() {
        val history = listOf(LlmMessage.user("look")) + viewedThree(1_000)
        assertEquals(history, HistoryCompactor(maxImageBytes = 9_000).compact(history))
    }

    @Test
    fun aSummaryRequestCarriesNoImages() {
        val requests = mutableListOf<LlmRequest>()
        val client = LlmClient { request ->
            requests += request
            listOf(LlmStreamEvent.TextDelta("SUMMARY: festive theme half done."), LlmStreamEvent.Completed(StopReason.END_TURN)).asFlow()
        }
        val loop = AgentLoop(client, "m", SimpleToolRegistry(builtinTools(FakeWorkspace())), AllowAllGate, { "system" })
        val history = listOf(LlmMessage.user("make it festive", listOf(image(500)))) + viewedThree(5_000) +
            LlmMessage.assistant(listOf(ContentPart.Text("Seen them all.")))
        loop.restore(history, dropThinking = false)

        val compacted = runBlocking { loop.compactConversation(AgentEventSink { }) }

        assertTrue(compacted)
        assertEquals(1, requests.size)
        assertEquals(0, imagesSent(requests.single().messages))
        val words = requests.single().messages.flatMap { m ->
            m.content.mapNotNull { (it as? ContentPart.ToolResultPart)?.content ?: (it as? ContentPart.Text)?.text }
        }
        assertTrue(words.any { it.startsWith("Image p1.png.") }, "the tool results' text is still there")
    }
}
