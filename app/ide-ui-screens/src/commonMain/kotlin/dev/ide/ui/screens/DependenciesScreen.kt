package dev.ide.ui.screens

import dev.ide.ui.generated.resources.expand
import dev.ide.ui.generated.resources.collapse
import dev.ide.ui.distinctKeys
import dev.ide.ui.itemsIndexedKeyed
import dev.ide.ui.itemsKeyed
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Dialog
import androidx.compose.material3.Button
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.foundation.verticalScroll
import dev.ide.ui.backend.UiVersionConflict
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.DepsResolveState
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiAddResult
import dev.ide.ui.backend.UiArtifactHit
import dev.ide.ui.backend.UiCachedVersion
import dev.ide.ui.backend.UiDepKind
import dev.ide.ui.backend.UiDependencyNode
import dev.ide.ui.backend.UiModuleDeps
import dev.ide.ui.components.BottomSheet
import dev.ide.ui.components.Chip
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.ui.components.DropdownOverlay
import dev.ide.ui.components.CaDropdownMenu
import dev.ide.ui.components.IconButtonCa
import dev.ide.ui.components.LinearProgressIndicator
import dev.ide.ui.components.PrimaryButton
import dev.ide.ui.components.entranceSlideUp
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Motion
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.add
import dev.ide.ui.generated.resources.cancel
import dev.ide.ui.generated.resources.close
import dev.ide.ui.generated.resources.dep_add_dependency
import dev.ide.ui.generated.resources.dep_configuration
import dev.ide.ui.generated.resources.dep_config_more
import dev.ide.ui.generated.resources.dep_config_desc_implementation
import dev.ide.ui.generated.resources.dep_config_desc_api
import dev.ide.ui.generated.resources.dep_config_desc_compile_only
import dev.ide.ui.generated.resources.dep_config_desc_runtime_only
import dev.ide.ui.generated.resources.dep_config_desc_test
import dev.ide.ui.generated.resources.dep_config_desc_natives
import dev.ide.ui.generated.resources.dep_config_desc_desugaring
import dev.ide.ui.generated.resources.dep_change_configuration
import dev.ide.ui.generated.resources.dep_remove
import dev.ide.ui.generated.resources.dep_remove_from_module
import dev.ide.ui.generated.resources.dep_add_exact
import dev.ide.ui.generated.resources.dep_add_infer_group
import dev.ide.ui.generated.resources.dep_add_named
import dev.ide.ui.generated.resources.dep_add_versionless
import dev.ide.ui.generated.resources.dep_adding
import dev.ide.ui.generated.resources.dep_all_variants
import dev.ide.ui.generated.resources.dep_already_in_project
import dev.ide.ui.generated.resources.dep_attach_named
import dev.ide.ui.generated.resources.dep_back_to_search
import dev.ide.ui.generated.resources.dep_bom_badge
import dev.ide.ui.generated.resources.dep_built_in
import dev.ide.ui.generated.resources.dep_choose_local_file
import dev.ide.ui.generated.resources.dep_conflicts_to_review
import dev.ide.ui.generated.resources.dep_copied_into_libs
import dev.ide.ui.generated.resources.dep_couldnt_resolve_tooltip
import dev.ide.ui.generated.resources.dep_cycle_shown_above
import dev.ide.ui.generated.resources.dep_cycles
import dev.ide.ui.generated.resources.dep_declared
import dev.ide.ui.generated.resources.dep_delete_version_named
import dev.ide.ui.generated.resources.dep_downloaded_empty
import dev.ide.ui.generated.resources.dep_downloaded_help
import dev.ide.ui.generated.resources.dep_downloading_artifacts
import dev.ide.ui.generated.resources.dep_edit_dependency
import dev.ide.ui.generated.resources.dep_edit_named
import dev.ide.ui.generated.resources.dep_empty_count
import dev.ide.ui.generated.resources.dep_exclude_named
import dev.ide.ui.generated.resources.dep_excluded
import dev.ide.ui.generated.resources.dep_exclusions_help
import dev.ide.ui.generated.resources.dep_exclusions_hint
import dev.ide.ui.generated.resources.dep_extra_auto_resolved
import dev.ide.ui.generated.resources.dep_firebase_subtitle
import dev.ide.ui.generated.resources.dep_graph
import dev.ide.ui.generated.resources.dep_import_as_platform
import dev.ide.ui.generated.resources.dep_in_use
import dev.ide.ui.generated.resources.dep_incompatible
import dev.ide.ui.generated.resources.dep_load_failed
import dev.ide.ui.generated.resources.dep_loading_versions
import dev.ide.ui.generated.resources.dep_location_subtitle
import dev.ide.ui.generated.resources.dep_maps_subtitle
import dev.ide.ui.generated.resources.dep_mode_library
import dev.ide.ui.generated.resources.dep_mode_local
import dev.ide.ui.generated.resources.dep_mode_module
import dev.ide.ui.generated.resources.dep_mode_platform
import dev.ide.ui.generated.resources.dep_more_actions
import dev.ide.ui.generated.resources.dep_no_local_libs
import dev.ide.ui.generated.resources.dep_no_other_modules
import dev.ide.ui.generated.resources.dep_index_unreachable
import dev.ide.ui.generated.resources.dep_no_results
import dev.ide.ui.generated.resources.dep_none_declared
import dev.ide.ui.generated.resources.dep_not_resolved
import dev.ide.ui.generated.resources.dep_nothing_resolved
import dev.ide.ui.generated.resources.dep_options_excluded
import dev.ide.ui.generated.resources.dep_options_summary
import dev.ide.ui.generated.resources.dep_other_sources
import dev.ide.ui.generated.resources.dep_play_auth_subtitle
import dev.ide.ui.generated.resources.dep_quick_start
import dev.ide.ui.generated.resources.dep_re_resolve
import dev.ide.ui.generated.resources.dep_remove_confirm
import dev.ide.ui.generated.resources.dep_remove_dependency
import dev.ide.ui.generated.resources.dep_remove_exclusion
import dev.ide.ui.generated.resources.dep_remove_named
import dev.ide.ui.generated.resources.dep_remove_repo
import dev.ide.ui.generated.resources.dep_repo_invalid
import dev.ide.ui.generated.resources.dep_repo_name_hint
import dev.ide.ui.generated.resources.dep_repo_url_hint
import dev.ide.ui.generated.resources.dep_repositories
import dev.ide.ui.generated.resources.dep_repo_quick_add
import dev.ide.ui.generated.resources.dep_repo_err_address
import dev.ide.ui.generated.resources.dep_repo_err_duplicate
import dev.ide.ui.generated.resources.dep_repo_warn_http
import dev.ide.ui.generated.resources.dep_repositories_subtitle
import dev.ide.ui.generated.resources.dep_resolved
import dev.ide.ui.generated.resources.dep_resolving
import dev.ide.ui.generated.resources.dep_resolving_dependencies
import dev.ide.ui.generated.resources.dep_resolving_transitive
import dev.ide.ui.generated.resources.dep_scope
import dev.ide.ui.generated.resources.dep_search_hint
import dev.ide.ui.generated.resources.dep_section_downloaded
import dev.ide.ui.generated.resources.dep_section_exclusions
import dev.ide.ui.generated.resources.dep_section_scope
import dev.ide.ui.generated.resources.dep_section_version
import dev.ide.ui.generated.resources.dep_selected
import dev.ide.ui.generated.resources.dep_show_options
import dev.ide.ui.generated.resources.dep_source_local
import dev.ide.ui.generated.resources.dep_source_module
import dev.ide.ui.generated.resources.dep_subtitle_local_aar
import dev.ide.ui.generated.resources.dep_subtitle_local_jar
import dev.ide.ui.generated.resources.dep_subtitle_module
import dev.ide.ui.generated.resources.dep_subtitle_platform
import dev.ide.ui.generated.resources.dep_transitive
import dev.ide.ui.generated.resources.dep_tree
import dev.ide.ui.generated.resources.dep_type_to_search
import dev.ide.ui.generated.resources.dep_unresolved
import dev.ide.ui.generated.resources.dep_unresolved_count
import dev.ide.ui.generated.resources.dep_variant
import dev.ide.ui.generated.resources.dep_variant_only_tooltip
import dev.ide.ui.generated.resources.dep_version_conflict
import dev.ide.ui.generated.resources.dep_version_conflict_tooltip
import dev.ide.ui.generated.resources.dep_version_hint
import dev.ide.ui.generated.resources.dep_versions_auto_resolved
import dev.ide.ui.generated.resources.dep_versions_load_failed
import dev.ide.ui.generated.resources.remove
import dev.ide.ui.generated.resources.save
import dev.ide.ui.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt
import dev.ide.ui.theme.eyebrow

@Composable
private fun DepTab.label(): String = when (this) {
    DepTab.Declared -> stringResource(Res.string.dep_declared)
    DepTab.Resolved -> stringResource(Res.string.dep_resolved)
}

@Composable
private fun DepView.label(): String = when (this) {
    DepView.Tree -> stringResource(Res.string.dep_tree)
    DepView.Graph -> stringResource(Res.string.dep_graph)
}

@Composable
private fun AddMode.label(): String = when (this) {
    AddMode.Library -> stringResource(Res.string.dep_mode_library)
    AddMode.Platform -> stringResource(Res.string.dep_mode_platform)
    AddMode.Module -> stringResource(Res.string.dep_mode_module)
    AddMode.Local -> stringResource(Res.string.dep_mode_local)
}

/** Width at/above which the screen uses the desktop two-pane layout (module list pane + content). */
private val DEPS_EXPANDED_BREAKPOINT = 860.dp

/**
 * The per-module dependency manager, **embedded in a module's detail screen** (the host owns the module
 * header / back / tab chrome). A toolbar (Declared/Resolved tabs, a Tree/Graph sub-toggle on Resolved ·
 * Repositories · Add); a live **download/resolution panel** while resolving; an Add flow (centered dialog on desktop,
 * bottom sheet on phone) that adds a **library/AAR**, imports a **BOM platform**, or depends on **another
 * module**; a **Repositories** manager for custom Maven repos; a remove confirmation; and toasts. Talks
 * only to [IdeBackend].
 */
