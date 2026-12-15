package dev.ide.core.backend

import dev.ide.store.PreviewLeague
import dev.ide.store.PreviewMatchService
import dev.ide.store.PreviewMatchState
import dev.ide.store.PreviewOutcome
import dev.ide.store.PreviewPhase
import dev.ide.store.PreviewSide
import dev.ide.store.StoreResult
import dev.ide.ui.backend.MatchService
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

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun state(result: StoreResult<PreviewMatchState>, asked: UiMatchLeague): UiMatchState = when (result) {
        is StoreResult.Ok -> ui(result.value)
        is StoreResult.Unavailable -> UiMatchState(league = asked, error = result.reason)
        is StoreResult.Failed -> UiMatchState(league = asked, error = result.message)
    }

    internal companion object {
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
        )

        private fun side(s: PreviewSide) =
            UiMatchSide(s.handle, s.displayName, s.avatarUrl, s.percent, s.rating, s.ratingAfter, s.isGhost, s.source)
    }
}
