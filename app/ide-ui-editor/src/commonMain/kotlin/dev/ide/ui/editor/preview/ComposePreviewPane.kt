package dev.ide.ui.editor.preview

import kotlin.time.TimeSource
import dev.ide.ui.backend.UiFeatures
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ide.ui.ComposePreviewHost
import dev.ide.ui.LocalPreviewAnimation
import dev.ide.ui.LocalPreviewBufferStale
import dev.ide.ui.LocalPreviewPassReport
import dev.ide.ui.PreviewAnimationControl
import dev.ide.ui.PreviewPacing
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiComposePreview
import dev.ide.ui.components.CaDropdownMenu
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.loading
import dev.ide.ui.generated.resources.preview_choose_preview
import dev.ide.ui.generated.resources.preview_live
import dev.ide.ui.generated.resources.preview_no_preview_found
import dev.ide.ui.generated.resources.preview_paused
import dev.ide.ui.generated.resources.preview_preparing
import dev.ide.ui.generated.resources.preview_rebuild
import dev.ide.ui.generated.resources.preview_renders_on_device
import dev.ide.ui.generated.resources.preview_resume_live
import dev.ide.ui.generated.resources.preview_stop_live
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** How often the pane re-asks whether a preview can be lowered while nothing is indexing but it still can't. */
private const val PREVIEW_READY_RECHECK_MS = 600L

/** The keystroke a coming pass answers, and whether it only changed a literal. */
private class PreviewEdit(val typedAt: TimeSource.Monotonic.ValueTimeMark, val literal: Boolean)

/**
 * The Compose `@Preview` pane. Shares the exact [PreviewSurface] chrome with the layout-XML preview —
 * device selection, rotation, the Light/Night toggle, free pan + pinch/zoom — so both Preview views look
 * and behave the same. The open file's first `@Preview` is composed live inside the device card by the
 * platform render [host] (the on-device interpreter); the Night toggle drives the `uiMode`, mirroring
 * `@Preview(uiMode = UI_MODE_NIGHT_YES)`. The interpreter is NOT re-run on every keystroke: the rendered
 * buffer trails the editor by an idle debounce (except an edit that only changes a literal, which is patched
 * into the rendered program and shown at once), and a Stop/Resume button freezes it entirely so editing
 * does no interpretation work. The Live/Paused badge reflects that state; Rebuild renders the current
 * buffer on demand. With no host (desktop) the card shows the "renders on device" note.
 */
