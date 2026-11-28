package dev.ide.core.backend

import dev.ide.testkit.withTempDir
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CleanSnippetStoreTest {

    @Test
    fun aVerdictSurvivesANewStoreAndATornLineIsIgnored() {
        withTempDir("clean-snippets") { scratch ->
            val key = CleanSnippetStore.key("1", "3.48.0", "compose:1.11.2", "@Composable fun A() {}")
            CleanSnippetStore().add(scratch, key)

            // A new store is a new app launch: it reads the verdicts back from the scratch.
            assertTrue(CleanSnippetStore().contains(scratch, key), "a stored verdict is read back")

            // A write cut short leaves part of a key; it must never match anything.
            val file = scratch.resolve(".platform/caches/learn-clean-snippets")
            Files.write(file, key.take(20).toByteArray(), StandardOpenOption.APPEND)
            val reread = CleanSnippetStore()
            assertTrue(reread.contains(scratch, key))
            assertFalse(reread.contains(scratch, key.take(20)))
        }
    }

    @Test
    fun everyPartOfTheKeyMatters() {
        val base = CleanSnippetStore.key("1", "3.48.0", "compose:1.11.2", "code")
        assertNotEquals(base, CleanSnippetStore.key("2", "3.48.0", "compose:1.11.2", "code"), "rule version")
        assertNotEquals(base, CleanSnippetStore.key("1", "3.49.0", "compose:1.11.2", "code"), "app version")
        assertNotEquals(base, CleanSnippetStore.key("1", "3.48.0", "compose:1.12.0", "code"), "libraries")
        assertNotEquals(base, CleanSnippetStore.key("1", "3.48.0", "compose:1.11.2", "code "), "snippet text")
        // Parts are separated, so moving text between them can't produce the same key.
        assertNotEquals(CleanSnippetStore.key("ab", "c"), CleanSnippetStore.key("a", "bc"))
    }
}

class CleanSnippetStoreCapTest {

    @Test
    fun theFileStartsOverPastItsCap() {
        withTempDir("clean-snippets-cap") { scratch ->
            val store = CleanSnippetStore()
            val keys = (0..CleanSnippetStore.MAX_KEYS).map { CleanSnippetStore.key("snippet $it") }
            keys.forEach { store.add(scratch, it) }
            val file = scratch.resolve(".platform/caches/learn-clean-snippets")
            val lines = Files.readAllLines(file)
            assertTrue(lines.size <= CleanSnippetStore.MAX_KEYS, "capped at ${lines.size} lines")
            assertTrue(CleanSnippetStore().contains(scratch, keys.last()), "the newest verdict survives the reset")
        }
    }
}
