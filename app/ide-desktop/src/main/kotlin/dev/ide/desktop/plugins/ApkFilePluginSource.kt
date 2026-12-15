package dev.ide.desktop.plugins

import com.android.apksig.ApkVerifier
import com.googlecode.d2j.dex.Dex2jar
import com.googlecode.d2j.reader.DexFileReader
import com.googlecode.d2j.reader.MultiDexFileReader
import dev.ide.core.plugins.PluginManifestToml
import dev.ide.platform.log.Log
import dev.ide.plugin.PluginManifest
import dev.ide.plugin.external.DiscoveredPlugin
import dev.ide.plugin.external.PluginCandidate
import dev.ide.plugin.external.PluginOrigin
import dev.ide.plugin.external.PluginSource
import dev.ide.plugin.external.RejectedPlugin
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Plugins on the desktop, from the same APKs the phone installs.
 *
 * A plugin is published as an Android app (see `ApkPluginSource` in `:ide-android`), and that is the only form
 * its author ships. Here there is no package manager to ask, so this reads the files themselves: every `*.apk`
 * in [pluginsDir] is a candidate, its manifest is the TOML packaged in its resources, and its signer is read
 * from the APK's own signature.
 *
 * The code inside is dex, which a JVM cannot load, so a plugin that is enabled has its dex translated back to
 * class files (dex2jar) into [cacheDir], once per APK file, and is loaded from that jar. The parent is the IDE's
 * classloader and wins, exactly as on the phone: the plugin's references to the SPI, the Kotlin stdlib and
 * Compose bind to the IDE's copies, whatever the APK bundles. Classes that only make sense on Android (the
 * marker activity, a service) stay unloadable and are never asked for.
 *
 * What does not carry over is anything the APK packages for Android alone: its native libraries and the
 * executables among them ([DiscoveredPlugin.nativeLibraryDir] is null here), so a plugin built around a
 * toolchain it ships loads and registers, but has no toolchain to run.
 */
