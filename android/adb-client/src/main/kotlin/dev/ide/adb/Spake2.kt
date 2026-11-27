package dev.ide.adb

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * BoringSSL's SPAKE2 over edwards25519 (`crypto/curve25519/spake25519.cc`), byte-compatible with it: the same
 * M and N points, the same password scalar (including the "password scalar hack" that adds multiples of the
 * group order to make it a multiple of eight), and the same SHA-512 transcript. adb's pairing runs this with
 * the client as Alice.
 */
internal class Spake2(
    private val role: Role,
    private val myName: ByteArray,
    private val theirName: ByteArray,
    private val random: SecureRandom = SecureRandom(),
) {
    enum class Role { ALICE, BOB }

    private var privateKey: BigInteger? = null
    private var passwordScalar: BigInteger? = null
    private var passwordHash: ByteArray? = null
    private var myMsg: ByteArray? = null

    /** Our 32-byte message for [password]. Call once. */
    fun generateMessage(password: ByteArray): ByteArray {
        check(myMsg == null) { "message already generated" }
        val tmp = ByteArray(64).also(random::nextBytes)
        // x25519_sc_reduce, then left_shift_3: a multiple of eight, so the peer's small-order part cancels.
        val priv = Ed25519.fromLittleEndian(tmp).mod(Ed25519.L).shiftLeft(3)
        privateKey = priv

        val hash = MessageDigest.getInstance("SHA-512").digest(password)
        passwordHash = hash
        var s = Ed25519.fromLittleEndian(hash).mod(Ed25519.L)
        // The password scalar hack: add l, 2l and 4l as the low bits demand, checked one after another.
        var order = Ed25519.L
        for (bit in 0..2) {
            if (s.testBit(bit)) s += order
            order = order.shiftLeft(1)
        }
        check(s.mod(BigInteger.valueOf(8)).signum() == 0)
        passwordScalar = s

        val mask = Ed25519.multiply(if (role == Role.ALICE) M else N, s)
        val pStar = Ed25519.add(Ed25519.multiply(Ed25519.BASE, priv), mask)
        return Ed25519.encode(pStar).also { myMsg = it }
    }

    /** The 64-byte shared key, given the peer's message; null when that message is not a curve point. */
    fun processMessage(theirMsg: ByteArray): ByteArray? {
        val mine = checkNotNull(myMsg) { "generateMessage first" }
        if (theirMsg.size != 32) return null
        val qStar = Ed25519.decode(theirMsg) ?: return null
        val peersMask = Ed25519.multiply(if (role == Role.ALICE) N else M, passwordScalar!!)
        val k = Ed25519.multiply(Ed25519.subtract(qStar, peersMask), privateKey!!)
        val shared = Ed25519.encode(k)

        val sha = MessageDigest.getInstance("SHA-512")
        fun put(data: ByteArray) {
            var len = data.size.toLong()
            val prefix = ByteArray(8)
            for (i in 0 until 8) { prefix[i] = (len and 0xff).toByte(); len = len ushr 8 }
            sha.update(prefix)
            sha.update(data)
        }
        if (role == Role.ALICE) {
            put(myName); put(theirName); put(mine); put(theirMsg)
        } else {
            put(theirName); put(myName); put(theirMsg); put(mine)
        }
        put(shared)
        put(passwordHash!!)
        return sha.digest()
    }

    companion object {
        // Encodings from the BoringSSL source comment (seeds "edwards25519 point generation seed (M|N)").
        val M: Ed25519.Point = point("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e")
        val N: Ed25519.Point = point("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778")

        private fun point(hex: String): Ed25519.Point = Ed25519.decode(hex.hexToBytes()) ?: error("bad SPAKE2 point")
    }
}

internal fun String.hexToBytes(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
