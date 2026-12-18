package dev.ide.android

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ide.android.support.BuiltApks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections

/**
 * The RUN_APK hand-off against a real installer app on the device. Needs two apps installed first, else it is
 * skipped: `dev.stub.installer` (a test installer that reports what it received, then answers "installed" on a
 * tap or "cancelled" on Back) and `com.example.hello` (any app, whose APK is handed over and which is launched
 * after the stub reports success).
 */
@RunWith(AndroidJUnit4::class)
class ExternalInstallerDeviceTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val stub = "dev.stub.installer/dev.stub.installer.RunApkActivity"
    private val target = "com.example.hello"
    private lateinit var apk: File

    @Before
    fun setUp() {
        val pm = context.packageManager
        val source = runCatching { pm.getApplicationInfo(target, 0).sourceDir }.getOrNull()
        assumeTrue("install $target first", source != null)
        assumeTrue("install the stub installer first", runCatching { pm.getApplicationInfo("dev.stub.installer", 0) }.isSuccess)
        val dir = File(context.cacheDir, "external-installer-test").apply { deleteRecursively(); mkdirs() }
        BuiltApks.init(File(dir, "ledger").toPath())
        apk = File(dir, "app-debug.apk")
        File(source!!).copyTo(apk, overwrite = true)
        BuiltApks.record(apk.toPath())
        shell("am force-stop $target")
        shell("am force-stop dev.stub.installer")
    }

    /** A tap in the middle of the screen, where the stub's one full-screen button is. */
    /** The stub reports from onCreate, before its window is drawn: wait until it is on screen. */
    private fun awaitStubOnScreen() {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && "dev.stub.installer" !in topActivity()) Thread.sleep(200)
        Thread.sleep(500)
    }

    private fun tapCentre() {
        awaitStubOnScreen()
        val size = Regex("""(\d+)x(\d+)""").findAll(shell("wm size")).last()
        val (w, h) = size.destructured
        val x = w.toFloat() / 2
        val y = h.toFloat() / 2
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val down = android.os.SystemClock.uptimeMillis()
        for ((action, time) in listOf(android.view.MotionEvent.ACTION_DOWN to down, android.view.MotionEvent.ACTION_UP to down + 50)) {
            val event = android.view.MotionEvent.obtain(down, time, action, x, y, 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            automation.injectInputEvent(event, true)
            event.recycle()
        }
    }

    private fun topActivity(): String =
        shell("dumpsys activity activities").lineSequence().firstOrNull { "topResumedActivity" in it }.orEmpty()

    private fun shell(command: String): String {
        val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes().decodeToString() }
    }

    private fun waitFor(log: List<String>, timeoutMs: Long = 15_000, test: (String) -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (synchronized(log) { log.any(test) }) return true
            Thread.sleep(200)
        }
        return false
    }

    @Test
    fun theInstallerGetsTheApkAndItsSuccessLaunchesTheApp() {
        val log = Collections.synchronizedList(ArrayList<String>())
        val installer = ApkInstallerImpl(context, installWith = { stub })
        val started = runBlocking { installer.installAndLaunch(apk.toPath(), target) { log += it } }

        assertTrue(log.toString(), started)
        assertTrue(log.toString(), log.any { it.startsWith("Handed app-debug.apk to Stub Installer") })
        // The stub read the shared file through the grant, all of it, and saw CodeAssist as the request's creator.
        assertTrue(log.toString(), waitFor(log) { it.startsWith("stub: v1 pkg=$target bytes=${apk.length()} ") && it.endsWith("creator=${context.packageName}") })

        // Tapped until it answers: a tap while the window is still opening is dropped.
        var installed = false
        for (attempt in 1..6) {
            tapCentre()
            installed = waitFor(log, timeoutMs = 2_000) { it == "Installed $target." }
            if (installed) break
        }
        assertTrue(log.toString(), installed)
        val deadline = System.currentTimeMillis() + 15_000
        var running = false
        while (!running && System.currentTimeMillis() < deadline) {
            running = shell("pidof $target").isNotBlank()
            if (!running) Thread.sleep(300)
        }
        assertTrue("the app was launched after the installer reported success\n$log", running)
    }

    /**
     * Opt-in, against a real installer app: `-e realInstaller <component>` (CodeAssist Wireless Install with a route
     * set up). The app is uninstalled first, so only a real install brings it back.
     */
    @Test
    fun aRealInstallerInstallsTheAppAndItLaunches() {
        val real = InstrumentationRegistry.getArguments().getString("realInstaller")
        assumeTrue("pass -e realInstaller <component>", real != null)
        shell("pm uninstall $target")
        assertTrue(shell("pm path $target").isBlank())
        val log = Collections.synchronizedList(ArrayList<String>())
        val installer = ApkInstallerImpl(context, installWith = { real })
        val started = runBlocking { installer.installAndLaunch(apk.toPath(), target) { log += it } }

        assertTrue(log.toString(), started)
        assertTrue(log.toString(), waitFor(log, timeoutMs = 60_000) { it == "Installed $target." })
        assertTrue(shell("pm path $target").isNotBlank())
        val deadline = System.currentTimeMillis() + 15_000
        var running = false
        while (!running && System.currentTimeMillis() < deadline) {
            running = shell("pidof $target").isNotBlank()
            if (!running) Thread.sleep(300)
        }
        assertTrue("launched after the install\n$log", running)
        android.util.Log.i("ExternalInstallerTest", log.joinToString(" | "))
    }

    @Test
    fun backingOutOfTheInstallerEndsTheRunAsCancelled() {
        val log = Collections.synchronizedList(ArrayList<String>())
        val installer = ApkInstallerImpl(context, installWith = { stub })
        runBlocking { installer.installAndLaunch(apk.toPath(), target) { log += it } }
        assertTrue(log.toString(), waitFor(log) { it.startsWith("stub: v1") })

        // Pressed until it answers: Back while the window is still opening is dropped.
        var cancelled = false
        for (attempt in 1..6) {
            awaitStubOnScreen()
            shell("input keyevent KEYCODE_BACK")
            cancelled = waitFor(log, timeoutMs = 2_000) { it == "The install was cancelled in Stub Installer." }
            if (cancelled) break
        }
        assertTrue(log.toString(), cancelled)
        Thread.sleep(1_000)
        assertTrue("nothing was launched\n$log", shell("pidof $target").isBlank())
    }

    @Test
    fun aChoiceWhoseAppIsGoneFallsBackToTheSystemInstaller() {
        val log = Collections.synchronizedList(ArrayList<String>())
        val installer = ApkInstallerImpl(context, installWith = { "com.example.gone/.Installer" })
        runBlocking { installer.installAndLaunch(apk.toPath(), target) { log += it } }
        assertTrue(log.toString(), log.any { "not installed any more" in it })
        assertTrue(log.toString(), log.none { it.startsWith("Handed") })
        // The system installer's confirmation may be up now; leave it.
        shell("input keyevent KEYCODE_BACK")
    }

    @Test
    fun anApkTheBuildDidNotRecordIsNeverHandedOver() {
        val log = Collections.synchronizedList(ArrayList<String>())
        val stray = File(apk.parentFile, "downloaded.apk").apply { apk.copyTo(this, overwrite = true) }
        val installer = ApkInstallerImpl(context, installWith = { stub })
        val started = runBlocking { installer.installAndLaunch(stray.toPath(), target) { log += it } }
        assertTrue(log.toString(), !started && log.none { it.startsWith("Handed") })
    }
}
