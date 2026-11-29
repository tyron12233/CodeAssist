package dev.ide.android.adb

import android.content.Context
import android.provider.Settings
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
 * A Run's install going through CodeAssist Wireless Install: the real [ApkInstallerImpl] handing the APK to the
 * companion app, which installs it over Wireless debugging. Opt-in: needs the companion installed and paired,
 * Wireless debugging on, and an installed app to reinstall (`installPackage` argument), whose APK stands in for
 * one this IDE built.
 */
@RunWith(AndroidJUnit4::class)
class WirelessAdbRunInstallTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun wirelessDebuggingOn(): Boolean? = runCatching {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled") == 1
    }.getOrNull()

    @Test
    fun runInstallsThroughTheCompanionWhenPaired() {
        val pkg = InstrumentationRegistry.getArguments().getString("installPackage")
        assumeTrue("no installPackage argument", pkg != null)
        assumeTrue("CodeAssist Wireless Install is not paired", AdbCompanion.isInstalled(context) && AdbCompanion.isPaired(context))
        assertEquals(true, wirelessDebuggingOn())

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

    /** With Wireless debugging switched off (argument `expectOff`), the companion gives up on it at once. */
    @Test
    fun wirelessDebuggingOffFallsBackAtOnce() {
        assumeTrue("no expectOff argument", InstrumentationRegistry.getArguments().getString("expectOff") == "true")
        assumeTrue("CodeAssist Wireless Install is not paired", AdbCompanion.isInstalled(context) && AdbCompanion.isPaired(context))
        assertEquals(false, wirelessDebuggingOn())
        val apk = File(context.cacheDir, "unused.apk").apply { writeBytes(ByteArray(16)) }
        val started = System.currentTimeMillis()
        val outcome = AdbCompanion.install(context, apk.toPath()) {}
        val took = System.currentTimeMillis() - started
        assertTrue("$outcome", outcome is AdbCompanion.Outcome.Unavailable && "off" in outcome.reason)
        // One IPC round trip and a 16-byte copy on top of the companion's own check.
        assertTrue("took $took ms", took < 1_500)
    }
}
