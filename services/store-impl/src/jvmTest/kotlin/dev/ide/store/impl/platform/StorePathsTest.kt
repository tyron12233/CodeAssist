package dev.ide.store.impl.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The store's paths are strings separated by `/`, on every host. Windows is where that has to be made true:
 * the JDK answers `\` there, and a path helper that only knows `/` then finds no parent and no containing
 * directory. Every archive was refused as unsafe and no cache file was ever written.
 */
class StorePathsTest {

    @Test
    fun aParentIsEverythingBeforeTheLastSeparator() {
        assertEquals("/data/store", parentPath("/data/store/feed.json"))
        assertEquals("/data/store", parentPath("/data/store/media/"))
        assertNull(parentPath("feed.json"), "a bare name has no parent")
        assertNull(parentPath("/feed.json"))
    }

    @Test
    fun aPathFromAWindowsDriveHasAParentToo() {
        assertEquals("C:/Users/me/store", parentPath("C:\\Users\\me\\store\\feed.json"))
        assertEquals("C:/Users/me/store", parentPath("C:/Users/me/store/feed.json"))
        assertEquals("C:/Users/me", parentPath("C:\\Users\\me/store"), "the two separators can arrive mixed")
    }

    @Test
    fun aBackslashInANameElsewhereIsPartOfTheName() {
        assertEquals("/data/store", parentPath("/data/store/odd\\name.txt"))
    }

    @Test
    fun theSeamAnswersPathsSeparatedBySlash() {
        val temp = StoreFs.tempPath("store-paths-", ".tmp")
        assertTrue('\\' !in temp, "a temp path: $temp")
        val canonical = StoreFs.canonicalPath(joinPath(temp, "child"))
        assertTrue('\\' !in canonical, "a canonical path: $canonical")
        assertTrue(canonical.startsWith(StoreFs.canonicalPath(temp) + "/"), "a child is under its parent: $canonical")
    }
}
