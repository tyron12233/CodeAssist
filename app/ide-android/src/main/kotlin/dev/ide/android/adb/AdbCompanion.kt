package dev.ide.android.adb

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.Settings
import dev.ide.adbcompanion.AdbCompanionContract
import dev.ide.android.BuildConfig
import dev.ide.adbcompanion.IAdbCompanion
import dev.ide.adbcompanion.IInstallCallback
import dev.ide.core.WirelessAdbPort
import dev.ide.core.settings.BuiltInSettingsPages
import java.io.File
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * CodeAssist's side of CodeAssist Wireless Install, the companion app that installs Runs over this phone's own
 * Wireless debugging (see `app/adb-companion`). CodeAssist itself holds no adb code: Google Play's Device and
 * Network Abuse review refused 3.51.0 (versionCode 141) with it inside. This only binds the companion, asks it
 * for its state, and hands it an APK this IDE's build made, as a read-only file descriptor.
 *
 * Absent companion (the normal case, and always on Play, which never links to it): [isInstalled] is false, the
 * port answers [WirelessAdbPort.State.UNSUPPORTED], the settings page is not listed, and Runs use the system
 * installer. One binding is held per process (the UI process for settings, `:build` for installs) and dropped
 * when the companion goes away.
 */
internal object AdbCompanion {
    @Volatile private var service: IAdbCompanion? = null
    @Volatile private var bound: Connection? = null

    /**
     * Wireless debugging exists (Android 11+) and the companion is installed, signed with one of our own keys. A
     * package name is not reserved for a sideloaded app, so an app merely CALLED `com.tyron.code.adb` is not
     * trusted with the APKs this IDE builds.
     */
    fun isInstalled(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && signedByUs(context)

    @Suppress("DEPRECATION")
    private fun signedByUs(context: Context): Boolean = runCatching {
        val info = context.packageManager.getPackageInfo(AdbCompanionContract.PACKAGE, PackageManager.GET_SIGNING_CERTIFICATES)
        val signers = info.signingInfo?.apkContentsSigners ?: return false
        val allowed = BuildConfig.ADB_COMPANION_SIGNERS.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        signers.any { sig ->
            val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
            allowed.any { digest.startsWith(it) }
        }
    }.getOrDefault(false)

    private class Connection(val latch: CountDownLatch = CountDownLatch(1)) : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = IAdbCompanion.Stub.asInterface(binder)
            // An older companion than this contract, or one that refuses this build (a fork, signed with
            // another key): treated as not there at all.
            service = s.takeIf { runCatching { it.contractVersion() >= AdbCompanionContract.VERSION }.getOrDefault(false) }
            latch.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }

        override fun onBindingDied(name: ComponentName) {
            service = null
            if (bound === this) bound = null
        }

