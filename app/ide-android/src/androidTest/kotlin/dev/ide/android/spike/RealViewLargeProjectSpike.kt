package dev.ide.android.spike

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Raw-layout inflation on a LARGE real project: an app's whole `res/` (every layout, every locale, its themes) in a
 * template project with its libraries, each layout rendered relinked twice (frame-to-frame noise) and raw once,
 * compared by view tree and pixels, timed, and the `:preview` process's memory sampled around the biggest layout.
 *
 * The resources are NOT in the repo (a GPL app): push a prepared `res/` (custom view tags replaced by the library
 * class they extend, so both paths read every attribute) to the app's external files folder first:
 *
 *     adb push newpipe-res.tgz /data/local/tmp/ && adb shell \
 *       "cd /sdcard/Android/data/com.tyron.code/files && tar xzf /data/local/tmp/newpipe-res.tgz"
 *     ./gradlew :ide-android:connectedDebugAndroidTest \
 *       -Pandroid.testInstrumentationRunnerArguments.class=dev.ide.android.spike.RealViewLargeProjectSpike
 *     adb logcat -d -s LargeRaw ide.preview RawResourceHooks
 *
 * Optional runner arguments: `largeRes` (folder name, default `newpipe-res`), `largeTheme` (default
 * `DarkTheme`), `largeDeps` (comma-separated coordinates), `largeLayouts` (comma-separated names, default all).
 */
@RunWith(AndroidJUnit4::class)
class RealViewLargeProjectSpike {

    private fun log(m: String) { Log.i("LargeRaw", m); println(m) }

    private val defaultDeps = listOf(
        "androidx.appcompat:appcompat:1.8.0",
        "androidx.cardview:cardview:1.0.0",
        "androidx.constraintlayout:constraintlayout:2.2.2",
        "androidx.recyclerview:recyclerview:1.4.0",
        "androidx.swiperefreshlayout:swiperefreshlayout:1.2.0",
        "androidx.viewpager2:viewpager2:1.1.0",
        "androidx.preference:preference:1.2.1",
        "com.google.android.exoplayer:exoplayer-ui:2.19.1",
    )

    @Test
    fun largeProjectParity() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val args = InstrumentationRegistry.getArguments()
        val ext = ctx.getExternalFilesDir(null)!!
        val src = File(ext, args.getString("largeRes") ?: "newpipe-res")
        assumeTrue("push the resources to $src first (see the class comment)", File(src, "layout").isDirectory)
        val theme = args.getString("largeTheme") ?: "DarkTheme"
        val deps = args.getString("largeDeps")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: defaultDeps
        val only = args.getString("largeLayouts")?.split(',')?.map { it.trim() }?.toSet()
        val out = File(ext, "large-results").apply { deleteRecursively(); mkdirs() }

