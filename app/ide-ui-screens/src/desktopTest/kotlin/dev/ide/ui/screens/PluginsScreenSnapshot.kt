package dev.ide.ui.screens

import dev.ide.ui.backend.UiPluginLeftover
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiPluginChange
import dev.ide.ui.backend.UiPluginChangeKind
import dev.ide.ui.backend.UiPluginApp
import dev.ide.ui.backend.UiPluginDownload
import dev.ide.ui.backend.UiPluginDownloads
import dev.ide.ui.backend.UiPluginInfo
import dev.ide.ui.theme.CodeAssistTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test

/**
 * Renders [PluginsScreen] off-screen to a PNG so its layout (the Get plugins / Installed / Built-in tab strip
 * with its counts, the download cards, a plugin's page, essential "Required" pills vs switches, the dependency line, versions, an installed plugin's origin
 * load failure, and a plugin whose manifest could not be read at all, which gets a reason and no switch) can
 * be eyeballed without launching the app; also guards that it renders without a runtime
 * layout error. The Installed tab is reached by a real click on the tab, so the switch is exercised the way a
 * user reaches it rather than by poking state. A separate case renders the restart hint: the plugin changes
 * waiting to be applied, named, with the Restart button a host that can restart itself provides.
 */
class PluginsScreenSnapshot {

    private class FakeBackend : StubBackend() {
        override fun pluginCatalog(): List<UiPluginInfo> = listOf(
            UiPluginInfo("platform", "Platform", "1.0.0", "Core file-icon classifier and base file-type mappings.", essential = true, enabled = true),
            UiPluginInfo("jdt-language", "Java Language", "1.0.0", "Java editing via the Eclipse JDT backend; also the resolution fallback.", essential = true, enabled = true),
            UiPluginInfo("ide-core-services", "IDE Core Services", "1.0.0", "The engine's scoped services (analyzers, build, module, search).", essential = true, enabled = true),
            UiPluginInfo("android-support", "Android Support", "1.0.0", "Android module types, facets, variants, and the APK pipeline.", essential = false, enabled = true),
            UiPluginInfo("kotlin-language", "Kotlin Language", "1.0.0", "Kotlin editor support (parse, completion, analysis).", essential = false, enabled = true, dependsOn = listOf("jdt-language")),
            UiPluginInfo("kotlin-analysis", "Kotlin Analysis", "1.0.0", "Kotlin diagnostics and code actions.", essential = false, enabled = true, dependsOn = listOf("kotlin-language")),
            UiPluginInfo("samples", "Sample Projects", "1.0.0", "Bundled sample projects in the Create gallery.", essential = false, enabled = false),
            UiPluginInfo(
                "dev.codeassist.ndk", "NDK (C/C++)", "1.3.0",
                "Compiles C and C++ on the device with a bundled clang and lld for Android arm64.",
                essential = false, enabled = true, builtIn = false, origin = "dev.codeassist.ndk",
                capabilities = listOf("ui.action", "ui.editorLanguage", "lang.backend", "build.task", "fs.read", "fs.write"),
                signature = "b".repeat(64), minHostVersion = "3.21.0", apiVersion = 4,
                app = UiPluginApp(
                    packageName = "dev.codeassist.ndk", appVersion = "1.3.0",
                    firstInstalledAt = System.currentTimeMillis() - 9 * 86_400_000L,
                    lastUpdatedAt = System.currentTimeMillis() - 2 * 86_400_000L,
                    sizeBytes = 47_354_399, signedLikeIde = true, installer = null,
                ),
            ),
            UiPluginInfo(
                "com.example.stale", "Stale Plugin", "0.9.0", "Built against an older plugin API.",
                essential = false, enabled = true, builtIn = false, origin = "com.example.stale",
                error = "built for plugin API 0, this version of the IDE loads API 1",
            ),
            UiPluginInfo(
                "com.example.pending", "Pending Plugin", "1.0.0", "Found on the device, not yet allowed to run.",
                essential = false, enabled = false, builtIn = false, origin = "com.example.pending",
                needsConsent = true, capabilities = listOf("ui.action", "fs.read"),
                signature = "a".repeat(64),
            ),
            UiPluginInfo(
                "com.example.broken", "Broken Plugin", "", "",
                essential = false, enabled = false, builtIn = false, origin = "com.example.broken",
                error = "plugin id 'com.Example.Broken' must be lowercase letters, digits, '.', '-' or '_'",
                togglable = false,
            ),
        )
    }

