package dev.ide.android.preview

import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.res.Configuration
import android.hardware.HardwareBuffer
import android.view.Surface
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import dev.ide.android.AndroidPreviewResources
import dev.ide.android.DexPeerFactory
import dev.ide.android.support.AndroidSupport
import dev.ide.android.support.resources.ResourceModel
import dev.ide.android.support.tasks.InProcessDexGate
import dev.ide.core.LoweredComposePreview
import dev.ide.interp.PreviewSandboxPolicy
import dev.ide.core.preview.ComposePreviewWireCodec
import dev.ide.interp.PreviewResourceResolver
import dev.ide.interp.compose.ComposePreviewRenderer
import dev.ide.interp.compose.VmLibraryExecutor
import dev.ide.platform.log.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The `:preview` OS process for Compose `@Preview` rendering (`docs/compose-preview-isolation.md`, Phase 2) —
 * the Compose counterpart to [PreviewRenderService] (XML/real-view). It hosts persistent [Session]s: each decodes
 * the lowered preview the IDE serialized with [ComposePreviewWireCodec], interprets it via [ComposePreviewRenderer],
 * and renders it off the IDE's own composition into an [OffscreenComposeSurface] (VirtualDisplay + Presentation +
 * ComposeView) — the material3-flip render (bridged composer against this APK's bundled Compose). Frames STREAM
 * back over [IComposePreviewCallback] (pixels on the shared FS); [IComposePreviewSession.update] pushes a
 * re-lowered program for live edit (remembered state in the slot table survives). Running it here means a runaway
 * recomposition or crash pegs/kills only `:preview`; the IDE's [ComposePreviewRemoteClient] links a
 * `DeathRecipient` and falls back to the in-process host.
 */
class ComposePreviewSessionService : Service() {

    private val log = Log.logger("ide.preview.compose")
    private val sessions = ConcurrentHashMap<Int, Session>()
    private val nextId = AtomicInteger(1)

    // The main-thread heartbeat behind [IComposePreviewSession.busyFor]: a tick posted to the main thread every
    // [HEARTBEAT_MS] while a session is open. The age of the last tick is how long the main thread has been on
    // one task, which tells a slow first frame (ticks keep landing between compose passes) from a hung one.
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var lastMainTick = SystemClock.uptimeMillis()
    private val heartbeatRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val heartbeat = object : Runnable {
        override fun run() {
            lastMainTick = SystemClock.uptimeMillis()
            if (sessions.isNotEmpty()) { mainHandler.postDelayed(this, HEARTBEAT_MS); return }
            heartbeatRunning.set(false)
            // A session opened between the check and the clear found the flag still set and didn't start a tick:
            // look again now that it's clear, so that session isn't left with a frozen heartbeat.
            if (sessions.isNotEmpty() && heartbeatRunning.compareAndSet(false, true)) mainHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    private fun startHeartbeat() {
        if (heartbeatRunning.compareAndSet(false, true)) {
            lastMainTick = SystemClock.uptimeMillis()
            mainHandler.postDelayed(heartbeat, HEARTBEAT_MS)
        }
    }

    // Process-level caches shared across every session so reopening a preview in the same module reuses the
    // executor (which opens every dependency jar + stands up the peer-dex factory) and the parsed resources
    // (which re-parse all res XML) instead of rebuilding them on each open — the two heaviest per-open costs.
    // Bounded access-order LRUs (an evicted executor is closed to release its jar handles). Keys are
    // content-stable fingerprints (path:size:mtime), so a classpath or resource edit misses and rebuilds.
    private val cacheLock = Any()
    private val executorCache = object : LinkedHashMap<String, VmLibraryExecutor>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VmLibraryExecutor>): Boolean {
            if (size <= EXECUTOR_CACHE_MAX) return false
            runCatching { eldest.value.close() }
            return true
        }
    }
    private val resourceCache = object : LinkedHashMap<String, ResourceEntry>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResourceEntry>) = size > RESOURCE_CACHE_MAX
    }

    /** A cached resource resolver (nullable, so a module with no resources caches its miss and isn't re-parsed). */
    private class ResourceEntry(val resolver: PreviewResourceResolver?)

    private val binder = object : IComposePreviewSession.Stub() {
        override fun pid(): Int = Process.myPid()

        override fun open(
            blobFile: String?,
            classpath: Array<out String>?,
            resRoots: Array<out String>?,
            packageName: String?,
            minApi: Int,
            widthPx: Int,
            heightPx: Int,
            density: Float,
            night: Boolean,
            wrapContent: Boolean,
            frameDir: String?,
            sandbox: Array<out String>?,
            cb: IComposePreviewCallback?,
        ): Int = runCatching {
            val t0 = SystemClock.elapsedRealtime()
            val memo = ComposePreviewWireCodec.DecodeMemo()
            val bytes = File(blobFile!!).readBytes()
            // An empty blob opens the session with nothing to render yet: the IDE starts it while it is still
            // lowering, so the executor, resources and surface are ready by the time the program arrives (update).
            val lowered = if (bytes.isEmpty()) null else ComposePreviewWireCodec.decode(bytes, memo)
            val tDecoded = SystemClock.elapsedRealtime()
            val executorWasCached = classpath.isNullOrEmpty() || synchronized(cacheLock) { executorCache.containsKey(fingerprint(classpath.filter { it.isNotBlank() }.map { Paths.get(it) })) }
            val executor = cachedExecutor(classpath)
            val tExecutor = SystemClock.elapsedRealtime()
            val id = nextId.getAndIncrement()
            val session = Session(
                id, widthPx, heightPx, density, night, File(frameDir!!).apply { mkdirs() }, cb!!,
                executor,
                resDirs = resRoots?.filter { it.isNotBlank() }.orEmpty(),
                namespace = packageName?.takeIf { it.isNotBlank() },
                wrapContent = wrapContent,
                sandbox = sandbox?.toList().orEmpty(),
                decodeMemo = memo,
            )
            session.openedAt = t0
            session.start(lowered)
            val tStarted = SystemClock.elapsedRealtime()
            sessions[id] = session
            startHeartbeat()
            android.util.Log.i(
                PREVIEW_TIMING_TAG,
                ":preview open session=$id blob=${bytes.size}B decode=${tDecoded - t0} " +
                    "executor=${tExecutor - tDecoded}(${if (executorWasCached) "hit" else "miss"}, jars=${classpath?.size ?: 0}) " +
                    "start=${tStarted - tExecutor}(resources=${session.resourcesMs}) total=${tStarted - t0}",
            )
            log.info(":preview(pid=${Process.myPid()}): opened compose session $id (${widthPx}x$heightPx)")
            id
        }.getOrElse {
            runCatching { cb?.onError("open failed: ${it.javaClass.simpleName}: ${it.message}") }
            log.warn("compose session open failed", it)
            -1
        }

        override fun update(sessionId: Int, blobFile: String?) {
            val session = sessions[sessionId] ?: return
            runCatching { session.update(session.decode(File(blobFile!!).readBytes())) }
                .onFailure { log.warn("compose session $sessionId update failed", it) }
        }

        override fun updateBytes(sessionId: Int, blob: ByteArray?) {
            val session = sessions[sessionId] ?: return
            // Empty: the IDE parked this session for reuse by another preview; stop drawing until the next program.
            if (blob == null || blob.isEmpty()) { session.clearProgram(); return }
            runCatching { session.update(session.decode(blob)) }
                .onFailure { log.warn("compose session $sessionId updateBytes failed", it) }
        }

        override fun resize(sessionId: Int, widthPx: Int, heightPx: Int, density: Float, night: Boolean) {
            sessions[sessionId]?.resize(widthPx, heightPx, density, night)
        }

        override fun dispatchInput(sessionId: Int, action: Int, x: Float, y: Float, pointerId: Int, eventTimeMs: Long) {
            sessions[sessionId]?.dispatchTouch(action, x, y, pointerId)
        }

        override fun dispatchKey(sessionId: Int, action: Int, keyCode: Int, metaState: Int, eventTimeMs: Long) {
            sessions[sessionId]?.dispatchKey(action, keyCode, metaState)
        }

        override fun close(sessionId: Int) {
            sessions.remove(sessionId)?.let { runCatching { it.close() } }
        }

        override fun setPaused(sessionId: Int, paused: Boolean) {
            sessions[sessionId]?.setPaused(paused)
        }

        override fun setOutput(sessionId: Int, surface: Surface?) {
            val session = sessions[sessionId]
            if (session == null) { surface?.release(); return }
            session.setOutput(surface)
        }

        override fun busyFor(sessionId: Int): Long =
            if (sessions.containsKey(sessionId)) (SystemClock.uptimeMillis() - lastMainTick).coerceAtLeast(0L) else -1L
    }

    /** Rebuild the previewed module's resource resolver from its res dirs (the IDE can't hand us the in-memory
     *  repo across the process boundary) so `stringResource(R.string.x)`/`colorResource`/… resolve against the
     *  project. Re-parses the res XML off the IDE thread; null (bundled-only / no resources) leaves them degrading
     *  as before. [night] is baked in (a `-night` qualifier), so this is rebuilt when night changes (resize). */
    private fun buildResources(resDirs: List<String>, namespace: String?, density: Float, night: Boolean): PreviewResourceResolver? {
        val ns = namespace?.takeIf { it.isNotBlank() } ?: return null
        val dirs = resDirs.map { Paths.get(it) }.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            val repo = ResourceModel.DEFAULT.parse(dirs) { null }
            if (repo.isEmpty()) null else AndroidPreviewResources(repo, ns, density, night)
        }.getOrElse { log.warn("compose preview resource rebuild failed", it); null }
    }

    /** [buildResources], but served from [resourceCache] when the res files (+ density/night) are unchanged since a
     *  prior open — the parse walks every values/drawable/menu XML, so a re-open of the same module would otherwise
     *  redo it. Parsed outside the lock (a duplicate parse is harmless; sharing a cached resolver is the win). */
    private fun cachedResources(resDirs: List<String>, namespace: String?, density: Float, night: Boolean): PreviewResourceResolver? {
        val ns = namespace?.takeIf { it.isNotBlank() } ?: return null
        val dirs = resDirs.filter { it.isNotBlank() }.map { Paths.get(it) }.takeIf { it.isNotEmpty() } ?: return null
        val key = "$ns|$density|$night|${fingerprint(dirs.flatMap { walkFiles(it) })}"
        synchronized(cacheLock) { resourceCache[key]?.let { return it.resolver } }
        val resolver = buildResources(resDirs, namespace, density, night)
        synchronized(cacheLock) { resourceCache[key] = ResourceEntry(resolver) }
        return resolver
    }

    /** The bytecode VM executor for library composables the bundled Compose lacks, served from [executorCache]
     *  when the classpath is unchanged since a prior open (building one opens every dep jar + inits the peer-dex
     *  factory). Null when the classpath is empty (bundled-only, the common case). Built under the lock so two
     *  concurrent opens of the same classpath (e.g. a light + dark pane) share ONE executor. The cache owns the
     *  executor's lifecycle — a session must NOT close it; eviction (or [onDestroy]) does. */
    private fun cachedExecutor(classpath: Array<out String>?): VmLibraryExecutor? {
        val cp = classpath?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() } ?: return null
        val paths = cp.map { Paths.get(it) }
        val key = fingerprint(paths)
        synchronized(cacheLock) {
            executorCache[key]?.let { return it }
            val ex = VmLibraryExecutor(
                paths,
                peerFactory = DexPeerFactory(File(cacheDir, "vm-peer-dex").toPath(), proxyExceptionSink = { t ->
                    log.warn("interpreted preview peer call failed (skipped): ${t.message ?: t.javaClass.simpleName}")
                }),
            )
            executorCache[key] = ex
            return ex
        }
    }

    /** A content fingerprint of [files] (sorted path:size:mtime), so a cache key misses when any file changes. */
    private fun fingerprint(files: List<Path>): String =
        files.asSequence().map { it.toString() }.sorted().joinToString("|") { p ->
            val a = runCatching { Files.readAttributes(Paths.get(p), BasicFileAttributes::class.java) }.getOrNull()
            "$p:${a?.size() ?: -1}:${a?.lastModifiedTime()?.toMillis() ?: -1}"
        }.hashCode().toString(16)

    /** Every regular file under [dir] (recursive), for the resource fingerprint. Empty on any walk failure. */
    private fun walkFiles(dir: Path): List<Path> {
        val out = ArrayList<Path>()
        runCatching { Files.walk(dir).use { s -> s.forEach { if (Files.isRegularFile(it)) out.add(it) } } }
        return out
    }

    override fun onCreate() {
        super.onCreate()
        // Before anything here can load WebView: the main process holds the default data directory.
        PreviewWebView.isolate()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /**
     * Release the process-wide shared dex classpath cache under memory pressure, when no in-process dex is
     * running anywhere in this `:preview` process ([InProcessDexGate.isIdle], shared with the co-hosted
     * [PreviewRenderService] whose real-view dexing is what populates it). Closing a provider mid-read would
     * break that dex, so the idle gate is required. This process's own heavier caches — [executorCache] (pins
     * every dep jar's handles) and [resourceCache] — are already LRU-bounded and freed in [onDestroy]; they are
     * left intact here because a live [Session] holds its executor and closing it would pull jars out from under it.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && InProcessDexGate.isIdle()) {
            log.info(":preview(pid=${Process.myPid()}): onTrimMemory($level) idle → releasing dex caches")
            runCatching { AndroidSupport.releaseDexCaches() }
        }
    }

    override fun onDestroy() {
        sessions.values.forEach { runCatching { it.close() } }
        sessions.clear()
        synchronized(cacheLock) {
            executorCache.values.forEach { runCatching { it.close() } }
            executorCache.clear()
            resourceCache.clear()
        }
        super.onDestroy()
    }

    private companion object {
        /** Kept small — an executor pins every dep jar's file handles; a couple of open modules is the realistic max. */
        const val EXECUTOR_CACHE_MAX = 3

        /** How often the main-thread heartbeat ticks while a session is open (see [busyFor]). */
        const val HEARTBEAT_MS = 250L
        const val RESOURCE_CACHE_MAX = 6
    }

    /**
     * A live off-screen composition of one preview. Its program is a Compose state so [update] (a live edit)
     * writes a new lowered program on the main thread → recomposition → a fresh frame. Frames are written to
     * [frameDir] and announced over [cb]; the renderer is remembered across recompositions so its live-edit
     * identity-diff preserves remembered state.
     */
    private inner class Session(
        val id: Int,
        @Volatile var width: Int,
        @Volatile var height: Int,
        @Volatile var density: Float,
        @Volatile var night: Boolean,
        val frameDir: File,
        val cb: IComposePreviewCallback,
        val executor: VmLibraryExecutor?,
        val resDirs: List<String>,
        val namespace: String?,
        val wrapContent: Boolean = false,
        /** [dev.ide.interp.SandboxCategory] ids the project restricts; empty = unrestricted. */
        val sandbox: List<String> = emptyList(),
        /** Previous update's decoded declarations: an update reuses the instance of every unchanged function, so the
         *  renderer's identity diff re-runs only what the edit touched (a live-literal edit re-runs one function). */
        private val decodeMemo: ComposePreviewWireCodec.DecodeMemo = ComposePreviewWireCodec.DecodeMemo(),
    ) {
        fun decode(blob: ByteArray): LoweredComposePreview =
            synchronized(decodeMemo) { ComposePreviewWireCodec.decode(blob, decodeMemo) }

        /** The policy the renderer runs under. Built once per session — it memoizes its per-callee decisions and
         *  accumulates the findings the IDE displays, so it must NOT be rebuilt per composition pass. */
        private val sandboxPolicy: PreviewSandboxPolicy? =
            sandbox.takeIf { it.isNotEmpty() }?.let { PreviewSandboxPolicy.fromIds(it) }
        private var surface = newSurface()
        private val programState = mutableStateOf<LoweredComposePreview?>(null)
        // Last content size reported to the IDE (surface px), so a wrap preview only re-emits onContentSize when the
        // measured size actually changes (a recomposition/animation re-measures every frame otherwise).
        @Volatile private var lastContentW = -1
        @Volatile private var lastContentH = -1
        // Night drives the composition reactively (via a `key(night)` remount), so a night toggle re-renders on
        // the SAME surface instead of tearing it down. Resources bake night in, so they're swapped alongside it.
        private val nightState = mutableStateOf(night)
        @Volatile private var currentResources: PreviewResourceResolver? = null
        private val seq = AtomicLong(0)
        @Volatile private var lastError: String? = null
        @Volatile private var lastPartial: String? = null
        @Volatile private var lastFindings: List<String> = emptyList()

        /** Whether the IDE froze this session's animations (see [setPaused]); re-applied to a recreated surface. */
        @Volatile private var paused = false

        private fun newSurface() = OffscreenComposeSurface(applicationContext, width, height, (density * 160f).toInt().coerceAtLeast(1))
            .also { it.setPaused(paused) }

        /** Freeze or resume animations. Paused, the surface's frame clock stops after a couple more frames. */
        fun setPaused(paused: Boolean) {
            this.paused = paused
            surface.setPaused(paused)
        }

        // The IDE's direct-render target (see setOutput). Applied to the CURRENT surface only once that surface has
        // delivered a content frame over the callback, so its blank pre-content frames never reach the pane.
        @Volatile private var output: Surface? = null
        @Volatile private var outputApplied = false
        /** Whether the CURRENT surface has delivered a content frame (reset when it is recreated or re-gated). */
        @Volatile private var contentOnSurface = false
        /** Whether the IDE sent [output] for the CURRENT surface's size. A resize clears it: the IDE re-sends once it
         *  has resized the texture's buffers, so a frame never lands in buffers of the old size. */
        @Volatile private var outputConfirmed = false

        fun setOutput(newOutput: Surface?) {
            val old = output
            output = newOutput
            outputApplied = false
            outputConfirmed = newOutput != null
            if (newOutput == null) surface.setOutput(null)
            else if (contentOnSurface) applyOutput()
            // The previous Surface object is our own parcelled copy: release it (the IDE owns the real one).
            if (old != null && old !== newOutput) surface.postToMain { runCatching { old.release() } }
        }

        /** Point the current surface at [output] if it isn't yet. Safe from any thread. */
        private fun applyOutput() {
            val target = output ?: return
            if (outputApplied || !outputConfirmed) return
            outputApplied = true
            surface.setOutput(target)
        }

        /** When [open] began (elapsed realtime), for the first-frame timing line; 0 when not opened through it. */
        @Volatile var openedAt = 0L
        /** How long [start] spent getting the resource resolver (a parse on a cache miss). */
        @Volatile var resourcesMs = 0L

        /** Log the first frame's time since [open] began, once. */
        /** [seq] when the first program arrived in a session opened without one, so its first frame is timed. */
        @Volatile private var seqAtProgram = 0L

        private fun timeFirstFrame(s: Long) {
            if (s == seqAtProgram + 1 && openedAt != 0L) {
                android.util.Log.i(PREVIEW_TIMING_TAG, ":preview first frame session=$id after=${SystemClock.elapsedRealtime() - openedAt}")
            }
        }

        /** Whether a program has arrived: a session opened ahead of it streams nothing until then. */
        @Volatile private var hasProgram = false

        fun start(lowered: LoweredComposePreview?) {
            hasProgram = lowered != null
            programState.value = lowered
            nightState.value = night
            // A (re)start rebuilds the surface/composition, so re-report the content size on the next measure even
            // if it matches the last one (the IDE may have reset its own state, e.g. after a resize teardown).
            lastContentW = -1; lastContentH = -1
            // Project resource resolver (night baked in), served from the process cache on a re-open; mirrors the
            // in-process host.
            val tRes = SystemClock.elapsedRealtime()
            currentResources = cachedResources(resDirs, namespace, density, night)
            resourcesMs = SystemClock.elapsedRealtime() - tRes
            // Zero-copy when the platform supports it (API 29+): stream the GPU HardwareBuffer; else the raw bytes.
            if (surface.hardwareAccelerated) {
                surface.onHardwareFrame = { hb, w, h -> pushHardwareFrame(hb, w, h) }
            } else {
                surface.onFrame = { frame -> pushFrame(frame) }
            }
            surface.start {
                val program by programState
                val nightNow by nightState
                val p = program
                if (p != null) {
                    // key(nightNow): a night toggle cleanly remounts this subtree (fresh renderer + cfg + the
                    // night-matched resources read below) on the SAME surface — no VirtualDisplay/Presentation
                    // teardown. A program edit (same night) does NOT remount, so the renderer stays stable and its
                    // live-edit identity-diff preserves remembered state. The entry's name is in the key too, so a
                    // session reused for ANOTHER preview starts that one from fresh state instead of inheriting slots.
                    key(nightNow, p.entry.name) {
                        // Force the requested night scheme so a theme reading isSystemInDarkTheme() renders Light
                        // or Dark to match the surface's Night toggle (mirrors AndroidComposePreviewHost).
                        val base = LocalConfiguration.current
                        val cfg = remember(base, nightNow) {
                            Configuration(base).apply {
                                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                                    (if (nightNow) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
                            }
                        }
                        CompositionLocalProvider(LocalConfiguration provides cfg) {
                            // currentResources is set (with night baked in) before nightState flips, so this
                            // remount reads the night-matched resolver.
                            val renderer = remember {
                                ComposePreviewRenderer(
                                    resources = currentResources,
                                    hooks = sandboxPolicy,
                                    libraryExecutor = executor,
                                )
                            }
                            val onErr: @Composable (Throwable) -> Unit = { t -> reportError(t) }
                            // Was `{}` in both Render calls below — a content lambda that threw left the preview
                            // drawing with a hole in it and the IDE told the user nothing, while the SAME code
                            // rendered in-process reported "Preview partially rendered". Route it over the wire.
                            val onPartial: (Throwable?) -> Unit = { t ->
                                reportPartialError(t)
                                // Drain the sandbox in the same place the in-process host does — after every
                                // composition pass — so a blocked call reaches the chip. A blocked call is
                                // STUBBED, so the preview looks fine and this is the only sign of it.
                                reportSandboxFindings()
                            }
                            if (wrapContent) {
                                // Wrap-to-content preview: measure the composable at its INTRINSIC size, bounded by
                                // the surface (width x height) as a MAX — the ComposeView already fills the surface,
                                // so `wrapContentSize` measures the child with that max and min 0. This mirrors the
                                // in-process card's `wrapContentSize().widthIn(max).heightIn(max)`: a `fillMaxSize`
                                // root fills to the device size, an intrinsic-sized one wraps smaller. The measured
                                // size (top-left aligned) is reported so the IDE crops the frame + sizes the card.
                                Box(
                                    Modifier
                                        .wrapContentSize(Alignment.TopStart)
                                        .onSizeChanged { reportContentSize(it.width, it.height) },
                                ) {
                                    renderer.Render(p.entry, p.program, p.classes, emptyList(), onErr, onPartial)
                                }
                            } else {
                                renderer.Render(p.entry, p.program, p.classes, emptyList(), onErr, onPartial)
                            }
                        }
                    }
                }
            }
        }

        /** Draw nothing (and stream nothing) until the next [update], which then times its first frame afresh. */
        fun clearProgram() {
            surface.postToMain {
                hasProgram = false
                programState.value = null
            }
        }

        fun update(lowered: LoweredComposePreview) {
            // Non-blocking: post the state write, don't wait for the render thread. update() is a oneway AIDL call,
            // but even so, blocking this binder thread on a saturated main thread pins a binder-pool slot.
            surface.postToMain {
                val previous = programState.value
                if (previous == null) {
                    // The session was opened ahead of its program, so the surface has only drawn nothing so far:
                    // wait for this program's first draw before streaming, and time the first frame from here.
                    surface.rearmContentGate()
                    // Back to streaming until this program's first content frame (then the output is re-applied).
                    contentOnSurface = false
                    if (outputApplied) { outputApplied = false; surface.setOutput(null) }
                    openedAt = SystemClock.elapsedRealtime()
                    seqAtProgram = seq.get()
                    hasProgram = true
                }
                if (previous == null || previous.entry.name != lowered.entry.name) {
                    // A different preview in the same session: report its size even if it matches the last one.
                    lastContentW = -1; lastContentH = -1
                }
                programState.value = lowered
            }
            // Paused: still show the edit (queued after the state write, so the frame it lets through has it).
            surface.renderOneFrame()
        }

        fun dispatchTouch(action: Int, x: Float, y: Float, pointerId: Int) {
            surface.dispatchTouch(action, x, y, pointerId)
        }

        fun dispatchKey(action: Int, keyCode: Int, metaState: Int) {
            surface.dispatchKey(action, keyCode, metaState)
        }

        fun resize(newWidth: Int, newHeight: Int, newDensity: Float, newNight: Boolean) {
            val current = programState.value ?: return
            val sizeChanged = newWidth != width || newHeight != height || newDensity != density
            width = newWidth; height = newHeight; density = newDensity; night = newNight
            if (sizeChanged) {
                // The ImageReader/VirtualDisplay are fixed-size, so a dimension change must recreate the surface
                // (the composition restarts — matches the old behavior).
                runCatching { surface.close() }
                contentOnSurface = false
                outputApplied = false
                outputConfirmed = false
                surface = newSurface()
                start(current)
            } else if (newNight != nightState.value) {
                // Night-only: keep the surface. Swap the night-matched resources, then flip nightState on main so
                // the `key(night)` subtree remounts + re-renders in place — no teardown, no spinner flash.
                currentResources = cachedResources(resDirs, namespace, density, newNight)
                surface.postToMain { nightState.value = newNight }
                surface.renderOneFrame()
            }
        }

        fun close() {
            runCatching { surface.close() }
            output?.let { o -> output = null; runCatching { o.release() } }
            // The executor is owned by [executorCache] (shared across sessions) — do NOT close it here; eviction
            // or [onDestroy] does. Closing it would pull the jars out from under a concurrent session on the same
            // classpath.
            runCatching { frameDir.listFiles()?.forEach { it.delete() } }
        }

        /** Report the wrap preview's measured content size (surface px) to the IDE, deduped so a re-measure that
         *  didn't change the size is silent. Clamped to the surface: content bounded by the surface can't exceed it,
         *  and a 0 (a not-yet-laid-out or fillMaxSize-in-unbounded pass) is dropped so the IDE never crops to empty. */
        private fun reportContentSize(w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            val cw = w.coerceAtMost(width)
            val ch = h.coerceAtMost(height)
            if (cw == lastContentW && ch == lastContentH) return
            lastContentW = cw; lastContentH = ch
            runCatching { cb.onContentSize(cw, ch) }.onFailure { log.warn("compose session $id content-size push failed", it) }
        }

        private fun pushFrame(frame: OffscreenComposeSurface.Frame) {
            if (!hasProgram) return // an empty session's blank frame is not the preview
            val s = seq.incrementAndGet()
            timeFirstFrame(s)
            val f = File(frameDir, "frame-$s.px")
            runCatching {
                // The frame is already the raw RGBA bytes — write them straight out (no ByteBuffer/int conversion).
                f.outputStream().use { it.write(frame.bytes) }
                cb.onFrame(f.path, frame.width, frame.height, s)
            }.onFailure { log.warn("compose session $id frame push failed", it) }
            contentOnSurface = true
            applyOutput()
        }

        /** Zero-copy: hand the GPU HardwareBuffer straight to the IDE over the oneway callback (which dups the
         *  dmabuf fd during the transaction), so no pixels are read back or written to disk. */
        private fun pushHardwareFrame(hb: HardwareBuffer, w: Int, h: Int) {
            if (!hasProgram) return // an empty session's blank frame is not the preview
            val s = seq.incrementAndGet()
            timeFirstFrame(s)
            runCatching { cb.onFrameBuffer(hb, w, h, s) }
                .onFailure { log.warn("compose session $id hardware frame push failed", it) }
            contentOnSurface = true
            applyOutput()
        }

        /**
         * Report a NON-fatal content-lambda failure (null clears it). Deduped by message like [reportError]: the
         * interpreter re-runs on every recomposition pass and hands over a fresh Throwable each time, so an
         * un-deduped report would fire a Binder call per frame for a deterministically-failing preview.
         */
        private fun reportPartialError(t: Throwable?) {
            val msg = t?.let { "${it.javaClass.simpleName}: ${it.message ?: ""}".trim() }
            if (msg != lastPartial) {
                lastPartial = msg
                runCatching { cb.onPartialError(msg) }
            }
        }

        /** Report the blocked calls recorded so far (deduped against the last set — the policy accumulates, so
         *  most passes report an unchanged list and must not spend a Binder call on it). */
        private fun reportSandboxFindings() {
            val policy = sandboxPolicy ?: return
            val encoded = policy.findings().map { "${it.category.id}\t${it.member}" }
            if (encoded != lastFindings) {
                lastFindings = encoded
                runCatching { cb.onSandboxFindings(encoded.toTypedArray()) }
            }
        }

        private fun reportError(t: Throwable) {
            val msg = "${t.javaClass.simpleName}: ${t.message ?: ""}".trim()
            if (msg != lastError) {
                lastError = msg
                runCatching { cb.onError(msg) }
            }
        }
    }
}
