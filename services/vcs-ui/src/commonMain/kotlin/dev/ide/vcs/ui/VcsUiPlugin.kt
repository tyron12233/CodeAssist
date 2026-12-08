package dev.ide.vcs.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.ide.ui.LeftPanelId
import dev.ide.ui.backend.UiVcsChange
import dev.ide.ui.backend.VcsService
import dev.ide.ui.ext.ScreenContribution
import dev.ide.ui.ext.TabDecoration
import dev.ide.ui.ext.TabDecorationContext
import dev.ide.ui.ext.TabDecorationContribution
import dev.ide.ui.ext.TabDotStyle
import dev.ide.ui.ext.ToolWindowAnchor
import dev.ide.ui.ext.ToolWindowContribution
import dev.ide.ui.ext.UiContributionScope
import dev.ide.ui.ext.UiPlugin
import dev.ide.ui.icons.IconTint
import dev.ide.ui.theme.Ide
import dev.ide.vcs.ui.generated.resources.Res
import dev.ide.vcs.ui.generated.resources.vcs_tab_changed
import dev.ide.vcs.ui.generated.resources.vcs_tab_conflict
import dev.ide.vcs.ui.generated.resources.vcs_tab_untracked
import org.jetbrains.compose.resources.stringResource

/**
 * Version control's Compose UI, as one self-contained plugin: the Git tool window plus the full screens its
 * deeper flows need (branches, history, a diff, sign-in, clone, and GitHub).
 *
 * Co-declared with its engine facet `VcsPlugin` as one `BuiltInPlugin` in ide-core's `BuiltInPlugins`, so a
 * single enable/disable decision governs both halves. The panel is the entry point; everything reached from
 * it is a screen rather than a nested sheet, because a sidebar panel is far too narrow for a branch list, a
 * commit history, or a diff on a phone.
 */
object VcsUiPlugin : UiPlugin {
    override val id: String = "vcs-ui"

    override fun contributeUi(scope: UiContributionScope) {
        scope.toolWindow(
            ToolWindowContribution(
                // The shell's source-control slot: registering under this id puts the panel in the rail
                // position the placeholder used to hold, and makes the phone bottom-nav slot that maps to it
                // open this panel. Nothing else claims the id.
                id = LeftPanelId.SOURCE,
                title = "Git",
                iconId = "git",
                anchor = ToolWindowAnchor.LEFT,
                order = 40,
                content = { ctx -> GitPanel(ctx) },
            ),
        )
        scope.screen(ScreenContribution(VcsService.SCREEN_BRANCHES, "Branches") { ctx -> BranchesScreen(ctx) })
        scope.screen(ScreenContribution(VcsService.SCREEN_HISTORY, "History") { ctx -> HistoryScreen(ctx) })
        scope.screen(ScreenContribution(VcsService.SCREEN_DIFF, "Diff") { ctx -> DiffScreen(ctx) })
        scope.screen(ScreenContribution(VcsService.SCREEN_ACCOUNTS, "Accounts") { ctx -> AccountsScreen(ctx) })
        scope.screen(ScreenContribution(VcsService.SCREEN_CLONE, "Clone") { ctx -> CloneScreen(ctx) })
        scope.screen(ScreenContribution(VcsService.SCREEN_STASHES, "Stashes") { ctx -> StashesScreen(ctx) })
        scope.screen(ScreenContribution(VcsService.SCREEN_GITHUB, "GitHub") { ctx -> GitHubScreen(ctx) })
        contributeTabDecorations(scope)
    }

    /**
     * What version control has to say about an open tab, as status dots on the tab strip.
     *
     * A conflict outranks the built-in error dot (order 40 against 100): a conflicted file is full of marker
     * lines, so its errors are a consequence of the conflict and saying "merge conflict" is the more useful
     * of the two. Everything else ranks below the built-ins, since a file differing from HEAD is the normal
     * state of the file you are working on, not news.
     *
     * Both draw as rings rather than filled dots: they are standing properties of the file, and a filled
     * amber dot already means unsaved edits.
     */
    private fun contributeTabDecorations(scope: UiContributionScope) {
        scope.tabDecoration(
            TabDecorationContribution("vcs.tab.conflict", order = 40) { tab ->
                if (changeOf(tab)?.conflicted == true) {
                    TabDecoration(IconTint.Error, stringResource(Res.string.vcs_tab_conflict), TabDotStyle.Outlined)
                } else {
                    null
                }
            },
        )
        scope.tabDecoration(
            TabDecorationContribution("vcs.tab.changed", order = 200) { tab ->
                val change = changeOf(tab)
                when {
                    change == null -> null
                    change.status == UiVcsChange.STATUS_UNTRACKED -> TabDecoration(
                        IconTint.Fixed(Ide.colors.gitUntracked), stringResource(Res.string.vcs_tab_untracked), TabDotStyle.Outlined,
                    )

                    !change.conflicted -> TabDecoration(
                        IconTint.Fixed(Ide.colors.gitModified), stringResource(Res.string.vcs_tab_changed), TabDotStyle.Outlined,
                    )

                    else -> null
                }
            },
        )
    }

    /**
     * The working-copy change of [tab]'s file, or null when it has none.
     *
     * Changes are reported relative to the working-copy root, which can sit above the project root, so the tab's
     * path is made relative to that root and looked up, rather than every change being joined onto the root:
     * that built a set of every change's absolute path, three times per tab on every status change, on the main
     * thread (thousands of strings per tab in a tree with many untracked files). Recomputed only when the status
     * or the tab changes.
     */
    @Composable
    private fun changeOf(tab: TabDecorationContext): UiVcsChange? {
        val status by tab.backend.vcs.status.collectAsState()
        return remember(status, tab.path) {
            val prefix = status.root.trimEnd('/') + "/"
            if (!status.present || status.root.isEmpty() || !tab.path.startsWith(prefix)) {
                null
            } else {
                val relative = tab.path.substring(prefix.length)
                status.conflicted.firstOrNull { it.path == relative }
                    ?: status.staged.firstOrNull { it.path == relative }
                    ?: status.unstaged.firstOrNull { it.path == relative }
            }
        }
    }
}
