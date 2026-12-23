package dev.ide.agent.impl

import dev.ide.agent.AgentEvent
import dev.ide.agent.AgentEventSink
import dev.ide.agent.AllowAllGate
import dev.ide.agent.ContentPart
import dev.ide.agent.LlmClient
import dev.ide.agent.LlmMessage
import dev.ide.agent.LlmRequest
import dev.ide.agent.LlmStreamEvent
import dev.ide.agent.ProviderConfig
import dev.ide.agent.SimpleToolRegistry
import dev.ide.agent.StopReason
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelFallbackTest {
    private val a = ModelRoute("anthropic", "claude-opus-5-6")
    private val b = ModelRoute("openrouter", "vendor/model:free")

    @Test
    fun theFirstChoiceComesBackOnceItsTimeIsUp() {
        var now = 0L
        val fallback = ModelFallback { now }
        assertEquals(a, fallback.firstReady(listOf(a, b)))
        fallback.bench(a, LlmErrorKind.RATE_LIMIT)
        assertEquals(b, fallback.firstReady(listOf(a, b)))
        fallback.bench(b, LlmErrorKind.QUOTA)
        assertEquals(null, fallback.firstReady(listOf(a, b)))
        now = ModelFallback.SHORT_MS
        assertEquals(a, fallback.firstReady(listOf(a, b)))
        assertEquals(null, fallback.firstReady(listOf(b)))
        fallback.clear()
        assertEquals(b, fallback.firstReady(listOf(b)))
    }

    @Test
    fun onlyFailuresAnotherModelGetsPastCount() {
        val eligible = LlmErrorKind.entries.filter { ModelFallback.eligible(it) }.toSet()
        assertEquals(
            setOf(
                LlmErrorKind.RATE_LIMIT, LlmErrorKind.OVERLOADED, LlmErrorKind.SERVER, LlmErrorKind.QUOTA,
                LlmErrorKind.DAILY_LIMIT, LlmErrorKind.MODEL_NOT_ON_PLAN, LlmErrorKind.AUTH, LlmErrorKind.NOT_FOUND,
            ),
            eligible,
        )
        assertFalse(ModelFallback.eligible(null))
    }

    @Test
    fun theListSurvivesSaving() {
        assertEquals(listOf(a, b), ModelFallback.decode(ModelFallback.encode(listOf(a, b, a))))
        assertEquals(emptyList(), ModelFallback.decode("junk\n\n"))
    }

    private val history = listOf(
        LlmMessage.user("hi"),
        LlmMessage.assistant(listOf(ContentPart.Thinking("t", "s"), ContentPart.ToolUse("read_file", "read_file", "{}", "sig"), ContentPart.ToolUse("read_file#1", "read_file", "{}"))),
        LlmMessage.toolResult("read_file", "one"),
        LlmMessage.toolResult("read_file#1", "two"),
        LlmMessage.assistant(listOf(ContentPart.ToolUse("read_file", "read_file", "{}", "sig2"))),
        LlmMessage.toolResult("read_file", "three"),
    )

    @Test
    fun aConversationIsMadeFitForAnotherModel() {
        val moved = forAnotherModel(history)
        val calls = moved.flatMap { it.content }.filterIsInstance<ContentPart.ToolUse>()
        val results = moved.flatMap { it.content }.filterIsInstance<ContentPart.ToolResultPart>()
        assertEquals(listOf("call_1", "call_2", "call_3"), calls.map { it.id })
        assertEquals(calls.map { it.id }, results.map { it.toolCallId })
        assertEquals(listOf("one", "two", "three"), results.map { it.content })
        assertTrue(calls.all { it.signature == null })
        assertTrue(moved.flatMap { it.content }.none { it is ContentPart.Thinking })
    }

    @Test
    fun geminiTakesOverAnotherModelsToolCalls() {
        fun body(model: String): String {
            val t = CapturingTransport()
            runBlocking { GeminiProvider(t).client(ProviderConfig("k")).chat(LlmRequest(model, null, forAnotherModel(history))).toList() }
            return t.lastBody!!
        }
        val body = body("gemini-3.8-flash")
        // Once per turn, on its first call.
        assertEquals(2, Regex("skip_thought_signature_validator").findAll(body).count())
        assertTrue(""""functionResponse":{"name":"read_file"""" in body, body)
        assertFalse("skip_thought_signature_validator" in body("gemini-2.5-flash"))
    }

    private fun limited(waitMs: Long) = LlmStreamEvent.Failed(
        "limited", LlmHttpException("limited", 429, waitMs, true, kind = LlmErrorKind.RATE_LIMIT),
    )

    private fun run(waitMs: Long, ready: Boolean): Pair<Int, List<AgentEvent>> {
        var calls = 0
        val client = LlmClient {
            flow {
                if (calls++ == 0) emit(limited(waitMs)) else {
                    emit(LlmStreamEvent.TextDelta("ok")); emit(LlmStreamEvent.Completed(StopReason.END_TURN))
                }
            }
        }
        val events = ArrayList<AgentEvent>()
        val loop = AgentLoop(client, "m", SimpleToolRegistry(emptyList()), AllowAllGate, { "" }, fallbackReady = { ready })
        runBlocking { loop.send("hi", AgentEventSink { events += it }) }
        return calls to events
    }

    @Test
    fun aLongWaitIsReportedAtOnceWhenAnotherModelIsReady() {
        val (calls, events) = run(30_000, ready = true)
        assertEquals(1, calls)
        assertEquals(LlmErrorKind.RATE_LIMIT.name, (events.last() as AgentEvent.Error).kind)
        assertTrue(events.none { it is AgentEvent.Waiting })
    }

    @Test
    fun aShortWaitIsStillSatThrough() {
        val (calls, events) = run(1_000, ready = true)
        assertEquals(2, calls)
        assertTrue(events.last() is AgentEvent.TurnCompleted)
    }
}
