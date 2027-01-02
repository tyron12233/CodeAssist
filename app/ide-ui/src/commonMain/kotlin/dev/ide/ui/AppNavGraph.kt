package dev.ide.ui

import dev.ide.ui.screens.HomeAiTab
import dev.ide.ui.screens.localizedFor
import dev.ide.ui.ext.HomeTabContext
import dev.ide.ui.ext.HomeTabContribution
import dev.ide.ui.ext.HomeTabRegistry
import dev.ide.ui.components.WinterCard
import dev.ide.ui.components.HalloweenCard
import dev.ide.ui.components.SeasonalCardMode
import dev.ide.ui.generated.resources.home_account
import dev.ide.ui.generated.resources.notif_title
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.screens.HomeSidebarItem
import androidx.compose.animation.Crossfade
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import dev.ide.ui.holiday.HolidayLedger
import dev.ide.ui.screens.countdown.CountdownCardStatus
import dev.ide.ui.screens.countdown.CountdownHomeCard
import dev.ide.ui.theme.LocalSeason
import dev.ide.ui.theme.Season
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.ProjectInfo
import dev.ide.ui.backend.VcsService
import dev.ide.ui.backend.UiStoreItem
import dev.ide.ui.backend.AgentService
import dev.ide.ui.components.BetaInfo
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.settings_title
import dev.ide.ui.ext.ScreenContext
import dev.ide.ui.ext.ScreenRegistry
import dev.ide.ui.navigation.ScreenHost
import dev.ide.ui.theme.Motion
import dev.ide.ui.screens.ModerationScreen
import dev.ide.ui.screens.NotificationBell
import dev.ide.ui.screens.NotificationsSheet
import dev.ide.ui.screens.PublisherProfileScreen
import dev.ide.ui.screens.YouScreen
import dev.ide.ui.screens.PublishingGuideScreen
import dev.ide.ui.screens.ChallengeBoardScreen
import dev.ide.ui.screens.ChallengePlayerScreen
import dev.ide.ui.screens.DailyChallengeScreen
import dev.ide.ui.screens.StoreSignInSheet
import dev.ide.ui.screens.SubmitProjectScreen
import dev.ide.ui.screens.CodeStyleScreen
import dev.ide.ui.screens.ColorSchemeScreen
import dev.ide.ui.screens.CreateProjectScreen
import dev.ide.ui.screens.EditorScreen
import dev.ide.ui.screens.ExportProjectScreen
import dev.ide.ui.screens.HomeScreen
import dev.ide.ui.screens.ImportPreviewScreen
import dev.ide.ui.screens.KeystoreCreateScreen
import dev.ide.ui.screens.KeystoreImportScreen
import dev.ide.ui.backend.IconSnippets
import dev.ide.ui.backend.UiInsertionTarget
import dev.ide.ui.screens.AppIconStudioScreen
import dev.ide.ui.screens.IconManagerScreen
import dev.ide.ui.screens.KeystoreManagerScreen
import dev.ide.ui.screens.LearnScreen
import dev.ide.ui.screens.LessonPlayerScreen
import dev.ide.ui.screens.LessonTrackScreen
import dev.ide.ui.screens.LearnPathScreen
import dev.ide.ui.screens.LessonBanner
import dev.ide.ui.screens.LearnAskScreen
import dev.ide.ui.screens.LearnDiscussionScreen
import dev.ide.ui.screens.LearnSolutionsScreen
import dev.ide.ui.screens.LearnThreadScreen
import dev.ide.ui.screens.ModuleConfigScreen
import dev.ide.ui.screens.ModulesTab
import dev.ide.ui.screens.LanguageServersScreen
import dev.ide.ui.screens.PluginsScreen
import dev.ide.ui.screens.ProjectsHomeScreen
import dev.ide.ui.screens.ExploreFeed
import dev.ide.ui.screens.ProjectsStoreScreen
import dev.ide.ui.screens.RunScreen
import dev.ide.ui.screens.SdkManagerScreen
import dev.ide.ui.screens.HubSection
import dev.ide.ui.screens.HubTarget
import dev.ide.ui.screens.HubTool
import dev.ide.ui.screens.hubSections
import dev.ide.ui.screens.HubTwoPaneBreakpoint
import dev.ide.ui.screens.SettingsHubPane
import dev.ide.ui.screens.SettingsHubScreen
import dev.ide.ui.screens.SettingsScreen
import dev.ide.ui.screens.SettingsView
import dev.ide.ui.screens.StorageScreen
import dev.ide.ui.screens.StoreItemScreen
import dev.ide.ui.screens.StoreSearchScreen
import dev.ide.ui.screens.SymbolMacroEditorScreen
import org.jetbrains.compose.resources.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Routes the current [CodeAssistAppState.screen] to its screen composable, animating between them with
 * [ScreenHost]. Every destination reads state from [app] and reports back through its intent functions, so
 * this layer only wires arguments and callbacks.
 *
 * @param state the active project's UI state, re-keyed per project by the caller.
 * @param dark whether the resolved theme is dark (for the editor's quick theme toggle).
 */
@Composable
internal fun AppNavGraph(
    app: CodeAssistAppState,
    state: IdeUiState,
    fileActions: FileActions,
    codeFont: FontFamily,
    dark: Boolean,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    // The destination the wide Settings pane last showed. Kept through Settings' own exit animation, when the
    // app has already moved on and the current screen is no longer one of its destinations.
    val lastHubPane = remember { arrayOf<HubTarget?>(null) }
    // The home screen's saved UI state (each tab's scroll position, the Explore shelves, an open store search),
    // kept while another screen is shown. Opening a listing from Explore replaces the home screen, and without
    // this, coming back rebuilt every list at the top. Home only: no other screen needs to outlive itself.
    val homeState = rememberSaveableStateHolder()
    BoxWithConstraints(modifier) {
        val twoPane = maxWidth >= HubTwoPaneBreakpoint
        SideEffect { app.hubTwoPane = twoPane }
        // On a wide window Settings and its destinations are ONE route: switching between them changes the
        // pane, not the screen, so the sidebar stays put instead of animating out and back in.
        val route = if (twoPane && app.isHubPane(app.screen)) Screen.Hub else app.screen
        // A plugin screen is one destination for every plugin page, so its page rides along as the sub-route.
        // A listing and a publisher page do the same: Back restores the previous page's arguments before the
        // screen changes, and an outgoing page reading live state re-rendered as that previous page (its loads
        // and image decodes restarting) for the whole slide out.
        val sub = when (route) {
            Screen.PluginScreen -> app.pluginScreenId to app.pluginScreenArgument
            Screen.StoreItem -> app.storeItem
            Screen.PublisherProfile -> app.publisherHandle
            else -> null
        }
        ScreenHost(route, back = app.navigatingBack, subRoute = sub, modifier = Modifier.fillMaxSize()) { s, page ->
            if (s == Screen.Hub && twoPane) {
                HubPaneRoute(app, rememberHubSections(app, state), lastHubPane) { target ->
                    when (target) {
                        is HubTarget.Page -> SettingsRoute(app, state, codeFont, fileActions, target.id)
                        is HubTarget.Tool -> AppRoute(screenOf(target.tool), app, state, fileActions, codeFont, dark, scope)
                    }
                }
            } else if (s == Screen.Projects) {
                homeState.SaveableStateProvider(HOME_STATE_KEY) { AppRoute(s, app, state, fileActions, codeFont, dark, scope) }
            } else {
                AppRoute(s, app, state, fileActions, codeFont, dark, scope, page)
            }
        }
    }
}

/**
 * Settings' destinations for where it was opened from: with a project open (entered from the editor) the
 * project-scoped pages join the app ones; from the picker only the app pages show. Re-read on every
 * navigation, so a page a plugin adds or drops is reflected the next time Settings is shown.
 */
@Composable
private fun rememberHubSections(app: CodeAssistAppState, state: IdeUiState): List<HubSection> {
    val global = !app.hubInProject
    val pages = remember(state.backend, global, app.screen) {
        state.backend.settings.settingsPages().filter { !global || it.scope == "app" }
    }
    // A user-configured language server is a program the IDE starts, which Android does not allow an app to
    // do for one it did not ship; there a language comes from a plugin instead.
    val servers = remember(state.backend) { state.backend.settings.languageServersSupported() }
    // "Use with Claude" is the agent plugin's screen, so it goes when that plugin is off or this build has
    // neither the local MCP server nor the relay.
    val claude = dev.ide.ui.components.rememberClaudeLinkState(state.backend).available
    val hidden = buildSet {
        if (!servers) add(HubTool.LanguageServers)
        if (!claude) add(HubTool.UseWithClaude)
    }
    val published by state.backend.settings.knownPluginDownloads.collectAsState()
    return hubSections(pages, hidden, badges = mapOf(HubTool.Plugins to published.count { it.updateAvailable }))
}

/**
 * Wide Settings: [SettingsHubPane]'s sidebar beside the destination that is open, which [route] renders with
 * the same arguments the full-screen route would give it.
 */
@Composable
private fun HubPaneRoute(
    app: CodeAssistAppState,
    sections: List<HubSection>,
    last: Array<HubTarget?>,
    route: @Composable (HubTarget) -> Unit,
) {
    hubTargetOf(app, app.screen)?.let { last[0] = it }
    val available = sections.flatMap { it.entries }.map { it.target }
    // Opened on Settings itself, or the last page is gone (a project page after the project closed): the
    // first destination, so the pane is never empty.
    val shown = last[0]?.takeIf { it in available } ?: available.firstOrNull() ?: return
    SettingsHubPane(
        sections = sections,
        selected = shown,
        onSelect = { openHubTarget(app, it) },
        onBack = { app.navigateTo(app.hubReturn) },
    ) {
        Crossfade(shown, animationSpec = tween(Motion.FAST), label = "hubPane") { pane -> route(pane) }
    }
}

/** The Settings destination [s] shows, or null for Settings itself and every screen outside it. */
private fun hubTargetOf(app: CodeAssistAppState, s: Screen): HubTarget? = when (s) {
    Screen.Settings -> app.settingsPageId?.let { HubTarget.Page(it) }
    Screen.CodeStyle -> HubTarget.Tool(HubTool.CodeStyle)
    Screen.ColorScheme -> HubTarget.Tool(HubTool.Colors)
    Screen.EditorSymbols -> HubTarget.Tool(HubTool.Symbols)
    Screen.SdkManager -> HubTarget.Tool(HubTool.SdkManager)
    Screen.KeystoreManager -> if (app.isHubPane(s)) HubTarget.Tool(HubTool.Keystore) else null
    Screen.Plugins -> HubTarget.Tool(HubTool.Plugins)
    Screen.LanguageServers -> HubTarget.Tool(HubTool.LanguageServers)
    Screen.Storage -> HubTarget.Tool(HubTool.Storage)
    else -> null
}

private fun screenOf(tool: HubTool): Screen = when (tool) {
    HubTool.Colors -> Screen.ColorScheme
    HubTool.CodeStyle -> Screen.CodeStyle
    HubTool.Symbols -> Screen.EditorSymbols
    HubTool.SdkManager -> Screen.SdkManager
    HubTool.Keystore -> Screen.KeystoreManager
    HubTool.Plugins -> Screen.Plugins
    HubTool.LanguageServers -> Screen.LanguageServers
    HubTool.Storage -> Screen.Storage
    HubTool.UseWithClaude -> Screen.PluginScreen
}

private fun openHubTarget(app: CodeAssistAppState, target: HubTarget) {
    when (target) {
        is HubTarget.Page -> app.openSettingsPage(target.id)
        // The keystore manager remembers that it was entered from Settings (its Back and its signing row).
        is HubTarget.Tool -> when (target.tool) {
            HubTool.Keystore -> app.openKeystoreManagerFromHub()
            // A plugin's screen: it opens over Settings, and Back returns here.
            HubTool.UseWithClaude -> app.openPluginScreen(AgentService.SCREEN_USE_WITH_CLAUDE)
            else -> app.navigateTo(screenOf(target.tool))
        }
    }
}

/**
 * A settings page. [pageId] null (nothing in the app opens Settings that way any more, but the route still
 * takes it) shows every page with its own category navigation.
 */
@Composable
private fun SettingsRoute(
    app: CodeAssistAppState,
    state: IdeUiState,
    codeFont: FontFamily,
    fileActions: FileActions,
    pageId: String?,
) {
    SettingsScreen(
        backend = state.backend,
        onBack = { app.navigateTo(Screen.Hub) },
        onSettingsChanged = app::reloadSettings,
        // The logs viewer is an editor overlay; only meaningful with a project open (not one closed behind Home).
        onOpenLogs = {
            if (app.projectOpen) {
                state.logsOpen = true
                app.navigateTo(Screen.Editor)
            }
        },
        view = if (app.hubInProject) SettingsView.All else SettingsView.Global,
        title = stringResource(Res.string.settings_title),
        codeFont = codeFont,
        fileActions = fileActions,
        pageId = pageId,
    )
}

/** The [rememberSaveableStateHolder] key the home screen's state is kept under. */
private const val HOME_STATE_KEY = "home"

/** One route's screen, with its arguments and callbacks wired to [app]. */
@Composable
private fun AppRoute(
    s: Screen,
    app: CodeAssistAppState,
    state: IdeUiState,
    fileActions: FileActions,
    codeFont: FontFamily,
    dark: Boolean,
    scope: CoroutineScope,
    page: Any? = null,
) {
    val backend = app.backend
    when (s) {
        Screen.Projects -> HomeRoute(app, state, fileActions)

        Screen.CreateProject -> CreateProjectScreen(
            backend = backend,
            onCancel = { app.navigateTo(Screen.Projects) },
            onCreated = { app.enterEditor() },
            initialTemplateId = app.createTemplateId,
        )

        Screen.ImportProject -> {
            val preview = app.importPreview
            val path = app.importArchivePath
            if (preview != null && path != null) {
                ImportPreviewScreen(
                    backend = backend,
                    archivePath = path,
                    preview = preview,
                    onCancel = app::cancelImportPreview,
                    onImported = app::finishImportPreview,
                )
            }
        }

        Screen.ExportProject -> {
            val target = app.exportTarget
            if (target != null) {
                ExportProjectScreen(
                    backend = backend,
                    project = target,
                    fileActions = fileActions,
                    initialAuthor = app.exportAuthor(),
                    onAuthorRemembered = app::rememberExportAuthor,
                    onReveal = if (fileActions.canReveal) ({ path -> fileActions.reveal(path) }) else null,
                    onSaveCopy = if (fileActions.canExport) ({ path -> fileActions.exportFile(path) }) else null,
                    onShare = if (fileActions.canShare) ({ path -> fileActions.share(path) }) else null,
                    onDone = app::finishExport,
                    // The other way to share the same project. Hidden when this build cannot publish.
                    onPublish = if (backend.store.submissionsAvailable()) {
                        // `target` is the project this export flow was opened for, so publishing
                        // continues with it rather than asking again.
                        { app.finishExport(); app.openSubmitProject(target) }
                    } else {
                        null
                    },
                )
            }
        }

        Screen.LearnPath -> LearnPathScreen(
            backend = backend,
            pathId = app.currentPathId,
            epoch = app.learnEpoch,
            onOpenTrack = app::openTrackFromPath,
            onBack = app::exitLearnPath,
        )

        Screen.LearnDiscussion -> LearnCommunityRoute(app, fileActions) { needSignIn ->
            LearnDiscussionScreen(
                backend = backend,
                lessonId = app.communityLessonId.orEmpty(),
                stepId = app.communityStepId,
                onBack = app::exitCommunity,
                onOpenThread = app::openThread,
                onAsk = { stepId -> app.openAsk(app.communityLessonId.orEmpty(), stepId) },
                onNeedSignIn = needSignIn,
            )
        }

        Screen.LearnThread -> LearnCommunityRoute(app, fileActions) { needSignIn ->
            LearnThreadScreen(
                backend = backend,
                threadId = app.communityThreadId.orEmpty(),
                onBack = app::exitCommunity,
                onNeedSignIn = needSignIn,
            )
        }

        Screen.LearnAsk -> LearnCommunityRoute(app, fileActions) { needSignIn ->
            LearnAskScreen(
                backend = backend,
                lessonId = app.communityLessonId.orEmpty(),
                stepId = app.communityStepId,
                prefillCode = app.askPrefill?.code,
                prefillError = app.askPrefill?.errorText,
                onBack = app::exitCommunity,
                onPosted = app::questionPosted,
                onNeedSignIn = needSignIn,
            )
        }

        Screen.LearnSolutions -> LearnCommunityRoute(app, fileActions) { needSignIn ->
            LearnSolutionsScreen(
                backend = backend,
                lessonId = app.communityLessonId.orEmpty(),
                stepId = app.communityStepId.orEmpty(),
                onBack = app::exitCommunity,
                onNeedSignIn = needSignIn,
            )
        }

        Screen.LessonTrack -> LessonTrackScreen(
            backend = backend,
            trackId = app.currentTrackId,
            epoch = app.learnEpoch,
            onOpenLesson = { id -> app.openLesson(id) },
            onBack = app::exitLessonTrack,
        )

        Screen.LessonPlayer -> LessonPlayerScreen(
            backend = backend,
            lessonId = app.currentLessonId,
            initialStep = app.lessonInitialStep,
            inlayHintsEnabled = state.inlayHintsEnabled,
            host = state.composePreviewHost,
            onExit = app::exitLessonPlayer,
            onOpenInEditor = if (app.lessonEditorUnavailable) null else app::openLessonInEditor,
            onOpenDiscussion = if (backend.learn.communityAvailable()) ({ lessonId, stepId -> app.openDiscussion(lessonId, stepId) }) else null,
        )

        Screen.ChallengePlayer -> ChallengePlayerScreen(
            backend = backend,
            date = app.challengeDate,
            inlayHintsEnabled = state.inlayHintsEnabled,
            onExit = app::exitChallenge,
            onSolved = app::refreshChallenges,
        )

        Screen.Countdown -> dev.ide.ui.screens.countdown.CountdownScreen(
            backend = backend,
            ledger = app.holidayLedger,
            schemes = app.colorSchemes,
            onBack = app::exitCountdown,
            onSolve = { date -> app.openChallenge(date) },
            onOpenLesson = app::openTrack,
            onOpenStore = {
                app.exitCountdown()
                app.selectHomeTab(HomeTab.Store)
            },
            onSchemeApplied = app::reloadColorScheme,
        )

        Screen.ChallengeBoard -> ChallengeBoardScreen(
            backend = backend,
            date = app.challengeDate,
            onBack = app::exitChallengeBoard,
        )

        Screen.PreviewMatch -> PreviewMatchRoute(app, state.composePreviewHost, fileActions)

        Screen.PublisherProfile -> {
            var signInVisible by remember { mutableStateOf(false) }
            PublisherProfileScreen(
                backend = backend,
                handle = ((page as? String) ?: app.publisherHandle).orEmpty(),
                onBack = app::navigateBack,
                onOpenItem = app::openStoreItem,
                // Following needs an account; null would hide the button, which is not the same as it
                // being unavailable, so it asks instead, over the profile the reader is on.
                onNeedSignIn = { signInVisible = true },
            )
            if (signInVisible) {
                StoreSignInSheet(
                    backend = backend,
                    onDismiss = { signInVisible = false },
                    onOpenUrl = if (fileActions.canOpenUrl) ({ url: String -> fileActions.openUrl(url) }) else null,
                )
            }
        }

        Screen.You -> YouScreen(
            backend = backend,
            onBack = app::navigateBack,
            onOpenItem = app::openStoreItemById,
            onOpenPublicProfile = app::openPublisher,
            onPublish = if (backend.store.submissionsAvailable()) ({ app.openSubmitProject() }) else null,
            onUpdateListing = if (backend.store.submissionsAvailable()) {
                ({ slug: String -> app.openSubmitProject(itemSlug = slug) })
            } else {
                null
            },
            // Signing out from here lands back on the store, so the only way this renders signed out is
            // a session that expired while it was open. Offering sign-in is the whole of that case.
            onSignIn = { app.navigateTo(Screen.Projects) },
            // Null in a build with no moderation transport; the screen additionally draws it only for
            // an account the profile says moderates.
            onModerate = if (backend.store.moderationAvailable()) ({ app.openModeration() }) else null,
            // Adding another account goes through the browser, as signing in does.
            onOpenUrl = if (fileActions.canOpenUrl) ({ url: String -> fileActions.openUrl(url) }) else null,
        )

        Screen.Moderation -> ModerationScreen(
            backend = backend,
            onBack = app::navigateBack,
            onOpenItem = app::openStoreItemById,
            onOpenPublisher = app::openPublisher,
            // A downloaded review copy opens like an installed project: the picker rescans, then it opens.
            onOpenProject = { path -> app.refreshProjects(); app.openInstalledProject(path) },
        )

        Screen.PublishingGuide -> PublishingGuideScreen(
            onBack = app::navigateBack,
            onPublish = if (backend.store.submissionsAvailable()) ({ app.openSubmitProject() }) else null,
        )

        Screen.SubmitProject -> SubmitProjectScreen(
            backend = backend,
            initialProject = app.submitProject,
            initialItemSlug = app.submitItemSlug,
            // Without this the screenshot picker has no host to ask, which reads on screen as an
            // "Add a screenshot" button that does nothing.
            fileActions = fileActions,
            onBack = app::navigateBack,
            // To the You screen on success, where the submission is now listed as in review: that is
            // where its state lives and where its decision will arrive.
            onSubmitted = app::finishSubmission,
        )

        Screen.StoreItem -> {
            // The page this instance shows, from the host: see the sub-route in AppNavGraph.
            val shown = (page as? UiStoreItem) ?: app.storeItem
            val storeScope = rememberCoroutineScope()
            // The bookmark IS the like now: saving a project is the signal that you rate it, so the
            // store counts saves publicly rather than asking twice for one opinion. Server-backed, with
            // the device list as the offline answer (see StoreLikes), which is why a reinstall or a
            // second device keeps the list.
            var saved by remember(shown?.id) {
                mutableStateOf(shown?.let { backend.store.isLiked(it.id) } == true)
            }
            StoreItemScreen(
                backend = backend,
                item = shown,
                onBack = app::navigateBack,
                onCreateFromTemplate = { id -> app.createProject(id) },
                isSaved = saved,
                onToggleSaved = shown?.let { current ->
                    {
                        val next = !saved
                        // Flip first: the local write is what makes the tap feel like it landed, and a
                        // refusal puts it back rather than leaving the button lying.
                        saved = next
                        storeScope.launch {
                            if (backend.store.setLike(current.id, next) != null) saved = !next
                        }
                    }
                },
                // Signing in to review needs a browser; null on a host that cannot open one, which the
                // sheet reports rather than working around.
                onOpenUrl = if (fileActions.canOpenUrl) ({ url: String -> fileActions.openUrl(url) }) else null,
                onOpenPublisher = { handle -> app.openPublisher(handle) },
                onGetPlugin = { id -> app.openGetPlugin(id) },
                // What "Open in editor" opens. Without it the button was inert, which is the half of
                // this the user could see; the other half was the feed's own Open re-downloading.
                onOpenInstalled = { path -> app.openInstalledProject(path) },
            )
        }

        // The editor needs a loaded project. The state already turns every stale way in back Home
        // ([CodeAssistAppState.projectOpen]); this is the backstop for an engine unloaded under the editor, which
        // must not compose a screen whose backend throws "No project is open" (a wrong Back target did, in 3.40.0).
        Screen.Editor -> if (app.epoch <= 0) {
            // A reopen closes the project for a moment; the editor comes back with it rather than leaving.
            if (!app.reopening) LaunchedEffect(Unit) { app.navigateTo(Screen.Projects) }
        } else EditorScreen(
            state = state,
            onToggleTheme = { app.toggleTheme(dark) },
            onOpenHub = { app.openHub(Screen.Editor) },
            onOpenIconManager = { app.openIconManager(Screen.Editor) },
            onNewImageAsset = { resDir -> app.openIconManager(Screen.Editor, resDir) },
            onOpenDependencies = { module -> app.openModuleConfig(module, ModulesTab.Dependencies) },
            onOpenModuleConfig = { module -> app.openModuleConfig(module, ModulesTab.App) },
            onCloseProject = { if (app.lessonInEditor) app.exitLessonEditor() else app.navigateTo(Screen.Projects) },
            closeProjectConfirm = app.confirmCloseProject,
            // Leaving a lesson's workspace needs no confirmation: its work is saved and it reopens with the lesson.
            onCloseProjectConfirmChange = { ask ->
                if (ask && app.lessonInEditor) app.exitLessonEditor() else app.confirmCloseProject = ask
            },
            onOpenRun = { app.navigateTo(Screen.Run) },
            onRunDockedChange = { app.runDocked = it },
            fileActions = fileActions,
            // A plugin this project was made with is missing (it was opened anyway, resumed, or opened from
            // somewhere that does not ask): say which, and offer the fix. Not in a lesson's workspace.
            projectNotice = if (app.lessonInEditor) null else {
                {
                    MissingPluginsBanner(
                        backend = state.backend,
                        rootPath = state.backend.project.rootPath,
                        epoch = app.epoch,
                        onResolve = app::resolveProjectPlugin,
                        onReopen = { app.reopenProject(state::saveAllNow) },
                    )
                }
            },
            topBanner = app.currentLessonId?.takeIf { app.lessonInEditor }?.let { lessonId ->
                {
                    LessonBanner(
                        backend = state.backend,
                        ui = state,
                        lessonId = lessonId,
                        initialStep = app.lessonInitialStep,
                        host = state.composePreviewHost,
                        onExit = app::exitLessonEditor,
                        onStepChanged = app::setLessonStep,
                        onOpenDiscussion = { stepId -> app.openDiscussion(lessonId, stepId) },
                        onAskForHelp = { stepId, code, error -> app.openAsk(lessonId, stepId, code, error) },
                        onOpenSolutions = { stepId -> app.openSolutions(lessonId, stepId) },
                    )
                }
            },
        )

        Screen.Run -> RunScreen(
            backend = state.backend,
            onBack = { app.navigateTo(Screen.Editor) },
            onOpenDiagnostic = { d ->
                d.file?.let {
                    state.openAtLine(it, d.line, d.column, d.detail)
                    app.navigateTo(Screen.Editor)
                }
            },
            onOpenSource = { path, offset ->
                state.openAt(path, offset)
                app.navigateTo(Screen.Editor)
            },
        )

        Screen.ModuleConfig -> ModuleConfigScreen(
            backend = state.backend,
            initialModule = app.configModule,
            initialTab = app.modulesTab,
            onBack = { app.navigateTo(Screen.Editor) },
            onOpenKeystoreManager = { app.openKeystoreManager(Screen.ModuleConfig, inProject = true) },
            codeFont = codeFont,
            fileActions = fileActions,
            onFilesRelocated = state::afterFilesRelocated,
        )

        Screen.SdkManager -> SdkManagerScreen(
            backend = state.backend,
            onBack = { app.navigateTo(Screen.Hub) },
            // A download that failed for want of space links straight to the screen that frees it.
            onOpenStorage = { app.navigateTo(Screen.Storage) },
        )

        // A plugin-contributed screen (ScreenRegistry). The route is generic: the contribution renders its
        // own body against the backend, the host bridges, and a Back that pops to wherever it came from.
        Screen.PluginScreen -> {
            // The page this instance shows comes from the host (its sub-route) rather than live app state:
            // navigating away clears `pluginScreenId` while [ScreenHost]'s AnimatedContent still composes this
            // branch for the exit animation, and a move to another plugin screen (a diff opening that file's
            // history) or Back to an earlier entry of the same one animates between two instances, each keeping
            // the page it was.
            @Suppress("UNCHECKED_CAST")
            val (shownId, shownArgument) = (page as? Pair<String?, Any?>) ?: (null to null)
            val contribution = shownId?.let { ScreenRegistry.find(it) }
            if (contribution != null) {
                val openInEditor = LocalPluginFileOpener.current
                val screenCtx = remember(backend, fileActions, app, openInEditor, shownArgument) {
                    object : ScreenContext {
                        override val backend = backend
                        override val fileActions = fileActions
                        override val argument = shownArgument
                        override fun back() = app.navigateBack()
                        override fun openScreen(id: String) = app.openPluginScreen(id)
                        override fun openFile(path: String, offset: Int) = openInEditor(path, offset)
                    }
                }
                // Keyed so each entry starts from fresh state: two entries of one screen with different
                // arguments are different pages, and one must not inherit the other's loaded content.
                key(shownId, shownArgument) { contribution.content(screenCtx) }
            }
        }

        Screen.LanguageServers -> LanguageServersScreen(backend = state.backend, onBack = { app.navigateTo(Screen.Hub) })

        Screen.Plugins -> PluginsScreen(
            backend = state.backend,
            onBack = {
                val back = app.pluginsReturn
                app.resetPluginsEntry()
                app.navigateTo(back)
            },
            onOpenUrl = if (fileActions.canOpenUrl) ({ url: String -> fileActions.openUrl(url) }) else null,
            startTab = app.pluginsStartTab,
            focusPlugin = app.pluginsFocus,
            // The Logs viewer is an editor overlay, so the row offers it only with a project open (a project closed
            // behind Home is still loaded, which is why this is not `epoch > 0`).
            onOpenLogs = if (app.projectOpen) {
                { pluginId ->
                    state.logsSource = pluginId
                    state.logsOpen = true
                    app.navigateTo(Screen.Editor)
                }
            } else null,
            // A restart takes the whole app down, so every modified buffer is written first. Offered only
            // where the host can restart itself; the screen states the restart either way.
            onRestart = if (state.backend.settings.canRestartApplication()) {
                {
                    state.saveAllNow()
                    state.backend.settings.restartApplication()
                }
            } else null,
        )

        Screen.Storage -> StorageScreen(
            backend = state.backend,
            // A project closed behind Home is still loaded; it is not "open" and may be deleted here.
            projectOpen = app.projectOpen,
            onBack = { app.navigateTo(Screen.Hub) },
        )

        Screen.CodeStyle -> CodeStyleScreen(
            backend = state.backend,
            // The live formatter preview is engine-backed: available when the hub (hence Code Style) was
            // opened from the editor, not from the project picker.
            hasProject = app.hubInProject,
            onBack = { app.navigateTo(Screen.Hub) },
        )

        // The editor color scheme. It needs no backend: schemes live on the app preference store, and
        // the scheme it edits is the one the running theme is already rendering with, so every change
        // repaints the app — including this screen's own preview — as it is made.
        Screen.ColorScheme -> ColorSchemeScreen(
            store = app.colorSchemes,
            isDark = isDarkTheme(app.settings, isSystemInDarkTheme()),
            onApply = app::applyColorScheme,
            // A scheme is a file people hand to each other, so it goes in and out by file where the
            // host has a picker and by clipboard everywhere (the screen always offers the clipboard).
            onImportFile = if (fileActions.canPickFile) {
                { onJson ->
                    fileActions.pickFile(listOf("json")) { path ->
                        if (path != null) runCatching { state.backend.files.readFile(path) }.getOrNull()?.let(onJson)
                    }
                }
            } else {
                null
            },
            onExportFile = if (fileActions.canShare || fileActions.canExport) {
                { fileName, json ->
                    state.backend.settings.writeSharedFile(fileName, json)?.let { path ->
                        if (fileActions.canExport) fileActions.exportFile(path) else fileActions.share(path)
                    }
                }
            } else {
                null
            },
            onBack = { app.navigateTo(Screen.Hub) },
        )

        Screen.EditorSymbols -> SymbolMacroEditorScreen(
            state = state,
            onBack = { app.navigateTo(Screen.Hub) },
        )

        Screen.KeystoreManager -> KeystoreManagerScreen(
            backend = state.backend,
            onBack = { app.navigateTo(app.keystoreReturn) },
            onCreate = { app.navigateTo(Screen.KeystoreCreate) },
            onImport = app::openKeystoreImport,
            // Signing assignment is per-project: only offered when the manager was opened from a project
            // context (the editor's hub or a module's Signing tab), never from the picker's hub. So it stays
            // hidden with no project open and cannot navigate into one.
            onManageSigning = if (app.keystoreInProject) app::openSigningAssignment else null,
            fileActions = fileActions,
        )

        Screen.IconManager -> {
            val tab = state.active
            // The reference form depends on the buffer, not just the file name (a Compose file wants a
            // painter, a plain one wants `R.`), so the target is computed from the live text once on
            // entry rather than per frame: materialising the rope is not free.
            val insertionTarget = remember(tab?.path) {
                tab?.let { UiInsertionTarget(it.path, composeContext = IconSnippets.looksLikeCompose(it.text)) }
            }
            IconManagerScreen(
                backend = state.backend,
                onBack = { app.navigateTo(app.iconManagerReturn) },
                onOpenAppIconStudio = { seed -> app.openAppIconStudio(seed) },
                // Offered only when there is an editor tab to write into; the edits drive that tab's own
                // session, then the user is handed back to it so they see the result in place.
                onInsert = if (tab == null) null else { ref ->
                    scope.launch {
                        val edits = state.backend.icons.iconInsertion(
                            path = tab.path,
                            text = tab.text,
                            caret = tab.session.selection.min,
                            ref = ref,
                        )
                        if (state.applyEdits(edits)) app.navigateTo(Screen.Editor)
                    }
                },
                insertionTarget = insertionTarget,
                initialResDir = app.iconManagerResDir,
                fileActions = fileActions,
                onOpenFile = { path, offset ->
                    state.openAt(path, offset)
                    app.navigateTo(Screen.Editor)
                },
                onFilesRelocated = state::afterFilesRelocated,
                initialTab = app.iconManagerTab,
                onTabChanged = { app.iconManagerTab = it },
            )
        }

        Screen.AppIconStudio -> AppIconStudioScreen(
            backend = state.backend,
            onBack = { app.navigateTo(Screen.IconManager) },
            seed = app.appIconSeed,
            fileActions = fileActions,
            onOpenFile = { path ->
                state.openAt(path, 0)
                app.navigateTo(Screen.Editor)
            },
            // The same run the editor's Run button starts, with the console open to follow it.
            onRunApp = if (state.backend.build.supported()) {
                {
                    state.consoleOpen = true
                    state.requestRun {
                        val selected = state.runnableSelectedTask()
                        if (selected != null) state.backend.build.runTask(selected.id) else state.backend.build.runBuild()
                    }
                    app.navigateTo(Screen.Editor)
                }
            } else null,
        )

        Screen.KeystoreCreate -> KeystoreCreateScreen(
            backend = state.backend,
            onBack = { app.navigateTo(Screen.KeystoreManager) },
            onDone = { app.navigateTo(Screen.KeystoreManager) },
        )

        Screen.KeystoreImport -> {
            val path = app.keystoreImportPath
            if (path == null) {
                app.navigateTo(Screen.KeystoreManager)
            } else {
                KeystoreImportScreen(
                    backend = state.backend,
                    path = path,
                    onBack = { app.navigateTo(Screen.KeystoreManager) },
                    onDone = { app.navigateTo(Screen.KeystoreManager) },
                )
            }
        }

        Screen.Hub -> SettingsHubScreen(
            sections = rememberHubSections(app, state),
            onBack = { app.navigateTo(app.hubReturn) },
            onOpen = { openHubTarget(app, it) },
            listScroll = app.hubListScroll,
        )

        Screen.Settings -> SettingsRoute(app, state, codeFont, fileActions, app.settingsPageId)
    }
}

/**
 * The AI home tab, when the agent plugin contributes one ([HomeTabRegistry]). Its context reaches the editor and
 * the Run button: the tab opens or creates a project in the background, and these take the user into it.
 */
@Composable
private fun rememberAiTab(app: CodeAssistAppState, state: IdeUiState, fileActions: FileActions): HomeAiTab? {
    val contribution = HomeTabRegistry.find(HomeTabContribution.AI) ?: return null
    val context = remember(app, state, fileActions) {
        object : HomeTabContext {
            override val backend get() = app.backend
            override val fileActions get() = fileActions
            override fun openEditor() = app.enterEditor()
            override fun openFile(path: String) {
                state.openAt(path, 0)
                app.enterEditor()
            }
            // The same run the editor's Run button starts, with the console open to follow it.
            override val runProject: (() -> Unit)? = if (state.backend.build.supported()) {
                {
                    state.consoleOpen = true
                    state.requestRun {
                        val selected = state.runnableSelectedTask()
                        if (selected != null) state.backend.build.runTask(selected.id) else state.backend.build.runBuild()
                    }
                    app.enterEditor()
                }
            } else null
        }
    }
    return HomeAiTab(contribution.title, contribution.icon) { contribution.content(context) }
}

/**
 * The landing surface: the project manager on its own, or (behind the Projects Store flag) that manager as
 * one tab of [HomeScreen] alongside the store and Learn.
 */
@Composable
private fun HomeRoute(app: CodeAssistAppState, state: IdeUiState, fileActions: FileActions) {
    LaunchedEffect(app.epoch, app.projectsRefresh) { app.loadProjects() }
    val projects = app.projectList ?: emptyList()
    if (!app.storeEnabled) {
        ProjectPickerRoute(app, fileActions, projects)
        return
    }
    // The wide home's sidebar reaches the inbox and the account sheet from every tab. Account lives on the
    // Projects tab, so its entry switches there and asks that tab to open the sheet.
    var notificationsVisible by remember { mutableStateOf(false) }
    var accountRequested by remember { mutableStateOf(false) }
    HomeScreen(
        tab = app.homeTab,
        onSelectTab = app::selectHomeTab,
        projectsContent = {
            ProjectPickerRoute(
                app, fileActions, projects,
                accountRequested = accountRequested,
                onAccountRequestHandled = { accountRequested = false },
            )
        },
        storeContent = { StoreRoute(app, fileActions) },
        learnContent = { LearnRoute(app, fileActions) },
        challengesContent = { ChallengeRoute(app, fileActions) },
        projectCount = projects.size,
        ai = rememberAiTab(app, state, fileActions),
        sidebarFooter = {
            val unread by app.backend.notifications.unreadCount().collectAsState()
            HomeSidebarItem(
                glyph = CaSymbols.inbox,
                label = stringResource(Res.string.notif_title),
                count = unread,
                countIsAlert = true,
                onClick = { notificationsVisible = true },
            )
            HomeSidebarItem(
                glyph = CaSymbols.accountCircle,
                label = stringResource(Res.string.home_account),
                onClick = {
                    app.selectHomeTab(HomeTab.Projects)
                    accountRequested = true
                },
            )
        },
    )
    if (notificationsVisible) {
        NotificationsSheet(
            backend = app.backend,
            onDismiss = { notificationsVisible = false },
            onOpenTarget = { n ->
                notificationsVisible = false
                app.openNotificationTarget(n)
            },
        )
    }
}

@Composable
private fun ProjectPickerRoute(
    app: CodeAssistAppState,
    fileActions: FileActions,
    projects: List<ProjectInfo>,
    accountRequested: Boolean = false,
    onAccountRequestHandled: () -> Unit = {},
) {
    val backend = app.backend
    var notificationsVisible by remember { mutableStateOf(false) }
    val halloween = remember(app) { SeasonalDressUp(app, SeasonalOutfit.Halloween) }
    val winter = remember(app) { SeasonalDressUp(app, SeasonalOutfit.Winter) }
    // At most one card. The season under way wins; failing that, a season that has ended and is still worn.
    val winterMode = winter.mode()
    // The New Year countdown's card, all through the winter season (with Seasonal touches on).
    val countdownShown = LocalSeason.current == Season.Winter
    val halloweenMode = if (winterMode == null && !countdownShown) halloween.mode() else null
    // Store projects installed here that the store has a newer version of. Asked again when the project
    // list changes (an install, a delete), and memoised by the backend, so showing Home is not a network trip.
    val updates by produceState(emptyList<dev.ide.ui.backend.UiStoreUpdate>(), projects) {
        value = runCatching { backend.store.availableUpdates() }.getOrDefault(emptyList())
    }
    // The new game mode's introduction, until it is waved away. Only where there is a match backend.
    var matchIntroDismissed by remember(app) {
        mutableStateOf(backend.settings.preference(MATCH_INTRO_DISMISSED_PREF)?.toBooleanStrictOrNull() == true)
    }
    val matchIntroShown = !matchIntroDismissed && backend.matches.matchesAvailable()
    fun dismissMatchIntro() {
        matchIntroDismissed = true
        backend.settings.setPreference(MATCH_INTRO_DISMISSED_PREF, "true")
    }
    val seasonal: (@Composable (Modifier) -> Unit)? = if (winterMode != null || countdownShown || matchIntroShown) {
        { cardModifier ->
            Column(cardModifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                winterMode?.let { mode ->
                    WinterCard(
                        mode = mode,
                        onPrimary = if (mode == SeasonalCardMode.Offer) winter::dressUp else winter::putBack,
                        onSecondary = if (mode == SeasonalCardMode.Applied) winter::putBack else winter::dismiss,
                    )
                }
                if (matchIntroShown) {
                    dev.ide.ui.screens.PreviewMatchHomeCard(
                        // Playing does not put the card away: it is the way in from Home, and stays until
                        // "Not now" says otherwise.
                        onPlay = app::openPreviewMatch,
                        onDismiss = ::dismissMatchIntro,
                    )
                }
                if (countdownShown) {
                    val ledger = app.holidayLedger
                    CountdownHomeCard(
                        status = CountdownCardStatus.of(ledger),
                        stars = ledger.stars(),
                        auroraOut = HolidayLedger.DOORS in ledger.opened(),
                        onOpen = app::openCountdown,
                    )
                }
            }
        }
    } else halloweenMode?.let { mode ->
        { cardModifier ->
            HalloweenCard(
                mode = mode,
                onPrimary = if (mode == SeasonalCardMode.Offer) halloween::dressUp else halloween::putBack,
                onSecondary = if (mode == SeasonalCardMode.Applied) halloween::putBack else halloween::dismiss,
                modifier = cardModifier,
            )
        }
    }
    // The one-time "Use with Claude" announcement. A seasonal dress-up offer is also a question waiting on an
    // answer, so the two never show together: this one waits until that is answered. It does share the slot
    // with the countdown card, which stays all season, and sits under it.
    val claudeLink = dev.ide.ui.components.rememberClaudeLinkState(backend)
    var claudeAnswered by remember(backend) { mutableStateOf(!backend.settings.preference(CLAUDE_ANNOUNCED_KEY).isNullOrEmpty()) }
    val answerClaude = {
        backend.settings.setPreference(CLAUDE_ANNOUNCED_KEY, "1")
        claudeAnswered = true
    }
    // Someone who turned the link on found the feature without the card.
    LaunchedEffect(claudeLink.enabled) { if (claudeLink.enabled && !claudeAnswered) answerClaude() }
    val announcement: (@Composable (Modifier) -> Unit)? =
        if (claudeLink.available && !claudeLink.enabled && !claudeAnswered && winterMode == null && halloweenMode == null) {
            { cardModifier ->
                dev.ide.ui.components.ClaudeAnnouncementCard(
                    onSetUp = {
                        answerClaude()
                        app.openPluginScreen(AgentService.SCREEN_USE_WITH_CLAUDE)
                    },
                    onDismiss = answerClaude,
                    modifier = cardModifier,
                )
            }
        } else null
    // The server's announcements (at most two), under the seasonal card and the Claude card.
    val served = rememberHomeAnnouncements(app, fileActions)
    val cardSlots = listOfNotNull(seasonal, announcement, served)
    ProjectsHomeScreen(
        updates = updates,
        onOpenUpdate = { app.openStoreItem(it.item) },
        seasonalCard = if (cardSlots.size > 1) {
            { cardModifier ->
                Column(cardModifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    cardSlots.forEach { it(Modifier) }
                }
            }
        } else cardSlots.firstOrNull(),
        bell = { NotificationBell(backend, onClick = { notificationsVisible = true }) },
        accountRequested = accountRequested,
        onAccountRequestHandled = onAccountRequestHandled,
        projects = projects,
        projectsLoaded = app.projectList != null,
        onOpen = app::openProject,
        // Straight to the full-screen Create-Project gallery, which owns the template picker.
        onNewProject = { app.createProject() },
        onDeleteProject = app::deleteProject,
        onRenameProject = if (backend.projects.projectRenameSupported) app::renameProject else null,
        // One "Import project" entry for both sources; it asks which when the host can do both.
        onImportProject = if (fileActions.canPickDirectory || fileActions.canPickFile) app::requestProjectImport else null,
        // Cloning is the other way into a project, and it is the only one a user with no projects yet can
        // reach: the Git panel lives in the editor, which needs a project open. Hidden when the version-control
        // plugin is disabled or this build carries no engine.
        onCloneRepository = if (app.backend.vcs.supported()) {
            { app.openPluginScreen(VcsService.SCREEN_CLONE) }
        } else null,
        onExportProject = if (fileActions.canShare || fileActions.canExport || fileActions.canReveal) {
            app::startExport
        } else null,
        onBackup = app::backupProjects,
        onOpenHub = { app.openHub(Screen.Projects) },
        onSubmitSuggestions = if (fileActions.canOpenUrl) {
            { fileActions.openUrl(BetaInfo.FEEDBACK_URL) }
        } else null,
        onJoinDiscord = if (fileActions.canOpenUrl) {
            { fileActions.openUrl(BetaInfo.DISCORD_URL) }
        } else null,
        // Downloading is a browser's job, so the card is offered only where links open.
        onGetPlugins = if (fileActions.canOpenUrl) ({ app.openGetPlugins() }) else null,
        onSponsor = if (fileActions.canOpenUrl) {
            { fileActions.openUrl(BetaInfo.SPONSOR_URL) }
        } else null,
        onStarOnGitHub = if (fileActions.canOpenUrl) {
            { fileActions.openUrl(BetaInfo.REPO_URL) }
        } else null,
        storagePath = backend.projects.storageRootPath(),
        onOpenInFiles = if (fileActions.canReveal) {
            { backend.projects.storageRootPath()?.let { fileActions.reveal(it) } }
        } else null,
        onRefresh = app::refreshProjects,
        showLegacyRecovery = app.showLegacyRecovery,
        onDismissLegacyRecovery = app::dismissLegacyRecovery,
        loadIcon = { backend.projects.projectIcon(it.rootPath) },
        loadIconImage = { backend.projects.imageBytes(it) },
    )
    if (notificationsVisible) {
        NotificationsSheet(
            backend = backend,
            onDismiss = { notificationsVisible = false },
            onOpenTarget = { n ->
                notificationsVisible = false
                app.openNotificationTarget(n)
            },
        )
    }
}

/** What [StoreRoute] knows about the server-driven Explore feed: still asking, no remote store, or a feed. */
private sealed interface StoreFeedState {
    data object Loading : StoreFeedState
    data object Unavailable : StoreFeedState
    data class Loaded(val feed: dev.ide.ui.backend.UiStoreFeed) : StoreFeedState
}

/**
 * The last feed and bundled shelf [StoreRoute] showed, for the epoch they came from. Held by the app state
 * ([CodeAssistAppState.storeFeedMemory]), so it lives exactly as long as the backend it was read from.
 *
 * The home screen is discarded while a listing is open, and its `produceState` with it, so coming Back used to
 * start at Loading: a spinner, then the whole feed composing in one frame in the middle of the slide. Starting
 * from what was on screen a moment ago draws the feed in the first frame; the fresh answer still replaces it,
 * and an equal one changes nothing. Main thread only.
 */
internal class StoreFeedMemory {
    private var epoch: Int? = null
    private var feed: dev.ide.ui.backend.UiStoreFeed? = null
    private var bundled: List<dev.ide.ui.backend.UiStoreItem> = emptyList()

    fun feedFor(epoch: Int): dev.ide.ui.backend.UiStoreFeed? = feed.takeIf { this.epoch == epoch }
    fun bundledFor(epoch: Int): List<dev.ide.ui.backend.UiStoreItem> = if (this.epoch == epoch) bundled else emptyList()

    fun keepFeed(epoch: Int, feed: dev.ide.ui.backend.UiStoreFeed) {
        if (this.epoch != epoch) { this.epoch = epoch; bundled = emptyList() }
        this.feed = feed
    }

    fun keepBundled(epoch: Int, bundled: List<dev.ide.ui.backend.UiStoreItem>) {
        if (this.epoch != epoch) { this.epoch = epoch; feed = null }
        this.bundled = bundled
    }
}

@Composable
private fun StoreRoute(app: CodeAssistAppState, fileActions: FileActions) {
    // Publishing asks for an account at the moment it is needed, not at launch.
    var signInVisible by remember { mutableStateOf(false) }
    // Whether that sheet was asked for in order to publish, which is the only time it talks about publishing.
    var signInToPublish by remember { mutableStateOf(false) }
    // The search is a mode of this tab rather than a route of its own, so returning from it keeps the
    // feed's scroll position. Its entry used to re-select the tab it was already on, which is to say the
    // store had a search box that did nothing.
    // Saveable, so a search a listing was opened from is still open on the way back (see AppNavGraph's homeState).
    var searching by rememberSaveable { mutableStateOf(false) }
    var searchCategory by rememberSaveable { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf<String?>(null) }
    var notifyLaunch by remember(app.backend) { mutableStateOf(app.backend.store.launchNotificationEnabled()) }
    var notifyMessage by remember { mutableStateOf<String?>(null) }
    val storeScope = rememberCoroutineScope()
    // Ask for the server-driven feed once per epoch. THREE outcomes, not two: still asking, no remote
    // store to reach, and a feed. "No remote store" means the bundled catalog screen takes over, which is
    // the opposite claim from "the store is empty" and must not render the same page. Folding "still
    // asking" into it as well is what made the tab open on the bundled catalog and then yank it away on
    // every single visit: the offline page was being used as a loading spinner, and the shelves a user had
    // started reading vanished as soon as the request landed.
    val memory = app.storeFeedMemory
    val seeded = memory.feedFor(app.epoch)?.let { StoreFeedState.Loaded(it) }
    val feed by produceState<StoreFeedState>(seeded ?: StoreFeedState.Loading, app.backend, app.epoch) {
        val loaded = runCatching { app.backend.store.feed(seedItemId = null) }.getOrNull()
        val next = if (loaded != null) StoreFeedState.Loaded(loaded) else StoreFeedState.Unavailable
        // A feed that was on screen stays on screen when the refresh could not reach anything: going offline
        // for a moment is not a reason to swap the shelves for the bundled catalogue mid-read.
        if (next is StoreFeedState.Loaded || value !is StoreFeedState.Loaded) value = next
        if (next is StoreFeedState.Loaded) memory.keepFeed(app.epoch, next.feed)
    }
    val current = when (val state = feed) {
        StoreFeedState.Loading -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
            }
            return
        }

        StoreFeedState.Unavailable -> {
            // The bundled catalogue, which owns its own search entry.
            ProjectsStoreScreen(
                backend = app.backend,
                onOpenItem = app::openStoreItem,
                onOpenHub = { app.openHub(Screen.Projects) },
            )
            return
        }

        // The owner's translations for the reader's language, where a listing has one (see localizedFor).
        is StoreFeedState.Loaded -> {
            // Keyed on the language too, so changing the app's language re-picks without a refetch.
            val reader = dev.ide.ui.screens.storeReaderLanguage()
            remember(state.feed, reader) { state.feed.localizedFor(reader) }
        }
    }
    // The bundled scaffolds fill the "Bundled with your IDE" shelf in the empty and sparse states. They
    // come from the DEVICE, not the feed — that shelf's whole point is working with no network — so they
    // are read from the bundled catalog rather than from `feed`.
    val bundledItems by produceState(memory.bundledFor(app.epoch), app.backend, app.epoch) {
        value = runCatching {
            app.backend.store.catalog().sections
                .firstOrNull { it.id == "templates" }?.items
                ?.filter { it.templateId != null }
                ?.take(4)
                .orEmpty()
        }.getOrDefault(emptyList())
        memory.keepBundled(app.epoch, value)
    }
    val installProgress = app.backend.store.installProgress().collectAsState()
    // Read by each row where it draws its label (see ExploreFeed's `installing`), never here: a progress tick
    // read at this level re-ran the whole feed's list builder.
    val installing = remember(installProgress) { { installProgress.value } }
    // The search draws OVER the feed rather than replacing it: the feed stays composed, so coming back
    // from a search lands where the reader left off instead of at the top of the store.
    Box(Modifier.fillMaxSize()) {
        ExploreFeed(
            feed = current,
            onOpenItem = app::openStoreItem,
            installing = installing,
            onInstallItem = { item -> app.installStoreItem(item) },
            onOpenSearch = { category ->
                searchCategory = category
                searchQuery = null
                searching = true
            },
            onSearchTerm = { term ->
                searchCategory = null
                searchQuery = term
                searching = true
            },
            bundled = bundledItems,
            onUseBundled = { item -> item.templateId?.let(app::createProject) },
            // Already signed in, publishing needs nothing from the sheet, so it goes straight to the form.
            onPublish = {
                if (app.backend.store.authState().value.signedIn && app.backend.store.submissionsAvailable()) {
                    app.openSubmitProject()
                } else {
                    signInToPublish = true
                    signInVisible = true
                }
            },
            // The switch was inert: nothing was passed, so it defaulted to false and a no-op handler. It now
            // reflects and writes a real broadcast subscription on the device row.
            notifyOnLaunch = notifyLaunch,
            notifyMessage = notifyMessage,
            onNotifyChange = { wanted ->
                storeScope.launch {
                    val error = app.backend.store.setLaunchNotification(wanted)
                    // Only follow the server: a switch that flips on its own would claim a subscription the
                    // backend never accepted.
                    if (error == null) notifyLaunch = wanted
                    notifyMessage = error
                }
            },
            // A publisher with no handle has no page to open — the handle IS the address — so the tap is a
            // no-op rather than opening a profile that cannot resolve.
            onOpenPublisher = { publisher -> publisher.handle?.let { app.openPublisher(it) } },
            // Signed in this opens the account's own page; signed out it is the sign-in sheet, because there is
            // no page to show until there is an account.
            onAccount = if (app.backend.store.authProviders().isNotEmpty()) {
                ({
                    if (app.backend.store.authState().value.signedIn) app.openYou()
                    else { signInToPublish = false; signInVisible = true }
                })
            } else {
                null
            },
            signedIn = app.backend.store.authState().collectAsState().value.signedIn,
            avatarUrl = app.backend.store.authState().collectAsState().value.account?.avatarUrl,
            onHowItWorks = { app.openPublishingGuide() },
            // Where the cards fetch a published screenshot from. Without it every shelf draws the abstract
            // code motif, including for projects that shipped six screenshots.
            backend = app.backend,
        )
        if (searching) {
            StoreSearchScreen(
                backend = app.backend,
                onOpenItem = app::openStoreItem,
                onClose = { searching = false },
                initialCategory = searchCategory,
                initialQuery = searchQuery,
            )
        }
    }
    if (signInVisible) {
        StoreSignInSheet(
            backend = app.backend,
            onDismiss = { signInVisible = false },
            onSubmitProject = if (app.backend.store.submissionsAvailable()) ({ app.openSubmitProject() }) else null,
            // Null when the host cannot open a browser, which the sheet reports rather than working around.
            onOpenUrl = if (fileActions.canOpenUrl) ({ url: String -> fileActions.openUrl(url) }) else null,
            publishing = signInToPublish,
        )
    }
}

