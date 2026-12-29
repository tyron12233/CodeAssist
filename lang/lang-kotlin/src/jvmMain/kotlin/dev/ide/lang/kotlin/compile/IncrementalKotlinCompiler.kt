package dev.ide.lang.kotlin.compile

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.nio.file.Paths
import java.util.stream.Collectors
import kotlin.metadata.jvm.KmModule
import kotlin.metadata.jvm.KmPackageParts
import kotlin.metadata.jvm.KotlinModuleMetadata

/**
 * Incremental Kotlin compilation below the task level. The build engine already skips `compileKotlin` whole
 * when nothing changed; this layer makes the case where it does run cheap, by recompiling only the `.kt`
 * files whose content changed instead of the whole module: the Kotlin counterpart to the per-class
 * incremental dex archive (`.classmanifest`).
 *
 * It is ABI-aware and conservative. State for a module lives in a sidecar next to its output dir: each
 * source's content hash, the source→`.class` mapping, and a per-class ABI snapshot ([KotlinAbi]).
 *
 *  - Fast path: nothing another file can see changed in the changed files (every recompiled class's ABI is
 *    unchanged, and no class another file could name was removed): recompile just those files against the
 *    unchanged classes as a binary classpath, drop the new `.class` into the output dir, keep everything else.
 *    The common edit: a method body, a private function or property, a lambda added or removed.
 *  - Full recompile: anything that could affect a dependent: a public signature/declaration change (ABI
 *    snapshot differs), a class removed, a source deleted, or the compile context (Java interop sources,
 *    classpath, jvmTarget) changed. Conservative because no file→file dependency graph is kept; when in
 *    doubt, rebuild the module (always correct).
 *
 * Pure JVM + ASM + `kotlin-metadata-jvm`; no compiler IC caches (which mmap on ART). The state is plain
 * text keyed off the output dir, so it survives an IDE restart and needs no in-memory continuity.
 */
class IncrementalKotlinCompiler(private val compiler: KotlinCompilerBackend = KotlinJvmCompiler()) {

    /** Which path the last compile took — surfaced for tests/diagnostics (the build engine ignores it). */
    enum class Mode { FULL, INCREMENTAL, NOOP }

    data class Result(
        val success: Boolean,
        val messages: List<String>,
        val mode: Mode,
        /** The `.kt` files actually recompiled (all of them on [Mode.FULL]). */
        val recompiledSources: List<Path> = emptyList(),
        /** The underlying compile's problems, carried through unchanged; see [KotlinDiagnostic]. */
        val diagnostics: List<KotlinDiagnostic> = emptyList(),
    )

