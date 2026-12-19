package dev.ide.ui.editor

import dev.ide.ui.itemsIndexedKeyed
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ide.ui.backend.UiCompletionItem
import dev.ide.ui.components.KindBadge
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.completion_back_to_suggestions
import dev.ide.ui.generated.resources.completion_no_suggestions
import dev.ide.ui.generated.resources.completion_show_documentation
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.components.entrancePop
import dev.ide.ui.theme.Ca
import org.jetbrains.compose.resources.stringResource

/**
 * The completion list (glass-thick): rows of [KindBadge] + a two-line column — the label (typed prefix bolded
 * in accent) on top, then a muted secondary line with the origin (package / declaring class) on the left and
 * the return/value type on the right. When the selected item carries javadoc, a doc panel sits to the right.
 * Operable by click and by keyboard (the host handles ↑↓/Tab/Enter/Esc).
 */
@Composable
fun CompletionList(
    items: List<UiCompletionItem>,
    selectedIndex: Int,
    prefix: String,
    width: Dp,
    onPick: (UiCompletionItem) -> Unit,
    onHover: (Int) -> Unit,
    maxListHeight: Dp = 296.dp,
    // Wide screens put the doc panel beside the list; narrow screens (no room) flip the popup to docs on demand.
    docsBeside: Boolean = true,
    listState: LazyListState = rememberLazyListState(),
    /** Touch screens: a close button right of the list (before any docs beside it, which can run off the pane). */
    onClose: (() -> Unit)? = null,
) {
    LaunchedEffect(selectedIndex) {
        if (selectedIndex in items.indices) listState.animateScrollToItem(selectedIndex)
    }
    // Each keystroke replaces [items], and the rows are keyed, so the list keeps the viewport on the row that was
    // first VISIBLE: a new best match ranked above it lands just off the top while the selection (still index 0)
    // doesn't move, so the effect above never scrolls. Only a list taller than the popup can sit scrolled, which
    // is why it shows once the build console trims the popup. Re-anchor on the selection whenever the list
    // changes; a SideEffect runs before this frame's layout, so the stale position is never drawn.
    val anchoredItems = remember(listState) { arrayOfNulls<List<UiCompletionItem>>(1) }
    SideEffect {
        if (anchoredItems[0] !== items) {
            anchoredItems[0] = items
            if (selectedIndex in items.indices) listState.requestScrollToItem(selectedIndex)
        }
    }
    val selected = items.getOrNull(selectedIndex)
    val doc = selected?.documentation?.takeIf { it.isNotBlank() }

    if (docsBeside) {
        // Wide: the list with a doc panel to its right (IntelliJ-style).
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Top) {
            CompletionListPanel(items, selectedIndex, prefix, width, maxListHeight, listState, onPick, onHover, infoFor = null)
            if (onClose != null) PopupCloseButton(onClose)
            if (doc != null) DocPanel(selected, doc, maxListHeight, Modifier.width(320.dp))
        }
    } else {
        // Narrow: a side panel would squish, so flip the SAME popup between the list and full-width docs. Every
        // row with docs carries an ⓘ, so any suggestion's docs are one tap away without picking it first; the tap
        // also selects the row, so ‹ Back returns to the list on it. Typing (a new list) returns to the list.
        var docsFor by remember { mutableStateOf<UiCompletionItem?>(null) }
        LaunchedEffect(items) { docsFor = null }
        val shown = docsFor
        val shownDoc = shown?.documentation?.takeIf { it.isNotBlank() }
        WithPopupClose(onClose) {
            if (shown != null && shownDoc != null) {
                DocPanel(shown, shownDoc, maxListHeight, Modifier.width(width), onBack = { docsFor = null })
            } else {
                CompletionListPanel(
                    items, selectedIndex, prefix, width, maxListHeight, listState, onPick, onHover,
                    infoFor = { index, item ->
                        if (item.documentation.isNullOrBlank()) null else ({ onHover(index); docsFor = item })
                    },
                )
            }
        }
    }
}

