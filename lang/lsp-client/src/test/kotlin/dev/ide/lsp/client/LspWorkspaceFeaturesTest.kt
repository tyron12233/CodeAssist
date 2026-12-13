package dev.ide.lsp.client

import dev.ide.analysis.AnalysisTarget
import dev.ide.index.IndexService
import dev.ide.lang.CompilationContext
import dev.ide.lang.SourceAnalyzer
import dev.ide.lang.dom.TextRange
import dev.ide.lang.incremental.DocumentSnapshot
import dev.ide.model.Module
import dev.ide.platform.notify.ProgressHandle
import dev.ide.vfs.VirtualFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `workspace/symbol`, `textDocument/selectionRange` and `$/progress`, against the toy server. */
class LspWorkspaceFeaturesTest {
    private lateinit var root: Path
    private lateinit var server: FakeLanguageServer
    private lateinit var manager: LspSessionManager
    private lateinit var support: LspLanguageSupport
    private val rows = CopyOnWriteArrayList<Row>()

    class Row(val title: String) : ProgressHandle {
        override var detail: String? = null
        override var fraction: Float? = null
        @Volatile var finished = false
        override fun finish() { finished = true }
    }

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("lsp-ws-test").toRealPath()
        server = FakeLanguageServer()
        manager = LspSessionManager(object : LspSessionManager.Host {
            override fun projectRootFor(file: Path): Path? = root.takeIf { file.toAbsolutePath().startsWith(it) }
            override fun startProgress(definition: dev.ide.lsp.LanguageServerDefinition, title: String): ProgressHandle =
                Row(title).also { rows += it }
        })
        support = LspLanguageSupport(server.definition, manager)
    }

    @AfterTest
    fun tearDown() {
        manager.close()
        root.toFile().deleteRecursively()
    }

    private val analyzer: SourceAnalyzer by lazy {
        support.backend.createAnalyzer(object : CompilationContext {
            override val sourceRoots: List<VirtualFile> = emptyList()
        })
    }

    private fun file(name: String, text: String): VirtualFile {
        val p = root.resolve(name)
        p.writeText(text)
        return LspFile(p)
    }

    /** Open [text] at the server the way an editor does: parse it, then run diagnostics on it. */
    private fun open(name: String, text: String): Path {
        val f = file(name, text)
        val parsed = analyzer.incrementalParser.parseFull(object : DocumentSnapshot {
            override val file = f
            override val version = 1L
            override val text: CharSequence = text
            override fun length() = text.length
        })
        runBlocking {
            support.diagnostics.diagnose(object : AnalysisTarget {
                override val file = f
                override val parsed = parsed
                override val documentVersion = 1L
                override val resolver: SourceAnalyzer get() = analyzer
                override val index: IndexService get() = error("unused")
                override val module: Module get() = error("unused")
                override fun checkCanceled() {}
            })
        }
        return Path.of(f.path)
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(condition(), what)
    }

    private val sample = "fun greet() {\n  bad\n}\nfun greetAll() {}\ngreet()\n"

    @Test
    fun workspaceSymbolsComeOnlyFromAServerAlreadyRunning() {
        file("a.toy", sample)
        assertEquals(emptyList(), support.workspaceSymbols("greet", 10).map { it.name })
        assertTrue(manager.liveSessions().isEmpty(), "a search must not start a server")
        assertTrue("workspace/symbol" !in server.received)
    }

    @Test
    fun workspaceSymbolsArePlacedInTheirFile() {
        val path = open("a.toy", sample)
        val hits = support.workspaceSymbols("greet", 10).sortedBy { it.offset }
        assertEquals(listOf("greet", "greetAll"), hits.map { it.name })
        val first = hits.first()
        assertEquals(path, first.path)
        assertEquals(sample.indexOf("greet"), first.offset)
        assertEquals("method", first.kind)
        assertEquals("toy", first.container)
        assertEquals(1, support.workspaceSymbols("greet", 1).size, "the limit holds")
    }

    @Test
    fun expandSelectionClimbsTheServersChain() {
        val path = open("a.toy", sample)
        val caret = sample.indexOf("bad") + 1
        val word = support.expandSelection(path, sample, caret, caret)
        assertEquals(TextRange(sample.indexOf("bad"), sample.indexOf("bad") + 3), word)
        val line = support.expandSelection(path, sample, word!!.start, word.end)
        assertEquals("  bad", sample.substring(line!!.start, line.end))
        val whole = support.expandSelection(path, sample, line.start, line.end)
        assertEquals(TextRange(0, sample.length), whole)
        assertNull(support.expandSelection(path, sample, 0, sample.length), "nothing encloses the whole document")
    }

    @Test
    fun longWorkIsShownUpdatedAndEndedWhenTheServerGoesAway() {
        open("a.toy", sample)
        server.progress("quick", buildJsonObject { put("kind", "begin"); put("title", "Hover") })
        server.progress("quick", buildJsonObject { put("kind", "end") })
        server.progress("index", buildJsonObject { put("kind", "begin"); put("title", "Indexing"); put("percentage", 10) })
        waitFor("the long work is shown") { rows.isNotEmpty() }
        Thread.sleep(LspProgress.SHOW_AFTER_MS + 200)
        assertEquals(listOf("Toy server: Indexing"), rows.map { it.title }, "work that ended at once is never shown")
        val row = rows.single()
        assertEquals(0.1f, row.fraction)

        server.progress("index", buildJsonObject { put("kind", "report"); put("message", "3/6 files"); put("percentage", 50) })
        waitFor("a report updates the row") { row.fraction == 0.5f }
        assertEquals("3/6 files", row.detail)
        assertTrue(!row.finished)

        // The server never sends `end`: the row must still leave when the session does.
        manager.close()
        waitFor("the row is finished with the session") { row.finished }
    }

    @Test
    fun aDroppedSymbolQueryIsCancelledAtTheServer() {
        open("a.toy", sample)
        server.delays["workspace/symbol"] = 3_000
        val started = System.currentTimeMillis()
        val thrown = runCatching {
            support.workspaceSymbols("greet", 10) {
                if (System.currentTimeMillis() - started > 100) throw java.util.concurrent.CancellationException("dropped")
            }
        }.exceptionOrNull()
        assertTrue(thrown is java.util.concurrent.CancellationException, "the cancel reaches the caller: $thrown")
        assertTrue(System.currentTimeMillis() - started < 450, "returned before the request's own budget ran out")
        waitFor("the server is told to stop") { "$/cancelRequest" in server.received }
    }

    @Test
    fun aReportQueuedBehindTheEndOfASessionOpensNoRow() {
        val opened = CopyOnWriteArrayList<String>()
        val progress = LspProgress({ title -> opened += title; Row(title) }, showAfterMs = 50)
        progress.finishAll()
        progress.onProgress(buildJsonObject {
            put("token", "late")
            put("value", buildJsonObject { put("kind", "begin"); put("title", "Late") })
        })
        Thread.sleep(250)
        assertEquals(emptyList(), opened)
        assertEquals(0, progress.running)
    }

    @Test
    fun progressEndedBeforeItShowsNeverOpensARow() {
        val opened = CopyOnWriteArrayList<String>()
        val progress = LspProgress({ title -> opened += title; Row(title) }, showAfterMs = 100)
        progress.onProgress(buildJsonObject {
            put("token", 7)
            put("value", buildJsonObject { put("kind", "begin"); put("title", "Quick") })
        })
        progress.onProgress(buildJsonObject {
            put("token", "7")
            put("value", buildJsonObject { put("kind", "end") })
        })
        assertEquals(0, progress.running, "a numeric and a string token of the same value are one token")
        Thread.sleep(300)
        assertEquals(emptyList(), opened)
    }
}