class ApkFilePluginSource(
    private val pluginsDir: Path,
    private val cacheDir: Path = pluginsDir.resolve(".cache"),
    /** Lowercase hex SHA-256 of the certificate [apk] is signed with, or null when its signature does not verify. */
    private val signerOf: (apk: Path) -> String? = ::verifiedSigner,
    /** The classloader the plugins' classes resolve the IDE's own through. */
    private val parent: ClassLoader? = ApkFilePluginSource::class.java.classLoader,
) : PluginSource {

    override val id: String get() = SOURCE_ID

    override fun discover(): List<PluginCandidate> {
        if (!Files.isDirectory(pluginsDir)) return emptyList()
        val apks = Files.list(pluginsDir).use { s ->
            s.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".apk", ignoreCase = true) }
                .sorted().toList()
        }
        return apks.map(::read)
    }

    private fun read(apk: Path): PluginCandidate {
        val label = apk.fileName.toString()
        val manifest = try {
            packagedManifest(apk)
        } catch (t: Throwable) {
            return reject(label, t.message ?: t::class.java.name)
        }
        // Nothing is loaded from a file whose signature does not verify: the signer is the only thing about
        // it the plugin cannot make up, and a tampered APK is exactly the one not to run.
        val signer = runCatching { signerOf(apk) }.getOrNull()
            ?: return reject(label, "its signature could not be verified", manifest.name)
        return ApkFilePlugin(manifest.copy(trusted = false), PluginOrigin(SOURCE_ID, label, signer), apk, cacheDir, parent)
    }

    private fun reject(label: String, reason: String, name: String = label): RejectedPlugin {
        log.warn("cannot use plugin file $label: $reason")
        return RejectedPlugin(PluginOrigin(SOURCE_ID, label), reason, name)
    }

    private class ApkFilePlugin(
        override val manifest: PluginManifest,
        override val origin: PluginOrigin,
        private val apk: Path,
        private val cacheDir: Path,
        private val parent: ClassLoader?,
    ) : DiscoveredPlugin {
        override fun classLoader(): ClassLoader =
            URLClassLoader(arrayOf(classesJar(apk, cacheDir).toUri().toURL()), parent)
    }

    companion object {
        /** Id recorded on every [PluginOrigin] this source produces. */
        const val SOURCE_ID = "apk-file"

        /** The resource the plugin's manifest is packaged as, before a release build shortens the path. */
        private const val MANIFEST_ENTRY = "res/raw/codeassist_plugin.toml"

        private val log = Log.logger("ApkFilePluginSource")

        /**
         * The plugin manifest packaged in [apk]. On the phone the package manager resolves it from a resource
         * id; here the APK is a zip, and a release build has usually shortened the resource's path (`res/Rp.toml`),
         * so it is found by what it is: the one TOML resource that parses as a plugin manifest.
         */
        internal fun packagedManifest(apk: Path): PluginManifest = ZipFile(apk.toFile()).use { zip ->
            fun parse(name: String) = PluginManifestToml.parse(zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }.toString(Charsets.UTF_8))
            if (zip.getEntry(MANIFEST_ENTRY) != null) return parse(MANIFEST_ENTRY)
            val tomls = zip.entries().asSequence().map { it.name }
                .filter { it.startsWith("res/") && it.endsWith(".toml") }.toList()
            var failure: Throwable? = null
            val parsed = tomls.mapNotNull { name -> runCatching { parse(name) }.onFailure { failure = it }.getOrNull() }
            when {
                parsed.size == 1 -> parsed.single()
                parsed.size > 1 -> throw IllegalArgumentException("the file packages more than one plugin manifest")
                failure != null -> throw failure!!
                else -> throw IllegalArgumentException("the file packages no plugin manifest (res/raw/codeassist_plugin.toml)")
            }
        }

        /**
         * The class files of [apk]'s dex, as a jar under [cacheDir]: translated on first use and kept for as long
         * as the APK file is the same one (name, size and modification time), so a restart does not translate again.
         */
        internal fun classesJar(apk: Path, cacheDir: Path): Path {
            val stamp = "${apk.fileName}|${Files.size(apk)}|${Files.getLastModifiedTime(apk).toMillis()}|$TRANSLATION"
            val key = MessageDigest.getInstance("SHA-256").digest(stamp.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
            val jar = cacheDir.resolve("$key.jar")
            if (Files.isRegularFile(jar)) return jar
            Files.createDirectories(cacheDir)
            val tmp = Files.createTempFile(cacheDir, "translate", ".jar")
            try {
                Files.delete(tmp)   // dex2jar creates the file itself and refuses one that exists
                val dexes = ZipFile(apk.toFile()).use { zip ->
                    zip.entries().asSequence().filter { DEX_ENTRY.matches(it.name) }.sortedBy { it.name }
                        .map { DexFileReader(zip.getInputStream(it).use { s -> s.readBytes() }) }.toList()
                }
                require(dexes.isNotEmpty()) { "the file contains no code (classes.dex)" }
                Dex2jar.from(MultiDexFileReader(dexes))
                    .topoLogicalSort()
                    .skipDebug(false)
                    // Kotlin names value-class members with a hyphen (`constructor-impl`); renaming them would
                    // break every call into the SPI's value classes.
                    .dontSanitizeNames(true)
                    // The JVM verifies by stack map frames, which dex has no notion of.
                    .computeFrames(true)
                    .to(tmp)
                Files.move(tmp, jar, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(tmp)
            }
            return jar
        }

        /** Bumped when the translation's settings change, so jars made the old way are not reused. */
        private const val TRANSLATION = "d2j-1"

        private val DEX_ENTRY = Regex("classes\\d*\\.dex")

        /** The signer of [apk] when its signature verifies, as the phone reports an installed app's. */
        fun verifiedSigner(apk: Path): String? {
            val result = ApkVerifier.Builder(apk.toFile()).build().verify()
            if (!result.isVerified) return null
            val cert = result.signerCertificates.firstOrNull() ?: return null
            return MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
        }
    }
}