/** The list box (glass): rows in a [LazyColumn], or a placeholder when empty. [infoFor] gives a row's ⓘ action
 *  (null for a row without docs); a null [infoFor] shows no ⓘ at all (wide screens, where docs sit beside). */
@Composable
private fun CompletionListPanel(
    items: List<UiCompletionItem>,
    selectedIndex: Int,
    prefix: String,
    width: Dp,
    maxListHeight: Dp,
    listState: LazyListState,
    onPick: (UiCompletionItem) -> Unit,
    onHover: (Int) -> Unit,
    infoFor: ((index: Int, item: UiCompletionItem) -> (() -> Unit)?)?,
) {
    val shape = RoundedCornerShape(Ca.radius.md)
    Column(
        Modifier
            .width(width)
            // Clip to the rounded shape so a selected row's full-bleed background doesn't square off the corners.
            .clip(shape)
            // Opaque, like the command palette: code showing through competed with the suggestions.
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, shape)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape),
    ) {
        if (items.isEmpty()) {
            Text(
                stringResource(Res.string.completion_no_suggestions),
                style = Ide.type.codeSmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            )
        } else {
            // Row text styles: a notch smaller than the editor's code style, with tight line height so the two
            // stacked lines stay compact. Built once per theme here rather than per row per recomposition.
            val codeType = Ide.type.code
            val codeSmallType = Ide.type.codeSmall
            val labelStyle = remember(codeType) { codeType.copy(fontSize = 12.sp, lineHeight = 15.sp) }
            val detailStyle = remember(codeSmallType) { codeSmallType.copy(fontSize = 11.sp, lineHeight = 13.sp) }
            val keys = remember(items) { completionRowKeys(items) }
            // When any row has an ⓘ, every row keeps its slot, so the types stay in one right-aligned column.
            val infoSlot = infoFor != null && remember(items) { items.any { !it.documentation.isNullOrBlank() } }
            LazyColumn(state = listState, modifier = Modifier.heightIn(max = maxListHeight)) {
                itemsIndexedKeyed(items, key = { index, _ -> keys[index] }) { index, item ->
                    val sel = index == selectedIndex
                    CompletionRow(
                        item, prefix, sel, labelStyle, detailStyle,
                        onPick = { onPick(item) }, onHover = { onHover(index) },
                        onInfo = infoFor?.invoke(index, item),
                        infoSlot = infoSlot,
                    )
                }
            }
        }
    }
}

/** The documentation panel: the selected item's signature (with a ‹ Back when [onBack] is set, i.e. the
 *  narrow flip view) over its scrollable javadoc. */
