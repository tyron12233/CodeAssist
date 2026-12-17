package dev.ide.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiSignInPhase
import dev.ide.ui.components.LinearProgressIndicator
import dev.ide.ui.components.PrimaryActionButton
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.you_saved_accounts
import dev.ide.ui.generated.resources.store_signin_add_body
import dev.ide.ui.generated.resources.store_signin_add_title
import dev.ide.ui.generated.resources.store_signin_completing
import dev.ide.ui.generated.resources.store_signin_dismiss
import dev.ide.ui.generated.resources.store_signin_failed
import dev.ide.ui.generated.resources.store_signin_github
import dev.ide.ui.generated.resources.store_signin_reopen
import dev.ide.ui.generated.resources.store_signin_sign_out
import dev.ide.ui.generated.resources.store_signin_signed_in_as
import dev.ide.ui.generated.resources.store_signin_submit_soon
import dev.ide.ui.generated.resources.store_signin_title
import dev.ide.ui.generated.resources.store_signin_general_title
import dev.ide.ui.generated.resources.store_signin_general_why
import dev.ide.ui.generated.resources.store_signin_waiting_browser
import dev.ide.ui.generated.resources.store_signin_unavailable_body
import dev.ide.ui.generated.resources.store_signin_unavailable_title
import dev.ide.ui.generated.resources.store_signin_waiting_body
import dev.ide.ui.generated.resources.store_signin_why
import dev.ide.ui.generated.resources.submit_send
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ide.ui.generated.resources.store_signin_google
import org.jetbrains.compose.resources.stringResource

private const val GITHUB = "github"
private const val GOOGLE = "google"