/** Set once the Home card introducing Preview Match has been used or dismissed. */
private const val MATCH_INTRO_DISMISSED_PREF = "match.intro.dismissed"

/** Preview Match, with the store's sign-in sheet: a round is between accounts, the same ones that publish. */
@Composable
private fun PreviewMatchRoute(app: CodeAssistAppState, host: dev.ide.ui.ComposePreviewHost?, fileActions: FileActions) {
    var signInVisible by remember { mutableStateOf(false) }
    val signedIn = app.backend.store.authState().collectAsState().value.signedIn
    dev.ide.ui.screens.PreviewMatchScreen(
        backend = app.backend,
        host = host,
        signedIn = signedIn,
        onSignIn = { signInVisible = true },
        onExit = app::exitPreviewMatch,
        inviteCode = app.pendingMatchInvite,
        onInviteHandled = { app.pendingMatchInvite = null },
    )
    if (signInVisible) {
        StoreSignInSheet(
            backend = app.backend,
            onDismiss = { signInVisible = false },
            onSubmitProject = null,
            onOpenUrl = if (fileActions.canOpenUrl) ({ url: String -> fileActions.openUrl(url) }) else null,
        )
    }
}

/**
 * The Challenges tab.
 *
 * Signing in is offered through the same sheet the store uses, because it is the same account: a user
 * who signed in to publish a project is already signed in to compete.
 */
