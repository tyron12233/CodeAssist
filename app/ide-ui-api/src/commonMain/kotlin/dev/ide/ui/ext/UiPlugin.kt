package dev.ide.ui.ext

import dev.ide.ui.icons.PluginFileIcons
import dev.ide.ui.icons.TreeIcon
import dev.ide.ui.icons.TreeIcons
import dev.ide.ui.theme.colors.ColorAttribute
import dev.ide.ui.theme.colors.ColorAttributes

/**
 * The single surface a UI plugin contributes its Compose-bearing UI through — unifying what used to be four
 * separate process-global registries (UI actions, tool windows, screens, editor view modes) behind one scope.
 *
 * This is the Compose-side counterpart of the engine plugin model (plugin-api's `Plugin`, which contributes
 * data-driven extensions + services): contributions here render their own `@Composable` bodies, so they can't
 * cross the neutral `IdeBackend` boundary as data (the deliberate hybrid). Each method returns a
 * [Registration] the plugin's unload disposes.
 */
interface UiContributionScope {
    /** Attribution id of the contributing plugin (parallels a `PluginId`; a plain string here since this layer
     *  stays free of the platform-core dependency — the platform-core-attributed bridge is a later step). */
    val pluginId: String

    fun action(action: UiHostAction): Registration
    fun toolWindow(toolWindow: ToolWindowContribution): Registration
    fun screen(screen: ScreenContribution): Registration
    fun viewMode(mode: EditorViewModeContribution): Registration
    fun overlay(overlay: OverlayContribution): Registration

    /** Claim an open editor tab's status dot for a state of this plugin's own ([TabDecorationContribution]).
     *  The dot is host-drawn, so this contribution supplies data, not a `@Composable` body. */
    fun tabDecoration(decoration: TabDecorationContribution): Registration

    /** Register (or override) the file-tree icon for [iconId]. Tree icons are a persistent lookup, so the
     *  returned handle is a no-op today (nothing unregisters an icon). */
    fun treeIcon(iconId: String, icon: TreeIcon): Registration

    /** Teach the editor how to color, comment, and indent a language ([EditorLanguageProfile]). This is the
     *  text-level layer; a language wanting parsing and resolution also registers a `LanguageBackend`. */
    fun editorLanguage(profile: EditorLanguageProfile): Registration

    /**
     * Add a colorable thing to the editor's color model ([ColorAttribute]), so the user can set its color
     * and font style in Settings and a scheme can carry it.
     *
     * A language contributes its own constructs here and points its token types at them through
     * [EditorLanguageProfile.tokenColorKeys]. Because an attribute declares a `parent` and its own defaults,
     * it looks right in every scheme — including one a user built before the attribute existed — and a
     * scheme that recolors the parent moves it along until the user says otherwise.
     */
    fun colorAttribute(attribute: ColorAttribute): Registration

    /** Register the art AND the name mapping for a file type's icon ([TreeIcons] + [PluginFileIcons]). */
    fun fileIcon(iconId: String, suffixes: List<String>, icon: TreeIcon): Registration

    /** Add a preview pane for a file kind ([EditorPreviewContribution]): the Preview/Split surface for
     *  something the IDE's built-in panes do not cover. */
    fun editorPreview(preview: EditorPreviewContribution): Registration

    /** Place composables at document positions in the code editor ([EditorLayerContribution]): a hover card,
     *  an inline button, a code-lens row. For marks that are data, use `platform.editorDecoration` instead. */
    fun editorLayer(layer: EditorLayerContribution): Registration

    /** Draw straight into the editor's canvas ([EditorPainterContribution]). The escape hatch for a plugin
     *  whose colors are its own rather than one of the theme's roles; held to a per-frame budget. */
    fun editorPainter(painter: EditorPainterContribution): Registration

    /** Add a kind of file to the file tree's New menu ([NewFileTemplateContribution]). */
    fun newFileTemplate(template: NewFileTemplateContribution): Registration = Registration { }

    /** List a whole editor color scheme beside the presets ([dev.ide.ui.theme.colors.ContributedColorSchemes]). */
    fun colorScheme(scheme: dev.ide.ui.theme.colors.EditorColorScheme): Registration = Registration { }

    /** Offer a whole app theme as an Accent choice ([dev.ide.ui.theme.colors.ContributedAppThemes]). */
    fun appTheme(theme: dev.ide.ui.theme.colors.ContributedAppTheme): Registration = Registration { }

