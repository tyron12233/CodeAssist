package dev.ide.preview.realview.hook

import android.content.res.Resources
import android.content.res.TypedArray
import android.os.Build
import android.util.TypedValue

/**
 * `obtainStyledAttributes` for a [RawLayoutParser], with libandroidfw's `ApplyStyle` precedence: the XML attribute,
 * else the `style=` bag, else the default style (`defStyleAttr`'s theme value, else `defStyleRes`), else the theme.
 *
 * Only the XML layers are new. The rest is the framework's own native resolution, asked with a null set:
 *  - `theme(null, attrs, defStyleAttr, defStyleRes)` = default style + theme;
 *  - `theme(null, attrs, 0, style)` = style bag + theme, taken for exactly the attributes the bag (with its
 *    parents) defines, which the framework lists itself (`AssetManager.getStyleAttributes`). That includes an
 *    item set to `@null`, which must hide the default style as `ApplyStyle` does.
 * Each layer's entries are copied into the first array's backing `mData`, the XML values are encoded from text on
 * top, and `mIndices` is rebuilt, so the array the view gets is an ordinary framework `TypedArray`.
 *
 * Views ask for the same styleable under the same style many times per inflation (Material widgets especially),
 * so the style layer is resolved once per (styleable array, style, theme) for this parser's life (one render).
 */
internal class RawStyler(private val res: Resources, private val parser: RawLayoutParser) {

    private val empty: Resources.Theme by lazy { res.newTheme() }

    /** The style layer of one (styleable, style, theme): which indices the bag defines, and their entries. */
    private class StyleLayer(val defined: BooleanArray, val entries: IntArray)
    private val layers = java.util.IdentityHashMap<IntArray, HashMap<Pair<Int, Resources.Theme>, StyleLayer>>()

    /** Attribute ids each style defines, parents included. */
    private val bagAttrs = HashMap<Int, Set<Int>?>()

    fun obtain(theme: Resources.Theme?, attrs: IntArray, defStyleAttr: Int, defStyleRes: Int): TypedArray {
        val out = if (theme != null) theme.obtainStyledAttributes(null, attrs, defStyleAttr, defStyleRes)
        else empty.obtainStyledAttributes(null, attrs, 0, 0).also { TA.setTheme(it, null) }
        val data = TA.data(out)
        val n = TA.entries

        val style = styleResource(theme)
        if (style != 0 && theme != null) {
            val layer = layers.getOrPut(attrs) { HashMap() }.getOrPut(style to theme) { styleLayer(theme, attrs, style) }
            for (i in attrs.indices) if (layer.defined[i]) System.arraycopy(layer.entries, i * n, data, i * n, n)
        }

        for (j in 0 until parser.attributeCount) {
            val attr = parser.getAttributeNameResource(j)
            if (attr == 0) continue
            val i = attrs.indexOf(attr)
            if (i < 0) continue
            write(data, i * n, parser.encoded(j), theme)
        }

        val indices = TA.indices(out)
        var count = 0
        for (i in attrs.indices) {
            val type = data[i * n + TA.TYPE]
            if (type != TypedValue.TYPE_NULL || data[i * n + TA.DATA] == TypedValue.DATA_NULL_EMPTY) indices[++count] = i
        }
        indices[0] = count
        // Always set, as the compiled path does: literal strings are read from it, and so is the "Binary XML file
        // line #N" an error about this element (a missing layout_width, say) is worded with.
        TA.setXml(out, parser.literals.parserAt(parser.lineNumber))
        return out
    }

    private fun styleLayer(theme: Resources.Theme, attrs: IntArray, style: Int): StyleLayer {
        val n = TA.entries
        val styled = theme.obtainStyledAttributes(null, attrs, 0, style)
        val entries = TA.data(styled).copyOf(attrs.size * n)
        val inBag = bagAttrs.getOrPut(style) { STYLE_ATTRIBUTES?.let { m -> runCatching { (m.invoke(res.assets, style) as IntArray?)?.toHashSet() }.getOrNull() } }
        val defined = if (inBag != null) BooleanArray(attrs.size) { attrs[it] in inBag } else {
            // Without the framework's list: a bag on an EMPTY theme shows what the bag itself defines (an `@null`
            // item reads as undefined there, so it does not hide the default style).
            val bag = empty.obtainStyledAttributes(null, attrs, 0, style)
            BooleanArray(attrs.size) { bag.hasValueOrEmpty(it) }.also { bag.recycle() }
        }
        styled.recycle()
        return StyleLayer(defined, entries)
    }

