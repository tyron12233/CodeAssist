package dev.ide.build.jvm

import dev.ide.build.BuildGoal
import dev.ide.build.BuildRequest
import dev.ide.build.KotlinCompilerPlugin
import dev.ide.build.KotlinPluginLoading
import dev.ide.build.TaskName
import dev.ide.build.resolveFor
import dev.ide.build.VariantSelector
import dev.ide.build.engine.classOutputs
import dev.ide.build.engine.kotlinOutputDir
import dev.ide.build.engine.testKotlinOutputDir
import dev.ide.build.engine.testResourceRoots
import dev.ide.build.jvm.test.TestJavaCompileTask
import dev.ide.lang.kotlin.compile.IncrementalKotlinCompiler
import dev.ide.model.BuildSystemId
import dev.ide.model.ContentRole
import dev.ide.model.DependencyScope
import dev.ide.model.FacetCodecRegistry
import dev.ide.model.FacetTemplate
import dev.ide.model.Module
import dev.ide.model.ModuleId
import dev.ide.model.ModuleType
import dev.ide.model.ModuleTypeRegistry
import dev.ide.model.Project
import dev.ide.model.SourceSetTemplate
import dev.ide.model.impl.ProjectModel
import dev.ide.model.impl.ProjectModelStore
import dev.ide.platform.PluginId
import dev.ide.platform.impl.PlatformCore
import dev.ide.testkit.testEnv
import dev.ide.testkit.writeSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.ide.model.impl.open

/**
 * Locks the **graph shape** of Kotlin compilation in the Java build system, without running the real
 * compiler (fast, no K2). For a module that carries `.kt`, [JavaPlugin] must register a `compileKotlin`
 * step, make `compileJava` depend on it (so Kotlin compiles first and the Java compile sees its output),
 * and the module's `kotlin-classes` output must be part of its class outputs — the invariant that puts the
 * Kotlin output into both the module jar and the run/dex runtime classpath. Real Kotlin/Java interop
 * codegen is proven end-to-end by `KotlinJavaInteropBuildTest` in `:ide-core`, which drives the actual K2
 * compiler; this test pins the wiring deterministically and cheaply.
 */
class KotlinBuildWiringTest {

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
        val mixed = SourceSetTemplate(
            "main", DependencyScope.IMPLEMENTATION,
            mapOf("src/main/java" to setOf(ContentRole.SOURCE), "src/main/kotlin" to setOf(ContentRole.SOURCE)),
        )
        store.workspace.projects.single().beginModification().apply {
            addModule("app", javaLib).apply {
                addSourceSet(mixed)
                addSourceSet(SourceSetTemplate("test", DependencyScope.TEST_IMPLEMENTATION, mapOf("src/test/java" to setOf(ContentRole.SOURCE))))
            }
            commit()
        }
        dir.writeSource("app/src/main/java/com/example/Main.java", MAIN, trim = false)
        dir.writeSource("app/src/main/kotlin/com/example/Helper.kt", "package com.example.k\nclass Helper", trim = false)
        return store to store.workspace.projects.single()
    }

    /** A plugin whose jars would be loaded at runtime is never applied: only bundled compiler plugins run. */
    @Test
    @Suppress("DEPRECATION")
    fun aRuntimeLoadedCompilerPluginIsNeverApplied() {
        testEnv("kt-runtime-plugin") { env ->
            val (_, project) = buildWorkspace(env.dir, env.platform)
            val module = project.modules.single()
            fun plugin(id: String, how: KotlinPluginLoading) = object : KotlinCompilerPlugin {
                override val pluginId = id
                override val loading = how
                override fun appliesTo(module: Module, classpath: List<Path>) = true
                override fun classpath(module: Module) = listOf(env.dir.resolve("$id.jar"))
                override fun options(module: Module) = listOf("$id:k=v")
            }
            val resolved = listOf(
                plugin("bundled", KotlinPluginLoading.COMPILE_CLASSPATH),
                plugin("downloaded", KotlinPluginLoading.RUNTIME_REGISTRAR),
            ).resolveFor(module, emptyList())
            assertEquals(listOf(env.dir.resolve("bundled.jar")), resolved.classpaths)
            assertEquals(listOf("bundled:k=v"), resolved.options)
            assertEquals(emptyList(), resolved.runtimeClasspaths)
        }
    }

    @Test
    fun compileKotlinIsWiredBeforeCompileJavaAndItsOutputIsPackaged() {
        testEnv("kt-wiring") { env ->
            val dir = env.dir
            val platform = env.platform
            val (_, project) = buildWorkspace(dir, platform)
            // A non-null Kotlin compiler makes the plugin register `compileKotlin`. We inspect the realized
            // graph's structure only (never execute it), so no real K2 ever runs — this stays fast.
            val build = JavaBuildSystem(kotlin = IncrementalKotlinCompiler())
            val graph = build.createBuildGraph(
                project, BuildRequest(listOf(ModuleId("app")), VariantSelector("main"), BuildGoal.PACKAGE),
            )
            val byName = graph.tasks.associateBy { it.name.value }
            val compileJava = byName[":app:compileJava"] ?: error("compileJava must be registered")
            assertTrue(":app:compileKotlin" in byName, "compileKotlin must be registered for a module with .kt")
            assertTrue(
                graph.dependencies(compileJava).any { it.name.value == ":app:compileKotlin" },
                "compileJava must depend on compileKotlin (Kotlin compiles first, Java sees its output)",
            )

            val app = project.modules.single()
            assertTrue(
                kotlinOutputDir(app) in classOutputs(app),
                "the module's kotlin-classes output must be part of its class outputs (so it is packaged into " +
                    "the jar and joins the run/dex runtime classpath)",
            )
        }
    }

    /**
     * `compileTestJava` compiles against the Kotlin test output as one classpath entry. Appended with a bare `+`, a
     * Path binds `plus(Iterable)` and joins as its name segments instead: dropped here, and on device (working dir
     * `/`) the first segment resolved to `/storage`, which the incremental compiler then failed to walk.
     */
    @Test
    fun compileTestJavaSeesTheKotlinTestOutput() {
        testEnv("kt-test-classpath") { env ->
            val (_, project) = buildWorkspace(env.dir, env.platform)
            val app = project.modules.single()
            val kotlinTestOut = Files.createDirectories(testKotlinOutputDir(app))
            val task = TestJavaCompileTask(app, TaskName(":app:compileTestJava"), bootClasspath = emptyList())
            val declared = task.inputs.declaredPaths()
            assertTrue(kotlinTestOut.toAbsolutePath().normalize().toString() in declared, "declared: $declared")
        }
    }

    /**
     * A test set without a `resources` folder has no resource roots. The conventional `src/<set>/resources` was
     * appended with a bare `+`, so its name segments joined the candidates: `src` is a folder beside this test's
     * working directory, and on device (working dir `/`) `storage` is one, which `processTestResources` then
     * failed to walk (issue 1823).
     */
    @Test
    fun aTestSetWithoutAResourcesFolderHasNoResourceRoots() {
        testEnv("kt-test-resources") { env ->
            val (_, project) = buildWorkspace(env.dir, env.platform)
            val app = project.modules.single()
            Files.createDirectories(env.dir.resolve("app/src/test/java"))
            assertEquals(emptyList(), testResourceRoots(app))

            val resources = Files.createDirectories(env.dir.resolve("app/src/test/resources"))
            assertEquals(listOf(resources.toRealPath()), testResourceRoots(app).map { it.toRealPath() })
        }
    }

    private companion object {
        val MAIN = "package com.example;\npublic class Main { public static void main(String[] a) {} }"
    }
}
