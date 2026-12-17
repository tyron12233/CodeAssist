package dev.ide.ui.editor

import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.ide.ui.icons.actionIcon
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiAction
import dev.ide.ui.backend.UiMenuNode
import dev.ide.ui.backend.UiMenuGroup
import dev.ide.ui.backend.UiActionItem
import dev.ide.ui.backend.UiActionKind
import dev.ide.ui.backend.UiNavKind
import dev.ide.ui.backend.UiNavOption
import dev.ide.ui.backend.UiNavTarget
import dev.ide.ui.backend.UiRenameTarget
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.codeaction_quick_fixes
import dev.ide.ui.generated.resources.ctxmenu_actions
import dev.ide.ui.generated.resources.ctxmenu_intentions
import dev.ide.ui.generated.resources.edoverlay_rename_kind
import dev.ide.ui.generated.resources.nav_callers
import dev.ide.ui.generated.resources.nav_change_signature
import dev.ide.ui.generated.resources.nav_declaration
import dev.ide.ui.generated.resources.nav_quick_definition
import dev.ide.ui.generated.resources.nav_go_to
import dev.ide.ui.generated.resources.nav_implementations
import dev.ide.ui.generated.resources.nav_none
import dev.ide.ui.generated.resources.nav_refactor
import dev.ide.ui.generated.resources.nav_related
import dev.ide.ui.generated.resources.nav_super
import dev.ide.ui.generated.resources.nav_type_declaration
import dev.ide.ui.generated.resources.nav_type_hierarchy
import dev.ide.ui.generated.resources.nav_usages
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import org.jetbrains.compose.resources.stringResource
import dev.ide.ui.theme.eyebrow

/**
 * The editor context menu's state: the action [Menu] (only the navigation actions applicable at the caret,
 * shown alongside the caret's quick-fixes / intentions, plus Rename when the caret is on a [rename]able
 * symbol), or the [Results] of one nav action — a target picker, or (empty) a "nothing found" note.
 */
sealed interface NavMenuState {
    data class Menu(val options: List<UiNavOption>, val rename: UiRenameTarget? = null) : NavMenuState
    data class Results(val targets: List<UiNavTarget>) : NavMenuState
}

/**
 * The unified editor context menu — a floating opaque dropdown (styled like [CodeActionsMenu]) anchored under
 * the caret, hosted in a `Popup` by [CodeEditor]. In [NavMenuState.Menu] it lists, in labeled sections that
 * appear only when non-empty: **Go to** (the applicable navigation actions), **Quick fixes**, and
 * **Intentions** (the caret's [actions]). Picking a nav action navigates (single target) or flips to
 * [NavMenuState.Results] (a target picker); picking a code action applies it via [onAction]. Pure UI over the
 * neutral DTOs.
 */
@Composable
fun NavMenu(
    state: NavMenuState,
    actions: List<UiAction>,
    width: Dp,
    onOption: (UiNavOption) -> Unit,
    onAction: (UiAction) -> Unit,
    onPick: (UiNavTarget) -> Unit,
    /** The plugin action tree for this caret (groups render as expandable submenus). */
    menu: UiMenuGroup = UiMenuGroup(),
    onMenuAction: (UiActionItem) -> Unit = {},
    /** Start renaming the caret's symbol (offered when [NavMenuState.Menu.rename] is set). */
    onRename: () -> Unit = {},
    /** Show the declaration's source in place (offered beside a resolved Declaration). */
    onQuickDefinition: () -> Unit = {},
    /** Open Change Signature (offered beside Rename on a function). */
    onChangeSignature: () -> Unit = {},
) {
    Column(
        Modifier.width(width)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.md))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.md)),
    ) {
        when (state) {
            is NavMenuState.Menu -> {
                val quickFixes = actions.filter { it.kind == UiActionKind.QUICK_FIX }
                // Plugin-tier entries (those carrying an actionId) are rendered from [menu] instead, where
                // their groups survive as submenus. Listing them here too would double every one of them.
                val intentions = actions.filter { it.kind != UiActionKind.QUICK_FIX && it.actionId == null }
                if (state.options.isEmpty() && state.rename == null && quickFixes.isEmpty() && intentions.isEmpty() && menu.items.isEmpty()) {
                    NothingFound()
                } else {
                    Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                        if (state.options.isNotEmpty()) {
                            SectionHeader(stringResource(Res.string.nav_go_to))
                            state.options.forEach { opt -> MenuRow(navIcon(opt.kind), navLabel(opt.kind)) { onOption(opt) } }
                            if (state.options.any { it.kind == UiNavKind.DECLARATION && it.targets.isNotEmpty() }) {
                                MenuRow(CaIcons.eye, stringResource(Res.string.nav_quick_definition)) { onQuickDefinition() }
                            }
                        }
                        state.rename?.let { r ->
                            SectionHeader(stringResource(Res.string.nav_refactor))
                            MenuRow(CaIcons.docText, stringResource(Res.string.edoverlay_rename_kind, r.kind)) { onRename() }
                            if (r.kind == "function") {
                                MenuRow(CaIcons.code, stringResource(Res.string.nav_change_signature)) { onChangeSignature() }
                            }
                        }
                        if (quickFixes.isNotEmpty()) {
                            SectionHeader(stringResource(Res.string.codeaction_quick_fixes))
                            quickFixes.forEach { a -> MenuRow(CaIcons.gear, a.title) { onAction(a) } }
                        }
                        if (intentions.isNotEmpty()) {
                            SectionHeader(stringResource(Res.string.ctxmenu_intentions))
                            intentions.forEach { a -> MenuRow(CaIcons.lightbulb, a.title) { onAction(a) } }
                        }
                        if (menu.items.isNotEmpty()) {
                            SectionHeader(stringResource(Res.string.ctxmenu_actions))
                            MenuNodes(menu.items, depth = 0, onMenuAction = onMenuAction)
                        }
                    }
                }
            }

            is NavMenuState.Results ->
                if (state.targets.isEmpty()) NothingFound()
                else LazyColumn(Modifier.heightIn(max = 280.dp)) {
                    items(state.targets) { t -> MenuRow(iconForKind(t.kind), t.label) { onPick(t) } }
                }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text.uppercase(), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.eyebrow, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 2.dp),
    )
}

