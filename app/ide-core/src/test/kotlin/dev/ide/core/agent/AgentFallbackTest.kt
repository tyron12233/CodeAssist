package dev.ide.core.agent

import dev.ide.core.IdeServicesBackend
import dev.ide.core.project.ProjectManager
import dev.ide.testkit.withTempDir
import dev.ide.ui.backend.UiAgentFallback
import dev.ide.ui.backend.UiAgentMessage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The chat over a local OpenAI-compatible server whose answers depend on the model asked for. */
class AgentFallbackTest {
    private fun answer(text: String) = 200 to
        """data: {"choices":[{"delta":{"content":"$text"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"

    private fun chat(respond: (body: String) -> Pair<Int, String>, block: suspend (IdeServicesBackend, LocalServer) -> Unit) =
        withTempDir("agent-fallback") { root ->
            val manager = ProjectManager.desktop(root.resolve("projects"))
            manager.create("java-console", mapOf("name" to "Fallback", "packageName" to "com.acme.fb")).use { ide ->
                LocalServer { _, _, body -> respond(body) }.use { server ->
                    val backend = IdeServicesBackend(ide, manager)
                    backend.agent.selectProvider("gateway")
                    backend.agent.setGateway(server.url, "main", "")
                    runBlocking { block(backend, server) }
                }
            }
        }

    private suspend fun ask(backend: IdeServicesBackend, text: String): List<UiAgentMessage> {
        val before = backend.agent.chatState.value.messages.size
        backend.agent.send(text)
        return withTimeout(60_000) { backend.agent.chatState.first { it.messages.size > before + 1 && !it.busy } }.messages.drop(before)
    }

    private fun model(body: String) = Regex("\"model\":\"([^\"]+)\"").find(body)?.groupValues?.get(1)

    @Test
    fun `the next model carries on, and the first comes back when the user changes something`() {
        var mainWorks = false
        chat({ body ->
            if (model(body) == "main" && !mainWorks) 402 to """{"error":{"message":"requires more credits"}}"""
            else answer("from ${model(body)}")
        }) { backend, _ ->
            backend.agent.setFallbacks(listOf(UiAgentFallback("anthropic", "claude-opus-5-6"), UiAgentFallback("gateway", "spare")))
            val first = ask(backend, "hello")
            val note = first.mapNotNull { it.modelSwitch }.single()
            // Anthropic is listed first but has no key, so it is passed over.
            assertTrue("main" in note.from && "spare" in note.to && note.reason == "QUOTA", "$note")
            assertEquals("from spare", first.last().text)
            assertTrue(first.none { it.isError })
            assertEquals("main", backend.agent.config().gatewayModel, "the user's choice is not changed")

            // Still sitting out, so the next message does not try it again.
            val second = ask(backend, "again")
            assertTrue(second.none { it.modelSwitch != null } && second.last().text == "from spare", "$second")

            mainWorks = true
            backend.agent.setGateway(backend.agent.config().gatewayBaseUrl, "main", "")
            val third = ask(backend, "and now")
            assertEquals("", third.mapNotNull { it.modelSwitch }.single().reason)
            assertEquals("from main", third.last().text)
        }
    }

    @Test
    fun `with no model left the failure is shown once`() = chat({ 402 to """{"error":{"message":"requires more credits"}}""" }) { backend, server ->
        backend.agent.setFallbacks(listOf(UiAgentFallback("gateway", "spare")))
        val messages = ask(backend, "hello")
        assertEquals(1, messages.count { it.isError })
        assertEquals(2, server.requests.count { "completions" in it })
    }

    @Test
    fun `a bad request stays with the model it was sent to`() = chat({ 400 to """{"error":{"message":"bad field"}}""" }) { backend, _ ->
        backend.agent.setFallbacks(listOf(UiAgentFallback("gateway", "spare")))
        val messages = ask(backend, "hello")
        assertTrue(messages.any { it.isError } && messages.none { it.modelSwitch != null })
    }

    @Test
    fun `a reasoning level belongs to the model it was picked for`() {
        val sent = java.util.Collections.synchronizedList(ArrayList<String>())
        chat({ sent += it; answer("ok") }) { backend, _ ->
            val agent = backend.agent
            assertTrue("high" in agent.config().effortLevels)
            agent.setReasoningEffort("high")
            assertEquals("high", agent.config().effort)
            ask(backend, "hello")
            assertTrue("\"reasoning_effort\":\"high\"" in sent.last(), sent.last().take(300))
            agent.setGateway(agent.config().gatewayBaseUrl, "other", "")
            assertEquals("", agent.config().effort)
            ask(backend, "hello")
            assertTrue("reasoning_effort" !in sent.last())
        }
    }

    @Test
    fun `a helper answers on its own model and its tokens count`() {
        val sent = java.util.Collections.synchronizedList(ArrayList<String>())
        fun usage(input: Int) = """data: {"choices":[],"usage":{"prompt_tokens":$input,"completion_tokens":1}}""" + "\n\n"
        chat({ body ->
            sent += body
            when {
                model(body) == "cheap" -> 200 to usage(100) + answer("the answer is 42").second
                "the answer is 42" in body -> 200 to usage(20) + answer("done").second
                else -> 200 to usage(10) +
                    """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"research","arguments":"{\"title\":\"t\",\"prompt\":\"look\"}"}}]},"finish_reason":"tool_calls"}]}""" +
                    "\n\ndata: [DONE]\n\n"
            }
        }) { backend, _ ->
            backend.settings.setSetting("ai", "helperModel", "cheap")
            val reply = ask(backend, "hello").last()
            assertEquals("done", reply.text)
            assertEquals(listOf("main", "cheap", "main"), sent.map { model(it) })
            assertEquals(
                setOf(
                    "read_file", "list_dir", "search_text", "find_symbol", "get_diagnostics", "project_overview",
                    "go_to_definition", "find_references", "project_diagnostics", "list_quick_fixes", "list_tasks",
                    "search_dependency", "read_memory", "web_fetch", "screenshot_preview", "view_image",
                    "list_module_types", "git_info", "github_read", "debug_inspect",
                ),
                Regex(""""function":\{"name":"([a-z_]+)"""").findAll(sent[1]).map { it.groupValues[1] }.toSet(),
                "research only reads",
            )
            assertEquals(130, reply.usage?.input)
        }
    }

    private val callsATool = """data: {"choices":[{"delta":{"content":"looking"}}]}""" + "\n\n" +
        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"list_dir","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""" +
        "\n\ndata: [DONE]\n\n"

    @Test
    fun `a failure after a tool call carries the call and its result to the next model`() {
        val sent = java.util.Collections.synchronizedList(ArrayList<String>())
        chat({ body ->
            sent += body
            when {
                model(body) == "spare" -> answer("finished")
                sent.size == 1 -> 200 to callsATool
                else -> 402 to """{"error":{"message":"requires more credits"}}"""
            }
        }) { backend, _ ->
            backend.agent.setFallbacks(listOf(UiAgentFallback("gateway", "spare")))
            val messages = ask(backend, "hello there")
            assertEquals(1, messages.count { it.modelSwitch != null })
            assertTrue(messages.none { it.isError } && messages.last().text.endsWith("finished"), "$messages")
            val last = sent.last()
            assertEquals("spare", model(last))
            assertEquals(1, Regex("hello there").findAll(last).count(), "the user's message goes once")
            assertTrue("\"list_dir\"" in last && "\"role\":\"tool\"" in last && "Interrupted" !in last, last.take(400))
        }
    }

    @Test
    fun `an answer that breaks off is not started over on another model`() = chat({ body ->
        if (model(body) == "spare") answer("from spare")
        else 200 to """data: {"choices":[{"delta":{"content":"half an ans"}}]}""" + "\n\n" +
            """data: {"error":{"message":"server overloaded","code":503}}""" + "\n\n"
    }) { backend, _ ->
        backend.agent.setFallbacks(listOf(UiAgentFallback("gateway", "spare")))
        val messages = ask(backend, "hello")
        assertTrue(messages.none { it.modelSwitch != null || "from spare" in it.text }, "$messages")
        assertEquals(1, messages.count { it.isError })
    }
}
