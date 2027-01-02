package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.UiBuildFeature
import dev.ide.ui.backend.UiBuildFeatures
import dev.ide.ui.backend.UiConfigField
import dev.ide.ui.backend.UiFacetConfig
import dev.ide.ui.backend.UiModuleConfig
import dev.ide.ui.backend.UiModuleFeature
import dev.ide.ui.backend.UiMissingPlatform
import dev.ide.ui.backend.UiSdkPackage
import dev.ide.ui.backend.UiSdkPlatform
import dev.ide.ui.backend.UiModuleRef
import dev.ide.ui.backend.UiModuleTypeOption
import dev.ide.ui.backend.UiRunConfig
import dev.ide.ui.backend.UiSdkOption
import dev.ide.ui.backend.UiSourceSetInfo
import dev.ide.ui.theme.CodeAssistTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test

/**
 * Renders the Modules screen off-screen at a phone viewport and a desktop window, so the adaptive layout (list then
 * detail on a phone, list beside detail on a wide window) can be eyeballed without launching the app, and so the
 * screen is guarded against a runtime layout error. The tab strip is worth watching: M3's `Tab` defaults
 * `unselectedContentColor` to `selectedContentColor`, so a strip that doesn't pass both explicitly paints every
 * tab identically and the selection is invisible.
 */
class ModuleConfigScreenSnapshot {

    private fun roots(set: String) = listOf("assets", "java", "kotlin", "res").map { "/project/app/src/$set/$it" }

    private val androidConfig = UiModuleConfig(
        name = "app",
        typeId = "android-app",
        typeDisplay = "Android Application",
        languageLevel = "JAVA_17",
        languageLevels = listOf("JAVA_8", "JAVA_11", "JAVA_17", "JAVA_21"),
        outputDir = "/project/app/build/classes",
        sourceSets = listOf(
            UiSourceSetInfo("debug", "IMPLEMENTATION", roots("debug")),
            UiSourceSetInfo("main", "IMPLEMENTATION", roots("main")),
            UiSourceSetInfo("release", "IMPLEMENTATION", roots("release")),
        ),
        facets = listOf(
            UiFacetConfig(
                table = "android",
                title = "Android",
                fields = listOf(
                    UiConfigField.Text("namespace", "Namespace", "com.example.playground"),
                    UiConfigField.Text("applicationId", "Application Id", "com.example.playground"),
                    UiConfigField.Number("compileSdk", "Compile Sdk", 36),
                    UiConfigField.Number("minSdk", "Min Sdk", 24),
                    UiConfigField.Number("targetSdk", "Target Sdk", 36),
                    UiConfigField.Text("manifest", "Manifest", "src/main/AndroidManifest.xml"),
                    UiConfigField.Number("versionCode", "Version Code", 12),
                    UiConfigField.Text("versionName", "Version Name", "1.4.0"),
                    UiConfigField.Bool("isApplication", "Is Application", true),
                    UiConfigField.StringList("manifestPlaceholders", "Manifest Placeholders", listOf("mapsKey=AIza-example")),
                    UiConfigField.StringList("buildConfigFields", "Build Config Fields", listOf("String API_URL = \"https://api.example.com\"", "boolean LOGS = true")),
                    UiConfigField.StringList("flavorDimensions", "Flavor Dimensions", listOf("tier")),
                    UiConfigField.TableList(
                        "buildTypes", "Build Types",
                        listOf(
                            listOf(UiConfigField.Text("name", "Name", "debug"), UiConfigField.Bool("debuggable", "Debuggable", true), UiConfigField.Bool("minifyEnabled", "Minify Enabled", false), UiConfigField.Bool("shrinkResources", "Shrink Resources", false), UiConfigField.Text("applicationIdSuffix", "Application Id Suffix", ".debug")),
                            listOf(UiConfigField.Text("name", "Name", "release"), UiConfigField.Bool("debuggable", "Debuggable", false), UiConfigField.Bool("minifyEnabled", "Minify Enabled", true), UiConfigField.Bool("shrinkResources", "Shrink Resources", true), UiConfigField.StringList("proguardFiles", "Proguard Files", listOf("proguard-rules.pro")), UiConfigField.StringList("buildConfigFields", "Build Config Fields", listOf("boolean LOGS = false"))),
                        ),
                    ),
                    UiConfigField.TableList(
                        "productFlavors", "Product Flavors",
                        listOf(
                            listOf(UiConfigField.Text("name", "Name", "free"), UiConfigField.Text("dimension", "Dimension", "tier"), UiConfigField.Text("applicationIdSuffix", "Application Id Suffix", ".free")),
                            listOf(UiConfigField.Text("name", "Name", "paid"), UiConfigField.Text("dimension", "Dimension", "tier")),
                        ),
                    ),
                    UiConfigField.Bool("coreLibraryDesugaringEnabled", "Core Library Desugaring Enabled", false),
                    UiConfigField.Bool("nonTransitiveRClass", "Non Transitive RClass", true),
                    UiConfigField.Bool("viewBinding", "View Binding", true),
                ),
            ),
        ),
        platformSdk = "",
        resolvedSdk = "android-34",
        availableSdks = listOf("android", "android-29", "android-34", "android-36", "android-37").map { UiSdkOption(it, "$it · Android") } +
            UiSdkOption("core-java", "core-java · Java"),
    )

