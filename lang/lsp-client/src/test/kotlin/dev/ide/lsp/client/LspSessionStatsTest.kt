package dev.ide.lsp.client

import dev.ide.lang.LanguageId
import dev.ide.lsp.LanguageServerConnection
import dev.ide.lsp.LanguageServerContext
import dev.ide.lsp.LanguageServerDefinition
import dev.ide.platform.log.Log
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonObject
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The numbers a session reports to its host as it ends, for the performance report: once, however it ends. */
class LspSessionStatsTest {
    private val root: Path = Files.createTempDirectory("lsp-stats").toRealPath()
    private val stats = CopyOnWriteArrayList<Triple<Long?, Long?, Boolean>>()
    private val started = CopyOnWriteArrayList<Long>()
    private var manager: LspSessionManager? = null

    @AfterTest
    fun tearDown() {
        manager?.close()
        root.toFile().deleteRecursively()
    }

    private fun manager(): LspSessionManager = LspSessionManager(object : LspSessionManager.Host {
        override fun projectRootFor(file: Path): Path = root
        override fun sessionStats(definition: LanguageServerDefinition, startMs: Long?, peakRssMb: Long?, ok: Boolean) {
            stats += Triple(startMs, peakRssMb, ok)
        }
        override fun sessionStarted(definition: LanguageServerDefinition, startMs: Long) {
            started += startMs
        }
    }).also { manager = it }

    private fun awaitState(s: LspSession, state: LspSession.State) {
        val deadline = System.currentTimeMillis() + 5_000
        while (s.state != state && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(state, s.state)
    }

    @Test
    fun aCleanShutdownReportsItsHandshakeTimeOnce() {
        val server = FakeLanguageServer()
        val m = manager()
        val s = assertNotNull(m.sessionFor(server.definition, root.resolve("a.toy")))
        awaitState(s, LspSession.State.READY)
        // Reported as soon as the handshake is done: a session on a phone is often killed without ever ending.
        assertEquals(1, started.size, "$started")
        s.shutdown()
        s.shutdown()
        assertEquals(1, stats.size, "$stats")
        val (startMs, peakRssMb, ok) = stats.single()
        assertTrue(ok)
        assertNotNull(startMs)
        assertTrue(startMs >= 0)
        // An in-process fake has no process to read: no memory figure rather than a made-up one.
        assertNull(peakRssMb)
    }

    @Test
    fun aCrashReportsNotOk() {
        val dying = object : LanguageServerDefinition {
            override val id = "dying"
            override val languages = setOf(LanguageId("toy"))
            override fun start(context: LanguageServerContext): LanguageServerConnection {
                val clientOut = PipedOutputStream()
                val serverIn = PipedInputStream(clientOut, 1 shl 16)
                val serverOut = PipedOutputStream()
                val clientIn = PipedInputStream(serverOut, 1 shl 16)
                val server = JsonRpcConnection(serverIn, serverOut, "dying", Log.logger("dying"))
                server.requestHandler = JsonRpcConnection.RequestHandler { method, _ ->
                    if (method == "initialize") {
                        Thread { Thread.sleep(50); runCatching { serverOut.close() } }.start()
                        buildJsonObject { putJsonObject("capabilities") {} }
                    } else null
                }
                server.start()
                return LanguageServerConnection(clientIn, clientOut, null) { server.close() }
            }
        }
        val s = assertNotNull(manager().sessionFor(dying, root.resolve("a.toy")))
        awaitState(s, LspSession.State.FAILED)
        val deadline = System.currentTimeMillis() + 2_000
        while (stats.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, stats.size, "$stats")
        assertEquals(false, stats.single().third)
    }

    @Test
    fun aProcessServerHasItsPid() {
        // Any executable that reads stdin will do; it is closed straight away.
        val c = LanguageServerConnection.process(listOf("cat"))
        try {
            assertTrue(c.pid > 0, "pid ${c.pid}")
        } finally {
            c.close()
        }
    }
}