    fun compile(
        kotlinSources: List<Path>,
        javaSources: List<Path>,
        classpath: List<Path>,
        outputDir: Path,
        jvmTarget: String = "17",
        bootClasspath: List<Path> = emptyList(),
        compilerPlugins: List<Path> = emptyList(),
        pluginOptions: List<String> = emptyList(),
        /** The module's COMMON-fragment sources; see [KotlinCompileRequest.commonSources]. */
        commonSources: List<Path> = emptyList(),
        /** Output directories whose `internal` declarations these sources may use (`-Xfriend-paths`): a test
         *  compilation's main output, which is the same module as far as Kotlin is concerned. */
        friendPaths: List<Path> = emptyList(),
        /** Opt-in requirement markers (`-opt-in`); see [KotlinCompileRequest.optIns]. */
        optIns: List<String> = emptyList(),
        /** Progress lines for the build log: which path the compile took, and what the backend is doing. */
        status: (String) -> Unit = {},
    ): Result {
        val kt = kotlinSources.map { it.toAbsolutePath().normalize() }.filter { Files.isRegularFile(it) }
        if (kt.isEmpty()) {                              // no Kotlin left → nothing to emit; clear stale state
            clearDir(outputDir); state(outputDir).delete()
            return Result(true, emptyList(), Mode.NOOP)
        }

        val started = System.nanoTime()
        val prev = state(outputDir).read()
        val javaSig = javaSignatures(javaSources, prev?.javaSig.orEmpty())
        // Which sources are common changes what the compiler accepts, so it belongs in the context hash: a
        // module that gains or loses multiplatform mode must fully rebuild, not reuse the other mode's output.
        val context = contextHash(javaSig, classpath, bootClasspath, jvmTarget, compilerPlugins, pluginOptions, commonSources, optIns)
        val srcHash = kt.associateWith { fileHash(it) }
        perf.info("kotlin: inputs of ${kt.size} source(s), ${classpath.size} classpath entries hashed in ${msSince(started)}ms")

        // No usable baseline, the interop/classpath context moved, or a source was deleted → full rebuild.
        val removed = prev != null && (prev.srcHash.keys - srcHash.keys).isNotEmpty()
        if (prev == null || prev.context != context || removed) {
            perf.info("kotlin: full compile, " + if (prev == null) "no state" else if (removed) "a source was removed" else "the compile context changed")
            return full(kt, javaSources, classpath, outputDir, jvmTarget, bootClasspath, context, srcHash, javaSig, compilerPlugins, pluginOptions, commonSources, friendPaths, optIns, status)
        }

        // The manifest must describe exactly what is in the output dir. If a prior run left them out of sync —
        // a full compile that CLEARED the output then failed (leaving it wiped/partial), or an external
        // delete/tamper — the incremental fast path would derive its "clean" binary classpath ([cleanDir]) from
        // the wrong output set and a recompiled file would fail to resolve a cross-file symbol it actually
        // depends on (a spurious "unresolved reference"). A full rebuild is the only safe move. (Generalizes the
        // old dirty-empty-only tamper check to every path.)
        if (currentClasses(outputDir).toSet() != prev.abi.keys) {
            perf.info("kotlin: full compile, the output dir does not match the state")
            return full(kt, javaSources, classpath, outputDir, jvmTarget, bootClasspath, context, srcHash, javaSig, compilerPlugins, pluginOptions, commonSources, friendPaths, optIns, status)
        }

        val dirty = kt.filter { prev.srcHash[it] != srcHash[it] }
        if (dirty.isEmpty()) {
            // Nothing changed; output matches the manifest. Record Java files that were rewritten with the same
            // content, so the next build does not hash them again.
            if (javaSig != prev.javaSig) state(outputDir).write(prev.copy(javaSig = javaSig))
            return Result(true, emptyList(), Mode.NOOP)
        }

        return incremental(kt, dirty, javaSources, classpath, outputDir, jvmTarget, bootClasspath, context, srcHash, javaSig, prev, compilerPlugins, pluginOptions, commonSources, friendPaths, optIns, status)
            ?: full(kt, javaSources, classpath, outputDir, jvmTarget, bootClasspath, context, srcHash, javaSig, compilerPlugins, pluginOptions, commonSources, friendPaths, optIns, status)
    }

    /** Whole-module compile into a clean output dir; records a fresh manifest. */
    private fun full(
        kt: List<Path>, javaSources: List<Path>, classpath: List<Path>, outputDir: Path,
        jvmTarget: String, bootClasspath: List<Path>, context: String, srcHash: Map<Path, String>,
        javaSig: Map<Path, JavaSig>,
        compilerPlugins: List<Path>, pluginOptions: List<String>,
        commonSources: List<Path>, friendPaths: List<Path>, optIns: List<String>,
        status: (String) -> Unit,
    ): Result {
        clearDir(outputDir)
        Files.createDirectories(outputDir)
        status("Full compile of ${kt.size} Kotlin file(s) against ${classpath.size} classpath entries")
        val compileStarted = System.nanoTime()
        val r = compiler.compile(
            KotlinCompileRequest(
                kotlinSources = kt, javaSources = javaSources, classpath = classpath, outputDir = outputDir,
                jvmTarget = jvmTarget, bootClasspath = bootClasspath, compilerPlugins = compilerPlugins,
                pluginOptions = pluginOptions,
                commonSources = commonSources, friendPaths = friendPaths, optIns = optIns,
            ),
            status,
        )
        if (!r.success) {
            // The output dir was just cleared and the compile failed, so it now holds a wiped/partial class set.
            // Drop the (now-stale) manifest: leaving it would let the NEXT build take the incremental fast path
            // against this broken output and mis-resolve cross-file references (the reported spurious
            // "unresolved reference"). With no manifest the next build is a clean full rebuild — correct recovery.
            state(outputDir).delete()
            return Result(false, r.messages, Mode.FULL, kt, r.diagnostics)
        }
        val compileMs = msSince(compileStarted)
        val recordStarted = System.nanoTime()
        val srcToOut = relativizeMapping(r.outputs, outputDir, srcHash.keys)
        val abi = snapshotAll(outputDir, srcToOut.values)
        state(outputDir).write(State(context, srcHash, srcToOut, abi, javaSig))
        perf.info("kotlin: full compile of ${kt.size} file(s): compiler=${compileMs}ms state=${msSince(recordStarted)}ms (${abi.size} classes)")
        return Result(true, r.messages, Mode.FULL, kt, r.diagnostics)
    }

