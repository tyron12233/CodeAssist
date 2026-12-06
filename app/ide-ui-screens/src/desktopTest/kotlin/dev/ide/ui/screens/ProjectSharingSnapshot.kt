package dev.ide.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.ProjectInfo
import dev.ide.ui.backend.UiExportModule
import dev.ide.ui.backend.UiExportPlan
import dev.ide.ui.backend.UiImportPreview
import dev.ide.ui.backend.UiPackagedEntry
import dev.ide.ui.backend.UiPackagedModule
import dev.ide.ui.backend.UiPackagedProject
import dev.ide.ui.backend.StoreService
import dev.ide.ui.theme.CodeAssistTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test

/**
 * Renders the redesigned sharing screens off-screen to PNGs so the Material 3 pass (module summary instead
 * of a wall of paths, the editable import name, the export's module picker) can be eyeballed without
 * launching the app — and so a layout error in either screen fails a test rather than shipping.
 */
class ProjectSharingSnapshot {

    private val preview = UiImportPreview(
        name = "Jetsnack",
        description = "A sample snack-ordering app built with Jetpack Compose, Material 3 and a shared " +
            "element transition between the feed and the snack detail screen.",
        author = "Ada Lovelace",
        createdBy = "CodeAssist",
        isAndroid = true,
        packageName = "com.example.jetsnack",
        moduleCount = 3,
        modules = listOf(
            UiPackagedModule("app", "android-app", 84, 3_182_000),
            UiPackagedModule("core", "android-lib", 31, 812_000),
            UiPackagedModule("data", "java-lib", 12, 96_000),
        ),
        fileCount = 127,
        uncompressedSizeBytes = 6_500_000,
        hasBundledDeps = true,
        icon = null,
        files = listOf(
            UiPackagedEntry("app/src/main/AndroidManifest.xml", 1_204),
            UiPackagedEntry("app/src/main/kotlin/com/example/jetsnack/MainActivity.kt", 4_820),
            UiPackagedEntry("core/module.toml", 640),
        ),
        compatible = true,
    )

    private val plan = UiExportPlan(
        modules = listOf(
            UiExportModule("app", "android-app", "app", 84, 3_182_000, listOf("core", "data")),
            UiExportModule("core", "android-lib", "core", 31, 812_000, listOf("data")),
            UiExportModule("data", "java-lib", "data", 12, 96_000, emptyList()),
            UiExportModule("benchmark", "java-lib", "benchmark", 6, 41_000, emptyList()),
        ),
        bundledDepsBytes = 18_400_000,
    )

    private open inner class SharingBackend : StubBackend() {
        override suspend fun exportPlan(rootPath: String): UiExportPlan = plan
        override suspend fun importDestination(projectName: String): String =
            "/storage/CodeAssist/projects/${projectName.lowercase().replace(' ', '-')}"
    }

    /** A host that can do everything, so every affordance shows up in the capture. */
    private object AllActions : FileActions {
        override val canImport = true
        override fun importInto(targetDir: String, onImported: (List<String>) -> Unit) = Unit
        override val canPickFile = true
        override fun pickFile(extensions: List<String>, onPicked: (String?) -> Unit) = onPicked(null)
        override val canShare = true
        override fun share(path: String) = Unit
        override val canExport = true
        override val canReveal = true
    }

    @Test
    fun renderImportPreview() {
        snapshot("import-preview.png") {
            ImportPreviewScreen(SharingBackend(), "/downloads/jetsnack.caproj", preview, onCancel = {}, onImported = {})
        }
    }

    @Test
    fun renderExportConfigure() {
        snapshot("export-configure.png", height = 2800) {
            ExportProjectScreen(
                backend = SharingBackend(),
                project = ProjectInfo("Jetsnack", "/ws/jetsnack", 4, isAndroid = true),
                fileActions = AllActions,
                initialAuthor = "Ada Lovelace",
                onAuthorRemembered = {},
                onReveal = {}, onSaveCopy = {}, onShare = {},
                onDone = {},
            )
        }
    }

    /**
     * The publish form, whose screenshot picker is the export card's twin. It had drifted: a bare
     * TextButton where the export flow has a filled tonal one, which in the light theme is a line of dull
     * accent text among boxed fields and reads as disabled. It was reported as "the button is greyed out"
     * on a build where it was enabled the whole time, so the two now capture side by side.
     */
    @Test
    fun renderSubmitProject() {
        snapshot("submit-project.png", height = 2400) {
            SubmitProjectScreen(
                backend = SubmitBackend(),
                initialProject = ProjectInfo("Jetsnack", "/ws/jetsnack", 4, isAndroid = true),
                fileActions = AllActions,
                onBack = {},
                onSubmitted = {},
            )
        }
    }

