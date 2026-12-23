package dev.ide.core

import dev.ide.build.BuildGoal
import dev.ide.build.BuildRequest
import dev.ide.build.VariantSelector
import dev.ide.build.engine.BuildCache
import dev.ide.build.engine.SimpleTaskContext
import dev.ide.build.engine.TaskExecutorImpl
import dev.ide.build.engine.jarPath
import dev.ide.build.jvm.JavaBuildSystem
import dev.ide.lang.kotlin.compile.IncrementalKotlinCompiler
import dev.ide.lang.kotlin.compile.KotlinJvmCompiler
import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.FacetTemplate
import dev.ide.model.LibraryDependency
import dev.ide.model.LibraryKind
import dev.ide.model.LibraryRef
import dev.ide.model.ModuleId
import dev.ide.model.ModuleType
import dev.ide.model.Project
import dev.ide.model.SourceSetTemplate
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.impl.ProjectModel
import dev.ide.model.impl.ProjectModelStore
import dev.ide.platform.PluginId
import dev.ide.platform.impl.PlatformCore
import dev.ide.testkit.TestJars
import dev.ide.testkit.testEnv
import dev.ide.testkit.writeSource
import dev.ide.vfs.local.fileFor
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import kotlin.test.Test
import kotlin.test.assertTrue
import dev.ide.model.impl.open

/**
 * End-to-end Kotlin/Java interop in the native build: one module
 * with mixed `.kt`/`.java` sources where the dependency runs both ways:
 *  - `Greeter.kt` (Kotlin) calls `JavaUtil.shout(...)` (same-module Java): Kotlin to Java
 *  - `Main.java` (Java) constructs `Greeter` and calls `greet(...)` (Kotlin): Java to Kotlin
 * so the build only succeeds if `compileKotlin` resolves the Java sources AND `compileJava` sees the Kotlin
 * output on its classpath. Asserts the jar carries all three classes, then runs it (real `java`) and
 * checks the program output, proving the interop links and executes against the Kotlin stdlib.
 */
class KotlinJavaInteropBuildTest {

    private class JavaLib : ModuleType {
        override val id = "java-lib"
        override val displayName = "Java Library"
        override fun defaultSourceSets(): List<SourceSetTemplate> = emptyList()
        override fun defaultFacets(): List<FacetTemplate> = emptyList()
        override fun supportedBuildSystems(): Set<BuildSystemId> = setOf(BuildSystemId.NATIVE)
    }

    private fun buildWorkspace(dir: Path, platform: PlatformCore): Pair<ProjectModelStore, Project> {
        ModuleTypeRegistry(platform.extensions).register(JavaLib(), PluginId("java-support"))
        val store = ProjectModel.open(dir, platform, FacetCodecRegistry())
        val javaLib = ModuleTypeRegistry(platform.extensions).resolve("java-lib")
        store.workspace.beginModification().apply { addProject("demo", BuildSystemId.NATIVE, store.vfs.root()); commit() }
        store.workspace.libraryTable.create("kotlin-stdlib")
            .apply { kind = LibraryKind.JAR; addClassesRoot(store.vfs.fileFor(TestJars.kotlinStdlib())); commit() }
        val mixed = SourceSetTemplate(
            "main", DependencyScope.IMPLEMENTATION,
            mapOf("src/main/java" to setOf(ContentRole.SOURCE), "src/main/kotlin" to setOf(ContentRole.SOURCE)),
        )
        store.workspace.projects.single().beginModification().apply {
            addModule("app", javaLib).apply {
                addSourceSet(mixed)
                addDependency(LibraryDependency(LibraryRef("kotlin-stdlib"), DependencyScope.IMPLEMENTATION))
            }
            commit()
        }
        dir.writeSource("app/src/main/java/com/example/JavaUtil.java", JAVA_UTIL)
        dir.writeSource("app/src/main/kotlin/com/example/Greeter.kt", GREETER)
        dir.writeSource("app/src/main/java/com/example/Main.java", MAIN)
        return store to store.workspace.projects.single()
    }

