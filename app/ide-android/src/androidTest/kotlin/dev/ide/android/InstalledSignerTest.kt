package dev.ide.android

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ide.android.support.tools.DebugKeystore
import dev.ide.android.support.tools.KeystoreCreateSpec
import dev.ide.android.support.tools.KeystoreCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest

/**
 * What per-user debug signing needs from the device: who signed an installed app (so one first installed with the
 * shared key keeps updating with it), and a keystore made on ART that ART's own PKCS12 reader opens at sign time.
 */
@RunWith(AndroidJUnit4::class)
class InstalledSignerTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun readsAnInstalledAppsSigner() {
        val own = InstalledSigner.sha256(context, context.packageName)
        assertNotNull(own)
        assertEquals(64, own!!.length)
        assertNull(InstalledSigner.sha256(context, "com.example.not.installed.anywhere"))
    }

    @Test
    fun aKeystoreMadeOnArtOpensWithThePlatformReader() {
        val file = File(context.cacheDir, "signing-test/debug.keystore").apply { parentFile?.mkdirs(); delete() }
        val made = KeystoreCrypto.create(file.toPath(), KeystoreCreateSpec(DebugKeystore.STORE_PASS, DebugKeystore.KEY_ALIAS, "Android Debug"))
        assertTrue(made.message, made.success)
        val ks = KeyStore.getInstance("PKCS12")
        file.inputStream().use { ks.load(it, DebugKeystore.STORE_PASS.toCharArray()) }
        val cert = ks.getCertificate(DebugKeystore.KEY_ALIAS)
        assertNotNull(cert)
        assertNotNull(ks.getKey(DebugKeystore.KEY_ALIAS, DebugKeystore.KEY_PASS.toCharArray()))
        assertEquals(32, MessageDigest.getInstance("SHA-256").digest(cert.encoded).size)
    }
}
