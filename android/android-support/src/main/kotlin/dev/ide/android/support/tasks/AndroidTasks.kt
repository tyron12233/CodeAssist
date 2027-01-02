package dev.ide.android.support.tasks

import dev.ide.model.derivedOutputDirs
import dev.ide.model.contentFilesUnder
import dev.ide.android.support.AndroidPackaging
import dev.ide.android.support.tools.Aapt2
import dev.ide.android.support.tools.ApkSigner
import dev.ide.android.support.tools.DesugaredLibrary
import dev.ide.android.support.tools.DexDiagnostics
import dev.ide.android.support.tools.EmbeddedKeepRules
import dev.ide.android.support.tools.DexGlobalSynthetics
import dev.ide.android.support.tools.Dexer
import dev.ide.android.support.tools.L8Request
import dev.ide.android.support.tools.MergePlan
import dev.ide.android.support.tools.OffHeapArchiveDexer
import dev.ide.android.support.tools.ResourceShrink
import dev.ide.android.support.tools.ShrinkRequest
import dev.ide.android.support.tools.Shrinker
import dev.ide.android.support.tools.SigningConfig
import dev.ide.android.support.tools.ToolResult
import dev.ide.android.support.viewbinding.LayoutBindingModel
import dev.ide.android.support.viewbinding.ViewBindingJavaSource
import dev.ide.build.BuildDiagnostic
import dev.ide.build.BuildSeverity
import dev.ide.build.DiagnosticKind
import dev.ide.build.KotlinCompilerPlugin
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.build.engine.debug
import dev.ide.build.engine.info
import dev.ide.build.engine.moduleDir
import dev.ide.build.engine.toolOutput
import dev.ide.build.engine.warn
import dev.ide.build.engine.withHeartbeat
import dev.ide.build.resolveFor
import dev.ide.lang.jdt.build.javaFailureSummary
import dev.ide.lang.jdt.build.reportJavaProblems
import dev.ide.lang.jdt.compile.IncrementalJavaCompiler
import dev.ide.lang.jdt.compile.JdtBatchCompiler
import dev.ide.lang.kotlin.build.KotlinFacet
import dev.ide.lang.kotlin.build.kotlinFailureSummary
import dev.ide.lang.kotlin.build.reportKotlinProblems
import dev.ide.lang.kotlin.compile.BUILTIN_KOTLIN_COMPILER_PLUGINS
import dev.ide.lang.kotlin.compile.IncrementalKotlinCompiler
import dev.ide.model.Module
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.stream.Collectors
import java.util.zip.ZipFile
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

/**
 * The native Android pipeline as discrete, independently-incremental [Task]s. Each
 * declares typed inputs/outputs read from *live* content at fingerprint time, so build-engine skips a
 * step whose inputs are unchanged. Paths are resolved by [dev.ide.android.support.AndroidBuildSystem];
 * the tools are injected ports, so these tasks contain no tool specifics.
 */

/**
 * `mergeResources`: merge resource directories from all sources — dependency `android-lib` modules, AAR
 * libraries, then the app's own source sets — into one merged `res/` dir. [resDirs] is in *ascending*
 * priority, so a later (higher-priority) source overrides an earlier one for the same resource.
 *
 * Non-`values` files overlay by path (higher priority wins). `values*` files are **merged by entry**, AGP-
 * style: every `<resources>` child is keyed by (qualifier, tag, type, name) and a later source overrides an
 * earlier one, emitting ONE `values.xml` per qualifier. This deduplicates a resource that arrives from more
 * than one source — e.g. the same library reached through two cache paths, or a wrapper AAR plus the AAR it
 * forwards to — which would otherwise reach `aapt2 link` as two definitions and fail with "resource X has a
 * conflicting value for configuration". (The previous approach copied every contribution under a unique name
 * and relied on aapt2 to overlay them, which it does not do across a single linked source set.)
 */
internal class MergeResourcesTask(
    override val name: TaskName,
    private val resDirs: List<Path>,
    private val outDir: Path,
) : Task {
    override val inputs: TaskInputs get() = TaskInputsImpl().apply { dirPaths("res", resDirs) }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply {
        dirPath("merged", outDir)
        filePath("map", ResourceMergeMap.fileFor(outDir))
    }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        // Kept beside the merged dir (never inside it, where aapt2 would compile it) for the aapt2 steps, which
        // report an error in a merged file against the user's own file instead.
        mergeResourceDirs(resDirs, outDir).save(ResourceMergeMap.fileFor(outDir))
        ctx.debug("mergeResources -> ${outDir.fileName}")
        return TaskResult.Success
    }
}

/**
 * Merge [resDirs] (ascending priority) into [outDir] — the reusable core of [MergeResourcesTask], also driven
 * by the layout preview's live resource relink ([dev.ide.android.support.PreviewResourceLinker]). Non-`values`
 * files overlay by RESOURCE IDENTITY (higher priority wins, extension-independent); `values*` files merge by
 * entry (last wins), deduplicating a resource that arrives from more than one source so it reaches `aapt2 link`
 * once. A values file that fails to parse is copied verbatim under a unique name (so a single broken file
 * doesn't drop the rest of the merge). Returns where each merged output came from ([ResourceMergeMap]), so an
 * aapt2 error naming a merged file can point at the user's own.
 */
internal fun mergeResourceDirs(resDirs: List<Path>, outDir: Path): ResourceMergeMap {
    if (Files.exists(outDir)) Files.walk(outDir).use { s ->
        s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
    }
    Files.createDirectories(outDir)
    fun copyRaw(from: Path, to: Path) {
        to.parent?.let { Files.createDirectories(it) }
        Files.copy(from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
    val values = ValuesMerger()
    val copies = HashMap<Path, Path>()   // merged verbatim copy -> its source file
    // File resources overlay by RESOURCE IDENTITY (qualifier dir + name, extension-INDEPENDENT), not by file
    // name — so a higher-priority source's `ic_launcher.png` overrides a lower one's `ic_launcher.xml` instead
    // of BOTH landing in merged-res and failing aapt2 link with "resource 'drawable/ic_launcher' has a
    // conflicting value". Matches AGP's ResourceMerger (file resources keyed by folder-type + name + qualifier;
    // higher priority wins). Ascending priority means the later source in [resDirs] wins.
    val fileResOutput = HashMap<String, Path>()  // resource identity -> the merged path currently holding it
    resDirs.filter { Files.isDirectory(it) }.forEach { dir ->
        Files.walk(dir).use { s ->
            s.filter { Files.isRegularFile(it) }.sorted().forEach { f ->
                val rel = dir.relativize(f)
                val qualifier = rel.getName(0).toString()
                if (qualifier.startsWith("values")) {
                    // Accumulate entries; ascending priority means a later source's entry wins.
                    if (!values.add(qualifier, f)) {
                        val dest = outDir.resolve(qualifier).resolve("unparsed_${values.bump()}_${f.fileName}")
                        copyRaw(f, dest)
                        copies[dest] = f
                    }
                } else {
                    val dest = outDir.resolve(rel)
                    val id = "$qualifier/${fileResourceName(rel.fileName.toString())}"
                    // A prior same-identity file under a DIFFERENT name (extension) must go, or aapt2 sees two.
                    fileResOutput.put(id, dest)?.let { prior ->
                        if (prior != dest) { runCatching { Files.deleteIfExists(prior) }; copies.remove(prior) }
                    }
                    copyRaw(f, dest) // overlay: a higher-priority source overrides the same resource
                    copies[dest] = f
                }
            }
        }
    }
    return ResourceMergeMap(copies, values.writeTo(outDir))
}

/** One `<resources>` entry of a merged `values.xml`: the lines it spans there, and the file it came from. */
internal class MergedValuesEntry(val startLine: Int, val endLine: Int, val tag: String, val name: String, val source: Path)

/**
 * Where [mergeResourceDirs] took each merged output from: a file resource (or an unparseable values file) is a
 * verbatim copy, so its lines carry over; a merged `values.xml` entry is found in its source by tag and name.
 */
internal class ResourceMergeMap(copies: Map<Path, Path>, values: Map<Path, List<MergedValuesEntry>>) {
    private val copies = copies.mapKeys { norm(it.key) }
    private val values = values.mapKeys { norm(it.key) }

    /** Write this map to [file], one tab-separated line per copy or values entry, for [load]. */
    fun save(file: Path) {
        file.parent?.let { Files.createDirectories(it) }
        val lines = copies.map { (merged, source) -> "c\t$merged\t$source" } +
            values.flatMap { (merged, entries) ->
                entries.map { "v\t$merged\t${it.startLine}\t${it.endLine}\t${it.tag}\t${it.name}\t${it.source}" }
            }
        Files.write(file, lines)
    }

    /**
     * [log] with every aapt2 line that names a merged file (`<path>[:line]: error|warning: …`) rewritten to name
     * the user's file and line behind it, so the Problems list opens the file to fix, not the merge's copy of it.
     * Any other line is left as it is.
     */
    fun remap(log: List<String>): List<String> = log.map { raw ->
        val m = LOCATED.matchEntire(raw.trim()) ?: return@map raw
        val merged = runCatching { Paths.get(m.groupValues[1]) }.getOrNull() ?: return@map raw
        val line = m.groupValues[2].toIntOrNull()
        val (source, sourceLine) = sourceOf(merged, line) ?: return@map raw
        "$source${sourceLine?.let { ":$it" } ?: ""}: ${m.groupValues[3]}"
    }

    private fun norm(p: Path): Path = p.toAbsolutePath().normalize()

    /** The user's file and 1-based line behind [line] of the merged file [merged], or null when [merged] is
     *  not a merge output. The line is null when it can't be placed. */
    fun sourceOf(merged: Path, line: Int?): Pair<Path, Int?>? {
        copies[norm(merged)]?.let { return it to line }
        val entries = values[norm(merged)] ?: return null
        val entry = line?.let { l -> entries.firstOrNull { l in it.startLine..it.endLine } } ?: return null
        val text = runCatching { String(Files.readAllBytes(entry.source), Charsets.UTF_8) }.getOrNull()
            ?: return entry.source to null
        val decl = Regex("<${Regex.escape(entry.tag)}\\b[^>]*\\bname\\s*=\\s*\"${Regex.escape(entry.name)}\"").find(text)
            ?: return entry.source to null
        val declLine = 1 + text.substring(0, decl.range.first).count { it == '\n' }
        return entry.source to declLine + (line - entry.startLine)
    }

    companion object {
        private val LOCATED = Regex("""^(.+?)(?::(\d+))?: ((?:error|warn(?:ing)?): .+)$""", RegexOption.IGNORE_CASE)

        /** Where [MergeResourcesTask] keeps the map of the merge into [mergedDir]. */
        fun fileFor(mergedDir: Path): Path = mergedDir.resolveSibling("${mergedDir.fileName}.map")

        /** The map [save]d to [file], or null when there is none (or it can't be read). */
        fun load(file: Path): ResourceMergeMap? {
            if (!Files.isRegularFile(file)) return null
            val copies = HashMap<Path, Path>()
            val values = HashMap<Path, MutableList<MergedValuesEntry>>()
            runCatching {
                for (line in Files.readAllLines(file)) {
                    val f = line.split('\t')
                    when {
                        f.size == 3 && f[0] == "c" -> copies[Paths.get(f[1])] = Paths.get(f[2])
                        f.size == 7 && f[0] == "v" -> values.getOrPut(Paths.get(f[1])) { ArrayList() }
                            .add(MergedValuesEntry(f[2].toInt(), f[3].toInt(), f[4], f[5], Paths.get(f[6])))
                    }
                }
            }.onFailure { return null }
            return ResourceMergeMap(copies, values)
        }

        /**
         * [result] with its log [remap]ped through the merge maps of [mergedDirs], if any were saved.
         *
         * The maps are read only when the log has a line they could change, one that locates an error or a
         * warning in a file. A link that says nothing, which is every link that works, used to read them all the
         * same: the libraries' map is 7 MB and 17,000 lines for a Material app, 1.6 s of a 4.8 s link on a phone.
         */
        fun remapped(result: ToolResult, mergedDirs: List<Path>): ToolResult {
            if (result.log.none { LOCATED.matches(it.trim()) }) return result
            return mergedDirs.mapNotNull { load(fileFor(it)) }.fold(result) { r, map -> r.copy(log = map.remap(r.log)) }
        }
    }
}

/** The aapt2 resource name of a res FILE, i.e. its name without the type extension (`ic_launcher.png` ->
 *  `ic_launcher`); a nine-patch keeps its base name (`bg.9.png` -> `bg`). Used so two files that declare the
 *  same resource in different formats collapse to one identity in [mergeResourceDirs]. */
private fun fileResourceName(fileName: String): String {
    val ninePatch = ".9.png"
    return if (fileName.endsWith(ninePatch, ignoreCase = true)) fileName.dropLast(ninePatch.length)
    else fileName.substringBeforeLast('.', fileName)
}

/**
 * Accumulates `<resources>` entries across all merged sources, keyed by (qualifier, tag, type, name) so a
 * later source overrides an earlier one (last-wins overlay), then emits one `values.xml` per qualifier with
 * the deduplicated set. Uses javax.xml DOM (available on both desktop and ART). A file that fails to parse
 * is reported via [add] returning false so the caller can fall back to copying it verbatim.
 */
private class ValuesMerger {
    // qualifier -> (entry key -> imported element); LinkedHashMap keeps a stable, insertion-ordered output.
    private val byQualifier = LinkedHashMap<String, LinkedHashMap<String, org.w3c.dom.Element>>()
    // qualifier -> (entry key -> the file the kept entry came from), for [ResourceMergeMap].
    private val sources = HashMap<String, HashMap<String, Path>>()
    private val rootAttrs =
        LinkedHashMap<String, String>()   // xmlns:* (and other root attrs) seen on any <resources>
    private val doc =
        javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().newDocument()
    private var counter = 0

    fun bump(): Int = counter++

    /** Parse [file] and fold its entries into [qualifier]. Returns false if it could not be parsed as values XML. */
    fun add(qualifier: String, file: Path): Boolean {
        val parsed = runCatching {
            javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder().parse(file.toFile())
        }.getOrNull() ?: return false
        val root = parsed.documentElement ?: return false
        if (root.tagName != "resources") return false
        // Preserve namespace declarations (xliff:, tools:, …) so imported entries that use them stay valid.
        val attrs = root.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            if (a.nodeName.startsWith("xmlns")) rootAttrs.putIfAbsent(a.nodeName, a.nodeValue)
        }
        val bucket = byQualifier.getOrPut(qualifier) { LinkedHashMap() }
        val origin = sources.getOrPut(qualifier) { HashMap() }
        val children = root.childNodes
        for (i in 0 until children.length) {
            val n = children.item(i)
            if (n.nodeType != org.w3c.dom.Node.ELEMENT_NODE) continue
            val el = n as org.w3c.dom.Element
            val name = el.getAttribute("name")
            val type = el.getAttribute("type")   // <item type="id" name="…">; empty for typed tags
            // Nameless entries (e.g. <eat-comment/>) can't be keyed for override — keep each uniquely.
            val key =
                if (name.isEmpty()) "${el.tagName}#${counter++}" else "${el.tagName}|$type|$name"
            val imported = doc.importNode(el, true) as org.w3c.dom.Element
            val prior = bucket[key]
            // <declare-styleable> is a grouping, not a value: aapt2 UNIONS the child <attr> of same-named
            // styleables across libraries rather than overriding by last-wins. AppCompat and Material both
            // ship <declare-styleable name="SearchView"> with disjoint attrs; replacing one with the other
            // drops a set of attr declarations (e.g. Material's dividerVisible/containedAnimationEnabled,
            // declared ONLY inside that styleable), so a style referencing them fails aapt2 link as "not found".
            if (prior != null && el.tagName == "declare-styleable") {
                unionStyleable(prior, imported)
            } else {
                bucket[key] = imported   // last source wins
                origin[key] = file
            }
        }
        return true
    }

    /** Fold [incoming]'s child `<attr>` declarations into [target] (a same-named declare-styleable),
     *  deduping by attr name and keeping the richer declaration (the one bearing a `format` or enum/flag
     *  children) over a bare `<attr name="x"/>` reference. Matches aapt2's styleable union. */
    private fun unionStyleable(target: org.w3c.dom.Element, incoming: org.w3c.dom.Element) {
        val have = LinkedHashMap<String, org.w3c.dom.Element>()
        childAttrs(target).forEach { have[it.getAttribute("name")] = it }
        for (attr in childAttrs(incoming)) {            // snapshot list — safe to move nodes while iterating
            val nm = attr.getAttribute("name")
            if (nm.isEmpty()) {
                target.appendChild(attr); continue
            }
            val prior = have[nm]
            when {
                prior == null -> {
                    target.appendChild(attr); have[nm] = attr
                }
                richness(attr) > richness(prior) -> {
                    target.replaceChild(attr, prior); have[nm] = attr
                }
                // else: keep the existing (equal or richer) declaration
            }
        }
    }

    private fun childAttrs(el: org.w3c.dom.Element): List<org.w3c.dom.Element> {
        val out = ArrayList<org.w3c.dom.Element>()
        val ch = el.childNodes
        for (i in 0 until ch.length) {
            val n = ch.item(i)
            if (n.nodeType == org.w3c.dom.Node.ELEMENT_NODE && (n as org.w3c.dom.Element).tagName == "attr")
                out.add(n)
        }
        return out
    }

    /** An `<attr>` that declares the attribute (carries a `format` or enum/flag children) outranks one that
     *  merely references it (`<attr name="x"/>`), so the format-bearing declaration survives the union. */
    private fun richness(attr: org.w3c.dom.Element): Int {
        var s = 0
        if (attr.hasAttribute("format")) s++
        val ch = attr.childNodes
        for (i in 0 until ch.length) if (ch.item(i).nodeType == org.w3c.dom.Node.ELEMENT_NODE) {
            s++; break
        }
        return s
    }

    /**
     * Emit `<qualifier>/values.xml` for every accumulated qualifier, one entry per line start, and return each
     * file's entries with the lines they span (what [ResourceMergeMap] maps an aapt2 error line back through).
     */
    fun writeTo(outDir: Path): Map<Path, List<MergedValuesEntry>> {
        val out = HashMap<Path, List<MergedValuesEntry>>()
        for ((qualifier, entries) in byQualifier) {
            val root = doc.createElement("resources")
            rootAttrs.forEach { (k, v) -> root.setAttribute(k, v) }
            val dir = outDir.resolve(qualifier)
            Files.createDirectories(dir)
            val target = dir.resolve("values.xml")
            // Serialize by hand (NOT javax.xml.transform): the identity Transformer is an ART hazard — on
            // device it reaches for a SAX driver that isn't on the platform. XmlDomWriter preserves each
            // entry's text / CDATA / nested markup faithfully, which is all aapt2 needs. The childless root
            // serializes as `<resources …/>`; reopen it so the entries can follow.
            val sb = StringBuilder(XmlDomWriter.toXml(root).removeSuffix("/>")).append('>')
            var line = 2   // the XML declaration, then the opening <resources>
            val spans = ArrayList<MergedValuesEntry>(entries.size)
            val origin = sources[qualifier].orEmpty()
            for ((key, el) in entries) {
                val xml = XmlDomWriter.toXml(el, xmlDeclaration = false)
                sb.append('\n').append(xml)
                val start = ++line
                line += xml.count { it == '\n' }
                origin[key]?.let { spans.add(MergedValuesEntry(start, line, el.tagName, el.getAttribute("name"), it)) }
            }
            sb.append("\n</resources>\n")
            Files.write(target, sb.toString().toByteArray(Charsets.UTF_8))
            out[target] = spans
        }
        return out
    }
}

/**
 * `generateR`: build a non-final, library-local `R.java` from an `android-lib`'s own resources
 * (the reusable AAR/library R model). aapt2 `--non-final-ids` makes the `R` fields
 * non-`final`, so the compiler emits `getstatic` rather than inlining IDs; the library is then compiled
 * against this `R` independently of any app, and the *final* IDs are filled in by the app-generated `R`
 * (`--extra-packages`) at runtime. This `R` is compile-only — it is kept OUT of the library's dexed output.
 * A minimal manifest is synthesized when the library has none (only its package matters here).
 */
internal class GenerateLibraryRTask(
    override val name: TaskName,
    private val resDirs: List<Path>,
    private val manifest: Path,
    private val androidJar: Path,
    private val packageName: String,
    private val minSdk: Int,
    private val compiledResDir: Path,
    private val genDir: Path,
    private val throwawayAp: Path,
    private val synthManifest: Path,
    private val aapt2: Aapt2,
    /** When set, aapt2 also writes the R symbol table (`R.txt`) here — the AAR ships it for consumers. */
    private val rTxt: Path? = null,
    /**
     * The library's dependencies' resources, linked by [LinkLibraryDependencyResourcesTask]: references into
     * them resolve, while the R still holds only this library's own resources. Skipped when absent.
     */
    private val dependencyTable: Path? = null,
) : Task {
    private fun table(): Path? = dependencyTable?.takeIf { Files.isRegularFile(it) }

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            dirPaths("res", resDirs)
            if (Files.isRegularFile(manifest)) filePaths("manifest", listOf(manifest))
            property("package", packageName)
            property("androidJar", androidJar.toString())
            table()?.let { filePaths("dependencyTable", listOf(it)) }
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply {
        dirPath("R", genDir)
        rTxt?.let { filePath("rTxt", it) }
    }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val m = if (Files.isRegularFile(manifest)) withPackage(manifest) else synthesizeManifest()
        // Linked for the `R` alone and thrown away: nothing here is packaged, so PNGs are stored as they are.
        val compile = aapt2.compile(resDirs, compiledResDir, crunch = false)
        ctx.reportTool("aapt2", compile.result, DiagnosticKind.RESOURCE)
        if (!compile.result.success) return TaskResult.Failed("aapt2 compile (library R) failed")
        val r = aapt2.link(
            compile.archives,
            m,
            androidJar,
            packageName,
            emptyList(),
            minSdk,
            minSdk,
            genDir,
            throwawayAp,
            nonFinalIds = true,
            rTxt = rTxt,
            includes = listOfNotNull(table()),
        )
        // [m] is a copy of the library's manifest with its package added: an error in it names the library's own.
        val located = if (Files.isRegularFile(manifest)) ManifestSourceMap.remapped(r, m, listOf(manifest)) else r
        ctx.reportTool("aapt2", located, DiagnosticKind.RESOURCE)
        return if (r.success) TaskResult.Success else TaskResult.Failed("aapt2 link (library R) failed")
    }

    /**
     * [manifest], or a copy of it carrying `package="<namespace>"` when it has none. A modern library declares
     * only `namespace` in Gradle (AGP injects it), and aapt2 refuses a `<manifest>` without `package`: the KMP
     * samples' `shared/src/androidMain/AndroidManifest.xml` failed `generateR` exactly so.
     */
    private fun withPackage(manifest: Path): Path {
        val xml = manifest.readText()
        val fixed = ManifestMergeTask.ensurePackage(xml, packageName)
        if (fixed == xml) return manifest
        synthManifest.parent?.let { Files.createDirectories(it) }
        synthManifest.writeText(fixed)
        return synthManifest
    }

    private fun synthesizeManifest(): Path {
        synthManifest.parent?.let { Files.createDirectories(it) }
        synthManifest.writeText(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" + "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"$packageName\"/>\n"
        )
        return synthManifest
    }
}