    /** Fill a slot of the home screen's tabs ([HomeTabContribution]). */
    fun homeTab(tab: HomeTabContribution): Registration = Registration { }

    /** Handle keys typed in the code editor before it does ([EditorKeyHandlerContribution]). */
    fun editorKeyHandler(handler: EditorKeyHandlerContribution): Registration = Registration { }
}

/**
 * A plugin that contributes Compose-bearing UI. Parallels plugin-api's `Plugin` — the Compose-side facet of a
 * feature whose engine facet is an engine `Plugin`. Both the engine `PluginManager` and [UiPluginHost] are
 * process-global and load once, so the two facets share a lifetime; they stay separate objects only because a
 * `@Composable` body can't live in the engine module (nor cross the neutral `IdeBackend` boundary as data).
 *
 * A built-in feature co-declares its two facets in `ide-core`'s `BuiltInPlugins` (a `BuiltInPlugin(engine, ui)`
 * pair). The engine facet's enabled state gates BOTH: only enabled plugins' UI facets are handed to the shell
 * (via `IdeBackend.uiPlugins`) and registered here, so a disabled plugin contributes no UI — no per-plugin
 * gating in the UI layer.
 */
interface UiPlugin {
    val id: String
    fun contributeUi(scope: UiContributionScope)
}

/**
 * Loads [UiPlugin]s onto the process-global UI registries exactly once. The IDE's built-in UI
 * ([BuiltInUiPlugin]) is always present; a host registers additional UI plugins before [ensureLoaded]. This
 * replaces the ad-hoc `BuiltInUiActions.ensureRegistered()` with a uniform, plugin-driven load, and is the
 * seam a future engine-plugin↔UI bridge (platform-core-attributed) plugs into.
 */
object UiPluginHost {
    private val plugins = mutableListOf<UiPlugin>(BuiltInUiPlugin)
    private var loaded = false

    /** Register an additional UI plugin. Before [ensureLoaded] it is contributed with the rest; after, a NEW id
     *  (a plugin loaded while the app runs) is contributed now, and a new facet for a known id replaces it now.
     *  The shell registers `IdeBackend.uiPlugins`, which is already filtered to enabled plugins by the engine's
     *  `PluginCatalog`, so a disabled plugin never reaches here. */
    fun register(plugin: UiPlugin) {
        val known = plugins.firstOrNull { it.id == plugin.id }
        if (known == null) {
            plugins.add(plugin)
            if (loaded) contribute(plugin)
            return
        }
        // The same id from a NEW facet takes the old one's place. This host lives as long as the process, and
        // the app's window does not: on Android the activity can be closed and opened again while a foreground
        // service keeps the process, and the backend made for the new window hands out new facets, bound to
        // its own services. Keeping the first facet left every panel resolving services through a backend
        // that had closed its project (the layout designer then said there was no Android project open).
        if (known !== plugin) replace(plugin.id, plugin)
    }

    private val failed = LinkedHashMap<String, Throwable>()

    /** The ids last taken from the backend by [syncPlugins]: the ones a later sync may withdraw. */
    private val fromBackend = LinkedHashSet<String>()

    /**
     * Make the registered plugin UI match [current], the backend's `uiPlugins` as they are now: a plugin loaded
     * while the app runs is contributed, a new build of one replaces it, and one unloaded (turned off,
     * uninstalled) has its UI withdrawn. Only plugins an earlier sync brought in are ever withdrawn, so the
     * shell's own UI plugins stay. Call on the UI thread.
     */
    fun syncPlugins(current: List<UiPlugin>) {
        val ids = current.mapTo(LinkedHashSet()) { it.id }
        for (gone in fromBackend - ids) replace(gone, null)
        current.forEach { register(it) }
        fromBackend.clear()
        fromBackend += ids
    }

