package dev.ide.ksp

import dev.ide.build.SourceGenRequest
import dev.ide.testkit.withTempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * A run whose processor reports errors fails with those errors, and with nothing else on top of them.
 *
 * The case is a Room database whose entity uses a class KSP was not shown, which is what a product flavor's
 * source folder left out of the request looked like: Room reports `[MissingType]`. KSP then saves its caches on
 * the way out, into a folder it never makes sure exists, so on a device where that folder was missing the same
 * run ended as "ksp error: crashed for app: …/caches/symbols: open failed: ENOENT", with a stack trace, ahead of
 * the errors that said what was wrong.
 */
class KspProcessorErrorTest {

    private fun classpathProp(name: String): List<Path> =
        (System.getProperty(name) ?: "").split(File.pathSeparator)
            .filter { it.isNotBlank() }.map { File(it).toPath() }.filter { Files.exists(it) }

    private val db = """
        package demo

        import androidx.room.Dao
        import androidx.room.Database
        import androidx.room.Entity
        import androidx.room.PrimaryKey
        import androidx.room.Query
        import androidx.room.RoomDatabase
        import androidx.room.TypeConverter
        import androidx.room.TypeConverters
        import demo.flavor.Token

        @Entity
        data class User(@PrimaryKey val id: Int, val token: Token)

        class Converters {
            @TypeConverter fun fromToken(t: Token): String = t.value
            @TypeConverter fun toToken(s: String): Token = Token(s)
        }

        @Dao
        interface UserDao {
            @Query("SELECT * FROM User")
            suspend fun all(): List<User>
        }

        @Database(entities = [User::class], version = 1, exportSchema = false)
        @TypeConverters(Converters::class)
        abstract class AppDatabase : RoomDatabase() {
            abstract fun userDao(): UserDao
        }
    """.trimIndent()

    private fun run(withFlavorRoot: Boolean, blockSidecar: Boolean = false): Pair<dev.ide.build.SourceGenResult, List<String>> {
        val runner = classpathProp("ksp.runner.classpath")
        val room = classpathProp("room.processor.classpath")
        val roomLibs = classpathProp("room.libs.classpath")
        assumeTrue(runner.isNotEmpty() && room.isNotEmpty() && roomLibs.isNotEmpty(), "KSP/Room classpaths not injected")
        var out: Pair<dev.ide.build.SourceGenResult, List<String>>? = null
        withTempDir("ksp-missing-type") { root ->
            val main = root.resolve("src/main/kotlin").also { Files.createDirectories(it) }
            val flavor = root.resolve("src/github/kotlin/demo/flavor").also { Files.createDirectories(it) }
            Files.writeString(main.resolve("Db.kt"), db)
            Files.writeString(flavor.resolve("Token.kt"), "package demo.flavor\n\nclass Token(val value: String)\n")
            val generatedRoot = root.resolve("build/generated/ksp/githubDebug")
            if (blockSidecar) {
                // Nothing can be created under a path that is a file: KSP's caches folder cannot exist.
                Files.createDirectories(generatedRoot.parent)
                Files.writeString(generatedRoot.resolveSibling("githubDebug.ksp"), "in the way")
            }
            val roots = if (withFlavorRoot) listOf(main, root.resolve("src/github/kotlin")) else listOf(main)
            val kotlinFiles = roots.flatMap { r -> Files.walk(r).use { s -> s.filter { it.toString().endsWith(".kt") }.toList() } }
            val request = SourceGenRequest(
                moduleName = "app",
                kotlinSources = kotlinFiles,
                javaSources = emptyList(),
                classpath = roomLibs,
                outputDir = generatedRoot,
                sourceRoots = roots,
            )
            val messages = mutableListOf<String>()
            val generator = KspSourceGenerator(
                runnerClasspath = { runner },
                processors = { room },
                processorOptions = { mapOf("room.generateKotlin" to "true") },
                jdkHome = File(System.getProperty("java.home")).toPath(),
                log = { messages += it },
            )
            val result = generator.generate(request)
            out = result to (result.messages + messages)
        }
        return out!!
    }

    @Test
    fun aClassKspWasNotShownIsReportedByRoomAsAMissingType() {
        val (result, messages) = run(withFlavorRoot = false)
        assertFalse(result.success)
        assertTrue(messages.any { "[MissingType]" in it && "demo.User" in it }, messages.joinToString("\n"))
        assertFalse(messages.any { "crashed" in it }, messages.joinToString("\n"))
    }

    @Test
    fun whenTheCachesFolderCannotBeMadeTheErrorsAreStillWhatIsReported() {
        val (result, messages) = run(withFlavorRoot = false, blockSidecar = true)
        assertFalse(result.success)
        assertTrue(messages.any { "[MissingType]" in it }, messages.joinToString("\n"))
        assertFalse(messages.any { "crashed" in it }, "the errors are the outcome, not a crash:\n" + messages.joinToString("\n"))
        assertFalse(messages.any { it.trimStart().startsWith("ksp:       at ") }, "no stack trace:\n" + messages.joinToString("\n"))
    }

    @Test
    fun shownTheFlavorsFolderRoomGenerates() {
        val (result, messages) = run(withFlavorRoot = true)
        assertTrue(result.success, messages.joinToString("\n"))
    }
}
