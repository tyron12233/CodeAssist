package dev.ide.ui.editor.preview.match

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One rendered preview as plain pixels: [argb] is row-major, `0xAARRGGBB`, [width] x [height] long. */
class PixelFrame(val width: Int, val height: Int, val argb: IntArray) {
    init {
        require(width > 0 && height > 0 && argb.size == width * height) { "a frame of $width x $height needs ${width * height} pixels, got ${argb.size}" }
    }
}

/**
 * How close an attempt is to the target of a Preview Match round.
 *
 * [percent] is what the match bar shows. [mismatch] marks the cells of a [columns] x [rows] grid over the
 * target's frame where the two differ, for the "show me what is wrong" overlay.
 */
class PreviewMatchResult(val percent: Int, val score: Double, val columns: Int, val rows: Int, val mismatch: BooleanArray)

/**
 * Scores an attempt's preview against the target's, both rendered by the same device at the same size.
 *
 * A plain pixel difference is the wrong measure twice over. Most of a screen is background, so a blank attempt
 * would score 80%; and an element two pixels off would cost as much as a missing one. So:
 *
 * - Only cells with something in them count: a cell where either frame departs from the target's background.
 *   A blank attempt scores zero, and drawing something the target does not have costs as much as leaving
 *   something out.
 * - Cells are compared by what a glance would see, their mean colour and how much of them is "ink", at two grid
 *   sizes. The coarse grid forgives a small shift or a slightly different size; the fine grid is what tells a
 *   close attempt from an exact one.
 *
 * It does not read text: two labels of the same length, size and colour score alike whatever they say.
 */
object PreviewMatchScore {
    /** Columns of the coarse and fine grids; rows follow from square cells. */
    const val COARSE_COLUMNS = 12
    const val FINE_COLUMNS = 36
    private const val COARSE_WEIGHT = 0.4

    /** A pixel this far from the background (0..1, in RGB) is ink. */
    private const val INK_DISTANCE = 0.06
    /** A cell with less ink than this in both frames is background and does not count. */
    private const val CONTENT_INK = 0.015
    /** Mean colours this far apart share nothing; likewise ink fractions. */
    private const val COLOR_SPAN = 0.30
    private const val INK_SPAN = 0.6
    /** What a match found one fine cell away is worth. */
    private const val NEIGHBOUR_WORTH = 0.85
    /** A cell scoring under this is drawn as a mismatch. */
    private const val MISMATCH_BELOW = 0.6

    /** Whether [frame] has anything drawn on it at all. A target that has not is one that has not rendered. */
    fun hasContent(frame: PixelFrame): Boolean {
        val background = backgroundOf(frame)
        var ink = 0
        for (p in frame.argb) if (distance(flatten(p, background), background) > INK_DISTANCE && ++ink > frame.argb.size / 400) return true
        return false
    }

    fun score(target: PixelFrame, attempt: PixelFrame): PreviewMatchResult {
        val background = backgroundOf(target)
        val coarse = grid(target, attempt, background, COARSE_COLUMNS)
        val fine = grid(target, attempt, background, FINE_COLUMNS)
        val score = COARSE_WEIGHT * coarse.score + (1 - COARSE_WEIGHT) * fine.score
        // Never round up to a win: 99.6% is not 100.
        val percent = (score * 100).toInt().coerceIn(0, 100)
        return PreviewMatchResult(percent, score, fine.columns, fine.rows, fine.mismatch)
    }

    private class Grid(val score: Double, val columns: Int, val rows: Int, val mismatch: BooleanArray)

