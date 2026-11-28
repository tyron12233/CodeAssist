package dev.ide.android.preview

import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import android.os.Process
import dev.ide.android.AndroidIde
import dev.ide.android.support.AndroidSupport
import dev.ide.android.support.tasks.InProcessDexGate
import dev.ide.platform.log.Log
import dev.ide.preview.impl.PreviewViewTreeCodec
import dev.ide.preview.impl.RealViewRequest
import dev.ide.preview.realview.AndroidRealViewRuntime
import java.io.File
import java.nio.file.Paths

/**
 * The `:preview` OS process for real-view layout rendering (Step 3 of the layoutlib-on-device work; the
 * counterpart to the `:build` BuildDaemonService). It hosts an [AndroidRealViewRuntime] and renders a
 * self-contained request — the UI already relinked the live buffer into `resources.ap_`, so this process needs
 * only `android.jar` + the request, never the project model or build engine. Running the inflate + draw of
 * arbitrary library/user View code here means a crash or OOM kills only `:preview`; the UI's
 * [PreviewRenderClient] links a `DeathRecipient` and falls back to in-process rendering.
 *
 * The rendered bitmap is handed back as raw ARGB_8888 pixels written to a file in the shared app cache (the
 * `:build` daemon's "control over IPC, bulk on the shared filesystem" convention), so no large payload crosses
 * Binder and there is no PNG encode/decode.
 */
class PreviewRenderService : Service() {

    private val log = Log.logger("ide.preview.realview")

    // android.jar is provisioned per-process (idempotent, marker-guarded); the runtime's own dex/oat cache
    // lives under this process's cache dir.
    private val runtime by lazy {
        val androidJar = AndroidIde.provisionAndroidJar(applicationContext).toPath()
        // The build's shared library-dex cache (`<appHome>/caches/dex`), so the preview dexes into — and reuses
        // from — the SAME cache the build uses.
        val dexCacheRoot = File(AndroidIde.appHomeDir(applicationContext), "caches/dex").toPath()
        AndroidRealViewRuntime(
            applicationContext,
            androidJar,
            File(cacheDir, "preview-render-rt"),
            Build.VERSION.SDK_INT,
            dexCacheRoot,
            // The frame is copied out (writePixels) before render() returns, so one bitmap serves every render.
            reuseBitmap = true,
        )
    }

    /** The frame file the caller maps, kept mapped here across renders (see [MappedFrame]). */
    private var frame: Pair<String, MappedFrame>? = null

    @Volatile
    private var stageCallback: IPreviewStageCallback? = null

    /**
     * The runtime holds a whole interpreter's worth of decoded library classes plus a resources context. Nobody
     * needs them once no layout has rendered for [IDLE_RELEASE_MS] (the designer was closed, or the user went
     * back to code), so they are dropped then; the next render is a cold one.
     */
    private val idleHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val idleRelease = Runnable { releaseRuntime("idle ${IDLE_RELEASE_MS / 1000}s") }
    @Volatile private var runtimeBuilt = false

    private fun releaseRuntime(why: String) {
        if (!runtimeBuilt) return
        log.info(":preview(pid=${Process.myPid()}): $why -> releasing the render runtime")
        runtime.release()
    }

