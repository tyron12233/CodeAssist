package dev.ide.adb

import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateEntry
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.DefaultTlsClient
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsAuthentication
import org.bouncycastle.tls.TlsClientProtocol
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsServerCertificate
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCertificate
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

/**
 * A TLS 1.3 client over an already-open stream, as adb speaks it: our [AdbKey]'s certificate as the client
 * certificate (adbd requires one) and any server certificate accepted (adb's own client does the same; the
 * pairing is what authenticates the device). Bouncy Castle's low-level API, so it runs the same on ART from
 * API 26 and on a desktop JVM, and exposes the RFC 5705 exporter pairing needs.
 */
internal class AdbTls private constructor(private val protocol: TlsClientProtocol, private val client: Client) {
    val input: InputStream get() = protocol.inputStream
    val output: OutputStream get() = protocol.outputStream

    /** The RFC 5705 export requested at [connect], taken when the handshake completed (Bouncy Castle allows no later). */
    val exportedKeyingMaterial: ByteArray? get() = client.exported

    fun close() {
        runCatching { protocol.close() }
    }

    private class Client(
        crypto: BcTlsCrypto,
        private val key: AdbKey,
        private val export: Pair<String, Int>?,
    ) : DefaultTlsClient(crypto) {
        private val bcCrypto = crypto
        var exported: ByteArray? = null

        override fun notifyHandshakeComplete() {
            super.notifyHandshakeComplete()
            export?.let { (label, length) -> exported = context.exportKeyingMaterial(label, null, length) }
        }

        override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv13.only()

        override fun getAuthentication(): TlsAuthentication = object : TlsAuthentication {
            override fun notifyServerCertificate(serverCertificate: TlsServerCertificate) = Unit

            override fun getClientCredentials(request: CertificateRequest): TlsCredentials {
                val cert = Certificate(
                    request.certificateRequestContext,
                    arrayOf(CertificateEntry(BcTlsCertificate(bcCrypto, key.certificateDer()), null)),
                )
                return BcDefaultTlsCredentialedSigner(
                    TlsCryptoParameters(context), bcCrypto, key.privateKeyParameters, cert,
                    SignatureAndHashAlgorithm.rsa_pss_rsae_sha256,
                )
            }
        }
    }

    companion object {
        /** Handshakes over [input]/[output]; [export] (label, length) asks for keying material from the session. */
        fun connect(input: InputStream, output: OutputStream, key: AdbKey, export: Pair<String, Int>? = null): AdbTls {
            val crypto = BcTlsCrypto(SecureRandom())
            val protocol = TlsClientProtocol(input, output)
            val client = Client(crypto, key, export)
            protocol.connect(client)
            return AdbTls(protocol, client)
        }
    }
}
