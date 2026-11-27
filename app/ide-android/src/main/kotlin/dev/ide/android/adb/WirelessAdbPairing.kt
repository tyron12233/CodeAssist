package dev.ide.android.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import dev.ide.core.WirelessAdbPort
import dev.ide.core.settings.BuiltInSettingsPages

/**
 * Pairing, the way it has to happen on the phone itself: the six-digit code is only valid while the system's
 * "Pair device with pairing code" dialog is open, and opening our own screen would close it. So the code goes
 * into a notification's reply field, typed from the shade over the dialog, and [PairingReplyReceiver] pairs
 * while the dialog is still up.
 */
internal object WirelessAdbPairing {
    /** How the current pairing attempt is going, for the guide; the receiver runs in the IDE's own process. */
    @Volatile
    var phase: WirelessAdbPort.Pairing = WirelessAdbPort.Pairing.IDLE

    private const val CHANNEL_ID = "wireless_debugging"
    private const val NOTIFICATION_ID = 0x4adb
    internal const val ACTION_CODE = "dev.ide.android.adb.PAIRING_CODE"
    internal const val KEY_CODE = "code"

    /** Posts the code-entry notification and opens Developer options. Returns a settings-page status line. */
    fun start(context: Context): String {
        if (!WirelessAdb.isSupported) return BuiltInSettingsPages.WIRELESS_ADB_UNSUPPORTED
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            return BuiltInSettingsPages.WIRELESS_ADB_NEEDS_NOTIFICATIONS
        }
        post(context, "Pair with Wireless debugging", "Open Pair device with pairing code, then type the code here.", askForCode = true)
        phase = WirelessAdbPort.Pairing.WAITING_FOR_CODE
        open(context, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        return BuiltInSettingsPages.WIRELESS_ADB_PAIRING_STARTED
    }

    fun open(context: Context, action: String) {
        runCatching { context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    internal fun post(context: Context, title: String, text: String, askForCode: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Wireless debugging", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Pairing CodeAssist with this phone's Wireless debugging"
                },
            )
        }
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
        if (askForCode) {
            val input = RemoteInput.Builder(KEY_CODE).setLabel("Pairing code").build()
            // Mutable: the system fills the typed code into this intent.
            val reply = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, PairingReplyReceiver::class.java).setAction(ACTION_CODE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(null, "Enter code", reply).addRemoteInput(input).build(),
            ).setOngoing(true)
        } else {
            builder.setAutoCancel(true)
        }
        runCatching { manager.notify(NOTIFICATION_ID, builder.build()) }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }
}

/** Receives the code typed into the pairing notification and pairs while the system dialog is still open. */
class PairingReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WirelessAdbPairing.ACTION_CODE) return
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(WirelessAdbPairing.KEY_CODE)
            ?.toString()?.filter(Char::isDigit).orEmpty()
        val app = context.applicationContext
        if (code.length != 6) {
            WirelessAdbPairing.phase = WirelessAdbPort.Pairing.FAILED
            WirelessAdbPairing.post(app, "Pair with Wireless debugging", "The pairing code has six digits. Type it again.", askForCode = true)
            return
        }
        WirelessAdbPairing.post(app, "Pairing…", "Pairing with Wireless debugging.", askForCode = false)
        WirelessAdbPairing.phase = WirelessAdbPort.Pairing.PAIRING
        val pending = goAsync()
        Thread {
            try {
                WirelessAdb.pair(app, code)
                WirelessAdbPairing.phase = WirelessAdbPort.Pairing.IDLE
                WirelessAdbPairing.post(
                    app, "Paired with Wireless debugging",
                    "Runs now install over Wireless debugging while it is on.", askForCode = false,
                )
            } catch (e: Exception) {
                WirelessAdbPairing.phase = WirelessAdbPort.Pairing.FAILED
                val why = (e.message ?: e.javaClass.simpleName).trim().trimEnd('.').replaceFirstChar(Char::uppercaseChar)
                WirelessAdbPairing.post(app, "Pairing failed", "$why. Type the code to try again.", askForCode = true)
            } finally {
                pending.finish()
            }
        }.apply { name = "adb-pair"; start() }
    }
}

/** The settings page's view of [WirelessAdb]; see [WirelessAdbPort]. */
internal class AndroidWirelessAdbPort(context: Context) : WirelessAdbPort {
    private val context = context.applicationContext

    override fun state(): WirelessAdbPort.State = when {
        !WirelessAdb.isSupported -> WirelessAdbPort.State.UNSUPPORTED
        WirelessAdb.isPaired(context) -> WirelessAdbPort.State.PAIRED
        else -> WirelessAdbPort.State.NOT_PAIRED
    }

    override fun readiness(): WirelessAdbPort.Readiness = WirelessAdbPort.Readiness(
        developerOptions = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) == 1
        }.getOrDefault(false),
        wifi = onWifi(),
        wirelessDebugging = WirelessAdb.wirelessDebuggingOn(context),
        notifications = NotificationManagerCompat.from(context).areNotificationsEnabled(),
        pairing = WirelessAdbPairing.phase,
        paired = WirelessAdb.isPaired(context),
    )

    /** On any Wi-Fi network, internet or not: all Wireless debugging needs. */
    @Suppress("DEPRECATION")
    private fun onWifi(): Boolean = runCatching {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }.getOrDefault(false)

    override fun openSystemScreen(screen: WirelessAdbPort.SystemScreen) = WirelessAdbPairing.open(
        context,
        when (screen) {
            WirelessAdbPort.SystemScreen.ABOUT_PHONE -> Settings.ACTION_DEVICE_INFO_SETTINGS
            WirelessAdbPort.SystemScreen.WIFI -> Settings.ACTION_WIFI_SETTINGS
            WirelessAdbPort.SystemScreen.DEVELOPER_OPTIONS -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
        },
    )

    override fun startPairing(): String = WirelessAdbPairing.start(context)

    override fun forget(): String {
        WirelessAdb.forget(context)
        WirelessAdbPairing.phase = WirelessAdbPort.Pairing.IDLE
        WirelessAdbPairing.cancel(context)
        return BuiltInSettingsPages.WIRELESS_ADB_FORGOTTEN
    }
}
