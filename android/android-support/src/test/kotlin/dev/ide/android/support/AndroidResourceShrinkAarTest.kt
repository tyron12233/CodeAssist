package dev.ide.android.support

import dev.ide.android.support.tasks.ApkPackaging
import dev.ide.android.support.tools.DebugKeystore
import dev.ide.android.support.tools.R8Subprocess
import dev.ide.build.BuildGoal
import dev.ide.build.BuildRequest
import dev.ide.build.VariantSelector
import dev.ide.build.engine.BuildCache
import dev.ide.build.engine.SimpleTaskContext
import dev.ide.build.engine.TaskExecutorImpl
import dev.ide.lang.jdt.compile.JdtBatchCompiler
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
import dev.ide.testkit.testEnv
import dev.ide.testkit.writeSource
import dev.ide.vfs.local.fileFor
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #1819 as the reporter's project builds it: an app with a non-transitive R, depending on an AAR whose code reads
 * its own resources through its (non-final) R, the way every AndroidX library does. The app's layout reaches the
 * framework only through a view binding's `inflate` (written out here as ViewBinding generates it), and must
 * survive shrinking.
 * SDK-gated.
 */
class AndroidResourceShrinkAarTest {

    /** The AAR as the resolver leaves it on a phone: exploded, without its `R.txt`. */
    @Test
    fun bindingLayoutSurvivesNextToAnAarWithoutItsSymbolTable() = build(withRTxt = false, forked = false)

    @Test
    fun bindingLayoutSurvivesNextToAnAarWithItsSymbolTable() = build(withRTxt = true, forked = false)

    /**
     * R8 in its own process, as a phone runs it (`ForkedR8Shrinker`) and the CLI does: R8's command line turns on
     * its optimized resource shrinking for `--android-resources`, which traces resources only through reads of R
     * fields, so an id the compiler inlined from a final R counted for nothing and the layout was removed. The
     * in-process R8 above does not, which is why those pass either way.
     */
    @Test
    fun bindingLayoutSurvivesWhenR8RunsInItsOwnProcess() = build(withRTxt = false, forked = true)

    private fun build(withRTxt: Boolean, forked: Boolean) {
        val sdk = assumeAndroidSdk()

        testEnv("android-shrink-aar") { env ->
            val dir = env.dir
            val platform = env.platform
            val exploded = explodeAar(dir.resolve("exploded/widgets-1.0-exploded"), sdk.androidJar, withRTxt)

            val store = ProjectModel.open(dir, platform, FacetCodecRegistry().register(AndroidFacetCodec))
            ModuleTypeRegistry(platform.extensions).register(AndroidAppModuleType, AndroidSupport.PLUGIN)
            val appType = ModuleTypeRegistry(platform.extensions).resolve("android-app")
            store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
            store.workspace.libraryTable.create("widgets").apply {
                kind = LibraryKind.AAR; addClassesRoot(store.vfs.fileFor(exploded)); commit()
            }
            store.workspace.projects.single().beginModification().apply {
                addModule("app", appType).apply {
                    languageLevel = LanguageLevel.JAVA_17
                    putFacet(
                        AndroidFacet(
                            namespace = "com.example.app", compileSdk = 34, minSdk = 24, targetSdk = 34,
                            nonTransitiveRClass = true,
                            buildTypes = listOf(
                                BuildType("release", debuggable = false, minifyEnabled = true, shrinkResources = true),
                            ),
                        ),
                    )
                    addDependency(LibraryDependency(LibraryRef("widgets"), DependencyScope.IMPLEMENTATION))
                }
                commit()
            }
            dir.writeSource("app/src/main/AndroidManifest.xml", MANIFEST)
            dir.writeSource("app/src/main/res/values/strings.xml", STRINGS)
            dir.writeSource("app/src/main/res/layout/activity_main.xml", LAYOUT)
            dir.writeSource("app/src/main/res/layout/unused_screen.xml", UNUSED_LAYOUT)
            dir.writeSource("app/src/main/java/com/example/app/MainActivity.java", ACTIVITY)
            dir.writeSource("app/src/main/java/com/example/app/databinding/ActivityMainBinding.java", BINDING)

            val signing = DebugKeystore.getOrCreate(dir.resolve(".keystore/debug.ks"), sdk.keytool)
            val buildSystem = AndroidBuildSystem.inProcess(sdk, signing, shrinker = if (forked) forkedR8() else null)
            val request = BuildRequest(listOf(ModuleId("app")), VariantSelector("release"), BuildGoal.PACKAGE)
            val log = StringBuilder()
            val outcome = runBlocking {
                TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
                    .execute(buildSystem.createBuildGraph(store.workspace.projects.single(), request), SimpleTaskContext(log = { log.appendLine(it) }), 2)
            }
            assertTrue(outcome.succeeded, "shrinkResources build failed:\n$log")
            val apk = dir.resolve("app/build/outputs/apk/release/app-release.apk")
            val table = resourceTable(sdk.aapt2, apk)
            assertTrue("layout/activity_main" in table, "the binding's layout must survive shrinking:\n$table\n$log")
            assertTrue("string/widgets_label" in table, "the string the library reads must survive:\n$table")
            assertFalse("layout/unused_screen" in table, "an unreferenced layout must still be shrunk away:\n$table")
            // Kotlin compiles against aapt2's R.java rather than R.jar, so that source must not hold constants either.
            val rJava = Files.walk(dir.resolve("app/build")).use { w ->
                w.filter { it.fileName.toString() == "R.java" && it.toString().replace('\\', '/').endsWith("com/example/app/R.java") }.findFirst().get()
            }
            val rText = Files.readString(rJava)
            assertTrue("public static int activity_main" in rText, "a shrinking variant's R.java must have non-final ids:\n$rText")
        }
    }

