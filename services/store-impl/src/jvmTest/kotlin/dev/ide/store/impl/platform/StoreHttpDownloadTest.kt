package dev.ide.store.impl.platform

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A download reaches its target only whole. Before, the body streamed straight into the target, so a
 * process that died mid-body left a truncated file that the media cache then served as cached for good.
 */
class StoreHttpDownloadTest {

    private val dir = kotlin.io.path.createTempDirectory("store-http-download").toFile()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/ok") { ex ->
            val body = ByteArray(1000) { it.toByte() }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        createContext("/cut") { ex ->
            // Promise more than is sent, then hang up: the client sees a premature end of stream.
            ex.sendResponseHeaders(200, 100_000)
            ex.responseBody.write(ByteArray(10))
            ex.responseBody.flush()
            ex.close()
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"

    @AfterTest
    fun tearDown() {
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun leftovers() = dir.listFiles().orEmpty().filter { it.name.endsWith(".part") }

    @Test
    fun aCompleteDownloadLandsAtTheTargetWithNoPartLeft() {
        val target = File(dir, "shot.png")
        val reply = StoreHttp(5_000, 5_000).download("$base/ok", emptyMap(), target.absolutePath, hash = true)

        assertTrue(reply.ok)
        assertEquals(1000, target.length())
        assertContentEquals(ByteArray(1000) { it.toByte() }, target.readBytes())
        assertTrue(leftovers().isEmpty(), "the .part outlived its move")
    }

    @Test
    fun anInterruptedDownloadLeavesNeitherATruncatedTargetNorAPart() {
        val target = File(dir, "shot.png")
        val reply = StoreHttp(5_000, 5_000).download("$base/cut", emptyMap(), target.absolutePath)

        assertFalse(reply.ok)
        assertFalse(target.exists(), "a truncated body reached the target")
        assertTrue(leftovers().isEmpty(), "the .part was not cleaned up")
    }

    @Test
    fun anOversizedBodyLeavesNoPart() {
        val target = File(dir, "shot.png")
        val reply = StoreHttp(5_000, 5_000).download("$base/ok", emptyMap(), target.absolutePath, limitBytes = 100)

        assertTrue(reply.tooLarge)
        assertFalse(target.exists())
        assertTrue(leftovers().isEmpty())
    }

    @Test
    fun aRefreshReplacesTheExistingFileInOneStep() {
        val target = File(dir, "shot.png").apply { writeBytes(byteArrayOf(9, 9)) }
        val reply = StoreHttp(5_000, 5_000).download("$base/ok", emptyMap(), target.absolutePath)

        assertTrue(reply.ok)
        assertEquals(1000, target.length())
        assertTrue(leftovers().isEmpty())
    }
}
