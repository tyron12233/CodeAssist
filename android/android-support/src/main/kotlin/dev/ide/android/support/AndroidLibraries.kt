package dev.ide.android.support

import dev.ide.android.support.tools.AarExtractor
import dev.ide.android.support.tools.AarMetadata
import dev.ide.android.support.tools.ArtProfiles
import dev.ide.model.ClasspathEntryKind
import dev.ide.model.DependencyScope
import dev.ide.model.MavenClasspath
import dev.ide.model.dedupeJarsForAndroidDex
import dev.ide.model.Module
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** A dependency AAR's `aar-metadata.properties` (AGP's `minCompileSdk` etc.), tagged with a display [name]. */
data class AarMetadataRef(val name: String, val propertiesFile: Path)

/**
 * A dependency AAR's `R` identity: its manifest [packageName] and the `R.txt` symbol table listing the
 * resources that package's `R` declares. An AAR ships no `R` classes of its own — the consumer generates
 * them — so this pair is what makes `com.google.android.material.R.attr.x` resolvable.
 */
data class AarSymbolTable(val packageName: String, val rTxt: Path)

/** A module's resolved library dependencies, split into the forms the Android pipeline consumes. */
class ResolvedLibraries(
    val compileJars: List<Path>,   // on the compileJava classpath (JARs; AAR `classes.jar` + `libs/*.jar`)
    val dexJars: List<Path>,       // dexed into the APK (the runtime/packaged subset; excludes compileOnly)
    val resDirs: List<Path>,       // AAR `res/` merged by aapt2
    val assetsDirs: List<Path>,    // AAR `assets/` packaged under `assets/`
    val jniLibDirs: List<Path>,    // AAR `jni/<abi>/` + unpacked `natives` jars, packaged under `lib/`
    val aidlDirs: List<Path>,      // AAR `aidl/`: import roots for the consumer's own AIDL compilation
    val aarPackages: List<String>, // AAR manifest packages → aapt2 `--extra-packages` (their `R` + custom attrs)
    val consumerProguardFiles: List<Path>, // AAR `proguard.txt` consumer keep rules, applied by the app's R8
    val aarManifests: List<Path>,  // AAR `AndroidManifest.xml` files → merged into the app manifest
    val aarMetadata: List<AarMetadataRef>, // compile-scope AAR `aar-metadata.properties` → checkAarMetadata
    val aarSymbols: List<AarSymbolTable>,  // AAR package + `R.txt` → the R classes a LIBRARY module compiles against
    /** Why a `natives`-scoped dependency contributed no native library (see [NativeLibraries.unpack]). The
     *  build logs these: the declaration resolved fine, so nothing else would report it. */
    val nativeWarnings: List<String> = emptyList(),
    /** Packaged AARs' `baseline-prof.txt` Baseline Profile rules, compiled into a release build's profile. */
    val artProfiles: List<Path> = emptyList(),
)

/**
 * Makes the Android build library-aware. A module's library dependencies arrive
 * through the model's classpath as `LIBRARY` entries pointing at either a `.jar` or a `.aar`. This
 * classifies them and explodes AARs ([AarExtractor]) so the build can route each part correctly: JAR/AAR
 * code to compile + dex, AAR resources to aapt2, AAR assets/jni to packaging.
 *
 * Compile vs dex scope is honoured: the compile classpath uses the compile-visible set (`api` +
 * `implementation` + `compileOnly`); only the runtime set is dexed/packaged, so a `compileOnly` library
 * (the `provided` semantics, e.g. an annotation API) is on the classpath but never lands in the APK.
 * `natives` is on neither: its artifacts hold prebuilt `.so` files, so they are unpacked into the packaged
 * `lib/<abi>/` by [NativeLibraries] instead.
 */
object AndroidLibraries {

    fun resolve(module: Module, explodeRoot: Path, variant: Set<String>? = null): ResolvedLibraries =
        classify(
            compileRoots = libraryRoots(module, DependencyScope.IMPLEMENTATION, variant),
            runtimeRoots = libraryRoots(module, DependencyScope.RUNTIME_ONLY, variant),
            // `natives` is on no classpath at all: those artifacts are unpacked into the packaged `lib/<abi>/`
            // and never compiled or dexed against. See [DependencyScope.NATIVES].
            nativeRoots = libraryRoots(module, DependencyScope.NATIVES, variant),
            explodeRoot = explodeRoot,
        )

    /**
     * The core-library desugaring runtime [module] declares in its `coreLibraryDesugaring` dependencies (see
     * [DependencyScope.CORE_LIBRARY_DESUGARING]), or null when it declares none, it has not resolved, or it
     * declares more than one ([desugarJars] then says which).
     */
    fun desugarLib(module: Module, variant: Set<String>? = null): dev.ide.android.support.tools.DesugarLib? =
        dev.ide.android.support.tools.DesugarLib.fromJars(desugarJars(module, variant))

