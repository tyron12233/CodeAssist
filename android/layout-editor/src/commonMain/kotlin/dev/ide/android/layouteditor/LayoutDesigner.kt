package dev.ide.android.layouteditor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.dp
import dev.ide.android.layout.ANDROID_LAYOUT_MODEL
import dev.ide.android.layout.AndroidLayoutModel
import dev.ide.android.layout.LAYOUT_RENDERER
import dev.ide.android.layout.LayoutEdit
import dev.ide.android.layout.LayoutElement
import dev.ide.android.layout.LayoutRenderRequest
import dev.ide.android.layout.LayoutRenderResult
import dev.ide.android.layout.LayoutRenderer
import dev.ide.android.layouteditor.generated.resources.Res
import dev.ide.android.layouteditor.generated.resources.le_render_failed
import dev.ide.android.layouteditor.generated.resources.le_unavailable
import dev.ide.plugin.ui.EditorPreviewContext
import dev.ide.plugin.ui.TextReplacement
import dev.ide.android.layout.ElementRef
import dev.ide.android.layout.LayoutDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.roundToInt
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.compose.resources.stringResource

/** Debounce before a render, so a burst of typing in the code view becomes one render. */
private const val RENDER_DEBOUNCE_MS = 200L

/** How long a render may be pending before the designer shows that one is. */
private const val LATE_RENDER_MS = 1000L

/** How long the finger rests on a place before the layout is rendered with the dragged view there. */
private const val DROP_PREVIEW_REST_MS = 140L

/** How long a drop made on its preview keeps that frame while waiting for its own. */
private const val PREVIEW_HOLD_MS = 1500L

/** Where a dragged view would go, as what a preview of the drop is rendered for: equal while the drop would be the same. */
private class DropPlace(val payload: DragPayload, val target: DropTarget, val parent: SelectionKey, val index: Int, val gx: Int, val gy: Int) {
    override fun equals(other: Any?): Boolean =
        other is DropPlace && other.payload === payload && other.parent == parent && other.index == index && other.gx == gx && other.gy == gy

    override fun hashCode(): Int = 31 * (31 * (31 * parent.hashCode() + index) + gx) + gy
}

/** How often a designer with no project services yet asks for them again, and how many asks before it says so. */
private const val SERVICE_RETRY_MS = 300L
private const val SERVICE_RETRIES_BEFORE_MESSAGE = 10

/** Width from which the panels dock beside the canvas instead of sliding up as sheets. */
private val DOCKED_MIN_WIDTH = 720.dp

/** The docked palette-and-tree column, and the docked attributes pane. */
private val LEFT_PANE_WIDTH = 284.dp
private val ATTRIBUTES_PANE_WIDTH = 332.dp

/**
 * The narrowest canvas the attributes pane docks beside. Both panes at [DOCKED_MIN_WIDTH] left the canvas about
 * 100dp: on an unfolded foldable the layout was a sliver between them and the panel tabs read "..".
 */
private val MIN_CANVAS_WIDTH = 360.dp

/**
 * The design editor for one layout file: the rendered layout on a canvas you can select from, the component
 * tree, and the selected view's attributes, all editing the shared buffer through [ctx].
 *
 * Everything it knows about the project comes from two host services, the renderer and the layout model; it
 * holds no project state of its own beyond what the user is looking at.
 */
