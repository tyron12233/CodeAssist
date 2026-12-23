package dev.ide.desktop

import dev.ide.ui.ext.AppKeys
import androidx.compose.material.Button
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.ide.core.IdeServicesBackend
import dev.ide.core.project.ProjectManager
import dev.ide.core.sdk.BundledAndroidToolchain
import dev.ide.desktop.run.DesktopApkInstaller
import dev.ide.desktop.store.registerDesktopStore
import dev.ide.ui.CodeAssistApp
import dev.ide.ui.editor.preview.ImageSceneComposer
import dev.ide.ui.editor.preview.OffscreenPreviewRenderer
import dev.ide.ui.ext.PreviewSnapshots
import dev.ide.ui.platform.LocalWindowTitleBar
import java.nio.file.Files
import java.nio.file.Path

/**
 * Launches the CodeAssist desktop IDE. Projects live under a real projects root (`~/.codeassist/projects`
 * by default, one workspace dir each); a [ProjectManager] creates/opens/lists them and the IDE supports
 * live in-session switching. The IDE starts on the project picker; a first-run user creates a project from
 * there (or via the onboarding tour's final step).
 */
fun main(args: Array<String>) {
    System.setProperty("apple.awt.application.appearance", "system")
    System.setProperty("apple.awt.application.name", "CodeAssist")
    // Survive an unexpected exception on the AWT event thread (e.g. the live-preview interpreter crashing deep
    // in Compose's measure/semantics pass on a half-typed buffer) instead of taking the whole IDE down.
    AwtThreadGuard.install()
    // A program the user runs shares this process, so the OS Quit (Cmd+Q) on its window would quit the IDE.
    QuitGuard.install()
    // The Android toolchain the app ships (android.jar, the desugar stubs, aapt2), staged into the app resources by
    // the build: Android projects build with no SDK installed. Absent when run from a classpath without them.
    System.getProperty("compose.application.resources.dir")
        ?.let { Path.of(it, "android-toolchain") }
        ?.takeIf { Files.isDirectory(it) }
        ?.let { System.setProperty(BundledAndroidToolchain.DIR_PROPERTY, it.toString()) }

    val projectsRoot = Path.of(
        System.getProperty("codeassist.projects.root")
            ?: "${System.getProperty("user.home")}/.codeassist/projects",
    )
    // Android Run installs and opens the app on a connected device over adb (found, not bundled).
    // Plugins published as Android apps load here too: an APK dropped in the plugins folder is converted to
    // class files on first use (see ApkFilePluginSource).
    val pluginsDir = System.getProperty("codeassist.plugins.dir")?.let { Path.of(it) } ?: projectsRoot.resolveSibling("plugins")
    val manager = ProjectManager.desktop(
        projectsRoot,
        apkInstaller = DesktopApkInstaller(),
        pluginSources = listOf(dev.ide.desktop.plugins.ApkFilePluginSource(pluginsDir)),
    )
    // Delete per-project cache folders that moved to the shared root in a later build, off the UI thread.
    Thread({ runCatching { manager.pruneStaleProjectCaches() } }, "stale-project-caches")
        .apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
        .start()
    // The online store (catalog, sign-in, publishing). Registered before the backend, which resolves it once.
    val storeSignIn = registerDesktopStore(manager, projectsRoot.resolveSibling("store-session"))

    // Start with no project open: the picker is shown (projectEpoch stays 0), and opening a project from it
    // creates that project's IdeServices on demand. The download cache is still shared across projects via
    // the ProjectManager (sharedCachesRoot = projects-root parent), so deps resolve once.
    val backend = IdeServicesBackend(initial = null, manager = manager)
    backend.startPluginUpdateCheck()
    // The owned layout renderer draws through Compose; the layout services hand its output to plugins as pixels.
    val layoutFonts = androidx.compose.ui.text.font.createFontFamilyResolver()
    backend.ownedLayoutRasterizer = dev.ide.core.backend.OwnedLayoutRasterizer { r, w, h ->
        dev.ide.ui.editor.preview.rasterizeOwnedLayout(r, w, h, layoutFonts)
    }
    storeSignIn?.onRedirect = { redirect ->
        backend.store.completeSignIn(redirect)
        // The browser has the focus now; bring the IDE back, where the sign-in shows up.
        java.awt.EventQueue.invokeLater {
            runCatching { java.awt.Desktop.getDesktop().requestForeground(true) }
            java.awt.Window.getWindows().firstOrNull { it.isVisible }?.toFront()
        }
    }
    // Live @Preview rendering on desktop: the interpreter drives Compose for Desktop (see
    // DesktopComposePreviewHost). The backend instance is stable across project switches.
    val previewHost = DesktopComposePreviewHost(backend)
    // The same previews rendered off screen, for the AI agent to look at a file the user has not opened.
    PreviewSnapshots.registerHeadless(OffscreenPreviewRenderer(backend, previewHost, ImageSceneComposer()))
    application {
        val state = rememberWindowState(size = DpSize(1360.dp, 880.dp))
        Window(
            onCloseRequest = ::exitApplication,
            state = state,
            title = "CodeAssist",
            // An app shortcut pressed while nothing in the window has focus (the root listener inside the app
            // only hears keys that reach a focused node). Runs only for a key the content did not consume.
            onKeyEvent = { AppKeys.onKey(it) },
        ) {
            // Remembered: the app state is keyed on it, so a new instance on recomposition (the title bar's height
            // changes whenever the editor is left) would start the app over and land back in the editor.
            val fileActions = remember { DesktopFileActions(backend) }
            DisposableEffect(window) {
                QuitGuard.ideWindow = window
                onDispose { if (QuitGuard.ideWindow === window) QuitGuard.ideWindow = null }
            }
            // IntelliJ-style: the app draws the title bar (the editor's top bar, or a plain strip elsewhere)
            // with the native window controls on top of it.
            CompositionLocalProvider(LocalWindowTitleBar provides rememberJbrWindowTitleBar(window, state)) {
                CodeAssistApp(
                    backend,
                    fileActions = fileActions,
                    composePreviewHost = previewHost,
                )
            }
        }
    }
    backend.close()
}
