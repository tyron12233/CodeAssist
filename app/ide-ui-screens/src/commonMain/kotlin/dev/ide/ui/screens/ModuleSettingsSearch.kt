package dev.ide.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ide.ui.generated.resources.*
import dev.ide.ui.itemsKeyed
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.platform.PlatformBackHandler
import dev.ide.ui.theme.Symbol
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * One findable setting: its name and one line about it (both searched, in whatever language the app is
 * showing), the page it is on, and the item of that page to scroll to.
 */
internal class SettingEntry(
    val label: StringResource,
    val detail: StringResource?,
    val tab: ModulesTab,
    val anchor: String,
    /** Only a module with a console Run configuration has this one. */
    val needsRunConfig: Boolean = false,
    /** Set when only modules that compile for the JVM have this one (true), or only the others (false). */
    val jvm: Boolean? = null,
)

/**
 * Every setting of a module by name. A module's settings are spread over five pages on purpose, which is only
 * a kindness if a person who knows what they want and not where it lives can still get there in one step.
 */
internal object ModuleSettingsIndex {
    val entries: List<SettingEntry> = listOf(
        SettingEntry(Res.string.modcfg_application_id, Res.string.modcfg_application_id_hint, ModulesTab.App, SettingAnchor.IDENTITY),
        SettingEntry(Res.string.modcfg_namespace, Res.string.modcfg_namespace_hint, ModulesTab.App, SettingAnchor.IDENTITY),
        SettingEntry(Res.string.modcfg_min_sdk, Res.string.modcfg_min_sdk_hint, ModulesTab.App, SettingAnchor.SDK),
        SettingEntry(Res.string.modcfg_target_sdk, Res.string.modcfg_target_sdk_hint, ModulesTab.App, SettingAnchor.SDK),
        SettingEntry(Res.string.modcfg_compile_sdk, Res.string.modcfg_compile_sdk_hint, ModulesTab.App, SettingAnchor.SDK),
        SettingEntry(Res.string.modcfg_version_code, Res.string.modcfg_version_code_hint, ModulesTab.App, SettingAnchor.VERSION),
        SettingEntry(Res.string.modcfg_version_name, Res.string.modcfg_version_name_hint, ModulesTab.App, SettingAnchor.VERSION),

        SettingEntry(Res.string.modcfg_build_types_title, Res.string.modcfg_build_types_hint, ModulesTab.Build, SettingAnchor.BUILD_TYPES),
        SettingEntry(Res.string.modcfg_debuggable, Res.string.modcfg_debuggable_hint, ModulesTab.Build, SettingAnchor.BUILD_TYPES),
        SettingEntry(Res.string.modcfg_minify, Res.string.modcfg_minify_hint, ModulesTab.Build, SettingAnchor.BUILD_TYPES),
        SettingEntry(Res.string.modcfg_shrink_resources, Res.string.modcfg_shrink_resources_hint, ModulesTab.Build, SettingAnchor.BUILD_TYPES),
        SettingEntry(Res.string.modcfg_keep_rules, Res.string.modcfg_keep_rules_hint, ModulesTab.Build, SettingAnchor.BUILD_TYPES),
        SettingEntry(Res.string.modcfg_signing_title, Res.string.modcfg_signing_hint, ModulesTab.Build, SettingAnchor.BUILD_TYPES),
        SettingEntry(Res.string.modcfg_application_id_suffix, Res.string.modcfg_suffixes_hint, ModulesTab.Build, SettingAnchor.BUILD_TYPES),
        SettingEntry(Res.string.modcfg_version_name_suffix, Res.string.modcfg_version_name_suffix_hint, ModulesTab.Build, SettingAnchor.BUILD_TYPES),
        SettingEntry(Res.string.modcfg_flavors_title, Res.string.modcfg_flavors_hint, ModulesTab.Build, SettingAnchor.FLAVORS),
        SettingEntry(Res.string.modcfg_dimensions, Res.string.modcfg_dimension_hint, ModulesTab.Build, SettingAnchor.FLAVORS),
        SettingEntry(Res.string.modcfg_constants_title, Res.string.modcfg_constants_hint, ModulesTab.Build, SettingAnchor.CONSTANTS),
        SettingEntry(Res.string.modcfg_placeholders_title, Res.string.modcfg_placeholders_hint, ModulesTab.Build, SettingAnchor.PLACEHOLDERS),

        SettingEntry(Res.string.modcfg_java_version, null, ModulesTab.Code, SettingAnchor.GENERAL, jvm = true),
        SettingEntry(Res.string.modcfg_platform_sdk, null, ModulesTab.Code, SettingAnchor.GENERAL, jvm = true),
        SettingEntry(Res.string.modcfg_run, Res.string.modcfg_run_config_hint, ModulesTab.Code, SettingAnchor.RUN, needsRunConfig = true, jvm = true),
        SettingEntry(Res.string.modcfg_run, Res.string.modcfg_run_entry_hint, ModulesTab.Code, SettingAnchor.RUN, needsRunConfig = true, jvm = false),
        SettingEntry(Res.string.modcfg_section_source_sets, null, ModulesTab.Code, SettingAnchor.SOURCE_SETS),
        SettingEntry(Res.string.modcfg_features_title, Res.string.modcfg_build_features_intro, ModulesTab.Code, SettingAnchor.FEATURES, jvm = true),
        SettingEntry(Res.string.modcfg_compiler_plugins_title, Res.string.modcfg_compiler_plugins_intro, ModulesTab.Code, SettingAnchor.COMPILER_PLUGINS, jvm = true),

        SettingEntry(Res.string.modcfg_tab_dependencies, null, ModulesTab.Dependencies, ""),

        SettingEntry(Res.string.modcfg_desugaring, Res.string.modcfg_desugaring_hint, ModulesTab.Advanced, SettingAnchor.ADVANCED),
        SettingEntry(Res.string.modcfg_r8_full_mode, Res.string.modcfg_r8_full_mode_hint, ModulesTab.Advanced, SettingAnchor.ADVANCED),
        SettingEntry(Res.string.modcfg_non_transitive_r, Res.string.modcfg_non_transitive_r_hint, ModulesTab.Advanced, SettingAnchor.ADVANCED),
        SettingEntry(Res.string.modcfg_manifest_path, Res.string.modcfg_manifest_path_hint, ModulesTab.Advanced, SettingAnchor.ADVANCED),
        SettingEntry(Res.string.modcfg_packaging_title, Res.string.modcfg_packaging_intro, ModulesTab.Advanced, SettingAnchor.PACKAGING),
    )

