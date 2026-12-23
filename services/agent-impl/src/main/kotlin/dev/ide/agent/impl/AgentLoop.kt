package dev.ide.agent.impl

import dev.ide.agent.AgentEvent
import dev.ide.agent.AgentEventSink
import dev.ide.agent.AgentPermissionGate
import dev.ide.agent.AgentToolRegistry
import dev.ide.agent.ContentPart
import dev.ide.agent.FileChange
import dev.ide.agent.LlmClient
import dev.ide.agent.LlmMessage
import dev.ide.agent.LlmRequest
import dev.ide.agent.LlmRole
import dev.ide.agent.LlmStreamEvent
import dev.ide.agent.PermissionMode
import dev.ide.agent.StopReason
import dev.ide.agent.TokenUsage
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.WriteRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Drives one conversation: request -> stream a turn -> if the model called tools, execute them (gating
 * mutating calls through [gate]) and feed the results back -> repeat until the model stops calling tools or
 * the iteration cap is hit. History is retained across user turns; [reset] starts a fresh conversation.
 *
 * The loop runs in the caller's coroutine, so cancelling that coroutine stops generation and tool work.
 *
 * The prompt is split by volatility so the provider's cache survives the turn: [systemPrompt] supplies the
 * stable grounding that becomes the request's top-level system prefix, while [sessionContext] supplies the
 * per-turn operator state (permission mode, live project context) as a trailing system message after the
 * history — refreshed every iteration without disturbing a single cached byte ahead of it.
 */
