package dev.ide.android

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import android.view.TextureView
import android.graphics.SurfaceTexture
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent as AndroidKeyEvent
import android.view.MotionEvent as AndroidMotionEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.ide.core.preview.previewAttempt
import dev.ide.interp.PreviewResourceResolver
import dev.ide.interp.PreviewSandboxPolicy
import dev.ide.interp.SandboxCategory
import dev.ide.interp.SandboxFinding
import androidx.compose.ui.unit.sp
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.android.preview.ComposePreviewRemoteClient
import dev.ide.android.preview.PreviewOpenTimeline
import dev.ide.android.preview.PreviewFrameCache
import dev.ide.android.preview.LastFrameOrSpinner
import dev.ide.core.IdeServicesBackend
import dev.ide.core.LoweredComposePreview
import dev.ide.core.preview.PreviewOutcome
import dev.ide.core.preview.ensurePreviewPassCurrent
import dev.ide.core.preview.resolvePreviewOutcome
import dev.ide.interp.compose.ComposePreviewRenderer
import dev.ide.interp.compose.PreviewParameterBinding
import dev.ide.interp.compose.VmLibraryExecutor
import dev.ide.ui.ComposePreviewHost
import dev.ide.ui.EndlessAnimationWatch
import dev.ide.ui.LocalPreviewAnimation
import dev.ide.ui.LocalPreviewBufferStale
import dev.ide.ui.LocalPreviewPassReport
import dev.ide.ui.whileBufferCurrent
import dev.ide.ui.backend.UiComposePreview
import dev.ide.ui.editor.preview.PreviewDevices
import dev.ide.ui.editor.preview.PreviewIssue
import dev.ide.ui.editor.preview.PreviewIssueLevel
import dev.ide.ui.editor.preview.PreviewRenderError
import dev.ide.platform.DeviceMemory
import dev.ide.platform.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Poll cadence + patience while the classpath warms (first-run indexing / scratch dep attach) before the
 *  preview gives up waiting and surfaces whatever it can lower. ~3 min comfortably covers a cold first-run
 *  index; the cap only bites the degenerate case where readiness never arrives (e.g. an offline scratch). */
private const val PREVIEW_READY_POLL_MS = 600L
private const val PREVIEW_READY_MAX_ATTEMPTS = 300

/** Upper bound on the off-screen render canvas (px = dp × density, clamped); the surface's dp size comes from
 *  [PreviewDevices.renderSurfaceDp] so it matches the card's device/aspect. */
private const val MAX_PREVIEW_PX = 2400
/** Fall back to the in-process renderer if the `:preview` session streams no frame within this long of opening. */
private const val REMOTE_FIRST_FRAME_TIMEOUT_MS = 6_000L

/** After [REMOTE_FIRST_FRAME_TIMEOUT_MS], how often the watchdog asks `:preview` whether it is still working. */
private const val REMOTE_WATCH_POLL_MS = 1_000L

/** At the cap, `:preview`'s main thread on one task this long is reported as `stuck` rather than `timeout`. */
private const val REMOTE_STUCK_MS = 10_000L

/** The longest a working `:preview` gets to produce a first frame before the in-process renderer takes over. */
private const val REMOTE_FIRST_FRAME_CAP_MS = 30_000L

/** How often a running remote preview is checked for an endless animation (see [EndlessAnimationWatch]). */
private const val ENDLESS_ANIMATION_CHECK_MS = 1_000L
/** How long a preview's frame must stay unchanged before it is saved as its last frame (see PreviewFrameCache). */
private const val FRAME_SAVE_SETTLE_MS = 800L

private val inProcessLog = Log.logger("AndroidComposePreviewHost")
private val remoteLog = Log.logger("ComposePreviewRemote")

/**
 * The on-device Compose preview host (the editor's live-pixel renderer). Lowers the open file's `@Preview`
 * through the backend (off the UI thread, serialized with other language work), then composes it via
 * [ComposePreviewRenderer] into the IDE's own composition. Held by [MainActivity] over a stable
 * [IdeServicesBackend] — which swaps its inner services on project switch — so one host serves all projects.
 */
class AndroidComposePreviewHost(private val backend: IdeServicesBackend, context: Context) : ComposePreviewHost {

    private val context: Context = context.applicationContext

    private val log = Log.logger("AndroidComposePreviewHost")

    // The last answers to the remote render's setup reads, per file. The pane remounts the host on every variant
    // switch and every index settle, and each read is a trip through the engine queue (130-230 ms before a switch
    // could even reach for a session). A mount starts from these and refreshes them; a changed answer (a dependency
    // added) still re-keys the session.
    private val inProcessReasonMemo = java.util.concurrent.atomic.AtomicReference<InProcessReason?>(null)

    /** An answer of [inProcessReason]; [code] null means the preview renders in `:preview`. */
    private class InProcessReason(val code: String?)

    private val jarsMemo = java.util.concurrent.ConcurrentHashMap<String, Array<String>>()
    private val resRootsMemo = java.util.concurrent.ConcurrentHashMap<String, Pair<Array<String>, String>?>()
    private val resRootsKnown = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val sandboxIdsMemo = java.util.concurrent.atomic.AtomicReference<List<String>?>(null)

    private val remoteClient: ComposePreviewRemoteClient by lazy { ComposePreviewRemoteClient.get(context) }

    /** Start `:preview` ahead of a first open. Not on a phone short of memory, where a process that may go unused
     *  can push the IDE itself out. */
    override suspend fun prepare() {
        if (remoteClient.isConnected()) return
        if (AndroidMemory.lowPhysicalMemory || DeviceMemory.isLow || AndroidMemory.underPressure(context)) return
        if (inProcessReason(backend, context) != null) return
        withContext(Dispatchers.IO) { runCatching { remoteClient.warmUp() } }
    }

