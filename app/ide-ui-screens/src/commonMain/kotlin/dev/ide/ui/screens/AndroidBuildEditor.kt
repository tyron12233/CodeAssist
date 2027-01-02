package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiKeystore
import dev.ide.ui.backend.UiMissingPlatform
import dev.ide.ui.backend.UiSigningAssignment
import dev.ide.ui.editor.CodeLanguage
import dev.ide.ui.editor.highlight
import dev.ide.ui.generated.resources.*
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.theme.Ide
import dev.ide.ui.theme.Symbol
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * The edit in progress on a module's Android configuration: what was loaded, what it is now, and what is wrong
 * with it. One instance per open module, shared by the App, Build and Advanced pages, so an edit on one page is
 * still there on the next and the save bar under all of them speaks for the lot.
 */
@Stable
internal class AndroidDraft(initial: AndroidConfig) {
    /** The configuration as loaded (or last saved): what Discard returns to. */
    var baseline: AndroidConfig by mutableStateOf(initial)
        private set

    var value: AndroidConfig by mutableStateOf(initial)
        private set

    val dirty: Boolean get() = value != baseline

    val issues: List<ConfigIssue> by derivedStateOf { AndroidConfigRules.validate(value) }

    /** Problems that would make the build fail or the file unreadable; a save waits for them to be fixed. */
    val blocking: List<ConfigIssue> get() = issues.filter { it.problem.blocksSave }

    fun update(change: (AndroidConfig) -> AndroidConfig) { value = change(value) }

    fun discard() { value = baseline }

    /** A fresh load arrived (after a save, or a change made elsewhere): start again from it. */
    fun reset(loaded: AndroidConfig) {
        baseline = loaded
        value = loaded
    }

    fun issuesIn(area: ConfigArea, owner: String = ""): List<ConfigIssue> = issues.filter { it.area == area && it.owner == owner }
}

// ---- App page: identity, SDK levels, version ---------------------------------------------------------

internal fun LazyListScope.androidAppSections(
    draft: AndroidDraft, missingPlatform: UiMissingPlatform?, platformDownload: PlatformDownloadState,
    codeFont: FontFamily, twoColumn: Boolean,
) {
    // The version first: it is the one thing here that changes with every release, and the rest is set once.
    item(SettingAnchor.VERSION) { VersionCard(draft, codeFont, twoColumn) }
    item(SettingAnchor.SDK) { SdkLevelsCard(draft, missingPlatform, platformDownload, twoColumn) }
    item(SettingAnchor.IDENTITY) { IdentityCard(draft, codeFont) }
}

@Composable
private fun IdentityCard(draft: AndroidDraft, codeFont: FontFamily) {
    val c = draft.value
    ConfigCard(stringResource(Res.string.modcfg_identity_title), stringResource(Res.string.modcfg_identity_hint)) {
        if (c.isApplication) {
            HintedField(
                label = stringResource(Res.string.modcfg_application_id),
                hint = stringResource(Res.string.modcfg_application_id_hint),
                value = c.applicationId,
                placeholder = c.namespace,
                codeFont = codeFont,
                error = draft.problemText(ConfigArea.IDENTITY, ConfigProblem.APPLICATION_ID_INVALID),
            ) { v -> draft.update { it.copy(applicationId = v.trim()) } }
        }
        HintedField(
            label = stringResource(Res.string.modcfg_namespace),
            hint = stringResource(Res.string.modcfg_namespace_hint),
            value = c.namespace,
            codeFont = codeFont,
            error = draft.problemText(ConfigArea.IDENTITY, ConfigProblem.NAMESPACE_INVALID),
        ) { v -> draft.update { it.copy(namespace = v.trim()) } }
    }
}

@Composable
private fun SdkLevelsCard(draft: AndroidDraft, missingPlatform: UiMissingPlatform?, platformDownload: PlatformDownloadState, twoColumn: Boolean) {
    val c = draft.value
    ConfigCard(stringResource(Res.string.modcfg_sdk_title), stringResource(Res.string.modcfg_sdk_hint)) {
        val min = @Composable { m: Modifier ->
            SdkPicker(stringResource(Res.string.modcfg_min_sdk), stringResource(Res.string.modcfg_min_sdk_hint).takeIf { twoColumn }, c.minSdk, m) { v -> draft.update { it.copy(minSdk = v) } }
        }
        val target = @Composable { m: Modifier ->
            SdkPicker(stringResource(Res.string.modcfg_target_sdk), stringResource(Res.string.modcfg_target_sdk_hint).takeIf { twoColumn }, c.targetSdk, m) { v -> draft.update { it.copy(targetSdk = v) } }
        }
        val compile = @Composable { m: Modifier ->
            SdkPicker(stringResource(Res.string.modcfg_compile_sdk), stringResource(Res.string.modcfg_compile_sdk_hint).takeIf { twoColumn }, c.compileSdk, m) { v -> draft.update { it.copy(compileSdk = v) } }
        }
        // Side by side even on a phone: three levels read as one statement (from, tested on, built with), and
        // stacked they pushed everything else on the page below the fold.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (twoColumn) 16.dp else 8.dp)) {
            min(Modifier.weight(1f)); target(Modifier.weight(1f)); compile(Modifier.weight(1f))
        }
        draft.issuesIn(ConfigArea.SDK).forEach { ProblemLine(it) }
        missingPlatform?.let {
            ProblemLine(stringResource(Res.string.modcfg_platform_missing, it.compileSdk, it.usedLevel), blocking = true)
            MissingPlatformDownload(it.compileSdk, platformDownload)
        }
    }
}

