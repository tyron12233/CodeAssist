package dev.ide.android

import android.os.Binder
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel

/**
 * Stands between another process and a callback of ours: give the other process this, not the callback.
 *
 * A binder handed to another process stays reachable here for as long as that process holds its end, which is
 * until it happens to collect it: long after an unbind, for an idle process. [close] cuts the callback off, so
 * only this object stays behind instead of whatever the callback leads to (for the build daemon's, the project's
 * whole engine). Calls that still arrive after it are dropped.
 */
internal class CallbackRelay(@Volatile private var target: IBinder?) : Binder() {
    fun close() {
        target = null
    }

    /**
     * Never a local implementation: whoever wraps this with `Stub.asInterface` is to get the proxy, whose calls
     * come through [onTransact].
     *
     * Answered here and not left to [Binder], which before Android 9 compares the descriptor it is asked for
     * with its own without checking that it has one, and this has none. `asInterface` threw there, under a
     * `runCatching`, so the other process was never given the callback and everything it sent back was lost:
     * on Android 8 a build stayed at "Starting" until the watchdog gave up on it.
     */
    override fun queryLocalInterface(descriptor: String): IInterface? = null

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean =
        target?.transact(code, data, reply, flags) ?: true
}
