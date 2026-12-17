package dev.ide.ui.editor

import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupPositionProvider
import dev.ide.ui.backend.UiCompletionItem
import dev.ide.ui.components.entrancePop
import dev.ide.ui.components.pressScale
import dev.ide.ui.theme.Motion
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import dev.ide.ui.backend.UiQuickDoc
import dev.ide.ui.backend.UiSeverity
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.codeaction_problems_here
import dev.ide.ui.generated.resources.quickdoc_parameters
import dev.ide.ui.generated.resources.quickdoc_returns
import dev.ide.ui.generated.resources.quickdoc_see_also
import dev.ide.ui.generated.resources.quickdoc_throws
import dev.ide.ui.generated.resources.copy
import dev.ide.ui.generated.resources.edoverlay_cut
import dev.ide.ui.generated.resources.edoverlay_go_to_line
import dev.ide.ui.generated.resources.edoverlay_go_to_line_hint
import dev.ide.ui.generated.resources.edoverlay_no_documentation
import dev.ide.ui.generated.resources.edoverlay_paste
import dev.ide.ui.generated.resources.paste_history_title
import dev.ide.ui.generated.resources.ctxmenu_actions
import dev.ide.ui.generated.resources.edoverlay_quick_documentation
import dev.ide.ui.generated.resources.edoverlay_rename_hint
import dev.ide.ui.generated.resources.edoverlay_rename_kind
import dev.ide.ui.generated.resources.edoverlay_renaming
import dev.ide.ui.generated.resources.edoverlay_inline_rename_apply
import dev.ide.ui.generated.resources.edoverlay_inline_rename_hint
import dev.ide.ui.generated.resources.edoverlay_renaming_elsewhere
import dev.ide.ui.generated.resources.cancel
import dev.ide.ui.generated.resources.rename
import dev.ide.ui.generated.resources.edoverlay_change_signature
import dev.ide.ui.generated.resources.edoverlay_change_signature_hint
import dev.ide.ui.generated.resources.edoverlay_changing_signature
import dev.ide.ui.generated.resources.edoverlay_column_lines
import dev.ide.ui.generated.resources.edoverlay_column_lines_hint
import dev.ide.ui.generated.resources.edoverlay_column_selection
import dev.ide.ui.generated.resources.edoverlay_occurrences
import dev.ide.ui.generated.resources.edoverlay_occurrences_hint
import dev.ide.ui.generated.resources.edoverlay_select_all
import dev.ide.ui.generated.resources.edoverlay_select_occurrences
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.platform.hasHardwareKeyboard
import dev.ide.ui.pluralStringResource
import org.jetbrains.compose.resources.stringResource

// Editor overlay chrome: the small Compose surfaces that float over the canvas (rename prompt, inline
// diagnostic chip, selection toolbar) plus the popup position providers. Stateless leaves that take their
// data + callbacks from CodeEditor — moved out so the canvas file stays focused on the editor itself.

/** What the rename prompt is editing: where the caret was, the symbol's old name + kind, and the typed name. */
internal data class RenameUiState(
    val offset: Int,
    val oldName: String,
    val kind: String,
    val newName: String,
    /**
     * The prompt is Change Signature rather than a rename: [oldName] and [newName] are a function's parameter
     * list, and [kind] is the function's name.
     */
    val signature: Boolean = false,
)

/** The last good completion render state, latched so the popup window survives a keystroke's transient gaps. */
internal data class ShownCompletion(val tokenStart: Int, val items: List<UiCompletionItem>, val prefix: String)

/**
 * A centered prompt for the new identifier, auto-focused with the name selected. Enter (or the on-screen
 * keyboard's action key) renames and Esc cancels; the Rename / Cancel buttons do the same for a touch screen.
 */