/** One API level as a menu: the level, and the Android release it is. */
@Composable
private fun SdkPicker(label: String, hint: String?, level: Int, modifier: Modifier, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        Box {
            Surface(
                onClick = { open = true },
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.padding(start = 12.dp, end = 2.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (level > 0) level.toString() else "—", color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)
                        Text(sdkVersionLabel(level), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Symbol(CaSymbols.arrowDropDown, null, size = 24.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                AndroidVersions.choices(level).forEach { api ->
                    DropdownMenuItem(
                        text = { Text("$api  ·  ${sdkVersionLabel(api)}") },
                        trailingIcon = if (api == level) ({ Icon(CaIcons.check, null, Modifier.size(18.dp)) }) else null,
                        onClick = { open = false; onPick(api) },
                    )
                }
            }
        }
        hint?.let { Text(it, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun sdkVersionLabel(api: Int): String =
    AndroidVersions.name(api)?.let { stringResource(Res.string.modcfg_android_version, it) } ?: stringResource(Res.string.modcfg_android_api, api)

@Composable
private fun VersionCard(draft: AndroidDraft, codeFont: FontFamily, twoColumn: Boolean) {
    val c = draft.value
    ConfigCard(stringResource(Res.string.modcfg_version_title), stringResource(Res.string.modcfg_version_hint)) {
        val code = @Composable { m: Modifier ->
            Column(m, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = if (c.versionCode > 0) c.versionCode.toString() else "",
                        onValueChange = { t -> draft.update { it.copy(versionCode = t.filter(Char::isDigit).take(10).toLongOrNull()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0) } },
                        label = { Text(stringResource(Res.string.modcfg_version_code)) },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont),
                        isError = draft.issuesIn(ConfigArea.VERSION).any { it.problem == ConfigProblem.VERSION_CODE_RANGE },
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.weight(1f),
                    )
                    // The one edit made on every release, so it is one tap rather than select-all-and-retype.
                    FilledTonalIconButton(onClick = { draft.update { it.copy(versionCode = (it.versionCode + 1).coerceAtMost(AndroidConfigRules.MAX_VERSION_CODE)) } }) {
                        Icon(CaIcons.plus, stringResource(Res.string.modcfg_version_code_bump))
                    }
                }
                Text(stringResource(Res.string.modcfg_version_code_hint), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall)
            }
        }
        val name = @Composable { m: Modifier ->
            HintedField(
                label = stringResource(Res.string.modcfg_version_name),
                hint = stringResource(Res.string.modcfg_version_name_hint),
                value = c.versionName,
                codeFont = codeFont,
                modifier = m,
                error = draft.problemText(ConfigArea.VERSION, ConfigProblem.VERSION_NAME_EMPTY),
            ) { v -> draft.update { it.copy(versionName = v) } }
        }
        if (twoColumn) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) { code(Modifier.weight(1f)); name(Modifier.weight(1f)) }
        else { code(Modifier.fillMaxWidth()); name(Modifier.fillMaxWidth()) }
        draft.problemText(ConfigArea.VERSION, ConfigProblem.VERSION_CODE_RANGE)?.let { ProblemLine(it, blocking = true) }
    }
}

// ---- Build page: build types, flavors, constants, placeholders -----------------------------------------

/** The signing choices the build-type sheet offers; applied at once, as the Signing controls always were. */
internal class SigningChoices(
    val assignments: List<UiSigningAssignment>,
    val keystores: List<UiKeystore>,
    val busy: Boolean,
    val assign: (buildType: String, keystoreId: String?) -> Unit,
    val openKeystoreManager: () -> Unit,
)

internal fun LazyListScope.androidBuildSections(draft: AndroidDraft, signing: SigningChoices?, backend: IdeBackend, codeFont: FontFamily) {
    item(SettingAnchor.BUILD_TYPES) { BuildTypesCard(draft, signing, codeFont) }
    item(SettingAnchor.FLAVORS) { FlavorsCard(draft, codeFont) }
    item(SettingAnchor.CONSTANTS) { ConstantsCard(draft, backend, codeFont) }
    item(SettingAnchor.PLACEHOLDERS) { PlaceholdersCard(draft, codeFont) }
}

@Composable
private fun BuildTypesCard(draft: AndroidDraft, signing: SigningChoices?, codeFont: FontFamily) {
    val c = draft.value
    // The sheet is addressed by position: a build type being renamed has no stable name to find it by.
    var editing by remember { mutableStateOf<Int?>(null) }
    ConfigCard(stringResource(Res.string.modcfg_build_types_title), stringResource(Res.string.modcfg_build_types_hint)) {
        c.buildTypes.forEachIndexed { i, bt ->
            val signedWith = signing?.assignments?.firstOrNull { it.buildType == bt.name }?.keystoreName
            EntryRow(
                title = bt.name.ifBlank { stringResource(Res.string.modcfg_unnamed) },
                summary = buildTypeSummary(bt, signedWith),
                codeFont = codeFont,
                problem = draft.issues.any { (it.area == ConfigArea.BUILD_TYPES && it.arg == bt.name.trim() && it.problem.blocksSave) || (it.owner == bt.name.trim() && it.owner.isNotEmpty()) },
            ) { editing = i }
        }
        AddButton(stringResource(Res.string.modcfg_add_build_type)) {
            // A new build type starts as a copy of release's shape minus its secrets: not debuggable, not minified.
            draft.update { it.copy(buildTypes = it.buildTypes + BuildTypeConfig(name = uniqueName("staging", it.buildTypes.map { b -> b.name }))) }
            editing = c.buildTypes.size
        }
    }
    val index = editing
    val current = index?.let { draft.value.buildTypes.getOrNull(it) }
    if (index != null && current != null) {
        BuildTypeSheet(
            buildType = current, draft = draft, signing = signing, codeFont = codeFont,
            onChange = { changed -> draft.update { it.copy(buildTypes = it.buildTypes.replaceAt(index, changed)) } },
            onDelete = { editing = null; draft.update { it.copy(buildTypes = it.buildTypes.filterIndexed { j, _ -> j != index }) } },
            onDismiss = { editing = null },
        )
    }
}

@Composable
private fun buildTypeSummary(bt: BuildTypeConfig, signedWith: String?): String = listOfNotNull(
    stringResource(Res.string.modcfg_summary_debuggable).takeIf { bt.debuggable },
    stringResource(if (bt.shrinkResources && bt.minifyEnabled) Res.string.modcfg_summary_minify_shrink else Res.string.modcfg_summary_minify).takeIf { bt.minifyEnabled },
    bt.applicationIdSuffix.takeIf { it.isNotBlank() },
    signedWith?.let { stringResource(Res.string.modcfg_summary_signed, it) },
    constantCount(bt.constants.size),
).joinToString("  ·  ").ifEmpty { stringResource(Res.string.modcfg_summary_plain) }

/** "1 constant" / "3 constants", or null for none: a summary does not mention what is not there. */
@Composable
private fun constantCount(n: Int): String? = when (n) {
    0 -> null
    1 -> stringResource(Res.string.modcfg_summary_constant_one)
    else -> stringResource(Res.string.modcfg_summary_constants, n)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun BuildTypeSheet(
    buildType: BuildTypeConfig,
    draft: AndroidDraft,
    signing: SigningChoices?,
    codeFont: FontFamily,
    onChange: (BuildTypeConfig) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    EditorSheet(stringResource(Res.string.modcfg_build_type_sheet_title, buildType.name), onDismiss) {
        if (!buildType.builtIn) {
            HintedField(
                label = stringResource(Res.string.modcfg_name),
                hint = stringResource(Res.string.modcfg_variant_name_hint),
                value = buildType.name, codeFont = codeFont,
                error = draft.issues.firstOrNull { it.area == ConfigArea.BUILD_TYPES && it.arg == buildType.name.trim() && it.problem.blocksSave }?.let { problemSentence(it) },
            ) { onChange(buildType.copy(name = it.trim())) }
        }
        SwitchRow(stringResource(Res.string.modcfg_debuggable), stringResource(Res.string.modcfg_debuggable_hint), buildType.debuggable) { onChange(buildType.copy(debuggable = it)) }
        SwitchRow(stringResource(Res.string.modcfg_minify), stringResource(Res.string.modcfg_minify_hint), buildType.minifyEnabled) {
            // Shrinking resources reads R8's result, so it cannot outlive minification being switched off.
            onChange(buildType.copy(minifyEnabled = it, shrinkResources = buildType.shrinkResources && it))
        }
        SwitchRow(
            stringResource(Res.string.modcfg_shrink_resources), stringResource(Res.string.modcfg_shrink_resources_hint),
            buildType.shrinkResources, enabled = buildType.minifyEnabled,
        ) { onChange(buildType.copy(shrinkResources = it)) }
        if (buildType.minifyEnabled) {
            SheetSection(stringResource(Res.string.modcfg_keep_rules), stringResource(Res.string.modcfg_keep_rules_hint)) {
                TextListEditor(buildType.proguardFiles, stringResource(Res.string.modcfg_keep_rules_placeholder), codeFont) { onChange(buildType.copy(proguardFiles = it)) }
            }
        }

        // No section at all where the backend offers no signing (nothing to choose from, nothing to explain).
        if (signing != null) SheetSection(stringResource(Res.string.modcfg_signing_title), stringResource(Res.string.modcfg_signing_hint)) {
            val saved = signing.assignments.firstOrNull { it.buildType == buildType.name }
            when {
                // A build type added in this edit is not in the model yet, so there is nothing to assign a key to.
                saved == null ->
                    Text(stringResource(Res.string.modcfg_signing_after_save), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall)
                else -> {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ChoiceChip(stringResource(Res.string.modcfg_debug_default), saved.keystoreId == null, !signing.busy) { signing.assign(buildType.name, null) }
                        signing.keystores.forEach { ks -> ChoiceChip(ks.name, saved.keystoreId == ks.id, !signing.busy) { signing.assign(buildType.name, ks.id) } }
                    }
                    TextButton(onClick = signing.openKeystoreManager) { Text(stringResource(Res.string.modcfg_manage_keystores)) }
                }
            }
        }

        SheetSection(stringResource(Res.string.modcfg_suffixes_title), stringResource(Res.string.modcfg_suffixes_hint)) {
            HintedField(stringResource(Res.string.modcfg_application_id_suffix), stringResource(Res.string.modcfg_application_id_suffix_hint, draft.value.applicationId.ifBlank { draft.value.namespace }, buildType.applicationIdSuffix.ifBlank { ".${buildType.name}" }),
                buildType.applicationIdSuffix, codeFont, placeholder = ".${buildType.name}") { onChange(buildType.copy(applicationIdSuffix = it.trim())) }
            HintedField(stringResource(Res.string.modcfg_version_name_suffix), stringResource(Res.string.modcfg_version_name_suffix_hint), buildType.versionNameSuffix, codeFont, placeholder = "-${buildType.name}") { onChange(buildType.copy(versionNameSuffix = it.trim())) }
        }

        SheetSection(stringResource(Res.string.modcfg_constants_title), stringResource(Res.string.modcfg_constants_layer_hint, buildType.name)) {
            ConstantList(buildType.constants, draft.issuesIn(ConfigArea.CONSTANTS, buildType.name.trim()), codeFont) { onChange(buildType.copy(constants = it)) }
        }
        SheetSection(stringResource(Res.string.modcfg_placeholders_title), stringResource(Res.string.modcfg_placeholders_layer_hint, buildType.name)) {
            PlaceholderList(buildType.placeholders, draft.issuesIn(ConfigArea.PLACEHOLDERS, buildType.name.trim()), codeFont) { onChange(buildType.copy(placeholders = it)) }
        }

        if (!buildType.builtIn) {
            TextButton(onClick = onDelete) {
                Text(stringResource(Res.string.modcfg_delete_build_type), color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlavorsCard(draft: AndroidDraft, codeFont: FontFamily) {
    val c = draft.value
    var editing by remember { mutableStateOf<Int?>(null) }
    ConfigCard(stringResource(Res.string.modcfg_flavors_title), stringResource(Res.string.modcfg_flavors_hint)) {
        // Dimensions first: a flavor has to belong to one, so they are what there is to choose from below.
        Text(stringResource(Res.string.modcfg_dimensions), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        TextListEditor(c.flavorDimensions, stringResource(Res.string.modcfg_dimension_placeholder), codeFont) { dims ->
            draft.update { cfg ->
                // A flavor of a dimension that was just removed would silently drop out of every variant.
                cfg.copy(flavorDimensions = dims, flavors = cfg.flavors.map { f -> if (f.dimension.isNotBlank() && f.dimension !in dims) f.copy(dimension = dims.firstOrNull().orEmpty()) else f })
            }
        }
        if (c.flavors.isEmpty()) {
            Text(stringResource(Res.string.modcfg_flavors_empty), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall)
        }
        c.flavors.forEachIndexed { i, f ->
            EntryRow(
                title = f.name.ifBlank { stringResource(Res.string.modcfg_unnamed) },
                summary = listOfNotNull(
                    f.dimension.takeIf { it.isNotBlank() },
                    f.applicationId.takeIf { it.isNotBlank() } ?: f.applicationIdSuffix.takeIf { it.isNotBlank() },
                    f.versionName.takeIf { it.isNotBlank() },
                    constantCount(f.constants.size),
                ).joinToString("  ·  ").ifEmpty { stringResource(Res.string.modcfg_summary_plain) },
                codeFont = codeFont,
                problem = draft.issues.any { (it.area == ConfigArea.FLAVORS && it.arg == f.name.trim() && it.problem.blocksSave) || (it.owner == f.name.trim() && it.owner.isNotEmpty()) },
            ) { editing = i }
        }
        AddButton(stringResource(Res.string.modcfg_add_flavor)) {
            draft.update { cfg ->
                // The first flavor needs a dimension to live in; make the one most projects start with.
                val dims = cfg.flavorDimensions.ifEmpty { listOf("version") }
                cfg.copy(flavorDimensions = dims, flavors = cfg.flavors + FlavorConfig(uniqueName("demo", cfg.flavors.map { it.name }), dims.first()))
            }
            editing = c.flavors.size
        }
        draft.issuesIn(ConfigArea.FLAVORS).filter { !it.problem.blocksSave }.forEach { ProblemLine(it) }
    }
    val index = editing
    val current = index?.let { draft.value.flavors.getOrNull(it) }
    if (index != null && current != null) {
        FlavorSheet(
            flavor = current, draft = draft, codeFont = codeFont,
            onChange = { changed -> draft.update { it.copy(flavors = it.flavors.replaceAt(index, changed)) } },
            onDelete = { editing = null; draft.update { it.copy(flavors = it.flavors.filterIndexed { j, _ -> j != index }) } },
            onDismiss = { editing = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlavorSheet(flavor: FlavorConfig, draft: AndroidDraft, codeFont: FontFamily, onChange: (FlavorConfig) -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit) {
    val c = draft.value
    EditorSheet(stringResource(Res.string.modcfg_flavor_sheet_title, flavor.name), onDismiss) {
        HintedField(
            label = stringResource(Res.string.modcfg_name), hint = stringResource(Res.string.modcfg_variant_name_hint),
            value = flavor.name, codeFont = codeFont,
            error = draft.issues.firstOrNull { it.area == ConfigArea.FLAVORS && it.arg == flavor.name.trim() && it.problem.blocksSave && it.problem != ConfigProblem.FLAVOR_NEEDS_DIMENSION }?.let { problemSentence(it) },
        ) { onChange(flavor.copy(name = it.trim())) }
        if (c.flavorDimensions.isNotEmpty()) {
            SheetSection(stringResource(Res.string.modcfg_dimension), stringResource(Res.string.modcfg_dimension_hint)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    c.flavorDimensions.forEach { d -> ChoiceChip(d, flavor.dimension == d, true) { onChange(flavor.copy(dimension = d)) } }
                }
            }
        }
        SheetSection(stringResource(Res.string.modcfg_flavor_identity), stringResource(Res.string.modcfg_flavor_identity_hint)) {
            HintedField(stringResource(Res.string.modcfg_application_id), stringResource(Res.string.modcfg_flavor_application_id_hint), flavor.applicationId, codeFont, placeholder = c.applicationId.ifBlank { c.namespace }) { onChange(flavor.copy(applicationId = it.trim())) }
            HintedField(stringResource(Res.string.modcfg_application_id_suffix), stringResource(Res.string.modcfg_flavor_suffix_hint), flavor.applicationIdSuffix, codeFont, placeholder = ".${flavor.name}") { onChange(flavor.copy(applicationIdSuffix = it.trim())) }
            HintedField(stringResource(Res.string.modcfg_version_name), stringResource(Res.string.modcfg_flavor_version_hint), flavor.versionName, codeFont, placeholder = c.versionName) { onChange(flavor.copy(versionName = it)) }
        }
        SheetSection(stringResource(Res.string.modcfg_constants_title), stringResource(Res.string.modcfg_constants_layer_hint, flavor.name)) {
            ConstantList(flavor.constants, draft.issuesIn(ConfigArea.CONSTANTS, flavor.name.trim()), codeFont) { onChange(flavor.copy(constants = it)) }
        }
        SheetSection(stringResource(Res.string.modcfg_placeholders_title), stringResource(Res.string.modcfg_placeholders_layer_hint, flavor.name)) {
            PlaceholderList(flavor.placeholders, draft.issuesIn(ConfigArea.PLACEHOLDERS, flavor.name.trim()), codeFont) { onChange(flavor.copy(placeholders = it)) }
        }
        TextButton(onClick = onDelete) { Text(stringResource(Res.string.modcfg_delete_flavor), color = MaterialTheme.colorScheme.error) }
    }
}

// ---- constants -------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConstantsCard(draft: AndroidDraft, backend: IdeBackend, codeFont: FontFamily) {
    val c = draft.value
    ConfigCard(stringResource(Res.string.modcfg_constants_title), stringResource(Res.string.modcfg_constants_hint)) {
        ConstantList(c.constants, draft.issuesIn(ConfigArea.CONSTANTS), codeFont) { list -> draft.update { it.copy(constants = list) } }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        // What the class will actually hold, for one variant at a time: the build's own fields, then every
        // layer's constants with the later layer winning. Rendered by the build's own code from the edit in
        // progress, so it is the answer to "what will BuildConfig.X be" before saving, let alone building.
        var buildType by remember { mutableStateOf(c.buildTypes.firstOrNull()?.name.orEmpty()) }
        val dimensions = c.flavorDimensions.filter { d -> c.flavors.any { it.dimension == d } }
        var picked by remember { mutableStateOf(emptyMap<String, String>()) }
        // A build type or flavor that was renamed or removed cannot stay selected.
        val type = buildType.takeIf { n -> c.buildTypes.any { it.name == n } } ?: c.buildTypes.firstOrNull()?.name.orEmpty()
        val flavors = dimensions.mapNotNull { d -> picked[d]?.takeIf { n -> c.flavors.any { it.name == n && it.dimension == d } } ?: c.flavors.firstOrNull { it.dimension == d }?.name }

        Text(stringResource(Res.string.modcfg_preview_title), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            c.buildTypes.forEach { bt -> ChoiceChip(bt.name, bt.name == type, true) { buildType = bt.name } }
        }
        dimensions.forEach { d ->
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                c.flavors.filter { it.dimension == d }.forEach { f -> ChoiceChip(f.name, f.name in flavors, true) { picked = picked + (d to f.name) } }
            }
        }
        // Null until the first answer, then the class, or "" when the backend has none to give. Kept apart so
        // the page does not claim "not available" for the moment it takes to ask.
        var preview by remember { mutableStateOf<String?>(null) }
        val values = remember(c) { c.toValues() }
        LaunchedEffect(values, type, flavors) {
            // Typing changes the configuration on every key: render once it has been still for a moment.
            if (preview != null) delay(150)
            preview = runCatching { backend.modules.previewBuildConfig(values, type, flavors) }.getOrNull().orEmpty()
        }
        Box(Modifier.fillMaxWidth().background(Ide.colors.editorBg, MaterialTheme.shapes.small).horizontalScroll(rememberScrollState()).padding(12.dp)) {
            val syntax = Ide.colors.syntax
            val unavailable = stringResource(Res.string.modcfg_preview_unavailable)
            Text(
                remember(preview, syntax, unavailable) {
                    when (val text = preview) {
                        null -> AnnotatedString("")
                        "" -> AnnotatedString(unavailable)
                        else -> highlight(text, CodeLanguage.Java, syntax)
                    }
                },
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont),
                softWrap = false,
            )
        }
    }
}

/** A layer's constants as rows that open the constant sheet, and a way to add one. */
@Composable
private fun ConstantList(constants: List<BuildConstant>, issues: List<ConfigIssue>, codeFont: FontFamily, onChange: (List<BuildConstant>) -> Unit) {
    // -1 is "a new one"; an index is the one being edited.
    var editing by remember { mutableStateOf<Int?>(null) }
    constants.forEachIndexed { i, k ->
        EntryRow(
            title = k.name.ifBlank { stringResource(Res.string.modcfg_unnamed) },
            summary = "${k.type}  =  ${k.value}",
            codeFont = codeFont, codeTitle = true,
            problem = issues.any { it.arg == k.name.trim() && it.problem.blocksSave },
        ) { editing = i }
    }
    AddButton(stringResource(Res.string.modcfg_add_constant)) { editing = -1 }
    val index = editing
    if (index != null) {
        ConstantSheet(
            initial = constants.getOrNull(index) ?: BuildConstant.blank(),
            siblings = constants.filterIndexed { j, _ -> j != index },
            isNew = index < 0, codeFont = codeFont,
            onSave = { k -> onChange(if (index < 0) constants + k else constants.replaceAt(index, k)); editing = null },
            onDelete = { onChange(constants.filterIndexed { j, _ -> j != index }); editing = null },
            onDismiss = { editing = null },
        )
    }
}

/**
 * One constant, as three questions: what type, what name, what value. The value's control follows the type (a
 * switch for a boolean, digits for a number, plain text for a string, which is quoted on the way out), and the
 * line of Java it produces is shown under them, so nobody has to know how a string is escaped to store a URL.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConstantSheet(
    initial: BuildConstant, siblings: List<BuildConstant>, isNew: Boolean, codeFont: FontFamily,
    onSave: (BuildConstant) -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit,
) {
    var k by remember { mutableStateOf(initial) }
    // An untouched new constant has an empty name; do not greet the user with an error for not having typed yet.
    var touched by remember { mutableStateOf(!isNew) }
    val problems = AndroidConfigRules.constantIssues(k, siblings)
    EditorSheet(stringResource(if (isNew) Res.string.modcfg_add_constant else Res.string.modcfg_edit_constant), onDismiss) {
        SheetSection(stringResource(Res.string.modcfg_constant_type), null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ConstantKind.entries.forEach { kind ->
                    ChoiceChip(if (kind == ConstantKind.OTHER) stringResource(Res.string.modcfg_constant_other) else kind.javaType, k.kind == kind, true) { k = k.withKind(kind) }
                }
            }
            if (k.kind == ConstantKind.OTHER) {
                HintedField(stringResource(Res.string.modcfg_constant_java_type), stringResource(Res.string.modcfg_constant_java_type_hint), k.type, codeFont, placeholder = "String[]",
                    error = stringResource(Res.string.modcfg_problem_constant_type).takeIf { touched && ConfigProblem.CONSTANT_TYPE_EMPTY in problems }) { k = k.copy(type = it.trim()) }
            }
        }
        val suggestion = AndroidConfigRules.suggestConstantName(k.name)
        HintedField(
            label = stringResource(Res.string.modcfg_name),
            hint = stringResource(Res.string.modcfg_constant_name_hint),
            value = k.name, codeFont = codeFont, placeholder = "API_URL",
            error = when {
                !touched -> null
                ConfigProblem.CONSTANT_NAME_INVALID in problems -> stringResource(Res.string.modcfg_problem_constant_name)
                ConfigProblem.CONSTANT_DUPLICATE in problems -> stringResource(Res.string.modcfg_problem_constant_duplicate, k.name.trim())
                else -> null
            },
        ) { k = k.copy(name = it); touched = true }
        if (suggestion.isNotEmpty() && suggestion != k.name) {
            TextButton(onClick = { k = k.copy(name = suggestion) }) { Text(stringResource(Res.string.modcfg_constant_use_name, suggestion)) }
        }
        when (k.kind) {
            ConstantKind.BOOLEAN -> SwitchRow(stringResource(Res.string.modcfg_value), stringResource(if (k.value == "true") Res.string.modcfg_value_true else Res.string.modcfg_value_false), k.value == "true") { k = k.copy(value = it.toString()) }
            ConstantKind.INT, ConstantKind.LONG, ConstantKind.FLOAT -> HintedField(
                stringResource(Res.string.modcfg_value), null, k.value, codeFont, numeric = true,
                error = stringResource(Res.string.modcfg_problem_constant_value).takeIf { ConfigProblem.CONSTANT_VALUE_INVALID in problems },
            ) { k = k.copy(value = it.trim()) }
            ConstantKind.STRING -> HintedField(stringResource(Res.string.modcfg_value), stringResource(Res.string.modcfg_constant_string_hint), k.text, codeFont) { k = k.withText(it) }
            ConstantKind.OTHER -> HintedField(
                stringResource(Res.string.modcfg_constant_expression), stringResource(Res.string.modcfg_constant_expression_hint), k.value, codeFont,
                error = stringResource(Res.string.modcfg_problem_constant_value).takeIf { touched && ConfigProblem.CONSTANT_VALUE_INVALID in problems },
            ) { k = k.copy(value = it) }
        }
        Box(Modifier.fillMaxWidth().background(Ide.colors.editorBg, MaterialTheme.shapes.small).horizontalScroll(rememberScrollState()).padding(12.dp)) {
            val syntax = Ide.colors.syntax
            val line = "public static final ${k.type} ${k.name.trim().ifEmpty { "NAME" }} = ${k.value};"
            Text(remember(line, syntax) { highlight(line, CodeLanguage.Java, syntax) }, color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont), softWrap = false)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!isNew) TextButton(onClick = onDelete) { Text(stringResource(Res.string.modcfg_remove), color = MaterialTheme.colorScheme.error) }
            Spacer(Modifier.weight(1f))
            Button(onClick = { onSave(k.copy(name = k.name.trim())) }, enabled = problems.isEmpty()) {
                Text(stringResource(if (isNew) Res.string.modcfg_add else Res.string.modcfg_done))
            }
        }
    }
}

// ---- placeholders ----------------------------------------------------------------------------------

@Composable
private fun PlaceholdersCard(draft: AndroidDraft, codeFont: FontFamily) {
    ConfigCard(stringResource(Res.string.modcfg_placeholders_title), stringResource(Res.string.modcfg_placeholders_hint)) {
        PlaceholderList(draft.value.placeholders, draft.issuesIn(ConfigArea.PLACEHOLDERS), codeFont) { list -> draft.update { it.copy(placeholders = list) } }
    }
}

/** Placeholders as key and value side by side: two fields a row, never `key=value` in one. */
@Composable
private fun PlaceholderList(placeholders: List<Placeholder>, issues: List<ConfigIssue>, codeFont: FontFamily, onChange: (List<Placeholder>) -> Unit) {
    placeholders.forEachIndexed { i, p ->
        val bad = issues.firstOrNull { it.arg == p.key.trim() }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = p.key, onValueChange = { onChange(placeholders.replaceAt(i, p.copy(key = it.trim()))) },
                label = { Text(stringResource(Res.string.modcfg_placeholder_key)) }, singleLine = true, isError = bad != null,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont), shape = MaterialTheme.shapes.small,
                modifier = Modifier.weight(0.8f),
            )
            OutlinedTextField(
                value = p.value, onValueChange = { onChange(placeholders.replaceAt(i, p.copy(value = it))) },
                label = { Text(stringResource(Res.string.modcfg_value)) }, singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont), shape = MaterialTheme.shapes.small,
                modifier = Modifier.weight(1.2f),
            )
            IconButton(onClick = { onChange(placeholders.filterIndexed { j, _ -> j != i }) }) {
                Icon(CaIcons.close, stringResource(Res.string.modcfg_remove_named, p.key), Modifier.size(18.dp))
            }
        }
        bad?.let { ProblemLine(it) }
    }
    AddButton(stringResource(Res.string.modcfg_add_placeholder_row)) { onChange(placeholders + Placeholder("", "")) }
}

// ---- Advanced page -----------------------------------------------------------------------------------

internal fun LazyListScope.androidAdvancedSections(draft: AndroidDraft, codeFont: FontFamily) {
    item(SettingAnchor.ADVANCED) {
        val c = draft.value
        ConfigCard(stringResource(Res.string.modcfg_advanced_title), stringResource(Res.string.modcfg_advanced_hint)) {
            SwitchRow(stringResource(Res.string.modcfg_desugaring), stringResource(Res.string.modcfg_desugaring_hint), c.coreLibraryDesugaring) { v -> draft.update { it.copy(coreLibraryDesugaring = v) } }
            SwitchRow(stringResource(Res.string.modcfg_r8_full_mode), stringResource(Res.string.modcfg_r8_full_mode_hint), c.r8FullMode) { v -> draft.update { it.copy(r8FullMode = v) } }
            SwitchRow(stringResource(Res.string.modcfg_non_transitive_r), stringResource(Res.string.modcfg_non_transitive_r_hint), c.nonTransitiveRClass) { v -> draft.update { it.copy(nonTransitiveRClass = v) } }
            HintedField(stringResource(Res.string.modcfg_manifest_path), stringResource(Res.string.modcfg_manifest_path_hint), c.manifest, codeFont) { v -> draft.update { it.copy(manifest = v.trim()) } }
        }
    }
}

// ---- shared pieces -----------------------------------------------------------------------------------

/** A titled card with one line saying what the settings in it are for. */
@Composable
internal fun ConfigCard(title: String, hint: String?, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)
                hint?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
            }
            content()
        }
    }
}

