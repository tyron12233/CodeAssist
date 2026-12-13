package dev.ide.core.agent

import dev.ide.agent.AGENT_CONTEXT_EP
import dev.ide.agent.AGENT_TOOL_EP
import dev.ide.agent.AgentContextProvider
import dev.ide.agent.AgentTool
import dev.ide.agent.LLM_PROVIDER_EP
import dev.ide.agent.LlmClient
import dev.ide.agent.LlmModelInfo
import dev.ide.agent.LlmProvider
import dev.ide.agent.ProviderConfig
import dev.ide.agent.ProviderCredentials
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import dev.ide.platform.PluginId
import dev.ide.platform.impl.ExtensionRegistryImpl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PluginAgentExtensionsTest {
    private val registry = ExtensionRegistryImpl()
    private val plugins = PluginAgentExtensions { registry }
    private val ndk = PluginId("ndk")
    private val other = PluginId("other")

    private class Tool(name: String, val run: suspend () -> ToolExecutionResult = { ToolExecutionResult.ok("done") }) : AgentTool {
        override val spec = ToolSpec(name, "a tool", """{"type":"object","properties":{}}""")
        override suspend fun execute(args: ToolArgs): ToolExecutionResult = run()
    }

    private val noArgs = object : ToolArgs {
        override fun string(key: String) = error("none")
        override fun optString(key: String): String? = null
        override fun int(key: String) = error("none")
        override fun optInt(key: String): Int? = null
        override fun boolean(key: String) = error("none")
        override fun optBoolean(key: String): Boolean? = null
        override fun stringList(key: String): List<String> = emptyList()
        override fun raw() = "{}"
    }

    @Test
    fun onlyToolsWithAFreeValidNameAreOffered() {
        registry.register(AGENT_TOOL_EP, Tool("cmake_build"), ndk)
        registry.register(AGENT_TOOL_EP, Tool("read_file"), ndk)          // a built-in's name
        registry.register(AGENT_TOOL_EP, Tool("mcp__x__y"), ndk)          // looks like an MCP server's
        registry.register(AGENT_TOOL_EP, Tool("has space"), ndk)          // no provider accepts it
        registry.register(AGENT_TOOL_EP, Tool("cmake_build"), other)      // a second plugin, same name
        val offered = plugins.tools(setOf("read_file"))
        assertEquals(listOf("cmake_build"), offered.map { it.spec.name })
        assertEquals(ndk, (offered.single() as PluginAgentTool).plugin, "the first registration keeps the name")
        assertSame(offered.single(), plugins.tools(setOf("read_file")).single(), "one wrapper per tool")
    }

    @Test
    fun aToolThatThrowsAnswersTheModelWithAnErrorButStopStillStops() = runBlocking {
        registry.register(AGENT_TOOL_EP, Tool("broken") { error("toolchain missing") }, ndk)
        registry.register(AGENT_TOOL_EP, Tool("stopped") { throw CancellationException("stop") }, ndk)
        val (broken, stopped) = plugins.tools(emptySet())
        val result = broken.execute(noArgs)
        assertTrue(result.isError)
        assertTrue("ndk" in result.content && "toolchain missing" in result.content, result.content)
        assertFailsWith<CancellationException> { stopped.execute(noArgs) }
        Unit
    }

    @Test
    fun contextIsHeadedCutAndABrokenProviderAddsNothing() {
        registry.register(AGENT_CONTEXT_EP, object : AgentContextProvider {
            override fun instructions() = "Build with CMake." + "x".repeat(AgentContextProvider.MAX_CHARS)
            override fun turnContext() = "Device: Pixel 8"
        }, ndk)
        registry.register(AGENT_CONTEXT_EP, object : AgentContextProvider {
            override fun instructions(): String = error("boom")
            override fun turnContext(): String? = "  "
        }, other)
        val notes = plugins.instructions().single()
        assertTrue(notes.startsWith("Notes from the ndk plugin:\nBuild with CMake."), notes)
        assertEquals(AgentContextProvider.MAX_CHARS, notes.substringAfter('\n').length)
        assertEquals("From the ndk plugin:\nDevice: Pixel 8", plugins.turnContext())
    }

    @Test
    fun noContextMeansNull() {
        assertNull(plugins.turnContext())
        assertEquals(emptyList(), plugins.instructions())
    }

    private class Provider(override val id: String, override val credentials: ProviderCredentials = ProviderCredentials()) : LlmProvider {
        override val displayName = id
        override val models = listOf(LlmModelInfo("m", "M"))
        override val defaultModel = "m"
        override fun client(config: ProviderConfig): LlmClient = error("unused")
    }

    @Test
    fun providersCannotTakeAnIdTheIdeUses() {
        registry.register(LLM_PROVIDER_EP, Provider("anthropic"), ndk)
        registry.register(LLM_PROVIDER_EP, Provider("codeassist"), ndk)
        registry.register(LLM_PROVIDER_EP, Provider("ollama"), ndk)
        registry.register(LLM_PROVIDER_EP, Provider("ollama"), other)
        registry.register(LLM_PROVIDER_EP, Provider("corp", ProviderCredentials("sk-…", "https://example.com/keys")), ndk)
        val offered = plugins.providers(setOf("anthropic", "openai"))
        assertEquals(listOf("ollama", "corp"), offered.map { it.id })
        assertTrue(plugins.keyless(offered[0]), "no key hint and no key page: needs no key")
        assertTrue(!plugins.keyless(offered[1]))
    }
}
