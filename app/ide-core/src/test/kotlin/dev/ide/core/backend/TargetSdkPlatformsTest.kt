package dev.ide.core.backend

import dev.ide.android.support.AndroidApiLevels
import dev.ide.ui.backend.UiSdkPackage
import dev.ide.ui.backend.UiSdkPlatform
import dev.ide.ui.backend.UiTemplateParam
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * The new-project Target SDK stopped at the level the IDE ships a platform for, whatever was installed: a user
 * with Android SDK Platform 37 on the device could not start an app that targets it. The levels past the
 * bundled one now come from the platforms there are, installed or still to download.
 */
class TargetSdkPlatformsTest {

    private val latest = AndroidApiLevels.LATEST

    /** The picker as the templates give it: the fixed levels, newest picked. */
    private val target = AndroidApiLevels.TARGET_SDK_LEVELS.map { UiTemplateParam.Choice.Option(it.api.toString(), it.label) }
        .let { UiTemplateParam.Choice(AndroidApiLevels.TARGET_SDK_PARAMETER, "Target SDK", it, it.lastIndex) }

    private fun pkg(level: Int) = UiSdkPackage(
        "platforms;android-$level", "Android SDK Platform $level", "PLATFORMS", 68L shl 20,
        installed = false, installable = true, license = "android-sdk-license", licenseAccepted = false,
    )

    private fun installed(level: Int) = UiSdkPlatform(level, installed = true)
    private fun downloadable(level: Int) = UiSdkPlatform(level, installed = false, download = pkg(level))

    @Test
    fun anInstalledNewerPlatformIsOfferedAndBecomesTheDefault() {
        val out = targetSdkWithPlatforms(target, listOf(installed(latest), installed(latest + 1)))

        val added = out.options.last()
        assertEquals((latest + 1).toString(), added.value)
        assertEquals(AndroidApiLevels.label(latest + 1), added.label)
        assertNull(added.download, "installed: nothing to fetch")
        assertEquals(out.options.lastIndex, out.defaultIndex, "a new app targets the newest level it can build against")
        assertEquals(target.options, out.options.dropLast(1), "the fixed levels are all still there, in order")
    }

    @Test
    fun aNewerPlatformThatCanBeDownloadedIsOfferedWithItsDownloadAndIsNotTheDefault() {
        val out = targetSdkWithPlatforms(target, listOf(downloadable(latest + 1)))

        val added = out.options.last()
        assertEquals((latest + 1).toString(), added.value)
        assertEquals("platforms;android-${latest + 1}", added.download?.path)
        assertEquals(latest.toString(), out.options[out.defaultIndex].value, "a download is the user's choice, never the default")
    }

    @Test
    fun severalNewerLevelsComeInOrderWithTheNewestInstalledOneAsTheDefault() {
        val out = targetSdkWithPlatforms(target, listOf(downloadable(latest + 3), installed(latest + 2), downloadable(latest + 1)))

        assertEquals(listOf(latest + 1, latest + 2, latest + 3).map { it.toString() }, out.options.takeLast(3).map { it.value })
        assertEquals((latest + 2).toString(), out.options[out.defaultIndex].value)
    }

    @Test
    fun olderPlatformsAddNothing() {
        // Installed or not, a level at or below the bundled one is already in the list or deliberately left out
        // of it, and the module compiles against the bundled platform either way.
        val out = targetSdkWithPlatforms(target, listOf(installed(29), downloadable(31), installed(latest)))

        assertSame(target, out)
    }

    @Test
    fun aLevelThereIsNothingToBuildAgainstIsNotOffered() {
        // Known to the repository but with no archive for this host: neither installed nor downloadable.
        val out = targetSdkWithPlatforms(target, listOf(UiSdkPlatform(latest + 1, installed = false, download = null)))

        assertSame(target, out)
    }
}
