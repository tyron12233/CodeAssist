package dev.ide.ui.editor

import androidx.compose.ui.input.pointer.areAnyPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.Scrollable2DState
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.gestures.scrollable2D
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onInterceptKeyBeforeSoftKeyboard
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.ide.ui.editor.core.EditorImeHandle
import dev.ide.ui.editor.core.EditorImeOptions
import dev.ide.ui.editor.core.EditorSession
import dev.ide.ui.editor.core.editorTextInput
import dev.ide.ui.platform.isMouse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * The editor's input plumbing as a single [Modifier] chain: platform IME bridge + focus + key events, pinch-to-
 * zoom, scrolling (2D or orientation-locked), mouse-hover fold hints, and the touch/mouse tap + drag-to-select
 * gestures. Extracted from [CodeEditor] so its emission composable stays under ART's per-method instruction
 * limit; the drawing pass ([drawEditor]) stays with the render state in [CodeEditor].
 *
 * Not `@Composable`: every modifier used here is a plain node (no composition needed), so this builder carries
 * no group scaffolding of its own. The gesture blocks read live geometry through [geometry]'s methods; the
 * pointer-input keys ([metrics]/[gutterWidthPx]/[wrapActive]) are the explicit values the gestures captured, so
 * a zoom re-launches them exactly as before.
 */
