package dev.ide.adb

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path

/**
 * One connection to adbd, speaking the adb transport protocol (adb's protocol.txt): 24-byte little-endian
 * message headers, CNXN, then either STLS (Wireless debugging: TLS 1.3 authenticated by the paired key) or AUTH
 * (`adb tcpip` on Android 10 and older: an RSA-signed token, or the public key for the user to accept).
 *
 * Streams are run one at a time on the caller's thread; that is all an install needs and keeps flow control
 * trivial: every WRTE we send waits for its OKAY, every WRTE we receive is OKAYed straight away.
 */
class AdbConnection private constructor(
    private val socket: Socket,
    private var input: InputStream,
    private var output: OutputStream,
    private val tls: AdbTls?,
    /** The device's banner, e.g. `device::ro.product.name=…;features=shell_v2,cmd,…`. */
    val banner: String,
    private val maxData: Int,
) : Closeable {
    private var nextLocalId = 1

    val features: Set<String> = banner.substringAfter("features=", "").substringBefore(';')
        .split(',').filter { it.isNotEmpty() }.toSet()

    class AdbException(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** Runs [command] through `exec:` (no pty, raw output) and returns its output once it exits. */
    fun exec(command: String): String = openStream("exec:$command").use { it.readToEnd() }

    /**
     * Streams [apk] into `cmd package install -S <size>`, the same command `adb install` sends, and returns
     * the package manager's reply ("Success", or "Failure [INSTALL_FAILED_…]").
     */
    fun install(apk: Path, args: List<String> = listOf("-r", "-t")): String {
        val size = Files.size(apk)
        val tool = if ("cmd" in features) "cmd package" else "pm"
        val command = (listOf("$tool install") + args + listOf("-S", size.toString())).joinToString(" ")
        return openStream("exec:$command").use { stream ->
            Files.newInputStream(apk).use { stream.write(it) }
            // After the last byte the package manager verifies, dexopts and commits before it answers, which on
            // a slow phone and a large APK takes well past the normal read timeout.
            withReadTimeout(INSTALL_REPLY_TIMEOUT_MS) { stream.readToEnd().trim() }
        }
    }

    private inline fun <T> withReadTimeout(ms: Int, block: () -> T): T {
        val previous = socket.soTimeout
        socket.soTimeout = ms
        try {
            return block()
        } finally {
            runCatching { socket.soTimeout = previous }
        }
    }

    fun openStream(service: String): Stream {
        val localId = nextLocalId++
        send(A_OPEN, localId, 0, (service + "\u0000").toByteArray(Charsets.UTF_8))
        while (true) {
            val m = read()
            when {
                m.command == A_OKAY && m.arg1 == localId -> return Stream(localId, m.arg0)
                m.command == A_CLSE && m.arg1 == localId -> throw AdbException("the device refused \"$service\"")
                else -> ignore(m)
            }
        }
    }

    inner class Stream internal constructor(private val localId: Int, private val remoteId: Int) : Closeable {
        private val received = ByteArrayOutputStream()
        private var closed = false

        fun write(data: InputStream) {
            val buf = ByteArray(maxData)
            while (true) {
                val n = data.read(buf)
                if (n < 0) break
                if (n == 0) continue
                if (closed) throw AdbException("the device closed the stream mid-write")
                send(A_WRTE, localId, remoteId, buf.copyOf(n))
                awaitOkay()
            }
        }

        private fun awaitOkay() {
            while (true) {
                val m = read()
                if (m.arg1 != localId) { ignore(m); continue }
                when (m.command) {
                    A_OKAY -> return
                    A_WRTE -> { received.write(m.payload); send(A_OKAY, localId, remoteId, EMPTY) }
                    A_CLSE -> { closed = true; return }
                }
            }
        }

        /** Everything the service writes until it closes the stream. */
        fun readToEnd(): String {
            while (!closed) {
                val m = read()
                if (m.arg1 != localId) { ignore(m); continue }
                when (m.command) {
                    A_WRTE -> { received.write(m.payload); send(A_OKAY, localId, remoteId, EMPTY) }
                    A_CLSE -> closed = true
                }
            }
            return received.toString(Charsets.UTF_8.name())
        }

        override fun close() {
            if (!closed) {
                closed = true
                runCatching { send(A_CLSE, localId, remoteId, EMPTY) }
            }
        }
    }

    /** A message for no stream of ours: a late OKAY or CLSE of an earlier stream. Nothing to do. */
    private fun ignore(@Suppress("UNUSED_PARAMETER") m: Message) = Unit

    private fun send(command: Int, arg0: Int, arg1: Int, payload: ByteArray) = writeMessage(output, command, arg0, arg1, payload)

    private fun read(): Message = readMessage(input)

    override fun close() {
        tls?.close()
        runCatching { socket.close() }
    }

    internal class Message(val command: Int, val arg0: Int, val arg1: Int, val payload: ByteArray)

    companion object {
        internal const val A_CNXN = 0x4e584e43
        internal const val A_OPEN = 0x4e45504f
        internal const val A_OKAY = 0x59414b4f
        internal const val A_CLSE = 0x45534c43
        internal const val A_WRTE = 0x45545257
        internal const val A_AUTH = 0x48545541
        internal const val A_STLS = 0x534c5453

        private const val A_VERSION = 0x01000001
        private const val A_STLS_VERSION = 0x01000000
        private const val MAX_PAYLOAD = 1024 * 1024
        private const val INSTALL_REPLY_TIMEOUT_MS = 5 * 60_000
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3
        private val EMPTY = ByteArray(0)

        // What we can speak. No delayed_ack: its flow-control windows are more than one stream at a time needs.
        private const val HOST_BANNER = "host::features=shell_v2,cmd,stat_v2,ls_v2,fixed_push_mkdir,apex,abb," +
            "fixed_push_symlink_timestamp,abb_exec,remount_shell,track_app,sendrecv_v2"

        /**
         * Connects to adbd at [host]:[port] and authenticates with [key]. Wireless debugging ports answer with
         * STLS; a plain `adb tcpip` port with AUTH, in which case an unknown key makes the device ask its user
         * ([onAuthPrompt] says so) and the wait stretches to [promptTimeoutMs].
         */
        fun connect(
            host: String,
            port: Int,
            key: AdbKey,
            keyName: String,
            timeoutMs: Int = 10_000,
            promptTimeoutMs: Int = 60_000,
            onAuthPrompt: () -> Unit = {},
        ): AdbConnection {
            val socket = Socket()
            try {
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                socket.tcpNoDelay = true
                var input: InputStream = socket.getInputStream()
                var output: OutputStream = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
                var tls: AdbTls? = null
                writeMessage(output, A_CNXN, A_VERSION, MAX_PAYLOAD, (HOST_BANNER).toByteArray(Charsets.UTF_8))
                var signed = false
                while (true) {
                    val m = readMessage(input)
                    when (m.command) {
                        A_STLS -> {
                            writeMessage(output, A_STLS, A_STLS_VERSION, 0, EMPTY)
                            val t = try {
                                AdbTls.connect(socket.getInputStream(), socket.getOutputStream(), key)
                            } catch (e: IOException) {
                                throw AdbException("TLS handshake failed (is this key paired with the device?): ${e.message}", e)
                            }
                            tls = t
                            input = t.input
                            output = BufferedOutputStream(t.output, 64 * 1024)
                        }
                        A_AUTH -> {
                            if (m.arg0 != AUTH_TOKEN) throw AdbException("unexpected AUTH type ${m.arg0}")
                            if (!signed) {
                                signed = true
                                writeMessage(output, A_AUTH, AUTH_SIGNATURE, 0, key.signToken(m.payload))
                            } else {
                                writeMessage(output, A_AUTH, AUTH_RSAPUBLICKEY, 0, (key.publicKeyLine(keyName) + "\u0000").toByteArray(Charsets.UTF_8))
                                onAuthPrompt()
                                socket.soTimeout = promptTimeoutMs
                            }
                        }
                        A_CNXN -> {
                            socket.soTimeout = timeoutMs
                            val banner = String(m.payload, Charsets.UTF_8).trimEnd('\u0000')
                            val maxData = minOf(m.arg1.takeIf { it > 0 } ?: 4096, MAX_PAYLOAD)
                            return AdbConnection(socket, input, output, tls, banner, maxData)
                        }
                        else -> throw AdbException("unexpected message 0x%08x before the connection was up".format(m.command))
                    }
                }
            } catch (e: Throwable) {
                runCatching { socket.close() }
                throw e
            }
        }

        internal fun writeMessage(out: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
            val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            header.putInt(command)
            header.putInt(arg0)
            header.putInt(arg1)
            header.putInt(payload.size)
            var sum = 0
            for (b in payload) sum += b.toInt() and 0xff
            header.putInt(sum)
            header.putInt(command.inv())
            out.write(header.array())
            if (payload.isNotEmpty()) out.write(payload)
            out.flush()
        }

        internal fun readMessage(input: InputStream): Message {
            val data = DataInputStream(input)
            val header = ByteArray(24)
            data.readFully(header)
            val b = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = b.int
            val arg0 = b.int
            val arg1 = b.int
            val length = b.int
            b.int // checksum: not checked, as adb does since version 0x01000001
            val magic = b.int
            if (magic != command.inv()) throw AdbException("corrupt adb message header")
            if (length < 0 || length > MAX_PAYLOAD) throw AdbException("adb message of $length bytes")
            val payload = ByteArray(length)
            data.readFully(payload)
            return Message(command, arg0, arg1, payload)
        }
    }
}
