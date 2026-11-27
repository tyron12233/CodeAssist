package dev.ide.adb

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * adb's `Aes128Gcm` (pairing_auth/aes_128_gcm.cpp): an AES-128-GCM key from HKDF-SHA256 over the SPAKE2 key
 * (no salt, info "adb pairing_auth aes-128-gcm key" without its NUL), a 12-byte nonce whose first eight bytes
 * are a little-endian message counter, separate counters for each direction, no associated data, the 16-byte
 * tag appended.
 */
internal class PairingCipher(keyMaterial: ByteArray) {
    private val key = SecretKeySpec(hkdfSha256(keyMaterial, INFO.toByteArray(Charsets.US_ASCII), 16), "AES")
    private var encSequence = 0L
    private var decSequence = 0L

    fun encrypt(plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce(encSequence)))
        return c.doFinal(plain).also { encSequence++ }
    }

    /** The plaintext, or null when the tag does not verify (the peer used another pairing code). */
    fun decrypt(sealed: ByteArray): ByteArray? {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce(decSequence)))
        return runCatching { c.doFinal(sealed) }.getOrNull()?.also { decSequence++ }
    }

    private fun nonce(sequence: Long): ByteArray {
        val n = ByteArray(12)
        var s = sequence
        for (i in 0 until 8) { n[i] = (s and 0xff).toByte(); s = s ushr 8 }
        return n
    }

    companion object {
        const val INFO = "adb pairing_auth aes-128-gcm key"

        /** RFC 5869 with an empty salt (a HashLen block of zeros). */
        fun hkdfSha256(ikm: ByteArray, info: ByteArray, length: Int): ByteArray {
            val extract = Mac.getInstance("HmacSHA256")
            extract.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
            val prk = extract.doFinal(ikm)
            val expand = Mac.getInstance("HmacSHA256")
            expand.init(SecretKeySpec(prk, "HmacSHA256"))
            val out = ByteArray(length)
            var t = ByteArray(0)
            var written = 0
            var counter = 1
            while (written < length) {
                expand.update(t)
                expand.update(info)
                expand.update(counter.toByte())
                t = expand.doFinal()
                val n = minOf(t.size, length - written)
                System.arraycopy(t, 0, out, written, n)
                written += n
                counter++
            }
            return out
        }
    }
}
