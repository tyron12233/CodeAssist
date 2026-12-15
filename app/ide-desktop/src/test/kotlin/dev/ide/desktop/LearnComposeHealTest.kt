package dev.ide.desktop

import dev.ide.core.IdeServicesBackend
import dev.ide.core.project.ProjectManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A Compose lesson's preview comes back after the downloaded libraries are lost.
 *
 * The lesson workspace is a hidden project that declares the Compose libraries once and keeps the paths to
 * their files. Clear the downloaded-libraries cache (the Storage screen offers to) and the declaration is still
 * there, so attaching them again answered "already present" and stopped: every lesson then failed with
 * `unresolved/ambiguous call Text (candidates=0)`, for good, since no editor ever opens that project to heal it.
 *
 * This downloads the libraries twice, so it only runs when asked: `COMPOSE_NETWORK_TESTS=1`.
 */
class LearnComposeHealTest {
    private val snippet = """
        import androidx.compose.material3.Text
        import androidx.compose.runtime.Composable
        import androidx.compose.ui.tooling.preview.Preview

        @Preview
        @Composable
        fun Greeting() {
            Text("Hello")
        }
    """.trimIndent()

    private fun lowersWithin(home: Path, seconds: Int): Boolean = runBlocking {
        val backend = IdeServicesBackend(initial = null, manager = ProjectManager.desktop(home.resolve("projects")))
        backend.learn.prepare("kotlin-compose")
        repeat(seconds) {
            if (backend.lowerLessonComposePreview(snippet) != null) return@runBlocking true
            delay(1000)
        }
        false
    }

    @Test
    fun aLessonPreviewHealsAfterTheDownloadedLibrariesAreCleared() {
        if (System.getenv("COMPOSE_NETWORK_TESTS") != "1") return
        val home = Files.createTempDirectory("learn-compose-heal")
        assertTrue(lowersWithin(home, 240), "the first preview never rendered (offline?)")

        val downloads = home.resolve(".platform/caches/resolved-deps")
        assertTrue(Files.isDirectory(downloads), "expected the downloaded libraries under $downloads")
        Files.walk(downloads).use { s -> s.sorted(Comparator.reverseOrder()).forEach(Files::delete) }

        // A new launch of the app over the same home: the declaration survives, the files do not.
        assertTrue(lowersWithin(home, 240), "the preview stayed broken after the downloaded libraries were cleared")
        assertNotNull(Files.list(downloads).use { it.findFirst().orElse(null) }, "the libraries were fetched again")
    }
}
