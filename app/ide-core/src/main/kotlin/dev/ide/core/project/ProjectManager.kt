package dev.ide.core.project

import dev.ide.platform.ProjectFiles
import dev.ide.android.support.AndroidFacetCodec
import dev.ide.android.support.resources.LauncherIcon
import dev.ide.android.support.tools.KeystoreRegistry
import dev.ide.build.ProgramInterpreter
import dev.ide.core.ANDROID_DEVICE_TOOLS
import dev.ide.core.APK_INSTALLER
import dev.ide.core.APP_KEYSTORE_REGISTRY
import dev.ide.core.APP_LOG_CHANNEL
import dev.ide.core.APP_RESTARTER
import dev.ide.core.APP_SDK_MANAGER
import dev.ide.core.AndroidDeviceTools
import dev.ide.core.ApkInstaller
import dev.ide.core.AppRestarter
import dev.ide.core.ApplicationEnvironment
import dev.ide.core.CUSTOM_VIEW_RUNTIME
import dev.ide.core.IdeServices
import dev.ide.core.KOTLIN_COMPILER_BACKEND
import dev.ide.core.KOTLIN_PLUGIN_LOADER
import dev.ide.core.PROGRAM_INTERPRETER
import dev.ide.core.PROJECT_TEMPLATES
import dev.ide.core.REAL_VIEW_RUNTIME
import dev.ide.core.applog.AppLogChannel
import dev.ide.core.gradle.GradleImport
import dev.ide.core.gradle.GradleProjectExport
import dev.ide.core.notify.UserMessageCenter
import dev.ide.core.plugins.KnownPlugin
import dev.ide.core.plugins.PluginChanges
import dev.ide.core.sdk.SdkManagerService
import dev.ide.core.sdk.SwingApiStubs
import dev.ide.core.sync.ExternalProjectMarker
import dev.ide.core.sync.ProjectSyncService
import dev.ide.core.sync.UnrecognizedProjectMarker
import dev.ide.model.LanguageLevel
import dev.ide.model.ModuleDependency
import dev.ide.model.PlatformKind
import dev.ide.model.ProjectTemplateRegistry
import dev.ide.model.impl.ModelPersistence
import dev.ide.model.impl.ProjectData
import dev.ide.model.impl.ProjectModelStore
import dev.ide.model.impl.SdkData
import dev.ide.model.template.ProjectTemplate
import dev.ide.model.template.TemplateArgs
import dev.ide.platform.ServiceContainer
import dev.ide.platform.ServiceKey
import dev.ide.platform.impl.ApplicationContainer
import dev.ide.platform.impl.PlatformCore
import dev.ide.platform.settings.PreferenceReader
import dev.ide.platform.settings.SETTINGS_ACCESS
import dev.ide.platform.settings.SettingsAccess
import dev.ide.platform.settings.SettingsPage
import dev.ide.platform.settings.SettingsScope
import dev.ide.platform.settings.settingsKey
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Properties
import java.util.stream.Collectors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream


/** Cap on screenshots embedded in an exported package, and on the size of each one. */
private const val MAX_EXPORT_SCREENSHOTS = 8
private const val MAX_SCREENSHOT_BYTES = 8L * 1024 * 1024

/**
 * One module offered by the export screen: what it is ([typeId]), where it lives ([path], relative to the
 * workspace root), the share of the package it accounts for, and the modules it depends on. [dependsOn] is
 * what lets the screen keep a partial export coherent — dropping a module has to drop its dependents too.
 */
data class ExportModule(
    val name: String,
    val typeId: String,
    val path: String,
    val fileCount: Int,
    val sizeBytes: Long,
    val dependsOn: List<String>,
)

/** What the export screen shows before packaging: the project's modules and what bundling the resolved
 *  dependencies would cost. */
data class ExportPlan(val modules: List<ExportModule>, val bundledDepsBytes: Long)

/** A project listed in the picker, read cheaply from disk without opening the full engine. */
data class ProjectSummary(
    val name: String,
    val rootPath: String,
    val moduleCount: Int,
    /** True when this project was imported from a Gradle project and runs in compatibility mode. */
    val compatibility: Boolean = false,
    /** True when the project has an Android module (the picker then tries to show its launcher icon). */
    val isAndroid: Boolean = false,
    /** Epoch-ms of the last time the project was opened by the user (0 = never recorded). Drives the
     *  picker's most-recent-first ordering. */
    val lastOpened: Long = 0L,
    /** True when the project was adopted from a folder no build system recognized, so the picker can say so
     *  rather than presenting it as a CodeAssist project it is not. */
    val unrecognized: Boolean = false,
)

/** What [ProjectManager.inspectFolder] found in a folder offered for import. */
enum class ImportableKind {
    /** A CodeAssist workspace (`.platform/workspace.json`) -- adopted verbatim, nothing to translate. */
    CODE_ASSIST,

    /** A foreign build system some [dev.ide.model.sync.ProjectImporter] claims (Gradle today) -- read
     *  statically into a native workspace, so it opens in compatibility mode. */
    EXTERNAL,

    /**
     * A folder an importer reads into a model the IDE then owns ([dev.ide.model.sync.ModelOwnership.IDE]): a pub
     * package or Flutter app. Imported as it is, with no compatibility-or-convert question: there are no build
     * files to keep in charge, and converting would move a Flutter app's `android/` Gradle files aside.
     */
    ADOPTABLE,

    /** Neither -- the caller should say so rather than silently doing nothing. */
    NONE,
}

/**
 * Owns the on-disk set of projects (one workspace dir per project under [projectsRoot]) and the
 * app-global preferences file (onboarding flag, and similar). Creates/opens projects into a fresh
 * [IdeServices]; the host (desktop or on-device) injects the SDK, language level, and Android tool ports
 * through the [desktop]/[onDevice] factories, so the manager itself is platform-neutral.
 */
