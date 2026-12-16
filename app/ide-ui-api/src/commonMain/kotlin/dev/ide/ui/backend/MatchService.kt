package dev.ide.ui.backend

/**
 * Preview Match as the UI sees it: two players are shown the same target screen and race to recreate it in
 * Compose, each watching the other's match percentage climb.
 *
 * The UI does the judging. It renders the target's [UiMatchTarget.reference] and the player's attempt with the
 * same preview, scores one against the other, and reports the percentage through [poll]; this service finds the
 * opponent, keeps the clock and carries the percentages across. Everything here is one round trip, and [poll] is
 * called about once a second for as long as a round runs.
 */
enum class UiMatchLeague { CLASSIC, AI }

enum class UiMatchPhase { WAITING, COUNTDOWN, RUNNING, FINISHED }

enum class UiMatchOutcome { YOU, OPPONENT, DRAW }

/** A screen to recreate: [reference] is its source, [scaffold] what both players start from. */
data class UiMatchTarget(
    val id: String,
    val title: String,
    val tier: Int = 1,
    val reference: String = "",
    val scaffold: String = "",
    val widthDp: Int = 360,
    val heightDp: Int = 640,
)

/** One side of a round. [source] is the opponent's final code, present only once the round is over. */
data class UiMatchSide(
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

/**
 * Where a search or a round stands. [error] non-null means the call was refused or did not get through, and the
 * rest is the default. The clock values are the server's, in epoch milliseconds: the difference between
 * [serverNowMs] and the local clock when the answer arrived is what turns them into a local countdown.
 */
data class UiMatchState(
    val phase: UiMatchPhase = UiMatchPhase.WAITING,
    val league: UiMatchLeague = UiMatchLeague.CLASSIC,
    val matchId: String? = null,
    val ghost: Boolean = false,
    val serverNowMs: Long = 0,
    val startsAtMs: Long = 0,
    val endsAtMs: Long = 0,
    /** Reaching this percentage ends the round at once. */
    val winAt: Int = 95,
    val target: UiMatchTarget? = null,
    val you: UiMatchSide = UiMatchSide(),
    val opponent: UiMatchSide = UiMatchSide(),
    val outcome: UiMatchOutcome? = null,
    val waitedMs: Long = 0,
    val error: String? = null,
    /** While hosting a friendly round: the code to pass on. */
    val inviteCode: String? = null,
    /** False for a friendly round, which moves no rating. */
    val rated: Boolean = true,
)

/**
 * Where the project a round renders with is on disk: its [rootPath] and the source file ([mainPath]) a round's
 * code stands in for. For a host that draws previews itself, from its own reading of the project (iOS).
 */
data class UiMatchScratch(val rootPath: String, val mainPath: String)

/** What the AI made of a request in an AI-league round: the whole new [code], or why there is none. */
data class UiMatchAssist(val code: String? = null, val error: String? = null)

/** The player's standing in a league. [targets] is how many screens there are to play; zero means none yet. */
data class UiMatchStanding(
    val league: UiMatchLeague = UiMatchLeague.CLASSIC,
    val rating: Int = 1000,
    val played: Int = 0,
    val won: Int = 0,
    val targets: Int = 0,
    val error: String? = null,
)

interface MatchService {
    /** False where the host has no match backend; the entry point is hidden. */
    fun matchesAvailable(): Boolean = false

    /**
     * Get the preview ready before a round is offered: resolve the Compose libraries the round renders with (the
     * ones this app is built with, so the preview binds to the app's own Compose) and render once, so the first
     * frame of a round is not the slow one. True when a round can start; false when the libraries could not be
     * prepared (offline on first use).
     */
    suspend fun warmUp(): Boolean = false

    /** Look for a round, or pick up the one this player is already in. With [ghost], play a recorded run. */
    suspend fun join(league: UiMatchLeague, ghost: Boolean = false): UiMatchState = UiMatchState(error = "Preview Match is not available")

    /** Stop looking. */
    suspend fun leave() {}

    /** Report this side's current [percent] (null just to look), and its [source] near the end, and get both sides back. */
    suspend fun poll(matchId: String, percent: Int? = null, source: String? = null): UiMatchState =
        UiMatchState(error = "Preview Match is not available")

    suspend fun standing(league: UiMatchLeague): UiMatchStanding = UiMatchStanding(league, error = "Preview Match is not available")

    /**
     * The project a round renders with, prepared (its Compose libraries resolved) if it was not already. Null
     * when it could not be. Hosts that render through the engine never need it.
     */
    suspend fun scratch(): UiMatchScratch? = null

    /**
     * Host a friendly round: the answer carries [UiMatchState.inviteCode] to pass on. Called every second or two
     * while the code is on screen; it turns into the round once someone enters the code. Not rated.
     */
    suspend fun invite(league: UiMatchLeague): UiMatchState = UiMatchState(error = "Preview Match is not available")

    /** Join the round of whoever handed over [code]. */
    suspend fun acceptInvite(code: String): UiMatchState = UiMatchState(error = "Preview Match is not available")

    /**
     * The AI league's helper: [code] is the attempt as it stands and [instruction] what the player asked for in
     * their own words. The model the player has set up for the agent rewrites the file and the whole of it comes
     * back. It is never shown the target: describing what to build is the player's half of the round.
     */
    suspend fun assist(code: String, instruction: String): UiMatchAssist = UiMatchAssist(error = "The AI is not available")

    object Unsupported : MatchService
}
