package dev.ide.android

import android.content.Context
import android.os.Build
import android.os.Environment
import androidx.core.app.NotificationManagerCompat
import dev.ide.analytics.AnalyticsEvent
import dev.ide.analytics.DeviceInfo
import dev.ide.analytics.EventCategory
import dev.ide.analytics.Events
import dev.ide.android.fork.ForkedKotlinCompiler
import dev.ide.android.fork.ProcessIdentity
import dev.ide.android.plugins.ApkPluginSource
import dev.ide.android.plugins.PluginPackageWatcher
import dev.ide.android.preview.SwingAwareProgramInterpreter
import dev.ide.android.support.tasks.DexConcurrency
import dev.ide.lang.kotlin.compile.KotlinJvmCompiler
import dev.ide.build.jvm.run.VmProgramInterpreter
import dev.ide.analytics.impl.AnalyticsLogSink
import dev.ide.analytics.impl.DefaultAnalyticsService
import dev.ide.analytics.impl.SupabaseSink
import dev.ide.interp.impl.VM_PEER_FACTORY
import dev.ide.core.ANALYTICS_SERVICE
import dev.ide.core.APP_RESTARTER
import dev.ide.core.NOTIFICATION_PRESENTER
import dev.ide.core.DAILY_CHALLENGE_SERVICE
import dev.ide.core.STORE_ACCOUNT_SERVICE
import dev.ide.core.STORE_CATALOG_SOURCE
import dev.ide.core.STORE_MODERATION_SERVICE
import dev.ide.core.STORE_REVIEW_SERVICE
import dev.ide.core.STORE_SUBMISSION_SERVICE
import dev.ide.core.IdeServicesBackend
import dev.ide.core.project.ProjectManager
import dev.ide.core.settings.BuiltInSettingsPages
import dev.ide.platform.log.Log
import dev.ide.platform.log.Log.addSink
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.util.zip.ZipInputStream
import java.nio.file.Paths
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** The most of one thread's frames an ANR report carries: room for `AnrTrace.MAX_FRAMES` Compose-length frames. */
private const val ANR_FRAMES_CHARS = 4_000
/** The most of the render thread's native frames an ANR report carries. */
private const val RENDER_NATIVE_CHARS = 1_500

/**
 * On-device bootstrap for the IDE engine, the Android counterpart to :ide-desktop's wiring. ART has no
 * JDK to detect, so the Android SDK's `android.jar` (signatures for `java.*` + `android.*`) ships as an
 * asset, is copied into app storage once, and is fed as each workspace's boot classpath. The whole app
 * directory lives under `<external-files>/codeassist` (projects in `projects/`, one workspace dir each) —
 * app-specific external storage, so a [ProjectsDocumentsProvider] can surface that directory in the system
 * Files app / any file manager without the All-Files-Access permission. A [ProjectManager] creates/opens/lists
 * the projects, so the IDE supports live
 * in-session switching. The IDE starts on the project picker (no project is seeded); everything above that
 * (project model, JDT completion/analysis, indexing, the Android build) is the same `IdeServices` the
 * desktop runs, surfaced through the same `IdeServicesBackend`.
 */
object AndroidIde {
    /** The backend's screen trail, once there is a backend: the analytics log sink is built before it. */
    @Volatile
    private var trailSource: (() -> String?)? = null


