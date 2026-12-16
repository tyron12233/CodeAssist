package dev.ide.store.impl

import dev.ide.platform.JsonReader
import dev.ide.store.PreviewLeague
import dev.ide.store.PreviewOutcome
import dev.ide.store.PreviewPhase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What `preview_match_join` and `preview_match_poll` answer, as the lobby and the round read it. */
class PreviewMatchParseTest {
    private fun parse(json: String) = SupabasePreviewMatches.parseState(JsonReader.parse(json), PreviewLeague.AI)

    @Test
    fun waitingCarriesOnlyHowLongAndInWhichLeague() {
        val s = assertNotNull(parse("""{"ok":true,"state":"waiting","league":"classic","rating":1000,"waitedMs":4200,"serverNowMs":1797400000000}"""))
        assertEquals(PreviewPhase.WAITING, s.phase)
        assertEquals(PreviewLeague.CLASSIC, s.league)
        assertEquals(4200, s.waitedMs)
        assertNull(s.matchId)
        assertNull(s.target)
    }

    @Test
    fun aRunningRoundCarriesTheTargetTheClockAndBothSides() {
        val s = assertNotNull(
            parse(
                """{"ok":true,"state":"running","matchId":"m-1","league":"classic","ghost":true,
                   "serverNowMs":1797400010000,"startsAtMs":1797400006000,"endsAtMs":1797400246000,"winAt":95,"winner":null,
                   "target":{"id":"profile-card","title":"Profile card","tier":2,"reference":"fun Target() {}","scaffold":"fun Attempt() {}","widthDp":360,"heightDp":640},
                   "you":{"percent":41,"rating":1000,"ratingAfter":null,"handle":"ada","displayName":"Ada","avatarUrl":null},
                   "opponent":{"percent":57,"rating":1012,"ratingAfter":null,"isGhost":true,"handle":"alan","displayName":"Alan","avatarUrl":null,"source":null}}""",
            ),
        )
        assertEquals(PreviewPhase.RUNNING, s.phase)
        assertEquals("m-1", s.matchId)
        assertTrue(s.ghost)
        assertEquals(240_000, s.endsAtMs - s.startsAtMs)
        assertEquals(4_000, s.serverNowMs - s.startsAtMs)
        assertEquals("profile-card", s.target?.id)
        assertEquals("fun Attempt() {}", s.target?.scaffold)
        assertEquals(41, s.you.percent)
        assertEquals("ada", s.you.handle)
        assertEquals(57, s.opponent.percent)
        assertTrue(s.opponent.isGhost)
        assertNull(s.opponent.source, "the other side's code is not sent while the round runs")
        assertNull(s.outcome)
    }

    @Test
    fun aFinishedRoundSaysWhoWonAndHowTheRatingsMoved() {
        val s = assertNotNull(
            parse(
                """{"ok":true,"state":"finished","matchId":"m-1","league":"ai","winner":"you",
                   "you":{"percent":96,"rating":1000,"ratingAfter":1012},
                   "opponent":{"percent":80,"rating":1000,"ratingAfter":988,"isGhost":false,"source":"fun Attempt() { }"}}""",
            ),
        )
        assertEquals(PreviewPhase.FINISHED, s.phase)
        assertEquals(PreviewLeague.AI, s.league)
        assertEquals(PreviewOutcome.YOU, s.outcome)
        assertEquals(1012, s.you.ratingAfter)
        assertEquals(988, s.opponent.ratingAfter)
        assertFalse(s.opponent.isGhost)
        assertEquals("fun Attempt() { }", s.opponent.source)
    }

    @Test
    fun aRefusalIsNotAStateAndHasWordsForTheLobby() {
        assertNull(parse("""{"ok":false,"reason":"no_targets"}"""))
        assertNull(parse("""{"ok":true,"state":"something-new"}"""))
        assertEquals("There are no rounds to play yet", SupabasePreviewMatches.explain("no_targets"))
        assertEquals("Sign in to play", SupabasePreviewMatches.explain("auth"))
    }

    @Test
    fun hostingAFriendlyRoundCarriesTheCodeAndTheRoundSaysItIsNotRated() {
        val waiting = assertNotNull(parse("""{"ok":true,"state":"waiting","league":"classic","rating":1000,"code":"ABC234","waitedMs":0,"serverNowMs":1}"""))
        assertEquals("ABC234", waiting.inviteCode)
        assertTrue(waiting.rated, "nothing says otherwise while waiting")

        val friendly = assertNotNull(parse("""{"ok":true,"state":"countdown","matchId":"m-2","league":"classic","rated":false,"serverNowMs":1,"startsAtMs":2,"endsAtMs":3}"""))
        assertFalse(friendly.rated)
        assertNull(friendly.inviteCode)

        // An answer from before friendly rounds existed has no such field; those rounds were all rated.
        assertTrue(assertNotNull(parse("""{"ok":true,"state":"running","matchId":"m-3","serverNowMs":1,"startsAtMs":0,"endsAtMs":3}""")).rated)
    }

    @Test
    fun aRefusedInviteExplainsItself() {
        assertNull(parse("""{"ok":false,"reason":"host_away"}"""))
        assertTrue("no longer waiting" in SupabasePreviewMatches.explain("host_away"))
        assertTrue("does not match" in SupabasePreviewMatches.explain("invite_gone"))
        assertTrue("your own code" in SupabasePreviewMatches.explain("own_invite"))
    }
}
