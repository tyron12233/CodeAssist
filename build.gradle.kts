import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.binaryen.BinaryenPlugin
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec
import org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsPlugin
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// AGP 9.2.1's bundled R8 (9.2.14) crashes with an NPE when shrinking the app (`minifyMinifiedWithR8`: "Cannot
// invoke Object.getClass() because <parameter1> is null", and two other NPEs under -dontshrink / partial keep
// sets). R8 on the buildscript classpath takes precedence over AGP's. 9.4.28 and 9.4.34 still hit the same NPE
// now and then (retraced: ArgumentPropagatorProgramOptimizer.isPrototypeChangesAllowed, thread-timing dependent),
// failing about one release shrink in three; 9.5.29 does not. This also becomes the D8 every variant dexes with.
buildscript {
    repositories { google() }
    dependencies { classpath("com.android.tools:r8:9.5.29") }
}

// R8 must not merge classes horizontally in this app. IntelliJ (inside the Kotlin compiler) keys its PSI caches by
// the provider lambda's CLASS (`CachedValuesManager.getKeyForClass(provider.getClass())`), and merging folds
// same-shaped lambdas into one class: `ClassInnerStuffCache.getFields()` then got the cached `getInnerClasses()`
// result ("PsiClass[] cannot be cast to PsiField[]") and Java-classpath analysis (KSP/Room, kotlinc on a
// project with Java libraries) died. Lambda classes are synthesized DURING R8, so no keep rule can reach them;
// this switch is R8's only way to turn the pass off. It is read from the JVM that runs R8 (the Gradle daemon,
// AGP runs R8 in-process), and it doesn't move Play's optimization score, which counts keep rules, not passes.
System.setProperty("com.android.tools.r8.disableHorizontalClassMerging", "true")

plugins {
    // Resolve all plugin versions once for the whole build; modules apply them themselves. The Kotlin
    // JVM and Multiplatform plugins ship in the same artifact, so both must be declared here (with a
    // single resolved version) or a subproject requesting one clashes with the other on the classpath.
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose) apply false
    // Android Gradle Plugin 9.x (pairs with Gradle 9.x); applied by the Android modules themselves.
    // AGP 9 ships built-in Kotlin, so no kotlin-android plugin; KMP modules use the kmp-library plugin.
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
}

// The `wasmJs` targets (browser Playground) run their tests under Node. Node comes from the machine, not a
// Gradle download: the download registers a project repository, which the settings' FAIL_ON_PROJECT_REPOS
// forbids. Needed on the root project (the shared env spec) and on every project that has the target.
plugins.withType<WasmNodeJsPlugin> { extensions.configure<WasmNodeJsEnvSpec> { download.set(false) } }

// The production Playground (`wasmJsBrowserDistribution`) shrinks the wasm with Binaryen's `wasm-opt`. Its download is a
// project repository too, so it is not downloaded: with the download off, the Kotlin plugin runs the bare command
// `wasm-opt`, which therefore has to be on the PATH (`brew install binaryen`; on CI a release, see
// .github/workflows/playground.yml). Without one the production task fails; the development distribution
// (`assemblePlayground`) never needs it.
fun Project.useLocalBinaryen() = plugins.withType<BinaryenPlugin> {
    extensions.configure<BinaryenEnvSpec> { download.set(false) }
}
useLocalBinaryen()

// The npm lock (kotlin-js-store/) records every wasm module's test tooling, so it changes whenever a module gains
// the target, and the check that it is current fails the build over it. Nothing here is published from that
// lock, so skip the check.
tasks.matching { it.name == "kotlinWasmStorePackageLock" }.configureEach { enabled = false }

