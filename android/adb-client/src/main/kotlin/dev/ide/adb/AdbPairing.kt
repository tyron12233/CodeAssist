package dev.ide.adb

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Pairs with Android's Wireless debugging ("Pair device with pairing code"), the way `adb pair` does
 * (pairing_connection/pairing_connection.cpp): TLS 1.3, the six-digit code plus 64 bytes exported from that TLS
 * session as the SPAKE2 password, then each side's [PeerInfo] sealed with the agreed key. On success the device
 * trusts [AdbKey] for TLS connections from then on.
 */
object AdbPairing {
    class PairingException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** Pairs [key] with the device whose pairing service is at [host]:[port]. Returns the device's GUID. */
    fun pair(host: String, port: Int, code: String, key: AdbKey, keyName: String, timeoutMs: Int = 15_000): String {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.tcpNoDelay = true
            val tls = try {
                AdbTls.connect(socket.getInputStream(), socket.getOutputStream(), key, EXPORTED_KEY_LABEL to EXPORTED_KEY_SIZE)
            } catch (e: IOException) {
                throw PairingException("TLS handshake with the pairing service failed: ${e.message}", e)
            }
            try {
                return exchange(tls, code, key, keyName)
            } finally {
                tls.close()
            }
        }
    }

    private fun exchange(tls: AdbTls, code: String, key: AdbKey, keyName: String): String {
        val exported = tls.exportedKeyingMaterial ?: throw PairingException("TLS keying material export failed")
        val password = code.trim().toByteArray(Charsets.UTF_8) + exported

        val spake = Spake2(Spake2.Role.ALICE, CLIENT_NAME, SERVER_NAME)
        val ours = spake.generateMessage(password)
        val out = tls.output
        val input = DataInputStream(tls.input)
        writePacket(out, TYPE_SPAKE2_MSG, ours)

        val theirs = readPacket(input, TYPE_SPAKE2_MSG)
        val keyMaterial = spake.processMessage(theirs)
            ?: throw PairingException("the device sent an invalid pairing message")
        val cipher = PairingCipher(keyMaterial)

        val info = ByteArray(PEER_INFO_SIZE)
        info[0] = PEER_RSA_PUB_KEY
        val line = key.publicKeyLine(keyName).toByteArray(Charsets.UTF_8)
        System.arraycopy(line, 0, info, 1, minOf(line.size, PEER_INFO_SIZE - 2))
        writePacket(out, TYPE_PEER_INFO, cipher.encrypt(info))

        // A wrong code shows up here: the device cannot open our PeerInfo and hangs up, or we cannot open its.
        val sealed = try {
            readPacket(input, TYPE_PEER_INFO)
        } catch (e: EOFException) {
            throw PairingException("the device rejected the pairing code", e)
        }
        val theirInfo = cipher.decrypt(sealed) ?: throw PairingException("the pairing code did not match")
        if (theirInfo.size != PEER_INFO_SIZE) throw PairingException("unexpected device info size ${theirInfo.size}")
        val end = (1 until theirInfo.size).firstOrNull { theirInfo[it].toInt() == 0 } ?: theirInfo.size
        return String(theirInfo, 1, end - 1, Charsets.UTF_8)
    }

    private fun writePacket(out: OutputStream, type: Int, payload: ByteArray) {
        val header = byteArrayOf(
            HEADER_VERSION.toByte(), type.toByte(),
            (payload.size ushr 24).toByte(), (payload.size ushr 16).toByte(),
            (payload.size ushr 8).toByte(), payload.size.toByte(),
        )
        out.write(header + payload)
        out.flush()
    }

    private fun readPacket(input: DataInputStream, expectedType: Int): ByteArray {
        val version = input.readUnsignedByte()
        if (version != HEADER_VERSION) throw PairingException("unsupported pairing packet version $version")
        val type = input.readUnsignedByte()
        if (type != expectedType) throw PairingException("unexpected pairing packet type $type (wanted $expectedType)")
        val size = input.readInt()
        if (size <= 0 || size > MAX_PAYLOAD) throw PairingException("pairing packet of $size bytes")
        return ByteArray(size).also { input.readFully(it) }
    }

    // sizeof(...) in adb, so each carries its terminating NUL.
    private val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
    private val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
    private const val EXPORTED_KEY_LABEL = "adb-label\u0000"
    private const val EXPORTED_KEY_SIZE = 64

    private const val HEADER_VERSION = 1
    private const val TYPE_SPAKE2_MSG = 0
    private const val TYPE_PEER_INFO = 1
    private const val PEER_INFO_SIZE = 8192
    private const val MAX_PAYLOAD = PEER_INFO_SIZE * 2
    private const val PEER_RSA_PUB_KEY: Byte = 0
}