    private val javaConfig = UiModuleConfig(
        name = "cli",
        typeId = "java",
        typeDisplay = "Java Application",
        languageLevel = "JAVA_21",
        languageLevels = listOf("JAVA_8", "JAVA_11", "JAVA_17", "JAVA_21"),
        outputDir = "/project/cli/build/classes",
        sourceSets = listOf(UiSourceSetInfo("main", "IMPLEMENTATION", listOf("/project/cli/src/main/java", "/project/cli/src/main/resources"))),
        facets = emptyList(),
        runConfig = UiRunConfig("", listOf("com.example.cli.Main", "com.example.cli.Tool"), "com.example.cli.Main"),
    )

    /** A Kotlin Multiplatform module: the target card, and features it can still gain. */
    private val kmpConfig = javaConfig.copy(
        name = "shared", typeId = "java-lib", typeDisplay = "Java Library", runConfig = null,
        sourceSets = listOf(UiSourceSetInfo("main", "IMPLEMENTATION", listOf("/project/shared/src/commonMain/kotlin", "/project/shared/src/desktopMain/kotlin"))),
        kmpTargets = listOf("android", "jvm"),
        kmpActiveTarget = "jvm",
        addableFeatures = listOf(
            UiModuleFeature("compose-resources", "Compose resources", ""),
            UiModuleFeature("kotlin-build-config", "BuildConfig (Kotlin)", ""),
        ),
    )

    /** [missingPlatform]: the app module asks for a compileSdk whose platform is not installed but can be downloaded. */
    private inner class FakeBackend(
        private val moduleRefs: List<UiModuleRef> = MODULES,
        private val missingPlatform: Int? = null,
    ) : StubBackend() {
        override fun configurableModules(): List<UiModuleRef> = moduleRefs
        override suspend fun sdkPlatforms(): List<UiSdkPlatform> = listOfNotNull(
            UiSdkPlatform(36, installed = true),
            missingPlatform?.let { level ->
                UiSdkPlatform(
                    level, installed = false,
                    download = UiSdkPackage(
                        "platforms;android-$level", "Android SDK Platform $level", "PLATFORMS", 68L shl 20,
                        installed = false, installable = true, license = "android-sdk-license", licenseAccepted = true,
                    ),
                )
            },
        )
        override fun availableModuleTypes(): List<UiModuleTypeOption> = listOf(
            UiModuleTypeOption("java-lib", "Java Library", listOf("JAVA_11", "JAVA_17", "JAVA_21"), "JAVA_17", emptyList()),
            UiModuleTypeOption("android-lib", "Android Library", listOf("JAVA_11", "JAVA_17"), "JAVA_17", emptyList()),
        )
        override suspend fun getModuleConfig(moduleName: String): UiModuleConfig = when (moduleName) {
            "cli" -> javaConfig
            "shared" -> kmpConfig
            else -> if (missingPlatform == null) androidConfig else androidConfig.copy(missingPlatform = UiMissingPlatform(missingPlatform, 36))
        }
        override suspend fun previewBuildConfig(android: Map<String, Any?>, buildType: String, flavors: List<String>): String =
            "package com.example.playground;\n\npublic final class BuildConfig {\n  public static final boolean DEBUG = Boolean.parseBoolean(\"true\");\n" +
                "  public static final String BUILD_TYPE = \"$buildType\";\n  public static final String FLAVOR = \"${flavors.joinToString()}\";\n" +
                "  public static final String API_URL = \"https://api.example.com\";\n}"
        override suspend fun getBuildFeatures(moduleName: String): UiBuildFeatures? =
            if (moduleName == "cli") null else UiBuildFeatures(moduleName, listOf(UiBuildFeature("viewBinding", "View binding", "Generate binding classes", false)))
    }

