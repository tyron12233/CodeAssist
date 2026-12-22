package dev.ide.core

import dev.ide.core.build.BuildRunner
import dev.ide.testkit.withTempDir
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A build runner can hold a binding to another process, which keeps its project's engine in memory until it is
 * dropped. It has to be closed whichever way the project goes: closed, replaced by another, or with the backend.
 */
class BuildRunnerReleaseTest {

    private class Recording(private val name: String, ide: IdeServices, private val events: MutableList<String>) :
        BuildRunner by ide.buildRunner {
        override fun stopBuild() { events += "stop $name" }
        override fun close() { events += "close $name" }
        override fun warmCompiler() {}
    }

    private fun check(expected: List<String>, body: (IdeServicesBackend, IdeServices) -> Unit) {
        withTempDir("ide-runner-release") { dir ->
            val events = java.util.concurrent.CopyOnWriteArrayList<String>()
            val a = IdeServices.bootstrapDemo(dir.resolve("a"))
            val b = IdeServices.bootstrapDemo(dir.resolve("b"))
            try {
                val backend = IdeServicesBackend(a, buildRunnerFactory = { Recording(if (it === a) "a" else "b", it, events) })
                backend.buildRunnerFor(a)
                body(backend, b)
                assertEquals(expected, events.toList())
            } finally {
                runCatching { a.close() }
                runCatching { b.close() }
            }
        }
    }

    @Test
    fun closingTheProjectStopsAndClosesItsRunner() {
        check(listOf("stop a", "close a")) { backend, _ -> backend.closeEngine() }
    }

    @Test
    fun openingAnotherProjectClosesTheOldRunner() {
        check(listOf("close a")) { backend, b -> backend.swapEngine(b) }
    }

    @Test
    fun closingTheBackendClosesItsRunner() {
        check(listOf("close a")) { backend, _ -> backend.close() }
    }

    @Test
    fun aClosedProjectsEngineIsNotKeptInMemory() {
        withTempDir("ide-engine-collected") { dir ->
            val manager = dev.ide.core.project.ProjectManager.desktop(dir.resolve("projects"))
            try {
                val backend = IdeServicesBackend(null, manager, buildRunnerFactory = { Recording("r", it, mutableListOf()) })
                fun openAndClose(name: String): java.lang.ref.WeakReference<IdeServices> {
                    val engine = manager.create("java-library", mapOf("name" to name, "packageName" to "com.acme.lib"))
                    backend.swapEngine(engine)
                    backend.buildRunnerFor(engine)
                    engine.sdkManager
                    engine.keystoreRegistry
                    // The flows re-point on their own thread; let them reach this engine before it goes.
                    Thread.sleep(500)
                    backend.closeEngine()
                    return java.lang.ref.WeakReference(engine)
                }
                val closed = listOf(openAndClose("One"), openAndClose("Two"))
                val deadline = System.nanoTime() + 20_000_000_000L
                while (closed.any { it.get() != null } && System.nanoTime() < deadline) {
                    System.gc()
                    Thread.sleep(200)
                }
                assertEquals(listOf(true, true), closed.map { it.get() == null }, "closed engines still reachable")
                backend.close()
            } finally {
                manager.dispose()
            }
        }
    }
}
