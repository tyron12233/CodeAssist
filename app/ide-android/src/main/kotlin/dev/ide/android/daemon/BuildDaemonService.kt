package dev.ide.android.daemon

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import dev.ide.android.AndroidIde
import dev.ide.android.AppLogSinkRegistry
import dev.ide.android.support.AndroidSupport
import dev.ide.core.applog.AppLogLevel
import dev.ide.core.IdeServices
import dev.ide.core.project.ProjectManager
import dev.ide.platform.log.Log
import dev.ide.ui.backend.RunPhase
import dev.ide.ui.backend.RunStatus
import dev.ide.ui.backend.UiLogLevel
import dev.ide.ui.backend.StepStatus
import dev.ide.ui.backend.UiPermissionDecision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The headless build/run daemon for build-process isolation (docs/build-process-isolation.md). Runs in the
 * `:build` OS process (`android:process=":build"` in the manifest) so the build's heap is SEPARATE from the
 * IDE's: a build OOM kills only this process and the UI's [BuildDaemonClient] DeathRecipient observes it.
 *
 * Hosts a real engine — the SAME [ProjectManager] + [IdeServices] the UI runs, built via
 * [AndroidIde.createProjectManager] — and drives [IdeServices.buildRunner]. The UI's build state
 * ([IdeServices.buildRunner].buildState, a snapshot StateFlow) is diffed here into onStatus/onStep/onLog
 * DELTAS streamed over [IBuildCallback]; the UI reassembles them. Run-user-code already executes here (the
 * engine holds the `dexRunner` port), so the interactive console is wired too: the program's stdio
 * (runConsole), stdin, and the run-sandbox permission prompts stream over the same channel.
 *
 * While a build or program is active it promotes to a FOREGROUND service (type `specialUse`) with an ongoing
 * "Building…" notification, so the OS won't kill `:build` if the user switches away mid-build; it demotes
 * back to a plain bound service when idle. Bound the rest of the time — the foreground activity's binding
 * keeps it alive while the user is in the IDE.
 */
class BuildDaemonService : Service() {
    private val log = Log.logger("ide.daemon")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    // Foreground-service state: active while a build is Running OR a program is executing; serialized on the
    // main thread (start/stopForeground touch the NotificationManager). See refreshForeground().
    @Volatile
    private var buildActive = false

    @Volatile
    private var runActive = false
    private var inForeground = false

    // Latest notification content for the build vs. the interactive run, updated as each stream advances.
    // refreshForeground() shows the run's when a program is executing, else the build's. @Volatile: written
    // from the stream coroutines, read on the main thread when (re)posting the notification.
    @Volatile
    private var buildNotif: NotifContent = NotifContent.PREPARING

    @Volatile
    private var runNotif: NotifContent = NotifContent.PREPARING

    @Volatile
    private var callback: IBuildCallback? = null

    @Volatile
    private var manager: ProjectManager? = null

    @Volatile
    private var services: IdeServices? = null

    @Volatile
    private var currentDir: String? = null

    // The UI model revision the open project was loaded at. A later open() with a higher revision means the
    // on-disk module.toml changed (e.g. minifyEnabled toggled) — reload rather than reuse the stale model.
    @Volatile
    private var currentGeneration: Int = -1
    private var streamJob: Job? = null

    // How this process started for the build that is running or last ran (`daemon_start` on build_result): the
    // first build since the process came up, the first after the project was (re)opened into a new engine, or a
    // build that found both already in place. The first build of a session is about twice as slow as later ones,
    // and this says whether starting the process and loading the project is the part that grows.
    @Volatile private var buildsInProcess = 0
    @Volatile private var openedSinceBuild = false
    @Volatile private var lastStart = "warm"

    private fun noteBuildStart() {
        lastStart = when {
            buildsInProcess == 0 -> "new_process"
            openedSinceBuild -> "reopened"
            else -> "warm"
        }
        openedSinceBuild = false
        buildsInProcess++
    }

    // Serializes open() requests — see the comment inside it. One engine open at a time, ever.
    private val openMutex = Mutex()