    /**
     * The fast path. Compile [dirty] alone, with the unchanged classes copied out as a read-only binary
     * classpath (so no FQN is seen as both source and binary), into a staging dir, then decide:
     *  - any recompiled class's ABI changed, or a class the dirty set used to own disappeared → return null
     *    (the caller falls back to [full], which is always correct);
     *  - otherwise commit the staged `.class` into the output dir and update the manifest in place.
     * Multi-file facade parts (a class co-owned by a dirty and a clean source) also fall back, since
     * excluding it from the clean classpath would drop the clean part.
     */
    private fun incremental(
        kt: List<Path>, dirty: List<Path>, javaSources: List<Path>, classpath: List<Path>, outputDir: Path,
        jvmTarget: String, bootClasspath: List<Path>, context: String, srcHash: Map<Path, String>,
        javaSig: Map<Path, JavaSig>, prev: State,
        compilerPlugins: List<Path>, pluginOptions: List<String>,
        commonSources: List<Path>, friendPaths: List<Path>, optIns: List<String>,
        status: (String) -> Unit,
    ): Result? {
        val dirtyOwned = dirty.flatMap { prev.srcToOut[it].orEmpty() }.toSet()           // their prior outputs
        val cleanOwned = (kt - dirty.toSet()).flatMap { prev.srcToOut[it].orEmpty() }.toSet()
        if (dirtyOwned.any { it in cleanOwned }) return abandoned("a class is shared by a changed and an unchanged file")
        val prepStarted = System.nanoTime()

        val stateDir = state(outputDir).dir
        val cleanDir = stateDir.resolve("clean")
        val stagingDir = stateDir.resolve("staging")
        clearDir(cleanDir); clearDir(stagingDir)
        // Materialize cleanDir even when no clean classes get copied below (a single-source module, or every
        // class owned by a dirty source): it goes on the compile classpath and into -Xfriend-paths, and kotlinc
        // emits "Classpath entry points to a non-existent location" for a missing dir. An empty dir is silent.
        Files.createDirectories(cleanDir)
        // Materialize the binary view of the unchanged module half: every output class NOT owned by a dirty
        // source. Hardlink rather than copy — the compiler only READS these, and clearDir later drops the link
        // (the original under outputDir, a second link to the same inode, is untouched), so on a large module a
        // one-file edit no longer copies the bytes of every other class. Falls back to a real copy on a
        // filesystem that can't hardlink (cross-device, or one without link support); cleanDir is a sibling of
        // outputDir, so they are normally on the same FS and the link succeeds.
        for (rel in currentClasses(outputDir)) {
            if (rel in dirtyOwned) continue
            val dest = cleanDir.resolve(rel); Files.createDirectories(dest.parent)
            val from = outputDir.resolve(rel)
            runCatching { Files.createLink(dest, from) }.getOrElse { Files.copy(from, dest) }
        }
        // The module mapping (`META-INF/<module>.kotlin_module`, package → file-facade classes) is how kotlinc
        // finds a binary package's TOP-LEVEL declarations; without it every top-level function/property of an
        // unchanged file is an "unresolved reference" to the changed ones (#1818). The dirty sources' facades
        // are dropped from the clean copy, since those classes are compiled from source here, not on the classpath.
        for (mapping in moduleMappings(outputDir)) {
            val dest = cleanDir.resolve(outputDir.relativize(mapping).toString()); Files.createDirectories(dest.parent)
            val filtered = runCatching { mappingWithout(Files.readAllBytes(mapping), dirtyOwned) }.getOrNull()
            if (filtered != null) Files.write(dest, filtered) else Files.copy(mapping, dest)
        }
        Files.createDirectories(stagingDir)

        // friendPaths=[cleanDir] keeps same-module `internal` access working across the source/binary split.
        status("Recompiling ${dirty.size} changed Kotlin file(s)")
        val prepMs = msSince(prepStarted)
        val compileStarted = System.nanoTime()
        val r = compiler.compile(
            KotlinCompileRequest(
                kotlinSources = dirty, javaSources = javaSources, classpath = listOf(cleanDir) + classpath,
                outputDir = stagingDir, jvmTarget = jvmTarget, bootClasspath = bootClasspath,
                friendPaths = listOf(cleanDir) + friendPaths, compilerPlugins = compilerPlugins,
                pluginOptions = pluginOptions,
                commonSources = commonSources, optIns = optIns,
            ),
            status,
        )
        // A staging (dirty-only) compile failure is NOT reported as the build's failure — fall back to [full]
        // (the caller's `?: full(...)`), which is always correct. Recompiling one file against the rest as a
        // binary classpath is more fragile than a whole-module compile (a warm/shared Kotlin environment that
        // saw a now-clean file as SOURCE in a prior compile can fail to resolve it as a BINARY here — see
        // `kotlin-compile-speed-art`); a real user error still surfaces from the full recompile. Never hard-fail
        // here, or such a false negative becomes a spurious "unresolved reference" with no recovery.
        val compileMs = msSince(compileStarted)
        if (!r.success) {
            clearDir(cleanDir); clearDir(stagingDir)
            return abandoned("the changed files alone did not compile (${compileMs}ms): ${r.messages.firstOrNull().orEmpty().take(200)}")
        }
        val checkStarted = System.nanoTime()

        val newMapping = relativizeMapping(r.outputs, stagingDir, dirty.toSet())
        val produced = currentClasses(stagingDir)

        // A class a dirty source used to own but no longer produces is a structural (removal) change, unless no
        // other file could have referred to it ([KotlinAbi.FILE_LOCAL]: a lambda or `object :` expression that
        // was deleted, the `$WhenMappings` of a `when` that is gone). Those are simply dropped from the output.
        val stillOwned = newMapping.values.flatten().toSet()
        val gone = dirtyOwned.filter { it !in stillOwned }
        gone.firstOrNull { prev.abi[it] != KotlinAbi.FILE_LOCAL }?.let { named ->
            clearDir(cleanDir); clearDir(stagingDir)
            return abandoned("a class is no longer produced: $named (compiler=${compileMs}ms)")
        }

        // An ABI change on any pre-existing class can affect dependents → full. A brand-new class cannot
        // (nothing referenced it yet), so it does not trip the fast path. Snapshots are taken per source file:
        // one inline declaration makes the body of every class of its file part of the ABI.
        val newAbi = HashMap<String, String>()
        val attributed = HashSet<String>()
        for (classes in newMapping.values) {
            val present = classes.filter { Files.isRegularFile(stagingDir.resolve(it)) }
            attributed += present
            newAbi += KotlinAbi.snapshotSource(present.associateWith { Files.readAllBytes(stagingDir.resolve(it)) })
        }
        for (rel in produced) if (rel !in attributed) newAbi[rel] = KotlinAbi.snapshot(Files.readAllBytes(stagingDir.resolve(rel)))
        for ((rel, abi) in newAbi) {
            val before = prev.abi[rel]
            if (before != null && before != abi) {
                clearDir(cleanDir); clearDir(stagingDir)
                return abandoned("the ABI of $rel changed (compiler=${compileMs}ms)")
            }
        }

        // The staged module mapping lists only the dirty sources' facades; fold it into the output's, or a facade
        // a recompiled file gained (its first top-level declaration, or a new file) is invisible to the next
        // recompile and to dependent modules. Classes are only ever added on this path, so a union is exact.
        // Merged before anything is committed, so a mapping that cannot be read leaves the output untouched.
        val mergedMappings = runCatching {
            moduleMappings(stagingDir).map { staged ->
                val dest = outputDir.resolve(stagingDir.relativize(staged).toString())
                dest to mergeMappings(if (Files.isRegularFile(dest)) Files.readAllBytes(dest) else null, Files.readAllBytes(staged))
            }
        }.getOrElse {
            clearDir(cleanDir); clearDir(stagingDir)
            return abandoned("the Kotlin module mapping could not be merged: $it")
        }

        // Commit: stage → output, then refresh the manifest entries for the dirty sources only.
        for (rel in produced) {
            val dest = outputDir.resolve(rel); Files.createDirectories(dest.parent)
            Files.copy(stagingDir.resolve(rel), dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        for ((dest, bytes) in mergedMappings) { Files.createDirectories(dest.parent); Files.write(dest, bytes) }
        // The output dir has to hold exactly the classes the state lists (the next build checks), and a stale
        // class of a deleted lambda would also be dexed into the app.
        for (rel in gone) runCatching { Files.deleteIfExists(outputDir.resolve(rel)) }
        val srcToOut = HashMap(prev.srcToOut).apply { dirty.forEach { put(it, newMapping[it].orEmpty()) } }
        val abi = HashMap(prev.abi).apply { keys.removeAll(gone.toSet()); putAll(newAbi) }
        state(outputDir).write(State(context, HashMap(prev.srcHash).apply { putAll(srcHash) }, srcToOut, abi, javaSig))
        clearDir(cleanDir); clearDir(stagingDir)
        perf.info(
            "kotlin: recompiled ${dirty.size} of ${kt.size} file(s): prepare=${prepMs}ms compiler=${compileMs}ms " +
                "check+commit=${msSince(checkStarted)}ms (${produced.size} classes)",
        )
        return Result(true, r.messages, Mode.INCREMENTAL, dirty, r.diagnostics)
    }

    /** The fast path gave up; the caller compiles the whole module. Says why, since that doubles the compile. */
    private fun abandoned(reason: String): Result? {
        perf.info("kotlin: recompile of the changed files abandoned for a full compile: $reason")
        return null
    }

    private fun msSince(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000

    private val perf by lazy { dev.ide.platform.log.Log.logger("build.perf") }

    // ---- helpers -----------------------------------------------------------------------------------------

    /**
     * Snapshot every `.class` under [dir], keyed by output-relative path. [bySource] groups the classes each
     * source compiled to, which are snapshotted together ([KotlinAbi.snapshotSource]); a class no source is on
     * record for is snapshotted on its own.
     */
    private fun snapshotAll(dir: Path, bySource: Collection<List<String>>): Map<String, String> {
        val all = currentClasses(dir)
        val present = all.toSet()
        val out = HashMap<String, String>()
        for (classes in bySource) {
            val group = classes.filter { it in present && it !in out }
            out += KotlinAbi.snapshotSource(group.associateWith { Files.readAllBytes(dir.resolve(it)) })
        }
        for (rel in all) if (rel !in out) out[rel] = KotlinAbi.snapshot(Files.readAllBytes(dir.resolve(rel)))
        return out
    }

    /** The output-relative paths of every `.class` under [dir] (empty when [dir] is absent). */
    private fun currentClasses(dir: Path): List<String> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.walk(dir).use { s ->
            s.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }
                .map { dir.relativize(it).toString().replace('\\', '/') }.collect(Collectors.toList())
        }
    }

    /** The `META-INF/<module>.kotlin_module` module mappings under [dir] (empty when there are none). */
    private fun moduleMappings(dir: Path): List<Path> {
        val meta = dir.resolve("META-INF")
        if (!Files.isDirectory(meta)) return emptyList()
        return Files.list(meta).use { s ->
            s.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".kotlin_module") }.collect(Collectors.toList())
        }
    }

    /** [mapping] minus the facade/part classes in [drop] (output-relative `.class` paths). */
    private fun mappingWithout(mapping: ByteArray, drop: Set<String>): ByteArray {
        val read = KotlinModuleMetadata.read(mapping)
        val module = KmModule()
        for ((pkg, parts) in read.kmModule.packageParts) {
            val facades = parts.fileFacades.filter { "$it.class" !in drop }
            val multi = parts.multiFileClassParts.filterKeys { "$it.class" !in drop }
            if (facades.isNotEmpty() || multi.isNotEmpty()) module.packageParts[pkg] = KmPackageParts(facades.toMutableList(), multi.toMutableMap())
        }
        module.optionalAnnotationClasses.addAll(read.kmModule.optionalAnnotationClasses)
        return KotlinModuleMetadata(module, read.version).write()
    }

    /** The union of two module mappings of the same module: [base] (absent → just [added]) plus [added]. */
    private fun mergeMappings(base: ByteArray?, added: ByteArray): ByteArray {
        if (base == null) return added
        val into = KotlinModuleMetadata.read(base)
        for ((pkg, parts) in KotlinModuleMetadata.read(added).kmModule.packageParts) {
            val target = into.kmModule.packageParts.getOrPut(pkg) { KmPackageParts(mutableListOf(), mutableMapOf()) }
            parts.fileFacades.forEach { if (it !in target.fileFacades) target.fileFacades += it }
            target.multiFileClassParts.putAll(parts.multiFileClassParts)
        }
        return into.write()
    }

    /** Reduce the compiler's `source → absolute .class` mapping to `source → output-relative paths`, kept to
     *  the [keep] sources (the ones whose state is being recorded this pass). */
    private fun relativizeMapping(outputs: Map<Path, List<Path>>, baseDir: Path, keep: Set<Path>): Map<Path, List<String>> {
        val base = baseDir.toAbsolutePath().normalize()
        val out = HashMap<Path, List<String>>()
        for ((src, classes) in outputs) {
            val key = src.toAbsolutePath().normalize()
            if (key !in keep) continue
            out[key] = classes.mapNotNull { c ->
                val abs = c.toAbsolutePath().normalize()
                if (abs.startsWith(base)) base.relativize(abs).toString().replace('\\', '/') else null
            }
        }
        return out
    }

    /** A digest of everything-but-the-Kotlin-sources that changes what the Kotlin sources compile to. */
    private fun contextHash(
        javaSig: Map<Path, JavaSig>, classpath: List<Path>, boot: List<Path>, jvmTarget: String,
        compilerPlugins: List<Path>, pluginOptions: List<String>,
        commonSources: List<Path>, optIns: List<String>,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        // What a snapshot in the state means; a state written under another meaning is not comparable, so it
        // reads as a changed context and the module is compiled in full once.
        md.update(ABI_FORMAT.toByteArray(Charsets.UTF_8))
        md.update(jvmTarget.toByteArray(Charsets.UTF_8))
        // An opt-in changes what compiles at all (an unopted experimental call is an error), so it is context.
        optIns.sorted().forEach { md.update("opt-in:$it".toByteArray(Charsets.UTF_8)) }
        commonSources.map { it.toAbsolutePath().normalize().toString() }.sorted()
            .forEach { md.update(it.toByteArray(Charsets.UTF_8)) }
        // Compiler plugins change the emitted bytecode (e.g. Compose's synthetic params), so applying/
        // changing one must invalidate a baseline produced without it.
        compilerPlugins.map { it.toAbsolutePath().normalize().toString() }.sorted().forEach { md.update(it.toByteArray(Charsets.UTF_8)) }
        pluginOptions.sorted().forEach { md.update(it.toByteArray(Charsets.UTF_8)) }
        boot.map { it.toAbsolutePath().normalize().toString() }.sorted().forEach { md.update(it.toByteArray(Charsets.UTF_8)) }
        // Java interop sources count by CONTENT. Generated Java is rewritten on every run that regenerates it
        // (KSP clears its output first; aapt2 rewrites R.java), so an mtime would change on every edit and
        // force a full recompile of the module even when the generated code came out identical.
        javaSig.entries.sortedBy { it.key.toString() }.forEach { (p, sig) ->
            md.update(p.toString().toByteArray(Charsets.UTF_8))
            md.update(sig.hash.toByteArray(Charsets.UTF_8))
        }
        // Classpath entries (dep outputs, libs) get a cheap path+size+mtime signature: the build engine already
        // re-runs this task only when an input truly changed, and a jar is not rewritten without a change.
        classpath.map { it.toAbsolutePath().normalize() }.sortedBy { it.toString() }.forEach { statSignature(md, it) }
        return hex(md)
    }

    /**
     * The content hash of every Java source, keyed by normalized path. A file whose size and mtime match
     * [previous] reuses its recorded hash, so only the files that were actually rewritten are read.
     */
    private fun javaSignatures(javaSources: List<Path>, previous: Map<Path, JavaSig>): Map<Path, JavaSig> {
        val out = HashMap<Path, JavaSig>()
        for (p in javaSources.map { it.toAbsolutePath().normalize() }) {
            val attrs = runCatching {
                Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes::class.java)
            }.getOrNull()?.takeIf { it.isRegularFile } ?: continue
            val size = attrs.size()
            val mtime = attrs.lastModifiedTime().toMillis()
            val known = previous[p]
            out[p] = if (known != null && known.size == size && known.mtime == mtime) known else JavaSig(size, mtime, fileHash(p))
        }
        return out
    }

    /** Feed a path + size + last-modified signature for [p] into [md] using a single stat (readAttributes). */
    private fun statSignature(md: MessageDigest, p: Path) {
        md.update(p.toString().toByteArray(Charsets.UTF_8))
        val attrs = runCatching {
            Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes::class.java)
        }.getOrNull() ?: return
        md.update(attrs.size().toString().toByteArray(Charsets.UTF_8))
        md.update(attrs.lastModifiedTime().toMillis().toString().toByteArray(Charsets.UTF_8))
    }

    private fun fileHash(p: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(runCatching { Files.readAllBytes(p) }.getOrDefault(ByteArray(0)))
        return hex(md)
    }

    private fun hex(md: MessageDigest): String =
        md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }.substring(0, 32)

    private fun clearDir(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } } }
    }

    private fun state(outputDir: Path) = ManifestStore(outputDir.resolveSibling("${outputDir.fileName}.ic"))

    private companion object {
        /** Bump when [KotlinAbi]'s snapshots change meaning. 2: private declarations and file-local classes left out. */
        const val ABI_FORMAT = "abi-2"
    }

    /** A Java source's stat at the time [hash] (its content hash) was taken. */
    private data class JavaSig(val size: Long, val mtime: Long, val hash: String)

    /** Persisted per-module incremental state (content hashes + source→class mapping + per-class ABI). */
    private data class State(
        val context: String,
        val srcHash: Map<Path, String>,
        val srcToOut: Map<Path, List<String>>,
        val abi: Map<String, String>,
        val javaSig: Map<Path, JavaSig> = emptyMap(),
    )

    /** A plain-text manifest under [dir]; keyed off the output dir so it survives restarts. */
    private class ManifestStore(val dir: Path) {
        private val file get() = dir.resolve("manifest.txt")

        fun delete() { runCatching { Files.deleteIfExists(file) } }

        fun read(): State? {
            if (!Files.isRegularFile(file)) return null
            return runCatching {
                var context = ""
                val srcHash = HashMap<Path, String>()
                val srcToOut = HashMap<Path, List<String>>()
                val abi = HashMap<String, String>()
                val javaSig = HashMap<Path, JavaSig>()
                for (line in Files.readAllLines(file)) {
                    val p = line.split('\t')
                    when (p.getOrNull(0)) {
                        "ctx" -> context = p.getOrElse(1) { "" }
                        "s" -> srcHash[Paths.get(p[1])] = p[2]
                        "o" -> srcToOut[Paths.get(p[1])] = if (p.size > 2 && p[2].isNotEmpty()) p[2].split(',') else emptyList()
                        "a" -> abi[p[1]] = p[2]
                        "j" -> javaSig[Paths.get(p[1])] = JavaSig(p[2].toLong(), p[3].toLong(), p[4])
                    }
                }
                if (context.isEmpty()) null else State(context, srcHash, srcToOut, abi, javaSig)
            }.getOrNull()
        }

        fun write(s: State) {
            runCatching {
                Files.createDirectories(dir)
                val lines = ArrayList<String>()
                lines += "ctx\t${s.context}"
                s.srcHash.forEach { (k, v) -> lines += "s\t$k\t$v" }
                s.srcToOut.forEach { (k, v) -> lines += "o\t$k\t${v.joinToString(",")}" }
                s.abi.toSortedMap().forEach { (k, v) -> lines += "a\t$k\t$v" }
                s.javaSig.forEach { (k, v) -> lines += "j\t$k\t${v.size}\t${v.mtime}\t${v.hash}" }
                Files.write(file, lines)
            }
        }
    }
}
