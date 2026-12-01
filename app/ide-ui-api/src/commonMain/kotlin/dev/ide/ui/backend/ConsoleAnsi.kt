package dev.ide.ui.backend

/**
 * The text style an ANSI SGR sequence (`ESC[…m`) leaves in effect: the foreground and background colors and the
 * attribute [flags]. A color is [DEFAULT] (the console's own), a palette index `0..255` (0–15 the standard and
 * bright colors, 16–231 the 6×6×6 cube, 232–255 the gray ramp), or a 24-bit color [RGB]` or 0xRRGGBB`. Mapping
 * them to real colors is the UI's job, since the palette depends on the theme.
 */
data class AnsiStyle(val fg: Int = DEFAULT, val bg: Int = DEFAULT, val flags: Int = 0) {
    fun has(flag: Int): Boolean = flags and flag != 0

    companion object {
        val PLAIN = AnsiStyle()
        const val DEFAULT = -1
        const val RGB = 0x1000000
        const val BOLD = 1
        const val DIM = 2
        const val ITALIC = 4
        const val UNDERLINE = 8
        const val INVERSE = 16
        const val CONCEAL = 32
        const val STRIKE = 64

        fun isRgb(color: Int): Boolean = color >= RGB
    }
}

/**
 * Reads ANSI escape sequences out of console text a piece at a time, as a program writes it: [feed] hands back
 * the visible text in runs of one [AnsiStyle], with every escape sequence taken out. SGR sequences change the
 * style; any other CSI sequence (cursor movement, erase) goes to [feed]'s `csi` callback, in order with the text,
 * for a caller that keeps a cursor; the rest (window titles, hyperlinks' targets, charset switches) is dropped,
 * so none of it shows as `[2K` garbage. The style carries from one [feed] to the next, as does a sequence cut
 * between two of them.
 */
class AnsiParser {
    var style: AnsiStyle = AnsiStyle.PLAIN
        private set

    /** The start of a sequence the last [feed] ended inside, joined to the front of the next one. */
    private var pending: String? = null

    /**
     * Reads [text], calling [emit] for each run of visible text and [csi] for each CSI sequence other than SGR,
     * with its final byte (`K`, `G`, `A`…) and its parameter bytes. Private sequences (`ESC[?25l`) are dropped.
     */
    fun feed(
        text: String,
        csi: ((final: Char, params: String) -> Unit)? = null,
        emit: (text: String, style: AnsiStyle) -> Unit,
    ) {
        val s = pending?.let { pending = null; it + text } ?: text
        if (s.indexOf(ESC) < 0) {
            if (s.isNotEmpty()) emit(s, style)
            return
        }
        var i = 0
        var run = 0
        while (i < s.length) {
            if (s[i] != ESC) { i++; continue }
            if (i > run) emit(s.substring(run, i), style)
            val end = sequenceEnd(s, i)
            if (end < 0) {
                pending = s.substring(i)
                return
            }
            if (end - i >= 3 && s[i + 1] == '[' && s[end - 1] in '\u0040'..'\u007e') {
                if (s[end - 1] == 'm') applySgr(s, i + 2, end - 1)
                else if (csi != null && s[i + 2] !in "<=>?") csi(s[end - 1], s.substring(i + 2, end - 1))
            }
            i = end
            run = i
        }
        if (run < s.length) emit(s.substring(run), style)
    }

    /**
     * The index just past the escape sequence that starts at [start], or -1 when [s] ends inside it (and it is
     * still short enough to be a real one). A malformed sequence ends where it stops making sense, so a stray
     * ESC costs only itself and what was read as its parameters.
     */
    private fun sequenceEnd(s: String, start: Int): Int {
        val n = s.length
        if (start + 1 >= n) return -1
        val limit = start + MAX_SEQUENCE
        when (s[start + 1]) {
            '[' -> {
                // CSI: parameter bytes 0x30–0x3F, intermediate bytes 0x20–0x2F, one final byte 0x40–0x7E.
                var j = start + 2
                while (j < n && j < limit) {
                    val c = s[j]
                    when (c) {
                        in '@'..'~' -> return j + 1
                        in ' '..'?' -> j++
                        else -> return j
                    }
                }
                return if (j >= limit) j else -1
            }
            ']', 'P', '_', '^', 'X' -> {
                // OSC, DCS, APC, PM, SOS: a string ended by BEL (OSC only, by convention) or ST (ESC \).
                var j = start + 2
                while (j < n && j < limit) {
                    val c = s[j]
                    if (c == BEL) return j + 1
                    if (c == ESC) return if (j + 1 >= n) -1 else if (s[j + 1] == '\\') j + 2 else j
                    j++
                }
                return if (j >= limit) j else -1
            }
            else -> {
                // Two-character and nF sequences: intermediates 0x20–0x2F, then a final byte 0x30–0x7E.
                var j = start + 1
                while (j < n && s[j] in ' '..'/') j++
                if (j >= n) return -1
                return if (s[j] in '0'..'~') j + 1 else start + 1
            }
        }
    }