    private fun grid(target: PixelFrame, attempt: PixelFrame, background: Int, columns: Int): Grid {
        val cell = max(1.0, target.width.toDouble() / columns)
        val rows = max(1, ceil(target.height / cell).toInt())
        // Four numbers a cell: mean red, green, blue and the ink fraction.
        val t = DoubleArray(columns * rows * 4)
        val a = DoubleArray(columns * rows * 4)
        val one = DoubleArray(4)
        for (row in 0 until rows) for (col in 0 until columns) {
            val x0 = (col * cell).roundToInt()
            val x1 = min(target.width, ((col + 1) * cell).roundToInt())
            val y0 = (row * cell).roundToInt()
            val y1 = min(target.height, ((row + 1) * cell).roundToInt())
            if (x1 <= x0 || y1 <= y0) continue
            val at = (row * columns + col) * 4
            summarize(target, null, background, x0, y0, x1, y1, one); one.copyInto(t, at)
            summarize(attempt, target, background, x0, y0, x1, y1, one); one.copyInto(a, at)
        }

        /** How alike cell [i] of [x] and cell [j] of [y] look, 0..1. */
        fun alike(x: DoubleArray, i: Int, y: DoubleArray, j: Int): Double {
            val xi = x[i * 4 + 3]; val yj = y[j * 4 + 3]
            // Something on one side and nothing on the other shares nothing, however faint the something is
            // (a line of small text barely moves a cell's mean colour). Otherwise ink is compared in proportion,
            // so half the text in a sparse cell costs what half the fill in a solid one does.
            if (xi < CONTENT_INK || yj < CONTENT_INK) return 0.0
            val color = sqrt(((x[i * 4] - y[j * 4]).sq() + (x[i * 4 + 1] - y[j * 4 + 1]).sq() + (x[i * 4 + 2] - y[j * 4 + 2]).sq()) / 3.0)
            val ink = abs(xi - yj) / max(xi, yj)
            return (1.0 - max(color / COLOR_SPAN, ink / INK_SPAN)).coerceIn(0.0, 1.0)
        }

        /**
         * Cell [i] of [x] against the same place in [y], or a neighbouring cell at a discount: on the fine grid
         * an element a few dp out of place lands one cell over, and that is a near miss, not a missing element.
         */
        fun best(x: DoubleArray, i: Int, y: DoubleArray): Double {
            var best = alike(x, i, y, i)
            if (columns != FINE_COLUMNS || best >= NEIGHBOUR_WORTH) return best
            val row = i / columns; val col = i % columns
            for (dr in -1..1) for (dc in -1..1) {
                val r = row + dr; val c = col + dc
                if ((dr == 0 && dc == 0) || r !in 0 until rows || c !in 0 until columns) continue
                best = max(best, NEIGHBOUR_WORTH * alike(x, i, y, r * columns + c))
            }
            return best
        }

        val mismatch = BooleanArray(columns * rows)
        var content = 0
        var total = 0.0
        for (i in 0 until columns * rows) {
            val inTarget = t[i * 4 + 3] >= CONTENT_INK
            val inAttempt = a[i * 4 + 3] >= CONTENT_INK
            if (!inTarget && !inAttempt) continue
            // What the target has here must be in the attempt; what only the attempt has must belong to the target.
            val similarity = if (inTarget) best(t, i, a) else best(a, i, t)
            content++
            total += similarity
            if (similarity < MISMATCH_BELOW) mismatch[i] = true
        }
        // Nothing drawn by either is not a match, it is nothing to compare: a target is never blank, so this is
        // two previews that have not rendered yet, and calling it 100% ended a real round in its first second.
        return Grid(if (content == 0) 0.0 else total / content, columns, rows, mismatch)
    }

    /**
     * Mean red, green, blue (0..1) and ink fraction of [frame] over a rectangle given in the TARGET's pixels.
     * An attempt of another size ([like] non-null and different) is sampled at the matching position.
     */
    private fun summarize(frame: PixelFrame, like: PixelFrame?, background: Int, x0: Int, y0: Int, x1: Int, y1: Int, out: DoubleArray) {
        val sx = if (like == null || like.width == frame.width) 1.0 else frame.width.toDouble() / like.width
        val sy = if (like == null || like.height == frame.height) 1.0 else frame.height.toDouble() / like.height
        var r = 0L; var g = 0L; var b = 0L; var ink = 0; var n = 0
        for (y in y0 until y1) {
            val fy = min(frame.height - 1, (y * sy).toInt())
            for (x in x0 until x1) {
                val p = flatten(frame.argb[fy * frame.width + min(frame.width - 1, (x * sx).toInt())], background)
                r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF
                if (distance(p, background) > INK_DISTANCE) ink++
                n++
            }
        }
        out[0] = r / (n * 255.0); out[1] = g / (n * 255.0); out[2] = b / (n * 255.0); out[3] = ink.toDouble() / n
    }

    /** A translucent pixel as it would look over [background], so an unpainted area reads as background. */
    private fun flatten(pixel: Int, background: Int): Int {
        val alpha = pixel ushr 24
        if (alpha == 0xFF) return pixel
        fun mix(shift: Int): Int {
            val over = (pixel shr shift) and 0xFF
            val under = (background shr shift) and 0xFF
            return (over * alpha + under * (0xFF - alpha)) / 0xFF
        }
        return (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }

    private fun distance(a: Int, b: Int): Double {
        val dr = ((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)
        val dg = ((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)
        val db = (a and 0xFF) - (b and 0xFF)
        return sqrt((dr * dr + dg * dg + db * db) / 3.0) / 255.0
    }

    /**
     * The colour the target is drawn on: the commonest one, to 16 levels a channel so anti-aliasing and a subtle
     * gradient do not split the vote. An unpainted (transparent) target counts as white.
     */
    internal fun backgroundOf(target: PixelFrame): Int {
        val votes = IntArray(4096)
        val step = max(1, target.argb.size / 40_000)
        var i = 0
        while (i < target.argb.size) {
            val p = flatten(target.argb[i], WHITE)
            votes[(((p shr 20) and 0xF) shl 8) or (((p shr 12) and 0xF) shl 4) or ((p shr 4) and 0xF)]++
            i += step
        }
        var best = 0
        for (k in votes.indices) if (votes[k] > votes[best]) best = k
        fun level(n: Int) = (n shl 4) or n
        return (0xFF shl 24) or (level((best shr 8) and 0xF) shl 16) or (level((best shr 4) and 0xF) shl 8) or level(best and 0xF)
    }

    private const val WHITE = -1

    private fun Double.sq() = this * this
}