    private val binder = object : IBuildDaemon.Stub() {
        override fun pid(): Int = Process.myPid()

        override fun registerCallback(cb: IBuildCallback?) {
            callback = cb
        }

        override fun open(workspaceDir: String?, modelGeneration: Int, requestId: Int) {
            val dir = workspaceDir ?: return
            scope.launch {
                // Serialized: a second open() arriving while the first cold open is still in flight (a Run
                // retry, or a reconnect re-drive) used to race a SECOND full engine creation on the same
                // directory — two concurrent IdeServices inits fighting over process-global state, and the
                // later one closing the earlier (possibly mid-build) engine. Under the mutex the duplicate
                // just waits, hits the idempotent fast path below, and still gets its own onOpened reply.
                openMutex.withLock {
                    // Idempotent: re-opening the already-open project is a fast no-op — never pay the engine
                    // re-create (model load + index). Lets the UI safely open-then-build on every Run. BUT only
                    // when the model is also unchanged: a higher [modelGeneration] means the UI committed a
                    // config edit (and saved module.toml), so the cached model is stale and must be reloaded.
                    if (dir == currentDir && modelGeneration == currentGeneration && services != null) {
                        runCatching { callback?.onOpened(requestId, true, null) }
                        return@withLock
                    }
                    // Show life in the build console right away: the cold open (model load + engine init) can
                    // take a while on a phone, and a silent console reads as a hung build.
                    runCatching { callback?.onLog("Build process: loading project…") }
                    runCatching {
                        // An engine an earlier instance of this service is still closing (see onDestroy).
                        closing?.let { runCatching { it.get(CLOSE_WAIT_SECONDS, java.util.concurrent.TimeUnit.SECONDS) } }
                        val mgr = manager ?: newManager().also { manager = it }
                        services?.let { old ->
                            runCatching { old.buildRunner.stopBuild() } // never close an engine mid-build
                            runCatching { old.close() }
                        }
                        // buildOnly: this is a headless build engine — skip the editor index + Kotlin warm-ups
                        // so that baseline heap is free for the dexer/R8 (the build's real ceiling).
                        mgr.open(dir, buildOnly = true).also {
                            services = it
                            currentDir = dir
                            currentGeneration = modelGeneration
                            openedSinceBuild = true
                            startStreaming(it)
                        }
                    }.onSuccess {
                        log.info("daemon(pid=${Process.myPid()}): opened $dir")
                        runCatching { callback?.onOpened(requestId, true, null) }
                    }.onFailure { e ->
                        currentDir = null
                        log.warn("daemon(pid=${Process.myPid()}): open failed: ${e.message}", e)
                        runCatching { callback?.onOpened(requestId, false, e.message ?: e.toString()) }
                    }
                }
            }
        }

        override fun warmCompiler() {
            scope.launch {
                // The manager is created under the open lock so a Run arriving now never builds a second one.
                val mgr = openMutex.withLock {
                    manager ?: newManager().also { manager = it }
                }
                mgr.warmKotlinCompiler()
                log.info("daemon(pid=${Process.myPid()}): Kotlin compiler warmed")
            }
        }

        override fun lastBuildFacts(): String {
            val facts = runCatching { services?.buildRunner?.buildFacts() }.getOrNull().orEmpty() +
                ("daemon_start" to lastStart)
            return facts.entries.joinToString("\n") { "${it.key}=${it.value}" }
        }

        override fun runTasks(): Array<String> {
            val svc = services ?: return emptyArray()
            return runCatching {
                svc.buildRunner.runTasks().map { "${it.id}\t${it.label}\t${it.group}" }.toTypedArray()
            }.getOrDefault(emptyArray())
        }

        override fun runTask(id: String?) {
            id ?: return
            buildActive = true; refreshForeground() // promote before work starts, so :build is protected at once
            noteBuildStart()
            // startTask, not runTask: preparing the run (saving, the task graph, the main-class scan) takes seconds,
            // and the oneway calls behind this one on the binder (Stop among them) wait until it returns.
            services?.buildRunner?.startTask(id)
                ?: runCatching { callback?.onLog("Build process: no project open — press Run to try again.") }
        }

        override fun runBuild() {
            buildActive = true; refreshForeground()
            noteBuildStart()
            services?.buildRunner?.startBuild() // see runTask
                ?: runCatching { callback?.onLog("Build process: no project open — press Run to try again.") }
        }

        override fun stopBuild() {
            services?.buildRunner?.stopBuild()
        }

        // --- Phase 4: interactive run. The program runs in this process; these forward stdin + the sandbox
        // answer to the engine (whose PermissionBroker.check is blocking the program thread on a queue).
        override fun sendRunInput(text: String?) {
            text ?: return
            services?.buildRunner?.sendRunInput(text)
        }

        override fun closeRunInput() {
            services?.buildRunner?.closeRunInput()
        }

        override fun sendRunPointer(action: Int, x: Float, y: Float) {
            services?.buildRunner?.sendRunPointer(action, x, y)
        }

        override fun sendRunKey(action: Int, keyCode: Int, keyChar: Int) {
            services?.buildRunner?.sendRunKey(action, keyCode, keyChar.toChar())
        }

        override fun sendRunScroll(x: Float, y: Float, notches: Int) {
            services?.buildRunner?.sendRunScroll(x, y, notches)
        }

        override fun setRunSurfaceSize(widthPx: Int, heightPx: Int) {
            services?.buildRunner?.setRunSurfaceSize(widthPx, heightPx)
        }

        override fun answerPermission(id: Int, decision: Int) {
            val dec = UiPermissionDecision.entries.getOrNull(decision) ?: return
            services?.buildRunner?.answerPermission(id, dec)
        }

        override fun clearAppLog() {
            services?.buildRunner?.clearAppLog()
        }

        // App-log relay (docs/app-log-forwarding.md): the UI-process AppLogSinkService forwards the frames the
        // built debug app pushed here, into THIS process's channel — the one that was start()ed for the run.
        override fun submitAppLogFrames(frames: Array<out String>?) {
            frames ?: return
            AppLogSinkRegistry.active?.acceptFrames(frames.toList())
        }

        override fun appLogClientGone() {
            AppLogSinkRegistry.active?.onClientDisconnected()
        }
    }

