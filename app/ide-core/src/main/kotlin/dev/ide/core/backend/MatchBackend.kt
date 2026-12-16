package dev.ide.core.backend

import dev.ide.store.PreviewLeague
import dev.ide.store.PreviewMatchService
import dev.ide.store.PreviewMatchState
import dev.ide.store.PreviewOutcome
import dev.ide.store.PreviewPhase
import dev.ide.store.PreviewSide
import dev.ide.store.StoreResult
import dev.ide.ui.backend.MatchService
import dev.ide.ui.backend.UiMatchAssist
import dev.ide.ui.backend.UiMatchLeague
import dev.ide.ui.backend.UiMatchOutcome
import dev.ide.ui.backend.UiMatchPhase
import dev.ide.ui.backend.UiMatchSide
import dev.ide.ui.backend.UiMatchStanding
import dev.ide.ui.backend.UiMatchState
import dev.ide.ui.backend.UiMatchTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Preview Match for the UI: the remote half over [PreviewMatchService] (pairing, the clock, both sides'
 * progress), and the local half, which is only the warm-up. The round itself is rendered and scored by the UI
 * with the lesson preview, so there is no scratch project of its own here: a round uses the Learn Compose
 * scratch, whose libraries are the ones the app is built with ([LearnBackend.COMPOSE_COORDS]). That is what keeps
 * a round's preview on the path that calls the app's own Compose, rather than interpreting a downloaded one.
 *
 * A call that fails comes back as a state carrying [UiMatchState.error] instead of throwing: a round is polled
 * every second, and one lost poll is followed by the next.
 */
