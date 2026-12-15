package dev.ide.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import dev.ide.core.NotificationPresenter
import dev.ide.ui.backend.UiNotification
import dev.ide.ui.backend.UiNotificationKind

/**
 * Raises an OS notification for the ones worth interrupting the user over.
 *
 * Not every in-app notification earns a tray entry. A lesson milestone or a store update can wait until
 * the app is opened; a finished review or a failed build is news the user is waiting on. Deciding here
 * rather than in the engine is deliberate: what counts as interrupting is a platform question, and the
 * desktop build answers it differently by having no presenter at all.
 *
 * Everything is best-effort. Notifications can be denied (POST_NOTIFICATIONS on API 33+), disabled per
 * channel, or unavailable, and none of that may affect the operation that posted the notification.
 */
internal class AndroidNotificationPresenter(private val context: Context) : NotificationPresenter {

    override fun present(notification: UiNotification) {
        if (!notification.kind.deservesTray()) return
        post(notification)
    }

    /**
     * Raise the tray entry whatever the notification's kind, for a caller that has already decided it is worth
     * one (a reminder to come back is the app's own message, and the tray is the only place it can be seen).
     * True when the system took it.
     */
    fun post(notification: UiNotification, channel: TrayChannel = TrayChannel.UPDATES): Boolean {
        // Denied or switched off in system settings: the in-app list still has it, so there is nothing to
        // recover from and nothing to tell the user.
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false

        return runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return false
            if (manager.getNotificationChannel(channel.id) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(channel.id, channel.title, NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = channel.description
                    },
                )
            }
            val tag = notification.key ?: notification.id
            // Carries what the notification is about, so the tap opens it rather than just the app. One request
            // code per tray entry, and UPDATE_CURRENT: PendingIntents that differ only in extras are the same
            // PendingIntent to the system, so a shared code would hand every entry the first one's target.
            val open = PendingIntent.getActivity(
                context,
                tag.hashCode(),
                NotificationTargets.openIntent(context, notification.target),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val built = Notification.Builder(context, channel.id)
                .setContentTitle(notification.title)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setAutoCancel(true)
                .apply {
                    notification.body?.let {
                        setContentText(it)
                        // Bodies are review notes and error messages, which are routinely longer than one
                        // line; collapsing them to an ellipsis would hide the actionable part.
                        style = Notification.BigTextStyle().bigText(it)
                    }
                    setContentIntent(open)
                }
                .build()
            // Keyed notifications replace their tray entry too, for the same reason they replace in the
            // list: it is one fact, not a stream of them.
            manager.notify(tag, TRAY_ID, built)
            true
        }.getOrDefault(false)
    }

    private fun UiNotificationKind.deservesTray(): Boolean = when (this) {
        // Something the user is waiting on someone else for.
        UiNotificationKind.STORE_SUBMISSION -> true
        // Work that was running when they left.
        UiNotificationKind.BUILD, UiNotificationKind.AGENT -> true
        // A download the user started and may have walked away from; the banner is how they learn it is ready.
        UiNotificationKind.STORE_INSTALL -> true
        // These can wait for the next launch.
        UiNotificationKind.STORE_UPDATE, UiNotificationKind.LEARN, UiNotificationKind.SYSTEM -> false
    }

    /**
     * The system channels the app posts to. Separate channels are what let someone silence one kind in the
     * system settings without losing the others; a channel's id is permanent once created.
     */
    enum class TrayChannel(val id: String, val title: String, val description: String) {
        UPDATES("codeassist.updates", "Updates", "Store reviews, project updates and finished work"),
        DAILY_CHALLENGE("codeassist.daily", "Daily challenge", "Today's coding challenge, and a reminder before it closes"),
    }

    internal companion object {

        /** One id per tag; the tag is what distinguishes entries, so this is a constant. */
        const val TRAY_ID = 4201
    }
}
