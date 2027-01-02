package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.OutlinedCard
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiProjectTemplate
import dev.ide.ui.backend.UiSdkPackage
import dev.ide.ui.backend.UiTemplateParam
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.create_card_options
import dev.ide.ui.generated.resources.create_card_project
import dev.ide.ui.generated.resources.create_card_project_hint
import dev.ide.ui.generated.resources.create_download_note
import dev.ide.ui.generated.resources.create_download_note_sized
import dev.ide.ui.generated.resources.create_download_option
import dev.ide.ui.generated.resources.create_name_hint
import dev.ide.ui.generated.resources.create_package_hint
import dev.ide.ui.generated.resources.package_name
import dev.ide.ui.generated.resources.project_name
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.platform.touchInput
import dev.ide.ui.theme.Symbol
import org.jetbrains.compose.resources.stringResource

/**
 * One step of the Create-Project flow. The first asks for the project's name and package, with the cards
 * that belong beside them; each other step is one of the template's sections. What goes in a step is the
 * template's to say; how a parameter is shown follows from what it is, so a template adds a field without
 * the form learning about it:
 *
 *  - text: a field with what it is for under it;
 *  - a switch: its label and what turning it on does, with the switch at the end of the row;
 *  - a choice: on a scale (an app's API levels) a strip of the levels to pick one from, otherwise a
 *    segmented row for two or three short options, a list of radio rows for a handful, and a menu beyond that.
 */
@Composable
internal fun ColumnScope.CreateProjectStep(template: UiProjectTemplate, state: CreateProjectFormState, step: FormStep) {
    StepHeading(
        step.title ?: stringResource(Res.string.create_card_project),
        if (step.project) stringResource(Res.string.create_card_project_hint) else step.description,
    )
    if (step.project) {
        PlainCard {
            FormTextField(
                label = stringResource(Res.string.project_name), value = state.name, placeholder = "MyProject",
                help = stringResource(Res.string.create_name_hint), onChange = state::updateName,
            )
            if (template.usesPackageName) {
                FormTextField(
                    label = stringResource(Res.string.package_name), value = state.packageName, placeholder = "com.example.app",
                    help = stringResource(Res.string.create_package_hint), onChange = state::updatePackage,
                )
            }
        }
        step.cards.forEach { card -> ParameterCard(card, state) }
    } else {
        step.cards.forEach { card ->
            if (card.scale) {
                // Each level is a card of its own: its name, what it decides, and the scale to pick it on.
                card.parameters.forEach { param ->
                    if (param is UiTemplateParam.Choice) LevelCard(param, state) else PlainCard { ParameterControl(param, state, bare = false) }
                }
            } else {
                // The step's heading already says what these are, so the card has none.
                PlainCard {
                    card.parameters.forEach { ParameterControl(it, state, bare = false) }
                    card.parameters.filterIsInstance<UiTemplateParam.Choice>().mapNotNull { state.selected(it)?.download }
                        .distinctBy { it.path }.forEach { DownloadNote(it) }
                }
            }
        }
    }
}

/** What a step asks for, above its cards. */
@Composable
private fun StepHeading(title: String, description: String?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge)
        description?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium) }
    }
}

/** [ConfigCard] without a heading, for a step whose own heading already names what is in it. */
@Composable
private fun PlainCard(content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(CardPadding), verticalArrangement = Arrangement.spacedBy(14.dp), content = content)
    }
}

/** The inset of a card's content, which a level strip reaches past to run edge to edge. */
private val CardPadding = 20.dp

/** A card on the first step, beside the project's name. */
@Composable
private fun ParameterCard(card: FormCard, state: CreateProjectFormState) {
    // A card holding one parameter under its own name is that parameter: its label is the heading and its
    // help the line under it, so neither is said twice.
    val only = card.parameters.singleOrNull()?.takeIf { card.title == null || card.title == it.label }
    val title = card.title ?: only?.label ?: stringResource(Res.string.create_card_options)
    val hint = card.description ?: only?.help
    ConfigCard(title, hint) {
        card.parameters.forEach { ParameterControl(it, state, bare = it === only) }
        card.parameters.filterIsInstance<UiTemplateParam.Choice>().mapNotNull { state.selected(it)?.download }
            .distinctBy { it.path }.forEach { DownloadNote(it) }
    }
}

