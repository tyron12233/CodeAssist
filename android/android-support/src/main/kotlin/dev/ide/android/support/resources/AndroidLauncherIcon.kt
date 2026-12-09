package dev.ide.android.support.resources

import dev.ide.android.support.preview.DrawablePreview
import dev.ide.android.support.preview.DrawablePreviewParser
import dev.ide.android.support.preview.DrawableResolver
import dev.ide.android.support.preview.ResourceDrawableResolver
import java.nio.file.Path
import kotlin.io.path.readText

/** A resolved launcher icon: either a raster image file, or a render-ready drawable model (vector/layers). */
sealed interface LauncherIcon {
    /** A bitmap file (PNG/WebP/…) the host decodes and draws. */
    data class Raster(val path: Path) : LauncherIcon

    /** A parsed drawable (vector / layer-list / adaptive-icon) the host renders on a canvas. */
    data class Drawable(val preview: DrawablePreview) : LauncherIcon
}

/**
 * Resolves an Android module's launcher icon for previewing (e.g. in the project picker), from the manifest's
 * `android:icon`/`android:roundIcon` references and the module's own `res/` roots.
 *
 * Prefers the **densest raster** when one exists (the actual launcher appearance, and what modern projects
 * ship as the adaptive-icon's pre-26 fallback); otherwise parses the **drawable XML** (a `<vector>`,
 * `<layer-list>`, or `<adaptive-icon>`, which is how the default templates ship their icon, vector-only) into
 * a render-ready model. Framework refs (`@android:…`) are skipped; falls back to the conventional
 * `ic_launcher` name when the manifest has no usable reference.
 */
object AndroidLauncherIcon {

    /** The launcher icon for [resRoots], resolving [iconRef] then [roundIconRef] then `ic_launcher`, or null. */
    fun locate(resRoots: List<Path>, iconRef: String?, roundIconRef: String?): LauncherIcon? {
        if (resRoots.isEmpty()) return null
        val repo = runCatching { ResourceModel.DEFAULT.parse(resRoots) }.getOrNull() ?: return null
        if (repo.isEmpty()) return null
        val resolver = ResourceDrawableResolver.of(repo)

        val candidates = listOfNotNull(iconRef?.let(::parseRef), roundIconRef?.let(::parseRef))
            .ifEmpty { listOf(ResourceType.MIPMAP to "ic_launcher", ResourceType.DRAWABLE to "ic_launcher") }
        for ((type, name) in candidates) {
            resolveOne(repo, resolver, type, name)?.let { return it }
        }
        return null
    }

    private fun resolveOne(
        repo: ResourceRepository,
        resolver: DrawableResolver,
        type: ResourceType,
        name: String,
    ): LauncherIcon? {
        val other = if (type == ResourceType.MIPMAP) ResourceType.DRAWABLE else ResourceType.MIPMAP
        val defs = repo.definitions(type, name) + repo.definitions(other, name)
        if (defs.isEmpty()) return null

        // 1) The densest raster, if any (a launcher icon's true rendered appearance).
        defs.filter { it.source?.isRaster() == true }
            .maxByOrNull { densityRank(it.qualifier) }
            ?.source
            ?.let { return LauncherIcon.Raster(it) }

        // 2) Otherwise an XML drawable. An `<adaptive-icon>` wins over anything else that parses: it is what
        //    a launcher draws on API 26+, and a project that has one normally also ships the pre-26
        //    `<layer-list>` fallback under the same name, so without a preference which of the two is
        //    resolved comes down to the order the resource folders happened to be parsed in.
        var fallback: DrawablePreview? = null
        for (def in defs) {
            val src = def.source ?: continue
            if (src.isRaster()) continue
            val text = runCatching { src.readText() }.getOrNull() ?: continue
            val preview = DrawablePreviewParser.parse(text, resolver)
            if (preview is DrawablePreview.Unsupported) continue
            if (preview is DrawablePreview.Layers && preview.adaptive) return LauncherIcon.Drawable(preview)
            if (fallback == null) fallback = preview
        }
        return fallback?.let { LauncherIcon.Drawable(it) }
    }