    /**
     * The jars of [module]'s OWN `coreLibraryDesugaring` declarations: not its library modules', which may desugar
     * against another version for their own sake (AGP, too, takes the app's), since L8 must get one runtime and the
     * configuration made for it.
     */
    fun desugarJars(module: Module, variant: Set<String>? = null): List<Path> =
        module.classpath(DependencyScope.CORE_LIBRARY_DESUGARING, transitive = false, variant = variant).entries
            .filter { it.kind == ClasspathEntryKind.LIBRARY }
            .map { Paths.get(it.root.path) }

    /**
     * The libraries an instrumented test APK adds to the app it tests: the test-scoped ones the app does not
     * already ship. The test APK's code is loaded into the app's own process, ahead of the app's, so a second
     * copy of a library the app has (another version, say) would shadow the app's; AGP leaves those out too.
     */
    fun resolveInstrumentation(module: Module, explodeRoot: Path, variant: Set<String>? = null): ResolvedLibraries {
        val app = resolve(module, explodeRoot, variant)
        val appRoots = (libraryRoots(module, DependencyScope.IMPLEMENTATION, variant) +
            libraryRoots(module, DependencyScope.RUNTIME_ONLY, variant)).toSet()
        val candidates = libraryRoots(module, DependencyScope.TEST_IMPLEMENTATION, variant).filter { it !in appRoots }
        val tested = classify(candidates, candidates, emptyList(), explodeRoot)
        val appJars = (app.dexJars + app.compileJars).distinct()
        fun duplicatesApp(jar: Path) = dedupeJarsForAndroidDex(appJars.plusElement(jar)).size < appJars.size + 1
        // Then by class: two artifacts with different names can still define the same classes (the old
        // `kotlinx-coroutines-core` and its `-jvm` successor both arrive through androidx.test), and D8 refuses a
        // program that defines a class twice. A class the app or an earlier test library has is left out.
        val seen = HashSet<String>()
        appJars.forEach { seen += classesIn(it) }
        val dexJars = tested.dexJars.filterNot(::duplicatesApp).mapNotNull { jar ->
            val classes = classesIn(jar)
            val overlap = classes.filterTo(HashSet()) { it in seen }
            seen += classes
            when {
                overlap.isEmpty() -> jar
                overlap.size == classes.size -> null
                else -> withoutClasses(jar, overlap, explodeRoot.resolve("instrumentation-dedupe"))
            }
        }
        return ResolvedLibraries(
            tested.compileJars, dexJars,
            tested.resDirs, tested.assetsDirs, tested.jniLibDirs, tested.aidlDirs, tested.aarPackages,
            tested.consumerProguardFiles, tested.aarManifests, tested.aarMetadata, tested.aarSymbols,
        )
    }

