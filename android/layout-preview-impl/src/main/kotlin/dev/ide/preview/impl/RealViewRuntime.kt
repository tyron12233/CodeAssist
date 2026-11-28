package dev.ide.preview.impl

import java.nio.file.Path
import kotlin.math.roundToInt

/**
 * Inputs to render a layout with the REAL Android view stack on device — the "layoutlib-on-device" path. The
 * runtime builds a real `Context`/`Resources` over the build's aapt2-linked [resourcesAp], loads the project's
 * libraries (+ [resourcesAp]'s matching `R.jar`, carried on [classpath]) via a `DexClassLoader`, inflates the
 * layout with the framework's real `LayoutInflater`, and draws the resulting view tree to a bitmap.
 *
 * [resourcesAp] is a relink of the build's compiled resources with the live editor buffer (done by the host
 * before the request), so an edited or newly added layout renders and resolves against the arsc + library R.
 * Android-free (paths + primitives) so the port stays in the shared module; the device tooling (android.jar,
 * D8, cache dir, device API level) is held by the runtime impl, not threaded here.
 */
class RealViewRequest(
    /** The layout resource name (e.g. `activity_main`) — looked up in the (relinked) resources by id. */
    val layoutName: String,
    /** The live editor buffer. The runtime inflates by id from [resourcesAp] (already relinked with this text),
     *  so the field is informational; kept for diagnostics and a future in-runtime relink. */
    val layoutText: String,
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
    val night: Boolean,
    /** The `resources.ap_` to render against (binary manifest + `resources.arsc` + compiled res XML): the
     *  build's compiled resources relinked with [layoutText], or the build's own if the relink was unavailable.
     *  Null for a runtime that [reads source resources][RealViewRuntime.readsSourceResources]. */
    val resourcesAp: Path?,
    /** What to load onto the `DexClassLoader`, as a mixed list the runtime splits by kind:
     *  - library `.jar`s (framework/library classes) → dexed via the shared cache + merged (stable layer),
     *  - the `R.jar` (`R.jar`/`preview-r.jar`, matched by name) → the volatile R layer,
     *  - the project's own PRE-DEXED `.dex` files (the build's `project-dex`/`lib-dex`, app + module code) →
     *    added directly (no re-dex) so a project-source custom view resolves at inflate time. */
    val classpath: List<Path>,
    /** The app package (the `R` package the linked resources live under). */
    val packageName: String,
    /** The activity theme style name (for `?attr/…` resolution), or null. */
    val themeName: String?,
    /** The module's `minSdk` — the dex min-api, so the preview's shared-cache buckets match the build's
     *  (which keys the cache by min-api); using the device api instead would key a separate, unshared cache. */
    val minApi: Int = 21,
    /** When true, non-framework view classes on [classpath] are INTERPRETED (the `:jvm-interp` VM) instead of
     *  dexed onto a `DexClassLoader` — the runtime builds no dex and loads no downloaded/library/user code into
     *  ART. [classpath] may then include class DIRECTORIES (the build's compiled `.class` output) as well as
     *  jars, and no `.dex` files. */
    val interpretClasses: Boolean = false,
    /**
     * The screen size in dp the resources resolve under: the previewed device frame, turned or widened by the
     * previewed file's own folder qualifiers (see [dev.ide.preview.ResourceQualifiers]). Drives
     * `Configuration.screenWidthDp`/`screenHeightDp`/`orientation`/`smallestScreenWidthDp`, which is what lets
     * a `-land`, `-port`, `-wNNNdp`, `-hNNNdp` or `-swNNNdp` variant be the one selected. Zero keeps the host
     * device's own screen size.
     */
    val screenWidthDp: Int = 0,
    val screenHeightDp: Int = 0,
    val smallestWidthDp: Int = 0,
    /** Layout direction the resources resolve under, for `-ldrtl` variants. */
    val rtl: Boolean = false,
    /** The drawn image's size relative to [widthPx] x [heightPx]; see [scaledPx]. Layout always runs at full size. */
    val renderScale: Float = 1f,
    /**
     * For a runtime that [reads source resources][RealViewRuntime.readsSourceResources] (no aapt2, no linked
     * table): the `res/` folders, lowest priority first (each library's, then the module's own), the live
     * buffer written to [layoutFile], and every package that has an `R` class (the app's and each library's).
     * Empty and null for the device runtime, which reads [resourcesAp].
     */
    val resourceDirs: List<Path> = emptyList(),
    val resourcePackages: List<String> = emptyList(),
    val layoutFile: Path? = null,
    /**
     * aapt2's `R.txt` from the project's last build, when it has been built. The project's compiled classes
     * hold those ids as constants, so a runtime that numbers resources itself must use the same numbers.
     */
    val builtResourceIds: Path? = null,
    /**
     * For a runtime that [inflates layout text][RealViewRuntime.inflatesRawLayouts]: the layout to inflate FROM ITS
     * TEXT (already rewritten for the preview: `tools:` stand-ins, data binding unwrapped) instead of by id from
     * [resourcesAp]. [resourcesAp] is then the last linked table, NOT relinked for this edit; everything but this
     * layout resolves against it. Null = inflate [layoutName] by id as before.
     */
    val rawLayoutText: String? = null,
    /**
     * The `res/` folders whose `values*` files declare attributes (formats, enum and flag values): aapt2 reads
     * those when it compiles a literal, and so does a runtime that [inflates layout text][RealViewRuntime.inflatesRawLayouts].
     * Sent with every request, so that runtime can read them ahead of the first raw one. [libraryAttrResourceDirs]
     * never change in place (exploded AARs: a runtime may key them by path); [attrResourceDirs] are the project's.
     */
    val attrResourceDirs: List<Path> = emptyList(),
    val libraryAttrResourceDirs: List<Path> = emptyList(),
) {
    /** Transient in-process callback for fine render stages ("Dexing"/"Inflating"/"Drawing"), for the status
     *  chip. NOT serialized across the `:preview` IPC — each side sets its own (the daemon forwards over the
     *  AIDL stage callback; the caller relays those onto this). */
    var stageListener: ((String) -> Unit)? = null

    companion object {
        /** The image size, in pixels, of a [px]-pixel frame drawn at [scale]; both ends of the IPC agree on it. */
        fun scaledPx(px: Int, scale: Float): Int =
            if (scale >= 1f || scale <= 0f) px.coerceAtLeast(1) else (px * scale).roundToInt().coerceAtLeast(1)
    }
}