/**
 * The store's sign-in sheet.
 *
 * Reached from Publish, never from launch: the store is readable and installable anonymously, and asking
 * for an identity before there is a reason to want one is how a browse turns into a bounce.
 *
 * The sheet reads the engine's auth state rather than holding its own. It has to: the redirect comes back
 * through a deep link into the activity, which can happen while this sheet is gone, so the state cannot
 * live in composition.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun StoreSignInSheet(
    backend: IdeBackend,
    onDismiss: () -> Unit,
    /** Opens the publish flow. Null when this build cannot submit, which hides the action. */
    onSubmitProject: (() -> Unit)? = null,
    /** Opens a URL in a browser or custom tab. Null when the host cannot, which hides sign-in entirely. */
    onOpenUrl: ((String) -> Unit)?,
    /**
     * Sign in to one more account while one is in use, which stays saved. Offers the providers even though
     * someone is signed in, and says the account in use is kept.
     */
    addAccount: Boolean = false,
    /**
     * Whether the sheet was opened in order to publish. Only then does it talk about publishing; from a
     * review, a follow, a challenge or a match it asks for an account in general terms, since telling
     * someone who tapped "Follow" that they are about to publish is simply wrong.
     */
    publishing: Boolean = false,
) {
    val state by backend.store.authState().collectAsState()
    // The provider this sheet sent the user to, so "open the browser again" reopens that one.
    var chosen by remember { mutableStateOf<String?>(null) }
    // Who was in use when the sheet opened, for the "stays saved" line, and whether this sheet has sent the user
    // to the browser yet: before that, an add sheet offers the providers rather than "signed in as".
    val startedWith = remember { state.account }
    var began by remember { mutableStateOf(false) }
    // Closing the sheet mid-sign-in stops it reading as under way; a redirect that comes later still lands.
    val dismiss = {
        backend.store.cancelSignIn()
        onDismiss()
    }
    val choosing = state.phase == UiSignInPhase.SignedOut || state.phase == UiSignInPhase.Failed ||
        (addAccount && !began && state.phase == UiSignInPhase.SignedIn)
    // Cached value first so the sheet paints immediately, then whatever the backend currently permits. A
    // provider enabled server-side appears here on the next open, with no app release.
    var providers by remember { mutableStateOf(backend.store.authProviders()) }
    LaunchedEffect(backend) {
        providers = runCatching { backend.store.refreshAuthProviders() }.getOrDefault(providers)
    }
    val sheetState = rememberModalBottomSheetState()

    ModalBottomSheet(onDismissRequest = dismiss, sheetState = sheetState) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Sign-in needs both a configured provider and a host that can open a browser. Without either
            // the honest thing is to say so, not to show a button that cannot work.
            if (providers.isEmpty() || onOpenUrl == null) {
                Heading(stringResource(Res.string.store_signin_unavailable_title))
                Spacer(Modifier.height(10.dp))
                Body(stringResource(Res.string.store_signin_unavailable_body))
                Spacer(Modifier.height(20.dp))
                TextButton(onClick = dismiss) { Text(stringResource(Res.string.store_signin_dismiss)) }
                return@Column
            }

            when {
                choosing -> {
                    if (addAccount && startedWith != null) {
                        Heading(stringResource(Res.string.store_signin_add_title))
                        Spacer(Modifier.height(10.dp))
                        Body(stringResource(Res.string.store_signin_add_body, startedWith.label))
                    } else {
                        Heading(stringResource(if (publishing) Res.string.store_signin_title else Res.string.store_signin_general_title))
                        Spacer(Modifier.height(10.dp))
                        Body(stringResource(if (publishing) Res.string.store_signin_why else Res.string.store_signin_general_why))
                    }
                    if (state.phase == UiSignInPhase.Failed) {
                        Spacer(Modifier.height(14.dp))
                        Text(
                            stringResource(Res.string.store_signin_failed),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        state.message?.let {
                            Spacer(Modifier.height(4.dp))
                            // The backend's own words: it knows why, and paraphrasing loses the reason.
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    // Signed out of one account with others still saved: going back into one needs no browser.
                    if (!addAccount && state.account == null && state.saved.isNotEmpty()) {
                        Spacer(Modifier.height(18.dp))
                        SavedAccountsCard(backend, state.saved, stringResource(Res.string.you_saved_accounts))
                    }
                    Spacer(Modifier.height(22.dp))
                    if (GITHUB in providers) {
                        PrimaryActionButton(
                            label = stringResource(Res.string.store_signin_github),
                            glyph = CaSymbols.forkRight,
                            onClick = { began = true; chosen = GITHUB; backend.store.beginSignIn(GITHUB)?.let(onOpenUrl) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (GOOGLE in providers) {
                        Spacer(Modifier.height(8.dp))
                        PrimaryActionButton(
                            label = stringResource(Res.string.store_signin_google),
                            glyph = CaSymbols.accountCircle,
                            onClick = { began = true; chosen = GOOGLE; backend.store.beginSignIn(GOOGLE)?.let(onOpenUrl) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    TextButton(onClick = dismiss) { Text(stringResource(Res.string.store_signin_dismiss)) }
                }

                state.phase == UiSignInPhase.AwaitingBrowser -> {
                    Heading(stringResource(Res.string.store_signin_waiting_browser))
                    Spacer(Modifier.height(10.dp))
                    Body(stringResource(Res.string.store_signin_waiting_body))
                    Spacer(Modifier.height(22.dp))
                    // No progress bar here: the app cannot see what the browser is doing, and a moving bar
                    // would be claiming progress it does not have.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            onClick = {
                                // The provider that was picked, not GitHub by name: a Google sign-in must
                                // reopen Google. The first on offer only when the pick did not survive
                                // (the sheet was rebuilt while the browser was open).
                                (chosen?.takeIf { it in providers } ?: providers.firstOrNull())?.let { p ->
                                    backend.store.beginSignIn(p)?.let(onOpenUrl)
                                }
                            },
                        ) {
                            Text(stringResource(Res.string.store_signin_reopen))
                        }
                        TextButton(onClick = dismiss) {
                            Text(stringResource(Res.string.store_signin_dismiss))
                        }
                    }
                }

                state.phase == UiSignInPhase.Completing -> {
                    Heading(stringResource(Res.string.store_signin_completing))
                    Spacer(Modifier.height(16.dp))
                    // Here a bar IS honest: the token exchange is ours and it is running.
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                else -> {
                    val label = state.account?.label.orEmpty()
                    Heading(stringResource(Res.string.store_signin_signed_in_as, label))
                    Spacer(Modifier.height(10.dp))
                    // A note from the sign-in itself (the browser handed back the account already in use) comes
                    // first: it is the reason the sheet reads as it does.
                    state.message?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    // The line about submitting belongs only to a sheet that was opened to publish.
                    if (publishing && onSubmitProject != null) {
                        Body(stringResource(Res.string.store_signin_submit_soon))
                        Spacer(Modifier.height(20.dp))
                    } else {
                        Spacer(Modifier.height(10.dp))
                    }
                    if (publishing && onSubmitProject != null) {
                        PrimaryActionButton(
                            label = stringResource(Res.string.submit_send),
                            glyph = CaSymbols.upload,
                            onClick = { dismiss(); onSubmitProject() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { backend.store.signOut() }) {
                            Text(stringResource(Res.string.store_signin_sign_out))
                        }
                        TextButton(onClick = dismiss) {
                            Text(stringResource(Res.string.store_signin_dismiss))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.headlineSmall,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun Body(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}
