package dev.ide.adb

import org.bouncycastle.crypto.encodings.PKCS1Encoding
import org.bouncycastle.crypto.engines.RSABlindedEngine
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CryptoTest {
    @Test
    fun `base point multiplication matches RFC 8032 test 1`() {
        val secret = "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60".hexToBytes()
        val h = MessageDigest.getInstance("SHA-512").digest(secret).copyOf(32)
        h[0] = (h[0].toInt() and 248).toByte()
        h[31] = ((h[31].toInt() and 127) or 64).toByte()
        val a = Ed25519.fromLittleEndian(h)
        val pub = Ed25519.encode(Ed25519.multiply(Ed25519.BASE, a))
        assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", pub.toHex())
    }

    @Test
    fun `M and N decode to the coordinates BoringSSL documents and re-encode unchanged`() {
        val (mx, my) = Ed25519.affine(Spake2.M)
        assertEquals(BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"), mx)
        assertEquals(BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114"), my)
        val (nx, ny) = Ed25519.affine(Spake2.N)
        assertEquals(BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"), nx)
        assertEquals(BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000"), ny)
        assertEquals("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e", Ed25519.encode(Spake2.M).toHex())
        assertEquals("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778", Ed25519.encode(Spake2.N).toHex())
    }

    @Test
    fun `point addition and subtraction round trip`() {
        val p = Ed25519.multiply(Ed25519.BASE, BigInteger.valueOf(12345))
        val q = Ed25519.multiply(Ed25519.BASE, BigInteger.valueOf(678))
        val r = Ed25519.subtract(Ed25519.add(p, q), q)
        assertContentEquals(Ed25519.encode(p), Ed25519.encode(r))
    }

    @Test
    fun `SPAKE2 peers agree on the key only with the same password`() {
        val client = "adb pair client\u0000".toByteArray()
        val server = "adb pair server\u0000".toByteArray()
        val alice = Spake2(Spake2.Role.ALICE, client, server)
        val bob = Spake2(Spake2.Role.BOB, server, client)
        val a = alice.generateMessage("123456".toByteArray())
        val b = bob.generateMessage("123456".toByteArray())
        assertContentEquals(assertNotNull(alice.processMessage(b)), assertNotNull(bob.processMessage(a)))

        val alice2 = Spake2(Spake2.Role.ALICE, client, server)
        val bob2 = Spake2(Spake2.Role.BOB, server, client)
        val a2 = alice2.generateMessage("123456".toByteArray())
        val b2 = bob2.generateMessage("654321".toByteArray())
        assertFalse(alice2.processMessage(b2)!!.contentEquals(bob2.processMessage(a2)!!))
    }

    @Test
    fun `SPAKE2 rejects a message that is not a point`() {
        val alice = Spake2(Spake2.Role.ALICE, byteArrayOf(1), byteArrayOf(2))
        alice.generateMessage("1".toByteArray())
        // y = 2 has no x on edwards25519.
        val bad = ByteArray(32).also { it[0] = 2 }
        assertNull(alice.processMessage(bad))
    }

    @Test
    fun `HKDF matches RFC 5869 test case 3`() {
        val okm = PairingCipher.hkdfSha256(ByteArray(22) { 0x0b }, ByteArray(0), 42)
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", okm.toHex())
    }

    @Test
    fun `pairing cipher counters stay in step`() {
        val km = ByteArray(64) { it.toByte() }
        val a = PairingCipher(km)
        val b = PairingCipher(km)
        repeat(3) {
            val msg = "message $it".toByteArray()
            assertContentEquals(msg, b.decrypt(a.encrypt(msg)))
        }
        assertNull(PairingCipher(ByteArray(64)).decrypt(a.encrypt("x".toByteArray())))
    }

    @Test
    fun `public key encoding matches the host adb's adbkey_pub`() {
        val home = Paths.get(System.getProperty("user.home"), ".android")
        val priv = home.resolve("adbkey")
        val pub = home.resolve("adbkey.pub")
        assumeTrue(Files.isRegularFile(priv) && Files.isRegularFile(pub), "no host adb key")
        val pem = Files.readAllLines(priv).filter { !it.startsWith("-----") }.joinToString("")
        val key = AdbKey.fromPkcs8(Base64.getDecoder().decode(pem))
        val expected = String(Files.readAllBytes(pub)).trim().substringBefore(' ')
        assertEquals(expected, key.publicKeyLine("x").substringBefore(' '))
    }

    @Test
    fun `token signature is PKCS1 over the SHA-1 DigestInfo`() {
        val key = AdbKey.generate()
        val token = ByteArray(20) { (it * 7).toByte() }
        val sig = key.signToken(token)
        val engine = PKCS1Encoding(RSABlindedEngine()).apply { init(false, key.publicParams) }
        val recovered = engine.processBlock(sig, 0, sig.size)
        assertEquals("3021300906052b0e03021a05000414" + token.toHex(), recovered.toHex())
    }

    @Test
    fun `certificate is a self-signed X509 for the key`() {
        val key = AdbKey.generate()
        val cert = java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(key.certificateDer().inputStream()) as java.security.cert.X509Certificate
        cert.verify(cert.publicKey)
        assertEquals((cert.publicKey as java.security.interfaces.RSAPublicKey).modulus, key.publicParams.modulus)
    }
}