    /**
     * The publish form with the review warnings up: an update to a listing whose words are the real
     * Dead Line submission's (Portuguese, and a summary that says nothing), which is the listing these
     * warnings were written for. A moderator sent it back for exactly these two reasons.
     */
    @Test
    fun renderSubmitWithReviewWarnings() {
        snapshot("submit-project-warnings.png", height = 3000) {
            SubmitProjectScreen(
                backend = SubmitBackend(
                    published = listOf(
                        dev.ide.ui.backend.UiPublishedItem(
                            slug = "dead-line-fc498c",
                            title = "Dead Line",
                            status = "pending",
                            summary = "Game Arcade",
                            description = "DeadLine é um jogo arcade com temática cyberpunk, vc consegue clicar em " +
                                "todos os alvos sem perder? Veremos, nesse jogo vc terá alguns alvos até chegar no seu modo sobrecarga.",
                            category = "kotlin",
                            screenshots = listOf("dead-line/1.0.0/shot-0.png"),
                        ),
                    ),
                ),
                initialProject = ProjectInfo("Dead Line", "/ws/deadline", 2, isAndroid = true),
                initialItemSlug = "dead-line-fc498c",
                fileActions = AllActions,
                onBack = {},
                onSubmitted = {},
            )
        }
    }

    /**
     * A publisher sending a new version of a live listing: "Update Nimbus Weather" picked, the listing's
     * text, tags and screenshots carried in, the version bumped past the live one, and the changelog field.
     */
    @Test
    fun renderSubmitUpdate() {
        snapshot("submit-project-update.png", height = 4200) {
            SubmitProjectScreen(
                backend = SubmitBackend(
                    published = listOf(
                        dev.ide.ui.backend.UiPublishedItem(
                            slug = "nimbus-weather-2d1c56",
                            title = "Nimbus Weather",
                            status = "approved",
                            publishedVersion = "1.1.0",
                            suggestedVersion = "1.2.0",
                            summary = "A weather app with hourly and 10-day forecasts",
                            description = "Forecasts, with a home-screen widget.\n\n- Hourly and 10-day views\n- Material You colours",
                            category = "android",
                            tags = listOf("weather", "compose"),
                            screenshots = listOf("nimbus/1.1.0/shot-0.png", "nimbus/1.1.0/shot-1.png"),
                        ),
                        dev.ide.ui.backend.UiPublishedItem(slug = "pocket-ledger-77aa00", title = "Pocket Ledger", status = "approved", publishedVersion = "2.0.1"),
                    ),
                ),
                initialProject = ProjectInfo("Nimbus Weather", "/ws/nimbus", 2, isAndroid = true),
                initialItemSlug = "nimbus-weather-2d1c56",
                fileActions = AllActions,
                onBack = {},
                onSubmitted = {},
            )
        }
    }

    /** [SharingBackend] plus the store side the publish form reads: a packaged project and the categories. */
    private inner class SubmitBackend(
        private val published: List<dev.ide.ui.backend.UiPublishedItem> = emptyList(),
    ) : SharingBackend() {
        override fun projects(): List<ProjectInfo> =
            listOf(ProjectInfo("Jetsnack", "/ws/jetsnack", 4, isAndroid = true))

        override val store: StoreService = object : StoreService {
            override fun storeAvailable(): Boolean = true
            override fun submissionsAvailable(): Boolean = true
            override suspend fun packProject(rootPath: String) = UiPackagedProject(
                rootPath = rootPath, fileCount = 127, totalBytes = 6_500_000, sha256 = "abc",
                excluded = listOf("build/", ".gradle/"), archivePath = "/tmp/jetsnack.zip",
            )

            override suspend fun submitCategories(): List<Pair<String, String>> =
                listOf("android" to "Android", "kotlin" to "Kotlin", "tools" to "Tools")

            override suspend fun myPublishedItems(): List<dev.ide.ui.backend.UiPublishedItem> = published
            override suspend fun screenshotFile(storagePath: String): String = "/cache/$storagePath"
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun snapshot(name: String, height: Int = 1760, content: @Composable () -> Unit) {
        // 880 wide @ density 2 = 440dp, a phone in portrait; a taller canvas captures a whole long form.
        val scene = ImageComposeScene(width = 880, height = height, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
            }
        }
        try {
            // Pump frames so the export plan's LaunchedEffect resolves before the capture.
            scene.render()
            scene.render(50_000_000L)
            scene.render(150_000_000L)
            val img = scene.render(300_000_000L)
            val png = img.encodeToData(EncodedImageFormat.PNG)!!.bytes
            File("$OUT_DIR/$name").apply { parentFile?.mkdirs() }.writeBytes(png)
            println("wrote snapshot: $OUT_DIR/$name (${png.size} bytes)")
        } finally {
            scene.close()
        }
    }

    private companion object {
        const val OUT_DIR = "build/snapshots"
    }
}
