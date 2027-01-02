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
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.UiProjectTemplate
import dev.ide.ui.backend.UiSdkPackage
import dev.ide.ui.backend.UiTemplateParam
import dev.ide.ui.backend.UiTemplateSection
import dev.ide.ui.theme.CodeAssistTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test

/**
 * Renders the Create-Project configure step off-screen for templates that ask for different things: an
 * Android app (language and API levels), a multiplatform app (two switches with a lot to explain), a plugin
 * (a text field and a choice) and a console app (nothing beyond its name). The render throwing is the
 * failure this guards; the PNGs are for eyeballing.
 */
class CreateProjectScreenSnapshot {

    private fun levels(from: Int) = listOf(
        21 to "5.0", 22 to "5.1", 23 to "6.0", 24 to "7.0", 25 to "7.1", 26 to "8.0", 27 to "8.1", 28 to "9", 29 to "10",
        30 to "11", 31 to "12", 32 to "12L", 33 to "13", 34 to "14", 35 to "15", 36 to "16",
    )
        .filter { it.first >= from }
        .map { (api, release) -> UiTemplateParam.Choice.Option(api.toString(), "API $api · Android $release") }

    private val language = UiTemplateParam.Choice(
        "language", "Language",
        listOf(UiTemplateParam.Choice.Option("java", "Java"), UiTemplateParam.Choice.Option("kotlin", "Kotlin")),
        0, "Language of the starter source files.",
    )
    private val minSdk = UiTemplateParam.Choice("minSdk", "Minimum SDK", levels(21), 5, "Lowest Android version the app supports.")
    private val targetSdk = levels(30).let {
        UiTemplateParam.Choice("targetSdk", "Target SDK", it, it.lastIndex, "The API level the app is built and optimised against.")
    }

    private val templates = listOf(
        UiProjectTemplate(
            "android-app", "Android App", "A native Android application that builds to an installable APK.",
            "Android", "module.android", listOf(language, minSdk, targetSdk),
            sections = listOf(
                UiTemplateSection("Language", "Language of the starter source files.", listOf("language"), withProject = true),
                UiTemplateSection(
                    "Android versions", "Which versions of Android the app runs on and is built for.",
                    listOf("minSdk", "targetSdk"), scale = true,
                ),
            ),
        ),
        UiProjectTemplate(
            "kmp-app", "Multiplatform App", "Shared Compose UI for Android and desktop, with an expect/actual pair.",
            "Kotlin", "kotlin",
            listOf(
                UiTemplateParam.Toggle(
                    "gradle", "Gradle build files", true,
                    "On: a Gradle project that also opens in Android Studio or Fleet. Off: a CodeAssist project " +
                        "(module.toml) with both targets recorded, switchable between Android and desktop here.",
                ),
                UiTemplateParam.Toggle(
                    "ios", "Include iOS", false,
                    "Adds the iOS targets and an iosMain source set, to build with Xcode on a Mac. " +
                        "CodeAssist builds the Android and desktop targets.",
                ),
            ),
            sections = listOf(UiTemplateSection("Build setup", "How the project is built and which targets it has.", listOf("gradle", "ios"))),
        ),
        UiProjectTemplate(
            "ide-plugin", "IDE Plugin", "A plugin that adds a command, a settings page or a panel to CodeAssist.",
            "Plugin", "pkg",
            listOf(
                UiTemplateParam.Text(
                    "pluginId", "Plugin id", "", "com.example.myplugin", "package",
                    "The plugin's identity, used for load order and for enabling or disabling it. " +
                        "Defaults to the package name. Not a display name.",
                ),
                UiTemplateParam.Choice(
                    "contributes", "Contributes",
                    listOf(
                        UiTemplateParam.Choice.Option("both", "Command and settings page"),
                        UiTemplateParam.Choice.Option("command", "A command"),
                        UiTemplateParam.Choice.Option("settings", "A settings page"),
                        UiTemplateParam.Choice.Option("panel", "A tool window panel (Compose UI)"),
                    ),
                    0,
                    "What the generated plugin registers. A command is visible immediately; a settings page " +
                        "appears once a project is open; a panel is a Compose tool window on the editor's side rail.",
                ),
            ),
            sections = listOf(UiTemplateSection("Plugin", "What the plugin is and what it adds to the IDE.", listOf("pluginId", "contributes"))),
        ),
        UiProjectTemplate(
            "java-console", "Java Console App", "A runnable command-line Java application with a main() entry point.",
            "Java", "java", emptyList(),
        ),
    )

