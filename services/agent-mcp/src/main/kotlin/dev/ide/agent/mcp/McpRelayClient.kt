package dev.ide.agent.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * The device's half of the hosted relay (`supabase/cloudflare/mcp-relay`): one WebSocket held open to the relay,
 * down which each MCP request Claude posts to this link's public URL arrives, and back up which the answer goes.
 *
 * It does not speak MCP. A request is replayed as it came against the MCP server this app hosts on its own
 * loopback ([localUrl]), and that server's status, body and the two headers a client reads are sent back. So a
 * relayed client gets exactly the tools a local one does.
 *
 * Both directions split a body into frames of [CHUNK_CHARS], because a WebSocket message is limited in size and a
 * tool's answer (a screenshot) is not.
 *
 * Reconnects on its own with a growing, randomized delay until [close], so a fleet of devices dropped at the same
 * moment does not come back in lockstep. The delay starts over only once a connection has held for [STABLE_MS]:
 * a socket that opens and drops again soon after keeps backing off instead of redialing every second. Two answers stop it instead, since retrying cannot help: the link belongs
 * to another account ([State.IN_USE]), and this account opened the same link somewhere else, which takes it over
 * ([State.REPLACED]). A rejected session is refreshed once per attempt ([refreshToken]) before the client reports
 * [State.SIGNED_OUT] and keeps trying at the slow rate. When the relay itself refuses (out of capacity, or any
 * server error), it reports [State.UNAVAILABLE] and waits what the relay asked (Retry-After), minutes rather than
 * seconds, so a relay over its limits is not kept there by its own clients.
 *
 * Each request is acknowledged (`ack`) the moment it is whole, before it is answered, and the socket says so when
 * it opens (`hello`). The relay then knows within seconds when an open socket has no live app behind it.
 *
 * Keep-alive is a text `ping` every [KEEPALIVE_MS], which the relay's runtime answers with `pong` without waking
 * the link's Durable Object (a woken object is what the relay's free plan runs out of). A socket that has heard no
 * `pong` for [PONG_TIMEOUT_MS] is dead and is dropped.
 */
