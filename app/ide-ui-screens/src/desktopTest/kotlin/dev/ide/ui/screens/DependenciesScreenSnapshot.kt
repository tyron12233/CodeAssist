package dev.ide.ui.screens

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import dev.ide.ui.StubBackend
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiDepKind
import dev.ide.ui.backend.UiDependencyNode
import dev.ide.ui.backend.UiModuleDeps
import dev.ide.ui.backend.UiVersionConflict
import dev.ide.ui.theme.CodeAssistTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.FileActions
import androidx.compose.ui.text.font.FontFamily
import kotlin.test.Test

/**
 * Renders [DependenciesPane] off-screen to a PNG so the redesigned rows (scope as a color-coded letter
 * badge, conflicts shown only for real major-version clashes + a collapsible summary) can be eyeballed
 * without launching the app — and so the screen is guarded against a runtime layout error.
 */
class DependenciesScreenSnapshot {

    private fun node(
        coord: String, kind: UiDepKind = UiDepKind.Jar, declared: Boolean = true,
        scope: String? = null, children: List<String> = emptyList(),
    ): UiDependencyNode {
        val parts = coord.split(":")
        return UiDependencyNode(
            coordinate = coord, group = parts[0], name = parts.getOrElse(1) { coord },
            version = parts.getOrElse(2) { "" }, kind = kind, declared = declared, scope = scope,
            children = children,
        )
    }

    private val okhttp = node("com.squareup.okhttp3:okhttp:4.12.0", scope = "implementation", children = listOf("com.squareup.okio:okio:3.6.0"))
    private val okio = node("com.squareup.okio:okio:3.6.0", declared = false)
    private val guava = node("com.google.guava:guava:33.0.0-jre", scope = "api")
    private val junit = node("junit:junit:4.13.2", scope = "testImplementation")
    private val annotations = node("org.jetbrains:annotations:24.1.0", scope = "compileOnly")
    private val bom = node("androidx.compose:compose-bom:2024.09.00", kind = UiDepKind.Platform, scope = "platform")
    private val kotlin = node("org.jetbrains.kotlin:kotlin-stdlib:1.9.22", declared = false)

    private val moduleDeps = UiModuleDeps(
        moduleName = "app", buildSystem = "native", acceptsAar = true,
        declared = listOf(okhttp, guava, junit, annotations, bom),
        nodes = listOf(okhttp, okio, guava, junit, annotations, bom, kotlin),
        conflicts = listOf(
            // Real: spans major 31 → 33 (semver-incompatible) → flagged on the row + listed for review.
            UiVersionConflict("com.google.guava:guava", listOf("31.1-jre", "33.0.0-jre"), "33.0.0-jre"),
            // Benign: same major → only counted in the summary, no per-row glyph.
            UiVersionConflict("com.squareup.okio:okio", listOf("3.5.0", "3.6.0"), "3.6.0"),
            UiVersionConflict("org.jetbrains.kotlin:kotlin-stdlib", listOf("1.9.0", "1.9.22"), "1.9.22"),
        ),
    )

    private inner class FakeBackend : StubBackend() {
        override suspend fun moduleDependencies(moduleName: String): UiModuleDeps = moduleDeps
        override suspend fun availableVersions(moduleName: String, coordinate: String): List<String> =
            listOf("4.12.0", "4.11.0", "4.10.0", "5.0.0-alpha.14")
    }

    @Test
    fun renderDeclaredTab() {
        // 860x1480 @ density 2 ≈ 430x740dp, a realistic phone width (just under the desktop two-pane breakpoint).
        snapshot("dependencies-declared.png", 860, 1480, FakeBackend())
    }

    /** The Add flow with an empty query: one search field, one options line, then the quick-adds and the
     *  two non-search sources. Previously five stacked chip rows sat above the results. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderAddDependency() {
        val scene = ImageComposeScene(width = 860, height = 1240, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    val pane = rememberDependenciesPaneState(FakeBackend(), "app")
                    AddDependencyContent(pane, FontFamily.Monospace, FileActions.None, Modifier.padding(16.dp))
                }
            }
        }
        try {
            scene.render(); scene.render(50_000_000L); scene.render(150_000_000L)
            val img = scene.render(300_000_000L)
            val png = img.encodeToData(EncodedImageFormat.PNG)!!.bytes
            File("$OUT_DIR/dependencies-add.png").apply { parentFile?.mkdirs() }.writeBytes(png)
            println("wrote snapshot: $OUT_DIR/dependencies-add.png (${png.size} bytes)")
        } finally {
            scene.close()
        }
    }

    private val localJar = UiDependencyNode(
        coordinate = "billing-sdk.jar", group = "", name = "billing-sdk.jar", version = "", kind = UiDepKind.Jar,
        declared = true, scope = "compileOnly", local = true,
    )
    private val localAar = UiDependencyNode(
        coordinate = "charts-release.aar", group = "", name = "charts-release.aar", version = "", kind = UiDepKind.Aar,
        declared = true, scope = "implementation", local = true,
    )

    private inner class LocalBackend : StubBackend() {
        override suspend fun moduleDependencies(moduleName: String): UiModuleDeps = moduleDeps.copy(
            declared = listOf(okhttp, localJar, localAar, junit),
            nodes = listOf(okhttp, okio, localJar, localAar, junit),
            conflicts = emptyList(),
        )
    }

    /** Local jar/aar rows carry the edit gear, like a Maven dependency's. */
    @Test
    fun renderLocalLibraries() {
        // A real phone viewport (411 x 890 dp).
        snapshot("dependencies-local.png", 822, 1780, LocalBackend())
    }

