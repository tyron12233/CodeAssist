package dev.ide.preview.realview

import android.content.Context
import android.graphics.Bitmap
import dev.ide.android.AndroidIde
import dev.ide.android.preview.MappedFrame
import dev.ide.android.preview.PreviewRenderClient
import dev.ide.preview.impl.PreviewViewTreeCodec
import dev.ide.preview.impl.RealViewRequest
import dev.ide.preview.impl.RealViewResult
import dev.ide.preview.impl.RealViewRuntime
import java.io.File
import java.nio.file.Path
import androidx.core.graphics.createBitmap

/**
 * A [RealViewRuntime] that runs the inflate + draw in the separate `:preview` process (via
 * [PreviewRenderClient]) so a crash/OOM while rendering arbitrary library/user View code kills only that
 * process, not the IDE — Step 3 of the layoutlib-on-device work. It holds an in-process [AndroidRealViewRuntime]
 * as a fallback: used when the "separate process" setting is off, or when `:preview` can't be reached (it died
 * and hasn't restarted yet). A genuine render failure reported by the daemon ("err\t…") is returned as-is (no
 * in-process retry — it would fail the same way and double the work).
 *
 * The daemon returns the bitmap as raw ARGB_8888 pixels in a file under the shared app cache that both
 * processes map ([MappedFrame]: no large payload over Binder, no PNG, no heap buffer); this copies them out of
 * the mapping into a [Bitmap] returned as [RealViewResult.nativeBitmap]. One file serves every render, so
 * renders are serialized: a frame is read before the next one is asked for.
 */
