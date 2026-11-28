package dev.ide.preview.realview.hook

import android.content.Context
import android.content.res.Resources
import android.util.AttributeSet
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup

/**
 * Lets the device's own framework inflate a layout from its XML TEXT.
 *
 * Every view and layout-params constructor reads its attributes through `Theme.obtainStyledAttributes`, whose
 * implementation casts the `AttributeSet` to the compiled `XmlBlock.Parser`. These hooks put [RawStyler] in front of
 * that for a [RawLayoutParser] and leave every other call untouched:
 *  - `Resources.Theme.obtainStyledAttributes(AttributeSet, int[], int, int)`;
 *  - `ResourcesImpl.ThemeImpl.obtainStyledAttributes(...)`, which the first one calls, in case ART compiled the
 *    first one INTO its callers (then only this one is reached);
 *  - `Resources.obtainAttributes(AttributeSet, int[])`, the theme-less variant.
 */
object RawResourceHooks {

    private const val TAG = "RawResourceHooks"

    @Volatile private var installed: List<ArtHooks.Hook>? = null
    @Volatile var failure: String? = null
        private set

    /** The installed hooks (for hit counts), empty before [install]. */
    val hooks: List<ArtHooks.Hook> get() = installed.orEmpty()

    /** Installs the hooks once per process. Null on success, else why raw inflation is unavailable. */
    @Synchronized
    fun install(): String? {
        if (installed != null) return null
        failure?.let { return it }
        if (!ArtHooks.available()) return (ArtHooks.failure ?: "ART hooks unavailable").also { failure = it }
        val result = runCatching {
            val theme = Resources.Theme::class.java.getDeclaredMethod(
                "obtainStyledAttributes", AttributeSet::class.java, IntArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            )
            val themeImpl = Class.forName("android.content.res.ResourcesImpl\$ThemeImpl").getDeclaredMethod(
                "obtainStyledAttributes", Resources.Theme::class.java, AttributeSet::class.java, IntArray::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            )
            val obtainAttributes = Resources::class.java.getDeclaredMethod("obtainAttributes", AttributeSet::class.java, IntArray::class.java)

            val hooks = ArrayList<ArtHooks.Hook>()
            ArtHooks.hook(theme) { self, args, original ->
                val set = args[0] as? RawLayoutParser
                if (set == null) original.call(*args)
                else set.styler.obtain(self as Resources.Theme, args[1] as IntArray, args[2] as Int, args[3] as Int)
            }?.let { hooks += it } ?: error("could not hook Theme.obtainStyledAttributes")
            ArtHooks.hook(themeImpl) { _, args, original ->
                val set = args[1] as? RawLayoutParser
                if (set == null) original.call(*args)
                else set.styler.obtain(args[0] as Resources.Theme, args[2] as IntArray, args[3] as Int, args[4] as Int)
            }?.let { hooks += it } ?: error("could not hook ThemeImpl.obtainStyledAttributes")
            ArtHooks.hook(obtainAttributes) { _, args, original ->
                val set = args[0] as? RawLayoutParser
                if (set == null) original.call(*args) else set.styler.obtain(null, args[1] as IntArray, 0, 0)
            }?.let { hooks += it } ?: error("could not hook Resources.obtainAttributes")

            // Callers ART may have compiled Theme.obtainStyledAttributes into: run them uninlined.
            for (m in Context::class.java.declaredMethods) if (m.name == "obtainStyledAttributes") ArtHooks.deoptimize(m)
            hooks
        }
        return result.fold(
            onSuccess = { installed = it; null },
            onFailure = { t ->
                Log.w(TAG, "raw inflation hooks failed", t)
                ("${t.javaClass.simpleName}: ${t.message}").also { failure = it }
            },
        )
    }

    /**
     * Inflates [xml] with [context]'s inflater (so its factories, theme and resources apply). [packageName] is the
     * package unqualified references (`@string/x`, `app:` attributes) resolve in.
     */
    fun inflate(
        context: Context,
        xml: String,
        attrs: AttrTable,
        root: ViewGroup? = null,
        attachToRoot: Boolean = false,
        packageName: String = context.packageName,
    ): Inflated {
        install()?.let { throw IllegalStateException("raw inflation unavailable: $it") }
        val parser = RawLayoutParser(xml, context.resources, packageName, attrs)
        val view = LayoutInflater.from(context).inflate(parser, root, attachToRoot)
        return Inflated(view, parser.missing.toList())
    }

    class Inflated(val view: View, val missing: List<String>)
}
