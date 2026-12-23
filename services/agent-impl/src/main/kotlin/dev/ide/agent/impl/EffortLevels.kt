package dev.ide.agent.impl

import dev.ide.agent.LlmEffort

/**
 * Fits a reasoning-effort level to what a model accepts. Every provider rejects a level the model does not have
 * with a 400, and the sets differ between models of one provider (GPT-6.2 Sol has no `none`, Gemini 3.8 Flash no
 * `minimal`), so a level chosen for one model cannot be sent to the next as it stands.
 */
object EffortLevels {
    val LOW_TO_HIGH = listOf(LlmEffort.LOW, LlmEffort.MEDIUM, LlmEffort.HIGH)
    val LOW_TO_XHIGH = LOW_TO_HIGH + LlmEffort.XHIGH
    val LOW_TO_MAX = LOW_TO_XHIGH + LlmEffort.MAX

    /**
     * [requested] as one of [supported]: itself when the model has it, else the nearest level below it, else the
     * lowest one. Null (send nothing) when nothing was requested or the model takes no effort level. A null
     * [supported] means the model's levels are not known, and the request is passed on unchanged.
     */
    fun fit(requested: String?, supported: List<String>?): String? {
        val wanted = requested?.takeIf { it.isNotBlank() } ?: return null
        if (supported == null) return wanted
        if (wanted in supported) return wanted
        val rank = LlmEffort.ALL.indexOf(wanted)
        if (rank < 0) return null
        val known = supported.filter { it in LlmEffort.ALL }.sortedBy { LlmEffort.ALL.indexOf(it) }
        return known.lastOrNull { LlmEffort.ALL.indexOf(it) < rank } ?: known.firstOrNull()
    }

    /** [levels] in increasing order, without any this app has no name for. */
    fun ordered(levels: Collection<String>): List<String> = LlmEffort.ALL.filter { it in levels }
}
