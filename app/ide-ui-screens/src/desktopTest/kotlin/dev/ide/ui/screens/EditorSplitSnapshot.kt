package dev.ide.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import dev.ide.ui.IdeUiState
import dev.ide.ui.PaneEdge
import dev.ide.ui.PaneLayoutPreset
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.BuildState
import dev.ide.ui.backend.IndexUiStatus
import dev.ide.ui.theme.CodeAssistTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The editor split into panes, rendered off-screen (for eyeballing) and driven with a real pointer. */
@OptIn(ExperimentalComposeUiApi::class)
class EditorSplitSnapshot {

    private val disk = mapOf(
        "/p/Main.kt" to (1..60).joinToString("\n") { "fun line$it() = println(\"main $it\")" },
        "/p/Util.kt" to (1..60).joinToString("\n") { "val util$it = $it * 2" },
        "/p/Other.kt" to "class Other\n",
    )

    private fun state(): IdeUiState {
        val backend = object : StubBackend() {
            override fun readFile(path: String) = disk[path] ?: ""
        }
        val s = IdeUiState(backend, mainDispatcher = Dispatchers.Unconfined, ioDispatcher = Dispatchers.Unconfined)
        runBlocking {
            s.openSuspend("/p/Main.kt", "Main.kt")
            s.openSuspend("/p/Util.kt", "Util.kt")
            s.openSuspend("/p/Other.kt", "Other.kt")
        }
        s.consoleOpen = false
        s.selectedLeftPanel = null
        return s
    }

    @Test
    fun renderSplits() {
        render("editor-split-columns.png", 1280, 760) { s ->
            val main = s.openFiles.first { it.name == "Main.kt" }
            s.moveToOtherPane(main) // Main on the right, Util + Other on the left
        }
        render("editor-split-same-file.png", 1280, 760) { s ->
            s.selectTab(0)
            val main = s.openFiles.first { it.name == "Main.kt" }
            main.session.setCaret(main.text.indexOf("line40"))
            s.splitPane(PaneEdge.Bottom) // the same file above and below, each with its own caret
            main.session.setCaret(main.text.indexOf("line3"))
        }
        render("editor-split-grid.png", 1280, 760) { s -> s.panes.applyPreset(PaneLayoutPreset.Grid) }
        // A phone shows the focused pane only, with every open file in its strip.
        render("editor-split-phone.png", 400, 820, compact = true) { s ->
            s.moveToOtherPane(s.openFiles.first { it.name == "Main.kt" })
        }
    }

