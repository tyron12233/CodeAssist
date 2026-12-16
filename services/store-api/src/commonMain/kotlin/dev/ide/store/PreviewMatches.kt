package dev.ide.store

/**
 * The Preview Match contract: two players are shown the same target screen and race to recreate it.
 *
 * These types mirror what `preview_match_join()`, `preview_match_poll()` and `preview_match_me()` return
 * (supabase/migrations/20261216000100_preview_match.sql). The device does the judging: it renders the
 * target's [PreviewTarget.reference] and the player's attempt itself and reports a percentage, so nothing
 * here renders or scores anything. Like the daily challenge it shares the store's session, which is why it
 * lives beside the store.
 */

/** Which ladder a round counts for. The AI league is where the agent and inline AI are allowed. */
enum class PreviewLeague(val wire: String) {
    CLASSIC("classic"), AI("ai");

    companion object {
        fun of(raw: String?): PreviewLeague = if (raw?.lowercase() == "ai") AI else CLASSIC
    }
}

/** A screen to recreate. [reference] is its source; [scaffold] is what both players start from. */
data class PreviewTarget(
    val id: String,
    val title: String,
    val tier: Int,
    val reference: String,
    val scaffold: String,
    val widthDp: Int,
    val heightDp: Int,
)

/** One side of a round. [source] is only present for the opponent, and only once the round is over. */
data class PreviewSide(
    val handle: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val percent: Int = 0,
    val rating: Int? = null,
    val ratingAfter: Int? = null,
    /** A recorded run of a real player, replayed at the pace it had. */
    val isGhost: Boolean = false,
    val source: String? = null,
)

enum class PreviewPhase { WAITING, COUNTDOWN, RUNNING, FINISHED }

enum class PreviewOutcome { YOU, OPPONENT, DRAW }

/**
 * Where a search or a round stands. While [phase] is [PreviewPhase.WAITING] there is no round yet and only
 * [waitedMs] means anything. The three clock values are the server's, in epoch milliseconds: compare
 * [serverNowMs] with the local clock at the moment the answer arrived and count down from there.
 */
data class PreviewMatchState(
    val phase: PreviewPhase,
    val league: PreviewLeague,
    val matchId: String? = null,
    val ghost: Boolean = false,
    val serverNowMs: Long = 0,
    val startsAtMs: Long = 0,
    val endsAtMs: Long = 0,
    /** Reaching this percentage ends the round at once. */
    val winAt: Int = 95,
    val target: PreviewTarget? = null,
    val you: PreviewSide = PreviewSide(),
    val opponent: PreviewSide = PreviewSide(),
    val outcome: PreviewOutcome? = null,
    val waitedMs: Long = 0,
    /** While hosting a friendly round: the code to pass on. Null in every other state. */
    val inviteCode: String? = null,
    /** False for a friendly round, which moves no rating. */
    val rated: Boolean = true,
)

/** The player's standing in one league, and whether there is anything to play ([targets]). */
data class PreviewStanding(val league: PreviewLeague, val rating: Int = 1000, val played: Int = 0, val won: Int = 0, val targets: Int = 0)

interface PreviewMatchService {
    /** False where the host has no backend configured; the lobby then offers nothing. */
    fun matchesAvailable(): Boolean

    /**
     * Look for a round, or pick up the one this player is already in. Called every second or two while the
     * lobby searches. With [ghost] the search ends in a round against a recorded run.
     */
    fun join(league: PreviewLeague, ghost: Boolean = false): StoreResult<PreviewMatchState>

    /** Stop looking. */
    fun leave(): StoreResult<Unit>

    /**
     * The round's heartbeat: report this side's current [percent] (null just to look) and get both sides
     * back. [source] is the attempt's code, sent with the last reports so the replay can show it.
     */
    fun poll(matchId: String, percent: Int? = null, source: String? = null): StoreResult<PreviewMatchState>

    fun standing(league: PreviewLeague): StoreResult<PreviewStanding>

    /**
     * Play a friend. With [code] null this player hosts: the answer carries [PreviewMatchState.inviteCode] to
     * pass on, and the call is repeated every second or two while the code is on screen, turning into the round
     * once someone enters it. With a [code], join its host's round (in the host's league).
     */
    fun invite(code: String?, league: PreviewLeague): StoreResult<PreviewMatchState> =
        StoreResult.Unavailable("Playing a friend is not available in this build")

    object Unsupported : PreviewMatchService {
        private fun <T> off(): StoreResult<T> = StoreResult.Unavailable("Preview Match is not available in this build")
        override fun matchesAvailable() = false
        override fun join(league: PreviewLeague, ghost: Boolean): StoreResult<PreviewMatchState> = off()
        override fun leave(): StoreResult<Unit> = off()
        override fun poll(matchId: String, percent: Int?, source: String?): StoreResult<PreviewMatchState> = off()
        override fun standing(league: PreviewLeague): StoreResult<PreviewStanding> = off()
    }
}
