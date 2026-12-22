// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.store.bridge

import dev.ide.store.StoreAccount
import dev.ide.store.StoreAccountService
import dev.ide.store.StoreAuthChallenge
import dev.ide.store.StoreProvider
import dev.ide.store.StoreResult
import dev.ide.ui.backend.UiSignInPhase
import dev.ide.ui.backend.UiStoreAuthState
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Several saved accounts, as the screens see them.
 *
 * Nearly every screen reloads when the signed-in flag changes, not when the account does. So going from one
 * account to another has to pass through "no account" while the new one is being adopted; going straight across
 * would leave those screens showing the first account's data.
 */
class StoreAccountSwitchingTest {

    /** A device with [alice] in use and [bob] saved, whose service does what the Supabase one does. */
    private class Accounts : StoreAccountService {
        val saved = mutableListOf(alice, bob)
        @Volatile var inUse: StoreAccount? = alice
        var switchResult: ((String) -> StoreResult<StoreAccount>)? = null
        var completion: StoreResult<StoreAccount> = StoreResult.Ok(carol)
        val removed = CopyOnWriteArrayList<String>()
        val noted = CopyOnWriteArrayList<StoreAccount>()

        override fun authAvailable() = true
        override fun providers() = listOf(StoreProvider.GITHUB)
        override fun hasStoredSession() = inUse != null
        override fun current() = inUse
        override fun begin(provider: StoreProvider) =
            StoreResult.Ok(StoreAuthChallenge("https://provider/authorize?prompt=select_account", "codeassist://auth-callback"))

        override fun complete(redirect: String): StoreResult<StoreAccount> {
            val c = completion
            if (c is StoreResult.Ok) {
                inUse = c.value
                if (saved.none { it.userId == c.value.userId }) saved += c.value
            }
            return c
        }

        override fun signOut() {
            saved.removeAll { it.userId == inUse?.userId }
            inUse = null
        }

        override fun savedAccounts() = saved.toList()

        override fun switchTo(userId: String): StoreResult<StoreAccount> {
            switchResult?.let { return it(userId) }
            val target = saved.first { it.userId == userId }
            inUse = target
            return StoreResult.Ok(target)
        }

        override fun removeSaved(userId: String) {
            removed += userId
            saved.removeAll { it.userId == userId }
        }

        override fun noteProfile(account: StoreAccount) {
            noted += account
        }
    }

    /** What the screens could see at the moment an account was being adopted. */
    private val seenWhileAdopting = CopyOnWriteArrayList<UiStoreAuthState>()

    private fun bridge(accounts: Accounts): StoreAccounts {
        lateinit var b: StoreAccounts
        // The constructor starts the restore on another thread, which can get here before [b] is assigned.
        val built = CountDownLatch(1)
        b = StoreAccounts(accounts, onSignedIn = { account ->
            built.await()
            seenWhileAdopting += b.authState().value
            account.copy(handle = account.handle ?: "${account.userId}_handle")
        })
        built.countDown()
        awaitAccount(b, "alice")
        seenWhileAdopting.clear()
        return b
    }

    @Test
    fun theSavedAccountsAreListedWithTheOneInUse() {
        val b = bridge(Accounts())
        assertEquals(listOf("alice", "bob"), b.authState().value.saved.map { it.userId })
        assertEquals("alice", b.authState().value.account?.userId)
    }

    @Test
    fun switchingReportsNoAccountUntilTheNewOneIsAdopted() = runBlocking {
        val accounts = Accounts()
        val b = bridge(accounts)

        assertNull(b.switchAccount("bob"))

        assertEquals("bob", b.authState().value.account?.userId)
        assertEquals(UiSignInPhase.SignedIn, b.authState().value.phase)
        val during = seenWhileAdopting.single()
        assertNull(during.account, "screens keyed on the signed-in flag must see it drop, or they keep alice's data")
        assertEquals(UiSignInPhase.Completing, during.phase)
        assertTrue(accounts.noted.any { it.userId == "bob" && it.handle == "bob_handle" }, "the profile is kept for the list")
    }

