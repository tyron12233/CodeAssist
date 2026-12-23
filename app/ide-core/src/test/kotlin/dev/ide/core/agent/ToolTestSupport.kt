package dev.ide.core.agent

import dev.ide.agent.AgentTool
import dev.ide.agent.ToolArgs
import dev.ide.agent.ToolExecutionResult
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/** Tool arguments from a map, for calling a tool as the agent would. */
internal class MapArgs(private val values: Map<String, Any?>) : ToolArgs {
    override fun string(key: String) = optString(key) ?: throw IllegalArgumentException("missing $key")
    override fun optString(key: String) = values[key]?.toString()
    override fun int(key: String) = optInt(key) ?: throw IllegalArgumentException("missing $key")
    override fun optInt(key: String) = (values[key] as? Number)?.toInt()
    override fun boolean(key: String) = optBoolean(key) ?: throw IllegalArgumentException("missing $key")
    override fun optBoolean(key: String) = values[key] as? Boolean
    override fun stringList(key: String) = (values[key] as? List<*>).orEmpty().map { it.toString() }
    override fun raw() = values.toString()
}

internal suspend fun List<AgentTool>.call(name: String, vararg args: Pair<String, Any?>): ToolExecutionResult =
    single { it.spec.name == name }.execute(MapArgs(args.toMap()))

/** A local HTTP server answering with what [respond] makes of the method, path with query, and body. */
internal class LocalServer(private val respond: (method: String, path: String, body: String) -> Pair<Int, String>) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val url get() = "http://127.0.0.1:${server.address.port}"
    val requests: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())

    init {
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            requests += "${exchange.requestMethod} ${exchange.requestURI}"
            val (code, text) = respond(exchange.requestMethod, exchange.requestURI.toString(), body)
            val bytes = text.toByteArray()
            if (text.startsWith("data:")) exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(code, bytes.size.toLong().takeIf { it > 0 } ?: -1)
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    override fun close() = server.stop(0)
}