class AgentLoop(
    private val client: LlmClient,
    private val model: String,
    private val tools: AgentToolRegistry,
    private val gate: AgentPermissionGate,
    private val systemPrompt: () -> String,
    /** Per-turn operator state, appended after the history as a system message. Null or blank sends nothing. */
    private val sessionContext: () -> String? = { null },
    private val maxTokens: Int = 8192,
    private val maxIterations: Int = 24,
    /** Provider reasoning-token cap forwarded to each request; null leaves the model default. */
    private val thinkingBudget: Int? = null,
    /** Offer the provider's native web search each request (providers without one ignore it). */
    private val webSearch: Boolean = false,
    /** How hard the model should think ([dev.ide.agent.LlmEffort]); null leaves the provider default. */
    private val effort: String? = null,
    /** Trims re-sent tool output so a long task does not re-bill the whole transcript each step. */
    private val compactor: HistoryCompactor = HistoryCompactor(),
    /**
     * When the (already trimmed) transcript is still bigger than this many characters, the loop summarizes it and
     * carries on from the summary, mid-task if need be. Null never does; the user can still run /compact.
     */
    private val autoCompactChars: Int? = null,
    /**
     * When the next request is expected to be bigger than this many prompt tokens, the loop summarizes first, the
     * same as [autoCompactChars]. Measured from what the provider reported for the previous request, so it holds
     * where a character count cannot: code costs far more tokens per character than prose, and a price step (Haiku
     * 5.5 bills 5x past a 100K prompt) is drawn in tokens. Null never does. The character limit still applies
     * before there is a measurement (a fresh or restored conversation).
     */
    private val autoCompactTokens: Int? = null,
    /** Keeps requests under the provider's per-minute limits; null sends as fast as the loop runs. */
    private val pacer: RequestPacer? = null,
    /** Records what each mutating call changed, for diffs and undo; null records nothing. */
    private val checkpoints: CheckpointWorkspace? = null,
    /**
     * Whether another model stands ready to take over. While one does, a rate limit is waited out only when the wait
     * is short; otherwise it is reported at once, and the host carries the conversation on with that model.
     */
    private val fallbackReady: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private companion object {
        /**
         * How many rate-limit waits in a row one step may sit through before it gives up and reports the error. Each
         * wait is as long as the provider asked for, so a step refused this many times running is not on a limit
         * that waiting clears (a model with next to no quota on a free plan looked like a timer that never ended).
         * A step keeps waiting past this count until [MIN_RATE_LIMIT_WAITED_MS] has gone by, so a provider asking
         * for a few seconds at a time still gets a whole minute's window to clear.
         */
        const val MAX_RATE_LIMIT_WAITS = 3

        /** How long one step waits on rate limits, in all, before it may give up (see [MAX_RATE_LIMIT_WAITS]). */
        const val MIN_RATE_LIMIT_WAITED_MS = 60_000L

        /**
         * How many rate-limit waits a whole turn may sit through. The per-step count starts again after every step
         * that goes through, so on its own a long agent run could wait, step, wait again without end, which is the
         * "stuck in a rate-limit loop" users saw; this bounds the turn.
         */
        const val MAX_TURN_RATE_LIMIT_WAITS = 12

        /** Characters per token for what a step adds (mostly code and tool output), erring on the high side. */
        const val CHARS_PER_TOKEN = 3

        /** How much of the provider's own error text a rate-limit banner or error shows. */
        const val MAX_PROVIDER_DETAIL = 240

        /** The wait when a rate limit names no retry delay. */
        const val DEFAULT_RATE_LIMIT_WAIT_MS = 30_000L

        /** A provider asking for longer than this is reported rather than waited out. */
        const val MAX_RATE_LIMIT_WAIT_MS = 120_000L

        /** The longest rate-limit wait worth sitting through, once, when another model could answer now. */
        const val MAX_WAIT_WITH_FALLBACK_MS = 10_000L

        /** How much of a tool's result the transcript keeps for the user to read (the model gets all of it). */
        const val MAX_SHOWN_OUTPUT = 20_000

        /** How many times one turn may go again after its reply was cut off at the output limit. */
        const val MAX_TRUNCATION_RETRIES = 1

        /** Told to the model when its reply was cut off at the output limit. */
        const val TRUNCATED = "Your previous reply hit the output token limit and was cut off, so the tool call " +
            "it was writing was lost and did not run. Do it again in smaller pieces: write a large file as a first " +
            "part with write_file or create_file, then add the rest with edit_file calls of a few hundred lines " +
            "each. Keep explanations short."

        /** How many times one turn may lower its output cap to what the account's credit covers. */
        const val MAX_CREDIT_RETRIES = 2

        /** Below this many output tokens a tool-using turn is not worth sending; the credit error is reported. */
        const val MIN_CREDIT_MAX_TOKENS = 1024

        /** Asks for a summary in the middle of a task, so the task can carry on from it. */
        const val COMPACT_MID_TASK = "This conversation is getting too long to send. Summarize it so the work can " +
            "continue from your summary alone: the user's goal and requirements, decisions made, which files you " +
            "created or changed and what is in them now, what is done, what is left, and any error you were " +
            "fixing. Be specific about file paths and names. Do not call any tools. Reply with the summary only."

        /** Sent on the final turn once the iteration cap is hit; no tools are offered alongside it. */
        const val COMPACT = "Summarize this conversation so far so it can continue from your summary alone. " +
            "Keep: the user's goals and constraints, decisions made, files created or changed (with paths), the " +
            "current state of the work, open problems, and the next steps. Be specific and concise. Reply with " +
            "the summary only."

        const val WRAP_UP = "You have reached this task's tool-call limit, so this is your last turn and no " +
            "tools are available. Do not start new work. Report what you changed, what you verified, and " +
            "exactly what is left to do, so the user can pick it up from here."
    }

    private val history = mutableListOf<LlmMessage>()

    /**
     * The prompt size the provider reported for the last request, and [HistoryCompactor.size] of what that request
     * carried. The next request's size is estimated from these plus whatever was added since. Null before the
     * first measurement and after anything that replaces the history.
     */
    private var measuredPrompt: Pair<Int, Int>? = null

    fun reset() {
        history.clear()
        compactor.reset()
        measuredPrompt = null
    }

    /** The conversation so far, so a rebuilt loop can carry it over (see [restore]), every tool call answered. */
    fun snapshot(): List<LlmMessage> = pairToolResults(history.toList())

    /**
     * Adopts a conversation captured by [snapshot]. Changing a setting rebuilds the loop, and without this the
     * model would silently start from nothing while the on-screen transcript still showed the whole thread.
     *
     * [dropThinking] drops reasoning blocks, which must be set when the model or provider changed: a thinking
     * block's signature is bound to the model that produced it, so replaying one to a different model is at
     * best ignored and at worst rejected. What else is bound to the old model goes with it ([forAnotherModel]).
     */
    fun restore(messages: List<LlmMessage>, dropThinking: Boolean) {
        history.clear()
        compactor.reset()
        measuredPrompt = null
        val paired = pairToolResults(messages)
        history += if (dropThinking) forAnotherModel(paired) else paired
    }

    /** Answers any tool call left without a result in [history] (see [pairToolResults]) before it is sent. */
    private fun pairHistory() {
        val paired = pairToolResults(history)
        if (paired === history) return
        history.clear()
        history += paired
    }

    /**
     * The output-token cap the provider last said the account can pay for, below [maxTokens]. Kept for the rest
     * of the run, since spending only lowers it, and cleared when the user sends or retries (they may have topped up).
     */
    private var creditCap: Int? = null

    private val requestMaxTokens: Int get() = creditCap?.coerceAtMost(maxTokens) ?: maxTokens

    suspend fun send(userText: String, sink: AgentEventSink, images: List<ContentPart.Image> = emptyList()) {
        // Answered before the new message goes in, so an interrupted call's result sits right after the call.
        pairHistory()
        history += if (images.isEmpty()) LlmMessage.user(userText) else LlmMessage.user(userText, images)
        appendSessionContext()
        sink.emit(AgentEvent.UserMessage(userText))
        creditCap = null
        runTurns(sink)
    }

    /** True when there is a conversation to resume (used to offer a retry after a failure). */
    fun canResume(): Boolean = history.isNotEmpty()

    /** Re-run the conversation from the current history after a transient failure, WITHOUT adding a new user
     *  turn (a failed turn leaves the user message, and any completed tool results, in place). No-op when
     *  there's nothing to resume. */
    suspend fun retry(sink: AgentEventSink) {
        if (history.isEmpty()) return
        creditCap = null
        runTurns(sink)
    }

    private suspend fun runTurns(sink: AgentEventSink) {
        pairHistory()
        var iteration = 0
        var rateLimitWaits = 0
        var rateLimitWaitedMs = 0L
        var turnRateLimitWaits = 0
        var creditRetries = 0
        var truncationRetries = 0
        var compacted = false
        // A user-visible "turn" is the whole loop, which is several requests; report what all of them cost.
        var total = TokenUsage()
        while (iteration++ < maxIterations) {
            // Once per turn: a summary that is itself too big would otherwise be summarized again and again.
            if (!compacted && history.size > 2 && tooLongToSend()) {
                compacted = true
                autoCompact(sink)
            }
            val request = LlmRequest(
                model = model,
                system = systemPrompt(),
                messages = compactor.compact(history),
                tools = tools.specs(),
                maxTokens = requestMaxTokens,
                thinking = true,
                thinkingBudget = thinkingBudget,
                webSearch = webSearch,
                effort = effort,
            )
            pace(request, sink)
            val turn = Turn()
            client.chat(request).collect { event -> turn.consume(event, sink) }

            val failure = turn.failure
            if (failure != null) {
                val tooBig = tokenAllowanceExceeded(turn, request)
                if (tooBig != null) {
                    // The request alone is more than the model may take in a minute, so no wait lets it through.
                    // A summary of the conversation can be small enough; failing that, say what would help.
                    if (!compacted && history.size > 2) {
                        compacted = true
                        iteration--
                        autoCompact(sink)
                        continue
                    }
                    sink.emit(AgentEvent.Error(tooBig, LlmErrorKind.RATE_LIMIT.name))
                    return
                }
                val wait = rateLimitWait(turn)
                val stepMayWait = if (wait != null && fallbackReady()) {
                    rateLimitWaits == 0 && wait <= MAX_WAIT_WITH_FALLBACK_MS
                } else rateLimitWaits < MAX_RATE_LIMIT_WAITS || rateLimitWaitedMs < MIN_RATE_LIMIT_WAITED_MS
                if (wait != null && stepMayWait && turnRateLimitWaits < MAX_TURN_RATE_LIMIT_WAITS) {
                    // Nothing reached the user, so the same request can simply be sent again once the window
                    // has moved on. The attempt does not count against the iteration cap.
                    rateLimitWaits++
                    rateLimitWaitedMs += wait
                    turnRateLimitWaits++
                    iteration--
                    val cause = turn.failureCause as LlmHttpException
                    sink.emit(AgentEvent.Waiting(clock() + wait, rateLimitWaitReason(cause, rateLimitWaits)))
                    delay(wait)
                    continue
                }
                if (wait != null) {
                    val cause = turn.failureCause as LlmHttpException
                    sink.emit(AgentEvent.Error(rateLimitGaveUp(cause, rateLimitWaits, turnRateLimitWaits), LlmErrorKind.RATE_LIMIT.name))
                    return
                }
                val affordable = affordableCap(turn, request.maxTokens)
                if (affordable != null && creditRetries < MAX_CREDIT_RETRIES) {
                    // The provider refused before generating anything because the key's credit cannot cover the
                    // requested output cap, and said what it can cover. Asking for that much instead lets the
                    // turn go through; only a long answer is affected, and it stops at the lower cap.
                    creditRetries++
                    iteration--
                    creditCap = affordable
                    continue
                }
                sink.emit(AgentEvent.Error(failure, (turn.failureCause as? LlmHttpException)?.kind?.name))
                return
            }
            rateLimitWaits = 0
            rateLimitWaitedMs = 0
            turn.usage?.let { total += it }
            turn.usage?.promptTokens?.takeIf { it > 0 }?.let { measuredPrompt = it to compactor.size(request.messages) }

            history += LlmMessage.assistant(turn.assistantParts())
            val calls = turn.toolCalls()
            if (calls.isEmpty() && turn.stopReason == StopReason.MAX_TOKENS) {
                // The reply ran out of output tokens. Usually that is a tool call cut off mid-arguments (a whole
                // file written in one go), which the provider drops, so ending the turn here would leave the user
                // with "I'm writing the file now" and nothing written. Say so and let the model go again, smaller.
                if (truncationRetries < MAX_TRUNCATION_RETRIES) {
                    truncationRetries++
                    history += LlmMessage.user(TRUNCATED)
                    continue
                }
                sink.emit(
                    AgentEvent.Error(
                        "The reply hit the output limit before it finished, so its last step did not run. " +
                            "Ask for a smaller change, or for the file to be written in parts.",
                        null,
                    ),
                )
                return
            }
            if (calls.isEmpty()) {
                sink.emit(AgentEvent.TurnCompleted(turn.stopReason, total))
                return
            }

            // The calls are in the history now, so each one gets a result even when the run is stopped or fails
            // part-way: what finished keeps its real result (the model must know what changed), the rest are
            // marked interrupted. Otherwise the conversation is saved with calls no request can follow.
            val results = arrayOfNulls<LlmMessage>(calls.size)
            try {
                executeCalls(calls, sink, results)
            } finally {
                calls.forEachIndexed { i, call ->
                    history += results[i] ?: LlmMessage.toolResult(call.id, INTERRUPTED_TOOL_RESULT, isError = true)
                }
            }
        }
        wrapUp(sink, total)
    }

    /**
     * The iteration cap has been reached. Rather than throwing the run away with an error — which bills the
     * whole task and returns nothing — spend one more turn, with no tools offered so it cannot start more work,
     * asking the model to report what it did and what is left. The user gets a usable hand-off.
     */
    private suspend fun wrapUp(sink: AgentEventSink, usageSoFar: TokenUsage) {
        val request = LlmRequest(
            model = model,
            system = systemPrompt(),
            messages = compactor.compact(history) + LlmMessage(LlmRole.SYSTEM, listOf(ContentPart.Text(WRAP_UP))),
            tools = emptyList(),
            maxTokens = requestMaxTokens,
            thinking = true,
            thinkingBudget = thinkingBudget,
            webSearch = false,
            effort = effort,
        )
        pace(request, sink)
        val turn = Turn()
        client.chat(request).collect { event -> turn.consume(event, sink) }
        turn.failure?.let {
            sink.emit(AgentEvent.Error("Stopped after $maxIterations tool iterations without finishing."))
            return
        }
        history += LlmMessage.assistant(turn.assistantParts())
        val total = turn.usage?.let { usageSoFar + it } ?: usageSoFar
        sink.emit(AgentEvent.TurnCompleted(turn.stopReason, total))
    }

    /**
     * Replaces the conversation with a model-written summary of it, so a long task can continue without
     * re-sending (and re-billing) everything so far. The summary streams to [sink] like an answer. Returns false,
     * leaving the history untouched, when there is nothing to compact or the request failed.
     */
    suspend fun compactConversation(sink: AgentEventSink): Boolean {
        if (history.isEmpty()) return false
        pairHistory()
        val request = LlmRequest(
            model = model,
            system = systemPrompt(),
            // A summary needs no pictures, and they can be most of the request's bytes. This request shares no cached
            // prefix with the steps (no tools, no thinking), so dropping them costs nothing.
            messages = withoutImages(compactor.compact(history)) + LlmMessage.user(COMPACT),
            tools = emptyList(),
            maxTokens = requestMaxTokens,
            thinking = false,
            effort = effort,
        )
        pace(request, sink)
        val turn = Turn()
        client.chat(request).collect { event -> turn.consume(event, sink) }
        val failure = turn.failure
        if (failure != null || turn.text.isBlank()) {
            sink.emit(AgentEvent.Error(failure ?: "The model returned an empty summary.", (turn.failureCause as? LlmHttpException)?.kind?.name))
            return false
        }
        history.clear()
        compactor.reset()
        measuredPrompt = null
        history += LlmMessage.user("Continue the earlier conversation. Here is where it got to.")
        history += LlmMessage.assistant(listOf(ContentPart.Text(turn.text.toString())))
        sink.emit(AgentEvent.TurnCompleted(turn.stopReason, turn.usage))
        return true
    }

    /**
     * [compactConversation] in the middle of a turn: the summary is not shown as an answer, and the turn carries on
     * from it. Leaves the history alone when the summary cannot be had, so the request goes out as it would have
     * (and fails on its size, which says what to do).
     */
    private suspend fun autoCompact(sink: AgentEventSink) {
        pairHistory()
        val before = compactor.size(compactor.compact(history))
        // The same system prompt, tools, thinking and effort as the step it replaces, so the whole conversation is
        // read back from the prompt cache instead of being written to it again: changing the tool set or switching
        // thinking off would both throw the cached prefix away, on the biggest prompt of the task.
        val request = LlmRequest(
            model = model,
            system = systemPrompt(),
            messages = compactor.compact(history) + LlmMessage.user(COMPACT_MID_TASK),
            tools = tools.specs(),
            maxTokens = requestMaxTokens,
            thinking = true,
            thinkingBudget = thinkingBudget,
            webSearch = webSearch,
            effort = effort,
        )
        pace(request, sink)
        val turn = Turn()
        client.chat(request).collect { event -> turn.consume(event, AgentEventSink { }) }
        // Tools are offered only to keep the prefix identical; a reply that calls one is not a summary.
        if (turn.failure != null || turn.text.isBlank() || turn.toolCalls().isNotEmpty()) return
        history.clear()
        compactor.reset()
        measuredPrompt = null
        history += LlmMessage.user("Continue the earlier conversation. Here is where it got to.")
        history += LlmMessage.assistant(listOf(ContentPart.Text(turn.text.toString())))
        history += LlmMessage.user("Carry on with the task from where you left off.")
        appendSessionContext()
        sink.emit(AgentEvent.Compacted(before, compactor.size(history)))
    }

    /**
     * Whether the next request should be summarized first: its estimated prompt is over [autoCompactTokens], or,
     * before any measurement exists, its transcript is over [autoCompactChars].
     */
    private fun tooLongToSend(): Boolean {
        val size = compactor.size(compactor.compact(history))
        val tokenLimit = autoCompactTokens
        val measured = measuredPrompt
        if (tokenLimit != null && measured != null) {
            val (tokens, sizeThen) = measured
            return tokens + (size - sizeThen) / CHARS_PER_TOKEN > tokenLimit
        }
        return autoCompactChars?.let { size > it } ?: false
    }

    /** Waits, visibly, when sending [request] now would break a known per-minute limit, then records it. */
    private suspend fun pace(request: LlmRequest, sink: AgentEventSink) {
        val p = pacer ?: return
        val estimate = RequestPacer.estimateTokens(request)
        val wait = p.delayFor(estimate)
        if (wait > 0) {
            val limit = listOfNotNull(
                p.rpm?.let { "$it requests" },
                p.tpm?.let { "$it tokens" },
            ).joinToString(" and ")
            sink.emit(AgentEvent.Waiting(clock() + wait, "Pacing requests to stay under the provider's limit of $limit per minute."))
            delay(wait)
        }
        p.record(estimate)
    }

    /**
     * How long to wait before resending a turn that failed on a per-minute rate limit, or null when the
     * failure is not one to wait out: a different error, a daily or not-on-plan quota (waiting does not help),
     * a wait longer than [MAX_RATE_LIMIT_WAIT_MS], or a turn that already streamed something to the user.
     */
    private fun rateLimitWait(turn: Turn): Long? {
        val cause = turn.failureCause as? LlmHttpException ?: return null
        if (cause.kind != LlmErrorKind.RATE_LIMIT || turn.producedOutput) return null
        pacer?.learn(cause.quota)
        val wait = cause.retryAfterMs ?: DEFAULT_RATE_LIMIT_WAIT_MS
        if (wait > MAX_RATE_LIMIT_WAIT_MS) return null
        return wait.coerceAtLeast(1_000)
    }

    /**
     * The waiting banner for the [attempt]th wait on a rate limit: which limit tripped when the provider said, and
     * otherwise its own words, so a user (and a bug report) can tell a busy minute from a limit that never clears.
     */
    private fun rateLimitWaitReason(cause: LlmHttpException, attempt: Int): String {
        val limit = describeLimit(cause.quota)
        val head = if (limit != null) "Rate limited: $limit." else "Rate limited by the provider."
        val detail = if (limit == null) providerDetail(cause)?.let { "\n$it" }.orEmpty() else ""
        val count = if (attempt <= MAX_RATE_LIMIT_WAITS) "try $attempt of $MAX_RATE_LIMIT_WAITS" else "try $attempt"
        return "$head Retrying when the limit resets ($count).$detail"
    }

    /** The error once the waits ran out: waiting as long as the provider asked did not get the request through. */
    private fun rateLimitGaveUp(cause: LlmHttpException, stepWaits: Int, turnWaits: Int): String {
        val limit = describeLimit(cause.quota)?.let { " ($it)" }.orEmpty()
        val why = if (turnWaits < MAX_TURN_RATE_LIMIT_WAITS) {
            "Still rate limited$limit after waiting $stepWaits times in a row, so CodeAssist stopped retrying."
        } else {
            "Rate limited$limit again after $turnWaits waits in this turn, so CodeAssist stopped retrying."
        }
        val help = " This model's limit on your plan may be too low for an agent, which sends a request for every " +
            "step. Try again later, pick another model, or check this key's limits with the provider (for Gemini, " +
            "in Google AI Studio)."
        return why + help + providerDetail(cause)?.let { "\n$it" }.orEmpty()
    }

    /** "'model' allows 10 requests per minute on this plan", from what the provider said, or null if it said nothing. */
    private fun describeLimit(quota: QuotaInfo?): String? {
        quota ?: return null
        val what = if (quota.metric == QuotaInfo.Metric.INPUT_TOKENS) "input tokens" else "requests"
        // A window the provider did not name is left out rather than guessed.
        val window = when (quota.window) {
            QuotaInfo.Window.DAY -> " per day"
            QuotaInfo.Window.MINUTE -> " per minute"
            null -> ""
        }
        val subject = quota.model?.let { "'$it'" } ?: "this model"
        val limit = quota.limit
        return if (limit != null) "$subject allows $limit $what$window on this plan"
        else "too many $what$window for $subject"
    }

    /** The provider's own message, as [LlmErrors] appended it under the summary line, shortened for a banner. */
    private fun providerDetail(cause: LlmHttpException): String? =
        cause.message?.substringAfter('\n', "")?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { if (it.length > MAX_PROVIDER_DETAIL) it.take(MAX_PROVIDER_DETAIL).trimEnd() + "..." else it }

    /**
     * What to tell the user when [turn] failed on a tokens-per-minute limit that [request] alone does not fit in, or
     * null when it did not: such a request is refused however long the loop waits, and was resent until the waits
     * ran out. Judged from the limit the provider stated, against a rough estimate of the request's size.
     */
    private fun tokenAllowanceExceeded(turn: Turn, request: LlmRequest): String? {
        val cause = turn.failureCause as? LlmHttpException ?: return null
        if (cause.kind != LlmErrorKind.RATE_LIMIT || turn.producedOutput) return null
        val quota = cause.quota ?: return null
        val limit = quota.limit?.takeIf { it > 0 } ?: return null
        if (quota.metric != QuotaInfo.Metric.INPUT_TOKENS) return null
        val estimate = RequestPacer.estimateTokens(request)
        if (estimate < limit * 9 / 10) return null
        return "This conversation is about $estimate tokens, more than the ${quota.model?.let { "'$it'" } ?: "model"}'s " +
            "limit of $limit input tokens per minute, so it is refused however long CodeAssist waits. Start a new " +
            "chat, or pick a model with a higher limit."
    }

    /**
     * The lower output cap to resend a turn with after the provider refused it for lack of credit, or null when
     * the failure is something else, the provider named no affordable amount, the turn already streamed output,
     * or what is affordable is no lower than [requested] or too small to be useful.
     */
    private fun affordableCap(turn: Turn, requested: Int): Int? {
        val cause = turn.failureCause as? LlmHttpException ?: return null
        if (cause.kind != LlmErrorKind.QUOTA || turn.producedOutput) return null
        val affordable = cause.affordableMaxTokens ?: return null
        // A little under the stated figure: the remaining credit is also shrinking as the conversation grows.
        val cap = affordable - affordable / 20
        return cap.takeIf { it in MIN_CREDIT_MAX_TOKENS until requested }
    }

    /**
     * Appends the per-turn operator state as a trailing system message. It is built fresh each iteration and
     * never stored in [history], so it stays exactly one message long and always sits after everything the
     * provider has already cached.
     */
    /**
     * Writes the session context (permission mode, project) into the history after the user's message, when it
     * differs from the last one written. Append-only on purpose: it used to be added to every request and dropped
     * from the next, and a note that moves is an edit to earlier history, which invalidates the prompt cache (and,
     * on current models, the earlier reasoning) from that point. Haiku 5.5 re-wrote the whole conversation to the
     * cache on every step that way. Written once and left in place, it is part of a prefix that only grows.
     */
    private fun appendSessionContext() {
        val context = sessionContext()?.takeIf { it.isNotBlank() } ?: return
        if (context == lastContext()) return
        history += LlmMessage(LlmRole.SYSTEM, listOf(ContentPart.Text(context)))
    }

    /** The session context last written into the history, if any. */
    private fun lastContext(): String? = history.lastOrNull { it.role == LlmRole.SYSTEM }
        ?.content?.filterIsInstance<ContentPart.Text>()?.joinToString("\n") { it.text }

    /**
     * Runs the turn's tool calls, preserving their order in the returned results. Read-only calls run
     * concurrently (a turn that reads several files pays one file's latency, not the sum); mutating and
     * unknown calls run sequentially afterward so their permission prompts never race and writes stay
     * ordered and deterministic. Each result lands in [results] as soon as it is in, so a run stopped part-way
     * still has the ones that finished.
     */
    private suspend fun executeCalls(calls: List<ContentPart.ToolUse>, sink: AgentEventSink, results: Array<LlmMessage?>) {
        if (calls.size == 1) {
            results[0] = executeCall(calls[0], sink)
            return
        }
        coroutineScope {
            calls.forEachIndexed { i, call ->
                val tool = tools.find(call.name)
                if (tool != null && !tool.mutating) {
                    launch { results[i] = executeCall(call, sink) }
                }
            }
        }
        calls.forEachIndexed { i, call ->
            if (results[i] == null) results[i] = executeCall(call, sink)
        }
    }

    private suspend fun executeCall(call: ContentPart.ToolUse, sink: AgentEventSink): LlmMessage {
        val tool = tools.find(call.name)
        val args = JsonToolArgs(parseArgsObject(call.arguments))
        if (tool == null) {
            sink.emit(AgentEvent.ToolCallStarted(call.id, call.name, call.name))
            sink.emit(AgentEvent.ToolCallFinished(call.id, ok = false, resultSummary = "unknown tool"))
            return LlmMessage.toolResult(call.id, "Error: unknown tool '${call.name}'.", isError = true)
        }

        val summary = runCatching { tool.summarize(args) }.getOrDefault(call.name)
        sink.emit(AgentEvent.ToolCallStarted(call.id, call.name, summary, input = call.arguments))

        if (tool.mutating) {
            // Ask with the change itself in hand when the tool can say what it would do, so the prompt shows a
            // diff rather than only a path. Skipped in modes that never ask.
            val preview = if (gate.mode == PermissionMode.ASK_EACH) runCatching { tool.preview(args) }.getOrDefault(emptyList()) else emptyList()
            val allowed = gate.authorize(WriteRequest(call.name, summary, args.optString("path"), preview))
            if (!allowed) {
                val reason = when (gate.mode) {
                    PermissionMode.PLAN_ONLY ->
                        "Plan-only mode is active, so file changes are disabled. Describe the change instead of applying it."
                    else -> "The user declined this change."
                }
                sink.emit(AgentEvent.ToolCallDenied(call.id, reason))
                return LlmMessage.toolResult(call.id, "Denied: $reason", isError = true)
            }
        }

        // Mutating calls run one at a time, so the checkpoint workspace can attribute every write to this call.
        if (tool.mutating) checkpoints?.beginCall(call.id)
        // Ended even when the run is stopped mid-call, so a later write is not attributed to this call.
        var changed: List<FileChange>? = null
        val result = try {
            // A stop is not the tool failing: let it through, so the call is recorded as interrupted.
            runCatching { tool.execute(args) }
                .getOrElse { if (it is CancellationException) throw it else ToolExecutionResult.error(it.message ?: "tool failed") }
        } finally {
            if (tool.mutating) changed = withContext(NonCancellable) { checkpoints?.endCall() }
        }
        changed?.takeIf { it.isNotEmpty() }?.let { sink.emit(AgentEvent.FilesChanged(call.id, it)) }
        result.event?.let { sink.emit(it) }
        sink.emit(
            AgentEvent.ToolCallFinished(
                call.id, ok = !result.isError, resultSummary = brief(result.content),
                output = result.content.take(MAX_SHOWN_OUTPUT), images = result.images,
            ),
        )
        return LlmMessage.toolResult(call.id, result.content, result.isError, result.images)
    }

    private fun brief(content: String): String {
        val firstLine = content.lineSequence().firstOrNull().orEmpty().trim()
        return if (firstLine.length > 160) firstLine.take(157) + "..." else firstLine
    }

    /** Accumulates a single streamed turn into an assistant message plus the tool calls to run. */
    private class Turn {
        val text = StringBuilder()
        private val thinkingParts = ArrayList<ContentPart.Thinking>()
        private val toolOrder = ArrayList<String>()
        private val toolById = HashMap<String, ContentPart.ToolUse>()
        var usage: TokenUsage? = null
        var stopReason: StopReason = StopReason.END_TURN
        var failure: String? = null
        var failureCause: Throwable? = null

        /** Whether anything from this turn has reached the user (so resending it would duplicate output). */
        val producedOutput: Boolean get() = text.isNotEmpty() || toolOrder.isNotEmpty() || thinkingParts.isNotEmpty()

        suspend fun consume(event: LlmStreamEvent, sink: AgentEventSink) {
            when (event) {
                is LlmStreamEvent.TextDelta -> {
                    text.append(event.text)
                    sink.emit(AgentEvent.AssistantTextDelta(event.text))
                }
                is LlmStreamEvent.ThinkingDelta -> sink.emit(AgentEvent.AssistantThinkingDelta(event.text))
                is LlmStreamEvent.ThinkingCompleted -> thinkingParts += ContentPart.Thinking(event.text, event.signature)
                is LlmStreamEvent.ToolCallCompleted -> {
                    if (event.id !in toolById) toolOrder += event.id
                    toolById[event.id] = ContentPart.ToolUse(event.id, event.name, event.arguments, event.signature)
                }
                is LlmStreamEvent.Usage -> usage = event.usage
                is LlmStreamEvent.Completed -> stopReason = event.stopReason
                is LlmStreamEvent.Failed -> {
                    failure = event.message
                    failureCause = event.cause
                }
                is LlmStreamEvent.ToolCallStarted, is LlmStreamEvent.ToolCallArgsDelta -> Unit
            }
        }

        fun toolCalls(): List<ContentPart.ToolUse> = toolOrder.mapNotNull { toolById[it] }

        fun assistantParts(): List<ContentPart> {
            val parts = ArrayList<ContentPart>()
            parts += thinkingParts
            if (text.isNotEmpty()) parts += ContentPart.Text(text.toString())
            parts += toolCalls()
            return parts
        }
    }
}

