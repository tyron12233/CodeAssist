package dev.ide.ui.backend

import androidx.compose.runtime.Immutable

/** A run of one display line in one kind (output, error, echoed input, system note) and one ANSI [style]. */
@Immutable
class ConsoleSpan(val text: String, val kind: ConsoleChunkKind, val style: AnsiStyle = AnsiStyle.PLAIN)

/**
 * One display line of console text: its text in [parts], each part keeping the kind it came from (a prompt and
 * the input typed after it share a line) and the ANSI style the program gave it. No line break inside, and no
 * escape or control characters.
 */
@Immutable
class ConsoleLine(val parts: List<ConsoleSpan>) {
    val text: String get() = if (parts.size == 1) parts[0].text else parts.joinToString("") { it.text }

    /** True when the line is one unstyled part, which a view can draw as plain text. */
    val isPlain: Boolean get() = parts.isEmpty() || (parts.size == 1 && parts[0].style == AnsiStyle.PLAIN)
}

/**
 * Cuts [transcript] into display lines the way a terminal would show it, so the console can lay out only the
 * lines on screen. A whole transcript runs to a megabyte, and measured as one paragraph it held the main thread
 * for seconds on every update.
 *
 * ANSI escape sequences are read out first, each kind of chunk with its own [AnsiParser] (stdout and stderr are
 * separate streams), so a color a program sets carries across its lines until it resets it, and a sequence split
 * between two chunks still parses. The line keeps a cursor, as a terminal does: `\r` goes back to the start of the
 * line and `\b` back one, and what is written there overwrites what was, which is how a progress bar redraws
 * itself in place; erase in line (`ESC[K`, `ESC[1K`, `ESC[2K`) and moving along it (`ESC[nG`, `ESC[nC`, `ESC[nD`)
 * work on the same cursor. Moving between lines or clearing the screen is not followed.
 *
 * A line longer than [maxLineChars] is cut into pieces of at most that many characters, so one huge line (a
 * program that never prints a newline) can't become the same single paragraph; the cursor then works within the
 * last piece. A transcript ending in `\n` has no empty last line.
 */
fun consoleLines(transcript: List<ConsoleChunk>, maxLineChars: Int = MAX_CONSOLE_LINE_CHARS): List<ConsoleLine> =
    ConsoleScreen(maxLineChars).apply { feed(transcript) }.finish()

/**
 * [transcript] as plain text the way the console shows it: escapes taken out and carriage returns, backspaces and
 * erases applied, but with no hard wrapping. What a copy of the console, or a reader of its output, should get.
 */
fun consoleText(transcript: List<ConsoleChunk>): String {
    val screen = ConsoleScreen(Int.MAX_VALUE).apply { feed(transcript) }
    val open = screen.lineOpen
    val lines = screen.finish()
    if (lines.isEmpty()) return ""
    return lines.joinToString("\n") { it.text } + if (open) "" else "\n"
}

/** Long enough for any real line of output, short enough that one line lays out in well under a frame. */
const val MAX_CONSOLE_LINE_CHARS = 2_000

/** The furthest column a cursor move pads an unfinished line out to: wider than any terminal. */
private const val MAX_PAD_COLUMN = 1_000

/** The finished lines so far and the one being written, with its cursor. */
private class ConsoleScreen(private val maxLineChars: Int) {
    private val lines = ArrayList<ConsoleLine>()
    private var parts = ArrayList<ConsoleSpan>(1)
    private var length = 0
    private var cursor = 0

    /** Whether the line being written holds anything, so the text didn't end on a newline. */
    val lineOpen: Boolean get() = length > 0

    fun feed(transcript: List<ConsoleChunk>) {
        val parsers = arrayOfNulls<AnsiParser>(ConsoleChunkKind.entries.size)
        for (chunk in transcript) {
            val kind = chunk.kind
            val parser = parsers[kind.ordinal] ?: AnsiParser().also { parsers[kind.ordinal] = it }
            parser.feed(chunk.text, csi = { final, params -> control(final, params, kind) }) { text, style -> text(text, kind, style) }
        }
    }

    fun finish(): List<ConsoleLine> {
        if (length > 0) endLine()
        return lines
    }

