package dev.ide.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ide.ui.backend.MatchService
import dev.ide.ui.backend.UiMatchLeague
import dev.ide.ui.backend.UiMatchPhase
import dev.ide.ui.backend.UiMatchStanding
import dev.ide.ui.backend.UiMatchState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Where the Preview Match screen is. */
enum class MatchStage {
    /** Getting the preview ready; nothing can be started yet. */
    WARMING,
    /** Ready, in the lobby. */
    LOBBY,
    /** Looking for an opponent. */
    SEARCHING,
    /** A round was found; the target is on show until the clock starts. */
    COUNTDOWN,
    RUNNING,
    FINISHED,
}

/**
 * One visit to Preview Match, from warm-up to the result: it warms the preview, looks for an opponent (and falls
 * back to a recorded run when nobody is waiting) or waits for a friend to enter its code, then keeps the round's
 * heartbeat, reporting this side's match percentage and reading the other's.
 *
 * It owns no rendering. The screen feeds it the latest score through [report] and the attempt's text through
 * [source]; everything else it decides from what the server answers, so two devices in the same round agree on
 * its clock and its end. [now] is the local clock (epoch milliseconds), measured against the server's on every
 * answer.
 */
class PreviewMatchState(
    private val service: MatchService,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    /** How long to look for a live opponent before playing a recorded run. */
    private val ghostAfterMs: Long = 10_000,
    private val searchEveryMs: Long = 1_500,
    private val pollEveryMs: Long = 1_000,
) {
    var stage by mutableStateOf(MatchStage.WARMING)
        private set
    var league by mutableStateOf(UiMatchLeague.CLASSIC)
        private set
    var standing by mutableStateOf(UiMatchStanding())
        private set
    /** The round as last answered. Its `you.percent` trails [percent] by up to one poll. */
    var match by mutableStateOf(UiMatchState())
        private set
    /** This side's latest score, as the screen reported it. */
    var percent by mutableStateOf(0)
        private set
    /** Why the last step did not happen (no connection, not signed in, the libraries could not be prepared). */
    var error by mutableStateOf<String?>(null)
        private set
    /** True when the warm-up could not prepare the preview: a round cannot be rendered, so none is offered. */
    var warmFailed by mutableStateOf(false)
        private set

    /** When the current search began (local clock), zero when not searching. */
    var searchingSinceMs by mutableStateOf(0L)
        private set

    /**
     * The code this player is hosting a friendly round with, while they wait for a friend to enter it. Null when
     * the wait is for a stranger, and once the round has begun.
     */
    var inviteCode by mutableStateOf<String?>(null)
        private set

    /** True while the wait is for a friend (hosting a code, or joining one), not for a stranger. */
    var friendly by mutableStateOf(false)
        private set

    /** Milliseconds until a search gives up on a live opponent and asks for a recorded run; zero once it has. */
    fun msToGhost(at: Long = now()): Long =
        if (searchingSinceMs == 0L) ghostAfterMs else (searchingSinceMs + ghostAfterMs - at).coerceAtLeast(0)

    /** Server clock minus local clock, from the most recent answer. */
    private var clockOffsetMs = 0L
    private var source: () -> String = { "" }
    private var job: Job? = null

    /** Milliseconds until the round starts (positive) at the local [at]; zero or less once it has. */
    fun msToStart(at: Long = now()): Long = match.startsAtMs - (at + clockOffsetMs)

    /** Milliseconds left in the round at the local [at], never negative. */
    fun msLeft(at: Long = now()): Long = (match.endsAtMs - (at + clockOffsetMs)).coerceAtLeast(0)

    /** Prepare the preview and read the player's standing. Call once when the screen opens. */
    fun open() {
        job?.cancel()
        stage = MatchStage.WARMING
        error = null
        warmFailed = false
        job = scope.launch {
            val warmed = service.warmUp()
            standing = service.standing(league)
            warmFailed = !warmed
            if (!warmed) error = "The preview could not be prepared. Check your connection and try again."
            else error = standing.error
            stage = MatchStage.LOBBY
        }
    }

    fun chooseLeague(next: UiMatchLeague) {
        if (stage != MatchStage.LOBBY || next == league) return
        league = next
        scope.launch { standing = service.standing(next) }
    }

    /** Whether a round can be started from the lobby right now. */
    val canSearch: Boolean get() = stage == MatchStage.LOBBY && !warmFailed

    /** Look for an opponent; [attemptSource] is read whenever the attempt's code is sent. */
    fun search(attemptSource: () -> String) = seek(attemptSource, host = false)

    /**
     * Host a friendly round: [inviteCode] appears with the first answer, and the wait lasts until a friend enters
     * it (or [cancel]). No recorded run steps in; the point is the friend.
     */
    fun host(attemptSource: () -> String) = seek(attemptSource, host = true)

    private fun seek(attemptSource: () -> String, host: Boolean) {
        if (!canSearch) return
        source = attemptSource
        percent = 0
        error = null
        inviteCode = null
        friendly = host
        stage = MatchStage.SEARCHING
        job?.cancel()
        val started = now()
        searchingSinceMs = started
        job = scope.launch {
            var found: UiMatchState? = null
            while (isActive && found == null) {
                val answer = if (host) service.invite(league) else service.join(league, ghost = now() - started >= ghostAfterMs)
                when {
                    answer.error != null -> { error = answer.error; stage = MatchStage.LOBBY; inviteCode = null; return@launch }
                    answer.phase != UiMatchPhase.WAITING -> found = answer
                    else -> { inviteCode = answer.inviteCode; delay(searchEveryMs) }
                }
            }
            inviteCode = null
            run(found ?: return@launch)
        }
    }

    /** Join the friendly round of whoever handed over [code]. One answer: the round, or why not. */
    fun accept(code: String, attemptSource: () -> String) {
        if (!canSearch || code.isBlank()) return
        source = attemptSource
        percent = 0
        error = null
        inviteCode = null
        friendly = true
        stage = MatchStage.SEARCHING
        job?.cancel()
        searchingSinceMs = now()
        job = scope.launch {
            val answer = service.acceptInvite(code)
            if (answer.error != null || answer.phase == UiMatchPhase.WAITING) {
                error = answer.error ?: "That code did not start a round"
                stage = MatchStage.LOBBY
                return@launch
            }
            run(answer)
        }
    }

    /** Leave the search, or walk away from a round (which then runs out on the server). */
    fun cancel() {
        job?.cancel()
        val wasSearching = stage == MatchStage.SEARCHING
        inviteCode = null
        stage = MatchStage.LOBBY
        if (wasSearching) scope.launch { service.leave() }
    }

    /** Back to the lobby after a result, with the standing as the round left it. */
    fun again() {
        if (stage != MatchStage.FINISHED) return
        stage = MatchStage.LOBBY
        scope.launch { standing = service.standing(league) }
    }

    /**
     * Straight into the next round after a result: the same search the lobby's button starts, without the
     * trip through the lobby. A friendly round has no queue to rejoin (the friend would need a new code), so
     * it lands in the lobby as [again] does.
     */
    fun rematch() {
        if (stage != MatchStage.FINISHED) return
        val wasFriendly = friendly
        val attempt = source
        again()
        if (!wasFriendly) search(attempt)
    }

    /** The screen's latest score for the attempt. Sent with the next heartbeat. */
    fun report(score: Int) {
        if (stage == MatchStage.RUNNING) percent = score.coerceIn(0, 100)
    }

    private suspend fun run(first: UiMatchState) {
        take(first)
        // The target is on show until the clock starts; nothing is reported before then.
        while (msToStart() > 0) delay(msToStart().coerceAtMost(250))
        if (stage == MatchStage.COUNTDOWN) stage = MatchStage.RUNNING

        var misses = 0
        while (stage == MatchStage.RUNNING) {
            val id = match.matchId ?: break
            // The code rides along once it could be the last report: near a win, or in the closing seconds.
            val closing = percent >= match.winAt - 10 || msLeft() <= 3 * pollEveryMs
            val answer = service.poll(id, percent, if (closing) source() else null)
            if (answer.error == null) {
                misses = 0
                take(answer)
            } else if (++misses >= MAX_MISSES) {
                // The round carries on without this side; say so rather than freeze the bars.
                error = answer.error
                stage = MatchStage.LOBBY
                return
            }
            if (stage == MatchStage.RUNNING) delay(pollEveryMs)
        }
        // The result is in; send the final code once so the other side's replay has it.
        if (stage == MatchStage.FINISHED) {
            val id = match.matchId ?: return
            service.poll(id, null, source()).takeIf { it.error == null }?.let(::take)
        }
    }

    private fun take(answer: UiMatchState) {
        clockOffsetMs = answer.serverNowMs - now()
        match = answer
        stage = when (answer.phase) {
            UiMatchPhase.FINISHED -> MatchStage.FINISHED
            UiMatchPhase.RUNNING -> MatchStage.RUNNING
            UiMatchPhase.COUNTDOWN -> MatchStage.COUNTDOWN
            UiMatchPhase.WAITING -> stage
        }
    }

    private companion object {
        /** Consecutive heartbeats that may fail before the round is given up on this side. */
        const val MAX_MISSES = 8
    }
}