@Composable
fun ComposePreviewPane(
    path: String,
    text: String,
    backend: IdeBackend,
    host: ComposePreviewHost?,
    modifier: Modifier,
    /** Which `@Preview` function to render (chosen from the editor gutter); null/unknown → the first one. */
    selected: String? = null,
    /** Rendered in the editor's Split view: starts the surface's chrome bars collapsed (expandable on demand)
     *  and fits the preview to width so dragging the split divider doesn't rescale it (see [PreviewSurface]). */
    split: Boolean = false,
    /** Reports the pane's progress, for a caller rendering it off screen (see [PreviewPaneStatus]). */
    onStatus: ((PreviewPaneStatus) -> Unit)? = null,
) {
    val state = rememberPreviewSurfaceState(path)
    var previews by remember(path) { mutableStateOf<List<UiComposePreview>>(emptyList()) }
    var nonce by remember(path) { mutableStateOf(0) }
    var problems by remember(path) { mutableStateOf<List<PreviewIssue>>(emptyList()) }
    // Live preview is debounced + pausable so the interpreter doesn't re-run on every keystroke. `renderText`
    // is the buffer actually lowered + interpreted: while live it trails the editor by an idle delay (so a
    // burst of typing settles into ONE re-composition), and while paused it's frozen at its last value so
    // editing does no interpretation work at all. Rebuild renders the current buffer on demand regardless.
    var live by remember(path) { mutableStateOf(true) }
    var renderText by remember(path) { mutableStateOf(text) }
    val pacing = remember(path) { PreviewPacing() }
    val lastEdit = remember(path) { arrayOfNulls<PreviewEdit>(1) }
    LaunchedEffect(path, text, live) {
        if (!live) {
            lastEdit[0] = null // a Rebuild while paused answers the button, not the last keystroke
            return@LaunchedEffect
        }
        val typedAt = TimeSource.Monotonic.markNow()
        // A live-literal edit (only a number/string/char/boolean changed) is patched into the rendered program
        // without re-lowering, so it's cheap enough to show on every keystroke.
        val literal = host != null && runCatching { backend.preview.isLiveLiteralEdit(path, text) }.getOrDefault(false)
        if (!literal) delay(pacing.delay)
        lastEdit[0] = PreviewEdit(typedAt, literal)
        renderText = text
    }
    // The host's pass works on `renderText`; once the editor moves past it (typing resumed, and the next copy is
    // still in the debounce), that pass is lowering a buffer nobody will see and re-parsing the file at it. The
    // host stands down while this is true (see [LocalPreviewBufferStale]). Paused, nothing re-lowers anyway, and a
    // Rebuild must finish even if the user types on.
    val liveText = rememberUpdatedState(text)
    val liveNow = rememberUpdatedState(live)
    val bufferStale = remember(path) { derivedStateOf { liveNow.value && liveText.value != renderText } }
    // From the last keystroke to the edited program being ready to draw, or refused. A literal patch costs next to nothing, so it
    // says nothing about what a full pass costs.
    val passReport = remember(path) {
        { took: Duration, completed: Boolean, drawable: Boolean ->
            val edit = lastEdit[0]
            if (edit != null) {
                if (!edit.literal) pacing.onPass(took, completed)
                if (completed) {
                    lastEdit[0] = null
                    backend.diagnostics.recordPerf(
                        UiFeatures.PREVIEW_PERF_EVENT, edit.typedAt.elapsedNow().inWholeMilliseconds,
                        mapOf("kind" to "compose_edit", "edit" to if (edit.literal) "literal" else "code", "ok" to drawable.toString()),
                    )
                }
            }
        }
    }
    // Paused also freezes the preview's animations (an endless one otherwise keeps the host rendering and the IDE
    // redrawing for as long as it's on screen), and a host that sees one run nonstop pauses the pane itself.
    val animation = remember(path) {
        PreviewAnimationControl(derivedStateOf { !liveNow.value }) { live = false }
    }
    // Gate rendering on the workspace index being ready to resolve LIBRARY composables. Interpreting a preview
    // while the index is still building resolves library calls (e.g. material3's `lightColorScheme`) to zero
    // candidates and latches a "unresolved call" failure that never self-heals on its own.
    //
    // The index can build SEVERAL times on a cold open: the initial build, then a resync once dependency
    // resolution / an SDK-source attach commits the resolved classpath (each is one building→settled cycle).
    // A preview lowered in a transient gap BETWEEN those builds resolves against a PARTIAL classpath — the
    // "resumed straight into a preview, it rendered with unresolved-call warnings and stayed stuck" report.
    // So observe the index build state directly (its edges are the ONLY thing that moves readiness): show
    // Preparing whenever it's building, and re-lower (bump `nonce`) on EVERY building→settled edge, so the
    // final settle always re-lowers against the complete classpath, overwriting any earlier partial render.
    // Defaults ready=true (no host / a backend that doesn't index), so nothing changes when it's already built.
    var ready by remember(path) { mutableStateOf(true) }
    LaunchedEffect(path, host) {
        if (host == null) { ready = true; return@LaunchedEffect }
        // Judge every state the flow delivers, the current one included. Asking for readiness first and reading
        // the build state after left a gap: a build that settled in between was never seen (the "not ready" answer
        // predated it and no later edge came), so the pane sat on Preparing until the file was reopened.
        var building: Boolean? = null
        backend.search.indexStatus.collect { status ->
            if (status.building == building) return@collect
            val settled = building == true
            building = status.building
            if (status.building) {
                ready = false // a (re)build started — hold the preview until it settles
                return@collect
            }
            // Not building: check readiness, and re-lower when a build just settled so it runs against the
            // now-current classpath. Readiness can still trail the index (a scratch module's Compose runtime
            // attaching), so keep asking while nothing is building rather than wait for an edge that may not come.
            ready = runCatching { backend.preview.composePreviewReady(path) }.getOrDefault(true)
            if (ready && settled) nonce++
            while (!ready && !backend.search.indexStatus.value.building) {
                delay(PREVIEW_READY_RECHECK_MS.milliseconds)
                ready = runCatching { backend.preview.composePreviewReady(path) }.getOrDefault(true)
                if (ready) nonce++
            }
            if (ready) PreviewOpenClock.mark(path, "indexReady")
        }
    }
    // The engine is "working" either while the host is actively lowering/interpreting the rendered buffer
    // (it reports this via onBusy) or while a live edit is still settling through the debounce before the
    // host even sees it. Either way the on-screen render is stale, so the badge shows a loading state.
    var busy by remember(path) { mutableStateOf(false) }
    val loading = host != null && (busy || (live && renderText != text))

    // Preview render time for analytics: from the host going busy (lowering + interpreting) to it settling. The
    // first render of a file pays for lowering everything; later ones are re-renders after an edit, so they are
    // reported apart (`first`). Whether it worked is read a beat after it settles, because the host reports its
    // problems in the same frame but after the busy flag.
    val renderStart = remember(path) { arrayOfNulls<TimeSource.Monotonic.ValueTimeMark>(1) }
    val rendered = remember(path) { booleanArrayOf(false) }
    LaunchedEffect(busy) {
        if (busy) return@LaunchedEffect
        val start = renderStart[0] ?: return@LaunchedEffect
        renderStart[0] = null
        val ms = start.elapsedNow().inWholeMilliseconds
        delay(250)
        val ok = problems.none { it.level == PreviewIssueLevel.ERROR }
        backend.diagnostics.recordPerf(
            UiFeatures.PREVIEW_PERF_EVENT, ms,
            mapOf("kind" to "compose", "first" to (!rendered[0]).toString(), "ok" to ok.toString()),
        )
        rendered[0] = true
    }

    // Detect the @Preview variants from the rendered buffer (so the list/selection track what's on screen,
    // and detection stops churning while paused).
    var detected by remember(path) { mutableStateOf(false) }
    remember(path) { PreviewOpenClock.paneOpened(path) }
    LaunchedEffect(path, renderText) {
        previews = runCatching {
            backend.preview.composePreviews(
                path, renderText
            )
        }.getOrDefault(emptyList())
        detected = true
        PreviewOpenClock.mark(path, "detected")
    }
    // Variant selection: the editor gutter picks one (via [selected]); the in-pane selector can override it
    // (cleared whenever the gutter selection changes so a fresh gutter tap wins).
    var picked by remember(path) { mutableStateOf<String?>(null) }
    LaunchedEffect(selected) { picked = null }
    val current =
        previews.firstOrNull { it.variantId == (picked ?: selected) } ?: previews.firstOrNull()
    val cfg = current?.config

    // A @Preview(device=...)/widthDp/heightDp sizes the card to that profile instead of the user's selection.
    // A sizeless @Preview(showSystemUi=true) frames the DEFAULT_PHONE (Android Studio parity), so the card + the
    // mock system-UI chrome have a real phone viewport to fill instead of the user's picker device.
    val deviceOverride = remember(cfg?.device, cfg?.widthDp, cfg?.heightDp, cfg?.showSystemUi) {
        cfg?.let {
            PreviewDevices.resolve(it.device, it.widthDp, it.heightDp)
                ?: if (it.showSystemUi) PreviewDevices.DEFAULT_PHONE else null
        }
    }
    // With no device/size and no system UI, a Compose @Preview wraps the composable's own size (not a phone).
    val wrap = current != null && deviceOverride == null && !(cfg?.showSystemUi ?: false)
    // A @Preview(uiMode = UI_MODE_NIGHT_*) defaults the surface to that scheme on variant change; the user can
    // still toggle Night afterward (until they switch variants).
    LaunchedEffect(current?.variantId) { cfg?.nightMode?.let { state.night = it } }
    // @Preview(showBackground=true, backgroundColor=...) paints the card; otherwise the surface's light/dark card.
    val cardBg = cfg?.takeIf { it.showBackground && it.backgroundColor != null }
        ?.let { Color(it.backgroundColor!!) } ?: if (state.night) Color(0xFF161719) else Color.White

    if (onStatus != null) {
        val status = when {
            !detected -> PreviewPaneStatus(settled = false)
            current == null -> PreviewPaneStatus(settled = true, failed = true, problems = listOf("No @Preview function in this file."))
            host == null -> PreviewPaneStatus(settled = true, failed = true, problems = listOf("This host has no Compose preview renderer."))
            !ready || loading -> PreviewPaneStatus(settled = false, label = current.label)
            else -> PreviewPaneStatus(settled = true, label = current.label, problems = problems.map { it.describe() })
        }
        val report by rememberUpdatedState(onStatus)
        LaunchedEffect(status) { report(status) }
    }

    PreviewSurface(
        modifier = modifier,
        state = state,
        deviceOverride = deviceOverride,
        wrapContent = wrap,
        split = split,
        cardColor = cardBg,
        cardBorderColor = MaterialTheme.colorScheme.outline,
        overlays = {
            PreviewProblemChip(problems, Modifier.align(Alignment.TopStart).padding(Ca.spacing.s3))
        },
        topBarExtras = { compact ->
            // The variant being previewed. With several variants it's a dropdown (grouped by @Preview group) so
            // any can be picked; with one it's a plain label. Weighted + ellipsized so it shrinks (instead of
            // squishing the status badge) as the bar narrows, and capped tighter when compact.
            if (current != null) {
                Divider()
                if (previews.size > 1) {
                    VariantSelector(
                        previews = previews, current = current, compact = compact,
                        onSelect = { picked = it.variantId },
                    )
                } else {
                    Text(
                        current.label,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                            .widthIn(max = if (compact) 96.dp else 168.dp)
                            .padding(horizontal = Ca.spacing.s1),
                    )
                }
            }
            if (host != null) {
                Divider()
                Row(
                    Modifier.padding(horizontal = Ca.spacing.s1),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    // When compact the status is icon-only (a colored dot, or a spinner while catching up) — the
                    // Live/Loading/Paused label is dropped so the bar fits a small surface.
                    when {
                        // Engine catching up to a fresh buffer (compiling/interpreting): a spinner, not a dot.
                        loading -> {
                            CircularProgressIndicator(
                                Modifier.size(9.dp), color = Ide.colors.warning, strokeWidth = 1.5.dp
                            )
                            if (!compact) Text(
                                stringResource(Res.string.loading),
                                color = Ide.colors.warning,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        live -> {
                            Box(
                                Modifier.size(if (compact) 7.dp else 6.dp)
                                    .background(Ide.colors.run, RoundedCornerShape(Ca.radius.pill))
                            )
                            if (!compact) Text(
                                stringResource(Res.string.preview_live),
                                color = Ide.colors.run,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        else -> {
                            Box(
                                Modifier.size(if (compact) 7.dp else 6.dp).background(
                                    MaterialTheme.colorScheme.outline, RoundedCornerShape(Ca.radius.pill)
                                )
                            )
                            if (!compact) Text(
                                stringResource(Res.string.preview_paused),
                                color = MaterialTheme.colorScheme.outline,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        },
        bottomBarExtras = {
            // Stop/resume the live preview so editing doesn't trigger interpretation and animations freeze
            // (host-only — desktop has no live interpreter). Resuming catches up to the current buffer after the
            // usual debounce.
            if (host != null) {
                Divider()
                PillButton({ live = !live }) {
                    Icon(
                        if (live) CaIcons.stop else CaIcons.play,
                        if (live) stringResource(Res.string.preview_stop_live) else stringResource(Res.string.preview_resume_live),
                        Modifier.size(15.dp),
                        tint = if (live) MaterialTheme.colorScheme.onSurfaceVariant else Ide.colors.run,
                    )
                }
            }
            Divider()
            // Render the current buffer now (also the manual trigger while paused).
            PillButton({ renderText = text; nonce++ }) {
                Icon(
                    CaIcons.refresh,
                    stringResource(Res.string.preview_rebuild),
                    Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
    ) { _, _, density ->
        val base = LocalDensity.current
        // Wrap mode: the card sizes to the composable, so the content (and this box) must wrap too rather than
        // fill a fixed viewport. Fixed mode fills the device card.
        val contentMod = if (wrap) Modifier.wrapContentSize() else Modifier.fillMaxSize()
        // What the agent's screenshot_preview sees: the device card's content, at render scale.
        val capture = rememberPreviewCapture(path, current?.label ?: path.substringAfterLast('/'))
        Box(contentMod.then(capture), contentAlignment = Alignment.Center) {
            when {
                host != null && current != null && !ready -> {
                    // The index is still building — wait rather than render a preview whose library composables
                    // (material3, etc.) would resolve to zero candidates and fail. The poll above flips `ready`
                    // and re-renders once it's built.
                    LaunchedEffect(Unit) { problems = emptyList(); busy = false }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            color = if (state.night) Color(0xFFA0A1AA) else MaterialTheme.colorScheme.outline,
                        )
                        Text(
                            stringResource(Res.string.preview_preparing),
                            color = if (state.night) Color(0xFFA0A1AA) else MaterialTheme.colorScheme.outline,
                            style = MaterialTheme.typography.bodySmall,
                            textAlign = TextAlign.Center,
                        )
                    }
                }

                host != null && current != null -> key(nonce, current.variantId) {
                    // Render at DEVICE scale by lowering the DENSITY the content sees: the card is already
                    // sized to the device viewport in px, so telling the content it has the device's density
                    // makes it lay out at the device's dp (a phone UI uses a phone's worth of width), and the
                    // surface's pan/zoom graphicsLayer scales the result. A @Preview(fontScale=...) multiplies
                    // the font scale. Night drives the host's uiMode; the host reports problems back to the chip.
                    val fontScale = base.fontScale * (current.config.fontScale ?: 1f)
                    CompositionLocalProvider(
                        LocalDensity provides Density(density, fontScale),
                        LocalPreviewBufferStale provides bufferStale,
                        LocalPreviewPassReport provides passReport,
                        LocalPreviewAnimation provides animation,
                    ) {
                        val preview = @Composable {
                            host.Preview(
                                path,
                                current,
                                renderText,
                                state.night,
                                { problems = it },
                                { b ->
                                    if (b && !busy) renderStart[0] = TimeSource.Monotonic.markNow()
                                    busy = b
                                },
                                contentMod
                            )
                        }
                        // @Preview(showSystemUi=true) frames the preview in a mock status + navigation bar (always
                        // fixed-size, never wrap), so the device chrome has a viewport to fill.
                        if (current.config.showSystemUi) SystemUiChrome(
                            state.night, Modifier.fillMaxSize(), preview
                        )
                        else preview()
                    }
                }

                else -> {
                    LaunchedEffect(Unit) { problems = emptyList(); busy = false }
                    Text(
                        if (current == null) stringResource(Res.string.preview_no_preview_found) else stringResource(Res.string.preview_renders_on_device),
                        color = if (state.night) Color(0xFFA0A1AA) else MaterialTheme.colorScheme.outline,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(20.dp),
                    )
                }
            }
        }
    }
}

/** The top-bar preview picker shown when a file has several `@Preview` variants: a pill of the current label
 *  that drops down the full list (each prefixed with its `@Preview(group=...)` when set). */
@Composable
private fun RowScope.VariantSelector(
    previews: List<UiComposePreview>,
    current: UiComposePreview,
    compact: Boolean,
    onSelect: (UiComposePreview) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.weight(1f, fill = false)) {
        PillButton({ open = true }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    current.label,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = if (compact) 76.dp else 144.dp)
                        .padding(start = Ca.spacing.s1),
                )
                Icon(
                    CaIcons.chevronDown,
                    stringResource(Res.string.preview_choose_preview),
                    Modifier.size(13.dp).padding(start = 2.dp),
                    tint = MaterialTheme.colorScheme.outline
                )
            }
        }
        CaDropdownMenu(
            expanded = open, onDismissRequest = { open = false },
        ) {
            previews.forEach { p ->
                DropdownMenuItem(
                    text = {
                        Text(
                            if (p.group != null) "${p.group} · ${p.label}" else p.label,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (p.variantId == current.variantId) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (p.variantId == current.variantId) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    },
                    onClick = { onSelect(p); open = false },
                )
            }
        }
    }
}

/** Frames a `@Preview(showSystemUi = true)` preview in a mock status + navigation bar so the composable is
 *  seen inside a phone shell (matching Android Studio's system-UI chrome), not edge-to-edge. */
@Composable
private fun SystemUiChrome(dark: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    val bar = if (dark) Color(0xFF0B0B0D) else Color(0xFF35363A)
    val fg = Color.White.copy(alpha = 0.85f)
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().height(PreviewDevices.STATUS_BAR_DP.dp).background(bar).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("12:00", color = fg, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(3) { Box(Modifier.size(8.dp).background(fg, RoundedCornerShape(2.dp))) }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { content() }
        Row(
            Modifier.fillMaxWidth().height(PreviewDevices.NAV_BAR_DP.dp).background(bar),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            Box(Modifier.size(11.dp).background(fg.copy(alpha = 0.6f), RoundedCornerShape(2.dp)))
            Box(Modifier.size(13.dp).background(fg.copy(alpha = 0.6f), CircleShape))
            Box(Modifier.size(11.dp).background(fg.copy(alpha = 0.6f), RoundedCornerShape(2.dp)))
        }
    }
}
