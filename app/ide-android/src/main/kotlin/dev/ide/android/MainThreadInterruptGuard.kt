package dev.ide.android

import android.os.Looper
import android.os.MessageQueue
import dev.ide.platform.log.Log

/**
 * Clears a stray interrupt on the main thread whenever its queue goes idle, and reports that it found one.
 *
 * Nothing in the app means to interrupt the main thread, but in 3.51.2 something left its interrupt flag set:
 * the next `runBlocking` there (compose-resources' first `stringResource` read, in the editor's symbol bar)
 * threw InterruptedException and took the app down. The flag outlives whatever set it, so any later blocking
 * call on main is a crash waiting to happen. Checking it clears it. The report carries the screen trail, which
 * is the only lead to the source; it is a plain ERROR log, so analytics counts it as `error_logged`.
 *
 * An idle handler costs nothing between frames and schedules no work of its own (a frame callback would keep
 * vsync running). It does not catch a flag set and tripped over within one busy stretch of the queue.
 */
internal object MainThreadInterruptGuard : MessageQueue.IdleHandler {
    private val log = Log.logger("ide.main-interrupt")
    private var installed = false
    private var reported = false

    /** Idempotent: every Activity created in the process calls it. Main thread only. */
    fun install() {
        if (installed || Looper.myLooper() != Looper.getMainLooper()) return
        installed = true
        Looper.myQueue().addIdleHandler(this)
    }

    override fun queueIdle(): Boolean {
        if (Thread.interrupted() && !reported) {
            reported = true // once per process: the source is the question, not the count
            log.error("main thread was left interrupted; cleared", StrayMainInterrupt())
        }
        return true
    }

    /** What the report is filed under, so these group apart from real InterruptedExceptions. */
    private class StrayMainInterrupt : IllegalStateException("main thread interrupt flag was set")
}
