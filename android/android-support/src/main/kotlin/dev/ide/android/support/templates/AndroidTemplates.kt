package dev.ide.android.support.templates

import dev.ide.android.support.AndroidApiLevels
import dev.ide.android.support.AndroidFacet
import dev.ide.model.BuildSystemId
import dev.ide.model.template.ProjectScaffold
import dev.ide.model.template.ProjectTemplate
import dev.ide.model.template.TemplateArgs
import dev.ide.model.template.TemplateCategory
import dev.ide.model.template.TemplateDependency
import dev.ide.model.template.TemplateId
import dev.ide.model.template.TemplateParameter
import dev.ide.model.template.TemplateSection

/** Shared helpers for the built-in Android templates. */
internal object AndroidTemplateSupport {
    fun pkgPath(pkg: String): String = pkg.replace('.', '/')

    private fun options(levels: List<AndroidApiLevels.Level>) =
        levels.map { TemplateParameter.Choice.Option(it.api.toString(), it.label) }

    /** The minSdk picker offered by both Android templates, defaulting to the level new modules use. */
    val minSdkParam = TemplateParameter.Choice(
        key = "minSdk",
        label = "Minimum SDK",
        options = options(AndroidApiLevels.MIN_SDK_LEVELS),
        defaultIndex = AndroidApiLevels.MIN_SDK_LEVELS.indexOfFirst { it.api == AndroidApiLevels.DEFAULT_MIN_SDK },
        help = "Lowest Android version the app supports.",
    )

    /**
     * [minSdkParam] without the levels below [floor] (what a library the template depends on requires), still
     * defaulting to [AndroidApiLevels.DEFAULT_MIN_SDK]. Defaulting to the floor instead made new Compose and
     * Material projects start below 26, where every library is desugared and the dex cache can't be shared
     * between projects or filled from the pre-dexed pack.
     */
    fun minSdkParamFrom(floor: Int): TemplateParameter.Choice {
        val options = minSdkParam.options.filter { it.value.toInt() >= floor }
        val default = options.indexOfFirst { it.value.toInt() == AndroidApiLevels.DEFAULT_MIN_SDK }
        return minSdkParam.copy(options = options, defaultIndex = default.coerceAtLeast(0))
    }

    /** The targetSdk picker: the API level the app is tested/optimised against, newest by default (Play
     *  requires a current target, and an old one opts the app into compatibility behaviour). */
    val targetSdkParam = TemplateParameter.Choice(
        key = AndroidApiLevels.TARGET_SDK_PARAMETER,
        label = "Target SDK",
        options = options(AndroidApiLevels.TARGET_SDK_LEVELS),
        defaultIndex = AndroidApiLevels.TARGET_SDK_LEVELS.lastIndex,
        help = "The API level the app is built and optimised against.",
    )

    /** Source language for the generated starter code. */
    val languageParam = TemplateParameter.Choice(
        key = "language",
        label = "Language",
        options = listOf(
            TemplateParameter.Choice.Option("java", "Java"),
            TemplateParameter.Choice.Option("kotlin", "Kotlin"),
        ),
        defaultIndex = 0,
        help = "Language of the starter source files.",
    )

    /** What every built-in template compiles against: the newest level the IDE ships support for. */
    const val COMPILE_SDK = AndroidApiLevels.LATEST

    /**
     * The compileSdk of a new module that targets [targetSdk]: [COMPILE_SDK], or the target itself when that
     * is newer (a platform the user installed, or picked to download), since a module cannot target a level
     * it does not compile against.
     */
    fun compileSdkFor(targetSdk: Int): Int = maxOf(COMPILE_SDK, targetSdk)

    /** [languageParam], asked on the first step with the project's name: it is part of what the project is. */
    val languageSection = TemplateSection(
        "Language", "Language of the starter source files.", listOf(languageParam.key), withProject = true,
    )

    /** The step for the API levels a template asks for, each a point on the scale of Android versions. */
    val sdkSection = TemplateSection(
        title = "Android versions",
        description = "Which versions of Android the app runs on and is built for.",
        parameters = listOf(minSdkParam.key, targetSdkParam.key),
        scale = true,
    )

    /** The language and the API levels, for a template that asks for both. */
    val sections: List<TemplateSection> = listOf(languageSection, sdkSection)