@Composable
private fun ChallengeRoute(app: CodeAssistAppState, fileActions: FileActions) {
    var signInVisible by remember { mutableStateOf(false) }
    val signedIn = app.backend.store.authState().collectAsState().value.signedIn
    DailyChallengeScreen(
        backend = app.backend,
        epoch = app.challengeEpoch,
        signedIn = signedIn,
        onSolve = { app.openChallenge() },
        onSignIn = { signInVisible = true },
        onOpenBoard = { app.openChallengeBoard() },
        onOpenArchive = { date -> app.openChallenge(date) },
        onOpenMatch = if (app.backend.matches.matchesAvailable()) ({ app.openPreviewMatch() }) else null,
    )
    if (signInVisible) {
        StoreSignInSheet(
            backend = app.backend,
            onDismiss = {
                signInVisible = false
                // A sign-in changes what the tab can show, and the sheet cannot know whether one happened.
                app.refreshChallenges()
            },
            onSubmitProject = null,
            onOpenUrl = if (fileActions.canOpenUrl) ({ url: String -> fileActions.openUrl(url) }) else null,
        )
    }
}

/** A Learn community screen with the store's sign-in sheet behind its "sign in to post" prompts. */
@Composable
private fun LearnCommunityRoute(
    app: CodeAssistAppState,
    fileActions: FileActions,
    content: @Composable (needSignIn: () -> Unit) -> Unit,
) {
    var signInVisible by remember { mutableStateOf(false) }
    content { signInVisible = true }
    if (signInVisible) {
        StoreSignInSheet(
            backend = app.backend,
            onDismiss = { signInVisible = false },
            onSubmitProject = null,
            onOpenUrl = if (fileActions.canOpenUrl) ({ url: String -> fileActions.openUrl(url) }) else null,
        )
    }
}

