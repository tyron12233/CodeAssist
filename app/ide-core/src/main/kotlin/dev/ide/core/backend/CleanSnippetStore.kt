package dev.ide.core.backend

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Keys of the Learn Compose snippets that have passed the preview's full error check, one file per scratch
 * project (`<scratch>/.platform/caches/learn-clean-snippets`), so a later visit to the same lesson can skip that
 * check. It is nearly all of a cold lowering: about 9 s of a 9 s lowering on an emulator, for a ten-line card.
 *
 * A key names everything the verdict depends on (see `LearnBackend.cleanSnippetKey`). A snippet is the only
 * source in its scratch, so nothing else can change it. The file lives in the scratch, so deleting the scratch
 * forgets every verdict along with the libraries they were made against. Only passes are stored: a snippet
 * that failed is checked again every time.
 */
internal class CleanSnippetStore {

    private val loaded = ConcurrentHashMap<Path, MutableSet<String>>()

    fun contains(scratchRoot: Path, key: String): Boolean = keys(scratchRoot).contains(key)

    fun add(scratchRoot: Path, key: String) {
        val keys = keys(scratchRoot)
        if (!keys.add(key)) return
        runCatching {
            val file = fileIn(scratchRoot)
            Files.createDirectories(file.parent)
            if (keys.size > MAX_KEYS) {
                // An interactive lesson adds a key for every edited version that passes, so the file is capped:
                // past it, start over. Forgetting a verdict only costs one more full check.
                keys.clear()
                keys.add(key)
                Files.write(file, "$key\n".toByteArray())
            } else {
                // Appended, not rewritten: a write cut short loses at most this key.
                Files.write(file, "$key\n".toByteArray(), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            }
        }
    }

    private fun keys(scratchRoot: Path): MutableSet<String> = loaded.getOrPut(scratchRoot.toAbsolutePath().normalize()) {
        val stored = runCatching { Files.readAllLines(fileIn(scratchRoot)) }.getOrDefault(emptyList())
        ConcurrentHashMap.newKeySet<String>().apply { stored.filterTo(this) { it.length == KEY_LENGTH } }
    }

    private fun fileIn(scratchRoot: Path): Path = scratchRoot.resolve(".platform/caches/learn-clean-snippets")

    companion object {
        /** A SHA-256 in hex. A shorter line is a write that was cut short, and is ignored. */
        const val KEY_LENGTH = 64

        /** Verdicts kept per scratch before the file starts over (about 130 KB). */
        const val MAX_KEYS = 2000

        fun key(vararg parts: String): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(parts.joinToString("\u0000").toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