internal class MatchBackend(
    private val remote: PreviewMatchService,
    /** Prepares the Compose preview and renders once; true when a round's first frame will not be the slow one. */
    private val warm: suspend () -> Boolean,
    /** One answer from the model the player set up for the agent: a system prompt and a request in, text out. */
    private val model: suspend (system: String, prompt: String) -> Result<String> = { _, _ -> Result.failure(IllegalStateException("The AI is not available")) },
    /** The Compose scratch's root and main source file, once it is prepared. */
    private val scratchLocation: suspend () -> Pair<String, String>? = { null },
) : MatchService {

    override fun matchesAvailable(): Boolean = remote.matchesAvailable()

    override suspend fun warmUp(): Boolean = runCatching { warm() }.getOrDefault(false)

    override suspend fun join(league: UiMatchLeague, ghost: Boolean): UiMatchState = io {
        state(remote.join(league.wire(), ghost), league)
    }

    override suspend fun leave() {
        io { runCatching { remote.leave() } }
    }

    override suspend fun poll(matchId: String, percent: Int?, source: String?): UiMatchState = io {
        state(remote.poll(matchId, percent?.coerceIn(0, 100), source), UiMatchLeague.CLASSIC)
    }

    override suspend fun standing(league: UiMatchLeague): UiMatchStanding = io {
        when (val r = remote.standing(league.wire())) {
            is StoreResult.Ok -> UiMatchStanding(league, r.value.rating, r.value.played, r.value.won, r.value.targets)
            is StoreResult.Unavailable -> UiMatchStanding(league, error = r.reason)
            is StoreResult.Failed -> UiMatchStanding(league, error = r.message)
        }
    }

    override suspend fun scratch(): dev.ide.ui.backend.UiMatchScratch? =
        runCatching { scratchLocation() }.getOrNull()?.let { (root, main) -> dev.ide.ui.backend.UiMatchScratch(root, main) }

    override suspend fun invite(league: UiMatchLeague): UiMatchState = io { state(remote.invite(null, league.wire()), league) }

    override suspend fun acceptInvite(code: String): UiMatchState = io { state(remote.invite(code, PreviewLeague.CLASSIC), UiMatchLeague.CLASSIC) }

    override suspend fun assist(code: String, instruction: String): UiMatchAssist {
        val asked = instruction.trim()
        if (asked.isEmpty()) return UiMatchAssist(error = "Say what to build first")
        val answer = runCatching { model(ASSIST_SYSTEM, assistPrompt(code, asked)) }.getOrElse { Result.failure(it) }
        val text = answer.getOrElse { return UiMatchAssist(error = it.message ?: "The AI did not answer") }
        val file = extractFile(text) ?: return UiMatchAssist(error = "The AI answered without any code")
        return UiMatchAssist(code = file)
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun state(result: StoreResult<PreviewMatchState>, asked: UiMatchLeague): UiMatchState = when (result) {
        is StoreResult.Ok -> ui(result.value)
        is StoreResult.Unavailable -> UiMatchState(league = asked, error = result.reason)
        is StoreResult.Failed -> UiMatchState(league = asked, error = result.message)
    }

    internal companion object {
        /**
         * What the AI league's helper is told. The target is deliberately not part of it: the player describes
         * what they see, and how well they describe it is what the league measures.
         */
        const val ASSIST_SYSTEM =
            "You edit one Kotlin file of Jetpack Compose UI for a timed game. The player describes a change; you " +
                "return the WHOLE updated file in a single ```kotlin code block and nothing else. Rules: keep every " +
                "existing import and add any you need; keep the top-level `val` colours and the helper composables " +
                "and use them; keep the `@Preview @Composable fun Attempt()` entry point and its name; use only " +
                "androidx.compose foundation, material3, runtime and ui APIs; no resources, no images from disk, no " +
                "network, no comments explaining your work. Sizes are in dp and sp. If the request is unclear, make " +
                "the most reasonable layout change rather than asking a question."

        fun assistPrompt(code: String, instruction: String): String =
            "The file as it stands:\n```kotlin\n${code.trim()}\n```\n\nThe change to make:\n${instruction.trim()}"

        /**
         * The file out of a model's answer: the longest fenced block, or the answer itself when it is bare code.
         * Null when there is nothing that could be a Kotlin file (no `fun`).
         */
        fun extractFile(answer: String): String? {
            val fenced = Regex("```[a-zA-Z]*[ \\t]*\\r?\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
                .findAll(answer).map { it.groupValues[1] }.maxByOrNull { it.length }
            // An answer cut off by the token limit opens a fence and never closes it.
            val open = if (fenced == null) Regex("```[a-zA-Z]*[ \\t]*\\r?\\n(.*)", RegexOption.DOT_MATCHES_ALL).find(answer)?.groupValues?.get(1) else null
            val code = (fenced ?: open ?: answer).trim()
            return code.takeIf { "fun " in it }
        }

        fun UiMatchLeague.wire(): PreviewLeague = if (this == UiMatchLeague.AI) PreviewLeague.AI else PreviewLeague.CLASSIC

        fun ui(s: PreviewMatchState) = UiMatchState(
            phase = when (s.phase) {
                PreviewPhase.WAITING -> UiMatchPhase.WAITING
                PreviewPhase.COUNTDOWN -> UiMatchPhase.COUNTDOWN
                PreviewPhase.RUNNING -> UiMatchPhase.RUNNING
                PreviewPhase.FINISHED -> UiMatchPhase.FINISHED
            },
            league = if (s.league == PreviewLeague.AI) UiMatchLeague.AI else UiMatchLeague.CLASSIC,
            matchId = s.matchId,
            ghost = s.ghost,
            serverNowMs = s.serverNowMs,
            startsAtMs = s.startsAtMs,
            endsAtMs = s.endsAtMs,
            winAt = s.winAt,
            target = s.target?.let { UiMatchTarget(it.id, it.title, it.tier, it.reference, it.scaffold, it.widthDp, it.heightDp) },
            you = side(s.you),
            opponent = side(s.opponent),
            outcome = when (s.outcome) {
                PreviewOutcome.YOU -> UiMatchOutcome.YOU
                PreviewOutcome.OPPONENT -> UiMatchOutcome.OPPONENT
                PreviewOutcome.DRAW -> UiMatchOutcome.DRAW
                null -> null
            },
            waitedMs = s.waitedMs,
            inviteCode = s.inviteCode,
            rated = s.rated,
        )

        private fun side(s: PreviewSide) =
            UiMatchSide(s.handle, s.displayName, s.avatarUrl, s.percent, s.rating, s.ratingAfter, s.isGhost, s.source)
    }
}
