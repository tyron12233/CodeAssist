package dev.ide.android.spike

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ide.android.AndroidIde
import dev.ide.core.IdeServicesBackend
import dev.ide.core.settings.BuiltInSettingsPages
import dev.ide.model.impl.rootPath
import dev.ide.preview.LayoutPreviewResult
import dev.ide.preview.PreviewRequest
import dev.ide.preview.PreviewViewNode
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The real-view preview end to end (editor buffer → host → `:preview`) with raw-layout inflation: after one
 * ordinary render has linked the project's resources, a LAYOUT-ONLY edit must render from the layout's text with
 * no aapt2 relink, and look exactly like the relinked render of the same text. A new `@+id` and a reference to a
 * resource the table lacks must take the relink path instead (the second one reported as aapt2's error).
 *
 *     ./gradlew :ide-android:connectedDebugAndroidTest \
 *       -Pandroid.testInstrumentationRunnerArguments.class=dev.ide.android.spike.RealViewRawLayoutSpike
 *     adb logcat -d -s RawE2E ide.preview RawResourceHooks PreviewHook
 */
@RunWith(AndroidJUnit4::class)
class RealViewRawLayoutSpike {

    private fun log(m: String) { Log.i("RawE2E", m); println(m) }

    private fun layout(title: String, cardColor: String, extra: String = "") = """
        <?xml version="1.0" encoding="utf-8"?>
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            xmlns:app="http://schemas.android.com/apk/res-auto"
            xmlns:tools="http://schemas.android.com/tools"
            android:id="@+id/root"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:orientation="vertical"
            android:padding="16dp">

            <TextView android:id="@+id/title" android:layout_width="wrap_content" android:layout_height="wrap_content"
                android:text="$title" android:textAppearance="?attr/textAppearanceHeadlineSmall"
                android:textColor="?attr/colorPrimary" tools:text="ignored" />

            <com.google.android.material.card.MaterialCardView android:id="@+id/card"
                android:layout_width="match_parent" android:layout_height="120dp" android:layout_marginTop="12dp"
                app:cardBackgroundColor="$cardColor" app:cardCornerRadius="20dp" app:strokeWidth="2dp"
                app:strokeColor="?attr/colorOutline" app:cardElevation="0dp">

                <TextView android:id="@+id/card_text" android:layout_width="wrap_content"
                    android:layout_height="wrap_content" android:layout_gravity="center"
                    android:text="Inside a card" android:textStyle="bold" />
            </com.google.android.material.card.MaterialCardView>

            <com.google.android.material.button.MaterialButton android:id="@+id/button"
                android:layout_width="wrap_content" android:layout_height="wrap_content"
                android:layout_marginTop="12dp" android:text="Filled" app:cornerRadius="8dp" app:icon="@android:drawable/ic_input_add" />

            <com.google.android.material.button.MaterialButton android:id="@+id/outlined"
                style="?attr/materialButtonOutlinedStyle" android:layout_width="match_parent"
                android:layout_height="wrap_content" android:text="Outlined" />

            <com.google.android.material.chip.Chip android:id="@+id/chip"
                style="@style/Widget.Material3.Chip.Filter" android:layout_width="wrap_content"
                android:layout_height="wrap_content" android:checked="true" android:text="Filter chip" />

            <com.google.android.material.textfield.TextInputLayout android:id="@+id/input"
                android:layout_width="match_parent" android:layout_height="wrap_content" android:hint="Email"
                app:endIconMode="clear_text" app:boxCornerRadiusTopStart="12dp">

                <com.google.android.material.textfield.TextInputEditText android:id="@+id/input_edit"
                    android:layout_width="match_parent" android:layout_height="wrap_content"
                    android:inputType="textEmailAddress" android:text="me@example.com" />
            </com.google.android.material.textfield.TextInputLayout>

            <com.google.android.material.materialswitch.MaterialSwitch android:id="@+id/sw"
                android:layout_width="match_parent" android:layout_height="wrap_content"
                android:checked="true" android:text="Material switch" />
            $extra
        </LinearLayout>
    """.trimIndent()

    private val failures = ArrayList<String>()
    private fun check(ok: Boolean, what: String) { log((if (ok) "  ok   " else "  FAIL ") + what); if (!ok) failures += what }

    @Test
    fun layoutOnlyEditsRenderWithoutRelink() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val pm = AndroidIde.createProjectManager(ctx)
        val services = pm.create("android-material-you", emptyMap())
        val backend = IdeServicesBackend(initial = services)
        val rawKey = "settings.${BuiltInSettingsPages.PREVIEW}.${BuiltInSettingsPages.LAYOUT_RAW_INFLATION}"
        try {
            backend.deps.startPendingDependencyResolution()
            val deadline = System.currentTimeMillis() + 180_000
            Thread.sleep(2_000)
            while (backend.deps.depsState.value.resolving && System.currentTimeMillis() < deadline) Thread.sleep(1_000)

            val file = File(services.store.rootPath.toFile(), "app/src/main/res/layout/raw_e2e.xml")
            fun render(label: String, xml: String): Pair<LayoutPreviewResult?, Long> {
                file.writeText(if (label == "first") xml else file.readText()) // on disk: the first version only
                services.updateDocument(file.toPath(), xml)
                val t = System.nanoTime()
                val r = services.layoutPreview(file.toPath(), xml, PreviewRequest(widthPx = 1080, heightPx = 2200, density = 2.75f, realViews = true))
                val ms = (System.nanoTime() - t) / 1_000_000
                val problems = r?.problems?.map { "${it.tag}: ${it.message}" }.orEmpty()
                log("=== $label: ${ms}ms raw=${services.lastRealViewUsedRawLayout} image=${r?.renderedNativeImage != null} " +
                    "problems=$problems resourceErrors=${r?.resourceErrors?.map { it.message }}")
                return r to ms
            }

            val v1 = layout("Hello raw", "#FFE8DEF8")
            val (first, _) = render("first", v1)
            check(first?.renderedNativeImage != null, "first render (links the table)")

            // Layout-only edits: text, a literal colour, an added attribute. No relink expected.
            val v2 = layout("Edited without aapt2", "#FFFFD8E4")
                .replace("""android:text="Inside a card"""", """android:text="Inside a card" android:alpha="0.6"""")
            val (raw, rawMs) = render("edit (raw)", v2)
            check(services.lastRealViewUsedRawLayout, "layout-only edit rendered from text, no relink")
            check(raw?.renderedNativeImage != null && raw.problems.isEmpty(), "raw render has an image and no problems")

            // The same text through the ordinary relink: must look identical.
            services.setProjectPref(rawKey, "false")
            val (linked, linkedMs) = render("same edit (relinked)", v2)
            services.setProjectPref(rawKey, "true")
            check(!services.lastRealViewUsedRawLayout, "toggle off relinks")
            log("timing: raw ${rawMs}ms vs relinked ${linkedMs}ms")
            if (raw != null && linked != null) {
                val a = flatten(raw.viewTree)
                val b = flatten(linked.viewTree)
                check(a.size == b.size, "view count raw ${a.size} vs linked ${b.size}")
                for ((x, y) in a.zip(b)) if (x != y) check(false, "view differs:\n    raw    $x\n    linked $y")
                val pa = raw.renderedNativeImage as? Bitmap
                val pb = linked.renderedNativeImage as? Bitmap
                check(pa != null && pb != null && pa.sameAs(pb), "pixels identical (${differingPixels(pa, pb)} differ)")
            }

            // A new id needs ids aapt2 numbers: relink.
            val v3 = layout("New id", "#FFFFD8E4", extra = """<TextView android:id="@+id/brand_new" android:layout_width="wrap_content" android:layout_height="wrap_content" android:text="new" />""")
            val (withNewId, _) = render("new @+id", v3)
            check(!services.lastRealViewUsedRawLayout && withNewId?.renderedNativeImage != null, "a new @+id is relinked and renders")
            check(find(withNewId?.viewTree, "brand_new") != null, "the new view is in the tree by its name: ${flatten(withNewId?.viewTree).map { it.substringBefore(' ') }}")

            // Back to raw after that link, then a reference the table cannot resolve: relink reports it.
            render("raw again", v2.replace("Edited without aapt2", "Raw again"))
            check(services.lastRealViewUsedRawLayout, "raw again after the relink")
            val (missing, _) = render("missing resource", v2.replace("Inside a card", "@string/does_not_exist_anywhere"))
            check(!services.lastRealViewUsedRawLayout, "missing resource falls back")
            check(missing?.resourceErrors?.isNotEmpty() == true, "and aapt2 reports it: ${missing?.resourceErrors?.map { it.message }}")
        } finally {
            runCatching { services.setProjectPref(rawKey, "true") }
            runCatching { services.close() }
        }
        log("failures (${failures.size}):\n" + failures.joinToString("\n"))
        assertTrue("raw-layout preview:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    private fun flatten(n: PreviewViewNode?, out: MutableList<String> = ArrayList()): List<String> {
        if (n == null) return out
        out += "${n.simpleName}#${n.id} [${n.left},${n.top},${n.right},${n.bottom}] " + n.properties.joinToString { "${it.name}=${it.value}" }
        n.children.forEach { flatten(it, out) }
        return out
    }

    private fun find(n: PreviewViewNode?, id: String): PreviewViewNode? =
        if (n == null) null else if (n.id == id) n else n.children.firstNotNullOfOrNull { find(it, id) }

    private fun differingPixels(a: Bitmap?, b: Bitmap?): Int {
        if (a == null || b == null || a.width != b.width || a.height != b.height) return -1
        val pa = IntArray(a.width * a.height).also { a.getPixels(it, 0, a.width, 0, 0, a.width, a.height) }
        val pb = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        return pa.indices.count { pa[it] != pb[it] }
    }
}