    private inner class CachedBackend : StubBackend() {
        override suspend fun moduleDependencies(moduleName: String): UiModuleDeps = moduleDeps
        override suspend fun availableVersions(moduleName: String, coordinate: String): List<String> =
            listOf("4.12.0", "4.11.0", "4.10.0", "5.0.0-alpha.14")
        override suspend fun cachedVersions(group: String, name: String): List<dev.ide.ui.backend.UiCachedVersion> = listOf(
            dev.ide.ui.backend.UiCachedVersion("4.12.0", 812_000), dev.ide.ui.backend.UiCachedVersion("4.11.0", 790_000),
        )
    }

    /** The full-screen editor with the version menu open, and the downloaded copies (the in-use one highlighted
     *  inside the list's rounded corners). */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderEditMavenWithVersionMenu() {
        val node = UiDependencyNode(
            coordinate = "com.squareup.okhttp3:okhttp:4.12.0", group = "com.squareup.okhttp3", name = "okhttp", version = "4.12.0",
            kind = UiDepKind.Jar, declared = true, scope = "implementation",
        )
        val scene = ImageComposeScene(width = 822, height = 1780, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    EditDependencyFullScreen(
                        rememberEditDependencyState(CachedBackend(), "app", node), node, FontFamily.Monospace,
                        androidModule = true, onDismiss = {}, onSave = {}, onRemove = {},
                    )
                }
            }
        }
        try {
            var t = 0L
            scene.render(); repeat(20) { t += 16_000_000L; scene.render(t) }
            File("$OUT_DIR/dependencies-edit-maven-cached.png").writeBytes(scene.render(t + 300_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            // The version field's dropdown arrow, in pixels at density 2.
            val at = androidx.compose.ui.geometry.Offset(742f, 353f)
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, at)
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, at)
            repeat(30) { t += 16_000_000L; scene.render(t) }
            File("$OUT_DIR/dependencies-edit-version-menu.png").writeBytes(scene.render(t + 300_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        } finally {
            scene.close()
        }
    }

    /** A row's overflow menu, opened by tapping its ⋮: the edit action, then Remove in the error colour. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderRowMenu() {
        val scene = ImageComposeScene(width = 822, height = 1000, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { DependenciesPane(LocalBackend(), "app") }
            }
        }
        try {
            scene.render(); scene.render(50_000_000L); scene.render(150_000_000L); scene.render(300_000_000L)
            // billing-sdk.jar's ⋮ (second row), in pixels at density 2.
            val at = androidx.compose.ui.geometry.Offset(774f, 290f)
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, at)
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, at)
            var t = 300_000_000L
            repeat(30) { t += 16_000_000L; scene.render(t) }
            val png = scene.render(t + 300_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes
            File("$OUT_DIR/dependencies-row-menu.png").apply { parentFile?.mkdirs() }.writeBytes(png)
        } finally {
            scene.close()
        }
    }

    /** A local library's edit sheet: the configuration alone (no versions, no exclusions). */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun renderEditLocalLibrary() {
        val okhttpNode = UiDependencyNode(
            coordinate = "com.squareup.okhttp3:okhttp:4.12.0", group = "com.squareup.okhttp3", name = "okhttp", version = "4.12.0",
            kind = UiDepKind.Jar, declared = true, scope = "implementation",
        )
        val shots = listOf(
            Shot("dependencies-edit-local-phone.png", false, 822, 1780, localJar, local = true),
            Shot("dependencies-edit-local-landscape.png", false, 1780, 822, localJar, local = true),
            Shot("dependencies-edit-local-wide.png", true, 1400, 1100, localJar, local = true),
            Shot("dependencies-edit-maven-phone.png", false, 822, 1780, okhttpNode, local = false),
        )
        for ((name, expanded, w, h, editNode, local) in shots) {
            val scene = ImageComposeScene(width = w, height = h, density = Density(2f)) {
                CodeAssistTheme(dark = true) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                        // The phone layout without the Dialog that hosts it in the app: a Dialog opens a layer of its
                        // own that outlives the scene and swallows later tests' pointer events.
                        if (expanded) EditDependencySheet(
                            backend = FakeBackend(), moduleName = "app", node = editNode, codeFont = FontFamily.Monospace,
                            expanded = true, onDismiss = {}, onSave = { _, _, _ -> }, androidModule = true,
                            onApplyConfiguration = if (local) ({ _ -> }) else null, onRemove = {},
                        ) else EditDependencyFullScreen(
                            rememberEditDependencyState(FakeBackend(), "app", editNode), editNode, FontFamily.Monospace,
                            androidModule = true, onDismiss = {}, onSave = {}, onRemove = {},
                        )
                    }
                }
            }
            try {
                scene.render()
                var t = 0L
                repeat(30) { t += 16_000_000L; scene.render(t) }
                val png = scene.render(t + 400_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes
                File("$OUT_DIR/$name").apply { parentFile?.mkdirs() }.writeBytes(png)
            } finally {
                scene.close()
            }
        }
    }

    private data class Shot(val name: String, val expanded: Boolean, val w: Int, val h: Int, val node: UiDependencyNode, val local: Boolean)

    @OptIn(ExperimentalComposeUiApi::class)
    private fun snapshot(name: String, w: Int, h: Int, backend: IdeBackend) {
        val scene = ImageComposeScene(width = w, height = h, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { DependenciesPane(backend, "app") }
            }
        }
        try {
            // Pump a few frames so the moduleDependencies LaunchedEffect resolves and the content (not the
            // loading panel) is what gets captured.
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
        // Lands under the module's build dir (gitignored). The test's real value is that scene.render()
        // throws on a bad layout; the PNG is just for eyeballing.
        const val OUT_DIR = "build/snapshots"
    }
}