    @Test
    fun buildsAndRunsAMixedKotlinJavaModule() {
        testEnv("ktjava-interop") { env ->
            val dir = env.dir
            val platform = env.platform
            val (_, project) = buildWorkspace(dir, platform)
            // Desktop wiring, exactly as IdeServices builds it: empty boot classpath (ecj/K2 use the host
            // JRE) and the real incremental K2 compiler. compileJava/compileKotlin call ecj/K2 directly.
            val build = JavaBuildSystem(kotlin = IncrementalKotlinCompiler(KotlinJvmCompiler()))
            val graph = build.createBuildGraph(
                project, BuildRequest(listOf(ModuleId("app")), VariantSelector("main"), BuildGoal.PACKAGE),
            )
            val exec = TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
            val log = StringBuilder()
            val outcome = runBlocking { exec.execute(graph, SimpleTaskContext(log = { log.appendLine(it) }), 2) }
            assertTrue(outcome.succeeded, "mixed build failed:\n$log")

            val ran = outcome.ranTasks.map { it.value }
            assertTrue(":app:compileKotlin" in ran, "compileKotlin must run: $ran")
            assertTrue(ran.indexOf(":app:compileKotlin") < ran.indexOf(":app:compileJava"),
                "compileKotlin must run before compileJava: $ran")

            val jar = jarPath(project.modules.single())
            val names = JarFile(jar.toFile()).use { jf -> jf.entries().toList().map { it.name } }
            assertTrue("com/example/Greeter.class" in names, "Kotlin class missing from jar: $names")
            assertTrue("com/example/JavaUtil.class" in names, "Java class missing from jar: $names")
            assertTrue("com/example/Main.class" in names, "Java entrypoint missing from jar: $names")

            // Run it (real java fork): proves Java to Kotlin to Java links and executes against the stdlib.
            val runtime = listOf(jar, TestJars.kotlinStdlib())
            assertTrue("HELLO, WORLD!" in runJava(runtime, "com.example.Main"), "wrong program output")

            // A clean rebuild does nothing: both compiles are up-to-date.
            val again = runBlocking { exec.execute(graph, SimpleTaskContext(), 2) }
            assertTrue(again.ranTasks.isEmpty(), "re-build must be up-to-date, ran=${again.ranTasks.map { it.value }}")
        }
    }

    /** A module's last `.kt` is deleted: its class must leave the jar, though no Kotlin is left to compile. */
    @Test
    fun dropsTheKotlinOutputOnceNoKotlinIsLeft() {
        testEnv("ktjava-no-kotlin-left") { env ->
            val dir = env.dir
            val (_, project) = buildWorkspace(dir, env.platform)
            val build = JavaBuildSystem(kotlin = IncrementalKotlinCompiler(KotlinJvmCompiler()))
            val exec = TaskExecutorImpl(BuildCache(dir.resolve(".caches/build")))
            fun jarNames(): List<String> {
                val graph = build.createBuildGraph(
                    project, BuildRequest(listOf(ModuleId("app")), VariantSelector("main"), BuildGoal.PACKAGE),
                )
                val log = StringBuilder()
                val outcome = runBlocking { exec.execute(graph, SimpleTaskContext(log = { log.appendLine(it) }), 2) }
                assertTrue(outcome.succeeded, "build failed:\n$log")
                return JarFile(jarPath(project.modules.single()).toFile()).use { jf -> jf.entries().toList().map { it.name } }
            }
            assertTrue("com/example/Greeter.class" in jarNames())

            Files.delete(dir.resolve("app/src/main/kotlin/com/example/Greeter.kt"))
            dir.writeSource("app/src/main/java/com/example/Main.java", "package com.example;\npublic class Main {}\n")
            val names = jarNames()
            assertTrue("com/example/Main.class" in names, "Java class missing from jar: $names")
            assertTrue("com/example/Greeter.class" !in names, "a deleted Kotlin class is still in the jar: $names")
        }
    }

    private fun runJava(classpath: List<Path>, mainClass: String): String {
        val javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val proc = ProcessBuilder(javaBin, "-cp", classpath.joinToString(File.pathSeparator), mainClass)
            .redirectErrorStream(true).start()
        val text = proc.inputStream.bufferedReader().readText()
        proc.waitFor()
        return text.trim()
    }

    private companion object {
        val JAVA_UTIL = """
            package com.example;
            public final class JavaUtil {
                public static String shout(String s) { return s.toUpperCase(); }
            }
        """
        // Kotlin to Java: references the same-module Java class JavaUtil (resolved from its source by kotlinc).
        val GREETER = """
            package com.example
            class Greeter {
                fun greet(name: String): String = JavaUtil.shout("hello, ${'$'}name")
            }
        """
        // Java to Kotlin: references the Kotlin class Greeter (resolved from the compileKotlin output).
        val MAIN = """
            package com.example;
            public class Main {
                public static void main(String[] args) {
                    System.out.println(new Greeter().greet("world") + "!");
                }
            }
        """
    }
}
