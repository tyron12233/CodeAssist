package dev.ide.android.preview

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.IBinder
import android.os.Process
import dev.ide.core.LoweredComposePreview
import dev.ide.interp.SandboxCategory
import dev.ide.interp.SandboxFinding
import dev.ide.core.preview.ComposePreviewWireCodec
import dev.ide.platform.log.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * IDE-process client for [ComposePreviewSessionService]. Binds the `:preview` daemon and opens streaming preview
 * [Session]s (`docs/compose-preview-isolation.md`, Phase 2): it serializes the lowered preview with
 * [ComposePreviewWireCodec] into the shared app cache, hands `:preview` the blob + classpath + res roots, and
 * receives frames over an [IComposePreviewCallback] — each frame's raw ARGB pixels read from the session frame
 * dir and mapped into a [Bitmap] for the caller's [FrameSink]. [Session.update] pushes a re-lowered program (live
 * edit). Links an [IBinder.DeathRecipient] so a crash/OOM in `:preview` nulls the daemon (the caller falls back
 * to the in-process host) instead of taking down the IDE. `BIND_AUTO_CREATE` restarts the service for the next open.
 */
class ComposePreviewRemoteClient(context: Context) {
    private val appContext = context.applicationContext
    private val log = Log.logger("ide.preview.compose")
    private val lock = Object()
    private val seq = AtomicLong(0)

    @Volatile private var daemon: IComposePreviewSession? = null
    @Volatile private var bindRequested = false

    /** Receives decoded frames (and errors) for a [Session], on a Binder thread — post to the UI thread. */
    interface FrameSink {
        fun onFrame(bitmap: Bitmap, seq: Long)
        fun onError(message: String)

        /** The measured content size (surface px) of a wrap-to-content preview — the IDE crops the frame to it and
         *  sizes the card. Default no-op: a fixed-size preview never reports one (content fills the surface). */
        fun onContentSize(widthPx: Int, heightPx: Int) {}

        /** A non-fatal content-lambda failure — the preview still draws, but part of it is missing. Null clears
         *  it. Default no-op so the render spikes (which only want frames) don't have to implement it. */
        fun onPartialError(message: String?) {}

        /** The calls the preview sandbox blocked this pass. A blocked call is stubbed out, so the preview may
         *  look fine and the chip is the only place it shows. Default no-op, like the rest. */
        fun onSandboxFindings(findings: List<SandboxFinding>) {}
    }

    /** A rendered frame + the `:preview` process id it was rendered in (so callers can confirm isolation). */
    class RemoteFrame(val bitmap: Bitmap, val remotePid: Int)

    private val deathRecipient = IBinder.DeathRecipient {
        log.warn("ui(pid=${Process.myPid()}): :preview died (binderDied). IDE SURVIVED, falling back in-process.")
        synchronized(lock) { daemon = null; parked.clear() }
    }

    /** Where a session's callbacks go. Swapped when a parked session is reused by another preview. */
    internal class SinkRoute(@Volatile var sink: FrameSink) {
        /** False from the moment a session's program is cleared until the next one is sent, so a frame of the
         *  previous preview still in flight never reaches the preview that took the session over. */
        @Volatile var accepting = true
    }

    private class Parked(val key: String, val session: Session, val parkedAt: Long)

    /** Sessions a preview let go of recently (guarded by [lock]), kept warm for the next one with the same key. */
    private val parked = ArrayList<Parked>()
    private val main = Handler(Looper.getMainLooper())

    /**
     * Keep [session] for reuse instead of closing it: switching to another `@Preview`, or back, then takes it with
     * [takeParked] and only sends the new program, instead of building a new off-screen display, window and
     * composition in `:preview`. Its program is cleared so it stops drawing while parked. At most [PARK_MAX] are
     * kept, each for [PARK_MS]; [key] must name everything a session is opened with that [Session.resize] and
     * [Session.update] can't change (classpath, resources, content mode, sandbox).
     */
    fun park(session: Session, key: String) {
        session.clearProgram()
        val evicted = ArrayList<Session>()
        synchronized(lock) {
            parked += Parked(key, session, SystemClock.elapsedRealtime())
            while (parked.size > PARK_MAX) evicted += parked.removeAt(0).session
        }
        evicted.forEach { it.close() }
        main.postDelayed({ closeExpired() }, PARK_MS + 50)
    }

