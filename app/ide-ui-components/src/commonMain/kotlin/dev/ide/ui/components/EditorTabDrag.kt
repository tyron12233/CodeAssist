package dev.ide.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import dev.ide.ui.PaneEdge
import dev.ide.ui.platform.touchInput
import dev.ide.ui.theme.Ca

/** An editor tab being dragged: which file, out of which pane, and the name the ghost under the pointer shows. */
class DraggedTab(val tabId: Long, val fromPane: Int, val name: String)

/** Where a dragged tab would land: into [paneId] itself ([edge] null), or split off toward [edge] of it. */
data class TabDrop(val paneId: Int, val edge: PaneEdge?)

/**
 * A tab dragged out of its strip, IntelliJ-style: drop it on another pane to move it there, or near a pane's
 * edge to split that pane with it. The host remembers one, provides it through [LocalEditorTabDrag] and handles
 * [onDrop]; tabs start drags ([editorTabDragSource]) and each pane registers its area ([editorPaneDropArea]) and
 * its tab strip ([editorPaneStripDropArea], which always means "into this pane"). Positions are in root
 * coordinates.
 */
@Stable
class EditorTabDragState(val onDrop: (DraggedTab, TabDrop) -> Unit) {
    var dragging by mutableStateOf<DraggedTab?>(null)
        private set
    var pointer by mutableStateOf(Offset.Zero)
        private set
    private val panes = mutableStateMapOf<Int, Rect>()
    /**
     * Whether the panes are laid out right to left. [PaneEdge.Left] and [PaneEdge.Right] are the pane's start and
     * end sides wherever they are drawn (a split adds the new pane before or after in the row, which mirrors), so
     * under RTL a pointer near the pane's physical left is near its end.
     */
    internal var rtl by mutableStateOf(false)
    private val strips = mutableStateMapOf<Int, Rect>()

    /** Where the tab would land if dropped now; null over no pane. */
    val target: TabDrop?
        get() {
            if (dragging == null) return null
            val p = pointer
            strips.entries.firstOrNull { it.value.contains(p) }?.let { return TabDrop(it.key, null) }
            val (id, r) = panes.entries.firstOrNull { it.value.contains(p) } ?: return null
            return TabDrop(id, edgeAt(r, p, rtl))
        }

    internal fun start(tab: DraggedTab, at: Offset) {
        dragging = tab
        pointer = at
    }

    internal fun moveBy(delta: Offset) { pointer += delta }

    internal fun end(drop: Boolean) {
        val tab = dragging
        val where = target
        dragging = null
        if (drop && tab != null && where != null) onDrop(tab, where)
    }

    internal fun setPane(id: Int, bounds: Rect) { panes[id] = bounds }
    internal fun removePane(id: Int) { panes.remove(id) }
    internal fun setStrip(id: Int, bounds: Rect) { strips[id] = bounds }
    internal fun removeStrip(id: Int) { strips.remove(id) }

    companion object {
        /** How far in from a pane's side still counts as that side, as a share of the pane. */
        const val EDGE_SHARE = 0.25f

        /**
         * The side of [r] that [p] is near, or null in the middle (drop into the pane). [rtl]: the pane is laid out
         * right to left, so its physical left side is [PaneEdge.Right] (its end).
         */
        fun edgeAt(r: Rect, p: Offset, rtl: Boolean = false): PaneEdge? {
            if (r.width <= 0f || r.height <= 0f) return null
            val fx = (p.x - r.left) / r.width
            val fy = (p.y - r.top) / r.height
            val near = minOf(fx, 1f - fx, fy, 1f - fy)
            if (near > EDGE_SHARE) return null
            return when (near) {
                fx -> if (rtl) PaneEdge.Right else PaneEdge.Left
                1f - fx -> if (rtl) PaneEdge.Left else PaneEdge.Right
                fy -> PaneEdge.Top
                else -> PaneEdge.Bottom
            }
        }
    }
}

val LocalEditorTabDrag = staticCompositionLocalOf<EditorTabDragState?> { null }

/**
 * Lets a tab be dragged out as [tab]. With a mouse the drag starts once the pointer moves past the touch slop.
 * On touch it starts when the finger moves after a long-press: the long-press alone still opens the tab's menu,
 * and a plain swipe still scrolls the strip. [onDragStart] lets the tab close that menu once the drag is real.
 */