        override fun onNullBinding(name: ComponentName) {
            latch.countDown()
        }
    }

    /**
     * The companion's service, binding it first if needed. Waits up to [waitMs] for the binding, but never on the
     * main thread, where the connection callback itself would arrive.
     */
    fun service(context: Context, waitMs: Long = 3_000): IAdbCompanion? {
        service?.let { return it }
        if (!isInstalled(context)) return null
        val app = context.applicationContext
        val connection = synchronized(this) {
            bound ?: Connection().also { c ->
                val intent = Intent(AdbCompanionContract.ACTION_BIND).setPackage(AdbCompanionContract.PACKAGE)
                val ok = runCatching { app.bindService(intent, c, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
                if (!ok) {
                    // A refused bind still has to be released.
                    runCatching { app.unbindService(c) }
                    return null
                }
                bound = c
            }
        }
        if (Looper.myLooper() != Looper.getMainLooper()) connection.latch.await(waitMs, TimeUnit.MILLISECONDS)
        return service
    }

    /** The companion's status, or null when it cannot be reached. */
    fun status(context: Context, waitMs: Long = 3_000): Bundle? =
        service(context, waitMs)?.let { runCatching { it.status() }.getOrNull() }

    fun isPaired(context: Context): Boolean =
        status(context)?.getBoolean(AdbCompanionContract.STATUS_PAIRED) == true

    sealed interface Outcome {
        data object Installed : Outcome
        /** The package manager refused it ([message]): the system installer would too. */
        data class Rejected(val message: String) : Outcome
        /** The companion or adb could not do it ([reason]); install with the system installer instead. */
        data class Unavailable(val reason: String) : Outcome
    }

    /** Has the companion install [apk] (one this IDE's build made: the caller checks) and waits for the result. */
    fun install(context: Context, apk: Path, log: (String) -> Unit): Outcome {
        val s = service(context) ?: return Outcome.Unavailable("CodeAssist Wireless Install is not responding")
        val done = CountDownLatch(1)
        // Written on a Binder thread, read here.
        val result = AtomicReference<Outcome>(Outcome.Unavailable("CodeAssist Wireless Install did not answer in time"))
        val callback = object : IInstallCallback.Stub() {
            override fun log(line: String) = log(line)
            override fun done(outcome: Int, message: String?) {
                result.set(when (outcome) {
                    AdbCompanionContract.OUTCOME_INSTALLED -> Outcome.Installed
                    AdbCompanionContract.OUTCOME_REJECTED -> Outcome.Rejected(message.orEmpty())
                    else -> Outcome.Unavailable(message.orEmpty().ifBlank { "the install over Wireless debugging failed" })
                })
                done.countDown()
            }
        }
        // The companion dying mid-install (killed, crashed, updated) ends the wait at once, so the Run falls back
        // to the system installer instead of sitting out the timeout.
        val death = IBinder.DeathRecipient {
            result.compareAndSet(result.get(), Outcome.Unavailable("CodeAssist Wireless Install stopped during the install"))
            done.countDown()
        }
        val binder = s.asBinder()
        val linked = runCatching { binder.linkToDeath(death, 0) }.isSuccess
        try {
            ParcelFileDescriptor.open(File(apk.toString()), ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                s.install(fd, apk.fileName.toString(), callback)
            }
            // A large APK copied, then streamed into the package manager: minutes at worst.
            done.await(5, TimeUnit.MINUTES)
        } catch (e: Exception) {
            return Outcome.Unavailable("CodeAssist Wireless Install could not be reached (${e.message})")
        } finally {
            if (linked) runCatching { binder.unlinkToDeath(death, 0) }
        }
        return result.get()
    }

    /**
     * 3.51.0 kept the adb key and pairing state in CodeAssist's own files. Pairing lives in the companion now,
     * so that copy is deleted once; a user who had paired pairs again in the companion.
     */
    fun deleteLegacyPairing(context: Context) {
        runCatching { File(context.filesDir, "adb").deleteRecursively() }
    }
}

/** The settings page's view of the companion; see [WirelessAdbPort]. */
internal class AndroidWirelessAdbPort(context: Context) : WirelessAdbPort {
    private val context = context.applicationContext

    /** Never waits: page listing may run on the main thread. Unknown yet means NOT_PAIRED, so the page shows. */
    override fun state(): WirelessAdbPort.State = when {
        !AdbCompanion.isInstalled(context) -> WirelessAdbPort.State.UNSUPPORTED
        AdbCompanion.status(context, waitMs = 0)?.getBoolean(AdbCompanionContract.STATUS_PAIRED) == true ->
            WirelessAdbPort.State.PAIRED
        else -> WirelessAdbPort.State.NOT_PAIRED
    }

    override fun readiness(): WirelessAdbPort.Readiness {
        val status = AdbCompanion.status(context)
        return WirelessAdbPort.Readiness(
            developerOptions = runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) == 1
            }.getOrDefault(false),
            wifi = onWifi(),
            wirelessDebugging = runCatching {
                Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled") == 1
            }.getOrNull(),
            notifications = status?.getBoolean(AdbCompanionContract.STATUS_NOTIFICATIONS, true) ?: true,
            pairing = status?.getString(AdbCompanionContract.STATUS_PAIRING)
                ?.let { runCatching { WirelessAdbPort.Pairing.valueOf(it) }.getOrNull() }
                ?: WirelessAdbPort.Pairing.IDLE,
            paired = status?.getBoolean(AdbCompanionContract.STATUS_PAIRED) == true,
        )
    }

    /** On any Wi-Fi network, internet or not: all Wireless debugging needs. */
    @Suppress("DEPRECATION")
    private fun onWifi(): Boolean = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }.getOrDefault(false)

    override fun openSystemScreen(screen: WirelessAdbPort.SystemScreen) {
        val intent = when (screen) {
            WirelessAdbPort.SystemScreen.ABOUT_PHONE -> Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
            WirelessAdbPort.SystemScreen.WIFI -> Intent(Settings.ACTION_WIFI_SETTINGS)
            WirelessAdbPort.SystemScreen.DEVELOPER_OPTIONS -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            // The companion posts the pairing notification, so it is the companion's permission that counts.
            WirelessAdbPort.SystemScreen.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, AdbCompanionContract.PACKAGE)
        }
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /**
     * The companion posts the code notification; CodeAssist, the app in the foreground, then opens Developer
     * options (a bound companion may not start activities).
     */
    override fun startPairing(): String {
        val s = AdbCompanion.service(context) ?: return BuiltInSettingsPages.WIRELESS_ADB_UNSUPPORTED
        return when (runCatching { s.startPairing() }.getOrDefault(AdbCompanionContract.PAIRING_UNSUPPORTED)) {
            AdbCompanionContract.PAIRING_STARTED -> {
                openSystemScreen(WirelessAdbPort.SystemScreen.DEVELOPER_OPTIONS)
                BuiltInSettingsPages.WIRELESS_ADB_PAIRING_STARTED
            }
            AdbCompanionContract.PAIRING_NEEDS_NOTIFICATIONS -> {
                openSystemScreen(WirelessAdbPort.SystemScreen.NOTIFICATIONS)
                BuiltInSettingsPages.WIRELESS_ADB_NEEDS_NOTIFICATIONS
            }
            else -> BuiltInSettingsPages.WIRELESS_ADB_UNSUPPORTED
        }
    }

    override fun forget(): String {
        AdbCompanion.service(context)?.let { runCatching { it.forget() } }
        return BuiltInSettingsPages.WIRELESS_ADB_FORGOTTEN
    }
}