internal fun Modifier.editorInput(
    session: EditorSession,
    geometry: EditorGeometry,
    interaction: EditorInteraction,
    acts: EditorActionsController,
    completion: CompletionController,
    focus: FocusRequester,
    editorIme: EditorImeHandle,
    scope: CoroutineScope,
    softKeyboardSuggestions: Boolean,
    metrics: EditorMetrics,
    gutterWidthPx: Float,
    wrapActive: Boolean,
    pinchZoom: Boolean,
    liveScale: State<Float>,
    onFontScaleChange: (Float) -> Unit,
    useTwoAxisScroll: Boolean,
    scroll2D: Scrollable2DState,
    vScroll: ScrollableState,
    hScroll: ScrollableState,
    onViewportSize: (IntSize) -> Unit,
    onContentPositioned: (Offset) -> Unit,
    onFocusedChange: (Boolean) -> Unit,
    onDismissQuickDoc: () -> Unit,
    onPreviewKey: (KeyEvent) -> Boolean,
    /** Keys taken before the soft keyboard sees them (Escape/Back closing the completion list). */
    onPreImeKey: (KeyEvent) -> Boolean,
    onKey: (KeyEvent) -> Boolean,
    /** Mouse rest/link tracking for hover popups and Ctrl/⌘-click (see [EditorHoverState]). */
    hover: EditorHoverState,
    /** A right-click at this pane position: open the context menu there. */
    onContextMenu: (Offset) -> Unit,
    /** A Ctrl/⌘-click on the identifier at this offset: go to its declaration. */
    onLinkClick: (Int) -> Unit,
): Modifier = this
    .fillMaxSize()
    .onSizeChanged { onViewportSize(it) }
    .onGloballyPositioned { onContentPositioned(it.positionInWindow()) }
    .editorTextInput(session, editorIme, EditorImeOptions(softKeyboardSuggestions))
    .focusRequester(focus)
    .onFocusChanged { onFocusedChange(it.isFocused) }
    .focusable()
    .onInterceptKeyBeforeSoftKeyboard(onPreImeKey)
    .onPreviewKeyEvent(onPreviewKey)
    .onKeyEvent(onKey)
    // pinch-to-zoom: a 2-finger gesture scales the editor font. Watched on the Initial pass (outer→inner) so a
    // pinch is claimed for zoom BEFORE the scroll containers below treat the two-finger movement as a pan. Acts
    // ONLY when ≥2 fingers are down, so single-finger scroll/selection still flow to the detectors below.
    .then(
        if (!pinchZoom) Modifier else Modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                // A new font size re-shapes every visible line (about a quarter of a second on a phone in the browser),
                // so the size the fingers ask for is only recorded while they move: the editor paints its existing
                // layout scaled to it (see EditorInteraction.pinchTarget), and the size is committed once, on lift.
                var asked = liveScale.value
                var pinched = false
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.count { it.pressed } >= 2) {
                        val z = event.calculateZoom()
                        if (z != 1f) { asked = clampFontScale(asked * z); interaction.pinchTarget = asked; pinched = true }
                        // Consume the whole 2-finger gesture (even on a no-zoom frame) so it stays a pure pinch —
                        // the scrollable/tap detectors below see consumed changes and skip it.
                        event.changes.forEach { if (it.pressed) it.consume() }
                    }
                } while (event.changes.any { it.pressed })
                if (pinched) {
                    // Cleared by the editor once the committed size has arrived (until then the preview is what
                    // keeps the text from jumping back); at once if the size did not change at all.
                    if (asked == liveScale.value) interaction.pinchTarget = 0f else onFontScaleChange(asked)
                }
            }
        },
    )
    // Scroll: either one 2D state (free diagonal pan, touch) or the orientation-locked pair (the classic
    // one-axis-per-gesture drag + desktop wheel/trackpad).
    .then(
        if (useTwoAxisScroll) Modifier.scrollable2D(scroll2D)
        else Modifier
            .scrollable(vScroll, Orientation.Vertical, reverseDirection = true)
            .scrollable(hScroll, Orientation.Horizontal, reverseDirection = true),
    )
    // The mouse wheel / trackpad scroll when the 2D state is in use: `scrollable2D` ignores scroll events (only the
    // 1D `scrollable` handles them), so on a touch platform with a mouse attached the wheel did nothing. Shift
    // turns a vertical wheel horizontal. Consumed so no ancestor scrolls as well.
    //
    // Android delivers a trackpad (or a smooth-scrolling mouse) as whole wheel notches, one per frame for as long
    // as the fingers move; the emulator does the same for the host's trackpad. At a wheel's three lines a notch
    // one swipe flew ninety lines, so a notch that follows the last within [WHEEL_STREAM_MS] is part of such a
    // stream and moves one line. A wheel click on its own still moves three.
    .then(
        if (!useTwoAxisScroll) Modifier else Modifier.pointerInput(metrics) {
            var lastWheelMs = Long.MIN_VALUE
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type != PointerEventType.Scroll) continue
                    var delta = Offset.Zero
                    event.changes.forEach { if (!it.isConsumed) delta += it.scrollDelta }
                    if (delta == Offset.Zero) continue
                    if (event.keyboardModifiers.isShiftPressed && delta.x == 0f) delta = Offset(delta.y, 0f)
                    val now = event.changes.first().uptimeMillis
                    val streaming = now - lastWheelMs in 0 until WHEEL_STREAM_MS
                    lastWheelMs = now
                    val step = metrics.lineHeight * (if (streaming) WHEEL_STREAM_LINES else WHEEL_LINES)
                    if (delta.y != 0f) vScroll.dispatchRawDelta(delta.y * step)
                    if (delta.x != 0f) hScroll.dispatchRawDelta(delta.x * step)
                    event.changes.forEach { it.consume() }
                }
            }
        },
    )
    // Right-click: the context menu at the pointer. Watched as a raw press on the Initial pass because Compose
    // reports only the primary button as "pressed", so the click/drag detectors below never see a right-click.
    // A click outside the selection moves the caret there first, so the menu acts on what was clicked; inside
    // it, the selection is kept.
    .pointerInput(session, metrics, gutterWidthPx, wrapActive) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type != PointerEventType.Press || !event.buttons.isSecondaryPressed) continue
                val change = event.changes.firstOrNull() ?: continue
                if (change.type == PointerType.Touch) continue
                interaction.lastInputWasTouch = false
                focus.requestFocus()
                if (change.position.x >= geometry.gutterEdge()) {
                    val at = geometry.offsetAt(change.position)
                    val s = session.selection
                    if (s.collapsed || at !in s.min..s.max) session.setCaret(at)
                }
                event.changes.forEach { it.consume() }
                onContextMenu(change.position)
            }
        }
    }
    // Mouse hover (desktop): track the hovered line so an expandable fold shows its chevron on hover, the
    // character the pointer rests on (for the documentation / problem popups, see [EditorHoverState]), and the
    // identifier under it while Ctrl/⌘ is held (the go-to link). Observation only — never consumes, so it
    // doesn't disturb taps/scroll/drag.
    .pointerInput(session, metrics, gutterWidthPx, wrapActive) {
        var lastChar = -2
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull()
                when {
                    change?.isMouse != true -> {}
                    event.type == PointerEventType.Exit -> {
                        interaction.hoveredLine = -1
                        lastChar = -2
                        hover.moves.tryEmit(null)
                        hover.link = null
                    }
                    // A click hides a hover popup, as in IntelliJ (the click itself is handled below).
                    event.type == PointerEventType.Press -> {
                        if (hover.info != null) hover.dismiss()
                        lastChar = -2
                    }
                    event.type == PointerEventType.Move || event.type == PointerEventType.Enter -> {
                        val ln = geometry.lineAtY(change.position.y)
                        if (ln != interaction.hoveredLine) interaction.hoveredLine = ln
                        if (event.buttons.areAnyPressed) continue // a drag-select, not a rest
                        val ch = hoveredChar(session, geometry, change.position, gutterWidthPx)
                        if (ch != lastChar) {
                            lastChar = ch
                            hover.moves.tryEmit(HoverPoint(ch))
                        }
                        val mods = event.keyboardModifiers
                        val link = if (ch >= 0 && (mods.isCtrlPressed || mods.isMetaPressed)) {
                            identifierRangeAt(session.doc.chars, ch)
                        } else {
                            null
                        }
                        if (link != hover.link) hover.link = link
                    }
                }
            }
        }
    }
    // Touch scroll-vs-tap disambiguation: watch how far a touch travels from its press point and flip
    // `touchScrolled` once it passes touch-slop. The tap detector below refuses to commit a swipe as a tap —
    // otherwise a horizontal swipe over content the scrollable didn't (or couldn't) claim in time (e.g. a line
    // that fits, so `maxH() == 0`, or a scroll boundary) would place the caret and raise the keyboard instead of
    // scrolling. Observation only on the Main pass — never consumes, so scroll/tap/drag are undisturbed.
    .pointerInput(session, metrics, gutterWidthPx, wrapActive) {
        val slop = viewConfiguration.touchSlop
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull() ?: continue
                if (change.isMouse) continue
                when (event.type) {
                    PointerEventType.Press -> {
                        interaction.touchDownPos = change.position
                        interaction.touchScrolled = false
                        interaction.longPressed = false
                    }

                    PointerEventType.Move ->
                        if (!interaction.touchScrolled &&
                            (change.position - interaction.touchDownPos).getDistance() > slop
                        ) interaction.touchScrolled = true

                    else -> {}
                }
            }
        }
    }
    // Keyed on metrics/gutterWidth too: a gesture block captures the geometry helpers once when it launches, so
    // it must re-launch when a zoom rescales the line metrics — otherwise a post-zoom tap maps through stale
    // lineHeight to the wrong line.
    .pointerInput(session, metrics, gutterWidthPx, wrapActive) {
        detectTapGestures(
            // Place the caret in onPress (fires on the first finger-lift) instead of onTap — when onDoubleTap is
            // set, onTap is held back by the double-tap timeout (~300ms), which is the lag. tryAwaitRelease()
            // returns on that first up; false if the gesture became a scroll (cancelled).
            onPress = { pos ->
                val pressMark = TimeSource.Monotonic.markNow()
                val released = tryAwaitRelease()
                val nearArm = interaction.tripleArmed && (pos - interaction.tripleArmPos).getDistance() < 60f
                val doubleTapSecondTap =
                    nearArm && interaction.tripleArmMark?.let { (it - pressMark).isPositive() } == true
                // A swipe that traveled past touch-slop is a scroll, never a tap — don't place the caret or
                // raise the keyboard even if no scroll container happened to consume the drag.
                if (released && !interaction.longPressed && !doubleTapSecondTap && !interaction.touchScrolled) {
                    focus.requestFocus()
                    onDismissQuickDoc() // a tap in the editor dismisses an open quick-doc popup
                    interaction.pendingTapDismiss = null // re-armed below only when a tap lands inside a selection
                    // Third quick tap near the double-tap → select the whole line.
                    val triple = nearArm
                    // A tap on a gutter error/warning glyph opens that line's diagnostic sheet.
                    val gutterDiag =
                        if (pos.x < geometry.gutterEdge()) acts.diagnosticOnLine(geometry.lineAtY(pos.y)) else null
                    val stickyHit = geometry.stickyHeaderHit(pos)
                    when {
                        stickyHit != null -> { // tapped a pinned sticky header → jump to that declaration
                            session.setCaret(stickyHit.nameOffset.coerceIn(0, session.doc.length))
                            if (interaction.lastInputWasTouch) editorIme.show()
                        }

                        geometry.foldActionAt(pos) -> {} // toggled/expanded a fold (gutter chevron or placeholder)
                        triple -> {
                            interaction.tripleArmed = false; interaction.tripleArmJob?.cancel()
                            session.selectLineAt(geometry.offsetAt(pos))
                            if (interaction.lastInputWasTouch) interaction.handlesVisible = true
                        }

                        gutterDiag != null -> acts.openSheet(gutterDiag)
                        // The rest of the gutter sets or clears a breakpoint, as in IntelliJ.
                        pos.x < geometry.gutterEdge() && session.breakpointsEnabled ->
                            session.toggleBreakpoint(geometry.lineAtY(pos.y))
                        else -> {
                            val newCaret = geometry.offsetAt(pos)
                            val prev = session.selection
                            when {
                                // Tap INSIDE an existing selection → keep it for now (no flicker) and DEFER the
                                // decision: a following double-tap expands it (onDoubleTap), while a lone tap
                                // dismisses it (onTap, once the double-tap window lapses). This is also what lets a
                                // fully-selected file be dismissed by a single tap — there, every tap is "inside".
                                !prev.collapsed && newCaret in prev.min..prev.max -> {
                                    interaction.pendingTapDismiss = newCaret
                                    if (interaction.lastInputWasTouch) {
                                        interaction.handlesVisible = true
                                        editorIme.show() // explicit tap → raise the keyboard
                                    }
                                }
                                // Re-tap the existing caret position to TOGGLE the Paste/Select-all toolbar; a
                                // first tap just places the caret. Tapping a new spot hides it.
                                else -> {
                                    val reTap = prev.collapsed && prev.start == newCaret
                                    session.setCaret(newCaret)
                                    if (interaction.lastInputWasTouch) {
                                        interaction.handlesVisible = reTap && !interaction.handlesVisible
                                        editorIme.show() // explicit tap → raise the keyboard
                                    }
                                }
                            }
                        }
                    }
                }
            },
            onDoubleTap = { pos ->
                focus.requestFocus()
                interaction.pendingTapDismiss = null // a double-tap cancels the deferred single-tap dismiss
                val offset = geometry.offsetAt(pos)
                val prev = session.selection
                // Double-tap ON an existing selection → expand it up the DOM tree; otherwise select the word.
                // The first tap kept the selection (see onPress), so it's still live here to test + expand from.
                if (!prev.collapsed && offset in prev.min..prev.max) acts.expandSelection()
                else session.selectWordAt(offset)
                if (interaction.lastInputWasTouch) interaction.handlesVisible = true
                // arm triple-tap: a quick third tap nearby (within the window below) selects the whole line
                interaction.tripleArmed = true
                interaction.tripleArmPos = pos
                interaction.tripleArmMark = TimeSource.Monotonic.markNow()
                interaction.tripleArmJob?.cancel()
                interaction.tripleArmJob = scope.launch { delay(320.milliseconds); interaction.tripleArmed = false }
            },
            // No onLongPress here on purpose: detectTapGestures fires it on a timer and then consumes every
            // event until the finger lifts, which killed the swipe of anyone who rested a moment before
            // dragging. The editor detects the long press itself, below, without consuming the gesture.
            onTap = {
                // A confirmed single tap (no double-tap followed) that had landed inside a selection dismisses it,
                // placing the caret there. Deferred from onPress so double-tap-to-expand stays flicker-free.
                val target = interaction.pendingTapDismiss
                if (target != null) {
                    interaction.pendingTapDismiss = null
                    session.setCaret(target)
                    interaction.handlesVisible = false
                }
            },
        )
    }
    // Innermost pointer handler: it sees events first on the Main pass, so it can claim a mouse drag (and the
    // touch selection-handle drags) BEFORE the scroll containers above swallow the movement. Mouse gestures are
    // owned end-to-end here; touch taps fall through unconsumed to detectTapGestures.
    .pointerInput(session, metrics, gutterWidthPx, wrapActive) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = true)
            if (down.isMouse) {
                interaction.lastInputWasTouch = false
                focus.requestFocus()
                down.consume() // keep the scroll containers + detectTapGestures out of it
                // Ctrl/⌘-click on an identifier: go to its declaration (the link the hover underlined).
                val mods = currentEvent.keyboardModifiers
                if ((mods.isCtrlPressed || mods.isMetaPressed) && down.position.x >= geometry.gutterEdge()) {
                    val ch = hoveredChar(session, geometry, down.position, gutterWidthPx)
                    if (ch >= 0 && identifierRangeAt(session.doc.chars, ch) != null) {
                        hover.link = null
                        onLinkClick(ch)
                        return@awaitEachGesture
                    }
                }
                // Count consecutive clicks ourselves: 1 → caret, 2 → word, 3 → line, 4th+ → expand up the tree.
                val anchor = geometry.offsetAt(down.position)
                val near = (down.position - interaction.mouseLastClickPos).getDistance() < 24f
                val continuing = near && down.uptimeMillis - interaction.mouseLastClickMs <= 300L
                // On a fresh burst, remember whether it began on an existing selection (so a double-click there
                // expands it rather than word-selecting) and that selection's span (the first click collapses it).
                if (!continuing) {
                    val s = session.selection
                    interaction.burstOnSelection = !s.collapsed && anchor in s.min..s.max
                    interaction.burstSelStart = s.min
                    interaction.burstSelEnd = s.max
                }
                interaction.mouseClicks = if (continuing) interaction.mouseClicks + 1 else 1
                interaction.mouseLastClickMs = down.uptimeMillis
                interaction.mouseLastClickPos = down.position
                // A click on a gutter error/warning glyph opens that line's diagnostic sheet.
                val gutterDiag = if (down.position.x < geometry.gutterEdge())
                    acts.diagnosticOnLine(geometry.lineAtY(down.position.y)) else null
                when {
                    interaction.mouseClicks == 1 && geometry.foldActionAt(down.position) -> {} // fold chevron / placeholder
                    gutterDiag != null && interaction.mouseClicks == 1 -> acts.openSheet(gutterDiag)
                    interaction.mouseClicks == 1 && down.position.x < geometry.gutterEdge() && session.breakpointsEnabled ->
                        session.toggleBreakpoint(geometry.lineAtY(down.position.y))
                    interaction.mouseClicks == 1 -> session.setCaret(anchor)
                    // A double-click that began on a selection expands it (walk up the PSI/DOM tree) from the
                    // remembered span; otherwise it's the normal word select.
                    interaction.mouseClicks == 2 && interaction.burstOnSelection ->
                        acts.expandSelection(interaction.burstSelStart, interaction.burstSelEnd)
                    interaction.mouseClicks == 2 -> session.selectWordAt(anchor)
                    interaction.mouseClicks == 3 -> session.selectLineAt(anchor)
                    else -> acts.expandSelection() // 4th-and-further click → keep expanding up the tree
                }
                // Anchor the drag at the current selection start so a drag after a double/triple click still
                // extends from where the click landed.
                val dragAnchor = session.selection.start
                drag(down.id) { change ->
                    session.setSelectionRange(dragAnchor, geometry.offsetAt(change.position))
                    change.consume()
                }
                return@awaitEachGesture
            }
            // Touch: only claim the gesture for a selection-handle drag; otherwise leave it unconsumed so the
            // scrollables and detectTapGestures (tap/double-tap) still run.
            interaction.lastInputWasTouch = true
            interaction.longPressed = false
            val handleRadius = 14.dp.toPx()
            // The grab area is wider than the drawn 6dp dot: about Android's 48dp touch target, since a finger
            // covers the dot it is aiming at (14dp was easy to miss, and the miss scrolled the code instead).
            val grabRadius = 22.dp.toPx()
            // A handle grab must land ON the handle glyph, which is drawn BELOW its anchor line — so require the
            // touch to be at/below that line's bottom. Without this the grab circle reaches a few dp up into the
            // text, and a horizontal scroll swipe over the text would drag the caret/selection instead of
            // scrolling (leaving the text row itself free to scroll).
            fun onHandle(offset: Int): Boolean {
                val (_, x, top) = geometry.caretGeometry(offset)
                val lineBottom = top + metrics.lineHeight
                val center = Offset(x, lineBottom + handleRadius * 0.6f)
                return down.position.y >= lineBottom && (down.position - center).getDistance() < grabRadius
            }

            val sel = session.selection
            val hit: Char? = when {
                interaction.handlesVisible && !sel.collapsed && onHandle(sel.min) -> 'a'
                interaction.handlesVisible && !sel.collapsed && onHandle(sel.max) -> 'b'
                interaction.handlesVisible && sel.collapsed && onHandle(sel.start) -> 'c'
                else -> null
            }
            if (hit != null) {
                down.consume()
                // The end being dragged, and the one that stays put (recorded now: see SelectionHandleDrag).
                val (dragged, fixed) = when (hit) {
                    'a' -> sel.min to sel.max
                    'b' -> sel.max to sel.min
                    else -> sel.start to null
                }
                fun caretPoint(offset: Int): SelectionHandleDrag.CaretPoint {
                    val (_, x, top) = geometry.caretGeometry(offset)
                    return SelectionHandleDrag.CaretPoint(x, top)
                }
                val start = caretPoint(dragged)
                val handleDrag = SelectionHandleDrag(
                    fixedEnd = fixed,
                    start = dragged,
                    grab = down.position,
                    hotspot = Offset(start.x, start.rowTop + metrics.lineHeight / 2f),
                    lineHeight = metrics.lineHeight,
                    deadZone = viewConfiguration.touchSlop / 2,
                    resistX = metrics.charWidth * 0.5f,
                    resistY = metrics.lineHeight * 0.3f,
                )
                // The loupe shows the edge being dragged, which the finger and the handle both cover.
                fun showLoupeAt(offset: Int) {
                    val p = caretPoint(offset)
                    interaction.loupeSource = Offset(p.x, p.rowTop + metrics.lineHeight / 2f)
                }
                try {
                    drag(down.id) { change ->
                        if (handleDrag.moveTo(change.position, geometry::offsetAt, ::caretPoint)) {
                            val (from, to) = handleDrag.selection
                            if (fixed == null) session.setCaret(to) else session.setSelectionRange(from, to)
                        }
                        // Not before the finger leaves the dead zone: a tap on a handle should not flash a loupe.
                        if (handleDrag.started) showLoupeAt(handleDrag.moving)
                        change.consume()
                    }
                } finally {
                    interaction.loupeSource = null
                }
                return@awaitEachGesture
            }
            // Long press, owned here rather than by detectTapGestures. It fires only while the finger has stayed
            // put: any travel past touch-slop (or a scroll container claiming the drag) is a scroll, and cancels
            // it. Nothing is consumed either way, so a drag that starts AFTER the press still reaches the scroll
            // containers — their slop detection is still armed — and pans the editor as usual.
            val slop = viewConfiguration.touchSlop
            val resolved = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed || change.isConsumed) break
                    if ((change.position - down.position).getDistance() > slop) break
                }
            }
            if (resolved != null) return@awaitEachGesture
            // Timed out with the finger still down and still: select the word under it and raise the selection
            // chrome (handles + the floating toolbar), the standard Android text gesture.
            val wasSelection = session.selection
            val hadHandles = interaction.handlesVisible
            interaction.longPressed = true
            focus.requestFocus()
            interaction.pendingTapDismiss = null
            completion.dismiss()
            session.selectWordAt(geometry.offsetAt(down.position))
            if (interaction.lastInputWasTouch) interaction.handlesVisible = true
            // The keyboard waits for the lift. Raising it mid-gesture resizes the window, and the
            // bring-caret-into-view effect that a new viewport triggers would jerk the scroll out from under a
            // finger that is about to pan. So watch (still consuming nothing) which one this turns into: a lift
            // completes the long press, while travel past slop means the finger is panning after all — then the
            // long press is abandoned, the document is left exactly as it was, and the drag reaches the scroll
            // containers as if the press had never lingered.
            //
            // "Past slop" here is a wider [heldDrift], not touch slop: a hand held still for the long press still
            // shakes, and at touch slop a few dp of that threw the word selection away (issue #1751). The scroll
            // containers still claim the move at their own slop, so a drift inside [heldDrift] can nudge the view
            // by a few dp; the selection survives it. So the decision is by distance, not by whether the move
            // was consumed.
            val heldDrift = maxOf(slop * 2, 24.dp.toPx())
            var panned = false
            var lifted = false
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    lifted = true; break
                }
                if ((change.position - down.position).getDistance() > heldDrift) {
                    panned = true; break
                }
            }
            when {
                panned -> {
                    interaction.longPressed = false
                    interaction.handlesVisible = hadHandles
                    if (wasSelection.collapsed) session.setCaret(wasSelection.start)
                    else session.setSelectionRange(wasSelection.start, wasSelection.end)
                }

                lifted && interaction.lastInputWasTouch -> editorIme.show()
            }
        }
    }

