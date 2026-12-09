package dev.ide.agent.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.Base64

/**
 * The wire rules of MCP 2026-07-28, which has no `initialize` handshake and no session: every request names its
 * protocol version in `params._meta`, and the server answers it on its own. The SDK this module uses stops at
 * 2025-11-25, so [HttpStreamableServerTransportProvider] runs such a request through a session made for it alone and
 * reshapes the answer with these helpers.
 *
 * Claude asks for this version first (`server/discover`), and falls back to the old handshake only when refused. A
 * relayed Claude call then costs one request instead of four (see `supabase/cloudflare/mcp-relay`).
 */
internal object StatelessMcp {
    const val VERSION = "2026-07-28"

    /** The versions a refused client is told about: this one, and the newest the `initialize` handshake speaks. */
    val SUPPORTED = listOf(VERSION, "2025-11-25")

    /** Versions that use the `initialize` handshake. A request naming one of these in its header is a legacy one. */
    private val LEGACY = setOf("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25")

    private const val META_VERSION = "io.modelcontextprotocol/protocolVersion"
    private const val META_CLIENT = "io.modelcontextprotocol/clientInfo"
    private const val META_SERVER = "io.modelcontextprotocol/serverInfo"

    const val UNSUPPORTED_VERSION = -32022
    const val HEADER_MISMATCH = -32020
    const val METHOD_NOT_FOUND = -32601

    /** How long a client may keep a list or the discovery answer. The tool set is fixed while the server runs. */
    private const val LIST_TTL_MS = 5 * 60_000L

    /** Results that carry caching hints, and how long each may be kept. Read results change with the project. */
    private val CACHEABLE = mapOf(
        "server/discover" to LIST_TTL_MS,
        "tools/list" to LIST_TTL_MS,
        "prompts/list" to LIST_TTL_MS,
        "resources/templates/list" to LIST_TTL_MS,
        "resources/list" to 60_000L,
        "resources/read" to 0L,
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** A request as far as routing needs it. */
    class Request(val id: JsonElement?, val method: String, val params: JsonObject?, val version: String?) {
        val meta: JsonObject? get() = params?.get("_meta") as? JsonObject
        val clientName: String? get() = ((meta?.get(META_CLIENT) as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull
        val clientVersion: String? get() = ((meta?.get(META_CLIENT) as? JsonObject)?.get("version") as? JsonPrimitive)?.contentOrNull
    }

    /**
     * The request in [body] if it is a stateless one: its `_meta` names a protocol version, or its
     * `MCP-Protocol-Version` header names one that is not a handshake version. Null for everything else, which
     * keeps the session rules. An `initialize` request is always a legacy one.
     */
    fun parse(body: String, versionHeader: String?): Request? {
        val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val method = (obj["method"] as? JsonPrimitive)?.contentOrNull ?: return null
        if (method == "initialize") return null
        val params = obj["params"] as? JsonObject
        val fromMeta = ((params?.get("_meta") as? JsonObject)?.get(META_VERSION) as? JsonPrimitive)?.contentOrNull
        val fromHeader = versionHeader?.trim()?.takeIf { it.isNotEmpty() && it !in LEGACY }
        val version = fromMeta ?: fromHeader ?: return null
        return Request(obj["id"], method, params, version)
    }

    /**
     * Why the `Mcp-Method`, `Mcp-Name` and `MCP-Protocol-Version` headers do not match the body, or null. A header
     * that is missing is let through: an older relay or app on the way may not pass it on.
     */
    fun headerMismatch(request: Request, header: (String) -> String?): String? {
        header("mcp-protocol-version")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (it != request.version) return "MCP-Protocol-Version header value '$it' does not match body value '${request.version}'"
        }
        header("mcp-method")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (it != request.method) return "Mcp-Method header value '$it' does not match body value '${request.method}'"
        }
        val nameKey = when (request.method) {
            "tools/call", "prompts/get" -> "name"
            "resources/read" -> "uri"
            else -> null
        }
        if (nameKey != null) {
            header("mcp-name")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                val name = decodeName(raw)
                val expected = (request.params?.get(nameKey) as? JsonPrimitive)?.contentOrNull
                if (name != expected) return "Mcp-Name header value '$name' does not match body value '$expected'"
            }
        }
        return null
    }