/**
 * `linkDependencyResources`: link the resources an `android-lib` depends on (its dependency library modules'
 * and AARs') into one throwaway table for [GenerateLibraryRTask] to link the library's own resources against.
 * A library's own XML may use them like any app does (`?attr/colorSurface` from Material in a theme,
 * `@string/x` from a dependency module), but its own link sees only its own resources, so without this every
 * such reference fails "resource ... not found".
 *
 * The table is linked under the LIBRARY's package name, since aapt2 resolves an unqualified reference by the
 * compiling package's name, and at package id 0x7e, because the library's own link takes 0x7f and an included
 * table can't share it. Ids are throwaway either way: the app assigns the real ones when it links.
 *
 * [resDirs] go lowest priority first, each later one an overlay over the earlier (as the app's merge orders
 * them). A failed link is not the library's error: it warns and drops the table, leaving `generateR` to link as
 * before, which still succeeds for a library that references nothing outside itself.
 */
internal class LinkLibraryDependencyResourcesTask(
    override val name: TaskName,
    private val resDirs: List<Path>,
    private val androidJar: Path,
    private val packageName: String,
    private val minSdk: Int,
    private val compiledDir: Path,
    private val scratchDir: Path,
    private val table: Path,
    private val aapt2: Aapt2,
) : Task {
    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            dirPaths("res", resDirs)
            property("package", packageName)
            property("androidJar", androidJar.toString())
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { filePath("table", table) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        Files.deleteIfExists(table)
        // A table to resolve references against, never packaged: PNGs are stored as they are.
        val compile = aapt2.compile(resDirs, compiledDir, crunch = false)
        val archives = compile.archives
        if (!compile.result.success || archives.isEmpty()) {
            if (!compile.result.success) ctx.warn("Could not compile the dependencies' resources; ${name.value} skipped")
            return TaskResult.Success
        }
        val manifest = scratchDir.resolve("AndroidManifest.xml")
        Files.createDirectories(scratchDir)
        manifest.writeText(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"$packageName\"/>\n"
        )
        val r = aapt2.link(
            archives.take(1), manifest, androidJar, packageName, emptyList(), minSdk, minSdk,
            scratchDir.resolve("gen"), table,
            overlays = archives.drop(1),
            packageId = DEPENDENCY_PACKAGE_ID,
        )
        if (!r.success) {
            Files.deleteIfExists(table)
            ctx.warn("Could not link the dependencies' resources; ${name.value} skipped")
            ctx.debug(r.log.joinToString("\n"))
        }
        return TaskResult.Success
    }

    private companion object {
        const val DEPENDENCY_PACKAGE_ID = 0x7e
    }
}

/**
 * `aapt2 compile`: compile each `res/` dir into a flat-file archive under [outDir].
 *
 * [crunch] is whether PNGs are recompressed to make the APK smaller. That is nearly all of this task's time
 * for a project with images (sixty 384 px PNGs: 12 s crunched, 23 ms not, on a desktop), so only a release
 * build does it, as with the Android Gradle plugin, whose debug build type does not crunch either.
 */
internal class Aapt2CompileTask(
    override val name: TaskName,
    private val resDirs: List<Path>,
    private val outDir: Path,
    private val aapt2: Aapt2,
    private val crunch: Boolean = true,
) : Task {
    override val inputs: TaskInputs get() = TaskInputsImpl().apply {
        dirPaths("res", resDirs)
        property("crunch", crunch)
    }
    override val outputs: TaskOutputs
        get() = TaskOutputsImpl().apply {
            dirPath(
                "compiled", outDir
            )
        }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        Files.createDirectories(outDir)
        val r = aapt2.compile(resDirs, outDir, crunch)
        ctx.reportTool("aapt2", ResourceMergeMap.remapped(r.result, resDirs), DiagnosticKind.RESOURCE)
        return if (r.result.success) TaskResult.Success else TaskResult.Failed("aapt2 compile failed")
    }
}

/** Link timing to the app log (logcat on device), where a device measurement reads it. */
private val linkPerf by lazy { dev.ide.platform.log.Log.logger("build.perf") }

/** `aapt2 link`: merge compiled archives + manifest into `resources.ap_` and emit `R.java`. */
internal class Aapt2LinkTask(
    override val name: TaskName,
    private val compiledDir: Path,
    private val manifest: Path,
    private val androidJar: Path,
    private val customPackage: String,
    private val extraPackages: List<String>,
    private val minSdk: Int,
    private val targetSdk: Int,
    private val versionCode: Int,
    private val versionName: String,
    private val genJavaDir: Path,
    private val resourcesAp: Path,
    private val aapt2: Aapt2,
    /** When set, aapt2 `--proguard` writes the manifest/layout keep rules here for the R8 minify task. */
    private val proguardRules: Path? = null,
    /** When true, link to proto resources (the input form R8's resource shrinker reads). */
    private val protoFormat: Boolean = false,
    /** The merged res dir [compiledDir] was compiled from, so an error in it names the user's file instead. */
    private val mergedRes: Path? = null,
    /** When set, aapt2 also writes the app's symbol table (`R.txt`, final ids) here: the source of non-transitive
     *  library R classes (see [GenerateRJarTask]). */
    private val rTxt: Path? = null,
    /**
     * Compiled resources of lower priority than [compiledDir], lowest first (dependency modules', libraries'),
     * when they are compiled apart from the project's own. Linked as the base, with every tier above the first
     * an aapt2 overlay, so a higher tier's resource replaces a lower one's of the same name.
     */
    private val lowerTiers: List<Path> = emptyList(),
    /** The merged dirs [lowerTiers] were compiled from, for the same error mapping as [mergedRes]. */
    private val lowerMergedRes: List<Path> = emptyList(),
    /**
     * Where each resource's id is kept from one link to the next, or null to let aapt2 assign them afresh.
     *
     * aapt2 numbers a type's resources in name order, so adding one string renumbers every string after it,
     * the libraries' included. Every library's R then changes, and R is regenerated and dexed again whole,
     * for one new name. Carried over, an existing resource keeps its id and a new one takes a free id, so only
     * the R classes that gained a field change. Not a task input: it is this task's own previous output.
     */
    private val idsFile: Path? = null,
    /**
     * Gives the table to link against for an `android.jar`, when there is a faster form of it than the jar
     * ([dev.ide.android.support.tools.FrameworkTable]). Called when the task runs. The link's output is the same.
     */
    private val frameworkTable: ((Path) -> Path)? = null,
    /**
     * aapt2 `--non-final-ids`: the app's `R.java` with non-final ids, for a variant whose resources R8 shrinks. The
     * Kotlin compile reads these sources, so a final id would be inlined there whatever R.jar holds (#1819).
     */
    private val nonFinalIds: Boolean = false,
    /**
     * The manifests merged into [manifest], highest priority first and the module's main one last, so an error
     * aapt2 finds in the manifest names the user's file (see [ManifestSourceMap]).
     */
    private val sourceManifests: List<Path> = emptyList(),
) : Task {
    private fun archivesIn(dir: Path): List<Path> =
        if (Files.isDirectory(dir)) Files.list(dir).use { s ->
            s.filter { it.toString().endsWith(".zip") }.sorted().collect(Collectors.toList())
        }
        else emptyList()

    /** The base archives and the overlays above them: the lowest tier that compiled anything is the base. */
    private fun linkInputs(): Pair<List<Path>, List<Path>> {
        // listOf(): a Path is an Iterable of its own name elements, so `list + path` would add those instead.
        val tiers = (lowerTiers + listOf(compiledDir)).map { archivesIn(it) }.filter { it.isNotEmpty() }
        return (tiers.firstOrNull() ?: emptyList()) to tiers.drop(1).flatten()
    }

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            dirPaths("compiled", listOf(compiledDir))
            dirPaths("lowerTiers", lowerTiers)
            filePaths("manifest", listOf(manifest))
            property("package", customPackage)
            property("extraPackages", extraPackages.joinToString(":"))
            property("minSdk", minSdk)
            property("targetSdk", targetSdk)
            property("versionCode", versionCode)
            property("versionName", versionName)
            property("androidJar", androidJar.toString())
            property("proguard", proguardRules != null)
            property("proto", protoFormat)
            property("nonFinalIds", nonFinalIds)
        }
    override val outputs: TaskOutputs
        get() = TaskOutputsImpl().apply {
            filePath("ap", resourcesAp)
            dirPath("R", genJavaDir)
            proguardRules?.let { filePath("proguard", it) }
            rTxt?.let { filePath("rTxt", it) }
        }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val (base, overlays) = linkInputs()
        val newIds = idsFile?.resolveSibling(idsFile.fileName.toString() + ".new")
        val framework = frameworkTable?.let { runCatching { it(androidJar) }.getOrNull() } ?: androidJar
        fun link(stable: Path?) = aapt2.link(
            base,
            manifest,
            framework,
            customPackage,
            extraPackages,
            minSdk,
            targetSdk,
            genJavaDir,
            resourcesAp,
            versionCode,
            versionName,
            proguardRules = proguardRules,
            nonFinalIds = nonFinalIds,
            protoFormat = protoFormat,
            overlays = overlays,
            rTxt = rTxt,
            stableIds = stable,
            emitIds = newIds,
        )
        val kept = idsFile?.takeIf { Files.isRegularFile(it) }
        val t0 = System.nanoTime()
        var r = link(kept)
        val tLinked = System.nanoTime()
        // Ids that no longer fit (a resource that changed type, a package renamed) fail the link; they are a
        // convenience, so the link is done again without them rather than failing the build.
        if (!r.success && kept != null) {
            runCatching { Files.deleteIfExists(kept) }
            val fresh = link(null)
            if (fresh.success) r = fresh
        }
        if (r.success && idsFile != null && newIds != null && Files.isRegularFile(newIds)) {
            runCatching { Files.move(newIds, idsFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
        }
        val tIds = System.nanoTime()
        val located = ResourceMergeMap.remapped(r, listOfNotNull(mergedRes) + lowerMergedRes)
        ctx.reportTool("aapt2", ManifestSourceMap.remapped(located, manifest, sourceManifests), DiagnosticKind.RESOURCE)
        val tReported = System.nanoTime()
        linkPerf.info(
            "aapt2Link: aapt2=${(tLinked - t0) / 1_000_000}ms ids=${(tIds - tLinked) / 1_000_000}ms " +
                "report=${(tReported - tIds) / 1_000_000}ms framework=${framework.fileName} overlays=${overlays.size}",
        )
        return if (r.success) TaskResult.Success else TaskResult.Failed("aapt2 link failed")
    }
}

/**
 * `generateViewBinding<Variant>`: when `buildFeatures { viewBinding }` is on, generate the real
 * `<namespace>.databinding.<Layout>Binding` Java per layout (the build counterpart of the editor's synthetic
 * binding classes — same shape, via [LayoutBindingModel]/[ViewBindingJavaSource]). Runs after the layouts
 * exist and before `compileKotlin`/`compileJava`, emitting into [outDir] which joins their source roots.
 */
/**
 * `generateBuildConfig`: write the variant's `<namespace>.BuildConfig` (see [dev.ide.android.support.BuildConfigs]).
 * The source text itself is the task's input, so a changed field, version or build type regenerates it and
 * nothing else does.
 */
