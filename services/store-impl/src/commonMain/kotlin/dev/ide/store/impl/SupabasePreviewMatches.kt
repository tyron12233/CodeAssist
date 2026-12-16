package dev.ide.store.impl

import dev.ide.platform.JsonReader
import dev.ide.platform.JsonWriter
import dev.ide.store.PreviewLeague
import dev.ide.store.PreviewMatchService
import dev.ide.store.PreviewMatchState
import dev.ide.store.PreviewOutcome
import dev.ide.store.PreviewPhase
import dev.ide.store.PreviewSide
import dev.ide.store.PreviewStanding
import dev.ide.store.PreviewTarget
import dev.ide.store.StoreResult
import dev.ide.store.impl.SupabaseAiCreditsService.Companion.aiCreditsSession
import dev.ide.store.impl.platform.StoreHttp

/**
 * Preview Match over the `preview_match_*` functions (supabase/migrations/20261216000100_preview_match.sql).
 *
 * Every call carries the signed-in user's token: a round is between accounts, so there is nothing to do
 * anonymously. A round is polled about once a second by each side, so the timeouts are short; a poll that
 * does not come back is simply followed by the next one.
 */
class SupabasePreviewMatches(
    url: String,
    private val apiKey: String,
    /** The session's owner, for the signed-in user's access token (the shape the daily challenge takes). */
    private val accounts: AiCreditsSession,
    connectTimeoutMs: Int = 6_000,
    readTimeoutMs: Int = 8_000,
) : PreviewMatchService {

    constructor(url: String, apiKey: String, accounts: SupabaseAccountService) : this(url, apiKey, accounts.aiCreditsSession())

    private val http = StoreHttp(connectTimeoutMs, readTimeoutMs)
    private val base = url.trimEnd('/')
    private val configured = url.isNotBlank() && apiKey.isNotBlank()

    override fun matchesAvailable(): Boolean = configured

    override fun join(league: PreviewLeague, ghost: Boolean): StoreResult<PreviewMatchState> =
        rpc("preview_match_join", JsonWriter.obj("p_league" to league.wire, "p_ghost" to ghost)).flatMap { state(it, league) }

    override fun leave(): StoreResult<Unit> = rpc("preview_match_leave", "{}").map { }

    override fun poll(matchId: String, percent: Int?, source: String?): StoreResult<PreviewMatchState> =
        rpc("preview_match_poll", JsonWriter.obj("p_match" to matchId, "p_percent" to percent, "p_source" to source))
            .flatMap { state(it, PreviewLeague.CLASSIC) }

    override fun standing(league: PreviewLeague): StoreResult<PreviewStanding> =
        rpc("preview_match_me", JsonWriter.obj("p_league" to league.wire)).map { root ->
            PreviewStanding(
                league = PreviewLeague.of(JsonReader.str(root, "league") ?: league.wire),
                rating = JsonReader.int(root, "rating", 1000),
                played = JsonReader.int(root, "played"),
                won = JsonReader.int(root, "won"),
                targets = JsonReader.int(root, "targets"),
            )
        }

    override fun invite(code: String?, league: PreviewLeague): StoreResult<PreviewMatchState> =
        rpc("preview_match_invite", JsonWriter.obj("p_code" to code, "p_league" to league.wire)).flatMap { state(it, league) }

    private fun <T, R> StoreResult<T>.map(f: (T) -> R): StoreResult<R> = flatMap { StoreResult.Ok(f(it)) }

    private fun <T, R> StoreResult<T>.flatMap(f: (T) -> StoreResult<R>): StoreResult<R> = when (this) {
        is StoreResult.Ok -> f(value)
        is StoreResult.Unavailable -> StoreResult.Unavailable(reason)
        is StoreResult.Failed -> StoreResult.Failed(message, status)
    }

    private fun state(root: Any?, asked: PreviewLeague): StoreResult<PreviewMatchState> =
        parseState(root, asked)?.let { StoreResult.Ok(it) }
            ?: StoreResult.Failed(explain(JsonReader.str(root, "reason")))

    private fun rpc(name: String, body: String): StoreResult<Any?> {
        if (!configured) return StoreResult.Unavailable("Preview Match is not configured in this build")
        val token = accounts.bearer() ?: return StoreResult.Failed(explain("auth"), 401)
        val first = send(name, body, token)
        // A lobby can sit open past the access token's life; refresh once rather than answer "sign in".
        if (first is StoreResult.Failed && first.status == 401) {
            val fresh = accounts.reauthorize(token) ?: return first
            return send(name, body, fresh)
        }
        return first
    }

    private fun send(name: String, body: String, token: String): StoreResult<Any?> {
        val r = http.request(
            method = "POST",
            url = "$base/rest/v1/rpc/$name",
            headers = mapOf("Content-Type" to "application/json", "apikey" to apiKey, "Authorization" to "Bearer $token"),
            body = body,
        )
        if (r.error != null) return StoreResult.Unavailable(r.error)
        if (r.status !in 200..299) return StoreResult.Failed("$name failed", r.status)
        return StoreResult.Ok(JsonReader.parseOrNull(r.body))
    }

    companion object {
        /** What a refused call means, for the lobby. */
        fun explain(reason: String?): String = when (reason) {
            "auth" -> "Sign in to play"
            "no_targets" -> "There are no rounds to play yet"
            "not_found" -> "That round is over"
            "league" -> "That league does not exist"
            "invite_gone" -> "That code does not match an open invite"
            "host_away" -> "Whoever sent that code is no longer waiting"
            "own_invite" -> "That is your own code. Send it to a friend"
            else -> "Could not reach the match server"
        }

        /** A `preview_match_join`/`preview_match_poll` answer, or null when the server refused (`ok: false`). */
        fun parseState(root: Any?, asked: PreviewLeague = PreviewLeague.CLASSIC): PreviewMatchState? {
            if (!JsonReader.bool(root, "ok")) return null
            val phase = when (JsonReader.str(root, "state")) {
                "waiting" -> PreviewPhase.WAITING
                "countdown" -> PreviewPhase.COUNTDOWN
                "running" -> PreviewPhase.RUNNING
                "finished" -> PreviewPhase.FINISHED
                else -> return null
            }
            val league = JsonReader.str(root, "league")?.let(PreviewLeague::of) ?: asked
            val target = JsonReader.obj(root)?.get("target")?.let { t ->
                val id = JsonReader.str(t, "id") ?: return@let null
                PreviewTarget(
                    id = id,
                    title = JsonReader.str(t, "title") ?: id,
                    tier = JsonReader.int(t, "tier", 1),
                    reference = JsonReader.str(t, "reference").orEmpty(),
                    scaffold = JsonReader.str(t, "scaffold").orEmpty(),
                    widthDp = JsonReader.int(t, "widthDp", 360),
                    heightDp = JsonReader.int(t, "heightDp", 640),
                )
            }
            return PreviewMatchState(
                phase = phase,
                league = league,
                matchId = JsonReader.str(root, "matchId"),
                ghost = JsonReader.bool(root, "ghost"),
                serverNowMs = JsonReader.long(root, "serverNowMs"),
                startsAtMs = JsonReader.long(root, "startsAtMs"),
                endsAtMs = JsonReader.long(root, "endsAtMs"),
                winAt = JsonReader.int(root, "winAt", 95),
                target = target,
                you = side(JsonReader.obj(root)?.get("you")),
                opponent = side(JsonReader.obj(root)?.get("opponent")),
                outcome = when (JsonReader.str(root, "winner")) {
                    "you" -> PreviewOutcome.YOU
                    "opponent" -> PreviewOutcome.OPPONENT
                    "draw" -> PreviewOutcome.DRAW
                    else -> null
                },
                waitedMs = JsonReader.long(root, "waitedMs"),
                inviteCode = JsonReader.str(root, "code"),
                // Absent from an answer written before friendly rounds existed, where every round was rated.
                rated = (JsonReader.obj(root)?.get("rated") as? Boolean) ?: true,
            )
        }

        private fun side(v: Any?): PreviewSide {
            val o = JsonReader.obj(v) ?: return PreviewSide()
            return PreviewSide(
                handle = JsonReader.str(v, "handle"),
                displayName = JsonReader.str(v, "displayName"),
                avatarUrl = JsonReader.str(v, "avatarUrl"),
                percent = JsonReader.int(v, "percent"),
                rating = (o["rating"] as? Number)?.toInt(),
                ratingAfter = (o["ratingAfter"] as? Number)?.toInt(),
                isGhost = JsonReader.bool(v, "isGhost"),
                source = JsonReader.str(v, "source"),
            )
        }
    }
}