@Composable
internal fun RenamePopup(
    state: RenameUiState,
    busy: Boolean,
    error: String?,
    onChange: (String) -> Unit,
    onCommit: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focus = remember { FocusRequester() }
    // Prefill with the old name, fully selected, so typing replaces it (the IntelliJ rename feel).
    var field by remember { mutableStateOf(TextFieldValue(state.newName, TextRange(0, state.newName.length))) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Column(
        modifier.padding(top = 48.dp).width(320.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.lg))
            .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.lg))
            .padding(16.dp),
    ) {
        Text(stringResource(if (state.signature) Res.string.edoverlay_change_signature else Res.string.edoverlay_rename_kind, state.kind), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.size(8.dp))
        Box(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                .border(1.dp, if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            BasicTextField(
                value = field,
                onValueChange = { field = it; onChange(it.text) },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onCommit() }),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface, fontFamily = Ide.type.codeFamily),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (ev.key) {
                        Key.Enter -> { onCommit(); true }
                        Key.Escape -> { onCancel(); true }
                        else -> false
                    }
                },
            )
        }
        if (error != null) {
            Spacer(Modifier.size(6.dp))
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
        }
        // The keys are named only where there are keys; the buttons below are the way through without them.
        if (busy || hasHardwareKeyboard()) {
            Spacer(Modifier.size(6.dp))
            Text(
                when {
                    busy && state.signature -> stringResource(Res.string.edoverlay_changing_signature)
                    busy -> stringResource(Res.string.edoverlay_renaming)
                    state.signature -> stringResource(Res.string.edoverlay_change_signature_hint)
                    else -> stringResource(Res.string.edoverlay_rename_hint, state.oldName)
                },
                color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
        }
        if (!busy) {
            Spacer(Modifier.size(4.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                BarButton(stringResource(Res.string.cancel), MaterialTheme.colorScheme.onSurfaceVariant, onCancel)
                BarButton(stringResource(if (state.signature) Res.string.edoverlay_inline_rename_apply else Res.string.rename), MaterialTheme.colorScheme.primary, onCommit)
            }
        }
    }
}

/**
 * The in-place rename's bar: what Enter and Esc do while the name is typed in the code (with Apply / Cancel
 * buttons for a touch screen with no such keys), then "renaming in other files" while the rest of the project
 * follows, and the reason when the rename was refused. [kind] is null once the name is no longer being typed.
 */
@Composable
internal fun InlineRenameBar(
    kind: String?,
    busy: Boolean,
    error: String?,
    onApply: () -> Unit,
    onCancel: () -> Unit,
    /** Set while occurrences of a piece of text are edited together, instead of a symbol being renamed. */
    occurrences: Int? = null,
    /** Set while a column of lines is edited together. */
    columnLines: Int? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.padding(horizontal = 12.dp, vertical = 12.dp).widthIn(max = 420.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.lg))
            .border(1.dp, if (error != null) MaterialTheme.colorScheme.error else Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.lg))
            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val message = when {
            error != null -> error
            busy -> stringResource(Res.string.edoverlay_renaming_elsewhere)
            // The keys are named only where there are keys: a phone has no Escape, and its Enter is the
            // keyboard's own action key. There the buttons (and system Back, which cancels) are the way out.
            columnLines != null && hasHardwareKeyboard() -> stringResource(Res.string.edoverlay_column_lines_hint, columnLines)
            columnLines != null -> stringResource(Res.string.edoverlay_column_lines, columnLines)
            occurrences != null && hasHardwareKeyboard() -> stringResource(Res.string.edoverlay_occurrences_hint, occurrences)
            occurrences != null -> stringResource(Res.string.edoverlay_occurrences, occurrences)
            kind != null && hasHardwareKeyboard() -> stringResource(Res.string.edoverlay_inline_rename_hint, kind)
            kind != null -> stringResource(Res.string.edoverlay_rename_kind, kind)
            else -> ""
        }
        Text(
            message,
            color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (!busy) {
            Spacer(Modifier.width(8.dp))
            if (kind != null) {
                BarButton(stringResource(Res.string.edoverlay_inline_rename_apply), MaterialTheme.colorScheme.primary, onApply)
            }
            BarButton(stringResource(Res.string.cancel), MaterialTheme.colorScheme.onSurfaceVariant, onCancel)
        }
    }
}

