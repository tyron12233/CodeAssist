package dev.ide.core.services

import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.AndroidVariants
import dev.ide.android.support.tools.DebugKeystore
import dev.ide.android.support.tools.KeystoreCreateSpec
import dev.ide.android.support.tools.KeystoreCrypto
import dev.ide.android.support.tools.SigningConfig
import dev.ide.core.AndroidDeviceTools
import dev.ide.model.Module
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.security.MessageDigest

/**
 * Which key signs an on-device build that has no keystore of its own.
 *
 * The app used to sign every such build with the one `debug.keystore` it ships, the same key for every user,
 * with its private half inside a public APK. Nobody can register an app with Google's developer verification
 * under a key like that, so each install now makes its own ([AndroidDeviceTools.userDebugKeystore]). An app
 * that is already installed signed with the shared key keeps getting it, though: Android only updates an app
 * from the same key, and switching would make the next Run fail until the user uninstalled it. Once it is
 * uninstalled (or was never installed) the next build moves to the user's own key.
 */
internal object DeviceDebugSigning {
    /** Null: sign with the default (shared) debug key, as before. */
    fun choose(tools: AndroidDeviceTools, module: Module, buildType: String): SigningConfig? {
        val userKeystore = tools.userDebugKeystore ?: return null
        val facet = module.facets.get(AndroidFacet.KEY) ?: return null
        val ids = AndroidVariants.compute(module).filter { it.buildTypeName == buildType }
            .map { AndroidVariants.applicationId(facet, it) }
            .ifEmpty { listOf((facet.applicationId ?: facet.namespace) + (facet.buildType(buildType)?.applicationIdSuffix ?: "")) }
        val shared = sharedFingerprint(tools.debugKeystore)
        if (shared != null && ids.any { tools.installedSignerSha256(it)?.equals(shared, ignoreCase = true) == true }) return null
        return userSigning(userKeystore)
    }

    @Volatile
    private var sharedCache: Pair<Path, String?>? = null

    /** SHA-256 of the shared debug key's certificate (the form an installed app's signer is compared in). */
    private fun sharedFingerprint(keystore: Path): String? {
        sharedCache?.let { (path, fp) -> if (path == keystore) return fp }
        val fp = fingerprint(keystore)
        sharedCache = keystore to fp
        return fp
    }

    internal fun fingerprint(keystore: Path): String? = runCatching {
        val ks = KeyStore.getInstance("PKCS12")
        Files.newInputStream(keystore).use { ks.load(it, DebugKeystore.STORE_PASS.toCharArray()) }
        val cert = ks.getCertificate(DebugKeystore.KEY_ALIAS) ?: return null
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /**
     * The user's own debug keystore, created on first use with the conventional debug passwords. The IDE and
     * its `:build` process may both get here first, so creation holds a file lock and writes by rename: whoever
     * comes second finds the finished keystore and uses it, and there is only ever one key.
     */
    private fun userSigning(keystore: Path): SigningConfig? {
        if (!Files.isRegularFile(keystore)) {
            runCatching {
                keystore.parent?.let { Files.createDirectories(it) }
                FileChannel.open(keystore.resolveSibling(keystore.fileName.toString() + ".lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
                    ch.lock().use {
                        if (!Files.isRegularFile(keystore)) {
                            val tmp = keystore.resolveSibling(keystore.fileName.toString() + ".tmp")
                            val made = KeystoreCrypto.create(
                                tmp,
                                KeystoreCreateSpec(
                                    storePass = DebugKeystore.STORE_PASS,
                                    keyAlias = DebugKeystore.KEY_ALIAS,
                                    commonName = "Android Debug",
                                    organization = "Android",
                                    country = "US",
                                    validityYears = 30,
                                ),
                            )
                            if (made.success) Files.move(tmp, keystore, StandardCopyOption.ATOMIC_MOVE)
                        }
                    }
                }
            }
        }
        if (!Files.isRegularFile(keystore)) return null
        return SigningConfig(keystore, DebugKeystore.STORE_PASS, DebugKeystore.KEY_ALIAS, DebugKeystore.KEY_PASS)
    }
}
