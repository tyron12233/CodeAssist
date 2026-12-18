package dev.ide.android

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import dev.ide.android.daemon.PackageLaunchBridge
import dev.ide.core.ApkInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path

/**
 * On-device [ApkInstaller]: installs a built APK via Android's [PackageInstaller] and launches it on
 * success, the device "Run" for an android-app. The OS shows its own install-confirmation (this app holds
 * `REQUEST_INSTALL_PACKAGES`); if the app isn't yet allowed to install unknown apps, it opens the relevant
 * Settings screen and picks the install back up once the user returns with it granted. A per-session receiver handles the pending-user-action prompt, then launches the
 * installed package. Streams progress to the build console via [installAndLaunch]'s `log`.
 *
 * Under build-process isolation this runs in the `:build` process (no foreground activity), so the launch is
 * handed to the UI process via [PackageLaunchBridge] — firing the activity from `:build` would trip Android's
 * background-activity-launch block. Only when no UI is reachable (isolation off / unbound) does it launch here.
 */
class ApkInstallerImpl(
    context: Context,
    /**
     * The "Install with" setting: null or [dev.ide.core.settings.BuiltInSettingsPages.INSTALL_WITH_SYSTEM] for
     * the system installer, else the component name of an app that takes the APK itself ([ExternalApkInstaller]).
     */
    private val installWith: () -> String? = { null },
) : ApkInstaller {
    private val context = context.applicationContext
    private val external = ExternalApkInstaller(context)

    /** Launch-intent extras for a package being installed, until its install ends (see the extras overload). */
    private val pendingExtras = java.util.concurrent.ConcurrentHashMap<String, android.os.Bundle>()

    override suspend fun installAndLaunch(
        apk: Path, packageName: String, target: String?, extras: Map<String, Any>, log: (String) -> Unit,
    ): Boolean {
        if (extras.isEmpty()) pendingExtras.remove(packageName) else pendingExtras[packageName] = bundleOf(extras)
        return installAndLaunch(apk, packageName, log)
    }

    private fun bundleOf(extras: Map<String, Any>) = android.os.Bundle().apply {
        for ((key, value) in extras) when (value) {
            is Int -> putInt(key, value)
            is Long -> putLong(key, value)
            is Boolean -> putBoolean(key, value)
            else -> putString(key, value.toString())
        }
    }

    override suspend fun installAndLaunch(apk: Path, packageName: String, log: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        if (!Files.exists(apk)) { log("APK not found: $apk"); return@withContext false }
        // Only an APK this IDE's build signed, byte for byte: never one that came from a download or a clone.
        if (!dev.ide.android.support.BuiltApks.isRecorded(apk)) {
            log("Not installing ${apk.fileName}: CodeAssist installs only APKs its own build made. Build the app again to install it.")
            return@withContext false
        }
        chosenInstaller(log)?.let { app ->
            val handed = external.handOff(apk, packageName, android.content.ComponentName.unflattenFromString(app.id)!!, app.label, log) {
                log("Installed $packageName.")
                launchInstalled(packageName, log)
            }
            if (!handed) pendingExtras.remove(packageName)
            // Never the system installer after this: the user chose the other app, and a second prompt for the
            // same Run would be a surprise.
            return@withContext handed
        }
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !pm.canRequestPackageInstalls()) {
            if (!requestInstallPermission(log)) return@withContext false
        }

        val installer = pm.packageInstaller
        // An install the user never answered (the confirmation dismissed with Back or Home, or never shown)
        // stays an active session, and the OS allows an app only so many: once they pile up, every later
        // install is refused with "Too many active sessions". A new Run supersedes them, so drop them first.
        abandonStaleSessions(installer)
        val sessionId = runCatching {
            installer.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(packageName)
                    // Always the user's call, even if the IDE ever holds UPDATE_PACKAGES_WITHOUT_USER_ACTION again
                    // (Play refuses it today), which would otherwise make this update the user's app unasked.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                    }
                },
            )
        }.getOrElse { log("Install failed: ${it.message}"); return@withContext false }
        runCatching {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, Files.size(apk)).use { out ->
                    Files.newInputStream(apk).use { it.copyTo(out) }
                    session.fsync(out)
                }
                val action = "$INSTALL_ACTION.$sessionId"
                registerStatusReceiver(sessionId, action, packageName, log)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val pi = PendingIntent.getBroadcast(context, sessionId, Intent(action).setPackage(context.packageName), flags)
                session.commit(pi.intentSender)
            }
        }.onFailure {
            log("Install failed: ${it.message}")
            dropReceiver(sessionId)
            installer.runCatching { abandonSession(sessionId) }
            return@withContext false
        }
        log("Installing ${apk.fileName}…")
        true
    }

    /**
     * The app the user picked to install Runs with, or null for the system installer. A pick whose app has since
     * been uninstalled falls back to the system installer, and says so.
     */
    private fun chosenInstaller(log: (String) -> Unit): dev.ide.core.InstallTarget? {
        val choice = installWith()?.trim()
        if (choice.isNullOrEmpty() || choice == dev.ide.core.settings.BuiltInSettingsPages.INSTALL_WITH_SYSTEM) return null
        val app = external.available().firstOrNull { it.id == choice }
        if (app == null) log("The app chosen to install Runs with is not installed any more, so the system installer is used.")
        return app
    }

    /**
     * Launch [packageName] once it is installed. Prefer the UI process for the launch (it has a foreground
     * activity, so no background-activity-launch block, and it owns the "Launching…" build-console line). Fall back
     * to launching here only when there's no UI to forward to (isolation off or unbound): ApkLauncher then retries
     * while this process's PackageManager catches up.
     */
    private fun launchInstalled(packageName: String, log: (String) -> Unit) {
        val extras = pendingExtras.remove(packageName)
        if (!PackageLaunchBridge.forwardLaunch(packageName, extras)) {
            FullScreenAdGate.runWhenClear { ApkLauncher.launch(context, packageName, extras, log) }
        }
    }

    /**
     * Sends the user to the "Install unknown apps" screen and waits for them to come back, so the install
     * carries on from this same Run instead of asking them to build again. Returns true once the permission
     * is granted and the IDE is in front again (the confirmation dialog the install opens next can only be
     * shown from the foreground); false when they come back without granting it, or never do.
     */
    private suspend fun requestInstallPermission(log: (String) -> Unit): Boolean {
        val pm = context.packageManager
        // A Settings screen opened while the IDE is in the background is dropped by the OS, so wait for the
        // user to return first (the build may have finished while they were in another app).
        if (!awaitUi { isUiInForeground() }) {
            log("Allow CodeAssist to install apps (Settings → Install unknown apps), then Run again.")
            return false
        }
        log("Allow CodeAssist to install apps (Settings → Install unknown apps). The install continues when you come back.")
        val opened = runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        if (!opened) {
            log("Couldn't open the Install unknown apps settings. Allow it there, then Run again.")
            return false
        }
        // Granted while the IDE is still on screen (split screen, or before Settings came up): go on. Otherwise
        // the user has left for Settings; the first time the IDE is in front again decides it either way.
        var left = false
        val granted = awaitUi {
            val front = isUiInForeground()
            if (!front) left = true
            front && (left || pm.canRequestPackageInstalls())
        } && pm.canRequestPackageInstalls()
        if (!granted) {
            log("Install unknown apps was not allowed. Allow it, then Run again.")
            return false
        }
        log("Install permission granted.")
        return true
    }

    /** Polls [ready] until it holds, giving up after [PERMISSION_WAIT_MS]. */
    private suspend fun awaitUi(ready: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + PERMISSION_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (ready()) return true
            delay(POLL_MS)
        }
        return false
    }

    /**
     * Whether the IDE's UI process is the one on screen. This may run in the `:build` process, which has no
     * activity of its own, so it asks for the main process's importance: only this app's processes are listed.
     */
    private fun isUiInForeground(): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val processes = runCatching { am.runningAppProcesses }.getOrNull() ?: return false
        return processes.any {
            it.processName == context.packageName &&
                it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        }
    }

    /** The status receiver of each install still waiting on the OS, by session id. */
    private val receivers = java.util.concurrent.ConcurrentHashMap<Int, BroadcastReceiver>()

    private fun dropReceiver(sessionId: Int) {
        receivers.remove(sessionId)?.let { runCatching { context.unregisterReceiver(it) } }
    }

    /**
     * Abandon every install session this app still holds. Its receiver goes first, so the abandoned install
     * does not report "cancelled" into the console of the Run that replaced it. Sessions left by an earlier
     * process (which has no receiver here) are covered too: the OS lists them all as this app's.
     */
    private fun abandonStaleSessions(installer: PackageInstaller) {
        val stale = runCatching { installer.mySessions }.getOrNull().orEmpty()
        for (info in stale) {
            dropReceiver(info.sessionId)
            runCatching { installer.abandonSession(info.sessionId) }
        }
    }

    private fun registerStatusReceiver(sessionId: Int, action: String, packageName: String, log: (String) -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        // The OS install-confirmation dialog — launch the Intent it handed us. Under isolation the
                        // UI process starts it; either way it waits while a full-screen ad is on screen.
                        @Suppress("DEPRECATION") val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                        if (confirm != null && !PackageLaunchBridge.forwardInstallConfirm(confirm)) {
                            FullScreenAdGate.runWhenClear {
                                runCatching { context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            }
                        }
                    }
                    PackageInstaller.STATUS_SUCCESS -> {
                        log("Installed $packageName.")
                        dropReceiver(sessionId)
                        launchInstalled(packageName, log)
                    }
                    else -> {
                        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        pendingExtras.remove(packageName)
                        // Line by line: a refused update leaves the old copy installed, which reads as "my edits
                        // were ignored" unless the console says so (see InstallFailures).
                        val mismatch = msg != null && dev.ide.android.support.InstallFailures.isSignatureMismatch(msg)
                        dev.ide.android.support.InstallFailures.explain(status, msg, packageName, uninstallOffered = mismatch)
                            .lines().forEach(log)
                        if (mismatch) offerUninstall(packageName)
                        dropReceiver(sessionId)
                    }
                }
            }
        }
        receivers[sessionId] = receiver
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /**
     * Open the system's uninstall prompt for [packageName], the copy Android just refused to update because it
     * was signed with another key. Only ever for the package this Run tried to install, and only the system's own
     * prompt: the user decides there, and nothing is removed if they dismiss it. Started the way the install
     * confirmation is, from the UI process when the build runs in `:build`, and not over a full-screen ad.
     */
    private fun offerUninstall(packageName: String) {
        val prompt = Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName"))
        if (!PackageLaunchBridge.forwardInstallConfirm(prompt)) {
            FullScreenAdGate.runWhenClear {
                runCatching { context.startActivity(prompt.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
        }
    }

    private companion object {
        const val INSTALL_ACTION = "dev.ide.android.INSTALL_STATUS"
        const val POLL_MS = 300L
        const val PERMISSION_WAIT_MS = 5 * 60_000L
    }
}
