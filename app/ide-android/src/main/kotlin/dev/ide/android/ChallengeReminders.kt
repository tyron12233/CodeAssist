package dev.ide.android

import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import dev.ide.analytics.AnalyticsEvent
import dev.ide.analytics.AnalyticsService
import dev.ide.analytics.EventCategory
import dev.ide.analytics.Events
import dev.ide.core.ChallengeReminderHost
import dev.ide.core.reengage.ChallengeNudge
import dev.ide.core.reengage.ChallengeNudgeKind
import dev.ide.core.reengage.ChallengeNudges
import dev.ide.core.reengage.ChallengeReminderState
import dev.ide.platform.log.Log
import dev.ide.ui.backend.UiNotification
import dev.ide.ui.backend.UiNotificationKind
import dev.ide.ui.backend.UiNotificationTarget
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.challenge_nudge_hours_left
import dev.ide.ui.generated.resources.challenge_nudge_last_body
import dev.ide.ui.generated.resources.challenge_nudge_last_title
import dev.ide.ui.generated.resources.challenge_nudge_last_title_streak
import dev.ide.ui.generated.resources.challenge_nudge_new_body
import dev.ide.ui.generated.resources.challenge_nudge_new_body_streak
import dev.ide.ui.generated.resources.challenge_nudge_new_title
import dev.ide.ui.generated.resources.challenge_nudge_streak
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/**
 * The daily-challenge notifications: today's problem is out, and it closes soon with a streak on the line. When
 * one is due is [ChallengeNudges]'s rule; this is the Android half that records what the rule needs, wakes up
 * when one could be due, and shows it.
 *
 * On the device rather than pushed: each one is timed to the user's own day (the problem changes at 00:00 UTC,
 * the middle of the night for half the world) and sent only to someone it concerns, which a broadcast to every
 * install can do neither of.
 *
 * The check runs when the app is not running, so it reads its own small preferences file and never starts the
 * engine. The engine writes to that file as the user plays ([challengesOpened], [challengeStarted],
 * [challengeSolved]); the activity writes the switch in Settings as it comes and goes ([used]).
 */
internal object ChallengeReminders : ChallengeReminderHost {

    /** The app preference behind the switch in Settings (Privacy & Data); absent means on. */
    const val ENABLED_PREF = "settings.privacy.challengeReminders"

    private const val FILE = "challenge_reminders"
    private const val WORK = "challenge-reminder"

    /** The tray tag of these notifications: one entry at a time, separate from the other reminders'. */
    private const val TAG = "challenge-reminder"

    /** WorkManager does not promise to be exact; a check is never scheduled sooner than this. */
    private const val MIN_DELAY_MS = 60_000L

    private const val K_ENABLED = "enabled"
    private const val K_ENGAGED = "engagedAt"
    private const val K_SOLVED_DAY = "lastSolvedDay"
    private const val K_STREAK = "streak"
    private const val K_STARTED_DAY = "startedDay"
    private const val K_SENT = "sent"
    private const val K_SENT_AT = "lastSentAt"
    private const val K_SENT_KIND = "lastSentKind"
    private const val K_EVENTS = "events"

    private val log = Log.logger("ide.reminders")

