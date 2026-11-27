package dev.ide.adb

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.assertTrue

/**
 * Against a real adbd, opt-in: the protocol is only proven by the device's own implementation. Point it at an
 * emulator's Wireless debugging through `adb forward` and write `build/adb-real-device.properties` in this
 * module (a file, not environment variables: the configuration cache freezes a test task's environment) with:
 *
 * - `key`: where the client key lives (kept between runs, so pair once, connect many times)
 * - `pairPort` + `pairCode`: pair first (the "Pair device with pairing code" dialog)
 * - `connectPort`: the TLS port shown under "IP address & Port"
 * - `apk` (+ `apkPackage`), and `host` when not 127.0.0.1: an APK to stream-install
 */
class RealDeviceTest {
    private val props = java.util.Properties().apply {
        val f = Paths.get("build/adb-real-device.properties")
        if (Files.isRegularFile(f)) Files.newInputStream(f).use { load(it) }
    }

    private fun env(name: String): String? = props.getProperty(name)?.takeIf { it.isNotBlank() }

    @Test
    fun `pair, connect and install against a real device`() {
        val keyPath = env("key")
        assumeTrue(keyPath != null, "build/adb-real-device.properties has no key")
        val key = AdbKey.loadOrCreate(Paths.get(keyPath!!))
        val host = env("host") ?: "127.0.0.1"

        val pairPort = env("pairPort")
        if (pairPort != null) {
            val guid = AdbPairing.pair(host, pairPort.toInt(), env("pairCode")!!, key, "CodeAssist@test")
            println("paired with device $guid")
        }

        val connectPort = env("connectPort") ?: return
        AdbConnection.connect(host, connectPort.toInt(), key, "CodeAssist@test").use { conn ->
            println("banner: ${conn.banner}")
            val id = conn.exec("id")
            println("id: $id")
            assertTrue("uid=2000(shell)" in id, id)

            val apk = env("apk") ?: return
            val result = conn.install(Paths.get(apk).also { assertTrue(Files.isRegularFile(it)) })
            println("install: $result")
            assertTrue(result.startsWith("Success"), result)
            env("apkPackage")?.let { pkg ->
                val path = conn.exec("pm path $pkg")
                println("pm path: $path")
                assertTrue("package:" in path, path)
                println("installer: " + conn.exec("dumpsys package $pkg").lines().firstOrNull { "installerPackageName" in it }?.trim())
            }
        }
    }
}
