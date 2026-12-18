package dev.ide.android.support

import dev.ide.model.derivedOutputDirs
import dev.ide.model.contentFilesUnder
import dev.ide.android.support.aidl.AidlCompiler
import dev.ide.android.support.crashlytics.Crashlytics
import dev.ide.android.support.gms.GoogleServices
import dev.ide.android.support.tasks.Aapt2CompileTask
import dev.ide.android.support.tasks.Aapt2LinkTask
import dev.ide.android.support.tasks.AndroidCompileTask
import dev.ide.android.support.tasks.AndroidKotlinCompileTask
import dev.ide.android.support.tasks.BundleTask
import dev.ide.android.support.tasks.CheckAarMetadataTask
import dev.ide.android.support.tasks.CompileAidlTask
import dev.ide.android.support.tasks.CompileArtProfileTask
import dev.ide.android.support.tasks.ConvertResourcesTask
import dev.ide.android.support.tasks.DexArchiveBuilderTask
import dev.ide.android.support.tasks.DexExternalLibsTask
import dev.ide.android.support.tasks.DexMergeTask
import dev.ide.android.support.tasks.GenerateAarRJarTask
import dev.ide.android.support.tasks.GenerateLibraryRTask
import dev.ide.android.support.tasks.LinkLibraryDependencyResourcesTask
import dev.ide.android.support.tasks.GenerateRJarTask
import dev.ide.android.support.tasks.GenerateViewBindingTask
import dev.ide.android.support.tasks.GenerateBuildConfigTask
import dev.ide.android.support.tasks.InjectAppLogProviderTask
import dev.ide.android.support.tasks.InjectCrashlyticsMappingFileIdTask
import dev.ide.android.support.tasks.InstrumentClassesTask
import dev.ide.build.engine.androidTestKotlinSourceFiles
import dev.ide.build.engine.androidTestJavaSourceFiles
import dev.ide.android.support.tasks.InstrumentationManifestTask
import dev.ide.android.support.tasks.L8DexTask
import dev.ide.android.support.tasks.ManifestMergeTask
import dev.ide.android.support.tasks.MergeJavaResourcesTask
import dev.ide.android.support.tasks.MergeNativeLibsTask
import dev.ide.android.support.tasks.MergeResourcesTask
import dev.ide.android.support.tasks.PackageAarTask
import dev.ide.android.support.tasks.PackageApkTask
import dev.ide.android.support.tasks.PackagingRules
import dev.ide.android.support.tasks.ProcessGoogleServicesTask
import dev.ide.android.support.tasks.R8LibraryFallback
import dev.ide.android.support.tasks.R8MinifyTask
import dev.ide.android.support.tasks.SharedLibraryDexer
import dev.ide.android.support.tasks.SignApkTask
import dev.ide.android.support.tasks.SignBundleTask
import dev.ide.android.support.tasks.TransformHiltClassesTask
import dev.ide.android.support.tools.Aapt2
import dev.ide.android.support.tools.Aapt2Subprocess
import dev.ide.android.support.tools.AndroidAppLogRuntime
import dev.ide.android.support.tools.AndroidSdk
import dev.ide.android.support.tools.ApkSigner
import dev.ide.android.support.tools.ApkSignerTool
import dev.ide.android.support.tools.ApksigBundleSigner
import dev.ide.android.support.tools.ApksigSigner
import dev.ide.android.support.tools.ArtProfiles
import dev.ide.android.support.tools.BundleSigner
import dev.ide.android.support.tools.Bundler
import dev.ide.android.support.tools.BundletoolInProcess
import dev.ide.android.support.tools.D8Dexer
import dev.ide.android.support.tools.D8InProcessDexer
import dev.ide.android.support.tools.D8Native
import dev.ide.android.support.tools.DebugKeystore
import dev.ide.android.support.tools.DesugarLib
import dev.ide.android.support.tools.DesugaredLibrary
import dev.ide.android.support.tools.Dexer
import dev.ide.android.support.tools.JarsignerBundleSigner
import dev.ide.android.support.tools.R8InProcessShrinker
import dev.ide.android.support.tools.R8Subprocess
import dev.ide.android.support.tools.ResourceShrink
import dev.ide.android.support.tools.Shrinker
import dev.ide.android.support.tools.SigningConfig
import dev.ide.build.ProgramInterpreter
import dev.ide.build.ProgramIo
import dev.ide.build.VariantSelector
import dev.ide.build.jvm.test.TestJavaCompileTask
import dev.ide.build.jvm.test.TestKotlinCompileTask
import dev.ide.build.jvm.test.TestRunTask
import dev.ide.build.jvm.test.TestSelector
import dev.ide.build.BuildConfiguration
import dev.ide.build.BuildContext
import dev.ide.build.BuildEnv
import dev.ide.build.BuildGoal
import dev.ide.build.BuildRequest
import dev.ide.build.BuildSystem
import dev.ide.build.ClassTransform
import dev.ide.build.KotlinCompilerPlugin
import dev.ide.build.SourceGenerator
import dev.ide.build.Task
import dev.ide.build.TaskContainer
import dev.ide.build.TaskDescriptor
import dev.ide.build.TaskGraph
import dev.ide.build.TaskName
import dev.ide.build.engine.DefaultBuildEnv
import dev.ide.build.engine.DefaultTaskContainer
import dev.ide.build.engine.GenerateSourcesTask
import dev.ide.build.engine.JarTask
import dev.ide.build.engine.LifecycleTask
import dev.ide.build.engine.ProcessResourcesTask
import dev.ide.build.engine.SimpleBuildConfiguration
import dev.ide.build.engine.applyBuildPlugins
import dev.ide.build.engine.buildDir
import dev.ide.build.engine.collapseNestedRoots
import dev.ide.build.engine.jarPath
import dev.ide.build.engine.moduleDir
import dev.ide.build.engine.outputDir
import dev.ide.build.engine.testResourceRoots
import dev.ide.build.jvm.JavaPlugin
import dev.ide.build.jvm.compose.ComposeResourcesFacet
import dev.ide.lang.kotlin.compile.BUILTIN_KOTLIN_COMPILER_PLUGINS
import dev.ide.lang.kotlin.compile.IncrementalKotlinCompiler
import dev.ide.model.BuildSystemId
import dev.ide.model.ClasspathEntryKind
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.LanguageLevel
import dev.ide.model.LibraryDependency
import dev.ide.model.Module
import dev.ide.model.ModuleDependency
import dev.ide.model.ModuleId
import dev.ide.model.ModuleType
import dev.ide.model.Project
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.readText

/**
 * The native, Gradle-free Android build system. It turns an
 * `android-app` module + a selected [dev.ide.android.support.AndroidVariant] into the incremental task
 * DAG `aapt2Compile -> aapt2Link(+R.java) -> compileJava -> dex -> packageApk -> sign`, run by
 * build-engine's generic [dev.ide.build.TaskExecutor]. Java/Kotlin compilation is owned by the language
 * modules (lang-jdt's ecj via [dev.ide.lang.jdt.compile.JdtBatchCompiler], lang-kotlin's K2 via
 * [IncrementalKotlinCompiler]), called directly by the Android compile tasks; the Android tools stay
 * injected ports defaulting to the SDK subprocess wirings.
 *
 * It shares [BuildSystemId.NATIVE] with the Java build system and distinguishes itself by [supports];
 * a host composes the two into one native build system that dispatches by module type.
 */