    private fun classify(compileRoots: List<Path>, runtimeRoots: List<Path>, nativeRoots: List<Path>, explodeRoot: Path): ResolvedLibraries {

        val compileJars = ArrayList<Path>()
        val dexJars = ArrayList<Path>()
        val resDirs = ArrayList<Path>()
        val assetsDirs = ArrayList<Path>()
        val jniLibDirs = ArrayList<Path>()
        val aidlDirs = ArrayList<Path>()
        val aarPackages = ArrayList<String>()
        val consumerProguardFiles = ArrayList<Path>()
        val aarManifests = ArrayList<Path>()
        val aarMetadata = ArrayList<AarMetadataRef>()
        val aarSymbols = ArrayList<AarSymbolTable>()
        val artProfiles = ArrayList<Path>()

        val cache = HashMap<Path, AarExtractor.Exploded>()
        val partsSeen = HashSet<Path>()
        fun explode(aar: Path) = cache.getOrPut(aar) { AarExtractor.explode(aar, explodeRoot.resolve(AarExtractor.explodeDirName(aar))) }

        fun addAarParts(classesJars: List<Path>, res: Path?, assets: Path?, jni: Path?, aidl: Path?, manifest: Path?, proguard: Path?, metadata: Path?, rTxt: Path?, name: String) {
            compileJars.addAll(classesJars)
            res?.let { resDirs.add(it) }
            assets?.let { assetsDirs.add(it) }
            jni?.let { jniLibDirs.add(it) }
            aidl?.let { aidlDirs.add(it) }
            manifest?.let { m ->
                manifestPackage(m)?.let { pkg ->
                    aarPackages.add(pkg)
                    // An AAR with no `R.txt` declares no resources, so there is no R worth generating for it.
                    rTxt?.let { aarSymbols.add(AarSymbolTable(pkg, it)) }
                }
                aarManifests.add(m)
            }
            proguard?.let { consumerProguardFiles.add(it) }
            metadata?.let { aarMetadata.add(AarMetadataRef(name, it)) }
        }

        fun addAar(root: Path) = if (!partsSeen.add(root)) Unit else when {
            isAar(root) -> explode(root).let { addAarParts(it.classesJars, it.resDir, it.assetsDir, it.jniDir, it.aidlDir, it.manifest, it.proguardTxt, it.aarMetadata, it.rTxt, root.fileName.toString()) }
            // A Maven-resolved AAR is stored as its exploded `classes.jar`; its res/assets/jni/manifest/proguard are siblings.
            else -> root.parent.let { dir ->
                addAarParts(listOf(root), dirOrNull(dir, "res"), dirOrNull(dir, "assets"), dirOrNull(dir, "jni"),
                    dirOrNull(dir, "aidl"),
                    dir.resolve("AndroidManifest.xml").takeIf { Files.isRegularFile(it) },
                    dir.resolve("proguard.txt").takeIf { Files.isRegularFile(it) },
                    dir.resolve(AarMetadata.ENTRY_PATH).takeIf { Files.isRegularFile(it) },
                    symbolTableOf(dir),
                    dir.fileName?.toString() ?: root.toString())
            }
        }

        for (root in compileRoots) when {
            isAar(root) || isExplodedAar(root) -> addAar(root)
            isJar(root) -> compileJars.add(root)
        }
        // An AAR on the runtime classpath only (a library MODULE's `implementation` dependency, which is not on
        // the app's compile classpath) still ships its manifest, resources and assets, as AGP merges them from
        // the runtime classpath. Leaving them out dropped e.g. Compose resources' `AndroidContextProvider`
        // from the merged manifest, and the app crashed with "Android context is not initialized". Its code
        // stays off the compile classpath, as `implementation` intends.
        val compileSet = compileRoots.toSet()
        for (root in runtimeRoots) if (root !in compileSet && (isAar(root) || isExplodedAar(root))) {
            val before = compileJars.size
            addAar(root)
            while (compileJars.size > before) compileJars.removeAt(compileJars.size - 1)
        }
        // The runtime set is what gets packaged, so it is also whose Baseline Profile rules apply (AGP reads
        // them from the runtime classpath too).
        for (root in runtimeRoots) when {
            isAar(root) -> explode(root).let { dexJars.addAll(it.classesJars); it.artProfile?.let(artProfiles::add) }
            isExplodedAar(root) -> {
                dexJars.add(root)
                root.parent.resolve(ArtProfiles.RULES_FILE).takeIf { Files.isRegularFile(it) }?.let(artProfiles::add)
            }
            isJar(root) -> dexJars.add(root)
        }
        val nativesRoot = explodeRoot.resolve("natives")
        val nativeJars = nativeRoots.filter { isJar(it) }
        val natives = NativeLibraries.unpack(nativeJars, nativesRoot)
        jniLibDirs.addAll(natives.dirs)
        // The same artifact declared on a classpath instead (`implementation …:natives-arm64-v8a`, which is
        // what the add flow's default configuration and an imported libGDX-style build both produce) is
        // unpacked too. Nothing else would package it: its `.so` is at the archive root, not under `lib/`,
        // so the merge skips it, and the app crashes on `System.loadLibrary` with a build that reported no
        // problem. The jar keeps its classpath place, since dexing an artifact with no classes costs
        // nothing and this way no declaration is quietly reinterpreted. Only the `natives`-scoped set
        // warns: there the user named the scope, so a classifier that packages nothing is a mistake worth
        // reporting, while `implementation` of an ordinary jar that merely ends in an ABI name is not.
        val strayNativeJars = NativeLibraries.abiClassifierJars((compileRoots + runtimeRoots).filter { isJar(it) })
        jniLibDirs.addAll(NativeLibraries.unpack(strayNativeJars - nativeJars.toSet(), nativesRoot).dirs)
        // At most one jar per artifact before dexing/compiling: a plain `.distinct()` only collapses the same
        // path, but the IDE injects its bundled `kotlin-stdlib-<v>.jar` (a non-Maven `.platform/…` path) into
        // every Kotlin module, which collides with any Maven `kotlin-stdlib` the graph resolves (directly or
        // transitively) — two copies of `kotlin/collections/ArraysUtilJVM` etc. that make D8 fail with "Type …
        // is defined multiple times". `dedupeForAndroidDex` keys off the artifact name+version (Maven layout,
        // else the file name) so it recognises the bundled jar as `kotlin-stdlib` and keeps the newest — the
        // same collapse the layout-preview classpaths already do. Distinct artifacts pass through untouched.
        return ResolvedLibraries(
            dedupeJarsForAndroidDex(compileJars.distinct()),
            dedupeJarsForAndroidDex(dexJars.distinct()),
            resDirs.distinct(), assetsDirs.distinct(),
            jniLibDirs.distinct(), aidlDirs.distinct(), aarPackages.distinct(), consumerProguardFiles.distinct(),
            aarManifests.distinct(), aarMetadata.distinct(), aarSymbols.distinct(),
            natives.warnings,
            artProfiles.distinct(),
        )
    }

