package dev.ide.android.adb

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ide.adbcompanion.AdbCompanionContract
import dev.ide.core.WirelessAdbPort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * CodeAssist reaching CodeAssist Wireless Install over the AIDL contract: the binding, the companion's check that
 * the caller is CodeAssist (this debug build is signed with the debug key a debug companion accepts), and the
 * settings page showing only while the companion is installed. Runs where the debug companion is installed
 * (`./gradlew :adb-companion:installDebug`), skips elsewhere.
 */
@RunWith(AndroidJUnit4::class)
class AdbCompanionBridgeTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun bindsTheCompanionAndReadsItsStatus() {
        assumeTrue("CodeAssist Wireless Install is not installed", AdbCompanion.isInstalled(context))
        val service = AdbCompanion.service(context)
        assertNotNull("the companion did not bind, or refused this build", service)
        assertEquals(AdbCompanionContract.VERSION, service!!.contractVersion())
        val status = service.status()
        assertTrue(status.getBoolean(AdbCompanionContract.STATUS_SUPPORTED))
        assertNotNull(status.getString(AdbCompanionContract.STATUS_PAIRING))
    }

    /**
     * The whole handoff short of adb itself: the APK crosses to the companion as a file descriptor, the companion
     * copies it and answers through the callback. Unpaired, that answer is a prompt "not paired"; a timeout or a
     * SecurityException here means the handoff is broken.
     */
    @Test
    fun anInstallHandsTheApkOverAndHearsBack() {
        assumeTrue("CodeAssist Wireless Install is not installed", AdbCompanion.isInstalled(context))
        assumeTrue("the companion is paired: this checks the unpaired answer", !AdbCompanion.isPaired(context))
        // Small on purpose: unpaired, the companion answers before adb would ever read it.
        val apk = java.io.File(context.cacheDir, "handoff-test.apk").apply { writeBytes(ByteArray(64 * 1024) { it.toByte() }) }
        val started = System.currentTimeMillis()
        val outcome = AdbCompanion.install(context, apk.toPath()) {}
        val took = System.currentTimeMillis() - started
        assertTrue("$outcome", outcome is AdbCompanion.Outcome.Unavailable && "not paired" in outcome.reason)
        assertTrue("took $took ms", took < 15_000)
    }

    @Test
    fun thePageIsListedOnlyWithTheCompanion() {
        val state = AndroidWirelessAdbPort(context).state()
        if (AdbCompanion.isInstalled(context)) assertNotEquals(WirelessAdbPort.State.UNSUPPORTED, state)
        else assertEquals(WirelessAdbPort.State.UNSUPPORTED, state)
    }
}