/**
 * The document offset of the character under the pointer at [pos], or -1 when the pointer is over the
 * gutter, past the end of its line, or on a line break. Unlike [EditorGeometry.offsetAt], which picks the
 * nearest caret position, this is the character the pointer is ON.
 */
internal fun hoveredChar(session: EditorSession, geometry: EditorGeometry, pos: Offset, gutterWidthPx: Float): Int {
    if (pos.x < geometry.gutterEdge()) return -1
    val doc = session.doc
    val nearest = geometry.offsetAt(pos)
    val ch = if (geometry.caretGeometry(nearest).second > pos.x) nearest - 1 else nearest
    if (ch < 0 || ch >= doc.length) return -1
    val c = doc.charAt(ch)
    if (c == '\n' || c == '\r') return -1
    // Past the line's last character: offsetAt clamps to the line end, which is not under the pointer.
    if (geometry.caretGeometry(ch + 1).second < pos.x) return -1
    return ch
}

/** Lines the editor scrolls per mouse-wheel notch on the two-axis (touch) scroll path, as in IntelliJ. */
private const val WHEEL_LINES = 3f

/** Lines per notch while notches stream in from a trackpad or a smooth-scrolling mouse (see the wheel handler). */
private const val WHEEL_STREAM_LINES = 1f

/** Notches closer together than this are one continuous stream; Android sends a trackpad's at one per frame. */
private const val WHEEL_STREAM_MS = 20L
