package dev.ide.desktop.plugins

import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.OutputMode
import com.android.tools.r8.origin.Origin
import dev.ide.plugin.Plugin
import dev.ide.plugin.PluginRegistration
import dev.ide.plugin.external.DiscoveredPlugin
import dev.ide.plugin.external.RejectedPlugin
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The entry point packaged into the test APK. Dexed from this test's own class file, then loaded back from dex. */
class PackagedEntryPoint : Plugin {
    override fun register(reg: PluginRegistration) = Unit

    /** A branch and a loop, so the translated method needs the stack map frames a JVM verifies by. */
    fun describe(n: Int): String {
        var out = if (n > 1) "many" else "one"
        for (i in 0 until n) out += "!"
        return out
    }
}

/**
 * A plugin published as an Android app loads on the desktop: its manifest is read out of the APK, and its dex
 * is translated to class files a JVM can verify and run, with the IDE's own classes still coming from the IDE.
 */
class ApkFilePluginSourceTest {
    private val entryPoint = PackagedEntryPoint::class.java.name

    private val manifest = """
        [plugin]
        id = "com.example.packaged"
        name = "Packaged"
        version = "1.2.0"
        entryPoints = ["$entryPoint"]
    """.trimIndent()

    /** The IDE's classloader as the plugin sees it: everything but the plugin's own class, which only the APK has. */
    private val host = object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name == entryPoint) throw ClassNotFoundException(name)
            return super.loadClass(name, resolve)
        }
    }

    private fun dex(dir: Path): ByteArray {
        val bytes = javaClass.classLoader.getResourceAsStream(entryPoint.replace('.', '/') + ".class")!!.use { it.readBytes() }
        val out = Files.createDirectories(dir.resolve("dex"))
        D8.run(
            D8Command.builder().addClassProgramData(bytes, Origin.unknown()).setMinApiLevel(26)
                .setDisableDesugaring(true).setOutput(out, OutputMode.DexIndexed).build(),
        )
        return Files.readAllBytes(out.resolve("classes.dex"))
    }

    private fun apk(file: Path, vararg entries: Pair<String, ByteArray>): Path {
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            for ((name, bytes) in entries) { zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() }
        }
        return file
    }

    private fun source(dir: Path, signer: String? = "ab12") =
        ApkFilePluginSource(dir.resolve("plugins"), signerOf = { signer }, parent = host)

    @Test
    fun aPluginApkIsFoundTranslatedAndLoadedFromItsOwnCode() = dev.ide.testkit.withTempDir("apk-plugin") { dir ->
        val plugins = Files.createDirectories(dir.resolve("plugins"))
        // A release build shortens resource paths, so the manifest is not at res/raw/codeassist_plugin.toml.
        apk(plugins.resolve("packaged.apk"), "classes.dex" to dex(dir), "res/Rp.toml" to manifest.toByteArray())
        Files.writeString(plugins.resolve("notes.txt"), "not a plugin")

        val found = source(dir).discover().single() as DiscoveredPlugin
        assertEquals("com.example.packaged", found.manifest.id)
        assertEquals("1.2.0", found.manifest.version)
        assertEquals("packaged.apk", found.origin.label)
        assertEquals("ab12", found.origin.signature)
        assertFalse(found.manifest.trusted, "a file dropped in a folder is never trusted by default")

        val loader = found.classLoader()
        val type = loader.loadClass(entryPoint)
        assertSame(loader, type.classLoader, "the plugin's class comes from the translated APK")
        assertNotSame(PackagedEntryPoint::class.java, type)
        val plugin = type.getDeclaredConstructor().newInstance()
        assertTrue(plugin is Plugin, "the SPI it implements is the IDE's own")
        assertEquals("many!!!", type.getMethod("describe", Int::class.java).invoke(plugin, 3))

        // The translation is kept: loading again reuses the jar instead of translating the APK a second time.
        val cache = plugins.resolve(".cache")
        val jar = Files.list(cache).use { it.toList() }.single()
        val made = Files.getLastModifiedTime(jar)
        found.classLoader().loadClass(entryPoint)
        assertEquals(listOf(jar), Files.list(cache).use { it.toList() })
        assertEquals(made, Files.getLastModifiedTime(jar))
    }

    @Test
    fun aFileThatCannotBeUsedIsReportedWithTheReason() = dev.ide.testkit.withTempDir("apk-plugin-bad") { dir ->
        val plugins = Files.createDirectories(dir.resolve("plugins"))
        apk(plugins.resolve("a-no-manifest.apk"), "classes.dex" to byteArrayOf(1))
        apk(plugins.resolve("b-bad-manifest.apk"), "res/raw/codeassist_plugin.toml" to "[plugin]\nname = \"No id\"".toByteArray())
        apk(plugins.resolve("c-unsigned.apk"), "res/raw/codeassist_plugin.toml" to manifest.toByteArray())

        val unverified = source(dir, signer = null).discover().map { it as RejectedPlugin }
        assertEquals(listOf("a-no-manifest.apk", "b-bad-manifest.apk", "c-unsigned.apk"), unverified.map { it.origin.label })
        assertTrue("no plugin manifest" in unverified[0].reason, unverified[0].reason)
        assertEquals("its signature could not be verified", unverified[2].reason)
        assertEquals("Packaged", unverified[2].name)

        // The real check, on a zip nobody signed.
        val real = ApkFilePluginSource(plugins, parent = host).discover().last() as RejectedPlugin
        assertEquals("its signature could not be verified", real.reason)
    }

    @Test
    fun noPluginsFolderMeansNoPlugins() = dev.ide.testkit.withTempDir("apk-plugin-none") { dir ->
        assertEquals(emptyList(), source(dir).discover())
    }
}
