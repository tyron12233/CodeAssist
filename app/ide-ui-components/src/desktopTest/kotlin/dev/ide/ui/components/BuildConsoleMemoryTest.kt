package dev.ide.ui.components

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import dev.ide.ui.backend.BuildDiagnosticUi
import dev.ide.ui.backend.BuildLogLine
import dev.ide.ui.backend.BuildState
import dev.ide.ui.backend.IndexUiStatus
import dev.ide.ui.backend.RunStatus
import dev.ide.ui.backend.UiSeverity
import dev.ide.ui.theme.CodeAssistTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The build console comes back the way it was left: collapsed and opened again, or after a look at another tab,
 * the log is where the reader was and not at the top of a fresh tab. And a log that is still growing is followed
 * only while the reader stays at its end.
 */
@OptIn(ExperimentalComposeUiApi::class)
class BuildConsoleMemoryTest {

    private fun line(i: Int, task: String = ":app:compile", stamp: Long = 1_000) =
        BuildLogLine("line $i of $task", task = task, timestampMs = stamp + i)

    private fun build(lines: Int, status: RunStatus = RunStatus.Succeeded, stamp: Long = 1_000) =
        BuildState(status = status, moduleName = "app", log = (0 until lines).map { line(it, stamp = stamp) })

    /** A console in a window, with the build it shows and whether it is on screen both changeable. */
    private class Console(build: BuildState, val memory: BuildConsoleMemory = BuildConsoleMemory()) : AutoCloseable {
        var build by mutableStateOf(build)
        var shown by mutableStateOf(true)
        private var t = 0L
        val scene = ImageComposeScene(width = 800, height = 1200, density = Density(2f)) {
            CodeAssistTheme(dark = true) {
                if (shown) BuildConsole(this.build, IndexUiStatus(), {}, {}, {}, Modifier.fillMaxSize(), memory = memory)
            }
        }

        /**
         * Frames over real time, because the log's rows are worked out on a background thread, with the frame
         * clock running ahead of it so that a scroll animation is over by the end whatever a frame costs here.
         */
        fun settle(ms: Long = 500) {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) { Thread.sleep(8); t += 64_000_000L; scene.render(t) }
        }

        val list get() = memory.log.list.state
        val first get() = list.firstVisibleItemIndex
        val lastShown get() = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        val rows get() = list.layoutInfo.totalItemsCount

        /** The mouse wheel over the log, [notches] down (negative: up). */
        fun wheel(notches: Float) {
            scene.sendPointerEvent(PointerEventType.Move, Offset(400f, 800f))
            scene.sendPointerEvent(PointerEventType.Scroll, Offset(400f, 800f), scrollDelta = Offset(0f, notches))
            settle(400)
        }

