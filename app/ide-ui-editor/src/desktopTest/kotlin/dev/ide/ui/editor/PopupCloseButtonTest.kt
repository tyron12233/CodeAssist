package dev.ide.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiCompletionItem
import dev.ide.ui.backend.UiCompletionKind
import dev.ide.ui.backend.UiSignature
import dev.ide.ui.backend.UiSignatureHelp
import dev.ide.ui.backend.UiSignatureParam
import dev.ide.ui.theme.CodeAssistTheme
import dev.ide.ui.theme.Ide
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The touch close button beside the completion list and the parameter info: a tap on it closes the popup, and a
 * tap on the popup itself does not. Also writes `popup-close-*.png` snapshots.
 */
class PopupCloseButtonTest {
    private val items = listOf("append", "apply", "asList").map {
        UiCompletionItem(it, it, "(): Unit", "kotlin", null, UiCompletionKind.Method, 0)
    }

    private val help = run {
        val label = "Text(text: String, modifier: Modifier, color: Color)"
        val params = listOf("text: String", "modifier: Modifier", "color: Color").map { p ->
            val start = label.indexOf(p)
            UiSignatureParam(p, start, start + p.length)
        }
        UiSignatureHelp(listOf(UiSignature(label, params)), activeSignature = 0, activeParameter = 1)
    }

    @Test
    fun completionCloses() {
        var closed = 0
        val counts = tapAround("popup-close-completion.png", onPopup = Offset(PAD + 40f, PAD + 20f), count = { closed }) {
            CompletionList(items, selectedIndex = 0, prefix = "ap", width = POPUP_W.dp, onPick = {}, onHover = {}, docsBeside = false, onClose = { closed++ })
        }
        assertEquals(listOf(0, 1), counts, "a tap on the list leaves it open; one on the close button closes it")
    }

    /** With the docs beside the list (wide panes), the button sits between them, next to the list. */
    @Test
    fun completionWithDocsBesideClosesFromBetweenListAndDocs() {
        var closed = 0
        val documented = items.mapIndexed { i, it -> if (i == 0) it.copy(documentation = "Appends to the end.") else it }
        val counts = tapAround("popup-close-completion-wide.png", onPopup = Offset(PAD + 40f, PAD + 20f), count = { closed }, gap = 6f) {
            CompletionList(documented, selectedIndex = 0, prefix = "ap", width = POPUP_W.dp, onPick = {}, onHover = {}, docsBeside = true, onClose = { closed++ })
        }
        assertEquals(listOf(0, 1), counts)
    }

    @Test
    fun parameterInfoCloses() {
        var closed = 0
        val counts = tapAround("popup-close-signature.png", onPopup = Offset(PAD + 40f, PAD + 10f), count = { closed }) {
            WithPopupClose(onClose = { closed++ }) {
                SignatureHelpPopup(help, modifier = Modifier.weight(1f, fill = false).width(POPUP_W.dp))
            }
        }
        assertEquals(listOf(0, 1), counts, "a tap on the panel leaves it open; one on the close button closes it")
    }

    /**
     * Renders [content] at the top start, taps [onPopup] and then the close button (right of the [POPUP_W] popup,
     * 4dp gap, 28dp button), and returns [count] read after each tap.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun tapAround(png: String, onPopup: Offset, count: () -> Int, gap: Float = 4f, content: @Composable () -> Unit): List<Int> {
        val scene = ImageComposeScene(width = 1700, height = 400, density = Density(DENSITY)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(Ide.colors.editorBg).padding(PAD.dp)) { content() }
            }
        }
        val counts = mutableListOf<Int>()
        try {
            scene.render()
            File(OUT_DIR, png).writeBytes(scene.render(16_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            val button = Offset(PAD + POPUP_W + gap + 14f, PAD + 14f)
            var time = 32_000_000L
            for (dp in listOf(onPopup, button)) {
                val px = Offset(dp.x * DENSITY, dp.y * DENSITY)
                scene.sendPointerEvent(PointerEventType.Press, px)
                scene.sendPointerEvent(PointerEventType.Release, px)
                scene.render(time); time += 400_000_000L // past the double-tap window
                counts += count()
            }
        } finally {
            scene.close()
        }
        return counts
    }

    private companion object {
        const val PAD = 8f
        const val POPUP_W = 300
        const val DENSITY = 2f
        val OUT_DIR = File(System.getProperty("java.io.tmpdir"), "codeassist-snapshots").apply { mkdirs() }
    }
}
