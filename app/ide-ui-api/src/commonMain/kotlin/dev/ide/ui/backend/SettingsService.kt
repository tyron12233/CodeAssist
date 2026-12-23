package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * One built-in plugin in the Plugins settings screen. [essential] plugins are shown locked (the IDE can't run
 * without them). [enabled] is the user's persisted choice; changes apply on the next launch (restart-apply).
 */
/** What one uninstalled plugin left behind: [id] is its folder name, [name] its name when it was seen installed. */
data class UiPluginLeftover(val id: String, val name: String?, val sizeBytes: Long)

data class UiPluginInfo(
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val essential: Boolean,
    val enabled: Boolean,
    val dependsOn: List<String> = emptyList(),
    /** True for a plugin shipped inside the IDE, false for one the user installed separately. The Plugins
     *  screen lists the two under separate tabs. */
    val builtIn: Boolean = true,
    /** Where an installed plugin came from (its package name), shown on its row. Empty for a built-in. */
    val origin: String = "",
    /** Why an installed plugin did not load this launch, or null if it loaded. */
    val error: String? = null,
    /** False when the plugin has no usable manifest, so there is no id to persist an enable/disable choice
     *  against. The row is informational and [error] says what is wrong with it. */
    val togglable: Boolean = true,

    /**
     * True for an installed plugin the user has not been asked about yet. It is not loaded, and the Plugins
     * screen asks before it ever runs: discovering a plugin app is not consent to execute it inside the IDE.
     */
    val needsConsent: Boolean = false,
    /** What the plugin's manifest declares it does. Unenforced, so it is shown as a claim. */
    val capabilities: List<String> = emptyList(),
    /**
     * Hex SHA-256 of the signing certificate of the installed package, read from the package manager rather
     * than from anything the plugin declares. Null when it could not be read.
     */
    val signature: String? = null,
    /** The oldest IDE this plugin loads in, from its manifest. */
    val minHostVersion: String? = null,
    /** The plugin API it was built for, from its manifest. */
    val apiVersion: Int? = null,
    /** What the package manager says about the installed plugin app, or null for a built-in (or no host support). */
    val app: UiPluginApp? = null,
    /** Plugins this one works with but does not need (its manifest's `optionalDependsOn`). */
    val optionalDependsOn: List<String> = emptyList(),
    /** The [dependsOn] ids not installed on this device: this plugin cannot load until they are. */
    val missingRequired: List<String> = emptyList(),
    /** The [optionalDependsOn] ids not installed on this device: what it does with them is unavailable. */
    val missingOptional: List<String> = emptyList(),
    /** For a built-in: what this part of the IDE is and does, a few plain sentences (blank lines separate paragraphs). */
    val about: String = "",
    /** For a built-in: what turning it on gets you, one concrete thing per entry. Installed plugins show [capabilities] instead. */
    val adds: List<String> = emptyList(),
    /** For a built-in: what stops working if it is turned off, or, for an essential one, why the IDE cannot do without it. */
    val ifOff: String = "",
)

/** An installed plugin app's facts, read from the package manager rather than from anything it declares. */
data class UiPluginApp(
    val packageName: String,
    val appVersion: String?,
    val firstInstalledAt: Long,
    val lastUpdatedAt: Long,
    val sizeBytes: Long,
    /** Signed with the same certificate as this IDE: published by CodeAssist itself. */
    val signedLikeIde: Boolean,
    /** Who installed it: a store's package, or null for a direct (browser or adb) install. */
    val installer: String?,
    /** The app has a screen of its own to open (its about page and licenses). */
    val canOpen: Boolean = true,
)

/** The "Get plugins" page: [plugins], or why there are none ([unavailable]); [cached] when shown from the last fetch. */
data class UiPluginDownloads(
    val plugins: List<UiPluginDownload>,
    val unavailable: String? = null,
    val cached: Boolean = false,
)

/**
 * One downloadable plugin, and where this device stands with it. [version], [sizeBytes], [downloadUrl], [pageUrl]
 * and [whatsNew] describe the newest version this IDE and device can run, which need not be the newest published.
 */