internal class GenerateBuildConfigTask(
    override val name: TaskName,
    private val packageName: String,
    private val source: String,
    private val outDir: Path,
) : Task {
    override val inputs: TaskInputs get() = TaskInputsImpl().apply { property("source", source) }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { dirPath("buildConfig", outDir) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        withContext(Dispatchers.IO) {
            if (Files.isDirectory(outDir)) Files.walk(outDir).use { s ->
                s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
            val dir = outDir.resolve(packageName.replace('.', '/'))
            Files.createDirectories(dir)
            dir.resolve("BuildConfig.java").writeText(source)
        }
        return TaskResult.Success
    }
}

internal class GenerateViewBindingTask(
    override val name: TaskName,
    private val resDirs: List<Path>,   // the module's OWN res roots — ViewBinding generates from own layouts
    private val namespace: String,
    private val outDir: Path,
) : Task {
    /** Only layout XML drives ViewBinding; fingerprint those files, not whole res dirs (a values edit is inert). */
    private fun layoutFiles(): List<Path> = resDirs.filter { Files.isDirectory(it) }.flatMap { res ->
        Files.list(res).use { dirs ->
            dirs.filter { Files.isDirectory(it) && it.fileName.toString().substringBefore('-') == "layout" }
                .collect(Collectors.toList())
        }.flatMap { dir ->
            Files.list(dir).use { s ->
                s.filter { Files.isRegularFile(it) && it.toString().endsWith(".xml") }.collect(Collectors.toList())
            }
        }
    }

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            filePaths("layouts", layoutFiles())
            property("namespace", namespace)
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { dirPath("viewbinding", outDir) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        withContext(Dispatchers.IO) {
            // Regenerate cleanly so a deleted/renamed layout's stale binding doesn't linger on the source path.
            if (Files.isDirectory(outDir)) Files.walk(outDir).use { s ->
                s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
            Files.createDirectories(outDir)
        }
        val bindings = LayoutBindingModel.bindingsFor(resDirs, namespace)
        val pkgDir = LayoutBindingModel.packageName(namespace).replace('.', '/')
        withContext(Dispatchers.IO) {
            val dir = outDir.resolve(pkgDir)
            Files.createDirectories(dir)
            for (b in bindings) {
                dir.resolve("${b.simpleName}.java").writeText(ViewBindingJavaSource.emit(b, namespace))
            }
        }
        ctx.debug("Generated ${bindings.size} ViewBinding class(es)")
        return TaskResult.Success
    }
}

/**
 * `generateRFile`: package the aapt2-generated `R.java` directly into **`R.jar`** bytecode — AGP's
 * `compile_and_runtime_not_namespaced_r_class_jar`. With `--extra-packages` aapt2 emits the WHOLE resource
 * table once per dependency package, millions of lines across dozens of huge `R` classes; ecj retains every
 * binding for the whole invocation and OOMs the heap-capped, in-process on-device build. An `R` is nothing but
 * int/int[] constants, so emit it as bytecode (exactly what AGP's `R.jar` does). `R.jar` then joins the compile
 * classpath and the dex inputs in place of compiling `R.java`. See [RBytecodeGenerator].
 */
internal class GenerateRJarTask(
    override val name: TaskName,
    private val genJavaDir: Path,
    private val outJar: Path,
    /** Non-transitive library R: the app's `R.txt` (final ids) and each dependency library's package + `R.txt`.
     *  Null keeps aapt2's own R classes, every `--extra-packages` one included. */
    private val appRTxt: Path? = null,
    private val librarySymbols: List<Pair<String, Path>> = emptyList(),
    /** Library packages with no `R.txt`, which get the app's whole table (see [RBytecodeGenerator.writeAppJar]). */
    private val wholeTablePackages: List<String> = emptyList(),
    /**
     * The same classes again as two jars, the app's R and the libraries', for dexing. A jar is dexed whole, and
     * the libraries' R does not change when the app gains a resource, so apart it is dexed once and found in
     * the cache after that. [outJar] stays the one jar the compiler and the preview read.
     */
    private val dexJars: RBytecodeGenerator.SplitJars? = null,
    /** Non-final ids, for a variant whose resources R8 shrinks (see [RBytecodeGenerator.writeAppJar]). */
    private val nonFinal: Boolean = false,
) : Task {
    private fun rSources(): List<Path> =
        if (!Files.isDirectory(genJavaDir)) emptyList()
        else Files.walk(genJavaDir).use { s ->
            s.filter { Files.isRegularFile(it) && it.fileName.toString() == "R.java" }.collect(Collectors.toList())
        }

    override val inputs: TaskInputs get() = TaskInputsImpl().apply {
        filePaths("rSources", rSources())
        appRTxt?.let { filePaths("appRTxt", listOf(it)) }
        property("libraries", librarySymbols.joinToString(":") { it.first })
        property("wholeTable", wholeTablePackages.joinToString(":"))
        property("nonFinal", nonFinal.toString())
        filePaths("libraryRTxt", librarySymbols.map { it.second }.filter { Files.exists(it) })
    }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply {
        filePath("rJar", outJar)
        dexJars?.let { filePath("appRJar", it.app); filePath("libraryRJar", it.libraries) }
    }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val res = withContext(Dispatchers.IO) {
            runCatching {
                if (appRTxt != null) RBytecodeGenerator.writeAppJar(rSources(), appRTxt, librarySymbols, outJar, wholeTablePackages, dexJars, nonFinal)
                else RBytecodeGenerator.writeJar(rSources(), outJar)
            }
        }
        return res.fold(
            onSuccess = { TaskResult.Success },
            onFailure = { TaskResult.Failed("R.jar generation failed: ${it.message}") },
        )
    }
}

/**
 * `generateAarR`: package an `R` class per dependency-AAR package into **`aar-R.jar`**, generated from each
 * AAR's `R.txt` symbol table. An AAR ships no `R` of its own, so a consumer has to make one. An app already
 * does, as a by-product of its own aapt2 link (`--extra-packages` over the merged table); a LIBRARY module
 * links only its own resources and so has nowhere to get `com.google.android.material.R.attr.x` from — this
 * task is that source, joining the library's compile classpath (compile-only, never dexed: the app's final
 * `R` supplies the real ids at runtime). See [RBytecodeGenerator.writeSymbolJar].
 */
internal class GenerateAarRJarTask(
    override val name: TaskName,
    /** Each dependency AAR's manifest package paired with its `R.txt`. */
    private val symbolTables: List<Pair<String, Path>>,
    private val outJar: Path,
) : Task {
    override val inputs: TaskInputs get() = TaskInputsImpl().apply {
        property("packages", symbolTables.map { it.first }.sorted().joinToString(":"))
        filePaths("rTxt", symbolTables.map { it.second })
    }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { filePath("aarRJar", outJar) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val res = withContext(Dispatchers.IO) { runCatching { RBytecodeGenerator.writeSymbolJar(symbolTables, outJar) } }
        return res.fold(
            onSuccess = { ctx.debug("generateAarR -> $it class(es) for ${symbolTables.size} AAR package(s)"); TaskResult.Success },
            onFailure = { TaskResult.Failed("AAR R.jar generation failed: ${it.message}") },
        )
    }
}

/**
 * `compileJava`: compile the variant's Java sources against the Android classpath. The generated `R.java` is
 * NOT compiled here — it is packaged as `R.jar` by [GenerateRJarTask] and reaches this task on [classpath].
 * Only non-`R` generated files (e.g. `Manifest.java`) under [genJavaDir] are compiled alongside the sources.
 */
internal class AndroidCompileTask(
    override val name: TaskName,
    private val sourceRoots: List<Path>,
    private val genJavaDir: Path,
    private val classpath: List<Path>,   // android.jar (compileOnly) + dependency outputs/jars
    private val outClasses: Path,
    private val level: String,
    /** ecj `-bootclasspath`: empty on the desktop (host JRE), `android.jar` + desugar stubs on ART. */
    private val bootClasspath: List<Path>,
    /** Additional generated source roots (e.g. ViewBinding) to compile alongside [sourceRoots] + [genJavaDir]. */
    private val extraGenDirs: List<Path> = emptyList(),
    /** The module's derived-output directories, skipped where one sits inside a source root. */
    private val excludedDirs: Set<Path> = emptySet(),
) : Task {
    // NB: `sourceRoots + genJavaDir` would bind Collection.plus(Iterable) — a Path is an Iterable<Path>
    // of its name components — and silently scatter the gen dir into segments. Append as a single element.
    private fun javaIn(roots: List<Path>): List<Path> =
        roots.flatMap { root ->
            contentFilesUnder(root, excludedDirs).filter { Files.isRegularFile(it) && it.toString().endsWith(".java") }
        }

    // The generated `R.java` is excluded — it is packaged as `R.jar` by [GenerateRJarTask] and arrives on
    // [classpath]. Any OTHER generated file (e.g. aapt2's `Manifest.java`, plain constants) IS compiled.
    private fun sources(): List<Path> =
        javaIn(sourceRoots + extraGenDirs) + javaIn(listOf(genJavaDir)).filterNot { it.fileName.toString() == "R.java" }

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            filePaths("sources", sources())
            filePaths("classpath", classpath)
            property("level", level)
        }
    override val outputs: TaskOutputs
        get() = TaskOutputsImpl().apply {
            dirPath(
                "classes", outClasses
            )
        }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        // Incremental: only the changed sources are recompiled when nothing else can be affected, and the
        // output holds exactly the classes of the current sources, so a deleted class is not dexed.
        val r = withContext(Dispatchers.IO) {
            IncrementalJavaCompiler().compile(sources(), classpath, outClasses, level, bootClasspath = bootClasspath)
        }
        ctx.debug("${name.value}: ${r.mode.name.lowercase()} compile of ${r.recompiledSources.size} source(s)")
        val result = JdtBatchCompiler.Result(r.success, r.messages, r.diagnostics)
        ctx.reportJavaProblems(result)
        return if (r.success) TaskResult.Success else TaskResult.Failed(javaFailureSummary(result))
    }
}

/**
 * `compileKotlin`: K2 codegen of the variant's Kotlin sources into a `kotlin-classes` dir, ahead of
 * `compileJava`. The module's Java sources + generated `R.java` are handed to kotlinc as resolution-only
 * inputs (Kotlin may reference same-module Java types and `R`); only `.kt` produce `.class`. The Java
 * compile then puts this output on its classpath, and the dexer dexes it alongside the Java classes.
 */
internal class AndroidKotlinCompileTask(
    private val module: Module,
    override val name: TaskName,
    private val sourceRoots: List<Path>,
    private val genJavaDir: Path,        // R.java etc. — interop resolution input, not emitted
    private val classpath: List<Path>,   // android.jar (+ desugar stubs) + dependency outputs/jars + R classes
    private val outClasses: Path,        // the kotlin-classes output dir
    private val level: String,
    /** K2 bootclasspath: empty on the desktop (host JDK), `android.jar` + desugar stubs on ART. */
    private val bootClasspath: List<Path>,
    private val compiler: IncrementalKotlinCompiler,
    /** Kotlin compiler plugins to apply (those whose `appliesTo` matches the module). */
    private val plugins: List<KotlinCompilerPlugin> = BUILTIN_KOTLIN_COMPILER_PLUGINS,
    /** Additional generated source roots (e.g. ViewBinding) fed to kotlinc for resolution, like [genJavaDir]. */
    private val extraGenDirs: List<Path> = emptyList(),
) : Task {
    /** The module's derived-output directories, skipped where one sits inside a source root. */
    private val excludedDirs: Set<Path> = module.derivedOutputDirs()

    private fun walk(roots: List<Path>, ext: String): List<Path> =
        roots.flatMap { root ->
            contentFilesUnder(root, excludedDirs).filter { Files.isRegularFile(it) && it.toString().endsWith(ext) }
        }

    private fun kotlinSources(): List<Path> = walk(sourceRoots, ".kt")
    private fun javaSources(): List<Path> = walk(sourceRoots + listOf(genJavaDir) + extraGenDirs, ".java")

    /**
     * The sources under the roots the `[kotlin]` facet marks common: a KMP module imported for its Android
     * target compiles `commonMain` and `androidMain` as one, and only naming the common half lets an `expect`
     * and its `actual` coexist in it (see [KotlinFacet.commonSourceRoots]).
     */
    private fun optIns(): List<String> = module.facets.get(KotlinFacet.KEY)?.optIns.orEmpty()

    private fun commonSources(kt: List<Path>): List<Path> {
        val roots = module.facets.get(KotlinFacet.KEY)?.commonSourceRoots.orEmpty()
        if (roots.isEmpty()) return emptyList()
        val dirs = roots.map { moduleDir(module).resolve(it).toAbsolutePath().normalize() }
        return kt.filter { file -> file.toAbsolutePath().normalize().let { path -> dirs.any { path.startsWith(it) } } }
    }

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            val kt = kotlinSources()
            filePaths("kotlinSources", kt)
            filePaths("javaSources", javaSources())
            filePaths("classpath", classpath)
            property("level", level)
            // Which sources are common changes what compiles, so it is an input like the language level.
            filePaths("commonSources", commonSources(kt))
            property("optIns", optIns().joinToString(","))
        }
    override val outputs: TaskOutputs
        get() = TaskOutputsImpl().apply {
            dirPath(
                "classes", outClasses
            )
        }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val kt = kotlinSources()
        // No Kotlin (left): the compiler drops what an earlier build emitted, since this output is always
        // jarred and dexed and a deleted or no longer generated class must not ship.
        if (kt.isEmpty()) compiler.compile(emptyList(), emptyList(), classpath, outClasses, level)
        Files.createDirectories(outClasses)
        if (kt.isEmpty()) return TaskResult.Success
        // Apply the compiler plugins that match the module (e.g. Compose when the runtime is on the classpath).
        val resolved = plugins.resolveFor(module, classpath + bootClasspath)
        val r = ctx.withHeartbeat("Compiling Kotlin") {
            compiler.compile(
                kt, javaSources(), classpath, outClasses, level,
                bootClasspath = bootClasspath,
                compilerPlugins = resolved.classpaths, pluginOptions = resolved.options,
                commonSources = commonSources(kt),
                optIns = optIns(),
                status = { ctx.info(it) },
            )
        }
        ctx.reportKotlinProblems(r)
        return if (r.success) TaskResult.Success else TaskResult.Failed(kotlinFailureSummary(r))
    }
}

/**
 * `dexBuilder<Variant>`: AGP's single dex-archive builder ([com.android.build.gradle.internal.tasks]
 * `DexArchiveBuilderTask`). It dexes the three input scopes AGP partitions — the project's own classes,
 * sub-module jars, and external-library jars (`projectClasses`/`subProjectClasses`/`externalLibClasses`) —
 * into per-scope dex archives (per-class `.dex` via [Dexer.dexArchive]) under [projectDexRoot]/
 * [subDexRoot]/[extDexRoot].
 *
 * Incrementality is internal and content-addressed: each input is archived into `<scope>/<contentHash>/`,
 * so an unchanged input's bucket already exists and is left untouched (never re-dexed), a changed input
 * gets a fresh hash bucket, and stale buckets are pruned. The engine still skips the whole task when no
 * input changed; when it does run, only new/changed inputs are dexed — the same effect AGP gets from
 * Gradle's `InputChanges`, without an in-task incremental API in this engine. The archives are combined by
 * the scope merge tasks ([DexMergeTask]: `mergeProjectDex`/`mergeLibDex`/`mergeExtDex`/`mergeDex`).
 */
