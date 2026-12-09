package dev.ide.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import dev.ide.ui.IdeUiState
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.UiActionContext
import dev.ide.ui.backend.UiActionPlaces
import dev.ide.ui.backend.UiActionResult
import dev.ide.ui.ext.AppCommandHost
import dev.ide.ui.theme.CodeAssistTheme
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A key bound to a plugin's own action (`KEY_BINDING_EP`) runs that action. The keymap resolved such a key, and
 * then neither the editor nor the app's command runner knew the id, so the key was dropped and typed as text.
 */
class PluginKeyBindingTest {

    private class RecordingBackend : StubBackend() {
        val invoked = mutableListOf<Pair<String, String>>()

        override suspend fun invokeAction(id: String, ctx: UiActionContext): UiActionResult {
            invoked += id to ctx.place
            return UiActionResult()
        }
    }

    @Test
    fun aKeyBoundToAPluginActionRunsIt() {
        val backend = RecordingBackend()
        val state = IdeUiState(backend, mainDispatcher = Dispatchers.Unconfined, ioDispatcher = Dispatchers.Unconfined)
        val scene = ImageComposeScene(width = 400, height = 300, density = Density(1f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize()) { AppShortcutsHost(state, onOpenSettings = {}, onNewFile = {}) }
            }
        }
        try {
            scene.render()
            assertTrue(AppCommandHost.run("com.example.hello.greet"), "a plugin's id is taken, not dropped")
            scene.render(16_000_000L)
            scene.render(32_000_000L)
            assertEquals(listOf("com.example.hello.greet" to UiActionPlaces.COMMAND_PALETTE), backend.invoked)

            assertFalse(AppCommandHost.run("editor.noSuchCommand"), "the IDE's own ids are not sent to plugins")
            scene.render(48_000_000L)
            assertEquals(1, backend.invoked.size)
        } finally {
            scene.close()
        }
    }
}