    /** The entries a module with [tabs] has, so search never offers a page the module does not show. */
    fun forModule(tabs: List<ModulesTab>, hasRunConfig: Boolean, jvm: Boolean = true): List<SettingEntry> =
        entries.filter { it.tab in tabs && (!it.needsRunConfig || hasRunConfig) && (it.jvm == null || it.jvm == jvm) }

    /**
     * Whether [query] finds a setting called [label] and described as [detail]: every word typed has to be
     * somewhere in the two, in any order, so "version code" and "code version" both land on the same row.
     */
    fun matches(query: String, label: String, detail: String?): Boolean {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val text = (label + " " + detail.orEmpty()).lowercase()
        return words.all { it in text }
    }
}

/** The search page that stands in for a module's header and pages while a setting is being looked for. */
@Composable
internal fun ModuleSettingsSearch(
    tabs: List<ModulesTab>,
    hasRunConfig: Boolean,
    gutter: Dp,
    onPick: (SettingEntry) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier,
    initialQuery: String = "",
    jvm: Boolean = true,
) {
    var query by remember { mutableStateOf(initialQuery) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    PlatformBackHandler(enabled = true) { onClose() }

    // Resolved here, not in the index: a label is whatever language the app is showing, and so is what is typed.
    val all = ModuleSettingsIndex.forModule(tabs, hasRunConfig, jvm).map { e ->
        Triple(e, stringResource(e.label), e.detail?.let { stringResource(it) })
    }
    val hits = all.filter { (_, label, detail) -> ModuleSettingsIndex.matches(query, label, detail) }

    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = gutter, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onClose) { Icon(CaIcons.arrowLeft, stringResource(Res.string.modcfg_search_close)) }
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                placeholder = { Text(stringResource(Res.string.modcfg_search_settings)) },
                leadingIcon = { Icon(CaIcons.search, null) },
                singleLine = true,
                shape = MaterialTheme.shapes.extraLarge,
                modifier = Modifier.weight(1f).focusRequester(focus),
            )
        }
        if (hits.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(32.dp), Alignment.TopCenter) {
                Text(stringResource(Res.string.modcfg_search_no_results, query.trim()), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                itemsKeyed(hits, key = { (e, _, _) -> e.tab.name + ":" + e.anchor + ":" + e.label.key }) { (entry, label, detail) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onPick(entry) }.padding(horizontal = gutter, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(label, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            detail?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        }
                        // Which page it is on: the same word as that page's tab, so the jump is no surprise.
                        Text(stringResource(entry.tab.label), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        Symbol(CaSymbols.chevronRight, null, size = 20.dp, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