internal class DexArchiveBuilderTask(
    override val name: TaskName,
    private val projectClasses: List<Path>,      // the app/project's compiled class dirs (Java + Kotlin output)
    private val subProjectJars: List<Path>,      // dependency module `jar` artifacts
    private val externalJars: List<Path>,        // external library jars (incl. AAR classes.jar)
    private val androidJar: Path,
    private val minApi: Int,
    private val release: Boolean,
    private val stagingJar: Path,                 // the project class dir is jarred here before archiving
    private val projectDexRoot: Path,
    private val subDexRoot: Path,
    private val extDexRoot: Path,
    private val dexer: Dexer,
    private val dexCacheRoot: Path? = null,   // global content-addressed library-dex cache (null = per-project only)
    private val desugaredLibConfig: Path? = null, // core-library-desugaring config (null = disabled, behaves as before)
    // The app's generated `R.jar`: dexed into its OWN archive root ([rDexRoot]), NOT the external scope, and merged
    // into the project dex layer (AGP keeps R in the project scope). Excluded from the external desugaring universe
    // and its cache digest — R holds only resource-id constants (no type any library desugars against) yet changes
    // on every resource edit, so were it in the ext scope it would bust the shared cache and force mergeExtDex to
    // re-merge every library. Keeping it separate makes the external scope stable across resource edits.
    private val rJars: List<Path> = emptyList(),
    private val rDexRoot: Path? = null,
    // When false, external libraries stay on the desugaring universe/classpath (so project + sub-module dexing
    // resolves against them) but are NOT archived here — a separate [DexExternalLibsTask] dexes the whole external
    // classpath in one forked big-heap pass instead (the fast fresh path for desugaring builds). True keeps the
    // per-library archive + [DexMergeTask] merge (cross-project per-lib reuse; used when no desugaring applies).
    private val archiveExternalScope: Boolean = true,
    // Pre-dexed libraries installed into the shared cache before any library is dexed here (see DexPackSource).
    private val dexPack: dev.ide.android.support.pack.DexPackSource? = null,
    // False dexes the library scopes only and leaves [projectDexRoot] alone: the minify path's out-of-memory
    // fallback, where R8 has already dexed the project's own code (see [R8LibraryFallback]).
    private val archiveProjectScope: Boolean = true,
) : Task {
    /** The first recognized dex error of a run, so the task's failure summary names the actual cause (e.g. a
     *  duplicate class) instead of a generic "dexBuilder failed". Set from the humanized dexer output. */
    private val firstFailure = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private fun recordFailure(log: List<String>) { DexDiagnostics.firstError(log)?.let { firstFailure.compareAndSet(null, it) } }

    /** A cache key for the desugaring config: empty when disabled, so all cache namespaces are byte-identical
     *  to the no-desugaring build. Non-empty (content hash) when enabled, so toggling it busts stale dex. */
    private fun desugarConfigKey(): String =
        desugaredLibConfig?.takeIf { Files.exists(it) }?.let { DexArchives.fileHash(it) } ?: ""

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            dirPaths("project", projectClasses)
            filePaths("sub", subProjectJars)
            filePaths("ext", externalJars)
            filePaths("r", rJars)
            property("dexFormat", DEX_CACHE_FORMAT)
            property("minApi", minApi)
            property("release", release)
            property("androidJar", androidJar.toString())
            // ":stamped": the library roots carry the configuration they were archived under since
            // [SharedLibraryDexer.retireOlderArchives] holds it. A project archived before that may hold
            // libraries converted under another runtime, or under none, and is up to date as far as its other
            // inputs go: the suffix runs it once more, which is when the roots are checked.
            desugarConfigKey().takeIf { it.isNotEmpty() }?.let { property("desugarConfig", "$it:stamped") }
        }
    override val outputs: TaskOutputs
        get() = TaskOutputsImpl().apply {
            dirPath("projectDex", projectDexRoot)
            dirPath("subDex", subDexRoot)
            dirPath("extDex", extDexRoot)
            rDexRoot?.let { dirPath("rDex", it) }
        }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        // A library's desugaring classpath is the type-universe D8 needs to resolve interface hierarchies for
        // default/static-interface-method (and lambda) desugaring below the native API level. AGP scopes it by
        // dependency direction (deps point down): an EXTERNAL library never depends on your sub-modules, app, or
        // R, so its classpath — and thus its dex cache key — is the external-library set ALONE. A SUB-module can
        // depend on external libs (and other subs), so its universe is sub + ext. Scoping this way (rather than
        // one flat universe) is what keeps the external library cache stable when you edit app code, a resource,
        // or a sub-module. The dexing + shared cache is shared with the layout preview via [SharedLibraryDexer].
        val libDexer = SharedLibraryDexer(
            dexer, androidJar, minApi, release, dexCacheRoot, desugaredLibConfig,
            log = { ctx.debug(it) },
            checkCanceled = { ctx.checkCanceled() },
            reportDiagnostics = { ctx.reportTool("d8", it, DiagnosticKind.DEX) },
            onFailure = { firstFailure.compareAndSet(null, it) },
            dexPack = dexPack,
        )
        // One library-hash cache for every project and for the prefetch, beside the shared dex cache: a new project's
        // first build otherwise re-hashed every library jar the prefetch had just hashed (~0.7 s on a 2 GB device).
        val hashCacheDir = dexCacheRoot?.resolve(SharedLibraryDexer.SHARED_HASHES) ?: subDexRoot.parent ?: subDexRoot
        val tUniverse = System.nanoTime()
        // External scope: universe = external libs alone. R.jar rides along as an [extraDexJars] entry so it gets a
        // content-hash bucket (dexable) WITHOUT entering the desugaring universe or its cache digest.
        val extUniverse = libDexer.computeUniverse(externalJars, hashCacheDir, extraDexJars = rJars)
        // Sub-module + project scope: universe = sub + ext (subs and the app desugar against both). Reuse the ext
        // universe when there are no sub-modules (the common single-app case) to avoid a second hashing pass.
        val subUniverse =
            if (subProjectJars.isEmpty()) extUniverse
            else libDexer.computeUniverse(subProjectJars + externalJars, hashCacheDir)
        dev.ide.platform.log.Log.logger("build.perf").info(
            "dexBuilder: library set hashed in ${(System.nanoTime() - tUniverse) / 1_000_000}ms (${externalJars.size} external, ${subProjectJars.size} module jar(s))")

        // The scopes are independent — distinct archive roots, distinct inputs, and the one piece of shared mutable
        // state (the `.hashcache` sidecar, which is not thread-safe) has already been written by the universe
        // computation above — so archive them CONCURRENTLY. Run one after another, a scope with a single input left
        // all but one worker idle: the app's R.jar is one jar that dexes single-threaded and went LAST, after the
        // libraries (and on a small device it is not cheap — ≈50 dependency-package R classes, GC-bound), while the
        // project archive went first, alone. Overlapped, both hide inside the library fan-out; measured on-device,
        // R.jar's whole ~2s ran inside the external scope's window instead of after it.
        //
        // The LIBRARY scopes share one [SharedLibraryDexer.ScopeBudget], sized as the largest of them would have
        // sized itself, so their combined fan-out is what the heap model behind the plan was calibrated for. The
        // project archive deliberately stays outside that budget (see [archiveProject]).
        val budget = scopeBudget(subProjectJars.size + externalJars.size + rJars.size)
        val ok = coroutineScope {
            val scopes = ArrayList<kotlinx.coroutines.Deferred<Boolean>>(4)
            if (archiveProjectScope) scopes.add(async(Dispatchers.IO) { archiveProject(ctx, subUniverse) })
            // Libraries are atomic jars → per-jar content-hash buckets (a changed lib re-dexes alone).
            scopes.add(async(Dispatchers.IO) { libDexer.dexScope(subProjectJars, subDexRoot, subUniverse, budget) })
            // External libs stay in the universe above (project/sub desugar against them) but may be dexed elsewhere
            // (one-pass forked; see [DexExternalLibsTask]) rather than archived here.
            if (archiveExternalScope) {
                scopes.add(async(Dispatchers.IO) { libDexer.dexScope(externalJars, extDexRoot, extUniverse, budget) })
            }
            // R.jar into its OWN archive root (merged into the project layer downstream). It has nothing to desugar,
            // so the ext libs on its classpath are harmless; it re-dexes alone on a resource edit and never touches
            // the external scope's archives (so mergeExtDex stays up-to-date). Its cost is R's SIZE, not the
            // classpath — and it's GC-bound, so throwing D8 threads at it made it slower, not faster (see
            // DexConcurrency.archivePlanFor); overlapping it with the other scopes is what actually hides it.
            if (rDexRoot != null && rJars.isNotEmpty()) {
                scopes.add(async(Dispatchers.IO) { libDexer.dexScope(rJars, rDexRoot, extUniverse, budget) })
            }
            scopes.awaitAll().all { it }
        }
        return if (ok) TaskResult.Success else TaskResult.Failed(firstFailure.get() ?: "dexBuilder failed")
    }

    /**
     * The `R` classes come exclusively from the `R.jar` (dexed in the external scope). Never dex an `R.class`
     * from the *project* scope: a build that predates the `R.jar` path compiled the whole gen tree
     * (`R.java` + every `--extra-package` `R`) straight into this class output, and those `.class` are not
     * cleaned when the compile switches to excluding `R.java`. Dexing them would define every `R` type in BOTH
     * the project scope (an earlier `classes*.dex`) and the external `R.jar` scope (a later one); ART resolves
     * the FIRST definition, so the stale project-scope `R` wins — and once a resource edit shifts the ids, its
     * constants no longer match the packaged `resources.arsc` (e.g. `R.styleable.AppCompatTheme`'s
     * `windowActionBar` slot points at the wrong attr → AppCompat's "You need to use a Theme.AppCompat theme"
     * check fails). Excluding them here is cache-proof and self-healing: the omitted classes fall into
     * [archiveProject]'s `removed` set, so the next build deletes their stale project-scope `.dex`.
     */
    private fun isGeneratedRClass(fileName: String): Boolean = fileName == "R.class" || fileName.startsWith("R\$")

    /**
     * The worker budget the concurrently-archived LIBRARY scopes share, for [total] library inputs across all of
     * them. A dexer that plans its own archive fan-out ([OffHeapArchiveDexer]) still decides; otherwise it is the
     * in-process heap model.
     */
    private fun scopeBudget(total: Int): SharedLibraryDexer.ScopeBudget {
        (dexer as? OffHeapArchiveDexer)?.let {
            val p = it.offHeapArchivePlan(total)
            return SharedLibraryDexer.ScopeBudget(p.concurrency, p.threadsPerInvocation)
        }
        val p = DexConcurrency.archivePlan(total)
        return SharedLibraryDexer.ScopeBudget(p.workers, p.threadsPerInvocation)
    }

    /**
     * Project scope, per class file: archive only the `.class` files whose content changed (tracked in a
     * `.classmanifest`), so editing one class re-dexes just it. Changed classes are the D8 *program*; the
     * unchanged ones + library jars are the desugaring *classpath* so a changed class still sees its siblings.
     * D8's `DexFilePerClassFile` writes `<class>.dex` straight into [projectDexRoot]; the merge resolves them.
     */
    private fun archiveProject(ctx: TaskContext, universe: SharedLibraryDexer.Universe): Boolean {
        Files.createDirectories(projectDexRoot)
        // Collect across every project-class root (Java output + Kotlin output) keyed by package-relative
        // path; a later root wins a (rare) name clash. Relpaths from distinct roots don't otherwise collide.
        val byRel = LinkedHashMap<String, Path>()
        val perRoot =
            LinkedHashMap<String, Int>()   // root name -> .class count contributed (Java vs Kotlin output)
        for (root in projectClasses.filter { Files.isDirectory(it) }) {
            var n = 0
            Files.walk(root).use { s ->
                s.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") && !isGeneratedRClass(it.fileName.toString()) }
                    .forEach { f ->
                        byRel[root.relativize(f).toString().replace('\\', '/')] = f; n++
                    }
            }
            perRoot[root.fileName.toString()] = n
        }
        val rootSummary =
            projectClasses.joinToString(", ") { "${it.fileName}=${perRoot[it.fileName.toString()] ?: 0}" }
        if (byRel.isEmpty()) {
            ctx.warn("dexBuilder project scope: no class files to dex ($rootSummary) — app code will be absent from the APK")
            DexArchives.clearClassDex(projectDexRoot); return true
        }
        // relpath -> content hash, suffixed with the desugaring-config key so enabling/disabling it re-dexes
        // every class (its dex depends on the config). Empty suffix when disabled = identical to before.
        // When desugaring applies, the classpath rules ([SharedLibraryDexer.DESUGAR_CLASSPATH_RULES]) ride along
        // too, so classes desugared against an older, incomplete classpath re-dex once.
        val cfg = desugarConfigKey()
        val rules = if (universe.desugaringNeeded) ":r${SharedLibraryDexer.DESUGAR_CLASSPATH_RULES}" else ""
        val current =
            byRel.mapValues { (_, f) -> DexArchives.fileHash(f) + (if (cfg.isEmpty()) "" else ":$cfg") + rules + ":$DEX_CACHE_FORMAT" }
        val previous = DexArchives.readClassManifest(projectDexRoot)
        val modified = current.keys.filter { previous[it] != current[it] }     // new or modified
        // A changed class is re-dexed together with every class of its own source-level nest (the outer class
        // and all of its `Outer$...` members), changed or not. From Java 11 the members of a nest name each
        // other (NestHost / NestMembers) and reach each other's privates directly, which D8 has to desugar at
        // EVERY min API, so it refuses a class whose nest mates it cannot see ("requires its nest mates ...
        // (unavailable) to be on program or class path"). An edit that changes the outer class's bytes but
        // leaves a nested listener's identical used to send only the outer class, and the build failed until
        // the output was deleted. Matched by name, so a `$` that is not nesting merely re-dexes a class or two
        // more than it had to.
        val changed = if (modified.isEmpty() || modified.size == current.size) modified else {
            val nests = modified.mapTo(HashSet()) { DexArchives.nestOf(it) }
            current.keys.filter { DexArchives.nestOf(it) in nests }
        }
        val removed = previous.keys - current.keys
        (changed + removed).forEach { DexArchives.deleteClassDex(projectDexRoot, it) }
        ctx.debug("dexBuilder project scope: ${byRel.size} class file(s) [$rootSummary]; ${changed.size} to (re)dex")

        var ok = true
        if (changed.isNotEmpty()) {
            val changedJar = stagingJar.resolveSibling("project-changed.jar")
            val restJar = stagingJar.resolveSibling("project-rest.jar")
            // Strip @kotlin.Metadata from the program classes: the in-process D8/R8 crashes rewriting Kotlin
            // metadata newer than it supports, which drops the dex output (see strippedKotlinMetadata).
            DexArchives.jarClasses(byRel, changed.toSet(), changedJar, stripKotlinMetadata = true)
            val classpath = ArrayList<Path>()
            // The desugaring classpath (the changed class's unchanged siblings + the library universe) is only
            // consulted to desugar interface methods / lambdas / core-lib backports. When none of that applies
            // (see [desugaringNeeded]) skip it entirely — including jarring up the unchanged siblings (restJar).
            if (universe.desugaringNeeded) {
                val unchanged = current.keys - changed.toSet()
                if (unchanged.isNotEmpty()) {
                    DexArchives.jarClasses(byRel, unchanged, restJar); classpath.add(restJar)
                }
                // Library universe, class-deduped so D8 never sees a type twice. Exclude the project's own
                // classes (program + restJar) so a library that redefines one can't collide with them either.
                classpath.addAll(DexArchives.classpathFor(universe.universeByHash.values, universe.classesOf, exclude = current.keys))
            }
            // NOT drawn from the library scopes' shared worker budget, deliberately. This is ONE invocation, it is a
            // real D8 compile of the app's changed classes, and it gates `mergeProjectDex` — so queueing it behind
            // the (dozens of, largely I/O-bound) library jobs competing for that budget put it at the back of the
            // critical path: measured on-device, dexBuilder went 2.1s -> 3.0s on a warm build when it did. Heap is
            // still bounded process-wide by [InProcessDexGate], which every in-process D8 call draws from, so
            // overlapping this with the library fan-out cannot over-commit the heap.
            val r = dexer.dexArchive(
                listOf(changedJar),
                classpath,
                androidJar,
                minApi,
                release,
                projectDexRoot,
                threads = DexConcurrency.plan(1).threadsPerInvocation,
                desugaredLibConfig = desugaredLibConfig,
            )
            ctx.reportTool("d8", r, DiagnosticKind.DEX)
            if (!r.success) {
                ok = false; recordFailure(r.log); ctx.debug("dex archive failed for project classes")
            }
        }
        // Verify every (re)dexed class actually produced a `.dex`. A dexer can report success yet silently drop
        // a class it couldn't process (e.g. D8 choking on Kotlin metadata newer than it supports) — which would
        // leave that class out of the APK (a launch-time ClassNotFoundException). Record ONLY classes whose
        // `.dex` exists, so a dropped class is re-dexed next build instead of being remembered as done; fail the
        // task (naming the casualties) rather than package an APK missing app code.
        val produced =
            current.keys.filter { Files.isRegularFile(projectDexRoot.resolve(DexArchives.dexRelOf(it))) }
                .toSet()
        // `module-info`/`package-info` carry no runtime code, so D8 emits no `.dex` for them — not a drop.
        val dropped =
            current.keys.filter { DexArchives.dexable(it) && it !in produced }   // changed this run or a stale prior drop
        if (dropped.isNotEmpty()) {
            ok = false
            ctx.warn(
                "dexBuilder project scope: ${dropped.size} class(es) produced no .dex and will be ABSENT from the APK " + "(e.g. ${
                    dropped.take(5).joinToString { it.removeSuffix(".class").replace('/', '.') }
                }) — the dexer dropped them, often Kotlin metadata it can't parse")
        }
        // Record a class as done only if it dexed (or never needed to), so a dropped class re-dexes next build.
        DexArchives.writeClassManifest(
            projectDexRoot, current.filterKeys { it in produced || !DexArchives.dexable(it) })
        return ok
    }
}

/**
 * Bumped whenever the bundled D8/R8 (`libs.versions.toml` `r8`) or the archive layout changes, so a tool
 * upgrade can't reuse stale dex from the shared cache. Folded into the cache namespace (see `cacheTag`).
 */
// v2: library programs are dexed with @kotlin.Metadata stripped (DexArchives.strippedJar) — bump so caches
// from the pre-strip format are re-dexed once into the new namespace rather than reused with stale metadata.
internal const val DEX_CACHE_FORMAT = "v2-r8-9.5.29"

/**
 * Stamp of how per-class dex is MERGED into indexed dex, separate from [DEX_CACHE_FORMAT] because a change here
 * leaves the per-class archives (the expensive part) valid and only the merges have to run again.
 *
 * m2: a class is merged in the same bucket as its nested classes (`DexMergeTask.nestRoot`). Merges made by R8
 * 9.5.29 before that could give a lambda the name of an anonymous class (`Outer$1`), so they must not be reused.
 */
internal const val DEX_MERGE_FORMAT = "m2"

/** Content-addressing + bucket bookkeeping for [DexArchiveBuilderTask]'s per-scope dex archives. */
internal object DexArchives {
    /**
     * Content hash of [path] — a dir's sorted (relpath + bytes), a jar/zip's sorted (entryName + bytes),
     * else the raw file bytes. Hashing *content* (not the file/jar bytes, which carry timestamps) keeps an
     * unchanged input's bucket name stable across rebuilds, so it is reused rather than re-dexed.
     */
    fun contentHash(path: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        when {
            Files.isDirectory(path) -> {
                val files = Files.walk(path).use { s ->
                    s.filter { Files.isRegularFile(it) }.sorted().collect(Collectors.toList())
                }
                for (f in files) {
                    md.update(
                        path.relativize(f).toString().replace('\\', '/').toByteArray(Charsets.UTF_8)
                    )
                    md.update(runCatching { Files.readAllBytes(f) }.getOrDefault(ByteArray(0)))
                }
            }

            isZip(path) -> {
                val read = runCatching {
                    ZipFile(path.toFile()).use { zf ->
                        zf.entries().toList().filterNot { it.isDirectory }.sortedBy { it.name }
                            .forEach { e ->
                                md.update(e.name.toByteArray(Charsets.UTF_8))
                                zf.getInputStream(e).use { md.update(it.readBytes()) }
                            }
                    }
                }
                // A jar that ZipFile can't open (ART throws "No entries" on a zero-entry archive, e.g. a
                // resource-only AAR's empty classes.jar) must not crash the whole dex build — hash its raw
                // bytes instead, which still gives a stable per-content fingerprint.
                if (read.isFailure) md.update(runCatching { Files.readAllBytes(path) }.getOrDefault(ByteArray(0)))
            }

            Files.isRegularFile(path) -> md.update(Files.readAllBytes(path))
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }.substring(0, 24)
    }