@Composable
fun DependenciesPane(
    backend: IdeBackend,
    moduleName: String,
    codeFont: FontFamily = FontFamily.Monospace,
    fileActions: FileActions = FileActions.None,
    modifier: Modifier = Modifier,
) {
    val state = rememberDependenciesPaneState(backend, moduleName)
    val resolveState by backend.deps.depsState.collectAsState()
    val resolving = state.loading || resolveState.resolving

    BoxWithConstraints(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val expanded = maxWidth >= DEPS_EXPANDED_BREAKPOINT
        Column(Modifier.fillMaxSize()) {
            DepPaneToolbar(
                state.tab, state::selectTab, state.resolvedView, state::selectResolvedView,
                state::openAdd, state::openRepositories, state::retryResolution,
                resolving, resolveState.message, compact = !expanded,
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outlineVariant))
            DepBody(
                state.deps, state.loading, state.tab, state.resolvedView, resolveState, codeFont,
                Modifier.weight(1f).fillMaxWidth(), state::askRemove, state::startEdit,
                state::excludeTransitive, state::removeExclusion,
            )
        }

        // ---- Add flow + Repositories: centered dialogs on desktop, bottom sheets on phone ----
        if (expanded) {
            DropdownOverlay(visible = state.addOpen, onDismiss = state::closeAdd, topPadding = 64.dp) {
                OverlayCard(maxWidth = 640.dp) {
                    AddDependencyContent(state, codeFont, fileActions, Modifier.padding(20.dp).fillMaxWidth())
                }
            }
            DropdownOverlay(visible = state.reposOpen, onDismiss = state::closeRepositories, topPadding = 64.dp) {
                OverlayCard(maxWidth = 560.dp) {
                    RepositoriesContent(backend, codeFont, Modifier.padding(20.dp).fillMaxWidth())
                }
            }
        } else {
            // Opens near-full (the content is dense) and the sheet still drags up to true full screen; the
            // content fills the sheet (weight + fillHeight) so the results list uses the room, not empty space.
            BottomSheet(visible = state.addOpen, onDismiss = state::closeAdd, heightFraction = 0.94f) {
                AddDependencyContent(state, codeFont, fileActions, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp, vertical = 4.dp), fillHeight = true)
            }
            BottomSheet(visible = state.reposOpen, onDismiss = state::closeRepositories, heightFraction = 0.7f) {
                RepositoriesContent(backend, codeFont, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp, vertical = 4.dp), fillHeight = true)
            }
        }

        // ---- remove confirmation ----
        ConfirmRemoveDialog(
            coordinate = state.pendingRemove,
            moduleName = moduleName,
            onDismiss = state::cancelRemove,
            onConfirm = state::confirmRemove,
        )

        // ---- edit dependency (version, scope, exclusions) ----
        state.pendingEdit?.let { node ->
            EditDependencySheet(
                backend = backend,
                moduleName = moduleName,
                androidModule = state.deps?.acceptsAar == true,
                node = node,
                codeFont = codeFont,
                expanded = expanded,
                onDismiss = state::cancelEdit,
                onSave = { version, configuration, exclusions ->
                    state.saveEdit(node, version, configuration, exclusions)
                },
                onApplyConfiguration = if (node.local) ({ picked -> state.applyLocalConfiguration(node, picked) }) else null,
                onRemove = { state.removeFromEdit(node) },
            )
        }

        // ---- toast ----
        ToastHost(state.toast, Modifier.align(Alignment.BottomCenter), onAction = state::takeToastAction)
    }
}

@Composable
private fun OverlayCard(maxWidth: androidx.compose.ui.unit.Dp, content: @Composable () -> Unit) {
    Column(
        Modifier.padding(horizontal = 12.dp).widthIn(max = maxWidth).fillMaxWidth()
            .background(Ide.colors.glassThick, RoundedCornerShape(Ca.radius.xl))
            .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.xl)),
    ) { content() }
}

// ---- toolbar ------------------------------------------------------------------------------------

@Composable
private fun DepPaneToolbar(
    tab: DepTab,
    onTab: (DepTab) -> Unit,
    resolvedView: DepView,
    onView: (DepView) -> Unit,
    onAdd: () -> Unit,
    onRepos: () -> Unit,
    onResolve: () -> Unit,
    resolving: Boolean,
    resolveMessage: String,
    compact: Boolean,
) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TabToggle(tab, onTab, compact = compact)
        if (tab == DepTab.Resolved) ViewToggle(resolvedView, onView, compact = true)
        if (resolving) {
            CircularProgressIndicator(Modifier.size(16.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp)
            if (!compact) Text(resolveMessage.ifBlank { stringResource(Res.string.dep_resolving) }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        }
        Spacer(Modifier.weight(1f))
        // Force a fresh resolve of the declared deps — clears the reconcile marker so resolver changes
        // (e.g. new variant/constraint handling) actually re-apply to a project whose deps are unchanged.
        IconButtonCa(CaIcons.refresh, stringResource(Res.string.dep_re_resolve), onClick = { if (!resolving) onResolve() })
        // Labelled where there is room: it is a rare action, and an icon alone does not say "where libraries
        // come from".
        if (compact) IconButtonCa(CaIcons.repository, stringResource(Res.string.dep_repositories), onClick = onRepos)
        else RepositoriesButton(onRepos)
        PrimaryButton(stringResource(Res.string.add), onClick = onAdd, icon = CaIcons.plus, iconOnly = compact)
    }
}

// ---- repositories manager -----------------------------------------------------------------------