data class UiPluginDownload(
    val id: String,
    val name: String,
    val tagline: String,
    val description: String,
    val publisher: String,
    val version: String,
    val sizeBytes: Long?,
    val downloadUrl: String,
    val pageUrl: String?,
    val capabilities: List<String>,
    val languages: String,
    /** The version installed on this device, or null when it is not. */
    val installedVersion: String? = null,
    /** Installed, and older than [version], which this IDE can run. */
    val updateAvailable: Boolean = false,
    /** Not installed, and no version runs in this IDE: the oldest CodeAssist that [version] loads in. */
    val needsHost: String? = null,
    /** What changed in [version], as short plain lines; empty when unknown. */
    val whatsNew: String = "",
    /** A version newer than [version] and than what is installed that needs a newer CodeAssist, or null. */
    val newerVersion: String? = null,
    /** The CodeAssist [newerVersion] needs. */
    val newerNeedsHost: String? = null,
)

/** What happened to a plugin that the IDE running now has not taken up. */
enum class UiPluginChangeKind { INSTALLED, UPDATED, UNINSTALLED, ENABLED, DISABLED }

/**
 * A change to this device's plugins that the running IDE has not applied.
 *
 * Plugins are loaded once, when the app starts, so installing, updating or uninstalling a plugin app (or
 * turning one on or off here) leaves the IDE running what it loaded. The Plugins screen lists these and
 * offers the restart that applies them.
 */
data class UiPluginChange(val name: String, val kind: UiPluginChangeKind)

/** IDE settings, the extensible settings pages, the inspection catalogue, and app preferences. */
interface SettingsService {
    /** App-global settings the editor applies live (theme, accent, font, inlay). */
    fun settings(): UiSettings = UiSettings()

    /** Every page to render in the Settings screen (built-in + plugin-contributed). */
    fun settingsPages(): List<UiSettingsPage> = emptyList()

    /** Write control [key] on page [pageId] and apply it. */
    fun setSetting(pageId: String, key: String, value: String) {}

    /** Press a settings action (e.g. "Clear caches") on page [pageId]; returns a status message. */
    suspend fun invokeSettingAction(pageId: String, key: String): String? = null

    /** The per-language code style profile for the Code Style screen ([languageId] = "java" | "kotlin"). */
    fun codeStyle(languageId: String): UiCodeStyle = UiCodeStyle()

    /** Persist the per-language code style profile (takes effect on the next reformat). */
    fun setCodeStyle(languageId: String, style: UiCodeStyle) {}

    /** Format the built-in preview sample for [languageId] with [style] (the in-progress, unsaved profile). */
    suspend fun formatStylePreview(languageId: String, style: UiCodeStyle): String = ""

    /** The per-project inspection catalogue (analyzer + enabled state + severity). */
    fun inspections(): List<UiInspection> = emptyList()

    /** Enable/disable inspection [id] and set its severity. */
    fun setInspection(id: String, enabled: Boolean, severity: UiSeverity) {}

    /** The installed plugins' inspections CodeAssist switched off this session, oldest first. */
    val autoDisabledInspections: StateFlow<List<UiAutoDisabledInspection>> get() = MutableStateFlow(emptyList())

    /** Turn the auto-disabled inspection [id] back on. Re-run analysis afterwards to bring its findings back. */
    fun reenableInspection(id: String) {}

    /** Read an app-global preference, or null if unset. */
    fun preference(key: String): String? = null

    /** Persist an app-global preference. */
    fun setPreference(key: String, value: String) {}

    /**
     * Write [content] to a file named [fileName] somewhere the host can hand to the platform share/save
     * flow, and return its path — or null when this host has nowhere to put it.
     *
     * Exists for small user-authored documents the IDE produces but does not keep in a project: an exported
     * editor color scheme is the first. The caller passes the path to
     * [dev.ide.ui.backend.FileActions.exportFile] or `share`; a null answer means the feature degrades to
     * the clipboard rather than disappearing.
     */
    fun writeSharedFile(fileName: String, content: String): String? = null

    /** The built-in plugins for the Plugins settings screen (all, with enabled/essential state). */
    fun pluginCatalog(): List<UiPluginInfo> = emptyList()

