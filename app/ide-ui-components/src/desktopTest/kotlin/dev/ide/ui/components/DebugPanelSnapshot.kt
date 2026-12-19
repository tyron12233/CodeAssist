package dev.ide.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.DebugService
import dev.ide.ui.backend.UiDebugFrame
import dev.ide.ui.backend.UiDebugState
import dev.ide.ui.backend.UiDebugStatus
import dev.ide.ui.backend.UiDebugVariable
import dev.ide.ui.backend.UiPauseReason
import dev.ide.ui.theme.CodeAssistTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test

/** The debugger panel paused at a breakpoint, narrow (phone) and wide: a visual snapshot, not an assertion. */
class DebugPanelSnapshot {
    private val paused = UiDebugState(
        status = UiDebugStatus.Paused,
        reason = UiPauseReason.Breakpoint,
        threadName = "main",
        frames = listOf(
            UiDebugFrame("com.acme.Main", "square", "Main.java", "/p/Main.java", 15),
            UiDebugFrame("com.acme.Main", "main", "Main.java", "/p/Main.java", 8),
            UiDebugFrame("java.lang.Thread", "run", null, null, null),
        ),
        variables = listOf(
            UiDebugVariable("x", "int", "1"),
            UiDebugVariable("label", "String", "\"sum\""),
            UiDebugVariable("p", "Point", "Point@42", ref = 42),
            UiDebugVariable("values", "int[]", "int[3]", ref = 43),
        ),
    )

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun render() {
        for ((name, w, h) in listOf(Triple("debug-panel-narrow.png", 760, 900), Triple("debug-panel-wide.png", 1700, 560))) {
            val scene = ImageComposeScene(width = w, height = h, density = Density(2f)) {
                CodeAssistTheme(dark = true) {
                    Box(Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.surface).padding(12.dp)) {
                        DebugPanel(DebugService.Unsupported, paused)
                    }
                }
            }
            try {
                scene.render()
                File(System.getProperty("java.io.tmpdir"), "codeassist-snapshots/$name").apply { parentFile?.mkdirs() }
                    .writeBytes(scene.render(16_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            } finally {
                scene.close()
            }
        }
    }
}
