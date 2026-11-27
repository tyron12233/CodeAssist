package dev.ide.adb

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.crypto.encodings.PKCS1Encoding
import org.bouncycastle.crypto.engines.RSABlindedEngine
import org.bouncycastle.crypto.params.RSAKeyParameters
import org.bouncycastle.crypto.params.RSAPrivateCrtKeyParameters
import org.bouncycastle.crypto.util.SubjectPublicKeyInfoFactory
import org.bouncycastle.operator.DefaultDigestAlgorithmIdentifierFinder
import org.bouncycastle.operator.DefaultSignatureAlgorithmIdentifierFinder
import org.bouncycastle.operator.bc.BcRSAContentSignerBuilder
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.util.Base64
import java.util.Date

/**
 * The RSA-2048 identity this client presents to adbd: the same key signs the legacy AUTH token, is sent as the
 * "adb public key" during pairing, and backs the TLS client certificate (adbd matches the certificate's key
 * against the keys it has paired). Stored as a PKCS#8 file; whoever can read it has shell on the device.
 */
class AdbKey private constructor(private val key: RSAPrivateCrtKey) {
    private val privateParams = RSAPrivateCrtKeyParameters(
        key.modulus, key.publicExponent, key.privateExponent, key.primeP, key.primeQ,
        key.primeExponentP, key.primeExponentQ, key.crtCoefficient,
    )
    internal val publicParams = RSAKeyParameters(false, key.modulus, key.publicExponent)
    internal val privateKeyParameters: RSAPrivateCrtKeyParameters get() = privateParams

    /** adb's public key line: base64 of the `RSAPublicKey` struct, a space, and [name]. */
    fun publicKeyLine(name: String): String =
        Base64.getEncoder().encodeToString(androidPublicKey()) + " " + name

    /** `android_pubkey_encode`: word count, -1/n mod 2^32, n and R^2 mod n little-endian, the exponent. */
    internal fun androidPublicKey(): ByteArray {
        val n = key.modulus
        require(n.bitLength() <= MODULUS_BYTES * 8) { "adb keys are RSA-2048" }
        val out = java.nio.ByteBuffer.allocate(4 + 4 + MODULUS_BYTES * 2 + 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        out.putInt(MODULUS_BYTES / 4)
        val r32 = BigInteger.ONE.shiftLeft(32)
        val n0inv = r32 - n.mod(r32).modInverse(r32)
        out.putInt(n0inv.toLong().toInt())
        out.put(Ed25519.toLittleEndian(n, MODULUS_BYTES))
        val rr = BigInteger.ONE.shiftLeft(MODULUS_BYTES * 8 * 2).mod(n)
        out.put(Ed25519.toLittleEndian(rr, MODULUS_BYTES))
        out.putInt(key.publicExponent.toInt())
        return out.array()
    }

    /** The AUTH reply to a token: RSA PKCS#1 v1.5 over the token as a SHA-1 digest (adb's `RSA_sign(NID_sha1)`). */
    internal fun signToken(token: ByteArray): ByteArray {
        val engine = PKCS1Encoding(RSABlindedEngine())
        engine.init(true, privateParams)
        val block = SHA1_DIGEST_INFO + token
        return engine.processBlock(block, 0, block.size)
    }

    /** A self-signed X.509 certificate (DER) for this key, shaped like the one adb makes (CN=Adb, O=Android). */
    internal fun certificateDer(): ByteArray {
        val name = X500Name("C=US,O=Android,CN=Adb")
        val now = System.currentTimeMillis()
        val spki: SubjectPublicKeyInfo = SubjectPublicKeyInfoFactory.createSubjectPublicKeyInfo(publicParams)
        val builder = X509v3CertificateBuilder(
            name, BigInteger.ONE, Date(now - 86_400_000L), Date(now + 10L * 365 * 86_400_000L), name, spki,
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        builder.addExtension(
            Extension.keyUsage, true,
            KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign or KeyUsage.digitalSignature),
        )
        val sigAlg = DefaultSignatureAlgorithmIdentifierFinder().find("SHA256withRSA")
        val digAlg = DefaultDigestAlgorithmIdentifierFinder().find(sigAlg)
        val signer = BcRSAContentSignerBuilder(sigAlg, digAlg).build(privateParams)
        return builder.build(signer).encoded
    }

    fun save(path: Path) {
        path.parent?.let { Files.createDirectories(it) }
        val tmp = path.resolveSibling(path.fileName.toString() + ".tmp")
        Files.write(tmp, key.encoded)
        Files.move(tmp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        private const val MODULUS_BYTES = 256

        // DER DigestInfo prefix for SHA-1: the token stands in for the digest.
        private val SHA1_DIGEST_INFO = "3021300906052b0e03021a05000414".hexToBytes()

        fun generate(): AdbKey {
            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
            return AdbKey(gen.generateKeyPair().private as RSAPrivateCrtKey)
        }

        fun fromPkcs8(der: ByteArray): AdbKey =
            AdbKey(KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der)) as RSAPrivateCrtKey)

        /** The key at [path], or a new one saved there. */
        fun loadOrCreate(path: Path): AdbKey =
            if (Files.isRegularFile(path)) fromPkcs8(Files.readAllBytes(path)) else generate().also { it.save(path) }
    }
}
