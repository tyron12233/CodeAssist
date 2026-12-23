package dev.ide.preview.realview

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.util.DisplayMetrics
import android.view.LayoutInflater
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Builds a real [Context]/[Resources] over the build's aapt2-linked `resources.ap_`, so the framework's real
 * `LayoutInflater` + real views resolve `@`/`?attr`/styleables against the project's actual resource table.
 *
 * Two strategies (per the plan): on API ≥ 30 the public `ResourcesLoader` augments a configuration context's
 * resources with the linked apk (no hidden APIs); below 30 it falls back to a fresh `AssetManager` +
 * reflective `addAssetPath` (greylisted on Android 9 and 10, so allowed without any exemption). The returned [PreviewContext] must be
 * [close]d after rendering to release the loader / file descriptor.
 */
internal object ResourceContextFactory {

    class PreviewContext(val context: Context, private val cleanup: () -> Unit) : AutoCloseable {
        override fun close() {
            runCatching { cleanup() }
        }
    }

    fun create(
        appContext: Context,
        resourcesAp: File,
        classLoader: ClassLoader,
        packageName: String,
        themeName: String?,
        density: Float,
        night: Boolean,
        /** When set, installed as the returned context's `LayoutInflater` factory (via
         *  `getSystemService(LAYOUT_INFLATER_SERVICE)`), so the framework inflater instantiates non-framework
         *  tags through it — the interpret path's VM view factory. Null keeps the default class-loading inflater. */
        inflaterFactory: LayoutInflater.Factory2? = null,
        /** The previewed screen size in dp (see [dev.ide.preview.impl.RealViewRequest.screenWidthDp]); zero
         *  keeps the host device's own size. */
        screenWidthDp: Int = 0,
        screenHeightDp: Int = 0,
        smallestWidthDp: Int = 0,
        rtl: Boolean = false,
    ): PreviewContext {
        val config = Configuration(appContext.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            // The REQUESTED device-frame density, not the host device's — dp→px, `@dimen` and `-*dpi`
            // qualifiers must resolve at the previewed frame's scale. Both strategies honor it: the
            // configuration-context path via createConfigurationContext, the AssetManager path via the
            // Resources constructor's updateConfiguration (which rebuilds DisplayMetrics from densityDpi).
            densityDpi = (density * DisplayMetrics.DENSITY_DEFAULT).roundToInt()
            // The previewed FRAME's screen size, not the host device's. Resources are resolved by name, so
            // these are the fields that decide whether a `-land`, `-port` or size-qualified variant is the
            // one selected; inheriting the host's would render the unqualified variant of every layout no
            // matter which folder the previewed file sits in.
            if (screenWidthDp > 0 && screenHeightDp > 0) {
                this.screenWidthDp = screenWidthDp
                this.screenHeightDp = screenHeightDp
                smallestScreenWidthDp =
                    if (smallestWidthDp > 0) smallestWidthDp else min(screenWidthDp, screenHeightDp)
                orientation =
                    if (screenWidthDp > screenHeightDp) Configuration.ORIENTATION_LANDSCAPE
                    else Configuration.ORIENTATION_PORTRAIT
                screenLayout = (screenLayout and Configuration.SCREENLAYOUT_SIZE_MASK.inv()) or
                    sizeBucket(smallestScreenWidthDp)
            }
            screenLayout = (screenLayout and Configuration.SCREENLAYOUT_LAYOUTDIR_MASK.inv()) or
                (if (rtl) Configuration.SCREENLAYOUT_LAYOUTDIR_RTL else Configuration.SCREENLAYOUT_LAYOUTDIR_LTR)
        }
        // Build an ISOLATED Resources/AssetManager over the project's `resources.ap_` so the project arsc is its
        // OWN package at id 0x7f and `getIdentifier(name, type, projectPackage)` resolves. The public
        // `ResourcesLoader` path (`addLoaders`) augments the IDE APP's own Resources, where 0x7f already belongs
        // to the host (`com.tyron.code`); the project package then collides with the host's and getIdentifier
        // returns 0 (every project layout reads as "not found"). So the isolated `addAssetPath` path is primary;
        // `ResourcesLoader` is kept only as a fallback for when the hidden-API path is unavailable (API ≥ 30).
        return runCatching {
            viaAddAssetPath(appContext, resourcesAp, classLoader, packageName, themeName, config, inflaterFactory)
        }.getOrElse { e ->
            if (Build.VERSION.SDK_INT >= 30) viaResourcesLoader(appContext, resourcesAp, classLoader, packageName, themeName, config, inflaterFactory)
            else throw e
        }
    }