    /** A parked session opened with [key], now delivering to [sink], or null when there is none to reuse. */
    fun takeParked(key: String, sink: FrameSink): Session? {
        val session = synchronized(lock) {
            val i = parked.indexOfLast { it.key == key && it.session.daemon === daemon }
            if (i < 0) null else parked.removeAt(i).session
        } ?: return null
        session.rebind(sink)
        return session
    }

    private fun closeExpired() {
        val now = SystemClock.elapsedRealtime()
        val expired = synchronized(lock) {
            parked.filter { now - it.parkedAt >= PARK_MS }.also { parked.removeAll(it) }
        }
        expired.forEach { it.session.close() }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val d = IComposePreviewSession.Stub.asInterface(service)
            runCatching { service?.linkToDeath(deathRecipient, 0) }
            synchronized(lock) { daemon = d; lock.notifyAll() }
            // No pid() here: it is a call into :preview, and this callback runs on the main thread.
            log.info("ui(pid=${Process.myPid()}): connected to :preview")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(lock) { daemon = null }
        }
    }

    private fun ensureBound() {
        if (bindRequested) return
        bindRequested = true
        runCatching {
            appContext.bindService(Intent(appContext, ComposePreviewSessionService::class.java), connection, Context.BIND_AUTO_CREATE)
        }.onFailure { bindRequested = false }
    }

    /** Eagerly start + bind `:preview` (forks the process) so the first open doesn't pay the bind latency. */
    fun warmUp() = ensureBound()

    /** Whether `:preview` is already running and bound, i.e. an open now doesn't pay for starting the process. */
    fun isConnected(): Boolean = synchronized(lock) { daemon != null }

    private fun awaitDaemon(timeoutMs: Long): IComposePreviewSession? {
        ensureBound()
        synchronized(lock) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (daemon == null) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) break
                runCatching { lock.wait(remaining) }
            }
            return daemon
        }
    }

    /**
     * Open a streaming session rendering [lowered] in `:preview`; frames arrive on [sink]. Returns the handle, or
     * null if `:preview` couldn't be reached or the open failed (→ the caller renders in-process). [classpath]
     * carries the module jars for library composables the bundled Compose lacks (empty → bundled-only).
     */
    fun openSession(
        /** Null opens the session with nothing to render yet; the program follows with [Session.update]. */
        lowered: LoweredComposePreview?,
        widthPx: Int,
        heightPx: Int,
        density: Float,
        night: Boolean,
        sink: FrameSink,
        classpath: Array<String> = emptyArray(),
        resRoots: Array<String> = emptyArray(),
        packageName: String = "",
        minApi: Int = 26,
        wrapContent: Boolean = false,
        /** [SandboxCategory] ids the project restricts; empty = unrestricted (the spikes' default). */
        sandbox: Array<String> = emptyArray(),
    ): Session? {
        val d = awaitDaemon(BIND_TIMEOUT_MS) ?: return null
        val local = seq.incrementAndGet()
        val dir = File(appContext.cacheDir, "compose-preview/session-$local").apply { mkdirs() }
        val route = SinkRoute(sink)
        val callback = object : IComposePreviewCallback.Stub() {
            override fun onFrame(frameFile: String?, widthPx: Int, heightPx: Int, s: Long) {
                if (!route.accepting) { runCatching { File(frameFile!!).delete() }; return }
                val bmp = runCatching { readFrame(File(frameFile!!), widthPx, heightPx) }.getOrNull() ?: return
                runCatching { File(frameFile!!).delete() }
                route.sink.onFrame(bmp, s)
            }
            override fun onFrameBuffer(buffer: HardwareBuffer?, widthPx: Int, heightPx: Int, s: Long) {
                if (buffer == null) return
                if (!route.accepting) { runCatching { buffer.close() }; return }
                // Wrap the shared GPU buffer directly — no pixel copy. Our HardwareBuffer handle can be closed once
                // the (hardware) bitmap holds its reference. Only reached on API 29+ (:preview gates the fast path).
                val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching { Bitmap.wrapHardwareBuffer(buffer, ColorSpace.get(ColorSpace.Named.SRGB)) }.getOrNull()
                } else null
                runCatching { buffer.close() }
                if (bmp != null) route.sink.onFrame(bmp, s)
            }
            override fun onError(message: String?) { route.sink.onError(message ?: "unknown error") }
            override fun onContentSize(widthPx: Int, heightPx: Int) { route.sink.onContentSize(widthPx, heightPx) }
            override fun onPartialError(message: String?) { route.sink.onPartialError(message) }
            override fun onSandboxFindings(findings: Array<out String>?) {
                // "categoryId\tmember" — an unknown id (a newer :preview against an older IDE) is dropped
                // rather than crashing the callback thread.
                route.sink.onSandboxFindings(
                    findings.orEmpty().mapNotNull { entry ->
                        val i = entry.indexOf('\t')
                        if (i <= 0) return@mapNotNull null
                        SandboxCategory.fromId(entry.substring(0, i))?.let { SandboxFinding(it, entry.substring(i + 1)) }
                    },
                )
            }
        }
        val blob = File(dir, "req-open.blob")
        return runCatching {
            blob.writeBytes(if (lowered == null) ByteArray(0) else ComposePreviewWireCodec.encode(lowered))
            val id = d.open(blob.path, classpath, resRoots, packageName, minApi, widthPx, heightPx, density, night, wrapContent, dir.path, sandbox, callback)
            if (id < 0) { dir.deleteRecursively(); null }
            else Session(d, id, runCatching { d.pid() }.getOrDefault(-1), dir, route)
        }.getOrElse { log.warn("compose openSession threw", it); dir.deleteRecursively(); null }
    }

    /** Convenience: open a session, block up to [timeoutMs] for its first frame, close, and return it (+ the
     *  remote pid). Used by the isolation spikes; the live UI opens a persistent [Session] instead. */
    fun renderOnce(
        lowered: LoweredComposePreview,
        widthPx: Int,
        heightPx: Int,
        density: Float,
        night: Boolean,
        classpath: Array<String> = emptyArray(),
        resRoots: Array<String> = emptyArray(),
        namespace: String = "",
        timeoutMs: Long = 8_000,
    ): RemoteFrame? {
        val latch = CountDownLatch(1)
        val first = AtomicReference<Bitmap?>(null)
        val sink = object : FrameSink {
            override fun onFrame(bitmap: Bitmap, seq: Long) { if (first.compareAndSet(null, bitmap)) latch.countDown() }
            override fun onError(message: String) { latch.countDown() }
        }
        val session = openSession(lowered, widthPx, heightPx, density, night, sink, classpath, resRoots, namespace) ?: return null
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            first.get()?.let { RemoteFrame(it, session.remotePid) }
        } finally {
            session.close()
        }
    }

    private fun readFrame(file: File, w: Int, h: Int): Bitmap {
        // The file holds raw RGBA_8888 bytes — map them straight into the bitmap. ARGB_8888's in-memory layout IS
        // RGBA, so copyPixelsFromBuffer is a single native copy (no per-pixel int decode like the old asIntBuffer).
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(file.readBytes()))
        return bmp
    }

    /** A live remote preview session: push edits via [update], re-target via [resize], tear down via [close]. */
    inner class Session internal constructor(
        internal val daemon: IComposePreviewSession,
        val id: Int,
        val remotePid: Int,
        private val frameDir: File,
        private val route: SinkRoute,
    ) {
        /** Deliver this session's callbacks to [sink] from now on; frames wait for the next [update]. */
        internal fun rebind(sink: FrameSink) {
            route.accepting = false
            route.sink = sink
        }

        /** Drop the program (an empty blob): the session draws nothing until the next [update]. */
        internal fun clearProgram() {
            route.accepting = false
            // A parked session must stop drawing into the pane it was rendering for (that surface is going away).
            runCatching { daemon.setOutput(id, null) }
            runCatching { daemon.updateBytes(id, ByteArray(0)) }
        }

        fun update(lowered: LoweredComposePreview) {
            route.accepting = true
            runCatching {
                val encoded = ComposePreviewWireCodec.encode(lowered)
                // Carry the blob inline over Binder when it fits under the async transaction buffer (the common
                // case — a lowered preview is a few KB), saving a file write here + a re-read in `:preview` on every
                // keystroke. A larger program falls back to the shared file so it can't blow the transaction limit.
                if (encoded.size <= INLINE_UPDATE_MAX_BYTES) {
                    daemon.updateBytes(id, encoded)
                } else {
                    val blob = File(frameDir, "req-update.blob")
                    blob.writeBytes(encoded)
                    daemon.update(id, blob.path)
                }
            }.onFailure { log.warn("compose session $id update failed", it) }
        }

        fun resize(widthPx: Int, heightPx: Int, density: Float, night: Boolean) {
            runCatching { daemon.resize(id, widthPx, heightPx, density, night) }
        }

        /** Freeze ([paused]) or resume the remote composition's animations. Paused, it stops streaming after its
         *  next frame; an [update], [resize] or input still renders one. oneway. */
        fun setPaused(paused: Boolean) {
            runCatching { daemon.setPaused(id, paused) }
        }

        /** Have `:preview` render straight into [surface] (a TextureView's), or stream frames again when null. The
         *  caller keeps ownership: detach (null) before releasing the surface. oneway. */
        fun setOutput(surface: android.view.Surface?) {
            runCatching { daemon.setOutput(id, surface) }
        }

        /** Forward a pointer event ([action] a MotionEvent action; [x]/[y] in the off-screen canvas' pixel space)
         *  into the remote composition. oneway — returns immediately, so a MOVE stream never blocks the UI. */
        fun dispatchInput(action: Int, x: Float, y: Float, pointerId: Int, eventTimeMs: Long) {
            runCatching { daemon.dispatchInput(id, action, x, y, pointerId, eventTimeMs) }
        }

        /** Forward a key event ([action] a KeyEvent action; [keyCode] a KeyEvent.KEYCODE_*; [metaState] modifiers)
         *  into the remote composition. oneway. Hardware-keyboard / nav keys only — soft-keyboard text is the IME
         *  bridge. */
        fun dispatchKey(action: Int, keyCode: Int, metaState: Int, eventTimeMs: Long) {
            runCatching { daemon.dispatchKey(id, action, keyCode, metaState, eventTimeMs) }
        }

        /** Closed in the background: it is a call into `:preview` and a delete of the session's frame files, and
         *  sessions are closed from the main thread (a preview leaving the screen, a parked one expiring). */
        fun close() {
            // `:preview` may hold on to the callback long after: it must not lead to the screen that showed this.
            route.accepting = false
            route.sink = NoSink
            closer.execute {
                runCatching { daemon.close(id) }
                runCatching { frameDir.deleteRecursively() }
            }
        }

        /** How long `:preview`'s main thread has been on its current task (ms), -1 when this session is gone there,
         *  or null when `:preview` didn't answer (died). A blocking Binder call: never from the main thread. */
        fun busyForMs(): Long? = runCatching { daemon.busyFor(id) }.getOrNull()
    }

    private object NoSink : FrameSink {
        override fun onFrame(bitmap: Bitmap, seq: Long) {}
        override fun onError(message: String) {}
    }

    companion object {
        /** Closes sessions, one at a time. */
        private val closer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "preview-close").apply { isDaemon = true }
        }

        private const val BIND_TIMEOUT_MS = 10_000L

        /** How many released sessions are kept warm, and for how long (see [park]). */
        private const val PARK_MAX = 2
        private const val PARK_MS = 30_000L

        /** Live-edit blobs at or below this go inline over the oneway Binder call; larger ones use the shared file.
         *  256 KB sits well under the ~1 MB Binder transaction limit (and the async buffer half of it). */
        private const val INLINE_UPDATE_MAX_BYTES = 256 * 1024

        @Volatile private var instance: ComposePreviewRemoteClient? = null

        /** The process-wide client (one Binder connection to `:preview` shared by every open preview). */
        fun get(context: Context): ComposePreviewRemoteClient =
            instance ?: synchronized(this) {
                instance ?: ComposePreviewRemoteClient(context.applicationContext).also { instance = it }
            }
    }
}