    /**
     * Contribute every registered UI plugin's UI, once per process (idempotent).
     *
     * Each plugin is isolated: one whose `contributeUi` throws has whatever it registered before the throw
     * withdrawn, is recorded in [failures], and the rest still load. This runs during app startup, so letting
     * the throw escape would crash every launch; the usual cause is an installed plugin built against an
     * older host, failing with a `LinkageError` (`NoSuchMethodError`) rather than an exception, so the catch
     * covers every [Throwable].
     */
    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        for (p in plugins) contribute(p)
    }

    /**
     * Contribute [plugin]'s UI now, isolated: if its `contributeUi` throws, everything it registered before the
     * throw is withdrawn and the failure is recorded in [failures]. Returns whether it contributed cleanly.
     */
    fun contribute(plugin: UiPlugin): Boolean {
        val scope = Scope(plugin.id)
        return try {
            plugin.contributeUi(scope)
            failed.remove(plugin.id)
            scopes[plugin.id] = scope
            true
        } catch (t: Throwable) {
            scope.withdraw()
            failed[plugin.id] = t
            false
        }
    }

    /** What each plugin that contributed cleanly registered, so it can be withdrawn again ([replace]). */
    private val scopes = HashMap<String, Scope>()

    /**
     * Swap plugin [pluginId]'s UI for [replacement]'s, live: everything the old facet registered is withdrawn,
     * and [replacement] (null for none) contributes in its place when the UI has already loaded. For the plugin
     * sandbox's hot reload, where a new build of a plugin replaces the old one without restarting the app.
     * Call on the UI thread, like everything that touches the registries. Returns whether [replacement]
     * contributed cleanly (true when there is none).
     */
    fun replace(pluginId: String, replacement: UiPlugin?): Boolean {
        scopes.remove(pluginId)?.withdraw()
        plugins.removeAll { it.id == pluginId }
        failed.remove(pluginId)
        if (replacement == null) return true
        plugins.add(replacement)
        return if (loaded) contribute(replacement) else true
    }

    /** The UI plugins whose `contributeUi` threw during [ensureLoaded], by plugin id, with what they threw. */
    val failures: Map<String, Throwable> get() = failed

    /** Records each registration so a plugin that fails part-way can be withdrawn whole. */
    private class Scope(override val pluginId: String) : UiContributionScope {
        private val registrations = ArrayList<Registration>()

        private fun track(registration: Registration): Registration = registration.also { registrations += it }

        fun withdraw() {
            registrations.asReversed().forEach { runCatching { it.dispose() } }
            registrations.clear()
        }

        override fun action(action: UiHostAction): Registration = track(UiActionRegistry.register(action))
        override fun toolWindow(toolWindow: ToolWindowContribution): Registration =
            track(ToolWindowRegistry.register(toolWindow))
        override fun screen(screen: ScreenContribution): Registration = track(ScreenRegistry.register(screen))
        override fun viewMode(mode: EditorViewModeContribution): Registration = track(ViewModeRegistry.register(mode))
        override fun overlay(overlay: OverlayContribution): Registration = track(OverlayRegistry.register(overlay))
        override fun tabDecoration(decoration: TabDecorationContribution): Registration =
            track(TabDecorationRegistry.register(decoration))
        override fun treeIcon(iconId: String, icon: TreeIcon): Registration {
            TreeIcons.register(iconId, icon)
            return Registration {}
        }

        override fun editorLanguage(profile: EditorLanguageProfile): Registration =
            track(EditorLanguageRegistry.register(profile))

        override fun colorAttribute(attribute: ColorAttribute): Registration =
            track(ColorAttributes.register(attribute))

        override fun colorScheme(scheme: dev.ide.ui.theme.colors.EditorColorScheme): Registration =
            track(dev.ide.ui.theme.colors.ContributedColorSchemes.register(scheme))

        override fun appTheme(theme: dev.ide.ui.theme.colors.ContributedAppTheme): Registration =
            track(dev.ide.ui.theme.colors.ContributedAppThemes.register(theme))

        override fun fileIcon(iconId: String, suffixes: List<String>, icon: TreeIcon): Registration {
            TreeIcons.register(iconId, icon)
            // Only the name mapping is undone: TreeIcons is a persistent lookup with nothing to unregister,
            // exactly like treeIcon above.
            return track(PluginFileIcons.register(suffixes, iconId))
        }

        override fun editorPreview(preview: EditorPreviewContribution): Registration =
            track(EditorPreviewRegistry.register(preview))

        override fun editorLayer(layer: EditorLayerContribution): Registration =
            track(EditorLayerRegistry.register(layer))

        override fun editorPainter(painter: EditorPainterContribution): Registration =
            track(EditorPainterRegistry.register(painter))

        override fun newFileTemplate(template: NewFileTemplateContribution): Registration =
            track(NewFileTemplateRegistry.register(template))

        override fun homeTab(tab: HomeTabContribution): Registration = track(HomeTabRegistry.register(tab))

        override fun editorKeyHandler(handler: EditorKeyHandlerContribution): Registration =
            track(EditorKeyHandlerRegistry.register(handler))
    }
}
