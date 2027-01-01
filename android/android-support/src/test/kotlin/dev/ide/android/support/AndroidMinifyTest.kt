package dev.ide.android.support

import dev.ide.android.support.tools.DebugKeystore
import dev.ide.android.support.tools.DexDiagnostics
import dev.ide.android.support.tools.L8Request
import dev.ide.android.support.tools.R8InProcessShrinker
import dev.ide.android.support.tools.ShrinkRequest
import dev.ide.android.support.tools.Shrinker
import dev.ide.android.support.tools.ToolResult
import dev.ide.build.BuildGoal
import dev.ide.build.BuildRequest
import dev.ide.build.VariantSelector
import dev.ide.build.engine.BuildCache
import dev.ide.build.engine.SimpleTaskContext
import dev.ide.build.engine.TaskExecutorImpl
import dev.ide.lang.kotlin.compile.IncrementalKotlinCompiler
import dev.ide.model.BuildSystemId
import dev.ide.model.LanguageLevel
import dev.ide.model.ModuleId
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.impl.ProjectModel
import dev.ide.testkit.testEnv
import dev.ide.testkit.writeSource
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue
import dev.ide.model.impl.open

/**
 * A `minifyEnabled` release build dexes via the R8 path: the DAG runs `minifyReleaseWithR8` (replacing the
 * dexBuilder→merge tasks) and still produces a signed APK. R8 runs in pass-through here (no keep rules yet),
 * so it acts as the dexer while exercising the real R8 pipeline.
 */
class AndroidMinifyTest {

    @Test
    fun minifiedReleaseBuildsThroughR8() {
        val sdk = assumeAndroidSdk()

        testEnv("android-minify") { env ->
            val dir = env.dir
            val platform = env.platform
            val store = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec))
            ModuleTypeRegistry(platform.extensions).register(AndroidAppModuleType, AndroidSupport.PLUGIN)
            val appType = ModuleTypeRegistry(platform.extensions).resolve("android-app")
            store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
            store.workspace.projects.single().beginModification().apply {
                addModule("app", appType).apply {
                    languageLevel = LanguageLevel.JAVA_17
                    putFacet(
                        AndroidFacet(
                            namespace = "com.example.app", compileSdk = 34, minSdk = 24, targetSdk = 34,
                            buildTypes = listOf(BuildType("release", debuggable = false, minifyEnabled = true)),
                        ),
                    )
                }
                commit()
            }
            dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
            dir.writeSource("app/src/main/res/values/strings.xml", STRINGS)
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", ACTIVITY)