    /** The `SCREENLAYOUT_SIZE_*` bucket a smallest-width belongs to, as the framework derives it, so the
     *  legacy `-small`/`-normal`/`-large`/`-xlarge` folders resolve consistently with the dp size. */
    private fun sizeBucket(smallestWidthDp: Int): Int = when {
        smallestWidthDp >= 720 -> Configuration.SCREENLAYOUT_SIZE_XLARGE
        smallestWidthDp >= 480 -> Configuration.SCREENLAYOUT_SIZE_LARGE
        smallestWidthDp >= 320 -> Configuration.SCREENLAYOUT_SIZE_NORMAL
        else -> Configuration.SCREENLAYOUT_SIZE_SMALL
    }

    /** API 30+: public `ResourcesLoader`. Augments a configuration-context's resources with the linked apk, and
     *  removes the loader on close so the host app's resources are left untouched. */
    private fun viaResourcesLoader(
        appContext: Context, resourcesAp: File, classLoader: ClassLoader,
        packageName: String, themeName: String?, config: Configuration,
        inflaterFactory: LayoutInflater.Factory2?,
    ): PreviewContext {
        val loader = android.content.res.loader.ResourcesLoader()
        val pfd = ParcelFileDescriptor.open(resourcesAp, ParcelFileDescriptor.MODE_READ_ONLY)
        val provider = android.content.res.loader.ResourcesProvider.loadFromApk(pfd)
        loader.addProvider(provider)
        val base = appContext.createConfigurationContext(config)
        base.resources.addLoaders(loader)
        val ctx = wrap(base, base.resources, classLoader, packageName, themeName, inflaterFactory)
        return PreviewContext(ctx) {
            runCatching { base.resources.removeLoaders(loader) }
            runCatching { provider.close() }
            runCatching { pfd.close() }
        }
    }

    /** Pre-30 fallback: a fresh [AssetManager] (auto-includes the framework) + reflective `addAssetPath`. */
    private fun viaAddAssetPath(
        appContext: Context, resourcesAp: File, classLoader: ClassLoader,
        packageName: String, themeName: String?, config: Configuration,
        inflaterFactory: LayoutInflater.Factory2?,
    ): PreviewContext {
        val assets = AssetManager::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        val link = uniqueLink(appContext, resourcesAp)
        AssetManager::class.java.getMethod("addAssetPath", String::class.java).invoke(assets, (link ?: resourcesAp).absolutePath)
        @Suppress("DEPRECATION")
        val resources = Resources(assets, DisplayMetrics().apply { setTo(appContext.resources.displayMetrics) }, config)
        val ctx = wrap(appContext, resources, classLoader, packageName, themeName, inflaterFactory)
        return PreviewContext(ctx) {
            runCatching { (assets as? AutoCloseable)?.close() }
            link?.delete()
        }
    }

    private val linkCount = AtomicInteger()

    /**
     * A symlink to [resourcesAp] under a name no earlier context used, or null when none can be made. The framework
     * caches opened APKs by path, and every relink of a layout replaces the file at one path: whether the new
     * content is seen then rests on how the device decides a cached APK is out of date.
     */
    private fun uniqueLink(appContext: Context, resourcesAp: File): File? = runCatching {
        val dir = File(appContext.cacheDir, "preview-tables").apply { mkdirs() }
        val n = linkCount.getAndIncrement()
        // Links a killed process left behind; another live process of the app may still use its own.
        if (n == 0) dir.listFiles()?.forEach { f ->
            val pid = f.name.substringBefore('-')
            if (pid == Process.myPid().toString() || !File("/proc/$pid").exists()) f.delete()
        }
        File(dir, "${Process.myPid()}-$n.ap_").also { Os.symlink(resourcesAp.absolutePath, it.path) }
    }.getOrNull()

