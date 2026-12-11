// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.store.impl

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.ide.platform.JsonReader
import dev.ide.store.StoreProvider
import dev.ide.store.StoreResult
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Several accounts saved on one device, against a fake GoTrue that rotates refresh tokens the way Supabase does:
 * every exchange spends the token it was given, and a spent token is refused as "Already Used".
 *
 * That rotation is what makes saved accounts easy to get wrong. A slot that is not rewritten on every refresh
 * holds a dead token, and switching back to that account then forgets it.
 */
class SupabaseSavedAccountsTest {

    private lateinit var server: HttpServer
    private lateinit var base: String

    /** Live refresh tokens and whose they are. A spent one moves to [spent]. */
    private val refreshOwner = ConcurrentHashMap<String, String>()
    private val spent = ConcurrentHashMap.newKeySet<String>()
    private val accessOwner = ConcurrentHashMap<String, String>()
    private val issued = AtomicInteger()

    /** Every refresh token presented again after it was spent. Must stay empty. */
    private val reused = CopyOnWriteArrayList<String>()
    private val logouts = CopyOnWriteArrayList<String>()

    /** Set to make the token endpoint answer as if the auth server were down. */
    @Volatile private var down = false

    @BeforeTest
    fun start() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/auth/v1/token") { ex ->
            val body = ex.requestBody.use { it.readBytes().toString(Charsets.UTF_8) }
            if (down) return@createContext respond(ex, 503, """{"message":"unavailable"}""")
            val refresh = JsonReader.str(JsonReader.parseOrNull(body), "refresh_token").orEmpty()
            if (refresh in spent) {
                reused += refresh
                return@createContext respond(ex, 400, """{"error":"invalid_grant","error_description":"Invalid Refresh Token: Already Used"}""")
            }
            val owner = refreshOwner.remove(refresh)
                ?: return@createContext respond(ex, 400, """{"error":"invalid_grant","error_description":"Invalid Refresh Token: Refresh Token Not Found"}""")
            spent += refresh
            val (access, next) = issue(owner)
            respond(
                ex,
                200,
                """{"access_token":"$access","refresh_token":"$next","expires_in":3600,"user":${user(owner)}}""",
            )
        }
        server.createContext("/auth/v1/user") { ex ->
            val owner = accessOwner[bearerOf(ex)]
            if (owner == null) respond(ex, 401, """{"message":"invalid JWT"}""") else respond(ex, 200, user(owner))
        }
        server.createContext("/auth/v1/logout") { ex ->
            logouts += "${ex.requestURI.rawQuery.orEmpty()}|${accessOwner[bearerOf(ex)]}"
            respond(ex, 204, "")
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @AfterTest
    fun stop() = server.stop(0)

    @Test
    fun signingInWhileSignedInAddsTheAccountAndKeepsTheFirst() {
        val store = StoreTokenStore.inMemory()
        val accounts = service(store)
        signIn(accounts, "alice")
        signIn(accounts, "bob")

        assertEquals(listOf("alice", "bob"), accounts.savedAccounts().map { it.userId })
        assertEquals("bob", accounts.current()?.userId, "the account just added is the one in use")
        val vault = StoreAccountVault(store)
        assertEquals("alice", refreshOwner[vault.tokenOf("alice")], "alice's saved token is still one the server accepts")
    }

    /** The whole point: back and forth, with tokens rotating in between, and no token ever presented twice. */
    @Test
    fun switchingBackAndForthNeverReusesASpentToken() {
        val accounts = service()
        signIn(accounts, "alice")
        signIn(accounts, "bob")

        assertOk(accounts.switchTo("alice"))
        accounts.reauthorize(accounts.bearer()) // alice's session renews while she is in use
        assertOk(accounts.switchTo("bob"))
        accounts.reauthorize(accounts.bearer())
        assertOk(accounts.switchTo("alice"))
        assertOk(accounts.switchTo("bob"))

        assertEquals("bob", accounts.current()?.userId)
        assertEquals(emptyList(), reused, "a saved slot held a spent token")
        assertEquals(listOf("alice", "bob"), accounts.savedAccounts().map { it.userId })
    }

    @Test
    fun aRefreshWhileInUseRewritesThatAccountsSlot() {
        val store = StoreTokenStore.inMemory()
        val accounts = service(store)
        signIn(accounts, "alice")
        val before = StoreAccountVault(store).tokenOf("alice")

        accounts.reauthorize(accounts.bearer())

        val after = StoreAccountVault(store).tokenOf("alice")
        assertTrue(before != after && after != null, "the slot must hold the token the refresh issued")
        assertEquals("alice", refreshOwner[after])
    }

    @Test
    fun signingInAsAnAccountAlreadySavedKeepsOneEntry() {
        val accounts = service()
        signIn(accounts, "alice")
        signIn(accounts, "bob")
        signIn(accounts, "alice")

        assertEquals(listOf("alice", "bob"), accounts.savedAccounts().map { it.userId })
        assertEquals("alice", accounts.current()?.userId)
    }

    @Test
    fun switchingToAnAccountTheServerSignedOutForgetsItAndKeepsTheOneInUse() {
        val store = StoreTokenStore.inMemory()
        val accounts = service(store)
        signIn(accounts, "alice")
        signIn(accounts, "bob")
        refreshOwner.remove(StoreAccountVault(store).tokenOf("alice")) // revoked elsewhere

        val result = accounts.switchTo("alice")

        assertTrue(result is StoreResult.Failed && "signed out" in result.message, "got $result")
        assertEquals("bob", accounts.current()?.userId, "a failed switch leaves the account that was in use")
        assertEquals(listOf("bob"), accounts.savedAccounts().map { it.userId })
        assertOk(accounts.switchTo("bob"))
    }

    @Test
    fun switchingWhileTheServerIsDownKeepsBothAccounts() {
        val accounts = service()
        signIn(accounts, "alice")
        signIn(accounts, "bob")
        down = true

        val result = accounts.switchTo("alice")

        assertTrue(result is StoreResult.Unavailable, "got $result")
        assertEquals("bob", accounts.current()?.userId)
        assertEquals(listOf("alice", "bob"), accounts.savedAccounts().map { it.userId })
        down = false
        assertOk(accounts.switchTo("alice"))
    }

    @Test
    fun removingTheAccountInUseSignsItOutAndKeepsTheOthers() {
        val accounts = service()
        signIn(accounts, "alice")
        signIn(accounts, "bob")

        accounts.removeSaved("bob")

        assertEquals(listOf("alice"), accounts.savedAccounts().map { it.userId })
        assertFalse(accounts.hasStoredSession(), "nobody is in use until the user picks one")
        assertNull(accounts.current())
        assertEquals(1, logouts.size)
        assertOk(accounts.switchTo("alice"))
    }

    @Test
    fun removingAnotherAccountEndsOnlyItsSessionOnThisDevice() {
        val accounts = service()
        signIn(accounts, "alice")
        signIn(accounts, "bob")

        accounts.removeSaved("alice")

        assertEquals(listOf("bob"), accounts.savedAccounts().map { it.userId })
        assertEquals("bob", accounts.current()?.userId)
        assertEquals(listOf("scope=local|alice"), logouts.toList(), "alice's other devices stay signed in")
    }

    /** Every build before saved accounts stored the bare refresh token. Updating must sign nobody out. */
    @Test
    fun theSingleTokenOlderBuildsSavedBecomesTheFirstAccount() {
        val store = StoreTokenStore.inMemory()
        val (_, legacy) = issue("alice")
        store.write(legacy)

        val accounts = service(store)
        assertTrue(accounts.hasStoredSession())
        assertEquals("alice", accounts.current()?.userId)
        assertEquals(listOf("alice"), accounts.savedAccounts().map { it.userId })
        assertTrue(store.read()!!.startsWith("{"), "rewritten in the new form")

        signIn(accounts, "bob")
        assertOk(accounts.switchTo("alice"))
        assertEquals(emptyList(), reused)
    }

    @Test
    fun savedAccountsSurviveARestart() {
        val store = StoreTokenStore.inMemory()
        val first = service(store)
        signIn(first, "alice")
        signIn(first, "bob")
        first.noteProfile(dev.ide.store.StoreAccount("alice", handle = "alice_h", displayName = "Alice", isAdmin = true))

        val relaunched = service(store)

        assertEquals(listOf("alice", "bob"), relaunched.savedAccounts().map { it.userId })
        assertEquals("alice_h", relaunched.savedAccounts().first().handle)
        assertTrue(relaunched.savedAccounts().first().isAdmin)
        assertEquals("bob", relaunched.current()?.userId, "the account in use is still the one in use")
    }

    /** Without the picker, the browser (still signed in to the provider) hands back the account already saved. */
    @Test
    fun theProvidersAccountPickerIsAskedForOnceAnAccountIsSaved() {
        val accounts = service()
        val first = (accounts.begin(StoreProvider.GITHUB) as StoreResult.Ok).value.authorizeUrl
        assertFalse("prompt=" in first, "a first sign-in goes straight through")

        signIn(accounts, "alice")
        val adding = (accounts.begin(StoreProvider.GITHUB) as StoreResult.Ok).value.authorizeUrl
        assertTrue(adding.endsWith("&prompt=select_account"), adding)
    }

    // ---- fixtures ----

    private fun service(store: StoreTokenStore = StoreTokenStore.inMemory()) = SupabaseAccountService(
        url = base,
        apiKey = "sb_publishable_test",
        redirectUrl = "codeassist://auth-callback",
        tokens = store,
    )

    /** A sign-in redirect for [userId], as the implicit flow delivers one. */
    private fun signIn(accounts: SupabaseAccountService, userId: String) {
        val (access, refresh) = issue(userId)
        assertOk(accounts.complete("codeassist://auth-callback#access_token=$access&refresh_token=$refresh&expires_in=3600"))
    }

    private fun issue(userId: String): Pair<String, String> {
        val n = issued.incrementAndGet()
        val access = "access-$userId-$n"
        val refresh = "refresh-$userId-$n"
        accessOwner[access] = userId
        refreshOwner[refresh] = userId
        return access to refresh
    }

    private fun user(userId: String) =
        """{"id":"$userId","email":"$userId@example.com","user_metadata":{"user_name":"$userId"}}"""

    private fun bearerOf(ex: HttpExchange) = ex.requestHeaders.getFirst("Authorization").orEmpty().removePrefix("Bearer ")

    private fun assertOk(result: StoreResult<*>) = assertTrue(result is StoreResult.Ok, "expected success, got $result")

    private fun respond(ex: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (ex.requestMethod != "POST" || ex.requestBody.available() > 0) ex.requestBody.use { it.readBytes() }
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) } else ex.close()
    }
}