@Composable
private fun NothingFound() {
    Text(
        stringResource(Res.string.nav_none), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
    )
}

@Composable
private fun MenuRow(
    icon: ImageVector,
    label: String,
    indent: Int = 0,
    enabled: Boolean = true,
    trailing: ImageVector? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val fg = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        pressed -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        Modifier.fillMaxWidth().height(40.dp)
            .background(if (pressed && enabled) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable(interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(start = 12.dp + (indent * 16).dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, Modifier.size(16.dp), tint = fg)
        Text(
            label,
            color = if (enabled) MaterialTheme.colorScheme.onSurface
            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            style = Ide.type.code,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (trailing != null) {
            Spacer(Modifier.weight(1f))
            Icon(trailing, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.outline)
        }
    }
}

@Composable
private fun navLabel(kind: UiNavKind): String = when (kind) {
    UiNavKind.DECLARATION -> stringResource(Res.string.nav_declaration)
    UiNavKind.IMPLEMENTATION -> stringResource(Res.string.nav_implementations)
    UiNavKind.TYPE_DECLARATION -> stringResource(Res.string.nav_type_declaration)
    UiNavKind.SUPER -> stringResource(Res.string.nav_super)
    UiNavKind.USAGES -> stringResource(Res.string.nav_usages)
    UiNavKind.CALLERS -> stringResource(Res.string.nav_callers)
    UiNavKind.TYPE_HIERARCHY -> stringResource(Res.string.nav_type_hierarchy)
    UiNavKind.RELATED -> stringResource(Res.string.nav_related)
}

private fun navIcon(kind: UiNavKind): ImageVector = when (kind) {
    UiNavKind.DECLARATION -> CaIcons.code
    UiNavKind.IMPLEMENTATION -> CaIcons.layers
    UiNavKind.TYPE_DECLARATION -> CaIcons.box
    UiNavKind.SUPER -> CaIcons.pin
    UiNavKind.USAGES -> CaIcons.search
    UiNavKind.CALLERS -> CaIcons.layers
    UiNavKind.TYPE_HIERARCHY -> CaIcons.layers
    UiNavKind.RELATED -> CaIcons.file
}

/** An icon for a nav target's [kind] hint (a lowercase symbol/declaration kind from the backend). */
private fun iconForKind(kind: String): ImageVector = when (kind) {
    "class", "interface", "object", "enum_class", "annotation_class" -> CaIcons.layers
    "method", "fun", "function", "constructor" -> CaIcons.code
    "field", "property", "val", "var" -> CaIcons.code
    "resource" -> CaIcons.resources
    "usage" -> CaIcons.search // one place a resource is referenced (the label carries file:line and the line)
    "file" -> CaIcons.file // a related file (a layout, or a class that inflates one)
    "library" -> CaIcons.box // a compiled library class (opens read-only: decompiled / attached source)
    else -> CaIcons.dot
}

/**
 * Render a resolved action tree. A submenu expands in place rather than opening a nested popup: this menu
 * is reachable by touch (the selection toolbar's overflow), where a fly-out submenu is hard to hit, and
 * inline expansion keeps every row a full-width tap target.
 */
@Composable
private fun MenuNodes(items: List<UiMenuNode>, depth: Int, onMenuAction: (UiActionItem) -> Unit) {
    for ((index, node) in items.withIndex()) {
        when (node) {
            is UiMenuNode.Item -> MenuRow(
                icon = actionIcon(node.action.iconId),
                label = node.action.text,
                indent = depth,
                enabled = node.action.enabled,
            ) { if (node.action.enabled) onMenuAction(node.action) }

            is UiMenuNode.Submenu -> {
                // Keyed on the label AND position so two same-named submenus keep separate open state.
                var expanded by remember(depth, index, node.text) { mutableStateOf(false) }
                MenuRow(
                    icon = actionIcon(node.iconId),
                    label = node.text,
                    indent = depth,
                    trailing = if (expanded) CaIcons.chevronDown else CaIcons.chevronRight,
                ) { expanded = !expanded }
                if (expanded) MenuNodes(node.items, depth + 1, onMenuAction)
            }

            UiMenuNode.Separator -> MenuDivider()
        }
    }
}

@Composable
private fun MenuDivider() {
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)
            .height(1.dp).background(MaterialTheme.colorScheme.outlineVariant),
    )
}
