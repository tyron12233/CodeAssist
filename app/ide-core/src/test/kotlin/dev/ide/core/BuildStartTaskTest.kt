package dev.ide.core

import dev.ide.testkit.withTempDir
import dev.ide.ui.backend.BuildState
import dev.ide.ui.backend.RunStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The UI's way into a build ([dev.ide.core.services.BuildService.startTask]): it returns before the run is
 * prepared (buffers saved, graph built), shows the build Running at once, and still honours a Stop pressed
 * while the preparation runs.
 */
class BuildStartTaskTest {

    @Test
    fun showsRunningAtOnceThenResolves() {
        withTempDir("start-task") { dir ->
            IdeServices.bootstrapJavaDemo(dir).use { ide ->
                ide.build.startTask("nonsense:whatever")
                val first = ide.build.buildState.value
                assertTrue(
                    first.status == RunStatus.Running || first.status == RunStatus.Failed,
                    "the tap shows the build started, or already failed: $first",
                )
                val state = awaitTerminal(ide)
                assertEquals(RunStatus.Failed, state.status)
                assertTrue(state.log.any { "Unknown task" in it.message }, state.log.map { it.message }.toString())
            }
        }
    }

    @Test
    fun aSecondTapWhilePreparingIsDropped() {
        withTempDir("start-task-twice") { dir ->
            IdeServices.bootstrapJavaDemo(dir).use { ide ->
                ide.build.startBuild()
                ide.build.startBuild()
                val state = awaitTerminal(ide)
                assertEquals(RunStatus.Succeeded, state.status, state.log.joinToString("\n") { it.message })
                assertEquals(1, state.steps.count { it.name.endsWith(":run") }, "one run, not two")
            }
        }
    }

    /** Whether Stop lands before the graph is built or after the build started, the run ends stopped. */
    @Test
    fun aStopRightAfterTheTapLeavesItStopped() {
        withTempDir("start-task-stop") { dir ->
            IdeServices.bootstrapJavaDemo(dir).use { ide ->
                ide.build.startBuild()
                ide.build.stopBuild()
                val state = awaitTerminal(ide)
                assertEquals(RunStatus.Failed, state.status)
                assertTrue(state.stopped, "reads as stopped: $state")
                Thread.sleep(1_500) // a preparation that ignored the Stop would flip it back to Running here
                assertEquals(RunStatus.Failed, ide.build.buildState.value.status, ide.build.buildState.value.toString())
            }
        }
    }

    private fun awaitTerminal(ide: IdeServices, timeoutMs: Long = 120_000): BuildState {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = ide.build.buildState.value
            if (s.status == RunStatus.Succeeded || s.status == RunStatus.Failed) return s
            Thread.sleep(25)
        }
        error("build did not finish: ${ide.build.buildState.value}")
    }
}