class AndroidBuildSystem(
    private val sdk: AndroidSdk,
    private val signing: SigningConfig,
    /**
     * The ecj/K2 `-bootclasspath`: empty on the desktop (ecj/kotlinc use the host JRE) and `android.jar` +
     * desugar stubs on ART (no host JRE to read). Host-specific, so the host supplies it. Distinct from
     * [compileBootclasspath], which separately puts `android.jar` on the regular compile `-classpath`.
     */
    private val bootClasspath: List<Path> = emptyList(),
    private val aapt2: Aapt2 = Aapt2Subprocess(sdk.aapt2),
    private val dexer: Dexer = D8Dexer(listOf(sdk.d8Jar), sdk.javaLauncher),
    /** Dexer for the dex MERGE step ([DexMergeTask]) specifically — the debug-path memory peak. Defaults to
     *  [dexer]; on ART the host injects a forked-VM D8 here so the merge gets a heap above the app cap, while
     *  the per-class archives keep using the in-process [dexer]. */
    private val mergeDexer: Dexer = dexer,
    private val shrinker: Shrinker = R8Subprocess(listOf(sdk.d8Jar), sdk.javaLauncher),
    private val signer: ApkSigner = ApkSignerTool(sdk.apksignerJar, sdk.zipalign, sdk.javaLauncher),
    /** Builds the `.aab` from a base module zip; in-process bundletool by default (it is not an SDK tool). */
    private val bundler: Bundler = BundletoolInProcess(),
    /** Signs the `.aab` (JAR/v1 only); the desktop default is `jarsigner`, the device wiring uses apksig. */
    private val bundleSigner: BundleSigner = JarsignerBundleSigner(sdk.jarsigner),
    private val kotlin: IncrementalKotlinCompiler? = null,
    /** Kotlin compiler plugins applied per module (the `platform.kotlinCompilerPlugin` EP contents; defaults
     *  to the built-ins). Shared with the [JavaPlugin] used for plain library modules in this project. */
    private val plugins: List<KotlinCompilerPlugin> = BUILTIN_KOTLIN_COMPILER_PLUGINS,
    /** Build-time source generators (the `platform.sourceGenerator` EP contents, e.g. the KSP runner). When
     *  present, each android app/lib gets a `generateSources` step ahead of its `compileKotlin`/`compileJava`,
     *  emitting into a per-variant `generated/ksp` root added to the compile source roots. Empty (the default)
     *  ⇒ no step is added and the build is byte-identical — dormant until a generator is contributed. */
    private val generators: List<SourceGenerator> = emptyList(),
    /**
     * Bytecode rewrites applied to everything about to be dexed (the `platform.classTransform` EP contents).
     * Empty (the default) ⇒ no instrumentation step is added and the dex inputs are the compile outputs
     * themselves, byte-identical to a build without the feature. See [ClassTransform].
     */
    private val classTransforms: List<ClassTransform> = emptyList(),
    /** Global content-addressed library-dex cache (e.g. the host's shared caches dir); null = per-project only. */
    private val dexCacheRoot: Path? = null,
    /** Pre-dexed libraries a debug build installs into [dexCacheRoot] before dexing the rest itself; null = none. */
    private val dexPack: dev.ide.android.support.pack.DexPackSource? = null,
    /**
     * The API level of the device this build system runs ON, when it runs on one (the phone); null on a desktop.
     * A Run installs onto that same device, so its dex can be made for it rather than for the project's minSdk
     * (see [dexApiFor]).
     */
    private val localDeviceApi: Int? = HostDevice.apiLevel(),
    /** Core-library-desugaring artifacts (desugar runtime + config jar) for an app that declares none in its
     *  `coreLibraryDesugaring` dependencies; null (the hosts) = the app must declare them. See [DesugarLib]. */
    private val desugarLib: DesugarLib? = null,
    /**
     * Resolves a build type's signing config from its `BuildType.signingConfig` reference (e.g. a keystore
     * registry id), given the app [Module] and the build-type name. Returns null to fall back to the default
     * [signing] (the debug keystore) — so an unassigned build type, or a missing/dangling reference, still
     * signs (debug) rather than failing. Null resolver ⇒ everything uses [signing] (the prior behavior).
     */
    private val signingResolver: ((Module, String) -> SigningConfig?)? = null,
    /** Max class-dex merged per batch when a debug scope is very large (the "Dex merge batch size" setting); a
     *  large app's merge is split into chunks of this size so its working set stays bounded ([DexMergeTask]).
     *  Read once per [createBuildGraph]; defaults to [DexMergeTask.DEFAULT_MERGE_CHUNK]. */
    private val mergeChunk: () -> Int = { DexMergeTask.DEFAULT_MERGE_CHUNK },
    /** The IDE log-bridge runtime woven into DEBUG builds (never release/minify). Evaluated per build graph so
     *  the host can gate it on a setting live; returns null (default) to not instrument — the build is then
     *  byte-identical to before. `:ide-android` supplies the bundled runtime when the "Forward app logs"
     *  setting is on. See [AndroidAppLogRuntime]. */
    private val appLogRuntime: () -> AndroidAppLogRuntime? = { null },
    /** The installed platform `android.jar` for a compileSdk level, or null to use [sdk]'s. Lets each module
     *  compile against its own compileSdk rather than the one platform the SDK was detected with. */
    private val platformFor: (compileSdk: Int) -> Path? = { null },
) : BuildSystem {

    override val id: BuildSystemId = BuildSystemId.NATIVE

    /**
     * The javac/ecj compile bootclasspath: `android.jar` plus the desugar stubs (`StringConcatFactory`,
     * `LambdaMetafactory`, …) when the build-tools ship them, so Java ≥ 9 string-concat and lambdas resolve
     * at compile time. Compile-only — these are never fed to D8/aapt2/the dexer (D8 desugars the indy), so
     * only the `compileJava` classpaths use this; `sdk.androidJar` stays the lone arg everywhere else.
     */
    private val compileBootclasspath: List<Path> =
        listOf(sdk.androidJar) + listOfNotNull(sdk.coreLambdaStubs.takeIf { Files.exists(it) })

    /** [facet]'s compileSdk `android.jar` from [platformFor], or the build's default when it is not installed. */
    private fun androidJarFor(facet: AndroidFacet): Path =
        platformFor(facet.compileSdk)?.takeIf { Files.isRegularFile(it) } ?: sdk.androidJar

    /** [compileBootclasspath] with [androidJar] in place of the default `android.jar`. */
    private fun compileBootclasspathFor(androidJar: Path): List<Path> =
        if (androidJar == sdk.androidJar) compileBootclasspath else listOf(androidJar) + compileBootclasspath.drop(1)

    /** [bootClasspath] with [androidJar] in place of the default `android.jar` (on ART the boot path holds it). */
    private fun bootClasspathFor(androidJar: Path): List<Path> =
        bootClasspath.map { if (it == sdk.androidJar) androidJar else it }

    override fun supports(moduleType: ModuleType): Boolean = moduleType.id.startsWith("android")

    override fun tasks(project: Project): List<TaskDescriptor> =
        project.modules.filter { supports(it.type) }.flatMap { m ->
            val isApp = m.type.id == "android-app"
            AndroidVariants.compute(m).flatMap {
                listOfNotNull(
                    // Apps assemble an APK; libraries assemble an .aar.
                    if (isApp) TaskDescriptor("assemble${it.name.cap()}", "build", "Assemble the ${it.name} APK of :${m.name}")
                    else TaskDescriptor("assembleAar${it.name.cap()}", "build", "Assemble the ${it.name} AAR of :${m.name}"),
                    // Only app modules produce an .aab (a library has no application bundle).
                    TaskDescriptor("bundle${it.name.cap()}", "build", "Bundle the ${it.name} AAB of :${m.name}")
                        .takeIf { _ -> isApp },
                )
            }
        }.distinctBy { it.name }

    override fun createBuildGraph(project: Project, request: BuildRequest): TaskGraph =
        createBuildGraph(project, request, BuildContext(env = env(project)))

    /** The environment for a graph the host realized without one: the project root plus the Android platform
     *  classpath every module in this graph compiles against. */
    private fun env(project: Project): BuildEnv =
        DefaultBuildEnv(Paths.get(project.rootDir.path), bootClasspathFor = { compileBootclasspath })

    override fun createBuildGraph(project: Project, request: BuildRequest, ctx: BuildContext): TaskGraph =
        buildGraph(project, request, ctx, test = null)

    /**
     * [createBuildGraph] for a build whose APK is about to be installed on THIS device and nowhere else: a Run.
     * Its dex is made for the device ([dexApiFor]); the graph is otherwise the same, and so is the APK's path.
     */
    fun createRunGraph(project: Project, request: BuildRequest, ctx: BuildContext): TaskGraph =
        buildGraph(project, request, ctx, test = null, deviceApi = localDeviceApi)

    /**
     * The API level a variant's code is dexed for: the project's minSdk, except for a debug build headed for a
     * device ([deviceApi]) whose minSdk is below [SharedLibraryDexer.DESUGAR_FREE_MIN_API], which is dexed for
     * that level instead.
     *
     * Below it D8 desugars each library against the others, so a library's dex depends on the whole library set:
     * it cannot be shared between projects or published, and a minSdk 23 project converted every library on the
     * phone. A Run's APK only ever lands on the phone that built it, which is at least that level (so is the IDE
     * itself), so nothing is lost by dexing for it, and the prebuilt libraries then apply. Android Studio does
     * the same for a Run. The manifest keeps the real minSdk.
     *
     * Not for a release or minified build, nor one with core-library desugaring (whose library dex is keyed on
     * the desugaring config either way): those keep the real minSdk, as does every build that is not a Run,
     * because their APK may be installed anywhere.
     */
    internal fun dexApiFor(facet: AndroidFacet, buildTypeName: String, deviceApi: Int?): Int {
        val floor = SharedLibraryDexer.DESUGAR_FREE_MIN_API
        if (deviceApi == null || deviceApi < floor || facet.minSdk >= floor || facet.coreLibraryDesugaringEnabled) return facet.minSdk
        val bt = facet.buildType(buildTypeName)
        if (bt?.debuggable == false || bt?.minifyEnabled == true) return facet.minSdk
        return floor
    }

    /**
     * Build an Android [module]'s local unit tests (`src/test`, a KMP module's `commonTest`) against its
     * [variantName] variant and run them: the module compiles as for any build, then its tests compile against
     * that output and its classpath, and run on the bytecode VM like a plain JVM module's
     * ([dev.ide.build.jvm.JavaBuildSystem.createTestGraph]). On device `android.*` calls reach the real
     * framework; on the desktop they reach `android.jar`'s stubs, as in Gradle without Robolectric.
     */
    fun createTestGraph(
        project: Project,
        module: Module,
        variantName: String,
        selector: TestSelector,
        interpreter: ProgramInterpreter,
        programIo: ProgramIo? = null,
        ctx: BuildContext = BuildContext(env = env(project)),
    ): TaskGraph = buildGraph(
        project, BuildRequest(listOf(module.id), VariantSelector(variantName), BuildGoal.COMPILE_ONLY), ctx,
        test = TestPlan(module.id, selector, interpreter, programIo),
    )

    /**
     * Build [module]'s app for [variantName] AND its instrumented test APK (`androidTest` sources), both signed with
     * the variant's key, for `am instrument` to run on a device: AGP's `assemble<Variant>` plus
     * `assemble<Variant>AndroidTest`. The test APK is at [signedAndroidTestApkPath], its package [testPackageOf].
     */
    fun createAndroidTestGraph(
        project: Project,
        module: Module,
        variantName: String,
        ctx: BuildContext = BuildContext(env = env(project)),
    ): TaskGraph = buildGraph(
        project, BuildRequest(listOf(module.id), VariantSelector(variantName), BuildGoal.ASSEMBLE), ctx,
        test = null, androidTest = module.id,
    )

    /** A test run riding a compile-only graph: whose tests, which of them, and what runs them. */
    private class TestPlan(val module: ModuleId, val selector: TestSelector, val interpreter: ProgramInterpreter, val io: ProgramIo?)

    private fun buildGraph(
        project: Project, request: BuildRequest, ctx: BuildContext, test: TestPlan?, androidTest: ModuleId? = null,
        deviceApi: Int? = null,
    ): TaskGraph {
        val byId = project.modules.associateBy { it.id }
        val targets = (if (request.targets.isEmpty()) project.modules.map { it.id } else request.targets)
            .mapNotNull { byId[it] }
            .filter { supports(it.type) }

        // One configuration phase: the Java plugin contributes each plain library module's tasks
        // (compileJava/processResources/classes/jar); the android tasks are added here and wired to the
        // Java tasks by name (e.g. dexBuilderLib dependsOn `:lib:jar`). The container realizes it at build().
        val tasks = DefaultTaskContainer()
        // Plain library modules pulled into an Android build compile against the Android platform (android.jar)
        // like the app itself — the same boot classpath for every module in this graph.
        val javaPlugin = JavaPlugin({ bootClasspath }, kotlin, plugins)
        val withJar = request.goal != BuildGoal.COMPILE_ONLY
        val registered = HashSet<ModuleId>()
        // Made before any task is registered, because the packaging tasks read what plugins declare on it
        // (native libraries a plugin compiles) from their lazy factories, which run after the plugins below.
        val config = SimpleBuildConfiguration(project, request, tasks, id, ctx.env)
        for (target in targets) {
            val variant = AndroidVariants.select(target, request.variant.name)
                ?: AndroidVariants.defaultVariant(target) ?: continue
            val targetFacet = target.facets.get(AndroidFacet.KEY) ?: continue
            for (m in moduleClosure(target, byId)) {
                if (!registered.add(m.id)) continue
                if (m.facets.get(AndroidFacet.KEY) != null) registerAndroidLibrary(tasks, m, byId, withJar, variant, targetFacet, test)
                else javaPlugin.registerModule(tasks, m, byId, withJar)   // reuse the Java plugin
            }
            // An `android-lib` TARGET packages an .aar (assembleAar); an `android-app` builds the APK/AAB.
            if (target.type.id == "android-lib") {
                // The library target isn't in its own moduleClosure — register its build tasks, then the AAR
                // (not for a test run, which needs the library's classes and nothing packaged).
                if (registered.add(target.id)) registerAndroidLibrary(tasks, target, byId, withJar = test == null, variant, targetFacet, test)
                if (test == null) appendAar(tasks, target, variant, targetFacet, config)
            } else {
                appendApp(tasks, target, variant, request.goal, byId, config, test, androidTest, deviceApi)
            }
        }
        // Contributed build logic (BUILD_PLUGIN_EP) lands after every android/java task is registered, so it
        // can wire by name to them (`:app:assembleDebug`, `:app:compileJava`); realize once afterwards.
        applyBuildPlugins(config, ctx.plugins, ctx.onExtensionError)
        return tasks.build()
    }

    /** Register a task with its (name-based) hard dependencies; the factory runs lazily at realize. */
    private fun TaskContainer.task(name: TaskName, deps: List<TaskName> = emptyList(), create: () -> Task) {
        register(name, create).configure { if (deps.isNotEmpty()) dependsOn(*deps.toTypedArray()) }
    }

    private fun appendApp(
        tasks: TaskContainer,
        app: Module,
        variant: AndroidVariant,
        goal: BuildGoal,
        byId: Map<ModuleId, Module>,
        config: BuildConfiguration,
        test: TestPlan? = null,
        androidTest: ModuleId? = null,
        deviceApi: Int? = null,
    ) {
        val facet = app.facets.get(AndroidFacet.KEY) ?: return
        // The module's compileSdk platform when one is installed, else the build's default android.jar, for
        // compiling, linking and shrinking. D8 keeps the default jar: it reads it only to desugar, and the shared
        // library-dex cache stays valid whichever platform a module compiles against.
        val androidJar = androidJarFor(facet)
        val compileBootclasspath = compileBootclasspathFor(androidJar)
        val bootClasspath = bootClasspathFor(androidJar)
        // What the code is dexed for: the minSdk, or this device for a Run (see dexApiFor). Device dex is kept in
        // directories of its own, so an Assemble after a Run can never package dex made for a newer Android.
        val dexApi = dexApiFor(facet, variant.buildTypeName, deviceApi)
        val layout = Layout(app, variant.name, dexFlavor = if (dexApi == facet.minSdk) "" else "-api$dexApi")
        val v = variant.name.cap()
        fun step(s: String) = TaskName(":${app.name}:$s$v")

        val libs = AndroidLibraries.resolve(app, layout.explodedAar, variant.configurations)
        val appModuleOutputs = app.classpath(DependencyScope.IMPLEMENTATION, variant = variant.configurations).entries
            .filter { it.kind == ClasspathEntryKind.MODULE_OUTPUT }.map { Paths.get(it.root.path) }

        val closure = moduleClosure(app, byId)
        val depAndroidLibs = closure.filter { it.facets.get(AndroidFacet.KEY) != null }
        // As AGP builds them, for every project: aapt2 writes only the app's R, plus its symbol table, and each
        // library's R is made from that library's own R.txt with the final ids. There used to be a second way,
        // for modules without `nonTransitiveRClass`: aapt2's `--extra-packages`, which gives EVERY library package
        // a copy of the app's whole table. No Gradle build does that, and a Material app paid for it on every
        // clean build: 103 MB of R.java for 41 packages, 358,000 fields to generate and dex, 48 s of a 66 s
        // build on a phone. The app's own R is complete either way (see AndroidFacet.nonTransitiveRClass).
        val appRTxt = layout.rJar.resolveSibling("R.txt")
        val librarySymbols =
            depAndroidLibs.mapNotNull { lib ->
                lib.facets.get(AndroidFacet.KEY)?.namespace?.let { it to buildDir(lib).resolve("intermediates").resolve("r").resolve("R.txt") }
            } + libs.aarSymbols.map { it.packageName to it.rTxt }

        // Firebase/Play Services: a google-services.json in the module generates string resources merged
        // into the app's res (below the app's own res, so the app can still override). Located AGP-style.
        val gmsJson = GoogleServices.findJson(layout.moduleDir, variant)
        val gmsRes = if (gmsJson != null) listOf(layout.generatedGmsRes) else emptyList()

        // Crashlytics: its runtime demands a build-id string resource that only its Gradle plugin writes, and
        // it initializes itself from the <provider> its own AAR merges into the manifest, so an app that just
        // HAS the library on the classpath crashes on startup until we supply that resource ourselves.
        // The RUNTIME closure, not the compile classpath: what matters is whether Crashlytics is PACKAGED
        // (it self-initializes from the manifest), and a library module's non-exported `implementation` dep
        // reaches the APK without ever appearing on the app's compile classpath.
        val usesCrashlytics = Crashlytics.onClasspath(
            app.classpath(DependencyScope.RUNTIME_ONLY, variant = variant.configurations).entries.map { Paths.get(it.root.path) },
        )
        val crashlyticsRes = if (usesCrashlytics) listOf(layout.generatedCrashlyticsRes) else emptyList()

        // A dependency lib contributes the resources/assets of ITS matching variant (build-type-first), not
        // all its source sets, so a debug-only or flavor-only resource doesn't leak into the wrong variant.
        fun depRoots(dep: Module, role: ContentRole): List<Path> =
            contentRoots(dep, AndroidVariants.matchLibraryVariant(dep, variant, facet), role)
        // Resources in ascending priority: dependency modules, downloaded libraries, then the app's own (with
        // what is generated for it). A later one overrides an earlier one's resource of the same name.
        val moduleRes = depAndroidLibs.flatMap { depRoots(it, ContentRole.ANDROID_RES) }
        val projectRes = gmsRes + crashlyticsRes + contentRoots(app, variant, ContentRole.ANDROID_RES)
        // The libraries' resources are merged and compiled by themselves, apart from the project's. They are
        // most of the table (Material alone is some two thousand files) and never change between builds, yet
        // merged into one tree with the app's they were re-merged and recompiled for every edited string: 7 s
        // of a 15 s build on a phone. Apart, those two tasks stay up to date, and an edit compiles only the
        // project's own resources. The link takes the tiers in the same order, each above the first as an
        // overlay, so what overrides what is unchanged. With no library resources there is one tier, as before.
        val splitRes = libs.resDirs.isNotEmpty()
        val mergeResInputs = if (splitRes) projectRes else moduleRes + libs.resDirs + projectRes
        // SOURCE plus the module's declared GENERATED roots, so a generated root is compiled here exactly as
        // it is on the Java pipeline. Nested roots are collapsed: a project that declares `build/generated`
        // would otherwise present the pipeline's own generated directories twice.
        val sourceRoots =
            collapseNestedRoots(contentRoots(app, variant, ContentRole.SOURCE) + roots(variant, ContentRole.GENERATED), app.derivedOutputDirs())
        val assetsDirs = depAndroidLibs.flatMap { depRoots(it, ContentRole.ASSETS) } +
            libs.assetsDirs + contentRoots(app, variant, ContentRole.ASSETS)
        val level = levelOf(app.languageLevel)
        val bt = facet.buildType(variant.buildTypeName)
        val release = bt?.debuggable == false
        val minify = bt?.minifyEnabled == true
        // shrinkResources requires minify (R8's reachable-code analysis drives it); ignored otherwise (AGP errors).
        val shrinkResources = minify && bt.shrinkResources
        // Debug-only IDE log bridge: on a debuggable, non-minified build the host-supplied runtime is woven in
        // (its ContentProvider registered in the manifest + its classes added to the external dex scope), so
        // the running app forwards its logs back to the IDE. Never touches release/minify builds; the DEX goal
        // (layout-preview dex-prepare) is excluded so its dex-bucket seeding stays byte-identical.
        val appLog = appLogRuntime()?.takeIf { bt?.debuggable == true && !minify && goal != BuildGoal.DEX }
        // An app bundle (.aab) is built from PROTO resources, so force proto linking for the bundle goal too.
        val bundle = goal == BuildGoal.BUNDLE
        val protoResources = shrinkResources || bundle

        // versionName composed as AGP does: flavor override (else defaultConfig) + build-type suffix.
        val flavorVersionName = variant.flavorNames.firstNotNullOfOrNull { fn ->
            facet.productFlavors.firstOrNull { it.name == fn }?.versionName
        }
        val versionName = (flavorVersionName ?: facet.versionName) +
            (facet.buildType(variant.buildTypeName)?.versionNameSuffix ?: "")
        val versionCode = facet.versionCode
        // AGP DSL-wins: the facet value overrides a manifest-declared android:versionCode/versionName only
        // when it is authoritative — an explicit non-default value, or (for versionName) a flavor override.
        // Left at the default it is treated as unset, so a manifest-declared value is respected. When
        // authoritative we strip the manifest's attribute in the merge so aapt2 injects `versionCode`/
        // `versionName` (its --version-code/--version-name inject only when the manifest declares none).
        val versionCodeAuthoritative = facet.versionCode != AndroidFacet.DEFAULT_VERSION_CODE
        val versionNameAuthoritative = flavorVersionName != null || facet.versionName != AndroidFacet.DEFAULT_VERSION_NAME

        // applicationId (AGP: flavor override else namespace, + flavor & build-type suffixes) — the value of
        // the ${applicationId} manifest placeholder Firebase/Play Services authorities depend on. Same
        // computation the run/launch + app-log-capture paths use (AndroidVariants.applicationId), one source.
        val applicationId = AndroidVariants.applicationId(facet, variant)
        // The built-in applicationId/packageName plus the placeholders the module declares (defaultConfig +
        // flavors + build type). A dependency's manifest routinely REQUIRES one of the module's: the Myket
        // billing client names `${marketApplicationId}`/`${marketPermission}`, and an unresolved placeholder
        // fails the aapt2 link, so a declared value has to reach the merge.
        val manifestPlaceholders = AndroidVariants.manifestPlaceholders(facet, variant)
        // Library manifests to merge, in decreasing priority: local android-lib modules, then external AARs.
        val depLibManifests = depAndroidLibs.mapNotNull { lib ->
            val libFacet = lib.facets.get(AndroidFacet.KEY) ?: return@mapNotNull null
            moduleDir(lib).resolve(libFacet.manifest).takeIf { Files.exists(it) }
        }
        val libraryManifests = depLibManifests + libs.aarManifests

        val directDepCompiles = directModuleDeps(app, byId).map { TaskName(":${it.name}:compileJava") }

        // Kotlin: upstream modules' `kotlin-classes` (sibling of their Java output) join the compile classpath;
        // when the app itself has `.kt`, its own `compileKotlin` runs first and its output is added too.
        val upstreamKotlin = appModuleOutputs.map { it.resolveSibling("kotlin-classes") }
        val appHasKotlin = kotlin != null && containsKotlin(sourceRoots, app)
        val directDepKotlin = directModuleDeps(app, byId).filter { moduleHasKotlin(it) }
            .map { TaskName(":${it.name}:compileKotlin") }
        val kotlinClasspath = compileBootclasspath + libs.compileJars + appModuleOutputs + upstreamKotlin
        // The Java compile resolves `R` from the generated R.jar (Kotlin keeps resolving it from `R.java` source).
        val compileClasspath = kotlinClasspath + listOf(layout.rJar) + if (appHasKotlin) listOf(layout.kotlinClasses) else emptyList()

        // generateSources (KSP etc.): run the source generators into the module's `generated/ksp` root ahead of
        // the compile tasks; that root joins the compile source roots below so generated .kt/.java compile +
        // index like hand-written code. KSP's `libraries` = the compile classpath (android.jar + deps + libs;
        // the generator drops not-yet-existing entries like R.jar/kotlin-classes). Dormant when no generator is
        // contributed (`generators` empty ⇒ no task, `sourceRoots` unchanged, build byte-identical).
        val generateSources: TaskName? = if (generators.isNotEmpty()) {
            val gs = step("generateSources")
            tasks.task(gs, directDepCompiles + directDepKotlin) {
                GenerateSourcesTask(app, gs, generators, layout.kspGen, { kotlinClasspath }, acceptedGeneratorWarnings(app))
            }
            gs
        } else null
        val genSourceRoots = collapseNestedRoots(sourceRoots + listOfNotNull(generateSources?.let { layout.kspGen }), app.derivedOutputDirs())

        val mergeRes = step("mergeResources")
        val processManifest = step("processManifest")
        val aapt2Compile = step("aapt2Compile")
        val aapt2Link = step("aapt2Link")
        val generateRFile = step("generateRFile")
        val compileKotlin = step("compileKotlin")
        val compile = step("compileJava")
        // buildFeatures { viewBinding }: generate <Layout>Binding.java from this module's own layouts, fed to
        // both compile tasks as an extra source root. Independent of R generation (it only references R), but
        // the compile tasks already depend on aapt2Link so R exists when this generated code is compiled.
        val viewBinding = if (facet.buildFeatures.viewBinding) step("generateViewBinding") else null
        if (viewBinding != null) {
            tasks.task(viewBinding) {
                GenerateViewBindingTask(
                    viewBinding, contentRoots(app, variant, ContentRole.ANDROID_RES), facet.namespace, layout.viewBindingGen,
                )
            }
        }
        // buildFeatures { buildConfig }: `<namespace>.BuildConfig` for this variant, another extra source root.
        // Its version is the effective one: the DSL's when set, else what the manifest declares.
        val buildConfig = if (facet.buildFeatures.buildConfig) step("generateBuildConfig") else null
        if (buildConfig != null) {
            val manifestXml = runCatching { moduleDir(app).resolve(facet.manifest).readText() }.getOrNull()
            fun manifestAttr(name: String) = manifestXml?.let { Regex("""android:$name\s*=\s*"([^"]*)"""").find(it)?.groupValues?.get(1) }
            val fields = BuildConfigs.fields(
                facet, variant,
                versionCode = if (versionCodeAuthoritative) versionCode else manifestAttr("versionCode")?.toIntOrNull() ?: versionCode,
                versionName = if (versionNameAuthoritative) versionName else manifestAttr("versionName") ?: versionName,
            )
            val source = BuildConfigs.render(facet.namespace, fields)
            tasks.task(buildConfig) { GenerateBuildConfigTask(buildConfig, facet.namespace, source, layout.buildConfigGen) }
        }
        val vbGenDirs = listOfNotNull(viewBinding).map { layout.viewBindingGen } +
            listOfNotNull(buildConfig).map { layout.buildConfigGen }
        val vbDep = listOfNotNull(viewBinding, buildConfig)

        // AIDL: `.aidl` under the variant's aidl roots becomes the Binder interface/Stub/Proxy Java, in a
        // generated root both compile tasks read. There is no `buildFeatures` flag to turn this on (AGP has
        // one; a mobile IDE where a silently-skipped file is hard to diagnose is better served by just
        // compiling what is there): a module with no `.aidl` registers no task and builds byte-identically.
        // Dependency modules' and AARs' aidl folders are IMPORT roots: they contribute the parcelable and
        // interface declarations this module's files may reference, without being generated a second time.
        val aidlSourceRoots = contentRoots(app, variant, ContentRole.AIDL)
        val aidlImportRoots = depAndroidLibs.flatMap { depRoots(it, ContentRole.AIDL) } + libs.aidlDirs
        val compileAidl = if (hasAidlSources(aidlSourceRoots)) step("compileAidl") else null
        if (compileAidl != null) {
            val aidlClasspath = compileBootclasspath + libs.compileJars
            tasks.task(compileAidl) {
                CompileAidlTask(
                    compileAidl, aidlSourceRoots, aidlImportRoots, sdk.frameworkAidl, { aidlClasspath }, layout.aidlGen,
                )
            }
        }
        val aidlGenDirs = listOfNotNull(compileAidl).map { layout.aidlGen }
        val aidlDep = listOfNotNull(compileAidl)

        // google-services.json (when present) generates res that the merge consumes, so it runs first.
        val mergeResDeps = buildList {
            if (gmsJson != null) {
                val processGms = step("processGoogleServices")
                tasks.task(processGms) {
                    ProcessGoogleServicesTask(processGms, gmsJson, applicationId, facet.namespace, layout.generatedGmsRes)
                }
                add(processGms)
            }
            if (usesCrashlytics) {
                val injectCrashlytics = step("injectCrashlyticsMappingFileId")
                tasks.task(injectCrashlytics) {
                    InjectCrashlyticsMappingFileIdTask(injectCrashlytics, layout.generatedCrashlyticsRes)
                }
                add(injectCrashlytics)
            }
        }
        tasks.task(mergeRes, mergeResDeps) { MergeResourcesTask(mergeRes, mergeResInputs, layout.mergedRes) }
        // The lower tiers, lowest first: (merged dir, compiled dir, the task that compiles it).
        val lowerResTiers = ArrayList<Triple<Path, Path, TaskName>>()
        if (splitRes) {
            fun tier(label: String, inputs: List<Path>, merged: Path, compiled: Path) {
                if (inputs.isEmpty()) return
                val merge = step("merge${label}Resources")
                val compile = step("compile${label}Resources")
                tasks.task(merge) { MergeResourcesTask(merge, inputs, merged) }
                tasks.task(compile, listOf(merge)) { Aapt2CompileTask(compile, listOf(merged), compiled, aapt2, crunch = release) }
                lowerResTiers += Triple(merged, compiled, compile)
            }
            tier("Module", moduleRes, layout.mergedModuleRes, layout.compiledModuleRes)
            tier("Library", libs.resDirs, layout.mergedLibRes, layout.compiledLibRes)
        }
        // Fail early (before compilation) if a dependency AAR requires a higher compileSdk than the app has
        // (AGP's checkAarMetadata). Gates processManifest so a violation stops the build with a clear message.
        val checkAarMeta = step("checkAarMetadata")
        tasks.task(checkAarMeta) {
            CheckAarMetadataTask(checkAarMeta, libs.aarMetadata, facet.compileSdk, layout.aarMetadataCheck, androidJar)
        }
        // Merge dependency-library + AAR manifests into the app manifest (so their components/permissions
        // land in the APK), substituting ${applicationId} etc. The linked manifest is the merged one.
        // The variant's own manifests overlay the main one, as AGP merges them: `src/debug/AndroidManifest.xml`
        // (a Flutter app's INTERNET permission is there), a flavor's, the variant's, highest priority first.
        val mainManifest = layout.manifest(facet).toAbsolutePath().normalize()
        val overlayManifests = sourceSetNames(app, variant).filter { it != "main" }.reversed()
            .map { moduleDir(app).resolve("src").resolve(it).resolve("AndroidManifest.xml") }
            .filter { it.toAbsolutePath().normalize() != mainManifest }
        tasks.task(processManifest, listOf(checkAarMeta)) {
            ManifestMergeTask(
                processManifest, layout.manifest(facet), libraryManifests, manifestPlaceholders,
                facet.minSdk, facet.targetSdk, layout.mergedManifest, facet.namespace,
                stripVersionCode = versionCodeAuthoritative, stripVersionName = versionNameAuthoritative,
                overlayManifests = overlayManifests,
            )
        }
        // On a debug build, splice the log-bridge <provider> into the merged manifest before linking; aapt2
        // then links the instrumented copy. Non-debug builds link the plain merged manifest directly.
        val linkManifest: Path
        val manifestDep: TaskName
        if (appLog != null) {
            val injectAppLogTask = step("injectAppLogProvider")
            val authority = "$applicationId.${appLog.authoritySuffix}"
            tasks.task(injectAppLogTask, listOf(processManifest)) {
                InjectAppLogProviderTask(injectAppLogTask, layout.mergedManifest, appLog.providerClassName, authority, appLog.sinkAction, layout.instrumentedManifest)
            }
            linkManifest = layout.instrumentedManifest
            manifestDep = injectAppLogTask
        } else {
            linkManifest = layout.mergedManifest
            manifestDep = processManifest
        }
        tasks.task(aapt2Compile, listOf(mergeRes)) { Aapt2CompileTask(aapt2Compile, listOf(layout.mergedRes), layout.compiledRes, aapt2, crunch = release) }
        // A minify build needs aapt2's manifest/layout keep rules so R8 does not strip XML-referenced classes;
        // a shrinkResources build additionally links proto resources (R8's resource-shrinker input form).
        tasks.task(aapt2Link, listOf(aapt2Compile, manifestDep) + lowerResTiers.map { it.third }) {
            Aapt2LinkTask(
                aapt2Link,
                layout.compiledRes,
                linkManifest,
                androidJar,
                facet.namespace,
                emptyList(), // no --extra-packages: library R classes come from their R.txt (generateRFile)
                facet.minSdk,
                facet.targetSdk,
                versionCode,
                versionName,
                layout.genJava,
                if (protoResources) layout.protoAp else layout.resourcesAp,
                aapt2,
                proguardRules = if (minify) layout.aaptProguardRules else null,
                protoFormat = protoResources,
                mergedRes = layout.mergedRes,
                lowerTiers = lowerResTiers.map { it.second },
                lowerMergedRes = lowerResTiers.map { it.first },
                rTxt = appRTxt,
                idsFile = layout.resIds,
                // R8 shrinks this variant's resources by the R fields its code reads, so none may be inlined.
                nonFinalIds = shrinkResources,
                sourceManifests = overlayManifests + listOf(mainManifest), // listOf(): a Path is an Iterable of its name elements
                // Shared by every project when the host has a shared cache; else kept with this module's build.
                frameworkTable = { jar ->
                    dev.ide.android.support.tools.FrameworkTable.forLinking(
                        jar, dexCacheRoot?.resolveSibling("framework-res") ?: layout.frameworkRes,
                    )
                },
            )
        }
        // Package the generated R.java (app + every --extra-package) as R.jar bytecode instead of compiling it.
        tasks.task(generateRFile, listOf(aapt2Link) + depAndroidLibs.map { TaskName(":${it.name}:generateR") }) {
            // An AAR without an R.txt names no resources of its own: its package gets the whole table.
            val listed = librarySymbols.mapTo(HashSet()) { it.first }
            GenerateRJarTask(
                generateRFile, layout.genJava, layout.rJar, appRTxt, librarySymbols, libs.aarPackages.filter { it !in listed },
                dexJars = dev.ide.android.support.tasks.RBytecodeGenerator.SplitJars(layout.appRJar, layout.libraryRJar),
                // R8 shrinks this variant's resources by the R fields its code reads, so none may be inlined.
                nonFinal = shrinkResources,
            )
        }
        if (appHasKotlin) {
            tasks.task(compileKotlin, listOf(aapt2Link) + directDepCompiles + directDepKotlin + vbDep + aidlDep + listOfNotNull(generateSources)) {
                AndroidKotlinCompileTask(
                    app,
                    compileKotlin,
                    genSourceRoots,
                    layout.genJava,
                    kotlinClasspath,
                    layout.kotlinClasses,
                    level,
                    bootClasspath,
                    kotlin,
                    plugins,
                    extraGenDirs = vbGenDirs + aidlGenDirs,
                )
            }
        }

        // The app compiles its own sources + ViewBinding; `R` arrives as R.jar (from generateRFile) on the
        // classpath, not as compiled source. Non-R generated files (e.g. Manifest.java) are still compiled.
        tasks.task(
            compile,
            listOf(aapt2Link, generateRFile) + directDepCompiles + (if (appHasKotlin) listOf(compileKotlin) else emptyList()) + vbDep + aidlDep + listOfNotNull(generateSources)
        ) {
            AndroidCompileTask(
                compile,
                genSourceRoots,
                layout.genJava,
                compileClasspath,
                layout.classes,
                level,
                bootClasspath,
                extraGenDirs = vbGenDirs + aidlGenDirs,
                excludedDirs = app.derivedOutputDirs(),
            )
        }
        // The app's project-scope dex covers both the Java and (when present) the Kotlin output.
        val appProjectClasses = listOf(layout.classes) + if (appHasKotlin) listOf(layout.kotlinClasses) else emptyList()

        if (test != null && test.module == app.id) {
            registerTests(
                tasks, app, test, step = ::step, variantConfigs = variant.configurations,
                mainOutputs = appProjectClasses, kotlinMain = layout.kotlinClasses,
                compileClasspath = compileClasspath, platform = compileBootclasspath, bootClasspath = bootClasspath,
                mainTasks = listOf(compile), testRoot = layout.classes.parent, level = level,
            )
        }
        if (goal == BuildGoal.COMPILE_ONLY) return

        // Hilt: rewrite each `@AndroidEntryPoint`/`@HiltAndroidApp` class to extend its generated `Hilt_`
        // sibling: the half of Hilt that the Gradle plugin (which this build system has no equivalent of)
        // contributes, and which the processor option the IDE passes it promises will happen. The rewritten
        // copy REPLACES the raw compile output as the dex/R8 input; the raw dirs stay untouched, so they
        // remain the compile classpath and the compile tasks keep their up-to-date check.
        val transformHilt = if (usesHilt(app)) step("transformHiltClasses") else null
        if (transformHilt != null) {
            val deps = listOf(compile) + if (appHasKotlin) listOf(compileKotlin) else emptyList()
            tasks.task(transformHilt, deps) {
                TransformHiltClassesTask(transformHilt, appProjectClasses, layout.hiltClasses)
            }
        }
        val hiltOrRawClasses = if (transformHilt != null) listOf(layout.hiltClasses) else appProjectClasses

        val pkg = step("packageApk")
        val sign = step("sign")

        // Inputs to dex, by AGP scope: sub-module `jar` artifacts (consumed BY NAME) and external libraries.
        val rawSubProjectJars = closure.map { jarPath(it) }
        val moduleJarProducers = closure.map { TaskName(":${it.name}:jar") }
        // The debug-only log-bridge runtime rides the external dex scope (its immutable jar is content-hashed,
        // so it's dexed once and cached like any library); null on release/non-instrumented builds.
        val rawExternalJars = libs.dexJars + (appLog?.let { listOf(it.runtimeJar) } ?: emptyList())

        // Contributed bytecode rewrites (`platform.classTransform`): everything below dexes the instrumented
        // copies instead of the compile outputs. Like the Hilt transform above, the originals are left alone
        // so they stay the compile classpath and keep their up-to-date check.
        val transforms = classTransforms.filter { it.appliesTo(app.name) }
        val instrument = if (transforms.isEmpty()) null else step("instrumentClasses")
        val dexProjectClasses: List<Path>
        val subProjectJars: List<Path>
        val externalJars: List<Path>
        if (instrument != null) {
            val staging = layout.instrumented
            val instrumentedJars = (rawSubProjectJars + rawExternalJars)
                .associateWith { InstrumentClassesTask.instrumentedJar(staging, it, transforms) }
            tasks.task(
                instrument,
                listOf(compile) + listOfNotNull(transformHilt) + moduleJarProducers,
            ) {
                InstrumentClassesTask(
                    instrument, app.name, hiltOrRawClasses, rawSubProjectJars + rawExternalJars,
                    transforms, staging,
                )
            }
            dexProjectClasses = hiltOrRawClasses.map { InstrumentClassesTask.instrumentedClassDir(staging, it) }
            subProjectJars = rawSubProjectJars.map { instrumentedJars.getValue(it) }
            externalJars = rawExternalJars.map { instrumentedJars.getValue(it) }
        } else {
            dexProjectClasses = hiltOrRawClasses
            subProjectJars = rawSubProjectJars
            externalJars = rawExternalJars
        }
        // The app's R.jar (generateRFile): dexed in its OWN scope (rArchives) and merged into the PROJECT dex layer,
        // where AGP keeps R — NOT the external scope. Content-hashed, so it re-dexes only when resources change,
        // and being out of the external scope means a resource edit never re-dexes or re-merges the stable libraries.
        // What is dexed: the app's R and the libraries' as two jars, so the libraries' is dexed once. R8 takes
        // the one jar, since it reads the whole program anyway.
        val rJars = listOf(layout.appRJar, layout.libraryRJar)

        // Packaging merges (AGP's merge<Variant>NativeLibs / merge<Variant>JavaResource). Native libs come from
        // the app's own `src/*/jniLibs`, each dep android-lib's jniLibs, exploded-AAR `jni/`, and `lib/<abi>/*.so`
        // inside external jars; ordered app-first so a pickFirst duplicate keeps the app's copy. Java resources
        // come from `src/*/resources` (app + dep libs) and the non-class entries of the sub-module + external jars.
        val mergeNativeLibs = step("mergeNativeLibs")
        val mergeJavaRes = step("mergeJavaResource")
        val jniDirs = contentRoots(app, variant, ContentRole.JNI_LIBS) +
            depAndroidLibs.flatMap { depRoots(it, ContentRole.JNI_LIBS) } + libs.jniLibDirs
        val javaResDirs = contentRoots(app, variant, ContentRole.RESOURCE) +
            depAndroidLibs.flatMap { depRoots(it, ContentRole.RESOURCE) }
        val nativeLibsFilter = PackagingRules.jniLibsFilter(facet.packaging.jniLibs)
        val javaResFilter = PackagingRules.resourceFilter(facet.packaging.resources)
        // externalJars are static (resolved on disk); only the sub-module jars need building first.
        val nativeWarnings = libs.nativeWarnings + misplacedNativeWarnings(app, variant) +
            depAndroidLibs.flatMap { misplacedNativeWarnings(it, AndroidVariants.matchLibraryVariant(it, variant, facet)) }
        // Native libraries a plugin compiles for the app or for any module it packages. Read when the graph is
        // realized rather than now: the plugins that declare them are applied after every task is registered.
        val nativeModules = (listOf(app) + closure).distinctBy { it.id }
        fun contributedNative() = nativeModules.flatMap { config.nativeLibraries(it) }
        // Assets a plugin produces for the app or a module it packages (a compiled Flutter program and its
        // bundle), after the declared roots. Read at realize time for the same reason as the native ones.
        fun packagedAssets() = (assetsDirs + nativeModules.flatMap { config.assets(it) }.map { it.dir }).distinct()
        fun assetProducers() = nativeModules.flatMap { config.assets(it) }.map { it.producedBy }.distinct()
        tasks.task(mergeNativeLibs) {
            MergeNativeLibsTask(
                mergeNativeLibs, jniDirs + contributedNative().map { it.dir }.distinct(), externalJars,
                nativeLibsFilter, layout.mergedNativeLibs, nativeWarnings,
            )
        }
        tasks.named(mergeNativeLibs).configure {
            contributedNative().forEach { dependsOn(it.producedBy) }
        }
        tasks.task(mergeJavaRes, moduleJarProducers) {
            MergeJavaResourcesTask(mergeJavaRes, javaResDirs, subProjectJars + externalJars, javaResFilter, layout.mergedJavaRes)
        }
        val packagingDeps = listOf(mergeNativeLibs, mergeJavaRes)

        // Core-library desugaring: the runtime the app declares in `coreLibraryDesugaring` (AGP's configuration),
        // its config extracted. The R8 (minify) path emits L8 keep rules; the D8 (debug) path keeps the whole
        // runtime. Switched on with nothing to desugar against is an error, not a quiet no-op: the APK would build
        // and then crash on any device below the APIs' level with a NoClassDefFoundError.
        val desugaring = if (!facet.coreLibraryDesugaringEnabled) null else {
            val declared = AndroidLibraries.desugarJars(app, variant.configurations)
            dev.ide.android.support.tools.DesugarLib.fromJars(declared)
                ?: desugarLib.takeIf { declared.isEmpty() }
                ?: throw IllegalStateException(
                    if (declared.isEmpty()) {
                        "core library desugaring is on for '${app.name}', but it has no desugaring runtime. Add " +
                            "${AndroidFeatureDependencies.DESUGAR_JDK_LIBS} to its dependencies with the " +
                            "coreLibraryDesugaring configuration (Dependencies screen), or turn desugaring off in " +
                            "Module Settings."
                    } else {
                        "'${app.name}' must declare exactly one desugaring runtime in coreLibraryDesugaring, with its " +
                            "configuration; it has ${declared.joinToString { it.fileName.toString() }}. Keep one " +
                            "(desugar_jdk_libs, or a flavour such as desugar_jdk_libs_nio) in the Dependencies screen."
                    },
                )
        }
        val desugarJson = desugaring?.extractConfigJson(layout.desugarConfigJson)

        // Fast external-library dexing: when desugaring applies (the per-lib archive cache is already whole-set
        // keyed, so per-lib buckets buy no incrementality — see DexExternalLibsTask), dex the whole external
        // classpath to indexed dex in ONE forked big-heap pass instead of per-lib archive + merge (~2.6x faster
        // fresh on a high-RAM device; self-falls-back to in-process). minSdk >= 26 (no desugaring) keeps per-lib
        // buckets for cross-project per-library reuse. Native multidex only (mono-dex merges everything as one).
        //
        // EXCEPT the `prepareDex` (BuildGoal.DEX) goal: it exists only to seed the layout preview's per-library dex
        // buckets (`SharedLibraryDexer`), which the readiness gate + real-view render read. The one-pass path writes
        // an `ext-indexed` MERGED dex instead of those buckets, so with it the gate never flips — a minSdk 21-25
        // project would show "prepare libraries" forever even after a successful prepare. Force the per-lib archive
        // path for DEX so prepare seeds exactly what the preview consumes; the APK build keeps the faster one-pass.
        //
        // AND only when the merge dexer runs OFF the app heap ([Dexer.runsOffHeap]): the one-pass is a single
        // monolithic D8 program over the whole classpath — a big win in a forked/subprocess VM's large heap, but
        // pathological in-process on a low-memory device (GC-bound, hundreds of seconds, killable before it
        // caches). When the on-device forked dexer has fallen back to in-process, drop to bounded per-library
        // archiving (the !dexExtOnePass branch): each library dexes with a capped working set and banks to the
        // shared cache as it completes, so progress survives a low-memory-killer stop.
        // Keyed on the REAL external libraries (libs.dexJars), not the log-bridge runtime we may have appended:
        // a dep-less app shouldn't flip to the forked one-pass just because instrumentation added one tiny jar.
        val dexExtOnePass =
            dexApi in 21..25 && libs.dexJars.isNotEmpty() && !minify && goal != BuildGoal.DEX && mergeDexer.runsOffHeap()

        // The merged dex layers the packager assembles (renumbered into one classes*.dex set) + packageApk's deps.
        var dexDirs: List<Path>
        var pkgDeps: List<TaskName>

        if (minify) {
            // Release: R8 shrinks + optimizes + obfuscates + dexes app classes + every library jar in one pass.
            // Keep-rule sources, in AGP order: aapt2's manifest/layout rules, then the build type's
            // proguardFiles (bundled defaults + module files), then dependency-lib + AAR consumer rules.
            val appProguard = resolveProguardFiles(bt.proguardFiles, layout.moduleDir, layout.proguardDefaults)
            val depConsumer = depAndroidLibs.flatMap { lib ->
                val libDir = moduleDir(lib)
                val libBt = lib.facets.get(AndroidFacet.KEY)?.buildType?.invoke(variant.buildTypeName)
                resolveProguardFiles(libBt?.consumerProguardFiles ?: emptyList(), libDir, layout.proguardDefaults)
            }
            val keepRuleFiles = listOf(layout.aaptProguardRules) + appProguard + depConsumer + libs.consumerProguardFiles
            val inlineRules = bt.proguardRules
            val resourceShrink = if (shrinkResources) ResourceShrink(layout.protoAp, layout.shrunkProtoAp) else null

            val minifyTask = TaskName(":${app.name}:minify${v}WithR8")
            // If R8 runs out of memory over the whole program, it shrinks the project's own code alone and the
            // libraries are dexed as a debug build dexes them: per-library archives from the shared cache, then
            // the bounded merges (see [R8MinifyTask]). Native multidex only, since the result is several dex layers.
            val libraryFallback = if (dexApi >= 21) {
                val mergeBatch = mergeChunk()
                val steps = listOf(
                    DexArchiveBuilderTask(minifyTask, emptyList(), emptyList(), externalJars, sdk.androidJar,
                        dexApi, release, layout.dexArchives.resolve("project.jar"),
                        layout.projectArchives, layout.subArchives, layout.extArchives, dexer, dexCacheRoot,
                        desugaredLibConfig = desugarJson, rJars = rJars, rDexRoot = layout.rArchives,
                        dexPack = dexPack, archiveProjectScope = false),
                    DexMergeTask(minifyTask, listOf(layout.rArchives), sdk.androidJar, dexApi, release, layout.rDex, mergeDexer, mergeChunk = mergeBatch),
                    DexMergeTask(minifyTask, listOf(layout.extArchives), sdk.androidJar, dexApi, release, layout.extDex, mergeDexer,
                        groupPerBucket = externalJars.size <= extMergeThreshold(dexApi), mergeChunk = mergeBatch,
                        mergeCacheRoot = dexCacheRoot?.resolve("merged-ext")),
                )
                R8LibraryFallback(
                    libraryPrograms = (externalJars + listOf(layout.rJar)).toSet(), // listOf: a Path is itself an Iterable<Path>
                    dexLibraries = { ctx ->
                        var result: dev.ide.build.TaskResult = dev.ide.build.TaskResult.Success
                        for (step in steps) {
                            result = step.execute(ctx)
                            if (result is dev.ide.build.TaskResult.Failed) break
                        }
                        result
                    },
                    dexDirs = listOf(layout.rDex, layout.extDex),
                )
            } else null
            tasks.task(minifyTask, listOf(aapt2Link, generateRFile, compile) + listOfNotNull(transformHilt, instrument) + moduleJarProducers) {
                R8MinifyTask(
                    minifyTask, dexProjectClasses + subProjectJars + externalJars + listOf(layout.rJar), androidJar, facet.minSdk,
                    keepRuleFiles, inlineRules, facet.r8FullMode,
                    layout.dexArchives.resolve("r8-staging"), layout.dex, shrinker,
                    mappingOutput = layout.mappingTxt,
                    resources = resourceShrink,
                    desugaredLibrary = desugarJson?.let { DesugaredLibrary(it, layout.desugarKeepRules) },
                    libraryFallback = libraryFallback,
                )
            }
            dexDirs = listOf(layout.dex)
            if (shrinkResources && !bundle) {
                // R8 emitted shrunk PROTO resources; convert them back to binary for APK packaging. A bundle
                // keeps the proto form (it consumes shrunkProtoAp directly), so skip the conversion there.
                val shrinkRes = TaskName(":${app.name}:shrinkResources$v")
                tasks.task(shrinkRes, listOf(minifyTask)) {
                    ConvertResourcesTask(shrinkRes, layout.shrunkProtoAp, layout.protoAp, layout.resourcesAp, aapt2)
                }
                pkgDeps = listOf(shrinkRes, minifyTask)
            } else {
                pkgDeps = listOf(aapt2Link, minifyTask)
            }
        } else {
            // Debug: ONE dexBuilder archives each scope (per-class, content-addressed, internally incremental);
            // the scope merges combine the archives into indexed dex. AGP names: dexBuilder → mergeProjectDex /
            // mergeLibDex / mergeExtDex (native multidex), or → mergeDex (MERGE_ALL) for mono/legacy multidex.
            // When forking the external classpath, R.jar is ALSO routed through a forked one-pass ([dexRDex],
            // its own dex layer) rather than archived in dexBuilder + merged into the project layer: R is ~50
            // dependency-package classes that dex GC-bound + single-threaded in-process (~5s), so the big-heap
            // fork helps it too. Otherwise R stays in dexBuilder + the project merge (AGP's scope for R).
            val forkedR = dexExtOnePass
            val dexBuilder = step("dexBuilder")
            tasks.task(dexBuilder, listOf(compile, generateRFile) + listOfNotNull(transformHilt, instrument) + moduleJarProducers) {
                DexArchiveBuilderTask(dexBuilder, dexProjectClasses, subProjectJars, externalJars, sdk.androidJar,
                    dexApi, release, layout.dexArchives.resolve("project.jar"),
                    layout.projectArchives, layout.subArchives, layout.extArchives, dexer, dexCacheRoot,
                    desugaredLibConfig = desugarJson,
                    rJars = if (forkedR) emptyList() else rJars, rDexRoot = if (forkedR) null else layout.rArchives,
                    // When one-passing the external classpath, keep ext libs on the desugaring classpath here but
                    // don't archive them — DexExternalLibsTask dexes them to indexed dex directly.
                    archiveExternalScope = !dexExtOnePass,
                    dexPack = dexPack)
            }
            // The "Dex merge batch size" setting, read once for this build (chunks a very large scope merge).
            val mergeBatch = mergeChunk()
            if (dexApi >= 21) {
                // Native multidex: ART loads many dex, so keep the scopes split for the best incrementality.
                val mergeProjectDex = step("mergeProjectDex")
                // R.jar merges into the PROJECT layer (AGP's scope for R) unless it's forked into its own layer.
                val projectMergeInputs = if (forkedR) listOf(layout.projectArchives) else listOf(layout.projectArchives, layout.rArchives)
                tasks.task(mergeProjectDex, listOf(dexBuilder)) {
                    DexMergeTask(mergeProjectDex, projectMergeInputs, sdk.androidJar, dexApi, release, layout.projectDex, mergeDexer, mergeChunk = mergeBatch)
                }
                val dirs = arrayListOf(layout.projectDex)
                val deps = arrayListOf(aapt2Link, mergeProjectDex)
                if (subProjectJars.isNotEmpty()) {
                    val mergeLibDex = step("mergeLibDex")
                    tasks.task(mergeLibDex, listOf(dexBuilder)) {
                        DexMergeTask(mergeLibDex, listOf(layout.subArchives), sdk.androidJar, dexApi, release, layout.libDex, mergeDexer, mergeChunk = mergeBatch)
                    }
                    dirs.add(layout.libDex); deps.add(mergeLibDex)
                }
                if (externalJars.isNotEmpty() && dexExtOnePass) {
                    // One forked big-heap pass: whole external classpath → indexed dex, content-addressed by the
                    // library set. Sequenced AFTER the in-process dex tasks (dexBuilder + the project/lib merges;
                    // not a data dep — it reads the library jars): the forked VM and the in-process dexers both
                    // want all cores + heap, so overlapping them makes BOTH slower. Run alone, it gets the full
                    // machine (~6s vs ~15s contended).
                    val dexExtLibs = step("dexExtLibs")
                    tasks.task(dexExtLibs, deps.toList()) {
                        DexExternalLibsTask(dexExtLibs, externalJars, sdk.androidJar, dexApi, release, layout.extDex, mergeDexer, desugarJson, dexCacheRoot?.resolve("ext-indexed"))
                    }
                    dirs.add(layout.extDex); deps.add(dexExtLibs)
                }
                if (forkedR) {
                    // R.jar → its own indexed dex layer + cache namespace via the forked big-heap one-pass (so a
                    // resource edit re-dexes only R, never the 61 libs). Sequenced after the other dex tasks (incl.
                    // dexExtLibs) so the forked VMs don't overlap and contend. The fork wins even for R's classes:
                    // D8 in-process is GC-bound on ART's ~576MB app heap (measured 5.9s in-process vs 3.1s forked),
                    // and that holds whether or not android.jar is loaded — it's D8's own working set, not the
                    // library. R is the app's FINAL R for every lib package (--extra-packages), so it is not tiny.
                    val dexRDex = step("dexRDex")
                    tasks.task(dexRDex, listOf(generateRFile) + deps.toList()) {
                        DexExternalLibsTask(dexRDex, rJars, sdk.androidJar, dexApi, release, layout.rDex, mergeDexer, desugarJson, dexCacheRoot?.resolve("r-indexed"))
                    }
                    dirs.add(layout.rDex); deps.add(dexRDex)
                }
                if (externalJars.isNotEmpty() && !dexExtOnePass) {
                    val mergeExtDex = step("mergeExtDex")
                    // Below AGP's LIBRARIES_MERGING_THRESHOLD: merge per-library (more dex files, finer isolation).
                    val perLib = externalJars.size <= extMergeThreshold(dexApi)
                    tasks.task(mergeExtDex, listOf(dexBuilder)) {
                        // External libs are immutable + pinned, so their MERGED dex is content-addressable and
                        // reused across builds/cleans/projects (mergeCacheRoot) — not just the per-lib archives.
                        DexMergeTask(mergeExtDex, listOf(layout.extArchives), sdk.androidJar, dexApi, release, layout.extDex, mergeDexer, groupPerBucket = perLib, mergeChunk = mergeBatch, mergeCacheRoot = dexCacheRoot?.resolve("merged-ext"))
                    }
                    dirs.add(layout.extDex); deps.add(mergeExtDex)
                }
                dexDirs = dirs; pkgDeps = deps
            } else {
                // Mono-/legacy-multidex (minSdk < 21): merge every scope into a single classes.dex set.
                val mergeDex = step("mergeDex")
                tasks.task(mergeDex, listOf(dexBuilder)) {
                    DexMergeTask(mergeDex, listOf(layout.projectArchives, layout.subArchives, layout.extArchives, layout.rArchives),
                        sdk.androidJar, dexApi, release, layout.dex, mergeDexer, mergeChunk = mergeBatch)
                }
                dexDirs = listOf(layout.dex); pkgDeps = listOf(aapt2Link, mergeDex)
            }
        }

        // Dex-only goal (prepare the layout preview): the `dexBuilder`/scope-merge tasks above have populated the
        // shared library-dex cache — stop here, before L8 / packaging / signing. This is what the preview's
        // "prepare libraries" action runs so the (one-time, expensive) library dexing happens as an explicit
        // build, not silently inside a preview render.
        if (goal == BuildGoal.DEX) return

        // Core-library desugaring runtime (L8): dex `desugar_jdk_libs` into its own layer, packaged alongside
        // the app dex. We keep the WHOLE runtime (L8 keep-all) rather than shrinking it to the app's used APIs:
        // L8 release-shrinking against R8's emitted keep rules drops internal `j$.util.*Conversions` helpers
        // that surviving classes still reference ("Missing class"). Keeping all is correct and only slightly
        // larger. It needs only the (config-time) desugar config + runtime jar, so it has no task dependency.
        if (desugarJson != null && desugaring != null) {
            val l8 = step("l8DexDesugarLib")
            tasks.task(l8) {
                L8DexTask(
                    l8, desugaring.runtimeJar, desugarJson, layout.desugarKeepRules, sdk.androidJar,
                    facet.minSdk, release = false, layout.desugarLibDex, shrinker, desugaring.configJar,
                )
            }
            dexDirs = dexDirs + listOf(layout.desugarLibDex)
            pkgDeps = pkgDeps + listOf(l8)
        }

        // Baseline Profile (AGP's merge/compile<Variant>ArtProfile): release builds only, since ART does not
        // AOT-compile a debuggable app. The app's and its library modules' rules count as the project's own (a
        // rule that does not parse fails the build); an AAR's are the library's (skipped with a warning). It
        // compiles against the final dex, so it waits on everything that produces one.
        var artProfile: Pair<Path, Path>? = null
        if (release) {
            val rules = ArtProfiles.sourceRules(layout.moduleDir.resolve("src"), sourceSetNames(app, variant))
                .map { ArtProfiles.RulesFile(it, own = true) } +
                depAndroidLibs.flatMap { dep ->
                    ArtProfiles.sourceRules(
                        moduleDir(dep).resolve("src"),
                        sourceSetNames(dep, AndroidVariants.matchLibraryVariant(dep, variant, facet)),
                    ).map { ArtProfiles.RulesFile(it, own = true) }
                } +
                libs.artProfiles.map { ArtProfiles.RulesFile(it, own = false) }
            if (rules.isNotEmpty()) {
                val compileArtProfile = step("compileArtProfile")
                tasks.task(compileArtProfile, pkgDeps) {
                    CompileArtProfileTask(
                        compileArtProfile, rules, dexDirs, mapping = if (minify) layout.mappingTxt else null,
                        layout.mergedArtProfile, layout.binaryArtProfile, layout.binaryArtProfileMetadata,
                    )
                }
                artProfile = layout.binaryArtProfile to layout.binaryArtProfileMetadata
                pkgDeps = pkgDeps + listOf(compileArtProfile)
            }
        }

        // The packaging step also waits on the native-lib + Java-resource merges (common to both the APK and
        // bundle terminals, and to the minify + debug dex paths).
        pkgDeps = pkgDeps + packagingDeps

        // The keystore that signs this variant: the build type's assigned signing config (release keystore),
        // or the default debug keystore when unassigned / dangling. Resolved once for both APK and bundle.
        val variantSigning = signingFor(app, variant.buildTypeName)

        if (bundle) {
            // Bundle terminal (AGP's `bundle<Variant>`): build the base module zip from the PROTO resources +
            // dex + assets + jni, run bundletool, then JAR-sign the .aab. Reuses the same dex layers as the APK.
            val bundleResAp = if (shrinkResources) layout.shrunkProtoAp else layout.protoAp
            val packageBundle = step("packageBundle")
            tasks.task(packageBundle, pkgDeps) {
                BundleTask(packageBundle, bundleResAp, dexDirs, packagedAssets(), listOf(layout.mergedNativeLibs), layout.unsignedAab, layout.baseModuleZip, bundler, javaResJars = listOf(layout.mergedJavaRes), artProfile = artProfile, packaging = facet.packaging)
            }
            tasks.named(packageBundle).configure { assetProducers().forEach { dependsOn(it) } }
            val signBundle = step("signBundle")
            tasks.task(signBundle, listOf(packageBundle)) {
                SignBundleTask(signBundle, layout.unsignedAab, layout.signedAab, variantSigning, facet.minSdk, bundleSigner)
            }
            val bundleLifecycle = step("bundle")
            tasks.task(bundleLifecycle, listOf(signBundle)) { LifecycleTask(bundleLifecycle, trackedFiles = listOf(layout.signedAab)) }
            return
        }

        tasks.task(pkg, pkgDeps) { PackageApkTask(pkg, layout.resourcesAp, dexDirs, packagedAssets(), listOf(layout.mergedNativeLibs), layout.unsignedApk, javaResJars = listOf(layout.mergedJavaRes), artProfile = artProfile, packaging = facet.packaging, compressionLevel = if (release) java.util.zip.Deflater.BEST_COMPRESSION else java.util.zip.Deflater.BEST_SPEED) }
        tasks.named(pkg).configure { assetProducers().forEach { dependsOn(it) } }
        // `dexApi`: the minSdk, or this device's level for a Run, whose APK goes nowhere else (see dexApiFor).
        tasks.task(sign, listOf(pkg)) { SignApkTask(sign, layout.unsignedApk, layout.signedApk, variantSigning, signer, minSdk = dexApi) }
        // Top-level lifecycle aggregate (AGP's `assemble<Variant>`): fronts the signed APK.
        val assemble = step("assemble")
        tasks.task(assemble, listOf(sign)) { LifecycleTask(assemble, trackedFiles = listOf(layout.signedApk)) }

        if (androidTest == app.id) {
            val testRoot = layout.classes.parent.resolve("android-test")
            val testLibs = AndroidLibraries.resolveInstrumentation(app, layout.explodedAar, variant.configurations)
            val kotlinOut = testRoot.resolve("kotlin-classes")
            val javaOut = testRoot.resolve("classes")
            val testClasspath = (compileClasspath + appProjectClasses + testLibs.compileJars).distinct()
            val compileTestKotlin = step("compileAndroidTestKotlin")
            val compileTestJava = step("compileAndroidTestJava")
            val appCompiles = listOf(compile) + listOfNotNull(compileKotlin.takeIf { appHasKotlin })
            if (kotlin != null) tasks.task(compileTestKotlin, appCompiles) {
                TestKotlinCompileTask(
                    app, compileTestKotlin, bootClasspath, kotlin, plugins,
                    testClasspath = { testClasspath }, out = kotlinOut, friends = { listOf(layout.kotlinClasses) },
                    kotlinSources = { androidTestKotlinSourceFiles(app) }, javaSources = { androidTestJavaSourceFiles(app) },
                )
            }
            tasks.task(compileTestJava, appCompiles + listOfNotNull(compileTestKotlin.takeIf { kotlin != null })) {
                TestJavaCompileTask(
                    app, compileTestJava, bootClasspath,
                    testClasspath = { testClasspath.plusElement(kotlinOut) }, out = javaOut, sources = { androidTestJavaSourceFiles(app) },
                )
            }
            // Resources: the test libraries' own (androidx.test's activity themes), linked under the test package.
            val testPackage = testPackageOf(applicationId)
            val testNamespace = facet.namespace + ".test"
            val writeManifest = step("generateAndroidTestManifest")
            val generatedManifest = testRoot.resolve("generated/AndroidManifest.xml")
            val mergedTestManifest = testRoot.resolve("merged/AndroidManifest.xml")
            tasks.task(writeManifest) {
                InstrumentationManifestTask(
                    writeManifest, testPackage, applicationId, DEFAULT_TEST_RUNNER,
                    facet.minSdk, facet.targetSdk, generatedManifest,
                )
            }
            val processTestManifest = step("processAndroidTestManifest")
            tasks.task(processTestManifest, listOf(writeManifest)) {
                ManifestMergeTask(
                    processTestManifest, generatedManifest, testLibs.aarManifests, mapOf("applicationId" to testPackage),
                    facet.minSdk, facet.targetSdk, mergedTestManifest, testPackage,
                )
            }
            val mergeTestRes = step("mergeAndroidTestResources")
            tasks.task(mergeTestRes) { MergeResourcesTask(mergeTestRes, testLibs.resDirs, testRoot.resolve("merged-res")) }
            val compileTestRes = step("compileAndroidTestResources")
            tasks.task(compileTestRes, listOf(mergeTestRes)) {
                Aapt2CompileTask(compileTestRes, listOf(testRoot.resolve("merged-res")), testRoot.resolve("compiled-res"), aapt2, crunch = false)
            }
            val linkTest = step("linkAndroidTestResources")
            val testAp = testRoot.resolve("resources.ap_")
            tasks.task(linkTest, listOf(compileTestRes, processTestManifest)) {
                Aapt2LinkTask(
                    linkTest, testRoot.resolve("compiled-res"), mergedTestManifest, androidJar, testNamespace,
                    testLibs.aarPackages, facet.minSdk, facet.targetSdk, versionCode, versionName,
                    testRoot.resolve("gen"), testAp, aapt2, mergedRes = testRoot.resolve("merged-res"),
                )
            }
            val testRJar = testRoot.resolve("R.jar")
            val testR = step("generateAndroidTestRFile")
            tasks.task(testR, listOf(linkTest)) { GenerateRJarTask(testR, testRoot.resolve("gen"), testRJar) }
            // Code: the compiled tests in one jar, dexed with the libraries the app does not already carry.
            val testJar = testRoot.resolve("tests.jar")
            val jarTests = step("jarAndroidTestClasses")
            tasks.task(jarTests, listOf(compileTestJava)) { JarTask(jarTests, listOf(kotlinOut, javaOut), testJar) }
            val dexTests = step("dexAndroidTest")
            val testDex = testRoot.resolve("dex")
            tasks.task(dexTests, listOf(jarTests, testR)) {
                DexExternalLibsTask(dexTests, listOf(testJar, testRJar) + testLibs.dexJars, sdk.androidJar, facet.minSdk, false, testDex, mergeDexer)
            }
            val packageTest = step("packageAndroidTest")
            val unsignedTest = testRoot.resolve("unsigned-androidTest.apk")
            val signedTest = signedAndroidTestApkPath(app, variant.name)
            tasks.task(packageTest, listOf(dexTests, linkTest)) {
                PackageApkTask(packageTest, testAp, listOf(testDex), testLibs.assetsDirs, emptyList(), unsignedTest, packaging = facet.packaging)
            }
            // The same key as the app: Android only lets an instrumentation into an app signed like it.
            val signTest = step("signAndroidTest")
            tasks.task(signTest, listOf(packageTest)) { SignApkTask(signTest, unsignedTest, signedTest, variantSigning, signer) }
            val assembleTest = TaskName(":${app.name}:assemble${v}AndroidTest")
            tasks.task(assembleTest, listOf(signTest, assemble)) { LifecycleTask(assembleTest, trackedFiles = listOf(signedTest)) }
        }
    }

    /**
     * Register an `android-lib` dependency's tasks: an android compile against `android.jar` + its own
     * non-final R (decoupled, compile-only — `generateR → compileR`, kept OUT of the dexed output), plus the
     * shared `processResources`/`classes`/`jar` lifecycle from the Java plugin. A plain `java-lib` goes
     * straight through [JavaPlugin.registerModule]; this is the android variant of that.
     */
    private fun registerAndroidLibrary(tasks: TaskContainer, m: Module, byId: Map<ModuleId, Module>, withJar: Boolean, consumerVariant: AndroidVariant, consumerFacet: AndroidFacet, test: TestPlan? = null) {
        val classesOut = outputDir(m)
        val buildDir = classesOut.parent
        // Build this dependency lib in the variant matching the app being assembled (build-type + dimension-aware
        // flavor match); its variant-scoped source sets, resources, R and library deps are used, not all sets.
        val libVariant = AndroidVariants.matchLibraryVariant(m, consumerVariant, consumerFacet)
        val configs = libVariant?.configurations
        fun srcRoots(role: ContentRole): List<Path> = contentRoots(m, libVariant, role)
        val libs = AndroidLibraries.resolve(m, buildDir.resolve("intermediates").resolve("exploded-aar"), configs)
        val moduleOutputs = m.classpath(DependencyScope.IMPLEMENTATION, variant = configs).entries
            .filter { it.kind == ClasspathEntryKind.MODULE_OUTPUT }.map { Paths.get(it.root.path) }
        val level = levelOf(m.languageLevel)
        val facet = m.facets.get(AndroidFacet.KEY)!!
        // The module's compileSdk platform when one is installed, else the build's default android.jar, for
        // compiling, linking and shrinking. D8 keeps the default jar: it reads it only to desugar, and the shared
        // library-dex cache stays valid whichever platform a module compiles against.
        val androidJar = androidJarFor(facet)
        val compileBootclasspath = compileBootclasspathFor(androidJar)
        val bootClasspath = bootClasspathFor(androidJar)
        // Upstream modules' Kotlin output (sibling of their Java output) joins this lib's compile classpath.
        val upstreamKotlin = moduleOutputs.map { it.resolveSibling("kotlin-classes") }
        // Non-transitive R: a library's own `R` holds only its own resources, so reading a DEPENDENCY
        // library's resource means naming that module's package (`com.example.base.R.string.x`). Each
        // dependency lib's compile-only R.jar therefore joins this classpath — the artifact AGP puts on a
        // library's compile classpath for exactly this. Compile-only like the module's own R: never dexed
        // here, because the app regenerates every package's final R when it links (`--extra-packages`).
        val depAndroidLibs = moduleClosure(m, byId).filter { it.facets.get(AndroidFacet.KEY) != null }
        val depRJars = depAndroidLibs.map { rJarOf(it) }
        val depRTasks = depAndroidLibs.map { TaskName(":${it.name}:compileR") }
        val classpath = ArrayList(compileBootclasspath + libs.compileJars + moduleOutputs + upstreamKotlin + depRJars)
        val compileDeps = (directModuleDeps(m, byId).map { TaskName(":${it.name}:compileJava") } + depRTasks).toMutableList()
        val sourceRoots = collapseNestedRoots(srcRoots(ContentRole.SOURCE) + srcRoots(ContentRole.GENERATED), m.derivedOutputDirs())

        val rRoot = buildDir.resolve("intermediates").resolve("r")
        val generateR = TaskName(":${m.name}:generateR")
        val compileR = TaskName(":${m.name}:compileR")
        // The resources this library's own XML may reference: its dependency modules' and AARs', in the order
        // the app merges them. Linked once into a table `generateR` links against, and only relinked when they
        // change; no task when there are none.
        val depResDirs = depAndroidLibs.flatMap {
            contentRoots(it, AndroidVariants.matchLibraryVariant(it, consumerVariant, consumerFacet), ContentRole.ANDROID_RES)
        } + libs.resDirs
        val linkDepRes = TaskName(":${m.name}:linkDependencyResources")
        val depTable = rRoot.resolve("dependencies.ap_")
        if (depResDirs.isNotEmpty()) {
            tasks.task(linkDepRes) {
                LinkLibraryDependencyResourcesTask(
                    linkDepRes, depResDirs, androidJar, facet.namespace, facet.minSdk,
                    rRoot.resolve("dependency-res"), rRoot.resolve("dependency-link"), depTable, aapt2,
                )
            }
        }
        tasks.task(generateR, if (depResDirs.isNotEmpty()) listOf(linkDepRes) else emptyList()) {
            GenerateLibraryRTask(
                generateR,
                srcRoots(ContentRole.ANDROID_RES),
                buildDir.parent.resolve(facet.manifest),
                androidJar,
                facet.namespace,
                facet.minSdk,
                rRoot.resolve("res"),
                rRoot.resolve("gen"),
                rRoot.resolve("lib.ap_"),
                rRoot.resolve("AndroidManifest.xml"),
                aapt2,
                rTxt = rRoot.resolve("R.txt"),   // the symbol table an AAR ships (assembleAar reads it)
                dependencyTable = depTable.takeIf { depResDirs.isNotEmpty() },
            )
        }
        // The lib's own (non-final) R as R.jar bytecode — compile-only, kept OUT of the dexed output, so the
        // app's final R wins at runtime. Same R.jar artifact shape as the app, generated not compiled.
        val rJar = rRoot.resolve("R.jar")
        tasks.task(compileR, listOf(generateR)) { GenerateRJarTask(compileR, rRoot.resolve("gen"), rJar) }
        classpath.add(rJar); compileDeps.add(compileR)

        // The same problem one level out: an AAR ships no `R` either, so a library reading
        // `com.google.android.material.R.attr.x` needs one generated from that AAR's `R.txt`. An app gets these
        // free from its own link (`--extra-packages`); a library links only its own resources, so it doesn't.
        // Dormant when no dependency AAR declares resources — no task, no classpath entry.
        val aarSymbols = libs.aarSymbols.map { it.packageName to it.rTxt }
        val aarRJar = if (aarSymbols.isEmpty()) null else rRoot.resolve("aar-R.jar")
        if (aarRJar != null) {
            val generateAarR = TaskName(":${m.name}:generateAarR")
            tasks.task(generateAarR) { GenerateAarRJarTask(generateAarR, aarSymbols, aarRJar) }
            classpath.add(aarRJar); compileDeps.add(generateAarR)
        }

        // buildFeatures { viewBinding }: a lib generates bindings from its OWN layouts (against its own R) and,
        // unlike R, they are real code — compiled into the lib's output, so they dex into the AAR/jar.
        val vbDir = rRoot.resolve("gen-view-binding")
        val libViewBinding = if (facet.buildFeatures.viewBinding) TaskName(":${m.name}:generateViewBinding") else null
        if (libViewBinding != null) {
            tasks.task(libViewBinding) {
                GenerateViewBindingTask(libViewBinding, srcRoots(ContentRole.ANDROID_RES), facet.namespace, vbDir)
            }
            compileDeps.add(libViewBinding)
        }
        // buildFeatures { buildConfig } for a library: `<namespace>.BuildConfig` with `LIBRARY_PACKAGE_NAME`,
        // built for the variant the consumer selected. Real code, so it compiles into the library's output.
        val bcDir = rRoot.resolve("gen-build-config")
        val libBuildConfig = if (facet.buildFeatures.buildConfig && libVariant != null) TaskName(":${m.name}:generateBuildConfig") else null
        if (libBuildConfig != null) {
            val source = BuildConfigs.render(facet.namespace, BuildConfigs.fields(facet, libVariant!!, facet.versionCode, facet.versionName))
            tasks.task(libBuildConfig) { GenerateBuildConfigTask(libBuildConfig, facet.namespace, source, bcDir) }
            compileDeps.add(libBuildConfig)
        }
        val libVbGenDirs = listOfNotNull(libViewBinding).map { vbDir } + listOfNotNull(libBuildConfig).map { bcDir }

        // AIDL for a library: same generation as an app's, and the result is real code. It compiles into the
        // library's own output, so the stubs dex into the AAR/jar. The library's `aidl/` folder is ALSO
        // packaged into its AAR (see [appendAar]) so a consumer can import its declarations.
        val aidlSourceRoots = srcRoots(ContentRole.AIDL)
        val aidlGen = buildDir.resolve("intermediates").resolve("aidl")
        val libCompileAidl = if (hasAidlSources(aidlSourceRoots)) TaskName(":${m.name}:compileAidl") else null
        if (libCompileAidl != null) {
            val aidlImportRoots =
                directModuleDeps(m, byId).flatMap { contentRoots(it, null, ContentRole.AIDL) } + libs.aidlDirs
            val aidlClasspath = compileBootclasspath + libs.compileJars
            tasks.task(libCompileAidl) {
                CompileAidlTask(
                    libCompileAidl, aidlSourceRoots, aidlImportRoots, sdk.frameworkAidl, { aidlClasspath }, aidlGen,
                )
            }
            compileDeps.add(libCompileAidl)
        }
        val libAidlGenDirs = listOfNotNull(libCompileAidl).map { aidlGen }

        // generateSources (KSP etc.) for the lib: emit into its variant `generated/ksp` root ahead of compile;
        // that root joins the compile source roots so generated code compiles into the AAR/jar. KSP `libraries`
        // = the lib's base compile classpath (snapshot now; R/kotlin-classes are added later and aren't needed).
        // Dormant when no generator is contributed (`generators` empty ⇒ no task, source roots unchanged).
        val kspGen = buildDir.resolve("generated").resolve("ksp").resolve(libVariant?.name ?: "main")
        val libGenerateSources: TaskName? = if (generators.isNotEmpty()) {
            val gs = TaskName(":${m.name}:generateSources")
            val genClasspath = classpath.toList()
            val gsDeps = compileDeps.toList()
            tasks.task(gs, gsDeps) { GenerateSourcesTask(m, gs, generators, kspGen, { genClasspath }, acceptedGeneratorWarnings(m)) }
            compileDeps.add(gs)
            gs
        } else null
        val libGenSourceRoots = collapseNestedRoots(sourceRoots + listOfNotNull(libGenerateSources?.let { kspGen }), m.derivedOutputDirs())

        // compileKotlin (when the lib has `.kt`): runs against android.jar + the lib's own non-final R, ahead
        // of compileJava, which then sees its output. The Kotlin output IS dexed (it's the lib's code) — only
        // the R classes are kept out. Emits to the `kotlin-classes` sibling so dependers' classpaths find it.
        val libKotlin = classesOut.resolveSibling("kotlin-classes")
        val libHasKotlin = kotlin != null && containsKotlin(sourceRoots, m)
        if (libHasKotlin) {
            val compileKotlin = TaskName(":${m.name}:compileKotlin")
            val depKotlin = directModuleDeps(m, byId).filter { moduleHasKotlin(it) }.map { TaskName(":${it.name}:compileKotlin") }
            val kotlinCp = compileBootclasspath + libs.compileJars + moduleOutputs + upstreamKotlin +
                depRJars + listOfNotNull(aarRJar) + listOf(rJar)
            tasks.task(compileKotlin, listOf(compileR) + compileDeps.filter { it != compileR } + depKotlin) {
                AndroidKotlinCompileTask(m, compileKotlin, libGenSourceRoots, rRoot.resolve("gen"), kotlinCp, libKotlin, level, bootClasspath, kotlin, plugins, extraGenDirs = libVbGenDirs + libAidlGenDirs)
            }
            classpath.add(libKotlin); compileDeps.add(compileKotlin)
        }

        val compile = TaskName(":${m.name}:compileJava")
        tasks.task(compile, compileDeps) {
            AndroidCompileTask(
                compile,
                libGenSourceRoots,
                classesOut.resolveSibling("nogen"),
                classpath,
                classesOut,
                level,
                bootClasspath,
                extraGenDirs = libVbGenDirs + libAidlGenDirs,
                excludedDirs = m.derivedOutputDirs(),
            )
        }
        val procRes = TaskName(":${m.name}:processResources")
        tasks.task(procRes) { ProcessResourcesTask(procRes, srcRoots(ContentRole.RESOURCE), buildDir.resolve("resources")) }
        val classes = TaskName(":${m.name}:classes")
        val classDirs = listOf(classesOut) + if (libHasKotlin) listOf(libKotlin) else emptyList()
        tasks.task(classes, listOf(compile, procRes)) { LifecycleTask(classes, trackedDirs = classDirs + buildDir.resolve("resources")) }
        // A library's own `@AndroidEntryPoint` fragments/views need the same superclass rewrite as an app's,
        // and its `jar` is what the consuming app dexes (and what `assembleAar` packages), so the rewritten
        // copy is what gets jarred. The raw class dirs stay the compile classpath for dependent modules.
        val transformHilt = if (usesHilt(m)) TaskName(":${m.name}:transformHiltClasses") else null
        val hiltClasses = buildDir.resolve("intermediates").resolve("hilt-classes")
        if (transformHilt != null) {
            tasks.task(transformHilt, listOf(classes)) { TransformHiltClassesTask(transformHilt, classDirs, hiltClasses) }
        }
        if (withJar) {
            val jar = TaskName(":${m.name}:jar")
            tasks.task(jar, listOf(classes) + listOfNotNull(transformHilt)) {
                JarTask(jar, if (transformHilt != null) listOf(hiltClasses) else classDirs, jarPath(m))
            }
        }
        if (test != null && test.module == m.id) {
            registerTests(
                tasks, m, test, step = { TaskName(":${m.name}:$it") }, variantConfigs = configs,
                mainOutputs = classDirs + buildDir.resolve("resources"), kotlinMain = libKotlin,
                compileClasspath = classpath.toList().plusElement(classesOut), platform = compileBootclasspath, bootClasspath = bootClasspath,
                mainTasks = listOf(classes), testRoot = classesOut.parent, level = level,
            )
        }
    }

    /**
     * The test half of a [TestPlan] for [m]: `compileTestKotlin` and `compileTestJava` against the module's
     * output ([mainOutputs]), what it compiled against ([compileClasspath], the [platform] jar included), and its
     * test-scoped libraries, into dirs beside the module's own classes under [testRoot]; then `test`, which runs
     * them on the VM. On device `android.*` is the host's own framework, so the platform stays off the run's
     * classpath. A host without one (the desktop) interprets `android/` from the platform jar instead, whose stubs
     * read as defaults (`Build.VERSION.SDK_INT` is 0) and throw on a call, as a Gradle local unit test does.
     */
    private fun registerTests(
        tasks: TaskContainer,
        m: Module,
        test: TestPlan,
        step: (String) -> TaskName,
        variantConfigs: Set<String>?,
        mainOutputs: List<Path>,
        kotlinMain: Path,
        compileClasspath: List<Path>,
        platform: List<Path>,
        bootClasspath: List<Path>,
        mainTasks: List<TaskName>,
        testRoot: Path,
        level: String,
    ) {
        val kotlinOut = testRoot.resolve("test-kotlin-classes")
        val javaOut = testRoot.resolve("test-classes")
        // Test-scoped jars and module outputs (with their Kotlin siblings). An AAR in test scope is left out:
        // its classes would need exploding, and a local unit test's libraries are plain jars in practice.
        val testEntries = m.classpath(DependencyScope.TEST_IMPLEMENTATION, variant = variantConfigs).entries
        val testModules = testEntries.filter { it.kind == ClasspathEntryKind.MODULE_OUTPUT }.map { Paths.get(it.root.path) }
        val testLibs = testEntries.filter { it.kind == ClasspathEntryKind.LIBRARY }.map { Paths.get(it.root.path) }
            .filter { !it.toString().endsWith(".aar") }
        val testClasspath = (mainOutputs + compileClasspath + testModules + testModules.map { it.resolveSibling("kotlin-classes") } + testLibs).distinct()
        val compileKotlin = step("compileTestKotlin")
        val compileJava = step("compileTestJava")
        val run = step("test")
        if (kotlin != null) {
            tasks.task(compileKotlin, mainTasks) {
                TestKotlinCompileTask(
                    m, compileKotlin, bootClasspath, kotlin, plugins,
                    testClasspath = { testClasspath }, out = kotlinOut, friends = { listOf(kotlinMain) },
                )
            }
        }
        tasks.task(compileJava, mainTasks + listOfNotNull(compileKotlin.takeIf { kotlin != null })) {
            TestJavaCompileTask(m, compileJava, bootClasspath, testClasspath = { testClasspath.plusElement(kotlinOut) }, out = javaOut)
        }
        val platformSet = platform.map { it.toAbsolutePath().normalize() }.toSet()
        val hostHasAndroid = runCatching { Class.forName("android.os.Build") }.isSuccess
        tasks.task(run, listOf(compileJava)) {
            TestRunTask(
                run, m, test.selector, test.interpreter, test.io,
                testDirs = { listOf(kotlinOut, javaOut) },
                runtimeClasspath = {
                    // The test sets' Java resources are read where they lie, as a local unit test finds them
                    // on its classpath; nothing packages them, so there is no copy to stage.
                    (listOf(kotlinOut, javaOut) + testResourceRoots(m) + testClasspath.filter { it.toAbsolutePath().normalize() !in platformSet } +
                        if (hostHasAndroid) emptyList() else platform)
                        .filter { Files.isDirectory(it) || Files.isRegularFile(it) }
                },
                runnerDir = testRoot.resolve("test-runner"),
                interpretPrefixes = listOf("kotlin/test/") + if (hostHasAndroid) emptyList() else listOf("android/"),
            )
        }
    }

    /**
     * The `assembleAar` terminal for an android-lib TARGET: package the library's already-registered build
     * outputs (`:lib:jar` classes + `:lib:generateR` R.txt/res) plus its manifest, assets, jni, and consumer
     * proguard rules into a `.aar` under `build/outputs/aar/`. AGP's `bundle<Variant>Aar` → `assemble<Variant>`.
     */
    private fun appendAar(
        tasks: TaskContainer,
        lib: Module,
        variant: AndroidVariant,
        facet: AndroidFacet,
        config: BuildConfiguration,
    ) {
        val classesOut = outputDir(lib)
        val buildDir = classesOut.parent
        val moduleDir = buildDir.parent
        val libVariant = AndroidVariants.matchLibraryVariant(lib, variant, facet)
        fun srcRoots(role: ContentRole): List<Path> = contentRoots(lib, libVariant, role)
        val rRoot = buildDir.resolve("intermediates").resolve("r")

        // Consumer keep rules the AAR ships (applied by a consuming app's R8): the build type's
        // consumerProguardFiles (module-relative) + inline proguardRules.
        val buildType = facet.buildType(variant.buildTypeName)
        val consumerProguard = (buildType?.consumerProguardFiles ?: emptyList()).map { moduleDir.resolve(it) }
        val inlineProguard = buildType?.proguardRules ?: emptyList()

        val bundleAar = TaskName(":${lib.name}:bundleAar")
        val deps = listOf(TaskName(":${lib.name}:jar"), TaskName(":${lib.name}:generateR"), TaskName(":${lib.name}:classes"))
        tasks.named(bundleAar).configure {
            config.nativeLibraries(lib).forEach { dependsOn(it.producedBy) }
        }
        tasks.task(bundleAar, deps) {
            PackageAarTask(
                bundleAar,
                classesJar = jarPath(lib),
                manifest = moduleDir.resolve(facet.manifest),
                packageName = facet.namespace,
                resDirs = srcRoots(ContentRole.ANDROID_RES),
                rTxt = rRoot.resolve("R.txt"),
                assetsDirs = srcRoots(ContentRole.ASSETS),
                jniLibDirs = srcRoots(ContentRole.JNI_LIBS) + config.nativeLibraries(lib).map { it.dir },
                aidlDirs = srcRoots(ContentRole.AIDL),
                consumerProguardFiles = consumerProguard,
                inlineProguardRules = inlineProguard,
                compileSdk = facet.compileSdk,
                outAar = aarPath(lib, variant.name),
                // The library's Baseline Profile rules travel in the AAR, for the consuming app to compile.
                artProfileRules = ArtProfiles.sourceRules(moduleDir.resolve("src"), sourceSetNames(lib, libVariant)),
            )
        }
        val assembleAar = TaskName(":${lib.name}:assembleAar")
        tasks.task(assembleAar, listOf(bundleAar)) {
            LifecycleTask(assembleAar, trackedFiles = listOf(aarPath(lib, variant.name)))
        }
    }

    /** The module dependencies that must be built first. Test-only edges are not among them — see
     *  build-engine's `directModuleDeps`, whose rule this mirrors for the Android graph. */
    private fun directModuleDeps(m: Module, byId: Map<ModuleId, Module>): List<Module> =
        m.dependencies.filterIsInstance<ModuleDependency>()
            .filter { it.scope.onCompile || it.scope.onRuntime }
            .mapNotNull { byId[it.target] }

    /** Where [registerAndroidLibrary] writes an android-lib's compile-only `R.jar` (see its `rRoot`). */
    private fun rJarOf(m: Module): Path =
        buildDir(m).resolve("intermediates").resolve("r").resolve("R.jar")

    /**
     * Source-generator warnings [m] has accepted, for [dev.ide.build.SourceGenRequest.acceptedWarnings]: the
     * KSP processor ids whose bundled-vs-declared runtime mismatch the user chose to build through. Read here
     * rather than in the engine, since this is the layer that knows the Android facet.
     */
    private fun acceptedGeneratorWarnings(m: Module): Set<String> =
        m.facets.get(AndroidFacet.KEY)?.buildFeatures?.kspRuntimeMismatchAccepted ?: emptySet()

    /** The signing config for [module]'s [buildType] variant — the resolver's answer, else the default debug [signing]. */
    private fun signingFor(module: Module, buildType: String): SigningConfig =
        signingResolver?.invoke(module, buildType) ?: signing

    /** True if any of [roots] holds a `.kt` file (so a `compileKotlin` step is needed). */
    private fun containsKotlin(roots: List<Path>, module: Module): Boolean = module.derivedOutputDirs().let { excluded ->
        roots.any { root -> contentFilesUnder(root, excluded).any { it.toString().endsWith(".kt") } }
    }

    /** True if module [m] carries Kotlin sources (and Kotlin compilation is wired). */
    private fun moduleHasKotlin(m: Module): Boolean =
        kotlin != null && containsKotlin(contentRoots(m, null, ContentRole.SOURCE), m)

    /**
     * True when [m] **directly declares** the Hilt Android runtime, so its compiled classes need the
     * `@AndroidEntryPoint` superclass rewrite ([dev.ide.android.support.tools.HiltEntryPoints]).
     *
     * Gated on the declared coordinate rather than a classpath probe for two reasons: it is the same
     * explicit-opt-in rule that decides whether the bundled Hilt KSP processor runs at all (a module that only
     * reaches Hilt transitively generates no `Hilt_` classes, so there is nothing to rewrite), and it is model
     * data, available while the task graph is being built, where a probe would have to open every dependency
     * jar and would read an AAR that a first, clean build has not exploded yet.
     */
    private fun usesHilt(m: Module): Boolean = m.dependencies
        .filterIsInstance<LibraryDependency>()
        .any { it.library.name.split(':').take(2).joinToString(":") == HILT_ANDROID_COORDINATE }

    /** A module's content roots tagged with [role], across its non-test source sets. */
    /**
     * True when any of [roots] actually holds a `.aidl` file. AIDL generation is auto-detected rather than
     * flag-gated, so this is what decides whether the task exists at all. An empty (or absent) `aidl/`
     * folder must leave the graph exactly as it was.
     */
    private fun hasAidlSources(roots: List<Path>): Boolean =
        roots.any { AidlCompiler.aidlFilesUnder(it).isNotEmpty() }

    /** Every module transitively reached from [app] via module dependencies (excludes [app] itself). */
    private fun moduleClosure(app: Module, byId: Map<ModuleId, Module>): List<Module> {
        val out = LinkedHashMap<ModuleId, Module>()
        fun visit(m: Module) {
            for (d in directModuleDeps(m, byId)) if (out.put(d.id, d) == null) visit(d)
        }
        visit(app)
        return out.values.toList()
    }

    /**
     * Dex [app]'s external libraries into the shared cross-project dex cache WITHOUT running a build, so that a
     * later build (or layout-preview render) finds them already dexed instead of paying for them at the moment the
     * user asked for something. Cold library dexing dominates a first build, and it is the one part that depends on
     * nothing having been compiled first — which is what makes warming it ahead of time possible at all.
     *
     * Deliberately narrow. It runs the SAME [SharedLibraryDexer] over the SAME cache under the SAME key the build
     * uses, so whatever it banks a build reuses verbatim (and vice versa) — but it archives into [warmRoot], NOT
     * the build's own `extArchives`, so it can never leave a half-written bucket where a build would read one.
     * Publishing into the shared cache is already staged-and-renamed with first-writer-wins, so a build dexing the
     * same library at the same time is safe.
     *
     * Cancellation is the caller's: [checkCanceled] is consulted between libraries, and whatever completed before
     * that point stays in the cache (each library is banked as it finishes), so a warm that is interrupted still
     * leaves the next build less to do.
     *
     * It runs ONLY where a hit is guaranteed ([SharedLibraryDexer.cacheKeyIsOwnContentOnly]). At minSdk 26+ with no
     * core-library desugaring, a library's cache key is its own content alone and these buckets are reused by any
     * build of any project. Below that the key folds in a digest of the whole library set, and the warm cannot know
     * the set the next build will resolve — an instrumented debug build, the default Run flow, appends the app-log
     * bridge runtime — so it would dex every library into buckets that build then ignores and dexes again. That is
     * not a smaller win, it is double the work plus contention for the cores, heap and [InProcessDexGate] credits
     * the build needs, which is how it doubled build times on such a project.
     *
     * Where it does run it takes a ONE-worker budget rather than planning against the whole device. Warming has no
     * deadline and a build does, so background work must not be able to take the dex gate out from under one.
     *
     * Returns how many libraries it had to dex (0 when the cache was already warm for this library set), or -1 when
     * there is nothing to warm: not an Android module, no shared cache configured, no external libraries, or a
     * desugaring cache key the next build would miss.
     */
    /**
     * The external library jars a debug/release build of [app]'s [variantName] dexes (AAR `classes.jar`s
     * included), exploding AARs into the build's own explosion root so a later build reuses them.
     */
    fun libraryDexJars(app: Module, variantName: String): List<Path> {
        val variant = AndroidVariants.select(app, variantName)
        return AndroidLibraries.resolve(app, Layout(app, variantName).explodedAar, variant?.configurations).dexJars
    }

    /**
     * Download [app]'s prebuilt library dex for [variantName] into the shared cache ahead of a build, dexing
     * nothing ([SharedLibraryDexer.prefetch]). A no-op without a [dexPack], without a shared cache, or where the
     * dex is made for an API below 26 (whose cache key covers the whole library set). Returns how many it installed.
     */
    fun prefetchLibraryDex(app: Module, variantName: String, log: (String) -> Unit = {}, checkCanceled: () -> Unit = {}): Int {
        val facet = app.facets.get(AndroidFacet.KEY) ?: return 0
        val cache = dexCacheRoot ?: return 0
        // A Run on this device dexes for it (dexApiFor), so that is the level worth fetching for.
        val dexApi = dexApiFor(facet, AndroidVariants.select(app, variantName)?.buildTypeName ?: "debug", localDeviceApi)
        if (dexPack == null || !SharedLibraryDexer.cacheKeyIsOwnContentOnly(dexApi, null) || facet.coreLibraryDesugaringEnabled) return 0
        val jars = libraryDexJars(app, variantName)
        if (jars.isEmpty()) return 0
        // The build's own hash cache, so the build finds these jars already hashed.
        val universe = SharedLibraryDexer.computeUniverse(jars, cache.resolve(SharedLibraryDexer.SHARED_HASHES), dexApi, null)
        return SharedLibraryDexer(dexer, sdk.androidJar, dexApi, false, cache, null, log = log, checkCanceled = checkCanceled, dexPack = dexPack)
            .prefetch(jars, universe)
    }

    suspend fun warmLibraryDexCache(
        app: Module,
        variantName: String,
        warmRoot: Path,
        log: (String) -> Unit = {},
        checkCanceled: () -> Unit = {},
    ): Int {
        val facet = app.facets.get(AndroidFacet.KEY) ?: return -1
        val cache = dexCacheRoot ?: return -1
        // Checked from the facet, before anything is resolved or hashed: on a desugaring module this is also the
        // path that would re-read every library's zip directory on every armed warm, since computeUniverse builds
        // its class-name map whenever desugaring is needed.
        if (facet.minSdk < SharedLibraryDexer.DESUGAR_FREE_MIN_API || facet.coreLibraryDesugaringEnabled) {
            log("dex cache warm: skipped — minSdk ${facet.minSdk} keys the cache on the whole library set, so a build would miss these buckets")
            return -1
        }
        val dexJars = libraryDexJars(app, variantName)
        if (dexJars.isEmpty()) return -1
        Files.createDirectories(warmRoot)
        // Debug: the variant a first build and the layout preview both consume. A release build minifies through
        // R8 instead and shares none of these buckets, so warming it would be wasted work.
        val release = false
        val desugarJson = (if (facet.coreLibraryDesugaringEnabled) desugarLib else null)
            ?.extractConfigJson(warmRoot.resolve("desugar.json"))
        val universe = SharedLibraryDexer.computeUniverse(dexJars, warmRoot, facet.minSdk, desugarJson)
        val missing = SharedLibraryDexer.undexedLibraries(dexJars, universe, cache, facet.minSdk, release)
        if (missing.isEmpty()) return 0
        log("dex cache warm: ${missing.size} of ${dexJars.size} library(ies) not dexed yet")
        val libDexer = SharedLibraryDexer(
            dexer, sdk.androidJar, facet.minSdk, release, cache, desugarJson,
            log = log, checkCanceled = checkCanceled, dexPack = dexPack,
        )
        // One worker, one thread: a warm has no deadline and a build does, so this must never hold the fan-out a
        // build would otherwise get. It also bounds how long cancellation takes — checkCanceled lands between
        // libraries, so a wider budget leaves that many D8 calls still running after a build has started.
        libDexer.dexScope(dexJars, warmRoot.resolve("ext"), universe, SharedLibraryDexer.ScopeBudget(1, 1))
        return missing.size
    }

    private fun roots(variant: AndroidVariant, role: ContentRole): List<Path> =
        variant.activeSourceSets.flatMap { it.contentRoots }
            .filter { role in it.roles }
            .map { Paths.get(it.dir.path) }

    /**
     * The `src/<set>/…` folder names AGP derives for [role] from a source set's NAME alone. Empty for a role
     * with no such convention: `GENERATED` is build output rather than a source-set folder, and a plugin's
     * own role has no layout AGP would agree with.
     */
    private fun conventionFolders(role: ContentRole): List<String> = when (role) {
        ContentRole.SOURCE -> listOf("java", "kotlin")
        ContentRole.ANDROID_RES -> listOf("res")
        ContentRole.ASSETS -> listOf("assets")
        ContentRole.RESOURCE -> listOf("resources")
        ContentRole.AIDL -> listOf("aidl")
        ContentRole.JNI_LIBS -> listOf("jniLibs")
        else -> emptyList()
    }

    /**
     * Every root of [module] carrying [role] for [variant]: the content roots the model declares, plus the
     * conventional `src/<set>/<folder>` of each source set the variant selects, where that folder exists on
     * disk. A null [variant] means "no matching Android variant", and falls back to the module's own non-test
     * source sets.
     *
     * The convention half is not belt-and-braces, and two different projects need it.
     *
     * A root only ever reaches the model from the Android module template, and nothing re-applies a template
     * to a module that already exists. A model written before the template declared that folder, or written
     * by anything other than this IDE, has no such root and no way to gain one. The build then has no input
     * at all: `src/main/jniLibs/arm64-v8a/libfoo.so` was dropped without a word and the app died on its
     * first `System.loadLibrary`; `src/main/assets/config.json` was dropped the same way, the APK carried no
     * `assets/` entry at all, and the app died on its first `AssetManager.open`.
     *
     * The second project is every project. A source set is only ever DECLARED for `main` and the two default
     * build types, so a product flavor's `src/demo/assets` (or its `res`, `aidl`, `java`) could not be seen
     * even in a model this IDE had just written, and a custom build type fared no better. AGP derives
     * `srcDirs` from the source-set name rather than from a declaration, so reading the convention here is
     * what makes the two agree; where the root is declared as well, the paths collapse and nothing changes.
     *
     * Ordering is ascending priority, by source set, exactly as [roots] already produced it: `mergeResources`
     * lets the later source win, and that is how a flavor's drawable comes to override `main`'s.
     */
    private fun contentRoots(module: Module, variant: AndroidVariant?, role: ContentRole): List<Path> {
        val sets = variant?.activeSourceSets
            ?: module.sourceSets.filter { it.scope != DependencyScope.TEST_IMPLEMENTATION }
        val declared = sets.associate { set ->
            set.name to set.contentRoots.filter { role in it.roles }.map { Paths.get(it.dir.path) }
        }
        val folders = conventionFolders(role)
        val src = moduleDir(module).resolve("src")
        val out = ArrayList<Path>()
        val seen = HashSet<Path>()
        // The declared path is added first and the conventional one is then a duplicate of it, so a module
        // with everything declared produces exactly the list it produced before. Deduplication keys on the
        // normalized path but keeps the original, so task inputs stay byte-identical for those modules too.
        fun add(dir: Path) { if (seen.add(dir.toAbsolutePath().normalize())) out.add(dir) }
        // Every name in `declared` is one of these: both come from the variant's source sets, or from the
        // module's own when there is no variant.
        for (name in sourceSetNames(module, variant)) {
            declared[name]?.forEach(::add)
            folders.forEach { folder ->
                val dir = src.resolve(name).resolve(folder)
                if (Files.isDirectory(dir)) add(dir)
            }
        }
        return composeResourcesAsAssets(module, role, out)
    }

    /**
     * A module's staged Compose resources ship as ASSETS on Android, as the Compose plugin packages them, rather
     * than as the Java resources the model declares them as (which is right on the JVM). Strings and drawables
     * would still load from the APK root through the class loader, but `Font(resource)` reads only through the
     * `AssetManager`, so a font left there fails at runtime. Done here, not in the importer, so a project imported
     * before this rule builds correctly without a re-import.
     */
    private fun composeResourcesAsAssets(module: Module, role: ContentRole, roots: List<Path>): List<Path> {
        if (role != ContentRole.RESOURCE && role != ContentRole.ASSETS) return roots
        if (module.facets.get(ComposeResourcesFacet.KEY) == null) return roots
        val staged = moduleDir(module).resolve(ComposeResourcesFacet.GENERATED_RESOURCES_ROOT).toAbsolutePath().normalize()
        val without = roots.filter { it.toAbsolutePath().normalize() != staged }
        // `listOf`: a Path is an Iterable<Path>, so `without + staged` would add each of its name segments.
        return if (role == ContentRole.RESOURCE) without else without + listOf(staged)
    }

    /**
     * The source-set names a variant draws from, for resolving a CONVENTIONAL folder under `src/`. Takes the
     * variant's `configurations` (the unfiltered candidate names) rather than its `activeSourceSets`, so a
     * folder is still found for a source set the model never declared at all (`src/debug/jniLibs` in a module
     * whose only declared set is `main`). `main` is always a candidate, followed by the variant's shared sets
     * (see [AndroidVariants.sharedSourceSets]), which are active in every variant but no variant's configuration.
     */
    private fun sourceSetNames(module: Module, variant: AndroidVariant?): Set<String> =
        LinkedHashSet<String>().apply {
            add("main")
            if (variant != null) addAll(variant.activeSourceSets.map { it.name }.filter { it !in variant.configurations })
            addAll(
                variant?.configurations
                    ?: module.sourceSets.filter { it.scope != DependencyScope.TEST_IMPLEMENTATION }.map { it.name },
            )
        }

    /**
     * An advisory for a prebuilt `.so` sitting in `src/<set>/jni`, which packages nothing: that folder is
     * where AGP expects C/C++ SOURCES, and on-device there is no NDK to build them with anyway. The mistake
     * is a natural one for someone who built the library out of tree (the sources live in `jni/`, so the
     * output goes beside them), and nothing about it fails the build. The only symptom is an
     * `UnsatisfiedLinkError` on the device, with an APK whose `lib/` is empty.
     *
     * Deliberately narrow: it looks in that one folder per source set, never across the module.
     */
    private fun misplacedNativeWarnings(module: Module, variant: AndroidVariant?): List<String> {
        val src = moduleDir(module).resolve("src")
        return sourceSetNames(module, variant).mapNotNull { set ->
            val jni = src.resolve(set).resolve("jni")
            if (!Files.isDirectory(jni)) return@mapNotNull null
            val found = runCatching {
                Files.walk(jni).use { s ->
                    s.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".so", ignoreCase = true) }
                        .findFirst().orElse(null)
                }
            }.getOrNull() ?: return@mapNotNull null
            "'${jni.relativize(found)}' is under '${module.name}/src/$set/jni', which holds C/C++ sources and " +
                "packages nothing. Move prebuilt libraries to 'src/$set/jniLibs/<abi>/' " +
                "(e.g. src/$set/jniLibs/arm64-v8a/) so they reach the APK's lib/."
        }
    }

    /** Per-(module, variant) build paths under `<module>/build/`. */
    private inner class Layout(module: Module, variantName: String, dexFlavor: String = "") {
        private val classesOut: Path = outputDir(module)   // <module>/build/classes
        private val buildDir: Path = classesOut.parent                  // <module>/build
        private val moduleDirField: Path = buildDir.parent              // <module>
        private val inter: Path = buildDir.resolve("intermediates").resolve("android").resolve(variantName)

        val mergedRes: Path = inter.resolve("merged-res")
        val compiledRes: Path = inter.resolve("res")
        // The tiers below the project's own, when its resources are compiled apart from the libraries'.
        val mergedModuleRes: Path = inter.resolve("merged-res-modules")
        val compiledModuleRes: Path = inter.resolve(COMPILED_MODULE_RES)
        val mergedLibRes: Path = inter.resolve("merged-res-libs")
        val compiledLibRes: Path = inter.resolve(COMPILED_LIB_RES)
        val explodedAar: Path = inter.resolve("exploded-aar")
        val aarMetadataCheck: Path = inter.resolve("aar-metadata-check").resolve("check.stamp") // checkAarMetadata marker
        val mergedManifest: Path = inter.resolve("merged-manifest").resolve("AndroidManifest.xml")
        // The merged manifest + the debug-only log-bridge <provider> — what aapt2 links on an instrumented build.
        val instrumentedManifest: Path = inter.resolve("instrumented-manifest").resolve("AndroidManifest.xml")
        val generatedGmsRes: Path = buildDir.resolve("generated").resolve("res").resolve("google-services").resolve(variantName)
        // The Crashlytics build-id resource (AGP: build/generated/res/crashlytics/<variant>).
        val generatedCrashlyticsRes: Path = buildDir.resolve("generated").resolve("res").resolve("crashlytics").resolve(variantName)
        val genJava: Path = inter.resolve("gen")
        // AGP's compile_and_runtime_not_namespaced_r_class_jar: the R classes as bytecode, not compiled R.java.
        val rJar: Path = inter.resolve("compile_and_runtime_not_namespaced_r_class_jar").resolve("R.jar")
        val appRJar: Path = rJar.resolveSibling("R-app.jar")           // the app's R alone, for dexing
        val libraryRJar: Path = rJar.resolveSibling("R-libraries.jar") // every library's R, for dexing
        val resIds: Path = inter.resolve("resource-ids.txt")           // aapt2 ids, kept from one link to the next
        val frameworkRes: Path = buildDir.resolve("intermediates").resolve("framework-res") // see FrameworkTable
        val viewBindingGen: Path = inter.resolve("gen-view-binding")  // ViewBinding <Layout>Binding.java
        val buildConfigGen: Path = inter.resolve("gen-build-config")  // <namespace>.BuildConfig
        val aidlGen: Path = inter.resolve("gen-aidl")  // compileAidl output: the Binder interface/Stub/Proxy .java
        // KSP source-generation output root (AGP's build/generated/ksp/<variant>); KSP emits kotlin/ + java/
        // under it, added to the compile source roots so both are compiled + indexed like hand-written code.
        val kspGen: Path = moduleDirField.resolve("build").resolve("generated").resolve("ksp").resolve(variantName)
        val classes: Path = inter.resolve("classes")
        val kotlinClasses: Path = inter.resolve("kotlin-classes")   // K2 output (dexed as project scope)
        // transformHiltClasses output: `classes` + `kotlin-classes` copied with Hilt's `@AndroidEntryPoint`
        // superclass rewrite applied. Replaces both as the dex/R8 input when the module uses Hilt.
        val hiltClasses: Path = inter.resolve("hilt-classes")

        /** Staging root for contributed [ClassTransform]s (see `InstrumentClassesTask`). */
        val instrumented: Path = inter.resolve("instrumented")
        val dexArchives: Path = inter.resolve("dex-archives$dexFlavor")   // dexBuilder scope roots + the project staging jar
        val projectArchives: Path = dexArchives.resolve("project")  // dexBuilder: app classes, per content hash
        val subArchives: Path = dexArchives.resolve("sub")          // dexBuilder: sub-module jars, per content hash
        val extArchives: Path = dexArchives.resolve("ext")          // dexBuilder: external libs, per content hash
        // The app's R.jar is dexed into its OWN archive root (not the external scope) and MERGED into the project
        // dex layer (mergeProjectDex) — AGP keeps R in the project scope. This keeps `extArchives` pure external
        // libraries, so mergeExtDex is stable across resource edits (only the project layer re-merges when R shifts).
        val rArchives: Path = dexArchives.resolve("r")              // dexBuilder: the app's R.jar, per content hash
        val projectDex: Path = inter.resolve("project-dex$dexFlavor")     // mergeProjectDex output (app code)
        val libDex: Path = inter.resolve("lib-dex$dexFlavor")             // mergeLibDex output (sub-module code)
        val extDex: Path = inter.resolve("ext-dex$dexFlavor")             // mergeExtDex / dexExtLibs output (external library code)
        val rDex: Path = inter.resolve("r-dex$dexFlavor")                 // dexRDex output (the app's R.jar as its own dex layer)
        val resourcesAp: Path = inter.resolve("resources.ap_")
        val aaptProguardRules: Path = inter.resolve("aapt_rules.txt") // keep rules aapt2 derives from the manifest
        val proguardDefaults: Path = inter.resolve("proguard-defaults") // bundled default proguard files, extracted
        val dex: Path = inter.resolve("dex$dexFlavor")                    // mergeDex / R8 output (mono-/legacy-multidex)
        val desugarLibDex: Path = inter.resolve("desugar-lib-dex") // L8 output: the core-library desugaring runtime
        val desugarConfigJson: Path = inter.resolve("desugar.json")  // extracted from the desugar config jar
        val desugarKeepRules: Path = inter.resolve("l8-keep.pro")    // keep rules R8 emits for the L8 runtime shrink
        val protoAp: Path = inter.resolve("resources-proto.ap_")  // aapt2 proto link (resource-shrinking input)
        val shrunkProtoAp: Path = inter.resolve("resources-proto-shrunk.ap_") // R8-shrunk proto resources
        // mergeNativeLibs output (`<abi>/*.so`, packaged under lib/); mergeJavaResource output (root-level entries).
        val mergedNativeLibs: Path = inter.resolve("merged_native_libs")
        val mergedJavaRes: Path = inter.resolve("merged_java_res").resolve("merged-java-res.jar")
        val unsignedApk: Path = inter.resolve("${module.name}-$variantName-unsigned.apk")
        val signedApk: Path = buildDir.resolve("outputs").resolve("apk").resolve(variantName)
            .resolve("${module.name}-$variantName.apk")
        val baseModuleZip: Path = inter.resolve("bundle").resolve("base.zip")  // bundletool module input
        val unsignedAab: Path = inter.resolve("${module.name}-$variantName-unsigned.aab")
        // AGP's outputs/bundle/<variant>/<module>-<variant>.aab — the signed, uploadable app bundle.
        val signedAab: Path = buildDir.resolve("outputs").resolve("bundle").resolve(variantName)
            .resolve("${module.name}-$variantName.aab")
        // mapping.txt for stack-trace de-obfuscation; AGP's outputs/mapping/<variant>/mapping.txt.
        val mappingTxt: Path = buildDir.resolve("outputs").resolve("mapping").resolve(variantName).resolve("mapping.txt")
        // compileArtProfile: the merged Baseline Profile rules, and the binary pair compiled from them.
        val mergedArtProfile: Path = inter.resolve("art_profile").resolve(ArtProfiles.RULES_FILE)
        val binaryArtProfile: Path = inter.resolve("art_profile").resolve(ArtProfiles.PROFILE_NAME)
        val binaryArtProfileMetadata: Path = inter.resolve("art_profile").resolve(ArtProfiles.PROFILE_METADATA_NAME)

        val moduleDir: Path get() = this@Layout.moduleDirField
        fun manifest(facet: AndroidFacet): Path = moduleDirField.resolve(facet.manifest)
    }

    companion object {
        /** The `group:name` of the Hilt runtime that carries `@AndroidEntryPoint`: the module's opt-in
         *  signal for the entry-point rewrite (see [usesHilt]). */
        private const val HILT_ANDROID_COORDINATE = "com.google.dagger:hilt-android"

        private fun String.cap() = replaceFirstChar { it.uppercase() }

        /** The signed-APK output path for [module] + [variantName] (matches [Layout.signedApk]) — so a host
         *  can locate the artifact to install after an `assemble`. */
        /** The default instrumentation runner, as AGP's templates set `testInstrumentationRunner`. */
        const val DEFAULT_TEST_RUNNER = "androidx.test.runner.AndroidJUnitRunner"

        /** The instrumented test APK's package for an app with id [applicationId] (AGP's `testApplicationId`). */
        fun testPackageOf(applicationId: String): String = "$applicationId.test"

        /** The signed instrumented test APK for [module] + [variantName] (AGP's `outputs/apk/androidTest/<variant>`). */
        fun signedAndroidTestApkPath(module: Module, variantName: String): Path =
            buildDir(module).resolve("outputs").resolve("apk").resolve("androidTest").resolve(variantName)
                .resolve("${module.name}-$variantName-androidTest.apk")

        fun signedApkPath(module: Module, variantName: String): Path {
            val buildDir = buildDir(module)
            return buildDir.resolve("outputs").resolve("apk").resolve(variantName).resolve("${module.name}-$variantName.apk")
        }

        /** The signed-AAB output path for [module] + [variantName] (matches [Layout.signedAab]). */
        fun signedAabPath(module: Module, variantName: String): Path {
            val buildDir = buildDir(module)
            return buildDir.resolve("outputs").resolve("bundle").resolve(variantName).resolve("${module.name}-$variantName.aab")
        }

        /** The packaged `.aar` output path for an android-lib [module] + [variantName] (`assembleAar`).
         *  Mirrors AGP's `build/outputs/aar/<module>-<variant>.aar` so a host can locate the artifact. */
        fun aarPath(module: Module, variantName: String): Path {
            val buildDir = buildDir(module)
            return buildDir.resolve("outputs").resolve("aar").resolve("${module.name}-$variantName.aar")
        }

        private fun interDir(module: Module, variantName: String): Path =
            buildDir(module).resolve("intermediates").resolve("android").resolve(variantName)

        /** aapt2-linked resources (`resources.ap_`: binary manifest + `resources.arsc` + compiled res XML) for
         *  [module]+[variantName] (matches [Layout.resourcesAp]) — the real `Resources` input for the on-device
         *  layout preview. Exists only after a build/assemble has linked resources. */
        fun resourcesApPath(module: Module, variantName: String): Path = interDir(module, variantName).resolve("resources.ap_")

        /** The non-namespaced `R.jar` (AGP's `compile_and_runtime_not_namespaced_r_class_jar`) for [module]+
         *  [variantName] (matches [Layout.rJar]) — the R classes (app + dep packages) whose ids match
         *  [resourcesApPath]'s arsc, so library views' `R.styleable.*` resolve correctly at inflate time. */
        fun rJarPath(module: Module, variantName: String): Path =
            interDir(module, variantName).resolve("compile_and_runtime_not_namespaced_r_class_jar").resolve("R.jar")

        /** The merged PROJECT dex dir (`mergeProjectDex` output, matches [Layout.projectDex]) — the app module's
         *  own compiled code (Java + Kotlin), already dexed. The on-device real-view preview adds these
         *  `classes*.dex` to its `DexClassLoader` so a project-source custom view resolves at inflate time.
         *  Produced by any build/assemble AND by the `prepareDex` ([BuildGoal.DEX]) goal. */
        fun projectDexPath(module: Module, variantName: String): Path = interDir(module, variantName).resolve("project-dex")

        /** The merged sub-module dex dir (`mergeLibDex` output, matches [Layout.libDex]) — dependency-MODULE code,
         *  already dexed. Exists only for a multi-module project. The real-view preview adds these too so a custom
         *  view declared in a dependency module also resolves. */
        fun libDexPath(module: Module, variantName: String): Path = interDir(module, variantName).resolve("lib-dex")

        /** The `javac`/`ecj` output dir (matches [Layout.classes]) — the module's compiled Java `.class` files.
         *  The real-view preview's INTERPRET path reads these directly (VM `ClassBytesSource` over the dir) so a
         *  project-source custom view runs interpreted, with no dexing and nothing loaded into ART. */
        fun classesPath(module: Module, variantName: String): Path = interDir(module, variantName).resolve("classes")

        /** The K2 output dir (matches [Layout.kotlinClasses]) — the module's compiled Kotlin `.class` files.
         *  Consumed alongside [classesPath] by the real-view preview's interpret path. */
        fun kotlinClassesPath(module: Module, variantName: String): Path = interDir(module, variantName).resolve("kotlin-classes")

        /** The aapt2-compiled resource archives dir for [module]+[variantName] (matches [Layout.compiledRes]) —
         *  the per-directory `res-*.zip` flats the link consumes. Reused as the base for the real-view preview's
         *  live relink (overlay the edited layout, skip recompiling the whole project). */
        fun compiledResPath(module: Module, variantName: String): Path = interDir(module, variantName).resolve("res")

        private const val COMPILED_MODULE_RES = "res-modules"
        private const val COMPILED_LIB_RES = "res-libs"

        /**
         * Every compiled resource archive of [module]+[variantName], lowest priority first: dependency modules',
         * libraries', then the project's own ([compiledResPath]). To link them, the first is the base and each
         * later one an overlay (`-R`); given all together as plain inputs, a resource two of them define is a
         * conflict. Empty before a build has compiled any.
         */
        fun compiledResArchives(module: Module, variantName: String): List<Path> {
            val inter = interDir(module, variantName)
            return listOf(COMPILED_MODULE_RES, COMPILED_LIB_RES, "res").flatMap { dir ->
                val d = inter.resolve(dir)
                if (!Files.isDirectory(d)) emptyList()
                else Files.list(d).use { s -> s.filter { it.toString().endsWith(".zip") }.sorted().collect(java.util.stream.Collectors.toList()) }
            }
        }

        /** The merged (app + library) `AndroidManifest.xml` for [module]+[variantName] (matches
         *  [Layout.mergedManifest]) — the manifest the link uses; reused by the real-view preview relink. */
        fun mergedManifestPath(module: Module, variantName: String): Path =
            interDir(module, variantName).resolve("merged-manifest").resolve("AndroidManifest.xml")

        /** Where AARs are exploded for [module]+[variantName] (matches [Layout.explodedAar]) — passed to
         *  [AndroidLibraries.resolve] so the real-view preview resolves the SAME runtime library set the build
         *  dexes (reusing the build's explosion when present). */
        fun explodedAarPath(module: Module, variantName: String): Path = interDir(module, variantName).resolve("exploded-aar")

        /**
         * AGP's external-library merge threshold (`DexMergingTask.LIBRARIES_MERGING_THRESHOLD` / its M+
         * cousin): at/below it, external libs are merged per-library (more `classes*.dex` files but finer
         * change isolation); above it they collapse into one group to keep the dex-file count in check.
         */
        private fun extMergeThreshold(minSdk: Int): Int = if (minSdk < 23) 50 else 500

        /** javac's `-source`/`-target`. A level that names no Java version builds at the default. */
        private fun levelOf(level: LanguageLevel): String = level.javaVersion.toString()

        /**
         * Desktop wiring: every tool is a subprocess over an installed SDK (`java -cp d8.jar …`,
         * `java -jar apksigner.jar …`, native aapt2/zipalign). No statically-linked tool jars needed.
         */
        fun subprocess(sdk: AndroidSdk, signing: SigningConfig, bootClasspath: List<Path> = emptyList(), kotlin: IncrementalKotlinCompiler? = null, plugins: List<KotlinCompilerPlugin> = BUILTIN_KOTLIN_COMPILER_PLUGINS, generators: List<SourceGenerator> = emptyList(), classTransforms: List<ClassTransform> = emptyList(), dexCacheRoot: Path? = null, desugarLib: DesugarLib? = null, signingResolver: ((Module, String) -> SigningConfig?)? = null, appLogRuntime: () -> AndroidAppLogRuntime? = { null }, platformFor: (Int) -> Path? = { null }): AndroidBuildSystem =
            AndroidBuildSystem(sdk, signing, bootClasspath, kotlin = kotlin, plugins = plugins, generators = generators, classTransforms = classTransforms, dexCacheRoot = dexCacheRoot, desugarLib = desugarLib, signingResolver = signingResolver, appLogRuntime = appLogRuntime, platformFor = platformFor)

        /**
         * On-device-shaped wiring: the native tools (aapt2, zipalign) run as subprocesses against the
         * platform binaries, while the pure-Java tools (D8, apksigner) run in-process via their
         * statically-linked APIs ([D8InProcessDexer]/[ApksigSigner]). This is what `:ide-android` uses on
         * ART (where `java -jar` is impossible); the desktop test runs it too, so the on-device dex/sign
         * code path is exercised on the host.
         */
        fun inProcess(sdk: AndroidSdk, signing: SigningConfig, bootClasspath: List<Path> = emptyList(), kotlin: IncrementalKotlinCompiler? = null, plugins: List<KotlinCompilerPlugin> = BUILTIN_KOTLIN_COMPILER_PLUGINS, generators: List<SourceGenerator> = emptyList(), classTransforms: List<ClassTransform> = emptyList(), dexCacheRoot: Path? = null, desugarLib: DesugarLib? = null, signingResolver: ((Module, String) -> SigningConfig?)? = null, shrinker: Shrinker? = null, dexer: Dexer? = null, mergeDexer: Dexer? = null, mergeChunk: () -> Int = { DexMergeTask.DEFAULT_MERGE_CHUNK }, appLogRuntime: () -> AndroidAppLogRuntime? = { null }, platformFor: (Int) -> Path? = { null }, dexPack: dev.ide.android.support.pack.DexPackSource? = null, localDeviceApi: Int? = HostDevice.apiLevel()): AndroidBuildSystem =
            AndroidBuildSystem(
                sdk, signing, bootClasspath,
                // The dexBuilder ARCHIVE dexer. The host can inject a forked-VM D8 (an [OffHeapArchiveDexer]) so a
                // big project jar / cold library archives off the app heap and several libraries archive at once;
                // default keeps archiving in-process (app-heap-bounded by DexConcurrency).
                dexer = dexer ?: D8Native.dexer() ?: D8InProcessDexer(),
                // R8 is the heaviest in-process step (whole-program). On ART the host can inject a forked-VM
                // shrinker that runs R8 with a bigger -Xmx than the app heap cap; default keeps it in-process.
                shrinker = shrinker ?: R8InProcessShrinker(),
                // The dex MERGE is the debug-path memory peak; the host can inject a forked-VM D8 for it.
                mergeDexer = mergeDexer ?: D8Native.dexer() ?: D8InProcessDexer(),
                signer = ApksigSigner(),
                bundleSigner = ApksigBundleSigner(),   // ART: v1-sign the .aab in-process (no jarsigner)
                kotlin = kotlin,
                plugins = plugins,
                generators = generators,
                classTransforms = classTransforms,
                dexCacheRoot = dexCacheRoot,
                dexPack = dexPack,
                localDeviceApi = localDeviceApi,
                desugarLib = desugarLib,
                signingResolver = signingResolver,
                mergeChunk = mergeChunk,
                appLogRuntime = appLogRuntime,
                platformFor = platformFor,
            )

        /** A debug-signed [subprocess] build system, creating the shared debug keystore on demand. */
        fun debug(sdk: AndroidSdk, debugKeystore: Path, bootClasspath: List<Path> = emptyList()): AndroidBuildSystem =
            subprocess(sdk, DebugKeystore.getOrCreate(debugKeystore, sdk.keytool), bootClasspath)
    }
}
