package dev.ide.ui.editor.core

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ide.ui.editor.CodeLanguage
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * What a keystroke costs the iOS IME bridge.
 *
 * `ComposeSceneMediator.ios.kt` drives the bridge through `request.value()`, which builds a
 * [TextFieldValue] and therefore materializes the whole document. `EditorDocument.text` is lazy but lives on
 * the document instance, and every edit produces a new instance, so the cache never survives a keystroke.
 * UIKit asks around the caret constantly, so the question is whether that is a rounding error or the thing
 * that makes a real file unusable.
 *
 * The comparison is against the same information read as a window out of the rope, which is what a
 * `CharSequence`-shaped path would cost.
 *
 * Measured on the simulator: 0.025 ms per keystroke at 200 lines, 0.044 ms at 1000, and 0.23 ms at 5000
 * (178 KB) against an 8.3 ms frame. So materializing per keystroke is affordable and needs no caching; the
 * windowed read is about three times cheaper at the top end, but both are far inside the budget. What would
 * hurt is the cost turning quadratic, which is what this guards: the ratio is machine-independent, unlike
 * an absolute millisecond bound, so it does not flake on a slower host.
 */
class ImeValueCostTest {

    private fun sessionOf(lines: Int): EditorSession {
        val text = buildString {
            repeat(lines) { i ->
                append("    val property").append(i).append(" = \"value ").append(i).append("\"\n")
            }
        }
        return EditorSession(text, CodeLanguage.Kotlin, TextRange(text.length / 2))
    }

    /** One read path at one document size, timed a short burst at a time. */
    private inner class Probe(val label: String, val lines: Int, val read: (EditorSession) -> Unit) {
        private val session = sessionOf(lines)
        val samples = mutableListOf<Double>()

        init {
            repeat(20) { read(session) } // warm up the lazy paths and the allocator
        }

        fun sample() {
            val mark = TimeSource.Monotonic.markNow()
            repeat(KEYSTROKES) {
                // One keystroke: an edit (which replaces the document) followed by the reads UIKit makes.
                session.imeCommitText("x", 1)
                repeat(READS_PER_KEYSTROKE) { read(session) }
            }
            samples += mark.elapsedNow().inWholeNanoseconds / 1_000_000.0 / KEYSTROKES
        }

        fun report() = println(
            "  $label, $lines lines (${session.doc.length} chars): ${samples.min()} ms per keystroke at best, " +
                "${samples.median()} ms typically",
        )
    }

    private fun List<Double>.median(): Double = sorted()[size / 2]

    /**
     * How much more a keystroke costs in [large] than in [small]: the middle of the per-round ratios. The two
     * samples of a round run back to back, so a busy host slows both and the ratio holds, where the best time
     * of each size could come from a quiet moment for one and a busy one for the other.
     */
    private fun growth(small: Probe, large: Probe): Double =
        small.samples.zip(large.samples) { s, l -> l / s }.median()

    @Test
    fun materializingTheDocumentPerKeystrokeIsMeasured() {
        println("iOS IME per-keystroke cost, $READS_PER_KEYSTROKE reads per keystroke:")
        val sizes = listOf(200, 1_000, 5_000)
        val full = sizes.map { lines ->
            Probe("value() materializes", lines) { s -> TextFieldValue(s.doc.text, s.selection, s.composing) }
        }
        val windowed = sizes.map { lines ->
            Probe("windowed rope read  ", lines) { s ->
                val end = s.selection.min
                s.doc.substring((end - WINDOW).coerceAtLeast(0), end)
            }
        }
        repeat(ROUNDS) {
            full.forEach { it.sample() }
            windowed.forEach { it.sample() }
        }
        (full + windowed).forEach { it.report() }

        // Materializing necessarily scales with the document, so the guard is the SHAPE of that growth: 5000
        // lines is 5.2x the text of 1000, so linear is ~5x and quadratic would be ~27x. Anything past the
        // budget below means a per-keystroke cost that no longer merely tracks file size.
        val fullGrowth = growth(full[1], full[2])
        println("  value() grew ${fullGrowth}x for 5.2x the text")
        assertTrue(fullGrowth < LINEAR_GROWTH_BUDGET, "value() grew ${fullGrowth}x for 5.2x the text")

        // A fixed window out of the rope must not scale with the document at all.
        val windowedGrowth = growth(windowed[0], windowed[2])
        println("  windowed read grew ${windowedGrowth}x for 25x the text")
        assertTrue(
            windowedGrowth <= SLACK,
            "a windowed read should not scale with document size: it grew ${windowedGrowth}x for 25x the text",
        )
    }

    private companion object {
        const val KEYSTROKES = 50
        const val ROUNDS = 15
        /** UIKit asks for text around the caret several times per edit (autocorrect, the loupe, range maths). */
        const val READS_PER_KEYSTROKE = 4
        const val WINDOW = 256
        const val SLACK = 6.0

        /** 5.2x the text; linear lands near 5x, quadratic near 27x. */
        const val LINEAR_GROWTH_BUDGET = 12.0
    }
}
