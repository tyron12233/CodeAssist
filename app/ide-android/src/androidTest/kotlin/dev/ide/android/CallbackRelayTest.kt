// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.android

import android.os.Binder
import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.ide.android.daemon.IBuildCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [CallbackRelay] against the device's own [Binder].
 *
 * On a device because the behaviour under test is the platform's: what a `Binder` with no interface attached
 * answers when asked for one changed in Android 9, and a JVM test has no `Binder` at all. On Android 8 the
 * question threw, the registration it was part of was dropped, and the build process had nobody to report to.
 */
@RunWith(AndroidJUnit4::class)
class CallbackRelayTest {

    /** Counts the calls that reach it, as the real callback's stub would receive them. */
    private class Target : Binder() {
        val codes = ArrayList<Int>()
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            codes += code
            return true
        }
    }

    @Test
    fun aRelayHasNoLocalInterfaceOnAnyAndroidVersion() {
        assertNull(CallbackRelay(Target()).queryLocalInterface(IBuildCallback.DESCRIPTOR))
    }

    @Test
    fun aRelayWrappedAsItsInterfaceForwardsCallsUntilItIsClosed() {
        val target = Target()
        val relay = CallbackRelay(target)

        // What every client does before handing the relay to the other process.
        val callback = IBuildCallback.Stub.asInterface(relay)
        callback.onLog("Build process: loading project…")
        callback.onOpened(1, true, null)
        assertEquals(2, target.codes.size)

        relay.close()
        callback.onLog("late")
        assertEquals("a call after close is dropped", 2, target.codes.size)
    }
}
