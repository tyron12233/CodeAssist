package dev.ide.agent.impl

import dev.ide.agent.AgentTool
import dev.ide.agent.AllowAllGate
import dev.ide.agent.LlmClient
import dev.ide.agent.LlmRequest
import dev.ide.agent.LlmStreamEvent
import dev.ide.agent.SimpleToolRegistry
import dev.ide.agent.StopReason
import dev.ide.agent.TokenUsage
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubAgentToolsTest {
    private fun tool(name: String, mutates: Boolean) = object : AgentTool {
        override val spec = ToolSpec(name, name, "{}")
        override val mutating = mutates
        override suspend fun execute(args: ToolArgs) = ToolExecutionResult.ok("ran $name")
    }

    private val all = listOf("read_file" to false, "edit_file" to true, "ask_user" to false, "write_memory" to false, "todo_write" to false)
        .map { (n, m) -> tool(n, m) }

    private val requests = ArrayList<LlmRequest>()
    private var used = TokenUsage()

    private fun helpers(client: LlmClient): List<AgentTool> {
        lateinit var made: List<AgentTool>
        made = SubAgentTools({ all + made }, { tools, section ->
            AgentLoop(client, "m", SimpleToolRegistry(tools), AllowAllGate, { section })
        }, { used += it }).tools
        return made
    }

    private fun args() = JsonToolArgs(JsonObject(mapOf("title" to JsonPrimitive("t"), "prompt" to JsonPrimitive("find it"))))

    private val readsThenAnswers = LlmClient { request ->
        requests += request
        flow {
            if (requests.size == 1) {
                emit(LlmStreamEvent.TextDelta("let me look"))
                emit(LlmStreamEvent.ToolCallCompleted("1", "read_file", "{}"))
                emit(LlmStreamEvent.Usage(TokenUsage(10, 1)))
                emit(LlmStreamEvent.Completed(StopReason.TOOL_USE))
            } else {
                emit(LlmStreamEvent.TextDelta("it is in A.kt:3"))
                emit(LlmStreamEvent.Usage(TokenUsage(20, 2)))
                emit(LlmStreamEvent.Completed(StopReason.END_TURN))
            }
        }
    }

    @Test
    fun researchReadsAndReturnsOnlyItsAnswer() {
        val result = runBlocking { helpers(readsThenAnswers).first { it.spec.name == "research" }.execute(args()) }
        assertFalse(result.isError)
        assertEquals("it is in A.kt:3", result.content)
        assertEquals(listOf("read_file"), requests.first().tools.map { it.name })
        assertEquals(30, used.inputTokens)
        assertEquals(3, used.outputTokens)
    }

    @Test
    fun aDelegatedTaskCanEditButNotAskOrDelegate() {
        val tool = helpers(readsThenAnswers).first { it.spec.name == "delegate_task" }
        assertTrue(tool.mutating)
        runBlocking { tool.execute(args()) }
        assertEquals(listOf("read_file", "edit_file", "write_memory"), requests.first().tools.map { it.name })
    }

    @Test
    fun aFailureIsReportedAsOne() {
        val failing = LlmClient { flow { emit(LlmStreamEvent.Failed("no credit")) } }
        val result = runBlocking { helpers(failing).first().execute(args()) }
        assertTrue(result.isError && "no credit" in result.content, result.content)
    }
}