@Composable
private fun LearnRoute(app: CodeAssistAppState, fileActions: FileActions) {
    var signInVisible by remember { mutableStateOf(false) }
    if (signInVisible) {
        StoreSignInSheet(
            backend = app.backend,
            onDismiss = {
                signInVisible = false
                // The screen re-syncs when the auth state flips; this covers a sheet closed without signing in.
                app.refreshLearn()
            },
            onSubmitProject = null,
            onOpenUrl = if (fileActions.canOpenUrl) ({ url: String -> fileActions.openUrl(url) }) else null,
        )
    }
    LearnScreen(
        backend = app.backend,
        epoch = app.learnEpoch,
        onOpenTrack = app::openTrack,
        onResume = app::resumeLesson,
        onOpenPath = app::openPath,
        // Shown only when Learn has an account backend (UiLearnAccount.available), so always offered here.
        onSignIn = { signInVisible = true },
        onOpenDocs = if (fileActions.canOpenUrl) {
            { fileActions.openUrl(BetaInfo.REPO_URL) }
        } else null,
        onJoinDiscord = if (fileActions.canOpenUrl) {
            { fileActions.openUrl(BetaInfo.DISCORD_URL) }
        } else null,
    )
}

/** Set once Home's "Use with Claude" announcement has been dismissed or followed, so it never shows again. */
private const val CLAUDE_ANNOUNCED_KEY = "announce.useWithClaude"