    /** Collect the engine's snapshot flows and stream the changes as deltas to the registered callback:
     *  build state (steps/log/status), the interactive run console (program stdio + lifecycle), and the
     *  run-sandbox permission prompt. One job with three children so a re-open cancels them all together. */
    private fun startStreaming(svc: IdeServices) {
        streamJob?.cancel()
        streamJob = scope.launch {
            launch { streamBuildState(svc) }
            launch { streamRunConsole(svc) }
            launch { streamPermission(svc) }
            launch { streamAppLog(svc) }
        }
    }

    /** Stream the app-log (Logcat tab) deltas: new lines + connection/session changes. The daemon hosts the
     *  LocalServerSocket the debug app connects to; [dev.ide.core.IdeServices.appLogState] carries the ring
     *  buffer + a monotonic [dev.ide.core.applog.AppLogSnapshot.totalAppended] so we forward only the lines the UI
     *  hasn't seen even after the buffer trims, and detect a session reset (the counter going backwards). */
    private suspend fun streamAppLog(svc: IdeServices) {
        var lastTotal = 0L
        var lastConnected = false
        var lastPkg: String? = null
        svc.appLogState.collect { snap ->
            val cb = callback
            val reset = snap.totalAppended < lastTotal // start()/clear() reset the counter → new session
            if (reset) {
                lastTotal = 0L
                runCatching { cb?.onAppLogState(snap.connected, snap.packageName ?: "", true) }
                lastConnected = snap.connected; lastPkg = snap.packageName
            } else if (snap.connected != lastConnected || snap.packageName != lastPkg) {
                runCatching { cb?.onAppLogState(snap.connected, snap.packageName ?: "", false) }
                lastConnected = snap.connected; lastPkg = snap.packageName
            }
            // Held entries span global indices [firstHeld, totalAppended); forward those past lastTotal.
            val firstHeld = snap.totalAppended - snap.entries.size
            val startIdx = (lastTotal - firstHeld).coerceIn(0, snap.entries.size.toLong()).toInt()
            for (i in startIdx until snap.entries.size) {
                val e = snap.entries[i]
                val level = when (e.level) {
                    AppLogLevel.VERBOSE, AppLogLevel.DEBUG -> UiLogLevel.Debug
                    AppLogLevel.INFO -> UiLogLevel.Info
                    AppLogLevel.WARN -> UiLogLevel.Warn
                    AppLogLevel.ERROR -> UiLogLevel.Error
                }
                runCatching { cb?.onAppLog(level.ordinal, e.tag, e.pid, e.tid, e.message, e.timestampMs) }
            }
            lastTotal = snap.totalAppended
        }
    }

