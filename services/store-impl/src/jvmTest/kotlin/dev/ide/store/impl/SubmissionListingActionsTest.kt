package dev.ide.store.impl

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.ide.store.StoreResult
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A publisher hiding, showing again or deleting their own listing.
 *
 * Pinned here: what each call sends (the RPC and the edge function both refuse anything else), that a refusal
 * reaches the screen as the sentence the backend wrote, and that a listing's owner-hidden marker is read.
 */
class SubmissionListingActionsTest {

    private lateinit var server: HttpServer
    private lateinit var base: String
    private val calls = CopyOnWriteArrayList<Pair<String, String>>()

    /** What `store_set_item_hidden` answers; replaced by the refusal test. */
    @Volatile private var hiddenAnswer = """{"ok":true,"status":"unpublished"}"""

    /** What `store-delete-item` answers. */
    @Volatile private var deleteAnswer: Pair<Int, String> = 200 to """{"deleted":true,"files":6}"""

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/auth/v1/user") { ex ->
            respond(ex, 200, """{"id":"u-1","email":"someone@example.com"}""")
        }
        server.createContext("/rest/v1/rpc/store_set_item_hidden") { ex -> respond(ex, 200, hiddenAnswer) }
        server.createContext("/functions/v1/store-delete-item") { ex ->
            respond(ex, deleteAnswer.first, deleteAnswer.second)
        }
        server.createContext("/rest/v1/store_items") { ex ->
            respond(
                ex, 200,
                """[{"slug":"mine-1","title":"Mine","status":"unpublished","owner_hidden_at":"2026-12-02T10:00:00Z",""" +
                    """"store_item_versions":{"version":"1.0.0"}},""" +
                    """{"slug":"mine-2","title":"Taken","status":"unpublished","owner_hidden_at":null,""" +
                    """"store_item_versions":{"version":"2.0.0"}}]""",
            )
        }
        server.createContext("/rest/v1/store_item_versions") { ex -> respond(ex, 200, "[]") }
        server.start()
        base = "http://${server.address.hostString}:${server.address.port}"
    }

    @AfterTest
    fun stop() = server.stop(0)

    @Test
    fun hidingCallsTheRpcWithTheSlugAndTheFlag() {
        val result = service().setItemHidden("mine-1", hidden = true)
        assertTrue(result is StoreResult.Ok, "got $result")
        assertEquals(
            "/rest/v1/rpc/store_set_item_hidden" to """{"p_slug":"mine-1","p_hidden":true}""",
            calls.single { it.first.contains("store_set_item_hidden") },
        )
    }

    /** "A moderator took this down" names why Show again did nothing, so it is shown as written. */
    @Test
    fun aRefusalCarriesTheBackendSentence() {
        hiddenAnswer = """{"ok":false,"message":"This project was taken down by a moderator, so it cannot be put back from here."}"""
        val result = service().setItemHidden("mine-2", hidden = false)
        assertEquals(
            "This project was taken down by a moderator, so it cannot be put back from here.",
            (result as? StoreResult.Failed)?.message,
        )
    }

    @Test
    fun deletingPostsTheSlugToTheEdgeFunction() {
        val result = service().deleteItem("mine-1")
        assertTrue(result is StoreResult.Ok, "got $result")
        assertEquals(
            "/functions/v1/store-delete-item" to """{"slug":"mine-1"}""",
            calls.single { it.first.contains("store-delete-item") },
        )
    }

    @Test
    fun aRefusedDeleteCarriesTheFunctionSentence() {
        deleteAnswer = 404 to """{"message":"No project of yours matches that."}"""
        val result = service().deleteItem("someone-elses")
        assertEquals("No project of yours matches that.", (result as? StoreResult.Failed)?.message)
    }

    /** Only the owner's own hide carries the marker; a moderator's delist is unpublished without it. */
    @Test
    fun myItemsReadsWhoHidTheListing() {
        val items = (service().myItems() as StoreResult.Ok).value.associateBy { it.slug }
        assertTrue(items.getValue("mine-1").hiddenByOwner)
        assertFalse(items.getValue("mine-2").hiddenByOwner)
    }

    private fun service(): SupabaseSubmissionService {
        val accounts = SupabaseAccountService(url = base, apiKey = KEY, redirectUrl = "codeassist://auth-callback")
        val adopted = accounts.complete(
            "codeassist://auth-callback#access_token=${jwt()}&refresh_token=refresh-1&expires_in=3600",
        )
        assertTrue(adopted is StoreResult.Ok, "the fixture must start signed in, got $adopted")
        return SupabaseSubmissionService(base, KEY, accounts)
    }

    /** A token good for an hour. Unsigned: nothing here verifies one. */
    private fun jwt(): String {
        val exp = System.currentTimeMillis() / 1000 + 3600
        return "${b64("""{"alg":"HS256","typ":"JWT"}""")}.${b64("""{"sub":"u-1","exp":$exp}""")}.signature"
    }

    private fun b64(json: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))

    private fun respond(ex: HttpExchange, code: Int, body: String) {
        val sent = ex.requestBody.use { it.readBytes() }.toString(Charsets.UTF_8)
        calls += ex.requestURI.path to sent
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private companion object {
        const val KEY = "sb_publishable_test"
    }
}