    /** Google's Material Components for Android — the library behind Material You theming + the FAB/Snackbar. */
    const val MATERIAL_COORDINATE = "com.google.android.material:material:1.14.0"

    /** The lowest minSdk [MATERIAL_COORDINATE] supports (Material 1.14 declares 23). */
    const val MATERIAL_MIN_SDK = 23

    fun isKotlin(args: TemplateArgs): Boolean = args.string("language", "java").equals("kotlin", ignoreCase = true)

    /**
     * The module-relative ProGuard/R8 keep-rules file the `release` build type references by default
     * ([AndroidFacet.DEFAULT_BUILD_TYPES]). Written for new modules so that, when minification is enabled,
     * the entry resolves to a real file instead of being silently skipped. Comments only by default
     * (the bundled `proguard-android-optimize.txt` carries the framework keep rules); add app-specific rules here.
     */
    val PROGUARD_RULES_PRO: String = """
        # Add project-specific ProGuard/R8 keep rules here.
        # These are applied on top of the bundled defaults (proguard-android-optimize.txt) when the
        # build type has minifyEnabled = true.
        #
        # Keep a class that is referenced only by reflection / from XML, e.g.:
        # -keep class com.example.SomeClass { *; }
        #
        # Preserve line numbers for readable crash stack traces, then hide the original file name:
        # -keepattributes SourceFile,LineNumberTable
        # -renamesourcefileattribute SourceFile
    """.trimIndent() + "\n"
}

/**
 * A native Android application: one `app` module (android-app) with an `AndroidFacet`, an editable
 * `AndroidManifest.xml`, `res/` (strings, colors, theme, and an `activity_main` layout), and a
 * `MainActivity` that inflates that layout to show a "Hello, World!" page. A complete, dependency-free
 * starter app that assembles to a signed APK through the existing `AndroidBuildSystem` pipeline.
 */
object AndroidAppTemplate : ProjectTemplate {
    override val id = TemplateId("android-app")
    override val displayName = "Android App"
    override val description = "A native Android application that builds to an installable APK."
    override val category = TemplateCategory.ANDROID
    override val iconId = "module.android"

    override fun parameters(): List<TemplateParameter> = listOf(
        AndroidTemplateSupport.languageParam,
        AndroidTemplateSupport.minSdkParam,
        AndroidTemplateSupport.targetSdkParam,
    )

    override fun sections(): List<TemplateSection> = AndroidTemplateSupport.sections

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val pkg = args.packageName
        val minSdk = args.int("minSdk", 26)
        val targetSdk = args.int("targetSdk", AndroidTemplateSupport.COMPILE_SDK)
        val kotlin = AndroidTemplateSupport.isKotlin(args)
        scaffold.workspace.beginModification().apply {
            addProject(args.name, BuildSystemId.NATIVE, scaffold.rootDir)
            commit()
        }
        scaffold.workspace.projects.first { it.name == args.name }.beginModification().apply {
            // Android module types supply their own (main/debug/release) source sets, so no addSourceSet here.
            addModule("app", scaffold.moduleType("android-app")).apply {
                languageLevel = scaffold.languageLevel
                putFacet(
                    AndroidFacet(
                        nonTransitiveRClass = true,   // AGP 8's default for new projects
                        namespace = pkg,
                        compileSdk = AndroidTemplateSupport.compileSdkFor(targetSdk),
                        minSdk = minSdk,
                        targetSdk = targetSdk,
                    ),
                )
            }
            commit()
        }