/** The result recorded for a tool call that never returned one (the run was stopped or failed mid-call). */
internal const val INTERRUPTED_TOOL_RESULT = "Interrupted: the run stopped before this tool call returned a result. It may " +
    "not have run, or may have run only partly. Check the current state before relying on it or repeating it."

/**
 * [messages] with every assistant tool call answered, which every provider requires before the next
 * request: a call with no result gets an [INTERRUPTED_TOOL_RESULT] error result, placed after the results its turn did
 * get, and a result that answers no call is dropped. Returns [messages] itself when nothing was wrong.
 *
 * A history breaks this way when a run is stopped or fails while tools are running. Before this was
 * enforced, such a conversation was saved as it stood, and every later message in it was refused with
 * "Missing tool response for tool_call_id(s)", so this also mends conversations saved in that state.
 */
internal fun pairToolResults(messages: List<LlmMessage>): List<LlmMessage> {
    var changed = false
    val out = ArrayList<LlmMessage>(messages.size)
    var i = 0
    while (i < messages.size) {
        val m = messages[i++]
        if (m.role == LlmRole.TOOL) {
            // A result with no call right before it.
            changed = true
            continue
        }
        out += m
        val calls = if (m.role == LlmRole.ASSISTANT) m.content.filterIsInstance<ContentPart.ToolUse>() else emptyList()
        if (calls.isEmpty()) continue
        val pending = calls.mapTo(LinkedHashSet()) { it.id }
        while (i < messages.size && messages[i].role == LlmRole.TOOL) {
            val results = messages[i++]
            val kept = results.content.filter { it is ContentPart.ToolResultPart && pending.remove(it.toolCallId) }
            if (kept.size != results.content.size) changed = true
            if (kept.isNotEmpty()) out += if (kept.size == results.content.size) results else results.copy(content = kept)
        }
        if (pending.isNotEmpty()) changed = true
        pending.forEach { out += LlmMessage.toolResult(it, INTERRUPTED_TOOL_RESULT, isError = true) }
    }
    return if (changed) out else messages
}

