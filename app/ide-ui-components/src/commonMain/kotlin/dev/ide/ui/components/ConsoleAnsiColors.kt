package dev.ide.ui.components

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import dev.ide.ui.backend.AnsiStyle
import dev.ide.ui.backend.ConsoleChunkKind
import dev.ide.ui.backend.ConsoleLine

/**
 * Turns an [AnsiStyle] into a [SpanStyle] on the run console's background [consoleBg]. The 16 standard colors
 * come from a dark or a light terminal palette to match the theme, and any foreground that would nearly vanish
 * against what it is drawn on (black text on the dark console, white on the light one, a 256-color gray) is
 * pushed toward contrast just enough to read, keeping its hue.
 */
@Immutable
class ConsoleAnsiColors(private val isDark: Boolean, private val consoleBg: Color) {
    private val base16 = if (isDark) DARK else LIGHT

    fun color(index: Int): Color = when {
        AnsiStyle.isRgb(index) -> Color(0xFF000000 or (index and 0xFFFFFF).toLong())
        index < 16 -> base16[index]
        index < 232 -> {
            val n = index - 16
            Color(CUBE[n / 36], CUBE[n / 6 % 6], CUBE[n % 6])
        }
        else -> (8 + (index - 232) * 10).let { Color(it, it, it) }
    }

    /** The style for text a program styled [style], in a part whose unstyled color is [plain]. */
    fun spanStyle(style: AnsiStyle, plain: Color): SpanStyle {
        var fg = if (style.fg == AnsiStyle.DEFAULT) plain else color(style.fg)
        var bg = if (style.bg == AnsiStyle.DEFAULT) Color.Unspecified else color(style.bg)
        if (style.has(AnsiStyle.INVERSE)) {
            val swapped = if (bg == Color.Unspecified) consoleBg else bg
            bg = fg
            fg = swapped
        }
        val under = if (bg == Color.Unspecified) consoleBg else bg
        if (style.fg != AnsiStyle.DEFAULT || bg != Color.Unspecified) fg = readable(fg, under)
        if (style.has(AnsiStyle.DIM)) fg = fg.copy(alpha = fg.alpha * 0.6f)
        if (style.has(AnsiStyle.CONCEAL)) fg = Color.Transparent
        val decorations = buildList {
            if (style.has(AnsiStyle.UNDERLINE)) add(TextDecoration.Underline)
            if (style.has(AnsiStyle.STRIKE)) add(TextDecoration.LineThrough)
        }
        return SpanStyle(
            color = fg,
            background = bg,
            fontWeight = if (style.has(AnsiStyle.BOLD)) FontWeight.Bold else null,
            fontStyle = if (style.has(AnsiStyle.ITALIC)) FontStyle.Italic else null,
            textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
        )
    }

    /** [line] as styled text, each part in its ANSI style over [plain], the color for text of its kind. */
    fun annotate(line: ConsoleLine, plain: (ConsoleChunkKind) -> Color): AnnotatedString = buildAnnotatedString {
        for (p in line.parts) {
            val base = plain(p.kind)
            if (p.style == AnsiStyle.PLAIN) {
                withStyle(SpanStyle(color = base)) { append(p.text) }
                continue
            }
            val span = spanStyle(p.style, base)
            // Text layout paints no background behind spaces that end a line, so a colored block (`ESC[42m  `,
            // a status bar's padding) vanished; a no-break space is drawn like a space and gets its background.
            val text = if (span.background != Color.Unspecified) p.text.replace(' ', ' ') else p.text
            withStyle(span) { append(text) }
        }
    }

    /** [fg], moved toward black or white (whichever [bg] is further from) until it reaches [MIN_CONTRAST]. */
    private fun readable(fg: Color, bg: Color): Color {
        val bgLum = bg.luminance()
        if (contrast(fg.luminance(), bgLum) >= MIN_CONTRAST) return fg
        val toward = if (bgLum > 0.5f) Color.Black else Color.White
        for (step in 1..10) {
            val c = lerp(fg, toward, step / 10f)
            if (contrast(c.luminance(), bgLum) >= MIN_CONTRAST) return c
        }
        return toward
    }

    private fun contrast(a: Float, b: Float): Float = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)

    override fun equals(other: Any?): Boolean = other is ConsoleAnsiColors && other.isDark == isDark && other.consoleBg == consoleBg
    override fun hashCode(): Int = isDark.hashCode() * 31 + consoleBg.hashCode()

    private companion object {
        const val MIN_CONTRAST = 3f
        val CUBE = intArrayOf(0, 95, 135, 175, 215, 255)

        // Black, red, green, yellow, blue, magenta, cyan, white, then the bright eight: the usual terminal
        // palettes for a dark and a light background.
        val DARK = listOf(
            0xFF000000, 0xFFCD3131, 0xFF0DBC79, 0xFFE5E510, 0xFF2472C8, 0xFFBC3FBC, 0xFF11A8CD, 0xFFE5E5E5,
            0xFF666666, 0xFFF14C4C, 0xFF23D18B, 0xFFF5F543, 0xFF3B8EEA, 0xFFD670D6, 0xFF29B8DB, 0xFFFFFFFF,
        ).map(::Color)
        val LIGHT = listOf(
            0xFF000000, 0xFFCD3131, 0xFF00BC00, 0xFF949800, 0xFF0451A5, 0xFFBC05BC, 0xFF0598BC, 0xFF555555,
            0xFF666666, 0xFFCD3131, 0xFF14CE14, 0xFFB5BA00, 0xFF0451A5, 0xFFBC05BC, 0xFF0598BC, 0xFFA5A5A5,
        ).map(::Color)
    }
}