        val path = AndroidTemplateSupport.pkgPath(pkg)
        scaffold.writeText("app/proguard-rules.pro", AndroidTemplateSupport.PROGUARD_RULES_PRO)
        scaffold.writeText(
            "app/src/main/AndroidManifest.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg">
                <application
                    android:allowBackup="true"
                    android:icon="@mipmap/ic_launcher"
                    android:label="@string/app_name"
                    android:roundIcon="@mipmap/ic_launcher_round"
                    android:supportsRtl="true"
                    android:theme="@style/Theme.App">
                    <activity android:name=".MainActivity" android:exported="true">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN"/>
                            <category android:name="android.intent.category.LAUNCHER"/>
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
            """,
        )
        scaffold.writeText(
            "app/src/main/res/values/strings.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <string name="app_name">${args.name}</string>
                <string name="hello_world">Hello, World!</string>
            </resources>
            """,
        )
        scaffold.writeText(
            "app/src/main/res/values/colors.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <color name="primary">#FF6200EE</color>
                <color name="on_primary">#FFFFFFFF</color>
                ${AndroidAppAssets.ICON_BACKGROUND_COLOR_XML}
            </resources>
            """,
        )
        scaffold.writeText("app/src/main/res/values/themes.xml", AndroidAppAssets.themesXml)
        scaffold.writeText("app/src/main/res/values-night/themes.xml", AndroidAppAssets.themesNightXml)
        for ((rel, content) in AndroidAppAssets.launcherIconResFiles) {
            scaffold.writeText("app/src/main/res/$rel", content)
        }
        scaffold.writeText(
            "app/src/main/res/layout/activity_main.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                android:layout_width="match_parent"
                android:layout_height="match_parent"
                android:orientation="vertical"
                android:gravity="center">
                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:text="@string/hello_world"
                    android:textSize="24sp"/>
            </LinearLayout>
            """,
        )
        if (kotlin) {
            scaffold.writeText(
                "app/src/main/kotlin/$path/MainActivity.kt",
                """
                package $pkg

                import android.app.Activity
                import android.os.Bundle

                class MainActivity : Activity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        setContentView(R.layout.activity_main)
                    }
                }
                """,
            )
        } else {
            scaffold.writeText(
                "app/src/main/java/$path/MainActivity.java",
                """
                package $pkg;

                import android.app.Activity;
                import android.os.Bundle;

                public class MainActivity extends Activity {
                    @Override
                    protected void onCreate(Bundle savedInstanceState) {
                        super.onCreate(savedInstanceState);
                        setContentView(R.layout.activity_main);
                    }
                }
                """,
            )
        }
    }
}

/**
 * A Material You (Material 3) Android application: one `app` module wired to **Google's Material Components
 * library** ([AndroidTemplateSupport.MATERIAL_COORDINATE], resolved by the host after generation). The app
 * theme extends `Theme.Material3.DynamicColors.DayNight` so it adopts the system **dynamic colour** palette
 * on Android 12+ and a light/dark Material 3 baseline below it, and the starter screen is the canonical
 * **FAB example**: a `CoordinatorLayout` with a `FloatingActionButton` whose tap shows a `Snackbar`. The
 * `MainActivity` extends `AppCompatActivity` (pulled in transitively by Material) so the Material 3 theme
 * resolves. Assembles to a signed APK through the existing `AndroidBuildSystem` pipeline (AAR resources +
 * D8 dexing of the Material/AndroidX closure).
 */
object MaterialYouAppTemplate : ProjectTemplate {
    override val id = TemplateId("android-material-you")
    override val displayName = "Material You App"
    override val description = "A Material 3 app with dynamic colour theming and a Floating Action Button."
    override val category = TemplateCategory.ANDROID
    override val iconId = "module.android"

    override fun parameters(): List<TemplateParameter> = listOf(
        AndroidTemplateSupport.languageParam,
        // Material Components requires minSdk 23; drop the lower options the plain app template offers.
        AndroidTemplateSupport.minSdkParamFrom(AndroidTemplateSupport.MATERIAL_MIN_SDK),
        AndroidTemplateSupport.targetSdkParam,
    )

    override fun sections(): List<TemplateSection> = AndroidTemplateSupport.sections

    override fun dependencies(args: TemplateArgs): List<TemplateDependency> =
        listOf(TemplateDependency(module = "app", coordinate = AndroidTemplateSupport.MATERIAL_COORDINATE))

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val pkg = args.packageName
        val minSdk = args.int("minSdk", AndroidApiLevels.DEFAULT_MIN_SDK)
        val targetSdk = args.int("targetSdk", AndroidTemplateSupport.COMPILE_SDK)
        val kotlin = AndroidTemplateSupport.isKotlin(args)
        scaffold.workspace.beginModification().apply {
            addProject(args.name, BuildSystemId.NATIVE, scaffold.rootDir)
            commit()
        }
        scaffold.workspace.projects.first { it.name == args.name }.beginModification().apply {
            addModule("app", scaffold.moduleType("android-app")).apply {
                languageLevel = scaffold.languageLevel
                putFacet(
                    AndroidFacet(
                        nonTransitiveRClass = true,   // AGP 8's default for new projects
                        namespace = pkg,
                        compileSdk = AndroidTemplateSupport.compileSdkFor(targetSdk),
                        minSdk = minSdk,
                        targetSdk = targetSdk,
                    ),
                )
            }
            commit()
        }