@Composable
private fun BarButton(label: String, color: Color, onClick: () -> Unit) {
    Text(
        label,
        color = color,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(Ca.radius.control)).clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    )
}

/**
 * A centered prompt to jump to a line — accepts `line` or `line:column` (both 1-based). Enter navigates,
 * Esc cancels. Auto-focused; only digits and a single `:` are accepted so it can't be mistyped into prose.
 */
@Composable
internal fun GoToLinePopup(
    lineCount: Int,
    onGo: (line: Int, column: Int) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focus = remember { FocusRequester() }
    var field by remember { mutableStateOf(TextFieldValue("")) }
    LaunchedEffect(Unit) { focus.requestFocus() }
    fun submit() {
        val parts = field.text.trim().split(':', limit = 2)
        val line = parts.getOrNull(0)?.trim()?.toIntOrNull()
        val col = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: 1
        if (line != null) onGo(line, col) else onCancel()
    }
    Column(
        modifier.padding(top = 48.dp).width(320.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.lg))
            .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.lg))
            .padding(16.dp),
    ) {
        Text(stringResource(Res.string.edoverlay_go_to_line), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.size(8.dp))
        Box(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
                .padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            BasicTextField(
                value = field,
                onValueChange = { v -> field = v.copy(text = v.text.filter { it.isDigit() || it == ':' }) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = { submit() }),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface, fontFamily = Ide.type.codeFamily),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (ev.key) {
                        Key.Enter -> { submit(); true }
                        Key.Escape -> { onCancel(); true }
                        else -> false
                    }
                },
            )
        }
        Spacer(Modifier.size(6.dp))
        Text(stringResource(Res.string.edoverlay_go_to_line_hint, lineCount), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * Quick documentation popup: the symbol's signature (monospace) + container, then its rendered doc comment
 * (rich KDoc/Javadoc via [parseQuickDoc]). A floating card over the editor; the body scrolls when long.
 * Dismissed by the caller (Esc / tap-out). [doc] is null-checked by the caller, so it's always present here.
 */
@Composable
internal fun QuickDocPopup(doc: UiQuickDoc, modifier: Modifier = Modifier) {
    val codeStyle = SpanStyle(fontFamily = Ide.type.codeFamily, color = MaterialTheme.colorScheme.primary)
    val content = remember(doc, codeStyle) { doc.doc?.takeIf { it.isNotBlank() }?.let { parseQuickDoc(it, codeStyle) } }
    Column(
        modifier.widthIn(max = 440.dp).heightIn(max = 360.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.lg))
            .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.lg))
            .padding(14.dp),
    ) {
        Text(
            doc.signature,
            style = MaterialTheme.typography.bodyLarge.copy(fontFamily = Ide.type.codeFamily),
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Medium,
        )
        doc.container?.takeIf { it.isNotEmpty() }?.let {
            Spacer(Modifier.size(2.dp))
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.size(10.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
        Spacer(Modifier.size(10.dp))
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (content == null) {
                Text(stringResource(Res.string.edoverlay_no_documentation), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.outline)
            } else {
                QuickDocBody(content)
            }
        }
    }
}

/**
 * The rendered body of a parsed quick-doc: the description, then its tag sections (Parameters / Returns /
 * Throws / See also). Shared by the hover [QuickDocPopup] and the completion popup's doc panel so both render
 * javadoc/KDoc through the one path. The caller owns any scrolling + outer padding via [modifier].
 */