class RemoteRealViewRuntime(
    context: Context,
    androidJar: Path,
    cacheDir: File,
    deviceApiLevel: Int,
    private val separateProcessEnabled: () -> Boolean,
) : RealViewRuntime {

    private val client = PreviewRenderClient(context)

    // In-process fallback shares the build's dex cache too (same location the :preview daemon uses).
    private val dexCacheRoot =
        File(AndroidIde.appHomeDir(context), "caches/dex").toPath()
    private val local = AndroidRealViewRuntime(
        context,
        androidJar,
        File(cacheDir, "local"),
        deviceApiLevel,
        dexCacheRoot
    )
    private val handoffDir = File(cacheDir, "io")
    private val frameFile = File(handoffDir, "frame.argb")
    private val frame = MappedFrame(frameFile, writable = false)
    private val renderLock = Any()

    /**
     * Whether [local] has rendered since `:preview` last did. The first render of a session often lands here:
     * the daemon is still starting when it asks (forking + initializing it can take longer than the bind wait
     * on a busy device), and that leaves a whole interpreter with every decoded library class in the IDE's own
     * heap for good. It is released once `:preview` answers again.
     */
    @Volatile private var localHoldsCaches = false

    // Fine stages streamed from :preview are relayed to the current render's listener (→ the status chip).
    @Volatile
    private var currentStageListener: ((String) -> Unit)? = null

    init {
        client.onStage = { stage -> currentStageListener?.invoke(stage) }
        // No eager bind: this runtime is built with the project manager in every process, at app start, and
        // most sessions never open a layout preview. The first render binds (see PreviewRenderClient.render),
        // paying the fork once, when a preview actually needs the process.
    }

    override fun render(request: RealViewRequest): RealViewResult = synchronized(renderLock) { renderRemote(request) }

    /** Raw-layout renders need `:preview` (the hooks are never installed in the IDE process); see [renderRemote]. */
    @Volatile private var rawDisabled = false
    @Volatile private var rawLosses = 0

    override val inflatesRawLayouts: Boolean get() = !rawDisabled && separateProcessEnabled() && local.inflatesRawLayouts

    private fun renderRemote(request: RealViewRequest): RealViewResult {
        if (!separateProcessEnabled()) return local.render(request)
        val outFile = frameFile.apply { parentFile?.mkdirs() }
        currentStageListener = request.stageListener
        val res = try {
            client.render(
                request.layoutName,
                request.widthPx,
                request.heightPx,
                request.density,
                request.night,
                request.resourcesAp.toString(),
                request.classpath.map { it.toString() }.toTypedArray(),
                request.packageName,
                request.themeName,
                request.minApi,
                request.interpretClasses,
                outFile.absolutePath,
                request.screenWidthDp,
                request.screenHeightDp,
                request.smallestWidthDp,
                request.rtl,
                request.renderScale,
                request.rawLayoutText,
                request.attrResourceDirs.map { it.toString() }.toTypedArray(),
                request.libraryAttrResourceDirs.map { it.toString() }.toTypedArray(),
            )
        } finally {
            currentStageListener = null
        } ?: run {
            // :preview unreachable (not bound / died). A raw-layout render runs ART hooks there, which the IDE's
            // own process never installs: if that render is what took :preview down, stop asking for raw ones
            // this session, and let the host relink and render the ordinary way.
            // (One miss can be :preview still starting; two raw renders in a row is a pattern.)
            if (request.rawLayoutText != null) {
                if (++rawLosses >= 2) rawDisabled = true
                return RealViewResult(null, error = "${RealViewRuntime.RAW_FALLBACK} :preview unreachable during a raw render")
            }
            localHoldsCaches = true
            return local.render(request)
        }
        if (request.rawLayoutText != null) rawLosses = 0
        if (localHoldsCaches) {
            localHoldsCaches = false
            local.release()
        }
        return parseResult(res, outFile).also {
            // The hooks cannot load in :preview on this device (no library for its ABI, ART refused): every raw
            // request would be declined the same way, so stop sending them.
            if (it.error?.startsWith("${RealViewRuntime.RAW_FALLBACK} ${AndroidRealViewRuntime.RAW_UNAVAILABLE}") == true) rawDisabled = true
        }
    }

    private fun parseResult(res: String, outFile: File): RealViewResult {
        val treeFile = File(outFile.absolutePath + ".tree")
        val problemsFile = File(outFile.absolutePath + ".problems")
        val parts = res.split('\t')
        try {
            if (parts.firstOrNull() != "ok") {
                return RealViewResult(
                    null,
                    error = parts.drop(1).joinToString("\t").ifBlank { "preview render failed" })
            }
            val w = parts.getOrNull(1)?.toIntOrNull()
            val h = parts.getOrNull(2)?.toIntOrNull()
            if (w == null || h == null || w <= 0 || h <= 0) return RealViewResult(
                null,
                error = "bad render result: $res"
            )
            if (outFile.length() < w.toLong() * h * 4) return RealViewResult(
                null,
                error = "truncated render pixels"
            )
            // A fresh bitmap per frame: the one before may still be on screen, and Compose draws it unsynchronized.
            val bmp = createBitmap(w, h)
            bmp.copyPixelsFromBuffer(frame.buffer(w * h * 4))
            // The captured hierarchy, written by the daemon as a sidecar next to the pixels (best-effort — a
            // missing/garbled tree just omits the inspector; the render still shows).
            val tree = runCatching {
                if (treeFile.exists()) PreviewViewTreeCodec.decode(treeFile.readText()) else null
            }.getOrNull()
            val problems = runCatching {
                if (problemsFile.exists()) problemsFile.readLines().filter { it.isNotBlank() } else emptyList()
            }.getOrDefault(emptyList())
            return RealViewResult(
                pngBytes = null,
                width = w,
                height = h,
                nativeBitmap = bmp,
                viewTree = tree,
                problems = problems,
            )
        } catch (t: Throwable) {
            return RealViewResult(
                null,
                error = "read preview pixels: ${t.message ?: t.javaClass.simpleName}"
            )
        } finally {
            runCatching { treeFile.delete() }
            runCatching { problemsFile.delete() }
        }
    }
}
