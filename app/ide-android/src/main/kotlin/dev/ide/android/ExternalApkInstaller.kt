package dev.ide.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.ide.android.daemon.PackageLaunchBridge
import dev.ide.core.InstallTarget
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hands a built APK to another app that installs it, instead of Android's package installer: the documented
 * `RUN_APK` contract in docs/external-installer.md. CodeAssist shares the file and waits for the answer; what the
 * other app does with it is its own business. A success comes back to [ApkInstallerImpl]'s launch, so a Run looks
 * the same in the console either way.
 *
 * The other app is told who is asking by the result [PendingIntent] it is given: its creator package cannot be
 * forged, which is how an installer can refuse APKs from anyone but CodeAssist.
 */
internal class ExternalApkInstaller(context: Context) {
    private val context = context.applicationContext

    /** Apps that handle the hand-off, by their activity's component name, labelled as the launcher shows them. */
    fun available(): List<InstallTarget> {
        val pm = context.packageManager
        val query = Intent(ACTION_RUN_APK).setType(APK_MIME)
        val found = runCatching {
            if (Build.VERSION.SDK_INT >= 33) pm.queryIntentActivities(query, PackageManager.ResolveInfoFlags.of(0))
            else @Suppress("DEPRECATION") pm.queryIntentActivities(query, 0)
        }.getOrNull().orEmpty()
        return found.mapNotNull { info ->
            val activity = info.activityInfo ?: return@mapNotNull null
            // Never ourselves, should a future CodeAssist ever declare the action too.
            if (activity.packageName == context.packageName) return@mapNotNull null
            InstallTarget(
                ComponentName(activity.packageName, activity.name).flattenToString(),
                info.loadLabel(pm).toString(),
            )
        }
    }

    /**
     * Give [apk] to the installer [component] and report its answer through [log]. Returns false, having said why,
     * when the hand-off could not start; true once it has, after which [onInstalled] runs if the app reports the
     * install done. An app that never answers is given up on after [RESULT_TIMEOUT_MS].
     */
    fun handOff(
        apk: Path,
        packageName: String,
        component: ComponentName,
        label: String,
        log: (String) -> Unit,
        onInstalled: () -> Unit,
    ): Boolean {
        val shared = runCatching { stage(apk, packageName) }.getOrElse {
            log("Couldn't prepare ${apk.fileName} for $label: ${it.message}")
            return false
        }
        val uri = runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shared) }
            .getOrElse {
                log("Couldn't share ${apk.fileName} with $label: ${it.message}")
                return false
            }
        val token = nextToken.incrementAndGet()
        val action = "$RESULT_ACTION.$token"
        val reply = PendingIntent.getBroadcast(
            context, token, Intent(action).setPackage(context.packageName),
            // Mutable: the installer fills in the status and message before sending it back.
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0),
        )
        listen(token, action, label, log, onInstalled)
        val intent = Intent(ACTION_RUN_APK)
            .setDataAndType(uri, APK_MIME)
            .setComponent(component)
            .putExtra(EXTRA_CONTRACT_VERSION, CONTRACT_VERSION)
            .putExtra(EXTRA_PACKAGE_NAME, packageName)
            .putExtra(EXTRA_RESULT, reply)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        // Under build isolation this runs in `:build`, which has no activity to start one from: the UI process
        // starts it, as it does the system installer's confirmation.
        val started = PackageLaunchBridge.forwardInstallConfirm(intent) ||
            runCatching { context.startActivity(intent) }.isSuccess
        if (!started) {
            finish(token)
            log("Couldn't open $label.")
            return false
        }
        log("Handed ${apk.fileName} to $label.")
        return true
    }

    /**
     * Copy [apk] into the cache folder the file provider shares, as the only file there: the copy is the exact
     * bytes the build recorded, and a project outside the provider's folders can still be shared.
     */
    private fun stage(apk: Path, packageName: String): File {
        val dir = File(context.cacheDir, HANDOFF_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, "$packageName.apk")
        Files.copy(apk, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return target
    }

    private val receivers = ConcurrentHashMap<Int, BroadcastReceiver>()
    private val timeouts = ConcurrentHashMap<Int, Runnable>()
    private val main = Handler(Looper.getMainLooper())

    private fun listen(token: Int, action: String, label: String, log: (String) -> Unit, onInstalled: () -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val message = intent.getStringExtra(EXTRA_MESSAGE)?.takeIf { it.isNotBlank() }
                when (intent.getIntExtra(EXTRA_STATUS, STATUS_FAILURE)) {
                    STATUS_PROGRESS -> message?.lines()?.forEach(log)
                    STATUS_SUCCESS -> {
                        finish(token)
                        message?.lines()?.forEach(log)
                        onInstalled()
                    }
                    STATUS_CANCELLED -> {
                        finish(token)
                        log(message ?: "The install was cancelled in $label.")
                    }
                    else -> {
                        finish(token)
                        log("$label couldn't install the app.")
                        message?.lines()?.forEach(log)
                    }
                }
            }
        }
        receivers[token] = receiver
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        val timeout = Runnable {
            if (receivers.containsKey(token)) {
                finish(token)
                log("No answer from $label, so the install was not confirmed. Run again to retry.")
            }
        }
        timeouts[token] = timeout
        main.postDelayed(timeout, RESULT_TIMEOUT_MS)
    }

    private fun finish(token: Int) {
        timeouts.remove(token)?.let(main::removeCallbacks)
        receivers.remove(token)?.let { runCatching { context.unregisterReceiver(it) } }
    }

    companion object {
        // The contract, mirrored by every app that implements it. Changing a value breaks those apps: add to it
        // and raise CONTRACT_VERSION instead.
        const val ACTION_RUN_APK = "dev.ide.codeassist.action.RUN_APK"
        const val APK_MIME = "application/vnd.android.package-archive"
        const val EXTRA_CONTRACT_VERSION = "dev.ide.codeassist.extra.CONTRACT_VERSION"
        const val EXTRA_PACKAGE_NAME = "dev.ide.codeassist.extra.PACKAGE_NAME"
        const val EXTRA_RESULT = "dev.ide.codeassist.extra.RESULT"
        const val EXTRA_STATUS = "dev.ide.codeassist.extra.STATUS"
        const val EXTRA_MESSAGE = "dev.ide.codeassist.extra.MESSAGE"
        const val STATUS_SUCCESS = 0
        const val STATUS_FAILURE = 1
        const val STATUS_CANCELLED = 2
        const val STATUS_PROGRESS = 3
        const val CONTRACT_VERSION = 1

        private const val RESULT_ACTION = "dev.ide.android.RUN_APK_RESULT"
        private const val HANDOFF_DIR = "handoff"

        /** Long enough to pair with Wireless debugging for the first time, which an installer may ask for. */
        private const val RESULT_TIMEOUT_MS = 10 * 60_000L

        private val nextToken = AtomicInteger((System.currentTimeMillis() and 0xFFFF).toInt())
    }
}