    @Test
    fun phoneList() {
        render("modules-phone-list.png", PHONE_W, PHONE_H, FakeBackend(), initialModule = null)
    }

    @Test
    fun phoneEmptyList() {
        render("modules-phone-empty.png", PHONE_W, PHONE_H, FakeBackend(emptyList()), initialModule = null)
    }

    /** An Android module opens on what the app is: identity, Android versions, version. */
    @Test
    fun phoneApp() {
        render("modules-phone-app.png", PHONE_W, PHONE_H, FakeBackend(), initialModule = "app")
    }

    /** A compileSdk with no platform installed: the problem line, and the button that downloads it from here. */
    @Test
    fun phoneAppWithAPlatformToDownload() {
        render("modules-phone-app-platform.png", PHONE_W, PHONE_H, FakeBackend(missingPlatform = 37), initialModule = "app")
    }

    /** Build types, flavors, constants with the generated class, placeholders: tall, to see the whole page. */
    @Test
    fun phoneBuild() {
        render("modules-phone-build.png", PHONE_W, 3600, FakeBackend(), initialModule = "app", tab = ModulesTab.Build)
    }

    /** Tapping a constant opens its sheet: type, name, value, and the line of Java they make. */
    @Test
    fun phoneConstantSheet() {
        render("modules-phone-constant.png", PHONE_W, PHONE_H, FakeBackend(), initialModule = "app", tab = ModulesTab.Build, click = FIRST_BUILD_TYPE_PHONE)
    }

    @Test
    fun phoneCode() {
        render("modules-phone-code.png", PHONE_W, 2800, FakeBackend(), initialModule = "app", tab = ModulesTab.Code)
    }

    /** Search stands in for the header and pages, and finds a setting by a word of its description. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun phoneSearch() {
        val scene = ImageComposeScene(width = PHONE_W, height = PHONE_H, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    ModuleSettingsSearch(
                        tabs = ModulesTab.entries, hasRunConfig = false, gutter = 16.dp,
                        onPick = {}, onClose = {}, modifier = Modifier.fillMaxSize(), initialQuery = "release",
                    )
                }
            }
        }
        try {
            scene.render(); scene.render(100_000_000L)
            File("$OUT_DIR/modules-phone-search.png").apply { parentFile?.mkdirs() }
                .writeBytes(scene.render(300_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        } finally {
            scene.close()
        }
    }

    /**
     * Adding a BuildConfig constant, a frame per step: the card on the Build page, the empty sheet "Add constant"
     * opens, and an existing constant's sheet for what a filled one looks like.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun phoneConstantWalkthrough() {
        fun shot(name: String, click: Offset?) {
            val scene = ImageComposeScene(width = PHONE_W, height = PHONE_H, density = Density(2f)) {
                CodeAssistTheme(dark = true) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        ModuleConfigScreen(FakeBackend(), initialModule = "app", initialTab = ModulesTab.Build, onBack = {})
                    }
                }
            }
            try {
                scene.render()
                for (frame in 1..6) { Thread.sleep(30); scene.render(frame * 25_000_000L) }
                var t = 200_000_000L
                repeat(WALK_SCROLL_STEPS) {
                    scene.sendPointerEvent(PointerEventType.Scroll, Offset(411f, 900f), scrollDelta = Offset(0f, 1f))
                    t += 16_000_000L; scene.render(t)
                }
                for (frame in 1..40) { Thread.sleep(5); t += 16_000_000L; scene.render(t) }
                if (click != null) {
                    scene.sendPointerEvent(PointerEventType.Press, click)
                    scene.sendPointerEvent(PointerEventType.Release, click)
                    for (frame in 1..40) { t += 16_000_000L; scene.render(t) }
                }
                File("$OUT_DIR/$name").apply { parentFile?.mkdirs() }
                    .writeBytes(scene.render(t + 500_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            } finally {
                scene.close()
            }
        }
        shot("buildconfig-1-card.png", null)
        shot("buildconfig-2-add.png", WALK_ADD_CONSTANT)
        shot("buildconfig-3-filled.png", WALK_FIRST_CONSTANT)
    }

    @Test
    fun phoneAdvanced() {
        render("modules-phone-advanced.png", PHONE_W, PHONE_H, FakeBackend(), initialModule = "app", tab = ModulesTab.Advanced)
    }

    /** The New-module dialog carries a parent-directory field and says where the module will land. */
    @Test
    fun phoneNewModuleDialog() {
        render("modules-phone-new.png", PHONE_W, PHONE_H, FakeBackend(emptyList()), initialModule = null, click = NEW_MODULE_PHONE_EMPTY)
    }