    private companion object {
        /** Hidden `AssetManager.getStyleAttributes(int)` (API 24+): the attribute ids a style bag defines. */
        val STYLE_ATTRIBUTES = runCatching {
            android.content.res.AssetManager::class.java.getDeclaredMethod("getStyleAttributes", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private fun styleResource(theme: Resources.Theme?): Int {
        val s = parser.styleAttribute
        if (s == 0 || !parser.styleIsAttr()) return s
        val tv = TypedValue()
        return if (theme != null && theme.resolveAttribute(s, tv, true) && tv.type == TypedValue.TYPE_REFERENCE) tv.data
        else if (theme != null && tv.resourceId != 0) tv.resourceId else 0
    }

    /** Writes one XML value at [at]; true when it is a pooled literal string. */
    private fun write(data: IntArray, at: Int, value: Encoded, theme: Resources.Theme?): Boolean {
        java.util.Arrays.fill(data, at, at + TA.entries, 0)
        when (value) {
            is Encoded.Null -> {
                data[at + TA.TYPE] = TypedValue.TYPE_NULL
                data[at + TA.DATA] = if (value.empty) TypedValue.DATA_NULL_EMPTY else TypedValue.DATA_NULL_UNDEFINED
                data[at + TA.COOKIE] = -1
            }
            is Encoded.Literal -> {
                data[at + TA.TYPE] = value.type
                data[at + TA.DATA] = value.data
                data[at + TA.COOKIE] = -1
            }
            is Encoded.Str -> {
                data[at + TA.TYPE] = TypedValue.TYPE_STRING
                data[at + TA.DATA] = parser.literals.indexOf(value.text)
                data[at + TA.COOKIE] = -1
                return true
            }
            is Encoded.Ref -> {
                val tv = TypedValue()
                val resolved = runCatching { res.getValue(value.id, tv, true) }.isSuccess
                if (resolved && tv.type != TypedValue.TYPE_NULL) put(data, at, tv)
                else {
                    // A bag (style, array, plurals...): ApplyStyle leaves the reference unresolved.
                    data[at + TA.TYPE] = TypedValue.TYPE_REFERENCE
                    data[at + TA.DATA] = value.id
                    data[at + TA.COOKIE] = -1
                    data[at + TA.RESOURCE_ID] = value.id
                }
            }
            is Encoded.AttrRef -> {
                val tv = TypedValue()
                if (theme != null && theme.resolveAttribute(value.id, tv, true)) put(data, at, tv)
                else {
                    data[at + TA.TYPE] = TypedValue.TYPE_ATTRIBUTE
                    data[at + TA.DATA] = value.id
                    data[at + TA.COOKIE] = -1
                }
            }
            is Encoded.Missing -> {
                data[at + TA.TYPE] = TypedValue.TYPE_NULL
                data[at + TA.COOKIE] = -1
            }
        }
        return false
    }

    private fun put(data: IntArray, at: Int, tv: TypedValue) {
        data[at + TA.TYPE] = tv.type
        data[at + TA.DATA] = tv.data
        data[at + TA.COOKIE] = tv.assetCookie
        data[at + TA.RESOURCE_ID] = if (tv.resourceId != 0) tv.resourceId else if (tv.type == TypedValue.TYPE_REFERENCE) tv.data else 0
        data[at + TA.CONFIGS] = TA.configToNative(tv.changingConfigurations)
        data[at + TA.DENSITY] = tv.density
    }
}

/** `TypedArray`'s package-private storage, reached by reflection (hidden API exemption from [ArtHooks]). */
internal object TA {
    private val cls = TypedArray::class.java
    private fun constant(name: String, fallback: Int): Int =
        runCatching { cls.getDeclaredField(name).apply { isAccessible = true }.getInt(null) }.getOrDefault(fallback)

    val entries = constant("STYLE_NUM_ENTRIES", if (Build.VERSION.SDK_INT >= 29) 7 else 6)
    val TYPE = constant("STYLE_TYPE", 0)
    val DATA = constant("STYLE_DATA", 1)
    val COOKIE = constant("STYLE_ASSET_COOKIE", 2)
    val RESOURCE_ID = constant("STYLE_RESOURCE_ID", 3)
    val CONFIGS = constant("STYLE_CHANGING_CONFIGURATIONS", 4)
    val DENSITY = constant("STYLE_DENSITY", 5)

    private val mData = cls.getDeclaredField("mData").apply { isAccessible = true }
    private val mIndices = cls.getDeclaredField("mIndices").apply { isAccessible = true }
    private val mXml = cls.getDeclaredField("mXml").apply { isAccessible = true }
    private val mTheme = cls.getDeclaredField("mTheme").apply { isAccessible = true }
    private val javaToNative = runCatching {
        Class.forName("android.content.pm.ActivityInfo").getDeclaredMethod("activityInfoConfigJavaToNative", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
    }.getOrNull()

    fun data(a: TypedArray) = mData.get(a) as IntArray
    fun indices(a: TypedArray) = mIndices.get(a) as IntArray
    fun setXml(a: TypedArray, parser: Any?) = mXml.set(a, parser)
    fun setTheme(a: TypedArray, theme: Resources.Theme?) = mTheme.set(a, theme)
    fun configToNative(java: Int): Int = if (java == 0) 0 else runCatching { javaToNative?.invoke(null, java) as Int }.getOrDefault(0)
}
