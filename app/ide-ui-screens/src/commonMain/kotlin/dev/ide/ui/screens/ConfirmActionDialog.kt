package dev.ide.ui.screens

import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import dev.ide.ui.dialog.AlertDialog
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.cancel
import org.jetbrains.compose.resources.stringResource

/**
 * The one question asked before an action that cannot be taken back: a title naming the action, a body
 * saying what is lost, and a confirm button carrying the action's own verb. [destructive] colors that
 * button as an error; [dismissLabel] defaults to Cancel.
 */
@Composable
internal fun ConfirmActionDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = true,
    dismissLabel: String = stringResource(Res.string.cancel),
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = if (destructive) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                else ButtonDefaults.textButtonColors(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}
