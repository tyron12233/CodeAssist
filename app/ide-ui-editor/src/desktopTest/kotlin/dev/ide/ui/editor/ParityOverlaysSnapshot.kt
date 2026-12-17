package dev.ide.ui.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.UiNavKind
import dev.ide.ui.backend.UiNavOption
import dev.ide.ui.backend.UiNavTarget
import dev.ide.ui.backend.UiRenameTarget
import dev.ide.ui.theme.CodeAssistTheme
import dev.ide.ui.theme.Ide
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The popups and bars the navigation and multi-edit features add, drawn off screen to PNGs under
 * `<java.io.tmpdir>/codeassist-snapshots` for a look at how they actually lay out.
 */
class ParityOverlaysSnapshot {

    @OptIn(ExperimentalComposeUiApi::class)
    private fun render(name: String, width: Int, height: Int, content: @Composable () -> Unit) {
        val scene = ImageComposeScene(width, height, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Column(
                    Modifier.fillMaxSize().background(Ide.colors.editorBg).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) { content() }
            }
        }
        try {
            // Past the entrance animations: the toolbar's items cascade in over their first few hundred ms.
            var image = scene.render()
            for (frame in 1..60) image = scene.render(frame * 16_000_000L)
            val out = File(File(System.getProperty("java.io.tmpdir"), "codeassist-snapshots").apply { mkdirs() }, "$name.png")
            out.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            assertTrue(out.length() > 0)
        } finally {
            scene.close()
        }
    }

    @Test
    fun goToMenuAndHierarchy() = render("parity-nav", 760, 1100) {
        val target = UiNavTarget("/p/Shapes.kt", 10, "Round", "class")
        NavMenu(
            NavMenuState.Menu(
                listOf(
                    UiNavOption(UiNavKind.DECLARATION, listOf(target)),
                    UiNavOption(UiNavKind.USAGES, emptyList()),
                    UiNavOption(UiNavKind.CALLERS, emptyList()),
                    UiNavOption(UiNavKind.TYPE_HIERARCHY, emptyList()),
                ),
                UiRenameTarget("area", "function"),
            ),
            actions = emptyList(), width = 300.dp, onOption = {}, onAction = {}, onPick = {},
        )
        NavMenu(
            NavMenuState.Results(
                listOf(
                    UiNavTarget("/p/Shapes.kt", 1, "Shape  ·  com.example.core", "class"),
                    UiNavTarget("/p/Shapes.kt", 2, "  ● Round", "class"),
                    UiNavTarget("/p/Shapes.kt", 3, "    Ball  ·  com.example.core", "class"),
                    UiNavTarget("/p/Shapes.kt", 4, "    Coin  ·  com.example.core", "class"),
                    UiNavTarget("/p/Use.kt", 5, "use  Use.kt:6", "method"),
                ),
            ),
            actions = emptyList(), width = 300.dp, onOption = {}, onAction = {}, onPick = {},
        )
    }

    @Test
    fun quickDefinitionAndBars() = render("parity-overlays", 1100, 1500) {
        QuickDefinitionPopup(
            QuickDefinition(
                "/p/Circle.kt", 40, "Circle.kt", 3,
                "class Circle(val r: Double) {\n    /** The area. */\n    fun area() = r * r\n\n    fun describe(): String {\n        return \"Circle of \$r\"\n    }\n}",
            ),
            onOpen = {},
        )
        InlineRenameBar(kind = "", busy = false, error = null, onApply = {}, onCancel = {}, occurrences = 3)
        InlineRenameBar(kind = "", busy = false, error = null, onApply = {}, onCancel = {}, columnLines = 4)
        SelectionToolbar(hasSelection = true, onCopy = {}, onCut = {}, onPaste = {}, onSelectAll = {}, onDocs = {}, onMenu = {}, onOccurrences = {})
        SelectionToolbar(hasSelection = true, onCopy = {}, onCut = {}, onPaste = {}, onSelectAll = {}, onDocs = {}, onMenu = {}, onColumn = {})
        RenamePopup(
            RenameUiState(0, "width: Int, height: Int", "area", "width: Int, height: Int", signature = true),
            busy = false, error = null, onChange = {}, onCommit = {}, onCancel = {},
        )
    }
}
