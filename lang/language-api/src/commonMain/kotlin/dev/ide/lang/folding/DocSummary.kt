package dev.ide.lang.folding

/**
 * A doc comment as the one line it folds to when doc comments are shown rendered: its first sentence as
 * plain prose, the comment markers, tags and inline markup taken away.
 *
 * Written as a character walk, with no regular expression: this runs on the device, whose regex engine
 * rejects patterns the desktop one accepts.
 */
object DocSummary {
    private const val MAX_LENGTH = 100

    /**
     * The summary of [comment] (the whole comment, markers included), or null when it is not a doc comment
     * or says nothing before its first tag.
     */
    fun of(comment: String): String? {
        val trimmed = comment.trim()
        if (!trimmed.startsWith("/**") || !trimmed.endsWith("*/") || trimmed.length < 5) return null
        val prose = StringBuilder()
        for (raw in trimmed.substring(3, trimmed.length - 2).lines()) {
            val line = raw.trim().removePrefix("*").trim()
            // The description ends at the first block tag, or at the first blank line once it has begun.
            if (line.startsWith("@")) break
            if (line.isEmpty()) { if (prose.isNotEmpty()) break else continue }
            if (prose.isNotEmpty()) prose.append(' ')
            prose.append(line)
        }
        var text = collapseSpaces(stripMarkup(prose))
        if (text.isEmpty()) return null
        // The first sentence: up to a full stop that ends a word, not one inside `e.g.` or a version number.
        for (i in text.indices) {
            val c = text[i]
            if ((c == '.' || c == '!' || c == '?') && i + 1 < text.length && text[i + 1] == ' ') {
                text = text.substring(0, i + 1)
                break
            }
        }
        return if (text.length > MAX_LENGTH) text.substring(0, MAX_LENGTH - 1).trimEnd() + "…" else text
    }

    /**
     * [prose] without its inline markup: `{@code x}` and `{@link X}` become their content, a KDoc `[X]` or
     * `[text][X]` its first bracket, HTML tags and backticks go.
     */
    private fun stripMarkup(prose: CharSequence): String {
        val out = StringBuilder()
        var i = 0
        while (i < prose.length) {
            val c = prose[i]
            when {
                c == '{' && i + 1 < prose.length && prose[i + 1] == '@' -> {
                    val close = prose.indexOf('}', i)
                    if (close < 0) { out.append(c); i++; continue }
                    // Past the tag name to what it wraps.
                    var from = i + 2
                    while (from < close && !prose[from].isWhitespace()) from++
                    out.append(prose.subSequence(from, close).trim())
                    i = close + 1
                }
                c == '[' -> {
                    val close = prose.indexOf(']', i)
                    if (close < 0) { out.append(c); i++; continue }
                    out.append(prose.subSequence(i + 1, close))
                    i = close + 1
                    // `[text][reference]`: the reference is not prose.
                    if (i < prose.length && prose[i] == '[') {
                        val second = prose.indexOf(']', i)
                        if (second >= 0) i = second + 1
                    }
                }
                c == '<' && i + 1 < prose.length && (prose[i + 1].isLetter() || prose[i + 1] == '/') -> {
                    val close = prose.indexOf('>', i)
                    if (close < 0) { out.append(c); i++ } else i = close + 1
                }
                c == '`' -> i++
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    private fun collapseSpaces(text: String): String {
        val out = StringBuilder(text.length)
        var space = false
        for (c in text) {
            if (c.isWhitespace()) { space = out.isNotEmpty(); continue }
            if (space) out.append(' ')
            space = false
            out.append(c)
        }
        return out.toString()
    }
}
