package dev.ide.android.spike

import android.content.Context
import android.content.res.Resources
import android.content.res.TypedArray
import android.content.res.XmlResourceParser
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ide.preview.realview.hook.ArtHooks
import dev.ide.preview.realview.hook.AttrTable
import dev.ide.preview.realview.hook.RawLayoutParser
import dev.ide.preview.realview.hook.RawResourceHooks
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

/**
 * Raw-XML inflation through ART hooks on the device's own framework (no aapt2 for the layout).
 *
 * The same layout (`src/androidTest/res/layout/raw_hook_spike.xml`) is read twice: compiled by aapt2 into the test
 * APK, and from its text by [RawLayoutParser] with `obtainStyledAttributes` hooked ([RawResourceHooks]). Two checks:
 *  1. ATTRIBUTE level: at every element, for the styleables its view reads, the compiled parser and the raw one go
 *     through `theme.obtainStyledAttributes` and the resulting arrays are compared index by index.
 *  2. VIEW level: both are inflated, measured and laid out at the same size, and the trees are compared.
 * It also logs which hooks were actually reached (an inlined `Theme.obtainStyledAttributes` would show 0 hits there
 * and all hits on `ThemeImpl`) and the raw/compiled inflate times.
 *
 *     ./gradlew :ide-android:connectedDebugAndroidTest \
 *       -Pandroid.testInstrumentationRunnerArguments.class=dev.ide.android.spike.RawLayoutHookSpike
 *     adb logcat -d -s RawHook PreviewHook RawResourceHooks
 */
@RunWith(AndroidJUnit4::class)
class RawLayoutHookSpike {

    private fun log(m: String) { Log.i("RawHook", m); println(m) }

    private val failures = ArrayList<String>()
    private fun check(ok: Boolean, what: String) { if (!ok) { failures += what; log("  FAIL $what") } }

    @Test
    fun rawInflationMatchesCompiled() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val testCtx = inst.context
        val ctx = ContextThemeWrapper(testCtx, android.R.style.Theme_Material_Light)
        log("=== API ${Build.VERSION.SDK_INT} ${Build.MODEL} abi=${Build.SUPPORTED_ABIS.first()}")

        val reason = RawResourceHooks.install()
        log("hooks: ${reason ?: "installed"}${ArtHooks.failure?.let { " ($it)" } ?: ""}")
        assertTrue("raw inflation hooks: $reason", reason == null)

        val xml = testCtx.assets.open("rawhook/raw_hook_spike.xml").bufferedReader().readText()
        val attrs = testCtx.assets.open("rawhook/attrs-android.xml").use { AttrTable.parse(it, "android") }
        val layoutId = testCtx.resources.getIdentifier("raw_hook_spike", "layout", testCtx.packageName)
        check(layoutId != 0, "compiled layout id")

        compareAttributes(ctx, xml, attrs, layoutId)
        inst.runOnMainSync { compareViews(ctx, xml, attrs, layoutId) }