/**
 * A real-view render result: the rendered image + measured pixel size, or an [error] (→ caller falls back to
 * owned rendering). On device the image is returned as a live [nativeBitmap] (an `android.graphics.Bitmap`,
 * held as `Any?` so the port stays android-free) for the same-process UI to wrap with no PNG round-trip;
 * [pngBytes] is the portable form (used when no native bitmap is available).
 */
class RealViewResult(
    val pngBytes: ByteArray?,
    val width: Int = 0,
    val height: Int = 0,
    val error: String? = null,
    val nativeBitmap: Any? = null,
    /** The image as [width] x [height] packed ARGB pixels (not premultiplied), row by row: the form a runtime
     *  with no platform bitmap and no image encoder to hand answers in. */
    val argb: IntArray? = null,
    /** The captured hierarchy of the real inflated view tree (class/id/bounds/attributes per node), or null
     *  when the runtime didn't snapshot it. Carried up to [dev.ide.preview.LayoutPreviewResult.viewTree] so
     *  the Preview view can show the hierarchy + a tap-to-inspect panel over the real-view render. */
    val viewTree: dev.ide.preview.PreviewViewNode? = null,
    /**
     * Views that rendered as a stand-in or failed mid-frame, as `className\tmessage`: a class that is not on the
     * classpath, a constructor that threw, an `onDraw` that threw or ran too long. The rest of the frame still
     * rendered; these explain the gaps.
     */
    val problems: List<String> = emptyList(),
)

/**
 * Platform seam (device-only) that renders a layout with the real Android framework + the project's real
 * libraries, returning a PNG. Parallel to [CustomViewRuntime]; the device impl lives in `ide-android`
 * (`dev.ide.preview.realview`). Returns null when no runtime is configured (→ the owned-rendering path).
 */
interface RealViewRuntime {
    fun render(request: RealViewRequest): RealViewResult?

    /**
     * True for a runtime that renders from the project's resource FOLDERS rather than from an aapt2-linked
     * table: the host then links nothing and sends [RealViewRequest.resourceDirs] instead of
     * [RealViewRequest.resourcesAp]. The device runtime reads the linked table, because the framework's own
     * `Resources` does; one driving layoutlib resolves source values itself.
     */
    val readsSourceResources: Boolean get() = false

    /**
     * True for a runtime that can inflate a layout from its text against an older linked table
     * ([RealViewRequest.rawLayoutText]): a layout-only edit then needs no aapt2 relink. Such a runtime answers a
     * request it cannot serve that way with an error starting [RAW_FALLBACK], and the host relinks and asks again.
     */
    val inflatesRawLayouts: Boolean get() = false

    companion object {
        /** Prefix of [RealViewResult.error] for "this raw-layout request needs the linked path instead". */
        const val RAW_FALLBACK = "raw-fallback:"

        val NONE: RealViewRuntime = object : RealViewRuntime {
            override fun render(request: RealViewRequest): RealViewResult? = null
        }
    }
}
