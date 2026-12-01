package dev.ide.ui.screens

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import dev.ide.ui.backend.AnsiParser
import dev.ide.ui.backend.AnsiStyle
import dev.ide.ui.backend.ConsoleChunk
import dev.ide.ui.backend.ConsoleChunkKind.ERROR
import dev.ide.ui.backend.TestOutput
import dev.ide.ui.backend.consoleLines
import dev.ide.ui.backend.consoleText
import dev.ide.ui.components.ConsoleAnsiColors
import dev.ide.ui.backend.ConsoleChunkKind.INPUT
import dev.ide.ui.backend.ConsoleChunkKind.OUTPUT
import dev.ide.ui.backend.stripAnsi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ConsoleAnsiTest {

    private val esc = "\u001b"

    private fun runs(vararg pieces: String): List<Pair<String, AnsiStyle>> {
        val out = ArrayList<Pair<String, AnsiStyle>>()
        val p = AnsiParser()
        for (piece in pieces) p.feed(piece) { t, s -> out += t to s }
        return out
    }

    @Test
    fun basicColorsAndReset() {
        assertEquals(
            listOf("a" to AnsiStyle.PLAIN, "red" to AnsiStyle(fg = 1), "b" to AnsiStyle.PLAIN),
            runs("a$esc[31mred$esc[0mb"),
        )
        assertEquals(listOf("x" to AnsiStyle(fg = 9, bg = 12)), runs("$esc[91;104mx"))
        assertEquals(listOf("x" to AnsiStyle.PLAIN), runs("$esc[1;31m$esc[mx"))
    }

    @Test
    fun attributesTurnOnAndOff() {
        val (_, s) = runs("$esc[1;3;4;9;7mx").single()
        assertTrue(s.has(AnsiStyle.BOLD) && s.has(AnsiStyle.ITALIC) && s.has(AnsiStyle.UNDERLINE) && s.has(AnsiStyle.STRIKE) && s.has(AnsiStyle.INVERSE))
        assertEquals(AnsiStyle(fg = 2), runs("$esc[1;2;32m$esc[22mx").single().second)
        assertEquals(AnsiStyle(bg = 3), runs("$esc[31;43m$esc[39mx").single().second)
    }

    @Test
    fun extendedColorsInBothForms() {
        assertEquals(AnsiStyle(fg = 208), runs("$esc[38;5;208mx").single().second)
        assertEquals(AnsiStyle(bg = AnsiStyle.RGB or 0x0A141E), runs("$esc[48;2;10;20;30mx").single().second)
        assertEquals(AnsiStyle(fg = 208), runs("$esc[38:5:208mx").single().second)
        assertEquals(AnsiStyle(fg = AnsiStyle.RGB or 0x010203), runs("$esc[38:2::1:2:3mx").single().second)
        // The parts of an extended color are not read as codes of their own (5 would be blink, 2 dim).
        assertEquals(AnsiStyle(fg = 5, flags = AnsiStyle.BOLD), runs("$esc[38;5;5;1mx").single().second)
    }

    @Test
    fun otherSequencesAreDropped() {
        assertEquals("progress done", stripAnsi("$esc[2K${esc}[1Gprogress$esc[?25l done$esc[?25h"))
        assertEquals("title gone", stripAnsi("$esc]0;my title\u0007title gone"))
        assertEquals("link", stripAnsi("$esc]8;;https://example.com$esc\\link$esc]8;;$esc\\"))
        assertEquals("charset", stripAnsi("$esc(Bcharset"))
        assertEquals("plain text", stripAnsi("plain text"))
    }

    @Test
    fun aSequenceSplitAcrossFeedsStillParses() {
        assertEquals(listOf("ab" to AnsiStyle.PLAIN, "c" to AnsiStyle(fg = 4)), runs("ab$esc", "[3", "4mc"))
        assertEquals(listOf("x" to AnsiStyle(fg = 4)), runs("$esc[34mx$esc"))
    }

    @Test
    fun aMalformedSequenceCostsOnlyItself() {
        // A newline can't be inside a CSI sequence: the sequence ends there and the newline stays.
        assertEquals("\nnext", stripAnsi("$esc[12\nnext"))
    }

    @Test
    fun colorCarriesAcrossLinesAndInputAndHardWraps() {
        val lines = consoleLines(
            listOf(
                ConsoleChunk("$esc[32mName? ", OUTPUT), ConsoleChunk("Bo\n", INPUT),
                ConsoleChunk("hello\nworld$esc[0m!\n", OUTPUT),
            ),
            maxLineChars = 3,
        )
        assertEquals(listOf("Nam", "e? ", "Bo", "hel", "lo", "wor", "ld!"), lines.map { it.text })
        val green = AnsiStyle(fg = 2)
        assertEquals(listOf(green), lines[1].parts.map { it.style })
        assertEquals(listOf(INPUT to AnsiStyle.PLAIN), lines[2].parts.map { it.kind to it.style })
        assertEquals(listOf(green), lines[3].parts.map { it.style })
        assertEquals(listOf(green, AnsiStyle.PLAIN), lines[6].parts.map { it.style })
    }

    @Test
    fun paletteKeepsColorsReadableOnBothThemes() {
        val dark = ConsoleAnsiColors(isDark = true, consoleBg = Color(0xFF1B1C1F))
        val light = ConsoleAnsiColors(isDark = false, consoleBg = Color(0xFFFAF9F6))
        val onDark = dark.spanStyle(AnsiStyle(fg = 0), Color.White).color
        val onLight = light.spanStyle(AnsiStyle(fg = 15), Color.Black).color
        assertTrue(onDark.luminance() > 0.1f, "black text on the dark console was left unreadable: $onDark")
        assertTrue(onLight.luminance() < 0.4f, "bright white on the light console was left unreadable: $onLight")
        assertEquals(Color(0xFFCD3131), dark.spanStyle(AnsiStyle(fg = 1), Color.White).color)
        assertEquals(FontWeight.Bold, dark.spanStyle(AnsiStyle(flags = AnsiStyle.BOLD), Color.White).fontWeight)
        assertEquals(Color(0xFF, 0x87, 0x00), dark.color(208))
        assertEquals(Color(0x0A, 0x14, 0x1E), dark.color(AnsiStyle.RGB or 0x0A141E))
    }

    private fun shown(vararg chunks: ConsoleChunk, max: Int = 2_000) = consoleLines(chunks.toList(), max).map { it.text }

    @Test
    fun aCarriageReturnRedrawsTheLineInPlace() {
        assertEquals(listOf("[####] 100%", "done"), shown(ConsoleChunk("[#   ] 25%\r[##  ] 50%\r", OUTPUT), ConsoleChunk("[####] 100%\ndone\n", OUTPUT)))
        // Shorter text overwrites only what it covers, as on a terminal.
        assertEquals(listOf("abXYef"), shown(ConsoleChunk("abcdef\r\u001b[2CXY", OUTPUT)))
        assertEquals(listOf("50%%"), shown(ConsoleChunk("100%\r50%", OUTPUT)))
        // CRLF line ends lose nothing.
        assertEquals(listOf("a", "b"), shown(ConsoleChunk("a\r\nb\r\n", OUTPUT)))
    }

    @Test
    fun eraseInLineAndBackspace() {
        assertEquals(listOf("50%"), shown(ConsoleChunk("100%\r$esc[K50%", OUTPUT)))
        assertEquals(listOf("ok"), shown(ConsoleChunk("working...\r$esc[2Kok", OUTPUT)))
        assertEquals(listOf("   d"), shown(ConsoleChunk("abcd$esc[2D$esc[1K", OUTPUT)))
        assertEquals(listOf("spin/"), shown(ConsoleChunk("spin|\b/", OUTPUT)))
        assertEquals(listOf("a    b"), shown(ConsoleChunk("a$esc[6Gb", OUTPUT)))
    }

    @Test
    fun anOverwriteKeepsEachPartsStyle() {
        val line = consoleLines(listOf(ConsoleChunk("$esc[31mred$esc[0m plain\r$esc[32mG", OUTPUT))).single()
        assertEquals("Ged plain", line.text)
        assertEquals(listOf("G" to AnsiStyle(fg = 2), "ed" to AnsiStyle(fg = 1), " plain" to AnsiStyle.PLAIN), line.parts.map { it.text to it.style })
    }

    @Test
    fun aHugeCursorMoveIsBounded() {
        assertTrue(shown(ConsoleChunk("x$esc[999999999Gy", OUTPUT)).single().length <= 1_001)
    }

    @Test
    fun stderrKeepsItsOwnKindAndColors() {
        val lines = consoleLines(listOf(
            ConsoleChunk("$esc[32mout ", OUTPUT), ConsoleChunk("err\n", ERROR), ConsoleChunk("still green\n", OUTPUT),
        ))
        assertEquals(listOf(OUTPUT to AnsiStyle(fg = 2), ERROR to AnsiStyle.PLAIN), lines[0].parts.map { it.kind to it.style })
        assertEquals(AnsiStyle(fg = 2), lines[1].parts.single().style)
    }

    @Test
    fun consoleTextIsWhatTheConsoleShows() {
        assertEquals("[####] 100%\ndone\n", consoleText(listOf(ConsoleChunk("$esc[33m[#   ] 25%\r[####] 100%$esc[0m\r\ndone\n", OUTPUT))))
        assertEquals("no newline", consoleText(listOf(ConsoleChunk("no newline", OUTPUT))))
        assertEquals("", consoleText(emptyList()))
    }

    @Test
    fun aTestRecordCutByStderrStillParses() {
        val record = "${TestOutput.MARK}RUN 0: 0: 0 4:test\n"
        val view = TestOutput.split(listOf(
            ConsoleChunk("before\n" + record.take(10), OUTPUT), ConsoleChunk("oops\n", ERROR), ConsoleChunk(record.drop(10) + "after\n", OUTPUT),
        ))
        assertNotNull(view.tests)
        assertEquals("before\nafter\n", view.transcript.filter { it.kind == OUTPUT }.joinToString("") { it.text })
        assertEquals("oops\n", view.transcript.single { it.kind == ERROR }.text)
    }
}
