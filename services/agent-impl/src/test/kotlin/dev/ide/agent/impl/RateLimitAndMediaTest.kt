package dev.ide.agent.impl

import dev.ide.agent.AgentEvent
import dev.ide.agent.AgentEventSink
import dev.ide.agent.AllowAllGate
import dev.ide.agent.ContentPart
import dev.ide.agent.LlmClient
import dev.ide.agent.LlmMessage
import dev.ide.agent.LlmModelInfo
import dev.ide.agent.LlmRequest
import dev.ide.agent.LlmStreamEvent
import dev.ide.agent.ProviderConfig
import dev.ide.agent.SimpleToolRegistry
import dev.ide.agent.StopReason
import dev.ide.agent.ToolSpec
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RateLimitAndMediaTest {
    private fun geminiQuotaBody(quotaId: String, value: String?, model: String = "gemini-2.5-pro"): String {
        val quotaValue = value?.let { ""","quotaValue":"$it"""" }.orEmpty()
        return """
            {"error":{"code":429,"status":"RESOURCE_EXHAUSTED",
             "message":"You exceeded your current quota, please check your plan and billing details. * Quota exceeded for metric: generativelanguage.googleapis.com/generate_content_free_tier_requests, limit: ${value ?: "10"}, model: $model\nPlease retry in 39s.",
             "details":[
               {"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[
                 {"quotaMetric":"generativelanguage.googleapis.com/generate_content_free_tier_requests",
                  "quotaId":"$quotaId","quotaDimensions":{"location":"global","model":"$model"}$quotaValue}]},
               {"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"39s"}]}}
        """.trimIndent()
    }

    @Test
    fun aModelWithNoFreeQuotaIsNotMistakenForARateLimit() {
        val parsed = LlmErrors.parseHttp(429, geminiQuotaBody("GenerateRequestsPerDayPerProjectPerModel-FreeTier", "0"), null)
        assertEquals(LlmErrorKind.MODEL_NOT_ON_PLAN, parsed.kind)
        assertFalse(parsed.retryable)
        assertTrue(parsed.message.contains("'gemini-2.5-pro' has no quota"), parsed.message)
    }

    @Test
    fun aSpentDailyAllowanceIsReportedAsDaily() {
        val parsed = LlmErrors.parseHttp(429, geminiQuotaBody("GenerateRequestsPerDayPerProjectPerModel-FreeTier", "20", "gemini-3.8-flash"), null)
        assertEquals(LlmErrorKind.DAILY_LIMIT, parsed.kind)
        assertFalse(parsed.retryable)
        assertTrue(parsed.message.contains("20 per day"), parsed.message)
    }

    @Test
    fun aPerMinuteLimitStaysRetryableAndCarriesItsCeiling() {
        val parsed = LlmErrors.parseHttp(429, geminiQuotaBody("GenerateRequestsPerMinutePerProjectPerModel-FreeTier", "10", "gemini-3.8-flash"), null)
        assertEquals(LlmErrorKind.RATE_LIMIT, parsed.kind)
        assertTrue(parsed.retryable)
        assertEquals(39_000L, parsed.retryAfterMs)
        assertEquals(10L, parsed.quota?.limit)
        assertEquals(QuotaInfo.Window.MINUTE, parsed.quota?.window)
    }

    @Test
    fun newestFlashPrefersTheLatestStableGeneralModel() {
        val ids = listOf(
            "models/gemini-2.5-flash", "models/gemini-2.5-pro", "models/gemini-3.5-flash-lite",
            "models/gemini-3.8-flash-preview", "models/gemini-3.8-flash", "models/gemini-3.8-flash-image",
            "models/gemini-3.7-flash", "models/gemini-3.1-pro-preview",
        )
        assertEquals("gemini-3.8-flash", GeminiModels.newestFlash(ids))
        assertEquals("gemini-3.9-flash-preview", GeminiModels.newestFlash(ids + "gemini-3.9-flash-preview"))
        assertNull(GeminiModels.newestFlash(listOf("gemini-2.5-pro")))
        assertEquals(
            "gemini-3.8-flash",
            GeminiProvider(CapturingTransport()).preferredModel(ids.map { LlmModelInfo(it.removePrefix("models/"), it) }),
        )
    }

    @Test
    fun openAiDefaultsToTheNewestSolTheAccountLists() {
        val ids = listOf(
            "gpt-4o", "gpt-5.6-sol", "gpt-6-luna", "gpt-6.1-terra", "gpt-6.2-sol", "gpt-6.2-sol-2026-09-01",
            "gpt-6.3-astra", "gpt-6.10-sol-preview",
        )
        assertEquals("gpt-6.2-sol", OpenAiProvider.newestSol(ids))
        // Versions compare as numbers, and a whole generation outranks a point release.
        assertEquals("gpt-6.10-sol", OpenAiProvider.newestSol(ids + "gpt-6.10-sol"))
        assertEquals("gpt-7-sol", OpenAiProvider.newestSol(ids + "gpt-6.10-sol" + "gpt-7-sol"))
        // A gateway's list (Ollama, LocalAI) has no Sol: the static default stays.
        assertNull(OpenAiProvider.newestSol(listOf("llama3.3", "qwen3-coder")))
        val provider = OpenAiProvider(CapturingTransport())
        assertEquals("gpt-6.2-sol", provider.preferredModel(ids.map { LlmModelInfo(it, it) }))
        // The built-in list holds the default, and nothing OpenAI has retired or scheduled for it.
        assertTrue(provider.models.any { it.id == provider.defaultModel })
        assertTrue(provider.models.none { it.id.startsWith("gpt-5") || it.id.startsWith("gpt-4") })
    }

    private fun geminiBody(request: LlmRequest): String {
        val transport = CapturingTransport()
        runBlocking { GeminiProvider(transport).client(ProviderConfig("k")).chat(request).toList() }
        return transport.lastBody!!
    }

    private val tool = ToolSpec("read_file", "Read a file", """{"type":"object","properties":{}}""")

    @Test
    fun gemini3TakesAThinkingLevelAndNeverABudget() {
        val body = geminiBody(
            LlmRequest("gemini-3.8-flash", "sys", listOf(LlmMessage.user("hi")), maxTokens = 8192, effort = "medium", thinkingBudget = 4096),
        )
        assertTrue(body.contains("\"thinkingLevel\":\"medium\""), body)
        assertFalse(body.contains("thinkingBudget"), body)
        // The reasoning allowance rides on top of the answer cap, because the cap counts thinking too.
        assertTrue(body.contains("\"maxOutputTokens\":${8192 + 12_288}"), body)
    }

    @Test
    fun gemini25BudgetIsAddedToTheOutputCap() {
        val body = geminiBody(LlmRequest("gemini-2.5-flash", "sys", listOf(LlmMessage.user("hi")), maxTokens = 8192, thinkingBudget = 16_384))
        assertTrue(body.contains("\"thinkingBudget\":16384"), body)
        assertTrue(body.contains("\"maxOutputTokens\":24576"), body)
    }

    @Test
    fun searchGroundingIsDroppedWhereItCannotSitBesideFunctionCalls() {
        val old = geminiBody(LlmRequest("gemini-2.5-flash", "sys", listOf(LlmMessage.user("hi")), tools = listOf(tool), webSearch = true))
        assertFalse(old.contains("google_search"), old)
        assertTrue(old.contains("function_declarations"), old)
        val new = geminiBody(LlmRequest("gemini-3.8-flash", "sys", listOf(LlmMessage.user("hi")), tools = listOf(tool), webSearch = true))
        assertTrue(new.contains("google_search"), new)
        assertTrue(new.contains("function_declarations"), new)
    }

    @Test
    fun pacerWaitsForTheOldestRequestToAgeOutOnceTheCeilingIsReached() {
        var now = 0L
        val pacer = RequestPacer(configuredRpm = 2, clock = { now })
        assertEquals(0, pacer.delayFor(10))
        pacer.record(10)
        now = 10_000
        assertEquals(0, pacer.delayFor(10))
        pacer.record(10)
        now = 20_000
        assertEquals(40_000, pacer.delayFor(10))
        now = 60_000
        assertEquals(0, pacer.delayFor(10))
    }

    @Test
    fun pacerLearnsAnObservedCeilingWhenTheErrorStatesNone() {
        var now = 0L
        val pacer = RequestPacer(clock = { now })
        repeat(5) { pacer.record(100); now += 1_000 }
        assertNull(pacer.rpm)
        pacer.learn(QuotaInfo(QuotaInfo.Window.MINUTE, QuotaInfo.Metric.REQUESTS, limit = null, model = null))
        assertEquals(4, pacer.rpm)
        // A daily quota says nothing about the per-minute rate.
        pacer.learn(QuotaInfo(QuotaInfo.Window.DAY, QuotaInfo.Metric.REQUESTS, limit = 3, model = null))
        assertEquals(4, pacer.rpm)
    }

    @Test
    fun pacerHoldsBackARequestThatWouldBreakTheTokenCeiling() {
        var now = 0L
        val pacer = RequestPacer(configuredTpm = 1_000, clock = { now })
        pacer.record(700)
        now = 5_000
        assertEquals(55_000, pacer.delayFor(400))
        assertEquals(0, pacer.delayFor(300))
    }

    @Test
    fun loopWaitsOutAPerMinuteLimitThenFinishes() {
        val limited = LlmHttpException(
            "Rate limit reached", 429, retryAfterMs = 1_000, retryable = true, kind = LlmErrorKind.RATE_LIMIT,
            quota = QuotaInfo(QuotaInfo.Window.MINUTE, QuotaInfo.Metric.REQUESTS, limit = 5, model = "m"),
        )
        var calls = 0
        val client = LlmClient {
            calls++
            if (calls == 1) flowOf(LlmStreamEvent.Failed(limited.message!!, limited))
            else flowOf(LlmStreamEvent.TextDelta("done"), LlmStreamEvent.Completed(StopReason.END_TURN))
        }
        val pacer = RequestPacer()
        val loop = AgentLoop(client, "m", SimpleToolRegistry(emptyList()), AllowAllGate, { "sys" }, pacer = pacer)
        val events = mutableListOf<AgentEvent>()
        runBlocking { loop.send("hi", AgentEventSink { events += it }) }
        assertEquals(2, calls)
        assertTrue(events.any { it is AgentEvent.Waiting })
        assertTrue(events.none { it is AgentEvent.Error })
        assertTrue(events.last() is AgentEvent.TurnCompleted)
        assertEquals(5, pacer.rpm)
    }

    @Test
    fun loopDoesNotWaitOnADailyLimit() {
        val daily = LlmHttpException("Daily limit reached", 429, retryable = false, kind = LlmErrorKind.DAILY_LIMIT)
        var calls = 0
        val client = LlmClient { calls++; flowOf(LlmStreamEvent.Failed(daily.message!!, daily)) }
        val loop = AgentLoop(client, "m", SimpleToolRegistry(emptyList()), AllowAllGate, { "sys" })
        val events = mutableListOf<AgentEvent>()
        runBlocking { loop.send("hi", AgentEventSink { events += it }) }
        assertEquals(1, calls)
        assertTrue(events.none { it is AgentEvent.Waiting })
        assertTrue(events.last() is AgentEvent.Error)
    }

    private val openRouterCreditBody =
        """{"error":{"message":"This request requires more credits, or fewer max_tokens. You requested up to 8192 tokens, but can only afford 1600. To increase, visit https://openrouter.ai/settings/keys and adjust the key's total limit","code":402}}"""

    @Test
    fun openRouterCreditShortfallIsAQuotaErrorThatNamesTheAffordableCap() {
        val parsed = LlmErrors.parseHttp(402, openRouterCreditBody, null, "https://openrouter.ai/api/v1/chat/completions")
        assertEquals(LlmErrorKind.QUOTA, parsed.kind)
        assertFalse(parsed.retryable)
        assertEquals(1600, parsed.affordableMaxTokens)
        assertTrue(parsed.message.startsWith("Not enough credit left on this API key"), parsed.message)
    }

    @Test
    fun loopRetriesACreditShortfallWithTheAffordableCap() {
        val parsed = LlmErrors.parseHttp(402, openRouterCreditBody, null)
        val short = LlmHttpException(parsed.message, 402, kind = parsed.kind, affordableMaxTokens = parsed.affordableMaxTokens)
        val caps = mutableListOf<Int>()
        val client = LlmClient { request ->
            caps += request.maxTokens
            if (caps.size == 1) flowOf(LlmStreamEvent.Failed(short.message!!, short))
            else flowOf(LlmStreamEvent.TextDelta("done"), LlmStreamEvent.Completed(StopReason.END_TURN))
        }
        val loop = AgentLoop(client, "m", SimpleToolRegistry(emptyList()), AllowAllGate, { "sys" })
        val events = mutableListOf<AgentEvent>()
        runBlocking { loop.send("hi", AgentEventSink { events += it }) }
        assertEquals(listOf(8192, 1520), caps)
        assertTrue(events.none { it is AgentEvent.Error })
        assertTrue(events.last() is AgentEvent.TurnCompleted)
    }

    @Test
    fun loopReportsACreditShortfallTooSmallToRetry() {
        val short = LlmHttpException("Not enough credit", 402, kind = LlmErrorKind.QUOTA, affordableMaxTokens = 300)
        var calls = 0
        val client = LlmClient { calls++; flowOf(LlmStreamEvent.Failed(short.message!!, short)) }
        val loop = AgentLoop(client, "m", SimpleToolRegistry(emptyList()), AllowAllGate, { "sys" })
        val events = mutableListOf<AgentEvent>()
        runBlocking { loop.send("hi", AgentEventSink { events += it }) }
        assertEquals(1, calls)
        assertTrue(events.last() is AgentEvent.Error)
    }

    private val png = ContentPart.Image("image/png", "iVBORw0KGgo=")

    @Test
    fun everyProviderSendsAttachedImages() {
        val request = LlmRequest("model", "sys", listOf(LlmMessage.user("what is this?", listOf(png))))

        val anthropic = CapturingTransport(emptyList())
        runBlocking { AnthropicProvider(anthropic).client(ProviderConfig("k")).chat(request).toList() }
        assertTrue(anthropic.lastBody!!.contains("""{"type":"image","source":{"type":"base64","media_type":"image/png","data":"iVBORw0KGgo="}}"""), anthropic.lastBody)

        val openai = CapturingTransport(emptyList())
        runBlocking { OpenAiProvider(openai).client(ProviderConfig("k")).chat(request).toList() }
        assertTrue(openai.lastBody!!.contains("data:image/png;base64,iVBORw0KGgo="), openai.lastBody)

        val gemini = geminiBody(request.copy(model = "gemini-3.8-flash"))
        assertTrue(gemini.contains("""{"inline_data":{"mime_type":"image/png","data":"iVBORw0KGgo="}}"""), gemini)
    }

    @Test
    fun toolImagesReachEachProvider() {
        val messages = listOf(
            LlmMessage.user("look"),
            LlmMessage.assistant(listOf(ContentPart.ToolUse("c1", "view_image", "{}"))),
            LlmMessage.toolResult("c1", "a screenshot", images = listOf(png)),
        )
        val request = LlmRequest("model", "sys", messages)

        val anthropic = CapturingTransport(emptyList())
        runBlocking { AnthropicProvider(anthropic).client(ProviderConfig("k")).chat(request).toList() }
        assertTrue(anthropic.lastBody!!.contains(""""tool_use_id":"c1","content":[{"type":"text","text":"a screenshot"},{"type":"image""""), anthropic.lastBody)

        // Both OpenAI dialects carry tool results as text, so the images follow them in a user turn.
        val openai = CapturingTransport(emptyList())
        runBlocking { OpenAiProvider(openai).client(ProviderConfig("k")).chat(request).toList() }
        val body = openai.lastBody!!
        val result = body.indexOf("\"type\":\"function_call_output\"")
        assertTrue(result >= 0 && result < body.indexOf("Images returned by the tool calls above"), body)

        val gateway = CapturingTransport(emptyList())
        runBlocking { OpenAiProvider(gateway).client(ProviderConfig("k", baseUrl = "https://gateway.example")).chat(request).toList() }
        val chatBody = gateway.lastBody!!
        val toolMessage = chatBody.indexOf("\"role\":\"tool\"")
        assertTrue(toolMessage >= 0 && toolMessage < chatBody.indexOf("Images returned by the tool calls above"), chatBody)

        val gemini = geminiBody(request.copy(model = "gemini-3.8-flash"))
        assertTrue(gemini.indexOf("functionResponse") < gemini.indexOf("inline_data"), gemini)
    }

    @Test
    fun compactorDropsImagesFromStaleToolResults() {
        val compactor = HistoryCompactor(maxToolResultChars = 10, keepRecentToolMessages = 1, triggerChars = 1_000, targetChars = 100)
        val history = listOf(
            LlmMessage.user("go"),
            LlmMessage.toolResult("old", "small", images = listOf(png)),
            LlmMessage.toolResult("new", "recent", images = listOf(png)),
        )
        val out = compactor.compact(history)
        val old = out[1].content.single() as ContentPart.ToolResultPart
        val new = out[2].content.single() as ContentPart.ToolResultPart
        assertTrue(old.images.isEmpty())
        assertTrue(old.content.contains("image(s) elided"), old.content)
        assertEquals(1, new.images.size)
    }

    @Test
    fun aSpentDayListedAfterAPerMinuteViolationIsStillDaily() {
        // Google lists every quota a request broke; the per-minute one first must not hide a spent day.
        val body = """
            {"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"You exceeded your current quota.",
             "details":[
               {"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[
                 {"quotaMetric":"generativelanguage.googleapis.com/generate_content_free_tier_requests",
                  "quotaId":"GenerateRequestsPerMinutePerProjectPerModel-FreeTier","quotaDimensions":{"model":"gemini-3.8-flash"},"quotaValue":"10"},
                 {"quotaMetric":"generativelanguage.googleapis.com/generate_content_free_tier_requests",
                  "quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier","quotaDimensions":{"model":"gemini-3.8-flash"},"quotaValue":"250"}]},
               {"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"12s"}]}}
        """.trimIndent()
        val parsed = LlmErrors.parseHttp(429, body, null)
        assertEquals(LlmErrorKind.DAILY_LIMIT, parsed.kind)
        assertFalse(parsed.retryable)
        assertEquals(250L, parsed.quota?.limit)
    }

    private fun openRouterLimitBody(which: String, resetMs: Long) =
        """{"error":{"message":"Rate limit exceeded: $which. Add 10 credits to unlock 1000 free model requests per day","code":429,"metadata":{"headers":{"X-RateLimit-Limit":"50","X-RateLimit-Remaining":"0","X-RateLimit-Reset":"$resetMs"}}}}"""

    @Test
    fun openRoutersFreeModelDailyLimitIsDailyAndSaysWhenItResets() {
        val reset = System.currentTimeMillis() + 3 * 3_600_000L
        val parsed = LlmErrors.parseHttp(429, openRouterLimitBody("free-models-per-day", reset), null, "https://openrouter.ai/api/v1/chat/completions")
        assertEquals(LlmErrorKind.DAILY_LIMIT, parsed.kind)
        assertFalse(parsed.retryable)
        assertEquals(50L, parsed.quota?.limit)
        assertTrue(parsed.message.contains("It resets in 2h") || parsed.message.contains("It resets in 3h") || parsed.message.contains("resets in 1"), parsed.message)
    }

    @Test
    fun openRoutersFreeModelMinuteLimitWaitsUntilItsReset() {
        val reset = System.currentTimeMillis() + 20_000L
        val parsed = LlmErrors.parseHttp(429, openRouterLimitBody("free-models-per-min", reset), null, "https://openrouter.ai/api/v1/chat/completions")
        assertEquals(LlmErrorKind.RATE_LIMIT, parsed.kind)
        assertTrue(parsed.retryAfterMs!! in 15_000L..20_000L, "${parsed.retryAfterMs}")
    }

    @Test
    fun anUpstreamRateLimitThroughOpenRouterStaysAShortRetry() {
        val body = """{"error":{"message":"google/gemini-3.8-flash:free is temporarily rate-limited upstream. Please retry shortly.","code":429,"metadata":{"raw":"...","provider_name":"Google AI Studio"}}}"""
        assertEquals(LlmErrorKind.RATE_LIMIT, LlmErrors.parseHttp(429, body, null, "https://openrouter.ai/api/v1/chat/completions").kind)
    }

    @Test
    fun anErrorInsideAnOpenAiDialectStreamIsAFailureNotASilentEnd() {
        val decoder = OpenAiStreamDecoder()
        val first = decoder.decode("""{"choices":[{"delta":{"content":"Let me"}}]}""")
        assertTrue(first.single() is LlmStreamEvent.TextDelta)
        val failed = decoder.decode("""{"error":{"code":429,"message":"Provider returned error: rate limited upstream"},"choices":[{"delta":{},"finish_reason":"error"}]}""")
        val f = failed.single() as LlmStreamEvent.Failed
        assertEquals(LlmErrorKind.RATE_LIMIT, (f.cause as LlmHttpException).kind)
        assertTrue(decoder.decode("[DONE]").isEmpty(), "a failed stream does not also complete")
    }

    @Test
    fun anErrorFinishWithNoErrorObjectIsStillAFailure() {
        val decoder = OpenAiStreamDecoder()
        val events = decoder.decode("""{"choices":[{"delta":{},"finish_reason":"error"}]}""")
        assertTrue(events.single() is LlmStreamEvent.Failed)
    }

    @Test
    fun geminiStreamErrorsAndMalformedCallsAreFailures() {
        val errored = GeminiStreamDecoder()
        val e = errored.decode("""{"error":{"code":503,"message":"The model is overloaded.","status":"UNAVAILABLE"}}""").single() as LlmStreamEvent.Failed
        assertEquals(LlmErrorKind.OVERLOADED, (e.cause as LlmHttpException).kind)
        assertTrue(errored.finish().none { it is LlmStreamEvent.Completed })

        val malformed = GeminiStreamDecoder()
        val m = malformed.decode("""{"candidates":[{"content":{"parts":[]},"finishReason":"MALFORMED_FUNCTION_CALL"}]}""")
        assertTrue(m.single() is LlmStreamEvent.Failed)
        assertTrue(malformed.finish().none { it is LlmStreamEvent.Completed })
    }

    @Test
    fun aRequestLargerThanTheTokenAllowanceIsReportedNotRetried() {
        val tooBig = LlmHttpException(
            "Rate limit reached: too many tokens per minute.", 429, retryAfterMs = 1_000, retryable = true,
            kind = LlmErrorKind.RATE_LIMIT,
            quota = QuotaInfo(QuotaInfo.Window.MINUTE, QuotaInfo.Metric.INPUT_TOKENS, limit = 10, model = "m"),
        )
        var calls = 0
        val client = LlmClient { calls++; flowOf(LlmStreamEvent.Failed(tooBig.message!!, tooBig)) }
        val loop = AgentLoop(client, "m", SimpleToolRegistry(emptyList()), AllowAllGate, { "a system prompt long enough to be over ten tokens" })
        val events = mutableListOf<AgentEvent>()
        runBlocking { loop.send("hi", AgentEventSink { events += it }) }
        assertEquals(1, calls, "no wait can let it through")
        assertTrue(events.none { it is AgentEvent.Waiting })
        val error = events.last() as AgentEvent.Error
        assertTrue(error.message.contains("input tokens per minute"), error.message)
    }

    @Test
    fun aTurnStopsWaitingOnRateLimitsEvenWhenStepsInBetweenGoThrough() = kotlinx.coroutines.test.runTest {
        // Every other request is refused: each step needs one wait, which used to start the count again.
        val limited = LlmHttpException("Rate limit reached", 429, retryAfterMs = 1_000, retryable = true, kind = LlmErrorKind.RATE_LIMIT)
        var calls = 0
        val client = LlmClient {
            calls++
            if (calls % 2 == 1) flowOf(LlmStreamEvent.Failed(limited.message!!, limited))
            else flowOf(
                LlmStreamEvent.ToolCallStarted("c$calls", "noop"),
                LlmStreamEvent.ToolCallCompleted("c$calls", "noop", "{}"),
                LlmStreamEvent.Completed(StopReason.TOOL_USE),
            )
        }
        val noop = object : dev.ide.agent.AgentTool {
            override val spec = ToolSpec("noop", "does nothing", """{"type":"object","properties":{}}""")
            override suspend fun execute(args: dev.ide.agent.ToolArgs) = dev.ide.agent.ToolExecutionResult.ok("ok")
        }
        val loop = AgentLoop(client, "m", SimpleToolRegistry(listOf(noop)), AllowAllGate, { "sys" }, maxIterations = 100)
        val events = mutableListOf<AgentEvent>()
        loop.send("hi", AgentEventSink { events += it })
        assertEquals(12, events.count { it is AgentEvent.Waiting })
        assertTrue(events.last() is AgentEvent.Error)
    }

    @Test
    fun aStepRefusedAfterEveryWaitStopsAfterThreeAndSaysWhichLimit() = kotlinx.coroutines.test.runTest {
        // Gemini's real free-tier answer: the parsed exception carries the limit and Google's own text.
        val parsed = LlmErrors.parseHttp(429, geminiQuotaBody("GenerateRequestsPerMinutePerProjectPerModel-FreeTier", "2", "gemini-3.8-flash"), null)
        val limited = LlmHttpException(parsed.message, 429, parsed.retryAfterMs, parsed.retryable, kind = parsed.kind, quota = parsed.quota)
        var calls = 0
        val client = LlmClient { calls++; flowOf(LlmStreamEvent.Failed(limited.message!!, limited)) }
        val loop = AgentLoop(client, "m", SimpleToolRegistry(emptyList()), AllowAllGate, { "sys" })
        val events = mutableListOf<AgentEvent>()
        loop.send("hi", AgentEventSink { events += it })
        assertEquals(4, calls)
        val waits = events.filterIsInstance<AgentEvent.Waiting>()
        assertEquals(3, waits.size)
        assertTrue(waits.first().reason.startsWith("Rate limited: 'gemini-3.8-flash' allows 2 requests per minute on this plan."), waits.first().reason)
        assertTrue(waits.last().reason.contains("try 3 of 3"), waits.last().reason)
        val error = events.last() as AgentEvent.Error
        assertTrue(error.message.startsWith("Still rate limited ('gemini-3.8-flash' allows 2 requests per minute on this plan) after waiting 3 times"), error.message)
        assertTrue(error.message.contains("You exceeded your current quota"), "Google's own words are kept: ${error.message}")
    }

    @Test
    fun shortRetryDelaysStillGetAWholeMinuteBeforeTheStepGivesUp() = kotlinx.coroutines.test.runTest {
        val limited = LlmHttpException("Rate limit reached", 429, retryAfterMs = 1_000, retryable = true, kind = LlmErrorKind.RATE_LIMIT)
        var calls = 0
        val client = LlmClient {
            calls++
            if (calls <= 4) flowOf(LlmStreamEvent.Failed(limited.message!!, limited))
            else flowOf(LlmStreamEvent.TextDelta("done"), LlmStreamEvent.Completed(StopReason.END_TURN))
        }
        val loop = AgentLoop(client, "m", SimpleToolRegistry(emptyList()), AllowAllGate, { "sys" })
        val events = mutableListOf<AgentEvent>()
        loop.send("hi", AgentEventSink { events += it })
        assertEquals(5, calls)
        assertEquals(4, events.count { it is AgentEvent.Waiting })
        assertTrue(events.last() is AgentEvent.TurnCompleted)
    }

    @Test
    fun aRateLimitThatNamesNoLimitShowsTheProvidersWordsWhileWaiting() = kotlinx.coroutines.test.runTest {
        val limited = LlmHttpException(
            "Rate limit reached: too many requests.\nResource has been exhausted (e.g. check quota).", 429,
            retryAfterMs = 1_000, retryable = true, kind = LlmErrorKind.RATE_LIMIT,
        )
        var calls = 0
        val client = LlmClient {
            calls++
            if (calls == 1) flowOf(LlmStreamEvent.Failed(limited.message!!, limited))
            else flowOf(LlmStreamEvent.TextDelta("done"), LlmStreamEvent.Completed(StopReason.END_TURN))
        }
        val loop = AgentLoop(client, "m", SimpleToolRegistry(emptyList()), AllowAllGate, { "sys" })
        val events = mutableListOf<AgentEvent>()
        loop.send("hi", AgentEventSink { events += it })
        val wait = events.filterIsInstance<AgentEvent.Waiting>().single()
        assertEquals(
            "Rate limited by the provider. Retrying when the limit resets (try 1 of 3).\nResource has been exhausted (e.g. check quota).",
            wait.reason,
        )
        assertTrue(events.last() is AgentEvent.TurnCompleted)
    }

    @Test
    fun pacerDoesNotTakeOneOrTwoRefusedRequestsForARateAndForgetsWhatItLearned() {
        var now = 0L
        val pacer = RequestPacer(clock = { now })
        pacer.record(100)
        pacer.learn(QuotaInfo(QuotaInfo.Window.MINUTE, QuotaInfo.Metric.REQUESTS, limit = null, model = null))
        assertNull(pacer.rpm, "one refused request says nothing about a rate")
        repeat(4) { pacer.record(100); now += 1_000 }
        pacer.learn(QuotaInfo(QuotaInfo.Window.MINUTE, QuotaInfo.Metric.REQUESTS, limit = null, model = null))
        assertEquals(4, pacer.rpm)
        now += RequestPacer.LEARNED_TTL_MS
        assertNull(pacer.rpm, "a learned ceiling lapses")
    }
}