        val path = AndroidTemplateSupport.pkgPath(pkg)
        scaffold.writeText("app/proguard-rules.pro", AndroidTemplateSupport.PROGUARD_RULES_PRO)
        scaffold.writeText(
            "app/src/main/AndroidManifest.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg">
                <application
                    android:allowBackup="true"
                    android:icon="@mipmap/ic_launcher"
                    android:label="@string/app_name"
                    android:roundIcon="@mipmap/ic_launcher_round"
                    android:supportsRtl="true"
                    android:theme="@style/Theme.App">
                    <activity android:name=".MainActivity" android:exported="true">
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN"/>
                            <category android:name="android.intent.category.LAUNCHER"/>
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
            """,
        )
        scaffold.writeText(
            "app/src/main/res/values/strings.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <string name="app_name">${args.name}</string>
                <string name="hello_world">Hello, Material You!</string>
                <string name="fab_description">Add</string>
                <string name="fab_clicked">FAB clicked</string>
            </resources>
            """,
        )
        scaffold.writeText(
            "app/src/main/res/values/colors.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <color name="primary">#FF6750A4</color>
                <color name="on_primary">#FFFFFFFF</color>
                ${AndroidAppAssets.ICON_BACKGROUND_COLOR_XML}
            </resources>
            """,
        )
        // Theme.Material3.DynamicColors.DayNight: dynamic (wallpaper-derived) colour on Android 12+, a
        // Material 3 light/dark baseline below it. No values-night override needed — DayNight handles it.
        scaffold.writeText(
            "app/src/main/res/values/themes.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <style name="Theme.App" parent="Theme.Material3.DynamicColors.DayNight">
                    <item name="colorPrimary">@color/primary</item>
                    <item name="colorOnPrimary">@color/on_primary</item>
                </style>
            </resources>
            """,
        )
        for ((rel, content) in AndroidAppAssets.launcherIconResFiles) {
            scaffold.writeText("app/src/main/res/$rel", content)
        }
        scaffold.writeText(
            "app/src/main/res/layout/activity_main.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <androidx.coordinatorlayout.widget.CoordinatorLayout
                xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:app="http://schemas.android.com/apk/res-auto"
                android:id="@+id/main"
                android:layout_width="match_parent"
                android:layout_height="match_parent">

                <TextView
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:layout_gravity="center"
                    android:text="@string/hello_world"
                    android:textAppearance="?attr/textAppearanceHeadlineSmall"/>

                <com.google.android.material.floatingactionbutton.FloatingActionButton
                    android:id="@+id/fab"
                    android:layout_width="wrap_content"
                    android:layout_height="wrap_content"
                    android:layout_gravity="bottom|end"
                    android:layout_margin="16dp"
                    android:contentDescription="@string/fab_description"
                    android:src="@android:drawable/ic_input_add"/>
            </androidx.coordinatorlayout.widget.CoordinatorLayout>
            """,
        )
        if (kotlin) {
            scaffold.writeText(
                "app/src/main/kotlin/$path/MainActivity.kt",
                """
                package $pkg

                import android.os.Bundle
                import androidx.activity.enableEdgeToEdge
                import androidx.appcompat.app.AppCompatActivity
                import androidx.core.view.ViewCompat
                import androidx.core.view.WindowInsetsCompat
                import com.google.android.material.floatingactionbutton.FloatingActionButton
                import com.google.android.material.snackbar.Snackbar

                class MainActivity : AppCompatActivity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        // Android 15 and later draw the app under the system bars: this picks status bar icons
                        // that stay readable, and the padding keeps the button clear of the navigation bar.
                        enableEdgeToEdge()
                        setContentView(R.layout.activity_main)
                        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
                            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                            v.setPadding(bars.left, 0, bars.right, bars.bottom) // the action bar takes the top
                            insets
                        }
                        findViewById<FloatingActionButton>(R.id.fab).setOnClickListener { view ->
                            Snackbar.make(view, R.string.fab_clicked, Snackbar.LENGTH_SHORT).show()
                        }
                    }
                }
                """,
            )
        } else {
            scaffold.writeText(
                "app/src/main/java/$path/MainActivity.java",
                """
                package $pkg;

                import android.os.Bundle;
                import android.view.View;
                import androidx.activity.EdgeToEdge;
                import androidx.appcompat.app.AppCompatActivity;
                import androidx.core.graphics.Insets;
                import androidx.core.view.ViewCompat;
                import androidx.core.view.WindowInsetsCompat;
                import com.google.android.material.floatingactionbutton.FloatingActionButton;
                import com.google.android.material.snackbar.Snackbar;

                public class MainActivity extends AppCompatActivity {
                    @Override
                    protected void onCreate(Bundle savedInstanceState) {
                        super.onCreate(savedInstanceState);
                        // Android 15 and later draw the app under the system bars: this picks status bar icons
                        // that stay readable, and the padding keeps the button clear of the navigation bar.
                        EdgeToEdge.enable(this);
                        setContentView(R.layout.activity_main);
                        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main), (v, insets) -> {
                            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
                            v.setPadding(bars.left, 0, bars.right, bars.bottom); // the action bar takes the top
                            return insets;
                        });
                        FloatingActionButton fab = findViewById(R.id.fab);
                        fab.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View view) {
                                Snackbar.make(view, R.string.fab_clicked, Snackbar.LENGTH_SHORT).show();
                            }
                        });
                    }
                }
                """,
            )
        }
    }
}

/**
 * A native Android library: one `lib` module (android-lib) with an `AndroidFacet(isApplication=false)`,
 * its own `res/` (merged into a consuming app's R), and a sample class referencing its own `R`.
 */
object AndroidLibraryTemplate : ProjectTemplate {
    override val id = TemplateId("android-library")
    override val displayName = "Android Library"
    override val description = "A reusable Android library module (AAR) with its own resources."
    override val category = TemplateCategory.ANDROID
    override val iconId = "module.android"

    override fun parameters(): List<TemplateParameter> = listOf(
        AndroidTemplateSupport.languageParam,
        AndroidTemplateSupport.minSdkParam,
    )

    override fun sections(): List<TemplateSection> = AndroidTemplateSupport.sections

    override fun generate(scaffold: ProjectScaffold, args: TemplateArgs) {
        val pkg = args.packageName
        val minSdk = args.int("minSdk", 26)
        val kotlin = AndroidTemplateSupport.isKotlin(args)
        scaffold.workspace.beginModification().apply {
            addProject(args.name, BuildSystemId.NATIVE, scaffold.rootDir)
            commit()
        }
        scaffold.workspace.projects.first { it.name == args.name }.beginModification().apply {
            addModule("lib", scaffold.moduleType("android-lib")).apply {
                languageLevel = scaffold.languageLevel
                putFacet(
                    AndroidFacet(
                        nonTransitiveRClass = true,   // AGP 8's default for new projects
                        namespace = pkg,
                        compileSdk = AndroidTemplateSupport.COMPILE_SDK,
                        minSdk = minSdk,
                        isApplication = false,
                    ),
                )
            }
            commit()
        }

        val path = AndroidTemplateSupport.pkgPath(pkg)
        scaffold.writeText("lib/proguard-rules.pro", AndroidTemplateSupport.PROGUARD_RULES_PRO)
        scaffold.writeText(
            "lib/src/main/AndroidManifest.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$pkg" />
            """,
        )
        scaffold.writeText(
            "lib/src/main/res/values/strings.xml",
            """
            <?xml version="1.0" encoding="utf-8"?>
            <resources>
                <string name="lib_title">${args.name}</string>
            </resources>
            """,
        )
        if (kotlin) {
            scaffold.writeText(
                "lib/src/main/kotlin/$path/LibraryText.kt",
                """
                package $pkg

                /** Library code resolving its OWN R (merged into a consuming app's R). */
                object LibraryText {
                    fun titleRes(): Int = R.string.lib_title
                }
                """,
            )
        } else {
            scaffold.writeText(
                "lib/src/main/java/$path/LibraryText.java",
                """
                package $pkg;

                /** Library code resolving its OWN R (merged into a consuming app's R). */
                public final class LibraryText {
                    public static int titleRes() { return R.string.lib_title; }
                }
                """,
            )
        }
    }
}