    /** A console module has no Android facet: only Settings and Dependencies, plus the Run card. */
    @Test
    fun phoneJavaModule() {
        render("modules-phone-java.png", PHONE_W, PHONE_H, FakeBackend(), initialModule = "cli")
    }

    /** A multiplatform module: which target it builds for, and what it can still gain. */
    @Test
    fun phoneMultiplatformModule() {
        render("modules-phone-kmp.png", PHONE_W, 2400, FakeBackend(MODULES + UiModuleRef("shared", "Java Library")), initialModule = "shared")
    }

    /** Tall enough to show the whole Settings page, facet grid included. */
    @Test
    fun desktopFullSettings() {
        render("modules-desktop-full.png", DESKTOP_W, 3000, FakeBackend(), initialModule = "app", tab = ModulesTab.Build)
    }

    @Test
    fun desktopTwoPane() {
        render("modules-desktop.png", DESKTOP_W, DESKTOP_H, FakeBackend(), initialModule = null)
    }

    /**
     * The pinned save bar must appear the moment anything differs from the loaded config: the whole point of
     * moving it out of the bottom of the scrolling form. Driven by a real click on the "Java 21" segment rather
     * than by poking state, so the dirty check is exercised the way a user reaches it.
     */
    @Test
    fun saveBarAppearsOnEdit() {
        render("modules-desktop-dirty.png", DESKTOP_W, DESKTOP_H, FakeBackend(), initialModule = "app", click = JAVA_21_SEGMENT_DESKTOP, tab = ModulesTab.Code)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun render(name: String, width: Int, height: Int, backend: FakeBackend, initialModule: String?, click: Offset? = null, tab: ModulesTab = ModulesTab.App) {
        val scene = ImageComposeScene(width = width, height = height, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    ModuleConfigScreen(backend, initialModule = initialModule, initialTab = tab, onBack = {})
                }
            }
        }
        try {
            // Several frames with real pauses between them: a page that asks its backend something (the generated
            // class) only has the answer once that coroutine has had a turn.
            scene.render()
            for (frame in 1..6) { Thread.sleep(30); scene.render(frame * 25_000_000L) }
            var t = 300_000_000L
            if (click != null) {
                scene.sendPointerEvent(PointerEventType.Press, click)
                scene.sendPointerEvent(PointerEventType.Release, click)
                // Step the clock so the save bar's slide-in actually runs rather than jumping past it.
                for (frame in 1..30) scene.render(300_000_000L + frame * 16_000_000L)
                t = 800_000_000L
            }
            val img = scene.render(t)
            val png = img.encodeToData(EncodedImageFormat.PNG)!!.bytes
            File("$OUT_DIR/$name").apply { parentFile?.mkdirs() }.writeBytes(png)
            println("wrote snapshot: $OUT_DIR/$name (${png.size} bytes)")
        } finally {
            scene.close()
        }
    }

    private companion object {
        const val WALK_SCROLL_STEPS = 82
        val WALK_ADD_CONSTANT = Offset(230f, 753f)
        val WALK_FIRST_CONSTANT = Offset(400f, 478f)
        const val OUT_DIR = "build/snapshots"
        val MODULES = listOf(
            UiModuleRef("app", "Android Application"),
            UiModuleRef("core", "Android Library"),
            UiModuleRef("cli", "Java Application"),
        )

        /** The empty list's "New module" button on the phone viewport. */
        val NEW_MODULE_PHONE_EMPTY = Offset(411f, 1143f)

        /** The first build type's row on the phone Build page. */
        val FIRST_BUILD_TYPE_PHONE = Offset(400f, 505f)

        /** 411 x 890 dp at 2x: a typical phone. */
        const val PHONE_W = 822
        const val PHONE_H = 1780

        /** 1280 x 800 dp at 2x: a laptop window. */
        const val DESKTOP_W = 2560
        const val DESKTOP_H = 1600

        /** The "Java 21" segment in the desktop render, in scene pixels. */
        val JAVA_21_SEGMENT_DESKTOP = Offset(1460f, 541f)
    }
}
