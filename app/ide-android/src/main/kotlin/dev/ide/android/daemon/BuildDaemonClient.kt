package dev.ide.android.daemon

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import dev.ide.android.CallbackRelay
import dev.ide.platform.log.Log

/**
 * UI-process client for [BuildDaemonService]. Binds the `:build` daemon, registers a stream-back callback,
 * and the load-bearing part for build-process isolation, links an [IBinder.DeathRecipient] so that when
 * the daemon dies (e.g. a build OOM) the UI is NOTIFIED and keeps running instead of crashing with it. The
 * callback deltas are surfaced through the [onOpened]/[onStatus]/[onStep]/[onLog] hooks, invoked on Binder
 * threads.
 */
class BuildDaemonClient(
    context: Context,
    private val onOpened: (requestId: Int, ok: Boolean, error: String?) -> Unit = { _, _, _ -> },
    private val onStatus: (status: String, moduleName: String, elapsedMs: Long) -> Unit = { _, _, _ -> },
    private val onStep: (name: String, status: String) -> Unit = { _, _ -> },
    private val onLog: (message: String) -> Unit = {},
    private val onLogLine: (message: String, level: Int, task: String, timeLabel: String, timestampMs: Long) -> Unit = { _, _, _, _, _ -> },
    private val onDiagnostic: (severity: String, message: String, kind: String, source: String, file: String?, line: Int, column: Int, detail: String?, task: String?) -> Unit = { _, _, _, _, _, _, _, _, _ -> },
    private val onRunConsole: (runId: Int, moduleName: String, mainClass: String, phase: Int, acceptsInput: Boolean, hasExit: Boolean, exitCode: Int) -> Unit = { _, _, _, _, _, _, _ -> },
    private val onConsoleChunk: (runId: Int, text: String, kind: Int) -> Unit = { _, _, _ -> },
    private val onRunFrame: (runId: Int, path: String, width: Int, height: Int, seq: Long) -> Unit =
        { _, _, _, _, _ -> },
    private val onPermission: (reqId: Int, category: String, detail: String) -> Unit = { _, _, _ -> },
    /** The daemon installed an android-app APK; launch it here in the UI process (foreground-activity rules). */
    private val onLaunchPackage: (packageName: String, extras: android.os.Bundle?) -> Unit = { _, _ -> },
    /** The daemon built a plugin for "Run plugin in sandbox"; start the sandbox here in the UI process. */
    private val onLaunchPluginSandbox: (apkPath: String) -> Unit = {},
    /** The daemon's install needs the user to confirm; start the OS confirmation here in the UI process. */
    private val onInstallConfirm: (confirm: android.content.Intent) -> Unit = {},
    /** One forwarded app-log (Logcat) line; [level] is a UiLogLevel ordinal. */
    private val onAppLog: (level: Int, tag: String, pid: Int, tid: Int, message: String, timestampMs: Long) -> Unit = { _, _, _, _, _, _ -> },
    /** App-log session/connection change; [reset] means clear the buffer for a new run. */
    private val onAppLogState: (connected: Boolean, packageName: String, reset: Boolean) -> Unit = { _, _, _ -> },
    /** Fires on EVERY (re)connect — including the auto-restart after the daemon dies — so a client can
     *  re-drive in-flight work. (Distinct from [bind]'s one-shot `onReady`, which fires only the first time.) */
    private val onConnected: () -> Unit = {},
    /** The daemon died; [pid] is the process that died (-1 when it never reported one), for its OS death record. */
    private val onDeath: (pid: Int) -> Unit = {},
    /** The binding dropped (the service went away) without a death notice: the daemon can no longer be reached. */
    private val onDisconnected: () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val log = Log.logger("ide.daemon")

    @Volatile
    private var daemon: IBuildDaemon? = null

    /** The connected daemon's pid, kept past its death so the death can be looked up. */
    @Volatile
    private var daemonPid: Int = -1
    @Volatile
    private var onReady: ((IBuildDaemon) -> Unit)? = null

    /** Where a new connection's calls into the daemon go, in connection order. */
    private val connectThread = dev.ide.core.BackgroundThreads.prompt("build-daemon-connect")

    private val deathRecipient = object : IBinder.DeathRecipient {
        override fun binderDied() {
            log.warn("ui(pid=${Process.myPid()}): daemon died (binderDied) — IDE SURVIVED.")
            daemon = null
            onDeath(daemonPid)
        }
    }

    private val callback = object : IBuildCallback.Stub() {
        override fun onOpened(requestId: Int, ok: Boolean, error: String?) = onOpened.invoke(requestId, ok, error)
        override fun onStatus(status: String?, moduleName: String?, elapsedMs: Long) =
            onStatus.invoke(status ?: "", moduleName ?: "", elapsedMs)
        override fun onStep(name: String?, status: String?) = onStep.invoke(name ?: "", status ?: "")
        override fun onLog(message: String?) = onLog.invoke(message ?: "")
        override fun onLogLine(message: String?, level: Int, task: String?, timeLabel: String?, timestampMs: Long) =
            onLogLine.invoke(message ?: "", level, task ?: "", timeLabel ?: "", timestampMs)
        override fun onDiagnostic(severity: String?, message: String?, kind: String?, source: String?, file: String?, line: Int, column: Int, detail: String?, task: String?) =
            onDiagnostic.invoke(severity ?: "", message ?: "", kind ?: "", source ?: "", file, line, column, detail, task)
        override fun onRunConsole(runId: Int, moduleName: String?, mainClass: String?, phase: Int, acceptsInput: Boolean, hasExit: Boolean, exitCode: Int) =
            onRunConsole.invoke(runId, moduleName ?: "", mainClass ?: "", phase, acceptsInput, hasExit, exitCode)
        override fun onConsoleChunk(runId: Int, text: String?, kind: Int) = onConsoleChunk.invoke(runId, text ?: "", kind)

        override fun onRunFrame(runId: Int, path: String?, width: Int, height: Int, seq: Long) {
            onRunFrame.invoke(runId, path ?: return, width, height, seq)
        }
        override fun onPermission(reqId: Int, category: String?, detail: String?) = onPermission.invoke(reqId, category ?: "", detail ?: "")
        override fun onLaunchPackage(packageName: String?, extras: android.os.Bundle?) = onLaunchPackage.invoke(packageName ?: "", extras)
        override fun onLaunchPluginSandbox(apkPath: String?) = onLaunchPluginSandbox.invoke(apkPath ?: "")
        override fun onInstallConfirm(confirm: android.content.Intent?) {
            onInstallConfirm.invoke(confirm ?: return)
        }
        override fun onAppLog(level: Int, tag: String?, pid: Int, tid: Int, message: String?, timestampMs: Long) =
            onAppLog.invoke(level, tag ?: "", pid, tid, message ?: "", timestampMs)
        override fun onAppLogState(connected: Boolean, packageName: String?, reset: Boolean) =
            onAppLogState.invoke(connected, packageName ?: "", reset)
    }

    /** What `:build` is given instead of [callback] itself. See [CallbackRelay]. */
    private val relay = CallbackRelay(callback)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val d = IBuildDaemon.Stub.asInterface(service)
            daemon = d
            // The rest are calls into :build, and this callback arrives on the main thread. registerCallback
            // and pid wait for the daemon, which may still be starting or deep in a garbage collection, and
            // onConnected sends the open of a queued build.
            connectThread.execute {
                if (closed) return@execute
                runCatching { service?.linkToDeath(deathRecipient, 0) }
                // Without it the daemon has nobody to report to, and the build it is asked for never shows.
                runCatching { d.registerCallback(IBuildCallback.Stub.asInterface(relay)) }
                    .onFailure { log.warn("ui(pid=${Process.myPid()}): couldn't give the daemon its callback", it) }
                daemonPid = runCatching { d.pid() }.getOrDefault(-1)
                log.info(
                    "ui(pid=${Process.myPid()}): connected to daemon(pid=$daemonPid) — " +
                        "separate process = ${daemonPid != Process.myPid()}",
                )
                val ready = onReady
                onReady = null
                ready?.invoke(d)
                onConnected()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            log.warn("ui(pid=${Process.myPid()}): daemon disconnected")
            daemon = null
            onDisconnected()
        }
    }

    @Volatile
    var isBound: Boolean = false
        private set

    /** Whether a live daemon binder is held right now. A bound client can be without one: between a disconnect and
     *  the system's reconnect, calls such as [open] are silently dropped, so a caller must not count on them. */
    val hasDaemon: Boolean get() = daemon != null

    /** Bind the daemon; [onReady] runs once connected, with the live [IBuildDaemon]. */
    fun bind(onReady: (IBuildDaemon) -> Unit) {
        isBound = true
        this.onReady = onReady
        val ok = appContext.bindService(
            Intent(appContext, BuildDaemonService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
        log.info("ui(pid=${Process.myPid()}): bindService = $ok")
    }

    fun open(workspaceDir: String, modelGeneration: Int, requestId: Int) =
        runCatching { daemon?.open(workspaceDir, modelGeneration, requestId) }
    fun warmCompiler() = runCatching { daemon?.warmCompiler() }
    fun runTasks(): List<String> = runCatching { daemon?.runTasks()?.toList() }.getOrNull().orEmpty()

    /** The daemon's facts about its last build ([IBuildDaemon.lastBuildFacts]), or empty when it cannot say. */
    fun lastBuildFacts(): Map<String, String> = runCatching { daemon?.lastBuildFacts() }.getOrNull().orEmpty()
        .lineSequence().mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
        .toMap()
    fun runTask(id: String) = runCatching { daemon?.runTask(id) }
    fun runBuild() = runCatching { daemon?.runBuild() }
    fun stopBuild() = runCatching { daemon?.stopBuild() }
    fun sendRunInput(text: String) = runCatching { daemon?.sendRunInput(text) }
    fun closeRunInput() = runCatching { daemon?.closeRunInput() }
    fun sendRunPointer(action: Int, x: Float, y: Float) = runCatching { daemon?.sendRunPointer(action, x, y) }
    fun sendRunKey(action: Int, keyCode: Int, keyChar: Char) = runCatching { daemon?.sendRunKey(action, keyCode, keyChar.code) }
    fun sendRunScroll(x: Float, y: Float, notches: Int) = runCatching { daemon?.sendRunScroll(x, y, notches) }
    fun setRunSurfaceSize(widthPx: Int, heightPx: Int) = runCatching { daemon?.setRunSurfaceSize(widthPx, heightPx) }
    fun answerPermission(id: Int, decision: Int) = runCatching { daemon?.answerPermission(id, decision) }
    fun clearAppLog() = runCatching { daemon?.clearAppLog() }
    fun unbind() = runCatching { isBound = false; appContext.unbindService(connection) }

    @Volatile private var closed = false

    /** [unbind] for good. */
    fun close() {
        closed = true
        relay.close()
        runCatching { daemon?.asBinder()?.unlinkToDeath(deathRecipient, 0) }
        if (isBound) unbind()
        daemon = null
    }

    /** Kill the build process. For one that went silent: a hung process keeps serving the same dead service, so
     *  unbinding or rebinding only reconnects to it. Its death reaches [onDeath], and the system restarts the
     *  service for the binding that is still held. A no-op without a known pid, or for this process itself. */
    fun killDaemon(): Boolean {
        val pid = daemonPid
        if (pid <= 0 || pid == Process.myPid()) return false
        runCatching { Process.killProcess(pid) }
        log.warn("ui(pid=${Process.myPid()}): killed the unresponsive build process (pid=$pid)")
        return true
    }

    /** Drop the binding and bind afresh: a new connection to a new service instance, which also resets the system's
     *  restart back-off for a service that kept dying. [onReady] runs once the new connection is up. */
    fun rebind(onReady: (IBuildDaemon) -> Unit = {}) {
        unbind()
        daemon = null
        bind(onReady)
    }
}