@Composable
internal fun QuickDocBody(
    content: QuickDocContent,
    modifier: Modifier = Modifier,
    descriptionStyle: TextStyle = MaterialTheme.typography.bodyLarge,
) {
    Column(modifier) {
        if (content.description.isNotEmpty()) {
            Text(content.description, style = descriptionStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        for (sec in content.sections) {
            Spacer(Modifier.size(10.dp))
            if (sec.title.isNotEmpty()) {
                Text(docSectionLabel(sec.title), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.size(3.dp))
            }
            for (item in sec.items) {
                Text(item, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 2.dp))
            }
        }
    }
}

/** Localized display for a quick-doc section header. The parser ([parseQuickDoc]) keeps the English key
 *  ("Parameters"/"Returns"/"Throws"/"See also"); an unknown/plugin title falls through unchanged. */
@Composable
private fun docSectionLabel(title: String): String = when (title) {
    "Parameters" -> stringResource(Res.string.quickdoc_parameters)
    "Returns" -> stringResource(Res.string.quickdoc_returns)
    "Throws" -> stringResource(Res.string.quickdoc_throws)
    "See also" -> stringResource(Res.string.quickdoc_see_also)
    else -> title
}

/** The count badge's text size, as a fraction of the chip's code font size. Shared with the chips layer,
 *  which measures the badge to keep an overhanging chip inside the horizontal scroll extent. */
internal const val CountBadgeTextScale = 0.8f

/** The inline diagnostic chip: a pill at the right of a diagnostic line — severity-tinted fill, icon,
 *  message. Colour/icon follow [severity]; an [unused] warning is muted rather than alarming.
 *
 *  [count] is how many diagnostics that line carries in all. Above one, a layers badge with the count closes
 *  the pill: the line has more problems than the one message shown, either stacked on the very same span
 *  (where nothing in the text could tell them apart) or elsewhere on the line, and tapping opens them all.
 *
 *  Sized off the editor's (zoom-scaled) code metrics so it reads as text ON its line: the pill's text is the
 *  code [fontSize], icon + paddings are derived from that same em, and the whole thing is vertically centred
 *  inside a [lineHeightPx]-tall box — so it grows and stays line-aligned as the editor is pinch-zoomed. */
@Composable
internal fun DiagnosticChip(
    severity: UiSeverity,
    unused: Boolean,
    message: String,
    count: Int,
    fontSize: TextUnit,
    lineHeightPx: Float,
    onClick: () -> Unit,
    modifier: Modifier,
) {
    val color = when (severity) {
        UiSeverity.Error -> MaterialTheme.colorScheme.error
        UiSeverity.Warning -> if (unused) MaterialTheme.colorScheme.outline else Ide.colors.warning
        UiSeverity.Info -> Ide.colors.info
        UiSeverity.Hint -> MaterialTheme.colorScheme.outline
    }
    val icon = when (severity) {
        UiSeverity.Error -> CaIcons.error
        UiSeverity.Warning -> CaIcons.warning
        UiSeverity.Info, UiSeverity.Hint -> CaIcons.info
    }
    val density = LocalDensity.current
    val lineHeightDp = with(density) { lineHeightPx.toDp() }
    val em = with(density) { fontSize.toDp() } // the code font's em in dp — scales the icon + paddings with zoom
    val latestOnClick by rememberUpdatedState(onClick)
    // Outer box is exactly one line tall (positioned at the row top by [modifier]'s offset); the pill sits
    // content-sized and vertically centred within it, so its baseline tracks the code glyphs on the same row.
    Box(modifier.height(lineHeightDp), contentAlignment = Alignment.CenterStart) {
        Row(
            Modifier
                .background(color.copy(alpha = 0.16f), RoundedCornerShape(Ca.radius.pill))
                // Cooperate with the editor's scroll: the chips are an overlay sibling, NOT a descendant of the
                // editor's scrollable, so `clickable` (which defers only to an ANCESTOR scroll) would swallow a
                // drag and freeze scrolling whenever a finger lands on a chip. Consume the DOWN so the editor's
                // tap (caret placement + soft keyboard) doesn't also fire on a chip touch — the editor's
                // scrollable still starts (it tolerates a consumed down, just as it does under its own
                // detectTapGestures), so a DRAG on the chip scrolls the editor and cancels this gesture; only a
                // clean tap (no scroll claimed the move) opens the diagnostic sheet.
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false).also { it.consume() }
                        val up = waitForUpOrCancellation()
                        if (up != null) {
                            up.consume()
                            latestOnClick()
                        }
                    }
                }
                .padding(horizontal = em * 0.5f, vertical = em * 0.12f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(em * 0.35f),
        ) {
            Icon(icon, null, Modifier.size(em * 0.95f), tint = color)
            Text(
                message,
                color = color,
                fontSize = fontSize,
                lineHeight = fontSize, // tight box so vertical centring lands on the code glyphs, not below them
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // Weighted (but not filling): the badge is measured first and always fits, and a long message
                // ellipsizes instead of pushing the count out of the pill.
                modifier = Modifier.weight(1f, fill = false),
            )
            if (count > 1) {
                Row(
                    Modifier
                        .background(color.copy(alpha = 0.22f), RoundedCornerShape(Ca.radius.pill))
                        .padding(horizontal = em * 0.28f, vertical = em * 0.04f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(em * 0.12f),
                ) {
                    Icon(
                        CaIcons.layers,
                        pluralStringResource(Res.plurals.codeaction_problems_here, count, count),
                        Modifier.size(em * 0.7f),
                        tint = color,
                    )
                    Text(
                        count.toString(),
                        color = color,
                        fontSize = fontSize * CountBadgeTextScale,
                        lineHeight = fontSize * CountBadgeTextScale,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** Delay step (ms) between the toolbar's items cascading in when it appears. */
private const val ToolbarItemStaggerMs = 30

/**
 * The floating touch selection toolbar: Copy / Cut / Paste / Select all, then (past a divider) the quick-doc
 * and quick-fix icons. A frosted-glass pill that pops up from the selection ([entrancePop]); its items cascade
 * in left-to-right, and each gives a scale + accent-tint press response. Clipboard actions appear only with a
 * live selection; the two utility icons only when relevant.
 */
@Composable
internal fun SelectionToolbar(
    hasSelection: Boolean,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onPaste: () -> Unit,
    onSelectAll: () -> Unit,
    onDocs: (() -> Unit)? = null,
    onMenu: (() -> Unit)? = null,
    onPasteHistory: (() -> Unit)? = null,
    /** Edit every occurrence of the selection at once. */
    onOccurrences: (() -> Unit)? = null,
    /** Edit the selected lines as a column. */
    onColumn: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(Ca.radius.pill)
    Row(
        Modifier
            .entrancePop()
            .shadow(12.dp, shape, clip = false)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, shape)
            .border(1.dp, Ide.colors.glassEdge, shape)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        var i = 0
        if (hasSelection) {
            ToolbarTextItem(stringResource(Res.string.copy), i++, onCopy)
            ToolbarTextItem(stringResource(Res.string.edoverlay_cut), i++, onCut)
        }
        ToolbarTextItem(stringResource(Res.string.edoverlay_paste), i++, onPaste)
        if (onPasteHistory != null) {
            ToolbarIconItem(CaIcons.clock, stringResource(Res.string.paste_history_title), i++, MaterialTheme.colorScheme.onSurfaceVariant, onPasteHistory)
        }
        ToolbarTextItem(stringResource(Res.string.edoverlay_select_all), i++, onSelectAll)
        if (onMenu != null || onDocs != null || onOccurrences != null || onColumn != null) ToolbarDivider()
        if (onColumn != null) {
            ToolbarIconItem(CaIcons.layers, stringResource(Res.string.edoverlay_column_selection), i++, MaterialTheme.colorScheme.onSurfaceVariant, onColumn)
        }
        if (onOccurrences != null) {
            ToolbarIconItem(CaIcons.layers, stringResource(Res.string.edoverlay_select_occurrences), i++, MaterialTheme.colorScheme.onSurfaceVariant, onOccurrences)
        }
        // Quick documentation for the symbol under the caret (the touch path for Ctrl-Q).
        if (onDocs != null) {
            ToolbarIconItem(CaIcons.info, stringResource(Res.string.edoverlay_quick_documentation), i++, MaterialTheme.colorScheme.onSurfaceVariant, onDocs)
        }
        // The unified editor context menu — Go to / Quick fixes / Intentions (the long-press actions menu).
        if (onMenu != null) {
            ToolbarIconItem(CaIcons.ellipsis, stringResource(Res.string.ctxmenu_actions), i++, MaterialTheme.colorScheme.onSurfaceVariant, onMenu)
        }
    }
}

@Composable
private fun ToolbarTextItem(label: String, index: Int, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .toolbarItemEntrance(index)
            .pressScale(interaction)
            .clip(RoundedCornerShape(Ca.radius.xs))
            .background(if (pressed) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable(interaction, indication = null, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (pressed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun ToolbarIconItem(icon: ImageVector, description: String, index: Int, tint: Color, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier
            .toolbarItemEntrance(index)
            .pressScale(interaction)
            .clip(RoundedCornerShape(Ca.radius.xs))
            .background(if (pressed) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable(interaction, indication = null, onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, Modifier.size(16.dp), tint = if (pressed) MaterialTheme.colorScheme.primary else tint)
    }
}

/** A thin vertical rule separating the clipboard actions from the utility (docs / quick-fix) icons. */
@Composable
private fun ToolbarDivider() {
    Box(Modifier.padding(horizontal = 3.dp).width(1.dp).height(18.dp).background(MaterialTheme.colorScheme.outlineVariant))
}

/** Per-item cascade: fade + a slight rise, delayed by [index] steps, so the items flow in left-to-right. */
@Composable
private fun Modifier.toolbarItemEntrance(index: Int): Modifier {
    var appeared by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (index > 0) delay(index.toLong() * ToolbarItemStaggerMs)
        appeared = true
    }
    val progress by animateFloatAsState(
        targetValue = if (appeared) 1f else 0f,
        animationSpec = tween(durationMillis = Motion.FAST, easing = Motion.quiet),
        label = "toolbarItem",
    )
    return this.graphicsLayer {
        alpha = progress
        translationY = (1f - progress) * 5.dp.toPx()
    }
}

// ---- popup positioning ----

/** Floor for the list so it stays usable (≈1.5 rows) even when the caret is near the pane's bottom. */
internal val MinListHeight = 64.dp

/** Below this much room under the caret line, the completion list goes above the line when there is more room
 *  there (about three and a half rows). */
internal val ComfortableListHeight = 160.dp

/** Generous ceiling for the list: it otherwise fills the room below the caret (re-expanding as the user
 *  scrolls), so this only keeps it sane on a tall desktop window. */
internal val MaxListHeight = 560.dp

/**
 * Positions the completion popup just below the caret line and clamps it horizontally so it never
 * overflows the window. [anchorX]/[lineBottom] are in the editor pane's coordinate space.
 */
internal class CompletionPopupPositionProvider(
    private val anchorX: Int,
    private val lineBottom: Int,
    private val gapPx: Int,
    private val marginPx: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
        val x = (anchorBounds.left + anchorX).coerceIn(marginPx, maxX)
        val y = anchorBounds.top + lineBottom + gapPx
        return IntOffset(x, y)
    }
}

/**
 * Places this overlay under a line of the editor pane, its left edge at the anchor's x, in the pane's own window
 * rather than as a `Popup` (see [aboveLineInPane] for why). Used for the completion list, the overlay that is up
 * most often: as a popup it kept the main thread waking at the display's frame rate for as long as it showed.
 *
 * [anchor] gives the anchor's x and the top of its line in pane coordinates, read in the placement phase so a
 * scroll moves the list without recomposing it. The left edge is kept at or right of [minX] (the gutter) and
 * [marginPx] inside the pane. When the list does not fit below the line it goes above it if there is more room
 * there, and it is always kept inside the pane.
 */
internal fun Modifier.belowLineInPane(
    anchor: () -> Pair<Float, Float>,
    lineHeightPx: Float,
    gapPx: Int,
    marginPx: Int,
    minX: Int = 0,
): Modifier = layout { measurable, constraints ->
    val overlay = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
    layout(overlay.width, overlay.height) {
        val (x, lineTop) = anchor()
        val paneWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
        val paneHeight = if (constraints.hasBoundedHeight) constraints.maxHeight else Int.MAX_VALUE
        overlay.place(
            belowLinePlacement(x, lineTop, lineHeightPx, gapPx, marginPx, minX, overlay.width, overlay.height, paneWidth, paneHeight),
        )
    }
}

/** Where [belowLineInPane] puts a [width]x[height] overlay for an anchor at [x] on the line whose top is [lineTop]. */
internal fun belowLinePlacement(
    x: Float, lineTop: Float, lineHeightPx: Float, gapPx: Int, marginPx: Int, minX: Int,
    width: Int, height: Int, paneWidth: Int, paneHeight: Int,
): IntOffset {
    val left = x.roundToInt().coerceAtLeast(minX)
        .coerceIn(marginPx, (paneWidth - width - marginPx).coerceAtLeast(marginPx))
    val below = (lineTop + lineHeightPx).roundToInt() + gapPx
    val roomAbove = lineTop.roundToInt() - gapPx
    val top = when {
        below + height <= paneHeight -> below
        roomAbove > paneHeight - below -> roomAbove - height
        else -> below
    }
    return IntOffset(left, top.coerceIn(0, (paneHeight - height).coerceAtLeast(0)))
}

/**
 * Places this overlay centered on an anchor in the editor pane, just above a line, in the pane's own window
 * rather than as a `Popup`.
 *
 * An Android `Popup` re-reads its position on screen every frame for as long as it is shown. The overlays
 * placed this way (the lightbulb, signature help, the selection toolbar, the literal chip) stay up while the
 * user reads or thinks, and as popups they kept the main thread waking at the display's frame rate with
 * nothing on screen changing.
 *
 * [anchor] gives the anchor's x and the top of its line in pane coordinates. It is read in the placement
 * phase, so a scroll moves the overlay without recomposing it. [liftPx] raises the overlay further, to stack
 * it above another one anchored on the same line. The pane clips, so when the overlay does not fit above the
 * line it goes below it instead, [belowGapPx] under the line's bottom, and it is always kept inside the pane.
 */
internal fun Modifier.aboveLineInPane(
    anchor: () -> Pair<Float, Float>,
    lineHeightPx: Float,
    gapPx: Int,
    minX: Int = 0,
    liftPx: Int = 0,
    belowGapPx: Int = gapPx,
): Modifier = layout { measurable, constraints ->
    val overlay = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
    layout(overlay.width, overlay.height) {
        val (x, lineTop) = anchor()
        val paneWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
        val paneHeight = if (constraints.hasBoundedHeight) constraints.maxHeight else Int.MAX_VALUE
        val left = (x.roundToInt().coerceAtLeast(minX) - overlay.width / 2)
            .coerceIn(0, (paneWidth - overlay.width).coerceAtLeast(0))
        val above = lineTop.roundToInt() - liftPx - gapPx - overlay.height
        val top = if (above >= 0) above else (lineTop + lineHeightPx).roundToInt() + belowGapPx
        overlay.place(left, top.coerceAtMost((paneHeight - overlay.height).coerceAtLeast(0)))
    }
}
