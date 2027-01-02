package dev.ide.core

import dev.ide.android.support.AndroidAppModuleType
import dev.ide.android.support.AndroidBuildSystem
import dev.ide.android.support.AndroidFacet
import dev.ide.android.support.AndroidFacetCodec
import dev.ide.android.support.AndroidLibModuleType
import dev.ide.android.support.AndroidSupport
import dev.ide.android.support.ProductFlavor
import dev.ide.android.support.tools.AndroidSdk
import dev.ide.android.support.tools.DebugKeystore
import dev.ide.build.BuildGoal
import dev.ide.build.BuildRequest
import dev.ide.build.SourceGenRequest
import dev.ide.build.SourceGenResult
import dev.ide.build.SourceGenerator
import dev.ide.build.VariantSelector
import dev.ide.build.engine.BuildCache
import dev.ide.build.engine.SimpleTaskContext
import dev.ide.build.engine.TaskExecutorImpl
import dev.ide.lang.kotlin.compile.IncrementalKotlinCompiler
import dev.ide.lang.kotlin.compile.KotlinJvmCompiler
import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.FacetTemplate
import dev.ide.model.LanguageLevel
import dev.ide.model.LibraryDependency
import dev.ide.model.LibraryKind
import dev.ide.model.LibraryRef
import dev.ide.model.ModuleDependency
import dev.ide.model.ModuleId
import dev.ide.model.ModuleType
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.Project
import dev.ide.model.SourceSetTemplate
import dev.ide.model.impl.ProjectModel
import dev.ide.model.impl.open
import dev.ide.platform.PluginId
import dev.ide.platform.impl.PlatformCore
import dev.ide.testkit.TestJars
import dev.ide.testkit.testEnv
import dev.ide.testkit.writeSource
import dev.ide.vfs.local.fileFor
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Android modules whose hand-written sources are all Java, with a source generator that emits Kotlin: what a
 * Java project using Room has, since Room writes its `_Impl` classes in Kotlin. The generated `.kt` do not
 * exist when the build graph is made, so a `compileKotlin` that depends on finding some then is never
 * registered, and the build "succeeds" without the generated classes (#1849).
 */
class AndroidGeneratedKotlinBuildTest {

    private object JavaLib : ModuleType {
        override val id = "java-lib"
        override val displayName = "Java Library"
        override fun defaultSourceSets(): List<SourceSetTemplate> = emptyList()
        override fun defaultFacets(): List<FacetTemplate> = emptyList()
        override fun supportedBuildSystems(): Set<BuildSystemId> = setOf(BuildSystemId.NATIVE)
    }

    /** Emits a Kotlin `object Generated` into [module], for as long as [enabled]. */
    private class KotlinGenerator(private val module: String) : SourceGenerator {
        var enabled = true
        override val id = "stub"
        override fun appliesTo(request: SourceGenRequest) = enabled && request.moduleName == module
        override fun generate(request: SourceGenRequest): SourceGenResult {
            val f = request.outputDir.resolve("kotlin/com/example/gen/Generated.kt")
            Files.createDirectories(f.parent)
            Files.writeString(f, "package com.example.gen\nobject Generated { fun text(): String = \"generated\" }\n")
            return SourceGenResult.OK
        }
    }

    @Test
    fun aJavaAppPackagesItsGeneratedKotlinAndDropsItWhenNoLongerGenerated() {
        val sdk = installedSdk()
        testEnv("android-gen-kotlin") { env ->
            val dir = env.dir
            val project = project(dir, env.platform, withLib = false)
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", activity("com.example.gen.Generated.INSTANCE.text()"))
            val generator = KotlinGenerator("app")

            build(sdk, dir, project, generator)
            assertTrue(GENERATED in dexTypes(project), "the generated Kotlin class is not in the APK")

            // The generator no longer applies (its library was removed) and nothing uses its class: with no
            // Kotlin left in the module, what the last build compiled must not be packaged again.
            generator.enabled = false
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", activity("\"plain\""))
            build(sdk, dir, project, generator)
            val dex = dexTypes(project)
            assertTrue("Lcom/example/app/MainActivity;" in dex, "the app's own class is not in the APK")
            assertFalse(GENERATED in dex, "a class that is no longer generated is still in the APK")

            val again = build(sdk, dir, project, generator)
            assertTrue(again.isEmpty(), "a rebuild with no Kotlin must be up-to-date, ran=$again")
        }
    }

    @Test
    fun aJavaLibraryModulePackagesItsGeneratedKotlin() {
        val sdk = installedSdk()
        testEnv("android-gen-kotlin-lib") { env ->
            val dir = env.dir
            val project = project(dir, env.platform, withLib = true)
            dir.writeSource("lib/src/main/AndroidManifest.xml", "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"/>")
            dir.writeSource("lib/src/main/java/com/example/lib/Store.java", """
                package com.example.lib;
                public class Store { public static String text() { return com.example.gen.Generated.INSTANCE.text(); } }
            """)
            // The app reads the library's generated Kotlin directly too, so its compile has to wait for it.
            dir.writeSource(
                "app/src/main/java/com/example/app/MainActivity.java",
                activity("com.example.lib.Store.text() + com.example.gen.Generated.INSTANCE.text()"),
            )
            build(sdk, dir, project, KotlinGenerator("lib"))
            assertTrue(GENERATED in dexTypes(project), "the library's generated Kotlin class is not in the APK")
        }
    }

    /** Records what a generator is asked to read for `app`, and generates nothing. */
    private class RecordingGenerator : SourceGenerator {
        var request: SourceGenRequest? = null
        override val id = "recording"
        override fun appliesTo(request: SourceGenRequest) = request.moduleName == "app"
        override fun generate(request: SourceGenRequest): SourceGenResult {
            this.request = request
            return SourceGenResult.OK
        }
    }

    /**
     * A flavor's folder is not a declared source root: the compile finds `src/<flavor>/java` by convention. The
     * generators were given only the declared roots, so KSP never saw a flavor's classes, and Room failed a
     * database whose entity used one with `[MissingType]`, while it was shown the other build type's folder,
     * which the compile of this variant never reads.
     */
    @Test
    fun aFlavorBuildShowsItsGeneratorsThatVariantsSourcesAndNoOthers() {
        val sdk = installedSdk()
        testEnv("android-gen-flavor") { env ->
            val dir = env.dir
            val flavors = listOf(ProductFlavor("github", dimension = "store"), ProductFlavor("play", dimension = "store"))
            val project = project(dir, env.platform, withLib = false, flavors = flavors)
            fun store(name: String) = "package com.example.store;\npublic class Store { public static final String NAME = \"$name\"; }\n"
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", activity("com.example.store.Store.NAME"))
            dir.writeSource("app/src/github/java/com/example/store/Store.java", store("github"))
            dir.writeSource("app/src/play/java/com/example/store/Store.java", store("play"))
            dir.writeSource("app/src/debug/java/com/example/app/DebugOnly.java", "package com.example.app;\nclass DebugOnly {}\n")
            dir.writeSource("app/src/release/java/com/example/app/ReleaseOnly.java", "package com.example.app;\nclass ReleaseOnly {}\n")

            val generator = RecordingGenerator()
            build(sdk, dir, project, generator, variant = "githubDebug")

            val request = generator.request ?: error("the generator did not run")
            val read = request.javaSources.map { dir.relativize(it).toString().replace('\\', '/') }.sorted()
            assertTrue("app/src/github/java/com/example/store/Store.java" in read, "the flavor's own class is not read: $read")
            assertTrue("app/src/main/java/com/example/app/MainActivity.java" in read, "main is not read: $read")
            assertTrue("app/src/debug/java/com/example/app/DebugOnly.java" in read, "the build type's folder is not read: $read")
            assertFalse(read.any { "/play/" in it }, "the other flavor's class is read: $read")
            assertFalse(read.any { "/release/" in it }, "the other build type's class is read: $read")
            val roots = request.sourceRoots.map { dir.relativize(it).toString().replace('\\', '/') }
            assertTrue("app/src/github/java" in roots, "the flavor's folder is not a source root for the generator: $roots")
        }
    }

    /** A plain `java-lib` in an Android build gets its generators run, as it does when built on its own. */
    @Test
    fun aPlainJavaModuleOfAnAndroidAppPackagesItsGeneratedKotlin() {
        val sdk = installedSdk()
        testEnv("android-gen-kotlin-jvm") { env ->
            val dir = env.dir
            val project = project(dir, env.platform, withLib = true, libType = "java-lib")
            dir.writeSource("lib/src/main/java/com/example/lib/Store.java", """
                package com.example.lib;
                public class Store { public static String text() { return com.example.gen.Generated.INSTANCE.text(); } }
            """)
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", activity("com.example.lib.Store.text()"))
            build(sdk, dir, project, KotlinGenerator("lib"))
            assertTrue(GENERATED in dexTypes(project), "the Java module's generated Kotlin class is not in the APK")
        }
    }

    private fun installedSdk(): AndroidSdk {
        val sdk = AndroidSdk.findSdkRoot()?.let { AndroidSdk.detect(it) }
        assumeTrue(sdk != null && sdk.isComplete(), "Android SDK not installed; skipping")
        return sdk!!
    }

    private fun project(
        dir: Path,
        platform: PlatformCore,
        withLib: Boolean,
        libType: String = "android-lib",
        flavors: List<ProductFlavor> = emptyList(),
    ): Project {
        val store = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec))
        val types = ModuleTypeRegistry(platform.extensions)
        types.register(AndroidAppModuleType, AndroidSupport.PLUGIN)
        types.register(AndroidLibModuleType, AndroidSupport.PLUGIN)
        types.register(JavaLib, PluginId("java-support"))
        store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
        store.workspace.libraryTable.create("kotlin-stdlib")
            .apply { kind = LibraryKind.JAR; addClassesRoot(store.vfs.fileFor(TestJars.kotlinStdlib())); commit() }
        val stdlib = LibraryDependency(LibraryRef("kotlin-stdlib"), DependencyScope.IMPLEMENTATION)
        store.workspace.projects.single().beginModification().apply {
            if (withLib) addModule("lib", types.resolve(libType)).apply {
                languageLevel = LanguageLevel.JAVA_8
                if (libType == "android-lib") {
                    putFacet(AndroidFacet(namespace = "com.example.lib", compileSdk = 34, minSdk = 24, targetSdk = 34))
                } else {
                    addSourceSet(
                        SourceSetTemplate("main", DependencyScope.IMPLEMENTATION, mapOf("src/main/java" to setOf(ContentRole.SOURCE)))
                    )
                }
                addDependency(stdlib)
            }
            addModule("app", types.resolve("android-app")).apply {
                languageLevel = LanguageLevel.JAVA_8
                putFacet(
                    AndroidFacet(
                        namespace = "com.example.app", compileSdk = 34, minSdk = 24, targetSdk = 34,
                        flavorDimensions = flavors.mapNotNull { it.dimension }.distinct(), productFlavors = flavors,
                    ),
                )
                addDependency(stdlib)
                if (withLib) addDependency(ModuleDependency(ModuleId("lib"), DependencyScope.IMPLEMENTATION))
            }
            commit()
        }
        dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
        return store.workspace.projects.single()
    }

    /** Builds the debug APK and returns the tasks that ran. */
    private fun build(sdk: AndroidSdk, dir: Path, project: Project, generator: SourceGenerator, variant: String = "debug"): List<String> {
        val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
        val build = AndroidBuildSystem.subprocess(
            sdk, signing, kotlin = IncrementalKotlinCompiler(KotlinJvmCompiler()), generators = listOf(generator),
        )
        val request = BuildRequest(listOf(ModuleId("app")), VariantSelector(variant), BuildGoal.PACKAGE)
        val log = StringBuilder()
        val outcome = runBlocking {
            TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
                .execute(build.createBuildGraph(project, request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
        }
        assertTrue(outcome.succeeded, "build failed:\n$log")
        return outcome.ranTasks.map { it.value }
    }

    /** The app APK's dex files as text: a dex stores its type descriptors as plain ASCII. */
    private fun dexTypes(project: Project): String {
        val apk = AndroidBuildSystem.signedApkPath(project.modules.single { it.name == "app" }, "debug")
        return ZipFile(apk.toFile()).use { zip ->
            zip.entries().toList().filter { it.name.endsWith(".dex") }
                .joinToString(" ") { zip.getInputStream(it).readBytes().toString(Charsets.ISO_8859_1) }
        }
    }

    private companion object {
        const val GENERATED = "Lcom/example/gen/Generated;"

        fun activity(text: String) = """
            package com.example.app;
            public class MainActivity extends android.app.Activity {
                @Override protected void onCreate(android.os.Bundle b) {
                    super.onCreate(b);
                    setTitle($text);
                }
            }
        """
        val MANIFEST = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.app">
                <application android:label="Demo"><activity android:name=".MainActivity" android:exported="true"/></application>
            </manifest>
        """
    }
}