/** One parameter inside a card. [bare] leaves out its label and help, which the card's heading already gave. */
@Composable
private fun ParameterControl(param: UiTemplateParam, state: CreateProjectFormState, bare: Boolean) {
    val value = state.paramValues[param.key] ?: defaultValue(param)
    val onChange = { next: String -> state.updateParam(param.key, next) }
    when (param) {
        is UiTemplateParam.Text ->
            FormTextField(param.label, value, param.placeholder, param.help.takeUnless { bare }, onChange)

        is UiTemplateParam.Toggle -> SwitchRow(param, value.toBooleanStrictOrNull() ?: false, bare) { onChange(it.toString()) }

        is UiTemplateParam.Choice -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!bare) FieldLabel(param.label)
            val short = param.options.size <= 3 && param.options.all { it.label.length <= 14 }
            when {
                short -> SegmentedChoice(param, value, onChange)
                param.options.size <= 5 -> RadioChoice(param, value, onChange)
                else -> MenuChoice(param, state, onChange)
            }
            if (!bare) param.help?.let { HelpText(it) }
        }
    }
}

@Composable
private fun FormTextField(label: String, value: String, placeholder: String, help: String?, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        placeholder = placeholder.takeIf { it.isNotBlank() }?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        supportingText = help?.let { { Text(it) } },
        singleLine = true,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** A switch with what it turns on said beside it; the whole row toggles, so the target is not just the thumb. */
@Composable
private fun SwitchRow(param: UiTemplateParam.Toggle, on: Boolean, bare: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
            .toggleable(value = on, role = Role.Switch, onValueChange = onChange)
            .defaultMinSize(minHeight = if (touchInput) 48.dp else 40.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (!bare) {
                Text(param.label, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)
                param.help?.let { HelpText(it) }
            }
        }
        // The row carries the state and the action; the switch only shows them.
        Switch(checked = on, onCheckedChange = null)
    }
}