    /** An `Mcp-Name` value, which a client may send as `=?base64?<data>?=` when it is not plain ASCII. */
    private fun decodeName(raw: String): String {
        if (!raw.startsWith("=?base64?", ignoreCase = true) || !raw.endsWith("?=")) return raw
        val data = raw.substring("=?base64?".length, raw.length - 2)
        return runCatching { String(Base64.getDecoder().decode(data), Charsets.UTF_8) }.getOrDefault(raw)
    }

    /** The answer to `server/discover`, from what the server says in its `initialize` result. */
    fun discover(
        id: JsonElement?,
        initializeResult: String,
    ): String {
        val init = runCatching { json.parseToJsonElement(initializeResult) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val capabilities = init["capabilities"] as? JsonObject
        val serverInfo = init["serverInfo"] as? JsonObject
        val instructions = (init["instructions"] as? JsonPrimitive)?.contentOrNull
        val result = buildJsonObject {
            put("resultType", "complete")
            put("supportedVersions", buildJsonArray { add(JsonPrimitive(VERSION)) })
            // Only which features exist: the change notifications those flags promise need a `subscriptions/listen`
            // stream, which this request-and-answer server does not keep.
            putJsonObject("capabilities") {
                for (feature in listOf("tools", "resources", "prompts", "completions")) {
                    if (capabilities?.get(feature) is JsonObject) put(feature, JsonObject(emptyMap()))
                }
            }
            if (instructions != null) put("instructions", instructions)
            put("ttlMs", LIST_TTL_MS)
            put("cacheScope", "private")
            if (serverInfo != null) putJsonObject("_meta") { put(META_SERVER, serverInfo) }
        }
        return envelope(id, result)
    }

    /**
     * Gives the SDK's answer to [method] what this version adds: `resultType` on every result, and caching hints on
     * the results that take them. Returns the body and its HTTP status (404 for an unknown method, as required).
     */
    fun reshape(method: String, answer: String): Pair<Int, String> {
        val obj = runCatching { json.parseToJsonElement(answer) as? JsonObject }.getOrNull() ?: return 200 to answer
        val error = obj["error"] as? JsonObject
        if (error != null) {
            val code = (error["code"] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()
            return (if (code == METHOD_NOT_FOUND) 404 else 200) to answer
        }
        val result = obj["result"] as? JsonObject ?: return 200 to answer
        val reshaped = JsonObject(
            buildMap {
                putAll(result)
                if ("resultType" !in result) put("resultType", JsonPrimitive("complete"))
                CACHEABLE[method]?.let { ttl ->
                    if ("ttlMs" !in result) put("ttlMs", JsonPrimitive(ttl))
                    if ("cacheScope" !in result) put("cacheScope", JsonPrimitive("private"))
                }
            },
        )
        return 200 to JsonObject(obj + ("result" to reshaped)).toString()
    }

    /** A JSON-RPC error under the request's [id], with optional [data]. */
    fun error(id: JsonElement?, code: Int, message: String, data: JsonObject? = null): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonNull)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
                if (data != null) put("data", data)
            }
        }.toString()

    /** The refusal of a version this server does not speak, naming the ones it does. */
    fun unsupportedVersion(request: Request): String = error(
        request.id,
        UNSUPPORTED_VERSION,
        "Unsupported protocol version",
        buildJsonObject {
            put("supported", buildJsonArray { SUPPORTED.forEach { add(JsonPrimitive(it)) } })
            put("requested", request.version)
        },
    )

    private fun envelope(id: JsonElement?, result: JsonObject): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id ?: JsonNull)
        put("result", result)
    }.toString()
}