    private suspend fun streamBuildState(svc: IdeServices) {
        // Seeded Idle (not null): a fresh engine's initial state is Idle, and emitting it at stream start
        // would overwrite the UI's optimistic Running while the queued first build is about to launch.
        var lastStatus: RunStatus? = RunStatus.Idle
        var lastLogCount = 0
        var lastDiagCount = 0
        val lastStep = HashMap<String, StepStatus>()
        svc.buildRunner.buildState.collect { bs ->
            // A new build resets the engine's log/steps/diagnostics; reset the diff baselines so we re-emit
            // them (else a second build's smaller list never exceeds the prior count and is dropped).
            if (bs.status == RunStatus.Running && lastStatus != RunStatus.Running) {
                lastLogCount = 0
                lastDiagCount = 0
                lastStep.clear()
            }
            val cb = callback
            if (bs.status != lastStatus) {
                lastStatus = bs.status
                runCatching { cb?.onStatus(bs.status.name, bs.moduleName, bs.elapsedMs) }
            }
            for (step in bs.steps) {
                if (lastStep[step.name] != step.status) {
                    lastStep[step.name] = step.status
                    runCatching { cb?.onStep(step.name, step.status.name) }
                }
            }
            if (bs.log.size > lastLogCount) {
                for (i in lastLogCount until bs.log.size) {
                    val l = bs.log[i]
                    runCatching { cb?.onLogLine(l.message, l.level.ordinal, l.task.orEmpty(), l.timeLabel, l.timestampMs) }
                }
                lastLogCount = bs.log.size
            }
            if (bs.diagnostics.size > lastDiagCount) {
                for (i in lastDiagCount until bs.diagnostics.size) {
                    val d = bs.diagnostics[i]
                    runCatching { cb?.onDiagnostic(d.severity.name, d.message, d.kind, d.source, d.file, d.line, d.column, d.detail, d.task) }
                }
                lastDiagCount = bs.diagnostics.size
            }
            // Keep the ongoing notification in step with the build's progress (current step + a determinate
            // bar over the settled/total steps; indeterminate until the task graph has materialized).
            val total = bs.steps.size
            val settled = bs.steps.count {
                it.status != StepStatus.Pending && it.status != StepStatus.Running
            }
            val running = bs.steps.firstOrNull { it.status == StepStatus.Running }?.name
            val module = bs.moduleName.ifBlank { "project" }
            buildNotif = NotifContent(
                title = "Building $module",
                text = when {
                    running != null -> humanizeStep(running)
                    total > 0 -> "$settled of $total steps"
                    else -> "Preparing…"
                },
                progress = settled,
                progressMax = total,
                indeterminate = total == 0,
            )
            // Foreground while the build runs; release on a terminal status (a run task keeps it via runActive).
            when (bs.status) {
                RunStatus.Running -> buildActive = true
                RunStatus.Succeeded, RunStatus.Failed -> buildActive = false
                RunStatus.Idle -> {} // leave as-is (don't demote between runBuild and the first Running emit)
            }
            refreshForeground()
        }
    }

    private suspend fun streamRunConsole(svc: IdeServices) {
        var lastId = Int.MIN_VALUE
        // Content cursor into the transcript, NOT a chunk count: BuildService COALESCES consecutive same-kind
        // output into the trailing chunk, so its text grows in place while transcript.size stays put. A
        // size-only diff over a conflated StateFlow would sample that chunk at one arbitrary growth stage and
        // then never re-read it — silently dropping everything printed afterward (the program's whole output
        // truncated to a non-deterministic prefix). Track how far into the trailing chunk we've streamed and
        // emit only its new tail.
        var lastFrameSeq = -1L // the last windowed frame pushed, so a repeat state emission is not re-sent
        var sentCount = 0 // leading chunks fully streamed
        var sentTail = 0  // chars of transcript[sentCount] already streamed (the still-growing trailing chunk)
        svc.buildRunner.runConsole.collect { rc ->
            val cb = callback
            if (rc == null) {
                lastId = Int.MIN_VALUE
                sentCount = 0; sentTail = 0
                runActive = false; refreshForeground()
                runCatching { cb?.onRunConsole(-1, "", "", 0, false, false, 0) }
                return@collect
            }
            // Stay foreground while a program is executing (so a long/interactive run survives backgrounding).
            val runModule = rc.moduleName.ifBlank { "project" }
            runNotif = when (rc.phase) {
                RunPhase.Building -> NotifContent("Building $runModule", "Preparing to run…", 0, 0, true)
                RunPhase.Running -> NotifContent(
                    title = "Running $runModule",
                    text = rc.mainClass.substringAfterLast('.').ifBlank { "Running…" },
                    progress = 0, progressMax = 0, indeterminate = true,
                )
                RunPhase.Finished -> NotifContent.PREPARING
            }
            runActive = rc.phase != RunPhase.Finished; refreshForeground()
            if (rc.id != lastId) { lastId = rc.id; sentCount = 0; sentTail = 0; lastFrameSeq = -1L }
            runCatching {
                cb?.onRunConsole(rc.id, rc.moduleName, rc.mainClass, rc.phase.ordinal, rc.acceptsInput, rc.exitCode != null, rc.exitCode ?: 0)
            }
            // A windowed program's frame: only the path crosses, and only once per frame the program produced.
            rc.frame?.takeIf { it.seq != lastFrameSeq }?.let { frame ->
                lastFrameSeq = frame.seq
                runCatching { cb?.onRunFrame(rc.id, frame.path, frame.width, frame.height, frame.seq) }
            }
            val t = rc.transcript
            while (sentCount < t.size) {
                val chunk = t[sentCount]
                if (chunk.text.length > sentTail) {
                    runCatching { cb?.onConsoleChunk(rc.id, chunk.text.substring(sentTail), chunk.kind.ordinal) }
                }
                if (sentCount < t.size - 1) {
                    // A later chunk exists, so this one is finalized (it can't grow anymore) — advance.
                    sentCount++; sentTail = 0
                } else {
                    // Trailing chunk: it may still grow, so remember how far we've streamed and stop here.
                    sentTail = chunk.text.length
                    break
                }
            }
        }
    }

