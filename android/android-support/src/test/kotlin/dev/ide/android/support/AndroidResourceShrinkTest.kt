package dev.ide.android.support

import dev.ide.android.support.tools.DebugKeystore
import dev.ide.build.BuildGoal
import dev.ide.build.BuildRequest
import dev.ide.build.VariantSelector
import dev.ide.build.engine.BuildCache
import dev.ide.build.engine.SimpleTaskContext
import dev.ide.build.engine.TaskExecutorImpl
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
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import dev.ide.model.impl.open

/**
 * `shrinkResources` drops resources unreachable from the (shrunken) code. A referenced raw resource must
 * survive with its content; an unreferenced one must be stripped from the APK. The build links proto
 * resources, R8 shrinks them in-process, and the result is converted back to binary for packaging.
 * SDK-gated.
 */
class AndroidResourceShrinkTest {

    @Test
    fun unusedResourceIsStrippedAndUsedOneSurvives() {
        val sdk = assumeAndroidSdk()

        testEnv("android-shrink-res") { env ->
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
                            buildTypes = listOf(
                                BuildType("release", debuggable = false, minifyEnabled = true, shrinkResources = true),
                            ),
                        ),
                    )
                }
                commit()
            }
            dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
            dir.writeSource("app/src/main/res/values/strings.xml", STRINGS)
            // Two raw file resources with unique content markers; only the used one is referenced from code.
            dir.writeSource("app/src/main/res/raw/used_blob.txt", "USED_MARKER_${MARKER}_padding_${"u".repeat(2000)}")
            dir.writeSource("app/src/main/res/raw/unused_blob.txt", "UNUSED_MARKER_${MARKER}_padding_${"x".repeat(2000)}")
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", ACTIVITY)

            val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val buildSystem = AndroidBuildSystem.inProcess(sdk, signing)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("release"), BuildGoal.PACKAGE)
            val log = StringBuilder()
            val outcome = runBlocking {
                TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
                    .execute(buildSystem.createBuildGraph(store.workspace.projects.single(), request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
            }
            assertTrue(outcome.succeeded, "shrinkResources build failed:\n$log")
            assertTrue(outcome.ranTasks.any { it.value == ":app:shrinkResourcesRelease" },
                "the resource-shrink/convert task must run: ${outcome.ranTasks.map { it.value }}")

            val apk = dir.resolve("app/build/outputs/apk/release/app-release.apk")
            assertTrue(Files.isRegularFile(apk), "signed release APK missing")
            // R8 emitted shrunk proto resources (converted back to binary for packaging).
            assertTrue(Files.isRegularFile(dir.resolve("app/build/intermediates/android/release/resources-proto-shrunk.ap_")),
                "R8 must emit shrunk proto resources")

            assertTrue(apkContainsBytes(apk, "USED_MARKER_$MARKER"), "the referenced raw resource must survive")
            assertFalse(apkContainsBytes(apk, "UNUSED_MARKER_$MARKER"), "the unreferenced raw resource must be shrunk away")
        }
    }

    /**
     * The app's own layout, passed to the framework the way `setContentView` and ViewBinding's `inflate` do,
     * must survive (#1819). With a final `R`
     * the id is a literal in the binding class, which R8's optimized resource shrinker does not map back to the
     * layout, so the layout was stripped and the app crashed in `setContentView`.
     */
    @Test
    fun layoutSetAsContentViewSurvives() {
        val sdk = assumeAndroidSdk()

        testEnv("android-shrink-layout") { env ->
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
                            buildTypes = listOf(
                                BuildType("release", debuggable = false, minifyEnabled = true, shrinkResources = true),
                            ),
                        ),
                    )
                }
                commit()
            }
            dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
            dir.writeSource("app/src/main/res/values/strings.xml", STRINGS)
            dir.writeSource("app/src/main/res/layout/activity_main.xml", LAYOUT)
            dir.writeSource("app/src/main/res/layout/unused_screen.xml", UNUSED_LAYOUT)
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", BINDING_ACTIVITY)

            val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val buildSystem = AndroidBuildSystem.inProcess(sdk, signing)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("release"), BuildGoal.PACKAGE)
            val log = StringBuilder()
            val outcome = runBlocking {
                TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
                    .execute(buildSystem.createBuildGraph(store.workspace.projects.single(), request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
            }
            assertTrue(outcome.succeeded, "shrinkResources build failed:\n$log")
            val apk = dir.resolve("app/build/outputs/apk/release/app-release.apk")
            // The resource TABLE is what the crash reads (`Resources${'$'}NotFoundException` for an id), so check the
            // entry there, not just that a file or its bytes are somewhere in the APK.
            val table = resourceTable(sdk.aapt2, apk)
            assertTrue("layout/activity_main" in table,
                "the layout set as the content view must survive shrinking:\n$table\n$log")
            assertFalse("layout/unused_screen" in table, "an unreferenced layout must still be shrunk away:\n$table")
        }
    }

    /**
     * The same, with a library module whose own code reads its own `R` field. Library code is compiled against a
     * non-final `R`, so it reads the field at run time, and R8 then has `R` classes to model resources from; the
     * app's layout, referenced only by an inlined final id, must still count as used (#1819).
     */
    @Test
    fun appLayoutSurvivesNextToALibraryReadingItsOwnR() {
        val sdk = assumeAndroidSdk()

        testEnv("android-shrink-layout-lib") { env ->
            val dir = env.dir
            val platform = env.platform
            val store = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec))
            val types = ModuleTypeRegistry(platform.extensions)
            AndroidSupport.register(types, FacetCodecRegistry())
            store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
            store.workspace.projects.single().beginModification().apply {
                addModule("base", types.resolve("android-lib")).apply {
                    languageLevel = LanguageLevel.JAVA_17
                    putFacet(AndroidFacet(namespace = "com.example.base", compileSdk = 34, minSdk = 24, isApplication = false))
                }
                addModule("app", types.resolve("android-app")).apply {
                    languageLevel = LanguageLevel.JAVA_17
                    putFacet(
                        AndroidFacet(
                            namespace = "com.example.app", compileSdk = 34, minSdk = 24, targetSdk = 34,
                            buildTypes = listOf(
                                BuildType("release", debuggable = false, minifyEnabled = true, shrinkResources = true),
                            ),
                        ),
                    )
                    addDependency(dev.ide.model.ModuleDependency(ModuleId("base"), dev.ide.model.DependencyScope.IMPLEMENTATION))
                }
                commit()
            }
            dir.writeSource("base/src/main/res/values/strings.xml", BASE_STRINGS)
            dir.writeSource("base/src/main/java/com/example/base/BaseText.java", BASE_TEXT)
            dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
            dir.writeSource("app/src/main/res/values/strings.xml", STRINGS)
            dir.writeSource("app/src/main/res/layout/activity_main.xml", LAYOUT)
            dir.writeSource("app/src/main/res/layout/unused_screen.xml", UNUSED_LAYOUT)
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", LIB_ACTIVITY)

            val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val buildSystem = AndroidBuildSystem.inProcess(sdk, signing)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("release"), BuildGoal.PACKAGE)
            val log = StringBuilder()
            val outcome = runBlocking {
                TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
                    .execute(buildSystem.createBuildGraph(store.workspace.projects.single(), request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
            }
            assertTrue(outcome.succeeded, "shrinkResources build failed:\n$log")
            val apk = dir.resolve("app/build/outputs/apk/release/app-release.apk")
            val table = resourceTable(sdk.aapt2, apk)
            assertTrue("layout/activity_main" in table,
                "the app's layout must survive next to a library reading its own R:\n$table\n$log")
            assertTrue("string/base_greeting" in table, "the string the library reads must survive:\n$table")
            assertFalse("layout/unused_screen" in table, "an unreferenced layout must still be shrunk away:\n$table")
        }
    }

    /** `aapt2 dump resources`: the APK's resource table as text, one `type/name` per entry. */
    private fun resourceTable(aapt2: Path, apk: Path): String {
        val p = ProcessBuilder(aapt2.toString(), "dump", "resources", apk.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out
    }

    /** Search every (decompressed) APK entry for [marker]; covers a resource whether stored or deflated. */
    private fun apkContainsBytes(apk: Path, marker: String): Boolean {
        val needle = marker.toByteArray(Charsets.UTF_8)
        ZipFile(apk.toFile()).use { zf ->
            val e = zf.entries()
            while (e.hasMoreElements()) {
                val bytes = zf.getInputStream(e.nextElement()).use { it.readBytes() }
                outer@ for (i in 0..bytes.size - needle.size) {
                    for (j in needle.indices) if (bytes[i + j] != needle[j]) continue@outer
                    return true
                }
            }
        }
        return false
    }

    private companion object {
        const val MARKER = "deadbeefcafe"
        // MainActivity references R.raw.used_blob (an inlined int the resource shrinker maps back to the resource).
        // Open the raw resource through the real API: this feeds R.raw.used_blob (the resource id) into
        // openRawResource(int) as a live argument, so the id survives in the dex and R8's resource shrinker
        // marks it reachable. (A bare `int x = R.raw.used_blob` is constant-folded away and looks unused.)
        val ACTIVITY = """
            package com.example.app;
            import android.app.Activity;
            import android.os.Bundle;
            public class MainActivity extends Activity {
                @Override protected void onCreate(Bundle b) {
                    super.onCreate(b);
                    try { getResources().openRawResource(R.raw.used_blob).close(); } catch (Exception e) {}
                }
            }
        """
        // What a ViewBinding `inflate` compiles to as well: the layout id passed straight to the framework.
        val BINDING_ACTIVITY = """
            package com.example.app;
            import android.app.Activity;
            import android.os.Bundle;
            public class MainActivity extends Activity {
                @Override protected void onCreate(Bundle b) {
                    super.onCreate(b);
                    setContentView(R.layout.activity_main);
                }
            }
        """
        val LAYOUT = """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent" android:layout_height="match_parent" android:tag="LAYOUT_MARKER_$MARKER">
                <TextView android:id="@+id/title" android:layout_width="wrap_content" android:layout_height="wrap_content"/>
            </LinearLayout>
        """
        val UNUSED_LAYOUT = """
            <?xml version="1.0" encoding="utf-8"?>
            <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent" android:layout_height="match_parent" android:tag="UNUSED_LAYOUT_$MARKER"/>
        """
        val LIB_ACTIVITY = """
            package com.example.app;
            import android.app.Activity;
            import android.os.Bundle;
            public class MainActivity extends Activity {
                @Override protected void onCreate(Bundle b) {
                    super.onCreate(b);
                    setContentView(R.layout.activity_main);
                    setTitle(com.example.base.BaseText.greeting(this));
                }
            }
        """
        val BASE_TEXT = """
            package com.example.base;
            public final class BaseText {
                public static String greeting(android.content.Context c) { return c.getString(R.string.base_greeting); }
            }
        """
        val BASE_STRINGS = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources><string name="base_greeting">Hello from base</string></resources>
        """
        val MANIFEST = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.app">
                <application android:label="@string/app_name"><activity android:name=".MainActivity" android:exported="true"/></application>
            </manifest>
        """
        val STRINGS = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources><string name="app_name">Shrink</string></resources>
        """
    }
}
