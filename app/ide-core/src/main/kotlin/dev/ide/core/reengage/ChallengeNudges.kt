package dev.ide.core.reengage

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** The two daily-challenge notifications. [wire] names it in analytics and in the keys of the ones shown. */
enum class ChallengeNudgeKind(val wire: String) {
    /** Today's problem is out. Only for someone who has been playing lately. */
    NEW_CHALLENGE("new"),

    /** Today's problem closes soon, and the user has a streak riding on it or has already started it. */
    LAST_CALL("last"),
}

/**
 * What the device knows about the user and the daily challenge. Days are UTC epoch days, the challenge's own
 * calendar: a problem is out from that day's 00:00 UTC to the next day's.
 *
 * Recorded on this device only. A solve made elsewhere is unknown here until the app next reads the day, which
 * is the price of reminders that work signed out and with no server involved.
 */
data class ChallengeReminderState(
    /** The switch in Settings. */
    val enabled: Boolean = true,
    /** The last time the user opened the Challenges tab or a problem, epoch millis; 0 for never. */
    val engagedAtMs: Long = 0,
    /** The latest day this device saw solved, or -1. */
    val lastSolvedDay: Long = -1,
    /** The streak as of [lastSolvedDay]. Alive only while [lastSolvedDay] is today or yesterday. */
    val streak: Int = 0,
    /** The latest day whose problem the user opened (started its solve clock), or -1. */
    val startedDay: Long = -1,
    /** The keys ([ChallengeNudge.key]) of the notifications already shown, so none is shown twice. */
    val sent: Set<String> = emptySet(),
)

/** One planned notification: [kind] for [day], to show at [atMs]. */
data class ChallengeNudge(
    val kind: ChallengeNudgeKind,
    val day: Long,
    val atMs: Long,
    /** When the day's problem closes. */
    val deadlineMs: Long,
    /** The streak a solve today would continue, or 0 when there is none to lose. */
    val streak: Int,
) {
    val key: String get() = "${kind.wire}:$day"
}

/**
 * When the daily-challenge notifications are due. Pure, so the rules can be tested across time zones; the
 * Android launcher stores the state, wakes up and shows what this says is due.
 *
 * The problem changes at 00:00 UTC everywhere, which is 01:00 in Paris and 05:30 in Delhi. So nothing here is
 * timed by UTC alone: each notification is moved out of the user's local night, and dropped when no local
 * daytime is left for it.
 */
object ChallengeNudges {

    const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val HOUR_MS = 60 * 60 * 1000L

    /** "Today's challenge is up" goes only to someone who opened the challenges within this long. */
    const val ENGAGED_WINDOW_MS = 14 * DAY_MS

    /** Local night, in which nothing is shown: from 22:00 to 08:00. */
    private val QUIET_FROM: LocalTime = LocalTime.of(22, 0)
    private val QUIET_UNTIL: LocalTime = LocalTime.of(8, 0)

    /** The last call moved out of the night lands at this local time the evening before. */
    private val EVENING: LocalTime = LocalTime.of(21, 30)

    /** Ideally the last call comes this long before the problem closes. */
    private const val LAST_CALL_LEAD_MS = 3 * HOUR_MS

    /**
     * A last call earlier than this before the deadline is not a last call: it is dropped. 13 hours keeps the
     * evening-before one for every zone from UTC+8 to UTC+10:30, where the ideal time is in the night.
     */
    private const val LAST_CALL_MAX_LEAD_MS = 13 * HOUR_MS

    /** An announcement this close to the deadline is not worth it; the last call covers it. */
    private const val NEW_MIN_LEFT_MS = 6 * HOUR_MS

    /** Two notifications on one day are at least this far apart, or the announcement is dropped. */
    private const val MIN_GAP_MS = 4 * HOUR_MS

    fun dayOf(ms: Long): Long = Math.floorDiv(ms, DAY_MS)

    fun dropOf(day: Long): Long = day * DAY_MS

