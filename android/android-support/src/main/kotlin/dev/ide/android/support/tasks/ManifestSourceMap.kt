package dev.ide.android.support.tasks

import dev.ide.android.support.tools.ToolResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Points aapt2's errors in the manifest it linked back at the user's own manifest.
 *
 * The link reads the build's merged (and, on a debug build, instrumented) manifest under `build/`, so an error
 * in it, such as a reference to a resource that does not exist, named that copy and its line. Opening it opened
 * a second, generated AndroidManifest.xml, and an edit there was gone after the next build.
 *
 * The merger rewrites the file, so its lines do not match the source's. A line is placed by its text when the
 * merged line appears as it is in a source manifest, else by the resource the message names (`@string/nope`);
 * when neither finds it, the error names the main manifest without a line.
 */
internal object ManifestSourceMap {
    private val LOCATED = Regex("""^(.+?)(?::(\d+))?: ((?:error|warn(?:ing)?): .+)$""", RegexOption.IGNORE_CASE)
    private val RESOURCE = Regex("""\bresource (?:[\w.]+:)?(\w+)/([\w.$-]+)""")

    /**
     * [result] with each line that locates something in [linked] rewritten to [sources], the manifests merged
     * into it, highest priority first and the module's main manifest last.
     */
    fun remapped(result: ToolResult, linked: Path, sources: List<Path>): ToolResult {
        val target = real(linked)
        if (result.log.none { locatedIn(it, target) != null }) return result
        val manifests = sources.map(::norm).filter { Files.isRegularFile(it) }.distinct()
        if (manifests.isEmpty()) return result
        val linkedLines = lines(norm(linked))
        val sourceLines = manifests.associateWith(::lines)
        return result.copy(log = result.log.map { raw ->
            val m = locatedIn(raw, target) ?: return@map raw
            val message = m.groupValues[3]
            val merged = m.groupValues[2].toIntOrNull()?.let { linkedLines.getOrNull(it - 1) }
            val (file, line) = place(merged, message, sourceLines) ?: (manifests.last() to null)
            "$file${line?.let { ":$it" } ?: ""}: $message"
        })
    }

    private fun locatedIn(raw: String, target: Path): MatchResult? {
        val m = LOCATED.matchEntire(raw.trim()) ?: return null
        // Compared as real paths: aapt2 may print the file under another name for the same place (a symlinked
        // temp dir, `/sdcard` for `/storage/emulated/0`).
        val path = runCatching { real(Paths.get(m.groupValues[1])) }.getOrNull() ?: return null
        return m.takeIf { path == target }
    }

    /** The source manifest and 1-based line for an error on [mergedLine] saying [message], or null. */
    private fun place(mergedLine: String?, message: String, sources: Map<Path, List<String>>): Pair<Path, Int>? {
        val text = mergedLine?.trim().orEmpty()
        if (text.isNotEmpty() && text != "/>" && text != ">") {
            for ((file, lines) in sources) {
                val i = lines.indexOfFirst { it.trim() == text }
                if (i >= 0) return file to i + 1
            }
        }
        val ref = RESOURCE.find(message)?.let { "@${it.groupValues[1]}/${it.groupValues[2]}" } ?: return null
        val refPattern = Regex("""@\+?${Regex.escape(ref.removePrefix("@"))}(?![\w.])""")
        for ((file, lines) in sources) {
            val i = lines.indexOfFirst { refPattern.containsMatchIn(it) }
            if (i >= 0) return file to i + 1
        }
        return null
    }

    private fun lines(file: Path): List<String> =
        runCatching { String(Files.readAllBytes(file), Charsets.UTF_8).lines() }.getOrDefault(emptyList())

    private fun norm(p: Path): Path = p.toAbsolutePath().normalize()

    private fun real(p: Path): Path = runCatching { p.toRealPath() }.getOrElse { norm(p) }
}
