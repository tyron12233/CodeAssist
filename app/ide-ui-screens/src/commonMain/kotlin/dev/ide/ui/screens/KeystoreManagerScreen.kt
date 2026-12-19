package dev.ide.ui.screens

import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiKeystore
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.ui.components.ExpressiveScaffold
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.back
import dev.ide.ui.generated.resources.cancel
import dev.ide.ui.generated.resources.create
import dev.ide.ui.generated.resources.delete
import dev.ide.ui.generated.resources.`import`
import dev.ide.ui.generated.resources.keystore_assign_to_build
import dev.ide.ui.generated.resources.keystore_cert_unreadable
import dev.ide.ui.generated.resources.keystore_country
import dev.ide.ui.generated.resources.keystore_create_button
import dev.ide.ui.generated.resources.keystore_create_title
import dev.ide.ui.generated.resources.keystore_deleted
import dev.ide.ui.generated.resources.keystore_delete_title
import dev.ide.ui.generated.resources.keystore_delete_body
import dev.ide.ui.generated.resources.keystore_delete_confirm
import dev.ide.ui.generated.resources.keystore_empty
import dev.ide.ui.generated.resources.keystore_expires
import dev.ide.ui.generated.resources.keystore_full_name
import dev.ide.ui.generated.resources.keystore_import_alias
import dev.ide.ui.generated.resources.keystore_import_key_password
import dev.ide.ui.generated.resources.keystore_import_password
import dev.ide.ui.generated.resources.keystore_import_title
import dev.ide.ui.generated.resources.keystore_key_alias
import dev.ide.ui.generated.resources.keystore_manager_title
import dev.ide.ui.generated.resources.keystore_name
import dev.ide.ui.generated.resources.keystore_organization
import dev.ide.ui.generated.resources.keystore_password
import dev.ide.ui.generated.resources.keystore_row_subtitle
import dev.ide.ui.generated.resources.keystore_section_description
import dev.ide.ui.generated.resources.keystore_section_title
import dev.ide.ui.generated.resources.keystore_copy_fingerprint
import dev.ide.ui.generated.resources.keystore_fingerprint_copied
import dev.ide.ui.generated.resources.keystore_validity
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/**
 * The global signing-keystore manager: list every registered keystore (with its key certificate summary),
 * with **Create** and **Import** opening their own screens, plus a shortcut to a module's Signing tab to
 * assign a keystore to a build. Keystores + secrets live in the app-home registry, shared across projects.
 */