@Composable
private fun DocPanel(item: UiCompletionItem, doc: String, maxHeight: Dp, modifier: Modifier = Modifier, onBack: (() -> Unit)? = null) {
    Column(
        modifier
            .heightIn(max = maxHeight)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.md))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md)),
    ) {
        // Fixed header: optional Back + the signature, so they stay put while the doc body scrolls.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (onBack != null) {
                Icon(CaIcons.chevronLeft, stringResource(Res.string.completion_back_to_suggestions), Modifier.size(18.dp).clickable(onClick = onBack), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                item.label + (item.detail?.let { "  $it" } ?: ""),
                style = Ide.type.codeSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        // Completion docs are javadoc/KDoc (JavadocText.clean'd or raw KDoc) — the same dialect the hover popup
        // renders — so parse + render through the shared QuickDoc path rather than as plain text.
        val codeStyle = SpanStyle(fontFamily = Ide.type.codeFamily, color = MaterialTheme.colorScheme.primary)
        val content = remember(doc, codeStyle) { parseQuickDoc(doc, codeStyle) }
        QuickDocBody(
            content,
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = 10.dp),
            descriptionStyle = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * One stable, unique LazyColumn key per row, so a narrowing keystroke keeps the rows that survive instead of
 * recomposing every slot by position. Built from the item's identity fields; overloads and other items that
 * agree on all of them get an occurrence suffix, because a repeated key crashes the list.
 */
internal fun completionRowKeys(items: List<UiCompletionItem>): List<String> {
    val seen = HashMap<String, Int>(items.size * 2)
    return items.map { item ->
        val base = item.kind.name + "|" + item.label + "|" + (item.detail ?: "") + "|" + (item.container ?: "")
        val n = seen[base] ?: 0
        seen[base] = n + 1
        if (n == 0) base else base + "#" + n
    }
}

@Composable
private fun CompletionRow(
    item: UiCompletionItem,
    prefix: String,
    selected: Boolean,
    labelStyle: TextStyle,
    detailStyle: TextStyle,
    onPick: () -> Unit,
    onHover: () -> Unit,
    // Non-null when this row's docs are reachable via flip (narrow screens): shows a tappable ⓘ.
    onInfo: (() -> Unit)? = null,
    /** Keep the ⓘ's width even without one, so this row's type lines up with the rows that have it. */
    infoSlot: Boolean = false,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
            .clickable(onClick = onPick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        KindBadge(item.kind)
        // Two stacked lines: the name on top, then a muted secondary line carrying the ORIGIN (a top-level
        // callable's / type's package, or a member's declaring class) on the LEFT and the return/value TYPE on
        // the RIGHT. IntelliJ keeps both on one line, but a narrow popup can't fit that, so they stack under the
        // name. The second line is dropped when neither is present (e.g. a bare local with no inferred type).
        Column(Modifier.weight(1f)) {
            Text(
                highlightMatch(item.label, prefix),
                style = labelStyle,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.container != null || item.detail != null) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Origin (package / declaring class) — flexes + ellipsizes so a long package can't shove
                    // the type off the row. Empty (but still weighted) when there's no origin, so the type
                    // stays right-aligned.
                    Text(
                        item.container ?: "",
                        style = detailStyle,
                        color = MaterialTheme.colorScheme.outline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (item.detail != null) {
                        Text(
                            item.detail!!,
                            style = detailStyle,
                            color = MaterialTheme.colorScheme.outline,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.End,
                        )
                    }
                }
            }
        }
        // Docs affordance (narrow screens): its own click consumes the tap, so it opens the docs instead of
        // accepting the item.
        if (onInfo != null) {
            // A 36dp target around the 18dp glyph: a finger, not a pointer, has to hit it beside a tappable row.
            Box(
                Modifier.size(36.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable(onClick = onInfo),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    CaIcons.info, stringResource(Res.string.completion_show_documentation), Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (selected) 1f else 0.7f),
                )
            }
        } else if (infoSlot) {
            Spacer(Modifier.width(36.dp))
        }
    }
}

/**
 * Bold + accent-color the exact characters of [label] that [prefix] matched — the same positions the local
 * filter ([matchPositions]) used to keep the item, so a fuzzy match shows *which* letters caught. A prefix
 * match bolds the leading run; a camel/subsequence match (`lw` → **l**ayout_**w**idth, `nf` → **n**ew**F**ile)
 * bolds each matched letter, adjacent ones merged into one span so the rendered runs stay legible.
 */
@Composable
private fun highlightMatch(label: String, prefix: String): AnnotatedString {
    val accent = MaterialTheme.colorScheme.primary
    return remember(label, prefix, accent) { buildHighlightedLabel(label, prefix, accent) }
}

private fun buildHighlightedLabel(label: String, prefix: String, accent: Color): AnnotatedString = buildAnnotatedString {
    append(label)
    if (prefix.isEmpty()) return@buildAnnotatedString
    val pos = matchPositions(label, prefix) ?: return@buildAnnotatedString
    val style = SpanStyle(color = accent, fontWeight = FontWeight.Bold)
    var k = 0
    while (k < pos.size) {
        val runStart = pos[k]
        var runEnd = runStart
        while (k + 1 < pos.size && pos[k + 1] == runEnd + 1) { runEnd = pos[k + 1]; k++ }
        addStyle(style, runStart, runEnd + 1)
        k++
    }
}