/** The toolbar's way into the Repositories manager on a wide pane: the icon with its name beside it. */
@Composable
private fun RepositoriesButton(onClick: () -> Unit) {
    Row(
        Modifier.height(38.dp).clip(MaterialTheme.shapes.small).clickable(onClick = onClick).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(CaIcons.repository, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(Res.string.dep_repositories), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
internal fun RepositoriesContent(backend: IdeBackend, codeFont: FontFamily, modifier: Modifier = Modifier, fillHeight: Boolean = false) {
    val state = rememberRepositoriesState(backend)

    Column(modifier) {
        Text(stringResource(Res.string.dep_repositories), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(stringResource(Res.string.dep_repositories_subtitle), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(12.dp))
        // On a phone sheet the list flexes to fill the sheet (weight) so the add-fields below stay pinned
        // above the keyboard and never squish; on the desktop card it keeps its natural, capped height.
        val listMod = if (fillHeight) Modifier.fillMaxWidth().weight(1f) else Modifier.fillMaxWidth().heightIn(max = 240.dp)
        LazyColumn(listMod) {
            itemsKeyed(state.repositories, key = { it.url }) { r -> RepoRow(r) { state.remove(r.url) } }
        }
        // The well-known ones, one tap each: nobody should have to remember JitPack's address.
        val suggestions = state.suggestions
        if (suggestions.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(stringResource(Res.string.dep_repo_quick_add), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                suggestions.forEach { s -> SuggestedRepoChip(s.name) { state.addSuggestion(s) } }
            }
        }
        Spacer(Modifier.height(12.dp))
        // add a custom repository
        RepoField(stringResource(Res.string.dep_repo_name_hint), state.name, codeFont, state::updateName)
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.weight(1f)) { RepoField(stringResource(Res.string.dep_repo_url_hint), state.url, codeFont, state::updateUrl) }
            PrimaryButton(stringResource(Res.string.add), onClick = state::add, icon = CaIcons.plus)
        }
        val error = state.error
        val message = when {
            error is RepositoryError.NotAnAddress -> stringResource(Res.string.dep_repo_err_address)
            error is RepositoryError.Duplicate -> stringResource(Res.string.dep_repo_err_duplicate, error.name)
            error is RepositoryError.Rejected -> stringResource(Res.string.dep_repo_invalid)
            state.insecure -> stringResource(Res.string.dep_repo_warn_http)
            else -> null
        }
        if (message != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                message,
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

/** A well-known repository offered as a one-tap add. */
@Composable
private fun SuggestedRepoChip(name: String, onAdd: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.height(32.dp).clip(CircleShape).border(1.dp, c.outlineVariant, CircleShape)
            .clickable(onClick = onAdd).padding(start = 10.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(CaIcons.plus, null, Modifier.size(14.dp), tint = c.primary)
        Text(name, color = c.onSurface, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun RepoRow(repo: dev.ide.ui.backend.UiRepository, onRemove: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // A built-in one is locked in place; one the user added carries its initial.
        val tone = if (repo.builtin) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary
        Box(Modifier.size(28.dp).background(tone.copy(alpha = 0.16f), RoundedCornerShape(Ca.radius.xs)), contentAlignment = Alignment.Center) {
            if (repo.builtin) Icon(CaIcons.lock, null, Modifier.size(15.dp), tint = tone)
            else Text(
                repo.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
                color = tone, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(repo.name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(repo.url, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!repo.builtin) IconButtonCa(CaIcons.close, stringResource(Res.string.dep_remove_repo, repo.name), onClick = onRemove, boxSize = 28, iconSize = 16, tint = MaterialTheme.colorScheme.outline)
        else Text(stringResource(Res.string.dep_built_in), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun RepoField(hint: String, value: String, codeFont: FontFamily, onChange: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.control))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control)).padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text(hint, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(value, onChange, singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface, fontFamily = codeFont),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary), modifier = Modifier.fillMaxWidth())
        }
    }
}

// ---- body: loading panel / content --------------------------------------------------------------

@Composable
private fun DepBody(
    deps: UiModuleDeps?,
    loading: Boolean,
    tab: DepTab,
    resolvedView: DepView,
    resolveState: DepsResolveState,
    codeFont: FontFamily,
    modifier: Modifier,
    onRemove: (String) -> Unit,
    onEdit: (UiDependencyNode) -> Unit,
    onExcludeTransitive: (root: UiDependencyNode, transitive: UiDependencyNode) -> Unit,
    onRemoveExclusion: (root: UiDependencyNode, exclusion: String) -> Unit,
) {
    Crossfade(targetState = loading, animationSpec = tween(Motion.BASE), label = "depBody", modifier = modifier) { isLoading ->
        when {
            isLoading -> ResolvingPanel(resolveState)
            deps == null -> Empty(stringResource(Res.string.dep_load_failed))
            // The persistent error state carries the (heuristic) why per coordinate, surfaced here too, and
            // alongside it the declarations that resolved to nothing at all.
            else -> DepContent(
                deps, tab, resolvedView, codeFont,
                resolveState.unresolved.associate { it.coordinate to it.reason },
                resolveState.warnings.associate { it.coordinate to it.message },
                onRemove, onEdit, onExcludeTransitive, onRemoveExclusion,
            )
        }
    }
}

/** The download/resolution experience: a centered card with a spinner, the live step message, and a bar. */
@Composable
private fun ResolvingPanel(state: DepsResolveState) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 360.dp).fillMaxWidth().padding(24.dp)
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(Ca.radius.lg))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.lg))
                .padding(24.dp)
                .entranceSlideUp(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(Modifier.size(30.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 3.dp)
            Text(stringResource(Res.string.dep_resolving_dependencies), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(state.message.ifBlank { stringResource(Res.string.dep_downloading_artifacts) }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            ResolveBar(state.fraction)
        }
    }
}

/** Determinate when [fraction] is in 0..1, otherwise an indeterminate sweep — the spec's progress recipe. */
@Composable
private fun ResolveBar(fraction: Double) {
    if (fraction in 0.0..1.0) {
        LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth().height(4.dp),
            color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp), color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.surfaceContainerHigh)
    }
}

@Composable
private fun DepContent(deps: UiModuleDeps, tab: DepTab, resolvedView: DepView, codeFont: FontFamily, reasons: Map<String, String>, emptyReasons: Map<String, String>, onRemove: (String) -> Unit, onEdit: (UiDependencyNode) -> Unit, onExcludeTransitive: (root: UiDependencyNode, transitive: UiDependencyNode) -> Unit, onRemoveExclusion: (root: UiDependencyNode, exclusion: String) -> Unit) {
    val nodesByCoord = remember(deps) { deps.nodes.associateBy { it.coordinate } }
    val expanded = remember(deps) { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    val unresolvedSet = remember(deps) { deps.unresolved.toSet() }
    // Only a major-version clash (semver-incompatible) is flagged on a row; benign newest-wins differences
    // are counted in the summary, not painted on every node. Keyed by `group:name`.
    val realConflicts = remember(deps) { deps.conflicts.filter(::isRealConflict).associateBy { it.artifact } }
    fun conflictFor(node: UiDependencyNode): UiVersionConflict? = realConflicts["${node.group}:${node.name}"]

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) { distinctKeys {
        // A quiet, collapsible conflict summary: real (major-version) clashes are listed for review; benign
        // newest-wins differences are just counted (the per-row warning glyph flags the real ones in place).
        if (deps.conflicts.isNotEmpty()) item("conflicts") {
            ConflictSummaryBanner(deps.conflicts, realConflicts.keys, codeFont, Modifier.animateItem())
        }
        if (deps.cycles.isNotEmpty()) item("cycles") {
            BannerCard(CaIcons.refresh, MaterialTheme.colorScheme.error, pluralStringResource(Res.plurals.dep_cycles, deps.cycles.size, deps.cycles.size), Modifier.animateItem()) {
                deps.cycles.forEach { cycle -> Text(cycle.joinToString(" → ") { it.substringBeforeLast(':') }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont)) }
            }
        }
        if (deps.unresolved.isNotEmpty()) item("unresolved") {
            BannerCard(CaIcons.error, MaterialTheme.colorScheme.error, stringResource(Res.string.dep_unresolved_count, deps.unresolved.size), Modifier.animateItem()) {
                deps.unresolved.forEach { coord ->
                    Text(coord, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont))
                    reasons[coord]?.let { Text(it, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall) }
                }
            }
        }
        // Declarations that resolved cleanly and contributed nothing: no artifact of their own, no
        // transitives. A caution rather than an error, since nothing failed and there is nothing to retry.
        if (emptyReasons.isNotEmpty()) item("resolved-empty") {
            BannerCard(CaIcons.warning, Ide.colors.warning, stringResource(Res.string.dep_empty_count, emptyReasons.size), Modifier.animateItem()) {
                emptyReasons.forEach { (coord, why) ->
                    Text(coord, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont))
                    Text(why, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
                }
            }
        }

        when (tab) {
            // What the module declares: the roots you added, each showing its resolved version + scope, or a
            // red "unresolved" badge when resolution couldn't satisfy it. Expand a row to peek at its
            // (resolved) transitive children.
            DepTab.Declared -> {
                if (deps.declared.isEmpty()) item("empty") { EmptyRow(stringResource(Res.string.dep_none_declared)) }
                // A module may declare the same coordinate more than once (two scopes, or one per variant),
                // so the coordinate alone is not unique and a lazy list rejects a repeated key. The
                // declaration index disambiguates, and declaration order is stable.
                itemsIndexedKeyed(deps.declared, key = { i, node -> "decl:$i:${node.coordinate}" }) { i, node ->
                    val rowKey = "decl:$i:${node.coordinate}"
                    val open = expanded[rowKey] == true
                    Column(Modifier.fillMaxWidth().animateItem()) {
                        DependencyRow(node, codeFont, depth = 0, expandable = node.children.isNotEmpty(), expanded = open,
                            onToggle = { expanded[rowKey] = !open },
                            onRemove = { onRemove(node.coordinate) }, unresolved = node.coordinate in unresolvedSet,
                            conflict = conflictFor(node),
                            // A local jar/aar edits too, though only its configuration (it has no version or graph).
                            onEdit = if (node.kind == UiDepKind.Jar || node.kind == UiDepKind.Aar) ({ onEdit(node) }) else null)
                        AnimatedVisibility(open, enter = expandVertically(tween(Motion.FAST)) + fadeIn(), exit = shrinkVertically(tween(Motion.FAST)) + fadeOut()) {
                            Column {
                                // The transitive's overflow menu excludes it from this (declared) root.
                                val onExclude: ((UiDependencyNode) -> Unit)? = if (node.excludable()) ({ t -> onExcludeTransitive(node, t) }) else null
                                node.children.forEach { childCoord -> nodesByCoord[childCoord]?.let { TransitiveRow(it, codeFont, depth = 1, onExclude = onExclude) } }
                                // Excluded entries (group:name) shown as their own rows with an "excluded" pill,
                                // each re-includable via its overflow menu.
                                node.exclusions.forEach { excl -> ExcludedRow(excl, codeFont) { onRemoveExclusion(node, excl) } }
                            }
                        }
                    }
                }
            }
            // The resolved transitive closure (declared + everything pulled in), as a tree rooted at the
            // declared deps or a flat listing.
            DepTab.Resolved -> when (resolvedView) {
                DepView.Tree -> {
                    if (deps.declared.isEmpty()) item("empty") { EmptyRow(stringResource(Res.string.dep_nothing_resolved)) }
                    // Seed each root's key path with its declaration index, so two declarations of one
                    // coordinate produce distinct row keys instead of a duplicate the lazy list rejects.
                    deps.declared.forEachIndexed { i, root ->
                        treeRows(root, root, nodesByCoord, 0, listOf("#$i"), expanded, codeFont, realConflicts, { onRemove(root.coordinate) }, onExcludeTransitive)
                    }
                }
                DepView.Graph -> {
                    if (deps.nodes.isEmpty()) item("empty") { EmptyRow(stringResource(Res.string.dep_nothing_resolved)) }
                    // Collapse to one row per coordinate before keying by it — the backend's resolved list can
                    // carry a coordinate twice (e.g. merged across configurations/variants), and a duplicate
                    // lazy key throws in the measure pass. Matches the by-coordinate `nodesByCoord` map above.
                    val sorted = deps.nodes.distinctBy { it.coordinate }
                        .sortedWith(compareByDescending<UiDependencyNode> { it.declared }.thenBy { it.coordinate })
                    itemsKeyed(sorted, key = { "graph:${it.coordinate}" }) { node -> Box(Modifier.animateItem()) { GraphRow(node, nodesByCoord, codeFont, conflictFor(node)) } }
                }
            }
        }
    } }
}

private fun LazyListScope.treeRows(
    root: UiDependencyNode,
    node: UiDependencyNode,
    nodesByCoord: Map<String, UiDependencyNode>,
    depth: Int,
    ancestors: List<String>,
    expanded: SnapshotStateMap<String, Boolean>,
    codeFont: FontFamily,
    realConflicts: Map<String, UiVersionConflict>,
    onRemove: (() -> Unit)?,
    onExcludeTransitive: (root: UiDependencyNode, transitive: UiDependencyNode) -> Unit,
) {
    val key = (ancestors + node.coordinate).joinToString(">")
    val cycle = node.coordinate in ancestors
    val children = if (cycle) emptyList() else node.children.mapNotNull { nodesByCoord[it] }
    val isOpen = expanded[key] == true
    // A transitive (depth > 0) row can be excluded from its declared root; the root itself uses remove instead.
    val onExclude: (() -> Unit)? = if (depth > 0 && root.excludable()) ({ onExcludeTransitive(root, node) }) else null
    item(key) {
        Box(Modifier.animateItem()) {
            DependencyRow(node, codeFont, depth = depth, expandable = children.isNotEmpty(), expanded = isOpen,
                onToggle = { expanded[key] = !isOpen }, onRemove = onRemove, cycle = cycle,
                conflict = realConflicts["${node.group}:${node.name}"], onExclude = onExclude)
        }
    }
    if (isOpen) children.forEach { child -> treeRows(root, child, nodesByCoord, depth + 1, ancestors + node.coordinate, expanded, codeFont, realConflicts, null, onExcludeTransitive) }
}

