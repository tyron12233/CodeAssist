package dev.ide.ui.screens

import dev.ide.ui.backend.MatchService
import dev.ide.ui.backend.UiMatchLeague
import dev.ide.ui.backend.UiMatchOutcome
import dev.ide.ui.backend.UiMatchPhase
import dev.ide.ui.backend.UiMatchSide
import dev.ide.ui.backend.UiMatchStanding
import dev.ide.ui.backend.UiMatchState
import dev.ide.ui.backend.UiMatchTarget
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A visit to Preview Match against a scripted server: the warm-up gate, the fall back to a ghost, the countdown,
 * the heartbeat and the end. Time is the test's, so a four-minute round runs in milliseconds.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PreviewMatchStateTest {

    /** A server whose clock runs [skewMs] ahead of the device's, with one round of [seconds]. */
    private class Server(private val scope: TestScope, val skewMs: Long = 5_000, val seconds: Int = 20) : MatchService {
        var warm = true
        var opponentWaiting = false
        var joins = mutableListOf<Boolean>()
        var polls = mutableListOf<Pair<Int?, String?>>()
        var left = 0
        var failPolls = false
        var startsAt = 0L
        var mine = 0
        var theirs = 0
        var finished = false
        private fun nowMs() = scope.currentTime + skewMs

        private fun round(): UiMatchState {
            val now = nowMs()
            if (!finished && (mine >= 95 || now >= startsAt + seconds * 1000)) finished = true
            return UiMatchState(
                phase = when { finished -> UiMatchPhase.FINISHED; now < startsAt -> UiMatchPhase.COUNTDOWN; else -> UiMatchPhase.RUNNING },
                matchId = "m1", serverNowMs = now, startsAtMs = startsAt, endsAtMs = startsAt + seconds * 1000,
                target = UiMatchTarget("card", "Card", scaffold = "fun Attempt() {}"),
                you = UiMatchSide(percent = mine), opponent = UiMatchSide(percent = theirs, isGhost = !opponentWaiting),
                outcome = if (!finished) null else if (mine > theirs) UiMatchOutcome.YOU else if (theirs > mine) UiMatchOutcome.OPPONENT else UiMatchOutcome.DRAW,
            )
        }

        override fun matchesAvailable() = true
        override suspend fun warmUp() = warm
        override suspend fun standing(league: UiMatchLeague) = UiMatchStanding(league, rating = 1010, targets = 3)
        override suspend fun leave() { left++ }
        override suspend fun join(league: UiMatchLeague, ghost: Boolean): UiMatchState {
            joins += ghost
            if (!ghost && !opponentWaiting) return UiMatchState(phase = UiMatchPhase.WAITING, serverNowMs = nowMs())
            if (startsAt == 0L) startsAt = nowMs() + 6_000
            return round()
        }
        /** How many times the host has asked; a friend "enters the code" once [friendArrives] is set. */
        var invites = 0
        var friendArrives = false
        var accepted = mutableListOf<String>()
        override suspend fun invite(league: UiMatchLeague): UiMatchState {
            invites++
            if (!friendArrives) return UiMatchState(phase = UiMatchPhase.WAITING, serverNowMs = nowMs(), inviteCode = "ABC234")
            opponentWaiting = true
            if (startsAt == 0L) startsAt = nowMs() + 6_000
            return round().copy(rated = false)
        }
        override suspend fun acceptInvite(code: String): UiMatchState {
            accepted += code
            if (code != "ABC234") return UiMatchState(error = "That code does not match an open invite")
            opponentWaiting = true
            if (startsAt == 0L) startsAt = nowMs() + 6_000
            return round().copy(rated = false)
        }
        override suspend fun poll(matchId: String, percent: Int?, source: String?): UiMatchState {
            polls += percent to source
            if (failPolls) return UiMatchState(error = "offline")
            if (percent != null && !finished && nowMs() >= startsAt) mine = percent
            return round()
        }
    }

    private fun TestScope.state(server: Server) = PreviewMatchState(server, backgroundScope, now = { currentTime })

    @Test
    fun theLobbyOpensOnlyAfterTheWarmUpAndRefusesToSearchWhenItFailed() = runTest {
        val server = Server(this).apply { warm = false }
        val s = state(server)
        s.open(); runCurrent()
        assertEquals(MatchStage.LOBBY, s.stage)
        assertTrue(s.warmFailed)
        assertFalse(s.canSearch)
        s.search { "" }; runCurrent()
        assertEquals(MatchStage.LOBBY, s.stage)
        assertTrue(server.joins.isEmpty(), "no round is looked for when the preview cannot render one")

        server.warm = true
        s.open(); runCurrent()
        assertTrue(s.canSearch)
        assertEquals(1010, s.standing.rating)
    }

    @Test
    fun nobodyWaitingBecomesAGhostRoundAfterTenSeconds() = runTest {
        val server = Server(this)
        val s = state(server)
        s.open(); runCurrent()
        s.search { "code" }; runCurrent()
        assertEquals(MatchStage.SEARCHING, s.stage)
        advanceTimeBy(9_000); runCurrent()
        assertEquals(MatchStage.SEARCHING, s.stage)
        assertTrue(server.joins.none { it }, "a live opponent is looked for first")
        advanceTimeBy(2_000); runCurrent()
        assertEquals(MatchStage.COUNTDOWN, s.stage)
        assertTrue(server.joins.last(), "then a recorded run is asked for")
        assertTrue(s.match.opponent.isGhost)
    }

    @Test
    fun theCountdownAndTheClockFollowTheServerNotTheDevice() = runTest {
        val server = Server(this, skewMs = 5_000).apply { opponentWaiting = true }
        val s = state(server)
        s.open(); runCurrent()
        s.search { "code" }; runCurrent()
        assertEquals(MatchStage.COUNTDOWN, s.stage)
        // Six seconds to the start, whatever the five seconds between the two clocks.
        assertEquals(6_000, s.msToStart())
        s.report(50)
        assertEquals(0, s.percent, "nothing counts before the start")
        advanceTimeBy(6_100); runCurrent()
        assertEquals(MatchStage.RUNNING, s.stage)
        assertTrue(s.msLeft() in 19_000..20_000, "left: ${s.msLeft()}")
    }

    @Test
    fun theHeartbeatCarriesTheScoreAndTheCodeOnlyNearTheEnd() = runTest {
        val server = Server(this, seconds = 60).apply { opponentWaiting = true; theirs = 30 }
        val s = state(server)
        s.open(); runCurrent()
        s.search { "my code" }; runCurrent()
        advanceTimeBy(6_100); runCurrent()
        s.report(40)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(40, s.match.you.percent)
        assertEquals(30, s.match.opponent.percent)
        assertTrue(server.polls.all { it.second == null }, "the code is not sent with every heartbeat")

        s.report(97)
        advanceTimeBy(1_100); runCurrent()
        assertEquals(MatchStage.FINISHED, s.stage)
        assertEquals(UiMatchOutcome.YOU, s.match.outcome)
        assertEquals("my code", server.polls.last { it.first == 97 }.second, "the winning report carries the code")
        val before = server.polls.size
        advanceTimeBy(5_000); runCurrent()
        assertEquals(before, server.polls.size, "a finished round is not polled again")
    }

    @Test
    fun theClockRunningOutEndsTheRound() = runTest {
        val server = Server(this, seconds = 10).apply { opponentWaiting = true; theirs = 55 }
        val s = state(server)
        s.open(); runCurrent()
        s.search { "late code" }; runCurrent()
        advanceTimeBy(6_100); runCurrent()
        s.report(20)
        advanceTimeBy(11_000); runCurrent()
        assertEquals(MatchStage.FINISHED, s.stage)
        assertEquals(UiMatchOutcome.OPPONENT, s.match.outcome)
        assertEquals(0, s.msLeft())
        assertNotNull(server.polls.firstOrNull { it.second == "late code" }, "the closing seconds carry the code")
        s.again(); runCurrent()
        assertEquals(MatchStage.LOBBY, s.stage)
    }

    @Test
    fun playAgainSearchesForTheNextRoundRatherThanStoppingInTheLobby() = runTest {
        val server = Server(this, seconds = 10).apply { opponentWaiting = true; theirs = 55 }
        val s = state(server)
        s.open(); runCurrent()
        s.search { "first" }; runCurrent()
        advanceTimeBy(17_500); runCurrent()
        assertEquals(MatchStage.FINISHED, s.stage)
        val joinsBefore = server.joins.size
        s.rematch(); runCurrent()
        assertTrue(server.joins.size > joinsBefore, "the queue is joined again without a tap in the lobby")
        assertTrue(s.stage != MatchStage.LOBBY && s.stage != MatchStage.WARMING, "the player is not left in the lobby")
        s.cancel(); runCurrent()
    }

    @Test
    fun cancellingASearchLeavesTheQueueAndALostConnectionEndsTheRoundHere() = runTest {
        val server = Server(this)
        val s = state(server)
        s.open(); runCurrent()
        s.search { "" }; runCurrent()
        s.cancel(); runCurrent()
        assertEquals(MatchStage.LOBBY, s.stage)
        assertEquals(1, server.left)
        val joined = server.joins.size
        advanceTimeBy(5_000); runCurrent()
        assertEquals(joined, server.joins.size, "a cancelled search stops asking")

        server.opponentWaiting = true
        s.search { "" }; runCurrent()
        advanceTimeBy(6_100); runCurrent()
        assertEquals(MatchStage.RUNNING, s.stage)
        server.failPolls = true
        advanceTimeBy(10_000); runCurrent()
        assertEquals(MatchStage.LOBBY, s.stage)
        assertEquals("offline", s.error)
        assertNull(s.match.outcome)
    }

    @Test
    fun hostingShowsACodeAndWaitsForAFriendHoweverLongItTakes() = runTest {
        val server = Server(this)
        val s = state(server)
        s.open(); runCurrent()
        s.host { "" }; runCurrent()
        assertEquals(MatchStage.SEARCHING, s.stage)
        assertEquals("ABC234", s.inviteCode)
        assertTrue(s.friendly)

        // Well past the point where a search for a stranger would have taken a recorded run.
        advanceTimeBy(60_000); runCurrent()
        assertEquals(MatchStage.SEARCHING, s.stage)
        assertTrue(server.joins.isEmpty(), "hosting never joins the public queue")
        assertTrue(server.invites > 10, "the invite is kept alive while it is on screen")

        server.friendArrives = true
        advanceTimeBy(2_000); runCurrent()
        assertEquals(MatchStage.COUNTDOWN, s.stage)
        assertNull(s.inviteCode, "the code is spent once the round begins")
        assertFalse(s.match.rated)
    }

    @Test
    fun cancellingAnInviteLeavesAndClearsTheCode() = runTest {
        val server = Server(this)
        val s = state(server)
        s.open(); runCurrent()
        s.host { "" }; runCurrent()
        s.cancel(); runCurrent()
        assertEquals(MatchStage.LOBBY, s.stage)
        assertNull(s.inviteCode)
        assertEquals(1, server.left)
        val asked = server.invites
        advanceTimeBy(10_000); runCurrent()
        assertEquals(asked, server.invites, "nothing keeps asking after a cancel")
    }

    @Test
    fun enteringACodeStartsTheRoundAndAWrongOneSaysWhy() = runTest {
        val server = Server(this)
        val s = state(server)
        s.open(); runCurrent()
        s.accept("NOPE22") { "" }; runCurrent()
        assertEquals(MatchStage.LOBBY, s.stage)
        assertEquals("That code does not match an open invite", s.error)

        s.accept("ABC234") { "" }; runCurrent()
        assertEquals(MatchStage.COUNTDOWN, s.stage)
        assertNull(s.error)
        assertEquals(listOf("NOPE22", "ABC234"), server.accepted)
        s.accept("", { "" }); runCurrent()
        assertEquals(2, server.accepted.size, "a blank code asks nothing")
    }
}
