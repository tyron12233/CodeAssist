package dev.ide.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ide.ui.theme.CodeAssistTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The selection bar's buttons under a finger. A finger never holds perfectly still: between touching down and
 * lifting, the screen reports it moving by a pixel or by nothing at all. A mouse click has no such event in it,
 * which is why a bar that works on desktop can be dead on a phone.
 */
@OptIn(ExperimentalComposeUiApi::class)
class SelectionBarTouchTest {

    /** What a tap at [x] on the bar reached, with [moves] reports of the finger in between down and up. */
    private fun tap(x: Float, moves: Int): List<String> {
        val reached = ArrayList<String>()
        val scene = ImageComposeScene(width = 330, height = 120, density = Density(1f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize()) {
                    // The list the bar is drawn over: a touch on the bar must not fall through to it.
                    Box(Modifier.fillMaxSize().clickable { reached += "row" })
                    SelectionBar(
                        modifier = Modifier.width(330.dp).align(Alignment.TopCenter),
                        count = 1,
                        onClear = { reached += "clear" },
                        onCut = { reached += "cut" },
                        onCopy = { reached += "copy" },
                        onDelete = { reached += "delete" },
                        moreMenu = {},
                    )
                }
            }
        }
        try {
            var frame = 0L
            scene.render(frame)
            var stamp = 0L
            val y = 24f
            scene.sendPointerEvent(PointerEventType.Press, Offset(x, y), type = PointerType.Touch, timeMillis = stamp)
            repeat(moves) { i ->
                stamp += 16
                scene.sendPointerEvent(PointerEventType.Move, Offset(x + (i % 2), y), type = PointerType.Touch, timeMillis = stamp)
                frame += FRAME_NS; scene.render(frame)
            }
            scene.sendPointerEvent(PointerEventType.Release, Offset(x, y), type = PointerType.Touch, timeMillis = stamp + 16)
            repeat(10) { frame += FRAME_NS; scene.render(frame) }
        } finally {
            scene.close()
        }
        return reached
    }

    @Test
    fun aTapWithNoMovementReachesEachButton() {
        assertEquals(listOf("clear"), tap(CLEAR_X, moves = 0))
        assertEquals(listOf("cut"), tap(CUT_X, moves = 0))
        assertEquals(listOf("copy"), tap(COPY_X, moves = 0))
        assertEquals(listOf("delete"), tap(DELETE_X, moves = 0))
    }

    @Test
    fun aFingerThatShiftsWhileItIsDownStillPressesTheButton() {
        assertEquals(listOf("clear"), tap(CLEAR_X, moves = 3))
        assertEquals(listOf("cut"), tap(CUT_X, moves = 3))
        assertEquals(listOf("copy"), tap(COPY_X, moves = 3))
        assertEquals(listOf("delete"), tap(DELETE_X, moves = 3))
    }

    @Test
    fun aTouchBetweenTheButtonsDoesNotReachTheListUnderTheBar() {
        assertEquals(emptyList(), tap(COUNT_X, moves = 0))
        assertEquals(emptyList(), tap(COUNT_X, moves = 3))
    }

    private companion object {
        const val FRAME_NS = 16_000_000L

        // The bar is 330 wide with 8 of padding each side; its buttons are 36 wide: clear at the start, then the
        // count, then cut, copy, delete and the overflow packed against the end.
        const val CLEAR_X = 26f
        const val COUNT_X = 110f
        const val CUT_X = 196f
        const val COPY_X = 232f
        const val DELETE_X = 268f
    }
}