        log("hook hits: " + RawResourceHooks.hooks.joinToString { "${it.target.declaringClass.simpleName}.${it.target.name}=${it.hits}" })
        log("=== ${if (failures.isEmpty()) "ALL MATCH" else "${failures.size} MISMATCHES"}")
        assertTrue("raw vs compiled:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    // ------------------------------------------------------------------ 1. attribute level

    /** The internal styleable arrays each tag's view reads, and the default style attribute it passes. */
    private fun styleablesFor(tag: String): Pair<List<String>, Int> {
        val view = listOf("View", "ViewGroup_Layout", "ViewGroup_MarginLayout", "LinearLayout_Layout", "FrameLayout_Layout")
        return when (tag) {
            "LinearLayout" -> (view + "LinearLayout") to 0
            "FrameLayout" -> (view + "FrameLayout") to 0
            "TextView" -> (view + listOf("TextView", "TextViewAppearance")) to android.R.attr.textViewStyle
            "Button" -> (view + listOf("TextView", "TextViewAppearance")) to android.R.attr.buttonStyle
            "EditText" -> (view + listOf("TextView", "TextViewAppearance")) to android.R.attr.editTextStyle
            "CheckBox" -> (view + listOf("TextView", "CompoundButton")) to android.R.attr.checkboxStyle
            "Switch" -> (view + listOf("TextView", "CompoundButton", "Switch")) to android.R.attr.switchStyle
            "ImageView" -> (view + "ImageView") to 0
            "ProgressBar" -> (view + "ProgressBar") to android.R.attr.progressBarStyle
            else -> view to 0
        }
    }

    private val internalStyleable by lazy { Class.forName("com.android.internal.R\$styleable") }
    private fun styleable(name: String): IntArray? =
        runCatching { internalStyleable.getField(name).get(null) as IntArray }.getOrNull()

    private fun compareAttributes(ctx: Context, xml: String, attrs: AttrTable, layoutId: Int) {
        val theme = ctx.theme
        val res = ctx.resources
        val compiled: XmlResourceParser = res.getLayout(layoutId)
        val raw = RawLayoutParser(xml, res, ctx.packageName, attrs)
        var elements = 0
        var compared = 0
        while (true) {
            val c = nextStart(compiled)
            val r = nextStart(raw)
            if (c == null || r == null) { check(c == r, "element streams differ in length"); break }
            check(c == r, "tag $c vs $r")
            elements++
            val (names, defAttr) = styleablesFor(c)
            for (name in names) {
                val arr = styleable(name) ?: continue
                val a = theme.obtainStyledAttributes(compiled as AttributeSet, arr, defAttr, 0)
                val b = theme.obtainStyledAttributes(raw as AttributeSet, arr, defAttr, 0)
                for (i in arr.indices) {
                    compared++
                    val diff = diff(a, b, i)
                    if (diff != null) check(false, "<$c id=${raw.getAttributeValue(ANDROID, "id")}> $name.${res.safeName(arr[i])}: $diff")
                }
                check(a.indexCount == b.indexCount, "<$c> $name index count ${a.indexCount} vs ${b.indexCount}")
                a.recycle(); b.recycle()
            }
            check(raw.getStyleAttribute() == compiled.styleAttribute, "<$c> style ${compiled.styleAttribute} vs ${raw.getStyleAttribute()}")
            check(raw.getIdAttributeResourceValue(0) == compiled.getIdAttributeResourceValue(0), "<$c> id resource")
        }
        compiled.close()
        log("attributes: $elements elements, $compared values compared; unresolved=${raw.missing}")
    }

    private fun nextStart(p: XmlPullParser): String? {
        while (true) {
            when (p.next()) {
                XmlPullParser.START_TAG -> return p.name
                XmlPullParser.END_DOCUMENT -> return null
            }
        }
    }

    /** Null when index [i] of the two arrays is the same value as a view would read it. */
    private fun diff(a: TypedArray, b: TypedArray, i: Int): String? {
        val va = a.peekValue(i)
        val vb = b.peekValue(i)
        if (va == null || vb == null) return if (va == null && vb == null) null else "present ${va != null} vs ${vb != null} (${show(va)} vs ${show(vb)})"
        if (va.type != vb.type) return "type ${show(va)} vs ${show(vb)}"
        if (va.type == TypedValue.TYPE_STRING) {
            return if (va.string?.toString() == vb.string?.toString() && va.resourceId == vb.resourceId) null else "string ${show(va)} vs ${show(vb)}"
        }
        if (va.data != vb.data) return "data ${show(va)} vs ${show(vb)}"
        if (va.resourceId != vb.resourceId) return "resourceId ${show(va)} vs ${show(vb)}"
        return null
    }

    private fun show(v: TypedValue?) = v?.let { "[type=0x${Integer.toHexString(it.type)} data=0x${Integer.toHexString(it.data)} res=0x${Integer.toHexString(it.resourceId)} str=${it.string}]" } ?: "-"

    private fun Resources.safeName(id: Int) = runCatching { getResourceEntryName(id) }.getOrDefault("0x" + Integer.toHexString(id))

    // ------------------------------------------------------------------ 2. view level

    private fun compareViews(ctx: Context, xml: String, attrs: AttrTable, layoutId: Int) {
        val inflater = LayoutInflater.from(ctx)
        inflater.inflate(layoutId, null) // warm both paths' class loading before timing
        RawResourceHooks.inflate(ctx, xml, attrs)

        fun <T> timed(block: () -> T): Pair<T, Double> { val t = System.nanoTime(); val r = block(); return r to (System.nanoTime() - t) / 1e6 }
        val compiledRuns = (1..5).map { timed { inflater.inflate(layoutId, null) } }
        val rawRuns = (1..5).map { timed { RawResourceHooks.inflate(ctx, xml, attrs) } }
        val compiled = compiledRuns.last().first
        val inflated = rawRuns.last().first
        val raw = inflated.view
        fun median(r: List<Pair<*, Double>>) = r.map { it.second }.sorted()[r.size / 2]
        log("inflate (median of 5): compiled %.2f ms, raw %.2f ms; raw runs=%s; unresolved=%s".format(
            median(compiledRuns), median(rawRuns), rawRuns.map { "%.1f".format(it.second) }, inflated.missing))

        for (v in listOf(compiled, raw)) {
            v.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2200, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, v.measuredWidth, v.measuredHeight)
        }
        var views = 0
        fun walk(a: View, b: View, path: String) {
            views++
            val here = "$path/${a.javaClass.simpleName}#${ctx.resources.safeNameOrNone(a.id)}"
            check(a.javaClass == b.javaClass, "$here class ${b.javaClass.name}")
            check(a.id == b.id, "$here id ${a.id} vs ${b.id}")
            check(a.left == b.left && a.top == b.top && a.width == b.width && a.height == b.height,
                "$here bounds [${a.left},${a.top} ${a.width}x${a.height}] vs [${b.left},${b.top} ${b.width}x${b.height}]")
            check(listOf(a.paddingLeft, a.paddingTop, a.paddingRight, a.paddingBottom) == listOf(b.paddingLeft, b.paddingTop, b.paddingRight, b.paddingBottom), "$here padding")
            check(a.visibility == b.visibility, "$here visibility ${a.visibility} vs ${b.visibility}")
            check(a.alpha == b.alpha, "$here alpha ${a.alpha} vs ${b.alpha}")
            check(a.elevation == b.elevation, "$here elevation ${a.elevation} vs ${b.elevation}")
            check(a.isEnabled == b.isEnabled, "$here enabled")
            check(a.contentDescription?.toString() == b.contentDescription?.toString(), "$here contentDescription '${a.contentDescription}' vs '${b.contentDescription}'")
            check(a.background?.javaClass == b.background?.javaClass, "$here background ${a.background} vs ${b.background}")
            (a.background as? ColorDrawable)?.let { check(it.color == (b.background as? ColorDrawable)?.color, "$here background color") }
            val la = a.layoutParams
            val lb = b.layoutParams
            if (la is ViewGroup.MarginLayoutParams && lb is ViewGroup.MarginLayoutParams) {
                check(listOf(la.width, la.height, la.leftMargin, la.topMargin, la.rightMargin, la.bottomMargin) ==
                    listOf(lb.width, lb.height, lb.leftMargin, lb.topMargin, lb.rightMargin, lb.bottomMargin), "$here layout params")
            }
            if (la is LinearLayout.LayoutParams && lb is LinearLayout.LayoutParams) check(la.weight == lb.weight && la.gravity == lb.gravity, "$here weight/gravity")
            if (a is TextView && b is TextView) {
                check(a.text.toString() == b.text.toString(), "$here text '${a.text}' vs '${b.text}'")
                check(a.textSize == b.textSize, "$here textSize ${a.textSize} vs ${b.textSize}")
                check(a.currentTextColor == b.currentTextColor, "$here textColor ${Integer.toHexString(a.currentTextColor)} vs ${Integer.toHexString(b.currentTextColor)}")
                check(a.typeface?.style == b.typeface?.style, "$here typeface style ${a.typeface?.style} vs ${b.typeface?.style}")
                check(a.gravity == b.gravity, "$here gravity")
                check(a.hint?.toString() == b.hint?.toString(), "$here hint")
                check(a.inputType == b.inputType, "$here inputType ${a.inputType} vs ${b.inputType}")
                check(a.maxLines == b.maxLines, "$here maxLines")
                check(a.lineCount == b.lineCount, "$here lineCount ${a.lineCount} vs ${b.lineCount}")
            }
            if (a is CompoundButton && b is CompoundButton) check(a.isChecked == b.isChecked, "$here checked")
            if (a is ImageView && b is ImageView) {
                check(a.drawable?.javaClass == b.drawable?.javaClass && a.drawable?.intrinsicWidth == b.drawable?.intrinsicWidth, "$here drawable")
                check(a.scaleType == b.scaleType, "$here scaleType")
            }
            if (a is ProgressBar && b is ProgressBar) check(a.max == b.max && a.progress == b.progress && a.isIndeterminate == b.isIndeterminate, "$here progress")
            if (a is ViewGroup && b is ViewGroup) {
                check(a.childCount == b.childCount, "$here children ${a.childCount} vs ${b.childCount}")
                for (k in 0 until minOf(a.childCount, b.childCount)) walk(a.getChildAt(k), b.getChildAt(k), here)
            }
        }
        walk(compiled, raw, "")
        log("views: $views compared")
    }

    private fun Resources.safeNameOrNone(id: Int) = if (id == View.NO_ID) "-" else safeName(id)

    private companion object {
        const val ANDROID = "http://schemas.android.com/apk/res/android"
    }
}
