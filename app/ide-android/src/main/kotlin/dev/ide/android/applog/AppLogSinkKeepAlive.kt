package dev.ide.android.applog

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder

/**
 * Keeps [AppLogSinkService] created while a project watches for app logs.
 *
 * The bridge inside a user's app binds the sink without `BIND_AUTO_CREATE`, so it never cold-starts the IDE (see
 * `IdeLogBridge.bindToIde`). Its binding attaches only while the service exists, and this binding from the IDE's
 * own process is what makes it exist. The service is in this process, so the bind costs no process start.
 *
 * The Intent names the component and carries NO action. Android calls `onBind`/`onUnbind` once per distinct
 * Intent, so if this bind used the bridge's action, `onUnbind` would never run for the bridge while the IDE stays
 * bound, and the Logcat tab would keep showing a dead app as connected.
 */
class AppLogSinkKeepAlive(context: Context) {
    private val appContext = context.applicationContext
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
        override fun onServiceDisconnected(name: ComponentName?) = Unit
    }

    /** Hold the sink created ([keep] true) or release it. Idempotent. */
    @Synchronized
    fun set(keep: Boolean) {
        if (keep == bound) return
        if (keep) {
            bound = runCatching {
                appContext.bindService(Intent(appContext, AppLogSinkService::class.java), connection, Context.BIND_AUTO_CREATE)
            }.getOrDefault(false)
        } else {
            runCatching { appContext.unbindService(connection) }
            bound = false
        }
    }
}