    /**
     * An exploded AAR whose classes read their own string through a non-final R, compiled against a stub R that is
     * NOT in classes.jar (an AAR never ships its R; the app's build generates it).
     */
    private fun explodeAar(dir: Path, androidJar: Path, withRTxt: Boolean): Path {
        dir.resolve("src").writeSource("io/example/widgets/Label.java", AAR_LABEL)
        dir.resolve("stub").writeSource("io/example/widgets/R.java", AAR_STUB_R)
        val stub = JdtBatchCompiler.compile(listOf(dir.resolve("stub/io/example/widgets/R.java")), listOf(androidJar), dir.resolve("stub-classes"), "17")
        check(stub.success) { "stub R compile failed: ${stub.messages}" }
        val r = JdtBatchCompiler.compile(listOf(dir.resolve("src/io/example/widgets/Label.java")),
            listOf(androidJar, dir.resolve("stub-classes")), dir.resolve("classes"), "17")
        check(r.success) { "AAR class compile failed: ${r.messages}" }
        val classesJar = dir.resolve("classes.jar")
        ApkPackaging.jarClasses(dir.resolve("classes"), classesJar)
        dir.writeSource("res/values/strings.xml", AAR_STRINGS)
        dir.writeSource("res/layout/widgets_row.xml", AAR_LAYOUT)
        dir.writeSource("AndroidManifest.xml", AAR_MANIFEST)
        if (withRTxt) Files.writeString(dir.resolve("R.txt"), "int layout widgets_row 0x0\nint string widgets_label 0x0\n")
        Files.writeString(dir.resolve(".extracted"), "")
        return classesJar
    }

    /** The R8 this build bundles, run as its command line in a fresh JVM. */
    private fun forkedR8(): R8Subprocess {
        val r8 = Path.of(com.android.tools.r8.R8::class.java.protectionDomain.codeSource.location.toURI())
        return R8Subprocess(listOf(r8), Path.of(System.getProperty("java.home"), "bin", "java"))
    }

    private fun resourceTable(aapt2: Path, apk: Path): String {
        val p = ProcessBuilder(aapt2.toString(), "dump", "resources", apk.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        return out
    }

    private companion object {
        val AAR_LABEL = """
            package io.example.widgets;
            public final class Label {
                public static String of(android.content.Context c) { return c.getString(R.string.widgets_label); }
            }
        """
        val AAR_STUB_R = """
            package io.example.widgets;
            public final class R {
                public static final class string { public static int widgets_label = 0; }
                public static final class layout { public static int widgets_row = 0; }
            }
        """
        val AAR_STRINGS = """
            <?xml version="1.0" encoding="utf-8"?>
            <resources><string name="widgets_label">Widgets</string></resources>
        """
        val AAR_LAYOUT = """
            <?xml version="1.0" encoding="utf-8"?>
            <TextView xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="wrap_content" android:layout_height="wrap_content"/>
        """
        val AAR_MANIFEST = """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="io.example.widgets">
                <application/>
            </manifest>
        """
        val ACTIVITY = """
            package com.example.app;
            import android.app.Activity;
            import android.os.Bundle;
            import com.example.app.databinding.ActivityMainBinding;
            public class MainActivity extends Activity {
                @Override protected void onCreate(Bundle b) {
                    super.onCreate(b);
                    ActivityMainBinding binding = ActivityMainBinding.inflate(getLayoutInflater());
                    setContentView(binding.getRoot());
                    binding.title.setText(io.example.widgets.Label.of(this));
                }
            }
        """
        // What ViewBinding generates for activity_main, minus the androidx.viewbinding interface.
        val BINDING = """
            package com.example.app.databinding;
            import android.view.LayoutInflater;
            import android.view.View;
            import android.view.ViewGroup;
            import android.widget.LinearLayout;
            import android.widget.TextView;
            import com.example.app.R;
            public final class ActivityMainBinding {
                private final LinearLayout rootView;
                public final TextView title;
                private ActivityMainBinding(LinearLayout rootView, TextView title) { this.rootView = rootView; this.title = title; }
                public LinearLayout getRoot() { return rootView; }
                public static ActivityMainBinding inflate(LayoutInflater inflater) { return inflate(inflater, null, false); }
                public static ActivityMainBinding inflate(LayoutInflater inflater, ViewGroup parent, boolean attachToParent) {
                    View root = inflater.inflate(R.layout.activity_main, parent, false);
                    if (attachToParent) parent.addView(root);
                    return bind(root);
                }
                public static ActivityMainBinding bind(View rootView) {
                    TextView title = rootView.findViewById(R.id.title);
                    if (title == null) throw new NullPointerException("Missing required view: title");
                    return new ActivityMainBinding((LinearLayout) rootView, title);
                }
            }
        """
        val LAYOUT = """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent" android:layout_height="match_parent">
                <TextView android:id="@+id/title" android:layout_width="wrap_content" android:layout_height="wrap_content"/>
            </LinearLayout>
        """
        val UNUSED_LAYOUT = """
            <?xml version="1.0" encoding="utf-8"?>
            <FrameLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent" android:layout_height="match_parent"/>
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
