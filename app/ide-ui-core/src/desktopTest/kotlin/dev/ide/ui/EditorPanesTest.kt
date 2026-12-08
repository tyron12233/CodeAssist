package dev.ide.ui

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The editor split into panes: the tree, the per-pane tabs, and the carets of a file shown twice. */
class EditorPanesTest {

    private val disk = mutableMapOf(
        "/p/A.kt" to "fun a() = 1\nfun b() = 2\nfun c() = 3\n",
        "/p/B.kt" to "class B\n",
        "/p/C.kt" to "class C\n",
    )

    private fun state(): IdeUiState {
        val backend = object : StubBackend() {
            override fun readFile(path: String) = disk[path] ?: ""
        }
        val s = IdeUiState(backend, mainDispatcher = Dispatchers.Unconfined, ioDispatcher = Dispatchers.Unconfined)
        runBlocking {
            s.openSuspend("/p/A.kt", "A.kt")
            s.openSuspend("/p/B.kt", "B.kt")
        }
        return s
    }

    private fun IdeUiState.file(name: String) = openFiles.first { it.name == name }

    @Test
    fun oneUnsplitPaneHoldsEveryTabAndTheActiveIndexFollowsIt() {
        val s = state()
        assertFalse(s.panes.isSplit)
        assertEquals(listOf("A.kt", "B.kt"), s.focusedTabs.map { it.name })
        assertEquals("B.kt", s.active?.name)
        s.selectTab(0)
        assertEquals("A.kt", s.active?.name)
    }

    @Test
    fun splitRightShowsTheFileInBothPanesAndFocusesTheNewOne() {
        val s = state()
        val left = s.panes.focused
        s.splitPane(PaneEdge.Right)
        val right = s.panes.focused
        assertTrue(s.panes.isSplit)
        assertEquals(listOf(left, right), s.panes.panes())
        assertEquals(listOf("B.kt"), s.panes.filesOf(right).map { it.name })
        assertEquals(listOf("A.kt", "B.kt"), s.panes.filesOf(left).map { it.name })
        assertEquals(1, s.openFiles.count { it.name == "B.kt" }, "one buffer, however many panes show it")
    }

    @Test
    fun eachViewOfAFileKeepsItsOwnCaretAndEditsShiftTheParkedOne() {
        val s = state()
        s.selectTab(0) // A.kt
        val a = s.file("A.kt")
        val left = s.panes.focused
        val caretC = a.text.indexOf("fun c")
        a.session.setCaret(caretC)
        s.splitPane(PaneEdge.Right)
        val right = s.panes.focused
        a.session.setCaret(0) // the right view moves to the top
        s.panes.focus(left)
        assertEquals(TextRange(caretC), a.session.selection, "the left view gets its caret back")
        assertFalse(s.panes.isPrimaryView(right, a.tabId))

        // Typing at the top (in the left view) moves the right view's parked caret... which is at 0, before the
        // edit point, so it stays; type above the left caret instead and check the left one moves when parked.
        s.panes.focus(right)
        a.session.replaceRange(0, 0, "// hi\n", TextRange(6))
        s.panes.focus(left)
        assertEquals(TextRange(caretC + 6), a.session.selection, "an edit above it moved the parked caret")
    }

    @Test
    fun pickingAnotherTabWhereAFileWasEditedHandsItToThePaneStillShowingIt() {
        val s = state()
        val b = s.file("B.kt")
        val left = s.panes.focused
        s.splitPane(PaneEdge.Right) // B in both; the right edits it
        val right = s.panes.focused
        s.panes.focus(left) // a press in the left pane: it edits B now...
        assertTrue(s.panes.isPrimaryView(left, b.tabId))
        s.selectTab(left, s.file("A.kt")) // ...then a click on its A tab hides B there
        assertTrue(s.panes.isPrimaryView(right, b.tabId), "the only pane showing B edits it again")
        assertSame(right, s.panes.daemonPane(b.tabId), "and runs its analysis, which a hidden tab cannot")
        assertSame(left, s.panes.daemonPane(s.file("A.kt").tabId))
    }

    @Test
    fun closingOneOfTwoViewsKeepsTheFileOpenAndAsksNothing() {
        val s = state()
        val b = s.file("B.kt")
        b.session.replaceRange(0, 0, "x", TextRange(1)) // unsaved
        val left = s.panes.focused
        s.splitPane(PaneEdge.Right)
        val right = s.panes.focused
        s.close(b, right)
        assertNull(s.unsavedClose, "the other pane still shows it, so there is nothing to lose")
        assertTrue(b in s.openFiles)
        assertFalse(s.panes.isSplit, "the emptied pane went away")
        assertSame(left, s.panes.focused)
        assertEquals("B.kt", s.active?.name)
    }