/** A text field with what it is for under it, or what is wrong with it in its place. */
@Composable
private fun HintedField(
    label: String, hint: String?, value: String, codeFont: FontFamily,
    modifier: Modifier = Modifier.fillMaxWidth(), placeholder: String? = null, numeric: Boolean = false, error: String? = null,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        placeholder = placeholder?.takeIf { it.isNotBlank() }?.let { { Text(it, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont), maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        supportingText = (error ?: hint)?.let { { Text(it) } },
        isError = error != null,
        singleLine = true,
        keyboardOptions = if (numeric) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont),
        shape = MaterialTheme.shapes.small,
        modifier = modifier,
    )
}

/** A switch with its name and what turning it on does; the whole row toggles. */
@Composable
private fun SwitchRow(title: String, hint: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.5f), style = MaterialTheme.typography.bodyLarge)
            Text(hint, color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.5f), style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** One entry of a list (a build type, a flavor, a constant): its name, a line about it, and a way in. */
@Composable
private fun EntryRow(title: String, summary: String, codeFont: FontFamily, codeTitle: Boolean = false, problem: Boolean = false, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = if (codeTitle) MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont) else MaterialTheme.typography.titleSmall)
                Text(summary, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = if (codeTitle) MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont) else MaterialTheme.typography.bodySmall)
            }
            if (problem) Icon(CaIcons.warning, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
            Symbol(CaSymbols.chevronRight, null, size = 22.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun AddButton(label: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick) {
        Icon(CaIcons.plus, null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

@Composable
private fun ChoiceChip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected, onClick = onClick, enabled = enabled,
        label = { Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1) },
        leadingIcon = if (selected) ({ Icon(CaIcons.check, null, Modifier.size(16.dp)) }) else null,
    )
}

/** A short list of strings (dimensions, keep-rule files): each a removable chip, then a field that adds one. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TextListEditor(values: List<String>, placeholder: String, codeFont: FontFamily, onChange: (List<String>) -> Unit) {
    var pending by remember { mutableStateOf("") }
    fun add() {
        val v = pending.trim()
        if (v.isNotEmpty() && v !in values) onChange(values + v)
        pending = ""
    }
    if (values.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            values.forEach { v ->
                InputChip(
                    selected = false, onClick = { onChange(values - v) },
                    label = { Text(v, style = MaterialTheme.typography.labelLarge.copy(fontFamily = codeFont), maxLines = 1) },
                    trailingIcon = { Icon(CaIcons.close, stringResource(Res.string.modcfg_remove_named, v), Modifier.size(16.dp)) },
                )
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = pending, onValueChange = { pending = it },
            placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) }, singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont), shape = MaterialTheme.shapes.small,
            modifier = Modifier.weight(1f),
        )
        FilledTonalIconButton(onClick = ::add, enabled = pending.isNotBlank()) { Icon(CaIcons.plus, stringResource(Res.string.modcfg_add)) }
    }
}

/** A sheet for editing one thing in depth: a title, a scrolling column, and room for the system bar under it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp).navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge)
            content()
        }
    }
}

@Composable
private fun SheetSection(title: String, hint: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleSmall)
            hint?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
        }
        content()
    }
}

@Composable
internal fun ProblemLine(issue: ConfigIssue) = ProblemLine(problemSentence(issue), issue.problem.blocksSave)

/** A finding beside what it is about: red when it stops a save, amber when it is only worth knowing. */
@Composable
internal fun ProblemLine(text: String, blocking: Boolean) {
    val tint = if (blocking) MaterialTheme.colorScheme.error else Ide.colors.warning
    Row(
        Modifier.fillMaxWidth().background(tint.copy(alpha = 0.12f), MaterialTheme.shapes.small).padding(12.dp).heightIn(min = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(CaIcons.warning, null, Modifier.size(18.dp), tint = tint)
        Text(text, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodySmall)
    }
}

/** The sentence for [area]'s [problem], when the draft has it: what a field shows in place of its hint. */
@Composable
private fun AndroidDraft.problemText(area: ConfigArea, problem: ConfigProblem): String? =
    issuesIn(area).firstOrNull { it.problem == problem }?.let { problemSentence(it) }

@Composable
internal fun problemSentence(issue: ConfigIssue): String = when (issue.problem) {
    ConfigProblem.NAMESPACE_INVALID -> stringResource(Res.string.modcfg_problem_namespace)
    ConfigProblem.APPLICATION_ID_INVALID -> stringResource(Res.string.modcfg_problem_application_id)
    ConfigProblem.MIN_ABOVE_TARGET -> stringResource(Res.string.modcfg_problem_min_above_target)
    ConfigProblem.TARGET_ABOVE_COMPILE -> stringResource(Res.string.modcfg_problem_target_above_compile)
    ConfigProblem.MIN_ABOVE_COMPILE -> stringResource(Res.string.modcfg_problem_min_above_compile)
    ConfigProblem.SDK_MISSING -> stringResource(Res.string.modcfg_problem_sdk_missing)
    ConfigProblem.VERSION_CODE_RANGE -> stringResource(Res.string.modcfg_problem_version_code)
    ConfigProblem.VERSION_NAME_EMPTY -> stringResource(Res.string.modcfg_problem_version_name)
    ConfigProblem.BUILD_TYPE_NAME_INVALID, ConfigProblem.FLAVOR_NAME_INVALID -> stringResource(Res.string.modcfg_problem_variant_name)
    ConfigProblem.BUILD_TYPE_DUPLICATE -> stringResource(Res.string.modcfg_problem_build_type_duplicate, issue.arg)
    ConfigProblem.SHRINK_WITHOUT_MINIFY -> stringResource(Res.string.modcfg_problem_shrink_without_minify, issue.arg)
    ConfigProblem.FLAVOR_DUPLICATE -> stringResource(Res.string.modcfg_problem_flavor_duplicate, issue.arg)
    ConfigProblem.FLAVOR_NEEDS_DIMENSION -> stringResource(Res.string.modcfg_problem_flavor_dimension, issue.arg)
    ConfigProblem.FLAVOR_NAME_IS_BUILD_TYPE -> stringResource(Res.string.modcfg_problem_flavor_is_build_type, issue.arg)
    ConfigProblem.DIMENSION_UNUSED -> stringResource(Res.string.modcfg_problem_dimension_unused, issue.arg)
    ConfigProblem.CONSTANT_NAME_INVALID -> stringResource(Res.string.modcfg_problem_constant_name)
    ConfigProblem.CONSTANT_DUPLICATE -> stringResource(Res.string.modcfg_problem_constant_duplicate, issue.arg)
    ConfigProblem.CONSTANT_VALUE_INVALID -> stringResource(Res.string.modcfg_problem_constant_value)
    ConfigProblem.CONSTANT_TYPE_EMPTY -> stringResource(Res.string.modcfg_problem_constant_type)
    ConfigProblem.PLACEHOLDER_KEY_INVALID -> stringResource(Res.string.modcfg_problem_placeholder_key)
    ConfigProblem.PLACEHOLDER_DUPLICATE -> stringResource(Res.string.modcfg_problem_placeholder_duplicate, issue.arg)
}

private fun <T> List<T>.replaceAt(index: Int, value: T): List<T> = mapIndexed { i, old -> if (i == index) value else old }

/** [base], or [base] with the first number that makes it differ from every name in [taken]. */
private fun uniqueName(base: String, taken: List<String>): String =
    if (base !in taken) base else generateSequence(2) { it + 1 }.map { "$base$it" }.first { it !in taken }

/**
 * The places in a module's settings that search can jump to: each is the key of the list item holding it, on
 * the page named beside it in [ModuleSettingsIndex].
 */
internal object SettingAnchor {
    const val IDENTITY = "identity"
    const val SDK = "sdk"
    const val VERSION = "version"
    const val BUILD_TYPES = "buildTypes"
    const val FLAVORS = "flavors"
    const val CONSTANTS = "constants"
    const val PLACEHOLDERS = "placeholders"
    const val ADVANCED = "advanced"
    const val PACKAGING = "packaging"
    const val GENERAL = "general"
    const val RUN = "run"
    const val SOURCE_SETS = "sourceSets"
    const val FEATURES = "features"
    const val COMPILER_PLUGINS = "compilerPlugins"
}

/**
 * A request to bring one setting into view. A class rather than the bare anchor so that asking for the same
 * setting twice is two requests: each instance is its own key for the scroll it starts.
 */
internal class SettingJump(val anchor: String)