subprojects {
    useLocalBinaryen()
    plugins.withType<WasmNodeJsPlugin> { extensions.configure<WasmNodeJsEnvSpec> { download.set(false) } }

    group = "dev.ide"
    version = "3.6.0"

    // Applies to EVERY test task in every module — including the multiplatform modules' `desktopTest`, which
    // the `kotlin.jvm`-gated block below never sees.
    tasks.withType<Test>().configureEach {
        // Run the forked workers headless. On macOS a JVM that touches AWT becomes a foreground GUI app, so a
        // test run would raise a Dock icon and steal window focus from whatever the developer is doing —
        // several suites here rasterize Compose content (ImageComposeScene/Skiko) and would do exactly that.
        // Neither flag stops Skiko loading or rendering off-screen; no display is ever opened.
        systemProperty("java.awt.headless", "true")
        systemProperty("apple.awt.UIElement", "true")
    }

    // Shared configuration applied to every module once it applies the Kotlin/JVM plugin.
    plugins.withId("org.jetbrains.kotlin.jvm") {
        // Framework modules are built by desktop tooling but must ultimately load on Android/ART,
        // so target Java 17 bytecode (the level current Android toolchains accept). Keeping the Java
        // and Kotlin targets aligned also avoids KGP's jvm-target consistency error when building on a
        // newer JDK than the target.
        tasks.withType<KotlinCompile>().configureEach {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_17)
                // See `-Xjdk-release` below, which every Kotlin/JVM compilation in the build gets.
            }
        }
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }

        // Uniform test stack: JUnit 5 (platform) + kotlin-test assertions.
        dependencies {
            "testImplementation"(platform(libs.junit.bom))
            "testImplementation"(libs.junit.jupiter)
            "testImplementation"(libs.kotlin.test)
            "testRuntimeOnly"(libs.junit.platform.launcher)
            // Shared test infrastructure (dev.ide.testkit): temp dirs, source seeding, VFS/document stubs,
            // classpath/jar builders, compilation contexts, fake index, workspace helpers. Auto-wired into
            // every framework module so tests never re-implement scaffolding. It is only ever a
            // `testImplementation` dependency, so a module in :test-support's own main-dependency chain
            // (e.g. project-model-impl) still wires it without a cycle (test→main is acyclic). Excluded only
            // from the shared harness modules themselves. :bench-support carries the benchmark/regression
            // primitives and is reached transitively through :test-support.
            if (project.name !in setOf("test-support", "bench-support")) {
                "testImplementation"(project(":test-support"))
            }
        }
    }

    // The Java half of the jvm target, for a multiplatform module that has Java sources (`:lang-kotlin`'s
    // test fixtures do). The Kotlin/JVM guard above sets this through the `java` extension, which a
    // multiplatform module configures differently; without it KGP fails the build with an inconsistent
    // jvm-target between `compileJvmTestJava` (the JDK's default, 21 here) and `compileTestKotlinJvm` (17).
    // Here rather than in the module, because it is the same trap for the next module converted.
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        tasks.withType<JavaCompile>().configureEach {
            sourceCompatibility = JavaVersion.VERSION_17.toString()
            targetCompatibility = JavaVersion.VERSION_17.toString()
        }
    }

    // COMPILE AGAINST THE JAVA 17 API, not merely to Java 17 BYTECODE, in EVERY module whatever plugin
    // created its Kotlin/JVM compilation -- `kotlin.jvm`, `kotlin.multiplatform`, or AGP's built-in Kotlin.
    //
    // `jvmTarget` picks the class-file version; the API the compiler RESOLVES against is still the JDK it
    // runs on, which is 21+ here. On Android that difference is not academic. A JDK method added after 17
    // becomes visible, and where the JDK and the Kotlin stdlib declare the same name, the MEMBER wins over
    // the extension: `MutableList.removeLast()` was Kotlin's extension until JDK 21 gave `java.util.List` a
    // member of its own, after which it compiles to an interface method that does not exist below Android
    // API 35 and throws `NoSuchMethodError` the first time the line runs. It dexes clean, so nothing before
    // the device says a word.
    //
    // That is how the vendored Kotlin lexer came to crash on every Android below 15 -- ordinary string
    // templates reach `popState`, which pops a `MutableList`. Found by `KotlinAnalysisArtParityTest` on an
    // API 26 image; invisible on the JVM, to the source scan, and on a current emulator. Fixing it here
    // rather than at the call site is deliberate: the vendored parser is byte-identical to upstream on
    // purpose (see its VENDOR.md), and this closes the whole class rather than the one method.
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions { freeCompilerArgs.add("-Xjdk-release=17") }
    }

    // Two kinds of test task:
    //   * `test`/`jvmTest` (and `check`/`build`) — the fast correctness suite. It EXCLUDES the slow,
    //     opt-in benchmark/quality/memory suites, which are tagged `@Tag("regression")`.
    //   * `regressionTest` — runs ONLY the regression-tagged suites, against committed JSON baselines.
    //     It is deliberately not wired into `check`, so routine builds stay fast; run it on demand:
    //       ./gradlew :lang-java:regressionTest :index-impl:regressionTest
    //     Update baselines after a deliberate change with `-Dbench.updateBaselines=true`.
    //
    // Applied to BOTH plugins. The shared test STACK above (junit, kotlin-test, :test-support) stays
    // JVM-only: a multiplatform module declares its own, since those artifacts have no common variant. They used to live inside the Kotlin/JVM
    // guard above, which meant converting a module to multiplatform silently dropped both: its
    // `regressionTest` task vanished (CI names :index-impl's by hand) and, worse, `jvmTest` stopped
    // EXCLUDING the regression tag, so the slow benchmark suites would have started running in the fast
    // gate. Keyed off whichever test task the module actually has.
    listOf("org.jetbrains.kotlin.jvm", "org.jetbrains.kotlin.multiplatform").forEach { pluginId ->
        plugins.withId(pluginId) {
            tasks.withType<Test>().configureEach {
                useJUnitPlatform {
                    if (name == "regressionTest") includeTags("regression") else excludeTags("regression")
                }
            }
            fun registerRegressionTest(testTaskName: String) = tasks.register<Test>("regressionTest") {
                group = "verification"
                description = "Runs the opt-in @Tag(\"regression\") completion benchmark/quality/memory suites."
                val testTask = tasks.named<Test>(testTaskName)
                testClassesDirs = testTask.get().testClassesDirs
                classpath = testTask.get().classpath
                // Baselines are committed under <module>/baselines and compared on every run; point the suites
                // at that directory (the Test working dir is the module dir, but be explicit) and give the
                // memory suites headroom. Always re-run (perf isn't an up-to-date-able output) and surface the
                // printed comparison tables without needing --info.
                workingDir = projectDir
                systemProperty("bench.baselineDir", layout.projectDirectory.dir("baselines").asFile.absolutePath)
                System.getProperty("bench.updateBaselines")?.let { systemProperty("bench.updateBaselines", it) }
                // `-Dbench.quick=true`: one timed batch instead of five, for iterating on a suite. Gates and
                // baseline writes are off in that mode — see `Bench.quick`.
                System.getProperty("bench.quick")?.let { systemProperty("bench.quick", it) }
                // `-Dbench.gate=alloc,quality`: only those metric kinds can fail the run (see RegressionSuite).
                System.getProperty("bench.gate")?.let { systemProperty("bench.gate", it) }
                maxHeapSize = "1536m"
                // Benchmarks must always run fresh: never UP-TO-DATE, and never served FROM-CACHE (a cached
                // full run would otherwise replay regardless of a `--tests` filter, and cached perf numbers are
                // meaningless). Together these force a real execution every time.
                outputs.upToDateWhen { false }
                outputs.doNotCacheIf("regression benchmarks must measure a fresh run") { true }
                testLogging {
                    showStandardStreams = true
                    events("passed", "failed", "skipped")
                }
            }
            if (pluginId == "org.jetbrains.kotlin.jvm") {
                registerRegressionTest("test")
            } else {
                extensions.getByType<KotlinMultiplatformExtension>().targets.all {
                    if (platformType == KotlinPlatformType.jvm) registerRegressionTest("${name}Test")
                }
            }
        }
    }

}

// ---------------------------------------------------------------------------------------------------
// Self-hosting: export this build for CodeAssist's own build system.
//
// Gradle is the only thing that can evaluate these scripts, so it exports what it configured and the IDE
// imports the result (`.platform/gradle-model.json` -> `GradleModelImporter`). Run it after a change to any
// module's dependencies or source layout; see docs/self-hosting.md.
// ---------------------------------------------------------------------------------------------------
tasks.register<dev.ide.build.nativemodel.GenerateNativeModel>("generateNativeModel") {
    target.set(providers.gradleProperty("nativeModel.target").orElse("android"))
    outputFile.set(layout.projectDirectory.file(".platform/gradle-model.json"))
}
