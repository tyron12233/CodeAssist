package dev.ide.android.adb

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ide.android.ApkInstallerImpl
import dev.ide.android.support.BuiltApks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections

/**
 * A Run's install going through Wireless debugging: the real [ApkInstallerImpl], with the pairing the IDE made
 * through its settings page (`files/adb`). Opt-in: needs that pairing, Wireless debugging on, and an installed
 * app to reinstall (`installPackage` argument), whose APK stands in for one this IDE built.
 */
@RunWith(AndroidJUnit4::class)
class WirelessAdbRunInstallTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun runInstallsOverWirelessDebuggingWhenPaired() {
        val pkg = InstrumentationRegistry.getArguments().getString("installPackage")
        assumeTrue("no installPackage argument", pkg != null)
        assumeTrue("not paired with Wireless debugging", WirelessAdb.isPaired(context))
        // The fast "is it off?" check depends on this app being allowed to read the setting.
        assertEquals(true, WirelessAdb.wirelessDebuggingOn(context))

        val apk = File(context.cacheDir, "run-install-test.apk")
        File(context.packageManager.getApplicationInfo(pkg!!, 0).sourceDir).copyTo(apk, overwrite = true)
        BuiltApks.init(File(context.noBackupFilesDir, "built-apks").toPath())
        BuiltApks.record(apk.toPath())

        val lines = Collections.synchronizedList(ArrayList<String>())
        val ok = runBlocking { ApkInstallerImpl(context).installAndLaunch(apk.toPath(), pkg, lines::add) }
        lines.forEach { android.util.Log.i("adb-run-test", it) }
        assertTrue(lines.toString(), ok)
        assertTrue(lines.toString(), lines.any { "over Wireless debugging" in it })
        assertTrue(lines.toString(), lines.any { it == "Installed $pkg." })
    }

    /** With Wireless debugging switched off (argument `expectOff`), a Run gives up on it at once. */
    @Test
    fun wirelessDebuggingOffFallsBackAtOnce() {
        assumeTrue("no expectOff argument", InstrumentationRegistry.getArguments().getString("expectOff") == "true")
        assumeTrue("not paired with Wireless debugging", WirelessAdb.isPaired(context))
        assertEquals(false, WirelessAdb.wirelessDebuggingOn(context))
        val started = System.currentTimeMillis()
        val outcome = WirelessAdb.install(context, File(context.cacheDir, "unused.apk").toPath()) {}
        val took = System.currentTimeMillis() - started
        assertTrue("$outcome", outcome is WirelessAdb.Outcome.Unavailable && "off" in outcome.reason)
        assertTrue("took $took ms", took < 500)
    }
}