class ProjectManager private constructor(
    val projectsRoot: Path,
    private val homeDir: Path,
    /** The directory a file manager should browse — the app's storage root, which may sit above
     *  [projectsRoot] and hold sibling data (e.g. projects from a previous app version). */
    val storageRoot: Path,
    private val sdk: () -> SdkData,
    private val languageLevel: LanguageLevel,
    private val androidTools: AndroidDeviceTools?,
    /** Legacy on-device data homes (e.g. a previous internal-storage root) that a backup also sweeps up and
     *  that [importLegacyProjects] recovers projects from. Empty on desktop. */
    private val legacyDataDirs: List<Path>,
    /** The console-run interpreter (from :ide-android on device — a bytecode VM whose peers are dexed) so a
     *  Java `run` works in every opened project. Null → the engine's default in-process VM interpreter. */
    private val programInterpreter: ProgramInterpreter? = null,
    /** On-device APK installer (from :ide-android) so the android Run works in every opened project. */
    private val apkInstaller: ApkInstaller? = null,
    /** On-device app-log channel (from :ide-android): receives a running debug app's forwarded logs for the
     *  Logcat console tab, in every opened project. Null on desktop. */
    private val appLogChannel: AppLogChannel? = null,
    /** On-device live custom-view runtime (from :ide-android) so the layout preview renders live custom
     *  views in every opened project, not just the first-run demo. */
    private val customViewRuntime: dev.ide.preview.impl.CustomViewRuntime? = null,
    /** On-device real-view layout renderer (from :ide-android): the layoutlib-on-device preview path. */
    private val realViewRuntime: dev.ide.preview.impl.RealViewRuntime? = null,
    /** On-device Kotlin compiler-plugin loader (from :ide-android): D8-dex + DexClassLoader, so runtime
     *  (non-bundled) Kotlin compiler plugins can be applied on ART. Null on desktop (URLClassLoader default). */
    private val kotlinPluginLoader: dev.ide.lang.kotlin.compile.KotlinPluginLoader? = null,
    /** On-device Kotlin compiler backend (from :ide-android): a persistent forked VM whose heap is not bound
     *  by the app's cap. Null on desktop → the engine's in-process K2 compiler. */
    private val kotlinCompiler: dev.ide.lang.kotlin.compile.KotlinCompilerBackend? = null,
    /** Where installed (non built-in) plugins come from (on device: the installed plugin APKs). Empty on
     *  desktop, so the environment loads exactly the IDE's own built-ins. */
    private val pluginSources: List<dev.ide.plugin.external.PluginSource> = emptyList(),
    /** The running IDE's version, checked against an installed plugin's `minHostVersion`. */
    /** The app's version name, when the host supplies it (the Android app does). */
    val hostVersion: String? = null,
    /** Where plugins' `privateDataDir`s go: the app's PRIVATE storage on a device. Null puts them beside
     *  `plugin-data` under the home, which is right on a desktop. */
    pluginPrivateDataRoot: Path? = null,
    /** Per plugin id, directories it kept data in before it had a `privateDataDir`; see [PluginLeftovers]. */
    legacyPluginDirs: Map<String, List<Path>> = emptyMap(),
) {
    private val pluginPrivateRoot: Path = pluginPrivateDataRoot ?: homeDir.resolve("plugin-private")
    private val pluginDataRoot: Path = homeDir.resolve("plugin-data")

    /** The data uninstalled plugins left behind; see [dev.ide.core.plugins.PluginLeftovers]. Declared before
     *  [env]'s init blocks, which record plugin names into it. */
    val pluginLeftoverStore: dev.ide.core.plugins.PluginLeftovers =
        dev.ide.core.plugins.PluginLeftovers(listOf(pluginDataRoot, pluginPrivateRoot), legacyPluginDirs)

    private val log = dev.ide.platform.log.Log.logger("ide.projects")

    // Declared before anything the constructor runs: [env] below already reads preferences.
    private val prefsLock = Any()

    /** The last-read prefs and the file identity it was read from; see [cachedPrefs]. Guarded by [prefsLock]. */
    private var prefsCache: Properties? = null
    private var prefsStamp: PrefsStamp? = null
    /** When [prefsStamp] was last compared with the file ([System.nanoTime]). Guarded by [prefsLock]. */
    private var prefsCheckedAt: Long = 0L
    /** Values set in this process and not yet written, in the order set. Guarded by [prefsLock]. */
    private val pendingPrefs = LinkedHashMap<String, String>()
    /** One write at a time, whether [prefsIo] runs it or a caller of [flushPreferences] does. */
    private val prefsWriteLock = Any()
    private val prefsFlushQueued = java.util.concurrent.atomic.AtomicBoolean(false)
    private val prefsRecheckQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * What turns a crashing installed plugin off for the next launch, and starts without plugins after repeated
     * unexplained crashes (see [dev.ide.core.plugins.PluginCrashGuard]). Declared before [env], which it gates.
     */
    val pluginCrashGuard: dev.ide.core.plugins.PluginCrashGuard by lazy {
        dev.ide.core.plugins.PluginCrashGuard(object : dev.ide.core.plugins.PluginCrashGuard.Prefs {
            override fun get(key: String): String? = preference(key)
            override fun set(values: Map<String, String>) = setPreferences(values)
        })
    }

    init {
        flushOnExit(this)
        Files.createDirectories(projectsRoot)
        // What an earlier delete could not remove. Off the caller's thread: this runs at app start, and a
        // large tree on shared storage takes seconds to remove.
        if (Files.isDirectory(trashDir)) Thread(::purgeTrash, "project-trash").apply { isDaemon = true }.start()
    }

    /**
     * The application environment — created once, shared by every opened project: the app-global extension
     * registry + message bus + model lock, the process-global application service container (parent of every
     * project's workspace container), and the host plugin registrations. All application *bootstrap* lives in
     * [ApplicationEnvironment], so this manager is purely about *managing* projects. Disposed by [dispose].
     */
    val env: ApplicationEnvironment = ApplicationEnvironment(
        disabledPluginIds = readDisabledPlugins(),
        consentedPluginIds = consentedPlugins(),
        pluginSources = pluginSources,
        hostVersion = hostVersion,
        // Under the app's own home rather than a cache dir: a plugin's data is its state, not something the
        // IDE may drop to reclaim space. (The project backup does not include it: it holds projects only.)
        pluginDataRoot = pluginDataRoot,
        pluginPrivateDataRoot = pluginPrivateRoot,
        // Read lazily: this manager's preference file is opened on demand, so handing over the reader during
        // construction is safe and the keymap sees a rebinding the moment it is saved.
        preferences = { key -> preference(key) },
        crashSuspended = pluginCrashGuard.crashSuspended(),
        safeMode = pluginCrashGuard.safeModeRequested(),
        consentGrants = savedConsentGrants(),
    )

    init {
        // Consents the environment found no longer cover what is installed (an update declared a capability the
        // user was not shown, or another signer took the id): out of the saved set, so the Plugins screen asks
        // again. And the grants as they stand, including the ones just recorded for consents that predate them.
        // Before [pluginChanges] reads the consented set as this launch's starting point.
        // Written only when something changed: this runs on every launch, on the main thread.
        val revoked = env.revokedConsents
        val grants = env.consentGrants
        val changes = buildMap {
            if (revoked.isNotEmpty()) put(CONSENTED_PLUGINS_KEY, (consentedPlugins() - revoked).sorted().joinToString(","))
            if (grants != savedConsentGrants()) put(CONSENT_GRANTS_KEY, dev.ide.core.plugins.ConsentGrantCodec.encode(grants))
        }
        if (changes.isNotEmpty()) setPreferences(changes)
        // An update installed while the app runs that the grant does not cover: through [setConsentedPlugins], so
        // [pluginChanges] stops counting it as allowed too. The arrival is then settled as a plugin that is off.
        env.onConsentRevoked = { id ->
            setPreference(CONSENT_GRANTS_KEY, dev.ide.core.plugins.ConsentGrantCodec.encode(env.consentGrants))
            setConsentedPlugins(consentedPlugins() - id)
        }
    }

    private fun savedConsentGrants(): Map<String, dev.ide.core.plugins.ConsentGrant> =
        dev.ide.core.plugins.ConsentGrantCodec.decode(preference(CONSENT_GRANTS_KEY))

    init {
        // Named while installed, so a plugin uninstalled later reads as itself under "left behind".
        val named = env.installedPlugins.associate { it.manifest.id to it.manifest.name }
        if (named.isNotEmpty()) {
            Thread({ pluginLeftoverStore.remember(named) }, "plugin-names").apply { isDaemon = true }.start()
        }
    }

    init {
        // A plugin turned off for crashing that has since been updated loaded again above; take it out of the
        // disabled set too, before [pluginChanges] reads that set as this launch's starting point.
        val lifted = env.liftedCrashSuspensions
        if (lifted.isNotEmpty()) {
            setPreference(DISABLED_PLUGINS_KEY, (readDisabledPlugins() - lifted).sorted().joinToString(","))
            pluginCrashGuard.forget(lifted)
        }
    }

    /**
     * The language servers the user configured in Settings (gopls, rust-analyzer, ...), registered with the
     * plugins' own before any project opens, so the first engine already serves their languages.
     */
    val userLanguageServers: dev.ide.core.lsp.UserLanguageServers =
        dev.ide.core.lsp.UserLanguageServers(env, homeDir.resolve(dev.ide.core.lsp.UserLanguageServers.FILE_NAME))
            .also { runCatching { it.apply() } }

    /**
     * What has changed about the plugins since [env] loaded them: a plugin app installed, updated or
     * uninstalled on the device (reported by the host, which is the only side that watches the package
     * manager), and the enable/consent decisions made through this manager. Read by the Plugins screen,
     * which offers the restart that applies them. See [dev.ide.core.plugins.PluginChanges].
     */
    val pluginChanges: PluginChanges = PluginChanges(
        installedAtStart = env.installedPlugins.map {
            KnownPlugin(packageName = it.origin.label, id = it.manifest.id, name = it.manifest.name)
        } + env.rejectedPlugins.map {
            // No id: its manifest is what could not be read. It still needs a name, so an uninstall of it
            // reads as the plugin the user saw rather than as a bare package name.
            KnownPlugin(packageName = it.origin.label, id = "", name = it.name)
        },
        disabledAtStart = readDisabledPlugins(),
        consentedAtStart = consentedPlugins(),
    )

    /**
     * What a plugin's engine facet says to the user, and the long work it wants shown.
     *
     * The environment's, not a second one: a plugin's `register` runs inside the environment's constructor,
     * so the center a plugin resolves has to exist before this class does. The shell observes it; see
     * [dev.ide.core.notify.UserMessageCenter].
     */
    val userMessages: UserMessageCenter get() = env.userMessages

    init {
        // The launcher-supplied platform ports become APPLICATION services on the shared container, so every
        // opened engine resolves them there rather than by constructor injection. Absent (desktop) → not
        // registered → the engine falls back to its in-process default.
        androidTools?.let { t -> env.container.registerServiceIfAbsent(ANDROID_DEVICE_TOOLS) { t } }
        programInterpreter?.let { p -> env.container.registerServiceIfAbsent(PROGRAM_INTERPRETER) { p } }
        apkInstaller?.let { i -> env.container.registerServiceIfAbsent(APK_INSTALLER) { i } }
        appLogChannel?.let { c -> env.container.registerServiceIfAbsent(APP_LOG_CHANNEL) { c } }
        customViewRuntime?.let { c -> env.container.registerServiceIfAbsent(CUSTOM_VIEW_RUNTIME) { c } }
        kotlinPluginLoader?.let { l -> env.container.registerServiceIfAbsent(KOTLIN_PLUGIN_LOADER) { l } }
        kotlinCompiler?.let { c -> env.container.registerServiceIfAbsent(KOTLIN_COMPILER_BACKEND) { c } }
        realViewRuntime?.let { rv -> env.container.registerServiceIfAbsent(REAL_VIEW_RUNTIME) { rv } }
        // Lets a contribution read its own settings page outside the page's callbacks (a build task
        // consulting a toggle). Registered here because this is where both stores are reachable: app
        // preferences below, and the open project's settings through the active engine.
        env.container.registerServiceIfAbsent(SETTINGS_ACCESS) {
            object : SettingsAccess {
                override fun reader(page: SettingsPage): PreferenceReader = object : PreferenceReader {
                    override fun raw(key: String): String? {
                        val full = settingsKey(page.id, key)
                        return if (page.scope == SettingsScope.PROJECT) env.activeEngine?.projectPref(full)
                        else preference(full)
                    }
                }
            }
        }
    }

    /** The process-global application service container (see [env]); parents every project container. */
    val applicationContainer: ServiceContainer get() = env.container

    /** The shared toolchain/cache root (== [storageRoot] on desktop): holds the cross-project `caches/`
     *  and `.platform/` dirs an engine writes. Exposed so the backend's storage report can size and
     *  clear those shared caches without an open project. */
    val sharedRoot: Path get() = homeDir

    /**
     * The Create-Project gallery templates, enumerable without an open project (the picker shows them
     * before any engine exists). Resolved from the APPLICATION-scoped [PROJECT_TEMPLATES] service.
     */
    fun projectTemplates(): List<ProjectTemplate> = applicationContainer.getService(PROJECT_TEMPLATES).all()

    /**
     * The shared SDK / toolchain download manager — APPLICATION-scoped, so one download queue + resumable
     * cache serves every project AND the project picker's Settings & Tools hub (reachable with no project
     * open). Self-registers on the application container; an opened engine resolves the very same instance,
     * so a download started from the picker is still visible after a project opens. Its on-disk artifacts
     * live under [homeDir] (the same shared dir an engine uses), so the registrant's exact path doesn't matter.
     */
    fun sdkManager(): SdkManagerService {
        applicationContainer.registerServiceIfAbsent(APP_SDK_MANAGER) {
            SdkManagerService(homeDir, sharedRoot = homeDir)
        }
        return applicationContainer.getService(APP_SDK_MANAGER)
    }

    /**
     * The shared signing-keystore registry — APPLICATION-scoped (keystores + their secrets live under
     * [homeDir], shared across projects and kept OUT of any project). Reachable from the picker's hub with
     * no project open. The path matches an engine's (`<homeDir>/keystores`), so both resolve one registry.
     */
    fun keystoreRegistry(): KeystoreRegistry {
        applicationContainer.registerServiceIfAbsent(APP_KEYSTORE_REGISTRY) {
            KeystoreRegistry(homeDir.resolve("keystores"))
        }
        return applicationContainer.getService(APP_KEYSTORE_REGISTRY)
    }

    // A getter, not a stored property: the init blocks above read preferences during construction, before a
    // property declared down here is assigned (a stored one is null then, and every early read saw no prefs).
    private val prefsFile: Path get() = homeDir.resolve("prefs.properties")

    /** Directories a backup sweeps: the live projects, plus any legacy data still on disk. */
    private val backupRoots: List<Path> get() = listOf(projectsRoot) + legacyDataDirs

    /**
     * Existing projects (subdirs of [projectsRoot] holding a saved model), most-recently-opened first
     * (projects never opened since this was recorded fall to the bottom, ordered by name). The last-opened
     * timestamps live in the shared prefs file, stamped by [recordOpened] on open/create.
     */
    fun list(): List<ProjectSummary> {
        if (!Files.isDirectory(projectsRoot)) return emptyList()
        // An unreadable projects root reads as "no projects", not as a crash. This runs on every render of
        // the home screen, so a throw here (AccessDeniedException, seen in the field) escapes through
        // ProjectBackend.projects into composition and takes the app down before it can draw anything --
        // leaving no way back in. An empty picker is recoverable; a boot loop is not.
        val dirs = runCatching { Files.newDirectoryStream(projectsRoot).use { it.toList() } }
            .onFailure { log.warn("project list: $projectsRoot could not be read", it) }
            .getOrElse { return emptyList() }
        val prefs = cachedPrefs()
        return dirs
            .filter { runCatching { Files.isDirectory(it) && ModelPersistence.exists(it.toString()) }.getOrDefault(false) }
            .map { dir ->
                val proj = runCatching { ModelPersistence.load(dir.toString()) }.getOrNull()?.projects?.firstOrNull()
                ProjectSummary(
                    proj?.name ?: dir.fileName.toString(),
                    dir.toString(),
                    proj?.modules?.size ?: 0,
                    compatibility = ExternalProjectMarker.exists(dir),
                    isAndroid = proj?.modules?.any { m -> m.facets.any { it.tomlTable == AndroidFacetCodec.tomlTable } } ?: false,
                    lastOpened = prefs.getProperty(openedKey(dir))?.toLongOrNull() ?: 0L,
                    // Same two conditions as IdeServices.isUnrecognizedProject, read without opening the engine.
                    unrecognized = proj?.modules.isNullOrEmpty() && UnrecognizedProjectMarker.exists(dir),
                )
            }
            .sortedWith(compareByDescending<ProjectSummary> { it.lastOpened }.thenBy { it.name.lowercase() })
    }

    /** Prefs key holding a project's last-opened timestamp (keyed by its unique workspace directory name). */
    private fun openedKey(dir: Path): String = "project.opened.${dir.fileName}"

    /**
     * Stamp [dir] as opened *now*, so the picker floats it to the top. Guarded to a direct child of
     * [projectsRoot] (scratch/build-daemon dirs live elsewhere and never affect the picker order), and
     * best-effort — a failed prefs write must never block opening a project.
     */
    private fun recordOpened(dir: Path) {
        val normalized = dir.toAbsolutePath().normalize()
        if (normalized.parent != projectsRoot.toAbsolutePath().normalize()) return
        runCatching { setPreference(openedKey(normalized), System.currentTimeMillis().toString()) }
    }

    /** True when no project exists yet (first launch / empty state). */
    fun isEmpty(): Boolean = list().isEmpty()

    /** Create a new project from [templateId] with the collected [args]; returns the opened engine. */
    fun create(templateId: String, args: Map<String, String>): IdeServices {
        val name = args[TemplateArgs.NAME]?.takeIf { it.isNotBlank() } ?: "Untitled"
        val dir = uniqueProjectDir(name)
        return IdeServices.createProjectAt(dir, templateId, args, sdk(), languageLevel, sharedCachesRoot = homeDir, env = env)
            .also { recordOpened(dir) }
    }

    /** Open the existing project at [rootPath]; returns the opened engine. [buildOnly] opens a headless
     *  build engine (the `:build` daemon) that skips the editor cold-start — see [IdeServices]. */
    /** Apply the user's "Low memory mode" override to [dev.ide.platform.DeviceMemory]. Read at every project
     *  open, so a changed setting takes effect with the next project. */
    fun applyMemoryMode() {
        dev.ide.platform.DeviceMemory.applyMode(preference(dev.ide.core.settings.BuiltInSettingsPages.LOW_MEMORY_MODE_KEY))
    }

    fun open(rootPath: String, buildOnly: Boolean = false): IdeServices {
        applyMemoryMode()
        return IdeServices.openAt(Paths.get(rootPath), sdk(), sharedCachesRoot = homeDir, env = env, buildOnly = buildOnly)
            // A build-only daemon open isn't a user "access" — don't let a background build reorder the picker.
            .also { if (!buildOnly) recordOpened(Paths.get(rootPath)) }
    }

    // --- learning scratch projects (hidden; used to compile + run Learn exercises) ---

    /** Cached hidden scratch engines, keyed by their console template id (`java-console` / `kotlin-console`). */
    private val scratchEngines = java.util.concurrent.ConcurrentHashMap<String, IdeServices>()

    /** One lock per scratch key, so [scratch] creates each engine once without making other keys wait on it. */
    private val scratchLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * A hidden, cached single-module project used to compile + run interactive learning exercises. It lives
     * under `<home>/.scratch/<templateId>` — OUTSIDE [projectsRoot], so it never appears in [list] / the
     * picker. Created once from the bundled console template ([templateId] = `"java-console"` |
     * `"kotlin-console"`), then reused across the session and across launches. The Learn checker overwrites
     * its `Main` source per exercise and runs it through [IdeServices.runAndCapture]; the lesson editor also
     * completes against it, so it opens as a FULL engine (not build-only) to have the editor/language stack.
     */
    /**
     * The Learn workspace for [key]: a real project the learner edits in the full editor during a lesson, kept
     * under `<home>/learn-workspaces/` so it never appears in [list] or the picker's recent order. Opened fresh
     * each call (the caller makes it the active engine, which owns and closes it); created from [templateId]
     * the first time, with [onCreated] run on the new engine (e.g. to clear the template's sample sources).
     */
    fun learnWorkspace(
        key: String,
        templateId: String,
        args: Map<String, String> = emptyMap(),
        onCreated: (IdeServices) -> Unit = {},
    ): IdeServices {
        val dir = learnWorkspaceDir(key)
        if (ModelPersistence.exists(dir.toString())) return open(dir.toString())
        val services = IdeServices.createProjectAt(
            dir, templateId, mapOf(TemplateArgs.NAME to key) + args, sdk(), languageLevel,
            sharedCachesRoot = homeDir, env = env,
        )
        runCatching { onCreated(services) }
        return services
    }

    /**
     * Delete the per-project cache folders older builds wrote and this one no longer reads (see
     * [StaleProjectCaches]), across the projects, the hidden scratch projects and the lesson workspaces. Every
     * project this manager opens uses [homeDir] as its shared cache root, which is what makes those folders
     * stale. Walks the disk, so the host calls it off the main thread; returns the bytes freed.
     */
    fun pruneStaleProjectCaches(): Long {
        val roots = listOf(projectsRoot, homeDir.resolve(".scratch"), homeDir.resolve("learn-workspaces"))
            .flatMap { parent ->
                runCatching { Files.newDirectoryStream(parent).use { it.toList() } }.getOrDefault(emptyList())
            }
            .filter { runCatching { Files.isDirectory(it) && ModelPersistence.exists(it.toString()) }.getOrDefault(false) }
            .distinct()
        val freed = StaleProjectCaches.prune(roots)
        if (freed > 0) log.info("stale caches: freed ${freed / (1024 * 1024)} MB from ${roots.size} project(s)")
        return freed
    }

    /** Where [learnWorkspace] keeps the workspace for [key]. */
    fun learnWorkspaceDir(key: String): Path = homeDir.resolve("learn-workspaces").resolve(key)

    fun scratch(key: String, templateId: String = key, args: Map<String, String> = emptyMap()): IdeServices {
        scratchEngines[key]?.let { return it }
        // Callers race for the same scratch (a Compose lesson's prepare and its preview's first lowering ask at
        // once). Without the lock each opened its own engine on the one folder, a dependency attach landed on
        // only one of them, and the cache could keep the other, whose preview then waited for Compose forever.
        synchronized(scratchLocks.computeIfAbsent(key) { Any() }) {
            scratchEngines[key]?.let { return it }
            val dir = homeDir.resolve(".scratch").resolve(key)
            val services =
                if (ModelPersistence.exists(dir.toString())) open(dir.toString())
                else IdeServices.createProjectAt(
                    dir, templateId, mapOf(TemplateArgs.NAME to key) + args, sdk(), languageLevel,
                    sharedCachesRoot = homeDir, env = env,
                )
            scratchEngines[key] = services
            return services
        }
    }

    /**
     * Import the foreign-build-system project at [sourceDir] into a new workspace under [projectsRoot]
     * (copying its sources, minus build outputs), build the model from its build files through the
     * [dev.ide.model.sync.ProjectImporter] that claims it, and open it. Returns null when no importer
     * recognizes [sourceDir] or the import fails.
     */
    /**
     * What [dir] holds, for a caller that must ask a different follow-up question per kind (the picker's
     * import flow). Detection only — nothing is copied or opened. Mirrors the branching in
     * [importExternalProject], so the two can't disagree about what a folder is.
     */
    fun inspectFolder(dir: Path): ImportableKind = when {
        !Files.isDirectory(dir) -> ImportableKind.NONE
        ModelPersistence.exists(dir.toString()) -> ImportableKind.CODE_ASSIST
        else -> when (ProjectSyncService.importerFor(env.platform.extensions, dir)?.ownership) {
            null -> ImportableKind.NONE
            dev.ide.model.sync.ModelOwnership.IDE -> ImportableKind.ADOPTABLE
            else -> ImportableKind.EXTERNAL
        }
    }

    fun importExternalProject(sourceDir: Path): IdeServices? {
        // Already a CodeAssist workspace: adopt it verbatim. No importer claims such a folder -- there is no
        // foreign build system to translate, the workspace IS the model -- so before this it was rejected as
        // "not an importable Gradle project", and a project folder that had dropped out of the picker (moved
        // in from another device, restored from a backup, or orphaned when its parent app data went) could
        // not be brought back at all. Copied like every other import, since [list] only surfaces direct
        // children of [projectsRoot].
        if (ModelPersistence.exists(sourceDir.toString())) {
            val here = sourceDir.toAbsolutePath().normalize()
            // Already in place (an orphan whose model failed to load once): open it rather than clone it.
            if (here.parent == projectsRoot.toAbsolutePath().normalize()) return open(here.toString())
            val dest = uniqueProjectDir(sourceDir.fileName?.toString() ?: "project")
            if (runCatching { copyTree(sourceDir, dest) }.isFailure) {
                runCatching { deleteTree(dest) }
                return null
            }
            return open(dest.toString())
        }
        val importer = ProjectSyncService.importerFor(env.platform.extensions, sourceDir) ?: return null
        val detection = importer.detect(sourceDir)
        val name = detection?.name ?: sourceDir.fileName?.toString() ?: "project"
        val dest = uniqueProjectDir(name)
        val ok = runCatching {
            copyTree(sourceDir, dest)
            IdeServices.importExternalProjectAt(dest, sdk(), languageLevel, env)
        }.getOrDefault(false)
        if (!ok) { runCatching { deleteTree(dest) }; return null }
        return open(dest.toString())
    }

    /** Where a `.zip` offered for import is unpacked while its project is found and imported. One at a time. */
    private val archiveStaging: Path get() = homeDir.resolve(".platform/caches/import-staging")

    /**
     * Unpack the `.zip` at [archivePath] for import and report the projects in it ([ProjectArchives]). Each
     * call replaces the previous staging folder, so an import the user walked away from does not linger past the
     * next one. Null when the file is not a zip. A project found here is imported with [importExternalProject],
     * which copies it into the projects folder and then clears the staging folder.
     */
    fun extractProjectArchive(archivePath: String): ProjectArchives.Contents? {
        val staging = archiveStaging
        runCatching { deleteTree(staging) }
        val name = Paths.get(archivePath).fileName?.toString()?.substringBeforeLast('.')?.let(::slug)?.ifEmpty { null } ?: "archive"
        return try {
            ProjectArchives.extract(Paths.get(archivePath), staging.resolve(name), ::inspectFolder)
                ?.also { if (it.projects.isEmpty()) runCatching { deleteTree(staging) } }
        } catch (e: Exception) {
            runCatching { deleteTree(staging) }
            throw e
        }
    }

    /** Drop whatever [extractProjectArchive] left unpacked (an import that was cancelled or failed). */
    fun discardProjectArchive() {
        runCatching { deleteTree(archiveStaging) }
    }

    /** [importExternalProject], clearing the staging folder afterwards when [sourceDir] was unpacked there. */
    fun importProjectFolder(sourceDir: Path): IdeServices? {
        val staged = sourceDir.toAbsolutePath().normalize().startsWith(archiveStaging.toAbsolutePath().normalize())
        return try {
            importExternalProject(sourceDir)
        } finally {
            if (staged) discardProjectArchive()
        }
    }

    /**
     * Turn a directory that is **already** a direct child of [projectsRoot] into a listable project,
     * without opening it.
     *
     * The store's install path needs this: it unpacks a downloaded archive straight into the workspace,
     * and until a model exists there [list] will not show it — `list` only surfaces directories with a
     * persisted model, so an unpacked folder would install "successfully" and then be invisible.
     *
     * Unlike [importExternalProject] this neither copies nor opens: the bytes are already in place, and an
     * install that yanked the user into the editor would be a side effect they did not ask for.
     *
     * Returns false when nothing claims the folder — a download that is not a project CodeAssist can open.
     * The caller owns the cleanup, because it is the caller that put the directory there.
     */
    fun adoptProjectInPlace(dir: Path): Boolean {
        val here = dir.toAbsolutePath().normalize()
        require(here.parent == projectsRoot.toAbsolutePath().normalize() && here != projectsRoot) {
            "Refusing to adopt a path outside the projects directory: $here"
        }
        // Packaged by CodeAssist (the usual case, since submissions are zipped by the IDE): the model
        // travelled with it and there is nothing to translate.
        if (ModelPersistence.exists(here.toString())) return true
        return runCatching {
            IdeServices.importExternalProjectAt(here, sdk(), languageLevel, env)
        }.getOrDefault(false)
    }

    /**
     * Turn a directory that is already a direct child of [projectsRoot] into a listable project **whatever it
     * holds**, and report what it turned out to be.
     *
     * The clone path needs this. [adoptProjectInPlace] gives up on a folder no importer claims, which for an
     * install is right (the download was not a project) but for a clone is not: the user asked for those
     * files, they are on disk, and refusing to list them makes a successful clone look like a failure. So a
     * folder nothing recognizes still gets a workspace written for it ([ImportableKind.NONE]), and the caller
     * can warn that the project opens for editing only.
     *
     * [origin] is recorded for that notice, e.g. the URL a clone came from.
     */
    fun adoptFolderInPlace(dir: Path, origin: String = ""): ImportableKind {
        val here = dir.toAbsolutePath().normalize()
        require(here.parent == projectsRoot.toAbsolutePath().normalize() && here != projectsRoot) {
            "Refusing to adopt a path outside the projects directory: $here"
        }
        val kind = inspectFolder(here)
        // An importer claiming the folder can still fail on its contents (an unreadable build script). The
        // fallback is the same as for a folder nothing claimed: an editable project beats no project.
        val adopted = kind == ImportableKind.CODE_ASSIST ||
            ((kind == ImportableKind.EXTERNAL || kind == ImportableKind.ADOPTABLE) &&
                runCatching { adoptProjectInPlace(here) }.getOrDefault(false))
        if (adopted) return kind
        IdeServices.adoptPlainFolderAt(here, sdk(), sharedCachesRoot = homeDir, env = env, origin = origin)
        return ImportableKind.NONE
    }

    /**
     * Permanently delete the project rooted at [rootPath] from disk. Guarded to a direct child of
     * [projectsRoot] so a stray path can never wipe an unrelated directory; a missing project is a no-op.
     * Returns whether the project is gone.
     *
     * The folder is first moved into [trashDir], in one rename on the same volume, and removed from there.
     * Deleting in place could stop halfway (a file it could not remove, or one written into the folder while
     * it ran), and the walk removes `.platform/workspace.json` before the caches beside it, so what was left
     * was a folder the picker no longer lists but the store still took for the installed project. Whatever
     * cannot be removed now stays in the trash, out of sight, and [purgeTrash] retries it at the next start.
     */
    fun delete(rootPath: String): Boolean {
        val dir = Paths.get(rootPath).toAbsolutePath().normalize()
        val root = projectsRoot.toAbsolutePath().normalize()
        require(dir.parent == root && dir != root) { "Refusing to delete a path outside the projects directory: $dir" }
        if (!Files.exists(dir)) return true
        val trashed = runCatching {
            Files.createDirectories(trashDir)
            Files.move(dir, trashDir.resolve("${dir.fileName}-${System.currentTimeMillis()}"))
        }.onFailure { log.warn("delete: couldn't move $dir to the trash, deleting it in place", it) }.getOrNull()
        val cleared = deleteTreeLenient(trashed ?: dir)
        if (!cleared) log.warn("delete: some of ${trashed ?: dir} could not be removed")
        return !Files.exists(dir)
    }

    /** Where [delete] moves a project before removing it. Not a project itself, so [list] never shows it. */
    private val trashDir: Path get() = projectsRoot.resolve(TRASH_DIR)

    /** Remove what [delete] left in [trashDir]. */
    fun purgeTrash() {
        if (deleteTreeLenient(trashDir)) return
        log.warn("trash: ${trashDir} could not be fully removed")
    }

    /**
     * Folders in [projectsRoot] that are what is left of a deleted project: no project in them, nothing but
     * hidden entries, one of them `.platform`. That is the shape an interrupted delete leaves (the walk
     * removes the sources first), and the shape an engine's late cache write recreates. A folder with any
     * visible file is left out, so a project someone copied in by hand is never offered for removal. The
     * trash is included while it holds anything.
     */
    fun leftoverFolders(): List<Path> {
        val dirs = runCatching { Files.newDirectoryStream(projectsRoot).use { it.toList() } }.getOrElse { return emptyList() }
        return dirs.filter { dir ->
            runCatching {
                when {
                    !Files.isDirectory(dir) -> false
                    dir.fileName.toString() == TRASH_DIR -> Files.list(dir).use { it.findFirst().isPresent }
                    ModelPersistence.exists(dir.toString()) -> false
                    else -> {
                        val names = Files.list(dir).use { s -> s.map { it.fileName.toString() }.collect(Collectors.toList()) }
                        PLATFORM_DIR in names && names.all { it.startsWith(".") }
                    }
                }
            }.getOrDefault(false)
        }
    }

    /** Delete every [leftoverFolders] folder; returns whether all of them are gone. */
    fun deleteLeftoverFolders(): Boolean = leftoverFolders().map { deleteTreeLenient(it) }.all { it }

    /**
     * Every id and package name that may own a plugin data directory this launch: the built-ins, the installed
     * plugins whether or not they loaded, and the packages whose manifest could not be read. Null when plugin
     * discovery failed, so that nothing is offered for deletion on a partial picture.
     */
    private fun pluginOwners(): Set<String>? {
        if (!env.pluginDiscoveryComplete) return null
        return buildSet {
            env.pluginCatalog.all.forEach { add(it.id) }
            env.installedPlugins.forEach { add(it.manifest.id); add(it.origin.label) }
            env.rejectedPlugins.forEach { add(it.origin.label) }
        }
    }

    /** What uninstalled plugins left behind, largest first; empty when it cannot be told safely. */
    fun pluginLeftovers(): List<dev.ide.core.plugins.PluginLeftovers.Leftover> =
        pluginOwners()?.let { pluginLeftoverStore.scan(it) }.orEmpty()

    /** Deletes what the uninstalled plugin [id] left; returns the bytes freed (0 when it is installed or gone). */
    fun deletePluginLeftover(id: String): Long =
        pluginOwners()?.let { pluginLeftoverStore.delete(id, it) } ?: 0L

    /**
     * Give the project rooted at [rootPath] the display name [name]. Only the name changes: the directory, the
     * project id, its modules and settings stay as they are. Guarded like [delete].
     *
     * [live] is the open engine's model store when this project is the one loaded. The engine stays loaded
     * behind the picker and saves its whole snapshot on any later model edit, so writing the file alone would
     * be undone by that save; the rename goes through the store instead.
     */
    fun rename(rootPath: String, name: String, live: ProjectModelStore? = null): Boolean {
        val newName = name.trim()
        if (newName.isEmpty()) return false
        val dir = Paths.get(rootPath).toAbsolutePath().normalize()
        val root = projectsRoot.toAbsolutePath().normalize()
        require(dir.parent == root && dir != root) { "Refusing to rename a project outside the projects directory: $dir" }
        if (live == null) return ProjectPackaging.renameProject(dir, newName)
        val data = live.data
        live.commit(data.copy(projects = data.projects.map { it.copy(name = newName) }), emptyList())
        live.save()
        return true
    }

    /**
     * Warm the host's Kotlin compiler with no project open, for a process that will compile but has not
     * opened its project yet (the `:build` daemon at the IDE's project open). The compiler is
     * application-scoped, so the engine the daemon opens later compiles on the warm one. No-op without a
     * host compiler.
     */
    fun warmKotlinCompiler() {
        val compiler = kotlinCompiler ?: return
        val boot = listOfNotNull(androidTools?.androidJar) + (androidTools?.desugarStubs ?: emptyList())
        runCatching { compiler.warmUp(boot) }
    }

    // --- preferences (onboarding flag, last project, …) ---

    fun preference(key: String): String? = cachedPrefs().getProperty(key)

    /** Every preference key that starts with [prefix], for callers that keep one key per project or item. */
    fun preferenceKeys(prefix: String): List<String> =
        cachedPrefs().stringPropertyNames().filter { it.startsWith(prefix) }

    /**
     * Persist one app-global preference.
     *
     * Written through a temp file and renamed over the target, because this ONE file holds the analytics
     * install id and consent, the onboarding flag, the disabled-plugin set and the last-opened timestamps:
     * truncating it in place means a process death mid-write loses all of them, and a torn file reads back
     * as a fresh install. Best-effort on top of that -- a preference that cannot be saved is worth a log,
     * never a crash, since callers are UI toggles and background bookkeeping (a failing write was killing
     * the process from `setPreference` in the field).
     */
    fun setPreference(key: String, value: String) = setPreferences(mapOf(key to value))

    /**
     * Persist several app-global preferences in ONE write. A caller saving a group of keys (a whole code
     * style profile) must use this: one [setPreference] per key rewrote the file once per key.
     *
     * The values are visible to [preference] at once; the file is written on [prefsIo]. Callers are on the
     * UI thread (settings toggles, ad pacing, feature counters), and a synchronous rewrite of this file held the
     * main thread 3 to 14 seconds on phones whose storage the index pass kept busy (3.51.2 and 3.52.0
     * `main_stall`). [flushPreferences] writes now, for a caller that needs the file current.
     */
    fun setPreferences(values: Map<String, String>) {
        if (values.isEmpty()) return
        val current = cachedPrefs()
        synchronized(prefsLock) {
            // The in-memory copy takes the new values even if the disk write later fails, so the session sees them.
            prefsCache = Properties().apply {
                putAll(prefsCache ?: current)
                values.forEach { (k, v) -> setProperty(k, v) }
            }
            pendingPrefs.putAll(values)
        }
        if (prefsFlushQueued.compareAndSet(false, true)) {
            prefsIo.execute {
                prefsFlushQueued.set(false)
                flushPreferences()
            }
        }
    }

    /**
     * Write the preferences set so far to the file now. Merged onto the file as it is on disk, since another
     * process (the `:build` daemon) shares it and may have written since this one last read it.
     */
    fun flushPreferences(): Unit = synchronized(prefsWriteLock) {
        prefsWriting = true
        try {
            writePendingPrefs()
        } finally {
            prefsWriting = false
        }
    }

    /** True while a value set here may not be in the file yet: queued, or being written. */
    fun preferencesPending(): Boolean = prefsWriting || synchronized(prefsLock) { pendingPrefs.isNotEmpty() }

    @Volatile
    private var prefsWriting = false

    private fun writePendingPrefs() {
        val values = synchronized(prefsLock) {
            if (pendingPrefs.isEmpty()) return
            LinkedHashMap(pendingPrefs).also { pendingPrefs.clear() }
        }
        val stamp = stampOf(prefsFile)
        val known = synchronized(prefsLock) { prefsStamp }
        val changedOnDisk = stamp != known
        val base = if (changedOnDisk) loadPrefs() else synchronized(prefsLock) { Properties().apply { putAll(prefsCache ?: Properties()) } }
        val props = Properties().apply {
            putAll(base)
            values.forEach { (k, v) -> setProperty(k, v) }
        }
        runCatching {
            Files.createDirectories(prefsFile.parent)
            val tmp = prefsFile.resolveSibling("${prefsFile.fileName}.tmp")
            Files.newOutputStream(tmp).use { props.store(it, "CodeAssist preferences") }
            try {
                Files.move(tmp, prefsFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, prefsFile, StandardCopyOption.REPLACE_EXISTING)
            }
            val written = stampOf(prefsFile)
            synchronized(prefsLock) {
                prefsStamp = written
                // What the other process wrote joins the cache, under anything set here since this write began.
                if (changedOnDisk) prefsCache = Properties().apply { putAll(props); putAll(pendingPrefs) }
            }
        }.onFailure { log.warn("preferences ${values.keys} could not be saved to $prefsFile", it) }
    }

    // --- built-in plugin enable/disable (app-global; applied on the next launch) ---

    /** The persisted ids of disabled built-in plugins. Read once at startup to gate [env]'s plugin load; the
     *  Plugins settings screen edits it via [setDisabledPlugins] and prompts for a restart. */
    fun disabledPlugins(): Set<String> = readDisabledPlugins()

    private fun readDisabledPlugins(): Set<String> =
        preference(DISABLED_PLUGINS_KEY)?.split(",")?.mapNotNull { it.trim().ifEmpty { null } }?.toSet() ?: emptySet()

    /**
     * The installed plugin whose code is on [t]'s stack (or a cause's), with what the crash guard records of it;
     * null when none is. For a process with no UI of its own (the `:build` daemon) to name the plugin that is
     * killing it, so the UI process can turn that plugin off.
     */
    fun blameCrash(t: Throwable): dev.ide.core.plugins.PluginCrashGuard.Blamed? {
        val loaders = env.externalPluginLoaders.takeIf { it.isNotEmpty() } ?: return null
        val id = dev.ide.core.plugins.PluginBlame.ofLoaders(loaders).blame(t) ?: return null
        val manifest = env.installedPlugins.firstOrNull { it.manifest.id == id }?.manifest
        return dev.ide.core.plugins.PluginCrashGuard.Blamed(id, manifest?.version ?: "?", manifest?.name ?: id)
    }

    /** Persist [ids] as the disabled built-in plugins; takes effect on the next launch. */
    fun setDisabledPlugins(ids: Set<String>) {
        // A plugin turned off for crashing that the user turns back on is theirs to try again: forget the crash.
        pluginCrashGuard.forget(readDisabledPlugins() - ids)
        setPreference(DISABLED_PLUGINS_KEY, ids.sorted().joinToString(","))
        pluginChanges.choicesChanged(ids, consentedPlugins())
    }

    /**
     * Installed plugins the user has accepted running inside the IDE. Stored as the accepted set rather than
     * the refused one: a plugin absent here has not been refused, only not asked about yet, and an
     * accept-by-default would load third-party code before any disclosure was shown.
     */
    fun consentedPlugins(): Set<String> =
        preference(CONSENTED_PLUGINS_KEY)?.split(",")?.mapNotNull { it.trim().ifEmpty { null } }?.toSet()
            ?: emptySet()

    /**
     * Record that the user allowed installed plugin [id] as it is installed now (its capabilities and signer), so
     * a later build that asks for more, or comes from someone else, is asked about again. Call before
     * [setConsentedPlugins] adds it.
     */
    fun recordConsentGrant(id: String) {
        if (env.grantConsent(id) == null) return
        setPreference(CONSENT_GRANTS_KEY, dev.ide.core.plugins.ConsentGrantCodec.encode(env.consentGrants))
    }

    /** Persist [ids] as the accepted installed plugins; takes effect on the next launch. */
    fun setConsentedPlugins(ids: Set<String>) {
        setPreference(CONSENTED_PLUGINS_KEY, ids.sorted().joinToString(","))
        pluginChanges.choicesChanged(disabledPlugins(), ids)
    }

    /** What [applyPluginChoicesLive] did: plugins loaded and unloaded now, and the ones left for a restart, with why. */
    data class LivePluginChanges(val loaded: List<String>, val unloaded: List<String>, val failed: Map<String, String>)

    /**
     * Apply the user's current enable and consent decisions for INSTALLED plugins in the running app: load each
     * one that is now allowed and on, unload each one that is now off, so an answer on the Plugins screen takes
     * effect at once. A plugin that cannot be taken up live (its load fails, another running plugin depends on
     * it) stays in [pluginChanges] for a restart. Built-ins still change on the next launch.
     */
    @Synchronized
    fun applyPluginChoicesLive(): LivePluginChanges {
        env.setPluginChoices(disabledPlugins(), consentedPlugins())
        val catalog = env.pluginCatalog
        val loaded = ArrayList<String>()
        val unloaded = ArrayList<String>()
        val failed = LinkedHashMap<String, String>()
        // Off first, then on, each repeated while it makes progress: a dependent has to go before what it needs,
        // and come up after it.
        val toUnload = catalog.externalIds.filterTo(ArrayList()) { !catalog.isEnabled(it) && env.isPluginRunning(it) }
        do {
            val before = toUnload.size
            toUnload.removeAll { id -> (env.unloadPluginNow(id) == null).also { if (it) unloaded += id else failed[id] = env.unloadPluginNow(id) ?: "" } }
        } while (toUnload.isNotEmpty() && toUnload.size < before)
        val toLoad = catalog.externalIds.filterTo(ArrayList()) { catalog.isEnabled(it) && !env.isPluginRunning(it) }
        do {
            val before = toLoad.size
            toLoad.removeAll { id ->
                when (val r = env.loadPluginNow(id)) {
                    is ApplicationEnvironment.PluginReload.Reloaded -> { loaded += id; failed.remove(id); true }
                    is ApplicationEnvironment.PluginReload.Failed -> { failed[id] = r.reason; r.unloaded }
                }
            }
        } while (toLoad.isNotEmpty() && toLoad.size < before)
        // What now runs as decided needs no restart, and neither does a plugin that is off and was never running.
        for (id in loaded + unloaded) pluginChanges.settled(id)
        for (id in catalog.externalIds) if (id !in failed && !catalog.isEnabled(id) && !env.isPluginRunning(id)) pluginChanges.settled(id)
        if (loaded.isNotEmpty() || unloaded.isNotEmpty()) runCatching { appRestarter()?.refreshPluginProcesses() }
        return LivePluginChanges(loaded, unloaded, failed)
    }

    /**
     * Plugin app [packageName] was installed or installed over while the app runs. Listed at once; a running
     * plugin gets its new build in place, and one already allowed and on (installed again) is loaded. A new
     * plugin is only listed: it waits for consent. [plugin] is null for a package whose manifest could not be
     * read, which stays listed for a restart.
     */
    @Synchronized
    fun pluginPackageInstalled(packageName: String, plugin: dev.ide.plugin.external.DiscoveredPlugin?, name: String?) {
        pluginChanges.packageInstalled(packageName, name)
        if (plugin == null) return
        val id = plugin.manifest.id
        when (val r = env.pluginAppeared(plugin)) {
            is ApplicationEnvironment.PluginArrival.Reloaded -> {
                pluginChanges.settled(id, packageName)
                runCatching { appRestarter()?.refreshPluginProcesses() }
            }
            is ApplicationEnvironment.PluginArrival.Listed -> {
                if (!env.pluginCatalog.isEnabled(id)) {
                    pluginChanges.settled(id, packageName)
                } else if (env.loadPluginNow(id) is ApplicationEnvironment.PluginReload.Reloaded) {
                    pluginChanges.settled(id, packageName)
                    runCatching { appRestarter()?.refreshPluginProcesses() }
                }
            }
            is ApplicationEnvironment.PluginArrival.NeedsRestart -> log.info("plugin '$id' waits for a restart: ${r.reason}")
        }
    }

    /** Plugin app [packageName] was uninstalled while the app runs: unloaded and dropped from the lists. */
    @Synchronized
    fun pluginPackageRemoved(packageName: String) {
        pluginChanges.packageRemoved(packageName)
        val id = env.pluginRemoved(packageName) ?: return
        if (env.isPluginRunning(id)) return
        pluginChanges.settled(id, packageName)
        runCatching { appRestarter()?.refreshPluginProcesses() }
    }

    /** The host's restarter, or null on a host that cannot restart itself (desktop, tests). */
    fun appRestarter(): AppRestarter? = env.container.getServiceOrNull(APP_RESTARTER)

    /** What tells this process the prefs file changed under it: the id of the file (a write from another
     *  process renames a new one over it), its modification time and its size. */
    private data class PrefsStamp(val fileKey: Any?, val modified: Long, val size: Long)

    private fun stampOf(file: Path): PrefsStamp? = runCatching {
        val a = Files.readAttributes(file, BasicFileAttributes::class.java)
        PrefsStamp(a.fileKey(), a.lastModifiedTime().toMillis(), a.size())
    }.getOrNull()

    /**
     * The prefs as last read, re-read only when the file changed. Every [preference] call used to open and
     * parse the whole file, and Settings reads dozens of keys per frame it rebuilds (one per control, about
     * 30 per [dev.ide.core.settings.SettingsStore.load]), on the UI thread: that was the lag in the settings
     * screens. The file is stat'ed at most every [PREFS_RECHECK_NANOS], which still sees a write from another
     * process (the `:build` daemon shares this file) within a fraction of a second; this process's own writes
     * land in the cache at once. The keymap reads two keys per command on every key press, so a stat per read
     * was dozens of syscalls and path objects per keystroke. Callers must not mutate the result.
     */
    private fun cachedPrefs(): Properties {
        var recheckHere = false
        synchronized(prefsLock) {
            val cached = prefsCache
            if (cached != null) {
                val now = System.nanoTime()
                if (now - prefsCheckedAt < PREFS_RECHECK_NANOS) return cached
                prefsCheckedAt = now
                // On the UI thread the stat that notices another process's write runs on [prefsIo]: on main it
                // took seconds when the storage was busy (3.51.2 and 3.52.0 `main_stall`). Anywhere else, the
                // `:build` process reading a setting at build start included, it runs here, so the read is current.
                if (dev.ide.core.BackgroundThreads.onUiThread()) {
                    recheckPrefsInBackground()
                    return cached
                }
                recheckHere = true
            }
        }
        if (recheckHere) {
            runCatching { recheckPrefs() }.onFailure { log.warn("preferences at $prefsFile could not be rechecked", it) }
            synchronized(prefsLock) { prefsCache?.let { return it } }
        }
        // The first read has nothing to serve yet, so it reads the file itself (the constructor's, normally).
        val stamp = stampOf(prefsFile)
        val loaded = loadPrefs()
        synchronized(prefsLock) {
            prefsCache?.let { return it } // another thread got there first
            prefsCache = loaded
            prefsStamp = stamp
            prefsCheckedAt = System.nanoTime()
            return loaded
        }
    }

    private fun recheckPrefsInBackground() {
        if (!prefsRecheckQueued.compareAndSet(false, true)) return
        prefsIo.execute {
            prefsRecheckQueued.set(false)
            runCatching { recheckPrefs() }.onFailure { log.warn("preferences at $prefsFile could not be rechecked", it) }
        }
    }

    /** Re-read the file if another process replaced it, keeping this process's unwritten values on top. */
    private fun recheckPrefs() = synchronized(prefsWriteLock) {
        val known = synchronized(prefsLock) { prefsStamp }
        val stamp = stampOf(prefsFile)
        if (stamp == known) return@synchronized
        val loaded = loadPrefs()
        synchronized(prefsLock) {
            if (prefsStamp != known) return@synchronized
            prefsCache = Properties().apply { putAll(loaded); putAll(pendingPrefs) }
            prefsStamp = stamp
        }
    }

    private fun loadPrefs(): Properties = Properties().apply {
        // Unreadable prefs mean defaults, not a failure to start: every caller has one.
        runCatching { if (Files.exists(prefsFile)) Files.newInputStream(prefsFile).use { load(it) } }
            .onFailure { log.warn("preferences at $prefsFile could not be read; using defaults", it) }
    }

    // --- backup ---

    /**
     * Zip every [backupRoots] tree into a single `.zip` under `<home>/exports`, skipping build outputs,
     * caches, the bundled SDK/keystore, and prior exports. On-device this captures the project
     * sources (including any from a previous, incompatible app version still on disk). Returns the
     * created zip.
     */
    fun exportBackup(): Path {
        val exportsDir = homeDir.resolve("exports").also { Files.createDirectories(it) }
        val dest = exportsDir.resolve("codeassist-backup-${System.currentTimeMillis()}.zip")
        ZipOutputStream(Files.newOutputStream(dest)).use { zip ->
            for (root in backupRoots) {
                if (!Files.exists(root)) continue
                val prefix = root.fileName?.toString() ?: "backup"
                Files.walk(root).use { stream ->
                    stream.filter { Files.isRegularFile(it) && !isExcluded(root, it) }.forEach { file ->
                        val rel = root.relativize(file).toString().replace(File.separatorChar, '/')
                        zip.putNextEntry(ZipEntry("$prefix/$rel"))
                        Files.copy(file, zip)
                        zip.closeEntry()
                    }
                }
            }
        }
        return dest
    }

    /** Bulky/derived/bundled files that don't belong in a project backup. */
    private fun isExcluded(root: Path, file: Path): Boolean {
        val name = file.fileName.toString()
        if (name == "android.jar" || name == "debug.keystore") return true
        val rel = root.relativize(file).toString().replace(File.separatorChar, '/')
        if (rel.contains(".platform/caches/") || rel.contains(".platform/local-history/")) return true
        if (rel.split('/').any { it == ".gradle" || it == TRASH_DIR }) return true
        // `build/` and `exports/` are output only outside a source tree; a package named `build` is source.
        return ProjectFiles.isBuildOutput(rel, isDirectory = false, outputDirs = COPY_OUTPUT_DIRS, products = false)
    }

    // --- shareable project packages (.caproj) ---

    /**
     * Export the project at [rootPath] to a `.caproj` under `<home>/exports` (a fresh, non-clobbering file
     * name derived from the project name) and return it. The package carries the project's source-of-truth
     * plus a [CaprojManifest] and, when [ProjectPackaging.ExportOptions.bundleDependencies] is set, the
     * resolved dependency cache so the recipient can build offline. See [ProjectPackaging].
     */
    internal fun exportProject(rootPath: String, options: ProjectPackaging.ExportOptions): Path {
        val projectDir = Paths.get(rootPath)
        val meta = exportMeta(projectDir)
        val exportsDir = homeDir.resolve("exports").also { Files.createDirectories(it) }
        val base = slug(meta.name).ifEmpty { "project" }
        var out = exportsDir.resolve("$base.${CaprojFormat.EXTENSION}")
        var n = 2
        while (Files.exists(out)) { out = exportsDir.resolve("$base-$n.${CaprojFormat.EXTENSION}"); n++ }
        return ProjectPackaging.export(projectDir, out, options, exportIcon(projectDir), meta, storeContent(options))
    }

    /**
     * Export the project at [rootPath] as a best-effort Gradle project: the sources plus generated build
     * scripts, zipped under `<home>/exports` next to the `.caproj` exports. The build files are derived from
     * the project model, so what has no Gradle equivalent comes back in [GradleProjectExport.Outcome.notes]
     * rather than being silently dropped. See [GradleProjectExport].
     */
    internal fun exportGradleProject(rootPath: String): GradleProjectExport.Outcome {
        val projectDir = Paths.get(rootPath)
        val name = runCatching { ModelPersistence.load(projectDir.toString()) }.getOrNull()?.projects?.firstOrNull()?.name
            ?: projectDir.fileName?.toString().orEmpty()
        val folder = slug(name).ifEmpty { "project" }
        val exportsDir = homeDir.resolve("exports").also { Files.createDirectories(it) }
        var out = exportsDir.resolve("$folder-gradle.zip")
        var n = 2
        while (Files.exists(out)) { out = exportsDir.resolve("$folder-gradle-$n.zip"); n++ }
        return GradleProjectExport.exportZip(projectDir, out, folder)
    }

    /**
     * What the export screen needs to offer choices before packaging the project at [rootPath]: every module
     * with the share of the package it accounts for and the modules it depends on, plus the extra bytes
     * "bundle dependencies" would add. Null when [rootPath] holds no readable project model.
     */
    internal fun exportPlan(rootPath: String): ExportPlan? {
        val projectDir = Paths.get(rootPath)
        val project = runCatching { ModelPersistence.load(projectDir.toString()) }.getOrNull()?.projects?.firstOrNull() ?: return null
        val specs = moduleSpecs(project)
        val measured = ProjectPackaging.measure(projectDir, specs).associateBy { it.name }
        val byId = project.modules.associate { it.id to it.name }
        val modules = project.modules.mapIndexed { i, m ->
            val stats = measured[m.name]
            ExportModule(
                name = m.name,
                typeId = m.typeId,
                path = specs[i].path,
                fileCount = stats?.fileCount ?: 0,
                sizeBytes = stats?.sizeBytes ?: 0L,
                dependsOn = m.dependencies.filterIsInstance<ModuleDependency>()
                    .map { byId[it.target.value] ?: it.target.value }
                    .filter { it != m.name }
                    .distinct(),
            )
        }
        return ExportPlan(modules, ProjectPackaging.bundledDepsSize(projectDir))
    }

    /** The screenshots picked in the export screen, read as store content (the packager's carrier for them),
     *  or null when none were attached. Unreadable or oversized images are dropped. */
    private fun storeContent(options: ProjectPackaging.ExportOptions): ProjectPackaging.StoreContent? {
        val shots = options.screenshotPaths.take(MAX_EXPORT_SCREENSHOTS).mapNotNull { path ->
            runCatching {
                val file = Paths.get(path)
                if (Files.size(file) > MAX_SCREENSHOT_BYTES) null else Files.readAllBytes(file)
            }.getOrNull()
        }
        if (shots.isEmpty()) return null
        return ProjectPackaging.StoreContent(
            summary = options.description.trim(), category = "", tags = emptyList(),
            highlights = emptyList(), language = null, screenshots = shots,
        )
    }

    /** Read a `.caproj`'s manifest, file peek, and icon for the import preview, without extracting it. */
    internal fun readPackagePreview(archivePath: String): ProjectPackaging.Preview? =
        ProjectPackaging.readPreview(Paths.get(archivePath))

    /**
     * Import the `.caproj` at [archivePath] into a new workspace under [projectsRoot] and open it. Returns
     * null when the archive isn't a valid package, its format is newer than this build understands, or the
     * extracted tree isn't a loadable workspace (the half-written directory is cleaned up).
     */
    fun importProject(archivePath: String, projectName: String? = null): IdeServices? {
        val archive = Paths.get(archivePath)
        val preview = ProjectPackaging.readPreview(archive) ?: return null
        if (preview.manifest.format > CaprojFormat.FORMAT_VERSION) return null
        val name = projectName?.trim()?.takeIf { it.isNotEmpty() } ?: preview.manifest.name
        val dest = uniqueProjectDir(name)
        val ok = runCatching { ProjectPackaging.unpack(archive, dest) }.isSuccess && ModelPersistence.exists(dest.toString())
        if (!ok) { runCatching { deleteTree(dest) }; return null }
        if (name != preview.manifest.name) ProjectPackaging.renameProject(dest, name)
        return open(dest.toString())
    }

    /** Where [importProject] would put a package imported under [name] — what the import preview shows as the
     *  destination. Computes the path without creating anything. */
    internal fun plannedImportDir(name: String): Path = uniqueProjectDir(name)

    /** Project-derived package metadata: name, module list, and Android app namespace read cheaply from the model. */
    private fun exportMeta(projectDir: Path): ProjectPackaging.ExportMeta {
        val project = runCatching { ModelPersistence.load(projectDir.toString()) }.getOrNull()?.projects?.firstOrNull()
        val androidFacets = project?.modules?.mapNotNull { m ->
            m.facets.firstOrNull { it.tomlTable == AndroidFacetCodec.tomlTable }?.let { AndroidFacetCodec.decode(it.values) }
        } ?: emptyList()
        val appFacet = androidFacets.firstOrNull { it.isApplication } ?: androidFacets.firstOrNull()
        return ProjectPackaging.ExportMeta(
            name = project?.name ?: projectDir.fileName?.toString() ?: "project",
            isAndroid = androidFacets.isNotEmpty(),
            packageName = appFacet?.let { it.applicationId ?: it.namespace },
            modules = project?.let { moduleSpecs(it) } ?: emptyList(),
            createdBy = CaprojFormat.APP_NAME,
            exportedAt = System.currentTimeMillis(),
        )
    }

    /** Each module of [project] with its directory relative to the WORKSPACE root — the project root and the
     *  module dir joined, since the packager walks from the workspace root. */
    private fun moduleSpecs(project: ProjectData): List<ProjectPackaging.ModuleSpec> =
        project.modules.map { m ->
            val path = listOf(project.rootRelPath, m.dirRelPath)
                .filter { it.isNotBlank() && it != "." }
                .joinToString("/") { it.trim('/') }
            ProjectPackaging.ModuleSpec(m.name, path, m.typeId)
        }

    /**
     * The Android launcher icon's raster bytes for the project rooted at [rootPath], or null.
     *
     * Public because publishing needs the same bytes the package preview uses: a store listing draws the
     * project's own icon, and the only place that knows how to find it is here.
     */
    fun launcherIconBytes(rootPath: String): ByteArray? =
        // Paths.get, never Path.of (API 34 on ART): inside runCatching the NoSuchMethodError would be
        // swallowed, and every project would silently publish with no icon on a device below API 34.
        runCatching { exportIcon(Paths.get(rootPath)) }.getOrNull()

    /** The Android launcher icon's raster bytes for the package preview, or null (non-raster icons fall back
     *  to the initial-letter tile in the importer, matching the picker). */
    private fun exportIcon(projectDir: Path): ByteArray? {
        val icon = runCatching { ProjectIconLocator.locate(projectDir) }.getOrNull()
        return (icon as? LauncherIcon.Raster)?.let { runCatching { Files.readAllBytes(it.path) }.getOrNull() }
    }

    // --- legacy project recovery ---

    /** Whether any of [legacyDataDirs] holds anything: an earlier version of the app was used on this device. */
    fun hasLegacyData(): Boolean = legacyDataMemo ?: legacyDataDirs.any { dir ->
        runCatching { Files.isDirectory(dir) && Files.list(dir).use { it.findAny().isPresent } }.getOrDefault(false)
    }.also { legacyDataMemo = it }

    /**
     * [hasLegacyData], once known. Nothing in the app writes those folders, so the answer holds for the process;
     * the host asks once off the main thread at startup, and the app's first screen then reads it from here.
     */
    @Volatile
    private var legacyDataMemo: Boolean? = null

    /**
     * One-time recovery for users upgrading from a build that kept projects in internal app storage (before
     * the move to external app storage): copy every loadable project workspace found under [legacyDataDirs]
     * into [projectsRoot] so it reappears in the picker. Non-destructive — the originals stay in place (and
     * remain part of a backup) — and guarded by a preference so it runs at most once. Returns the number of
     * projects recovered. Only finds workspaces in the current on-disk model format; data from an
     * incompatible older app is left for [exportBackup] / the file manager.
     */
    fun importLegacyProjects(): Int {
        if (preference(LEGACY_IMPORTED_PREF) == "true") return 0
        var imported = 0
        for (legacy in legacyDataDirs) {
            // Current-format workspaces (e.g. this app's earlier internal-storage projects): copy verbatim.
            for (src in legacyProjectDirs(legacy) { ModelPersistence.exists(it.toString()) }) {
                val dest = uniqueProjectDir(src.fileName.toString())
                if (runCatching { copyTree(src, dest) }.isSuccess) imported++
                else runCatching { deleteTree(dest) } // drop a half-copied directory
            }
            // Legacy Gradle projects (e.g. v0.2.9): copy sources, then import their model from the scripts.
            for (src in legacyProjectDirs(legacy) { GradleImport.isGradleProject(it) }) {
                val dest = uniqueProjectDir(src.fileName.toString())
                val ok = runCatching {
                    copyTree(src, dest)
                    IdeServices.importExternalProjectAt(dest, sdk(), languageLevel, env)
                }.getOrDefault(false)
                if (ok) imported++ else runCatching { deleteTree(dest) }
            }
        }
        setPreference(LEGACY_IMPORTED_PREF, "true")
        return imported
    }

    /** Direct children of a legacy home (and of its `projects/` subdir) matching [accept]. */
    private fun legacyProjectDirs(legacy: Path, accept: (Path) -> Boolean): List<Path> {
        if (!Files.isDirectory(legacy)) return emptyList()
        val bases = listOf(legacy, legacy.resolve("projects")).filter { Files.isDirectory(it) }
        val found = LinkedHashSet<Path>()
        for (base in bases) {
            runCatching {
                Files.newDirectoryStream(base).use { stream ->
                    for (dir in stream) if (Files.isDirectory(dir) && accept(dir)) found.add(dir)
                }
            }
        }
        return found.toList()
    }

    /** Recursive copy, skipping bulky/derived trees (build outputs, caches) the way [exportBackup] does. */
    private fun copyTree(src: Path, dest: Path) {
        Files.walk(src).use { stream ->
            stream.forEach { path ->
                val rel = src.relativize(path).toString().replace(File.separatorChar, '/')
                if (rel.contains(".platform/caches/") || rel.contains(".platform/local-history/") ||
                    rel.split('/').any { it == ".gradle" } ||
                    ProjectFiles.isBuildOutput(rel, isDirectory = Files.isDirectory(path), outputDirs = setOf("build"), products = false)
                ) return@forEach
                val target = dest.resolve(src.relativize(path).toString())
                if (Files.isDirectory(path)) Files.createDirectories(target)
                else {
                    Files.createDirectories(target.parent)
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }

    private fun deleteTree(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    /**
     * Delete [dir] and everything under it, carrying on past whatever cannot be removed, so one stuck file
     * leaves only itself and its parents behind. Returns whether [dir] is gone.
     */
    private fun deleteTreeLenient(dir: Path): Boolean {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return true
        runCatching {
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    runCatching { Files.deleteIfExists(file) }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    runCatching { Files.deleteIfExists(file) }
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                    runCatching { Files.deleteIfExists(d) }
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)
    }

    /** Dispose application-scoped services + the app extension registry. Call on app exit, after the open
     *  project is closed. */
    fun dispose() {
        runCatching { flushPreferences() }
        scratchEngines.values.forEach { runCatching { it.close() } }
        scratchEngines.clear()
        runCatching { env.close() }
    }

    private fun uniqueProjectDir(name: String): Path {
        val base = slug(name).ifEmpty { "project" }
        var candidate = projectsRoot.resolve(base)
        var n = 2
        while (Files.exists(candidate)) {
            candidate = projectsRoot.resolve("$base-$n"); n++
        }
        return candidate
    }

    private fun slug(name: String): String =
        name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    companion object {
        /** Where preference writes and file rechecks run: one daemon thread at normal priority, so a write
         *  lands within moments even while the index pass keeps the lowered threads busy. Exits when idle. */
        private val prefsIo: java.util.concurrent.ExecutorService = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(),
        ) { r -> Thread(r, "prefs-io").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }

        /** Managers whose queued preference writes a JVM exit must not drop ([prefsIo] is a daemon thread). */
        private val liveManagers = java.util.Collections.newSetFromMap(java.util.WeakHashMap<ProjectManager, Boolean>())

        private val exitHook by lazy {
            runCatching {
                Runtime.getRuntime().addShutdownHook(Thread({
                    synchronized(liveManagers) { liveManagers.toList() }.forEach { runCatching { it.flushPreferences() } }
                }, "prefs-flush"))
            }
        }

        private fun flushOnExit(manager: ProjectManager) {
            exitHook
            synchronized(liveManagers) { liveManagers.add(manager) }
        }

        /** How long [cachedPrefs] trusts its copy before stat'ing the file again. */
        private const val PREFS_RECHECK_NANOS = 250_000_000L

        private const val LEGACY_IMPORTED_PREF = "legacy.projects.imported"
        /** [trashDir]'s name under the projects folder. */
        private const val TRASH_DIR = ".trash"
        private const val PLATFORM_DIR = ".platform"
        private const val DISABLED_PLUGINS_KEY = "plugins.disabled"
        private const val CONSENTED_PLUGINS_KEY = "plugins.consented"
        /** Where [recordConsentGrant] keeps each allowed plugin's capabilities and signer. Also read by the
         *  plugin sandbox's setup, which re-allows the plugin under development on every launch. */
        const val CONSENT_GRANTS_KEY = "plugins.consentGrants"

        /** Desktop host: an installed Android SDK if present (so `android.*` resolves), else a detected JDK; Java 17. */
        fun desktop(
            projectsRoot: Path,
            legacyDataDirs: List<Path> = emptyList(),
            /** Installs onto a connected device over adb, so the android Run works from the desktop too. */
            apkInstaller: ApkInstaller? = null,
        ): ProjectManager =
            ProjectManager(
                projectsRoot,
                projectsRoot.parent ?: projectsRoot,
                storageRoot = projectsRoot.parent ?: projectsRoot,
                { IdeServices.defaultDesktopSdk() },
                LanguageLevel.JAVA_17,
                androidTools = null,
                legacyDataDirs = legacyDataDirs,
                apkInstaller = apkInstaller,
            )

        /**
         * On-device (ART) host: the bundled `android.jar` boot classpath + native tool ports; Java 8.
         * A backup captures the live projects under [projectsRoot] plus every [legacyDataDirs] tree, and
         * [importLegacyProjects] copies any loadable projects out of those trees into [projectsRoot], so
         * project files left by a previous app version (e.g. in internal storage before the move to external
         * app storage) reappear in the picker and stay recoverable.
         */
        fun onDevice(
            projectsRoot: Path,
            bootClasspath: List<String>,
            androidToolsDir: Path,
            debugKeystore: Path,
            /** The app's external storage root (`getExternalFilesDir(null)`), browsed by a file manager;
             *  sits above [projectsRoot] and holds sibling data like a previous version's projects. */
            storageRoot: Path,
            /** Extra directories a backup should also sweep up — a legacy internal-storage home and the
             *  previous app version's projects directory. */
            legacyDataDirs: List<Path> = emptyList(),
            /** The host's console-run interpreter (a bytecode VM whose peers are dexed on ART), so a Java
             *  console `run` works on device. */
            programInterpreter: ProgramInterpreter? = null,
            /** The device's `Build.VERSION.SDK_INT` — the min-api the Android APK build/dex targets. */
            deviceApiLevel: Int = 21,
            /** The host's APK installer, so the android Run (build + install + launch) works on device. */
            apkInstaller: ApkInstaller? = null,
            /** The host's live custom-view runtime, so the layout preview renders custom views in every project. */
            customViewRuntime: dev.ide.preview.impl.CustomViewRuntime? = null,
            /** The host's real-view layout renderer (layoutlib-on-device), so the preview can render real views. */
            realViewRuntime: dev.ide.preview.impl.RealViewRuntime? = null,
            /** The host's ART Kotlin compiler-plugin loader (D8-dex + DexClassLoader), so runtime Kotlin
             *  compiler plugins can be applied on device. */
            kotlinPluginLoader: dev.ide.lang.kotlin.compile.KotlinPluginLoader? = null,
            /** The host's persistent forked-VM Kotlin compiler, so `compileKotlin` runs off the app heap with
             *  a heap above the app cap. Null → in-process K2 (the forked one also self-falls-back). */
            kotlinCompiler: dev.ide.lang.kotlin.compile.KotlinCompilerBackend? = null,
            /** The host's forked-VM R8 shrinker (`dalvikvm64 -Xmx…`), so the release/minify R8 pass gets a heap
             *  above the app cap. Null → in-process R8 (the shrinker also self-falls-back if forking fails). */
            r8Shrinker: dev.ide.android.support.tools.Shrinker? = null,
            /** The host's forked-VM D8 dexer for the dex merge step (debug-path memory peak). Null → in-process. */
            r8MergeDexer: dev.ide.android.support.tools.Dexer? = null,
            /** Max class-dex per merge batch on a large app (the "Dex merge batch size" setting); read per build. */
            mergeChunkProvider: () -> Int = { dev.ide.core.settings.BuiltInSettingsPages.DEX_MERGE_BATCH_DEFAULT },
            /** The bundled `:applog-runtime` jar (extracted from assets), woven into debug builds so the running
             *  app forwards its logs to the IDE. Null → app-log forwarding off. */
            appLogRuntimeJar: Path? = null,
            /** The host's app-log channel (hosts the LocalServerSocket the injected bridge connects to). */
            appLogChannel: AppLogChannel? = null,
            /** Whether app-log forwarding is enabled (the "Forward app logs" setting; read per build). Default on. */
            appLogEnabledProvider: () -> Boolean = { true },
            /** Where debug builds download pre-dexed libraries from (read per build); null = off. */
            dexPackUrlProvider: () -> String? = { dev.ide.android.support.pack.LibraryPack.DEFAULT_BASE_URL },
            /** The app's pre-dexed bundled jars, by name (see [AndroidDeviceTools.predexedJars]). */
            predexedJars: Map<String, Path> = emptyMap(),
            /** The host's installed-plugin sources (on device: the installed plugin APKs). */
            pluginSources: List<dev.ide.plugin.external.PluginSource> = emptyList(),
            /** The running IDE's version, checked against an installed plugin's `minHostVersion`. */
            hostVersion: String? = null,
            /** The app's private storage for plugins' `privateDataDir`s (`<filesDir>/plugin-private`). */
            pluginPrivateDataRoot: Path? = null,
            /** Directories plugins used before `privateDataDir`, by plugin id. */
            legacyPluginDirs: Map<String, List<Path>> = emptyMap(),
            /** This install's own debug keystore (see [AndroidDeviceTools.userDebugKeystore]). */
            userDebugKeystore: Path? = null,
            /** Who signed an installed app (see [AndroidDeviceTools.installedSignerSha256]). */
            installedSignerSha256: (String) -> String? = { null },
        ): ProjectManager {


            // android.jar carries no java.awt/javax.swing, so a Swing project could not be compiled on
            // device without the owned toolkit's API on the platform classpath (see [SwingApiStubs]).
            val sdk = SdkData(
                "android",
                bootClasspath + listOfNotNull(SwingApiStubs.bundled()?.toString()),
                buildToolsPath = null,
                kind = PlatformKind.ANDROID,
            )
            // android.jar is the first boot entry; later entries (the desugar stubs) join the compile platform.
            val tools = AndroidDeviceTools(Paths.get(bootClasspath.first()), androidToolsDir, debugKeystore, deviceApiLevel,
                desugarStubs = bootClasspath.drop(1).map { Paths.get(it) }, r8Shrinker = r8Shrinker, r8MergeDexer = r8MergeDexer,
                mergeChunkProvider = mergeChunkProvider, appLogRuntimeJar = appLogRuntimeJar, appLogEnabled = appLogEnabledProvider,
                dexPackUrl = dexPackUrlProvider, predexedJars = predexedJars,
                userDebugKeystore = userDebugKeystore, installedSignerSha256 = installedSignerSha256)
            return ProjectManager(
                projectsRoot,
                projectsRoot.parent ?: projectsRoot,
                storageRoot,
                { sdk },
                LanguageLevel.JAVA_8,
                tools,
                legacyDataDirs = legacyDataDirs,
                programInterpreter = programInterpreter,
                apkInstaller = apkInstaller,
                appLogChannel = appLogChannel,
                customViewRuntime = customViewRuntime,
                realViewRuntime = realViewRuntime,
                kotlinPluginLoader = kotlinPluginLoader,
                kotlinCompiler = kotlinCompiler,
                pluginSources = pluginSources,
                hostVersion = hostVersion,
                pluginPrivateDataRoot = pluginPrivateDataRoot,
                legacyPluginDirs = legacyPluginDirs,
            )
        }
    }
}