    private suspend fun streamPermission(svc: IdeServices) {
        svc.buildRunner.permissionRequest.collect { pr ->
            val cb = callback
            runCatching { if (pr == null) cb?.onPermission(-1, "", "") else cb?.onPermission(pr.id, pr.category, pr.detail) }
        }
    }

    /** Promote to / demote from a foreground service to match build/run activity, and keep the ongoing
     *  notification's progress in step with the active stream. Serialized on the main thread (start/stop and
     *  NotificationManager.notify); reads the latest [buildActive]/[runActive] + the *Notif content. */
    private fun refreshForeground() {
        mainHandler.post {
            when {
                !(buildActive || runActive) -> exitForeground()
                !inForeground -> enterForeground()
                else -> updateNotification()
            }
        }
    }

    /** The notification to show right now: the program's while a run is executing, else the build's. */
    private fun currentContent(): NotifContent = if (runActive) runNotif else buildNotif

    private fun enterForeground() {
        if (inForeground) return
        inForeground = true
        runCatching {
            val content = currentContent()
            val notif = buildNotification(content)
            shown = content
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }.onFailure {
            // e.g. ForegroundServiceStartNotAllowedException — degrade gracefully: the build still runs while
            // the IDE is foreground (bound), just unprotected if backgrounded. Don't crash :build over it.
            inForeground = false
            log.warn("daemon(pid=${Process.myPid()}): startForeground failed: ${it.message}")
        }
    }

    /** Re-post the ongoing notification with the latest progress (foreground stays active). */
    /**
     * The content last shown, so an unchanged one is not posted again. The build state changes with every log
     * line, and each post rebuilt the notification with several calls into the system on this process's main
     * thread, which queued the service's own lifecycle messages behind them. Main thread only.
     */
    private var shown: NotifContent? = null

