package dev.ide.agent.impl

import dev.ide.agent.AgentEvent
import dev.ide.agent.AgentEventSink
import dev.ide.agent.AgentTool
import dev.ide.agent.TokenUsage
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import dev.ide.agent.ToolSpec
import dev.ide.agent.toolSchema
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Helpers: a tool call that runs a conversation of its own and returns only its answer, so a wide search or a
 * side task does not fill the main conversation with everything read along the way.
 *
 * `research` can only read, and several run at once. `delegate_task` can change the project; it runs alone, under
 * the chat's own permission mode, and its edits count as this call's for the diff and for Undo.
 */
class SubAgentTools(
    /** What the chat's agent has; a helper gets a part of it. */
    private val available: () -> List<AgentTool>,
    /** A new, empty conversation with these tools and this addition to the system prompt, or null when none can be had. */
    private val newLoop: (tools: List<AgentTool>, section: String) -> AgentLoop?,
    /** What a helper used, to be counted with the turn it ran in. */
    private val onUsage: (TokenUsage) -> Unit,
) {
    val tools: List<AgentTool> = listOf(
        helper(
            name = "research",
            description = "Hand a question about the project or the web to a helper that reads with its own context and " +
                "returns only its answer. It changes nothing. Worth it when answering means going through many files; " +
                "for a file or two, read them yourself. Several calls in one step run at the same time. The helper " +
                "sees none of this conversation, so say what you want to know and what you already know.",
            mutating = false,
        ),
        helper(
            name = "delegate_task",
            description = "Hand a self-contained piece of work to a helper that can edit, build and run with its own " +
                "context, and reports back what it did. For a side task that does not need this conversation. The " +
                "helper sees none of it: give the goal, the files involved and how to check the result. Look over " +
                "what it changed.",
            mutating = true,
        ),
    )

    private val slots = Semaphore(MAX_AT_ONCE)

    private fun helper(name: String, description: String, mutating: Boolean) = object : AgentTool {
        override val spec = ToolSpec(
            name = name,
            description = description,
            parameters = toolSchema {
                string("title", "What it is about, in a few words, for the user to see.")
                string("prompt", "The complete instructions.")
            },
        )
        override val mutating = mutating
        override fun summarize(args: ToolArgs) = (if (mutating) "helper: " else "research: ") + args.optString("title").orEmpty()

        override suspend fun execute(args: ToolArgs): ToolExecutionResult = slots.withPermit {
            val offered = available().filter { it.spec.name !in NOT_FOR_HELPERS && (mutating || (!it.mutating && it.spec.name !in NOT_READING)) }
            val loop = newLoop(offered, if (mutating) WORK else READ)
                ?: return@withPermit ToolExecutionResult.error("No helper could be started.")
            run(loop, args.string("prompt"))
        }
    }

    private suspend fun run(loop: AgentLoop, prompt: String): ToolExecutionResult {
        val answer = StringBuilder()
        var failure: String? = null
        loop.send(prompt, AgentEventSink { event ->
            when (event) {
                is AgentEvent.AssistantTextDelta -> answer.append(event.text)
                // What came before a tool call was about the work; the answer is what follows the last one.
                is AgentEvent.ToolCallStarted -> answer.clear()
                is AgentEvent.TurnCompleted -> event.usage?.let(onUsage)
                is AgentEvent.Error -> failure = event.message
                else -> Unit
            }
        })
        val text = answer.toString().trim()
        failure?.let { return ToolExecutionResult.error("The helper stopped: $it" + if (text.isEmpty()) "" else "\n\nIt had got to:\n$text") }
        return if (text.isEmpty()) ToolExecutionResult.error("The helper returned no answer.") else ToolExecutionResult.ok(text)
    }

    companion object {
        /** Each helper sends its own requests, and they share the provider's per-minute limits. */
        const val MAX_AT_ONCE = 3

        /** Helpers do not start helpers, and only the main agent talks to the user or keeps the plan. */
        private val NOT_FOR_HELPERS = setOf("research", "delegate_task", "ask_user", "todo_write")

        /** Tools that need no permission but do change something. */
        private val NOT_READING = setOf("write_memory", "ftp_server", "debug_breakpoints")

        private const val READ = "You are a research helper for another agent, not talking to the user. You can only " +
            "read. Answer the question you are given and stop: lead with the answer, name the files and lines it " +
            "rests on, and say what you could not find. Your last message is all the other agent gets."

        private const val WORK = "You are a helper for another agent, not talking to the user. Do the task you are " +
            "given and nothing beyond it, check it, and stop. Finish with a short report: what you changed and " +
            "where, how you checked it, and anything left. Your last message is all the other agent gets."
    }
}