    /** A short, order-independent digest of a set of content hashes — used to key the shared cache to the
     *  library desugaring universe (so a bucket isn't reused under a different classpath). */
    fun digestOf(hashes: Collection<String>): String {
        val md = MessageDigest.getInstance("SHA-256")
        hashes.sorted().forEach { md.update(it.toByteArray(Charsets.UTF_8)); md.update(0) }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }.substring(0, 16)
    }

    /** The `.class` entry names a jar defines (e.g. `kotlin/jvm/internal/Intrinsics.class`), for class-level
     *  classpath dedup. A non-jar or unreadable input yields the empty set (no class conflict). */
    fun classNamesOf(jar: Path): Set<String> {
        if (!isZip(jar)) return emptySet()
        val out = HashSet<String>()
        runCatching {
            ZipFile(jar.toFile()).use { zf ->
                val e = zf.entries()
                while (e.hasMoreElements()) {
                    val name = e.nextElement().name
                    if (name.endsWith(".class")) out.add(name)
                }
            }
        }
        return out
    }

    /** Content hash of a single file's bytes (`.class` files are deterministic — no timestamps). */
    fun fileHash(file: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(runCatching { Files.readAllBytes(file) }.getOrDefault(ByteArray(0)))
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }.substring(0, 24)
    }

    fun hasDex(dir: Path): Boolean = Files.isDirectory(dir) && Files.walk(dir)
        .use { s -> s.anyMatch { it.toString().endsWith(".dex") } }

    /** How many `.dex` files [dir] holds, recursively (0 for a missing dir). */
    fun countDex(dir: Path): Int {
        if (!Files.isDirectory(dir)) return 0
        return Files.walk(dir).use { s -> s.filter { it.toString().endsWith(".dex") }.count() }.toInt()
    }

    /** The per-class `.dex` path a `DexFilePerClassFile` archive writes for a `.class` at [classRel]. */
    fun dexRelOf(classRel: String): String = classRel.removeSuffix(".class") + ".dex"

    /** Whether D8 emits a `.dex` for [classRel]. `module-info`/`package-info` carry no runtime code, and
     *  classes under `META-INF/versions/` are a multi-release jar's alternate classes (D8 dexes the base
     *  class, not these) — so none of them produce a `.dex`, and the completeness check must not expect one. */
    fun dexable(classRel: String): Boolean =
        !classRel.startsWith("META-INF/") && classRel.substringAfterLast('/')
            .let { it != "module-info.class" && it != "package-info.class" }

    /**
     * Whether [bucket] holds a per-class `.dex` for every dexable class in [jarClasses] (the library jar's
     * `.class` entries). A dexer can report success yet drop a class, and a build that's interrupted (or an
     * older one) can leave a partial bucket; bucket reuse only checks for ANY `.dex` ([hasDex]), so an
     * incomplete bucket would be reused forever — silently omitting that class (a runtime
     * `ClassNotFoundException`). An incomplete bucket is re-dexed rather than reused.
     */
    fun bucketComplete(bucket: Path, jarClasses: Set<String>): Boolean = bucketComplete(bucket) { jarClasses }

    /**
     * [bucketComplete] over a class set the caller only has to produce on a MISS. The per-class scan needs the
     * library jar's `.class` listing, which costs a zip central-directory read per library; taking it lazily lets
     * an already-verified bucket ([bucketVerified]) be accepted without opening the jar at all — and without the
     * caller keeping that class set alive for a library it is not going to dex.
     */
    fun bucketComplete(bucket: Path, jarClasses: () -> Set<String>): Boolean {
        if (bucketVerified(bucket)) return true
        if (!hasDex(bucket)) return false
        if (!jarClasses().all { !dexable(it) || Files.isRegularFile(bucket.resolve(dexRelOf(it))) }) return false
        // A bucket dexed before sentinels existed passes the full scan; record the result so this is the last
        // time it pays for one.
        markBucketVerified(bucket)
        return true
    }

    /**
     * Record that [bucket] has been VERIFIED complete — it holds a `.dex` for every dexable class of the jar whose
     * content hash names it. Only ever written where that has actually been established (a fresh dex that passed
     * the per-class check, a completed copy out of the shared cache, or a full [bucketComplete] scan), so the
     * sentinel states a fact rather than an assumption.
     *
     * It stores the `.dex` count observed at that moment, which is what makes trusting it later safe: a bucket
     * truncated afterwards (an interrupted copy, a partial delete) no longer matches its own record and falls back
     * to the full scan. The [DEX_CACHE_FORMAT] stamp retires sentinels from a different D8 or archive layout,
     * which matters because a module's bucket root — unlike the shared cache — is not namespaced by format.
     *
     * [dexCount] lets a caller that just walked the bucket supply the count instead of paying for another walk.
     * That matters on the shared-cache HIT path, which is the hot one: it runs once per library on any build whose
     * module buckets are absent (a clean, a fresh checkout), and re-walking every bucket there measured ~0.4s of a
     * ~6s build. Pass < 0 to have it counted here.
     */
    fun markBucketVerified(bucket: Path, dexCount: Int = -1) {
        runCatching {
            val text = "format=$DEX_CACHE_FORMAT\ndex=${if (dexCount >= 0) dexCount else countDex(bucket)}\n"
            // Staged + renamed into place: a reader must never see a half-written sentinel, and two builds (or a
            // build and a preview) can verify the same shared-cache bucket at once.
            val tmp = bucket.resolve("$BUCKET_SENTINEL.tmp-" + java.util.UUID.randomUUID())
            Files.write(tmp, text.toByteArray())
            try {
                Files.move(tmp, bucket.resolve(BUCKET_SENTINEL), StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                runCatching { Files.move(tmp, bucket.resolve(BUCKET_SENTINEL), StandardCopyOption.REPLACE_EXISTING) }
                    .onFailure { runCatching { Files.deleteIfExists(tmp) } }
            }
        }
    }

    /**
     * Whether [bucket] carries a valid [markBucketVerified] sentinel: a completeness proof that costs one small
     * file read plus one directory walk, in place of opening the library jar to list its classes and then stat-ing
     * one `.dex` per class. That scan ran on EVERY build, warm ones included, for every library in the scope (tens
     * of thousands of syscalls on a dependency-heavy classpath) and again in the layout preview's readiness gate.
     *
     * Trusting the sentinel is sound because a bucket's directory name IS the jar's content hash: identical
     * content means an identical class set, so a proof recorded for that name holds for any jar mapping to it.
     */
    fun bucketVerified(bucket: Path): Boolean {
        // A pointer is as good as what it points to (and nothing once that is gone).
        if (Files.isRegularFile(bucket.resolve(POINTER))) return pointerTarget(bucket) != null
        val f = bucket.resolve(BUCKET_SENTINEL)
        if (!Files.isRegularFile(f)) return false
        val lines = runCatching { Files.readAllLines(f) }.getOrNull() ?: return false
        if (lines.none { it == "format=$DEX_CACHE_FORMAT" }) return false
        val recorded =
            lines.firstOrNull { it.startsWith("dex=") }?.removePrefix("dex=")?.trim()?.toIntOrNull() ?: return false
        return recorded > 0 && countDex(bucket) == recorded
    }

    /** The per-bucket completeness sentinel ([markBucketVerified]). Not a `.dex`, so it is invisible to
     *  [countDex], to [DexMergeTask]'s dex collection, and to the packager. */
    private const val BUCKET_SENTINEL = ".dexbucket"

    /**
     * The source-level nest a class file belongs to, as the relpath of its outermost class without `.class`:
     * `a/Outer$1.class` and `a/Outer$Inner$Deep.class` are both in `a/Outer`.
     */
    fun nestOf(rel: String): String {
        val slash = rel.lastIndexOf('/')
        val dollar = rel.indexOf('$', slash + 1)
        return if (dollar > slash + 1) rel.substring(0, dollar) else rel.removeSuffix(".class")
    }

    /**
     * Build a duplicate-free desugaring classpath from [candidates]. D8 aborts when two classpath entries
     * define the same type, so walk the jars in priority order and keep one only if it introduces no class
     * already provided — by an earlier-kept jar or by [exclude] (the program's own classes, which belong to
     * the input, not the classpath). A jar that fully overlaps an earlier one (e.g. a second kotlin-stdlib) is
     * dropped whole; a partial overlap is also dropped, at worst reviving a benign "Type not found" desugaring
     * warning for its unique classes — never a hard failure. A class-less jar (a resource-only AAR's
     * classes.jar) adds no types and can't be opened on ART when empty (zero-entry zip), so it is excluded.
     *
     * Only entries D8 reads as types count ([definesType]). `module-info.class` and anything under `META-INF/`
     * are not types to D8, and every multi-release jar carries `META-INF/versions/9/module-info.class`: counted,
     * that one shared entry made kotlin-stdlib, kotlinx-coroutines and the rest "overlap" the first such jar and
     * fall off the classpath, so every library desugared without them.
     */
    fun classpathFor(
        candidates: Collection<Path>, classesOf: Map<Path, Set<String>>, exclude: Set<String>,
    ): List<Path> {
        val seen = exclude.filterTo(HashSet()) { definesType(it) }
        val kept = ArrayList<Path>()
        for (jar in candidates) {
            val cs = (classesOf[jar] ?: emptySet()).filter { definesType(it) }
            if (cs.isNotEmpty() && cs.none { it in seen }) {
                kept.add(jar); seen.addAll(cs)
            }
        }
        return kept
    }

    /**
     * Marks a bucket that holds a library's final, MERGED dex (`classes.dex`, …) instead of one `.dex` per class:
     * what the dex repository ships ([dev.ide.android.support.pack.DexRepository]), so a downloaded library is a
     * file or two rather than thousands, and [DexMergeTask] passes it through instead of merging it again. Such a
     * bucket is trusted by its [markBucketVerified] sentinel only; [bucketComplete]'s per-class scan can't see it.
     */
    const val MERGED_MARKER = ".merged"

    fun isMergedBucket(bucket: Path): Boolean = Files.isRegularFile(bucket.resolve(MERGED_MARKER))

    /**
     * A module bucket that holds no dex of its own but names the verified, merged bucket in the shared cache whose
     * dex it stands for: a prebuilt library is read from there by the merge instead of being copied into every
     * project first. See [pointTo] / [pointerTarget].
     */
    const val POINTER = ".shared-bucket"

    /** Make [bucket] a pointer to the shared merged bucket [shared]. */
    fun pointTo(bucket: Path, shared: Path) {
        clearDir(bucket); Files.createDirectories(bucket)
        Files.write(bucket.resolve(MERGED_MARKER), byteArrayOf())
        Files.write(bucket.resolve(POINTER), shared.toAbsolutePath().toString().toByteArray())
    }

    /** The shared bucket [bucket] points to, while that is still a verified merged bucket; else null. */
    fun pointerTarget(bucket: Path): Path? {
        val f = bucket.resolve(POINTER)
        if (!Files.isRegularFile(f)) return null
        val target = runCatching { java.nio.file.Paths.get(String(Files.readAllBytes(f)).trim()) }.getOrNull() ?: return null
        return target.takeIf { isMergedBucket(it) && bucketVerified(it) }
    }

    /** Whether a jar's `.class` entry is a type D8 loads from a classpath jar (it skips `META-INF/` and
     *  `module-info.class`, like `ArchiveClassFileProvider`). `package-info` stays: D8 reads it as a type. */
    fun definesType(classRel: String): Boolean =
        !classRel.startsWith("META-INF/") && classRel.substringAfterLast('/') != "module-info.class"

    private const val CLASS_MANIFEST = ".classmanifest"

    /** Read the per-class `relpath -> contentHash` manifest written by [writeClassManifest]. */
    fun readClassManifest(root: Path): Map<String, String> {
        val f = root.resolve(CLASS_MANIFEST)
        if (!Files.isRegularFile(f)) return emptyMap()
        return runCatching {
            Files.readAllLines(f).mapNotNull { line ->
                val i = line.indexOf('\t'); if (i <= 0) null else line.substring(
                0, i
            ) to line.substring(i + 1)
            }.toMap()
        }.getOrDefault(emptyMap())
    }

    /** Write the per-class manifest (sorted, so the bytes are stable when the class set is unchanged). */
    fun writeClassManifest(root: Path, map: Map<String, String>) {
        Files.createDirectories(root)
        runCatching {
            Files.write(
                root.resolve(CLASS_MANIFEST),
                map.entries.sortedBy { it.key }.map { "${it.key}\t${it.value}" })
        }
    }

    /** Delete the per-class `.dex` for a `com/example/Foo.class` relpath (DexFilePerClassFile names it
     *  `Foo.dex`), together with the `Foo.globals` D8 writes beside it when desugaring that class produced a
     *  global synthetic ([DexGlobalSynthetics]); a stale one would otherwise reach the next merge. */
    fun deleteClassDex(root: Path, classRelPath: String) {
        val base = classRelPath.removeSuffix(".class")
        runCatching { Files.deleteIfExists(root.resolve("$base.dex")) }
        runCatching { Files.deleteIfExists(root.resolve(base + DexGlobalSynthetics.EXTENSION)) }
    }

    /** Drop every per-class `.dex` (+ its global synthetics) + the manifest (the project has no classes anymore). */
    fun clearClassDex(root: Path) {
        if (!Files.isDirectory(root)) return
        Files.walk(root).use { s ->
            s.filter {
                Files.isRegularFile(it) && (it.toString().endsWith(".dex") || it.toString()
                    .endsWith(DexGlobalSynthetics.EXTENSION) || it.fileName.toString() == CLASS_MANIFEST)
            }.collect(Collectors.toList())
        }.forEach { runCatching { Files.deleteIfExists(it) } }
    }

    /** Jar the [keys] subset of [byRel] (relpath -> class file) into [jar], preserving package paths. */
    fun jarClasses(
        byRel: Map<String, Path>, keys: Set<String>, jar: Path, stripKotlinMetadata: Boolean = false
    ) {
        jar.parent?.let { Files.createDirectories(it) }
        JarOutputStream(Files.newOutputStream(jar)).use { jos ->
            var wrote = false
            keys.sorted().forEach { rel ->
                val f = byRel[rel] ?: return@forEach
                jos.putNextEntry(JarEntry(rel))
                if (stripKotlinMetadata) jos.write(strippedKotlinMetadata(Files.readAllBytes(f))) else Files.copy(
                    f, jos
                )
                jos.closeEntry()
                wrote = true
            }
            // A JarOutputStream closed with ZERO entries throws `ZipException: No entries` on ART; if this scope
            // had no classes, write a benign manifest so the (class-free) jar stays valid on device. Dexes to nothing.
            if (!wrote) { jos.putNextEntry(JarEntry("META-INF/MANIFEST.MF")); jos.write("Manifest-Version: 1.0\r\n\r\n".toByteArray()); jos.closeEntry() }
        }
    }

    /**
     * Drop the `@kotlin.Metadata` annotation from a class. The bundled in-process D8/R8 ([D8InProcessDexer])
     * crashes (`Should never be called`) trying to *rewrite* Kotlin metadata newer than its bundled
     * `kotlin-metadata-jvm` understands — and that crash drops the dex output for the whole invocation, so a
     * project compiled with a newer Kotlin (e.g. a Compose app on Kotlin 2.4) loses `MainActivity` and ships a
     * `ClassNotFoundException` APK. The annotation only feeds Kotlin reflection (`kotlin-reflect`) over the
     * app's own classes — irrelevant to execution and to Compose — so stripping it before dexing sidesteps the
     * rewriter entirely, exactly as R8 release-mode does when it can't preserve metadata. A class with no such
     * annotation passes through byte-for-byte.
     */
    fun strippedKotlinMetadata(bytes: ByteArray): ByteArray {
        var found = false
        val reader = ClassReader(bytes)
        val writer =
            ClassWriter(0)   // remove only an annotation — frames/maxs are untouched, so no recompute
        reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                if (descriptor == "Lkotlin/Metadata;") {
                    found = true; return null
                }
                return super.visitAnnotation(descriptor, visible)
            }
        }, 0)
        return if (found) writer.toByteArray() else bytes
    }

    /**
     * A copy of [jar] at [dst] with `@kotlin.Metadata` stripped from every class, OR the original [jar]
     * unchanged when it carries no Kotlin classes (no `.kotlin_module` entry under `META-INF`) so a pure-Java
     * library is never needlessly re-jarred. Feeding this (rather than the raw jar) to D8 as the *program* stops the
     * bundled in-process D8/R8 — whose shaded `kotlin-metadata-jvm` predates the app's Kotlin (2.4) — from
     * logging an "error … parsing kotlin meta data" warning for every library class, and removes the
     * metadata-rewriter crash path that can silently drop dex output ([strippedKotlinMetadata]). Library
     * metadata only feeds `kotlin-reflect` over those types (rare in an app, and irrelevant to execution /
     * Compose), so dropping it matches R8 release, which does not preserve library metadata by default.
     * Non-class entries are copied byte-for-byte. Callers strip only on a dex *miss*, so a cached library is
     * never re-jarred.
     */
    fun strippedJar(jar: Path, dst: Path): Path {
        if (!isZip(jar)) return jar
        val hasKotlin = runCatching {
            ZipFile(jar.toFile()).use { zf ->
                val e = zf.entries()
                while (e.hasMoreElements()) {
                    val n = e.nextElement().name
                    if (n.startsWith("META-INF/") && n.endsWith(".kotlin_module")) return@use true
                }
                false
            }
        }.getOrDefault(false)
        if (!hasKotlin) return jar
        dst.parent?.let { Files.createDirectories(it) }
        ZipFile(jar.toFile()).use { zf ->
            JarOutputStream(Files.newOutputStream(dst)).use { jos ->
                val e = zf.entries()
                while (e.hasMoreElements()) {
                    val entry = e.nextElement()
                    if (entry.isDirectory) continue
                    val bytes = zf.getInputStream(entry).use { it.readBytes() }
                    jos.putNextEntry(JarEntry(entry.name))
                    jos.write(if (entry.name.endsWith(".class")) strippedKotlinMetadata(bytes) else bytes)
                    jos.closeEntry()
                }
            }
        }
        return dst
    }

    /** Delete immediate child buckets of [root] whose name is not in [keep] (removed/changed inputs). */
    fun prune(root: Path, keep: Set<String>) {
        if (!Files.isDirectory(root)) return
        Files.list(root).use { s ->
            s.filter { Files.isDirectory(it) && it.fileName.toString() !in keep }
                .collect(Collectors.toList())
        }.forEach { clearDir(it) }
    }

    fun clearDir(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s ->
            s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    /** Recursively copy [src] dir into [dst] (cheap — moves a few per-class `.dex`, vs re-running D8). Returns how
     *  many `.dex` files it copied, so a caller that then records a [markBucketVerified] proof gets the count from
     *  the walk it already did rather than paying for a second one. */
    fun copyDir(src: Path, dst: Path): Int {
        if (!Files.isDirectory(src)) return 0
        Files.createDirectories(dst)
        var dexCount = 0
        Files.walk(src).use { s ->
            s.forEach { p ->
                val target = dst.resolve(src.relativize(p).toString())
                if (Files.isDirectory(p)) Files.createDirectories(target)
                else {
                    target.parent?.let { Files.createDirectories(it) }; Files.copy(
                        p, target, StandardCopyOption.REPLACE_EXISTING
                    )
                    if (p.toString().endsWith(".dex")) dexCount++
                }
            }
        }
        return dexCount
    }

    /**
     * Seed the shared cache with a freshly-dexed [bucket] at [shared]. Stage to a temp dir then atomically
     * move it into place, so a half-written bucket is never visible — and a lost race with another project
     * dexing the same jar concurrently just discards our copy (the winner's is already valid).
     */
    /**
     * Replace an INCOMPLETE [shared] bucket with [bucket], without ever leaving the shared path missing for
     * longer than a rename.
     *
     * The shared cache is read concurrently — by another module's scope in this build, by another project's
     * build, by the layout preview's readiness gate, by the ahead-of-build warm. Clearing the bucket first and
     * then publishing (which is what this replaced) opened a window the length of a recursive delete of every
     * per-class `.dex` in it, and any reader landing in that window sees no bucket, dexes the library itself,
     * and then republishes the same way — so one racing pair keeps knocking each other's buckets out and the
     * cache never converges. Staging into a sibling and swapping by rename keeps the gap to two renames.
     */
    fun replaceInCache(bucket: Path, shared: Path) {
        runCatching {
            shared.parent?.let { Files.createDirectories(it) }
            val staged = shared.resolveSibling(shared.fileName.toString() + ".new-" + java.util.UUID.randomUUID())
            clearDir(staged)
            copyDir(bucket, staged)
            if (runCatching { Files.move(staged, shared, StandardCopyOption.ATOMIC_MOVE) }.isSuccess) return
            // The target exists, so the move needs the old bucket out of the way first. Rename it aside rather
            // than delete it, so a failed swap can put it back and a reader never sees a half-deleted bucket.
            val stale = shared.resolveSibling(shared.fileName.toString() + ".stale-" + java.util.UUID.randomUUID())
            val movedAside = runCatching { Files.move(shared, stale) }.isSuccess
            if (runCatching { Files.move(staged, shared) }.isSuccess) {
                if (movedAside) clearDir(stale)
            } else {
                if (movedAside) runCatching { Files.move(stale, shared) }
                clearDir(staged)
            }
        }
    }

    fun publishToCache(bucket: Path, shared: Path) {
        runCatching {
            shared.parent?.let { Files.createDirectories(it) }
            val tmp =
                shared.resolveSibling(shared.fileName.toString() + ".tmp-" + java.util.UUID.randomUUID())
            clearDir(tmp); copyDir(bucket, tmp)
            try {
                Files.move(tmp, shared, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                if (!hasDex(shared)) runCatching { Files.move(tmp, shared) }.onFailure {
                    clearDir(
                        tmp
                    )
                } else clearDir(tmp)
            }
        }
    }

    /**
     * A jar's content hash, cached by (absolute path, size, mtime) in a `.hashcache` sidecar so an unchanged
     * library isn't re-read byte-for-byte every build (the cost that scaled with library count).
     */
    class HashCache(root: Path) {
        private val file = root.resolve(".hashcache")
        private val entries = LinkedHashMap<String, String>()   // absPath -> "size:mtime:hash"
        private var dirty = false

        init {
            if (Files.isRegularFile(file)) runCatching {
                Files.readAllLines(file).forEach { line ->
                    val t = line.indexOf('\t'); if (t > 0) entries[line.substring(0, t)] =
                    line.substring(t + 1)
                }
            }
        }

        fun hashOf(jar: Path): String {
            val key = jar.toAbsolutePath().toString()
            val mtime = runCatching { Files.getLastModifiedTime(jar).toMillis() }.getOrDefault(0L)
            val sig = "${runCatching { Files.size(jar) }.getOrDefault(-1L)}:$mtime"
            entries[key]?.let { v ->
                val sep =
                    v.lastIndexOf(':')                    // value is "size:mtime:hash"; hash has no ':'
                if (sep > 0 && v.substring(0, sep) == sig) return v.substring(sep + 1)
            }
            val h = contentHash(jar)
            entries[key] = "$sig:$h"; dirty = true
            return h
        }

        fun flush() {
            if (!dirty) return
            runCatching {
                // Staged and renamed: the cache can be shared (builds and the prefetch, in two processes), and a
                // reader must never parse a half-written file.
                file.parent?.let { Files.createDirectories(it) }
                val tmp = file.resolveSibling(".hashcache.${java.util.UUID.randomUUID()}.tmp")
                Files.write(tmp, entries.map { "${it.key}\t${it.value}" })
                runCatching { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                    .onFailure { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING) }
            }
        }
    }

    private fun isZip(p: Path): Boolean = Files.isRegularFile(p) && p.toString().let {
        it.endsWith(".jar", true) || it.endsWith(".zip", true) || it.endsWith(
            ".aar", true
        )
    }
}

/**
 * `dexExtLibs<Variant>`: dex the WHOLE external-library classpath to indexed dex in ONE pass, replacing the
 * per-library archive ([DexArchiveBuilderTask] ext scope) + [DexMergeTask] merge for desugaring builds. The
 * injected [dexer] is the forked big-heap D8 on device (self-falls-back to in-process when a fork isn't
 * affordable): the fork escapes ART's ~576MB app-heap cap that makes the in-process archive GC-bound — measured
 * ~2.6x faster fresh (~6s vs ~15s archive+merge), since dexing is GC-bound and the fork has room to spare. The
 * indexed output is content-addressed by the library set ([cacheRoot]) and reused across builds/cleans/projects
 * with the same set. The whole classpath is the D8 program, so cross-library desugaring resolves without a
 * per-lib classpath. Because libraries are dexed together (no per-lib buckets), a dependency change re-dexes the
 * whole classpath — no worse than before: a desugaring build's shared cache is keyed by the whole set, so a dep
 * change already re-dexed everything. (Used only when desugaring applies; minSdk >= 26 keeps per-lib buckets for
 * cross-project per-library reuse.)
 */
internal class DexExternalLibsTask(
    override val name: TaskName,
    private val libJars: List<Path>,
    private val androidJar: Path,
    private val minApi: Int,
    private val release: Boolean,
    private val outDexDir: Path,
    private val dexer: Dexer,
    private val desugaredLibConfig: Path? = null,
    private val cacheRoot: Path? = null,
) : Task {
    private fun desugarKey(): String = desugaredLibConfig?.takeIf { Files.exists(it) }?.let { DexArchives.fileHash(it) } ?: ""

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            filePaths("libs", libJars)
            property("dexFormat", DEX_CACHE_FORMAT)
            property("minApi", minApi)
            property("release", release)
            property("androidJar", androidJar.toString())
            desugarKey().takeIf { it.isNotEmpty() }?.let { property("desugarConfig", it) }
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { dirPath("dex", outDexDir) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        // Class-bearing jars only (skip a resource-only AAR's empty classes.jar — ART can't open a zero-entry zip).
        val jars = libJars.filter { Files.exists(it) && Files.size(it) > 0L && DexArchives.classNamesOf(it).isNotEmpty() }
        if (jars.isEmpty()) { DexArchives.clearDir(outDexDir); return TaskResult.Success }

        val stateDir = outDexDir.resolveSibling("${outDexDir.fileName}.extlibs-state")
        val cached = cacheRoot?.resolve(cacheKey(jars, stateDir))
        if (cached != null && DexArchives.hasDex(cached)) {
            DexArchives.clearDir(outDexDir); DexArchives.copyDir(cached, outDexDir)
            ctx.debug("${name.value}: reused indexed external dex from shared cache (${jars.size} libs)")
            return TaskResult.Success
        }
        DexArchives.clearDir(outDexDir); Files.createDirectories(outDexDir)
        // The whole classpath IS the D8 program (so cross-library desugaring resolves); android.jar is the library.
        // Forked big-heap when available (GC-free), else in-process; D8's internal pool parallelizes across cores.
        // Strip @kotlin.Metadata from each Kotlin library first so the bundled D8's older kotlin-metadata parser
        // doesn't warn per class (and can't hit the rewriter drop path); pure-Java jars pass through untouched.
        // The strip is CONTENT-ADDRESSED (a library is immutable, so it is stripped ONCE per machine into the
        // shared `stripped-libs` cache and reused across builds/cleans/projects — a dep change re-strips only the
        // genuinely new jars) and PARALLEL across cores, so it is not a serial re-jar of the whole classpath on
        // every cache miss.
        val hc = DexArchives.HashCache(stateDir)
        val hashOf = jars.associateWith { hc.hashOf(it) }   // serial (HashCache isn't thread-safe) but cheap: path+size+mtime
        hc.flush()
        val stripCache = cacheRoot?.resolveSibling("stripped-libs")?.also { runCatching { Files.createDirectories(it) } }
        val stripTmp = outDexDir.resolveSibling("${outDexDir.fileName}.stripping")
        DexArchives.clearDir(stripTmp); Files.createDirectories(stripTmp)
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
        val programs = coroutineScope {
            val sem = Semaphore(threads)
            jars.map { j ->
                async(Dispatchers.IO) { sem.withPermit { ctx.checkCanceled(); strippedProgram(j, hashOf.getValue(j), stripCache, stripTmp) } }
            }.awaitAll()
        }
        val r = try {
            dexer.dex(programs, androidJar, minApi, release, outDexDir, threads, desugaredLibConfig)
        } finally {
            DexArchives.clearDir(stripTmp)   // per-build scratch; the reusable stripped jars live in stripCache
        }
        ctx.reportTool("d8", r, DiagnosticKind.DEX)
        if (!r.success) return TaskResult.Failed(DexDiagnostics.firstError(r.log) ?: "external dex failed")
        if (!DexArchives.hasDex(outDexDir)) return TaskResult.Failed("external dex produced no output for ${jars.size} libs")
        if (cached != null) runCatching { DexArchives.clearDir(cached); DexArchives.publishToCache(outDexDir, cached) }
        ctx.debug("${name.value}: dexed ${jars.size} external libraries -> indexed dex")
        return TaskResult.Success
    }

    /**
     * The D8 program for library [jar]: a `@kotlin.Metadata`-stripped copy for a Kotlin library, the [jar]
     * itself for a pure-Java one (never re-jarred). Stripped copies are content-addressed at
     * `stripCache/<hash>.jar` and reused across builds/projects (an immutable library is stripped once); the
     * shared write is staged in [tmpDir] then atomically moved so a concurrent stripper can't see a partial jar.
     * Falls back to a per-build temp when there's no [stripCache].
     */
    private fun strippedProgram(jar: Path, hash: String, stripCache: Path?, tmpDir: Path): Path {
        stripCache?.resolve("$hash.jar")?.let { if (Files.isRegularFile(it)) return it }
        val tmp = Files.createTempFile(tmpDir, "$hash-", ".jar")
        val out = DexArchives.strippedJar(jar, tmp)
        if (out !== tmp) { runCatching { Files.deleteIfExists(tmp) }; return jar }  // pure-Java: nothing written
        val target = stripCache?.resolve("$hash.jar") ?: return tmp
        return try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE); target
        } catch (_: Exception) {
            if (Files.isRegularFile(target)) { runCatching { Files.deleteIfExists(tmp) }; target } else tmp
        }
    }

    /** Content-address by the library set (path+size+mtime-cached content hashes) + dexing params + format. */
    private fun cacheKey(jars: List<Path>, stateDir: Path): String {
        Files.createDirectories(stateDir)
        val hc = DexArchives.HashCache(stateDir)
        val hashes = jars.map { hc.hashOf(it) }
        hc.flush()
        return DexArchives.digestOf(hashes + listOf("minApi$minApi", if (release) "rel" else "dbg", DEX_CACHE_FORMAT, "cfg:${desugarKey()}"))
    }
}