    private fun applySgr(s: String, from: Int, to: Int) {
        if (from < to && s[from] in "<=>?") return // a private sequence that happens to end in `m` (xterm modifyOtherKeys)
        if (from >= to) { style = AnsiStyle.PLAIN; return }
        var fg = style.fg
        var bg = style.bg
        var flags = style.flags
        val groups = s.substring(from, to).split(';')
        var k = 0
        while (k < groups.size) {
            val sub = groups[k].split(':')
            val code = if (sub[0].isEmpty()) 0 else sub[0].toIntOrNull()
            when (code) {
                null -> {}
                0 -> { fg = AnsiStyle.DEFAULT; bg = AnsiStyle.DEFAULT; flags = 0 }
                1 -> flags = flags or AnsiStyle.BOLD
                2 -> flags = flags or AnsiStyle.DIM
                3 -> flags = flags or AnsiStyle.ITALIC
                4, 21 -> flags = if (sub.getOrNull(1) == "0") flags and AnsiStyle.UNDERLINE.inv() else flags or AnsiStyle.UNDERLINE
                7 -> flags = flags or AnsiStyle.INVERSE
                8 -> flags = flags or AnsiStyle.CONCEAL
                9 -> flags = flags or AnsiStyle.STRIKE
                22 -> flags = flags and (AnsiStyle.BOLD or AnsiStyle.DIM).inv()
                23 -> flags = flags and AnsiStyle.ITALIC.inv()
                24 -> flags = flags and AnsiStyle.UNDERLINE.inv()
                27 -> flags = flags and AnsiStyle.INVERSE.inv()
                28 -> flags = flags and AnsiStyle.CONCEAL.inv()
                29 -> flags = flags and AnsiStyle.STRIKE.inv()
                in 30..37 -> fg = code - 30
                39 -> fg = AnsiStyle.DEFAULT
                in 40..47 -> bg = code - 40
                49 -> bg = AnsiStyle.DEFAULT
                in 90..97 -> fg = code - 90 + 8
                in 100..107 -> bg = code - 100 + 8
                38, 48, 58 -> {
                    val color: Int?
                    if (sub.size > 1) {
                        // Colon form: 38:5:n, or 38:2:r:g:b, or 38:2:<colorspace>:r:g:b.
                        color = when (sub[1]) {
                            "5" -> sub.getOrNull(2)?.toIntOrNull()?.takeIf { it in 0..255 }
                            "2" -> if (sub.size >= 6) rgb(sub[3], sub[4], sub[5]) else if (sub.size == 5) rgb(sub[2], sub[3], sub[4]) else null
                            else -> null
                        }
                    } else {
                        // Semicolon form: the color's parts are the groups that follow.
                        when (groups.getOrNull(k + 1)) {
                            "5" -> { color = groups.getOrNull(k + 2)?.toIntOrNull()?.takeIf { it in 0..255 }; k += 2 }
                            "2" -> { color = rgb(groups.getOrNull(k + 2), groups.getOrNull(k + 3), groups.getOrNull(k + 4)); k += 4 }
                            else -> color = null
                        }
                    }
                    if (color != null) when (code) {
                        38 -> fg = color
                        48 -> bg = color
                        // 58 (underline color) is read so its parts aren't taken for codes, but not shown.
                    }
                }
            }
            k++
        }
        style = if (fg == AnsiStyle.DEFAULT && bg == AnsiStyle.DEFAULT && flags == 0) AnsiStyle.PLAIN else AnsiStyle(fg, bg, flags)
    }

    private fun rgb(r: String?, g: String?, b: String?): Int? {
        val rv = r?.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        val gv = g?.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        val bv = b?.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        return AnsiStyle.RGB or (rv shl 16) or (gv shl 8) or bv
    }

    companion object {
        const val ESC = '\u001b'
        private const val BEL = '\u0007'

        /** Longer than any real sequence (an OSC 8 hyperlink with a long URL), so a stray ESC can't swallow the rest. */
        private const val MAX_SEQUENCE = 4096
    }
}

/** [text] with its ANSI escape sequences taken out: what a terminal would show, minus the colors. */
fun stripAnsi(text: String): String {
    if (text.indexOf(AnsiParser.ESC) < 0) return text
    val out = StringBuilder(text.length)
    AnsiParser().feed(text) { t, _ -> out.append(t) }
    return out.toString()
}