class McpRelayClient(
    relayBaseUrl: String,
    private val secret: String,
    private val localUrl: String,
    private val token: () -> String?,
    private val refreshToken: (stale: String?) -> String? = { null },
    private val onState: (State) -> Unit = {},
    /** Called as relayed requests start and finish, with how many are being answered now. */
    private val onActivity: (inFlight: Int) -> Unit = {},
    private val http: OkHttpClient = defaultClient(),
    /**
     * Asked on the client's own thread before every connection attempt, and may go to the network: the relay's
     * root as published now (remote config), so a moved relay is followed. Null or blank keeps the one in hand.
     */
    private val resolveBaseUrl: (() -> String?)? = null,
    /**
     * Asked when a relayed request arrived through another relay (the one in the address Claude saved), with that
     * relay's root. True moves this client there once the requests in hand are answered, so the link's calls stop
     * costing both relays; the caller should also make [resolveBaseUrl] answer the same from then on.
     */
    private val acceptVia: (String) -> Boolean = { false },
    /**
     * A move [acceptVia] agreed to did not happen: the other relay would not take the app (the link is another
     * account's there, say). The client is back on [previous], which [resolveBaseUrl] should answer again.
     */
    private val moveFailed: (previous: String) -> Unit = {},
) : AutoCloseable {

    enum class State { CONNECTING, CONNECTED, OFFLINE, SIGNED_OUT, IN_USE, REPLACED, CLOSED, UNAVAILABLE }

    @Volatile private var base = relayBaseUrl.trimEnd('/')
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mcp-relay").apply { isDaemon = true } }
    private val workers = Executors.newCachedThreadPool { r -> Thread(r, "mcp-relay-call").apply { isDaemon = true } }
    private val incoming = ConcurrentHashMap<String, Incoming>()

    private val inFlight = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var closed = false
    @Volatile private var retry: ScheduledFuture<*>? = null
    private var delayMs = FIRST_RETRY_MS
    /** When the socket in hand opened (0 before it has), to tell a lasting connection from a flapping one. */
    @Volatile private var openedAtMs = 0L
    @Volatile private var lastPongMs = 0L
    @Volatile private var keepalive: ScheduledFuture<*>? = null
    private var refusedDelayMs = FIRST_REFUSED_RETRY_MS
    /** A relay to move to once nothing is in flight on the socket in hand (see [acceptVia]). */
    @Volatile private var moveTo: String? = null
    /**
     * While a move is under way: the relay being left, and its socket while that is still open. The move is
     * complete when the new relay takes the app ([settleMove]); if it will not, the client goes back ([undoMove]).
     */
    @Volatile private var leavingBase: String? = null
    @Volatile private var leaving: WebSocket? = null
    private var refreshed = false

    @Volatile var state: State = State.CONNECTING
        private set

    /** The address to give Claude as a custom connector. Holding it is the whole of the authorization. */
    val publicUrl: String get() = publicUrl(base, secret)

    fun start(): McpRelayClient {
        scheduler.execute(::connect)
        return this
    }

    override fun close() {
        closed = true
        retry?.cancel(false)
        keepalive?.cancel(false)
        socket?.close(1000, "closed")
        socket = null
        scheduler.shutdownNow()
        workers.shutdownNow()
        publish(State.CLOSED)
    }

    private fun publish(next: State) {
        if (state == next) return
        state = next
        runCatching { onState(next) }
    }

    private fun connect() {
        if (closed) return
        val session = token()
        if (session.isNullOrBlank()) {
            publish(State.SIGNED_OUT)
            scheduleRetry(SLOW_RETRY_MS)
            return
        }
        if (state != State.SIGNED_OUT && state != State.UNAVAILABLE) publish(State.CONNECTING)
        val moved = resolveBaseUrl?.let { runCatching(it).getOrNull() }?.trimEnd('/')?.takeIf { it.isNotBlank() && it != base }
        if (moved != null) {
            base = moved
            runCatching { onState(state) } // the public URL changed with it
        }
        val request = Request.Builder()
            .url(base.replaceFirst("http", "ws") + "/device?link=" + secret)
            .header("Authorization", "Bearer $session")
            .build()
        socket = http.newWebSocket(request, Listener(session))
    }

    /** Waits about [afterMs]: between half of it and all of it, at random, so clients spread out. */
    private fun scheduleRetry(afterMs: Long) {
        if (closed) return
        val wait = if (afterMs <= 0) 0L else afterMs / 2 + (Math.random() * (afterMs / 2)).toLong()
        retry = runCatching { scheduler.schedule(::connect, wait, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private inner class Listener(private val session: String) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            // The reconnect delay is not reset here: only a connection that lasts resets it (see [dropped]).
            refusedDelayMs = FIRST_REFUSED_RETRY_MS
            refreshed = false
            openedAtMs = System.currentTimeMillis()
            lastPongMs = openedAtMs
            webSocket.send(HELLO)
            startKeepalive(webSocket)
            publish(State.CONNECTED)
            settleMove(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text == PONG) { lastPongMs = System.currentTimeMillis(); return }
            val frame = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
            if (frame.string("t") != "req") return
            val id = frame.string("id") ?: return
            val index = frame.int("i") ?: 0
            val total = (frame.int("n") ?: 1).coerceIn(1, MAX_FRAMES)
            val entry = incoming.getOrPut(id) { Incoming(total) }
            if (index == 0) {
                entry.method = frame.string("method") ?: "POST"
                entry.headers = (frame["headers"] as? JsonObject)
                    ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }?.toMap().orEmpty()
            }
            if (!entry.add(index, frame.string("data").orEmpty())) return
            incoming.remove(id)
            webSocket.send(ackFrame(id))
            val body = entry.body()
            runCatching { workers.execute { answer(webSocket, id, entry.method, entry.headers, body) } }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            if (leftBehind(webSocket)) return
            if (code == REPLACED_CODE) stop(State.REPLACED) else dropped(webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (leftBehind(webSocket)) return
            if (code == REPLACED_CODE) stop(State.REPLACED) else dropped(webSocket)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (leftBehind(webSocket)) { response?.close(); return }
            if (undoMove(webSocket)) { response?.close(); return }
            val code = response?.code
            val retryAfterS = response?.header("retry-after")?.trim()?.toLongOrNull()
            response?.close()
            when (code) {
                403 -> stop(State.IN_USE)
                // The relay answered and refused: out of capacity, overloaded, or failing. Say so and wait.
                429, in 500..599 -> refused(webSocket, retryAfterS)
                401 -> {
                    // A session expires hourly; a stale one is the usual 401. Ask for a fresh one once, then say so.
                    if (!refreshed && !closed) {
                        refreshed = true
                        val fresh = runCatching { refreshToken(session) }.getOrNull()
                        if (!fresh.isNullOrBlank() && fresh != session) { scheduleRetry(0); return }
                    }
                    if (socket === webSocket) socket = null
                    publish(State.SIGNED_OUT)
                    scheduleRetry(SLOW_RETRY_MS)
                }
                else -> dropped(webSocket)
            }
        }
    }

    /**
     * Sends the text keep-alive on [webSocket] while it is the one in hand, and drops it once no `pong` has come
     * back for [PONG_TIMEOUT_MS] (cancelling it ends in [WebSocketListener.onFailure], which reconnects).
     */
    private fun startKeepalive(webSocket: WebSocket) {
        keepalive?.cancel(false)
        keepalive = runCatching {
            scheduler.scheduleWithFixedDelay({
                if (socket !== webSocket || closed) {
                    keepalive?.cancel(false)
                } else if (System.currentTimeMillis() - lastPongMs > PONG_TIMEOUT_MS) {
                    webSocket.cancel()
                } else {
                    webSocket.send(PING)
                }
            }, KEEPALIVE_MS, KEEPALIVE_MS, TimeUnit.MILLISECONDS)
        }.getOrNull()
    }

    /** The socket is gone for a reason a retry can fix (no network, the relay restarting). */
    private fun dropped(webSocket: WebSocket) {
        if (socket !== webSocket || closed) return
        socket = null
        incoming.clear()
        keepalive?.cancel(false)
        // A connection that held a while starts the backoff over; one that dropped soon after opening (or never
        // opened) keeps growing it, so a link that cannot stay up does not redial every second.
        val opened = openedAtMs
        openedAtMs = 0L
        if (opened != 0L && System.currentTimeMillis() - opened >= STABLE_MS) delayMs = FIRST_RETRY_MS
        if (state != State.REPLACED && state != State.IN_USE) publish(State.OFFLINE)
        scheduleRetry(delayMs)
        delayMs = (delayMs * 2).coerceAtMost(MAX_RETRY_MS)
    }

    /**
     * The relay refused the connection. Waits what it asked, if it said, within [MIN_REFUSED_RETRY_MS] and
     * [MAX_REFUSED_RETRY_MS]; otherwise a delay that doubles from [FIRST_REFUSED_RETRY_MS].
     */
    private fun refused(webSocket: WebSocket, retryAfterS: Long?) {
        if (socket !== webSocket || closed) return
        socket = null
        incoming.clear()
        keepalive?.cancel(false)
        val asked = retryAfterS?.times(1000)
        val wait = (asked ?: refusedDelayMs).coerceIn(MIN_REFUSED_RETRY_MS, MAX_REFUSED_RETRY_MS)
        refusedDelayMs = (refusedDelayMs * 2).coerceAtMost(MAX_REFUSED_RETRY_MS)
        publish(State.UNAVAILABLE)
        // Not randomized below what the relay asked: a relay out of capacity said when to come back.
        if (closed) return
        val spread = (Math.random() * wait / 4).toLong()
        retry = runCatching { scheduler.schedule(::connect, wait + spread, TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private fun stop(final: State) {
        socket = null
        incoming.clear()
        keepalive?.cancel(false)
        if (!closed) publish(final)
    }

    /** Replay one relayed request against the local MCP server and send what it said. */
    private fun answer(webSocket: WebSocket, id: String, method: String, headers: Map<String, String>, body: String) {
        runCatching { onActivity(inFlight.incrementAndGet()) }
        try {
            replay(webSocket, id, method, headers, body)
            noteVia(headers[VIA_HEADER])
        } finally {
            val left = inFlight.decrementAndGet()
            runCatching { onActivity(left) }
            if (left == 0) moveTo?.let { move(webSocket, it) }
        }
    }

    @Synchronized
    private fun noteVia(via: String?) {
        val target = via?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return
        if (target == base || target == moveTo || closed) return
        if (runCatching { acceptVia(target) }.getOrDefault(false)) moveTo = target
    }

    /**
     * Dials [target], keeping [webSocket] until the new relay has taken the app: a relay that will not (the link is
     * another account's there, or it is out of capacity) leaves the client where it was.
     */
    @Synchronized
    private fun move(webSocket: WebSocket, target: String) {
        if (moveTo != target || closed || socket !== webSocket) return
        moveTo = null
        leavingBase = base
        leaving = webSocket
        base = target
        // No longer the socket in hand: its keep-alive stops, and a call still arriving on it is still answered.
        socket = null
        runCatching { scheduler.execute(::connect) }
    }

    /**
     * The new relay took the app: the move is done. The socket left behind goes [MOVE_GRACE_MS] later, so a call
     * already on its way through the other relay, or one the new relay still takes this link for offline (it
     * remembers that briefly), is still answered.
     */
    @Synchronized
    private fun settleMove(opened: WebSocket) {
        if (leavingBase == null || socket !== opened) return
        val old = leaving
        leavingBase = null
        leaving = null
        runCatching { onState(state) } // the public URL changed with it
        if (old != null) runCatching { scheduler.schedule({ old.close(1000, "moved") }, MOVE_GRACE_MS, TimeUnit.MILLISECONDS) }
    }

    /** The new relay would not take the app: back to the one it was on, on its socket if that is still open. */
    @Synchronized
    private fun undoMove(failed: WebSocket): Boolean {
        val from = leavingBase ?: return false
        if (socket !== failed) return false
        val old = leaving
        leavingBase = null
        leaving = null
        base = from
        runCatching { moveFailed(from) }
        if (old != null && !closed) {
            socket = old
            lastPongMs = System.currentTimeMillis()
            startKeepalive(old)
            publish(State.CONNECTED)
        } else {
            socket = null
            publish(State.OFFLINE)
            scheduleRetry(delayMs)
        }
        return true
    }

    /** True for the socket a move is leaving: its end changes nothing, the client is on the other one by then. */
    @Synchronized
    private fun leftBehind(webSocket: WebSocket): Boolean {
        if (webSocket !== leaving) return false
        leaving = null
        return true
    }

    private fun replay(webSocket: WebSocket, id: String, method: String, headers: Map<String, String>, body: String) {
        var status = 502
        var responseHeaders = emptyMap<String, String>()
        var text: String
        try {
            val builder = Request.Builder().url(localUrl)
            headers.forEach { (name, value) -> if (name.lowercase() in REQUEST_HEADERS) builder.header(name, value) }
            when (method) {
                "DELETE" -> builder.delete()
                else -> builder.post(body.toRequestBody((headers["content-type"] ?: "application/json").toMediaTypeOrNull()))
            }
            http.newBuilder().readTimeout(LOCAL_TIMEOUT_S, TimeUnit.SECONDS).build().newCall(builder.build()).execute().use { response ->
                status = response.code
                responseHeaders = RESPONSE_HEADERS.mapNotNull { name -> response.header(name)?.let { name to it } }.toMap()
                text = response.body?.string().orEmpty()
            }
        } catch (e: Exception) {
            status = 502
            responseHeaders = mapOf("content-type" to "application/json")
            text = """{"jsonrpc":"2.0","error":{"code":-32000,"message":"CodeAssist could not reach its own MCP server."},"id":null}"""
        }
        for (frame in responseFrames(id, status, responseHeaders, text)) {
            if (!webSocket.send(frame)) return
        }
    }

    /** A request being put back together from its frames. */
    private class Incoming(private val total: Int) {
        var method: String = "POST"
        var headers: Map<String, String> = emptyMap()
        private val parts = arrayOfNulls<String>(total)
        private var received = 0

        /** True once every frame is in. */
        @Synchronized
        fun add(index: Int, data: String): Boolean {
            if (index !in 0 until total) return false
            if (parts[index] == null) received++
            parts[index] = data
            return received == total
        }

        fun body(): String = parts.joinToString("") { it.orEmpty() }
    }

    companion object {
        /** Text per frame; kept in step with the relay's own. */
        const val CHUNK_CHARS = 256_000
        private const val MAX_FRAMES = 4096
        private const val REPLACED_CODE = 4000
        private const val FIRST_RETRY_MS = 1_000L
        private const val MAX_RETRY_MS = 60_000L
        /** After the relay refused: the first wait when it did not say, and the bounds on what it may ask. */
        private const val FIRST_REFUSED_RETRY_MS = 60_000L
        private const val MIN_REFUSED_RETRY_MS = 30_000L
        private const val MAX_REFUSED_RETRY_MS = 30 * 60_000L
        /**
         * Sent when the socket opens: this app acknowledges each request as it arrives, and (`stateless`) its server
         * answers MCP 2026-07-28 requests and a request under any session id. The relay then answers `initialize`
         * and `server/discover` from what it saw before, without waking the link or the phone.
         */
        internal const val HELLO = """{"t":"hello","acks":true,"stateless":true}"""
        private const val SLOW_RETRY_MS = 60_000L
        /** How long a connection must last before a drop starts the reconnect delay over. */
        internal const val STABLE_MS = 60_000L
        /** The text keep-alive and its answer, which the relay's runtime gives without waking the link's object. */
        internal const val PING = "ping"
        internal const val PONG = "pong"
        internal const val KEEPALIVE_MS = 25_000L
        /** Silence after which the socket is taken for dead: two missed answers and a margin. */
        internal const val PONG_TIMEOUT_MS = 65_000L
        /** Under the relay's own wait, so a slow tool is answered as an error here before the relay gives up. */
        private const val LOCAL_TIMEOUT_S = 110L
        private val REQUEST_HEADERS = setOf("accept", "content-type", "mcp-session-id", "mcp-protocol-version", "last-event-id", "mcp-method", "mcp-name")
        private val RESPONSE_HEADERS = listOf("content-type", "mcp-session-id")
        /** How long the socket left behind by a move keeps answering. */
        private const val MOVE_GRACE_MS = 60_000L
        /** Set by the relay on a call another relay passed on: that relay's root (see [acceptVia]). */
        internal const val VIA_HEADER = "x-relay-via"

        /** A new link's secret: 256 random bits, as the relay requires (base64url, 43 characters). */
        fun newSecret(): String {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        internal fun ackFrame(id: String): String = buildJsonObject { put("t", "ack"); put("id", id) }.toString()

        fun publicUrl(relayBaseUrl: String, secret: String): String = relayBaseUrl.trimEnd('/') + "/c/" + secret + "/mcp"

        /** The frames that carry one answer: the status and headers ride on the first. */
        fun responseFrames(id: String, status: Int, headers: Map<String, String>, body: String): List<String> {
            val total = maxOf(1, (body.length + CHUNK_CHARS - 1) / CHUNK_CHARS)
            return (0 until total).map { i ->
                buildJsonObject {
                    put("t", "res")
                    put("id", id)
                    if (i == 0) {
                        put("status", status)
                        putJsonObject("headers") { headers.forEach { (k, v) -> put(k, v) } }
                    }
                    put("i", i)
                    put("n", total)
                    put("data", body.substring(i * CHUNK_CHARS, minOf(body.length, (i + 1) * CHUNK_CHARS)))
                }.toString()
            }
        }

        /**
         * No protocol pings: whether the relay's runtime answers those without waking the link's Durable Object is
         * not documented, while the text `ping` is (see [startKeepalive]), and that keeps idle NATs open as well.
         */
        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
        private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
    }
}