    private val binder = object : IPreviewRenderer.Stub() {
        override fun pid(): Int = Process.myPid()

        override fun registerStageCallback(cb: IPreviewStageCallback?) {
            stageCallback = cb
        }

        override fun render(
            layoutName: String?,
            widthPx: Int,
            heightPx: Int,
            density: Float,
            night: Boolean,
            resourcesAp: String?,
            classpath: Array<out String>?,
            packageName: String?,
            themeName: String?,
            minApi: Int,
            interpretClasses: Boolean,
            outFile: String?,
            screenWidthDp: Int,
            screenHeightDp: Int,
            smallestWidthDp: Int,
            rtl: Boolean,
            renderScale: Float,
            rawLayoutText: String?,
            attrResourceDirs: Array<out String>?,
            libraryAttrResourceDirs: Array<out String>?,
        ): String {
            return runCatching {
                val req = RealViewRequest(
                    layoutName = layoutName.orEmpty(),
                    layoutText = "", // unused by the runtime; the live edit is already in resourcesAp
                    widthPx = widthPx, heightPx = heightPx, density = density, night = night,
                    resourcesAp = Paths.get(resourcesAp!!),
                    classpath = classpath?.map { Paths.get(it) } ?: emptyList(),
                    packageName = packageName.orEmpty(),
                    themeName = themeName,
                    minApi = minApi,
                    interpretClasses = interpretClasses,
                    screenWidthDp = screenWidthDp,
                    screenHeightDp = screenHeightDp,
                    smallestWidthDp = smallestWidthDp,
                    rtl = rtl,
                    renderScale = renderScale,
                    rawLayoutText = rawLayoutText,
                    attrResourceDirs = attrResourceDirs?.map { Paths.get(it) } ?: emptyList(),
                    libraryAttrResourceDirs = libraryAttrResourceDirs?.map { Paths.get(it) } ?: emptyList(),
                ).apply {
                    stageListener = { stage -> runCatching { stageCallback?.onStage(stage) } }
                }
                idleHandler.removeCallbacks(idleRelease)
                runtimeBuilt = true
                // The frame is copied out ON the render thread: the bitmap is reused, and the next render or a
                // release recycles it there, so a copy made after render() returned could hit a freed bitmap.
                val result = try {
                    runtime.render(req) { r -> (r.nativeBitmap as? Bitmap)?.let { writePixels(it, File(outFile!!)) }; r }
                } finally {
                    idleHandler.postDelayed(idleRelease, IDLE_RELEASE_MS)
                }
                if (result.nativeBitmap !is Bitmap) return@runCatching "err\t${result.error ?: "no image"}"

                result.viewTree?.let { tree ->
                    runCatching { File("$outFile.tree").writeText(PreviewViewTreeCodec.encode(tree)) }
                }
                // The views that rendered as stand-ins or failed mid-frame, one `class\tmessage` per line.
                if (result.problems.isNotEmpty()) runCatching {
                    File("$outFile.problems").writeText(result.problems.joinToString("\n") { it.replace('\n', ' ') })
                }
                "ok\t${result.width}\t${result.height}"
            }.getOrElse { "err\t${it.javaClass.simpleName}: ${it.message ?: ""}".trim() }
        }
    }

    /** Copy the bitmap's raw ARGB_8888 pixels (width*height*4 bytes) into the mapped [out] for the UI to read. */
    @Synchronized
    private fun writePixels(bmp: Bitmap, out: File) {
        val f = frame?.takeIf { it.first == out.path }?.second
            ?: MappedFrame(out, writable = true).also { frame?.second?.close(); frame = out.path to it }
        bmp.copyPixelsToBuffer(f.buffer(bmp.width * bmp.height * 4))
    }

    override fun onCreate() {
        super.onCreate()
        // Before anything here can load WebView: the main process holds the default data directory.
        PreviewWebView.isolate()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private companion object {
        const val IDLE_RELEASE_MS = 120_000L
    }

    /**
     * Release the process-wide shared dex classpath cache (open archive handles + descriptor indexes for
     * android.jar and every library that real-view dexing populated via `SharedLibraryDexer`) under memory
     * pressure — but only when no in-process dex is running anywhere in this `:preview` process
     * ([InProcessDexGate.isIdle], which also covers the co-hosted [ComposePreviewSessionService]), since closing
     * a provider mid-read would break that dex. Rebuilds lazily on the next render.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // The interpreter and context are rebuilt by the next render; under pressure they go first.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) releaseRuntime("onTrimMemory($level)")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && InProcessDexGate.isIdle()) {
            log.info(":preview(pid=${Process.myPid()}): onTrimMemory($level) idle → releasing dex caches")
            runCatching { AndroidSupport.releaseDexCaches() }
        }
    }
}
