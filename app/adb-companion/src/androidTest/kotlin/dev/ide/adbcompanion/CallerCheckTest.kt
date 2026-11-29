package dev.ide.adbcompanion

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * An adb install needs no prompt, so the service must refuse every caller that is not CodeAssist. This test binds
 * it as the companion itself (a uid that is not com.tyron.code) and expects every call to be refused.
 */
@RunWith(AndroidJUnit4::class)
class CallerCheckTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun aCallerThatIsNotCodeAssistIsRefused() {
        val connected = CountDownLatch(1)
        var service: IAdbCompanion? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = IAdbCompanion.Stub.asInterface(binder)
                connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        val intent = Intent(AdbCompanionContract.ACTION_BIND).setPackage(context.packageName)
        assertTrue(context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
        try {
            assertTrue(connected.await(5, TimeUnit.SECONDS))
            assertNotNull(service)
            val s = service!!
            refused { s.contractVersion() }
            refused { s.status() }
            refused { s.startPairing() }
            refused { s.forget() }
        } finally {
            context.unbindService(connection)
        }
    }

    private fun refused(call: () -> Unit) {
        try {
            call()
            fail("the call was served to a caller that is not CodeAssist")
        } catch (expected: SecurityException) {
        }
    }
}
