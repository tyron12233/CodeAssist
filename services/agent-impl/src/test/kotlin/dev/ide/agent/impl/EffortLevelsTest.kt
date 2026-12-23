package dev.ide.agent.impl

import dev.ide.agent.LlmEffort
import dev.ide.agent.LlmMessage
import dev.ide.agent.LlmProvider
import dev.ide.agent.LlmRequest
import dev.ide.agent.ProviderConfig
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EffortLevelsTest {
    private fun body(provider: (LlmTransport) -> LlmProvider, model: String, effort: String?, thinking: Boolean = true, budget: Int? = null): String {
        val transport = CapturingTransport(payloads = emptyList())
        runBlocking {
            provider(transport).client(ProviderConfig("k"))
                .chat(LlmRequest(model, null, listOf(LlmMessage.user("hi")), effort = effort, thinking = thinking, thinkingBudget = budget)).toList()
        }
        return transport.lastBody!!
    }

    @Test
    fun fitsToTheNearestLevelBelowThenTheLowest() {
        val levels = listOf("low", "medium", "high")
        assertEquals("medium", EffortLevels.fit("medium", levels))
        assertEquals("high", EffortLevels.fit("max", levels))
        assertEquals("low", EffortLevels.fit("none", levels))
        assertEquals(null, EffortLevels.fit("high", emptyList()))
        assertEquals("max", EffortLevels.fit("max", null))
        assertEquals(null, EffortLevels.fit(null, levels))
    }

    @Test
    fun claudeModelsWithoutEffortAreSentNone() {
        val haiku = body(::anthropic, "claude-haiku-4-5-20251001", "high")
        assertFalse("output_config" in haiku, haiku)
        assertFalse("adaptive" in haiku, haiku)
        assertTrue(""""effort":"high"""" in body(::anthropic, "claude-opus-4-6", "xhigh"))
        assertTrue(""""effort":"xhigh"""" in body(::anthropic, "claude-opus-5-6", "xhigh"))
        assertTrue(""""effort":"low"""" in body(::anthropic, "claude-haiku-5-5", "none"))
    }

    @Test
    fun gptModelsWithoutNoneGetTheirLowestLevel() {
        assertTrue(""""effort":"low"""" in body(::openAi, "gpt-6.2-sol", "none"))
        assertTrue(""""effort":"none"""" in body(::openAi, "gpt-6-luna", "none"))
        assertTrue(""""effort":"max"""" in body(::openAi, "gpt-6.3-astra", "max"))
        assertTrue(""""effort":"xhigh"""" in body(::openAi, "gpt-5.4", "max"))
    }

    @Test
    fun geminiWithoutMinimalIsNeverSentIt() {
        // A request with thinking off (a /compact) asks for the least the model has.
        assertTrue(""""thinkingLevel":"low"""" in body(::GeminiProvider, "gemini-3.8-flash", null, thinking = false))
        assertTrue(""""thinkingLevel":"minimal"""" in body(::GeminiProvider, "gemini-3.6-flash", "none"))
        assertTrue(""""thinkingLevel":"xhigh"""" in body(::GeminiProvider, "gemini-helium", "max"))
        assertTrue(""""thinkingLevel":"high"""" in body(::GeminiProvider, "gemini-3.1-pro-preview", "max"))
    }

    @Test
    fun theChosenLevelBeatsASavedTokenBudget() {
        assertTrue(""""thinkingBudget":2048""" in body(::GeminiProvider, "gemini-2.5-flash", LlmEffort.LOW, budget = 9000))
        assertTrue(""""thinkingBudget":9000""" in body(::GeminiProvider, "gemini-2.5-flash", null, budget = 9000))
    }

    @Test
    fun theAnthropicModelListSaysWhatEachModelTakes() {
        val json = """{"id":"claude-next","capabilities":{"effort":{"supported":true,"low":{"supported":true},"max":{"supported":true},"xhigh":{"supported":false}}}}"""
        assertEquals(listOf("low", "max"), AnthropicModels.listedEffort(AgentJson.parseToJsonElement(json).asObj()!!))
        val off = """{"id":"x","capabilities":{"effort":{"supported":false}}}"""
        assertEquals(emptyList(), AnthropicModels.listedEffort(AgentJson.parseToJsonElement(off).asObj()!!))
    }

    @Test
    fun openRouterKnowsVendorModelsBeforeItsListIsRead() {
        val p = OpenRouterProvider(CapturingTransport())
        assertEquals(EffortLevels.LOW_TO_MAX, p.effortLevels("anthropic/claude-opus-5.6"))
        assertEquals(emptyList(), p.effortLevels("anthropic/claude-haiku-4.5"))
        assertEquals(EffortLevels.LOW_TO_HIGH, p.effortLevels("google/gemini-3.8-flash"))
        assertEquals(null, p.effortLevels("mistralai/mistral-5-flash"))
    }

    private fun anthropic(t: LlmTransport) = AnthropicProvider(t)
    private fun openAi(t: LlmTransport) = OpenAiProvider(t)
}
