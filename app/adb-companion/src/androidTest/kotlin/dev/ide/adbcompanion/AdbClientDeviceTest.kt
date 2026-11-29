package dev.ide.adbcompanion

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ide.adb.AdbConnection
import dev.ide.adb.AdbKey
import dev.ide.adb.AdbPairing
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The adb client running as CodeAssist Wireless Install, on the device it installs onto: pairs with this device's
 * Wireless debugging, connects to its own adbd over loopback, and stream-installs an APK. Desktop tests prove the
 * protocol; this proves ART (its crypto providers, the dexed Bouncy Castle TLS) and that an app uid may reach adbd.
 *
 * Opt-in through instrumentation arguments: `connectPort` (Wireless debugging's TLS port), optionally
 * `pairPort` + `pairCode` (an open "Pair device with pairing code" dialog), and `installPackage`, an installed
 * app whose APK is copied and installed again.
 */
@RunWith(AndroidJUnit4::class)
class AdbClientDeviceTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val args get() = InstrumentationRegistry.getArguments()

    @Test
    fun pairConnectAndInstallOnThisDevice() {
        val connectPort = args.getString("connectPort")
        assumeTrue("no connectPort argument", connectPort != null)
        val key = AdbKey.loadOrCreate(File(context.filesDir, "adb-test/adbkey").toPath())

        args.getString("pairPort")?.let { pairPort ->
            val guid = AdbPairing.pair("127.0.0.1", pairPort.toInt(), args.getString("pairCode")!!, key, "CodeAssist@device-test")
            android.util.Log.i(TAG, "paired with $guid")
        }

        AdbConnection.connect("127.0.0.1", connectPort!!.toInt(), key, "CodeAssist@device-test").use { conn ->
            val id = conn.exec("id")
            android.util.Log.i(TAG, "id: $id")
            assertTrue(id, "uid=2000(shell)" in id)

            val pkg = args.getString("installPackage") ?: return
            val source = File(context.packageManager.getApplicationInfo(pkg, 0).sourceDir)
            val apk = File(context.cacheDir, "adb-test.apk")
            source.copyTo(apk, overwrite = true)
            val started = System.currentTimeMillis()
            val result = conn.install(apk.toPath(), listOf("-r", "-t", "-d", "--user", "current"))
            android.util.Log.i(TAG, "install: $result in ${System.currentTimeMillis() - started} ms")
            assertTrue(result, result.startsWith("Success"))
        }
    }

    private companion object {
        const val TAG = "adb-device-test"
    }
}
