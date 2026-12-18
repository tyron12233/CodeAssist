package dev.ide.agent.mcp

import dev.ide.agent.AllowAllGate
import dev.ide.agent.SimpleToolRegistry
import dev.ide.agent.impl.builtinTools
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport
import io.modelcontextprotocol.json.McpJsonDefaults
import io.modelcontextprotocol.spec.McpSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class McpRelayClientTest {

    @Test
    fun `a new secret is 256 bits of base64url, and no two are alike`() {
        val a = McpRelayClient.newSecret()
        assertTrue(Regex("^[A-Za-z0-9_-]{43}$").matches(a), a)
        assertFalse(a == McpRelayClient.newSecret())
        assertEquals("https://relay.example/c/$a/mcp", McpRelayClient.publicUrl("https://relay.example/", a))
    }

    @Test
    fun `an answer is split into frames that carry its status once and rejoin exactly`() {
        val body = "x".repeat(McpRelayClient.CHUNK_CHARS * 2 + 17)
        val frames = McpRelayClient.responseFrames("r1", 200, mapOf("content-type" to "application/json"), body)
            .map { Json.parseToJsonElement(it).jsonObject }
        assertEquals(3, frames.size)
        assertEquals(listOf(0, 1, 2), frames.map { it.getValue("i").jsonPrimitive.int })
        assertTrue(frames.all { it.getValue("n").jsonPrimitive.int == 3 && it.getValue("id").jsonPrimitive.content == "r1" })
        assertEquals(200, frames[0].getValue("status").jsonPrimitive.int)
        assertTrue("status" !in frames[1] && "headers" !in frames[2], "only the first frame carries the status and headers")
        assertEquals(body, frames.joinToString("") { it.getValue("data").jsonPrimitive.content })
        // An empty answer (a 202) is still one frame, or the relay would wait for it forever.
        assertEquals(1, McpRelayClient.responseFrames("r2", 202, emptyMap(), "").size)
    }

    /**
     * The whole path, against a running relay: `RELAY_TEST_URL=http://127.0.0.1:8799`, started with
     * `npx wrangler@4 dev --local --port 8799 --var RELAY_TEST_AUTH:1` in `supabase/cloudflare/mcp-relay`. The real
     * MCP SDK client plays Claude, calling the link's public URL; the answer comes from this process's server.
     */
    @Test
    fun `an MCP client reaches the hosted server through the relay`() {
        val relay = System.getenv("RELAY_TEST_URL")
        assumeTrue(!relay.isNullOrBlank(), "no relay running; set RELAY_TEST_URL")
        val fake = CodeAssistMcpServerTest.FakeWorkspace("src/Main.kt" to "fun main() { println(\"hi\") }")
        val server = CodeAssistMcpServer.startHttpServer(workspace = fake, port = 0, tools = SimpleToolRegistry(builtinTools(fake)), gate = AllowAllGate)
        val connected = CountDownLatch(1)
        val link = McpRelayClient(
            relayBaseUrl = relay!!, secret = McpRelayClient.newSecret(), localUrl = "http://127.0.0.1:${server.port}/mcp",
            token = { "test:relay-e2e" },
            onState = { if (it == McpRelayClient.State.CONNECTED) connected.countDown() },
        ).start()
        try {
            assertTrue(connected.await(15, TimeUnit.SECONDS), "the device connects; state=${link.state}")
            val client = McpClient.sync(
                HttpClientStreamableHttpTransport.builder(relay).endpoint(link.publicUrl.removePrefix(relay.trimEnd('/'))).jsonMapper(McpJsonDefaults.getMapper()).build(),
            ).build()
            try {
                assertEquals(CodeAssistMcpServer.DEFAULT_SERVER_NAME, client.initialize().serverInfo().name())
                val tools = client.listTools().tools().map { it.name() }
                assertTrue("read_file" in tools, "tools=$tools")
                val read = client.callTool(McpSchema.CallToolRequest("read_file", mapOf("path" to "src/Main.kt")))
                val text = read.content().filterIsInstance<McpSchema.TextContent>().joinToString { it.text() }
                assertTrue("println" in text, text)
            } finally {
                client.close()
            }
        } finally {
            link.close()
            server.close()
        }
    }

    /**
     * Against a relay refusing for capacity: `RELAY_REFUSE_TEST_URL=http://127.0.0.1:8798`, started with
     * `--var RELAY_TEST_AUTH:1 --var "RELAY_TEST_REFUSE:Exceeded allowed duration in Durable Objects free tier."`.
     * The client says the relay is unavailable instead of cycling through "connecting".
     */
    /**
     * The same path for a 2026-07-28 client, which has no handshake, and for the handshake the relay answers by itself
     * once it knows this app (it says `stateless` in its `hello`): a repeated `initialize` gets a session id the relay
     * made, which this app's server still answers under. Needs `RELAY_TEST_URL` as above.
     */
    @Test
    fun `a 2026-07-28 client and a relay-made session reach the hosted server through the relay`() {
        val relay = System.getenv("RELAY_TEST_URL")
        assumeTrue(!relay.isNullOrBlank(), "no relay running; set RELAY_TEST_URL")
        val fake = CodeAssistMcpServerTest.FakeWorkspace("src/Main.kt" to "fun main() { println(\"hi\") }")
        val server = CodeAssistMcpServer.startHttpServer(workspace = fake, port = 0, tools = SimpleToolRegistry(builtinTools(fake)), gate = AllowAllGate)
        val connected = CountDownLatch(1)
        val link = McpRelayClient(
            relayBaseUrl = relay!!, secret = McpRelayClient.newSecret(), localUrl = "http://127.0.0.1:${server.port}/mcp",
            token = { "test:relay-e2e" },
            onState = { if (it == McpRelayClient.State.CONNECTED) connected.countDown() },
        ).start()
        val http = java.net.http.HttpClient.newHttpClient()
        fun post(body: String, vararg headers: Pair<String, String>): java.net.http.HttpResponse<String> {
            val builder = java.net.http.HttpRequest.newBuilder(java.net.URI.create(link.publicUrl))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .timeout(java.time.Duration.ofSeconds(20))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
            headers.forEach { (k, v) -> builder.header(k, v) }
            return http.send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofString())
        }
        val meta = """{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}"""
        val modern = arrayOf("MCP-Protocol-Version" to "2026-07-28")
        try {
            assertTrue(connected.await(15, TimeUnit.SECONDS), "the device connects; state=${link.state}")
            Thread.sleep(300) // the hello reaches the relay's object
            repeat(2) { i ->
                val discover = post("""{"jsonrpc":"2.0","id":"d$i","method":"server/discover","params":{"_meta":$meta}}""", *modern, "Mcp-Method" to "server/discover")
                assertEquals(200, discover.statusCode(), discover.body())
                assertTrue("\"d$i\"" in discover.body() && "\"2026-07-28\"" in discover.body(), discover.body())
            }
            val call = post(
                """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"_meta":$meta,"name":"read_file","arguments":{"path":"src/Main.kt"}}}""",
                *modern, "Mcp-Method" to "tools/call", "Mcp-Name" to "read_file",
            )
            assertEquals(200, call.statusCode(), call.body())
            assertTrue("println" in call.body() && "\"resultType\":\"complete\"" in call.body(), call.body())

            val init = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"c","version":"1"}}}"""
            val first = post(init).headers().firstValue("mcp-session-id").orElseThrow()
            val again = post(init)
            assertEquals(200, again.statusCode(), again.body())
            val minted = again.headers().firstValue("mcp-session-id").orElseThrow()
            assertTrue(minted != first, "the relay answered the repeated initialize with a session of its own")
            val legacyCall = post(
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"read_file","arguments":{"path":"src/Main.kt"}}}""",
                "Mcp-Session-Id" to minted, "MCP-Protocol-Version" to "2025-11-25",
            )
            assertEquals(200, legacyCall.statusCode(), legacyCall.body())
            assertTrue("println" in legacyCall.body(), legacyCall.body())
        } finally {
            link.close()
            server.close()
        }
    }

    @Test
    fun `a relay out of capacity is reported as unavailable`() {
        val relay = System.getenv("RELAY_REFUSE_TEST_URL")
        assumeTrue(!relay.isNullOrBlank(), "no refusing relay running; set RELAY_REFUSE_TEST_URL")
        val unavailable = CountDownLatch(1)
        val states = java.util.Collections.synchronizedList(mutableListOf<McpRelayClient.State>())
        val link = McpRelayClient(
            relayBaseUrl = relay!!, secret = McpRelayClient.newSecret(), localUrl = "http://127.0.0.1:1/mcp",
            token = { "test:relay-refused" },
            onState = { states += it; if (it == McpRelayClient.State.UNAVAILABLE) unavailable.countDown() },
        ).start()
        try {
            assertTrue(unavailable.await(15, TimeUnit.SECONDS), "states=$states")
            Thread.sleep(1500)
            assertEquals(McpRelayClient.State.UNAVAILABLE, link.state, "it waits minutes before trying again; states=$states")
        } finally {
            link.close()
        }
    }

    @Test
    fun `a relay published by the backend is followed on the next attempt`() {
        val relay = System.getenv("RELAY_TEST_URL")
        assumeTrue(!relay.isNullOrBlank(), "no relay running; set RELAY_TEST_URL")
        val fake = CodeAssistMcpServerTest.FakeWorkspace("src/Main.kt" to "fun main() {}")
        val server = CodeAssistMcpServer.startHttpServer(workspace = fake, port = 0, tools = SimpleToolRegistry(builtinTools(fake)), gate = AllowAllGate)
        val connected = CountDownLatch(1)
        val link = McpRelayClient(
            // Nothing listens here; the resolver points at the real relay.
            relayBaseUrl = "http://127.0.0.1:1", secret = McpRelayClient.newSecret(), localUrl = "http://127.0.0.1:${server.port}/mcp",
            token = { "test:relay-moved" },
            onState = { if (it == McpRelayClient.State.CONNECTED) connected.countDown() },
            resolveBaseUrl = { relay },
        ).start()
        try {
            assertTrue(connected.await(15, TimeUnit.SECONDS), "state=${link.state}")
            assertTrue(link.publicUrl.startsWith(relay!!.trimEnd('/') + "/c/"), link.publicUrl)
        } finally {
            link.close()
            server.close()
        }
    }

    /**
     * Two relays that pass calls to each other, as in `test/peer.e2e.mjs` of the relay (A on 8791, B on 8792):
     * `RELAY_PEER_A=http://127.0.0.1:8791 RELAY_PEER_B=http://127.0.0.1:8792`. The app is on B and Claude saved A's
     * address: the first call crosses over, tells the app so, and the app moves to A once it has answered.
     */
    @Test
    fun `an app moves to the relay in the address Claude saved`() {
        val a = System.getenv("RELAY_PEER_A")?.trimEnd('/')
        val b = System.getenv("RELAY_PEER_B")?.trimEnd('/')
        assumeTrue(!a.isNullOrBlank() && !b.isNullOrBlank(), "no peer relays running; set RELAY_PEER_A and RELAY_PEER_B")
        val fake = CodeAssistMcpServerTest.FakeWorkspace("src/Main.kt" to "fun main() {}")
        val server = CodeAssistMcpServer.startHttpServer(workspace = fake, port = 0, tools = SimpleToolRegistry(builtinTools(fake)), gate = AllowAllGate)
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val offered = java.util.Collections.synchronizedList(mutableListOf<String>())
        val secret = McpRelayClient.newSecret()
        val link = McpRelayClient(
            relayBaseUrl = "$b/v2", secret = secret, localUrl = "http://127.0.0.1:${server.port}/mcp",
            token = { "test:relay-via" },
            onState = { if (it == McpRelayClient.State.CONNECTED) opens.incrementAndGet() },
            acceptVia = { offered += it; true },
        ).start()
        fun listThrough(root: String): List<String> {
            val client = McpClient.sync(
                HttpClientStreamableHttpTransport.builder(root).endpoint("/v2/c/$secret/mcp").jsonMapper(McpJsonDefaults.getMapper()).build(),
            ).build()
            try {
                client.initialize()
                return client.listTools().tools().map { it.name() }
            } finally {
                client.close()
            }
        }
        try {
            val deadline = { ms: Long -> System.currentTimeMillis() + ms }
            var until = deadline(15_000)
            while (opens.get() < 1 && System.currentTimeMillis() < until) Thread.sleep(50)
            assertEquals(1, opens.get(), "connects to B; state=${link.state}")
            assertTrue("read_file" in listThrough(a!!), "Claude's call on A is answered by the app on B")
            assertEquals(listOf("$a/v2"), offered.distinct(), "told it came through A")
            // The move itself reports the state again (the public URL changed), then the new socket opens.
            until = deadline(15_000)
            while (opens.get() < 3 && System.currentTimeMillis() < until) Thread.sleep(50)
            assertEquals(3, opens.get(), "reconnected after the move; state=${link.state}")
            assertEquals(McpRelayClient.State.CONNECTED, link.state)
            assertEquals(McpRelayClient.publicUrl("$a/v2", secret), link.publicUrl, "the link shows A, as Claude has it")
            val before = offered.size
            assertTrue("read_file" in listThrough(a), "A answers from its own app now")
            assertEquals(before, offered.size, "and no call crosses over any more")
        } finally {
            link.close()
            server.close()
        }
    }

    /**
     * The same two relays, where A has the link under another account already: A will not take the app, so it
     * stays on B, still answering, and is told the move failed.
     */
    @Test
    fun `an app the other relay will not take stays where it is`() {
        val a = System.getenv("RELAY_PEER_A")?.trimEnd('/')
        val b = System.getenv("RELAY_PEER_B")?.trimEnd('/')
        assumeTrue(!a.isNullOrBlank() && !b.isNullOrBlank(), "no peer relays running; set RELAY_PEER_A and RELAY_PEER_B")
        val secret = McpRelayClient.newSecret()
        // Someone else's app on A first, which makes the link theirs there.
        val claimed = CountDownLatch(1)
        val http = okhttp3.OkHttpClient()
        val other = http.newWebSocket(
            okhttp3.Request.Builder().url("${a!!.replaceFirst("http", "ws")}/v2/device?link=$secret").header("Authorization", "Bearer test:someone-else").build(),
            object : okhttp3.WebSocketListener() {
                override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) { claimed.countDown() }
            },
        )
        assertTrue(claimed.await(10, TimeUnit.SECONDS), "the other account's app connects to A")
        other.close(1000, null)
        Thread.sleep(500)

        val fake = CodeAssistMcpServerTest.FakeWorkspace("src/Main.kt" to "fun main() {}")
        val server = CodeAssistMcpServer.startHttpServer(workspace = fake, port = 0, tools = SimpleToolRegistry(builtinTools(fake)), gate = AllowAllGate)
        val failed = java.util.Collections.synchronizedList(mutableListOf<String>())
        val asked = java.util.concurrent.atomic.AtomicBoolean()
        val link = McpRelayClient(
            relayBaseUrl = "$b/v2", secret = secret, localUrl = "http://127.0.0.1:${server.port}/mcp",
            token = { "test:relay-via-refused" },
            // Once, as the app's own rule does (it waits half an hour before another move).
            acceptVia = { asked.compareAndSet(false, true) },
            moveFailed = { failed += it },
        ).start()
        fun listThrough(root: String): List<String> {
            val client = McpClient.sync(
                HttpClientStreamableHttpTransport.builder(root).endpoint("/v2/c/$secret/mcp").jsonMapper(McpJsonDefaults.getMapper()).build(),
            ).build()
            try {
                client.initialize()
                return client.listTools().tools().map { it.name() }
            } finally {
                client.close()
            }
        }
        try {
            var until = System.currentTimeMillis() + 15_000
            while (link.state != McpRelayClient.State.CONNECTED && System.currentTimeMillis() < until) Thread.sleep(50)
            assertEquals(McpRelayClient.State.CONNECTED, link.state, "connects to B")
            assertTrue("read_file" in listThrough(a), "Claude's call on A is answered by the app on B")
            until = System.currentTimeMillis() + 15_000
            while (failed.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(50)
            assertEquals(listOf("$b/v2"), failed, "told the move failed, and where it stays")
            assertEquals(McpRelayClient.State.CONNECTED, link.state)
            assertEquals(McpRelayClient.publicUrl("$b/v2", secret), link.publicUrl)
            assertTrue("read_file" in listThrough(b!!), "B still reaches the app")
            Thread.sleep(65_000)
            assertTrue("read_file" in listThrough(b), "and still does after a moved socket would have gone")
        } finally {
            link.close()
            server.close()
        }
    }

    /**
     * A socket that opens and is closed again soon after keeps backing off, instead of the delay starting over at
     * one second on every open. Against the relay's old path past its cutoff, which keeps a 3.51+ app briefly and
     * then closes it: `RELAY_LEGACY_TEST_URL=http://127.0.0.1:8797`, started with `--var RELAY_TEST_AUTH:1
     * --var LEGACY_DEVICE_CUTOFF:2000-01-01T00:00:00Z --var RELAY_TEST_LEGACY_HELLO_MS:1000
     * --var RELAY_TEST_LEGACY_HOLD_MS:200`.
     */
    @Test
    fun `a connection that keeps dropping right after it opens backs off`() {
        val relay = System.getenv("RELAY_LEGACY_TEST_URL")
        assumeTrue(!relay.isNullOrBlank(), "no relay with the old path cut off running; set RELAY_LEGACY_TEST_URL")
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val link = McpRelayClient(
            relayBaseUrl = relay!!, secret = McpRelayClient.newSecret(), localUrl = "http://127.0.0.1:1/mcp",
            token = { "test:relay-flapping" },
            onState = { if (it == McpRelayClient.State.CONNECTED) opens.incrementAndGet() },
        ).start()
        try {
            Thread.sleep(12_000)
            // Redialing a second after each drop would open about a dozen times; doubling waits (1, 2, 4, 8 s,
            // halved at random) allow at most six.
            assertTrue(opens.get() in 2..6, "opened ${opens.get()} times in 12 s")
        } finally {
            link.close()
        }
    }
}
