package dev.ide.core

import dev.ide.core.project.ProjectManager
import dev.ide.testkit.withTempDir
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertSame

/**
 * A Compose lesson asks for its scratch twice at once: `prepare` and the preview's first lowering. Each used to
 * open its own engine on the one folder; the Compose libraries were attached to one of them, the cache could keep
 * the other, and the lesson preview then spun for three minutes before reporting "not interpretable".
 * Concurrent [ProjectManager.scratch] calls for one key must return the same engine.
 */
class ScratchEngineRaceTest {

    @Test
    fun concurrentScratchCallsShareOneEngine() {
        withTempDir("scratch-race") { home ->
            val projects = home.resolve("projects")
            Files.createDirectories(projects)
            val manager = ProjectManager.desktop(projects)
            val pool = Executors.newFixedThreadPool(4)
            try {
                val start = CountDownLatch(1)
                val calls = List(4) {
                    pool.submit<IdeServices> {
                        start.await()
                        manager.scratch("race", "kotlin-console")
                    }
                }
                start.countDown()
                val engines = calls.map { it.get(2, TimeUnit.MINUTES) }
                engines.forEach { assertSame(engines.first(), it, "every caller must get the one cached engine") }
            } finally {
                pool.shutdownNow()
                manager.dispose()
            }
        }
    }
}