    /** One thread, so what the engine reports is written in the order it happened. */
    private val io = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "challenge-reminders").apply { isDaemon = true }
    }

    @Volatile private var appContext: Context? = null

    /** Called once at startup, so the engine's reports (which come with no context) can reach storage. */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /** The app came to the front or left it: remember the switch, and schedule from what is stored now. */
    fun used(context: Context, enabled: Boolean?) {
        val app = context.applicationContext
        io.execute {
            runCatching {
                val prefs = prefs(app)
                if (enabled != null && prefs.getBoolean(K_ENABLED, true) != enabled) {
                    prefs.edit().putBoolean(K_ENABLED, enabled).commit()
                }
                schedule(app, read(prefs))
            }.onFailure { log.warn("challenge reminders: recording use failed", it) }
        }
    }

    override fun challengesOpened() = record { prefs, edit, now ->
        // Back after a notification: what they are judged by.
        val sentAt = prefs.getLong(K_SENT_AT, 0)
        if (sentAt > prefs.getLong(K_ENGAGED, 0)) {
            queueEvent(prefs, edit, "returned", prefs.getString(K_SENT_KIND, null).orEmpty(), "", now - sentAt)
        }
        edit.putLong(K_ENGAGED, now)
        true
    }

    override fun challengeStarted(day: Long) = record { prefs, edit, now ->
        edit.putLong(K_ENGAGED, now)
        if (day > prefs.getLong(K_STARTED_DAY, -1)) edit.putLong(K_STARTED_DAY, day)
        true
    }

    override fun challengeSolved(day: Long, streak: Int) = record { prefs, edit, _ ->
        if (day < prefs.getLong(K_SOLVED_DAY, -1)) return@record false
        edit.putLong(K_SOLVED_DAY, day).putInt(K_STREAK, streak.coerceAtLeast(0))
        // A reminder about the day just solved is wrong now; one about another day is left alone.
        day == ChallengeNudges.dayOf(System.currentTimeMillis())
    }

    /** Apply an update from the engine, then reschedule. [update] answers whether to clear the tray entry. */
    private inline fun record(crossinline update: (SharedPreferences, SharedPreferences.Editor, Long) -> Boolean) {
        val context = appContext ?: return
        io.execute {
            runCatching {
                val prefs = prefs(context)
                val edit = prefs.edit()
                val clear = update(prefs, edit, System.currentTimeMillis())
                edit.commit()
                if (clear) context.getSystemService(NotificationManager::class.java)?.cancel(TAG, AndroidNotificationPresenter.TRAY_ID)
                schedule(context, read(prefs))
            }.onFailure { log.warn("challenge reminders: recording failed", it) }
        }
    }

    /** Hand what the checks recorded while the app was away to analytics (a no-op without consent). */
    fun flushEvents(context: Context, analytics: AnalyticsService) {
        runCatching {
            val prefs = prefs(context)
            val events = prefs.getStringSet(K_EVENTS, emptySet()).orEmpty()
            if (events.isEmpty()) return
            prefs.edit().remove(K_EVENTS).commit()
            for (line in events) {
                val (phase, kind, outcome, value) = line.split('|').takeIf { it.size == 4 } ?: continue
                analytics.track(
                    AnalyticsEvent(
                        Events.CHALLENGE_REMINDER,
                        EventCategory.USAGE,
                        buildMap {
                            put("phase", phase)
                            put("kind", kind)
                            if (outcome.isNotEmpty()) put("outcome", outcome)
                            if (phase == "returned") put("hours_after", (value.toLongOrNull()?.div(3_600_000L) ?: 0).toString())
                        },
                    ),
                )
            }
        }
    }

    /** What the scheduled check does: show the notification that is due, if one is, and schedule the next. */
    internal fun check(context: Context) {
        val prefs = prefs(context)
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val state = read(prefs)
        val due = ChallengeNudges.due(state, now, zone)
        if (due != null) {
            val shown = show(context, due.nudge, now)
            val outcome = if (shown) "shown" else "blocked"
            val edit = prefs.edit()
                .putStringSet(K_SENT, recent(state.sent + due.settles, now))
                .putLong(K_SENT_AT, now)
                .putString(K_SENT_KIND, due.nudge.kind.wire)
            queueEvent(prefs, edit, "due", due.nudge.kind.wire, outcome, 0)
            edit.commit()
            log.info("challenge reminder ${due.nudge.kind.wire}: $outcome")
        }
        schedule(context, read(prefs))
    }

    private fun show(context: Context, nudge: ChallengeNudge, now: Long): Boolean {
        val hours = ChallengeNudges.hoursLeft(now, nudge.deadlineMs)
        val (title, body) = runCatching { runBlocking { text(nudge, hours) } }
            .onFailure { log.warn("challenge reminder strings failed; using English", it) }
            .getOrElse { english(nudge, hours) }
        val notification = UiNotification(
            id = "$TAG-$now",
            kind = UiNotificationKind.SYSTEM,
            title = title,
            body = body,
            timestampMs = now,
            target = UiNotificationTarget.Screen("challenges"),
            key = TAG,
        )
        if (!AndroidNotificationPresenter(context).post(notification, AndroidNotificationPresenter.TrayChannel.DAILY_CHALLENGE)) return false
        // The in-app list shows it too on the next launch, as it does a push that arrived while the app was closed.
        PendingPushes.add(context, notification)
        return true
    }

    private suspend fun text(nudge: ChallengeNudge, hours: Int): Pair<String, String> {
        val left = getPluralString(Res.plurals.challenge_nudge_hours_left, hours, hours)
        val streak = if (nudge.streak > 0) getPluralString(Res.plurals.challenge_nudge_streak, nudge.streak, nudge.streak) else null
        return when (nudge.kind) {
            ChallengeNudgeKind.NEW_CHALLENGE -> getString(Res.string.challenge_nudge_new_title) to
                (streak?.let { getString(Res.string.challenge_nudge_new_body_streak, it) } ?: getString(Res.string.challenge_nudge_new_body, left))
            ChallengeNudgeKind.LAST_CALL ->
                (streak?.let { getString(Res.string.challenge_nudge_last_title_streak, it) } ?: getString(Res.string.challenge_nudge_last_title)) to
                    getString(Res.string.challenge_nudge_last_body, left)
        }
    }

    /** The English text, for when the resources can't be read (a plural lookup with no locale rules, say). */
    private fun english(nudge: ChallengeNudge, hours: Int): Pair<String, String> {
        val left = if (hours == 1) "1 hour left" else "$hours hours left"
        val streak = nudge.streak.takeIf { it > 0 }?.let { "$it-day streak" }
        return when (nudge.kind) {
            ChallengeNudgeKind.NEW_CHALLENGE -> "Today's challenge is up" to
                (streak?.let { "Solve it to keep your $it going." } ?: "A new problem is waiting: $left to solve it.")
            ChallengeNudgeKind.LAST_CALL ->
                (streak?.let { "Don't lose your $it" } ?: "Today's challenge closes soon") to "$left to solve today's challenge."
        }
    }

    private fun schedule(context: Context, state: ChallengeReminderState) {
        val work = WorkManager.getInstance(context)
        val now = System.currentTimeMillis()
        val at = ChallengeNudges.nextCheckAt(state, now, ZoneId.systemDefault())
        if (at == null) {
            work.cancelUniqueWork(WORK)
            return
        }
        work.enqueueUniqueWork(
            WORK,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequest.Builder(CheckWorker::class.java)
                .setInitialDelay((at - now).coerceAtLeast(MIN_DELAY_MS), TimeUnit.MILLISECONDS)
                .build(),
        )
    }

    private fun read(prefs: SharedPreferences): ChallengeReminderState = ChallengeReminderState(
        enabled = prefs.getBoolean(K_ENABLED, true),
        engagedAtMs = prefs.getLong(K_ENGAGED, 0),
        lastSolvedDay = prefs.getLong(K_SOLVED_DAY, -1),
        streak = prefs.getInt(K_STREAK, 0),
        startedDay = prefs.getLong(K_STARTED_DAY, -1),
        sent = prefs.getStringSet(K_SENT, emptySet()).orEmpty(),
    )

    /** The keys still worth remembering: a key names its day, and days before yesterday can't come due again. */
    private fun recent(keys: Set<String>, now: Long): Set<String> {
        val today = ChallengeNudges.dayOf(now)
        return keys.filterTo(HashSet()) { key -> (key.substringAfter(':').toLongOrNull() ?: return@filterTo false) >= today - 1 }
    }

    private fun queueEvent(
        prefs: SharedPreferences, edit: SharedPreferences.Editor, phase: String, kind: String, outcome: String, value: Long,
    ) {
        // Capped, so a device that never launches the app again cannot grow the file day after day.
        val existing = prefs.getStringSet(K_EVENTS, emptySet()).orEmpty()
        if (existing.size < 50) edit.putStringSet(K_EVENTS, existing + "$phase|$kind|$outcome|$value")
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Runs [check] when a notification could be due. Named in WorkManager's database, so it keeps its name. */
    class CheckWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
        override fun doWork(): Result {
            runCatching { check(applicationContext) }.onFailure { log.warn("challenge reminder check failed", it) }
            return Result.success()
        }
    }
}
