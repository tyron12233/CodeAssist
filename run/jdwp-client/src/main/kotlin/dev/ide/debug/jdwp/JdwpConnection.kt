package dev.ide.debug.jdwp

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * One JDWP session over a socket: the handshake, numbered commands matched to their replies, and the VM's
 * events. A reader thread owns the input; replies complete the waiting command, events queue in [events] for
 * the caller to take on its own thread, so a handler can send commands without waiting on the thread that
 * would read their replies.
 */
class JdwpConnection private constructor(private val socket: Socket) : Closeable {
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = DataOutputStream(socket.getOutputStream().buffered())
    private val writeLock = Any()
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableFuture<ByteArray>>()

    /** Event packets' data (a `Composite` command's body), in arrival order. Ends with [END_OF_EVENTS]. */
    val events = LinkedBlockingQueue<ByteArray>()

    @Volatile
    var sizes: IdSizes = IdSizes.PROVISIONAL
        internal set

    @Volatile
    var closed: Boolean = false
        private set

    private val reader = Thread({ readLoop() }, "jdwp-reader").apply { isDaemon = true }

    /**
     * Send command [set]/[cmd] with [data] and wait for its reply's data. Throws [JdwpException] for an error
     * reply, [IOException] if the connection ends first, and [TimeoutException] after [timeoutMs].
     */
    fun command(set: Int, cmd: Int, data: ByteArray = EMPTY, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ByteArray {
        if (closed) throw IOException("JDWP connection is closed")
        val id = nextId.getAndIncrement()
        val reply = CompletableFuture<ByteArray>()
        pending[id] = reply
        try {
            synchronized(writeLock) {
                output.writeInt(HEADER + data.size)
                output.writeInt(id)
                output.writeByte(0)
                output.writeByte(set)
                output.writeByte(cmd)
                output.write(data)
                output.flush()
            }
            return reply.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is JdwpException) throw JdwpException(cause.errorCode, "command $set/$cmd")
            throw (cause as? IOException) ?: IOException(cause)
        } finally {
            pending.remove(id)
        }
    }

    /** A writer for a command's data at this VM's ID sizes. */
    fun writer(): PacketWriter = PacketWriter(sizes)

    /** A reader over a reply's or event's data at this VM's ID sizes. */
    fun reader(data: ByteArray): PacketReader = PacketReader(data, sizes)

    private fun readLoop() {
        try {
            while (true) {
                val length = input.readInt()
                val id = input.readInt()
                val flags = input.readUnsignedByte()
                val second = input.readUnsignedShort()
                val data = ByteArray(length - HEADER).also { input.readFully(it) }
                if (flags and REPLY_FLAG != 0) {
                    val waiting = pending[id] ?: continue
                    if (second == 0) waiting.complete(data) else waiting.completeExceptionally(JdwpException(second, "#$id"))
                } else if (second == EVENT_COMPOSITE) {
                    events.put(data)
                }
            }
        } catch (_: EOFException) {
        } catch (_: IOException) {
        } finally {
            closed = true
            val gone = IOException("JDWP connection closed")
            pending.values.forEach { it.completeExceptionally(gone) }
            events.put(END_OF_EVENTS)
        }
    }

    override fun close() {
        closed = true
        runCatching { socket.close() }
    }

    companion object {
        private const val HANDSHAKE = "JDWP-Handshake"
        private const val HEADER = 11
        private const val REPLY_FLAG = 0x80
        /** Command set 64 (Event), command 100 (Composite): how the VM sends events. */
        private const val EVENT_COMPOSITE = (64 shl 8) or 100
        private val EMPTY = ByteArray(0)
        const val DEFAULT_TIMEOUT_MS = 15_000L

        /** Queued in [events] once the connection ends: no event follows it. */
        val END_OF_EVENTS = ByteArray(0)

        /** Connect to a JDWP agent listening at [host]:[port] and complete the handshake. */
        fun connect(host: String, port: Int, timeoutMs: Int = 10_000): JdwpConnection {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val out = socket.getOutputStream()
                out.write(HANDSHAKE.toByteArray(Charsets.US_ASCII)); out.flush()
                val echo = ByteArray(HANDSHAKE.length)
                DataInputStream(socket.getInputStream()).readFully(echo)
                if (String(echo, Charsets.US_ASCII) != HANDSHAKE) throw IOException("not a JDWP agent at $host:$port")
                socket.soTimeout = 0
            } catch (e: Throwable) {
                runCatching { socket.close() }
                throw e
            }
            return JdwpConnection(socket).also { it.reader.start() }
        }
    }
}