    /** The download tab: one plugin installed with an update waiting, one too new for this IDE, one not installed. */
    private class DownloadsBackend : StubBackend() {
        override fun pluginCatalog(): List<UiPluginInfo> = FakeBackend().pluginCatalog()
        override suspend fun pluginDownloads(): UiPluginDownloads = UiPluginDownloads(
            listOf(
                UiPluginDownload(
                    "dev.codeassist.ndk", "NDK (C/C++)", "C and C++ on your phone, with clang and lld built in.",
                    "Compiles C and C++ on the device with a bundled clang and lld for Android arm64: fast completion and errors, semantic highlighting, Run for console programs, JNI checks and templates.",
                    "CodeAssist", "1.4.0", 47_354_399, "https://example.com/ndk.apk", "https://example.com/release",
                    listOf("ui.action", "ui.editorLanguage", "lang.backend", "build.task", "fs.read", "fs.write"), "C/C++",
                    installedVersion = "1.3.0", updateAvailable = true,
                ),
                UiPluginDownload(
                    "dev.codeassist.dart", "Dart & Flutter", "Dart and Flutter apps, with hot reload and live previews.",
                    "Dart on the device, with a bundled Dart SDK and Flutter for Android arm64.",
                    "CodeAssist", "0.1.0", 82_333_586, "https://example.com/dart.apk", "https://example.com/release",
                    listOf("lang.server", "model.moduleType", "build.runTask", "ui.editorPreview", "fs.read", "net"), "Dart · Flutter",
                    needsHost = "3.40.0",
                ),
            ),
        )
    }

    /** Two installed plugins: one with an update and a newer version this IDE is too old for, one only the latter. */
    private class UpdatesBackend : StubBackend() {
        override fun pluginCatalog(): List<UiPluginInfo> = listOf(
            UiPluginInfo(
                "dev.codeassist.python", "Python", "1.0.0", "Python on the device, with completion, checks and pip.",
                essential = false, enabled = true, builtIn = false, origin = "dev.codeassist.python",
            ),
            UiPluginInfo(
                "dev.codeassist.dart", "Dart & Flutter", "0.5.0", "Dart and Flutter apps, with hot reload and live previews.",
                essential = false, enabled = true, builtIn = false, origin = "dev.codeassist.dart",
            ),
        )
        override val knownPluginDownloads = kotlinx.coroutines.flow.MutableStateFlow(
            listOf(
                UiPluginDownload(
                    "dev.codeassist.python", "Python", "", "", "CodeAssist", "1.1.0", 40_000_000, "https://example.com/py.apk",
                    "https://example.com/release", emptyList(), "Python", installedVersion = "1.0.0", updateAvailable = true,
                    whatsNew = "Highlighting tells classes, functions and parameters apart\nReformat code formats with Black\nCheck types runs mypy",
                    newerVersion = "1.2.0", newerNeedsHost = "3.60.0",
                ),
                UiPluginDownload(
                    "dev.codeassist.dart", "Dart & Flutter", "", "", "CodeAssist", "0.5.0", null, "https://example.com/dart.apk",
                    null, emptyList(), "Dart", installedVersion = "0.5.0", newerVersion = "0.6.0", newerNeedsHost = "3.60.0",
                ),
            ),
        )
        override suspend fun pluginDownloads() = UiPluginDownloads(knownPluginDownloads.value)
    }

    /** A plugin app updated on the device and a plugin turned off, both waiting for a restart. */
    private class WaitingBackend : StubBackend() {
        private val delegate = FakeBackend()

        override fun pluginCatalog(): List<UiPluginInfo> = delegate.pluginCatalog()

        override fun pendingPluginChanges(): List<UiPluginChange> = listOf(
            UiPluginChange("Hello", UiPluginChangeKind.UPDATED),
            UiPluginChange("Sample Projects", UiPluginChangeKind.DISABLED),
        )

        override fun canRestartApplication(): Boolean = true
    }

    /** Two plugins uninstalled from Android's settings left their data behind; one was seen installed before. */
    private class LeftoversBackend : StubBackend() {
        override fun pluginCatalog(): List<UiPluginInfo> = NoInstalledBackend().pluginCatalog() + FakeBackend().pluginCatalog().filterNot { it.builtIn }.take(1)
        override suspend fun pluginLeftovers(): List<UiPluginLeftover> = listOf(
            UiPluginLeftover("dev.codeassist.dart", "Dart & Flutter", 300_000_000L),
            UiPluginLeftover("kz.codingOnTheMoon.dartpluginv1", null, 17_400_000L),
        )
    }