    private fun platform(level: Int, release: String, installed: Boolean) = UiTemplateParam.Choice.Option(
        level.toString(), "API $level · Android $release",
        download = if (installed) null else UiSdkPackage(
            path = "platforms;android-$level", displayName = "Android SDK Platform $level", category = "PLATFORMS",
            sizeBytes = 68L shl 20, installed = false, installable = true, license = "android-sdk-license", licenseAccepted = false,
        ),
    )

    /**
     * [platform37Installed]: null for a device that knows no platform past the ones the IDE ships with,
     * otherwise whether Android 17's is installed or still to download. The level is the Target SDK's default
     * here so the render shows it picked without a click.
     */
    private inner class FakeBackend(private val platform37Installed: Boolean? = null) : StubBackend() {
        private fun withPlatforms(parameters: List<UiTemplateParam>): List<UiTemplateParam> {
            val installed = platform37Installed ?: return parameters
            val target = targetSdk.options + platform(37, "17", installed)
            return parameters.map { if (it.key == "targetSdk") targetSdk.copy(options = target, defaultIndex = target.lastIndex) else it }
        }

        override fun projectTemplates(): List<UiProjectTemplate> = templates.map { it.copy(parameters = withPlatforms(it.parameters)) }
        override suspend fun templateParameters(templateId: String): List<UiTemplateParam>? =
            templates.firstOrNull { it.id == templateId }?.let { withPlatforms(it.parameters) }
        override suspend fun sdkLicenseText(id: String): String = "Terms and Conditions\n\nThis is the Android Software Development Kit License Agreement…"
    }

    // ---- the first step ----

    @Test
    fun renderAndroidAppProjectStep() = snapshot("create-1-android-project", "android-app")

    @Test
    fun renderConsoleApp() = snapshot("create-java-console", "java-console")

    @Test
    fun renderMultiplatformProjectStep() = snapshot("create-kmp-1-project", "kmp-app")

    // ---- a section's step ----

    @Test
    fun renderAndroidVersionsStep() = snapshot("create-2-versions", "android-app", clicks = listOf(NEXT))

    @Test
    fun renderMultiplatformBuildStep() = snapshot("create-kmp-2-build", "kmp-app", clicks = listOf(NEXT))

    @Test
    fun renderPluginStep() = snapshot("create-plugin-2-plugin", "ide-plugin", clicks = listOf(NEXT))

    @Test
    fun renderAndroidVersionsOnADesktopWindow() =
        snapshot("create-2-versions-desktop", "android-app", wDp = 1100, hDp = 760, clicks = listOf(Offset(1400f, 1434f)))

    // ---- a platform that is not installed ----

    @Test
    fun renderAPlatformToDownload() = snapshot(
        "create-3-download", "android-app", backend = FakeBackend(platform37Installed = false), clicks = listOf(NEXT),
    )

    /** Create pressed with a platform to download whose license nobody accepted yet. */
    @Test
    fun renderTheLicenseAskedBeforeADownload() = snapshot(
        "create-4-license", "android-app", backend = FakeBackend(platform37Installed = false), clicks = listOf(NEXT, NEXT),
    )

    @Test
    fun renderANewerPlatformThatIsInstalled() = snapshot(
        "create-3-installed", "android-app", backend = FakeBackend(platform37Installed = true), clicks = listOf(NEXT),
    )

    @OptIn(ExperimentalComposeUiApi::class)
    private fun snapshot(
        name: String, templateId: String, wDp: Int = 411, hDp: Int = 890,
        backend: FakeBackend = FakeBackend(), clicks: List<Offset> = emptyList(),
    ) {
        val scene = ImageComposeScene(width = wDp * 2, height = hDp * 2, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    CreateProjectScreen(backend, onCancel = {}, onCreated = {}, initialTemplateId = templateId)
                }
            }
        }
        try {
            scene.render()
            for (frame in 1..20) scene.render(frame * 50_000_000L)
            var frame = 20
            for (click in clicks) {
                scene.sendPointerEvent(PointerEventType.Move, click)
                scene.sendPointerEvent(PointerEventType.Press, click)
                scene.sendPointerEvent(PointerEventType.Release, click)
                repeat(30) { scene.render(++frame * 50_000_000L) }
            }
            val png = scene.render((frame + 10) * 50_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes
            File("$OUT_DIR/$name.png").apply { parentFile?.mkdirs() }.writeBytes(png)
        } finally {
            scene.close()
        }
    }

    private companion object {
        /** The bar's primary button (Next, then Create) on the phone-sized render, in pixels. */
        val NEXT = Offset(600f, 1694f)

        val OUT_DIR: String = File(System.getProperty("java.io.tmpdir"), "codeassist-snapshots").absolutePath
    }
}
