package dev.ide.ui.screens

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import dev.ide.ui.IdeUiState
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiActionContext
import dev.ide.ui.backend.UiActionItem
import dev.ide.ui.backend.UiActionPlaces
import dev.ide.ui.backend.UiActionResult
import dev.ide.ui.ext.UiActionHost
import dev.ide.ui.theme.CodeAssistTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A plugin's `UI_ACTION_EP` action placed in the More menu, the ⋯ overflow or a tab's menu used to resolve on
 * the engine side and then never be asked for: the UI only queried the palette, the editor, the main toolbar
 * and the file tree. These pin that the surfaces ask the backend for their own place, and that running a row
 * invokes it with that place.
 */
class PlacedActionsTest {

    private class PlacingBackend : StubBackend() {
        val asked = ArrayList<UiActionContext>()
        val invoked = ArrayList<Pair<String, UiActionContext>>()
        override fun actionsFor(ctx: UiActionContext): List<UiActionItem> {
            synchronized(asked) { asked += ctx }
            return when (ctx.place) {
                UiActionPlaces.MORE_MENU -> listOf(UiActionItem("hello.more", "Say hello"))
                UiActionPlaces.MAIN_OVERFLOW -> listOf(UiActionItem("hello.overflow", "Overflow hello"))
                UiActionPlaces.EDITOR_TAB -> listOf(UiActionItem("hello.tab", "Tab hello", enabled = false))
                else -> emptyList()
            }
        }
        override suspend fun invokeAction(id: String, ctx: UiActionContext): UiActionResult {
            synchronized(invoked) { invoked += id to ctx }
            return UiActionResult()
        }
    }

    private class NoHost(override val backend: IdeBackend) : UiActionHost {
        override fun navigate(destination: String) {}
        override fun toggleTheme() {}
        override fun openFile(path: String, offset: Int) {}
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun resolve(state: IdeUiState, place: String, path: String?): List<UiActionItem> {
        var seen: List<UiActionItem> = emptyList()
        val scene = ImageComposeScene(width = 400, height = 400, density = Density(1f)) {
            CodeAssistTheme(dark = true) {
                val placed = rememberPlacedActions(state, place, path)
                seen = placed
                MoreSheetContent(
                    host = NoHost(state.backend),
                    modifier = Modifier.fillMaxWidth(),
                    placedActions = placed,
                )
            }
        }
        try {
            // produceState resolves on Dispatchers.Default; render frames until it lands.
            runBlocking {
                withTimeout(5_000) {
                    var t = 0L
                    while (seen.isEmpty()) {
                        scene.render(t); t += 16_000_000L
                        Thread.sleep(5); yield()
                    }
                }
            }
            scene.render()
        } finally {
            scene.close()
        }
        return seen
    }

    @Test
    fun eachSurfaceAsksForItsOwnPlace() {
        val backend = PlacingBackend()
        val state = IdeUiState(backend, mainDispatcher = Dispatchers.Unconfined, ioDispatcher = Dispatchers.Unconfined)

        assertEquals(listOf("hello.more"), resolve(state, UiActionPlaces.MORE_MENU, "/p/A.kt").map { it.id })
        assertEquals(listOf("hello.overflow"), resolve(state, UiActionPlaces.MAIN_OVERFLOW, "/p/A.kt").map { it.id })
        val tab = resolve(state, UiActionPlaces.EDITOR_TAB, "/p/B.kt")
        assertEquals(listOf("hello.tab" to false), tab.map { it.id to it.enabled }, "disabled stays disabled")

        val tabAsk = synchronized(backend.asked) { backend.asked.last { it.place == UiActionPlaces.EDITOR_TAB } }
        assertEquals("/p/B.kt", tabAsk.activeFilePath, "a tab's menu resolves for that tab's file")
    }

    @Test
    fun runningARowInvokesItWithItsPlace() {
        val backend = PlacingBackend()
        val state = IdeUiState(backend, mainDispatcher = Dispatchers.Unconfined, ioDispatcher = Dispatchers.Unconfined)
        val scope = CoroutineScope(Dispatchers.Unconfined)

        state.launchPlacedAction(scope, "hello.more", UiActionPlaces.MORE_MENU, "/p/A.kt", navigate = {})
        state.launchPlacedAction(scope, "hello.tab", UiActionPlaces.EDITOR_TAB, "/p/B.kt", navigate = {})

        assertEquals(
            listOf(
                Triple("hello.more", UiActionPlaces.MORE_MENU, "/p/A.kt"),
                Triple("hello.tab", UiActionPlaces.EDITOR_TAB, "/p/B.kt"),
            ),
            backend.invoked.map { (id, ctx) -> Triple(id, ctx.place, ctx.activeFilePath) },
        )
    }
}