    /** A context whose resources/assets/classLoader are ours and whose theme is the project's activity theme. If
     *  [inflaterFactory] is set, `LAYOUT_INFLATER_SERVICE` yields a cloned inflater carrying it, so the
     *  framework instantiates non-framework tags through the factory rather than by class loading. */
    private fun wrap(
        base: Context, resources: Resources, cl: ClassLoader, pkg: String, themeName: String?,
        inflaterFactory: LayoutInflater.Factory2?,
    ): Context = object : ContextWrapper(base) {
        private val themeRef: Resources.Theme by lazy {
            resources.newTheme().apply {
                val id = PreviewThemes.resolve(resources, pkg, themeName)
                if (id != 0) applyStyle(id, true)
            }
        }
        // A single inflater instance per context (LayoutInflater.setFactory2 throws if called twice), cloned
        // into this wrapper so inflated views get our Resources, with the VM factory installed. cloneInContext
        // copies the base inflater's factory (if any), and setFactory2 then throws — so build it defensively;
        // a null result falls back to the default inflater (interpreted views won't be created, surfaced by the
        // render's error path).
        private val inflaterRef: LayoutInflater? by lazy {
            inflaterFactory?.let { f ->
                runCatching {
                    LayoutInflater.from(base).cloneInContext(this).apply { factory2 = f }
                }.onFailure {
                    dev.ide.platform.log.Log.logger("ide.preview")
                        .warn("preview inflater factory not installed: ${it.javaClass.simpleName}: ${it.message}")
                }.getOrNull()
            }
        }
        override fun getResources(): Resources = resources
        // The PROJECT's package, as layoutlib's context reports it, not the IDE's: views resolve names against
        // it (`getIdentifier(name, "id", getPackageName())`). ConstraintLayout's helpers (Barrier, Group, Flow)
        // find their `constraint_referenced_ids` that way, and with the IDE's package every lookup missed.
        override fun getPackageName(): String = pkg
        override fun getAssets(): AssetManager = resources.assets
        override fun getClassLoader(): ClassLoader = cl
        override fun getTheme(): Resources.Theme = themeRef
        override fun getSystemService(name: String): Any? =
            if (name == LAYOUT_INFLATER_SERVICE) inflaterRef ?: super.getSystemService(name)
            else super.getSystemService(name)
    }
}

/**
 * Resolves the style id the preview renders under. The manifest theme is preferred — a project style, or an
 * `android:`-prefixed framework style (from `@android:style/…`). When it can't be resolved (no manifest theme,
 * a placeholder, or a name the linked arsc doesn't carry), fall back to a Material/AppCompat day-night theme
 * the project's merged resources actually contain — inflating a Material/AppCompat widget under a bare theme
 * throws its theme-enforcement error and the whole render drops to owned rendering — then to the framework's
 * DeviceDefault as the last resort.
 */
internal object PreviewThemes {

    /** Ordered by generation; presence in the merged arsc implies the matching library is a dependency. */
    private val FALLBACKS = listOf(
        "Theme.Material3.DayNight.NoActionBar",
        "Theme.MaterialComponents.DayNight.NoActionBar",
        "Theme.AppCompat.DayNight.NoActionBar",
    )

    fun resolve(resources: Resources, pkg: String, themeName: String?): Int {
        themeName?.substringAfterLast('/')?.let { raw ->
            val (themePkg, name) =
                if (raw.startsWith("android:")) "android" to raw.removePrefix("android:") else pkg to raw
            resources.getIdentifier(name, "style", themePkg).takeIf { it != 0 }?.let { return it }
        }
        for (name in FALLBACKS) {
            resources.getIdentifier(name, "style", pkg).takeIf { it != 0 }?.let { return it }
        }
        return resources.getIdentifier("Theme.DeviceDefault.DayNight", "style", "android")
            .takeIf { it != 0 }
            ?: resources.getIdentifier("Theme.DeviceDefault", "style", "android")
    }
}