/**
 * [messages] made fit to continue on a different model or provider. Reasoning blocks and tool-call signatures are
 * dropped, since only the model that wrote them can read them. Tool-call ids are written afresh: Gemini's (made
 * from the tool's name) contain a `#` and repeat from turn to turn, and Anthropic refuses both.
 */
internal fun forAnotherModel(messages: List<LlmMessage>): List<LlmMessage> {
    var next = 0
    // An id is only unique within its own turn, so each new call replaces what the id stood for before.
    val ids = HashMap<String, String>()
    return messages.map { m ->
        m.copy(
            content = m.content.mapNotNull { part ->
                when (part) {
                    is ContentPart.Thinking -> null
                    is ContentPart.ToolUse -> {
                        val id = "call_${++next}"
                        ids[part.id] = id
                        part.copy(id = id, signature = null)
                    }
                    is ContentPart.ToolResultPart -> part.copy(toolCallId = ids[part.toolCallId] ?: part.toolCallId)
                    else -> part
                }
            },
        )
    }
}

/** [messages] with every image replaced by a short note, for a request that needs only the words. */
internal fun withoutImages(messages: List<LlmMessage>): List<LlmMessage> = messages.map { m ->
    if (m.content.none { it is ContentPart.Image || (it is ContentPart.ToolResultPart && it.images.isNotEmpty()) }) {
        return@map m
    }
    m.copy(
        content = m.content.map { part ->
            when {
                part is ContentPart.Image -> ContentPart.Text(IMAGE_LEFT_OUT)
                part is ContentPart.ToolResultPart && part.images.isNotEmpty() ->
                    part.copy(content = part.content + "\n" + IMAGE_LEFT_OUT, images = emptyList())
                else -> part
            }
        },
    )
}

private const val IMAGE_LEFT_OUT = "[An image was here.]"