    /** Visible text, with its line breaks, carriage returns and backspaces still in it. */
    private fun text(text: String, kind: ConsoleChunkKind, style: AnsiStyle) {
        var run = 0
        for (i in text.indices) {
            val c = text[i]
            if (c != '\n' && c != '\r' && c != '\b') continue
            write(text, run, i, kind, style)
            when (c) {
                '\n' -> endLine()
                '\r' -> cursor = 0
                else -> if (cursor > 0) cursor--
            }
            run = i + 1
        }
        write(text, run, text.length, kind, style)
    }

    private fun control(final: Char, params: String, kind: ConsoleChunkKind) {
        val n = params.substringBefore(';').toIntOrNull()
        when (final) {
            'K' -> when (n ?: 0) {
                0 -> truncate(cursor)
                1 -> blank(minOf(cursor + 1, length), kind)
                2 -> { blank(cursor, kind); truncate(cursor) }
            }
            'G' -> moveTo((n ?: 1) - 1, kind)
            'C' -> moveTo(cursor + maxOf(n ?: 1, 1), kind)
            'D' -> cursor = maxOf(0, cursor - maxOf(n ?: 1, 1))
        }
    }

    private fun write(text: String, from: Int, to: Int, kind: ConsoleChunkKind, style: AnsiStyle) {
        var i = from
        while (i < to) {
            // Hard-wrap a line that outgrows the cap, piece by piece.
            if (cursor >= maxLineChars) endLine()
            val n = minOf(maxLineChars - cursor, to - i)
            put(text.substring(i, i + n), kind, style)
            i += n
        }
    }

    /** Writes [piece] at the cursor: appended at the end of the line, over what is there anywhere else. */
    private fun put(piece: String, kind: ConsoleChunkKind, style: AnsiStyle) {
        val end = cursor + piece.length
        if (cursor == length) {
            append(parts, piece, kind, style)
        } else {
            val after = if (end < length) slice(end, length) else emptyList()
            parts = slice(0, cursor)
            append(parts, piece, kind, style)
            for (s in after) append(parts, s.text, s.kind, s.style)
        }
        cursor = end
        length = maxOf(length, end)
    }

    private fun moveTo(column: Int, kind: ConsoleChunkKind) {
        // Padding past the line's end is bounded, so `ESC[999999999G` can't allocate a gigabyte of spaces.
        val target = column.coerceIn(0, minOf(maxOf(length, MAX_PAD_COLUMN), maxOf(maxLineChars - 1, 0)))
        if (target > length) {
            cursor = length
            put(" ".repeat(target - length), kind, AnsiStyle.PLAIN)
        }
        cursor = target
    }

    private fun truncate(at: Int) {
        if (at >= length) return
        parts = slice(0, at)
        length = at
        cursor = minOf(cursor, at)
    }

    /** Erases the first [count] characters of the line to spaces, as a terminal erases, leaving the cursor. */
    private fun blank(count: Int, kind: ConsoleChunkKind) {
        if (count <= 0) return
        val saved = cursor
        cursor = 0
        put(" ".repeat(count), kind, AnsiStyle.PLAIN)
        cursor = saved
    }

    /** The line's characters [from] until [to], as parts. */
    private fun slice(from: Int, to: Int): ArrayList<ConsoleSpan> {
        val out = ArrayList<ConsoleSpan>(parts.size)
        var offset = 0
        for (p in parts) {
            val start = offset
            val stop = offset + p.text.length
            offset = stop
            if (stop <= from) continue
            if (start >= to) break
            val a = maxOf(from, start) - start
            val b = minOf(to, stop) - start
            out.add(if (a == 0 && b == p.text.length) p else ConsoleSpan(p.text.substring(a, b), p.kind, p.style))
        }
        return out
    }

    private fun append(into: ArrayList<ConsoleSpan>, piece: String, kind: ConsoleChunkKind, style: AnsiStyle) {
        if (piece.isEmpty()) return
        val last = into.lastOrNull()
        if (last != null && last.kind == kind && last.style == style) into[into.lastIndex] = ConsoleSpan(last.text + piece, kind, style)
        else into.add(ConsoleSpan(piece, kind, style))
    }

    private fun endLine() {
        lines.add(ConsoleLine(parts))
        parts = ArrayList(1)
        length = 0
        cursor = 0
    }
}