    @Test
    fun aFailedSwitchKeepsTheAccountInUseAndSaysWhy() = runBlocking {
        val accounts = Accounts().apply {
            switchResult = { StoreResult.Failed("@bob has been signed out. Sign in again to add it back.") }
        }
        val b = bridge(accounts)

        val message = b.switchAccount("bob")

        assertEquals("@bob has been signed out. Sign in again to add it back.", message)
        assertEquals("alice", b.authState().value.account?.userId)
        assertEquals(UiSignInPhase.SignedIn, b.authState().value.phase)
    }

    @Test
    fun addingAnAccountKeepsTheOneInUseShownUntilTheNewOneArrives() {
        val accounts = Accounts()
        val b = bridge(accounts)

        assertNotNull(b.beginSignIn("github"))
        assertEquals(UiSignInPhase.AwaitingBrowser, b.authState().value.phase)
        assertEquals("alice", b.authState().value.account?.userId, "alice is still in use while the browser is open")

        b.completeSignIn("codeassist://auth-callback#access_token=t")
        awaitAccount(b, "carol")

        assertNull(seenWhileAdopting.single().account, "the screens reload for carol")
        assertEquals(listOf("alice", "bob", "carol"), b.authState().value.saved.map { it.userId })
    }

    @Test
    fun addingTheAccountAlreadyInUseSaysSo() {
        val accounts = Accounts().apply { completion = StoreResult.Ok(alice) }
        val b = bridge(accounts)

        b.beginSignIn("github")
        b.completeSignIn("codeassist://auth-callback#access_token=t")
        awaitMessage(b)

        assertEquals("alice", b.authState().value.account?.userId)
        assertTrue("Use a different account" in b.authState().value.message.orEmpty())

        b.cancelSignIn() // the sheet closes
        assertNull(b.authState().value.message, "the note must not show on the next sign-in sheet")
        assertEquals("alice", b.authState().value.account?.userId)
    }

    @Test
    fun aFailedAddKeepsTheAccountInUse() {
        val accounts = Accounts().apply { completion = StoreResult.Failed("That sign-in link has expired") }
        val b = bridge(accounts)

        b.beginSignIn("github")
        b.completeSignIn("codeassist://auth-callback#access_token=t")
        awaitMessage(b)

        assertEquals(UiSignInPhase.Failed, b.authState().value.phase)
        assertEquals("alice", b.authState().value.account?.userId)
    }

    @Test
    fun closingTheSheetWhileTheBrowserIsOpenGoesBackToTheAccountInUse() {
        val b = bridge(Accounts())
        b.beginSignIn("github")

        b.cancelSignIn()

        assertEquals(UiSignInPhase.SignedIn, b.authState().value.phase)
        assertEquals("alice", b.authState().value.account?.userId)
    }

    @Test
    fun removingAnotherAccountLeavesTheOneInUse() {
        val accounts = Accounts()
        val b = bridge(accounts)

        b.removeSavedAccount("bob")

        assertEquals(listOf("alice"), b.authState().value.saved.map { it.userId }, "gone from the list at once")
        val deadline = System.currentTimeMillis() + 5_000
        while (accounts.removed.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(listOf("bob"), accounts.removed.toList())
        assertEquals("alice", b.authState().value.account?.userId)
    }

    @Test
    fun signingOutKeepsTheOtherAccountsToSwitchTo() {
        val accounts = Accounts()
        val b = bridge(accounts)

        b.signOut()

        assertNull(b.authState().value.account)
        assertEquals(listOf("bob"), b.authState().value.saved.map { it.userId })
    }

    private fun awaitAccount(b: StoreAccounts, userId: String) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            val s = b.authState().value
            if (s.phase == UiSignInPhase.SignedIn && s.account?.userId == userId && s.account?.handle != null) return
            Thread.sleep(10)
        }
        error("never signed in as $userId: ${b.authState().value}")
    }

    private fun awaitMessage(b: StoreAccounts) {
        val deadline = System.currentTimeMillis() + 5_000
        while (b.authState().value.message == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertNotNull(b.authState().value.message)
    }

    private companion object {
        val alice = StoreAccount("alice", email = "alice@example.com")
        val bob = StoreAccount("bob", email = "bob@example.com")
        val carol = StoreAccount("carol", email = "carol@example.com")
    }
}