fun Modifier.editorTabDragSource(tab: DraggedTab?, onDragStart: () -> Unit = {}): Modifier = composed {
    val drag = LocalEditorTabDrag.current
    if (drag == null || tab == null) return@composed this
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val latestTab by rememberUpdatedState(tab)
    val latestStart by rememberUpdatedState(onDragStart)
    val touch = touchInput
    val config = LocalViewConfiguration.current
    fun begin(local: Offset) {
        val c = coords
        if (c != null && c.isAttached) {
            drag.start(latestTab, c.localToRoot(local))
            latestStart()
        }
    }
    this.onGloballyPositioned { coords = it }
        .pointerInput(drag, touch) {
            if (!touch) {
                detectDragGestures(
                    onDragStart = ::begin,
                    onDragEnd = { drag.end(drop = true) },
                    onDragCancel = { drag.end(drop = false) },
                    onDrag = { change, delta -> change.consume(); drag.moveBy(delta) },
                )
                return@pointerInput
            }
            // Touch: wait out the long-press without taking the gesture (the strip scrolls a swipe, the tab's
            // long-click opens its menu), then start a drag once the finger travels past the slop.
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val pressedAt = down.uptimeMillis
                var moved = Offset.Zero
                var dragging = false
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) {
                        if (dragging) drag.end(drop = true)
                        break
                    }
                    val delta = change.positionChange()
                    if (dragging) {
                        change.consume()
                        drag.moveBy(delta)
                        continue
                    }
                    moved += delta
                    val held = change.uptimeMillis - pressedAt >= config.longPressTimeoutMillis
                    if (!held) {
                        // Moving before the long-press is a scroll or a tap: not ours.
                        if (moved.getDistance() > config.touchSlop) break
                        continue
                    }
                    if (moved.getDistance() > config.touchSlop) {
                        dragging = true
                        change.consume()
                        begin(change.position)
                    }
                }
                if (dragging && drag.dragging != null) drag.end(drop = false)
            }
        }
}

/** Registers the element as editor pane [paneId]'s area: a dragged tab over it lands in it or by its edges. */
fun Modifier.editorPaneDropArea(paneId: Int): Modifier = composed {
    val drag = LocalEditorTabDrag.current ?: return@composed this
    DisposableEffect(drag, paneId) { onDispose { drag.removePane(paneId) } }
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    androidx.compose.runtime.SideEffect { drag.rtl = rtl }
    this.onGloballyPositioned { drag.setPane(paneId, it.boundsInRoot()) }
}

/** Registers the element as pane [paneId]'s tab strip: a tab dropped on it joins the pane, wherever it lands. */
fun Modifier.editorPaneStripDropArea(paneId: Int): Modifier = composed {
    val drag = LocalEditorTabDrag.current ?: return@composed this
    DisposableEffect(drag, paneId) { onDispose { drag.removeStrip(paneId) } }
    this.onGloballyPositioned { drag.setStrip(paneId, it.boundsInRoot()) }
}

/**
 * Drawn over pane [paneId] while a tab is dragged above it: the part of the pane the tab would take, so the
 * user sees the split before letting go (the whole pane for a move into it, a half for a split).
 */
@Composable
fun EditorPaneDropPreview(paneId: Int, modifier: Modifier = Modifier) {
    val drag = LocalEditorTabDrag.current ?: return
    val target = drag.target?.takeIf { it.paneId == paneId } ?: return
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(Ca.radius.md)
    BoxWithConstraints(modifier.fillMaxSize().padding(4.dp)) {
        val halfW = maxWidth / 2
        val halfH = maxHeight / 2
        val area = when (target.edge) {
            null -> Modifier.fillMaxSize()
            PaneEdge.Left -> Modifier.size(halfW, maxHeight)
            PaneEdge.Right -> Modifier.offset(x = halfW).size(halfW, maxHeight)
            PaneEdge.Top -> Modifier.size(maxWidth, halfH)
            PaneEdge.Bottom -> Modifier.offset(y = halfH).size(maxWidth, halfH)
        }
        Box(
            area
                .background(scheme.primary.copy(alpha = 0.16f), shape)
                .border(2.dp, scheme.primary.copy(alpha = 0.7f), shape),
        )
    }
}

/** The dragged tab under the pointer. Place it in a full-size box covering the window; it positions itself. */
@Composable
fun EditorTabDragGhost() {
    val drag = LocalEditorTabDrag.current ?: return
    val tab = drag.dragging ?: return
    var origin by remember { mutableStateOf(Offset.Zero) }
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
        Row(
            Modifier
                .followPointer(gapX = 12, gapY = 12) { drag.pointer - origin }
                .background(scheme.inverseSurface, RoundedCornerShape(Ca.radius.md))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TabFileIcon(tab.name)
            Text(
                tab.name,
                Modifier.padding(start = 6.dp),
                style = MaterialTheme.typography.labelMedium,
                color = scheme.inverseOnSurface,
            )
        }
    }
}
