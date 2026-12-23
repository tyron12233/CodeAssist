package dev.ide.agent.impl

import dev.ide.agent.ContentPart
import dev.ide.agent.LlmClient
import dev.ide.agent.LlmEffort
import dev.ide.agent.LlmMessage
import dev.ide.agent.LlmModelInfo
import dev.ide.agent.LlmProvider
import dev.ide.agent.ProviderCredentials
import dev.ide.agent.LlmRequest
import dev.ide.agent.LlmRole
import dev.ide.agent.LlmStreamEvent
import dev.ide.agent.ProviderConfig
import dev.ide.agent.StopReason
import dev.ide.agent.TokenUsage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The Anthropic Messages API provider. Maps the neutral request to `POST /v1/messages` with adaptive
 * thinking and tools, and decodes the content-block SSE stream into [LlmStreamEvent]s. Thinking blocks are
 * echoed back with their signatures on later turns, as the API requires when a turn also calls a tool.
 */
class AnthropicProvider(
    private val transport: LlmTransport,
    /** Sent with every request on top of the API's own headers (a proxy's capability flags). */
    private val extraHeaders: Map<String, String> = emptyMap(),
) : LlmProvider {
    override val id: String = "anthropic"
    override val displayName: String = "Anthropic (Claude)"
    override val credentials: ProviderCredentials = ProviderCredentials(keyPlaceholder = "sk-ant-...", keyUrl = "https://console.anthropic.com/settings/keys")
    override val models: List<LlmModelInfo> = listOf(
        LlmModelInfo("claude-opus-5", "Claude Opus 5", supportsThinking = true),
        LlmModelInfo("claude-opus-4-8", "Claude Opus 4.8", supportsThinking = true),
        LlmModelInfo("claude-sonnet-5", "Claude Sonnet 5", supportsThinking = true),
        LlmModelInfo("claude-haiku-4-5", "Claude Haiku 4.5", supportsThinking = false),
    )
    override val defaultModel: String = "claude-opus-5"
    override val managesContext: Boolean = true

    /**
     * Set once the API has refused this tool set's strict schemas as too large to compile. Strict mode is an
     * optimization (it saves the round trip a malformed call costs), so from then on the tools go out plain
     * rather than failing every request the same way.
     */
    @Volatile
    private var strictRefused = false

    /** Effort levels by model id, as the account's model list reported them ([listModels]). */
    private val listedEfforts = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    override fun effortLevels(model: String): List<String>? = listedEfforts[model] ?: AnthropicModels.effortLevels(model)

    override fun client(config: ProviderConfig): LlmClient = LlmClient { request ->
        flow {
            val strict = !strictRefused
            var refused = false
            stream(sseRequest(config, request, strict)).collect { event ->
                // The refusal arrives before anything else, so nothing of this attempt has reached the caller.
                if (strict && !refused && event is LlmStreamEvent.Failed && strictSchemaRefused(event.message)) {
                    refused = true
                } else if (!refused) {
                    emit(event)
                }
            }
            if (refused) {
                strictRefused = true
                emitAll(stream(sseRequest(config, request, strict = false)))
            }
        }
    }

    private fun sseRequest(config: ProviderConfig, request: LlmRequest, strict: Boolean): SseRequest {
        val base = config.baseUrl?.trimEnd('/') ?: DEFAULT_BASE
        return SseRequest(
            url = "$base/v1/messages",
            headers = buildMap {
                put("x-api-key", config.apiKey)
                put("anthropic-version", ANTHROPIC_VERSION)
                put("content-type", "application/json")
                betaHeader(request)?.let { put("anthropic-beta", it) }
                putAll(extraHeaders)
            },
            jsonBody = buildBody(request, strict),
            caCertificatePem = config.caCertificatePem,
        )
    }

    override suspend fun listModels(config: ProviderConfig): List<LlmModelInfo> = runCatching {
        val base = config.baseUrl?.trimEnd('/') ?: DEFAULT_BASE
        val body = transport.get(
            "$base/v1/models?limit=1000",
            mapOf("x-api-key" to config.apiKey, "anthropic-version" to ANTHROPIC_VERSION),
            config.caCertificatePem,
        )
        val data = AgentJson.parseToJsonElement(body).asObj()?.get("data").asArr() ?: return@runCatching models
        data.mapNotNull { it.asObj() }
            .mapNotNull { m ->
                val modelId = m["id"].asStr() ?: return@mapNotNull null
                AnthropicModels.listedEffort(m)?.let { listedEfforts[modelId] = it }
                LlmModelInfo(
                    modelId,
                    m["display_name"].asStr() ?: modelId,
                    supportsThinking = modelId.contains("opus") || modelId.contains("sonnet"),
                )
            }
            .ifEmpty { models }
    }.getOrDefault(models)

    private fun stream(sse: SseRequest): Flow<LlmStreamEvent> = flow {
        val decoder = AnthropicStreamDecoder()
        transport.sse(sse).collect { data -> decoder.decode(data).forEach { emit(it) } }
        if (!decoder.completed) {
            emit(LlmStreamEvent.Usage(decoder.usage()))
            emit(LlmStreamEvent.Completed(decoder.stopReason))
        }
    }.catch { e -> emit(LlmStreamEvent.Failed(e.message ?: "Anthropic stream error", e)) }

    private fun buildBody(request: LlmRequest, strict: Boolean): String = buildJsonObject {
        put("model", request.model)
        put("max_tokens", request.maxTokens)
        put("stream", true)
        // Prompt caching: the system prompt, the tool set, and the conversation prefix are re-sent verbatim
        // on every step of a turn, so a cache breakpoint on each lets the API bill them once and reuse them
        // (big token + latency win over a long agentic loop). Breakpoints on a prefix below the provider
        // minimum are simply ignored, so this never hurts.
        request.system?.takeIf { it.isNotBlank() }?.let { put("system", systemBlocks(it)) }
        if (request.thinking && AnthropicModels.adaptiveThinking(request.model)) {
            put("thinking", buildJsonObject { put("type", "adaptive") })
        }
        EffortLevels.fit(request.effort, effortLevels(request.model) ?: EffortLevels.LOW_TO_MAX)?.let { level ->
            put("output_config", buildJsonObject { put("effort", level) })
        }
        val toolsArray = toolBlocks(request.tools, request.webSearch, strict)
        if (toolsArray.isNotEmpty()) put("tools", toolsArray)
        put("context_management", contextManagement(request.webSearch))
        put("messages", cacheLastBlock(messages(request.messages, request.model)))
    }.toString()

    /**
     * Server-side trimming of a long conversation: once the prompt passes [CLEAR_TRIGGER_TOKENS], the oldest
     * tool results beyond the most recent [KEEP_TOOL_USES] are dropped before the model reads them.
     *
     * This does the job the host's own compactor would otherwise do, but against real token counts instead of a
     * character estimate. Clearing invalidates the cached prefix from the point it edits, which is why
     * `clear_at_least` is set: a clear only happens when it can free enough to be worth the re-write, rather
     * than nibbling away at the prefix and paying that cost repeatedly. Server tools are excluded — their
     * results are the model's own search output, not something it can re-fetch with a client tool call.
     */
    private fun contextManagement(webSearch: Boolean): JsonObject = buildJsonObject {
        put("edits", buildJsonArray {
            add(buildJsonObject {
                put("type", CLEAR_TOOL_USES)
                put("trigger", buildJsonObject { put("type", "input_tokens"); put("value", CLEAR_TRIGGER_TOKENS) })
                put("keep", buildJsonObject { put("type", "tool_uses"); put("value", KEEP_TOOL_USES) })
                put("clear_at_least", buildJsonObject { put("type", "input_tokens"); put("value", CLEAR_AT_LEAST_TOKENS) })
                if (webSearch) put("exclude_tools", buildJsonArray { add("web_search") })
            })
        })
    }

    /** The system prompt as a single cached text block, on the long TTL (see [ephemeral]). */
    private fun systemBlocks(text: String): JsonArray = buildJsonArray {
        add(buildJsonObject {
            put("type", "text")
            put("text", text)
            put("cache_control", ephemeral(LONG_TTL))
        })
    }

    /**
     * The tool declarations: the client tools, plus Anthropic's server-side `web_search` tool when
     * [webSearch] is on (the API runs the search itself and folds the results into the turn — the agent loop
     * never sees it as a client tool call, and the stream decoder simply ignores its `server_tool_use` /
     * `web_search_tool_result` blocks). A cache breakpoint on the last entry caches the whole tool block.
     */
    private fun toolBlocks(tools: List<dev.ide.agent.ToolSpec>, webSearch: Boolean, strictMode: Boolean): JsonArray {
        val blocks = ArrayList<JsonObject>(tools.size + 1)
        val strict = if (strictMode) strictToolNames(tools) else emptySet()
        tools.forEach { spec ->
            blocks += buildJsonObject {
                put("name", spec.name)
                put("description", spec.description)
                put("input_schema", AgentJson.parseToJsonElement(spec.parameters))
                // ToolSchemaBuilder already emits additionalProperties:false plus a required list, which is
                // what strict mode needs. It guarantees the arguments validate, so a malformed call can no
                // longer cost a whole extra round trip to discover and correct. Capped: see [strictToolNames].
                if (spec.name in strict) put("strict", true)
            }
        }
        if (webSearch) {
            blocks += buildJsonObject {
                put("type", WEB_SEARCH_TOOL)
                put("name", "web_search")
                put("max_uses", WEB_SEARCH_MAX_USES)
            }
        }
        if (blocks.isEmpty()) return JsonArray(emptyList())
        val last = JsonObject(blocks.last() + ("cache_control" to ephemeral(LONG_TTL)))
        return JsonArray(blocks.dropLast(1) + last)
    }

    /**
     * Marks the last content block of the last *non-system* message as a cache breakpoint, caching the
     * conversation prefix incrementally as it grows across tool rounds. A trailing mid-conversation system
     * message is skipped deliberately: it carries the per-turn operator state, so it is the one part of the
     * request that changes every turn — putting the breakpoint before it keeps the cached prefix stable.
     */
    private fun cacheLastBlock(messages: JsonArray): JsonArray {
        // The newest block that is not per-step operator state: not a system message, and not a folded
        // `<system-reminder>` (the fallback form of one). The reminder moves to the newest user turn on every step,
        // so a breakpoint on it would cache a prefix the next step no longer has, and every step would re-write
        // the whole conversation to the cache instead of reading it back.
        for (index in messages.indices.reversed()) {
            val msg = messages[index] as? JsonObject ?: continue
            if (msg["role"].asStr() == "system") continue
            val content = msg["content"] as? JsonArray ?: continue
            val target = content.indexOfLast { block -> !isReminder(block) }
            if (target < 0) continue
            val block = content[target] as? JsonObject ?: return messages
            val newContent = JsonArray(content.mapIndexed { i, b -> if (i == target) JsonObject(block + ("cache_control" to ephemeral())) else b })
            return JsonArray(messages.mapIndexed { i, m -> if (i == index) JsonObject(msg + ("content" to newContent)) else m })
        }
        return messages
    }

    private fun isReminder(block: kotlinx.serialization.json.JsonElement): Boolean =
        (block as? JsonObject)?.get("text").asStr()?.startsWith(REMINDER_OPEN) == true

    /**
     * A cache breakpoint. The default 5-minute TTL is right for the conversation tail, which is re-sent within
     * seconds on the next step of a turn. The system prompt and tool set instead take [LONG_TTL]: they are
     * identical across a whole session, and the gap between one user message and the next in an IDE is
     * routinely longer than five minutes (read the diff, run a build, come back), so on the short TTL the
     * expensive shared prefix would expire and be rewritten at full price every single message. The API
     * requires longer-TTL entries to precede shorter ones, which the tools -> system -> messages render order
     * already satisfies.
     */
    private fun ephemeral(ttl: String? = null): JsonObject = buildJsonObject {
        put("type", "ephemeral")
        ttl?.let { put("ttl", it) }
    }

    /**
     * The betas this request needs, comma-separated, or null for none. The 1-hour cache TTL is generally
     * available and deliberately NOT listed here — it is a plain `cache_control` field, and naming a retired
     * beta would fail the request outright.
     */
    private fun betaHeader(request: LlmRequest): String? {
        val betas = ArrayList<String>(2)
        betas += CONTEXT_MANAGEMENT_BETA
        // Let the model keep reasoning across tool calls within a turn (reasons about tool results, not only
        // up front) — the agentic-loop quality lever.
        if (request.thinking && AnthropicModels.adaptiveThinking(request.model)) betas += INTERLEAVED_THINKING_BETA
        return betas.joinToString(",").takeIf { it.isNotEmpty() }
    }

    /**
     * Whether the model accepts a `role: "system"` message inside `messages` — the operator channel that lets
     * per-turn state be refreshed without re-rendering the prompt ahead of the conversation. Unrecognized ids
     * (a proxy, a gateway, a model newer than this list) fall back to the `<system-reminder>` form, which every
     * model understands and which caches identically.
     */
    private fun modelSupportsSystemMessages(model: String): Boolean =
        SYSTEM_MESSAGE_MODELS.any { model.contains(it) }

    private fun messages(messages: List<LlmMessage>, model: String): JsonArray {
        val out = ArrayList<JsonObject>(messages.size)
        var i = 0
        while (i < messages.size) {
            val m = messages[i]
            when (m.role) {
                LlmRole.SYSTEM -> {
                    // The API takes a mid-conversation system message only as the last entry or before the
                    // model's turn. One left before a user message (its turn failed) is folded into the user
                    // turn ahead of it instead, which renders the same way on every request.
                    val next = messages.getOrNull(i + 1)?.role
                    val standalone = next == null || next == LlmRole.ASSISTANT
                    addSystemMessage(out, plainText(m.content), model, standalone)
                    i++
                }
                LlmRole.USER -> {
                    out += buildJsonObject { put("role", "user"); put("content", userContent(m.content)) }
                    i++
                }
                LlmRole.ASSISTANT -> {
                    out += buildJsonObject { put("role", "assistant"); put("content", assistantContent(m.content)) }
                    i++
                }
                LlmRole.TOOL -> {
                    // Anthropic carries tool results as tool_result blocks inside a single user message.
                    val results = ArrayList<ContentPart.ToolResultPart>()
                    while (i < messages.size && messages[i].role == LlmRole.TOOL) {
                        messages[i].content.forEach { if (it is ContentPart.ToolResultPart) results += it }
                        i++
                    }
                    out += buildJsonObject {
                        put("role", "user")
                        put("content", buildJsonArray {
                            results.forEach { r ->
                                add(buildJsonObject {
                                    put("type", "tool_result")
                                    put("tool_use_id", r.toolCallId)
                                    if (r.images.isEmpty()) {
                                        put("content", r.content)
                                    } else {
                                        // A tool_result may carry images alongside its text.
                                        put("content", buildJsonArray {
                                            add(buildJsonObject { put("type", "text"); put("text", r.content) })
                                            r.images.forEach { add(imageBlock(it)) }
                                        })
                                    }
                                    if (r.isError) put("is_error", true)
                                })
                            }
                        })
                    }
                }
            }
        }
        return JsonArray(out)
    }

    /**
     * Renders a mid-conversation operator instruction. On a model that supports the `role: "system"` channel
     * it goes in as its own message, which the API renders after the cached history; elsewhere it is folded
     * into the preceding user turn as a `<system-reminder>` text block, which occupies the same position in
     * the prompt and so caches the same way.
     */
    private fun addSystemMessage(out: MutableList<JsonObject>, text: String, model: String, standalone: Boolean = true) {
        if (text.isBlank()) return
        if (standalone && modelSupportsSystemMessages(model)) {
            out += buildJsonObject { put("role", "system"); put("content", text) }
            return
        }
        val reminder = buildJsonObject {
            put("type", "text")
            put("text", "$REMINDER_OPEN\n$text\n</system-reminder>")
        }
        val last = out.lastOrNull()
        val lastContent = last?.get("content") as? JsonArray
        if (last != null && last["role"].asStr() == "user" && lastContent != null) {
            out[out.size - 1] = JsonObject(last + ("content" to JsonArray(lastContent + reminder)))
        } else {
            out += buildJsonObject { put("role", "user"); put("content", JsonArray(listOf(reminder))) }
        }
    }

    private fun plainText(parts: List<ContentPart>): String =
        parts.filterIsInstance<ContentPart.Text>().joinToString("\n") { it.text }

    private fun userContent(parts: List<ContentPart>): JsonArray = buildJsonArray {
        parts.forEach { p ->
            when (p) {
                is ContentPart.Text -> add(buildJsonObject { put("type", "text"); put("text", p.text) })
                is ContentPart.Image -> add(imageBlock(p))
                else -> Unit
            }
        }
    }

    private fun imageBlock(image: ContentPart.Image): JsonObject = buildJsonObject {
        put("type", "image")
        put("source", buildJsonObject {
            put("type", "base64")
            put("media_type", image.mediaType)
            put("data", image.data)
        })
    }

    private fun assistantContent(parts: List<ContentPart>): JsonArray = buildJsonArray {
        // Thinking blocks must precede tool_use and be echoed unchanged (signature included).
        parts.forEach { p ->
            if (p is ContentPart.Thinking) add(buildJsonObject {
                put("type", "thinking")
                put("thinking", p.text)
                p.signature?.let { put("signature", it) }
            })
        }
        parts.forEach { p ->
            when (p) {
                is ContentPart.Text -> if (p.text.isNotEmpty()) {
                    add(buildJsonObject { put("type", "text"); put("text", p.text) })
                }
                is ContentPart.ToolUse -> add(buildJsonObject {
                    put("type", "tool_use")
                    put("id", p.id)
                    put("name", p.name)
                    put("input", AgentJson.parseToJsonElement(p.arguments.ifBlank { "{}" }))
                })
                else -> Unit
            }
        }
    }

    companion object {
        const val DEFAULT_BASE = "https://api.anthropic.com"

        /** The opening tag of a folded operator instruction (see [addSystemMessage]). */
        private const val REMINDER_OPEN = "<system-reminder>"

        /** The API refuses a request with more strict tools than this ("Too many strict tools"). */
        const val MAX_STRICT_TOOLS = 20

        /**
         * The optional parameters allowed across all strict tools together. The API's own ceiling is 24, but it
         * also refuses a tool set whose compiled grammar is too large ("The compiled grammar is too large"), and
         * each optional parameter roughly doubles part of that grammar, so the real ceiling is lower and depends
         * on the whole set. This stays well under it.
         */
        const val MAX_STRICT_OPTIONAL_PARAMS = 8

        /**
         * The tools to mark strict: the ones taking the most arguments, where a malformed call is most likely and
         * costs a whole round trip to correct, for as long as they fit the API's limits ([MAX_STRICT_TOOLS] tools,
         * [MAX_STRICT_OPTIONAL_PARAMS] optional parameters between them). A tool that would not fit is skipped,
         * not the rest. A tool with no arguments gains nothing from strict mode. Ties keep their order, so the
         * choice (and the cached tool prefix) is the same on every request.
         */
        internal fun strictToolNames(tools: List<dev.ide.agent.ToolSpec>): Set<String> {
            val chosen = LinkedHashSet<String>()
            var optional = 0
            tools.withIndex()
                // Only schemas written for strict mode (every object closed with additionalProperties:false, as
                // ToolSchemaBuilder emits). A third-party schema (an MCP server's) that is not would fail the request.
                .filter { strictCompatible(it.value) }
                .sortedWith(compareByDescending<IndexedValue<dev.ide.agent.ToolSpec>> { argumentCount(it.value) }.thenBy { it.index })
                .forEach { (_, spec) ->
                    if (chosen.size == MAX_STRICT_TOOLS) return@forEach
                    val cost = optionalCount(spec)
                    if (optional + cost > MAX_STRICT_OPTIONAL_PARAMS) return@forEach
                    optional += cost
                    chosen += spec.name
                }
            return chosen
        }

        /** Whether [message] is the API refusing the strict schemas themselves, as opposed to the request. */
        internal fun strictSchemaRefused(message: String): Boolean {
            val m = message.lowercase()
            return "compiled grammar" in m || "too complex for compilation" in m ||
                "strict tools" in m || "optional parameters" in m || "union types" in m
        }

        /** Every optional parameter in the schema, nested ones included: a property its object does not require. */
        private fun optionalCount(spec: dev.ide.agent.ToolSpec): Int = runCatching {
            optionalIn(AgentJson.parseToJsonElement(spec.parameters))
        }.getOrDefault(Int.MAX_VALUE / 2)

        private fun optionalIn(el: kotlinx.serialization.json.JsonElement): Int = when (el) {
            is JsonObject -> {
                val props = el["properties"] as? JsonObject
                val required = (el["required"] as? JsonArray)
                    ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }?.toSet().orEmpty()
                (props?.keys?.count { it !in required } ?: 0) + el.values.sumOf(::optionalIn)
            }
            is JsonArray -> el.sumOf(::optionalIn)
            else -> 0
        }

        private fun strictCompatible(spec: dev.ide.agent.ToolSpec): Boolean = runCatching {
            closedObjects(AgentJson.parseToJsonElement(spec.parameters))
        }.getOrDefault(false)

        private fun closedObjects(el: kotlinx.serialization.json.JsonElement): Boolean = when (el) {
            is JsonObject -> {
                val isObject = "properties" in el || (el["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "object"
                val closed = !isObject || (el["additionalProperties"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "false"
                closed && el.values.all(::closedObjects)
            }
            is JsonArray -> el.all(::closedObjects)
            else -> true
        }

        private fun argumentCount(spec: dev.ide.agent.ToolSpec): Int = runCatching {
            AgentJson.parseToJsonElement(spec.parameters).asObj()?.get("properties").asObj()?.size ?: 0
        }.getOrDefault(0)
        const val ANTHROPIC_VERSION = "2023-06-01"
        const val INTERLEAVED_THINKING_BETA = "interleaved-thinking-2025-05-14"

        /** Required for the `context_management` field below. */
        const val CONTEXT_MANAGEMENT_BETA = "context-management-2025-06-27"
        const val CLEAR_TOOL_USES = "clear_tool_uses_20250919"

        /** Prompt size at which the server starts dropping stale tool results. */
        const val CLEAR_TRIGGER_TOKENS = 100_000

        /** Recent tool use/result pairs always kept — the model's active working set. */
        const val KEEP_TOOL_USES = 4

        /** A clear must free at least this much, so it is worth the cache re-write it forces. */
        const val CLEAR_AT_LEAST_TOKENS = 20_000


        /** The long cache TTL, used for the system prompt and tool set (see `ephemeral`). */
        const val LONG_TTL = "1h"

        /** Model-id fragments whose models accept a `role: "system"` message inside `messages`. */
        val SYSTEM_MESSAGE_MODELS = listOf("opus-5", "opus-4-8", "fable-5", "mythos-5", "sonnet-5-5", "haiku-5-5")

        /** Anthropic's server-side web-search tool (GA; no beta header required). */
        const val WEB_SEARCH_TOOL = "web_search_20250305"
        const val WEB_SEARCH_MAX_USES = 5
    }
}

/** Stateful decoder for Anthropic's content-block SSE stream. One instance per request. */
internal class AnthropicStreamDecoder {
    private class Block(val kind: String) {
        var id: String = ""
        var name: String = ""
        val args = StringBuilder()
        val thinking = StringBuilder()
        var signature: String? = null
    }

    private val blocks = HashMap<Int, Block>()
    private var inputTokens = 0
    private var outputTokens = 0
    private var cacheReadTokens = 0
    private var cacheWriteTokens = 0
    var stopReason: StopReason = StopReason.END_TURN
        private set
    var completed: Boolean = false
        private set

    fun usage(): TokenUsage = TokenUsage(inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens)

    fun decode(data: String): List<LlmStreamEvent> {
        val json = runCatching { AgentJson.parseToJsonElement(data).asObj() }.getOrNull() ?: return emptyList()
        val out = ArrayList<LlmStreamEvent>(2)
        when (json["type"].asStr()) {
            // Anthropic reports input_tokens as the UNCACHED remainder, with the cache hit and write counted
            // separately — so the three are already disjoint and need no normalization.
            "message_start" -> json["message"].asObj()?.get("usage").asObj()?.let { usage ->
                usage["input_tokens"].asInt()?.let { inputTokens = it }
                usage["cache_read_input_tokens"].asInt()?.let { cacheReadTokens = it }
                usage["cache_creation_input_tokens"].asInt()?.let { cacheWriteTokens = it }
            }

            "content_block_start" -> {
                val idx = json["index"].asInt() ?: return out
                val cb = json["content_block"].asObj() ?: return out
                val block = Block(cb["type"].asStr() ?: "text")
                if (block.kind == "tool_use") {
                    block.id = cb["id"].asStr().orEmpty()
                    block.name = cb["name"].asStr().orEmpty()
                    out += LlmStreamEvent.ToolCallStarted(block.id, block.name)
                }
                blocks[idx] = block
            }

            "content_block_delta" -> {
                val idx = json["index"].asInt() ?: return out
                val delta = json["delta"].asObj() ?: return out
                when (delta["type"].asStr()) {
                    "text_delta" -> delta["text"].asStr()?.let { out += LlmStreamEvent.TextDelta(it) }
                    "thinking_delta" -> delta["thinking"].asStr()?.let {
                        blocks[idx]?.thinking?.append(it)
                        out += LlmStreamEvent.ThinkingDelta(it)
                    }
                    "signature_delta" -> delta["signature"].asStr()?.let {
                        val block = blocks[idx] ?: return@let
                        block.signature = (block.signature ?: "") + it
                    }
                    "input_json_delta" -> delta["partial_json"].asStr()?.let { frag ->
                        val block = blocks[idx]
                        if (block != null) {
                            block.args.append(frag)
                            out += LlmStreamEvent.ToolCallArgsDelta(block.id, frag)
                        }
                    }
                }
            }

            "content_block_stop" -> {
                val idx = json["index"].asInt() ?: return out
                val block = blocks[idx]
                when (block?.kind) {
                    "tool_use" -> out += LlmStreamEvent.ToolCallCompleted(block.id, block.name, block.args.toString())
                    "thinking" -> if (block.thinking.isNotEmpty()) {
                        out += LlmStreamEvent.ThinkingCompleted(block.thinking.toString(), block.signature)
                    }
                    else -> Unit
                }
            }

            "message_delta" -> {
                json["delta"].asObj()?.get("stop_reason").asStr()?.let { stopReason = mapStop(it) }
                json["usage"].asObj()?.get("output_tokens").asInt()?.let { outputTokens = it }
            }

            "message_stop" -> {
                completed = true
                out += LlmStreamEvent.Usage(usage())
                out += LlmStreamEvent.Completed(stopReason)
            }

            "error" -> {
                // Anthropic reports an overload or rate limit mid-stream as an `error` event; the classified cause
                // lets the loop wait out a rate limit instead of ending the turn.
                val parsed = LlmErrors.parseErrorObj(null, json["error"].asObj(), null)
                out += LlmStreamEvent.Failed(
                    parsed.message,
                    LlmHttpException(parsed.message, null, parsed.retryAfterMs, parsed.retryable, kind = parsed.kind, quota = parsed.quota),
                )
            }
        }
        return out
    }

    private fun mapStop(s: String): StopReason = when (s) {
        "end_turn" -> StopReason.END_TURN
        "tool_use" -> StopReason.TOOL_USE
        "max_tokens" -> StopReason.MAX_TOKENS
        "stop_sequence" -> StopReason.STOP_SEQUENCE
        "refusal" -> StopReason.REFUSAL
        else -> StopReason.END_TURN
    }
}

/** What each Claude model takes for `output_config.effort`, for when the model list has not been read. */
internal object AnthropicModels {
    /**
     * `none` and `minimal` have no counterpart here, so [EffortLevels.fit] turns them into `low` rather than
     * switching thinking off: disabled thinking on this family has documented failure modes in a tool loop, where
     * the model can write a tool call into its visible text and the call simply never runs. Null for a model this
     * does not know, which newer ones are; those have all taken every level.
     */
    fun effortLevels(model: String): List<String>? {
        val id = model.substringAfterLast('/')
        return when {
            NO_EFFORT.any { id.startsWith(it) } -> emptyList()
            id.startsWith("claude-opus-4-5") -> EffortLevels.LOW_TO_HIGH
            id.startsWith("claude-opus-4-6") || id.startsWith("claude-sonnet-4-6") -> EffortLevels.LOW_TO_HIGH + LlmEffort.MAX
            id.startsWith("claude-") -> EffortLevels.LOW_TO_MAX
            else -> null
        }
    }

    /** Whether [model] takes `thinking: adaptive`; Opus 4.5 and everything before it wants a token budget. */
    fun adaptiveThinking(model: String): Boolean {
        val id = model.substringAfterLast('/')
        return NO_EFFORT.none { id.startsWith(it) } && !id.startsWith("claude-opus-4-5")
    }

    /** `capabilities.effort` of one entry of `GET /v1/models`, or null when the entry does not carry it. */
    fun listedEffort(model: JsonObject): List<String>? {
        val effort = model["capabilities"].asObj()?.get("effort").asObj() ?: return null
        if (!supported(effort)) return emptyList()
        return EffortLevels.ordered(effort.keys.filter { key -> effort[key].asObj()?.let(::supported) == true })
            .ifEmpty { null }
    }

    private fun supported(o: JsonObject): Boolean = o["supported"].toString() == "true"

    /** The models that answer an effort level with a 400. */
    private val NO_EFFORT = listOf(
        "claude-haiku-4", "claude-sonnet-4-5", "claude-sonnet-4-2", "claude-sonnet-4-0", "claude-opus-4-1",
        "claude-opus-4-2", "claude-opus-4-0", "claude-3",
    )
}
