package dev.ide.agent.mcp

import dev.ide.agent.AllowAllGate
import dev.ide.agent.SimpleToolRegistry
import dev.ide.agent.impl.builtinTools
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport
import io.modelcontextprotocol.json.McpJsonDefaults
import io.modelcontextprotocol.spec.McpSchema
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end Streamable HTTP tests: the real SDK HTTP client (with its 405-on-GET fallback to
 * request-response mode) talks to [HttpStreamableServerTransportProvider] over an in-process socket, so
 * the whole wire path a remote opencode client will exercise is covered offline.
 */
class HttpMcpServerTest {

    @Test
    fun `streamable HTTP handshake and tool calls work end to end`() {
        val fake = CodeAssistMcpServerTest.FakeWorkspace("src/Main.kt" to "fun main() { println(\"hi\") }")
        val server = CodeAssistMcpServer.startHttpServer(
            workspace = fake,
            port = 0,
            tools = SimpleToolRegistry(builtinTools(fake)),
            gate = AllowAllGate,
        )
        val client = McpClient.sync(
            HttpClientStreamableHttpTransport
                .builder("http://127.0.0.1:${server.port}")
                .jsonMapper(McpJsonDefaults.getMapper())
                .build(),
        ).build()

        try {
            val init = client.initialize()
            assertEquals(CodeAssistMcpServer.DEFAULT_SERVER_NAME, init.serverInfo().name())

            val toolNames = client.listTools().tools().map { it.name() }.toSet()
            assertTrue("read_file" in toolNames)
            assertTrue("edit_file" in toolNames)

            val result = client.callTool(
                McpSchema.CallToolRequest.builder("read_file")
                    .arguments(mapOf("path" to "src/Main.kt"))
                    .build(),
            )
            assertFalse(result.isError())
            val text = result.content().joinToString("\n") { (it as McpSchema.TextContent).text() }
            assertTrue("fun main" in text)

            val edited = client.callTool(
                McpSchema.CallToolRequest.builder("edit_file")
                    .arguments(mapOf("path" to "src/Main.kt", "old_string" to "hi", "new_string" to "hey"))
                    .build(),
            )
            assertFalse(edited.isError())
            assertEquals("fun main() { println(\"hey\") }", fake.readNow("src/Main.kt"))
        } finally {
            client.closeGracefully()
            server.close()
        }
    }

    @Test
    fun `second client gets its own session`() {
        val fake = CodeAssistMcpServerTest.FakeWorkspace("a.txt" to "a")
        val server = CodeAssistMcpServer.startHttpServer(fake, port = 0)

        val first = newClient(server.port)
        val second = newClient(server.port)
        try {
            first.initialize()
            second.initialize()
            assertTrue(first.listTools().tools().isNotEmpty())
            assertTrue(second.listTools().tools().isNotEmpty())
        } finally {
            first.closeGracefully()
            second.closeGracefully()
            server.close()
        }
    }

