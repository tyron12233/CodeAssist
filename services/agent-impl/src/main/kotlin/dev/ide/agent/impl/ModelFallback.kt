package dev.ide.agent.impl

/** One place a request can go: a provider (or the custom gateway) and one of its models. */
data class ModelRoute(val providerId: String, val model: String)

/**
 * Which model a conversation runs on when the user listed fallbacks: the first of their models that is not sitting
 * out. A model that failed for a reason another model gets past (a limit, spent credit, a rejected key, an outage)
 * sits out for a while, then is first in line again, so the user's own choice always comes back.
 */
class ModelFallback(private val clock: () -> Long = System::currentTimeMillis) {
    private val until = HashMap<ModelRoute, Long>()

    /** The first of [routes] not sitting out, or null when all of them are. */
    @Synchronized
    fun firstReady(routes: List<ModelRoute>): ModelRoute? {
        val now = clock()
        return routes.firstOrNull { (until[it] ?: 0L) <= now }
    }

    /** Takes [route] out after it failed with [kind]. */
    @Synchronized
    fun bench(route: ModelRoute, kind: LlmErrorKind?) {
        until[route] = clock() + if (kind in SHORT) SHORT_MS else LONG_MS
    }

    /** Forgets every failure: the user changed a key, a model or the list, so all of it is worth another try. */
    @Synchronized
    fun clear() = until.clear()

    companion object {
        /** How long a model sits out after something that clears by itself, usually within a minute. */
        const val SHORT_MS = 90_000L

        /** How long after a limit or refusal that does not: a day's allowance, credit, a key, a missing model. */
        const val LONG_MS = 60 * 60_000L

        private val SHORT = setOf(LlmErrorKind.RATE_LIMIT, LlmErrorKind.OVERLOADED, LlmErrorKind.SERVER)

        /**
         * The failures another model gets past. A bad request or a conversation that is too long is not one: it is
         * about what was sent. Nor is a network failure, which on a phone nearly always means the phone is offline,
         * and would only walk the whole list to say so.
         */
        private val ELIGIBLE = SHORT + setOf(
            LlmErrorKind.DAILY_LIMIT, LlmErrorKind.QUOTA, LlmErrorKind.MODEL_NOT_ON_PLAN, LlmErrorKind.AUTH,
            LlmErrorKind.NOT_FOUND,
        )

        fun eligible(kind: LlmErrorKind?): Boolean = kind in ELIGIBLE

        /** The saved form of a list: one `provider model` a line. */
        fun encode(routes: List<ModelRoute>): String = routes.joinToString("\n") { "${it.providerId} ${it.model}" }

        fun decode(saved: String?): List<ModelRoute> = saved.orEmpty().lines().mapNotNull { line ->
            val provider = line.trim().substringBefore(' ')
            val model = line.trim().substringAfter(' ', "").trim()
            if (provider.isEmpty() || model.isEmpty()) null else ModelRoute(provider, model)
        }.distinct()
    }
}
