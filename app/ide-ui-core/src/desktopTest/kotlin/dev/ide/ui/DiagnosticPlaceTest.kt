package dev.ide.ui

import dev.ide.ui.editor.core.EditorDocument
import kotlin.test.Test
import kotlin.test.assertEquals

/** A tapped build problem lands on the code it is about, also after the file changed under its line number. */
class DiagnosticPlaceTest {

    private fun doc(vararg lines: String) = EditorDocument.of(lines.joinToString("\n"))

    /** The 0-based line and column [offset] is at. */
    private fun EditorDocument.place(offset: Int): Pair<Int, Int> = lineForOffset(offset).let { it to offset - lineStart(it) }

    private val source = doc(
        "class Main {",
        "    fun run() {",
        "        prntln(\"hi\")",
        "    }",
        "}",
    )

    @Test
    fun theReportedLineAndColumnAreUsedAsTheyAre() {
        assertEquals(2 to 8, source.place(diagnosticOffset(source, line = 3, column = 9, snippet = "prntln(\"hi\")")))
        assertEquals(2 to 8, source.place(diagnosticOffset(source, line = 3, column = 9)), "with nothing quoted too")
    }

    @Test
    fun aProblemWithNoColumnStartsAtTheCode() {
        assertEquals(2 to 8, source.place(diagnosticOffset(source, line = 3, column = -1)), "not in the indentation")
        assertEquals(0 to 0, source.place(diagnosticOffset(source, line = -1, column = -1)), "no line: the top of the file")
    }

    @Test
    fun aColumnPastTheEndStaysOnItsLine() {
        // javac counts a tab as up to eight columns, so on a tab-indented line its column runs past the text.
        val tabbed = doc("class A {", "\t\tint x = y;", "}")
        assertEquals(1 to 12, tabbed.place(diagnosticOffset(tabbed, line = 2, column = 40)), "the end of line 2, not line 3")
    }

    @Test
    fun aLineNumberPastTheEndIsTheLastLine() {
        assertEquals(4, source.lineForOffset(diagnosticOffset(source, line = 90, column = 1)))
    }

    @Test
    fun linesAddedAboveAreFollowed() {
        // The build saw the call on line 3; three lines went in above it since.
        val edited = doc(
            "import a.B",
            "import a.C",
            "",
            "class Main {",
            "    fun run() {",
            "        prntln(\"hi\")",
            "    }",
            "}",
        )
        assertEquals(5 to 8, edited.place(diagnosticOffset(edited, line = 3, column = 9, snippet = "prntln(\"hi\")")))
    }

    @Test
    fun linesRemovedAboveAreFollowed() {
        val edited = doc("class Main {", "        prntln(\"hi\")", "}")
        // Reported on line 6, which the file no longer has; the call is on line 2 now.
        assertEquals(1 to 14, edited.place(diagnosticOffset(edited, line = 6, column = 15, snippet = "prntln(\"hi\")")))
        assertEquals(1 to 8, edited.place(diagnosticOffset(edited, line = 6, column = 2, snippet = "prntln(\"hi\")")), "never into the indentation")
    }

    @Test
    fun theNearestOfSeveralEqualLinesIsTaken() {
        val edited = doc(
            "    log(x)", // 0
            "    other()",
            "    other()",
            "    other()",
            "    moved()", // 4: where the problem was reported, now different code
            "    log(x)", // 5
            "    other()",
            "    log(x)", // 7
        )
        assertEquals(5, edited.lineForOffset(diagnosticOffset(edited, line = 5, column = 5, snippet = "log(x)")))
    }

    @Test
    fun aQuoteThatMatchesNothingLeavesTheLineAlone() {
        // The line itself was rewritten, or the detail is the tool's own output and not source.
        assertEquals(2 to 8, source.place(diagnosticOffset(source, line = 3, column = 9, snippet = "println(\"hi\")")))
        assertEquals(2 to 8, source.place(diagnosticOffset(source, line = 3, column = 9, snippet = "/p/Main.kt:3:9: error: unresolved")))
    }

    @Test
    fun aBraceIsNotLookedFor() {
        // `}` is on line 4 and 5; a problem reported on line 2 with that quote stays on line 2.
        assertEquals(1, source.lineForOffset(diagnosticOffset(source, line = 2, column = 1, snippet = "}")))
    }
}