    @Test
    fun closingAFileForRealTakesItOutOfEveryPane() {
        val s = state()
        s.splitPane(PaneEdge.Bottom)
        val b = s.file("B.kt")
        // Close everywhere: the left pane first (still shown on the right, so only the tab goes), then the last.
        s.close(b, s.panes.panes()[0])
        assertTrue(b in s.openFiles)
        s.close(b, s.panes.panes().last())
        assertFalse(b in s.openFiles)
        assertFalse(s.panes.isSplit)
        assertEquals(listOf("A.kt"), s.focusedTabs.map { it.name })
    }

    @Test
    fun movingATabToTheOtherPaneLeavesTheSourceAndOpensTheTarget() {
        val s = state()
        val a = s.file("A.kt")
        val left = s.panes.focused
        s.moveToOtherPane(a, left) // no other pane yet: splits one off to the right
        val right = s.panes.focused
        assertTrue(s.panes.isSplit)
        assertEquals(listOf("B.kt"), s.panes.filesOf(left).map { it.name })
        assertEquals(listOf("A.kt"), s.panes.filesOf(right).map { it.name })
        s.moveToOtherPane(s.file("A.kt"), right) // back: the right pane empties and goes
        assertFalse(s.panes.isSplit)
        assertEquals(setOf("A.kt", "B.kt"), s.focusedTabs.map { it.name }.toSet())
    }

    @Test
    fun aPanesOnlyTabDroppedOnItsOwnEdgeChangesNothing() {
        val s = state()
        s.splitPane(PaneEdge.Right)
        val right = s.panes.focused
        assertNull(s.panes.split(right, PaneEdge.Bottom, s.panes.activeFile(right)!!, from = right))
        assertEquals(2, s.panes.panes().size)
    }

    @Test
    fun openingAFileAnotherPaneShowsFocusesThatPane() {
        val s = state()
        val left = s.panes.focused
        s.moveToOtherPane(s.file("A.kt"), left)
        val right = s.panes.focused
        s.panes.focus(left)
        runBlocking { s.openSuspend("/p/A.kt", "A.kt") }
        assertSame(right, s.panes.focused)
        runBlocking { s.openSuspend("/p/C.kt", "C.kt") }
        assertEquals(listOf("A.kt", "C.kt"), s.panes.filesOf(right).map { it.name }, "a new file opens where the user is")
    }

    @Test
    fun cycleAndUnsplitWorkPerPane() {
        val s = state()
        runBlocking { s.openSuspend("/p/C.kt", "C.kt") }
        val left = s.panes.focused
        s.moveToOtherPane(s.file("C.kt"), left)
        s.panes.focus(left)
        s.cycleTab(1)
        assertTrue(s.active?.name in setOf("A.kt", "B.kt"), "cycling stays in the focused pane")
        s.panes.unsplit()
        assertFalse(s.panes.isSplit)
        assertEquals(setOf("A.kt", "B.kt", "C.kt"), s.focusedTabs.map { it.name }.toSet())
    }

    @Test
    fun presetsBuildTheirTreesAndKnowThemselvesAgain() {
        val s = state()
        for (preset in PaneLayoutPreset.entries) {
            s.panes.applyPreset(preset)
            assertEquals(preset.paneCount, s.panes.panes().size, "$preset")
            assertEquals(preset, s.panes.currentPreset())
        }
        s.panes.applyPreset(PaneLayoutPreset.Single)
        assertEquals(setOf("A.kt", "B.kt"), s.focusedTabs.map { it.name }.toSet(), "no tab is lost going back")
    }

    @Test
    fun theLayoutRoundTripsThroughItsText() {
        val s = state()
        runBlocking { s.openSuspend("/p/C.kt", "C.kt") }
        val left = s.panes.focused
        s.moveToOtherPane(s.file("C.kt"), left)
        val right = s.panes.focused
        s.panes.split(right, PaneEdge.Bottom, s.file("A.kt"))
        s.panes.setDividerFraction(s.panes.root as PaneLayout.Split, 0.3f)
        val text = s.panes.encode { true }

        val t = state()
        runBlocking { t.openSuspend("/p/C.kt", "C.kt") }
        assertTrue(t.panes.restore(text) { p -> t.openFiles.firstOrNull { it.path == p } })
        assertEquals(text, t.panes.encode { true })
        val root = t.panes.root as PaneLayout.Split
        assertEquals(SplitAxis.Row, root.axis)
        assertEquals(0.3f, t.panes.dividerFraction(root))
        assertNotNull(root.second as? PaneLayout.Split)
    }

    @Test
    fun aLayoutNamingClosedFilesDropsTheirPanes() {
        val s = state()
        val text = "panes/1\nR(0.5,L0,L1)\n/p/A.kt\t/p/A.kt\n/p/Gone.kt\t/p/Gone.kt"
        assertTrue(s.panes.restore(text) { p -> s.openFiles.firstOrNull { it.path == p } })
        assertFalse(s.panes.isSplit)
        assertEquals(setOf("A.kt", "B.kt"), s.focusedTabs.map { it.name }.toSet(), "B was open, so it joins a pane")
        assertFalse(s.panes.restore("garbage") { null })
    }
}