    private fun updateNotification() {
        if (!inForeground) return
        val content = currentContent()
        if (content == shown) return
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(content))
            shown = content
        }
    }

    private fun exitForeground() {
        if (!inForeground) return
        inForeground = false
        shown = null
        runCatching { stopForeground(Service.STOP_FOREGROUND_REMOVE) }
    }

    private fun buildNotification(content: NotifContent): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Builds", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while CodeAssist is building or running your project"
                },
            )
        }
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(content.title)
            .setContentText(content.text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setOnlyAlertOnce(true) // progress updates re-post often; never buzz/peek after the first
            .apply {
                if (content.progressMax > 0 || content.indeterminate) {
                    setProgress(content.progressMax, content.progress, content.indeterminate)
                }
                open?.let { setContentIntent(it) }
            }
            .build()
    }

    /** Map a build-task id to a short human phrase for the notification (e.g. `mergeResources` → "Merge resources"). */
    private fun humanizeStep(step: String): String {
        val words = step.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").lowercase().trim()
        return words.replaceFirstChar { it.uppercaseChar() }
    }

    /**
     * This process's project manager. "Run plugin in sandbox" runs here like any build, but the sandbox is an
     * activity, which only the UI process may start: the sandbox this engine sees forwards the finished build there.
     */
    private fun newManager(): dev.ide.core.project.ProjectManager =
        AndroidIde.createProjectManager(this).also { m ->
            m.applicationContainer.registerServiceIfAbsent(dev.ide.core.PLUGIN_SANDBOX) {
                object : dev.ide.core.PluginSandbox {
                    override fun launch(apk: java.nio.file.Path, log: (String) -> Unit): Boolean {
                        if (PackageLaunchBridge.forwardSandbox(apk.toString())) return true
                        log("Could not reach the IDE to start the sandbox. Try Run again.")
                        return false
                    }
                }
            }
        }

    override fun onCreate() {
        super.onCreate()
        log.info("daemon(pid=${Process.myPid()}): service created in :build process")
        // Leave the error behind if this process dies of one, so the UI can say what it was.
        // And name the installed plugin it died in, when there is one, so the UI can turn that plugin off.
        DaemonCrashNote.install(this) { t -> manager?.blameCrash(t) }
        // This process's engine indexes too: same lowered background threads as the UI process.
        dev.ide.android.AndroidIde.installBackgroundPriority()
        // Builds here record the APKs they sign, and the installer here checks them (BuiltApks).
        dev.ide.android.AndroidIde.initBuiltApks(this)
        // The engine's ApkInstaller runs in THIS process; after an install it asks the bridge to launch the
        // app in the UI process (where a foreground activity makes the launch legal). Forward over the live
        // callback; returning false (no UI bound) makes the installer fall back to launching locally.
        PackageLaunchBridge.setForwarder { pkg, extras ->
            val cb = callback ?: return@setForwarder false
            runCatching { cb.onLaunchPackage(pkg, extras); true }.getOrDefault(false)
        }
        // "Run plugin in sandbox" built here; the sandbox is an activity, so the UI process starts it.
        PackageLaunchBridge.setSandboxForwarder { path ->
            val cb = callback ?: return@setSandboxForwarder false
            runCatching { cb.onLaunchPluginSandbox(path); true }.getOrDefault(false)
        }
        PackageLaunchBridge.setConfirmForwarder { confirm ->
            val cb = callback ?: return@setConfirmForwarder false
            runCatching { cb.onInstallConfirm(confirm); true }.getOrDefault(false)
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /**
     * Reclaim the process-wide dex classpath cache (open archive handles + retained class-descriptor indexes
     * for android.jar and every library, held by [dev.ide.android.support.tools.SharedDexClasspath] for the
     * whole `:build` session) when the OS signals memory pressure or backgrounds this process — but NEVER
     * mid-build: closing a shared ZipFile a running D8 invocation is reading through would break it, so gate on
     * the build/run being idle. The cache rebuilds lazily on the next build (re-indexing android.jar once).
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && !buildActive && !runActive) {
            log.info("daemon(pid=${Process.myPid()}): onTrimMemory($level) while idle → releasing dex caches")
            runCatching { AndroidSupport.releaseDexCaches() }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        PackageLaunchBridge.setForwarder(null)
        PackageLaunchBridge.setConfirmForwarder(null)
        callback = null
        exitForeground()
        // Closed off this process's main thread: closing an engine closes its stores and index, which took seconds
        // there. A service started again in this process waits for it before opening (see the open handler).
        val closingServices = services
        services = null
        if (closingServices != null) {
            closing = runCatching {
                closer.submit { runCatching { closingServices.close() } }
            }.getOrElse { runCatching { closingServices.close() }; null }
        }
        scope.cancel()
    }

    /** Snapshot of the ongoing notification's content — title, a one-line status, and an optional progress
     *  bar ([progressMax] == 0 && !indeterminate hides the bar). */
    private data class NotifContent(
        val title: String,
        val text: String,
        val progress: Int,
        val progressMax: Int,
        val indeterminate: Boolean,
    ) {
        companion object {
            val PREPARING = NotifContent("CodeAssist", "Preparing…", 0, 0, true)
        }
    }

    private companion object {
        const val NOTIF_ID = 4711
        const val CHANNEL_ID = "build"

        /** How long an open waits for the previous instance's engine to finish closing. */
        const val CLOSE_WAIT_SECONDS = 30L

        /** Closes engines, one at a time, off the main thread (see onDestroy). */
        val closer: java.util.concurrent.ExecutorService = dev.ide.core.BackgroundThreads.prompt("build-engine-close")

        /** The close in progress, if any: process-wide, since a new instance of the service may open next. */
        @Volatile
        var closing: java.util.concurrent.Future<*>? = null
    }
}