    @Test
    fun draggingATabToAPanesRightEdgeSplitsIt() {
        val s = state()
        val scene = ImageComposeScene(width = 1280 * 2, height = 760 * 2, density = Density(2f)) {
            CodeAssistTheme(dark = true) { expanded(s) }
        }
        try {
            settle(scene)
            // The first tab (Main.kt), in the strip under the top bar; the editor's right edge is near x=1240dp.
            val start = findTab(scene, s)
            scene.sendPointerEvent(PointerEventType.Press, start)
            var p = start
            var t = 1_000_000_000L
            val end = Offset(1200f * 2, 420f * 2)
            repeat(30) { i ->
                p = start + (end - start) * ((i + 1) / 30f)
                t += 16_000_000L
                scene.sendPointerEvent(PointerEventType.Move, p)
                scene.render(t)
            }
            val png = scene.render(t + 16_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes
            File(System.getProperty("java.io.tmpdir"), "codeassist-snapshots/editor-split-dragging.png").apply { parentFile?.mkdirs() }.writeBytes(png)
            scene.sendPointerEvent(PointerEventType.Release, p)
            scene.render(t + 32_000_000L)
            assertTrue(s.panes.isSplit, "dropped by the right edge: the pane split")
            val (left, right) = s.panes.panes()
            assertEquals(listOf("Main.kt"), s.panes.filesOf(right).map { it.name })
            assertFalse(s.panes.filesOf(left).any { it.name == "Main.kt" }, "a drag moves the tab")
            assertSame(right, s.panes.focused)
        } finally {
            scene.close()
        }
    }

    @Test
    fun pressingInAPaneFocusesItAndBringsBackItsCaret() {
        val s = state()
        s.selectTab(0)
        val main = s.openFiles.first { it.name == "Main.kt" }
        val top = main.text.indexOf("line5")
        main.session.setCaret(top)
        s.splitPane(PaneEdge.Right) // right pane focused, same caret
        val (left, right) = s.panes.panes()
        main.session.setCaret(main.text.indexOf("line9"))
        val scene = ImageComposeScene(width = 1280 * 2, height = 760 * 2, density = Density(2f)) {
            CodeAssistTheme(dark = true) { expanded(s) }
        }
        try {
            settle(scene)
            assertSame(right, s.panes.focused)
            // Press in the left pane's editor, below its text: it takes the focus, and its caret comes back first.
            val inLeft = Offset(300f * 2, 700f * 2)
            scene.sendPointerEvent(PointerEventType.Press, inLeft)
            scene.render(2_000_000_000L)
            assertSame(left, s.panes.focused)
            assertTrue(s.panes.isPrimaryView(left, main.tabId))
            assertEquals(TextRange(main.text.indexOf("line9")), main.session.parkedSelections[right.id])
            scene.sendPointerEvent(PointerEventType.Release, inLeft)
            scene.render(2_100_000_000L)
        } finally {
            scene.close()
        }
    }

    /** The centre of the strip's first tab, found by its file name's position (the strip starts under the bar). */
    private fun findTab(scene: ImageComposeScene, s: IdeUiState): Offset {
        // Tabs are 40dp tall; the strip sits under the 52dp top bar. The first tab begins at the editor's left,
        // past the 44dp stripe, padded 8dp: its label is well inside 60..110dp.
        return Offset(90f * 2, 72f * 2)
    }

    private fun settle(scene: ImageComposeScene) {
        scene.render()
        var t = 0L
        repeat(20) { t += 32_000_000L; scene.render(t) }
    }

    private fun render(name: String, wDp: Int, hDp: Int, compact: Boolean = false, setup: (IdeUiState) -> Unit) {
        val s = state()
        setup(s)
        val scene = ImageComposeScene(width = wDp * 2, height = hDp * 2, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                if (compact) CompactLayout(
                    state = s,
                    onToggleTheme = {}, onOpenHub = {}, onOpenIconManager = {},
                    indexStatus = IndexUiStatus(), buildState = BuildState(),
                    onNewFile = { _, _ -> }, onNewFolder = { _, _ -> }, onNewResource = {}, onNewImageAsset = {},
                    onNewSource = { _, _, _ -> }, onFileOp = { },
                    onOpenDependencies = {}, onOpenModuleConfig = {}, onCloseProject = {},
                    fileActions = FileActions.None,
                ) else expanded(s)
            }
        }
        try {
            settle(scene)
            val png = scene.render(2_000_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes
            val out = File(System.getProperty("java.io.tmpdir"), "codeassist-snapshots/$name").apply { parentFile?.mkdirs() }
            out.writeBytes(png)
            println("wrote snapshot: $out")
        } finally {
            scene.close()
        }
    }

    @Composable
    private fun expanded(state: IdeUiState) = ExpandedLayout(
        state = state,
        onToggleTheme = {}, onOpenHub = {}, onOpenIconManager = {},
        indexStatus = IndexUiStatus(), buildState = BuildState(),
        onNewFile = { _, _ -> }, onNewFolder = { _, _ -> }, onNewResource = {}, onNewImageAsset = {},
        onNewSource = { _, _, _ -> }, onFileOp = { },
        onOpenDependencies = {}, onOpenModuleConfig = {}, onCloseProject = {},
        fileActions = FileActions.None,
    )
}
