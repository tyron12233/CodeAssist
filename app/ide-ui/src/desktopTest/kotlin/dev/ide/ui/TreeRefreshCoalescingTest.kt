package dev.ide.ui

import dev.ide.ui.backend.NodeKind
import dev.ide.ui.backend.TreeNode
import dev.ide.ui.backend.TreeViewMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every file event asks for a tree refresh, and a burst of them (an agent edit, a checkout) used to start one
 * full tree build per event, all on the IO pool at once: several whole trees in memory together, which ran
 * small-heap phones out of memory (a 3.58.1 OutOfMemoryError in `FileBackend.projectTree`). Builds now run one
 * at a time, and the requests made during a build are answered by a single build after it.
 */
class TreeRefreshCoalescingTest {

    private class GatedBackend : StubBackend() {
        val gate = CountDownLatch(1)
        val builds = AtomicInteger()
        val inFlight = AtomicInteger()
        val mostInFlight = AtomicInteger()

        override fun fileTree(mode: TreeViewMode): TreeNode {
            val n = builds.incrementAndGet()
            mostInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            try {
                gate.await(10, TimeUnit.SECONDS)
            } finally {
                inFlight.decrementAndGet()
            }
            return TreeNode("workspace-$n", "ws", NodeKind.Workspace, null)
        }
    }

    @Test
    fun aBurstOfRefreshesBuildsOneTreeAtATimeAndOnceMoreAfterIt() {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        try {
            val backend = GatedBackend()
            val state = IdeUiState(backend, mainDispatcher = main, ioDispatcher = Dispatchers.IO)

            state.refreshTree()
            awaitTrue { backend.builds.get() >= 1 }
            val before = backend.builds.get()
            repeat(5) { state.refreshTree() }
            Thread.sleep(200) // let the five reach the build lock while the first build is still running
            backend.gate.countDown()
            awaitTrue { backend.inFlight.get() == 0 && state.tree.id == "workspace-${backend.builds.get()}" }
            Thread.sleep(300) // nothing else may start after the burst settled

            assertEquals(1, backend.mostInFlight.get(), "tree builds must never overlap")
            assertEquals(before + 1, backend.builds.get(), "the five refreshes made during a build share one build")
            assertEquals("workspace-${backend.builds.get()}", state.tree.id, "the newest build is the one shown")
        } finally {
            main.close()
        }
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue(System.currentTimeMillis() < deadline, "timed out waiting for the tree builds")
            Thread.sleep(10)
        }
    }
}
