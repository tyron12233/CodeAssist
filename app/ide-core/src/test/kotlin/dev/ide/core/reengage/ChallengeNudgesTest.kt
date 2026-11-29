package dev.ide.core.reengage

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChallengeNudgesTest {

    /** 2026-11-30, a Monday, as a UTC epoch day. */
    private val day = java.time.LocalDate.of(2026, 11, 30).toEpochDay()
    private val drop = ChallengeNudges.dropOf(day)
    private val deadline = drop + ChallengeNudges.DAY_MS

    private fun local(zone: String, ms: Long): LocalDateTime =
        LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms), ZoneId.of(zone))

    /** Played yesterday, a 6-day streak, last opened the tab yesterday. */
    private val streaking = ChallengeReminderState(
        engagedAtMs = drop - 10 * 3_600_000L,
        lastSolvedDay = day - 1,
        streak = 6,
        startedDay = day - 1,
    )

    @Test
    fun noNotificationFallsInTheLocalNight() {
        for (zone in listOf("UTC", "Europe/Paris", "Asia/Kolkata", "Asia/Shanghai", "Asia/Tokyo", "America/Los_Angeles",
            "America/New_York", "America/Sao_Paulo", "Australia/Sydney", "Pacific/Auckland", "Pacific/Honolulu", "Pacific/Kiritimati")) {
            for (n in ChallengeNudges.plan(streaking, day, ZoneId.of(zone))) {
                val hour = local(zone, n.atMs).hour
                assertTrue(hour in 8..21, "$zone ${n.kind} at ${local(zone, n.atMs)}")
                assertTrue(n.atMs in drop until deadline, "$zone ${n.kind} outside the day")
            }
        }
    }

    @Test
    fun parisGetsTheNewsInTheMorningAndALastCallBeforeBed() {
        val plan = ChallengeNudges.plan(streaking, day, ZoneId.of("Europe/Paris"))
        assertEquals(listOf(ChallengeNudgeKind.NEW_CHALLENGE, ChallengeNudgeKind.LAST_CALL), plan.map { it.kind })
        assertEquals(8, local("Europe/Paris", plan[0].atMs).hour)
        // The ideal 22:00 is in the night, so 21:30, 3.5 hours before it closes at 01:00.
        assertEquals("21:30", local("Europe/Paris", plan[1].atMs).toLocalTime().toString())
        assertEquals(6, plan[1].streak)
    }

    @Test
    fun theLastCallIsThreeHoursBeforeTheCloseWhenThatIsDaytime() {
        val last = ChallengeNudges.plan(streaking, day, ZoneId.of("America/Los_Angeles")).last()
        assertEquals(ChallengeNudgeKind.LAST_CALL, last.kind)
        assertEquals(deadline - 3 * 3_600_000L, last.atMs)
    }

    @Test
    fun zonesWhoseCloseIsInTheMorningGetTheEveningBefore() {
        // Brisbane closes at 10:00: the ideal 07:00 is night, so 21:30 the evening before, 12.5 hours early.
        val last = ChallengeNudges.plan(streaking, day, ZoneId.of("Australia/Brisbane")).last()
        assertEquals(ChallengeNudgeKind.LAST_CALL, last.kind)
        assertEquals("21:30", local("Australia/Brisbane", last.atMs).toLocalTime().toString())
        // Every whole and half-hour offset keeps a last call no more than 13 hours before the close.
        for (minutes in -12 * 60..14 * 60 step 30) {
            val zone = ZoneOffset.ofTotalSeconds(minutes * 60)
            val call = ChallengeNudges.plan(streaking, day, zone).lastOrNull { it.kind == ChallengeNudgeKind.LAST_CALL }
            assertTrue(call != null && deadline - call.atMs <= 13 * 3_600_000L, "$zone: $call")
        }
    }

    @Test
    fun nothingOnceSolved() {
        val solved = streaking.copy(lastSolvedDay = day, streak = 7, startedDay = day)
        assertTrue(ChallengeNudges.plan(solved, day, ZoneId.of("UTC")).isEmpty())
    }

    @Test
    fun noLastCallWithoutAStreakOrAStart() {
        val broken = streaking.copy(lastSolvedDay = day - 3)
        val plan = ChallengeNudges.plan(broken, day, ZoneId.of("UTC"))
        assertEquals(listOf(ChallengeNudgeKind.NEW_CHALLENGE), plan.map { it.kind })
        assertEquals(0, plan.single().streak)
    }

    @Test
    fun startedTodayGetsALastCallButNoAnnouncement() {
        val started = streaking.copy(lastSolvedDay = -1, streak = 0, startedDay = day)
        val plan = ChallengeNudges.plan(started, day, ZoneId.of("UTC"))
        assertEquals(listOf(ChallengeNudgeKind.LAST_CALL), plan.map { it.kind })
    }

    @Test
    fun noAnnouncementForSomeoneWhoNeverPlayedOrStoppedPlaying() {
        assertTrue(ChallengeNudges.plan(ChallengeReminderState(), day, ZoneId.of("UTC")).isEmpty())
        val lapsed = ChallengeReminderState(engagedAtMs = drop - 20 * ChallengeNudges.DAY_MS)
        assertTrue(ChallengeNudges.plan(lapsed, day, ZoneId.of("UTC")).isEmpty())
    }

    @Test
    fun switchedOffMeansNothing() {
        assertTrue(ChallengeNudges.plan(streaking.copy(enabled = false), day, ZoneId.of("UTC")).isEmpty())
        assertNull(ChallengeNudges.nextCheckAt(streaking.copy(enabled = false), drop, ZoneId.of("UTC")))
    }

    @Test
    fun announcementTooCloseToTheLastCallIsDropped() {
        // UTC+5:30: the drop is at 05:30, so the announcement waits to 08:00; the last call is the evening before
        // the 05:30 close, 21:30. 13.5 hours apart: both stay.
        assertEquals(2, ChallengeNudges.plan(streaking, day, ZoneId.of("Asia/Kolkata")).size)
        // UTC-12: the drop is 12:00 local, the close 12:00 the next day, so the last call is 09:00. Far apart too.
        assertEquals(2, ChallengeNudges.plan(streaking, day, ZoneOffset.ofHours(-12)).size)
        // UTC+8: drop 08:00, close 08:00 next day; the ideal 05:00 is night, so 21:30, 10.5 h early: both stay.
        val shanghai = ChallengeNudges.plan(streaking, day, ZoneId.of("Asia/Shanghai"))
        assertTrue(shanghai.zipWithNext().all { (a, b) -> b.atMs - a.atMs >= 4 * 3_600_000L })
    }

    @Test
    fun dueShowsTheLatestAndSettlesTheRest() {
        val zone = ZoneId.of("UTC")
        val plan = ChallengeNudges.plan(streaking, day, zone)
        // A check that ran late, after both times: only the last call shows, and both are settled.
        val late = ChallengeNudges.due(streaking, plan.last().atMs + 60_000, zone)!!
        assertEquals(ChallengeNudgeKind.LAST_CALL, late.nudge.kind)
        assertEquals(plan.map { it.key }.toSet(), late.settles)
        // Shown once: not again.
        assertNull(ChallengeNudges.due(streaking.copy(sent = late.settles), plan.last().atMs + 120_000, zone))
        // Before the first: nothing due, and the next check is the announcement.
        assertNull(ChallengeNudges.due(streaking, drop + 1, zone))
        assertEquals(plan.first().atMs, ChallengeNudges.nextCheckAt(streaking, drop + 1, zone))
    }

    @Test
    fun nextCheckLooksIntoTomorrow() {
        val zone = ZoneId.of("UTC")
        val sentToday = ChallengeNudges.plan(streaking, day, zone).mapTo(HashSet()) { it.key }
        val next = ChallengeNudges.nextCheckAt(streaking.copy(sent = sentToday), deadline - 1, zone)
        // Tomorrow the streak is broken (no solve today), so only an announcement remains, at 08:00 UTC.
        assertEquals(deadline + 8 * 3_600_000L, next)
    }

    @Test
    fun daylightSavingDayStaysOutOfTheNight() {
        val springForward = java.time.LocalDate.of(2026, 3, 29).toEpochDay() // Europe's change, 01:00 UTC
        val s = streaking.copy(lastSolvedDay = springForward - 1, engagedAtMs = ChallengeNudges.dropOf(springForward) - 1)
        for (n in ChallengeNudges.plan(s, springForward, ZoneId.of("Europe/Berlin"))) {
            assertTrue(local("Europe/Berlin", n.atMs).hour in 8..21, n.toString())
        }
    }

    @Test
    fun hoursLeftRounds() {
        assertEquals(3, ChallengeNudges.hoursLeft(deadline - 3 * 3_600_000L, deadline))
        assertEquals(4, ChallengeNudges.hoursLeft(deadline - (3.5 * 3_600_000L).toLong(), deadline))
        assertEquals(1, ChallengeNudges.hoursLeft(deadline - 60_000, deadline))
    }
}