    /** The notifications planned for [day], in time order, whether or not they were shown. */
    fun plan(state: ChallengeReminderState, day: Long, zone: ZoneId): List<ChallengeNudge> {
        if (!state.enabled) return emptyList()
        val drop = dropOf(day)
        val deadline = drop + DAY_MS
        val solved = state.lastSolvedDay >= day

        val streak = if (state.lastSolvedDay == day - 1) state.streak.coerceAtLeast(0) else 0
        val lastCall = if (!solved && (streak > 0 || state.startedDay == day)) {
            lastCallAt(deadline, zone)?.takeIf { it > drop }
        } else null

        val announce = if (!solved && state.startedDay != day && state.engagedAtMs > 0) {
            outOfNight(drop, zone)
                .takeIf { it <= deadline - NEW_MIN_LEFT_MS }
                // Engaged within the window as of the moment it would be shown, not as of now.
                ?.takeIf { it - state.engagedAtMs <= ENGAGED_WINDOW_MS }
                ?.takeIf { lastCall == null || lastCall - it >= MIN_GAP_MS }
        } else null

        return listOfNotNull(
            announce?.let { ChallengeNudge(ChallengeNudgeKind.NEW_CHALLENGE, day, it, deadline, streak) },
            lastCall?.let { ChallengeNudge(ChallengeNudgeKind.LAST_CALL, day, it, deadline, streak) },
        )
    }

    /**
     * What to show at [nowMs]: the latest planned notification of today whose time has come and that was not
     * shown, with every key it settles. A check that ran late shows only the last call, not both.
     */
    fun due(state: ChallengeReminderState, nowMs: Long, zone: ZoneId): Due? {
        val passed = plan(state, dayOf(nowMs), zone).filter { it.atMs <= nowMs && nowMs < it.deadlineMs }
        val show = passed.lastOrNull { it.key !in state.sent } ?: return null
        return Due(show, passed.mapTo(HashSet()) { it.key })
    }

    data class Due(val nudge: ChallengeNudge, val settles: Set<String>)

    /** When to check next: the earliest planned notification after [nowMs] that was not shown, or null for none. */
    fun nextCheckAt(state: ChallengeReminderState, nowMs: Long, zone: ZoneId): Long? {
        val today = dayOf(nowMs)
        return (today..today + 1).asSequence()
            .flatMap { plan(state, it, zone).asSequence() }
            .filter { it.atMs > nowMs && it.key !in state.sent }
            .minOfOrNull { it.atMs }
    }

    /** Whole hours left at [nowMs] until [deadlineMs], rounded to the nearest and never below one. */
    fun hoursLeft(nowMs: Long, deadlineMs: Long): Int =
        ((deadlineMs - nowMs + HOUR_MS / 2) / HOUR_MS).toInt().coerceAtLeast(1)

    /** [ms], or the end of the local night it falls in. */
    private fun outOfNight(ms: Long, zone: ZoneId): Long {
        val local = ZonedDateTime.ofInstant(Instant.ofEpochMilli(ms), zone)
        val time = local.toLocalTime()
        if (!quiet(time)) return ms
        val morningOf: LocalDate = if (time >= QUIET_FROM) local.toLocalDate().plusDays(1) else local.toLocalDate()
        return morningOf.atTime(QUIET_UNTIL).atZone(zone).toInstant().toEpochMilli()
    }

    /** [LAST_CALL_LEAD_MS] before [deadline], or the evening before when that is in the night; null if too early. */
    private fun lastCallAt(deadline: Long, zone: ZoneId): Long? {
        val ideal = deadline - LAST_CALL_LEAD_MS
        val local = ZonedDateTime.ofInstant(Instant.ofEpochMilli(ideal), zone)
        val time = local.toLocalTime()
        val at = if (!quiet(time)) {
            ideal
        } else {
            val eveningOf = if (time >= QUIET_FROM) local.toLocalDate() else local.toLocalDate().minusDays(1)
            eveningOf.atTime(EVENING).atZone(zone).toInstant().toEpochMilli()
        }
        return at.takeIf { deadline - it <= LAST_CALL_MAX_LEAD_MS }
    }

    private fun quiet(time: LocalTime): Boolean = time >= QUIET_FROM || time < QUIET_UNTIL
}
