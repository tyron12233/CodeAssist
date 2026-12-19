package dev.ide.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.close
import dev.ide.ui.icons.CaIcons
import org.jetbrains.compose.resources.stringResource

/**
 * A caret popup with a round close button beside its top end, for touch screens where there is no Esc key to
 * hide it. With [onClose] null (desktop) it is just [content].
 */
@Composable
internal fun WithPopupClose(onClose: (() -> Unit)?, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(modifier, verticalAlignment = Alignment.Top) {
        content()
        if (onClose != null) {
            Spacer(Modifier.width(4.dp))
            PopupCloseButton(onClose)
        }
    }
}

/**
 * The close button itself. A raw tap detector rather than `clickable`, so the tap leaves focus (and the soft
 * keyboard) with the editor underneath.
 */
@Composable
internal fun PopupCloseButton(onClose: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(Res.string.close)
    val close by rememberUpdatedState(onClose)
    Box(
        modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
            .semantics {
                role = Role.Button
                contentDescription = label
                onClick(label) { close(); true }
            }
            .pointerInput(Unit) { detectTapGestures { close() } },
        contentAlignment = Alignment.Center,
    ) {
        Icon(CaIcons.close, contentDescription = null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
