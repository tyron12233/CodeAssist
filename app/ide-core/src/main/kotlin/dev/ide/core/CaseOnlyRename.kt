package dev.ide.core

import java.nio.file.Files
import java.nio.file.Path

/**
 * Renaming a file to the same name in different letter case (`Example` to `example`), where the file system
 * ignores case: Android's shared storage, where projects live, and Windows and macOS by default.
 *
 * There the new name already "exists", because it names the file being renamed. A rename that asked
 * `Files.exists` first refused it as taken, and one that went ahead did nothing at all: `Files.move` sees one
 * file under two names and returns without touching it.
 */
internal object CaseOnlyRename {

    /**
     * Whether renaming [source] to its sibling [dest] changes only the letter case of an entry the file system
     * holds once. False where case is told apart and [dest] is an entry of its own, which is a real conflict.
     */
    fun applies(source: Path, dest: Path): Boolean {
        val from = source.fileName?.toString() ?: return false
        val to = dest.fileName?.toString() ?: return false
        if (from == to || !from.equals(to, ignoreCase = true)) return false
        val parent = source.parent ?: return false
        if (dest.parent != parent || !Files.exists(dest)) return false
        return to !in entryNames(parent)
    }

    /**
     * Rename [source] to [dest], for a pair [applies] answered true for. A plain rename changes the case on
     * the file systems this has been tried on; where the directory still lists the old name afterwards, the
     * entry goes through a name of its own on the way. Throws when the entry ends up under neither.
     */
    fun move(source: Path, dest: Path) {
        val parent = source.parent ?: throw java.io.IOException("$source has no parent")
        val to = dest.fileName.toString()
        if (source.toFile().renameTo(dest.toFile()) && to in entryNames(parent)) return
        val aside = generateSequence(0) { it + 1 }
            .map { parent.resolve(".$to.renaming$it") }
            .first { !Files.exists(it) }
        Files.move(source, aside)
        try {
            Files.move(aside, dest)
        } catch (e: Exception) {
            runCatching { Files.move(aside, source) }
            throw e
        }
        if (to !in entryNames(parent)) throw java.io.IOException("the file system kept the name ${source.fileName}")
    }

    private fun entryNames(dir: Path): Set<String> =
        Files.list(dir).use { s -> s.map { it.fileName.toString() }.collect(java.util.stream.Collectors.toSet()) }
}
