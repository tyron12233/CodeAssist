// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiSignInPhase
import dev.ide.ui.backend.UiStoreAccount
import dev.ide.ui.components.LinearProgressIndicator
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.accounts_add
import dev.ide.ui.generated.resources.accounts_in_use
import dev.ide.ui.generated.resources.accounts_moderator
import dev.ide.ui.generated.resources.accounts_push_note
import dev.ide.ui.generated.resources.accounts_remove
import dev.ide.ui.generated.resources.accounts_remove_body
import dev.ide.ui.generated.resources.accounts_remove_confirm
import dev.ide.ui.generated.resources.accounts_remove_title
import dev.ide.ui.generated.resources.accounts_switching
import dev.ide.ui.generated.resources.accounts_title
import dev.ide.ui.generated.resources.cancel
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.theme.Symbol
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * The accounts saved on this device: tap one to switch to it, add another, or remove one.
 *
 * Switching needs no browser: each saved account keeps its own sign-in, so a moderator can step into a regular
 * account to see the store the way everyone else does, and back. Reads [UiStoreAuthState.saved], which the
 * engine keeps current with every sign-in change.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun AccountSwitcherSheet(
    backend: IdeBackend,
    onDismiss: () -> Unit,
    /** Starts a sign-in for one more account. */
    onAddAccount: () -> Unit,
) {
    val state by backend.store.authState().collectAsState()
    val scope = rememberCoroutineScope()
    // The account a tap is switching to, while it runs, and why the last switch did not happen.
    var switchingTo by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<UiStoreAccount?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Text(
                stringResource(Res.string.accounts_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            if (switchingTo != null || state.phase == UiSignInPhase.Completing) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp))
            }
            state.saved.forEach { account ->
                val inUse = account.userId == state.account?.userId
                AccountChoice(
                    backend = backend,
                    account = account,
                    inUse = inUse,
                    busy = switchingTo == account.userId,
                    enabled = switchingTo == null,
                    onClick = {
                        if (inUse) {
                            onDismiss()
                            return@AccountChoice
                        }
                        error = null
                        switchingTo = account.userId
                        scope.launch {
                            val failure = runCatching { backend.store.switchAccount(account.userId) }
                                .getOrElse { it.message ?: "Could not switch accounts" }
                            switchingTo = null
                            if (failure == null) onDismiss() else error = failure
                        }
                    },
                    onRemove = if (inUse) null else ({ removing = account }),
                )
            }
            error?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
                )
            }
            Row(
                Modifier.fillMaxWidth()
                    .clickable(enabled = switchingTo == null) { onDismiss(); onAddAccount() }
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Symbol(CaSymbols.add, contentDescription = null, size = 24.dp, tint = MaterialTheme.colorScheme.primary)
                }
                Text(
                    stringResource(Res.string.accounts_add),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(Res.string.accounts_push_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
    }

    removing?.let { account -> RemoveAccountDialog(backend, account) { removing = null } }
}

/** Asks before forgetting [account] on this device: getting it back means signing in through the browser again. */
@Composable
private fun RemoveAccountDialog(backend: IdeBackend, account: UiStoreAccount, onClose: () -> Unit) {
    val name = account.handle?.let { "@$it" } ?: account.label
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(Res.string.accounts_remove_title, name)) },
        text = { Text(stringResource(Res.string.accounts_remove_body, name)) },
        confirmButton = {
            TextButton(onClick = {
                backend.store.removeSavedAccount(account.userId)
                onClose()
            }) {
                Text(stringResource(Res.string.accounts_remove_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(Res.string.cancel)) } },
    )
}

/** One saved account: picture, name and handle, and what it is (in use, a moderator). */
@Composable
internal fun AccountChoice(
    backend: IdeBackend,
    account: UiStoreAccount,
    inUse: Boolean,
    busy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onRemove: (() -> Unit)?,
) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(start = 24.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        AccountAvatar(backend, account, 40.dp)
        Column(Modifier.weight(1f)) {
            Text(
                account.label,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = if (inUse) FontWeight.SemiBold else FontWeight.Normal),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val details = listOfNotNull(
                account.handle?.let { "@$it" } ?: account.email,
                if (account.isAdmin) stringResource(Res.string.accounts_moderator) else null,
                when {
                    busy -> stringResource(Res.string.accounts_switching)
                    inUse -> stringResource(Res.string.accounts_in_use)
                    else -> null
                },
            )
            if (details.isNotEmpty()) {
                Text(
                    details.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = c.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        when {
            inUse -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Symbol(CaSymbols.check, contentDescription = stringResource(Res.string.accounts_in_use), size = 22.dp, tint = c.primary)
            }
            onRemove != null -> IconButton(onClick = onRemove, enabled = enabled) {
                Symbol(CaSymbols.close, contentDescription = stringResource(Res.string.accounts_remove), size = 20.dp, tint = c.onSurfaceVariant)
            }
        }
    }
}

/** The account's picture where it has one, its initials where it does not. */
@Composable
internal fun AccountAvatar(backend: IdeBackend, account: UiStoreAccount, size: Dp) {
    val c = MaterialTheme.colorScheme
    val file by produceState<String?>(null, account.avatarUrl) {
        value = account.avatarUrl?.let { runCatching { backend.store.avatarFile(it) }.getOrNull() }
    }
    Surface(shape = CircleShape, color = c.primaryContainer, modifier = Modifier.size(size)) {
        val path = file
        if (path != null) {
            ShotImage(backend, path, ContentScale.Crop, Modifier.fillMaxSize().clip(CircleShape))
        } else {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    initialsOf(account.label),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = c.onPrimaryContainer,
                )
            }
        }
    }
}

/** The saved accounts as a card, for a signed-out screen: one tap back into any of them. */
@Composable
internal fun SavedAccountsCard(backend: IdeBackend, accounts: List<UiStoreAccount>, title: String) {
    if (accounts.isEmpty()) return
    val scope = rememberCoroutineScope()
    var switchingTo by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<UiStoreAccount?>(null) }
    removing?.let { account -> RemoveAccountDialog(backend, account) { removing = null } }
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(vertical = 8.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            accounts.forEach { account ->
                AccountChoice(
                    backend = backend,
                    account = account,
                    inUse = false,
                    busy = switchingTo == account.userId,
                    enabled = switchingTo == null,
                    onClick = {
                        error = null
                        switchingTo = account.userId
                        scope.launch {
                            error = runCatching { backend.store.switchAccount(account.userId) }
                                .getOrElse { it.message ?: "Could not switch accounts" }
                            switchingTo = null
                        }
                    },
                    onRemove = { removing = account },
                )
            }
            error?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
                )
            }
        }
    }
}