@Composable
private fun GraphRow(node: UiDependencyNode, nodesByCoord: Map<String, UiDependencyNode>, codeFont: FontFamily, conflict: UiVersionConflict?) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DepBadge(node)
            Box(Modifier.weight(1f, fill = false)) { Column { DepPrimary(node, codeFont, dimmed = !node.declared); DepSubtitle(node) } }
            if (node.declared) node.variant?.let { VariantBadge(it) }
            if (node.declared) node.scope?.takeIf { it != "platform" }?.let { ScopeBadge(it) }
            conflict?.let { ConflictBadge(it) }
        }
        if (node.children.isNotEmpty()) {
            Row(Modifier.padding(start = 30.dp, top = 3.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(CaIcons.arrowRight, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.outline)
                node.children.forEach { c ->
                    val child = nodesByCoord[c]
                    Chip(child?.let { "${it.name}:${it.version}" } ?: c.substringBeforeLast(':'), fill = MaterialTheme.colorScheme.surfaceContainerHigh, textColor = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun DependencyRow(
    node: UiDependencyNode,
    codeFont: FontFamily,
    depth: Int,
    expandable: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onRemove: (() -> Unit)?,
    cycle: Boolean = false,
    unresolved: Boolean = false,
    conflict: UiVersionConflict? = null,
    onEdit: (() -> Unit)? = null,
    onExclude: (() -> Unit)? = null,
) {
    // The row is the target: tapping it edits the dependency (Material list-item behaviour), and a row with
    // nothing to edit expands instead. Expanding an editable row is the caret's own job, with a full-size target.
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .clickable(enabled = onEdit != null || expandable, onClick = { if (onEdit != null) onEdit() else onToggle() })
            .padding(start = (4 + depth * 18).dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier.size(ROW_LEAD_TARGET).clip(CircleShape).clickable(enabled = expandable, onClick = onToggle),
            contentAlignment = Alignment.Center,
        ) {
            if (expandable) Icon(
                if (expanded) CaIcons.caretDown else CaIcons.caretRight,
                stringResource(if (expanded) Res.string.collapse else Res.string.expand),
                Modifier.size(14.dp), tint = MaterialTheme.colorScheme.outline,
            )
        }
        DepBadge(node)
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            DepPrimary(node, codeFont, dimmed = unresolved)
            when {
                unresolved -> Text(stringResource(Res.string.dep_not_resolved), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                !node.compatible && node.incompatibleReason != null ->
                    Text(node.incompatibleReason!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                cycle -> Text(stringResource(Res.string.dep_cycle_shown_above), color = Ide.colors.warning, style = MaterialTheme.typography.labelSmall)
                // The configuration in words beside what the dependency is ("local jar · compileOnly"), where it
                // used to be a one-letter badge to decode.
                else -> DepSubtitle(node, withScope = true)
            }
        }
        node.variant?.let { VariantBadge(it) }
        // No "excludes N" summary chip here — excluded entries show as their own rows (with an "excluded"
        // pill) when the dependency is expanded.
        if (unresolved) WithTooltip(stringResource(Res.string.dep_couldnt_resolve_tooltip)) { Icon(CaIcons.error, stringResource(Res.string.dep_unresolved), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error) }
        conflict?.let { ConflictBadge(it) }
        if (!node.compatible) Icon(CaIcons.warning, stringResource(Res.string.dep_incompatible), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
        // The row's other actions behind one overflow menu, the destructive one last and in the error colour.
        val actions = buildList {
            if (onEdit != null) add(RowMenuItem(stringResource(if (node.local) Res.string.dep_change_configuration else Res.string.dep_edit_dependency), CaIcons.gear, onClick = onEdit))
            if (onExclude != null) add(RowMenuItem(stringResource(Res.string.dep_exclude_named, node.name), CaIcons.close, onClick = onExclude))
            if (onRemove != null) add(RowMenuItem(stringResource(Res.string.dep_remove), CaIcons.trash, destructive = true, onClick = onRemove))
        }
        if (actions.isNotEmpty()) RowMenu(stringResource(Res.string.dep_more_actions, node.name), actions)
        else Spacer(Modifier.width(8.dp))
    }
}

/** The leading slot of a dependency row: the caret's touch target, kept on every row so badges line up. */
private val ROW_LEAD_TARGET = 40.dp

/** Where a nested row's badge starts: under its parent's, one step in. */
private fun nestedStart(depth: Int) = (4 + 40 + 8 + depth * 18).dp

@Composable
private fun TransitiveRow(node: UiDependencyNode, codeFont: FontFamily, depth: Int, onExclude: ((UiDependencyNode) -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().height(40.dp).padding(start = nestedStart(depth), end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DepBadge(node, small = true)
        Column(Modifier.weight(1f)) {
            DepPrimary(node, codeFont, dimmed = true)
            DepSubtitle(node)
        }
        Text(stringResource(Res.string.dep_transitive), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
        if (onExclude != null) RowActionMenu(stringResource(Res.string.dep_more_actions, node.name), stringResource(Res.string.dep_exclude_named, node.name), CaIcons.close) { onExclude(node) }
    }
}

/** A directly-declared Maven library (jar/aar) whose transitives can carry exclusions. */
private fun UiDependencyNode.excludable(): Boolean = (kind == UiDepKind.Jar || kind == UiDepKind.Aar) && !local

/** An excluded entry (group:name) under a declared dependency: dimmed, tagged "excluded", re-includable. */
@Composable
private fun ExcludedRow(exclusion: String, codeFont: FontFamily, onRemoveExclusion: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(40.dp).padding(start = nestedStart(1), end = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(CaIcons.close, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.outline)
        Text(exclusion, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont),
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Chip(stringResource(Res.string.dep_excluded), fill = MaterialTheme.colorScheme.surfaceContainerHigh, textColor = MaterialTheme.colorScheme.onSurfaceVariant)
        RowActionMenu(stringResource(Res.string.dep_options_excluded, exclusion), stringResource(Res.string.dep_remove_exclusion), CaIcons.plus, onRemoveExclusion)
    }
}

/** One entry of a row's overflow menu; a [destructive] one is drawn in the error colour. */
private class RowMenuItem(val label: String, val icon: ImageVector, val destructive: Boolean = false, val onClick: () -> Unit)

/** A row's overflow (⋮) menu with a single action item (e.g. "Exclude" / "Remove exclusion"). */
@Composable
private fun RowActionMenu(contentDesc: String, itemLabel: String, itemIcon: ImageVector, onClick: () -> Unit) =
    RowMenu(contentDesc, listOf(RowMenuItem(itemLabel, itemIcon, onClick = onClick)))

/** A row's overflow (⋮) menu: [items] in order, each closing the menu as it runs. */
@Composable
private fun RowMenu(contentDesc: String, items: List<RowMenuItem>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButtonCa(CaIcons.moreVert, contentDesc, onClick = { open = true }, boxSize = 40, iconSize = 20, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { item ->
                val color = if (item.destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                DropdownMenuItem(
                    text = { Text(item.label, color = color, style = MaterialTheme.typography.bodyLarge) },
                    leadingIcon = { Icon(item.icon, null, Modifier.size(16.dp), tint = if (item.destructive) color else MaterialTheme.colorScheme.onSurfaceVariant) },
                    onClick = { open = false; item.onClick() },
                )
            }
        }
    }
}

// ---- Add dependency (shared by the desktop dialog + phone sheet) --------------------------------

@Composable
internal fun AddDependencyContent(
    pane: DependenciesPaneState,
    codeFont: FontFamily,
    fileActions: FileActions,
    modifier: Modifier = Modifier,
    // True in the (mobile) bottom sheet: the results area fills the sheet height instead of capping at 360dp,
    // so a near-/full-screen sheet shows more results rather than empty space. False in the desktop dialog.
    fillHeight: Boolean = false,
) {
    val state = rememberAddDependencyState(pane, fileActions)
    val backend = pane.backend
    val moduleName = pane.moduleName
    val resolveState by backend.deps.depsState.collectAsState()

    // Module / local-file are SOURCES, not search modes: picking one takes over the body and the search
    // field steps aside, with the title row carrying the way back. Everything else is one search.
    val picking = state.mode == AddMode.Module || state.mode == AddMode.Local

    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (picking) IconButtonCa(
                CaIcons.arrowLeft, stringResource(Res.string.dep_back_to_search),
                onClick = { state.selectMode(AddMode.Library) }, boxSize = 32, iconSize = 18,
            )
            Text(
                if (picking) state.mode.label() else stringResource(Res.string.dep_add_dependency),
                color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
            )
        }

        // The only chrome above the results. There is no BOM mode to pick any more: a platform is recognised
        // from its POM-only packaging on the row that offers it, so one query covers libraries and BOMs both.
        if (!picking) OutlinedTextField(
            value = state.query,
            onValueChange = state::updateQuery,
            enabled = !state.busy,
            singleLine = true,
            placeholder = {
                Text(stringResource(Res.string.dep_search_hint), maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            leadingIcon = { Icon(CaIcons.search, null, Modifier.size(18.dp)) },
            trailingIcon = {
                if (state.searching) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            },
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont),
            shape = RoundedCornerShape(Ca.radius.control),
            modifier = Modifier.fillMaxWidth(),
        )

        if (!state.busy) AddOptions(state)

        state.error?.let { msg ->
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).background(MaterialTheme.colorScheme.error.copy(alpha = 0.10f), RoundedCornerShape(Ca.radius.sm)).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(CaIcons.warning, null, Modifier.size(15.dp), tint = MaterialTheme.colorScheme.error)
                Text(msg, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }

        // The results area: fills the sheet height on mobile (fillHeight), or caps at 360dp in the dialog.
        val listModifier = if (fillHeight) Modifier.fillMaxWidth().fillMaxHeight() else Modifier.fillMaxWidth().heightIn(max = 360.dp)

        // While adding: a live download panel. Otherwise: the results / picker for the chosen source.
        Crossfade(targetState = state.busy, animationSpec = tween(Motion.BASE), label = "addBody",
            modifier = if (fillHeight) Modifier.weight(1f) else Modifier) { isBusy ->
            if (isBusy) {
                Column(Modifier.fillMaxWidth().heightIn(min = 160.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Spacer(Modifier.height(20.dp))
                    CircularProgressIndicator(Modifier.size(28.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 3.dp)
                    Text(stringResource(Res.string.dep_adding, state.adding?.let(::shortCoord) ?: ""), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    Text(resolveState.message.ifBlank { stringResource(Res.string.dep_resolving_transitive) }, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    ResolveBar(resolveState.fraction)
                }
            } else if (state.mode == AddMode.Module) {
                LazyColumn(listModifier) {
                    if (state.moduleTargets.isEmpty()) item { EmptyRow(stringResource(Res.string.dep_no_other_modules)) }
                    itemsKeyed(state.moduleTargets, key = { it }) { target ->
                        ModuleTargetRow(target, Modifier.animateItem()) { state.add(target) }
                    }
                }
            } else if (state.mode == AddMode.Local) {
                LocalLibraryBody(
                    candidates = state.localCandidates,
                    canPick = state.canPickLocalFile,
                    codeFont = codeFont,
                    onPick = state::pickLocalFile,
                    onAttach = { path -> state.add(path) },
                )
            } else if (state.query.isBlank()) {
                AddEmptyState(state, backend, moduleName, listModifier)
            } else {
                val typed = sanitizeCoordinateInput(state.query)
                LazyColumn(listModifier) { distinctKeys {
                    // Direct add of a typed coordinate — the only way to add a versionless `group:name`
                    // (resolved against the module's imported platforms) or a coordinate not in the index.
                    if (looksLikeCoordinate(typed)) item("direct:$typed") {
                        DirectAddRow(typed, codeFont, Modifier.animateItem()) { asPlatform -> state.add(typed, asPlatform) }
                    }
                    itemsKeyed(state.results, key = { it.coordinate }) { hit ->
                        AddResultRow(hit, codeFont, Modifier.animateItem()) { state.add(hit.coordinate, hit.isBom) }
                    }
                    if (typed.length >= 2 && state.results.isEmpty() && !state.searching && !looksLikeCoordinate(typed)) item {
                        // "Nothing matched" and "nothing answered" ask different things of the user, and
                        // only one of them is something the app actually found out.
                        EmptyRow(
                            stringResource(
                                if (state.indexUnavailable) Res.string.dep_index_unreachable
                                else Res.string.dep_no_results,
                            ),
                        )
                    }
                    if (typed.length < 2) item { EmptyRow(stringResource(Res.string.dep_type_to_search)) }
                } }
            }
        }
    }
}

/** A BOM is published POM-only; that is what distinguishes it from a library on a search hit. */
private val UiArtifactHit.isBom: Boolean get() = packaging.equals("pom", ignoreCase = true)

/** Whether a typed coordinate names a BOM, by the Maven convention of a `-bom` artifact suffix. */
private fun coordinateIsBom(coordinate: String): Boolean =
    coordinate.split(":").getOrNull(1)?.let { it == "bom" || it.endsWith("-bom") } == true

/**
 * Scope + variant as ONE line that reads as a sentence ("implementation · All variants") and opens on tap.
 * Both were permanently-visible horizontally-scrolling chip rows, which cost two rows of the sheet on every
 * add while almost every add takes the defaults.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddOptions(state: AddDependencyState) {
    val allVariants = stringResource(Res.string.dep_all_variants)
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(Ca.radius.sm))
                .clickable(remember { MutableInteractionSource() }, null, onClick = state::toggleOptions)
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                stringResource(Res.string.dep_options_summary, state.configuration, state.variant ?: allVariants),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            Icon(
                if (state.optionsOpen) CaIcons.chevronUp else CaIcons.chevronDown,
                stringResource(Res.string.dep_show_options), Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.outline,
            )
        }
        AnimatedVisibility(state.optionsOpen, enter = expandVertically(tween(Motion.FAST)) + fadeIn(), exit = shrinkVertically(tween(Motion.FAST)) + fadeOut()) {
            Column(Modifier.padding(bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // FlowRow, not a horizontal scroller: every option stays reachable without a hidden swipe.
                OptionLabel(stringResource(Res.string.dep_scope))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    depConfigurations(state.androidModule, state.configuration).forEach { s ->
                        OptionChip(s, s == state.configuration) { state.selectConfiguration(s) }
                    }
                }
                if (state.variants.isNotEmpty()) {
                    OptionLabel(stringResource(Res.string.dep_variant))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        OptionChip(allVariants, state.variant == null) { state.selectVariant(null) }
                        state.variants.forEach { v -> OptionChip(v, v == state.variant) { state.selectVariant(v) } }
                    }
                }
            }
        }
    }
}

@Composable
private fun OptionLabel(text: String) {
    Text(text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
}

@Composable
private fun OptionChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1) },
        shape = RoundedCornerShape(Ca.radius.pill),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.secondaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    )
}

/**
 * What an empty query offers instead of a blank list: the one-tap Google libraries that used to sit in a
 * permanent "suggested" chip row, and the two non-search sources (another module, a local file) that used to
 * be modes you had to choose BEFORE you could type anything.
 */
@Composable
private fun AddEmptyState(
    state: AddDependencyState,
    backend: IdeBackend,
    moduleName: String,
    modifier: Modifier,
) {
    LazyColumn(modifier) { distinctKeys {
        item("quick-header") { SectionLabel(stringResource(Res.string.dep_quick_start)) }
        item("firebase") {
            AddSourceRow("F", Ide.colors.warning, "Firebase", stringResource(Res.string.dep_firebase_subtitle)) {
                state.quickAdd("Firebase") { backend.deps.addFirebase(moduleName) }
            }
        }
        item("play-auth") {
            AddSourceRow("G", Ide.colors.info, "Play Services Auth", stringResource(Res.string.dep_play_auth_subtitle)) {
                state.quickAdd("Play Services Auth") { backend.deps.addGooglePlayServices(moduleName, listOf("com.google.android.gms:play-services-auth:21.2.0")) }
            }
        }
        item("maps") {
            AddSourceRow("G", Ide.colors.info, "Maps", stringResource(Res.string.dep_maps_subtitle)) {
                state.quickAdd("Maps") { backend.deps.addGooglePlayServices(moduleName, listOf("com.google.android.gms:play-services-maps:19.0.0")) }
            }
        }
        item("location") {
            AddSourceRow("G", Ide.colors.info, "Location", stringResource(Res.string.dep_location_subtitle)) {
                state.quickAdd("Location") { backend.deps.addGooglePlayServices(moduleName, listOf("com.google.android.gms:play-services-location:21.3.0")) }
            }
        }
        item("sources-header") {
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            SectionLabel(stringResource(Res.string.dep_other_sources))
        }
        item("module") {
            AddSourceRow("M", MaterialTheme.colorScheme.primary, stringResource(Res.string.dep_mode_module), stringResource(Res.string.dep_source_module)) {
                state.selectMode(AddMode.Module)
            }
        }
        item("local") {
            AddSourceRow("L", Ide.colors.run, stringResource(Res.string.dep_mode_local), stringResource(Res.string.dep_source_local)) {
                state.selectMode(AddMode.Local)
            }
        }
    } }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
    )
}

/** A one-tap entry in the empty state — a quick-add library or a non-search source. */
@Composable
private fun AddSourceRow(letter: String, color: Color, title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(Ca.radius.sm))
            .clickable(remember { MutableInteractionSource() }, null, onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox(letter, color)
        Column(Modifier.weight(1f)) {
            Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(CaIcons.chevronRight, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.outline)
    }
}

/** A pickable module to depend on (Module mode). */
@Composable
private fun ModuleTargetRow(name: String, modifier: Modifier, onAdd: () -> Unit) {
    Row(
        modifier.fillMaxWidth().height(48.dp).clickable(remember { MutableInteractionSource() }, null, onClick = onAdd).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox("M", MaterialTheme.colorScheme.primary)
        Text(":$name", color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButtonCa(CaIcons.plus, stringResource(Res.string.dep_add_named, name), onClick = onAdd, active = true, boxSize = 32, iconSize = 18)
    }
}

/** A row offering to add the literally-typed coordinate (handles versionless `group:name` + BOMs). */
@Composable
private fun DirectAddRow(coordinate: String, codeFont: FontFamily, modifier: Modifier, onAdd: (asPlatform: Boolean) -> Unit) {
    val (group, name, version) = splitCoordinate(coordinate)
    val parts = coordinate.split(":")
    // `name:version` (2nd segment version-like) is a full add whose group is inferred by search; only a
    // `group:name` whose 2nd segment is NOT a version is truly versionless (a BOM supplies the version).
    val secondIsVersion = parts.getOrNull(1)?.firstOrNull()?.isDigit() == true
    val versionless = parts.size == 2 && !secondIsVersion
    val inferGroup = parts.size == 2 && secondIsVersion
    // No Platform mode to select any more: a typed `…:…-bom:…` imports itself as a platform.
    val isBom = coordinateIsBom(coordinate)
    val color = if (isBom) Ide.colors.info else MaterialTheme.colorScheme.primary
    val explainer = when {
        isBom -> stringResource(Res.string.dep_import_as_platform)
        versionless -> stringResource(Res.string.dep_add_versionless)
        inferGroup -> stringResource(Res.string.dep_add_infer_group)
        else -> stringResource(Res.string.dep_add_exact)
    }
    Row(
        modifier.fillMaxWidth().height(52.dp).clickable(remember { MutableInteractionSource() }, null) { onAdd(isBom) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox(if (isBom) "B" else "+", color)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont),
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (version.isNotEmpty()) VersionTag(version, codeFont)
            }
            // The group leads the subtitle when it's known, so the row still says WHICH artifact this is;
            // the explainer follows because a typed coordinate can mean several different adds.
            Text(
                if (group.isNotEmpty()) "$group · $explainer" else explainer,
                color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        IconButtonCa(CaIcons.plus, stringResource(Res.string.dep_add_named, coordinate), onClick = { onAdd(isBom) }, active = true, boxSize = 32, iconSize = 18)
    }
}

/**
 * The Local-file add mode: pick a `.jar`/`.aar` from the device (copied into the module's `libs/`), or
 * attach one already in the project tree (e.g. imported earlier). AAR compatibility is enforced by the
 * backend; rejected picks surface as the inline error.
 */
@Composable
private fun LocalLibraryBody(
    candidates: List<String>,
    canPick: Boolean,
    codeFont: FontFamily,
    onPick: () -> Unit,
    onAttach: (String) -> Unit,
) {
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) { distinctKeys {
        if (canPick) item("pick") {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(Ca.radius.md))
                    .clickable(remember { MutableInteractionSource() }, null, onClick = onPick)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(CaIcons.plus, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(Res.string.dep_choose_local_file), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(stringResource(Res.string.dep_copied_into_libs), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (candidates.isNotEmpty()) {
            item("from-project") {
                Text(stringResource(Res.string.dep_already_in_project), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
            }
            itemsKeyed(candidates, key = { "local:$it" }) { path ->
                LocalCandidateRow(path, codeFont, Modifier.animateItem()) { onAttach(path) }
            }
        }
        if (!canPick && candidates.isEmpty()) item("empty") {
            EmptyRow(stringResource(Res.string.dep_no_local_libs))
        }
    } }
}

/** A `.jar`/`.aar` file already in the project tree, offered for one-tap attach as a local library. */
@Composable
private fun LocalCandidateRow(path: String, codeFont: FontFamily, modifier: Modifier, onAttach: () -> Unit) {
    val fileName = path.substringAfterLast('/').substringAfterLast('\\')
    val isAar = fileName.endsWith(".aar", ignoreCase = true)
    Row(
        modifier.fillMaxWidth().height(52.dp).clickable(remember { MutableInteractionSource() }, null, onClick = onAttach).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox(if (isAar) "A" else "J", if (isAar) Ide.colors.run else Ide.colors.warning)
        Column(Modifier.weight(1f)) {
            Text(fileName, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(path, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall.copy(fontFamily = codeFont), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButtonCa(CaIcons.plus, stringResource(Res.string.dep_attach_named, fileName), onClick = onAttach, active = true, boxSize = 32, iconSize = 18)
    }
}

@Composable
private fun AddResultRow(hit: UiArtifactHit, codeFont: FontFamily, modifier: Modifier, onAdd: () -> Unit) {
    val isAar = hit.packaging.equals("aar", ignoreCase = true)
    val (group, name, version) = splitCoordinate(hit.coordinate)
    val letter = when {
        hit.isBom -> "B"
        isAar -> "A"
        else -> "J"
    }
    val letterColor = when {
        !hit.compatible -> MaterialTheme.colorScheme.error
        hit.isBom -> Ide.colors.info
        isAar -> Ide.colors.run
        else -> Ide.colors.warning
    }
    Row(
        modifier.fillMaxWidth().height(52.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LetterBox(letter, letterColor)
        // Two lines, matching the declared list: the artifact NAME (the part you actually recognise) and its
        // version read first, with the group demoted to the subtitle. A single `group:name:version` line put
        // the least distinctive part first and ellipsized away the version on any real coordinate.
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    name,
                    color = if (hit.compatible) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont),
                    fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                )
                if (version.isNotEmpty()) VersionTag(version, codeFont)
                // Says what the row will DO, now that there is no BOM mode to have chosen beforehand.
                if (hit.isBom) Box(
                    Modifier.background(Ide.colors.info.copy(alpha = 0.16f), RoundedCornerShape(Ca.radius.pill)).padding(horizontal = 6.dp, vertical = 1.dp),
                ) {
                    Text(stringResource(Res.string.dep_bom_badge), color = Ide.colors.info, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, maxLines = 1)
                }
            }
            // Line 2 is the GROUP on every row — including a BOM, whose badge already says what it is, so
            // the subtitle is free to carry the part that tells two same-named artifacts apart. Only a
            // rejected hit displaces it, because why it can't be added matters more than where it lives.
            val reason = hit.incompatibleReason?.takeIf { !hit.compatible }
            val subtitle = reason ?: group.ifEmpty { hit.packaging }
            Text(
                subtitle,
                color = if (reason != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = if (reason == null && group.isNotEmpty()) codeFont else FontFamily.Default),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (hit.compatible) IconButtonCa(CaIcons.plus, stringResource(Res.string.dep_add_named, hit.coordinate), onClick = onAdd, active = true, boxSize = 32, iconSize = 18)
        else Icon(CaIcons.warning, stringResource(Res.string.dep_incompatible), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
    }
}

/**
 * Split a typed or searched coordinate into (group, name, version). A search hit is always
 * `group:name:version`; a TYPED one may be `group:name` (versionless, a platform supplies the version) or
 * `name:version` (the group is inferred by search) — told apart by whether the 2nd segment looks like a
 * version. An unknown part comes back empty.
 */
private fun splitCoordinate(coordinate: String): Triple<String, String, String> {
    val parts = coordinate.split(":")
    return when {
        parts.size >= 3 -> Triple(parts[0], parts[1], parts[2])
        parts.size == 2 && parts[1].firstOrNull()?.isDigit() == true -> Triple("", parts[0], parts[1])
        parts.size == 2 -> Triple(parts[0], parts[1], "")
        else -> Triple("", coordinate, "")
    }
}

// ---- confirm dialog + toast ---------------------------------------------------------------------

@Composable
private fun ConfirmRemoveDialog(coordinate: String?, moduleName: String?, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    // Retain the last coordinate so the exit animation doesn't flash empty.
    var shown by remember { mutableStateOf<String?>(null) }
    if (coordinate != null) shown = coordinate
    DropdownOverlay(visible = coordinate != null, onDismiss = onDismiss, topPadding = 140.dp) {
        Column(
            Modifier.padding(horizontal = 12.dp).widthIn(max = 460.dp).fillMaxWidth()
                .background(Ide.colors.glassThick, RoundedCornerShape(Ca.radius.xl))
                .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.xl)).padding(20.dp),
        ) {
            Text(stringResource(Res.string.dep_remove_dependency), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(stringResource(Res.string.dep_remove_confirm, shown?.let(::shortCoord) ?: "", moduleName ?: ""),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Spacer(Modifier.weight(1f))
                DialogButton(stringResource(Res.string.cancel), destructive = false, onClick = onDismiss)
                DialogButton(stringResource(Res.string.remove), destructive = true, onClick = onConfirm)
            }
        }
    }
}

/**
 * Edit one declared library: its **version** (typed, or picked from the repository's published versions), its
 * **configuration**, and its transitive **exclusions**, applied in one re-resolve; a local jar/aar has only the
 * configuration. On a phone it is a Material full-screen dialog (close, title and Save in the top bar, the form
 * below), since it is a form with several parts; on a wide screen the same form is a dialog card.
 *
 * Save is enabled once something differs from the declaration. A Maven dependency saves through [onSave]; a
 * local one through [onApplyConfiguration], which offers Undo afterwards.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EditDependencySheet(
    backend: IdeBackend,
    moduleName: String,
    node: UiDependencyNode,
    codeFont: FontFamily,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onSave: (version: String, scope: String, exclusions: List<String>) -> Unit,
    androidModule: Boolean = false,
    /** Saves a local library, whose only setting is its configuration. */
    onApplyConfiguration: ((String) -> Unit)? = null,
    /** "Remove from module" at the foot of the form; null leaves it out. */
    onRemove: (() -> Unit)? = null,
) {
    val state = rememberEditDependencyState(backend, moduleName, node)
    val save = {
        if (onApplyConfiguration != null) onApplyConfiguration(state.configuration)
        else onSave(state.trimmedVersion, state.configuration, state.parsedExclusions)
    }

    if (!expanded) {
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            EditDependencyFullScreen(state, node, codeFont, androidModule, onDismiss, save, onRemove)
        }
        return
    }

    DropdownOverlay(visible = true, onDismiss = onDismiss, topPadding = 80.dp) {
        BoxWithConstraints {
            // Capped at the room the host gives it, so a tall form scrolls instead of overflowing.
            val maxCardHeight = maxHeight
            Column(
                Modifier.padding(horizontal = 12.dp).widthIn(max = 560.dp).fillMaxWidth()
                    .background(Ide.colors.glassThick, RoundedCornerShape(Ca.radius.xl)).border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.xl))
                    .heightIn(max = maxCardHeight)
                    .padding(horizontal = 24.dp, vertical = 20.dp),
            ) {
                Text(stringResource(Res.string.dep_edit_dependency), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    EditDependencyForm(state, node, codeFont, androidModule, onRemove)
                }
                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) }
                    Button(onClick = save, enabled = state.changed) { Text(stringResource(Res.string.save)) }
                }
            }
        }
    }
}

/**
 * The phone layout of [EditDependencySheet]: Material's full-screen dialog, with close, the title and Save in
 * the top bar and the form below. Apart from the `Dialog` that hosts it so a snapshot can draw it without
 * opening a window of its own.
 */
@Composable
internal fun EditDependencyFullScreen(
    state: EditDependencyState,
    node: UiDependencyNode,
    codeFont: FontFamily,
    androidModule: Boolean,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onRemove: (() -> Unit)?,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().height(64.dp).padding(start = 4.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButtonCa(CaIcons.close, stringResource(Res.string.close), onClick = onDismiss, boxSize = 48, iconSize = 22, tint = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(Res.string.dep_edit_dependency), color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 4.dp))
                TextButton(onClick = onSave, enabled = state.changed) {
                    Text(stringResource(Res.string.save), style = MaterialTheme.typography.labelLarge)
                }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                EditDependencyForm(state, node, codeFont, androidModule, onRemove)
            }
        }
    }
}

/**
 * The edit form shared by the full-screen and dialog layouts: what is being edited, then its version, its
 * configuration and its exclusions as labelled fields, the downloaded copies only when there are some, and
 * "Remove from module" last.
 */
@Composable
private fun EditDependencyForm(
    state: EditDependencyState,
    node: UiDependencyNode,
    codeFont: FontFamily,
    androidModule: Boolean,
    onRemove: (() -> Unit)?,
) {
    // What is being edited, as its row shows it.
    Row(Modifier.padding(top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        DepBadge(node)
        Column(Modifier.weight(1f)) {
            Text(node.name, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium.copy(fontFamily = codeFont),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (node.local) depSubtitle(node).orEmpty() else node.group,
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }

    // A local jar/aar is its own files: no version to pick and no transitive graph to exclude from.
    if (!node.local) {
        SheetSection(stringResource(Res.string.dep_section_version))
        VersionField(state, codeFont)
    }

    SheetSection(stringResource(Res.string.dep_configuration))
    ConfigurationChoices(selected = state.configuration, androidModule = androidModule, onSelect = state::selectConfiguration, collapseRare = false)

    if (!node.local) {
        SheetSection(stringResource(Res.string.dep_section_exclusions))
        OutlinedTextField(
            value = state.exclusionsText,
            onValueChange = state::updateExclusions,
            modifier = Modifier.fillMaxWidth(),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont),
            placeholder = { Text(stringResource(Res.string.dep_exclusions_hint), style = MaterialTheme.typography.bodyMedium) },
            supportingText = { Text(stringResource(Res.string.dep_exclusions_help)) },
        )
        // Storage housekeeping, not part of the declaration: only worth a section when there is something to delete.
        if (state.showDownloaded && state.cached.isNotEmpty()) {
            SheetSection(stringResource(Res.string.dep_section_downloaded))
            Text(stringResource(Res.string.dep_downloaded_help), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            DownloadedList(state.cached, activeVersion = node.version, codeFont = codeFont, onDelete = state::deleteCached)
        }
    }

    if (onRemove != null) {
        Spacer(Modifier.height(16.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        TextButton(onClick = onRemove, contentPadding = PaddingValues(horizontal = 8.dp), modifier = Modifier.padding(top = 8.dp)) {
            Icon(CaIcons.trash, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(Res.string.dep_remove_from_module), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/**
 * The version as a Material outlined field: type one, or open the menu of published versions (newest first,
 * the current one checked). A newer release than the declared one shows as a chip under the field.
 */
@Composable
private fun VersionField(state: EditDependencyState, codeFont: FontFamily) {
    var open by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val fieldWidth = maxWidth
        OutlinedTextField(
            value = state.versionText,
            onValueChange = state::updateVersion,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont),
            placeholder = { Text(stringResource(Res.string.dep_version_hint)) },
            trailingIcon = {
                if (state.loadingVersions) CircularProgressIndicator(Modifier.size(18.dp), color = MaterialTheme.colorScheme.outline, strokeWidth = 2.dp)
                else if (state.versions.isNotEmpty()) IconButtonCa(
                    if (open) CaIcons.chevronUp else CaIcons.chevronDown, stringResource(Res.string.dep_section_version),
                    onClick = { open = !open }, boxSize = 40, iconSize = 20, tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            supportingText = when {
                state.loadingVersions -> ({ Text(stringResource(Res.string.dep_loading_versions)) })
                state.versions.isEmpty() -> ({ Text(stringResource(Res.string.dep_versions_load_failed)) })
                else -> null
            },
        )
        // As wide as the field it belongs to, as Material's exposed dropdown is.
        CaDropdownMenu(expanded = open, onDismissRequest = { open = false }, modifier = Modifier.width(fieldWidth)) {
            state.versions.forEach { v ->
                val current = v == state.versionText
                DropdownMenuItem(
                    text = { Text(v, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = codeFont), color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface) },
                    trailingIcon = if (current) ({ Icon(CaIcons.check, stringResource(Res.string.dep_selected), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary) }) else null,
                    onClick = { state.updateVersion(v); open = false },
                )
            }
        }
    }
    state.newest?.let { newest -> if (state.updateAvailable && state.versionText != newest) {
        Spacer(Modifier.height(8.dp))
        UpdateHintChip(newest) { state.updateVersion(newest) }
    } }
}

/** A configuration's one-line explanation, or null for one the IDE does not describe (a plugin's own). */
@Composable
private fun configurationDescription(configuration: String): String? = when (configuration) {
    "implementation" -> stringResource(Res.string.dep_config_desc_implementation)
    "api" -> stringResource(Res.string.dep_config_desc_api)
    "compileOnly" -> stringResource(Res.string.dep_config_desc_compile_only)
    "runtimeOnly" -> stringResource(Res.string.dep_config_desc_runtime_only)
    "testImplementation" -> stringResource(Res.string.dep_config_desc_test)
    "natives" -> stringResource(Res.string.dep_config_desc_natives)
    DESUGARING_CONFIGURATION -> stringResource(Res.string.dep_config_desc_desugaring)
    else -> null
}

/** The configurations nearly every dependency uses, shown first; the rest wait behind "More configurations". */
private val COMMON_CONFIGURATIONS = listOf("implementation", "api", "compileOnly", "runtimeOnly")

/**
 * The configuration as a Material radio list: one choice among options that each need a word of explanation,
 * the Gradle name as written and what it means beneath it. The whole row is the target, and the group reads as
 * one to a screen reader. The rarer ones fold under "More configurations", open from the start when the current
 * one is among them.
 */
@Composable
private fun ConfigurationChoices(selected: String, androidModule: Boolean, onSelect: (String) -> Unit, collapseRare: Boolean = true) {
    val all = depConfigurations(androidModule, selected).let { if (selected in it) it else it + selected }
    val more = all.filter { it !in COMMON_CONFIGURATIONS }
    var showMore by remember { mutableStateOf(!collapseRare || selected in more) }
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        all.filter { it in COMMON_CONFIGURATIONS || showMore }.forEach { configuration ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.control))
                    .selectable(selected = configuration == selected, role = Role.RadioButton, onClick = { onSelect(configuration) })
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RadioButton(selected = configuration == selected, onClick = null)
                Column(Modifier.weight(1f)) {
                    Text(configuration, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge)
                    configurationDescription(configuration)?.let {
                        Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        if (more.isNotEmpty() && !showMore) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.control)).clickable { showMore = true }
                    .padding(vertical = 12.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(20.dp).padding(start = 2.dp), contentAlignment = Alignment.Center) {
                    Icon(CaIcons.chevronDown, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(Res.string.dep_config_more), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                    Text(more.joinToString(", "), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** A small section header inside the edit sheet. */
@Composable
private fun SheetSection(label: String) {
    Spacer(Modifier.height(14.dp))
    Text(label.uppercase(), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.eyebrow, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(6.dp))
}


/** The "↑ newest X" affordance shown when a newer release than the current version is published. */
@Composable
private fun UpdateHintChip(newest: String, onClick: () -> Unit) {
    Row(
        Modifier.background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(Ca.radius.pill))
            .clickable(remember { MutableInteractionSource() }, null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(CaIcons.chevronUp, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
        Text(newest, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/**
 * The versions of an artifact already downloaded to the shared cache, each with its size on disk and a
 * delete button. The version currently in use is highlighted and can't be deleted from here (a build needs
 * it); the rest are old downloads that can be removed to reclaim storage. Internally scrolls when long.
 */
@Composable
private fun DownloadedList(cached: List<UiCachedVersion>, activeVersion: String, codeFont: FontFamily, onDelete: (String) -> Unit) {
    Spacer(Modifier.height(8.dp))
    if (cached.isEmpty()) {
        Text(stringResource(Res.string.dep_downloaded_empty), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(vertical = 6.dp))
        return
    }
    // Clipped to its own shape before anything is drawn, so the in-use row's highlight follows the rounded
    // corners instead of painting square past them.
    Column(
        Modifier.fillMaxWidth().heightIn(max = 176.dp)
            .clip(RoundedCornerShape(Ca.radius.control))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(Ca.radius.control))
            .verticalScroll(rememberScrollState()),
    ) {
        cached.forEach { cv ->
            val active = cv.version == activeVersion
            Row(
                Modifier.fillMaxWidth().height(38.dp)
                    .background(if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(cv.version, color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont), fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(formatBytes(cv.bytes), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                if (active) Text(stringResource(Res.string.dep_in_use), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 6.dp))
                else IconButtonCa(CaIcons.close, stringResource(Res.string.dep_delete_version_named, cv.version), onClick = { onDelete(cv.version) }, boxSize = 28, iconSize = 15, tint = MaterialTheme.colorScheme.outline)
            }
        }
    }
}

/** Human-readable byte size (B / KB / MB / GB), one decimal — matches the Storage screen's formatting. */
private fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "${round1(kb)} KB"
    val mb = kb / 1024.0
    if (mb < 1024) return "${round1(mb)} MB"
    return "${round1(mb / 1024.0)} GB"
}

private fun round1(v: Double): String {
    val scaled = (v * 10).roundToInt()
    return "${scaled / 10}.${scaled % 10}"
}

@Composable
private fun DialogButton(label: String, destructive: Boolean, onClick: () -> Unit) {
    val fill = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.surfaceContainerHighest
    val fg = if (destructive) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier.background(fill, RoundedCornerShape(Ca.radius.control)).clickable(interaction, null, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 9.dp),
    ) {
        Text(label, color = fg, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ToastHost(toast: ToastMsg?, modifier: Modifier, onAction: () -> Unit = {}) {
    Box(modifier.fillMaxWidth().padding(bottom = 28.dp), contentAlignment = Alignment.Center) {
        AnimatedVisibility(
            visible = toast != null,
            enter = slideInVertically(tween(Motion.BASE, easing = Motion.spring)) { it } + fadeIn(tween(Motion.BASE)),
            exit = slideOutVertically(tween(Motion.FAST)) { it } + fadeOut(tween(Motion.FAST)),
        ) {
            val t = toast
            Row(
                Modifier.background(Ide.colors.glassThick, RoundedCornerShape(Ca.radius.pill))
                    .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.pill)).padding(horizontal = 16.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(if (t?.error == true) CaIcons.warning else CaIcons.check, null, Modifier.size(16.dp), tint = if (t?.error == true) MaterialTheme.colorScheme.error else Ide.colors.run)
                Text(t?.text ?: "", color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                t?.actionLabel?.let { label ->
                    TextButton(onClick = onAction, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp), modifier = Modifier.height(32.dp)) {
                        Text(label, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

// ---- small shared pieces ------------------------------------------------------------------------

@Composable
private fun ViewToggle(view: DepView, onSelect: (DepView) -> Unit, compact: Boolean = false) {
    Row(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.sm)).padding(2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        DepView.entries.forEach { v -> SegItem(v.icon, v.label(), v == view, compact) { onSelect(v) } }
    }
}

@Composable
private fun TabToggle(tab: DepTab, onSelect: (DepTab) -> Unit, compact: Boolean = false) {
    Row(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.sm)).padding(2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        DepTab.entries.forEach { t -> SegItem(t.icon, t.label(), t == tab, compact) { onSelect(t) } }
    }
}

@Composable
private fun SegItem(icon: ImageVector, label: String, active: Boolean, compact: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent, tween(Motion.FAST), label = "segBg")
    Row(
        Modifier.background(bg, RoundedCornerShape(Ca.radius.xs)).clickable(remember { MutableInteractionSource() }, null, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, label, Modifier.size(14.dp), tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        if (!compact) Text(label, color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
    }
}


@Composable
private fun DepBadge(node: UiDependencyNode, small: Boolean = false) {
    val (letter, color) = when (node.kind) {
        UiDepKind.Jar -> "J" to Ide.colors.warning
        UiDepKind.Aar -> "A" to Ide.colors.run
        UiDepKind.Module -> "M" to MaterialTheme.colorScheme.primary
        UiDepKind.Sdk -> "S" to Ide.colors.info
        UiDepKind.Platform -> "B" to Ide.colors.info   // a BOM (bill of materials) — version source, no artifact
    }
    LetterBox(letter, if (node.compatible) color else MaterialTheme.colorScheme.error, size = if (small) 16 else 20)
}

@Composable
private fun LetterBox(letter: String, color: Color, size: Int = 20) {
    Box(Modifier.size(size.dp).background(color.copy(alpha = 0.18f), RoundedCornerShape(Ca.radius.xs)), contentAlignment = Alignment.Center) {
        Text(letter, color = color, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
    }
}

// ---- scope + conflict indicators (compact, icon-first; full text on hover/long-press) -----------

/** The compact representation of a dependency scope: a single letter + the full name (for the tooltip). */
private enum class ScopeStyle(val letter: String, val full: String) {
    IMPLEMENTATION("I", "implementation"), API("A", "api"), COMPILE_ONLY("C", "compileOnly"),
    RUNTIME_ONLY("R", "runtimeOnly"), TEST("T", "testImplementation"), OTHER("·", "")
}

private fun scopeStyle(scope: String): ScopeStyle = when (scope.lowercase().replace("_", "").replace("-", "")) {
    "api" -> ScopeStyle.API
    "compileonly" -> ScopeStyle.COMPILE_ONLY
    "runtimeonly" -> ScopeStyle.RUNTIME_ONLY
    "testimplementation", "test" -> ScopeStyle.TEST
    "implementation" -> ScopeStyle.IMPLEMENTATION
    else -> ScopeStyle.OTHER
}

/** A scope shown as a color-coded letter badge (`I`/`A`/`C`/`R`/`T`) — the full name is the tooltip. Round
 *  (vs. the square kind badge) so the two never read as the same thing on one row. */
@Composable
private fun ScopeBadge(scope: String) {
    val style = scopeStyle(scope)
    val color = when (style) {
        ScopeStyle.API -> Ide.colors.run                 // exported (api) — like a module's compile surface
        ScopeStyle.IMPLEMENTATION -> MaterialTheme.colorScheme.primary
        ScopeStyle.COMPILE_ONLY -> Ide.colors.info
        ScopeStyle.RUNTIME_ONLY -> Ide.colors.warning
        ScopeStyle.TEST -> MaterialTheme.colorScheme.outline
        ScopeStyle.OTHER -> MaterialTheme.colorScheme.outline
    }
    WithTooltip(style.full.ifEmpty { scope }) {
        Box(Modifier.size(18.dp).background(color.copy(alpha = 0.18f), RoundedCornerShape(Ca.radius.pill)), contentAlignment = Alignment.Center) {
            Text(style.letter, color = color, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        }
    }
}

/** A small pill marking a declared dependency as scoped to one build variant (e.g. `debug`). */
@Composable
private fun VariantBadge(variant: String) {
    WithTooltip(stringResource(Res.string.dep_variant_only_tooltip, variant)) {
        Box(
            Modifier.background(MaterialTheme.colorScheme.outline.copy(alpha = 0.14f), RoundedCornerShape(Ca.radius.pill))
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(variant, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

/** A conflict that's worth flagging on the row: a warning glyph; the requested→chosen detail is the tooltip. */
@Composable
private fun ConflictBadge(conflict: UiVersionConflict) {
    WithTooltip(stringResource(Res.string.dep_version_conflict_tooltip, conflict.requested.joinToString(" vs "), conflict.chosen)) {
        Icon(CaIcons.warning, stringResource(Res.string.dep_version_conflict), Modifier.size(16.dp), tint = Ide.colors.warning)
    }
}

/** A version conflict worth surfacing per-row: the requested versions span more than one MAJOR version
 *  (semver-incompatible). A pure patch/minor difference is resolved newest-wins with no risk, so it's only
 *  counted in the summary, never painted on the row. */
private fun isRealConflict(c: UiVersionConflict): Boolean =
    c.requested.mapNotNull(::majorOf).toSet().size > 1

/** The leading numeric (major) component of a Maven version, or null when it doesn't start with a number. */
private fun majorOf(v: String): Int? =
    v.trimStart('v', 'V', '[', '(', ' ').takeWhile { it.isDigit() }.toIntOrNull()

/** Wrap [content] with a hover (desktop) / long-press (touch) tooltip showing [text]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WithTooltip(text: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberPlainTooltipPositionProvider(),
        tooltip = { PlainTooltip { Text(text, style = MaterialTheme.typography.labelSmall) } },
        state = rememberTooltipState(),
    ) { content() }
}

/**
 * A quiet, collapsible summary of version conflicts. Real (major-version) clashes are listed for review
 * and the banner opens by default; when every clash is a benign newest-wins difference it stays a single
 * muted, collapsed line so it never floods the list. [realArtifacts] are the `group:name`s of real clashes.
 */
@Composable
private fun ConflictSummaryBanner(conflicts: List<UiVersionConflict>, realArtifacts: Set<String>, codeFont: FontFamily, modifier: Modifier = Modifier) {
    val real = conflicts.filter { it.artifact in realArtifacts }
    val benign = conflicts.filterNot { it.artifact in realArtifacts }
    // Collapsed until asked for. This used to open itself whenever any requested versions spanned a major
    // version, which nags on a project that resolves and builds perfectly well — newest-wins is the
    // normal, correct outcome. The count stays visible; the detail is one tap away.
    var open by remember(conflicts) { mutableStateOf(false) }
    val color = if (real.isNotEmpty()) Ide.colors.warning else MaterialTheme.colorScheme.outline
    val title = if (real.isNotEmpty()) pluralStringResource(Res.plurals.dep_conflicts_to_review, real.size, real.size)
        else pluralStringResource(Res.plurals.dep_versions_auto_resolved, benign.size, benign.size)
    Column(
        modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
            .background(color.copy(alpha = 0.10f), RoundedCornerShape(Ca.radius.md))
            .border(1.dp, color.copy(alpha = 0.3f), RoundedCornerShape(Ca.radius.md)),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(remember { MutableInteractionSource() }, null) { open = !open }.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(if (real.isNotEmpty()) CaIcons.warning else CaIcons.info, null, Modifier.size(16.dp), tint = color)
            Text(title, color = color, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            if (real.isNotEmpty() && benign.isNotEmpty()) Text(stringResource(Res.string.dep_extra_auto_resolved, benign.size), color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.labelSmall)
            Icon(if (open) CaIcons.chevronUp else CaIcons.chevronDown, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.outline)
        }
        AnimatedVisibility(open, enter = expandVertically(tween(Motion.FAST)) + fadeIn(), exit = shrinkVertically(tween(Motion.FAST)) + fadeOut()) {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                real.forEach { ConflictLine(it, codeFont, highlight = true) }
                benign.forEach { ConflictLine(it, codeFont, highlight = false) }
            }
        }
    }
}

@Composable
private fun ConflictLine(c: UiVersionConflict, codeFont: FontFamily, highlight: Boolean) {
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (highlight) Icon(CaIcons.warning, null, Modifier.size(12.dp).padding(top = 2.dp), tint = Ide.colors.warning)
        Column {
            Text(c.artifact, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall.copy(fontFamily = codeFont), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${c.requested.joinToString(", ")} → ${c.chosen}", color = if (highlight) Ide.colors.warning else MaterialTheme.colorScheme.outline,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = codeFont), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun BannerCard(icon: ImageVector, color: Color, title: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
            .background(color.copy(alpha = 0.10f), RoundedCornerShape(Ca.radius.md))
            .border(1.dp, color.copy(alpha = 0.3f), RoundedCornerShape(Ca.radius.md)).padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(16.dp), tint = color)
            Text(title, color = color, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(4.dp))
        content()
    }
}

@Composable
private fun Empty(text: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun EmptyRow(text: String) {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * A dependency's identity, laid out for readability instead of one run-on `group:name:version` string:
 * the artifact **name** reads first (bold for a declared root, dimmed for a transitive), the **version**
 * sits beside it as a subtle monospace tag, and the **group** (or a "module"/"local"/"BOM" descriptor)
 * is the dimmed subtitle on the line below ([DepSubtitle]).
 */
@Composable
private fun DepPrimary(node: UiDependencyNode, codeFont: FontFamily, dimmed: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            primaryName(node),
            color = if (!node.compatible) MaterialTheme.colorScheme.error else if (dimmed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium.copy(fontFamily = codeFont),
            fontWeight = if (node.declared) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
        )
        if (node.version.isNotEmpty()) VersionTag(node.version, codeFont)
    }
}

@Composable
private fun DepSubtitle(node: UiDependencyNode, withScope: Boolean = false) {
    val scope = node.scope?.takeIf { withScope && it != "platform" }
    val text = listOfNotNull(depSubtitle(node), scope).joinToString(" · ").ifEmpty { null }
    text?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

/** The dimmed subtitle text: a localized kind descriptor, the Maven group, or null. */
@Composable
private fun depSubtitle(node: UiDependencyNode): String? = when {
    node.kind == UiDepKind.Module -> stringResource(Res.string.dep_subtitle_module)
    node.kind == UiDepKind.Platform -> node.group.ifEmpty { stringResource(Res.string.dep_subtitle_platform) }
    node.local -> if (node.kind == UiDepKind.Aar) stringResource(Res.string.dep_subtitle_local_aar) else stringResource(Res.string.dep_subtitle_local_jar)
    node.group.isNotEmpty() -> node.group
    else -> null
}

/** A small, dimmed monospace tag for a dependency's version, kept visually separate from its name. */
@Composable
private fun VersionTag(version: String, codeFont: FontFamily) {
    Box(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh, RoundedCornerShape(Ca.radius.xs)).padding(horizontal = 6.dp, vertical = 1.dp)) {
        Text(version, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall.copy(fontFamily = codeFont),
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

/** The primary label: a module reads as `:name`; everything else by its artifact/file name. */
private fun primaryName(node: UiDependencyNode): String =
    if (node.kind == UiDepKind.Module) ":${node.name}" else node.name