/**
 * The dex *merge* under AGP's four `DexMergingAction` names — `mergeProjectDex` (the app), `mergeLibDex`
 * (sub-modules), `mergeExtDex` (external libraries), `mergeDex` (MERGE_ALL, mono-/legacy-multidex). D8 is
 * also the dex merger, so feeding it the per-class `.dex` of the archives ([DexArchiveBuilderTask] output)
 * merges them into indexed `classes.dex` (+ `classes2.dex` … past the 64k method limit). This is the cheap
 * step that re-runs only when its scope's archives change — so editing the app skips `mergeLibDex`/
 * `mergeExtDex` entirely.
 *
 * [groupPerBucket] honours AGP's `LIBRARIES_MERGING_THRESHOLD`: below the threshold external libraries are
 * merged per library (each archive bucket → its own indexed dex group, i.e. more `classes*.dex` files
 * but finer change isolation); at/above it they are merged together into one group (fewer dex files). The
 * packager flattens + renumbers whichever layout results.
 */
internal class DexMergeTask(
    override val name: TaskName,
    private val dexArchives: List<Path>,
    private val androidJar: Path,
    private val minApi: Int,
    private val release: Boolean,
    private val outDexDir: Path,
    private val dexer: Dexer,
    private val groupPerBucket: Boolean = false,
    /** Max class-dex per merge batch (the "Dex merge batch size" setting); a scope larger than this is split
     *  into bounded chunks (native multidex only). Clamped ≥ 1 so a bad pref can't crash chunking. */
    private val mergeChunk: Int = DEFAULT_MERGE_CHUNK,
    /** Shared content-addressed cache for the MERGED dex output, keyed by the input bucket-hash set + dexing
     *  params. Wired only for the stable EXTERNAL-library scope (whose input is immutable pinned libraries), so
     *  the merged layer is dexed once per machine and reused across builds/cleans/projects — the per-lib archives
     *  already survive a clean, but the merge did not. Null = no shared merge cache (per-project only). */
    private val mergeCacheRoot: Path? = null,
    /** The core-library desugaring configuration the archives were made with (null = none). The shared merge
     *  cache is looked up by library, and the same libraries dex differently with and without it. */
    private val desugaredLibConfig: Path? = null,
) : Task {
    /**
     * The archive *buckets* under [roots]: a per-class archive ([DexArchiveBuilderTask]) lays its `.dex` out
     * either directly under the root (the project scope) or under one content-hash subdir per library (the
     * lib/ext scopes). Treat each hash subdir as a bucket, or the root itself when it holds no hash subdirs,
     * so a `.dex`'s path *relative to its bucket* is the class path (`androidx/collection/ArrayMapKt.dex`) —
     * stable across buckets, hence usable as a dedup key.
     */
    private fun bucketsOf(roots: List<Path>): List<Path> =
        roots.filter { Files.isDirectory(it) }.flatMap { root ->
            val hashBuckets = Files.list(root).use { s ->
                s.filter { Files.isDirectory(it) && HASH_BUCKET.matches(it.fileName.toString()) }
                    .sorted().collect(Collectors.toList())
            }
            if (hashBuckets.isEmpty()) listOf(root) else hashBuckets
        }

    private fun dexesIn(bucket: Path): List<Path> = Files.walk(bucket).use { s ->
        s.filter { it.toString().endsWith(".dex") }.sorted().collect(Collectors.toList())
    }

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            dirPaths("archives", dexArchives)
            property("dexFormat", DEX_CACHE_FORMAT)
            property("mergeFormat", DEX_MERGE_FORMAT)
            property("minApi", minApi)
            property("release", release)
            property("perBucket", groupPerBucket)
            // What [mergeCacheKey] adds. The archives usually change with the configuration and bring the merge
            // back by themselves; this also brings it back for a project whose merge was taken from the shared
            // cache before the key knew the configuration, over archives that were right all along.
            SharedLibraryDexer.desugarConfigKey(desugaredLibConfig).takeIf { it.isNotEmpty() }?.let { property("desugarConfig", it) }
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { dirPath("dex", outDexDir) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        Files.createDirectories(outDexDir)
        val buckets = bucketsOf(dexArchives)
        // A pointer bucket's dex live in the shared bucket it names (DexArchives.POINTER).
        val bases = buckets.map { DexArchives.pointerTarget(it) ?: it }
        val perBucketDexes = bases.map { dexesIn(it) }

        // Shared merged-dex cache (wired only for the stable EXTERNAL scope): the merged indexed dex is a pure
        // function of the input library set + dexing params, so content-address it by the set of input bucket
        // hashes and reuse it across builds/cleans/projects. The per-lib ARCHIVES already survive a clean, but the
        // merged OUTPUT did not — so mergeExtDex re-ran on every clean; a cache hit copies the merge instead.
        val cached = mergeCacheRoot?.takeIf { buckets.isNotEmpty() }?.resolve(mergeCacheKey(buckets))
        if (cached != null && DexArchives.hasDex(cached)) {
            DexArchives.clearDir(outDexDir); DexArchives.copyDir(cached, outDexDir)
            ctx.debug("${name.value}: reused merged dex from shared cache (${buckets.size} input(s))")
            return TaskResult.Success
        }
        val result = runMerge(ctx, buckets, perBucketDexes)
        if (result == TaskResult.Success && cached != null) {
            runCatching { DexArchives.clearDir(cached); DexArchives.publishToCache(outDexDir, cached) }
        }
        return result
    }

    /** Cache key for the merged output: the (order-independent) set of input bucket dir names — which are the
     *  per-library content hashes for the ext scope — folded with the dexing params + format stamp, and with the
     *  core-library desugaring configuration when there is one: a bucket's name is the library, not its dex, so
     *  without it a merge made before desugaring was switched on (or under another runtime) was handed back.
     *  Nothing is added when there is none, which leaves every other project's key as it was. */
    private fun mergeCacheKey(buckets: List<Path>): String {
        val cfg = SharedLibraryDexer.desugarConfigKey(desugaredLibConfig)
        return DexArchives.digestOf(
            buckets.map { it.fileName.toString() } +
                listOf("minApi$minApi", if (release) "rel" else "dbg", DEX_CACHE_FORMAT, DEX_MERGE_FORMAT) +
                (if (cfg.isEmpty()) emptyList() else listOf("cfg:$cfg")),
        )
    }

    private suspend fun runMerge(ctx: TaskContext, buckets: List<Path>, perBucketDexes: List<List<Path>>): TaskResult {
        if (groupPerBucket) {
            // One indexed group per archive bucket (each input library stays its own set of dex files). Buckets
            // are independent, so the merges can run concurrently AND — when the dexer forks the merge into a
            // separate big-heap VM — be batched: a forking dexer reports a [MergePlan] that coalesces many
            // per-library buckets into a handful of forked invocations (instead of forking once per library, the
            // serial flood on a phone) and runs a few at once. The in-process default leaves one group per bucket
            // and bounds concurrency by the app heap (`DexConcurrency`) — i.e. desktop behaviour is unchanged.
            DexArchives.clearDir(outDexDir); Files.createDirectories(outDexDir)
            // A library that arrived already merged (the dex repository) is its own finished group: copy it
            // through rather than hand D8 a merge it has nothing to do in.
            val merged = buckets.indices.filter { DexArchives.isMergedBucket(buckets[it]) }.toSet()
            for (bi in merged) {
                val group = outDexDir.resolve("m" + buckets[bi].fileName); Files.createDirectories(group)
                perBucketDexes[bi].forEach { Files.copy(it, group.resolve(it.fileName.toString())) }
            }
            if (merged.isNotEmpty()) ctx.debug("${name.value}: ${merged.size} pre-merged librar(ies) passed through")
            val plan = resolveMergePlan(buckets.size - merged.size)
            // Per-library mode historically tolerated the SAME class arriving from two libraries (a shaded /
            // duplicated dependency the resolver can't coordinate-dedup): each library was its own indexed group,
            // so ART resolved the duplicate first-wins across dex files at runtime. Batching collapses libraries
            // into shared groups, where D8 instead rejects the duplicate ("Type … is defined multiple times").
            // Preserve the tolerance by keeping each class once across the scope — first bucket in sorted order
            // wins, the same copy runtime would have used — which also shrinks the APK. (Merge-all mode below
            // stays passthrough: a duplicate there is dirty input and D8 surfacing it is correct — see
            // DexMergePassthroughTest.)
            val seen = HashSet<String>()
            var dropped = 0
            val deduped = buckets.indices.filter { it !in merged }.map { bi ->
                val bucket = buckets[bi]
                perBucketDexes[bi].filter { dex ->
                    seen.add(bucket.relativize(dex).toString().replace('\\', '/')).also { if (!it) dropped++ }
                }
            }
            if (dropped > 0) ctx.debug("${name.value}: $dropped duplicate class dex collapsed across libraries (first-wins)")
            val groups = coalesce(deduped, plan.maxInvocations).filter { it.isNotEmpty() }
            return mergeGroups(ctx, groups, plan)
        }
        // Merge-all: hand every input dex to D8 as-is — duplicate-class avoidance is the dependency resolver's
        // job (capability conflict eviction + version/variant selection produce a clean graph). A class arriving
        // twice is dirty input, and D8 surfacing it (a dup landing in the same bucket) is correct — no dedup here.
        // Pair each dex with its class-path (relative to its archive bucket) for stable bucketing.
        val entries = buckets.indices.flatMap { bi ->
            val base = DexArchives.pointerTarget(buckets[bi]) ?: buckets[bi]
            perBucketDexes[bi].map { base.relativize(it).toString().replace('\\', '/') to it }
        }
        // An empty layer is valid (e.g. mergeLibDex with no sub-module deps) — produce an empty dex dir.
        if (entries.isEmpty()) { DexArchives.clearDir(outDexDir); return TaskResult.Success }

        // Native multidex (minApi >= 21): distribute classes into a fixed set of buckets and re-merge only the
        // buckets whose classes changed — AGP's DexMergingTask bucketing + incremental reuse. ART loads every
        // classes*.dex at install, so N indexed groups are runtime-equivalent to one merge (just less cross-dex
        // string dedup) while editing one class re-merges its one bucket instead of the whole scope.
        if (minApi >= 21) return bucketedIncrementalMerge(ctx, entries)

        // Mono-/legacy-multidex (< 21): must be a single classes.dex set, so one merge over everything.
        DexArchives.clearDir(outDexDir); Files.createDirectories(outDexDir)
        val dexes = entries.map { it.second }
        val r = dexer.dex(dexes, androidJar, minApi, release, outDexDir, resolveMergePlan(1).threadsPerInvocation)
        ctx.reportTool("d8", r, DiagnosticKind.DEX)
        if (!r.success) return TaskResult.Failed(DexDiagnostics.firstError(r.log) ?: "dex merge failed")
        val produced = dexesIn(outDexDir).size
        ctx.debug("${name.value}: merged ${dexes.size} class dex -> $produced output dex")
        return TaskResult.Success
    }

    /**
     * AGP-faithful native-multidex merge ([com.android.build.gradle.internal.tasks] `DexMergingTask`): assign each
     * per-class `.dex` to one of a FIXED number of buckets by a stable hash of its outermost class ([nestRoot]),
     * merge each bucket into its own `g<b>` indexed group, and — keyed by a persisted per-bucket signature — re-merge only the
     * buckets whose classes changed, leaving the rest byte-for-byte. So editing one class re-merges one bucket
     * instead of the whole scope. No dedup: two copies of a class hash to the same bucket and D8 surfaces the
     * duplicate, exactly as the pass-through merge did.
     *
     * State lives in a sibling `<dex>.merge-state` dir (NOT under [outDexDir], so it doesn't perturb the output
     * fingerprint the packager/engine see): a [DexArchives.HashCache] fingerprints each input dex by path+size+
     * mtime (unchanged dex aren't re-read) and a manifest records each bucket's signature. Missing/stale state or
     * a changed bucket count falls back to re-merging the affected buckets — self-healing, never stale.
     */
    private suspend fun bucketedIncrementalMerge(ctx: TaskContext, entries: List<Pair<String, Path>>): TaskResult {
        val stateDir = outDexDir.resolveSibling("${outDexDir.fileName}.merge-state")
        Files.createDirectories(stateDir); Files.createDirectories(outDexDir)
        val n = numBuckets(entries.size)
        val hashCache = DexArchives.HashCache(stateDir)
        val byBucket = Array(n) { ArrayList<Path>() }
        val sigParts = Array(n) { ArrayList<String>() }
        for ((rel, abs) in entries) {
            val b = Math.floorMod(nestRoot(rel).hashCode(), n)
            byBucket[b].add(abs)
            sigParts[b].add(rel + " " + hashCache.hashOf(abs))
        }
        hashCache.flush()
        // Order-independent digest of a bucket's classes, and of how they are merged.
        val sig = Array(n) { DexArchives.digestOf(sigParts[it] + DEX_MERGE_FORMAT) }
        val prev = readMergeManifest(stateDir)                       // (bucketCount, bucket -> signature)
        val manifestValid = prev.first == n
        pruneStaleOutputs(n)                                          // drop anything but the current g<0..n-1> buckets
        val toMerge = (0 until n).filter { b ->
            byBucket[b].isNotEmpty() && (!manifestValid || prev.second[b] != sig[b] || !DexArchives.hasDex(groupDir(b)))
        }
        // Buckets that hold nothing this run: clear any stale group dir.
        (0 until n).filter { byBucket[it].isEmpty() }.forEach { DexArchives.clearDir(groupDir(it)) }
        val reused = (0 until n).count { byBucket[it].isNotEmpty() } - toMerge.size
        if (toMerge.isEmpty()) {
            ctx.debug("${name.value}: ${entries.size} class dex in $n bucket(s); all up-to-date (reused $reused)")
            writeMergeManifest(stateDir, n, sig); return TaskResult.Success
        }
        ctx.debug("${name.value}: ${entries.size} class dex in $n bucket(s); re-merging ${toMerge.size}, reusing $reused")
        val plan = resolveMergePlan(toMerge.size)
        val sem = Semaphore(plan.concurrency.coerceAtLeast(1))
        val ok = AtomicBoolean(true)
        val failMsg = java.util.concurrent.atomic.AtomicReference<String?>(null)
        coroutineScope {
            toMerge.map { b ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        ctx.checkCanceled()
                        val g = groupDir(b); DexArchives.clearDir(g); Files.createDirectories(g)
                        val r = dexer.dex(byBucket[b], androidJar, minApi, release, g, plan.threadsPerInvocation)
                        ctx.reportTool("d8", r, DiagnosticKind.DEX)
                        if (!r.success) { ok.set(false); DexDiagnostics.firstError(r.log)?.let { failMsg.compareAndSet(null, it) } }
                    }
                }
            }.awaitAll()
        }
        if (!ok.get()) return TaskResult.Failed(failMsg.get() ?: "dex merge failed")
        writeMergeManifest(stateDir, n, sig)   // record only after a fully successful merge
        return TaskResult.Success
    }

    private fun groupDir(b: Int): Path = outDexDir.resolve("g$b")

    /**
     * What a class dex is bucketed by: its path up to the first `$` of the file name, so `p/Outer.dex`,
     * `p/Outer$1.dex` and `p/Outer$Inner$2.dex` share a bucket.
     *
     * Up to R8 8.x a lambda in `Outer` became `Outer$$ExternalSyntheticLambda0`, a name no compiler emits. R8 9.x
     * shortens that to `Outer$<n>`, and a release merge numbers those afresh, skipping only the names of the
     * classes it is merging WITH. Bucketed by the hash of each class's own path, `Outer` and its anonymous class
     * `Outer$1` usually landed in different merges, a lambda took the name `Outer$1` as well, and the APK carried
     * two different classes of that name: a release build crashed with `NoSuchMethodError: No direct method
     * <init>(…) in class Outer$2`, a Kotlin one with a `ClassCastException` inside `Outer$2.invoke`. Changing the
     * separator R8 uses (`com.android.tools.r8.synthesis.syntheticseparator`) is not an option: D8 then refuses
     * to merge its own per-class archives ("Attempt at compiling intermediate artifact without its context").
     */
    private fun nestRoot(rel: String): String {
        val name = rel.lastIndexOf('/') + 1
        val dollar = rel.indexOf('$', name)
        return if (dollar > name) rel.substring(0, dollar) else rel.removeSuffix(".dex")
    }

    /**
     * Remove anything under [outDexDir] that isn't a current bucket dir `g<0..n-1>`: a stale `classes*.dex` or
     * chunk dir left by the pre-bucketing single-merge layout, and `g<idx>` from a run with a larger bucket
     * count. In-range bucket dirs are kept so unchanged ones can be reused; the packager would otherwise glob a
     * lingering stale `.dex` into the APK.
     */
    private fun pruneStaleOutputs(n: Int) {
        if (!Files.isDirectory(outDexDir)) return
        val keep = (0 until n).mapTo(HashSet()) { "g$it" }
        Files.list(outDexDir).use { s ->
            s.filter { it.fileName.toString() !in keep }.forEach { DexArchives.clearDir(it) }
        }
    }

    /** Bucket count: a stable-per-machine value (from cores), raised only for a very large scope so a single
     *  bucket's working set stays near [mergeChunk]. Stable across edits for any realistic app (< mergeChunk×cores
     *  classes → the cores value), so a class always lands in the same bucket and incremental reuse holds. */
    private fun numBuckets(total: Int): Int {
        val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, MAX_MERGE_BUCKETS)
        val chunkBound = if (mergeChunk > 0) Math.ceil(total.toDouble() / mergeChunk).toInt() else cores
        return maxOf(cores, chunkBound).coerceIn(1, MAX_MERGE_BUCKETS)
    }

    private fun readMergeManifest(stateDir: Path): Pair<Int, Map<Int, String>> {
        val f = stateDir.resolve(MERGE_MANIFEST)
        if (!Files.isRegularFile(f)) return 0 to emptyMap()
        return runCatching {
            val lines = Files.readAllLines(f)
            val n = lines.firstOrNull()?.removePrefix("n=")?.trim()?.toIntOrNull() ?: 0
            val map = HashMap<Int, String>()
            for (line in lines.drop(1)) {
                val sp = line.indexOf(' '); if (sp <= 0) continue
                line.substring(0, sp).toIntOrNull()?.let { map[it] = line.substring(sp + 1) }
            }
            n to map
        }.getOrDefault(0 to emptyMap())
    }

    private fun writeMergeManifest(stateDir: Path, n: Int, sig: Array<String>) {
        runCatching {
            val sb = StringBuilder("n=$n\n")
            for (b in sig.indices) sb.append(b).append(' ').append(sig[b]).append('\n')
            Files.createDirectories(stateDir); Files.write(stateDir.resolve(MERGE_MANIFEST), sb.toString().toByteArray())
        }
    }

    /** The dexer's own merge plan (forked dexers batch + parallelize against device RAM); else the in-process,
     *  app-heap-bounded default — one group per input, concurrency from [DexConcurrency]. */
    private fun resolveMergePlan(inputCount: Int): MergePlan =
        dexer.mergePlan(inputCount) ?: DexConcurrency.plan(inputCount).let {
            MergePlan(maxInvocations = Int.MAX_VALUE, concurrency = it.workers, threadsPerInvocation = it.threadsPerInvocation)
        }

    /**
     * Coalesce [units] (each a bucket's `.dex` list) into at most [maxGroups] contiguous, size-balanced batches.
     * Units are already in sorted-bucket order, so contiguous batching is deterministic — the g-index is the
     * batch's position regardless of merge-completion order. `maxGroups >= units.size` (or ≤ 0) is a no-op:
     * one group per unit, the original per-bucket layout.
     */
    private fun coalesce(units: List<List<Path>>, maxGroups: Int): List<List<Path>> {
        if (maxGroups <= 0 || maxGroups >= units.size) return units
        val base = units.size / maxGroups
        val rem = units.size % maxGroups
        val groups = ArrayList<List<Path>>(maxGroups)
        var i = 0
        for (g in 0 until maxGroups) {
            val take = base + if (g < rem) 1 else 0
            val batch = ArrayList<Path>()
            repeat(take) { batch.addAll(units[i++]) }
            groups.add(batch)
        }
        return groups
    }

    /** Merge each (non-empty) group into its own `g<i>` indexed dex dir, running [MergePlan.concurrency] at once
     *  with [MergePlan.threadsPerInvocation] D8 threads each. The packager globs every `g<i>` dir and renumbers. */
    private suspend fun mergeGroups(ctx: TaskContext, groups: List<List<Path>>, plan: MergePlan): TaskResult {
        if (groups.isEmpty()) return TaskResult.Success
        val sem = Semaphore(plan.concurrency.coerceAtLeast(1))
        val ok = AtomicBoolean(true)
        val failMsg = java.util.concurrent.atomic.AtomicReference<String?>(null)
        coroutineScope {
            groups.mapIndexed { i, dexes ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        ctx.checkCanceled()
                        if (dexes.isNotEmpty()) {
                            val group = outDexDir.resolve("g$i"); Files.createDirectories(group)
                            val r = dexer.dex(dexes, androidJar, minApi, release, group, plan.threadsPerInvocation)
                            ctx.reportTool("d8", r, DiagnosticKind.DEX)
                            if (!r.success) { ok.set(false); DexDiagnostics.firstError(r.log)?.let { failMsg.compareAndSet(null, it) } }
                        }
                    }
                }
            }.awaitAll()
        }
        return if (ok.get()) TaskResult.Success else TaskResult.Failed(failMsg.get() ?: "dex merge failed")
    }

    internal companion object {
        /** A [DexArchiveBuilderTask] content-hash bucket dir name (24-char lowercase hex; see DexArchives). */
        private val HASH_BUCKET = Regex("[0-9a-f]{24}")

        /** Default for [mergeChunk] when the "Dex merge batch size" setting is unset: the target maximum class-dex
         *  per merge bucket, so a very large scope splits into more buckets to keep each merge's working set bounded. */
        const val DEFAULT_MERGE_CHUNK = 6000

        /** Upper bound on native-multidex merge buckets: enough for parallelism + incremental reuse, capped so the
         *  packaged `classes*.dex` count stays modest (Android L caps a native-multidex app at ~100 dex files). */
        const val MAX_MERGE_BUCKETS = 8

        /** Per-bucket signature manifest for the incremental merge, kept in the sibling `<dex>.merge-state` dir. */
        private const val MERGE_MANIFEST = "merge-manifest.txt"
    }
}