    /**
     * How [dev.ide.core.BackgroundThreads] lower themselves here: nice 5, a third of a normal thread's CPU share
     * whenever the UI thread or the GC want it. Not [android.os.Process.THREAD_PRIORITY_BACKGROUND] (10): at 10
     * and above Android also moves the thread into the background cpuset, little cores only, which would starve
     * indexing even on an idle phone. Each process that runs an engine calls this before starting one.
     */
    fun installBackgroundPriority() {
        dev.ide.core.BackgroundThreads.lowerCurrentThread = {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT + 5)
        }
        dev.ide.core.BackgroundThreads.isUiThread = { android.os.Looper.getMainLooper().isCurrentThread }
    }

    /** Closes a finished activity's engine, one at a time. See [closeInBackground]. */
    private val closer = dev.ide.core.BackgroundThreads.prompt("engine-close")

    @Volatile
    private var closing: java.util.concurrent.Future<*>? = null

    /**
     * Close [session]'s engine off the calling thread. The activity's `onDestroy` used to do it on main: it
     * flushes analytics over the network and closes the index and project stores, which took up to 14 seconds
     * on a phone (3.51.2 and 3.52.0 `main_stall` reports). The next [bootstrap] waits for it, since a new engine
     * opens the same files.
     */
    fun closeInBackground(session: Session) {
        closing = try {
            closer.submit { session.close() }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            session.close()
            null
        }
    }

    /**
     * Heavy (file copy + project gen + JDT init): call off the main thread. One at a time.
     *
     * [adopt] takes the finished session and says whether anyone still wants it. The activity can be destroyed
     * while this runs; its session is then closed here, and the next bootstrap waits for that like for any other.
     */
    fun bootstrap(context: Context, adopt: (Session) -> Boolean): Session = synchronized(bootstrapLock) {
        val undo = SessionUndo()
        val session = try {
            bootstrap(context, undo)
        } catch (t: Throwable) {
            undo.run()
            throw t
        }
        if (!adopt(session)) closeInBackground(session)
        session
    }

    private val bootstrapLock = Any()

    /**
     * Whatever a [bootstrap] registers outside its own engine: with the system, or in a static. Each of those keeps
     * the whole engine reachable for the life of the process, and an activity can be created many times in one
     * process, so every one of them needs its undo added here. The next engine may have started by the time an undo
     * runs: undo only what is still this one's.
     */
    private class SessionUndo {
        private val steps = ArrayDeque<() -> Unit>()
        fun add(step: () -> Unit) { steps.addLast(step) }

        /** Newest first. */
        fun run() {
            while (true) runCatching(steps.removeLastOrNull() ?: return)
        }
    }

    private fun bootstrap(context: Context, undo: SessionUndo): Session {
        val startNs = System.nanoTime()
        // A previous activity's engine may still be closing (see closeInBackground).
        closing?.let { runCatching { it.get(CLOSE_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS) } }

        // Pin the process word-size BEFORE any engine is created. On a 32-bit ARM process the engine collapses
        // background index concurrency to stop provoking the 32-bit-ART torn-reference SIGSEGV (see RuntimeInfo).
        // `android.os.Process.is64Bit()` reports THIS process, not merely device capability (API 23+; minSdk 26).
        dev.ide.platform.RuntimeInfo.set32Bit(!android.os.Process.is64Bit())
        installBackgroundPriority()
        initBuiltApks(context)

        // App-specific EXTERNAL storage (Android/data/<pkg>/files/codeassist)
        val home = appHomeDir(context).apply { mkdirs() }
        val manager = createProjectManager(context)
        // The plugin sandbox (a second copy of the IDE, in its own process) shares this app's files, so anything
        // below that writes app-wide state or speaks for the whole app is the real IDE's alone.
        val sandbox = dev.ide.android.plugins.SandboxProcess.isSandbox(context)

        // Measure the forked-VM R8 heap ceiling once per app version, in the background, and cache it. The
        // Build Runtime settings use it as the heap slider's MAX (user scales down from the real device
        // limit) and the shrinker uses it as the default heap.
        detectR8CeilingAsync(context, manager)

        // Recover projects left in internal storage by a build from before the move to external app storage
        // (issues #1003 / #1024 / #1041 / #1042: projects vanishing from the picker after an update). Runs at
        // most once; non-destructive.
        runCatching { manager.importLegacyProjects() }

        // Delete per-project cache folders that moved to the shared root in a later build. Off the main thread
        // (it can delete hundreds of MB the first time), and the real IDE's job alone: the plugin sandbox shares
        // these files.
        if (!sandbox) {
            Thread({ runCatching { manager.pruneStaleProjectCaches() } }, "stale-project-caches")
                .apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
                .start()
        }

        // First to register, so the last to go: what the engine holds is let go of once nothing else uses it.
        undo.add { manager.dispose() }
        val analytics = buildAnalytics(context, manager, home, undo)

        // Crash breadcrumb: the 32-bit-ART SIGSEGV is a native fault, uncatchable in-process — so read what the
        // engine was doing if the PREVIOUS process died natively (via the OS exit reason), THEN arm the file for
        // this session's engine to write into. This is our only signal for that crash. See EngineBreadcrumb.
        val crumbFile = File(if (sandbox) dev.ide.android.plugins.SandboxProcess.homeDir(home) else home, "last-engine-op.log")
        dev.ide.platform.EngineBreadcrumb.init(crumbFile.toPath())
        // Exit records are per app, not per process: in the sandbox they would be the real IDE's.
        // The screen trail the previous process left, read before this one's first write replaces it.
        val trailFile = TrailFile(File(home, "last-trail.txt"))
        if (!sandbox) reportPreviousNativeCrash(context, manager, analytics, dev.ide.platform.EngineBreadcrumb.readLast(), trailFile.readLast())

        // Start with no project open (the picker is shown); opening one from it creates that project's engine
        // on demand. The download cache is shared across projects via the ProjectManager (sharedCachesRoot).
        // Build-process isolation (docs/build-process-isolation.md): always provide the factory that routes a
        // project's build/run to the separate `:build` daemon (RemoteBuildRunner); whether it's actually used
        // is the app-global "Build in a separate process" setting (default ON), checked in
        // IdeServicesBackend.buildRunnerFor. A build OOM then kills only that process, not the IDE.
        val appContext = context.applicationContext
        // Analytics is an application-scoped host service now; register it before the backend resolves it.
        manager.applicationContainer.registerServiceIfAbsent(ANALYTICS_SERVICE) { analytics }
        // A plugin's bytecode session (interp-api) needs peers dexed on ART: defining a class from class-file
        // bytes is not possible here, so the default ASM factory cannot realize a peer for an interpreted
        // class that extends a concrete platform class. Same factory the console run and the Compose preview
        // use. A class implementing only interfaces needs no peer at all, so this matters for the rest.
        manager.applicationContainer.registerServiceIfAbsent(VM_PEER_FACTORY) { DexPeerFactory() }
        // The remote Projects Store, from the same baked-in Supabase config. Registered here for the same
        // reason as analytics: it is built from transport config the manager knows nothing about. An empty
        // URL or key leaves it unconfigured and the store falls back to the bundled catalog.
        manager.applicationContainer.registerServiceIfAbsent(STORE_CATALOG_SOURCE) { buildStoreSource() }
        // 3.51.0 kept a Wireless debugging (adb) pairing key in the app's files and a notification channel for
        // pairing; that install route is gone, so both go too.
        java.io.File(appContext.filesDir, "adb").takeIf { it.exists() }?.let { runCatching { it.deleteRecursively() } }
        runCatching {
            appContext.getSystemService(android.app.NotificationManager::class.java)
                ?.deleteNotificationChannel("wireless_debugging")
        }
        // Sign-in and submissions. Built here too, and held so MainActivity can hand the OAuth deep link
        // straight to the instance the engine is using rather than a second one with no session in it.
        // OS notifications for the in-app center. Registered before the backend builds the center, which
        // resolves this port once.
        manager.applicationContainer.registerServiceIfAbsent(NOTIFICATION_PRESENTER) {
            AndroidNotificationPresenter(appContext)
        }
        // Reminders for someone who stopped using the app. The plugin sandbox is a second copy of the IDE over
        // the same files, and what is built there says nothing about the user's own use.
        if (!sandbox) {
            ReturnReminders.attach(appContext)
            manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.RETURN_NUDGE_HOST) { ReturnReminders }
            ReturnReminders.flushEvents(appContext, analytics)
            // The daily challenge: today's problem is out, and it closes soon with a streak on the line.
            ChallengeReminders.attach(appContext)
            manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.CHALLENGE_REMINDER_HOST) { ChallengeReminders }
            ChallengeReminders.flushEvents(appContext, analytics)
        }
        val supabaseAccounts = buildStoreAccounts(appContext)
        val storeAccounts: dev.ide.store.StoreAccountService =
            supabaseAccounts ?: dev.ide.store.StoreAccountService.Unsupported
        manager.applicationContainer.registerServiceIfAbsent(STORE_ACCOUNT_SERVICE) { storeAccounts }
        manager.applicationContainer.registerServiceIfAbsent(STORE_SUBMISSION_SERVICE) {
            buildStoreSubmissions(supabaseAccounts)
        }
        // Reviews: readable signed out, writable signed in, so it takes the account service when there is
        // one and still works without.
        manager.applicationContainer.registerServiceIfAbsent(STORE_REVIEW_SERVICE) {
            buildStoreReviews(supabaseAccounts)
        }
        // Moderation. Registered on every install, because whether this account may use it is the
        // database's answer and not the build's: the service is here, and `store_admins` decides.
        manager.applicationContainer.registerServiceIfAbsent(STORE_MODERATION_SERVICE) {
            buildStoreModeration(supabaseAccounts)
        }
        // Daily challenges. Reads go to the same Supabase project; submissions go to the judge, which is a
        // different service and can be absent without taking the tab down with it.
        manager.applicationContainer.registerServiceIfAbsent(DAILY_CHALLENGE_SERVICE) {
            buildDailyChallenges(supabaseAccounts)
        }
        // Preview Match rounds: the same project and session as the daily challenge.
        if (BuildConfig.SUPABASE_URL.isNotBlank() && BuildConfig.SUPABASE_KEY.isNotBlank() && supabaseAccounts != null) {
            manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.PREVIEW_MATCH_SERVICE) {
                dev.ide.store.impl.SupabasePreviewMatches(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_KEY, supabaseAccounts)
            }
        }
        // The "Get plugins" page: a public, read-only list, so it needs only the project config.
        if (BuildConfig.SUPABASE_URL.isNotBlank() && BuildConfig.SUPABASE_KEY.isNotBlank()) {
            manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.PLUGIN_DOWNLOAD_SERVICE) {
                dev.ide.store.impl.SupabasePluginDownloads(
                    BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_KEY,
                    // A plugin built per ABI is offered as this device's build.
                    deviceAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
                )
            }
        }
        manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.EXTERNAL_INSTALLERS) {
            val installers = ExternalApkInstaller(context)
            dev.ide.core.ExternalInstallers { installers.available() }
        }
        manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.PLUGIN_PACKAGES) {
            dev.ide.android.plugins.AndroidPluginPackages(appContext)
        }
        // Learn: the lesson catalog (and later progress + discussions). Reads work signed out, so this needs
        // only the project config; the session is used when there is one.
        if (BuildConfig.SUPABASE_URL.isNotBlank() && BuildConfig.SUPABASE_KEY.isNotBlank()) {
            manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.LEARN_REMOTE_SERVICE) {
                dev.ide.store.impl.SupabaseLearnService(BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_KEY, supabaseAccounts)
            }
        }
        // CodeAssist Free AI rides on the same session: the proxy takes the user's access token as its key.
        if (supabaseAccounts != null) {
            manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.AI_CREDITS_SERVICE) {
                dev.ide.store.impl.SupabaseAiCreditsService(
                    BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_KEY, supabaseAccounts, proxyUrl = BuildConfig.AI_PROXY_URL,
                )
            }
        }
        val backend = IdeServicesBackend(
            initial = null, manager = manager,
            buildRunnerFactory = { svc ->
                dev.ide.android.daemon.RemoteBuildRunner(
                    appContext, svc
                )
            },
            // The `:build` daemon posts a foreground-service progress notification; if notifications are off
            // (POST_NOTIFICATIONS denied on API 33+, or disabled in system settings) the isolated build is
            // pointless, so fall back to in-process builds. The first-build prompt (BuildNotificationGate) asks
            // for the grant; this is the live check the runner selection reads. See docs/build-process-isolation.md.
            notificationsAllowed = {
                NotificationManagerCompat.from(appContext).areNotificationsEnabled()
            },
            // Until ART compiles the APK (just updated, or no room to compile), `:build` would verify ~200 MB of
            // dex on its main thread at start: an ANR on slow phones (Play: "Executing service ...
            // BuildDaemonService"). Build in-process until then; the next project open re-decides.
            separateProcessAffordable = { dev.ide.android.daemon.ArtCompiledCode.compiled(appContext) },
        )
        val crashTrail = backend::crashTrail
        trailSource = crashTrail
        undo.add { if (trailSource === crashTrail) trailSource = null }
        if (!sandbox) backend.onTrailChanged = trailFile::update
        // The owned layout renderer draws through Compose; the layout services hand its output to plugins as pixels.
        val layoutFonts = androidx.compose.ui.text.font.createFontFamilyResolver(appContext)
        backend.ownedLayoutRasterizer = dev.ide.core.backend.OwnedLayoutRasterizer { r, w, h ->
            dev.ide.ui.editor.preview.rasterizeOwnedLayout(r, w, h, layoutFonts)
        }
        // Process-wide uncaught-exception handler: report app_crash, keep the app alive behind the non-fatal
        // dialog for a worker-thread crash, and let the system kill the process for a main-thread one (its looper
        // is gone; swallowing it left a frozen process that Play counted as an ANR). See IdeServicesBackend.
        val crashReporting = backend.installCrashReporting(
            isFatal = { it === android.os.Looper.getMainLooper().thread },
            processUptimeMs = { android.os.SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis() },
            // The sandbox exists to run a plugin that may crash: turning it off for that would defeat it.
            guardAgainstPluginCrashes = !sandbox,
        )
        undo.add(crashReporting::close)
        if (sandbox) {
            // A crash in the sandbox goes back to the real IDE, where its developer is looking.
            val plugin = manager.env.installedPlugins.firstOrNull()?.manifest
            dev.ide.android.plugins.SandboxProcess.reportCrashesToHost(appContext, plugin?.name, plugin?.id)
            // And so does everything its plugin logs, into the real IDE's Logs viewer.
            plugin?.id?.let { dev.ide.android.plugins.SandboxProcess.relayPluginLogs(appContext, it) }
            // "Run plugin in sandbox" again while this one is open swaps the new build in here, live.
            dev.ide.android.plugins.SandboxProcess.listenForReloads(appContext) { apk ->
                dev.ide.android.plugins.SandboxProcess.reloadPlugin(appContext, manager.env, apk)
            }
        } else {
            // An installed plugin that crashed the last launch is off now; say so, and settle safe mode. See
            // PluginCrashGuard.
            backend.startPluginCrashSafety()
            backend.startPluginUpdateCheck()
            // A plugin that crashes the `:build` process is turned off the same way.
            val onBuildCrash = { blamed: dev.ide.core.plugins.PluginCrashGuard.Blamed ->
                backend.suspendPluginAfterProcessCrash(blamed, "the build process")
                Unit
            }
            dev.ide.android.daemon.RemoteBuildRunner.pluginCrashHandler = onBuildCrash
            undo.add {
                if (dev.ide.android.daemon.RemoteBuildRunner.pluginCrashHandler === onBuildCrash) {
                    dev.ide.android.daemon.RemoteBuildRunner.pluginCrashHandler = null
                }
            }
            // "Run plugin in sandbox": a second copy of the IDE for a plugin build, whose crashes land here.
            manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.PLUGIN_SANDBOX) {
                dev.ide.android.plugins.AndroidPluginSandbox(appContext) { report ->
                    val froze = report.startsWith(dev.ide.android.plugins.SandboxProcess.STALL_REPORT_PREFIX)
                    backend.showError(
                        if (froze) "Plugin froze the sandbox" else "Plugin crashed the sandbox",
                        report.lineSequence().firstOrNull().orEmpty(),
                        report,
                    )
                }
            }
        }
        // Main-thread stalls the user waited out (Play counts them as ANRs; exit records never see them), and
        // the installed plugin whose code caused one.
        (appContext.applicationContext as? android.app.Application)?.let { app ->
            val pluginName = manager.env.installedPlugins.firstOrNull()?.manifest?.name
            val pluginId = manager.env.installedPlugins.firstOrNull()?.manifest?.id
            val watchdog = MainThreadWatchdog(
                app,
                report = { frames, durationMs, uptimeMs, fg -> backend.reportMainStall(frames, durationMs, uptimeMs, fg) },
                // The sandbox ends itself at 3.5 s of blocked main thread, before the system's 5 s input timeout
                // would record an ANR against the app in Play, and tells the real IDE where it was stuck.
                stopAfterMs = if (sandbox) SANDBOX_STALL_STOP_MS else null,
                onStop = { frames, stalledMs ->
                    dev.ide.android.plugins.SandboxProcess.stopForStall(
                        appContext, pluginName, frames, stalledMs, blamed = backend.blamePlugin(frames) != null,
                        pluginId = pluginId,
                    )
                },
            )
            undo.add(watchdog::stop)
            watchdog.start()
        }
        undo.add(AndroidMemory.registerTrimHandler(appContext, backend)::close)
        // An installed plugin app's install, update and uninstall are taken up while the IDE runs, and the
        // restart is what is left for a change that cannot be. Both are wired here, and only in the UI process
        // (the `:build` and `:preview` processes stand up their own managers and have no screen to report it on).
        // Not in the sandbox: a restart there would take the real IDE down too (it kills every process of the
        // app), and the sandbox loads a plugin build, not installed plugin apps.
        if (!sandbox) {
            manager.applicationContainer.registerServiceIfAbsent(APP_RESTARTER) { AppRestart(appContext) }
            val packages = PluginPackageWatcher(appContext, ApkPluginSource(appContext), manager, onPluginsChanged = backend::onInstalledPluginsChanged) { id ->
                // A plugin turned off for crashing that its developer just reinstalled is a new build: let the
                // restart the Plugins screen now offers load it again, even at the same manifest version.
                if (id in manager.pluginCrashGuard.crashSuspended()) manager.setDisabledPlugins(manager.disabledPlugins() - id)
            }
            undo.add(packages::unregister)
            packages.register()
        }
        // Notifications that arrived by push while no engine existed (see CodeAssistMessagingService).
        runCatching { backend.adoptHostNotifications(PendingPushes.drain(appContext)) }
        // Register this device for push. Off the main thread and best-effort: a launch that cannot reach
        // the backend is simply not push-reachable until the next one, and nothing the user is doing should
        // wait on it or fail because of it.
        if (!sandbox) registerForPush(appContext, manager, storeAccounts)
        // Show the backend which build this is. Same terms as push: off the main thread, best-effort, silent.
        if (!sandbox) startBuildAttestation(appContext, manager, storeAccounts)
        // cold_start: time the whole on-device bootstrap (asset copy + project load + engine init). Emitted
        // once per launch for users who consented; no-op otherwise. Also serves as the per-launch anchor.
        if (backend.diagnostics.analyticsConsent() == true) {
            backend.diagnostics.track(
                dev.ide.analytics.Events.COLD_START,
                mapOf("duration_ms" to ((System.nanoTime() - startNs) / 1_000_000).toString())
            )
        }
        // Plugins: their load times, the daily inventory, and from now on their own numbers and language servers.
        if (!sandbox) runCatching { backend.reportPluginTelemetry() }

        // The agent outlives the screen (a long turn, the Claude link): keep the process alive and say so.
        if (!sandbox) {
            val agentWatch = AgentForeground.attach(
                appContext, backend.agent,
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main),
            )
            undo.add(agentWatch::close)
        }

        // What the first screen reads as it is built, read here first, off the main thread: the settings (whose
        // classes loading during a busy startup once held main for seconds) and whether an old version left data.
        runCatching { backend.settings.settings() }
        runCatching { backend.projects.hasLegacyData() }
        // The first dialog asks the window-layout library about folds; load it here instead.
        dev.ide.ui.platform.warmWindowFold(appContext)
        if (!sandbox) warmWebViewCheck()
        // Whether ART has compiled the APK yet, which decides if builds and previews may start their own process.
        dev.ide.android.daemon.ArtCompiledCode.warm(appContext)

        return Session(backend, undo::run)
    }

    /**
     * Build the on-device [ProjectManager] — asset provisioning (android.jar / desugar stubs / kotlinc
     * home / debug keystore) plus the ART tool ports (dex runner, APK installer, custom-view runtime,
     * Kotlin-plugin loader) wired through [ProjectManager.onDevice]. Extracted from [bootstrap] so the
     * separate `:build` process (BuildDaemonService, docs/build-process-isolation.md) can stand up the SAME
     * headless engine to run builds, without the UI backend / analytics / crash reporting. Idempotent — the
     * asset copies and the `kotlinc.art.home` system property are per-process, so calling it in the daemon
     * provisions that process correctly even though the main process already did so for its own.
     */
    fun createProjectManager(context: Context): ProjectManager {
        // Classify the device first, in every process that stands up a manager, so caches sized at
        // construction already see the tier.
        AndroidMemory.detect(context)
        // A build that lands in the IDE's own process shares its heap with the indexes, the editor and the UI,
        // so in-process dexing there must plan against what is free rather than the whole heap.
        DexConcurrency.heapSharedWithHost = ProcessIdentity.isMainProcess()
        val home = appHomeDir(context).apply { mkdirs() }
        val androidJar = copyAsset(context, "android.jar", File(home, "android.jar"))
        // The Java 9+ desugar stubs (`java.lang.invoke.StringConcatFactory`/`LambdaMetafactory`): `android.jar`
        // omits them, but the compiler emits an `invokedynamic` against `StringConcatFactory` for every string
        // concatenation at source >= 9 (D8 desugars it at build time). Without this on the boot classpath the
        // editor reports a spurious "StringConcatFactory cannot be resolved" on any Java 9+ buffer. Desktop
        // pulls it from build-tools (IdeServices.detectAndroidSdk); on ART it ships as an asset.
        val coreLambdaStubs =
            copyAsset(context, "core-lambda-stubs.jar", File(home, "core-lambda-stubs.jar"))
        // Index segments for android.jar, these stubs and kotlin-stdlib, generated at build time from the same
        // bytes (see :ide-android generatePrebuiltIndexAsset). Unpacked into the shared index cache just before a
        // project's first index pass, once per app version, so the phone never indexes android.jar itself.
        val updateStamp = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L).toString()
        dev.ide.core.PrebuiltIndexSegments.source = dev.ide.core.PrebuiltIndexSegments.Source(updateStamp) {
            context.assets.open(dev.ide.core.PrebuiltIndexSegments.ASSET)
        }
        // The on-device Kotlin compiler (K2JVMCompiler) is dexed, but IntelliJ-core boots its extension
        // registry by reading XML descriptors (META-INF/extensions/*.xml) from a real filesystem path, which
        // a dex APK doesn't expose. Extract the bundled kotlinc-resources.zip (the compiler jar minus its
        // .class entries) to a home dir and publish it via `kotlinc.art.home` — the value the ASM-patched
        // PathUtil reads (see build-logic dev.ide.build.kotlinc.PathUtilSelfLocatePass). Without this, the
        // first Kotlin compile throws "Unable to find extension point configuration .../compiler-cli-root.xml".
        provisionKotlincHome(context, File(home, "kotlinc-home"))
        // The debug keystore is a shared, non-secret credential; ART has no `keytool`, so a prebuilt
        // PKCS12 keystore ships as an asset and is copied out for apksig (in-process) to sign with.
        val debugKeystore = copyAsset(context, "debug.keystore", File(home, "debug.keystore"))
        // The aapt2/zipalign prebuilts are packaged as lib*.so and extracted here at install time — the only
        // directory ART permits executing binaries from.
        val nativeLibDir = Paths.get(context.applicationInfo.nativeLibraryDir)

        // The plugin sandbox keeps its own home beside the real one (its projects, prefs and caches), sharing only
        // the read-only toolchain copied above, and loads nothing but the plugin build it was started for.
        val sandbox = dev.ide.android.plugins.SandboxProcess.isSandbox(context)
        val sandboxPlugin = if (sandbox) dev.ide.android.plugins.SandboxProcess.currentApk(context)
            ?.let { dev.ide.android.plugins.DevApkPluginSource(context, it) } else null
        val managerHome = if (sandbox) dev.ide.android.plugins.SandboxProcess.homeDir(home).apply { mkdirs() } else home
        if (sandbox) prepareSandboxHome(managerHome, sandboxPlugin?.manifest()?.id)
        val projectsRoot = File(managerHome, "projects").toPath()
        // android.jar MUST stay first: ProjectManager.onDevice treats bootClasspath.first() as the SDK
        // android.jar. The desugar stubs ride alongside it as the platform.
        val bootClasspath = listOf(androidJar.absolutePath, coreLambdaStubs.absolutePath)
        // Runs a console app by INTERPRETING its compiled bytecode on the VM — no dexing, no dynamic class
        // loading of the user's/libraries' code. The peer factory dexes the small generated peer classes the
        // VM needs when an interpreted object is handed to real platform code (a Comparator, a Runnable).
        // A WINDOWED program (a Swing app) cannot run this way: ART has no java.awt and no javax.swing, so the
        // bridge would ask it for a class no device has, and a console has no surface to draw on anyway. Those
        // go to the owned toolkit in :preview instead, and their frames come back to the Run screen.
        val programInterpreter = SwingAwareProgramInterpreter(
            context,
            VmProgramInterpreter(peerFactory = DexPeerFactory()),
        )
        // The debug-only in-app log bridge: extract the bundled runtime jar (woven into debug builds); the
        // bridge inside the built app binds the IDE's exported AppLogSinkService over Binder and pushes its
        // logs to the IDE's Logcat tab. Best-effort — a missing/failed asset must NEVER stop the IDE from
        // starting; null just disables app-log forwarding (the Logcat tab stays empty).
        val appLogRuntimeJar = runCatching {
            copyAsset(context, "applog-runtime.jar", File(home, "applog-runtime.jar"))
        }.getOrNull()
        // The bundled jars above (and the bundled kotlin-stdlib), already dexed at app build time, so a user's first
        // build installs their dex instead of running D8 on them (see BundledDex). Best-effort like the jar.
        val predexedJars = listOf("kotlin-stdlib", "applog-runtime").mapNotNull { name ->
            runCatching { name to copyAsset(context, "predexed/$name.dex.zip", File(home, "predexed/$name.dex.zip")).toPath() }.getOrNull()
        }.toMap()
        // The sink is held created while a project watches for logs: the bridge binds without auto-create, so it
        // attaches to a running IDE and never cold-starts one. Not from the plugin sandbox: the sink lives in the
        // real IDE's process, and binding it from here would start that process.
        val appLogChannel = if (dev.ide.android.plugins.SandboxProcess.isSandbox(context)) AppLogChannelImpl()
        else AppLogChannelImpl(keepSinkAlive = dev.ide.android.applog.AppLogSinkKeepAlive(context)::set)
        // Loads the BUNDLED KSP processors on ART: D8-dex their jars (shipped in the app) + DexClassLoader. Kotlin
        // compiler plugins never come through here: only the bundled ones run, dexed into the app.
        val kotlinPluginLoader = ArtKotlinPluginLoader(
            androidJar.toPath(),
            File(context.cacheDir, "kotlinc-plugins").toPath(),
            // Cap min-api at 36 to avoid warnings on newer devices with D8 versions that only support
            // API levels through 36. The dexed plugin and processor code still runs on newer devices.
            minOf(Build.VERSION.SDK_INT, 36),
        )
        // Runs the release/minify R8 pass in a forked dalvikvm with a heap above the app cap (the bundled
        // r8.dex asset is its classpath). Self-falls-back to in-process R8 if forking isn't usable here.
        // The heap comes from the "R8 maximum heap" setting, read lazily from the manager's prefs at build
        // time (a holder breaks the cycle: the shrinker is built before the manager it reads from).
        val managerRef = AtomicReference<ProjectManager?>()
        val settingsPrefix = "settings.${BuiltInSettingsPages.BUILD_RUNTIME}."
        val r8HeapKey = settingsPrefix + BuiltInSettingsPages.R8_MAX_HEAP
        val r8ModeKey = settingsPrefix + BuiltInSettingsPages.R8_MODE
        val r8ModeProvider = { managerRef.get()?.preference(r8ModeKey)?.trim() }
        // Installs + launches a built APK (the android Run): the system package installer, or the app the user
        // picked under "Install with" (see ExternalApkInstaller).
        val installWithKey = settingsPrefix + BuiltInSettingsPages.INSTALL_WITH
        val apkInstaller = ApkInstallerImpl(context, installWith = { managerRef.get()?.preference(installWithKey) })
        // The user's heap setting, else the measured device ceiling (so the default matches the slider), else
        // null → the built-in default. Shared by the forked R8 shrinker and the forked D8 merge dexer.
        val r8HeapProvider = {
            val mgr = managerRef.get()
            mgr?.preference(r8HeapKey)?.trim()?.toIntOrNull()
                ?: mgr?.preference(BuiltInSettingsPages.R8_CEILING_PREF)
                    ?.trim()?.toIntOrNull()?.takeIf { it > 0 }
        }
        val r8Shrinker =
            ForkedR8Shrinker(context.applicationContext, r8ModeProvider, r8HeapProvider)
        // The debug-dex memory knobs (Build Runtime page), read lazily like the R8 ones.
        val dexOffHeapKey =
            settingsPrefix + BuiltInSettingsPages.DEX_OFFHEAP_MB
        val dexOffHeapProvider =
            { managerRef.get()?.preference(dexOffHeapKey)?.trim()?.toIntOrNull() }
        val dexMergeBatchKey =
            settingsPrefix + BuiltInSettingsPages.DEX_MERGE_BATCH
        val dexMergeChunkProvider = {
            managerRef.get()?.preference(dexMergeBatchKey)?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                ?: BuiltInSettingsPages.DEX_MERGE_BATCH_DEFAULT
        }
        // "Max concurrent dex forks" (0/absent = auto, sized from device RAM): how many forked merge/archive VMs
        // run at once, batching the per-library merges instead of forking one VM at a time.
        val dexForkConcurrencyKey =
            settingsPrefix + BuiltInSettingsPages.DEX_FORK_CONCURRENCY
        val dexForkConcurrencyProvider =
            { managerRef.get()?.preference(dexForkConcurrencyKey)?.trim()?.toIntOrNull() }
        // "Forward app logs" (Build Runtime page), default on — read lazily like the R8/dex knobs.
        val injectAppLogKey = settingsPrefix + BuiltInSettingsPages.INJECT_APP_LOG
        val appLogEnabledProvider = { managerRef.get()?.preference(injectAppLogKey)?.trim() != "false" }
        // Prebuilt (already-dexed) library downloads for debug builds: the "Download prebuilt libraries" setting
        // (Automatically / Wi-Fi only / Off), read per build. A hidden `dexPackUrl` pref points them at a staging
        // repository instead (how a repository is tried on a device before publishing; "off" also disables).
        val prebuiltKey = settingsPrefix + BuiltInSettingsPages.PREBUILT_LIBRARIES
        val dexPackUrlKey = settingsPrefix + "dexPackUrl"
        val connectivity = context.applicationContext.getSystemService(android.net.ConnectivityManager::class.java)
        val dexPackUrlProvider: () -> String? = provider@{
            val manager = managerRef.get()
            when (manager?.preference(prebuiltKey)?.trim()) {
                BuiltInSettingsPages.PREBUILT_OFF -> return@provider null
                BuiltInSettingsPages.PREBUILT_WIFI ->
                    if (runCatching { connectivity?.isActiveNetworkMetered }.getOrNull() != false) return@provider null
            }
            when (val v = manager?.preference(dexPackUrlKey)?.trim()) {
                null, "" -> dev.ide.android.support.pack.LibraryPack.DEFAULT_BASE_URL
                "off" -> null
                else -> v
            }
        }
        // Kotlin compilation runs in a PERSISTENT forked VM (`dev.ide.android.fork`): a compile then gets a
        // heap above the app cap and its working set stays off the editor's heap. Unlike the R8/D8 forks the VM
        // is not per invocation — kotlinc's cost is dominated by warm state (the compiler's class-loading and
        // IntelliJ-core application environment, plus the read jars KotlinEnvironmentKeepAlive holds), so the
        // worker is started once and reused. The in-process compiler it wraps is the fallback for every failure
        // path, and it carries the same ART plugin loader so a runtime compiler plugin still loads either way.
        val separateProcessKey = settingsPrefix + BuiltInSettingsPages.SEPARATE_PROCESS
        val kotlincModeKey = settingsPrefix + BuiltInSettingsPages.KOTLINC_MODE
        val kotlincHeapKey = settingsPrefix + BuiltInSettingsPages.KOTLINC_MAX_HEAP
        val kotlincWorkersKey = settingsPrefix + BuiltInSettingsPages.KOTLINC_WORKERS
        val kotlinCompiler = ForkedKotlinCompiler(
            context.applicationContext,
            modeProvider = { managerRef.get()?.preference(kotlincModeKey)?.trim() },
            maxHeapMbProvider = { managerRef.get()?.preference(kotlincHeapKey)?.trim()?.toIntOrNull() },
            workerCountProvider = { managerRef.get()?.preference(kotlincWorkersKey)?.trim()?.toIntOrNull() },
            fallback = KotlinJvmCompiler(),
        )
        // The dex MERGE (debug-path memory peak) forks too, under the same R8 execution / heap settings; the
        // archive step forks above the "Off-heap dexing threshold". The merge batches + parallelizes across
        // forked VMs bounded by the process-wide fork gate (see ForkedD8Dexer / R8ForkSupport).
        val r8MergeDexer = ForkedD8Dexer(
            context.applicationContext,
            r8ModeProvider,
            r8HeapProvider,
            dexOffHeapProvider,
            dexForkConcurrencyProvider
        )
        // Renders the layout with the REAL framework + library views (layoutlib-on-device): reuses the build's
        // aapt2-linked resources + R.jar, dexes the library classpath, inflates real views, draws to a bitmap.
        // Runs in the separate `:preview` process (RemoteRealViewRuntime) when the "Build in a separate process"
        // setting is on (default) — isolating arbitrary library/user View code, with in-process fallback —
        // governed by the same toggle as the build daemon (read lazily via the manager).
        val realViewRuntime = dev.ide.preview.realview.RemoteRealViewRuntime(
            context.applicationContext,
            androidJar.toPath(),
            File(context.cacheDir, "realview"),
            Build.VERSION.SDK_INT,
            // ...and only once ART has compiled the APK: until then starting `:preview` verifies all of its dex on
            // that process's main thread, an ANR on slow phones (Play: "Executing service ... PreviewRenderService").
            separateProcessEnabled = {
                managerRef.get()?.preference(separateProcessKey)?.trim() != "false" &&
                    dev.ide.android.daemon.ArtCompiledCode.compiled(context.applicationContext)
            },
        )
        // Project data left by previous app versions (same `com.tyron.code` package, so the same external
        // files dir survives a Play update). Swept into backups, and recovered into the picker by
        // `importLegacyProjects` when in a loadable format. Two known locations:
        //  - `<external-files>/Projects` — the v0.2.9 (legacy, Gradle) projects dir (`getExternalFilesDir("Projects")`).
        //  - `filesDir/codeassist` — an early internal-storage home of THIS app, before the move to external.
        // The v0.2.9 projects aren't openable here (no Gradle sync yet) but their sources are recoverable via
        // the backup and the file manager (this dir is a sibling of our home, both under [externalHome]).
        val legacyProjectsDir = File(externalHome(context), "Projects").toPath()
        val legacyInternalHome = File(context.filesDir, "codeassist").toPath()
        // When external storage is unusable, [externalHome] falls back to internal `filesDir`, so the ACTIVE
        // home (`home`, above) IS `filesDir/codeassist` = legacyInternalHome. Never list the active home as a
        // legacy source — it would import a directory into itself. (In the normal external case they differ.)
        val activeHome = home.toPath()
        val legacyDataDirs = if (sandbox) emptyList() else listOf(legacyProjectsDir, legacyInternalHome)
            .filter { java.nio.file.Files.exists(it) && it != activeHome }
        return ProjectManager.onDevice(
            projectsRoot, bootClasspath, nativeLibDir, debugKeystore.toPath(),
            // The sandbox's own: notifications, the store's installed list and feed cache live here, and none of
            // the real IDE's may be read or changed from inside the sandbox.
            storageRoot = if (sandbox) managerHome.toPath() else externalHome(context).toPath(),
            legacyDataDirs = legacyDataDirs,
            programInterpreter = programInterpreter,
            deviceApiLevel = Build.VERSION.SDK_INT,
            apkInstaller = apkInstaller,
            appLogRuntimeJar = appLogRuntimeJar?.toPath(),
            appLogChannel = appLogChannel,
            appLogEnabledProvider = appLogEnabledProvider,
            dexPackUrlProvider = dexPackUrlProvider,
            predexedJars = predexedJars,
            realViewRuntime = realViewRuntime,
            kotlinPluginLoader = kotlinPluginLoader,
            kotlinCompiler = kotlinCompiler,
            r8Shrinker = r8Shrinker,
            r8MergeDexer = r8MergeDexer,
            mergeChunkProvider = dexMergeChunkProvider,
            // Plugins the user installed as separate apps. Discovery reads each plugin app's packaged
            // manifest through the package manager; only a plugin the user leaves enabled is loaded, off the
            // read-only APK the system already installed and optimised.
            pluginSources = if (sandbox) listOfNotNull(sandboxPlugin) else listOf(ApkPluginSource(context)),
            hostVersion = BuildConfig.VERSION_NAME,
            // Plugins' private data (symlinks, nothing another app may read) goes in internal storage; the sandbox
            // keeps its own, as it keeps its own home.
            pluginPrivateDataRoot = File(context.filesDir, if (sandbox) "plugin-sandbox-home/plugin-private" else "plugin-private").toPath(),
            // The Dart plugin kept its SDK and pub cache in `files/dart-plugin` before plugins had a private data
            // directory. Claimed for it here, so a copy left by an uninstalled older Dart plugin is offered too.
            legacyPluginDirs = if (sandbox) emptyMap() else mapOf(
                "dev.codeassist.dart" to listOf(File(context.filesDir, "dart-plugin").toPath()),
            ),
            // Debug builds sign with this install's own key (private storage), so apps can be registered with
            // Android's developer verification; an app installed with the old shared key keeps it for updates.
            userDebugKeystore = File(context.filesDir, "signing/debug.keystore").toPath(),
            installedSignerSha256 = { pkg -> InstalledSigner.sha256(context, pkg) },
        ).also {
            managerRef.set(it)
            it.applyMemoryMode()
            // Debug runs: the program dexed and run in a forked dalvikvm under ART's JDWP agent (Android 10 and
            // later, where ART ships one). Absent, the Run picker offers no Debug rows.
            dev.ide.android.debug.ArtDebugLauncher.forDevice(
                androidJar.toPath(),
                cacheDir = File(context.cacheDir, "debug-dex").toPath(),
                workDir = File(context.cacheDir, "debug-run").toPath(),
            )?.let { launcher -> it.applicationContainer.registerServiceIfAbsent(dev.ide.core.DEBUG_LAUNCHER) { launcher } }
        }
    }

    /**
     * Build the analytics service from the baked-in Supabase config. Returns the no-op service when no
     * endpoint is configured (a fork building without a key) so the rest of the app is unaffected. The
     * install id is a random UUID persisted once in prefs (not tied to any account); the session id is fresh
     * per launch. The service starts gated on the stored consent and collects nothing until it's granted.
     */
    /** The newest process-exit record already reported, so the OS's multi-launch exit history is not re-sent. */
    private const val PREF_NATIVE_CRASH_REPORTED = "crash.native.reported.at"

    /** How far back a process-exit record may be and still be reported. The event carries the version running
     *  now, so an older record would be attributed to the wrong release. */
    private const val NATIVE_CRASH_MAX_AGE_MS = 24 * 60 * 60 * 1000L

    /** How many exit records to open a tombstone for, and how many of those to report. The scan runs past the
     *  reported cap because forked build-tool VMs are dropped from the middle of it. */
    private const val NATIVE_CRASH_SCAN = 8
    private const val NATIVE_CRASH_MAX_REPORTED = 5

    /**
     * If a PREVIOUS process died of a native crash (the ART SIGSEGV; see [dev.ide.platform.RuntimeInfo]; seen on
     * 32-bit AND 64-bit devices), report it: to the Logs viewer, and for opt-in users as a CRASH analytics event.
     * Needs the OS exit reason (`ActivityManager.getHistoricalProcessExitReasons`, API 30+; the crashing
     * Android-12 devices have it); below API 30 it can't confirm a crash, so it stays silent. Never throws into
     * bootstrap.
     *
     * Two sources are combined, because neither alone localises the fault:
     *  - the engine breadcrumb [prev], which names the editor op the engine most recently STARTED. It records
     *    only op starts, so an op that finished long before the crash still reads as the last one; `since_op_ms`
     *    ships the gap between that op and the death so a stale crumb is recognisable rather than believed.
     *  - the OS tombstone ([dev.ide.platform.NativeTombstone]), which names the thread that actually faulted,
     *    the signal and its code, the fault address and the native backtrace. This is what distinguishes a fault
     *    inside the editor engine from one on a render/GC/JIT thread that the breadcrumb cannot see.
     *
     * Every property is a signal, a symbol, an address or a thread name; paths are reduced to basenames by the
     * parser, so no file name or source content is reported.
     *
     * Each exit record is reported once ([PREF_NATIVE_CRASH_REPORTED]), since the OS keeps it for many launches,
     * and records older than [NATIVE_CRASH_MAX_AGE_MS] are dropped so an update does not import old history
     * under the new version's name.
     *
     * A death of a VM this app FORKED to run a build tool is not reported at all
     * ([dev.ide.platform.ForkedToolVm.isToolVmCrash]). Those forks are how the app measures the heap a device
     * grants, and a rung the device refuses aborts by design; the OS files that abort under this package, so
     * without the filter the app's own capability probe reads back as a crash on a healthy device — 12 of the
     * 13 crashes reported for 3.9.6 were that probe.
     *
     * Neither is a SIGKILL ([dev.ide.platform.ProcessDeath.isSystemKill]): the low-memory killer, the user
     * swiping the task away, and this app ending its own `:build` / `:preview` child all land in this history
     * as `REASON_SIGNALED`, and all three are the system working, not a fault. They were 74% of the crash rows
     * reported for 3.14.0 (479 of 649, across 63 of the 89 crashing installs), which is what made the headline
     * crash-free rate read ~8 points below the truth.
     *
     * A process the system killed for not responding (`REASON_ANR`) is reported too, as `app_anr` rather than
     * a crash ([reportAnrExit]); its trace is a thread dump ([dev.ide.platform.AnrTrace]). Play counts ANRs
     * separately and they were the one vital over its threshold. Only an ANR that ENDED the process leaves a
     * record: one the user waited out does not, so this sees a subset.
     *
     * Records from before the current APK was installed are skipped for both kinds: they belong to the
     * previous version, and the event would carry this one's.
     */
    private fun reportPreviousNativeCrash(
        context: Context,
        manager: ProjectManager,
        analytics: dev.ide.analytics.AnalyticsService,
        prev: dev.ide.platform.EngineBreadcrumb.Crumb?,
        prevTrail: TrailFile.Saved? = null,
    ) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return
            // Read a window of records rather than just the newest: the `:build` and `:preview` processes exit
            // routinely, and with a window of one their exits hide a native death of the IDE process.
            val reported = manager.preference(PREF_NATIVE_CRASH_REPORTED)?.toLongOrNull() ?: 0L
            val now = System.currentTimeMillis()
            // A death from before this APK was installed belongs to the previous version, and the event would
            // carry this one's.
            val installedAt = runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            }.getOrDefault(0L)
            val candidates = am.getHistoricalProcessExitReasons(context.packageName, 0, 20)
                .filter {
                    it.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        it.reason == android.app.ApplicationExitInfo.REASON_SIGNALED ||
                        it.reason == android.app.ApplicationExitInfo.REASON_ANR
                }
                .filter {
                    it.timestamp > reported && it.timestamp > installedAt && now - it.timestamp < NATIVE_CRASH_MAX_AGE_MS
                }
                .sortedByDescending { it.timestamp }
                .take(NATIVE_CRASH_SCAN)
            if (candidates.isEmpty()) return
            // Mark the whole window seen, including the forked-VM deaths dropped below: they are answered, not
            // deferred, and re-reading them on every launch would only re-drop them.
            manager.setPreference(PREF_NATIVE_CRASH_REPORTED, candidates.first().timestamp.toString())

            // Newest first, so the ones that survive the filter are the most recent; parse each tombstone once
            // and hand it to the reporter rather than re-reading the trace.
            val reportable = ArrayList<Pair<android.app.ApplicationExitInfo, dev.ide.platform.NativeTombstone?>>()
            val anrs = ArrayList<Pair<android.app.ApplicationExitInfo, dev.ide.platform.AnrTrace?>>()
            for (exit in candidates) {
                if (reportable.size + anrs.size >= NATIVE_CRASH_MAX_REPORTED) break
                if (exit.reason == android.app.ApplicationExitInfo.REASON_ANR) {
                    // The trace is a thread dump, not a tombstone.
                    anrs += exit to runCatching {
                        exit.traceInputStream?.use { dev.ide.platform.AnrTrace.parse(it) }
                    }.getOrNull()
                    continue
                }
                val tomb = runCatching {
                    exit.traceInputStream?.use { dev.ide.platform.NativeTombstone.parse(it) }
                }.getOrNull()
                if (dev.ide.platform.ProcessDeath.isSystemKill(exit.reason, exit.status, tomb != null)) {
                    Log.logger("ide.crash").info(
                        "Ignoring a SIGKILL of '${exit.processName}' (${exit.description}). Not a crash — the " +
                            "low-memory killer, the user swiping the task away, or this app ending its own " +
                            "build/preview child. No tombstone, so there is nothing to report either."
                    )
                    continue
                }
                if (dev.ide.platform.ForkedToolVm.isToolVmCrash(tomb)) {
                    Log.logger("ide.crash").info(
                        "Ignoring a native death of a forked build-tool VM ('${tomb?.faultingThread}'): " +
                            "${tomb?.abortMessage ?: tomb?.topFrames(2)}. Not an IDE crash — the fork ladder " +
                            "steps down and the build runs in-process."
                    )
                    continue
                }
                reportable += exit to tomb
            }
            reportable.asReversed().forEach { (exit, tomb) -> reportNativeExit(exit, tomb, analytics, prev) }
            anrs.asReversed().forEach { (exit, trace) -> reportAnrExit(exit, trace, analytics, prev, prevTrail) }
        }
    }

    /**
     * The remote store catalog source, from the baked-in Supabase config.
     *
     * Same project and key as analytics (`BuildConfig.SUPABASE_URL` / `SUPABASE_KEY`) — one Supabase
     * project serves both, so a rotated key reaches both at once. Row-level security is what confines an
     * anonymous caller to approved rows; see supabase/README.md.
     *
     * An empty URL or key returns the unconfigured source, so a fork can build with no endpoint and the
     * store simply shows the bundled catalog.
     */
    /**
     * The store's account service.
     *
     * Both providers are listed because both are configured on the project and this build can complete
     * either. Which are actually OFFERED is the backend's call, read from `store_auth_providers` and
     * intersected with this list — Google ships switched off there while its consent screen awaits Google's
     * review, and turning it on later needs no app release.
     */
    /**
     * Ask FCM for this install's token and hand it to the store backend.
     *
     * Silent no-op when Firebase was never configured: without google-services.json there is no
     * FirebaseApp, `getInstance()` throws, and a build with no push is a supported configuration rather
     * than an error worth reporting.
     */
    private fun registerForPush(
        appContext: Context,
        manager: ProjectManager,
        accounts: dev.ide.store.StoreAccountService,
    ) {
        val source = runCatching { buildStoreSource() }.getOrNull() ?: return
        if (!source.configured()) return
        if (com.google.firebase.FirebaseApp.getApps(appContext).isEmpty()) return
        val installId = manager.preference("analytics.install.id") ?: return

        runCatching {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    if (token.isNullOrBlank()) return@addOnSuccessListener
                    PendingPushes.storeToken(appContext, token)
                    // Also into the project manager's preferences, where the engine can read it: managing a
                    // topic subscription needs the token, and the engine has no access to this service's
                    // own SharedPreferences. A token the engine already had is bound by the engine itself when
                    // it restores the session (StoreBackend.adoptAccount), so only a new one is bound below.
                    val newToken = runCatching { manager.preference("store.push.token") != token }.getOrDefault(true)
                    runCatching { manager.setPreference("store.push.token", token) }
                    Thread({
                        if (PendingPushes.tokenNeedsRegistering(appContext, token)) {
                            val result = source.registerDevice(
                                installId = installId,
                                token = token,
                                platform = "android",
                                appBuild = BuildConfig.VERSION_CODE,
                            )
                            // Only mark it registered on success, so a failed launch retries on the next one.
                            if (result is dev.ide.store.StoreResult.Ok) {
                                PendingPushes.markTokenRegistered(appContext, token)
                            }
                        }
                        // Registration is anonymous, so the device row carries no account and a review decision
                        // addressed to one reaches nothing until it is bound. A session restored before FCM
                        // answered found no token to bind, so a NEW token is bound here; a known one was bound
                        // (once per token and account) by the engine. A signed-out launch no-ops.
                        if (newToken) runCatching { accounts.bindPushDevice(token) }
                    }, "push-register").apply { isDaemon = true }.start()
                }
        }
    }

    /**
     * Register the Play Integrity attestor and make the launch's attestation.
     *
     * Off unless the build names a cloud project (`BuildConfig.PLAY_INTEGRITY_PROJECT`) and has a backend to
     * tell. A launch with a stored session attests when that session is restored (StoreBackend.adoptAccount
     * calls the attestor with the account), so only a signed-out launch is attested from here.
     */
    private fun startBuildAttestation(
        appContext: Context,
        manager: ProjectManager,
        accounts: dev.ide.store.StoreAccountService,
    ) {
        val project = BuildConfig.PLAY_INTEGRITY_PROJECT.toLongOrNull() ?: return
        if (!accounts.authAvailable()) return
        val attestor = PlayIntegrityAttestor(
            context = appContext,
            accounts = accounts,
            cloudProjectNumber = project,
            signer = signingCertSha256(appContext)?.let(dev.ide.analytics.Signers::short).orEmpty(),
            preference = manager::preference,
            setPreference = manager::setPreference,
        )
        manager.applicationContainer.registerServiceIfAbsent(dev.ide.core.BUILD_ATTESTOR) { attestor }
        if (!accounts.hasStoredSession()) attestor.attest(null)
    }

    private fun buildStoreAccounts(context: Context): dev.ide.store.impl.SupabaseAccountService? {
        val url = BuildConfig.SUPABASE_URL
        val key = BuildConfig.SUPABASE_KEY
        if (url.isBlank() || key.isBlank()) return null
        return dev.ide.store.impl.SupabaseAccountService(
            url = url,
            apiKey = key,
            // The deep link the manifest's intent-filter receives.
            redirectUrl = dev.ide.store.StoreAuth.MOBILE_REDIRECT,
            // Without a store the refresh token lives in memory, so every launch presents a signed-out
            // store and asks the user to sign in with GitHub again. The default is in-memory precisely so
            // that a host has to CHOOSE where a credential goes; this is that choice.
            tokens = AndroidTokenStore(context),
            enabledProviders = listOf(
                dev.ide.store.StoreProvider.GITHUB,
                dev.ide.store.StoreProvider.GOOGLE,
            ),
        )
    }

    private fun buildDailyChallenges(
        accounts: dev.ide.store.impl.SupabaseAccountService?,
    ): dev.ide.store.DailyChallengeService {
        val url = BuildConfig.SUPABASE_URL
        val key = BuildConfig.SUPABASE_KEY
        if (url.isBlank() || key.isBlank() || accounts == null) {
            return dev.ide.store.DailyChallengeService.Unsupported
        }
        return dev.ide.store.impl.SupabaseDailyService(
            url = url,
            apiKey = key,
            // Blank is a supported state: browsing and the leaderboard still work, and Submit reports that
            // judging is not configured rather than failing at the moment someone presses it.
            judgeUrl = BuildConfig.JUDGE_URL,
            accounts = accounts,
        )
    }

    private fun buildStoreReviews(
        accounts: dev.ide.store.impl.SupabaseAccountService?,
    ): dev.ide.store.StoreReviewService {
        val url = BuildConfig.SUPABASE_URL
        val key = BuildConfig.SUPABASE_KEY
        if (url.isBlank() || key.isBlank()) return dev.ide.store.StoreReviewService.Unsupported
        // A null account service is fine: reads work with the publishable key, and a write returns
        // "Sign in to do that", which is what the UI wants to hear.
        return dev.ide.store.impl.SupabaseReviewService(url, key, accounts)
    }

    /** Submitting needs the live session, so it takes the concrete account service, not the port. */
    private fun buildStoreSubmissions(
        accounts: dev.ide.store.impl.SupabaseAccountService?,
    ): dev.ide.store.StoreSubmissionService {
        if (accounts == null) return dev.ide.store.StoreSubmissionService.Unsupported
        return dev.ide.store.impl.SupabaseSubmissionService(
            BuildConfig.SUPABASE_URL,
            BuildConfig.SUPABASE_KEY,
            accounts,
        )
    }

    /**
     * Moderating needs the live session, so this takes the concrete account service like submissions do.
     *
     * There is no separate credential and no build flag: what makes a moderator is a row in `store_admins`
     * that no client can read, every function it calls re-checks it, and an account that is not listed gets
     * a 403 from the database. The app hides the surface for everyone else because a screen of buttons that
     * all fail is worse than no screen, not because hiding it is what protects anything.
     */
    private fun buildStoreModeration(
        accounts: dev.ide.store.impl.SupabaseAccountService?,
    ): dev.ide.store.StoreModerationService {
        if (accounts == null) return dev.ide.store.StoreModerationService.Unsupported
        return dev.ide.store.impl.SupabaseModerationService(
            BuildConfig.SUPABASE_URL,
            BuildConfig.SUPABASE_KEY,
            accounts,
        )
    }

    private fun buildStoreSource(): dev.ide.store.StoreCatalogSource {
        val url = BuildConfig.SUPABASE_URL
        val key = BuildConfig.SUPABASE_KEY
        if (url.isBlank() || key.isBlank()) return dev.ide.store.StoreCatalogSource.Unconfigured
        return dev.ide.store.impl.SupabaseStoreSource(
            url = url,
            apiKey = key,
            // Hides catalog items that need a newer IDE than this install.
            appBuild = BuildConfig.VERSION_CODE,
            mediaBaseUrl = BuildConfig.STORE_MEDIA_URL,
            platform = "android",
        )
    }

    /** Log and track one native exit record, with the breadcrumb attached when it is recent enough to describe
     *  this death rather than an earlier one. */
    private fun reportNativeExit(
        exit: android.app.ApplicationExitInfo,
        tomb: dev.ide.platform.NativeTombstone?,
        analytics: dev.ide.analytics.AnalyticsService,
        prev: dev.ide.platform.EngineBreadcrumb.Crumb?,
    ) {
        val sinceOp = prev?.let { exit.timestamp - it.epochMillis }
        // A crumb from long before the death describes an unrelated session, not this crash.
        val crumb = if (sinceOp != null && sinceOp > -60_000L && sinceOp < 10 * 60_000L) prev else null

        Log.logger("ide.crash").warn(
            "Recovered from a native crash in a previous session of '${exit.processName}'. " +
                "OS exit: ${exit.description} (reason=${exit.reason}, status=${exit.status}). " +
                (tomb?.let {
                    "Fault: ${it.signal}/${it.signalCode} at 0x${java.lang.Long.toHexString(it.faultAddress ?: 0)} " +
                        "on thread '${it.faultingThread}' (${it.arch}). ${it.cause ?: ""} ${it.topFrames(4)}. "
                } ?: "No tombstone available. ") +
                (crumb?.let {
                    "Engine op last started: '${it.op}' ${sinceOp}ms before the death " +
                        "(index building: ${it.indexBuilding})."
                } ?: "No recent engine breadcrumb.")
        )
        analytics.track(
            AnalyticsEvent(
                Events.APP_CRASH,
                EventCategory.CRASH,
                buildMap {
                    put("kind", "native")
                    put("exit_reason", exit.reason.toString())
                    put("exit_status", exit.status.toString())
                    // The process that died: the IDE, or one of the `:build` / `:preview` children.
                    put("process", exit.processName.substringAfter(':', missingDelimiterValue = "main"))
                    put("importance", exit.importance.toString())
                    put("pss_kb", exit.pss.toString())
                    put("rss_kb", exit.rss.toString())
                    crumb?.let {
                        put("engine_lane", it.op)
                        put("thread", it.thread)
                        put("index_building", it.indexBuilding.toString())
                        put("since_op_ms", sinceOp.toString())
                    }
                    tomb?.let {
                        it.arch?.let { v -> put("arch", v) }
                        it.signal?.let { v -> put("signal", v) }
                        it.signalCode?.let { v -> put("signal_code", v) }
                        it.faultAddress?.let { v -> put("fault_addr", "0x" + java.lang.Long.toHexString(v)) }
                        // The thread that actually faulted, as opposed to the one that wrote the breadcrumb.
                        it.faultingThread?.let { v -> put("fault_thread", v) }
                        it.cause?.let { v -> put("cause", v) }
                        it.abortMessage?.let { v -> put("abort_msg", v) }
                        it.uptimeSeconds?.let { v -> put("uptime_s", v.toString()) }
                        it.topFrames(5).take(500).ifEmpty { null }?.let { v -> put("native_frames", v) }
                    }
                },
            )
        )
    }

    /**
     * Log and track one process killed for not responding, as `app_anr`, with the scrubbed thread dump: what
     * the main thread was doing, and which thread held the lock it was waiting for.
     */
    private fun reportAnrExit(
        exit: android.app.ApplicationExitInfo,
        trace: dev.ide.platform.AnrTrace?,
        analytics: dev.ide.analytics.AnalyticsService,
        prev: dev.ide.platform.EngineBreadcrumb.Crumb?,
        prevTrail: TrailFile.Saved?,
    ) {
        val sinceOp = prev?.let { exit.timestamp - it.epochMillis }
        val crumb = if (sinceOp != null && sinceOp > -60_000L && sinceOp < 10 * 60_000L) prev else null
        val main = trace?.main
        val holder = trace?.lockHolder
        val kind = dev.ide.platform.AnrTrace.kindOf(exit.description)
        val background = dev.ide.platform.AnrTrace.isBackground(exit.description)

        Log.logger("ide.crash").warn(
            "A previous session of '${exit.processName}' was stopped for not responding ($kind" +
                (if (background) ", in the background" else "") + "). " +
                (main?.let { "Main thread ${it.state}: ${it.frames.take(4).joinToString(" < ")}. " }
                    ?: "No thread dump available. ") +
                (holder?.let { "Waiting on a lock held by '${it.name}' (${it.state}): ${it.frames.take(3).joinToString(" < ")}." }
                    ?: "")
        )
        analytics.track(
            AnalyticsEvent(
                Events.APP_ANR,
                EventCategory.CRASH,
                buildMap {
                    put("anr_kind", kind)
                    put("background", background.toString())
                    put("process", exit.processName.substringAfter(':', missingDelimiterValue = "main"))
                    put("importance", exit.importance.toString())
                    put("pss_kb", exit.pss.toString())
                    put("rss_kb", exit.rss.toString())
                    put("has_trace", (trace != null).toString())
                    trace?.let { put("threads", it.threadCount.toString()) }
                    main?.let {
                        put("main_state", it.state)
                        put("main_frames", it.frames.joinToString("\n").take(ANR_FRAMES_CHARS))
                        it.nativeFrames.ifEmpty { null }?.let { v -> put("main_native", v.joinToString(" < ").take(500)) }
                        it.firstOwnFrame?.let { v -> put("main_own_frame", v) }
                    }
                    holder?.let {
                        put("lock_holder", it.name)
                        put("lock_holder_state", it.state)
                        put("lock_holder_frames", it.frames.joinToString("\n").take(ANR_FRAMES_CHARS))
                        it.firstOwnFrame?.let { v -> put("lock_holder_own_frame", v) }
                    }
                    // Which screen was showing: the trail the dead process kept on disk, matched by its pid.
                    prevTrail?.takeIf { it.pid == exit.pid }?.let { put("trail", it.trail) }
                    // What the render thread was doing: a main thread parked in syncAndDrawFrame waits on it.
                    trace?.renderThread?.let {
                        put("render_state", it.state)
                        it.nativeFrames.ifEmpty { null }?.let { v -> put("render_native", v.joinToString(" < ").take(RENDER_NATIVE_CHARS)) }
                    }
                    crumb?.let {
                        put("engine_lane", it.op)
                        put("index_building", it.indexBuilding.toString())
                        put("since_op_ms", sinceOp.toString())
                    }
                },
            )
        )
    }

    private fun buildAnalytics(
        context: Context, manager: ProjectManager, home: File, undo: SessionUndo,
    ): dev.ide.analytics.AnalyticsService {
        // One shared Supabase project; the analytics sink and the store catalog read the same pair.
        val url = BuildConfig.SUPABASE_URL
        val key = BuildConfig.SUPABASE_KEY
        if (url.isBlank() || key.isBlank()) return dev.ide.analytics.NoopAnalyticsService

        // Report only from a package signed with one of the build's allowed certificates. The no-op service also
        // hides the consent prompt and the toggle, so a fork's users are never asked to send us data.
        val signer = signingCertSha256(context)?.let(dev.ide.analytics.Signers::short).orEmpty()
        val allowed = BuildConfig.ANALYTICS_SIGNERS.split(',').map(String::trim).filter(String::isNotEmpty)
        if (!dev.ide.analytics.Signers.mayReport(signer, allowed)) return dev.ide.analytics.NoopAnalyticsService

        val installId = manager.preference("analytics.install.id") ?: UUID.randomUUID().toString()
            .also { manager.setPreference("analytics.install.id", it) }
        val device = DeviceInfo(
            appVersion = BuildConfig.VERSION_NAME,
            appBuild = BuildConfig.VERSION_CODE,
            osApi = Build.VERSION.SDK_INT,
            deviceModel = Build.MODEL ?: "",
            deviceManufacturer = Build.MANUFACTURER ?: "",
            abi = Build.SUPPORTED_ABIS?.firstOrNull() ?: "",
            locale = Locale.getDefault().toLanguageTag(),
            appId = context.packageName,
            signer = signer,
        )
        val service = DefaultAnalyticsService(
            installId = installId,
            sessionId = UUID.randomUUID().toString(),
            device = device,
            sink = SupabaseSink(url, key),
            initialConsent = manager.preference("analytics.consent") == "granted",
            queueFile = File(home, "analytics-queue.txt").toPath(),
            // Fewer, larger requests: every request is a metered log line on the Supabase plan, and the queue is
            // written to disk on each event, so waiting longer to send loses nothing to a killed process. A partial
            // batch goes at most every 10 minutes, including the flush on leaving the screen (AndroidMemory), so a
            // short session's events ride along with a later send. At 50 events and a send on every screen exit
            // this was ~21 requests per session.
            batchSize = 100,
            flushIntervalMs = 120_000,
            minSendGapMs = 10 * 60_000,
        )
        // Bridge the logging facade to analytics: caught ERROR logs become scrubbed `error_logged` events
        // (no messages/paths). No-ops while the service is disabled, and starts working on consent.
        val logSink = AnalyticsLogSink(service, ignore = { dev.ide.core.PluginSandbox.isRelayed(it) }, trail = { trailSource?.invoke() })
        addSink(logSink)
        undo.add { dev.ide.platform.log.Log.removeSink(logSink) }
        return service
    }

    /**
     * SHA-256 (hex) of the certificate that signed the installed package, or null when the package manager will
     * not say. This is the digest `apksigner verify --print-certs` and Play Console's app-integrity page print.
     * The current signer, not the oldest in a rotation lineage.
     */
    private fun signingCertSha256(context: Context): String? = runCatching {
        val pm = context.packageManager
        val certs = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_SIGNATURES).signatures
        }
        val cert = certs?.firstOrNull() ?: return null
        java.security.MessageDigest.getInstance("SHA-256").digest(cert.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /** Provision just the bundled `android.jar` for a process that needs only it (the `:preview` render
     *  daemon), without the full [createProjectManager] engine setup. Idempotent (marker-guarded copy). */
    fun provisionAndroidJar(context: Context): File =
        copyAsset(context, "android.jar", File(appHomeDir(context), "android.jar"))

    /**
     * App-specific external storage base (`Android/data/<pkg>/files`), or the ALWAYS-available internal
     * `filesDir` when external storage isn't usable. Resolved the same way by [bootstrap] and
     * [ProjectsDocumentsProvider] so both see one projects directory.
     *
     * `getExternalFilesDir(null)` returns a non-null path even when the underlying volume is **unmounted or
     * unwritable** — a removed/ejected SD card, the app installed on removable storage that isn't present, or
     * storage simply not ready this early in a cold start. Writing into that stale path then fails with
     * `ENOENT` (the `codeassist/android.jar` startup crash). So don't just null-check: require the volume to be
     * `MEDIA_MOUNTED` AND actually creatable/writable, else fall back to internal storage (which the app already
     * treats as a valid home — see `legacyInternalHome` / `importLegacyProjects`).
     */
    fun externalHome(context: Context): File {
        resolvedExternalHome?.let { return it }
        precreateExternalFilesDir(context)
        val external = context.getExternalFilesDir(null)
        if (external != null &&
            Environment.getExternalStorageState(external) == Environment.MEDIA_MOUNTED &&
            (external.isDirectory || external.mkdirs()) &&
            external.canWrite()
        ) {
            resolvedExternalHome = external
            return external
        }
        return context.filesDir
    }

    /**
     * The usable external home, once found. Every later caller (there are dozens, some on the main thread)
     * would otherwise take the context's directory lock and stat the volume again for an answer that does not
     * change while the process lives. The internal fallback is not kept: storage that was not ready at the
     * first ask may be by the next.
     */
    @Volatile private var resolvedExternalHome: File? = null

    /**
     * Creates `Android/data/<pkg>/files` before the platform is asked for it.
     *
     * `Context.getExternalFilesDir` creates the directory itself when it is missing, and does so while holding
     * the one lock every directory getter of the context shares. On slow external storage that `mkdir` takes
     * seconds, so a first launch that resolved the home on a worker thread froze the main thread the moment it
     * asked the context for any other directory: an ANR with the main thread blocked in `getNoBackupFilesDir`
     * and the worker inside `mkdirs`. Created here first, outside that lock, the platform's call only finds the
     * directory there. A failure is left for the platform's own creation, which can also ask the storage
     * service to make it.
     */
    private fun precreateExternalFilesDir(context: Context) {
        runCatching {
            val dir = expectedExternalFilesDir(context) ?: return
            if (!dir.isDirectory) dir.mkdirs()
        }
    }

    /** Where `getExternalFilesDir(null)` puts the app's files on the primary volume, worked out without asking
     *  the context (and so without its lock); null when that volume is not mounted. */
    internal fun expectedExternalFilesDir(context: Context): File? {
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) return null
        @Suppress("DEPRECATION") val volume = Environment.getExternalStorageDirectory() ?: return null
        return File(volume, "Android/data/${context.packageName}/files")
    }

    /** The whole CodeAssist app directory (`<external-files>/codeassist`): projects, the SDK `android.jar`,
     *  the debug keystore, the kotlinc home, shared caches. This is the root surfaced to file managers. */
    /**
     * How long the sandbox's main thread may stay blocked before the sandbox ends itself. Android's input ANR is at
     * 5 s; the watchdog's measure runs up to one 500 ms tick long, so this stops after 3 to 3.5 s real.
     */
    private const val SANDBOX_STALL_STOP_MS = 3_500L

    fun appHomeDir(context: Context): File = File(externalHome(context), "codeassist")

    /**
     * Seed a sandbox home's preferences before its project manager reads them: the plugin under test counts as
     * accepted (it is the developer's own build, and the sandbox exists to run it), the first-launch sheets count
     * as seen, analytics stays off, and builds run in-process, since the `:build` daemon belongs to the real IDE.
     * Only keys not already set are written, so a choice made inside the sandbox sticks.
     */
    private fun prepareSandboxHome(home: File, pluginId: String?) {
        runCatching {
            val file = File(home, "prefs.properties")
            val props = java.util.Properties()
            if (file.isFile) file.inputStream().use { props.load(it) }
            fun default(key: String, value: String) { if (props.getProperty(key) == null) props.setProperty(key, value) }
            default("onboarding.seen", "true")
            default("migration.acknowledged", "true")
            default("learn.tourOffered", "true")
            // Home's one-off cards: nothing to recover into a sandbox, and no season to dress it up for.
            default("legacy.recovery.seen", "true")
            default("seasonal.halloween.answeredAt", System.currentTimeMillis().toString())
            default("seasonal.winter.answeredAt", System.currentTimeMillis().toString())
            default("analytics.consent", "denied")
            default("settings.${dev.ide.core.settings.BuiltInSettingsPages.BUILD_RUNTIME}.${dev.ide.core.settings.BuiltInSettingsPages.SEPARATE_PROCESS}", "false")
            if (pluginId != null) {
                val consented = props.getProperty("plugins.consented").orEmpty().split(',').filter { it.isNotBlank() }.toSet()
                props.setProperty("plugins.consented", (consented + pluginId).sorted().joinToString(","))
                // The plugin under development is allowed as it is now, every launch: an author adding a
                // capability should see it run, not a consent prompt in a sandbox that has no one to ask.
                val grantsKey = dev.ide.core.project.ProjectManager.CONSENT_GRANTS_KEY
                val grants = dev.ide.core.plugins.ConsentGrantCodec.decode(props.getProperty(grantsKey)) - pluginId
                props.setProperty(grantsKey, dev.ide.core.plugins.ConsentGrantCodec.encode(grants))
            }
            file.outputStream().use { props.store(it, "CodeAssist plugin sandbox") }
        }
    }

    /**
     * Point [dev.ide.android.support.BuiltApks] at its ledger, in every process that builds or installs (the IDE
     * and the `:build` daemon). App-private internal storage on purpose: the projects folder lives on external
     * storage, where clones, imports and the FTP inbox write, and the ledger is what says a file did NOT come
     * from one of those.
     */
    fun initBuiltApks(context: Context) =
        dev.ide.android.support.BuiltApks.init(File(context.noBackupFilesDir, "built-apks").toPath())

    /** The on-disk projects directory (`<external-files>/codeassist/projects`). */
    fun projectsDir(context: Context): File = File(appHomeDir(context), "projects")

    /** Measure (once per app version, in the background) the largest heap a forked VM grants R8 on this device
     *  and cache it in [BuiltInSettingsPages.R8_CEILING_PREF] (`0` = forking unavailable). The settings UI uses
     *  it as the heap slider's MAX and the shrinker as its default heap. Forks a few short-lived VMs, so it
     *  runs off the main thread; re-measures only when the app updates (a new APK may carry a new R8). */
    private fun detectR8CeilingAsync(context: Context, manager: ProjectManager) {
        val stamp = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L).toString()
        if (manager.preference(R8_CEILING_STAMP_PREF) == stamp) return
        val appContext = context.applicationContext
        Thread {
            runCatching {
                val ceiling = R8ForkSupport.detectCeiling(appContext) ?: 0
                manager.setPreference(
                    BuiltInSettingsPages.R8_CEILING_PREF, ceiling.toString()
                )
                manager.setPreference(R8_CEILING_STAMP_PREF, stamp)
            }
        }.apply { isDaemon = true; name = "r8-ceiling-detect" }.start()
    }

    private const val R8_CEILING_STAMP_PREF = "r8.detectedCeilingStamp"

    /**
     * Copy a bundled asset into app storage, re-extracting when the APK has been updated since the last
     * copy (assets are read-only in the APK). The re-extract-on-update check is essential: app storage lives
     * under the external files dir, which survives an APK update, so a copy-once would pin the FIRST version
     * of every asset forever. That stranded a stale `debug.keystore` (the pre-fix one keytool wrote with an
     * ART-unreadable HmacPBESHA256 MAC) even after shipping a new legacy-PKCS12 asset, so on-device signing
     * kept failing with "PKCS12 key store mac invalid". A fresh copy's mtime is after the install, so a
     * subsequent launch with no new update sees it as current.
     */
    private fun copyAsset(context: Context, name: String, dest: File): File {
        // Re-extract only when the app has been updated (a new APK may carry a new asset), tracked by a marker
        // holding the package's lastUpdateTime. The previous guard compared dest.lastModified() to lastUpdateTime,
        // but a freshly-written file on this device's emulated external storage reports an unreliable mtime, so
        // the guard fired every launch and re-copied with a fresh mtime — which re-keyed (and so re-indexed)
        // android.jar on every cold start. The marker is mtime-independent. Mirrors [provisionKotlincHome].
        val stamp = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L).toString()
        val marker = File(dest.parentFile, "${dest.name}.provisioned")
        val upToDate =
            dest.exists() && dest.length() > 0L && marker.exists() && marker.readText() == stamp
        if (!upToDate) {
            // Ensure the target directory exists BEFORE the write. On unusable external storage (unmounted SD,
            // storage not ready) mkdirs fails and `dest.outputStream()` would throw a bare `ENOENT` on the
            // path; [externalHome] already steers off a dead volume, so this is a clear last-line diagnostic.
            val parent = dest.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                throw IOException("Cannot create app storage directory ${parent.absolutePath} (storage unavailable?)")
            }
            context.assets.open(name).use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            if (dest.length() <= 0L) throw IOException("Provisioned asset '$name' is empty at ${dest.absolutePath}")
            runCatching { marker.writeText(stamp) }
        }
        return dest
    }

    /**
     * Extract the bundled kotlinc-resources.zip asset (the compiler's non-class resources) into [home] and
     * set the `kotlinc.art.home` system property to that path. Idempotent and re-extracts only when the app
     * has been updated since the last extraction (a new APK may carry a new compiler), tracked by a marker
     * holding the package's `lastUpdateTime`.
     */
    private fun provisionKotlincHome(context: Context, home: File) {
        val stamp = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L).toString()
        val marker = File(home, ".provisioned")
        if (marker.exists() && marker.readText() == stamp) {
            System.setProperty("kotlinc.art.home", home.absolutePath)
            return
        }

        home.deleteRecursively()
        home.mkdirs()
        val canonicalHome = home.canonicalPath + File.separator
        context.assets.open("kotlinc-resources.zip").use { input ->
            ZipInputStream(input).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(home, entry.name)
                    // Zip-slip guard (a controlled archive, but cheap to be safe).
                    if (outFile.canonicalPath.startsWith(canonicalHome)) {
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { zis.copyTo(it) }
                        }
                    }
                    entry = zis.nextEntry
                }
            }
        }
        marker.writeText(stamp)
        System.setProperty("kotlinc.art.home", home.absolutePath)
    }

    /** The UI-port adapter; [backend] is held so the Activity can close the active engine on teardown.
     *  No engine is created until the user opens a project from the picker (the lazy-start path). */
    class Session(val backend: IdeServicesBackend, private val undo: () -> Unit) {
        /** Close the engine, then undo what [bootstrap] registered around it. Slow: use [closeInBackground]. */
        internal fun close() {
            runCatching { backend.close() }
            undo()
        }
    }

    /** How long a new [bootstrap] waits for the previous engine to finish closing before going ahead anyway. */
    private const val CLOSE_WAIT_SECONDS = 30L
}