        override fun close() = scene.close()
    }

    @Test
    fun theLogIsWhereItWasLeftWhenTheConsoleComesBack() = Console(build(400)).use { c ->
        c.settle()
        assertEquals(0, c.first, "a finished build's log opens at its top")
        c.list.requestScrollToItem(150)
        c.settle(200)
        assertEquals(150, c.first)

        c.shown = false
        c.settle(200)
        c.shown = true
        c.settle()
        assertEquals(150, c.first, "collapsing the console and opening it again keeps the place")
        assertTrue(c.lastShown > 150, "and the rows there are drawn: last shown ${c.lastShown}")
    }

    @Test
    fun lookingAtAnotherTabKeepsTheLogsPlaceAndItsFilters() = Console(build(400)).use { c ->
        c.settle()
        c.memory.log.grouped = false
        c.memory.log.query = "line 3" // line 3, 30..39, 300..399
        c.settle()
        assertEquals(111, c.rows)
        c.list.requestScrollToItem(60)
        c.settle(200)

        c.memory.tab = BuildTab.Steps
        c.settle(200)
        c.memory.tab = BuildTab.Log
        c.settle()
        assertEquals(111, c.rows, "the search is still applied")
        assertEquals(60, c.first, "and the list is where it was")
    }

    @Test
    fun aRunningBuildIsFollowedUntilTheReaderScrollsBack() = Console(build(200, RunStatus.Running)).use { c ->
        c.settle()
        assertEquals(c.rows - 1, c.lastShown, "a running build shows its newest line")

        c.build = c.build.copy(log = c.build.log + (200 until 260).map { line(it) })
        c.settle()
        assertEquals(c.rows - 1, c.lastShown, "and keeps showing it as lines arrive")

        // The reader scrolls back to read something.
        c.wheel(-30f)
        assertFalse(c.memory.log.list.following, "scrolling back stops the following")
        val reading = c.first
        assertTrue(c.lastShown < c.rows - 1)

        c.build = c.build.copy(log = c.build.log + (260 until 330).map { line(it) })
        c.settle()
        assertEquals(reading, c.first, "new lines no longer pull the list to the end")

        // Away and back, mid-build: still where the reader was.
        c.shown = false
        c.settle(200)
        c.build = c.build.copy(log = c.build.log + (330 until 360).map { line(it) })
        c.shown = true
        c.settle()
        assertEquals(reading, c.first, "nor does the console coming back on screen")

        // Back at the end, the log is followed again.
        c.wheel(2_000f)
        assertTrue(c.memory.log.list.following, "returning to the end follows again")
        c.build = c.build.copy(log = c.build.log + (360 until 420).map { line(it) })
        c.settle()
        assertEquals(c.rows - 1, c.lastShown)
    }

    @Test
    fun linesAddedAboveDoNotMoveTheRowBeingRead() {
        // Grouped by task: a task's new output joins its group, above the later groups.
        val first = (0 until 40).map { line(it, ":app:kotlin") }
        val second = (0 until 200).map { BuildLogLine("dex $it", task = ":app:dex", timestampMs = 5_000L + it) }
        Console(BuildState(status = RunStatus.Running, moduleName = "app", log = first + second)).use { c ->
            c.settle()
            // The reader is in the second group's output.
            c.memory.log.list.following = false
            c.list.requestScrollToItem(100)
            c.settle(200)
            val readingKey = c.list.layoutInfo.visibleItemsInfo.first().key
            val readingIndex = c.first

            val late = (40 until 60).map { BuildLogLine("late kotlin $it", task = ":app:kotlin", timestampMs = 9_000L + it) }
            c.build = c.build.copy(log = c.build.log + late)
            c.settle()
            assertEquals(readingKey, c.list.layoutInfo.visibleItemsInfo.first().key, "the same row is at the top")
            assertEquals(readingIndex + 20, c.first, "twenty rows further down the list than before")
        }
    }

    @Test
    fun aNewBuildIsShownFromItsEndNotFromWhereTheLastOneWasRead() = Console(build(300)).use { c ->
        c.settle()
        c.list.requestScrollToItem(120)
        c.memory.log.list.following = false
        c.settle(200)

        // Started while the console was collapsed.
        c.shown = false
        c.settle(200)
        c.build = build(80, RunStatus.Running, stamp = 90_000)
        c.shown = true
        c.settle()
        assertTrue(c.memory.log.list.following)
        assertEquals(c.rows - 1, c.lastShown, "the new build's newest line")
    }

    @Test
    fun aFailedBuildBringsItsProblemsForwardOnce() {
        val failed = build(50, RunStatus.Failed).copy(
            diagnostics = listOf(BuildDiagnosticUi(UiSeverity.Error, "unresolved reference", file = "/p/Main.kt", line = 3)),
        )
        Console(failed).use { c ->
            c.settle()
            assertEquals(BuildTab.Problems, c.memory.tab, "a failure shows what failed")

            c.memory.tab = BuildTab.Log // the reader goes to the log
            c.settle(200)
            c.shown = false
            c.settle(200)
            c.shown = true
            c.settle()
            assertEquals(BuildTab.Log, c.memory.tab, "opening the console again is not the build failing again")

            // The next build that fails does bring them forward.
            c.build = failed.copy(log = (0 until 20).map { line(it, stamp = 70_000) })
            c.settle()
            assertEquals(BuildTab.Problems, c.memory.tab)
        }
    }
}