    /** The `.class` entries of [jar], or none when it cannot be read. */
    private fun classesIn(jar: Path): Set<String> = runCatching {
        ZipFile(jar.toFile()).use { zip -> zip.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }.toSet() }
    }.getOrDefault(emptySet())

    /** A copy of [jar] without the [drop] entries, kept under [dir] by the jar's identity so it is written once. */
    private fun withoutClasses(jar: Path, drop: Set<String>, dir: Path): Path {
        val key = "${jar.fileName}-${(jar.toAbsolutePath().toString() + Files.size(jar) + Files.getLastModifiedTime(jar).toMillis()).hashCode().toUInt()}-${drop.size}.jar"
        val out = dir.resolve(key)
        if (Files.isRegularFile(out)) return out
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, "dedupe", ".jar")
        ZipFile(jar.toFile()).use { zip ->
            ZipOutputStream(Files.newOutputStream(tmp)).use { zout ->
                for (entry in zip.entries()) {
                    if (entry.isDirectory || entry.name in drop) continue
                    zout.putNextEntry(ZipEntry(entry.name))
                    zip.getInputStream(entry).use { it.copyTo(zout) }
                    zout.closeEntry()
                }
            }
        }
        Files.move(tmp, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        return out
    }

    private fun libraryRoots(module: Module, scope: DependencyScope, variant: Set<String>?): List<Path> =
        module.classpath(scope, variant = variant).entries
            .filter { it.kind == ClasspathEntryKind.LIBRARY }
            .map { Paths.get(it.root.path) }

    private fun isAar(p: Path) = p.toString().endsWith(".aar", ignoreCase = true)
    private fun isJar(p: Path) = p.toString().endsWith(".jar", ignoreCase = true)
    /**
     * A `classes.jar` that the dependency resolver already exploded out of an AAR — recognised by the
     * `res/`/`assets/`/manifest siblings (or the resolver's `.extracted` marker) sitting next to it. The
     * model stores AARs by this exploded jar (not the `.aar`), so this is the common Maven-dependency form.
     */
    private fun isExplodedAar(p: Path): Boolean = p.fileName?.toString() == "classes.jar" && p.parent?.let { dir ->
        Files.isRegularFile(dir.resolve(".extracted")) || Files.isDirectory(dir.resolve("res")) ||
            Files.isRegularFile(dir.resolve("AndroidManifest.xml"))
    } == true

    /**
     * The `R.txt` of a Maven-resolved AAR exploded at [dir], or null when there is none to find.
     *
     * The resolver's exploder did not unpack `R.txt` until now, so every exploded library on a device lacks
     * it, and without it a library's R cannot be made from its own symbols. The `.aar` it was exploded from
     * still sits beside the directory (`<artifact>-<version>.aar` next to `<artifact>-<version>-exploded/`), so
     * the table is taken from there once and kept. An AAR with no `R.txt` declares no resources: an empty
     * table is left in its place, so the archive is not reopened on every build.
     */
    private fun symbolTableOf(dir: Path): Path? {
        val rTxt = dir.resolve("R.txt")
        if (Files.isRegularFile(rTxt)) return rTxt
        val name = dir.fileName?.toString()?.removeSuffix("-exploded") ?: return null
        val aar = dir.resolveSibling("$name.aar").takeIf { Files.isRegularFile(it) } ?: return null
        return runCatching {
            java.util.zip.ZipFile(aar.toFile()).use { zip ->
                val entry = zip.getEntry("R.txt")
                val tmp = Files.createTempFile(dir, "R", ".txt.tmp")
                try {
                    if (entry != null) zip.getInputStream(entry).use { Files.copy(it, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
                    Files.move(tmp, rTxt, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(tmp)
                }
            }
            rTxt
        }.getOrNull()
    }

    private fun dirOrNull(parent: Path, name: String): Path? = parent.resolve(name).takeIf { Files.isDirectory(it) }

    /** The `package` attribute of an AAR's bundled `AndroidManifest.xml`, fed to aapt2 `--extra-packages`. */
    private fun manifestPackage(manifest: Path): String? = runCatching {
        val text = Files.readAllBytes(manifest).toString(Charsets.UTF_8)
        Regex("""<manifest\b[^>]*\bpackage\s*=\s*"([^"]+)"""").find(text)?.groupValues?.get(1)
    }.getOrNull()
}
