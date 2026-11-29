package dev.ide.adbcompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Pairing, the way it has to happen on the phone itself: the six-digit code is only valid while the system's
 * "Pair device with pairing code" dialog is open, and opening any app's screen would close it. So the code goes
 * into a notification's reply field, typed from the shade over the dialog, and [PairingReplyReceiver] pairs
 * while the dialog is still up.
 *
 * CodeAssist starts this through [AdbCompanionService] and opens Developer options itself (it is the app in the
 * foreground; a bound companion may not start activities).
 */
internal object Pairing {
    /** How the current attempt is going: a `WirelessAdbPort.Pairing` name, which CodeAssist's guide shows. */
    @Volatile
    var phase: String = IDLE

    const val IDLE = "IDLE"
    const val WAITING_FOR_CODE = "WAITING_FOR_CODE"
    const val PAIRING = "PAIRING"
    const val FAILED = "FAILED"

    private const val CHANNEL_ID = "wireless_debugging"
    private const val NOTIFICATION_ID = 0x4adb
    internal const val ACTION_CODE = "dev.ide.adbcompanion.PAIRING_CODE"
    internal const val KEY_CODE = "code"

    fun notificationsEnabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true

    /** Posts the code-entry notification; answers an [AdbCompanionContract] PAIRING_* code. */
    fun start(context: Context): Int {
        if (!WirelessAdb.isSupported) return AdbCompanionContract.PAIRING_UNSUPPORTED
        if (!notificationsEnabled(context)) return AdbCompanionContract.PAIRING_NEEDS_NOTIFICATIONS
        post(context, "Pair with Wireless debugging", "Open Pair device with pairing code, then type the code here.", askForCode = true)
        phase = WAITING_FOR_CODE
        return AdbCompanionContract.PAIRING_STARTED
    }

    fun forget(context: Context) {
        WirelessAdb.forget(context)
        phase = IDLE
        cancel(context)
    }

    internal fun post(context: Context, title: String, text: String, askForCode: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Wireless debugging", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Pairing with this phone's Wireless debugging"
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
        if (intent.action != Pairing.ACTION_CODE) return
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Pairing.KEY_CODE)
            ?.toString()?.filter(Char::isDigit).orEmpty()
        val app = context.applicationContext
        if (code.length != 6) {
            Pairing.phase = Pairing.FAILED
            Pairing.post(app, "Pair with Wireless debugging", "The pairing code has six digits. Type it again.", askForCode = true)
            return
        }
        Pairing.post(app, "Pairing…", "Pairing with Wireless debugging.", askForCode = false)
        Pairing.phase = Pairing.PAIRING
        val pending = goAsync()
        Thread {
            try {
                WirelessAdb.pair(app, code)
                Pairing.phase = Pairing.IDLE
                Pairing.post(
                    app, "Paired with Wireless debugging",
                    "CodeAssist's Runs now install over Wireless debugging while it is on.", askForCode = false,
                )
            } catch (e: Exception) {
                Pairing.phase = Pairing.FAILED
                val why = (e.message ?: e.javaClass.simpleName).trim().trimEnd('.').replaceFirstChar(Char::uppercaseChar)
                Pairing.post(app, "Pairing failed", "$why. Type the code to try again.", askForCode = true)
            } finally {
                pending.finish()
            }
        }.apply { name = "adb-pair"; start() }
    }
}
