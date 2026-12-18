package dev.ide.ui.screens

import dev.ide.ui.components.ToolWindowHeaderActions
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.ide.ui.IdeUiState
import dev.ide.ui.backend.UiFileSymbol
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.structure_filter
import dev.ide.ui.generated.resources.structure_no_file
import dev.ide.ui.generated.resources.structure_no_matches
import dev.ide.ui.generated.resources.structure_no_symbols
import dev.ide.ui.generated.resources.structure_title
import dev.ide.ui.theme.Ca
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds
import org.jetbrains.compose.resources.stringResource

/**
 * The in-file structure / outline as a sidebar panel: the active file's declarations (classes, methods,
 * fields…), nested by depth, with a filter field. Tapping an item navigates the caret to it (and calls
 * [onNavigated] so the compact drawer can close). The list is fetched from
 * [dev.ide.ui.backend.EditorService.fileStructure] and refreshed (debounced) as the buffer changes.
 *
 * This is the panel body behind the `Structure` LEFT tool window; the enclosing pane/rail owns visibility, so
 * unlike the old bottom sheet it isn't gated on an "open" flag — it renders for whatever file is active (an
 * empty state when none is).
 */
@Composable
internal fun StructureOutline(state: IdeUiState, onNavigated: () -> Unit = {}, modifier: Modifier = Modifier) {
    val active = state.active
    Column(modifier.fillMaxSize()) {
        // In a tool window the host header already carries the title.
        if (!ToolWindowHeaderActions()) {
            Text(
                stringResource(Res.string.structure_title),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 8.dp),
            )
        }
        if (active == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    stringResource(Res.string.structure_no_file),
                    color = MaterialTheme.colorScheme.outline,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(16.dp),
                )
            }
            return@Column
        }
        var symbols by remember(active.path) { mutableStateOf<List<UiFileSymbol>>(emptyList()) }
        var filter by remember(active.path) { mutableStateOf("") }
        // (Re)load on the active file + each settled edit (keyed on the buffer revision) so the outline stays current.
        LaunchedEffect(active.path, active.session.textRevision) {
            delay(120.milliseconds)
            symbols = runCatching { state.backend.editor.fileStructure(active.path, active.text) }.getOrDefault(emptyList())
        }
        val shown = remember(symbols, filter) {
            if (filter.isBlank()) symbols
            else symbols.filter { it.name.contains(filter, ignoreCase = true) }
        }
        // Filter field — a structure panel that also narrows by name (handy in a big file).
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                .padding(horizontal = 12.dp, vertical = 9.dp),
        ) {
            if (filter.isEmpty()) Text(stringResource(Res.string.structure_filter), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyLarge)
            BasicTextField(
                value = filter,
                onValueChange = { filter = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.size(6.dp))
        if (shown.isEmpty()) {
            Text(
                if (symbols.isEmpty()) stringResource(Res.string.structure_no_symbols) else stringResource(Res.string.structure_no_matches),
                color = MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(16.dp),
            )
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(shown) { sym ->
                    StructureRow(sym) {
                        state.openAt(active.path, sym.nameOffset)
                        onNavigated()
                    }
                }
            }
        }
    }
}

@Composable
private fun StructureRow(sym: UiFileSymbol, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = onClick)
            // Indent nested members; the filter never changes an item's own depth.
            .padding(start = (12 + sym.depth * 16).dp, end = 12.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        KindBadge(sym.kind)
        // The name and its signature are one piece of code, `onCreate (Bundle)`: under RTL a plain row would put
        // the signature before the name.
        dev.ide.ui.LtrContent {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(sym.name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                if (!sym.detail.isNullOrEmpty()) {
                    Text(sym.detail!!, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
            }
        }
    }
}

/** A small colored letter badge for a symbol kind (IntelliJ-style c/i/m/f gutter marks). */
@Composable
private fun KindBadge(kind: String) {
    val (letter, color) = when (kind) {
        "class", "record" -> "C" to Ide.colors.warning
        "interface" -> "I" to Ide.colors.info
        "enum" -> "E" to Ide.colors.warning
        "annotation_type" -> "@" to Ide.colors.info
        "method" -> "m" to MaterialTheme.colorScheme.primary
        "constructor" -> "c" to MaterialTheme.colorScheme.primary
        "field" -> "f" to Ide.colors.info
        "enum_constant" -> "e" to Ide.colors.success
        "element" -> "<>" to Ide.colors.info // an XML element
        else -> "•" to MaterialTheme.colorScheme.outline
    }
    Box(
        Modifier.width(18.dp).size(18.dp)
            .background(color.copy(alpha = 0.16f), RoundedCornerShape(Ca.radius.xs)),
        contentAlignment = Alignment.Center,
    ) {
        Text(letter, color = color, style = Ide.type.codeSmall, fontWeight = FontWeight.Bold)
    }
}