    @Composable
    override fun Preview(path: String, preview: UiComposePreview, text: String, dark: Boolean, onProblems: (List<PreviewIssue>) -> Unit, onBusy: (Boolean) -> Unit, modifier: Modifier) {
        val report by rememberUpdatedState(onProblems)
        val reportBusy by rememberUpdatedState(onBusy)
        // The last buffer that lowered cleanly, retained across edits (survives text changes; reset on a file /
        // variant switch). A mid-edit / syntactically-broken buffer must never reach the Compose runtime — the
        // debounced re-lower returns null for it, and we keep this last good render on screen instead of blanking
        // (or, worse, churning a half-formed tree that corrupts the shared composer with "Missed endGroup").
        val lastGood = remember(path, preview.variantId) { arrayOfNulls<LoweredComposePreview>(1) }
        // Stand down while the pane's buffer is already outdated (see LocalPreviewBufferStale).
        val stale = LocalPreviewBufferStale.current
        val passReport by rememberUpdatedState(LocalPreviewPassReport.current)
        // Where the time to this mount's first frame goes (logcat + analytics). The pane remounts this host per
        // variant and per index settle, so each timeline covers one open or switch.
        val timingContext = LocalContext.current
        val timeline = remember(path, preview.variantId) {
            PreviewOpenTimeline(path, preview.variantId, ComposePreviewRemoteClient.get(timingContext).isConnected()) { e, ms, d ->
                backend.recordPerf(e, ms, d, null)
            }
        }
        val state by produceState<PreviewState>(PreviewState.Loading, path, preview.functionName, preview.arity, text) {
            // First-run resilience: while the workspace index is still building, library composables (`Text`,
            // `Column`, `remember`) resolve to 0 candidates and the lower fails. Rather than latch that transient
            // failure into a permanent "unresolved call" error, stay in Loading and re-lower until the classpath
            // warms (composePreviewReady flips true). Bounded so a genuinely unsupported preview still surfaces
            // its reason instead of spinning forever.
            // Every engine call goes through [previewAttempt] and every publish through
            // [ensurePreviewPassCurrent], so a pass superseded by the next keystroke dies where it stands
            // instead of racing the live pass — see those two for the stale-tree race they close.
            val editing = lastGood[0] != null
            var drawable = false
            whileBufferCurrent(stale, { took, completed -> if (editing) passReport(took, completed, drawable) }) {
                drawable = false
                var attempts = 0
                while (true) {
                    // Nothing on screen yet (just opened, or switched here): queue with the editor's passes, not behind them.
                    val lowered = previewAttempt {
                        backend.lowerComposePreview(path, preview.functionName, preview.arity, text, urgent = lastGood[0] == null)
                    }
                    if (lowered != null) {
                        ensurePreviewPassCurrent()
                        lastGood[0] = lowered
                        drawable = true
                        timeline.mark("lowered")
                        value = PreviewState.Ready(lowered)
                        break
                    }
                    val ready = previewAttempt { backend.composePreviewReady(path) } ?: true
                    if (ready || attempts++ >= PREVIEW_READY_MAX_ATTEMPTS) {
                        // Broken / not-yet-lowerable buffer: keep the last good render (a broken tree must never reach
                        // Compose); only when nothing ever rendered do we surface WHY (the unsupported constructs +
                        // offending source, so a gap is investigable). Even a thrown error becomes a visible reason.
                        val outcome = resolvePreviewOutcome(null, lastGood[0]) {
                            // composePreviewDiagnostics reports its own failures as a reason, so a null here means
                            // the call was cancelled — which previewAttempt has already rethrown.
                            previewAttempt { backend.composePreviewDiagnostics(path, preview.functionName, preview.arity, text) }
                                ?.ifEmpty { listOf("no reason reported (analysis returned nothing)") }
                                ?: emptyList()
                        }
                        ensurePreviewPassCurrent()
                        if (outcome is PreviewOutcome.Unavailable) {
                            timeline.finish("notInterpretable", dev.ide.core.services.PreviewRefusalCategory.of(outcome.reasons),
                                dev.ide.core.services.PreviewRefusalCategory.detail(outcome.reasons))
                        }
                        value = when (outcome) {
                            is PreviewOutcome.Render -> PreviewState.Ready(outcome.lowered)
                            is PreviewOutcome.Unavailable -> PreviewState.NotInterpretable(outcome.reasons)
                        }
                        break
                    }
                    value = PreviewState.Loading
                    timeline.mark("waitingForIndex")
                    delay(PREVIEW_READY_POLL_MS)
                }
            }
        }
        // Heavy in-process render inputs (the bytecode VM executor over the module jars + the parsed resource
        // resolver) are built lazily inside [InProcessComposePreview] — the FALLBACK path — so the isolated
        // (`:preview`) render, the common case when the toggle is on, doesn't pay to open every jar and parse all
        // res XML only to discard it (the remote process rebuilds its own from the jar/res roots).
        val night = dark || (preview.config.nightMode == true)
        val density = LocalDensity.current.density
        // The preview sandbox: block file/network/Android-system/process escapes per the project's Compose
        // Preview settings. The default-restricted policy serves the FIRST pass too (no unrestricted window
        // while the settings read is in flight); the configured one replaces it only when the project
        // actually relaxes a category (else the instance — and its findings — stays stable).
        val defaultSandbox = remember(path) { PreviewSandboxPolicy(SandboxCategory.entries.toSet()) }
        // The restricted category IDS, kept alongside the policy: the in-process renderer takes the policy
        // object, but `:preview` can only be handed the ids over AIDL and builds its own policy from them.
        // In the categories' own order, and starting from the last answer: the ids are part of the key a parked
        // `:preview` session is reused by, so a set read in hash order (or late) kept a switch from reusing one.
        var sandboxIds by remember(path) { mutableStateOf(sandboxIdsMemo.get() ?: SandboxCategory.entries.map { it.id }) }
        val sandbox by produceState(defaultSandbox, path) {
            val ids = runCatching { backend.composePreviewSandbox() }.getOrNull() ?: return@produceState
            val cats = ids.mapNotNullTo(HashSet()) { SandboxCategory.fromId(it) }
            val ordered = SandboxCategory.entries.filter { it in cats }.map { it.id }
            sandboxIdsMemo.set(ordered)
            if (ordered != sandboxIds) sandboxIds = ordered
            if (cats != SandboxCategory.entries.toSet()) value = PreviewSandboxPolicy(cats)
        }
        var renderError by remember(path, preview.variantId, text) { mutableStateOf<Throwable?>(null) }
        var partialError by remember(path, preview.variantId, text) { mutableStateOf<Throwable?>(null) }
        // The same thing as [partialError] but reported over AIDL by `:preview`, which can only send a message.
        // Kept separate rather than fabricating a Throwable, and reset on a buffer edit like the rest.
        var remotePartial by remember(path, preview.variantId, text) { mutableStateOf<String?>(null) }
        var sandboxFindings by remember(path, preview.variantId, text) { mutableStateOf(listOf<SandboxFinding>()) }
        // A buffer edit resets the recorded findings so the chip reflects the current text — a still-present
        // blocked call re-records on the next render pass.
        LaunchedEffect(text, sandbox) { sandbox.clearFindings() }
        // The interpreter re-runs on every recomposition pass, so a content lambda that fails deterministically
        // hands the renderer a FRESH Throwable each pass. Writing that to `partialError` (read during
        // composition) every pass would invalidate → re-run → invalidate … an unbounded recomposition loop.
        // Track the last error identity (type + message) and update state only when it actually changes — incl.
        // clearing to null. Keyed alongside `partialError` so both reset together on a new buffer.
        val partialKey = remember(path, preview.variantId, text) { arrayOfNulls<String>(1) }

        // Tell the pane when the engine is busy lowering/interpreting the buffer (the Loading phase) vs. settled,
        // so its badge can show a loading state while a fresh edit is being caught up to.
        LaunchedEffect(state) { reportBusy(state is PreviewState.Loading) }

        // Report interpret/render problems to the pane's shared problem chip (cleared when it renders cleanly),
        // so the details live in the tappable chip rather than covering the device frame.
        // renderError = top-level failure (preview replaced by error view); partialError = content-lambda error
        // (preview still shows, but lazy content like LazyColumn items may be incomplete).
        LaunchedEffect(state, renderError, partialError, remotePartial, sandboxFindings) {
            val err = renderError
            // Whichever renderer is live reports through its own channel: in-process hands over the Throwable,
            // `:preview` sends the message over AIDL. Both mean the same thing to the user, so both produce the
            // same warning — the isolated path used to produce nothing at all.
            val partialMsg = partialError?.let { it.message ?: it::class.simpleName ?: "Unknown error" }
                ?: remotePartial
            val issues = when {
                err != null -> listOf(PreviewIssue(PreviewIssueLevel.ERROR, "Preview failed to render", err.message ?: err::class.simpleName ?: "Unknown error"))
                partialMsg != null -> listOf(PreviewIssue(PreviewIssueLevel.WARNING, "Preview partially rendered", partialMsg))
                state is PreviewState.NotInterpretable -> (state as PreviewState.NotInterpretable).reasons.map { PreviewIssue(PreviewIssueLevel.WARNING, "Preview not interpretable", it) }
                else -> emptyList()
            }
            // Sandbox blocks ride along whatever else is reported: the stubbed call returned null, so the
            // preview may LOOK fine — the chip is the only place the block is visible.
            report(issues + sandboxFindings.map { PreviewIssue(PreviewIssueLevel.WARNING, "Preview blocked ${it.category.label}", it.member) })
        }

        // Force the requested night mode so a theme reading isSystemInDarkTheme() (i.e. LocalConfiguration's
        // uiMode) renders the same preview Light or Dark. The effective night is the surface's Night toggle OR
        // the variant's own @Preview(uiMode = UI_MODE_NIGHT_YES). A @Preview(locale=...) overrides the locale
        // so a localized string/resource resolves the way that variant declares. (`night` is computed above,
        // where the resource resolver is built.)
        val locale = preview.config.locale?.takeIf { it.isNotBlank() }
        val base = LocalConfiguration.current
        val cfg = remember(base, night, locale) {
            Configuration(base).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    (if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
                // @Preview locale qualifiers use the resource form ("fr-rFR"); normalize to a BCP-47 tag.
                locale?.let { setLocale(java.util.Locale.forLanguageTag(it.replace("-r", "-"))) }
            }
        }
        // Preview process isolation (docs/compose-preview-isolation.md): when the toggle is on, render the
        // @Preview in the :preview OS process and draw the streamed frame, so a runaway recomposition or crash
        // pegs only :preview, not the IDE. Experimental — @PreviewParameter / locale previews stay in-process
        // (the remote path doesn't cover them yet), and ANY remote failure (bind/open/render error, or no frame
        // within the deadline) flips `useRemote` off so the in-process renderer takes over with no visible break.
        val context = LocalContext.current
        val remoteClient = remember { ComposePreviewRemoteClient.get(context) }
        // Warm `:preview` the moment a preview mounts (when the isolation toggle is on): forking the process +
        // binding the service is the single biggest first-open cost, so overlap it with lowering / resource
        // resolution instead of paying it serially at openSession(). Idempotent — later mounts no-op.
        LaunchedEffect(Unit) {
            if (inProcessReason(backend, context) == null) {
                runCatching { withContext(Dispatchers.IO) { remoteClient.warmUp() } }
            }
        }
        // Null until known: a session opened with no jars and then reopened with the real ones paid for two.
        val remoteJars by produceState<Array<String>?>(jarsMemo[path], path) {
            val jars = runCatching { backend.composePreviewLibs(path)?.jars?.map { it.toString() }?.toTypedArray() }.getOrNull() ?: emptyArray()
            jarsMemo[path] = jars
            if (!jars.contentEquals(value)) value = jars
        }
        // The module's res dirs + R namespace, so :preview rebuilds the resource repository itself (it can't
        // receive the in-memory one) → `stringResource(R.string.x)`/`colorResource`/… resolve remotely too. The
        // `.second` flag makes the remote render WAIT for this (else it opens with no resources and R.* fails).
        val remoteResLoad by produceState(resRootsMemo[path] to (path in resRootsKnown), path) {
            val roots = runCatching { backend.composePreviewResourceRoots(path) }.getOrNull()
            val loaded = roots?.let { it.resDirs.map { d -> d.toString() }.toTypedArray() to it.namespace }
            if (loaded == null) resRootsMemo.remove(path) else resRootsMemo[path] = loaded
            resRootsKnown += path
            val old = value.first
            val same = value.second && (old == null && loaded == null ||
                old != null && loaded != null && old.first.contentEquals(loaded.first) && old.second == loaded.second)
            if (!same) value = loaded to true
        }
        val remoteRes = remoteResLoad.first
        val remoteResReady = remoteResLoad.second
        LaunchedEffect(remoteResReady) { if (remoteResReady) timeline.mark("resRoots") }
        // Null until the isolation setting is read: rendering in-process meanwhile would start the whole in-process
        // pipeline (every jar opened, every resource parsed) only to throw it away when the remote one takes over.
        val eligibleOtherwise = !preview.hasParameter && preview.config.locale == null
        fun eligible(answer: InProcessReason): Boolean {
            timeline.inProcessReason = answer.code ?: if (preview.hasParameter) "parameter" else if (!eligibleOtherwise) "locale" else null
            return answer.code == null && eligibleOtherwise
        }
        val lastReason = remember(path, preview.variantId) { inProcessReasonMemo.get()?.let(::eligible) }
        val remoteEligible by produceState(lastReason, path, preview.variantId) {
            val answer = InProcessReason(inProcessReason(backend, context))
            inProcessReasonMemo.set(answer)
            value = eligible(answer)
        }
        var useRemote by remember(path, preview.variantId, remoteEligible) { mutableStateOf(remoteEligible == true) }
        CompositionLocalProvider(LocalConfiguration provides cfg) {
            BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
                // The remote session opens as soon as its classpath and resource roots are known, WHILE the preview is
                // still lowering: starting `:preview`'s executor, resources and surface took ~0.8 s that used to
                // follow the lowering. The program reaches the session when it is ready (update).
            // A wrap-to-content preview (no device / widthDp / heightDp / showSystemUi) is rendered
            // at the device viewport as a MAX bound; the `:preview` measures the composable's
            // intrinsic size within it and reports it back so the frame is cropped + the card sized
            // to the content. A fixed-size preview fills the surface (no crop): render at the ACTUAL
            // device size (via PreviewDevices) so the streamed frame matches the card's aspect — a
            // fixed default (411×731) letterboxed a taller phone, leaving white bands. For
            // showSystemUi the render targets the BODY between the mock status + nav bars so the
            // content fills the chrome's slot (Studio parity: a sizeless one frames DEFAULT_PHONE).
            val pcfg = preview.config
            val surfaceDp = PreviewDevices.renderSurfaceDp(pcfg.device, pcfg.widthDp, pcfg.heightDp, pcfg.showSystemUi)
            val wrapContent = surfaceDp == null
            val cfgWDp = surfaceDp?.first ?: PreviewDevices.DEFAULT_VIEWPORT_WIDTH_DP
            val cfgHDp = surfaceDp?.second ?: PreviewDevices.DEFAULT_VIEWPORT_HEIGHT_DP
            // The pane's Rotate turns the card landscape, but the config sizes above are the device's portrait ones:
            // the remote surface kept rendering portrait into a landscape card (a cropped middle strip). When the
            // slot this preview is given is turned the other way, render at the slot's own size (the pane's density
            // is the device's, so its dp ARE device dp, mock system bars already taken out) — what in-process fills.
            val slotW = maxWidth.value
            val slotH = maxHeight.value
            val rotated = surfaceDp != null && constraints.hasBoundedWidth && constraints.hasBoundedHeight &&
                slotW >= 1f && slotH >= 1f && (slotW > slotH) != (cfgWDp > cfgHDp)
            val wDp = if (rotated) slotW.toInt() else cfgWDp
            val hDp = if (rotated) slotH.toInt() else cfgHDp
            // Clamp UNIFORMLY (both axes by the same factor) so the surface keeps the card's aspect
            // even when a high-density / tall device would exceed MAX_PREVIEW_PX — a per-axis clamp
            // skewed the aspect, which re-introduced letterboxing AND offset the forwarded touch
            // coordinates (the FillWidth frame no longer lined up with the display rect).
            val rawW = wDp * density
            val rawH = hDp * density
            val clamp = minOf(1f, MAX_PREVIEW_PX / rawW, MAX_PREVIEW_PX / rawH)
            val widthPx = (rawW * clamp).toInt().coerceAtLeast(1)
            val heightPx = (rawH * clamp).toInt().coerceAtLeast(1)
            // This preview's last frame, shown in place of a spinner until the live one arrives (see PreviewFrameCache).
            val frameKey = PreviewFrameCache.key(path, preview.variantId, night, widthPx, heightPx)
                val remoteNow = remoteEligible == true && useRemote && state !is PreviewState.NotInterpretable
                if (remoteNow) {
                        // Remote render: wait only for the remote res roots (`:preview` rebuilds its own resources)
                        // — NOT the in-process resource parse, which the isolated path doesn't use.
                        val jars = remoteJars
                        if (!remoteResReady || jars == null) LastFrameOrSpinner(frameKey, Modifier.fillMaxWidth()) { timeline.mark("lastFrame") } else {
                            RemoteComposePreview(
                                client = remoteClient, lowered = (state as? PreviewState.Ready)?.lowered, jars = jars,
                                resRoots = remoteRes?.first ?: emptyArray(), namespace = remoteRes?.second ?: "",
                                widthPx = widthPx, heightPx = heightPx, density = density, night = night,
                                wrapContent = wrapContent, frameKey = frameKey,
                                onUnavailable = { cause -> timeline.mark("fallback"); timeline.fallbackCause = cause; useRemote = false },
                                timeline = timeline,
                                onPartialError = { remotePartial = it },
                                sandbox = sandboxIds,
                                onSandboxFindings = { if (it != sandboxFindings) sandboxFindings = it },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                } else when (val s = state) {
                    is PreviewState.Loading -> LastFrameOrSpinner(frameKey, Modifier.fillMaxWidth()) { timeline.mark("lastFrame") }
                    is PreviewState.Ready -> if (remoteEligible == null) {
                        LastFrameOrSpinner(frameKey, Modifier.fillMaxWidth()) { timeline.mark("lastFrame") }
                    } else {
                        // In-process render (isolation off, or a remote failure fell back here): this composable
                        // builds the VM executor + resource resolver on demand, so that heavy work never runs on
                        // the isolated path. Its render outcomes flow up to the hoisted state → the shared chip.
                        LaunchedEffect(Unit) { withFrameNanos { }; withFrameNanos { }; timeline.finish("inprocess") }
                        InProcessComposePreview(
                            backend = backend, path = path, lowered = s.lowered, night = night, density = density,
                            sandbox = sandbox, partialKey = partialKey,
                            onRenderError = { renderError = it },
                            onPartialError = { partialError = it },
                            onSandboxFindings = { if (it != sandboxFindings) sandboxFindings = it },
                        )
                    }
                    is PreviewState.NotInterpretable -> Text(
                        "Preview not interpretable", color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp, modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }

    // A Learn-lesson snippet: lower it through the backend's Compose scratch (no open project) and render
    // against the bundled Compose-for-Android (loader = null — standard material3/foundation composables serve
    // from the app runtime). Shares the interpret/render + error-reporting shape with [Preview]; there's no
    // @Preview variant config, so [dark] alone drives the forced night scheme.
    @Composable
    override fun LessonPreview(code: String, dark: Boolean, onProblems: (List<PreviewIssue>) -> Unit, onBusy: (Boolean) -> Unit, modifier: Modifier) {
        val report by rememberUpdatedState(onProblems)
        val reportBusy by rememberUpdatedState(onBusy)
        // tolerateGaps=false so a snippet that fails to dispatch surfaces the reason instead of a blank preview.
        // The sandbox matches: strict mode (throw, not stub), everything restricted — an authored lesson
        // snippet has no business touching files/network/system, and a violation should fail loudly.
        val renderer = remember {
            ComposePreviewRenderer(
                null, tolerateGaps = false,
                hooks = PreviewSandboxPolicy(SandboxCategory.entries.toSet(), stubOnDeny = false),
            )
        }
        val timing = remember(code) { LessonPreviewTiming() }
        val state by produceState<PreviewState>(PreviewState.Loading, code) {
            // Same first-run resilience as [Preview]: the hidden Compose scratch's androidx.compose.* download +
            // attach may still be in flight, so `Text`/`Column`/`remember` don't resolve yet. Stay in Loading
            // and re-lower until the scratch is ready (lessonComposePreviewReady flips true), bounded so a real
            // gap still surfaces its reason.
            var attempts = 0
            while (true) {
                val lowered = previewAttempt { backend.lowerLessonComposePreview(code) }
                if (lowered != null) {
                    timing.lowered(attempts + 1)
                    ensurePreviewPassCurrent(); value = PreviewState.Ready(lowered); break
                }
                val ready = previewAttempt { backend.lessonComposePreviewReady() } ?: true
                if (ready || attempts++ >= PREVIEW_READY_MAX_ATTEMPTS) {
                    val why = (previewAttempt { backend.lessonComposePreviewDiagnostics(code) } ?: emptyList())
                        .ifEmpty { listOf("no reason reported (analysis returned nothing)") }
                    timing.gaveUp(attempts)
                    ensurePreviewPassCurrent()
                    value = PreviewState.NotInterpretable(why)
                    break
                }
                value = PreviewState.Loading
                delay(PREVIEW_READY_POLL_MS)
            }
        }
        var renderError by remember(code) { mutableStateOf<Throwable?>(null) }
        var partialError by remember(code) { mutableStateOf<Throwable?>(null) }
        val partialKey = remember(code) { arrayOfNulls<String>(1) }

        LaunchedEffect(state) { reportBusy(state is PreviewState.Loading) }
        LaunchedEffect(state, renderError, partialError) {
            val err = renderError
            val partial = partialError
            report(
                when {
                    err != null -> listOf(PreviewIssue(PreviewIssueLevel.ERROR, "Preview failed to render", err.message ?: err::class.simpleName ?: "Unknown error"))
                    partial != null -> listOf(PreviewIssue(PreviewIssueLevel.WARNING, "Preview partially rendered", partial.message ?: partial::class.simpleName ?: "Unknown error"))
                    state is PreviewState.NotInterpretable -> (state as PreviewState.NotInterpretable).reasons.map { PreviewIssue(PreviewIssueLevel.WARNING, "Preview not interpretable", it) }
                    else -> emptyList()
                },
            )
        }

        // Force the requested night scheme so a theme reading isSystemInDarkTheme() renders the same either way.
        val base = LocalConfiguration.current
        val cfg = remember(base, dark) {
            Configuration(base).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            }
        }
        CompositionLocalProvider(LocalConfiguration provides cfg) {
            Box(modifier, contentAlignment = Alignment.Center) {
                when (val s = state) {
                    is PreviewState.Loading -> CircularProgressIndicator(Modifier.size(28.dp))
                    is PreviewState.Ready -> {
                        val onErr: @Composable (Throwable) -> Unit = { error ->
                            LaunchedEffect(error.message, error::class) { renderError = error }
                            PreviewRenderError(error)
                        }
                        val onPartial: (Throwable?) -> Unit = { e ->
                            val key = e?.let { "${it::class.java.name}: ${it.message}" }
                            if (key != partialKey[0]) {
                                partialKey[0] = key
                                if (e != null) log.warn("Compose lesson preview partial render", e)
                                partialError = e
                            }
                        }
                        PreviewVariants(renderer, s.lowered, onErr, onPartial)
                        // Runs after the frame that composed the card, so the gap since lowering is its render.
                        LaunchedEffect(s) { withFrameNanos { }; timing.onScreen() }
                    }
                    is PreviewState.NotInterpretable -> Text(
                        "Preview not interpretable", color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp, modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }

    private sealed interface PreviewState {
        object Loading : PreviewState
        data class Ready(val lowered: LoweredComposePreview) : PreviewState
        data class NotInterpretable(val reasons: List<String>) : PreviewState
    }
}

private val lessonPerf = Log.logger("learn.perf")

/**
 * The one `learn.perf` line a lesson preview logs: how long from the preview starting to its card on screen,
 * split into lowering (with how many polls it took while the libraries attached) and the first render. The
 * process uptime says whether it ran right after the app started, when other startup work competes with it.
 */
private class LessonPreviewTiming {
    private val startedMs = SystemClock.elapsedRealtime()
    private var loweredMs = 0L
    private var attempts = 0
    private var logged = false

    fun lowered(attempts: Int) {
        loweredMs = SystemClock.elapsedRealtime()
        this.attempts = attempts
    }

    fun onScreen() {
        if (logged || loweredMs == 0L) return
        logged = true
        val now = SystemClock.elapsedRealtime()
        lessonPerf.info(
            "lesson card on screen ${seconds(now - startedMs)} after its preview started — lowering " +
                "${seconds(loweredMs - startedMs)} ($attempts ${if (attempts == 1) "attempt" else "attempts"}), " +
                "first render ${seconds(now - loweredMs)}; process up ${processUptime()}",
        )
    }

    fun gaveUp(attempts: Int) {
        if (logged) return
        logged = true
        lessonPerf.info(
            "lesson preview not interpretable after ${seconds(SystemClock.elapsedRealtime() - startedMs)} " +
                "($attempts polls); process up ${processUptime()}",
        )
    }

    private fun seconds(ms: Long) = String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0)

    private fun processUptime() = seconds(SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis())
}

/**
 * The in-process Compose preview renderer — the FALLBACK path, used when the isolation toggle is off or a
 * `:preview` render failed. It builds the bytecode-VM library executor (over the module's jars) and the project
 * resource resolver ON DEMAND (so the isolated path never pays to open every jar or parse all res XML), then
 * interprets [lowered] via [ComposePreviewRenderer] into the IDE's own composition. Render outcomes are reported
 * up through [onRenderError] / [onPartialError] / [onSandboxFindings] so the host's shared problem chip reflects
 * them. Because this composable only enters composition on the fallback branch, none of its produceState work
 * runs while an isolated preview is on screen.
 */
@Composable
private fun InProcessComposePreview(
    backend: IdeServicesBackend,
    path: String,
    lowered: LoweredComposePreview,
    night: Boolean,
    density: Float,
    sandbox: PreviewSandboxPolicy,
    partialKey: Array<String?>,
    onRenderError: (Throwable) -> Unit,
    onPartialError: (Throwable?) -> Unit,
    onSandboxFindings: (List<SandboxFinding>) -> Unit,
) {
    // The project's library closure executes in the bytecode VM: dependency classes are read straight from the
    // resolved jars and interpreted (bridged to the IDE's bundled runtime), so downloaded code never reaches a
    // ClassLoader. Null while the jar list resolves / on failure → the renderer falls back to bundled Compose.
    val libraryExecutor by produceState<VmLibraryExecutor?>(null, path) {
        // `runCatching` would also swallow the coroutine's own cancellation (the composable leaving composition
        // mid-build) and hand the state a null executor, rethrow it so the producer just stops.
        value = runCatching {
            backend.composePreviewLibs(path)?.let { libs ->
                // Disk-backed peer-dex cache (workspace-wide): a rebuilt executor reuses previously-dexed peers
                // instead of re-running D8 (~0.4s → ~40ms per open; see DexPeerFactory).
                val peerDexCache = runCatching { libs.cacheDir.resolveSibling("vm-peer-dex") }.getOrNull()
                withContext(Dispatchers.IO) {
                    // Guard the peer proxies: an interpreted object realized as a real interface can have its
                    // methods invoked by platform code OUTSIDE the render's error boundary; the sink degrades a
                    // failure there to a skipped call instead of crashing the app.
                    VmLibraryExecutor(
                        libs.jars,
                        peerFactory = DexPeerFactory(peerDexCache, proxyExceptionSink = { t ->
                            inProcessLog.warn("interpreted preview peer call failed (skipped): ${t.message ?: t.javaClass.simpleName}")
                        }),
                    )
                }
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }
    // Close the executor's jar handles when it is replaced or leaves composition (produceState never disposes a
    // superseded value; the local capture closes THIS executor, not whatever the state holds later).
    DisposableEffect(libraryExecutor) {
        val exec = libraryExecutor
        onDispose { exec?.close() }
    }
    // Project resources with the previewed density + night baked in, so stringResource/colorResource/R.* resolve
    // against the project. `.first` = resolver (null for a non-Android module); `.second` = load settled — the
    // render waits for it, else the first pass fails "no resolver" and that error latches.
    val resLoad by produceState(null as PreviewResourceResolver? to false, path, night, density) {
        val resolver = runCatching {
            val res = backend.composePreviewResources(path)
            if (res == null) inProcessLog.warn("no preview resources for $path — R.string/colorResource/… won't resolve")
            res?.let { withContext(Dispatchers.IO) { AndroidPreviewResources(it.repo, it.namespace, density, night) } }
        }.onFailure {
            // Leaving composition mid-load cancels this producer; that is not a resource failure to report.
            if (it is CancellationException) throw it
            inProcessLog.warn("building preview resources for $path failed: ${it.javaClass.name}: ${it.message}", it)
        }.getOrNull()
        value = resolver to true
    }
    val resources = resLoad.first
    val resourcesReady = resLoad.second
    val renderer = remember(libraryExecutor, resources, sandbox) {
        ComposePreviewRenderer(resources = resources, hooks = sandbox, libraryExecutor = libraryExecutor)
    }
    // Wait for the resource load to settle before the first render, so stringResource/R.* have their resolver.
    if (!resourcesReady) {
        CircularProgressIndicator(Modifier.size(28.dp))
        return
    }
    // Key the error capture on the error's identity, not the instance: the interpreter throws a fresh Throwable
    // each pass, so keying on it would relaunch + rewrite state every recomposition → a render loop.
    val onErr: @Composable (Throwable) -> Unit = { error ->
        LaunchedEffect(error.message, error::class) { onRenderError(error) }
        PreviewRenderError(error)
    }
    val onPartial: (Throwable?) -> Unit = { e ->
        val key = e?.let { "${it::class.java.name}: ${it.message}" }
        if (key != partialKey[0]) {
            partialKey[0] = key
            if (e != null) inProcessLog.warn("Compose preview partial render", e)
            onPartialError(e)
        }
        // Drain the sandbox's blocked-call findings after each pass; the hoisted write no-ops when unchanged.
        onSandboxFindings(sandbox.findings())
    }
    PreviewVariants(renderer, lowered, onErr, onPartial)
}

/**
 * Draw a preview rendered OUT-OF-PROCESS: open a [ComposePreviewRemoteClient] session for [lowered], stream its
 * frames, and draw the latest as a bitmap scaled to the pane width. A live edit ([lowered] change) is pushed to
 * the running session ([ComposePreviewRemoteClient.Session.update], so remembered state survives). Any failure —
 * the session won't open, the render errors, or no frame arrives within [REMOTE_FIRST_FRAME_TIMEOUT_MS] — calls
 * [onUnavailable] so the host falls back to the in-process renderer with no visible break. The `:preview` bind
 * can block, so the session is opened on a background thread; Binder-callback state writes are posted to main.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun RemoteComposePreview(
    client: ComposePreviewRemoteClient,
    /** Null while the preview is still lowering: the session opens anyway and gets the program when it arrives. */
    lowered: LoweredComposePreview?,
    jars: Array<String>,
    resRoots: Array<String>,
    namespace: String,
    widthPx: Int,
    heightPx: Int,
    density: Float,
    night: Boolean,
    wrapContent: Boolean,
    /** Where this preview's last frame is kept ([PreviewFrameCache]): shown until the first live frame, then updated. */
    frameKey: String? = null,
    /** Called with why: `open_failed`, `error`, `gone` (`:preview` died or dropped the session), `stuck` (its main
     *  thread hung on one task) or `timeout` (no frame within [REMOTE_FIRST_FRAME_CAP_MS]). */
    onUnavailable: (cause: String) -> Unit,
    timeline: PreviewOpenTimeline? = null,
    onPartialError: (String?) -> Unit,
    sandbox: List<String>,
    onSandboxFindings: (List<SandboxFinding>) -> Unit,
    modifier: Modifier,
) {
    val main = remember { Handler(Looper.getMainLooper()) }
    val partial by rememberUpdatedState(onPartialError)
    val findings by rememberUpdatedState(onSandboxFindings)
    // A new session is needed only when the classpath or resource roots change (they drive `:preview`'s executor +
    // resource rebuild). Size / night are pushed to the LIVE session via resize() instead, so they must NOT re-key
    // the session/frame state — that would tear the session down and flash a spinner. Keeping the last frame
    // across a night/size change draws it (scaled) until the re-rendered one streams in.
    val cpKey = jars.joinToString("\n")
    val resKey = resRoots.joinToString("\n")
    // The latest STREAMED frame (the first frames, and every frame when direct rendering is unavailable). It is
    // read only at DRAW time (the frame Box's drawBehind), so a new frame redraws the pane without recomposing it;
    // [frameSize] is the composition's view of it and changes only when the frame's dimensions do.
    val frameState = remember(client, cpKey, resKey, namespace) { mutableStateOf<Bitmap?>(null) }
    var frameSize by remember(client, cpKey, resKey, namespace) { mutableStateOf<IntSize?>(null) }
    // Direct rendering: once a content frame has streamed in, `:preview` renders straight into this pane's
    // TextureView (setOutput), so an animating preview costs the IDE no Bitmap, GC or recomposition per frame —
    // just compositing the texture. The streamed bitmap shows until the texture has its first buffer.
    val textureReady = remember(client, cpKey, resKey, namespace) { mutableStateOf(false) }
    val outputBox = remember(client, cpKey, resKey, namespace) { arrayOfNulls<android.view.Surface>(1) }
    val textureBox = remember(client, cpKey, resKey, namespace) { arrayOfNulls<TextureView>(1) }
    var outputEpoch by remember(client, cpKey, resKey, namespace) { mutableIntStateOf(0) }
    // Bumped on every frame from either source: the last-frame cache saves once it stops moving.
    val frameTick = remember(client, cpKey, resKey, namespace) { java.util.concurrent.atomic.AtomicLong(0) }
    // The measured content size (surface px) of a wrap-to-content preview — the `:preview` reports it so we crop
    // the fixed-surface frame to just the content and let the card size to it. Null for a fixed-size preview.
    var contentSize by remember(client, cpKey, resKey, namespace) { mutableStateOf<IntSize?>(null) }
    // Hold the Session in a plain box, NOT a mutableStateOf<Session> — a Compose-tracked field of our own type
    // makes the compiler emit a `Session.$stable` read, which crashes (NoSuchFieldError) if that class wasn't
    // instrumented. An Int epoch (bumped when the session opens/closes) drives the effects instead.
    val sessionBox = remember(client, cpKey, resKey, namespace) { arrayOfNulls<ComposePreviewRemoteClient.Session>(1) }
    var sessionEpoch by remember(client, cpKey, resKey, namespace) { mutableIntStateOf(0) }
    val fallback by rememberUpdatedState(onUnavailable)
    val openLowered by rememberUpdatedState(lowered)
    val pendingFrame = remember(client, cpKey, resKey, namespace) { java.util.concurrent.atomic.AtomicReference<Bitmap?>(null) }
    val watch = remember(client, cpKey, resKey, namespace) { EndlessAnimationWatch() }
    val animation = LocalPreviewAnimation.current
    val paused by animation.paused
    val onEndless by rememberUpdatedState(animation.onEndlessAnimation)

    // Open the session off the main thread (the :preview bind can block) and stream frames in; re-open ONLY on a
    // classpath / resource change — NOT on a program edit (→ update()) or a size/night change (→ resize()).
    DisposableEffect(client, cpKey, resKey, namespace) {
        var disposed = false
        // A session that failed is closed; a healthy one is parked for the next preview with the same key, so a
        // switch to another variant or file (or back) reuses its off-screen display and composition.
        var broken = false
        val poolKey = listOf(cpKey, resKey, namespace, wrapContent.toString(), sandbox.joinToString(",")).joinToString("\u0000")
        fun release(s: ComposePreviewRemoteClient.Session) = if (broken) s.close() else client.park(s, poolKey)
        val sink = object : ComposePreviewRemoteClient.FrameSink {
            override fun onFrame(bitmap: Bitmap, seq: Long) {
                timeline?.finish("remote")
                watch.onFrame(SystemClock.uptimeMillis())
                frameTick.incrementAndGet()
                // Coalesce: at most one frame post queued on main; a frame arriving before it runs replaces the
                // pending one instead of queueing a second redraw of the pane.
                if (pendingFrame.getAndSet(bitmap) == null) main.post {
                    val b = pendingFrame.getAndSet(null) ?: return@post
                    frameState.value = b
                    val size = IntSize(b.width, b.height)
                    // A new size (a resize recreated `:preview`'s display): the texture's buffers are the old size
                    // until `:preview` re-attaches, so show the streamed frame meanwhile.
                    if (frameSize != size) { frameSize = size; textureReady.value = false }
                }
            }
            override fun onError(message: String) {
                // The fallback is deliberate — a fatal remote failure may be remote-only, and in-process may well
                // render it fine, so this is a recovery path rather than something to report. But the message
                // used to vanish entirely, which made an isolated-render failure impossible to diagnose; if the
                // in-process attempt fails too, IT reports the problem through the usual chip.
                remoteLog.warn("isolated preview render failed, falling back in-process: $message")
                broken = true
                main.post { fallback("error") }
            }
            override fun onContentSize(widthPx: Int, heightPx: Int) { main.post { contentSize = IntSize(widthPx, heightPx) } }
            override fun onPartialError(message: String?) { main.post { partial(message) } }
            override fun onSandboxFindings(findings2: List<SandboxFinding>) { main.post { findings(findings2) } }
        }
        timeline?.mark("openStart")
        Thread {
            val reused = client.takeParked(poolKey, sink)
            if (reused != null) timeline?.mark("reused")
            val s = reused ?: client.openSession(
                openLowered, widthPx, heightPx, density, night, sink, jars, resRoots, namespace,
                wrapContent = wrapContent, sandbox = sandbox.toTypedArray(),
            )
            timeline?.mark("openDone")
            main.post {
                if (disposed) { s?.let(::release) }
                else { sessionBox[0] = s; sessionEpoch++; if (s == null) fallback("open_failed") }
            }
        }.apply { isDaemon = true; name = "compose-preview-open"; start() }
        onDispose { disposed = true; sessionBox[0]?.let(::release); sessionBox[0] = null }
    }
    // Live edit: push the re-lowered program to the running session (off main — update makes a Binder call).
    LaunchedEffect(sessionEpoch, lowered) {
        val s = sessionBox[0] ?: return@LaunchedEffect
        val program = lowered ?: return@LaunchedEffect
        watch.onActivity(SystemClock.uptimeMillis())
        withContext(Dispatchers.IO) { s.update(program) }
    }
    // Pause / resume the session's animations with the pane, and pause the pane when the preview animates nonstop
    // (no edit or input) for a while: an endless animation otherwise keeps both processes rendering and the IDE
    // redrawing for as long as the preview is on screen, which froze low-end phones (material3's
    // CircularWavyProgressIndicator moves its wave forever, even at a fixed progress).
    LaunchedEffect(sessionEpoch, paused) {
        val s = sessionBox[0] ?: return@LaunchedEffect
        withContext(Dispatchers.IO) { s.setPaused(paused) }
        if (paused) return@LaunchedEffect
        watch.onActivity(SystemClock.uptimeMillis())
        while (true) {
            delay(ENDLESS_ANIMATION_CHECK_MS)
            if (watch.isEndless(SystemClock.uptimeMillis())) {
                remoteLog.info("preview animated nonstop for ${EndlessAnimationWatch.PAUSE_AFTER_MS}ms with no edits or input: pausing it")
                onEndless()
                break
            }
        }
    }
    // Size / night change: re-target the LIVE session instead of re-opening (a night toggle re-renders on the same
    // off-screen surface; a size change recreates it in `:preview`). oneway, so hop off main. Also fires right
    // after each open with the opened values — a harmless no-op in `:preview` when nothing actually changed.
    LaunchedEffect(sessionEpoch, widthPx, heightPx, density, night) {
        val s = sessionBox[0] ?: return@LaunchedEffect
        watch.onActivity(SystemClock.uptimeMillis()) // a rotate / night toggle: the user is looking at it
        withContext(Dispatchers.IO) { s.resize(widthPx, heightPx, density, night) }
    }
    // First-frame watchdog. Counted from when the session has a program: one opened ahead of its lowering has
    // nothing to draw until then. Past [REMOTE_FIRST_FRAME_TIMEOUT_MS] without a frame it asks `:preview` whether it
    // is still there rather than giving up: it used to fall back at 6 s, and on a slow device (or with a heavy first
    // composition) the in-process fallback then redid the whole render inside the IDE, so the wait grew by another
    // render on the IDE's own main thread. It falls back when `:preview` is gone, or at [REMOTE_FIRST_FRAME_CAP_MS].
    LaunchedEffect(sessionEpoch, lowered != null) {
        val s = sessionBox[0] ?: return@LaunchedEffect
        if (lowered == null) return@LaunchedEffect
        delay(REMOTE_FIRST_FRAME_TIMEOUT_MS)
        var waited = REMOTE_FIRST_FRAME_TIMEOUT_MS
        while (frameSize == null) {
            val busy = withContext(Dispatchers.IO) { s.busyForMs() }
            // Only a `:preview` that is gone is given up on early. One that answers keeps its session: a heavy first
            // composition is one long main-thread task, so "busy" alone can't tell slow from hung, and in-process
            // would run that same composition on the IDE's main thread. At the cap, the cause says which it was.
            val cause = when {
                busy == null || busy < 0 -> "gone"
                waited < REMOTE_FIRST_FRAME_CAP_MS -> null
                busy >= REMOTE_STUCK_MS -> "stuck"
                else -> "timeout"
            }
            // The first frame may have landed during that Binder call.
            if (frameSize != null) break
            if (cause != null) {
                remoteLog.warn("no first frame from :preview after ${waited}ms ($cause, main thread busy ${busy ?: "?"}ms): falling back in-process")
                fallback(cause)
                return@LaunchedEffect
            }
            delay(REMOTE_WATCH_POLL_MS)
            waited += REMOTE_WATCH_POLL_MS
        }
    }
    // Hand the pane's TextureView surface to the session once a content frame has streamed in (`:preview` applies it
    // after its next content frame too). Re-sent when the surface or the session changes; detached when the surface
    // is destroyed (onSurfaceTextureDestroyed) and when the session is parked (clearProgram).
    // Keyed on the frame SIZE: after a resize `:preview` waits for this re-send, which runs after the AndroidView's
    // update block has resized the texture's buffers.
    LaunchedEffect(sessionEpoch, outputEpoch, frameSize) {
        val s = sessionBox[0] ?: return@LaunchedEffect
        val out = outputBox[0] ?: return@LaunchedEffect
        val dims = frameSize ?: return@LaunchedEffect
        textureBox[0]?.surfaceTexture?.setDefaultBufferSize(dims.width, dims.height)
        withContext(Dispatchers.IO) { s.setOutput(out) }
    }

    // A wrap-to-content preview renders into the fixed device-sized surface with the composable measured at its
    // intrinsic size, top-left. Show only the reported content rect so the card shows just the content (at its own
    // aspect) instead of the full device surface with empty space below/right. Cropped at DRAW time (a source rect
    // for the streamed bitmap, a transform for the texture): copying each frame into a new cropped Bitmap cost a
    // GPU copy + an allocation on the UI thread per frame.
    val dims = frameSize
    val cs = contentSize
    val crop = if (dims != null && wrapContent && cs != null && cs.width > 0 && cs.height > 0 &&
        (cs.width < dims.width || cs.height < dims.height)
    ) IntSize(cs.width.coerceAtMost(dims.width), cs.height.coerceAtMost(dims.height)) else null
    val shown = crop ?: dims
    val latestShown by rememberUpdatedState(shown)
    val latestCrop by rememberUpdatedState(crop)
    Box(modifier, contentAlignment = Alignment.Center) {
        if (dims != null && shown != null) {
            // The frame is drawn scaled to the pane width. Forward each pointer event to the remote session, mapped
            // to the off-screen canvas px. We use a NATIVE pointerInput (not pointerInteropFilter): PointerInputScope
            // guarantees `change.position` lies within (0,0)..`size`, so the fraction position/size is exact
            // regardless of the preview surface's graphicsLayer fit/zoom SCALE and the previewed density —
            // pointerInteropFilter reported coordinates in a scale-mismatched space, so taps landed increasingly
            // above the touch toward the bottom of the preview.
            val bw = shown.width
            val bh = shown.height
            val focusRequester = remember { FocusRequester() }
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(bw.toFloat() / bh.toFloat())
                    // The streamed frame, read here (draw phase) so a new one only redraws. Hidden once the texture
                    // shows: a frame can be partly transparent, and a stale bitmap must not show through it.
                    .drawBehind {
                        if (textureReady.value) return@drawBehind
                        val b = frameState.value ?: return@drawBehind
                        val src = latestShown ?: return@drawBehind
                        drawImage(
                            b.asImageBitmap(),
                            srcOffset = IntOffset.Zero,
                            srcSize = IntSize(src.width.coerceAtMost(b.width), src.height.coerceAtMost(b.height)),
                            dstSize = IntSize(this.size.width.toInt(), this.size.height.toInt()),
                        )
                    },
            ) {
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            isOpaque = false
                            textureBox[0] = this
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                    frameSizeOf(frameState.value)?.let { st.setDefaultBufferSize(it.width, it.height) }
                                    outputBox[0] = android.view.Surface(st)
                                    outputEpoch++
                                }
                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    // Detach first (oneway, ordered before anything sent later on this binder), so
                                    // `:preview` stops rendering into a surface that is about to be released.
                                    val out = outputBox[0]
                                    outputBox[0] = null
                                    sessionBox[0]?.setOutput(null)
                                    out?.release()
                                    textureReady.value = false
                                    outputEpoch++
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                    timeline?.finish("remote")
                                    watch.onFrame(SystemClock.uptimeMillis())
                                    frameTick.incrementAndGet()
                                    if (!textureReady.value) textureReady.value = true
                                }
                            }
                        }
                    },
                    modifier = Modifier.matchParentSize(),
                    update = { tv ->
                        // `:preview` renders the whole surface into the buffer; size the buffers to it and show only
                        // the cropped top-left rect by scaling the texture up within the view.
                        tv.surfaceTexture?.setDefaultBufferSize(dims.width, dims.height)
                        tv.setTransform(Matrix().apply {
                            setScale(dims.width.toFloat() / shown.width, dims.height.toFloat() / shown.height)
                        })
                    },
                    onRelease = { tv -> if (textureBox[0] === tv) textureBox[0] = null },
                )
                // Input goes to an overlay on top of the texture, so the View never sees (or eats) it.
                Box(
                    Modifier
                        .matchParentSize()
                        .focusRequester(focusRequester)
                        .focusable()
                        // Forward key events (hardware keyboard, nav/shortcut keys, onKeyEvent handlers) to the
                        // focused preview. Don't swallow BACK, so the user can still navigate out. Soft-keyboard TEXT
                        // entry (commitText) is a separate IME bridge — see docs.
                        .onPreviewKeyEvent { ev ->
                            val s = sessionBox[0]
                            val ke = ev.nativeKeyEvent
                            if (s != null && ke.keyCode != AndroidKeyEvent.KEYCODE_BACK) {
                                watch.onActivity(SystemClock.uptimeMillis())
                                s.dispatchKey(ke.action, ke.keyCode, ke.metaState, ke.eventTime)
                                true
                            } else false
                        }
                        // Re-launched on a surface resize (the canvas px change); the session is read live from the box.
                        .pointerInput(bw, bh) {
                            awaitPointerEventScope {
                                while (true) {
                                    val change = awaitPointerEvent().changes.firstOrNull() ?: continue
                                    val s = sessionBox[0]
                                    if (s != null && size.width > 0 && size.height > 0) {
                                        val action = when {
                                            change.changedToDownIgnoreConsumed() -> AndroidMotionEvent.ACTION_DOWN
                                            change.changedToUpIgnoreConsumed() -> AndroidMotionEvent.ACTION_UP
                                            else -> AndroidMotionEvent.ACTION_MOVE
                                        }
                                        // Tap focuses the preview so keyboard/nav keys route to it (tap elsewhere to leave).
                                        if (action == AndroidMotionEvent.ACTION_DOWN) runCatching { focusRequester.requestFocus() }
                                        // position ∈ (0,0)..size (guaranteed by PointerInputScope) → exact fraction → canvas px.
                                        val cx = (change.position.x / size.width).coerceIn(0f, 1f) * bw
                                        val cy = (change.position.y / size.height).coerceIn(0f, 1f) * bh
                                        watch.onActivity(SystemClock.uptimeMillis())
                                        s.dispatchInput(action, cx, cy, change.id.value.toInt(), change.uptimeMillis)
                                    }
                                }
                            }
                        },
                )
            }
        } else {
            LastFrameOrSpinner(frameKey, Modifier.fillMaxWidth()) { timeline?.mark("lastFrame") }
        }
    }
    // Keep the frame on screen for the next open, once it has settled (not every frame of an animation): saved when
    // no frame arrived for a full check interval. Read from the texture once it is showing (a one-off copy), else the
    // streamed bitmap.
    val context = LocalContext.current
    LaunchedEffect(frameKey, sessionEpoch) {
        val key = frameKey ?: return@LaunchedEffect
        var seen = -1L
        var saved = -1L
        while (true) {
            delay(FRAME_SAVE_SETTLE_MS)
            val tick = frameTick.get()
            if (tick == 0L || tick != seen) { seen = tick; continue }
            if (tick == saved) continue
            saved = tick
            val tv = textureBox[0]
            val shownNow = latestShown ?: continue
            if (textureReady.value && tv != null && tv.isAvailable) {
                val copy = runCatching { tv.getBitmap(shownNow.width, shownNow.height) }.getOrNull() ?: continue
                PreviewFrameCache.save(context, key, copy, null, null)
            } else {
                val b = frameState.value ?: continue
                PreviewFrameCache.save(context, key, b, latestCrop?.width, latestCrop?.height)
            }
        }
    }
}

private fun frameSizeOf(b: Bitmap?): IntSize? = b?.let { IntSize(it.width, it.height) }

/**
 * Render the lowered preview, expanding a `@PreviewParameter` into one stacked render per sample value (each in
 * its own `key` so their composition slots don't collide). A plain preview renders once with no args; a
 * provider that yields nothing falls back to a single arg-less render so the preview still shows.
 */
@Composable
private fun PreviewVariants(
    renderer: ComposePreviewRenderer,
    lowered: LoweredComposePreview,
    onError: @Composable (Throwable) -> Unit,
    onPartialError: (Throwable?) -> Unit,
) {
    val binding = lowered.parameter?.let { PreviewParameterBinding(it.providerClass, it.providerFqn, it.limit) }
    if (binding == null) {
        renderer.Render(lowered.entry, lowered.program, lowered.classes, emptyList(), onError, onPartialError)
        return
    }
    val values = remember(lowered.entry, lowered.program, binding) {
        renderer.parameterValues(lowered.program, lowered.classes, binding)
    }
    if (values.isEmpty()) {
        renderer.Render(lowered.entry, lowered.program, lowered.classes, emptyList(), onError, onPartialError)
        return
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        values.forEachIndexed { i, value ->
            key(i) {
                if (values.size > 1) Text(
                    "[$i] ${value?.toString()?.take(48) ?: "null"}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
                renderer.Render(lowered.entry, lowered.program, lowered.classes, listOf(value), onError, onPartialError)
            }
        }
    }
}

/**
 * Why a `@Preview` renders inside the IDE, as a code for analytics, or null when it renders in `:preview`: the
 * isolation setting is off, or ART has not compiled the APK yet. Until then starting `:preview` verifies all of its dex on that process's main thread, an ANR on slow phones (Play:
 * "Executing service ... PreviewRenderService"), so it renders in-process. Read off the main thread.
 */
private suspend fun inProcessReason(backend: dev.ide.core.IdeServicesBackend, context: Context): String? = when {
    !runCatching { backend.composePreviewIsolated() }.getOrDefault(false) -> "isolation_off"
    !withContext(Dispatchers.IO) { dev.ide.android.daemon.ArtCompiledCode.compiled(context) } -> "not_compiled"
    else -> null
}
