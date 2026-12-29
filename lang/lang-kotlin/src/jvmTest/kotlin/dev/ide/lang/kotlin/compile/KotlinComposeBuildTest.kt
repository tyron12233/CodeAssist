package dev.ide.lang.kotlin.compile

import dev.ide.testkit.withTempDir
import dev.ide.testkit.writeSource
import dev.ide.lang.kotlin.parse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Proves the build's Compose support: feeding [KotlinJvmCompiler] the bundled Compose compiler plugin makes
 * it transform `@Composable` functions — the emitted method gains the synthetic `Composer` + `$changed`
 * parameters the Compose runtime relies on. Without the plugin the same source compiles to a plain `()V`,
 * so the test also serves as a negative control: the transform is the plugin's doing, not the source's.
 *
 * Runs the real K2 compiler on desktop. Self-gates (assumeTrue) when the Compose runtime jar or the bundled
 * plugin jar isn't on the test classpath, so a stripped CI classpath skips rather than fails.
 */
class KotlinComposeBuildTest {

    // Pin the shared parser-host environment alive across this codegen run (see IncrementalKotlinCompilerTest).
    @BeforeTest
    fun pinParserHost() { parse("package warmup\nfun warmup() {}") }

    /** The Compose runtime jar(s) on the test classpath — detected the same way the build detects a Compose module. */
    private fun composeRuntimeJars(): List<Path> =
        System.getProperty("java.class.path").split(java.io.File.pathSeparator)
            .map { Path.of(it) }
            .filter { Files.exists(it) }
            .let { entries -> entries.filter { ComposeCompilerPlugin.isComposeModule(listOf(it)) } }

    @Test
    fun composablePluginThreadsComposerParameter() {
        val pluginJar = ComposeCompilerPlugin.jar()
        assumeTrue(pluginJar != null, "Compose plugin jar not bundled on the test classpath")
        val runtime = composeRuntimeJars()
        assumeTrue(runtime.isNotEmpty(), "Compose runtime jar not on the test classpath")

        withTempDir("kt-compose") { dir ->
            val src = dir.resolve("src")
            val source = write(
                src, "demo/Screen.kt",
                """
                package demo
                import androidx.compose.runtime.Composable
                @Composable fun Greeting() {}
                """,
            )
            val compiler = KotlinJvmCompiler()

            // With the plugin: Greeting() must become Greeting(Composer, int).
            val withPlugin = dir.resolve("with")
            val r1 = compiler.compile(
                listOf(source), emptyList(), runtime, withPlugin, jvmTarget = "1.8",
                compilerPlugins = listOf(pluginJar!!),
            )
            assertTrue(r1.success, "compile with Compose plugin failed: ${r1.messages}")
            val transformed = greetingDescriptor(withPlugin)
            assertNotNull(transformed, "no Greeting method emitted")
            assertTrue(
                transformed.contains("Landroidx/compose/runtime/Composer;"),
                "Compose plugin did not thread the Composer parameter — descriptor was: $transformed",
            )

            // Without the plugin: the same @Composable source compiles to a plain ()V (negative control).
            val noPlugin = dir.resolve("without")
            val r2 = compiler.compile(listOf(source), emptyList(), runtime, noPlugin, jvmTarget = "1.8")
            assertTrue(r2.success, "compile without plugin failed: ${r2.messages}")
            val plain = greetingDescriptor(noPlugin)
            assertNotNull(plain, "no Greeting method emitted (no-plugin build)")
            assertFalse(
                plain.contains("Landroidx/compose/runtime/Composer;"),
                "Greeting gained a Composer param WITHOUT the plugin — descriptor was: $plain",
            )
        }
    }

    /** The JVM descriptor of the (first) `Greeting` method in the compiled `ScreenKt.class` under [outDir]. */
    /**
     * Issue #1818, as it looks in a Compose project: one file of a screen is edited, the rest of the module is
     * not. The Compose plugin moves a file's non-capturing lambdas into a generated `ComposableSingletons$<File>Kt`
     * holder and gives composable lambdas classes of their own, so adding or removing a lambda changes that
     * holder's members and the file's set of classes. None of it can be named from another file, and none of it
     * may send the module back to a full compile.
     */
    @Test
    fun editsInsideAComposableKeepTheFastPath() {
        val pluginJar = ComposeCompilerPlugin.jar()
        assumeTrue(pluginJar != null, "Compose plugin jar not bundled on the test classpath")
        val runtime = composeRuntimeJars()
        assumeTrue(runtime.isNotEmpty(), "Compose runtime jar not on the test classpath")
        val stdlib = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI())

        fun card(body: String) = """
            package demo
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.remember
            import demo.ui.SceneButton
            import demo.ui.scaled
            @Composable fun EventFeatureCard(level: Int) {
                $body
            }
        """
        val base = card("SceneButton { }")
        val edits = listOf(
            "a local variable" to card("val size = level.scaled()\n SceneButton { size.hashCode() }"),
            "a second lambda" to card("SceneButton { }\n SceneButton { SceneButton { } }"),
            "a remembered value" to card("val seen = remember { HashSet<Int>() }\n SceneButton { seen.add(level) }"),
            "a private helper" to card("SceneButton { }") + "\nprivate fun helper(): Int = 3\n",
        )
        withTempDir("kt-compose-ic") { dir ->
            for ((what, edited) in edits) {
                val root = dir.resolve(what.filter { it.isLetterOrDigit() })
                val src = root.resolve("src"); val out = root.resolve("out")
                val sources = listOf(
                    write(src, "demo/ui/Widgets.kt", """
                        package demo.ui
                        import androidx.compose.runtime.Composable
                        @Composable fun SceneButton(content: @Composable () -> Unit) { content() }
                        fun Int.scaled(): Int = this * 2
                    """),
                    write(src, "demo/Card.kt", base),
                    write(src, "demo/Screen.kt", """
                        package demo
                        import androidx.compose.runtime.Composable
                        @Composable fun Screen() { EventFeatureCard(1) }
                    """),
                )
                val ic = IncrementalKotlinCompiler()
                fun build() = ic.compile(sources, emptyList(), runtime + listOf(stdlib), out, compilerPlugins = listOf(pluginJar!!))
                assertTrue(build().success, "initial compile failed")

                write(src, "demo/Card.kt", edited)
                val added = build()
                assertTrue(added.success, "compile after adding $what failed: ${added.messages}")
                kotlin.test.assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, added.mode, "adding $what must not recompile the module")

                write(src, "demo/Card.kt", base)
                val removed = build()
                assertTrue(removed.success, "compile after removing $what failed: ${removed.messages}")
                kotlin.test.assertEquals(IncrementalKotlinCompiler.Mode.INCREMENTAL, removed.mode, "removing $what must not recompile the module")
                kotlin.test.assertEquals(IncrementalKotlinCompiler.Mode.NOOP, build().mode, "the state matches the output afterwards")
            }
        }
    }

    private fun greetingDescriptor(outDir: Path): String? {
        val classFile = Files.walk(outDir).use { s ->
            s.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }.toList()
        }.firstOrNull { it.fileName.toString().contains("Screen") } ?: return null
        var descriptor: String? = null
        ClassReader(Files.readAllBytes(classFile)).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(
                access: Int, name: String, descr: String, signature: String?, exceptions: Array<out String>?,
            ): MethodVisitor? {
                if (name == "Greeting" && descriptor == null) descriptor = descr
                return null
            }
        }, ClassReader.SKIP_CODE)
        return descriptor
    }

    private fun write(root: Path, rel: String, content: String): Path = root.writeSource(rel, content)
}