@Composable
fun KeystoreManagerScreen(
    backend: IdeBackend,
    onBack: () -> Unit,
    onCreate: () -> Unit,
    onImport: (path: String) -> Unit,
    /** Jump to a module's Signing tab to assign keystores to builds. Null when no project is open (the
     *  manager is reachable from the project picker, where assignment doesn't apply) — the row is hidden. */
    onManageSigning: (() -> Unit)? = null,
    fileActions: FileActions = FileActions.None,
) {
    // Loads on every (re)entry — returning from the Create/Import screens remounts this and refreshes the list.
    val state = rememberKeystoreManagerState(backend)
    var pendingDelete by remember { mutableStateOf<UiKeystore?>(null) }

    ExpressiveScaffold(title = stringResource(Res.string.keystore_manager_title), onBack = onBack) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            state.lastDeleted?.let {
                Text(stringResource(Res.string.keystore_deleted, it), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
            KsCard {
                Text(stringResource(Res.string.keystore_section_title), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(Res.string.keystore_section_description),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    KsButton(stringResource(Res.string.create), CaIcons.plus, accent = true) { onCreate() }
                    if (fileActions.canPickFile) {
                        KsButton(stringResource(Res.string.`import`), CaIcons.download, accent = false) {
                            fileActions.pickFile { path -> if (path != null) onImport(path) }
                        }
                    }
                }
                if (onManageSigning != null) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(Ca.radius.control))
                            .clickable(remember { MutableInteractionSource() }, null, onClick = onManageSigning)
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(CaIcons.layers, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(stringResource(Res.string.keystore_assign_to_build), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }

            when {
                state.loading -> Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { CircularProgressIndicator(color = MaterialTheme.colorScheme.primary) }
                state.keystores.isEmpty() -> Text(
                    stringResource(Res.string.keystore_empty),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline, modifier = Modifier.padding(4.dp),
                )
                else -> state.keystores.forEach { ks -> KeystoreCard(ks) { pendingDelete = ks } }
            }
        }
    }
    // A keystore is the one thing here that cannot be made again: an app signed with it can only ever be
    // updated by the same key. So removing one is asked about, never a single tap.
    pendingDelete?.let { ks ->
        ConfirmActionDialog(
            title = stringResource(Res.string.keystore_delete_title, ks.name),
            body = stringResource(Res.string.keystore_delete_body),
            confirmLabel = stringResource(Res.string.keystore_delete_confirm),
            onConfirm = { pendingDelete = null; state.delete(ks) },
            onDismiss = { pendingDelete = null },
        )
    }
}

/** Dedicated screen: generate a new keystore (keypair + self-signed cert). [onDone] returns to the manager. */
@Composable
fun KeystoreCreateScreen(backend: IdeBackend, onBack: () -> Unit, onDone: () -> Unit) {
    val state = rememberKeystoreCreateState(backend)

    FormScaffold(stringResource(Res.string.keystore_create_title), onBack) {
        KsField(stringResource(Res.string.keystore_name), state.name, onChange = state::updateName)
        KsField(stringResource(Res.string.keystore_key_alias), state.alias, onChange = state::updateAlias)
        KsField(stringResource(Res.string.keystore_password), state.password, password = true, onChange = state::updatePassword)
        KsField(stringResource(Res.string.keystore_full_name), state.commonName, onChange = state::updateCommonName)
        KsField(stringResource(Res.string.keystore_organization), state.organization, onChange = state::updateOrganization)
        KsField(stringResource(Res.string.keystore_country), state.country, onChange = state::updateCountry)
        KsField(stringResource(Res.string.keystore_validity), state.validity, number = true, onChange = state::updateValidity)
        state.error?.let { Spacer(Modifier.height(6.dp)); Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            KsButton(stringResource(Res.string.keystore_create_button), CaIcons.check, accent = true, enabled = !state.busy) {
                state.create(onDone)
            }
            KsButton(stringResource(Res.string.cancel), null, accent = false, enabled = !state.busy, onClick = onBack)
            if (state.busy) CircularProgressIndicator(Modifier.size(22.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp)
        }
    }
}

/** Dedicated screen: register the keystore picked at [path] after verifying its password. */
@Composable
fun KeystoreImportScreen(backend: IdeBackend, path: String, onBack: () -> Unit, onDone: () -> Unit) {
    val state = rememberKeystoreImportState(backend, path)

    FormScaffold(stringResource(Res.string.keystore_import_title), onBack) {
        Text(path, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(8.dp))
        KsField(stringResource(Res.string.keystore_name), state.name, onChange = state::updateName)
        KsField(stringResource(Res.string.keystore_import_password), state.password, password = true, onChange = state::updatePassword)
        KsField(stringResource(Res.string.keystore_import_alias), state.alias, onChange = state::updateAlias)
        KsField(stringResource(Res.string.keystore_import_key_password), state.keyPassword, password = true, onChange = state::updateKeyPassword)
        state.error?.let { Spacer(Modifier.height(6.dp)); Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            KsButton(stringResource(Res.string.`import`), CaIcons.check, accent = true, enabled = !state.busy) {
                state.import(onDone)
            }
            KsButton(stringResource(Res.string.cancel), null, accent = false, enabled = !state.busy, onClick = onBack)
            if (state.busy) CircularProgressIndicator(Modifier.size(22.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp)
        }
    }
}

@Composable
internal fun KeystoreCard(ks: UiKeystore, onDelete: () -> Unit) {
    KsCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(CaIcons.key, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) {
                Text(ks.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(stringResource(Res.string.keystore_row_subtitle, ks.fileName, ks.keyAlias), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButtonCa(CaIcons.trash, stringResource(Res.string.delete), onDelete, boxSize = 34, iconSize = 16, tint = MaterialTheme.colorScheme.outline)
        }
        val subject = ks.certSubject
        if (subject != null) {
            Spacer(Modifier.height(6.dp))
            Text(subject, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            ks.validUntilEpochMs?.let {
                Text(stringResource(Res.string.keystore_expires, approxYear(it).toString()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
            }
            ks.sha256?.let { Spacer(Modifier.height(8.dp)); FingerprintRow("SHA-256", it) }
            ks.sha1?.let { Spacer(Modifier.height(6.dp)); FingerprintRow("SHA-1", it) }
        } else {
            Spacer(Modifier.height(6.dp))
            Text(stringResource(Res.string.keystore_cert_unreadable), style = MaterialTheme.typography.labelSmall, color = Ide.colors.warning)
        }
    }
}

/**
 * One certificate fingerprint, whole and copyable: it is pasted into Firebase, Google sign-in or an API
 * console, which want every byte in this colon-separated form, so a shortened one is no use to anyone.
 * Selectable as well, for copying part of it; the button copies it all and turns into a check briefly.
 */
@Composable
private fun FingerprintRow(algorithm: String, fingerprint: String) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(fingerprint) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) { delay(1500); copied = false }
    }
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
            .padding(start = 10.dp, top = 6.dp, bottom = 6.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                if (copied) stringResource(Res.string.keystore_fingerprint_copied, algorithm) else algorithm,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectionContainer {
                Text(
                    fingerprint,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = Ca.type.codeFamily),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
        IconButtonCa(
            if (copied) CaIcons.check else CaIcons.copy,
            stringResource(Res.string.keystore_copy_fingerprint, algorithm),
            onClick = { clipboard.setText(AnnotatedString(fingerprint)); copied = true },
            boxSize = 34,
            iconSize = 16,
            tint = if (copied) MaterialTheme.colorScheme.primary else null,
        )
    }
}

// ---- small building blocks ----

/** A full screen with a back/title header and a scrolling form body in a card. */
@Composable
private fun FormScaffold(title: String, onBack: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    ExpressiveScaffold(title = title, onBack = onBack) { innerPadding ->
        Column(Modifier.fillMaxSize().padding(innerPadding).verticalScroll(rememberScrollState()).padding(16.dp)) {
            KsCard(content = body)
        }
    }
}

@Composable
private fun KsCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(Ca.radius.lg))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.lg)).padding(16.dp),
        content = content,
    )
}

@Composable
private fun KsField(label: String, value: String, password: Boolean = false, number: Boolean = false, onChange: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control)).padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = if (number) KeyboardType.Number else if (password) KeyboardType.Password else KeyboardType.Text),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            )
        }
    }
}

@Composable
private fun KsButton(label: String, icon: ImageVector?, accent: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val bg = if (accent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest
    val fg = if (accent) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface
    Row(
        Modifier.background(bg.copy(alpha = if (enabled) 1f else 0.4f), RoundedCornerShape(Ca.radius.control))
            .clickable(remember { MutableInteractionSource() }, null, enabled = enabled) { onClick() }
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        icon?.let { Icon(it, null, Modifier.size(15.dp), tint = fg) }
        Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = fg)
    }
}

/** A rough calendar year from epoch-ms for a compact "expires ~YYYY" label (no java.time in commonMain). */
private fun approxYear(epochMs: Long): Int = 1970 + (epochMs / 31_556_952_000L).toInt()