@Composable
private fun SegmentedChoice(param: UiTemplateParam.Choice, value: String, onChange: (String) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        param.options.forEachIndexed { i, option ->
            SegmentedButton(
                selected = option.value == value,
                onClick = { onChange(option.value) },
                shape = SegmentedButtonDefaults.itemShape(i, param.options.size),
                icon = {},
                label = { Text(option.label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

/** A handful of options with too much to say for a segment each: one row apiece, all of them in view. */
@Composable
private fun RadioChoice(param: UiTemplateParam.Choice, value: String, onChange: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        param.options.forEach { option ->
            val selected = option.value == value
            Row(
                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
                    .selectable(selected = selected, role = Role.RadioButton, onClick = { onChange(option.value) })
                    .defaultMinSize(minHeight = if (touchInput) 48.dp else 40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RadioButton(selected = selected, onClick = null)
                Text(option.label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)
                option.download?.let { DownloadBadge(it) }
            }
        }
    }
}

/** Many options: the picked one in a field that opens the rest as a menu. */
@Composable
private fun MenuChoice(param: UiTemplateParam.Choice, state: CreateProjectFormState, onChange: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val picked = state.selected(param)
    Box(Modifier.fillMaxWidth()) {
        Surface(
            onClick = { open = true },
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    picked?.label ?: "—", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Symbol(CaSymbols.arrowDropDown, null, size = 24.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        OptionsMenu(param, picked, open, onDismiss = { open = false }, onChange)
    }
}

/**
 * One level of a scale (an app's minimum or target API level) as a card: what the level is, what it decides,
 * the levels to pick from, and what picking one that is not installed will download.
 */
@Composable
private fun LevelCard(param: UiTemplateParam.Choice, state: CreateProjectFormState) {
    val picked = state.selected(param)
    val onPick = { value: String -> state.updateParam(param.key, value) }
    ConfigCard(param.label, param.help) {
        LevelStrip(param, picked, onPick)
        picked?.download?.let { DownloadNote(it) }
    }
}

/** A level's label in its two parts: "API 36 · Android 16" is the number "36" and the name "Android 16". */
private fun levelParts(option: UiTemplateParam.Choice.Option): Pair<String, String?> {
    val head = option.label.substringBefore(" · ")
    return head.substringAfterLast(' ') to option.label.substringAfter(" · ", "").ifEmpty { null }
}

/**
 * The levels as a strip of tiles that scrolls sideways, the picked one filled: every level is in reach with
 * one swipe and the ones either side of the pick are in view, which a menu hides until it is opened.
 */
@Composable
private fun LevelStrip(param: UiTemplateParam.Choice, picked: UiTemplateParam.Choice.Option?, onPick: (String) -> Unit) {
    val index = param.options.indexOfFirst { it.value == picked?.value }.coerceAtLeast(0)
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (index - 2).coerceAtLeast(0))
    LaunchedEffect(index) {
        // A pick the strip did not make itself (a default that arrived late) may be out of view.
        val info = list.layoutInfo
        val inView = info.visibleItemsInfo.any { it.index == index && it.offset >= 0 && it.offset + it.size <= info.viewportEndOffset }
        if (!inView) list.animateScrollToItem((index - 2).coerceAtLeast(0))
    }
    LazyRow(
        // Past the card's own inset on both sides, so a tile cut off at the card's edge says there are more.
        Modifier.bleed(CardPadding).selectableGroup(),
        state = list,
        contentPadding = PaddingValues(horizontal = CardPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(param.options.size, key = { param.options[it].value }) { i ->
            val option = param.options[i]
            LevelTile(option, selected = option.value == picked?.value) { onPick(option.value) }
        }
    }
}

@Composable
private fun LevelTile(option: UiTemplateParam.Choice.Option, selected: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val (number, name) = levelParts(option)
    val fg = if (selected) c.onPrimaryContainer else c.onSurface
    Box(
        Modifier.width(84.dp).clip(MaterialTheme.shapes.medium)
            .background(if (selected) c.primaryContainer else c.surfaceContainerHigh)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = option.label },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(vertical = 12.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(number, color = fg, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(
                name ?: option.label, color = if (selected) fg else c.onSurfaceVariant,
                style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
            )
        }
        // In the corner, out of the name's way: this level's platform is not on the device yet.
        if (option.download != null) {
            Icon(
                CaIcons.download, null, Modifier.align(Alignment.TopEnd).padding(6.dp).size(14.dp),
                tint = if (selected) fg else c.primary,
            )
        }
    }
}

/** Lays a child out [by] wider than its parent on each side, to run it through the parent's padding. */
private fun Modifier.bleed(by: Dp): Modifier = layout { measurable, constraints ->
    val extra = by.roundToPx() * 2
    val width = constraints.maxWidth + extra
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-by.roundToPx(), 0) }
}

/** A choice's options as a menu: the picked one checked, and one that needs a download saying so with its size. */
@Composable
private fun OptionsMenu(
    param: UiTemplateParam.Choice, picked: UiTemplateParam.Choice.Option?, open: Boolean,
    onDismiss: () -> Unit, onPick: (String) -> Unit,
) {
    DropdownMenu(expanded = open, onDismissRequest = onDismiss) {
        param.options.forEach { option ->
            DropdownMenuItem(
                text = { Text(option.label) },
                trailingIcon = when {
                    option.download != null -> ({ DownloadBadge(option.download!!) })
                    option.value == picked?.value -> ({ Icon(CaIcons.check, null, Modifier.size(18.dp)) })
                    else -> null
                },
                onClick = { onDismiss(); onPick(option.value) },
            )
        }
    }
}

/** "Download · 68 MB" beside an option the device does not have what it needs for. */
@Composable
private fun DownloadBadge(pkg: UiSdkPackage) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(CaIcons.download, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
        Text(
            downloadSize(pkg.sizeBytes).ifEmpty { stringResource(Res.string.create_download_option) },
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium, maxLines = 1,
        )
    }
}

/** Under the pickers once an option that needs a download is picked: what will be fetched, when, and how big. */
@Composable
private fun DownloadNote(pkg: UiSdkPackage) {
    val size = downloadSize(pkg.sizeBytes)
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.10f), MaterialTheme.shapes.small).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(CaIcons.download, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
        Text(
            if (size.isEmpty()) stringResource(Res.string.create_download_note, pkg.displayName)
            else stringResource(Res.string.create_download_note_sized, pkg.displayName, size),
            color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
}

@Composable
private fun HelpText(text: String) {
    Text(text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall)
}

/** "68 MB", "< 1 MB", or empty when the size is unknown. */
internal fun downloadSize(bytes: Long): String = when {
    bytes <= 0 -> ""
    bytes < 1_048_576 -> "< 1 MB"
    else -> "${bytes / 1_048_576} MB"
}