/**
 * `minify<Variant>WithR8`: the release dexing path. R8 shrinks/optimizes/obfuscates and dexes every
 * input in a single step (replacing dexBuilder->mergeProjectDex/mergeLibDex->mergeDex). [keepRuleFiles]
 * (aapt2's manifest-derived rules + the build type's proguardFiles + AAR consumer rules) and [inlineRules]
 * (the build type's raw `proguardRules`) decide what survives; [fullMode] selects R8 full vs ProGuard-compat
 * mode; [mappingOutput] receives `mapping.txt`; [resources] (when set) shrinks resources in the same run;
 * [desugaredLibrary] (when set) applies core-library desugaring. Class directories
 * are jarred into [stagingDir] first (R8 reads jars/class files, not raw dirs). [Shrinker] is the injected R8 port.
 *
 * R8 reads the whole program at once, so its heap need grows with the dependency set and no setting lowers it;
 * on a phone that is the step that runs out of memory. With a [libraryFallback] an exhausted heap no longer
 * fails the build: R8 is run again over the project's own code only, with the libraries as classpath (about
 * half the heap on a small Compose app, and from then on scaling with the app, not its dependencies), and the
 * libraries are dexed the way a debug build dexes them. The APK is larger, because library code is not
 * shrunk, and the console says so.
 */