    @Test
    fun `raw HTTP wire format matches the streamable transport contract`() {
        val fake = CodeAssistMcpServerTest.FakeWorkspace()
        val server = CodeAssistMcpServer.startHttpServer(fake, port = 0)
        val base = "http://127.0.0.1:${server.port}/mcp"
        val http = java.net.http.HttpClient.newHttpClient()
        try {
            val get = http.send(
                java.net.http.HttpRequest.newBuilder(java.net.URI.create(base))
                    .header("Accept", "text/event-stream")
                    .GET()
                    .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(405, get.statusCode(), "GET stream must be refused so clients fall back to request-response mode")

            val initBody =
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"smoke","version":"0"}}}"""
            val init = http.send(post(base, initBody, null), java.net.http.HttpResponse.BodyHandlers.ofString())
            assertEquals(200, init.statusCode())
            val sessionId = init.headers().firstValue("mcp-session-id").orElseThrow()
            assertTrue(init.body().contains("\"serverInfo\""))
            assertTrue(init.body().contains("\"codeassist\""))

            val toolsBody = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
            val tools = http.send(post(base, toolsBody, sessionId), java.net.http.HttpResponse.BodyHandlers.ofString())
            assertEquals(200, tools.statusCode())
            assertTrue(tools.body().contains("\"read_file\""))

            val missing = http.send(post(base, toolsBody, null), java.net.http.HttpResponse.BodyHandlers.ofString())
            assertEquals(404, missing.statusCode(), "a request without a session id must be rejected, body: ${missing.body()}")
        } finally {
            server.close()
        }
    }

    @Test
    fun `a session works without the initialized notification and under an id the server never gave`() {
        val fake = CodeAssistMcpServerTest.FakeWorkspace("a.txt" to "alpha")
        val server = CodeAssistMcpServer.startHttpServer(fake, port = 0)
        val base = "http://127.0.0.1:${server.port}/mcp"
        val http = java.net.http.HttpClient.newHttpClient()
        try {
            // The relay answers `notifications/initialized` itself, so the app never sees it.
            val session = initialize(http, base)
            val call = http.send(post(base, readCall(2, "a.txt"), session), java.net.http.HttpResponse.BodyHandlers.ofString())
            assertEquals(200, call.statusCode(), call.body())
            assertTrue("alpha" in call.body(), call.body())

            // And it may answer `initialize` too, with a session id of its own.
            val foreign = http.send(post(base, readCall(3, "a.txt"), "relay-made-id"), java.net.http.HttpResponse.BodyHandlers.ofString())
            assertEquals(200, foreign.statusCode(), foreign.body())
            assertTrue("alpha" in foreign.body(), foreign.body())
            val note = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
            assertEquals(202, http.send(post(base, note, "relay-made-id"), java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode())
        } finally {
            server.close()
        }
    }

    @Test
    fun `a 2026-07-28 client is answered without a handshake`() {
        val fake = CodeAssistMcpServerTest.FakeWorkspace("a.txt" to "alpha")
        val server = CodeAssistMcpServer.startHttpServer(fake, port = 0)
        val base = "http://127.0.0.1:${server.port}/mcp"
        val http = java.net.http.HttpClient.newHttpClient()
        try {
            val discover = http.send(
                modern(base, """{"jsonrpc":"2.0","id":"d1","method":"server/discover","params":{"_meta":$META}}""", "server/discover"),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, discover.statusCode(), discover.body())
            assertFalse(discover.headers().firstValue("mcp-session-id").isPresent, "no session in this version")
            val found = Json.parseToJsonElement(discover.body()).jsonObject
            assertEquals("d1", found["id"]!!.jsonPrimitive.content)
            val result = found["result"]!!.jsonObject
            assertEquals("complete", result["resultType"]!!.jsonPrimitive.content)
            assertEquals(listOf("2026-07-28"), result["supportedVersions"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(JsonObject(emptyMap()), result["capabilities"]!!.jsonObject["tools"])
            assertEquals("private", result["cacheScope"]!!.jsonPrimitive.content)
            assertTrue(result["ttlMs"]!!.jsonPrimitive.long > 0)
            assertEquals(
                CodeAssistMcpServer.DEFAULT_SERVER_NAME,
                result["_meta"]!!.jsonObject["io.modelcontextprotocol/serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content,
            )

            val list = http.send(
                modern(base, """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{"_meta":$META}}""", "tools/list"),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, list.statusCode(), list.body())
            val listed = Json.parseToJsonElement(list.body()).jsonObject["result"]!!.jsonObject
            assertEquals("complete", listed["resultType"]!!.jsonPrimitive.content)
            assertTrue(listed["tools"]!!.jsonArray.any { it.jsonObject["name"]!!.jsonPrimitive.content == "read_file" })
            assertTrue("ttlMs" in listed && "cacheScope" in listed, list.body())

            val call = http.send(
                modern(
                    base,
                    """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"_meta":$META,"name":"read_file","arguments":{"path":"a.txt"}}}""",
                    "tools/call",
                    name = "read_file",
                ),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, call.statusCode(), call.body())
            val called = Json.parseToJsonElement(call.body()).jsonObject["result"]!!.jsonObject
            assertEquals("complete", called["resultType"]!!.jsonPrimitive.content)
            assertTrue("alpha" in call.body())
            assertFalse("ttlMs" in called, "a call result is not cacheable")
        } finally {
            server.close()
        }
    }

    @Test
    fun `a 2026-07-28 request is refused with the codes the spec gives`() {
        val fake = CodeAssistMcpServerTest.FakeWorkspace("a.txt" to "alpha")
        val server = CodeAssistMcpServer.startHttpServer(fake, port = 0)
        val base = "http://127.0.0.1:${server.port}/mcp"
        val http = java.net.http.HttpClient.newHttpClient()
        fun code(body: String) = Json.parseToJsonElement(body).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.int
        try {
            val future = http.send(
                modern(base, """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2099-01-01"}}}""", "tools/list", version = "2099-01-01"),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(400, future.statusCode())
            assertEquals(-32022, code(future.body()))
            assertTrue("2026-07-28" in future.body() && "2025-11-25" in future.body(), future.body())

            val mismatch = http.send(
                modern(base, """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"_meta":$META,"name":"read_file","arguments":{"path":"a.txt"}}}""", "tools/call", name = "edit_file"),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(400, mismatch.statusCode())
            assertEquals(-32020, code(mismatch.body()))

            val encoded = "=?base64?" + java.util.Base64.getEncoder().encodeToString("read_file".toByteArray()) + "?="
            val decoded = http.send(
                modern(base, """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"_meta":$META,"name":"read_file","arguments":{"path":"a.txt"}}}""", "tools/call", name = encoded),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, decoded.statusCode(), decoded.body())

            val unknown = http.send(
                modern(base, """{"jsonrpc":"2.0","id":4,"method":"no/such","params":{"_meta":$META}}""", "no/such"),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(404, unknown.statusCode())
            assertEquals(-32601, code(unknown.body()))

            val listen = http.send(
                modern(base, """{"jsonrpc":"2.0","id":5,"method":"subscriptions/listen","params":{"_meta":$META,"notifications":{"toolsListChanged":true}}}""", "subscriptions/listen"),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(404, listen.statusCode())
        } finally {
            server.close()
        }
    }

    @Test
    fun `a body with non-ASCII text is framed by bytes, not chars`() {
        val fake = CodeAssistMcpServerTest.FakeWorkspace("a.kt" to "val greeting = \"hi\"")
        val server = CodeAssistMcpServer.startHttpServer(fake, port = 0)
        val http = java.net.http.HttpClient.newHttpClient()
        try {
            val base = "http://127.0.0.1:${server.port}/mcp"
            val session = initialize(http, base)
            // Content-Length counts bytes, and this payload runs well ahead of its char count, so a
            // char-counted read would still be waiting for the difference when the client gave up.
            val call =
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"edit_file","arguments":{"path":"a.kt","old_string":"hi","new_string":"héllo 🎉 こんにちは"}}}"""
            val response = http.send(post(base, call, session), java.net.http.HttpResponse.BodyHandlers.ofString())

            assertEquals(200, response.statusCode())
            assertEquals("val greeting = \"héllo 🎉 こんにちは\"", fake.readNow("a.kt"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `a foreign Origin is refused so a rebound hostname cannot drive the server`() {
        val server = CodeAssistMcpServer.startHttpServer(CodeAssistMcpServerTest.FakeWorkspace(), port = 0)
        val http = java.net.http.HttpClient.newHttpClient()
        try {
            val base = "http://127.0.0.1:${server.port}/mcp"
            val foreign = http.send(
                post(base, INIT_BODY, null, origin = "http://evil.example"),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(403, foreign.statusCode(), "a page on another origin must not reach the tools")

            val local = http.send(
                post(base, INIT_BODY, null, origin = "http://127.0.0.1:5173"),
                java.net.http.HttpResponse.BodyHandlers.ofString(),
            )
            assertEquals(200, local.statusCode(), "a loopback origin is the local client and stays allowed")
        } finally {
            server.close()
        }
    }

    @Test
    fun `an oversized Content-Length is refused instead of allocated`() {
        val server = CodeAssistMcpServer.startHttpServer(CodeAssistMcpServerTest.FakeWorkspace(), port = 0)
        try {
            java.net.Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 20_000
                socket.getOutputStream().write(
                    "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2000000000\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                socket.getOutputStream().flush()
                val status = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1).readLine()
                assertTrue(status.orEmpty().startsWith("HTTP/1.1 413"), "expected 413, got: $status")
            }
        } finally {
            server.close()
        }
    }

    private fun post(
        url: String,
        body: String,
        sessionId: String?,
        origin: String? = null,
    ): java.net.http.HttpRequest {
        val builder = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            // A deadline, so a framing regression fails the test instead of hanging CI on a read that
            // will never be satisfied.
            .timeout(java.time.Duration.ofSeconds(20))
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
        if (sessionId != null) builder.header("Mcp-Session-Id", sessionId)
        if (origin != null) builder.header("Origin", origin)
        return builder.build()
    }

    /** A 2026-07-28 request: no session, the version and method in headers as well as the body. */
    private fun modern(
        url: String,
        body: String,
        method: String,
        name: String? = null,
        version: String = "2026-07-28",
    ): java.net.http.HttpRequest {
        val builder = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", version)
            .header("Mcp-Method", method)
            .timeout(java.time.Duration.ofSeconds(20))
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
        if (name != null) builder.header("Mcp-Name", name)
        return builder.build()
    }

    private fun readCall(id: Int, path: String) =
        """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"read_file","arguments":{"path":"$path"}}}"""

    /** Runs the initialize handshake over raw HTTP and returns the session id the server handed out. */
    private fun initialize(http: java.net.http.HttpClient, base: String): String {
        val response = http.send(post(base, INIT_BODY, null), java.net.http.HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode())
        return response.headers().firstValue("mcp-session-id").orElseThrow()
    }

    private companion object {
        const val META =
            """{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{},"io.modelcontextprotocol/clientInfo":{"name":"test","version":"1"}}"""
        const val INIT_BODY =
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"smoke","version":"0"}}}"""
    }

    private fun newClient(port: Int) = McpClient.sync(
        HttpClientStreamableHttpTransport
            .builder("http://127.0.0.1:$port")
            .jsonMapper(McpJsonDefaults.getMapper())
            .build(),
    ).build()
}
