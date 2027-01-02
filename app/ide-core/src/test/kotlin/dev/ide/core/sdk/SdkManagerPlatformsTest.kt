package dev.ide.core.sdk

import dev.ide.android.support.tools.SdkNetFetcher
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [SdkManagerService.platforms]: the API levels there is a platform for, which is what the new-project Target
 * SDK and Module Settings' "download this platform" both read.
 */
class SdkManagerPlatformsTest {

    private fun remote(path: String, archive: String, size: Long) = """
        <remotePackage path="$path">
          <revision><major>1</major></revision>
          <display-name>Android SDK Platform ${path.substringAfter("android-")}</display-name>
          <uses-license ref="android-sdk-license"/>
          <archives><archive><complete><size>$size</size><checksum>0</checksum><url>$archive</url></complete></archive></archives>
        </remotePackage>
    """.trimIndent()

    private val manifest = """
        <sdk:sdk-repository xmlns:sdk="http://schemas.android.com/sdk/android/repo/repository2/01">
          <license id="android-sdk-license" type="text">Terms</license>
          ${remote("platforms;android-35", "platform-35_r02.zip", 50L shl 20)}
          ${remote("platforms;android-37.2", "platform-37.2_r01.zip", 70L shl 20)}
          ${remote("platforms;android-37", "platform-37_r01.zip", 68L shl 20)}
          ${remote("platforms;android-37.1", "platform-37.1_r01.zip", 69L shl 20)}
          ${remote("sources;android-37", "sources-37_r01.zip", 40L shl 20)}
        </sdk:sdk-repository>
    """.trimIndent()

    private fun fetcher(online: Boolean) = object : SdkNetFetcher {
        var asked = 0
        override fun fetchText(url: String): String? { asked++; return if (online) manifest else null }
        override fun download(url: String, dest: Path, onProgress: (Long, Long) -> Unit): Boolean = false
    }

    /**
     * A workspace whose `local.properties` names an SDK of its own with [levels] installed. Named there so the
     * service never looks at (and the test never writes into) the SDK of whoever runs the tests.
     */
    private fun withService(online: Boolean, vararg levels: String, body: (SdkManagerService, fetchCount: () -> Int) -> Unit) {
        val root = Files.createTempDirectory("sdkplatforms")
        val sdk = Files.createDirectories(root.resolve("sdk").resolve("platforms")).parent
        Files.write(root.resolve("local.properties"), "sdk.dir=${sdk.toString().replace('\\', '/')}\n".toByteArray())
        val net = fetcher(online)
        val service = SdkManagerService(root, net)
        try {
            assertEquals(sdk, service.androidSdkRoot(), "the test's own SDK, not the machine's")
            levels.forEach { level ->
                val dir = Files.createDirectories(sdk.resolve("platforms").resolve("android-$level"))
                Files.write(dir.resolve("android.jar"), byteArrayOf(0x50, 0x4b))
            }
            body(service) { net.asked }
        } finally {
            service.dispose()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun installedAndDownloadablePlatformsAreListedByLevel() = withService(online = true, "36") { service, _ ->
        val platforms = runBlocking { service.platforms() }

        assertEquals(listOf(35, 36, 37), platforms.map { it.level })
        val installed = platforms.first { it.level == 36 }
        assertTrue(installed.installed)
        assertNull(installed.download, "nothing to fetch for a platform that is there")

        val toFetch = platforms.first { it.level == 37 }
        assertEquals(false, toFetch.installed)
        // Three packages hold API 37; the plain one is the platform, the dotted ones its later revisions.
        assertEquals("platforms;android-37", toFetch.download?.path)
        assertEquals(68L shl 20, toFetch.download?.sizeBytes)
        assertEquals("android-sdk-license", toFetch.download?.license)
        assertEquals(false, toFetch.download?.licenseAccepted, "nobody accepted the license yet")
    }

    @Test
    fun anAcceptedLicenseShowsOnThePackage() = withService(online = true) { service, _ ->
        runBlocking {
            service.platforms() // reads the repository, and with it the license text
            service.acceptLicense("android-sdk-license")
            assertEquals(true, service.platforms().first { it.level == 37 }.download?.licenseAccepted)
        }
    }

    @Test
    fun anInstalledPlatformIsNotOfferedAsADownload() = withService(online = true, "37") { service, _ ->
        val platform = runBlocking { service.platforms() }.first { it.level == 37 }

        assertTrue(platform.installed)
        assertNull(platform.download)
    }

    @Test
    fun offlineTheInstalledPlatformsAreStillListed() = withService(online = false, "36", "37.2") { service, _ ->
        val platforms = runBlocking { service.platforms() }

        assertEquals(listOf(36, 37), platforms.map { it.level })
        assertTrue(platforms.all { it.installed && it.download == null })
    }

    @Test
    fun theRepositoryIsAskedOnceASession() = withService(online = true) { service, fetchCount ->
        runBlocking { service.platforms(); service.platforms() }

        assertEquals(1, fetchCount())
    }
}