    /** Dart installed without the NDK plugin it works with, and a plugin whose required one is missing. */
    private class UsesBackend : StubBackend() {
        override fun pluginCatalog(): List<UiPluginInfo> = listOf(
            UiPluginInfo(
                "dev.codeassist.dart", "Dart & Flutter", "0.3.0", "Dart and Flutter apps, with hot reload and live previews.",
                essential = false, enabled = true, builtIn = false, origin = "dev.codeassist.dart",
                optionalDependsOn = listOf("dev.codeassist.ndk"), missingOptional = listOf("dev.codeassist.ndk"),
            ),
            UiPluginInfo(
                "com.example.addon", "Addon", "1.0.0", "Extends another plugin.",
                essential = false, enabled = true, builtIn = false, origin = "com.example.addon",
                dependsOn = listOf("com.example.base"), missingRequired = listOf("com.example.base"),
                error = "requires plugin 'com.example.base', which is not available",
            ),
        )
        override suspend fun pluginDownloads(): UiPluginDownloads =
            DownloadsBackend().pluginDownloads().also { knownPluginDownloads.value = it.plugins }
        override val knownPluginDownloads = kotlinx.coroutines.flow.MutableStateFlow(emptyList<UiPluginDownload>())
    }

    /** A built-in's page as the IDE writes it for a person: what it is, what it adds, and why it is on (or what turning it off costs). */
    private class BuiltInPagesBackend(essential: Boolean) : StubBackend() {
        private val list = if (essential) listOf(
            UiPluginInfo(
                "platform", "Platform", "1.0.0", "The basics every project needs: file icons in the project tree, and Markdown files.",
                essential = true, enabled = true,
                about = "The foundation the other plugins build on. It supplies the default icons shown beside files and folders in the project tree, and it tells the IDE that .md and .markdown files are Markdown documents.",
                adds = listOf(
                    "Default icons for files and folders in the project tree",
                    "Recognizes .md and .markdown files as Markdown, so they open as text and are never checked as if they were Java",
                ),
                ifOff = "Without it the project tree would have no file icons and a Markdown file would be mistaken for source code, and the other plugins load on top of it.",
            ),
        ) else listOf(
            UiPluginInfo(
                "gradle-support", "Gradle Support", "1.0.0", "Opens Gradle and Amper projects, and writes dependency changes back to their build files.",
                essential = false, enabled = true,
                about = "Lets you open a project that already has a Gradle or Amper build. It reads the build scripts without running Gradle, so a project opens right away.\n\nWhen you add a dependency in the IDE, it is written back into the build file, which stays the source of truth.",
                adds = listOf(
                    "Opens Gradle projects by reading build.gradle and build.gradle.kts",
                    "Opens JetBrains Amper projects from project.yaml and module.yaml",
                    "Writes added and removed dependencies back into the Gradle build file",
                    "Kotlin Multiplatform templates in Create Project",
                ),
                ifOff = "Gradle and Amper folders are no longer recognized: they open as empty workspaces instead of as projects.",
            ),
        )
        override fun pluginCatalog(): List<UiPluginInfo> = list
    }

    /** With nothing installed, the Installed tab still exists and shows its empty state. */
    private class NoInstalledBackend : StubBackend() {
        override fun pluginCatalog(): List<UiPluginInfo> = listOf(
            UiPluginInfo("platform", "Platform", "1.0.0", "Core file-icon classifier and base file-type mappings.", essential = true, enabled = true),
            UiPluginInfo("samples", "Sample Projects", "1.0.0", "Bundled sample projects in the Create gallery.", essential = false, enabled = false),
        )
    }

    @Test
    fun renderBuiltInTab() {
        snapshot("plugins.png", FakeBackend(), startTab = PluginsTab.BuiltIn)
    }

    @Test
    fun renderBuiltInPageEssential() {
        snapshot("plugins-builtin-page-essential.png", BuiltInPagesBackend(essential = true), startTab = PluginsTab.BuiltIn, click = FIRST_CARD, height = 2000)
    }

    @Test
    fun renderBuiltInPageWithSwitch() {
        snapshot("plugins-builtin-page-switch.png", BuiltInPagesBackend(essential = false), startTab = PluginsTab.BuiltIn, click = FIRST_CARD, height = 2000)
    }

    @Test
    fun renderInstalledTab() {
        // Reached by a real click on the tab, from the download tab.
        snapshot("plugins-installed.png", FakeBackend(), startTab = PluginsTab.Get, click = INSTALLED_TAB)
    }