internal class R8MinifyTask(
    override val name: TaskName,
    private val programs: List<Path>,
    private val androidJar: Path,
    private val minApi: Int,
    private val keepRuleFiles: List<Path>,
    private val inlineRules: List<String>,
    private val fullMode: Boolean,
    private val stagingDir: Path,
    private val outDexDir: Path,
    private val shrinker: Shrinker,
    private val mappingOutput: Path? = null,
    private val resources: ResourceShrink? = null,
    private val desugaredLibrary: DesugaredLibrary? = null,
    private val libraryFallback: R8LibraryFallback? = null,
) : Task {
    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            dirPaths("classes", programs.filter { Files.isDirectory(it) })
            filePaths("jars", programs.filter { !Files.isDirectory(it) })
            filePaths("keep", keepRuleFiles.filter { Files.exists(it) })
            property("inlineRules", inlineRules.joinToString("\n"))
            property("fullMode", fullMode)
            property("dexFormat", DEX_CACHE_FORMAT)
            property("minApi", minApi)
            property("androidJar", androidJar.toString())
            resources?.let { filePaths("resIn", listOf(it.inputAp).filter { p -> Files.exists(p) }) }
            desugaredLibrary?.let { filePaths("desugarConfig", listOf(it.configJson).filter { p -> Files.exists(p) }) }
        }
    override val outputs: TaskOutputs
        get() = TaskOutputsImpl().apply {
            dirPath("dex", outDexDir)
            mappingOutput?.let { filePath("mapping", it) }
            resources?.let { filePath("resOut", it.outputAp) }
        }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        withContext(Dispatchers.IO) {
            Files.createDirectories(stagingDir)
            Files.createDirectories(outDexDir)
        }

        // Each input beside whether it is a library (left out of R8 by the fallback) or the project's own code.
        // A class directory that holds no classes (a source set that compiled nothing) is left out: it adds
        // nothing to the program, and its jar would be an archive with no entries, which a device cannot read
        // back. Writing one through a `ZipOutputStream` failed the task outright there with `No entries`.
        val staged = programs.filter { Files.exists(it) }.mapIndexedNotNull { i, p ->
            val input = if (Files.isDirectory(p)) {
                stagingDir.resolve("in$i.jar").takeIf { ApkPackaging.jarClasses(p, it) > 0 } ?: return@mapIndexedNotNull null
            } else p
            input to (libraryFallback != null && p in libraryFallback.libraryPrograms)
        }
        val inputs = staged.map { it.first }
        if (inputs.isEmpty()) return TaskResult.Failed("nothing to minify")
        // Cap R8's worker pool: it's the heaviest in-process step, so fewer threads = a smaller peak heap.
        val threads = DexConcurrency.plan(1).threadsPerInvocation
        // R8 is a single whole-program pass over EVERY input (app + sub-modules + external libs); its peak heap
        // scales with this total. Log the input scale + tuning up front so an OOM profile (pair with the
        // `ide.mem` heap heartbeat) can size the whole-program working set against the device heap ceiling.
        val inputMb = inputs.sumOf { runCatching { Files.size(it) }.getOrDefault(0L) } / (1024L * 1024L)
        val fallback = libraryFallback?.takeIf { staged.any { (_, library) -> !library } }
        val marker = stagingDir.resolve(OOM_MARKER)
        val heapProfile = "$DEX_CACHE_FORMAT:${shrinker.heapProfile}"
        if (fallback != null && ranOutBefore(marker, inputMb, heapProfile)) {
            ctx.warn(
                "${name.value}: $FALLBACK_REMEMBERED, so only the " +
                    "project's own code is shrunk and the libraries are packaged unshrunk (a larger APK). " +
                    "A full shrink is tried again after the R8 heap setting changes or the project is cleaned."
            )
            return shrinkProjectOnly(ctx, fallback, staged, threads)
        }
        ctx.debug(
            "${name.value}: R8 whole-program shrink+dex via ${shrinker::class.simpleName} — " +
                "${inputs.size} input jar(s), ~${inputMb}MB classes, threads=$threads, " +
                "fullMode=$fullMode, minApi=$minApi" +
                (if (resources != null) ", +resourceShrink" else "") +
                (if (desugaredLibrary != null) ", +coreLibDesugar" else "")
        )
        // A build that fell back left the libraries' dex in the output directory; R8 only replaces its own.
        DexArchives.clearDir(outDexDir)
        val r = shrinker.shrink(request(inputs, emptyList(), keepRuleFiles, resources, threads))
        if (!r.success && fallback != null && DexDiagnostics.isOutOfMemory(r.log)) {
            runCatching { Files.write(marker, listOf(inputMb.toString(), heapProfile)) }
            // Not reported as a problem: the build carries on. The shrinker's own note (which VM, what heap)
            // is worth keeping in the console beside the reason for the retry.
            r.log.filter { it.startsWith("R8:") }.take(2).forEach { ctx.info(it) }
            ctx.warn(
                "${name.value}: $FALLBACK_TRIGGERED (~${inputMb}MB of classes). " +
                    "Retrying with R8 on the project's own code only: the libraries are packaged unshrunk, so " +
                    "this APK is larger than a fully shrunk one."
            )
            return shrinkProjectOnly(ctx, fallback, staged, threads)
        }
        ctx.reportTool("r8", r, DiagnosticKind.DEX)
        if (r.success) runCatching { Files.deleteIfExists(marker) }
        return if (r.success) TaskResult.Success else TaskResult.Failed(DexDiagnostics.firstError(r.log) ?: "R8 minify failed")
    }

    private fun request(programs: List<Path>, classpath: List<Path>, keepFiles: List<Path>, resources: ResourceShrink?, threads: Int) =
        ShrinkRequest(
            programs = programs,
            library = androidJar,
            classpath = classpath,
            keepRuleFiles = keepFiles,
            inlineRules = inlineRules,
            minApi = minApi,
            release = true,
            fullMode = fullMode,
            outDir = outDexDir,
            mappingOutput = mappingOutput,
            resources = resources,
            desugaredLibrary = desugaredLibrary,
            threads = threads,
        )

    /** A full shrink of an input at least this large already exhausted the heap R8 still has: a much smaller
     *  input may fit, and so may the same one once R8 runs with different memory. */
    private fun ranOutBefore(marker: Path, inputMb: Long, heapProfile: String): Boolean {
        val lines = runCatching { Files.readAllLines(marker) }.getOrNull() ?: return false
        val failedAt = lines.firstOrNull()?.trim()?.toLongOrNull() ?: return false
        if (lines.getOrElse(1) { "" }.trim() != heapProfile) return false
        return inputMb * 10 >= failedAt * 9
    }

    /**
     * The out-of-memory fallback: R8 over the project's own code with the libraries as classpath, then the
     * libraries dexed without R8 and appended as further `classes<N>.dex`.
     *
     * Three things differ from a whole-program shrink beyond what R8 is handed:
     *  - the libraries' embedded keep rules are extracted and passed explicitly, since R8 does not search a
     *    classpath jar for them and many are about the consumer's own classes ([EmbeddedKeepRules]);
     *  - the app's `R` classes go with the libraries. Library code reads its `R` by name, and R8 seeing no
     *    reference to those classes from the project's code would remove them;
     *  - resources are not shrunk. The resource shrinker keeps what the code it traced refers to, and it would
     *    not see library code, so it would drop resources the libraries use. The unshrunk archive is passed on
     *    as the task's output instead.
     */
    private suspend fun shrinkProjectOnly(
        ctx: TaskContext, fallback: R8LibraryFallback, staged: List<Pair<Path, Boolean>>, threads: Int,
    ): TaskResult {
        val own = staged.filter { !it.second }.map { it.first }
        val libraries = staged.filter { it.second }.map { it.first }
        val rulesDir = stagingDir.resolve("library-rules")
        val libraryRules = withContext(Dispatchers.IO) {
            DexArchives.clearDir(rulesDir)
            EmbeddedKeepRules.extract(libraries, rulesDir)
        }
        DexArchives.clearDir(outDexDir)
        Files.createDirectories(outDexDir)
        ctx.debug("${name.value}: R8 over ${own.size} project input(s), ${libraries.size} librar(ies) as classpath, ${libraryRules.size} library rule file(s)")
        val r = shrinker.shrink(request(own, libraries, keepRuleFiles + libraryRules, resources = null, threads = threads))
        ctx.reportTool("r8", r, DiagnosticKind.DEX)
        if (!r.success) return TaskResult.Failed(DexDiagnostics.firstError(r.log) ?: "R8 minify failed")
        ctx.checkCanceled()

        val dexed = fallback.dexLibraries(ctx)
        if (dexed is TaskResult.Failed) return dexed
        withContext(Dispatchers.IO) {
            var n = Files.list(outDexDir).use { s -> s.filter { INDEXED_DEX.matches(it.fileName.toString()) }.count().toInt() }
            for (dir in fallback.dexDirs.filter { Files.isDirectory(it) }) {
                val dexes = Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it) && it.toString().endsWith(".dex") }.sorted().collect(Collectors.toList()) }
                for (dex in dexes) {
                    n++
                    Files.copy(dex, outDexDir.resolve(if (n == 1) "classes.dex" else "classes$n.dex"), StandardCopyOption.REPLACE_EXISTING)
                }
            }
            resources?.let { Files.copy(it.inputAp, it.outputAp, StandardCopyOption.REPLACE_EXISTING) }
        }
        return TaskResult.Success
    }

    companion object {
        /** How the two console warnings of the fallback begin; the analytics bridge recognizes a build that
         *  took it by them. */
        const val FALLBACK_TRIGGERED = "R8 ran out of memory shrinking the whole app"
        const val FALLBACK_REMEMBERED = "R8 ran out of memory shrinking this project in an earlier build"
        private const val OOM_MARKER = "r8-out-of-memory.txt"
        private val INDEXED_DEX = Regex("""classes\d*\.dex""")
    }
}

/**
 * What [R8MinifyTask] does instead of failing when R8 exhausts its heap: which of its inputs are libraries, and
 * how to dex those without R8.
 */
internal class R8LibraryFallback(
    /** The entries of the task's program inputs that are libraries (and the generated `R` jar), not project code. */
    val libraryPrograms: Set<Path>,
    /** Dex the libraries into [dexDirs] with the debug build's cached, memory-bounded pipeline. */
    val dexLibraries: suspend (TaskContext) -> TaskResult,
    /** Where [dexLibraries] leaves indexed dex, in the order it should be packaged after the project's own. */
    val dexDirs: List<Path>,
)

/**
 * `shrinkResources<Variant>`: convert the R8-shrunk proto resources back to aapt2's binary format for
 * packaging (R8's resource shrinker reads/writes proto). Falls back to the un-shrunk proto archive when
 * R8 emitted no shrunk output, so a resource-shrinker hiccup never yields a broken APK - only a larger one.
 */
internal class ConvertResourcesTask(
    override val name: TaskName,
    private val shrunkProtoAp: Path,
    private val protoApFallback: Path,
    private val outBinaryAp: Path,
    private val aapt2: Aapt2,
) : Task {
    private fun source(): Path = if (Files.isRegularFile(shrunkProtoAp)) shrunkProtoAp else protoApFallback

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply { filePaths("proto", listOf(source())) }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { filePath("ap", outBinaryAp) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val src = source()
        if (!Files.isRegularFile(src)) return TaskResult.Failed("no proto resources to convert: $src")
        if (src == protoApFallback) ctx.warn("resource shrinking produced no output; packaging un-shrunk resources")
        val r = aapt2.convert(src, outBinaryAp, toProto = false)
        ctx.reportTool("aapt2", r, DiagnosticKind.RESOURCE)
        return if (r.success) TaskResult.Success else TaskResult.Failed("aapt2 convert (proto->binary) failed")
    }
}

/**
 * `l8DexDesugarLib<Variant>`: compile the core-library desugaring runtime (`desugar_jdk_libs`) to dex via
 * L8 in full. The resulting dex is packaged alongside the app dex so the
 * backported `java.*` APIs are present at runtime below the native API level.
 */
internal class L8DexTask(
    override val name: TaskName,
    private val desugarJdkLibs: Path,
    private val configJson: Path,
    private val androidJar: Path,
    private val minApi: Int,
    private val outDexDir: Path,
    private val shrinker: Shrinker,
    /** The configuration jar: its conversion classes are program input too (see [L8Request.extraProgramFiles]). */
    private val desugarConfigJar: Path? = null,
) : Task {
    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            filePaths("lib", listOfNotNull(desugarJdkLibs, desugarConfigJar).filter { Files.exists(it) })
            filePaths("config", listOf(configJson).filter { Files.exists(it) })
            property("dexFormat", DEX_CACHE_FORMAT)
            property("minApi", minApi)
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { dirPath("dex", outDexDir) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        Files.createDirectories(outDexDir)
        val r = shrinker.l8(L8Request(desugarJdkLibs, configJson, androidJar, minApi, outDexDir, listOfNotNull(desugarConfigJar)))
        ctx.reportTool("l8", r, DiagnosticKind.DEX)
        return if (r.success) TaskResult.Success else TaskResult.Failed(DexDiagnostics.firstError(r.log) ?: "L8 desugared-library dexing failed")
    }
}

/**
 * `merge<Variant>JavaResource`: gather the module's own Java resources (`src/<set>/resources`) plus the
 * non-class entries of its sub-module + external dependency jars into one `merged-java-res.jar`, applying
 * the resources packaging rules (AGP defaults + the module's config; see [JavaResMerger]/[PackagingRules]).
 * The packager copies that jar's entries into the APK root. Depends on the sub-module jars it reads.
 */
internal class MergeJavaResourcesTask(
    override val name: TaskName,
    private val resourceDirs: List<Path>,
    private val jars: List<Path>,
    private val filter: PackagingRules.Filter,
    private val outJar: Path,
) : Task {
    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            dirPaths("res", resourceDirs)
            filePaths("jars", jars)
            property("rules", filter.fingerprint)
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { filePath("jar", outJar) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        return runCatching {
            val n = JavaResMerger.merge(resourceDirs, jars, filter, outJar) { ctx.debug("mergeJavaResource: $it") }
            ctx.debug("mergeJavaResource -> ${outJar.fileName} ($n entries)")
            TaskResult.Success as TaskResult
        }.getOrElse { TaskResult.Failed("mergeJavaResource failed: ${it.message}", it) }
    }
}

/**
 * `merge<Variant>NativeLibs`: gather every `.so` (the module's `src/<set>/jniLibs`, dependency-library
 * jniLibs + an AAR's `jni` dir, and the `.so` entries under `lib` inside dependency jars) into one
 * `<abi>`-laid-out directory the packager maps under `lib`, applying the jniLibs packaging rules
 * (see [NativeLibsMerger]).
 */
internal class MergeNativeLibsTask(
    override val name: TaskName,
    private val jniDirs: List<Path>,
    private val jars: List<Path>,
    private val filter: PackagingRules.Filter,
    private val outDir: Path,
    /** Packaging advisories about libraries that reach no `lib/` entry: a `natives`-scoped dependency that
     *  unpacked to nothing (see `NativeLibraries.unpack`), or a prebuilt `.so` left somewhere that packages
     *  nothing. Reported here because this is the step that would have packaged what they are about. Part of
     *  the fingerprint, so a build that only changed one of those re-runs and re-reports instead of going
     *  up-to-date with the warning invisible. */
    private val warnings: List<String> = emptyList(),
) : Task {
    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            dirPaths("jni", jniDirs)
            filePaths("jars", jars)
            property("rules", filter.fingerprint)
            property("nativeWarnings", warnings.joinToString("\n"))
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { dirPath("merged", outDir) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        for (w in warnings) {
            ctx.warn("mergeNativeLibs: $w")
            ctx.diagnostics.report(
                BuildDiagnostic(BuildSeverity.WARNING, w, DiagnosticKind.PACKAGING, source = "natives"),
            )
        }
        return runCatching {
            val n = NativeLibsMerger.merge(jniDirs, jars, filter, outDir) { ctx.debug("mergeNativeLibs: $it") }
            ctx.debug("mergeNativeLibs -> ${outDir.fileName} ($n libraries)")
            // Name the roots when nothing was packaged: "0 libraries" on its own leaves a missing `.so` with
            // no thread to pull, and the answer is almost always that the file sits outside every root read.
            if (n == 0 && jniDirs.isNotEmpty()) ctx.debug("mergeNativeLibs: searched ${jniDirs.joinToString(", ")}")
            TaskResult.Success as TaskResult
        }.getOrElse { TaskResult.Failed("mergeNativeLibs failed: ${it.message}", it) }
    }
}

/** `packageApk`: assemble the unsigned APK from `resources.ap_` + `classes*.dex` + assets + jni libs +
 *  merged Java resources. The [dexDirs] are the merged dex layers (project / lib / external for native
 *  multidex, or a single merged dir for mono-/legacy-multidex); the packager renumbers their `.dex` files
 *  into one `classes*.dex` set. [javaResJars] hold non-code entries copied to the APK root. */
internal class PackageApkTask(
    override val name: TaskName,
    private val resourcesAp: Path,
    private val dexDirs: List<Path>,
    private val assetsDirs: List<Path>,
    private val jniLibDirs: List<Path>,
    private val outApk: Path,
    private val javaResJars: List<Path> = emptyList(),
    /** The compiled Baseline Profile (`.prof`, `.profm`) from [CompileArtProfileTask], packaged when present. */
    private val artProfile: Pair<Path, Path>? = null,
    /** The module's packaging options; only [AndroidPackaging.noCompress] matters here (which entries are STORED). */
    private val packaging: AndroidPackaging = AndroidPackaging(),
    /** Deflate level for the entries this step compresses: fast for debug, smallest for release. */
    private val compressionLevel: Int = java.util.zip.Deflater.BEST_COMPRESSION,
) : Task {
    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            property("compression", compressionLevel)
            filePaths("ap", listOf(resourcesAp))
            dirPaths("dex", dexDirs)
            dirPaths("assets", assetsDirs)
            dirPaths("jni", jniLibDirs)
            filePaths("javaRes", javaResJars)
            artProfile?.let { (prof, profm) -> filePaths("artProfile", listOf(prof, profm).filter { Files.exists(it) }) }
            property("noCompress", packaging.noCompressSuffixes.joinToString("\n"))
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { filePath("apk", outApk) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        return runCatching {
            val names =
                ApkPackaging.assembleApk(
                    resourcesAp, dexDirs, assetsDirs, jniLibDirs, outApk, javaResJars, artProfile, packaging::isNoCompressed,
                    compressionLevel,
                )
            val (reused, fresh) = ApkPackaging.lastReuse
            ctx.debug("packageApk -> ${outApk.fileName} (${names.size} entries; $reused reused from the previous APK, $fresh written)")
            TaskResult.Success as TaskResult
        }.getOrElse { TaskResult.Failed("packageApk failed: ${it.message}", it) }
    }
}

/** `sign`: zipalign + apksigner the unsigned APK into the final signed APK. */
internal class SignApkTask(
    override val name: TaskName,
    private val unsignedApk: Path,
    private val signedApk: Path,
    private val config: SigningConfig,
    private val signer: ApkSigner,
    /** The lowest API level this APK will be installed on, which decides whether it needs a v1 signature. */
    private val minSdk: Int = 1,
) : Task {
    // Whether the APK at the output path is one this build recorded (BuiltApks). An unrecorded one (it came with a
    // clone or an import, or predates the record) flips this input, so the task re-signs and records a fresh APK
    // instead of reporting up to date over a file the phone will refuse to install. Read once per graph.
    private val recorded by lazy { dev.ide.android.support.BuiltApks.looksRecorded(signedApk).toString() }

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            filePaths("unsigned", listOf(unsignedApk))
            property("keystore", config.keystore.toString())
            property("alias", config.keyAlias)
            property("minSdk", minSdk)
            if (dev.ide.android.support.BuiltApks.enabled) property("recorded", recorded)
        }
    override val outputs: TaskOutputs get() = TaskOutputsImpl().apply { filePath("apk", signedApk) }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val r = signer.sign(unsignedApk, signedApk, config, minSdk)
        ctx.reportTool("apksigner", r, DiagnosticKind.PACKAGING)
        // The install points only accept an APK the build recorded (see BuiltApks).
        if (r.success) dev.ide.android.support.BuiltApks.record(signedApk)
        return if (r.success) TaskResult.Success else TaskResult.Failed("apk signing failed")
    }
}

