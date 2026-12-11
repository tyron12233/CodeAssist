package dev.ide.store.bridge

import kotlinx.coroutines.sync.withLock
import dev.ide.ui.backend.UiSignInPhase
import kotlinx.coroutines.launch
import dev.ide.ui.backend.UiStoreAccount
import dev.ide.ui.backend.UiStoreAuthState

/**
 * The store's sign-in state.
 *
 * Split out of [StoreBackend] because it depends on the account port and nothing else: no project, no
 * engine, no host. The phases exist because what the app can observe genuinely changes between them —
 * while the user is in a browser there is nothing to report, and the UI must not pretend otherwise.
 *
 * The redirect arrives through a deep link into the host activity, which can happen while no store screen
 * is on top, so the state cannot live in composition and is held here instead.
 */
class StoreAccounts(
    private val accounts: dev.ide.store.StoreAccountService,
    /** Asked which providers the backend currently allows. Null keeps whatever the build supports. */
    private val source: dev.ide.store.StoreCatalogSource? = null,
    /**
     * Run on a background thread with every account this class adopts, and its result is what the UI is
     * told about. Two things need doing at exactly that moment and nowhere else: the push device has to
     * be bound to the account (a notification addressed to an account reaches no unbound device), and the
     * publisher profile has to exist so the account has a name and a handle to show.
     *
     * A hook rather than a direct call because this class deliberately depends on the account port alone.
     */
    private val onSignedIn: (dev.ide.store.StoreAccount) -> dev.ide.store.StoreAccount = { it },
    /**
     * Where the cold-start session restore runs.
     *
     * Its own scope because the restore must not happen on whoever constructs this: that is app startup,
     * and restoring a session is a network exchange with a network timeout behind it.
     */
    private val scope: kotlinx.coroutines.CoroutineScope =
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + storeIo),
) {

    /**
     * How many times the user has signed out. A restore or a sign-in that began before the latest sign-out does
     * not publish its result, since it would put back the account the user just left.
     */
    @kotlin.concurrent.Volatile
    private var signOuts = 0

    /** Restoring, completing a sign-in and signing out, one at a time, in the order they were asked for. */
    private val sessionLane = kotlinx.coroutines.sync.Mutex()

    /**
     * The providers the backend allows, once it has been asked.
     *
     * Null until [refreshProviders] answers, and the build's own list is used until then: a sheet opening
     * before the network replies should offer the provider that has always worked rather than nothing. A
     * backend that answers with fewer providers narrows the list; it never widens it beyond what this build
     * can actually perform.
     */
    private var allowed: List<String>? = null

    /**
     * Ask the backend which providers to offer. Cheap, and safe to call every time a sign-in surface opens.
     *
     * Failure is deliberately silent: not knowing is not the same as nobody being allowed, and hiding the
     * only working sign-in button because a settings read timed out would be worse than being slightly out
     * of date.
     */
    fun refreshProviders() {
        val result = source?.authProviders() ?: return
        if (result is dev.ide.store.StoreResult.Ok) allowed = result.value
    }

    fun authProviders(): List<String> {
        val supported = accounts.providers().map { it.wire }
        val gate = allowed ?: return supported
        // Intersected, not replaced: the backend decides what is *permitted* and the build decides what is
        // *possible*, and offering a provider this build cannot complete would be a dead button.
        return supported.filter { it in gate }
    }

    fun authState(): kotlinx.coroutines.flow.StateFlow<UiStoreAuthState> = authStateFlow

    private val authStateFlow = kotlinx.coroutines.flow.MutableStateFlow(UiStoreAuthState())

    /**
     * Report [phase] for [account], with the accounts saved on the device read fresh. Every change goes through
     * here, so the saved list a switcher draws is never older than the state it is drawn with.
     */
    private fun publish(phase: UiSignInPhase, account: UiStoreAccount? = null, message: String? = null) {
        val saved = runCatching { accounts.savedAccounts().map { it.toUi() } }.getOrDefault(emptyList())
        authStateFlow.value = UiStoreAuthState(phase, account, message, saved)
    }

    /** The account the UI currently shows, kept through a sign-in that adds another. */
    private val shown: UiStoreAccount? get() = authStateFlow.value.account

    init {
        // Signed out, but with the saved accounts listed, so a switcher can offer them before any restore.
        publish(UiSignInPhase.SignedOut)
        // A stored credential means the user is already signed in, so a relaunch must not present a
        // signed-out store to someone who never signed out. Restoring it is a network exchange, so it is
        // started here and lands in the flow when it answers rather than holding up construction — which
        // runs during app startup, where a slow or unreachable network would be a visible stall.
        // [hasStoredSession] is the cheap half: nothing is launched for a user who never signed in.
        if (accounts.hasStoredSession()) {
            val generation = signOuts
            scope.launch {
                sessionLane.withLock {
                    accounts.current()?.let {
                        // Signed in is published before [adopt] runs, because adopting is two network calls and a
                        // store that reads as signed out for the length of them is worse than one whose name
                        // arrives a moment after the session does. Neither once the user has signed out since.
                        if (signOuts != generation) return@withLock
                        publish(UiSignInPhase.SignedIn, it.toUi())
                        val adopted = adopt(it).toUi()
                        if (signOuts == generation) publish(UiSignInPhase.SignedIn, adopted)
                    }
                }
            }
        }
    }

    fun beginSignIn(provider: String): String? {
        val wanted = dev.ide.store.StoreProvider.entries.firstOrNull { it.wire == provider } ?: return null
        return when (val challenge = accounts.begin(wanted)) {
            is dev.ide.store.StoreResult.Ok -> {
                // Nothing more is observable until the browser comes back, and it may never come back. An account
                // already signed in stays shown meanwhile: this sign-in adds one, and may never finish.
                publish(UiSignInPhase.AwaitingBrowser, shown)
                challenge.value.authorizeUrl
            }
            is dev.ide.store.StoreResult.Unavailable -> {
                publish(UiSignInPhase.Failed, shown, challenge.reason)
                null
            }
            is dev.ide.store.StoreResult.Failed -> {
                publish(UiSignInPhase.Failed, shown, challenge.message)
                null
            }
        }
    }

    fun completeSignIn(redirect: String) {
        publish(UiSignInPhase.Completing, shown)
        // This class's own scope rather than a caller-supplied one: the redirect is delivered by the host
        // (an Android activity, an iOS URL handler), which has no scope to hand over, and the exchange is
        // a blocking network call that must not run on whichever thread delivered the link.
        val generation = signOuts
        scope.launch {
            sessionLane.withLock { finishSignIn(redirect, generation) }
        }
    }

    private fun finishSignIn(redirect: String, generation: Int) {
        val before = shown
        when (val result = accounts.complete(redirect)) {
            is dev.ide.store.StoreResult.Ok -> {
                if (signOuts != generation) return
                val account = result.value
                if (before != null && before.userId != account.userId) {
                    // Another account was added while one was in use. No account is reported until the new one is
                    // adopted: screens reload when the signed-in flag changes, and going straight from one account
                    // to the other would leave them showing the first account's data.
                    publish(UiSignInPhase.Completing)
                    val adopted = adopt(account).toUi()
                    if (signOuts == generation) publish(UiSignInPhase.SignedIn, adopted)
                    return
                }
                // Same order as the restore above: report the sign-in, then fill in what adopting learns.
                publish(UiSignInPhase.SignedIn, account.toUi())
                val adopted = adopt(account).toUi()
                // The browser handed back the account already in use: say so, or adding one looks like it did nothing.
                val note = if (before?.userId == account.userId) ALREADY_SIGNED_IN else null
                if (signOuts == generation) publish(UiSignInPhase.SignedIn, adopted, note)
            }
            is dev.ide.store.StoreResult.Unavailable ->
                if (signOuts == generation) publish(UiSignInPhase.Failed, before, result.reason)
            is dev.ide.store.StoreResult.Failed ->
                if (signOuts == generation) publish(UiSignInPhase.Failed, before, result.message)
        }
    }

    /**
     * Stop showing a browser sign-in as under way, for a sheet closed while waiting. Nothing is cancelled: the
     * browser may still come back, and its redirect completes the sign-in as it always would.
     */
    fun cancelSignIn() {
        val now = authStateFlow.value
        // A note about the sign-in just made is for the sheet that made it, not for the next one opened.
        if (now.phase == UiSignInPhase.SignedIn && now.message != null) return publish(UiSignInPhase.SignedIn, now.account)
        if (now.phase != UiSignInPhase.AwaitingBrowser && now.phase != UiSignInPhase.Failed) return
        publish(if (now.account != null) UiSignInPhase.SignedIn else UiSignInPhase.SignedOut, now.account)
    }

    /**
     * Make the saved account [userId] the one in use. Null on success, else what to tell the user; the account
     * that was in use is still in use then.
     *
     * No account is reported while it runs, for the reason [finishSignIn] gives: that is what makes every screen
     * reload for the account it is now showing.
     */
    suspend fun switchAccount(userId: String): String? {
        val before = authStateFlow.value
        if (before.account?.userId == userId) return null
        signOuts++
        val generation = signOuts
        publish(UiSignInPhase.Completing)
        return sessionLane.withLock {
            val failure = when (val result = accounts.switchTo(userId)) {
                is dev.ide.store.StoreResult.Ok -> {
                    val adopted = adopt(result.value).toUi()
                    if (signOuts == generation) publish(UiSignInPhase.SignedIn, adopted)
                    return@withLock null
                }
                is dev.ide.store.StoreResult.Unavailable -> result.reason
                is dev.ide.store.StoreResult.Failed -> result.message
            }
            if (signOuts == generation) {
                publish(if (before.account != null) UiSignInPhase.SignedIn else UiSignInPhase.SignedOut, before.account)
            }
            failure
        }
    }

    /** Forget the saved account [userId] on this device. For the account in use this is [signOut]. */
    fun removeSavedAccount(userId: String) {
        if (authStateFlow.value.account?.userId == userId) return signOut()
        val now = authStateFlow.value
        // Gone from the list at once; the revoke behind it is a network call.
        authStateFlow.value = now.copy(saved = now.saved.filter { it.userId != userId })
        scope.launch {
            sessionLane.withLock { runCatching { accounts.removeSaved(userId) } }
            val after = authStateFlow.value
            publish(after.phase, after.account, after.message)
        }
    }

    /**
     * Everything that has to happen once, as soon as an account is known.
     *
     * Failure is swallowed: a device that could not be bound is not push-reachable until the next launch,
     * and a profile that could not be read is a name the screen does not have yet. Neither is a reason to
     * present a signed-in user as signed out.
     */
    private fun adopt(account: dev.ide.store.StoreAccount): dev.ide.store.StoreAccount =
        runCatching { onSignedIn(account) }.getOrDefault(account)
            // Kept with the saved account, so a switcher can show the name and handle without asking the network.
            .also { adopted -> runCatching { accounts.noteProfile(adopted) } }

    /**
     * Signed out at once as far as the UI can tell; the rest runs on [scope]. Forgetting the session waits for a
     * token refresh that may be on the network, and the server-side revoke is a request: both were on the main
     * thread, from the Sign out button.
     */
    fun signOut() {
        signOuts++
        val generation = signOuts
        val leaving = authStateFlow.value.account?.userId
        authStateFlow.value = UiStoreAuthState(saved = authStateFlow.value.saved.filter { it.userId != leaving })
        scope.launch {
            sessionLane.withLock { runCatching { accounts.signOut() } }
            if (signOuts == generation) publish(UiSignInPhase.SignedOut)
        }
    }


    /** Delete the account (a network call: off the main thread). Null on success, else a message to show. */
    fun deleteAccount(): String? = when (val r = accounts.deleteAccount()) {
        is dev.ide.store.StoreResult.Ok -> {
            publish(UiSignInPhase.SignedOut)
            null
        }
        is dev.ide.store.StoreResult.Failed -> r.message
        is dev.ide.store.StoreResult.Unavailable -> r.reason
    }

    /**
     * Re-read whether a session still exists, after a call found out that it does not.
     *
     * A session can die while the app is open: the stored credential is revoked, or it expires, and only
     * a call that tried to use it finds out. Nothing reports that back here, so the callers that make
     * those calls ask afterwards. The answer costs nothing, because [hasStoredSession] reads the token
     * store and never the network, and it is what keeps a screen from saying a signed-out account could
     * not be reached.
     */
    fun recheckSession() {
        if (authStateFlow.value.signedIn && !accounts.hasStoredSession()) {
            publish(UiSignInPhase.SignedOut)
        }
    }

    private fun dev.ide.store.StoreAccount.toUi() = UiStoreAccount(
        userId = userId,
        email = email,
        handle = handle,
        displayName = displayName,
        avatarUrl = avatarUrl,
        verified = verified,
        isAdmin = isAdmin,
    )

    private companion object {
        const val ALREADY_SIGNED_IN = "The browser signed in the account already in use. To add another, choose " +
            "\"Use a different account\" in the browser's account picker."
    }
}
