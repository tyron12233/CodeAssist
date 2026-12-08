package dev.ide.android.support

import dev.ide.android.support.tools.DebugKeystore
import dev.ide.android.support.tools.DesugarLib
import dev.ide.build.BuildGoal
import dev.ide.build.BuildRequest
import dev.ide.build.VariantSelector
import dev.ide.build.engine.BuildCache
import dev.ide.build.engine.SimpleTaskContext
import dev.ide.build.engine.TaskExecutorImpl
import dev.ide.model.BuildSystemId
import dev.ide.model.DependencyScope
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.LanguageLevel
import dev.ide.model.LibraryDependency
import dev.ide.model.LibraryKind
import dev.ide.model.LibraryRef
import dev.ide.model.ModuleId
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.impl.ProjectModel
import dev.ide.model.impl.open
import dev.ide.testkit.TestJars
import dev.ide.testkit.testEnv
import dev.ide.testkit.writeSource
import dev.ide.vfs.local.fileFor
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipFile
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Core-library desugaring, as the IDE wires it: the app declares the runtime in its `coreLibraryDesugaring`
 * dependencies (AGP's configuration) and the build finds it there, the configuration jar by its `desugar.json`.
 * An app using `java.time` at minSdk 21 (below its native API 26) must get the `j$` runtime L8-compiled into the
 * APK on both the D8 debug path and the R8 release path, and every `j$` type any dex in the APK refers to must
 * be one the APK defines: a library dexed apart (and cached) is desugared against the same runtime, and a
 * reference L8 dropped would be a NoClassDefFoundError on a real device. SDK-gated.
 */
class AndroidCoreLibraryDesugaringTest {

    @Test
    fun debugBuildDesugarsAndPackagesTheRuntime() =
        buildAndAssert("debug", minify = false, runtime = jars("desugar.lib.path"), source = TIME_ACTIVITY, expect = "Lj$/time/", builds = 2)

    @Test
    fun releaseBuildDesugarsAndPackagesTheRuntime() =
        buildAndAssert("release", minify = true, runtime = jars("desugar.lib.path"), source = TIME_ACTIVITY, expect = "Lj$/time/")

    /** The `_nio` flavour backports `java.nio.file`, which the default one leaves to the platform (API 26). */
    @Test
    fun theNioFlavourDesugarsJavaNioFile() =
        buildAndAssert("debug", minify = false, runtime = jars("desugar.nio.lib.path"), source = NIO_ACTIVITY, expect = "Lj$/nio/file/")

    @Test
    fun switchedOnWithNoRuntimeTheBuildSaysSo() {
        val sdk = assumeAndroidSdk()
        testEnv("android-desugar-missing") { env ->
            val store = appProject(env.dir, env.platform, minify = false, runtime = null, library = null)
            val signing = DebugKeystore.getOrCreate(env.dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("debug"), BuildGoal.PACKAGE)
            val e = assertFailsWith<IllegalStateException> {
                AndroidBuildSystem.inProcess(sdk, signing).createBuildGraph(store.workspace.projects.single(), request)
            }
            assertTrue("coreLibraryDesugaring" in e.message.orEmpty() && AndroidFeatureDependencies.DESUGAR_JDK_LIBS in e.message.orEmpty(), e.message)
        }
    }

    /** Both the standard runtime and `_nio` declared: L8 can't pair two runtimes with one configuration, so the
     *  build names them instead of picking one, and a pair can't come from two different declarations. */
    @Test
    fun twoDeclaredRuntimesTheBuildSaysWhich() {
        val sdk = assumeAndroidSdk()
        val standard = jars("desugar.lib.path"); val nio = jars("desugar.nio.lib.path")
        assumeTrue(standard != null && nio != null, "desugar artifacts not on the test classpath; skipping")
        testEnv("android-desugar-two") { env ->
            val store = appProject(env.dir, env.platform, minify = false, runtime = standard, library = null)
            store.workspace.libraryTable.create("desugar-nio").apply {
                kind = LibraryKind.JAR; nio!!.forEach { addClassesRoot(store.vfs.fileFor(it)) }; commit()
            }
            store.workspace.projects.single().beginModification().apply {
                module(ModuleId("app")).addDependency(LibraryDependency(LibraryRef("desugar-nio"), DependencyScope.CORE_LIBRARY_DESUGARING))
                commit()
            }
            val project = store.workspace.projects.single() // the model after the second declaration
            val signing = DebugKeystore.getOrCreate(env.dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("debug"), BuildGoal.PACKAGE)
            val e = assertFailsWith<IllegalStateException> { AndroidBuildSystem.inProcess(sdk, signing).createBuildGraph(project, request) }
            assertTrue("exactly one" in e.message.orEmpty() && "desugar_jdk_libs_nio-" in e.message.orEmpty(), e.message)
        }
    }

    @Test
    fun theConfigurationIsFoundByItsContentWhateverTheFlavour() {
        val standard = assertNotNull(DesugarLib.fromJars(jars("desugar.lib.path").orEmpty().reversed()), "standard pair")
        assertTrue("configuration" in standard.configJar.fileName.toString(), standard.toString())
        val nio = jars("desugar.nio.lib.path") ?: return
        val pair = assertNotNull(DesugarLib.fromJars(nio), "nio pair from $nio")
        assertTrue(pair.runtimeJar.fileName.toString().startsWith("desugar_jdk_libs_nio-"), pair.toString())
        assertEquals(null, DesugarLib.fromJars(listOf(pair.runtimeJar)), "a runtime without its configuration is no pair")
    }

    private fun buildAndAssert(variant: String, minify: Boolean, runtime: List<Path>?, source: String, expect: String, builds: Int = 1) {
        val sdk = assumeAndroidSdk()
        assumeTrue(runtime != null, "desugar_jdk_libs artifacts not on the test classpath; skipping")
        val javac = ToolProvider.getSystemJavaCompiler()
        assumeTrue(javac != null, "no system javac; skipping")

        testEnv("android-desugar-$variant-${expect.length}") { env ->
            val dir = env.dir
            val library = timeLibrary(dir)
            val store = appProject(dir, env.platform, minify, runtime, library)
            dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
            dir.writeSource("app/src/main/res/values/strings.xml", STRINGS)
            val activity = "app/src/main/java/com/example/app/MainActivity.java"
            dir.writeSource(activity, source)

            val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
            // No desugarLib here: the runtime must come from the module's coreLibraryDesugaring dependency.
            val buildSystem = AndroidBuildSystem.inProcess(sdk, signing, dexCacheRoot = dir.resolve(".caches/dex"))
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector(variant), BuildGoal.PACKAGE)
            val executor = TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
            val apk = dir.resolve("app/build/outputs/apk/$variant/app-$variant.apk")
            repeat(builds) { n ->
                // The second build changes only the app's own code, so the library comes from the dex cache.
                if (n > 0) dir.writeSource(activity, source.replace("\"app\"", "\"app$n\""))
                val log = StringBuilder()
                val outcome = runBlocking {
                    executor.execute(buildSystem.createBuildGraph(store.workspace.projects.single(), request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
                }
                assertTrue(outcome.succeeded, "$variant desugaring build ${n + 1} failed:\n$log")
                if (n == 0) assertTrue(
                    outcome.ranTasks.any { it.value == ":app:l8DexDesugarLib${variant.replaceFirstChar { c -> c.uppercase() }}" },
                    "the L8 desugar-runtime task must run: ${outcome.ranTasks.map { it.value }}",
                )
                assertTrue(Files.isRegularFile(apk), "signed $variant APK missing")
                val dex = apkDexFiles(apk).map(::DexTypes)
                val defined = dex.flatMapTo(HashSet()) { it.defined }
                val referenced = dex.flatMapTo(HashSet()) { it.referenced }.filter { it.startsWith("Lj$/") }
                assertTrue(referenced.any { it.startsWith(expect) }, "the app's calls must be rewritten to $expect: ${referenced.take(20)}")
                // The library's own java.time call, dexed apart from the app, is rewritten too.
                assertTrue("Lj$/time/Duration;" in referenced, "the library's java.time.Duration call must be desugared")
                val missing = referenced.filterNot { it in defined }
                assertTrue(missing.isEmpty(), "build ${n + 1}: j$ types referenced but not in the APK: ${missing.take(20)}")
            }
        }
    }

    private fun appProject(dir: Path, platform: dev.ide.platform.impl.PlatformCore, minify: Boolean, runtime: List<Path>?, library: Path?): dev.ide.model.impl.ProjectModelStore {
        val store = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec))
        ModuleTypeRegistry(platform.extensions).register(AndroidAppModuleType, AndroidSupport.PLUGIN)
        val appType = ModuleTypeRegistry(platform.extensions).resolve("android-app")
        store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
        // As the dependency resolver records a declaration: one library whose classes roots are its closure (the
        // runtime and, through its POM, the configuration jar).
        runtime?.let { jars ->
            store.workspace.libraryTable.create("desugar").apply {
                kind = LibraryKind.JAR; jars.forEach { addClassesRoot(store.vfs.fileFor(it)) }; commit()
            }
        }
        library?.let { store.workspace.libraryTable.create("timelib").apply { kind = LibraryKind.JAR; addClassesRoot(store.vfs.fileFor(it)); commit() } }
        store.workspace.projects.single().beginModification().apply {
            addModule("app", appType).apply {
                // Level 8: ecj's >=9 module system otherwise sees java.time in both the host JDK's java.base
                // and android.jar ("accessible from more than one module") on the desktop host. Desugaring is
                // gated on minSdk, not language level, so level 8 still exercises the rewrite.
                languageLevel = LanguageLevel.JAVA_8
                putFacet(
                    AndroidFacet(
                        namespace = "com.example.app", compileSdk = 34, minSdk = 21, targetSdk = 34,
                        coreLibraryDesugaringEnabled = true,
                        buildTypes = listOf(
                            BuildType("debug", debuggable = true, minifyEnabled = false),
                            BuildType("release", debuggable = false, minifyEnabled = minify),
                        ),
                    ),
                )
                if (runtime != null) addDependency(LibraryDependency(LibraryRef("desugar"), DependencyScope.CORE_LIBRARY_DESUGARING))
                if (library != null) addDependency(LibraryDependency(LibraryRef("timelib"), DependencyScope.IMPLEMENTATION))
            }
            commit()
        }
        return store
    }

    /** A library jar (Java 8 bytecode) whose code calls `java.time`, as a real dependency would. */
    private fun timeLibrary(dir: Path): Path {
        val src = dir.resolve("timelib-src/com/example/lib/Timer.java")
        Files.createDirectories(src.parent)
        Files.writeString(src, "package com.example.lib; public class Timer { public static long seconds() { return java.time.Duration.ofMinutes(2).getSeconds(); } }")
        val classes = Files.createDirectories(dir.resolve("timelib-classes"))
        check(ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "8", "-d", classes.toString(), src.toString()) == 0) { "library compile failed" }
        return TestJars.buildJar(Files.createDirectories(dir.resolve("libs")).resolve("timelib.jar")) {
            entry("com/example/lib/Timer.class", Files.readAllBytes(classes.resolve("com/example/lib/Timer.class")))
        }
    }

    /** The jars a `-D<property>` classpath names (the build script resolves them), or null when unset. */
    private fun jars(property: String): List<Path>? =
        System.getProperty(property)?.split(File.pathSeparator)?.map { Paths.get(it) }?.filter { Files.exists(it) }?.ifEmpty { null }

    private fun apkDexFiles(apk: Path): List<ByteArray> = ZipFile(apk.toFile()).use { zf ->
        zf.entries().asSequence().filter { it.name.matches(Regex("""classes\d*\.dex""")) }
            .map { e -> zf.getInputStream(e).use { it.readBytes() } }.toList()
    }

    /** The type descriptors one dex file refers to (its `type_ids`) and the classes it defines (`class_defs`). */
    private class DexTypes(dex: ByteArray) {
        val referenced: List<String>
        val defined: List<String>

        init {
            val b = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN)
            val stringCount = b.getInt(0x38); val stringOff = b.getInt(0x3C)
            val typeCount = b.getInt(0x40); val typeOff = b.getInt(0x44)
            val classCount = b.getInt(0x60); val classOff = b.getInt(0x64)
            fun string(i: Int): String {
                var p = b.getInt(stringOff + i * 4)
                while (dex[p].toInt() and 0x80 != 0) p++ // the uleb128 utf16 length
                p++
                val start = p
                while (dex[p].toInt() != 0) p++
                return String(dex, start, p - start, Charsets.UTF_8) // descriptors are ASCII
            }
            check(stringCount > 0)
            val types = List(typeCount) { string(b.getInt(typeOff + it * 4)) }
            referenced = types
            defined = List(classCount) { types[b.getInt(classOff + it * 32)] }
        }
    }

    private companion object {
        // java.time.LocalDate is native from API 26; at minSdk 21 it forces core-library desugaring.
        val TIME_ACTIVITY = """
            package com.example.app;
            import android.app.Activity;
            import android.os.Bundle;
            public class MainActivity extends Activity {
                @Override protected void onCreate(Bundle b) {
                    super.onCreate(b);
                    java.time.LocalDate today = java.time.LocalDate.now();
                    android.util.Log.i("app", "day=" + today.getDayOfMonth() + " " + com.example.lib.Timer.seconds());
                }
            }
        """
        // java.nio.file is native from API 26 too; only the _nio flavour backports it.
        val NIO_ACTIVITY = """
            package com.example.app;
            import android.app.Activity;
            import android.os.Bundle;
            public class MainActivity extends Activity {
                @Override protected void onCreate(Bundle b) {
                    super.onCreate(b);
                    java.nio.file.Path p = java.nio.file.Paths.get(getFilesDir().getPath(), "x.txt");
                    android.util.Log.i("app", "exists=" + java.nio.file.Files.exists(p) + " " + com.example.lib.Timer.seconds());
                }
            }
        """
        val MANIFEST = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.app">
                <application android:label="@string/app_name"><activity android:name=".MainActivity" android:exported="true"/></application>
            </manifest>
        """
        val STRINGS = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources><string name="app_name">Desugar</string></resources>
        """
    }
}
