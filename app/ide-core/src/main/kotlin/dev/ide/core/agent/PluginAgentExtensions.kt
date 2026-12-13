package dev.ide.core.agent

import dev.ide.agent.AGENT_CONTEXT_EP
import dev.ide.agent.AGENT_TOOL_EP
import dev.ide.agent.AgentContextProvider
import dev.ide.agent.AgentTool
import dev.ide.agent.FileChange
import dev.ide.agent.LLM_PROVIDER_EP
import dev.ide.agent.LlmProvider
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import dev.ide.platform.ExtensionRegistry
import dev.ide.platform.PluginId
import dev.ide.platform.log.Log
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * What plugins add to the agent through [AGENT_TOOL_EP], [AGENT_CONTEXT_EP] and [LLM_PROVIDER_EP], read fresh on
 * every call so a plugin installed or removed while a chat is open is reflected from its next step.
 *
 * Everything a plugin hands over is held at arm's length: a tool's failure becomes an error result, a context
 * provider that throws adds nothing, and a name or id that would shadow the IDE's own is left out.
 */
internal class PluginAgentExtensions(private val registry: () -> ExtensionRegistry?) {
    private val log = Log.logger("ide.agent.plugins")

    /** Names and ids already reported as left out, so a refused contribution is logged once, not per request. */
    private val reported = ConcurrentHashMap.newKeySet<String>()

    /** One wrapper per contributed tool, so [AgentBackend]'s find and list hand out the same instance. */
    private val wrappers = Collections.synchronizedMap(WeakHashMap<AgentTool, PluginAgentTool>())

    /** The plugins' tools, minus any whose name is invalid, in [taken] or contributed twice. */
    fun tools(taken: Set<String>): List<AgentTool> {
        val contributions = registry()?.contributions(AGENT_TOOL_EP).orEmpty()
        if (contributions.isEmpty()) return emptyList()
        val seen = HashSet(taken)
        return contributions.mapNotNull { (tool, plugin) ->
            val name = runCatching { tool.spec.name }.getOrNull()
            when {
                name == null || !TOOL_NAME.matches(name) || name.startsWith(MCP_PREFIX) ->
                    refuse("tool:$plugin:$name", "agent tool '$name' from ${plugin.value} has an invalid name; it is not offered")
                !seen.add(name) ->
                    refuse("tool:$plugin:$name", "agent tool '$name' from ${plugin.value} reuses a name already offered; it is not offered")
                else -> wrappers.getOrPut(tool) { PluginAgentTool(tool, plugin) }
            }
        }
    }

    /** Each plugin's [AgentContextProvider.instructions], headed with its plugin, for the stable prompt. */
    fun instructions(): List<String> = contexts { it.instructions() }
        .map { (plugin, text) -> "Notes from the ${plugin.value} plugin:\n$text" }

    /** Every plugin's [AgentContextProvider.turnContext], joined, or null when none has anything to say. */
    fun turnContext(): String? = contexts { it.turnContext() }
        .joinToString("\n\n") { (plugin, text) -> "From the ${plugin.value} plugin:\n$text" }
        .ifBlank { null }

    /** The plugins' providers, minus any whose id is reserved, in [taken] or contributed twice. */
    fun providers(taken: Set<String>): List<LlmProvider> {
        val contributions = registry()?.contributions(LLM_PROVIDER_EP).orEmpty()
        if (contributions.isEmpty()) return emptyList()
        val seen = HashSet<String>(taken).apply { addAll(RESERVED_PROVIDER_IDS) }
        val out = ArrayList<LlmProvider>()
        for ((provider, plugin) in contributions) {
            val id = runCatching { provider.id }.getOrNull()
            if (id.isNullOrBlank() || id in seen || !PROVIDER_ID.matches(id)) {
                refuse<Unit>("provider:$plugin:$id", "model provider '$id' from ${plugin.value} uses a reserved or taken id; it is not offered")
                continue
            }
            seen += id
            out += provider
        }
        return out
    }

    /** Whether [provider] said it needs no key: both halves of its [LlmProvider.credentials] are empty. */
    fun keyless(provider: LlmProvider): Boolean = runCatching {
        provider.credentials.let { it.keyPlaceholder.isBlank() && it.keyUrl.isNullOrBlank() }
    }.getOrDefault(false)

    private fun contexts(read: (AgentContextProvider) -> String?): List<Pair<PluginId, String>> =
        registry()?.contributions(AGENT_CONTEXT_EP).orEmpty().mapNotNull { (provider, plugin) ->
            val text = try {
                read(provider)
            } catch (e: Exception) {
                if (reported.add("context:$plugin")) log.warn("agent context from ${plugin.value} failed", e)
                null
            }
            text?.trim()?.takeIf { it.isNotEmpty() }?.take(AgentContextProvider.MAX_CHARS)?.let { plugin to it }
        }

    private fun <T> refuse(key: String, message: String): T? {
        if (reported.add(key)) log.warn(message)
        return null
    }

    companion object {
        /** What every provider accepts as a function name. */
        val TOOL_NAME = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val PROVIDER_ID = Regex("^[A-Za-z0-9_.-]{1,64}$")
        private const val MCP_PREFIX = "mcp__"

        /** Ids the IDE uses or has used for its own providers, taken whether or not this build offers them. */
        val RESERVED_PROVIDER_IDS = setOf("codeassist", "anthropic", "openai", "gemini", "openrouter", "gateway", "antigravity")
    }
}

/**
 * A plugin's [AgentTool] as the agent loop sees it: the same spec and gate, but an exception from the plugin's code
 * is the model's error result rather than the end of the turn. Cancellation passes through, so Stop still stops.
 */
internal class PluginAgentTool(private val delegate: AgentTool, val plugin: PluginId) : AgentTool {
    override val spec: ToolSpec = delegate.spec
    override val mutating: Boolean = runCatching { delegate.mutating }.getOrDefault(true)

    override fun summarize(args: ToolArgs): String =
        runCatching { delegate.summarize(args) }.getOrDefault(spec.name)

    override suspend fun preview(args: ToolArgs): List<FileChange> = try {
        delegate.preview(args)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    override suspend fun execute(args: ToolArgs): ToolExecutionResult = try {
        delegate.execute(args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ToolExecutionResult.error("The ${plugin.value} plugin's ${spec.name} tool failed: ${e.message ?: e.javaClass.simpleName}")
    }
}
