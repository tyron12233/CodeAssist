// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiFileSymbol
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Ide

/**
 * The source of a declaration, shown in place (IntelliJ's Quick Definition): [code] is the declaration's
 * text starting at 1-based [line] of the file named [fileName], and [path] with [offset] is where
 * opening it goes.
 */
internal class QuickDefinition(
    val path: String,
    val offset: Int,
    val fileName: String,
    val line: Int,
    val code: String,
)

/** How much of a declaration the popup shows before cutting it off. */
private const val MAX_LINES = 40

/** How much to show when the file's structure does not say where the declaration ends. */
private const val FALLBACK_LINES = 12

/**
 * The declaration at [offset] in [text] as the popup shows it: from the start of its line to its end as
 * [symbols] (the file's structure) reports it, at most [MAX_LINES] lines, with the indentation its lines
 * share removed. Returns the 1-based line it starts on and the excerpt.
 */
internal fun definitionExcerpt(text: String, offset: Int, symbols: List<UiFileSymbol>): Pair<Int, String> {
    val at = offset.coerceIn(0, text.length)
    val start = text.lastIndexOf('\n', at - 1) + 1
    val line = text.substring(0, start).count { it == '\n' } + 1
    // The symbol whose name the target is on; a nested one of the same name offset cannot exist.
    val declared = symbols.firstOrNull { at >= it.nameOffset && at <= it.nameOffset + it.name.length }
    val end = declared?.endOffset?.coerceIn(at, text.length)
    val all = (if (end != null) text.substring(start, end) else text.substring(start)).split('\n')
    val limit = if (end != null) MAX_LINES else FALLBACK_LINES
    val shown = all.take(limit)
    val indent = shown.filter { it.isNotBlank() }.minOfOrNull { l -> l.length - l.trimStart().length } ?: 0
    val body = shown.joinToString("\n") { if (it.length >= indent) it.substring(indent) else it.trimStart() }.trimEnd()
    return line to if (end != null && all.size > limit) "$body\n…" else body
}

/**
 * The Quick Definition card: where the declaration lives (tap to open it there), then its source,
 * highlighted and scrollable both ways. Dismissed by the caller, like the quick documentation popup.
 */
@Composable
internal fun QuickDefinitionPopup(definition: QuickDefinition, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val syntax = Ide.colors.syntax
    val code = remember(definition, syntax) {
        highlight(definition.code, languageFor(definition.fileName), syntax)
    }
    Column(
        modifier.widthIn(max = 520.dp).heightIn(max = 360.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.lg))
            .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.lg))
            .padding(14.dp),
    ) {
        Row(Modifier.clickable(onClick = onOpen), verticalAlignment = Alignment.CenterVertically) {
            Icon(CaIcons.code, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.size(6.dp))
            Text(
                "${definition.fileName}:${definition.line}",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.size(10.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
        Spacer(Modifier.size(10.dp))
        Box(Modifier.verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
            Text(code, style = Ide.type.code, softWrap = false)
        }
    }
}