        val pm = AndroidIde.createProjectManager(ctx)
        val services = pm.create("android-material-you", emptyMap())
        val backend = IdeServicesBackend(initial = services)
        val rawKey = "settings.${BuiltInSettingsPages.PREVIEW}.${BuiltInSettingsPages.LAYOUT_RAW_INFLATION}"
        val failures = ArrayList<String>()
        val rows = ArrayList<String>()
        try {
            fun settle(label: String) {
                val deadline = System.currentTimeMillis() + 600_000
                Thread.sleep(2_000)
                while (backend.deps.depsState.value.resolving && System.currentTimeMillis() < deadline) Thread.sleep(1_000)
                log("deps settled ($label); unresolved=${backend.deps.depsState.value.unresolved}")
            }
            backend.deps.startPendingDependencyResolution()
            settle("template")
            for (d in deps) {
                val added = runBlocking { backend.deps.addDependency("app", d, "implementation", emptyList(), null) }
                log("added $d: $added")
            }
            settle("added")

            // The project's res/ replaced by the app's; the manifest pointed at its theme, icon and label.
            val root = services.store.rootPath.toFile()
            val res = File(root, "app/src/main/res")
            res.deleteRecursively()
            src.listFiles()!!.filter { it.isDirectory }.forEach { it.copyRecursively(File(res, it.name), overwrite = true) }
            val manifest = File(root, "app/src/main/AndroidManifest.xml")
            manifest.writeText(
                manifest.readText()
                    .replace(Regex("""android:theme="[^"]*""""), """android:theme="@style/$theme"""")
                    .replace(Regex("""android:roundIcon="[^"]*""""), "")
                    .replace(Regex("""android:icon="[^"]*""""), """android:icon="@mipmap/ic_launcher"""")
                    .replace(Regex("""android:label="[^"]*""""), """android:label="@string/app_name""""),
            )
            log("resources: ${res.walkTopDown().count { it.isFile }} files, manifest:\n${manifest.readText()}")

            val layouts = File(res, "layout").listFiles()!!.filter { it.name.endsWith(".xml") && !it.name.startsWith(".") }
                .filter { only == null || it.nameWithoutExtension in only }
                .sortedByDescending { it.length() }
            log("layouts: ${layouts.size}")

            fun render(file: File, xml: String, raw: Boolean): Triple<LayoutPreviewResult?, Long, Boolean> {
                services.setProjectPref(rawKey, raw.toString())
                services.updateDocument(file.toPath(), xml)
                val t = System.nanoTime()
                val r = services.layoutPreview(file.toPath(), xml, PreviewRequest(widthPx = 1080, heightPx = 2200, density = 2.75f, realViews = true))
                return Triple(r, (System.nanoTime() - t) / 1_000_000, services.lastRealViewUsedRawLayout)
            }

            // One ordinary render first: the full link, and the error list if the resources don't link.
            // The IDE's own warm-up render of the template's open layout may still be linking (with the library
            // list from before the additions): retried until a link sees the settled project.
            run {
                val f = layouts.last()
                var attempt = 0
                var (r, ms, _) = render(f, f.readText(), raw = false)
                while (r?.renderedNativeImage == null && ++attempt < 4) {
                    log("first render attempt $attempt failed (${ms}ms): ${r?.problems?.map { it.message }}; retrying")
                    Thread.sleep(10_000)
                    val again = render(f, f.readText(), raw = false); r = again.first; ms = again.second
                }
                log("=== first render (${f.name}): ${ms}ms image=${r?.renderedNativeImage != null} resourceErrors=${r?.resourceErrors?.size}")
                r?.resourceErrors?.forEach { log("  resource error: ${it.message}") }
                if (r?.renderedNativeImage == null) {
                    failures += "first render failed: ${r?.resourceErrors?.take(20)?.map { it.message }} ${r?.problems?.map { it.message }}"
                    return@run
                }
            }
            if (failures.isEmpty()) mem("after first render", rows)

            if (failures.isEmpty()) rows +="layout\tbytes\tviews\tlinked1Ms\tlinked2Ms\trawMs\tusedRaw\tnoisePx\trawPx\ttreeDiffs\tproblems"
            if (failures.isEmpty()) for ((i, f) in layouts.withIndex()) {
                // A layout-only edit (the disk copy is what the table was linked with).
                val edited = f.readText().trimEnd() + "\n<!-- raw parity edit -->\n"
                val (l1, l1Ms, _) = render(f, edited, raw = false)
                val (l2, l2Ms, _) = render(f, edited, raw = false)
                if (i == 0) mem("${f.name} relinked", rows)
                val (r, rMs, usedRaw) = render(f, edited, raw = true)
                if (i == 0) mem("${f.name} raw", rows)

                val b1 = l1?.renderedNativeImage as? Bitmap
                val b2 = l2?.renderedNativeImage as? Bitmap
                val br = r?.renderedNativeImage as? Bitmap
                val noise = differingPixels(b1, b2)
                val rawPx = differingPixels(b1, br)
                val t1 = flatten(l1?.viewTree)
                val tr = flatten(r?.viewTree)
                val treeDiffs = if (t1.size != tr.size) listOf("count ${t1.size} vs ${tr.size}") else t1.zip(tr).filter { it.first != it.second }.map { "\n      linked ${it.first}\n      raw    ${it.second}" }
                val problems = (r?.problems.orEmpty().map { "${it.tag}: ${it.message}" } + l1?.problems.orEmpty().map { "linked ${it.tag}: ${it.message}" }).distinct()
                rows += "${f.nameWithoutExtension}\t${f.length()}\t${t1.size}\t$l1Ms\t$l2Ms\t$rMs\t$usedRaw\t$noise\t$rawPx\t${treeDiffs.size}\t${problems.size}"
                log("=== ${f.nameWithoutExtension} (${f.length()} B, ${t1.size} views): linked ${l1Ms}/${l2Ms}ms raw ${rMs}ms usedRaw=$usedRaw noisePx=$noise rawPx=$rawPx treeDiffs=${treeDiffs.size} problems=$problems")
                treeDiffs.take(8).forEach { log("    tree diff: $it") }

                when {
                    b1 == null || br == null -> failures += "${f.nameWithoutExtension}: no image (linked=${b1 != null} raw=${br != null}) ${r?.resourceErrors?.map { it.message }}"
                    !usedRaw -> failures += "${f.nameWithoutExtension}: took the relink path"
                    treeDiffs.isNotEmpty() -> failures += "${f.nameWithoutExtension}: ${treeDiffs.size} tree differences, first: ${treeDiffs.first()}"
                    noise == 0 && rawPx != 0 -> failures += "${f.nameWithoutExtension}: $rawPx pixels differ from a frame-stable relinked render"
                }
                if (rawPx != 0 && b1 != null && br != null) {
                    save(b1, File(out, "${f.nameWithoutExtension}-linked.png"))
                    save(br, File(out, "${f.nameWithoutExtension}-raw.png"))
                }
            }
            mem("end", rows)
        } finally {
            runCatching { services.setProjectPref(rawKey, "true") }
            runCatching { services.close() }
            File(out, "results.tsv").writeText(rows.joinToString("\n") + "\n\nfailures:\n" + failures.joinToString("\n"))
        }
        log("results: ${File(out, "results.tsv")}")
        log("failures (${failures.size}):\n" + failures.joinToString("\n"))
        assertTrue("large project raw parity:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    /** The `:preview` process's PSS and Java heap, from `dumpsys meminfo` (no GC is forced: indicative only). */
    private fun mem(label: String, rows: MutableList<String>) {
        val pid = shell("pidof com.tyron.code:preview").trim()
        if (pid.isEmpty()) { log("mem $label: no :preview process"); return }
        val lines = shell("dumpsys meminfo $pid").lines()
        val keep = lines.filter { l -> listOf("Java Heap:", "Native Heap:", "TOTAL PSS:", "TOTAL:").any { l.trimStart().startsWith(it) } }
        log("mem $label (pid $pid):\n" + keep.joinToString("\n"))
        rows += "# mem $label: " + keep.joinToString(" | ") { it.trim().replace(Regex("\\s+"), " ") }
    }

    private fun shell(cmd: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
    }

    private fun save(b: Bitmap, f: File) = runCatching { f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }

    private fun flatten(n: PreviewViewNode?, out: MutableList<String> = ArrayList()): List<String> {
        if (n == null) return out
        out += "${n.simpleName}#${n.id} [${n.left},${n.top},${n.right},${n.bottom}] " + n.properties.joinToString { "${it.name}=${it.value}" }
        n.children.forEach { flatten(it, out) }
        return out
    }

    private fun differingPixels(a: Bitmap?, b: Bitmap?): Int {
        if (a == null || b == null || a.width != b.width || a.height != b.height) return -1
        val pa = IntArray(a.width * a.height).also { a.getPixels(it, 0, a.width, 0, 0, a.width, a.height) }
        val pb = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        return pa.indices.count { pa[it] != pb[it] }
    }
}
