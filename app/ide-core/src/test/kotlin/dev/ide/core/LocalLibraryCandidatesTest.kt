package dev.ide.core

import dev.ide.testkit.withTempDir
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The "attach a local jar/aar" list: every jar in the project except build output, git objects, the model's own
 * dir and ones the module already declares. Those dirs are skipped while walking, not filtered afterwards, since
 * a big build/ made the scan slow enough to show up as an ANR.
 */
class LocalLibraryCandidatesTest {

    @Test
    fun offersProjectJarsButNotBuildGitOrDeclaredOnes() {
        withTempDir("local-lib-candidates") { dir ->
            val root = dir.resolve("proj")
            IdeServices.bootstrapJavaDemo(root).use { ide ->
                val app = ide.modules().first { it.name == "app" }
                val base = ide.moduleRoot(app)!!.parent
                val libs = touch(base.resolve("libs/gson.jar"))
                val nested = touch(base.resolve("app/libs/nested.jar"))
                val declared = touch(base.resolve("libs/declared.jar"))
                touch(base.resolve("app/build/intermediates/out.jar"))
                touch(base.resolve("build/tmp/x.jar"))
                touch(base.resolve(".git/objects/y.jar"))
                touch(base.resolve(".platform/z.jar"))
                touch(base.resolve("libs/readme.txt"))
                touch(base.resolve("libs/view.aar")) // a plain Java module takes no .aar

                val added = runBlocking { ide.dependencies.addLocalLibrary("app", declared.toString(), "implementation") }
                assertTrue(added.success, added.message)

                assertEquals(
                    listOf(nested, libs).map { it.toString() }.sorted(),
                    ide.dependencies.localLibraryCandidates("app"),
                )
            }
        }
    }

    private fun touch(path: Path): Path {
        Files.createDirectories(path.parent)
        Files.write(path, byteArrayOf(0x50, 0x4B, 0x05, 0x06) + ByteArray(18))
        return path.toAbsolutePath().normalize()
    }
}