            val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val buildSystem = AndroidBuildSystem.inProcess(sdk, signing)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("release"), BuildGoal.PACKAGE)
            val log = StringBuilder()
            val outcome = runBlocking {
                TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
                    .execute(buildSystem.createBuildGraph(store.workspace.projects.single(), request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
            }
            assertTrue(outcome.succeeded, "minified build failed:\n$log")
            assertTrue(outcome.ranTasks.any { it.value == ":app:minifyReleaseWithR8" }, "R8 minify task must run: ${outcome.ranTasks.map { it.value }}")
            assertTrue(Files.isRegularFile(dir.resolve("app/build/outputs/apk/release/app-release.apk")), "signed release APK missing")
        }
    }

    /**
     * R8's own diagnostics reach the build log. The in-process shrinker now installs a `DiagnosticsHandler`
     * (without one R8 routes them to stderr and a failed shrink surfaces only a generic message). A
     * syntactically invalid keep rule makes R8's proguard parser report an error; we assert the build fails
     * *and* that error line (not just "R8 in-process failed") made it into the log the `r8` task streams.
     */
    @Test
    fun r8DiagnosticsReachTheLog() {
        val sdk = assumeAndroidSdk()

        testEnv("android-r8-diag") { env ->
            val dir = env.dir
            val platform = env.platform
            val store = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec))
            ModuleTypeRegistry(platform.extensions).register(AndroidAppModuleType, AndroidSupport.PLUGIN)
            val appType = ModuleTypeRegistry(platform.extensions).resolve("android-app")
            store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
            store.workspace.projects.single().beginModification().apply {
                addModule("app", appType).apply {
                    languageLevel = LanguageLevel.JAVA_17
                    putFacet(
                        AndroidFacet(
                            namespace = "com.example.app", compileSdk = 34, minSdk = 24, targetSdk = 34,
                            // A bogus directive R8's proguard parser rejects with an error diagnostic.
                            buildTypes = listOf(BuildType("release", debuggable = false, minifyEnabled = true, proguardRules = listOf("-invalidoptionname"))),
                        ),
                    )
                }
                commit()
            }
            dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
            dir.writeSource("app/src/main/res/values/strings.xml", STRINGS)
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", ACTIVITY)

            val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val buildSystem = AndroidBuildSystem.inProcess(sdk, signing)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("release"), BuildGoal.PACKAGE)
            val log = StringBuilder()
            val outcome = runBlocking {
                TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
                    .execute(buildSystem.createBuildGraph(store.workspace.projects.single(), request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
            }
            assertTrue(!outcome.succeeded, "build should fail on the invalid R8 keep rule")
            assertTrue(log.contains("error:"), "R8's error diagnostic must reach the log (handler wired):\n$log")
        }
    }

    /**
     * R8 running out of memory over the whole program does not fail the build: it is run again over the project's
     * own code with the libraries as classpath, and the libraries (here just the generated `R` classes) are dexed
     * without it and packaged as further dex files. The whole-program attempt is faked to fail the way an
     * exhausted heap does; the retry and the library dexing are the real R8 and D8.
     */
    @Test
    fun outOfMemoryFallsBackToShrinkingProjectCodeOnly() {
        val sdk = assumeAndroidSdk()

        testEnv("android-minify-oom") { env ->
            val dir = env.dir
            val platform = env.platform
            val store = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec))
            ModuleTypeRegistry(platform.extensions).register(AndroidAppModuleType, AndroidSupport.PLUGIN)
            val appType = ModuleTypeRegistry(platform.extensions).resolve("android-app")
            store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
            store.workspace.projects.single().beginModification().apply {
                addModule("app", appType).apply {
                    languageLevel = LanguageLevel.JAVA_17
                    putFacet(
                        AndroidFacet(
                            namespace = "com.example.app", compileSdk = 34, minSdk = 24, targetSdk = 34,
                            buildTypes = listOf(BuildType("release", debuggable = false, minifyEnabled = true)),
                        ),
                    )
                }
                commit()
            }
            dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
            dir.writeSource("app/src/main/res/values/strings.xml", STRINGS)
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", ACTIVITY)

            val requests = ArrayList<ShrinkRequest>()
            val real = R8InProcessShrinker()
            val shrinker = object : Shrinker {
                override fun shrink(request: ShrinkRequest): ToolResult {
                    requests.add(request)
                    return if (request.classpath.isEmpty())
                        ToolResult(false, DexDiagnostics.humanize(listOf("java.lang.OutOfMemoryError: Failed to allocate a 24 byte allocation")))
                    else real.shrink(request)
                }
                override fun l8(request: L8Request): ToolResult = real.l8(request)
            }
            val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val buildSystem = AndroidBuildSystem.inProcess(sdk, signing, shrinker = shrinker)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("release"), BuildGoal.PACKAGE)
            val log = StringBuilder()
            val outcome = runBlocking {
                TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
                    .execute(buildSystem.createBuildGraph(store.workspace.projects.single(), request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
            }
            assertTrue(outcome.succeeded, "the build must survive R8 running out of memory:\n$log")
            assertTrue(requests.size == 2, "one whole-program attempt, then one over the project's code: ${requests.size}")
            val retry = requests[1]
            assertTrue(retry.classpath.any { it.fileName.toString() == "R.jar" }, "the R jar is classpath on the retry: ${retry.classpath}")
            assertTrue(retry.programs.none { it in retry.classpath }, "a library is never both program and classpath")
            assertTrue(retry.resources == null, "resources are not shrunk against a partial program")

            val apk = dir.resolve("app/build/outputs/apk/release/app-release.apk")
            assertTrue(Files.isRegularFile(apk), "signed release APK missing")
            val dex = java.util.zip.ZipFile(apk.toFile()).use { zip ->
                zip.entries().asSequence().filter { it.name.matches(Regex("classes\\d*\\.dex")) }
                    .associate { it.name to zip.getInputStream(it).readBytes().toString(Charsets.ISO_8859_1) }
            }
            assertTrue(dex.size >= 2, "the project's dex plus the libraries': ${dex.keys}")
            assertTrue(dex.values.any { "Lcom/example/app/MainActivity;" in it }, "the activity survives the shrink")
            assertTrue(dex.values.any { "Lcom/example/app/R\$string;" in it }, "the R classes are packaged unshrunk: ${dex.keys}")
        }
    }

    /**
     * No program R8 is handed is an archive without entries. With the Kotlin compiler installed, as it is in
     * the IDE, a Java-only module still has a Kotlin output directory, and it holds nothing. That directory
     * used to be jarred all the same: closing the jar's stream throws `ZipException: No entries` on a device
     * (Android 8.1), which failed every minified build there, and a device cannot read such an archive back
     * either. The desktop JVM does both without complaint, so the build passing here proves nothing about it;
     * what R8 is given does.
     */
    @Test
    fun noProgramHandedToR8IsAnArchiveWithoutEntries() {
        val sdk = assumeAndroidSdk()

        testEnv("android-minify-empty-classes") { env ->
            val dir = env.dir
            val platform = env.platform
            val store = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec))
            ModuleTypeRegistry(platform.extensions).register(AndroidAppModuleType, AndroidSupport.PLUGIN)
            val appType = ModuleTypeRegistry(platform.extensions).resolve("android-app")
            store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
            store.workspace.projects.single().beginModification().apply {
                addModule("app", appType).apply {
                    languageLevel = LanguageLevel.JAVA_17
                    putFacet(
                        AndroidFacet(
                            namespace = "com.example.app", compileSdk = 34, minSdk = 24, targetSdk = 34,
                            buildTypes = listOf(BuildType("release", debuggable = false, minifyEnabled = true)),
                        ),
                    )
                }
                commit()
            }
            dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
            dir.writeSource("app/src/main/res/values/strings.xml", STRINGS)
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", ACTIVITY)

            val requests = ArrayList<ShrinkRequest>()
            val real = R8InProcessShrinker()
            val shrinker = object : Shrinker {
                override fun shrink(request: ShrinkRequest): ToolResult {
                    requests.add(request)
                    return real.shrink(request)
                }
                override fun l8(request: L8Request): ToolResult = real.l8(request)
            }
            val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val buildSystem = AndroidBuildSystem.inProcess(sdk, signing, kotlin = IncrementalKotlinCompiler(), shrinker = shrinker)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("release"), BuildGoal.PACKAGE)
            val log = StringBuilder()
            val outcome = runBlocking {
                TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
                    .execute(buildSystem.createBuildGraph(store.workspace.projects.single(), request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
            }
            assertTrue(outcome.succeeded, "minified build failed:\n$log")
            assertTrue(outcome.ranTasks.any { it.value == ":app:compileKotlinRelease" }, "the Kotlin step must be part of the build: ${outcome.ranTasks.map { it.value }}")
            val programs = requests.single().programs
            assertTrue(programs.isNotEmpty(), "R8 must be handed the project's classes")
            val empty = programs.filter { java.util.zip.ZipFile(it.toFile()).use { zip -> zip.size() == 0 } }
            assertTrue(empty.isEmpty(), "archives without entries handed to R8: $empty")
        }
    }

    private companion object {
        val ACTIVITY = """
            package com.example.app;
            import android.app.Activity;
            import android.os.Bundle;
            import android.widget.TextView;
            public class MainActivity extends Activity {
                @Override protected void onCreate(Bundle b) {
                    super.onCreate(b);
                    TextView tv = new TextView(this);
                    tv.setText("minified");
                    setContentView(tv);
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
            <resources><string name="app_name">Min</string></resources>
        """
    }
}
