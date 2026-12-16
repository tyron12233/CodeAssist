package dev.ide.ios

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ide.ios.store.IosFileActions
import dev.ide.ios.store.StoreConfig
import dev.ide.store.StoreAuth
import dev.ide.store.StoreLink
import dev.ide.ui.backend.FileActions

/**
 * What this host is made of: a backend, and the link handling the backend cannot do for itself.
 *
 * They are built together because sign-in is a round trip through both. The store produces an authorize
 * URL, only the host can open a browser, and the redirect that comes back has to reach the store again —
 * so whoever owns one has to own the other.
 */
class IosHost {

    val backend: IosBackend = IosBackend()

    /**
     * What the UI is given: [backend] itself, or the engine's backend once the app has handed over a JVM
     * whose engine can host one (see [EngineBackend]).
     */
    var ideBackend: dev.ide.ui.backend.IdeBackend = backend
        private set

    /** Called by the app before the UI is created, with the JVM it started. */
    fun attach(jvm: EmbeddedJvm) {
        backend.attachEmbeddedJvm(jvm)
        EngineBackend.start(jvm, backend, backend.projectsRootPath())?.let { ideBackend = it }
    }

    /** Called as the UI is first asked for: a simulator's scripted walk through the backend, when one was asked for. */
    internal fun started() {
        if (checked) return
        checked = true
        IosSelfCheck.start(ideBackend, backend.projectsRootPath(), kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + dev.ide.ui.platform.ioDispatcher))
    }
    private var checked = false

    /** Compose previews, rendered by [backend] in the VM. */
    val composePreviewHost: dev.ide.ui.ComposePreviewHost = IosComposePreviewHost(
        backend,
        // The scratch is the engine's: it makes the project and declares its libraries, and this host reads it.
        lessonScratch = { ideBackend.matches.scratch()?.let { it.rootPath to it.mainPath } },
    )

    /**
     * The store item a `codeassist://store/<id>` link asked for, or "" for the Store tab itself.
     *
     * Null until a link arrives and again once the app has acted on it: the same id arriving twice has to
     * re-fire, a link being tapped twice being the ordinary case.
     */
    var pendingStoreItem: String? by mutableStateOf(null)
        private set

    /**
     * A URL the system handed the app.
     *
     * Two kinds reach here and they are told apart by host, not by parsing: `codeassist://store[/<id>]`
     * opens the store, and a sign-in redirect is claimed by whoever is waiting for it. The sign-in case is
     * a fallback — `ASWebAuthenticationSession` normally hands the redirect straight back to the caller
     * without the system ever routing it — but a provider that bounces through Safari still lands here,
     * and dropping it would leave the user looking at a store that never noticed they signed in.
     */
    fun handleUrl(url: String): Boolean = when {
        StoreAuth.isAuthRedirect(url) -> {
            backend.store.completeSignIn(url)
            true
        }
        StoreLink.isStoreLink(url) -> {
            pendingStoreItem = StoreLink.itemId(url) ?: ""
            true
        }
        dev.ide.store.MatchLink.isMatchLink(url) -> {
            dev.ide.store.MatchLink.code(url)?.let { pendingMatchInvite = it }
            true
        }
        else -> false
    }

    /** A Preview Match invite code a `codeassist://match/<code>` link carried, until the app has taken it. */
    var pendingMatchInvite: String? by mutableStateOf(null)
        private set

    fun matchInviteHandled() {
        pendingMatchInvite = null
    }

    /** Called once the app has acted on [pendingStoreItem]. */
    fun storeItemHandled() {
        pendingStoreItem = null
    }

    val fileActions: FileActions = IosFileActions(
        // Only this project's authorize endpoint opens an auth sheet; every other link goes to Safari.
        authorizePrefix = if (StoreConfig.SUPABASE_URL.isBlank()) {
            ""
        } else {
            "${StoreConfig.SUPABASE_URL.trimEnd('/')}/auth/v1/authorize"
        },
        onSignInRedirect = { redirect -> backend.store.completeSignIn(redirect) },
    )
}
