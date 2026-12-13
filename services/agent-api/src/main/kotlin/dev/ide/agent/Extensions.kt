// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.agent

import dev.ide.platform.ExtensionPoint

/**
 * A tool a plugin gives the IDE's AI agent (capability `agent.tool`), offered to the model next to the built-in
 * tools in every chat.
 *
 * ```
 * override fun register(reg: PluginRegistration) {
 *     reg.register(AGENT_TOOL_EP, CMakeBuildTool())
 * }
 * ```
 *
 * The rules a plugin tool runs under:
 * - **Its name must be unique.** A name a built-in tool already uses, one starting with `mcp__`, or one that is
 *   not 1 to 64 letters, digits, `_` or `-`, is left out (and logged), since a model can only call tools by name.
 * - **[AgentTool.mutating] decides the prompt.** A mutating tool goes through the same permission gate as the
 *   built-in edit tools: in Ask mode the user approves each call, with [AgentTool.preview]'s diff if it has one.
 *   Declare a tool that writes files, runs a process or reaches the network as mutating.
 * - **A thrown exception becomes an error result** the model sees, so a broken tool does not end the turn.
 *   Cancellation is not caught: the user's Stop reaches [AgentTool.execute] as a cancelled coroutine.
 * - **It runs on a background dispatcher**, not the UI thread; it may suspend for as long as its work takes.
 *
 * Read on every request, so a tool registered or removed while a chat is open is offered from the next step.
 */
val AGENT_TOOL_EP = ExtensionPoint<AgentTool>("agent.tool")

/**
 * Text a plugin adds to what the agent is told (capability `agent.context`): how its language or build system
 * works, or what is true right now. See [AgentContextProvider].
 */
val AGENT_CONTEXT_EP = ExtensionPoint<AgentContextProvider>("agent.context")

/**
 * A model provider a plugin adds to the agent's provider list (capability `agent.provider`): a company gateway, a
 * local model server, a service the IDE does not ship a client for.
 *
 * Its [LlmProvider.id] must not be one the IDE already uses (`codeassist`, `anthropic`, `openai`, `gemini`,
 * `openrouter`, `gateway`, …); a provider with a taken id is left out. The user picks it in the provider sheet like
 * any other, and its key is kept with the others. A provider whose [LlmProvider.credentials] are both empty is
 * taken to need no key, and is ready as soon as it is picked.
 *
 * A provider sees every prompt it is asked to complete, which includes the user's code: that is why the
 * capability is shown at the consent gate.
 */
val LLM_PROVIDER_EP = ExtensionPoint<LlmProvider>("agent.llmProvider")

/**
 * What a plugin adds to the agent's prompt. Both halves are optional and called on a background thread; text is
 * plain prose or Markdown, each capped at [MAX_CHARS] characters, and a call that throws adds nothing.
 */
interface AgentContextProvider {

    /**
     * Instructions that hold for the whole conversation: how the plugin's language or build works, which of its
     * tools to prefer. Added to the system prompt, which providers cache between requests, so return the same
     * text every time unless something real changed; a different answer re-sends the whole prompt.
     */
    fun instructions(): String? = null

    /**
     * What is true right now (the connected device, the selected build variant, a toolchain that is still
     * downloading). Asked before every request and sent after the conversation so far, so it may change freely
     * and costs no cache. Keep it short and cheap to compute.
     */
    fun turnContext(): String? = null

    companion object {
        /** The most either half may add; longer text is cut. */
        const val MAX_CHARS: Int = 4_000
    }
}