    /**
     * Whether the launcher still draws the new-project template's robot, the icon the store rejects as "no icon
     * of its own". Resolved the way a launcher does, not by file name: the first of [iconRef] / [roundIconRef] /
     * `ic_launcher` that exists, then its `<adaptive-icon>` foreground (or a layer-list's top layer), then every
     * file that foreground name resolves to. Only true when each of those files is the template's vector.
     *
     * A project can keep the template's foreground file around and still have its own icon: an adaptive icon
     * pointing at another drawable, a foreground-less adaptive icon, or a raster under the same name in another
     * folder (`drawable-nodpi/ic_launcher_foreground.png`). Each of those is "its own". Checked against every
     * approved store submission: no approved project with its own icon matches.
     */
    fun usesTemplateIcon(resRoots: List<Path>, iconRef: String?, roundIconRef: String?): Boolean {
        if (resRoots.isEmpty()) return false
        val repo = runCatching { ResourceModel.DEFAULT.parse(resRoots) }.getOrNull() ?: return false
        if (repo.isEmpty()) return false
        val refs = listOfNotNull(iconRef, roundIconRef)
        val candidates = if (refs.isEmpty()) {
            listOf(ResourceType.MIPMAP to "ic_launcher", ResourceType.DRAWABLE to "ic_launcher")
        } else {
            // A framework or otherwise unparsable reference is not the template's icon.
            refs.map { parseRef(it) ?: return false }
        }
        val defs = candidates.asSequence().map { (type, name) -> iconDefs(repo, type, name) }
            .firstOrNull { it.isNotEmpty() } ?: return false
        if (defs.any { it.source?.isRaster() != false }) return false

        val texts = defs.mapNotNull { d -> d.source?.let { runCatching { it.readText() }.getOrNull() } }
        val adaptive = texts.firstOrNull { "<adaptive-icon" in it }
        val foreground = if (adaptive != null) {
            FOREGROUND_REF.find(adaptive)?.groupValues?.get(1)
        } else {
            texts.firstOrNull()?.let { t -> DRAWABLE_REF.findAll(t).lastOrNull()?.groupValues?.get(1) }
        } ?: return false

        val layer = iconDefs(repo, ResourceType.DRAWABLE, foreground)
        if (layer.isEmpty() || layer.any { it.source?.isRaster() != false }) return false
        val template = normalized(dev.ide.android.support.templates.AndroidAppAssets.defaultLauncherForeground)
        return layer.all { d -> d.source?.let { runCatching { normalized(it.readText()) }.getOrNull() } == template }
    }

    private fun iconDefs(repo: ResourceRepository, type: ResourceType, name: String) =
        repo.definitions(type, name) + repo.definitions(if (type == ResourceType.MIPMAP) ResourceType.DRAWABLE else ResourceType.MIPMAP, name)

    private fun normalized(xml: String): String = xml.filterNot { it.isWhitespace() }

    private val FOREGROUND_REF = Regex("""<foreground\b[^>]*android:drawable\s*=\s*"@(?:drawable|mipmap)/(\w+)"""")
    private val DRAWABLE_REF = Regex("""android:drawable\s*=\s*"@(?:drawable|mipmap)/(\w+)"""")

    /** `@mipmap/ic_launcher` → MIPMAP to `ic_launcher`; null for framework refs or non-resource strings. */
    private fun parseRef(ref: String): Pair<ResourceType, String>? {
        val r = ref.trim()
        if (!r.startsWith("@") || r.contains(':')) return null // skip "@android:..." framework references
        val body = r.removePrefix("@")
        val type = ResourceType.fromFolder(body.substringBefore('/', "")) ?: return null
        val name = body.substringAfter('/', "").ifEmpty { return null }
        return type to name
    }

    private fun Path.isRaster(): Boolean = !toString().endsWith(".xml", ignoreCase = true)

    /** Prefer denser buckets for a crisp icon (xxxhdpi → … → unqualified); `anydpi`/`nodpi` rank lowest. */
    private fun densityRank(qualifier: String): Int = when {
        qualifier.contains("xxxhdpi") -> 6
        qualifier.contains("xxhdpi") -> 5
        qualifier.contains("xhdpi") -> 4
        qualifier.contains("hdpi") -> 3
        qualifier.contains("mdpi") -> 2
        qualifier.contains("ldpi") -> 1
        else -> 0
    }
}