    /** Enable or disable built-in plugin [id]. Persisted app-globally and applied on the next launch; a no-op
     *  for an essential plugin. */
    fun setPluginEnabled(id: String, enabled: Boolean) {}

    /**
     * Record the user's answer for an installed plugin. Granting lets it load from the next launch; refusing
     * disables it, which is also what stops the question being asked again.
     */
    fun setPluginConsent(id: String, granted: Boolean) {}

    /**
     * Plugin changes made since the app started that are not in effect yet: a plugin app installed, updated
     * or uninstalled on the device, and the enable/consent answers given here. Empty means the IDE is running
     * exactly the plugins the device has, so nothing needs a restart.
     */
    fun pendingPluginChanges(): List<UiPluginChange> = emptyList()

    /**
     * The plugins on the "Get plugins" page, each with what this device already has of it. Network-bound (it is
     * read from the store backend), so call it off the main thread; falls back to the last list fetched.
     */
    suspend fun pluginDownloads(): UiPluginDownloads = UiPluginDownloads(emptyList(), unavailable = "Not available in this build")

    /**
     * The published plugins as last fetched, set against what this device has now, so an update can be shown
     * without asking the network. Empty until a list was fetched once; follows plugins being installed,
     * updated and removed.
     */
    val knownPluginDownloads: StateFlow<List<UiPluginDownload>> get() = MutableStateFlow(emptyList())

    /** Open the system page of the installed plugin app [id] (where it is also uninstalled). */
    fun openPluginAppInfo(id: String): Boolean = false

    /**
     * The data uninstalled plugins left behind (their data folders, public and private), largest first. Nothing
     * is deleted unasked: Android uninstalls a plugin from its own settings, so this is where the user decides.
     * Empty when the IDE could not tell which plugins are installed this launch. Walks the folders: call it off
     * the main thread.
     */
    suspend fun pluginLeftovers(): List<UiPluginLeftover> = emptyList()

    /** Deletes what the uninstalled plugin [id] left (an id from [pluginLeftovers]); true when anything went. */
    suspend fun deletePluginLeftover(id: String): Boolean = false

    /** Launch installed plugin app [id]'s own screen: what it is, and the licenses of what it carries. */
    fun openPluginApp(id: String): Boolean = false

    /** True when this host can restart itself, so the Plugins screen can offer it as a button. */
    fun canRestartApplication(): Boolean = false

    /** Restart the app to apply [pendingPluginChanges]. The caller saves anything unsaved first: on a host
     *  that really restarts, this does not return. */
    fun restartApplication() {}

    /**
     * Whether this host can run language servers the user configures (Settings > Language Servers): the
     * desktop. Not Android, where an app may only execute what an installed package ships, so a server the
     * user installed could never start; there a language server comes with a plugin.
     */
    fun languageServersSupported(): Boolean = false

    /** The language servers the user configured, in the order they were added. */
    fun languageServers(): List<UiLanguageServer> = emptyList()

    /** Ready-made entries for servers people commonly have installed (blank [UiLanguageServer.id]). */
    fun languageServerPresets(): List<UiLanguageServer> = emptyList()

    /**
     * Add [server] (blank id) or replace the one with its id. Returns why it was refused, or null once saved.
     * A server whose command changed is restarted; a new language applies to a project opened afterwards.
     */
    fun saveLanguageServer(server: UiLanguageServer): String? = "Language servers are not supported here."

    fun deleteLanguageServer(id: String) {}

    /** Whether [command]'s executable can be found, and a sentence saying where (or why not). */
    fun checkLanguageServerCommand(command: String): UiCommandCheck = UiCommandCheck(false, "Not supported here.")
}

/**
 * A language server the user configured: the [command] that starts it, the file [extensions] it serves
 * (`.go`), and the protocol's [languageId]. [status] is how it is doing in the open project ("Running",
 * "Not started", "Stopped: ..."), read when the list is.
 */
data class UiLanguageServer(
    val id: String,
    val name: String,
    val command: String,
    val extensions: List<String>,
    val languageId: String,
    val enabled: Boolean = true,
    val initializationOptions: String = "",
    val status: String = "",
)

/** The answer to [SettingsService.checkLanguageServerCommand]. */
data class UiCommandCheck(val found: Boolean, val message: String)