    @Test
    fun renderInstalledTabWithNothingInstalled() {
        snapshot("plugins-installed-empty.png", NoInstalledBackend(), startTab = PluginsTab.Installed)
    }

    @Test
    fun renderLeftoversOfRemovedPlugins() {
        snapshot("plugins-leftovers.png", LeftoversBackend(), startTab = PluginsTab.Installed)
    }

    @Test
    fun renderDownloadTab() {
        snapshot("plugins-get.png", DownloadsBackend(), startTab = PluginsTab.Get)
    }

    @Test
    fun renderPluginPage() {
        // A tap on the first installed plugin's card opens its page.
        snapshot("plugins-detail.png", FakeBackend(), startTab = PluginsTab.Installed, click = FIRST_CARD, height = 2400)
    }

    @Test
    fun renderInstalledTabWithUpdates() {
        snapshot("plugins-updates.png", UpdatesBackend(), startTab = PluginsTab.Installed)
    }

    @Test
    fun renderPageOfAPluginWithAnUpdate() {
        // Tapping the update's row opens the plugin's page.
        snapshot("plugins-updates-detail.png", UpdatesBackend(), startTab = PluginsTab.Installed, click = Offset(380f, 530f))
    }

    @Test
    fun renderGetTabWithUpdates() {
        snapshot("plugins-updates-get.png", UpdatesBackend(), startTab = PluginsTab.Get)
    }

    @Test
    fun renderPluginsThatUseMissingOnes() {
        snapshot("plugins-uses.png", UsesBackend(), startTab = PluginsTab.Installed)
    }

    @Test
    fun renderPageOfAPluginThatWorksWithAMissingOne() {
        snapshot("plugins-uses-detail.png", UsesBackend(), startTab = PluginsTab.Installed, click = FIRST_CARD, height = 2400)
    }

    @Test
    fun getOnAPluginsPageLeadsTheGetTabWithIt() {
        // Get, on Dart's page, beside the NDK plugin it works with.
        snapshot("plugins-uses-get.png", UsesBackend(), startTab = PluginsTab.Installed, click = FIRST_CARD, then = Offset(718f, 553f))
    }

    @Test
    fun renderWaitingChangesWithRestart() {
        snapshot("plugins-restart-pending.png", WaitingBackend(), onRestart = {})
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun snapshot(
        name: String,
        backend: IdeBackend,
        startTab: PluginsTab? = null,
        click: Offset? = null,
        /** A second tap, once the first one's screen has settled. */
        then: Offset? = null,
        onRestart: (() -> Unit)? = null,
        height: Int = HEIGHT,
    ) {
        val scene = ImageComposeScene(width = WIDTH, height = height, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    PluginsScreen(backend, onBack = {}, onRestart = onRestart, onOpenUrl = {}, startTab = startTab)
                }
            }
        }
        try {
            scene.render()
            // The screen staggers in; step the clock until it has settled (and before a click, so the click
            // lands where the settled layout puts its target).
            for (frame in 1..20) scene.render(frame * 50_000_000L)
            if (click != null) {
                scene.sendPointerEvent(PointerEventType.Press, click)
                scene.sendPointerEvent(PointerEventType.Release, click)
                // The tab indicator animates across and the new list staggers in; step until both settle.
                for (frame in 21..60) scene.render(frame * 50_000_000L)
            }
            if (then != null) {
                scene.sendPointerEvent(PointerEventType.Press, then)
                scene.sendPointerEvent(PointerEventType.Release, then)
                for (frame in 61..100) scene.render(frame * 50_000_000L)
            }
            val img = scene.render(if (then != null) 5_200_000_000L else 3_200_000_000L)
            val png = img.encodeToData(EncodedImageFormat.PNG)!!.bytes
            File("$OUT_DIR/$name").apply { parentFile?.mkdirs() }.writeBytes(png)
            println("wrote snapshot: $OUT_DIR/$name (${png.size} bytes)")
        } finally {
            scene.close()
        }
    }

    private companion object {
        const val WIDTH = 840
        const val HEIGHT = 1600

        /** The Installed tab's centre (the middle of three), where the tab strip renders. */
        val INSTALLED_TAB = Offset(420f, 352f)

        /** On the first card of a list with no search field above it. */
        val FIRST_CARD = Offset(380f, 520f)

        val OUT_DIR: String = File(System.getProperty("java.io.tmpdir"), "codeassist-snapshots").absolutePath
    }
}
