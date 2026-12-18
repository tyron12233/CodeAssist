package dev.ide.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import dev.ide.ui.PaneEdge
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A tab dropped by a pane's side splits it on that side. The sides are the pane's start and end, as the split row
 * lays them out, so under RTL the physical left is the end.
 */
class EditorTabDropEdgeTest {
    private val pane = Rect(0f, 0f, 400f, 300f)

    @Test
    fun theLeftSideIsTheStartLeftToRight() {
        assertEquals(PaneEdge.Left, EditorTabDragState.edgeAt(pane, Offset(20f, 150f)))
        assertEquals(PaneEdge.Right, EditorTabDragState.edgeAt(pane, Offset(380f, 150f)))
    }

    @Test
    fun theLeftSideIsTheEndRightToLeft() {
        assertEquals(PaneEdge.Right, EditorTabDragState.edgeAt(pane, Offset(20f, 150f), rtl = true))
        assertEquals(PaneEdge.Left, EditorTabDragState.edgeAt(pane, Offset(380f, 150f), rtl = true))
        assertEquals(PaneEdge.Top, EditorTabDragState.edgeAt(pane, Offset(200f, 10f), rtl = true))
        assertEquals(null, EditorTabDragState.edgeAt(pane, Offset(200f, 150f), rtl = true))
    }
}