@Composable
internal fun LayoutDesigner(
    ctx: EditorPreviewContext,
    /** What starts selected; a test seam (the editor selects by caret or tap). */
    initialSelection: SelectionKey? = null,
) {
    // The services belong to the open project. A layout restored with the app is composed before its project has
    // opened, and nothing recomposes this when it does, so keep asking: the message is for a file that really
    // has no Android project behind it, which a few seconds of asking settles.
    var attempt by remember(ctx.path) { mutableStateOf(0) }
    val renderer = remember(ctx, attempt) { ctx.service(LAYOUT_RENDERER) }
    val model = remember(ctx, attempt) { ctx.service(ANDROID_LAYOUT_MODEL) }
    if (renderer == null || model == null) {
        LaunchedEffect(ctx.path) {
            while (true) {
                kotlinx.coroutines.delay(SERVICE_RETRY_MS)
                attempt++
            }
        }
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
            if (attempt >= SERVICE_RETRIES_BEFORE_MESSAGE) {
                Text(
                    stringResource(Res.string.le_unavailable),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }
    DesignerSurface(ctx, renderer, model, initialSelection)
}

@Composable
private fun DesignerSurface(ctx: EditorPreviewContext, renderer: LayoutRenderer, model: AndroidLayoutModel, initialSelection: SelectionKey?) {
    val path = ctx.path
    val state = remember(path) { DesignerState.forPath(path).also { it.selection = initialSelection } }
    val scope = rememberCoroutineScope()
    val currentCtx by rememberUpdatedState(ctx)

    // ---- The parsed buffer -------------------------------------------------------------------------------
    // Parsed off the UI thread. The host parses with the IDE's XML PSI under one lock it shares with the code
    // editor's own parses (highlighting, folding, indexing), so a parse in composition made every keystroke wait
    // on the UI thread for whichever parse held that lock: 37-148 ms a keystroke on an emulator. What is drawn
    // may now trail the buffer by one parse; edits never use it, they take [currentDocument].
    var parsed by remember(path) { mutableStateOf<LayoutDocument?>(null) }
    LaunchedEffect(model, ctx.text) {
        val text = ctx.text
        if (parsed?.text == text) return@LaunchedEffect
        parsed = withContext(Dispatchers.Default) { model.parse(text) }
    }
    val document = parsed ?: EMPTY_DOCUMENT

    // ---- Rendering ---------------------------------------------------------------------------------------
    var render by remember(path) { mutableStateOf<LayoutRenderResult?>(null) }
    var resourceErrors by remember(path) { mutableStateOf(emptyList<dev.ide.android.layout.LayoutResourceError>()) }
    var rendered by remember(path) { mutableStateOf(false) }
    // Bumped to render again with nothing else changed: after preparing libraries, or by hand.
    var renderTick by remember(path) { mutableIntStateOf(0) }
    var preparing by remember(path) { mutableStateOf(false) }
    // The last render's problems: reported to the host, and shown here (a full-screen pane draws its own).
    var problems by remember(path) { mutableStateOf(emptyList<String>()) }
    // Whether a render is pending or in flight, reported to the host so a frame is only taken once drawn.
    var pending by remember(path) { mutableStateOf(true) }
    LaunchedEffect(pending) { currentCtx.reportRendering(pending) }
    // A render can wait for the engine long before its first progress stage. Past a moment of that the frame on
    // screen is visibly behind the text, so say one is on its way.
    var late by remember(path) { mutableStateOf(false) }
    LaunchedEffect(pending) {
        late = false
        if (pending) {
            delay(LATE_RENDER_MS)
            late = true
        }
    }
    val renderFailed = stringResource(Res.string.le_render_failed)
    // The designer's own edits since the frame on screen: they render at once (the debounce is for typing), and
    // the frame they produce animates in from the one before (see Transition.kt). Plain holders, not state:
    // only the render effect reads them.
    val designerEdits = remember(path) { ArrayList<List<LayoutEdit>>() }
    val designerPins = remember(path) { ArrayList<Pin>() }
    val renderNow = remember(path) { BooleanArray(1) }
    // Whether an edit since the frame on screen changed the tree itself (a drop, a move, a delete), which is
    // what the step between frames is animated for. A property's new frame is the answer to a tap on a value:
    // it shows the moment it is drawn.
    val restructured = remember(path) { BooleanArray(1) }
    // Whether the drop just made was already on screen as the drag's preview (DesignerState.dragPreview): its
    // frame then replaces that picture as it lands, with nothing to animate from.
    val previewDropped = remember(path) { BooleanArray(1) }
    val designerText = remember(path) { arrayOfNulls<String>(1) }
    // What the render reads besides the buffer (compiled project views, prepared libraries): a change renders again.
    val inputs by renderer.inputs.collectAsState()
    LaunchedEffect(path, ctx.text, state.deviceIndex, state.landscape, state.night, renderTick, inputs, state.sharpenTick) {
        pending = true
        val immediate = renderNow[0]
        renderNow[0] = false
        if (!immediate) delay(RENDER_DEBOUNCE_MS)
        val request = LayoutRenderRequest(
            path = path,
            text = ctx.text,
            widthPx = state.widthPx,
            heightPx = state.heightPx,
            density = state.device.density,
            night = state.night,
            scale = state.renderScale,
        )
        val next = try {
            renderer.render(request)
        } catch (e: CancellationException) {
            // Superseded: the render that replaced this one owns `pending` now.
            throw e
        } catch (e: Exception) {
            // The frame on screen stays, so say that it is not of this text.
            pending = false
            rendered = true
            problems = listOf(renderFailed + "\n" + (e.message ?: e::class.simpleName.orEmpty()))
            currentCtx.reportProblems(problems)
            return@LaunchedEffect
        }
        pending = false
        resourceErrors = next.resourceErrors
        // Errors in resources keep the last good render behind them: a half-typed edit should not blank it.
        if (next.resourceErrors.isEmpty() || render == null) {
            val before = render
            // Animate only a frame of exactly what the designer's edits made: typing since then, or a frame that
            // could not be drawn, just swaps in.
            if (before?.image != null && next.image != null && restructured[0] && !previewDropped[0] && designerEdits.isNotEmpty() && request.text == designerText[0]) {
                state.transition = FrameTransition(
                    before, next, designerEdits.toList(),
                    designerPins.toList() + listOfNotNull(state.ghost?.let { Pin(it.rect, it.becomes, fromPicture = false) }),
                )
            }
            render = next
        }
        designerEdits.clear()
        designerPins.clear()
        restructured[0] = false
        if (state.drag.payload == null) {
            state.dragPreview = null
            previewDropped[0] = false
        }
        state.ghost = null
        rendered = true
        if (!next.librariesNeedPreparing) preparing = false
        problems = next.problems.map { p -> p.tag?.let { "<${it.substringAfterLast('.')}> ${p.message}" } ?: p.message }
        currentCtx.reportProblems(problems)
    }
    // While the one-time library preparation runs, look again every few seconds: its build reports to the IDE's
    // console, not to this pane, and a render is how the pane learns the libraries are ready.
    LaunchedEffect(preparing) {
        while (preparing) {
            delay(4000)
            renderTick++
        }
    }
    val progress by renderer.progress.collectAsState()

    // ---- Selection ---------------------------------------------------------------------------------------
    val selected: LayoutElement? = state.selection?.resolve(document)
    // The caret offset this pane last moved the code editor to, so following the caret back does not re-select.
    var lastCaretWrite by remember(path) { mutableIntStateOf(-1) }

    /**
     * The buffer as it is now, parsed: the last parse when it is still current, else a parse of it made here
     * (off the UI thread). Every edit is computed against this, not against what is on screen, which can trail
     * the buffer by a parse; offsets taken from a stale tree would land in the wrong place.
     */
    suspend fun currentDocument(): LayoutDocument {
        val text = currentCtx.text
        parsed?.let { if (it.text == text) return it }
        return withContext(Dispatchers.Default) { model.parse(text) }.also { if (currentCtx.text == text) parsed = it }
    }

    /** Put the code editor's caret on [element] (selecting through [toEnd] of its start tag): where it is NOW. */
    fun revealInCode(element: LayoutElement, toEnd: Boolean) {
        scope.launch {
            val now = element.within(currentDocument()) ?: return@launch
            lastCaretWrite = now.start
            if (toEnd) currentCtx.select(now.start, now.startTagEnd) else currentCtx.select(now.start)
        }
    }

    fun select(element: LayoutElement?) {
        state.selection = element?.let(SelectionKey::of)
        if (element != null && currentCtx.isSplit) revealInCode(element, toEnd = false)
    }

    // In Split, follow the code editor: moving the caret into an element selects it here. Only against a parse
    // of the text the caret is in: an offset into newer text means nothing in an older tree.
    LaunchedEffect(ctx.caretOffset, ctx.isSplit, document) {
        if (!ctx.isSplit || ctx.caretOffset == lastCaretWrite || document.text != ctx.text) return@LaunchedEffect
        document.elementAt(ctx.caretOffset)?.let { state.selection = SelectionKey.of(it) }
    }

    // ---- Edits -------------------------------------------------------------------------------------------
    // Serialized: each edit is computed against the buffer the previous one produced.
    val editLock = remember(path) { Mutex() }

    fun apply(edits: List<LayoutEdit>) {
        if (edits.isEmpty()) return
        // Applying moves the code editor's caret to the first edit; that is not the user pointing at a view.
        lastCaretWrite = edits.minOf { it.start }
        val before = currentCtx.text
        designerEdits += edits
        designerText[0] = edits.sortedByDescending { it.start }.fold(before) { t, e -> t.substring(0, e.start) + e.newText + t.substring(e.end) }
        renderNow[0] = true
        currentCtx.applyEdits(edits.map { TextReplacement(it.start, it.end, it.newText) })
    }

    /**
     * A change to the tree, computed by [compute] against [currentDocument]: it finds the elements it works on
     * again in that document ([within]) and returns the edits with the selection to make after them, or null
     * when what the user acted on is gone. Under [editLock], so a second action sees the first one's result.
     */
    fun restructure(compute: (doc: LayoutDocument) -> Pair<List<LayoutEdit>, SelectionKey?>?) {
        scope.launch {
            editLock.withLock {
                val (edits, selection) = compute(currentDocument()) ?: return@withLock
                if (edits.isEmpty()) return@withLock
                restructured[0] = true
                apply(edits)
                state.selection = selection
            }
        }
    }

    /**
     * Attribute edits on [element]: [compute] gets the buffer and where [element] is in it now, which can differ
     * from where it was drawn (an edit before it moved it). Dropped when the element is gone.
     */
    fun editElement(element: LayoutElement, compute: suspend (text: String, ref: ElementRef) -> List<LayoutEdit>) {
        scope.launch {
            editLock.withLock {
                val doc = currentDocument()
                val now = element.within(doc) ?: return@withLock
                apply(compute(doc.text, now.ref))
            }
        }
    }

    val actions = DesignActions(
        canEdit = ctx.canEdit,
        duplicate = { el ->
            restructure { doc ->
                val e = el.within(doc) ?: return@restructure null
                val newId = e.id?.let { freshId(it, doc.elements().mapNotNull { x -> x.id }.toSet()) }
                val key = SelectionKey.of(e)
                listOf(duplicateElementEdit(doc, e)) to SelectionKey(newId, key.path.dropLast(1) + ((key.path.lastOrNull() ?: 0) + 1))
            }
        },
        delete = { el ->
            restructure { doc ->
                val e = el.within(doc) ?: return@restructure null
                listOf(deleteElementEdit(doc.text, e)) to e.parent?.let(SelectionKey::of)
            }
        },
        selectParent = { el -> el.parent?.let(::select) },
        showInCode = { el -> revealInCode(el, toEnd = true) },
    )

    // ---- The selected view's catalog, and the project's strings (for text previews) ------------------------
    val parentTag = selected?.parent?.tag
    var catalog by remember(selected?.tag, parentTag) { mutableStateOf<Map<String, dev.ide.android.layout.LayoutAttributeInfo>>(emptyMap()) }
    LaunchedEffect(selected?.tag, parentTag) {
        val el = selected ?: return@LaunchedEffect
        catalog = runCatching { model.attributes(path, el.tag, el.parent?.tag) }.getOrDefault(emptyList()).associateBy { it.name }
    }
    var strings by remember(path) { mutableStateOf<Map<String, String>>(emptyMap()) }
    // Re-read when a render lands: a new or changed string resource shows up in the next render's inputs.
    LaunchedEffect(path, render) {
        strings = runCatching { model.resources(path, "string") }.getOrDefault(emptyList())
            .associate { it.name to (it.value ?: "") }
    }
    // The strip is shown for every new selection until closed; tapping the view again brings it back.
    var stripClosed by remember(path, state.selection) { mutableStateOf(false) }
    var stripHeight by remember { mutableStateOf(0) }

    fun writeAttributes(writes: List<Pair<String, String?>>) {
        val el = selected ?: return
        if (writes.isEmpty()) return
        // All computed against one buffer and applied together: one undo step for a margin split into four.
        editElement(el) { text, ref ->
            writes.flatMap { (name, value) ->
                if (value == null) model.removeAttribute(path, text, ref, name)
                else model.setAttribute(path, text, ref, name, value)
            }
        }
    }

    // ---- Palette and structure ----------------------------------------------------------------------------
    var viewClasses by remember(path) { mutableStateOf<List<dev.ide.android.layout.LayoutViewClass>?>(null) }
    // The app theme's colours, so the palette draws its previews the way the app will.
    var appColors by remember(path) { mutableStateOf<Map<String, Int>>(emptyMap()) }
    LaunchedEffect(path) {
        appColors = runCatching { model.themeColors(path) }.getOrDefault(emptyList()).mapNotNull { r -> r.argb?.let { r.name to it } }.toMap()
    }
    LaunchedEffect(path) { viewClasses = runCatching { model.viewClasses(path) }.getOrDefault(emptyList()) }
    val groupTags = remember(viewClasses) { viewClasses.orEmpty().associate { it.tag to it.isViewGroup } }
    fun isViewGroup(el: LayoutElement): Boolean =
        groupTags[el.tag] ?: (el.children.isNotEmpty() || el.tag == "merge" || el.simpleName.endsWith("Layout") ||
            el.simpleName.endsWith("ScrollView") || el.simpleName.endsWith("Group") || el.simpleName.endsWith("CardView"))

    fun pathOf(el: LayoutElement): List<Int> = SelectionKey.of(el).path

    /**
     * The edits that put [payload] at [dropped] in [doc], with the selection to make after them; null when what
     * was dragged or dropped on is gone. With [show], the view is also drawn where it goes until its frame
     * lands (a ghost, and for a moved view where it travels from): for a drop, not for a preview of one.
     */
    fun dropEdits(doc: LayoutDocument, payload: DragPayload, dropped: DropTarget, show: Boolean): Pair<List<LayoutEdit>, SelectionKey?>? {
        val density = state.device.density
        val parent = dropped.parent.within(doc) ?: return null
        val target = DropTarget(parent, dropped.index, dropped.area, dropped.line, dropped.x, dropped.y)
        return when (payload) {
            is DragPayload.New -> {
                val taken = doc.elements().mapNotNull { it.id }.toSet()
                val attrs = defaultAttributes(payload.cls.tag, payload.cls.isViewGroup, target, taken, density)
                val id = attrs.firstOrNull { it.first == "android:id" }?.second?.substringAfter('/')
                val key = SelectionKey(id, pathOf(parent) + target.index)
                // Shown at once where the view will go; the frame that has it replaces it.
                if (show) state.ghost = Ghost(ghostRect(dropped, null, density), payload.cls.tag, key)
                insertElementEdits(doc, parent, target.index, payload.cls.tag, attrs) to key
            }
            is DragPayload.Move -> {
                val el = payload.element.within(doc) ?: return null
                val edits = moveElementEdits(doc, el, parent, target.index, target, density)
                val sameParent = el.parent === parent
                val oldIndex = el.parent?.children?.indexOf(el) ?: 0
                val newIndex = if (sameParent && oldIndex < target.index) target.index - 1 else target.index
                // The parent's own path shifts when the element leaves from before it among its siblings.
                val key = SelectionKey(el.id, if (el.id == null) pathOf(parent) + newIndex else emptyList())
                // The moved view travels from where it was drawn; until its frame lands, it shows where it goes.
                if (show) render?.root?.let { root -> nodeFor(root, payload.element) }?.let { node ->
                    val was = node.frameRect()
                    designerPins += Pin(was, key, fromPicture = true)
                    state.ghost = Ghost(ghostRect(dropped, was.width to was.height, density), el.tag, key)
                }
                edits to key
            }
        }
    }

    /** Insert a new view, or move one, to [dropped]; then select it where it landed. */
    fun drop(payload: DragPayload, dropped: DropTarget?) {
        if (dropped == null || !ctx.canEdit) return
        // The frame on screen may already be this drop (the drag's preview): it stays until the edit's own
        // frame replaces it, and nothing is drawn in between. Let go of if that frame never comes.
        val shown = state.dragPreview != null
        previewDropped[0] = shown
        if (shown) scope.launch {
            delay(PREVIEW_HOLD_MS)
            if (previewDropped[0]) { previewDropped[0] = false; state.dragPreview = null }
        }
        restructure { doc -> dropEdits(doc, payload, dropped, show = !shown) }
    }

    // ---- The drop, before it is made ------------------------------------------------------------------------
    // While a view is dragged and the finger rests on a place it could go, the layout is rendered with it there
    // and that frame is shown: what the drop will do, seen before letting go. The buffer is not edited. The
    // place is the container and the position among its children (and the point, where the container pins a
    // view to one), so the frame holds while the finger moves about inside one slot and goes when it leaves.
    LaunchedEffect(path, renderer) {
        snapshotFlow {
            val payload = state.drag.payload ?: return@snapshotFlow null
            val target = state.drag.targetAt(state.drag.position) ?: return@snapshotFlow null
            val pinned = containerKind(target.parent) == ContainerKind.CONSTRAINT
            val grid = 8f * state.device.density
            DropPlace(
                payload, target, SelectionKey.of(target.parent), target.index,
                if (pinned) (target.x / grid).roundToInt() else 0, if (pinned) (target.y / grid).roundToInt() else 0,
            )
        }.distinctUntilChanged().collectLatest { place ->
            if (place == null) {
                // Let go, or over nothing. A drop keeps the frame it was made on until its own lands.
                if (!previewDropped[0]) state.dragPreview = null
                return@collectLatest
            }
            state.dragPreview = null
            if (!currentCtx.canEdit) return@collectLatest
            delay(DROP_PREVIEW_REST_MS)
            val doc = currentDocument()
            val (edits, _) = dropEdits(doc, place.payload, place.target, show = false) ?: return@collectLatest
            if (edits.isEmpty()) return@collectLatest
            val text = edits.sortedByDescending { it.start }.fold(doc.text) { t, e -> t.substring(0, e.start) + e.newText + t.substring(e.end) }
            if (text == doc.text) return@collectLatest
            val frame = runCatching {
                renderer.render(
                    LayoutRenderRequest(
                        path = path, text = text, widthPx = state.widthPx, heightPx = state.heightPx,
                        density = state.device.density, night = state.night, scale = state.renderScale,
                    ),
                )
            }.getOrNull() ?: return@collectLatest
            // Still the same place, and still dragging: a frame that arrives after the drop is the drop's own job.
            if (frame.image != null && frame.resourceErrors.isEmpty() && state.drag.payload === place.payload) state.dragPreview = frame
        }
    }

    /** A palette tap: add the view inside the selected container, or after the selected view, else in the root. */
    fun addFromPalette(cls: dev.ide.android.layout.LayoutViewClass) {
        val root = document.root ?: return
        val sel = selected
        var parent = when {
            sel != null && isViewGroup(sel) -> sel
            sel?.parent != null -> sel.parent!!
            else -> root
        }
        var after: LayoutElement? = if (sel != null && parent !== sel) sel else null
        // A full single-child container (a ScrollView with its content): into that content when it holds
        // children, else beside the container. Walk out until something can take the view.
        while (!acceptsChild(parent)) {
            val only = parent.children.first()
            if (after == null && isViewGroup(only) && acceptsChild(only)) { parent = only; break }
            after = parent
            parent = parent.parent ?: return
        }
        val index = after?.let { parent.children.indexOf(it) + 1 } ?: parent.children.size
        val inset = 16f * state.device.density
        drop(DragPayload.New(cls), targetAt(render?.root, parent, index, inset))
    }

    var designerOrigin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }

    BoxWithConstraints(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .onGloballyPositioned { designerOrigin = it.positionInRoot() },
    ) {
        val docked = maxWidth >= DOCKED_MIN_WIDTH
        // A narrow Split: the pane is a strip above the code (about 200dp with the keyboard up), too small for
        // any of the floating chrome, which covered all of it. The card gets the pane and one menu button; a tap
        // on a view selects it and puts the code caret on it, since the code is where Split edits happen.
        val compact = ctx.isSplit && !docked
        val paneHeight = maxHeight
        val density = LocalDensity.current
        // The attributes pane docks only where the canvas keeps a usable width beside it. Narrower (an unfolded
        // foldable, a tablet held upright) the palette and tree stay docked and attributes work as on a phone: the
        // strip on a selection, a sheet when expanded.
        val leftShown = docked && (state.treeDocked || state.paletteDocked)
        val attributesFit = docked &&
            maxWidth - (if (leftShown) LEFT_PANE_WIDTH else 0.dp) - ATTRIBUTES_PANE_WIDTH >= MIN_CANVAS_WIDTH
        // Sheets: every panel's on a phone, only the attributes' beside docked palette and tree.
        val sheets = !docked || !attributesFit
        val showStrip = !attributesFit && !compact && selected != null && state.sheet == null && !stripClosed
        var compactDialog by remember { mutableStateOf<CompactDialog?>(null) }
        val tree: @Composable (Modifier, (() -> Unit)?) -> Unit = { mod, onClose ->
            ComponentTreePanel(
                document = document,
                selected = selected,
                onSelect = { select(it) },
                onClose = onClose,
                modifier = mod,
                // A compact designer shows the tree in a sheet of its own window, which a drag cannot leave.
                drag = if (ctx.canEdit && !compact) state.drag else null,
                isViewGroup = ::isViewGroup,
                onDrop = ::drop,
            )
        }
        val palette: @Composable (Modifier, (() -> Unit)?) -> Unit = { mod, onClose ->
            PalettePanel(
                classes = viewClasses,
                onAdd = { addFromPalette(it); if (!docked) state.sheet = null },
                dragSource = { cls ->
                    if (!ctx.canEdit || compact) Modifier
                    else Modifier.dragSource(state.drag, { DragPayload.New(cls) }, { p, t -> drop(p, t); if (t != null && !docked) state.sheet = null })
                },
                onClose = onClose,
                modifier = mod,
                themeColors = appColors,
            )
        }
        val attributes: @Composable (Modifier, (() -> Unit)?) -> Unit = { mod, onClose ->
            val el = selected
            if (el == null) {
                NothingSelected(mod)
            } else {
                AttributesPanel(
                    path = path,
                    element = el,
                    model = model,
                    canEdit = ctx.canEdit,
                    textProvider = { currentCtx.text },
                    onEdit = { compute -> editElement(el, compute) },
                    onClose = onClose,
                    modifier = mod,
                )
            }
        }

        Row(Modifier.fillMaxSize()) {
            if (leftShown) {
                Column(Modifier.width(LEFT_PANE_WIDTH).fillMaxHeight().padding(start = 12.dp, top = 12.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (state.paletteDocked) PanelFrame(Modifier.fillMaxWidth().weight(if (state.treeDocked) 0.48f else 1f)) {
                        palette(Modifier.fillMaxSize(), null)
                    }
                    if (state.treeDocked) PanelFrame(Modifier.fillMaxWidth().weight(if (state.paletteDocked) 0.52f else 1f)) {
                        tree(Modifier.fillMaxSize(), null)
                    }
                }
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                // The canvas, sized by whatever chrome is docked around it: nothing floats over the layout.
                val canvas: @Composable (Modifier, androidx.compose.ui.unit.Dp) -> Unit = { mod, obscured ->
                    DesignCanvas(
                        state = state,
                        document = document,
                        render = render,
                        selected = selected,
                        onSelect = { select(it) },
                        actions = actions,
                        onOpenAttributes = { if (compact) Unit else if (!attributesFit) stripClosed = false else state.attributesDocked = true },
                        chipShown = false,
                        // The selection's tab; a compact Split selects for the code and shows no actions.
                        showActionBar = !compact,
                        isViewGroup = ::isViewGroup,
                        onDrop = ::drop,
                        obscuredBottom = obscured,
                        modifier = mod,
                        compact = compact,
                    )
                }
                if (compact) {
                    canvas(Modifier.fillMaxSize(), 0.dp)
                    val r = render
                    CompactMenu(
                        state = state,
                        rendering = progress != null || !rendered || late,
                        problems = problems.size,
                        resourceErrors = resourceErrors.size,
                        librariesNeedPreparing = r != null && r.librariesNeedPreparing,
                        onPanel = { state.sheet = it },
                        onDialog = { compactDialog = it },
                        modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                    )
                    when (compactDialog) {
                        CompactDialog.Problems -> ProblemsDialog(problems) { compactDialog = null }
                        CompactDialog.ResourceErrors -> CardDialog({ compactDialog = null }) {
                            ResourceErrorsCard(resourceErrors, lastRender = r != null && r.resourceErrors.isEmpty(), ctx, Modifier)
                        }
                        CompactDialog.PrepareLibraries -> CardDialog({ compactDialog = null }) {
                            PrepareLibrariesCard(
                                count = r?.unpreparedLibraryCount ?: 0,
                                preparing = preparing,
                                onPrepare = { if (renderer.prepareLibraries(path)) preparing = true },
                                modifier = Modifier,
                            )
                        }
                        null -> {}
                    }
                } else Column(Modifier.fillMaxSize()) {
                    DesignTopRow(state, stage = progress, rendering = progress != null || !rendered || late, problems = problems, modifier = Modifier.fillMaxWidth())
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        // A phone's properties strip and panel sheets rise over the bottom of the canvas (refitting the card
                        // to the space left would shrink the whole layout on every selection); the canvas keeps the
                        // selection above them.
                        val sheetCover = when {
                            sheets && state.sheet != null -> (paneHeight * state.sheetFraction - 44.dp).coerceAtLeast(0.dp)
                            showStrip -> with(density) { stripHeight.toDp() }
                            else -> 0.dp
                        }
                        canvas(Modifier.fillMaxSize(), sheetCover)
                        val r = render
                        if (resourceErrors.isNotEmpty()) {
                            ResourceErrorsCard(resourceErrors, lastRender = r != null && r.resourceErrors.isEmpty(), ctx, Modifier.align(Alignment.Center).padding(24.dp))
                        } else if (r != null && r.librariesNeedPreparing) {
                            PrepareLibrariesCard(
                                count = r.unpreparedLibraryCount,
                                preparing = preparing,
                                onPrepare = { if (renderer.prepareLibraries(path)) preparing = true },
                                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                            )
                        }
                        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { stripHeight = it.height }) {
                            // The last selection is kept so the strip still has content while it closes.
                            val lastSelected = remember { mutableStateOf<LayoutElement?>(null) }
                            if (selected != null) lastSelected.value = selected
                            val el = selected ?: lastSelected.value
                            AnimatedVisibility(
                                visible = showStrip && el != null,
                                enter = expandVertically(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow), expandFrom = Alignment.Top) +
                                    slideInVertically(spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)) { it / 3 } +
                                    fadeIn(tween(180)),
                                exit = shrinkVertically(tween(200), shrinkTowards = Alignment.Top) +
                                    slideOutVertically(tween(200)) { it / 3 } + fadeOut(tween(150)),
                            ) {
                                if (el != null) PropertyStrip(
                                    document = document,
                                    element = el,
                                    pc = PropertyContext(
                                        element = el,
                                        catalog = catalog,
                                        canEdit = ctx.canEdit,
                                        write = ::writeAttributes,
                                        complete = { a, f, c ->
                                            val doc = currentDocument()
                                            model.completeValue(path, doc.text, el.within(doc)?.ref ?: el.ref, a, f, c)
                                        },
                                        resources = { type -> model.resources(path, type) },
                                        themeColors = { model.themeColors(path) },
                                    ),
                                    strings = strings,
                                    onSelect = { select(it) },
                                    actions = actions,
                                    onExpand = { state.sheet = DesignPanel.Attributes },
                                    onClose = { stripClosed = true },
                                    modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp),
                                )
                            }
                        }
                    }
                    DesignBottomRow(state, docked, attributesFit, Modifier.fillMaxWidth())
                }
            }
            if (attributesFit && state.attributesDocked) {
                PanelFrame(Modifier.width(ATTRIBUTES_PANE_WIDTH).fillMaxHeight().padding(end = 12.dp, top = 12.dp, bottom = 12.dp)) {
                    attributes(Modifier.fillMaxSize(), null)
                }
            }
        }

        if (compact) {
            // The panels open over the whole window: the pane they would otherwise slide up in is too short.
            state.sheet?.let { panel ->
                CompactPanelSheet(onDismiss = { state.sheet = null }) { mod ->
                    when (panel) {
                        DesignPanel.Palette -> palette(mod) { state.sheet = null }
                        DesignPanel.Tree -> tree(mod) { state.sheet = null }
                        DesignPanel.Attributes -> attributes(mod) { state.sheet = null }
                    }
                }
            }
        } else if (sheets) {
            val sheet = state.sheet
            // Behind an open sheet, a tap anywhere else closes it (and does not also select the view under it).
            // A drag that starts in the sheet (a palette view onto the canvas) is the sheet's, so it still works.
            if (sheet != null) Box(
                Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { state.sheet = null } },
            )
            AnimatedVisibility(
                visible = sheet != null,
                modifier = Modifier.align(Alignment.BottomCenter),
                enter = slideInVertically { it / 2 } + fadeIn(),
                exit = slideOutVertically { it / 2 } + fadeOut(),
            ) {
                // Remembered so the closing animation still has content to slide out.
                val shown = remember { mutableStateOf(sheet) }
                if (sheet != null) shown.value = sheet
                DesignSheet(
                    state = state,
                    maxHeight = maxHeight,
                    onDismiss = { state.sheet = null },
                ) { mod ->
                    when (shown.value) {
                        DesignPanel.Palette -> palette(mod) { state.sheet = null }
                        DesignPanel.Tree -> tree(mod) { state.sheet = null }
                        DesignPanel.Attributes -> attributes(mod) { state.sheet = null }
                        null -> {}
                    }
                }
            }
        }

        // The dragged view, over everything.
        DragGhost(state.drag, designerOrigin)
    }
}

/** Shown until the first parse lands: nothing to select or edit yet. */
private val EMPTY_DOCUMENT = LayoutDocument("", null)

/**
 * This element in [doc]: itself when [doc] is the tree it came from, else the element at the same place there
 * ([SelectionKey]: by id, then by position), or null when there is none.
 */
internal fun LayoutElement.within(doc: LayoutDocument): LayoutElement? =
    if (doc.elements().any { it === this }) this else SelectionKey.of(this).resolve(doc)

/** What the selection's action bar can do; each closes over the current document and buffer. */
internal class DesignActions(
    val canEdit: Boolean,
    val duplicate: (LayoutElement) -> Unit,
    val delete: (LayoutElement) -> Unit,
    val selectParent: (LayoutElement) -> Unit,
    val showInCode: (LayoutElement) -> Unit,
)
