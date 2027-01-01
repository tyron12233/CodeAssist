package dev.ide.store.bridge

import dev.ide.store.StoreCatalogSource
import dev.ide.store.bridge.StoreMediaCache.CacheEntry
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The image caches live under the app's storage root, not its cache directory, so nothing but this trim
 * ever removes them. Pinned here: age goes first, size second and oldest first, and an unfinished download
 * is left alone until it is clearly abandoned.
 */
class StoreMediaCacheTrimTest {

    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000
    private val mb = 1024L * 1024

    @Test
    fun unusedForAMonthIsRemovedAndRecentUseIsKept() {
        val doomed = StoreMediaCache.planTrim(
            listOf(
                CacheEntry("/c/store/media/old.png", 10, now - 31 * day),
                CacheEntry("/c/store/media/used.png", 10, now - 2 * day),
            ),
            now,
        )
        assertEquals(listOf("/c/store/media/old.png"), doomed)
    }

    @Test
    fun overTheCapTheOldestGoFirstUntilItFits() {
        val doomed = StoreMediaCache.planTrim(
            listOf(
                CacheEntry("/c/newest", 80 * mb, now - 1 * day),
                CacheEntry("/c/oldest", 80 * mb, now - 20 * day),
                CacheEntry("/c/middle", 80 * mb, now - 10 * day),
            ),
            now,
            maxBytes = 200 * mb,
        )
        assertEquals(listOf("/c/oldest"), doomed, "240 MB minus the oldest 80 is under 200")
    }

    @Test
    fun aDownloadInProgressIsNeverTouchedButAnAbandonedOneIs() {
        val doomed = StoreMediaCache.planTrim(
            listOf(
                CacheEntry("/c/a.png.123.part", 300 * mb, now - 60_000),
                CacheEntry("/c/b.png.456.part", 1, now - 2 * day),
                CacheEntry("/c/c.png", 1 * mb, now - 2 * day),
            ),
            now,
            maxBytes = 200 * mb,
        )
        // The live .part pushes the total over the cap, so the one finished file is evicted to make room,
        // but the .part itself is not a candidate.
        assertEquals(setOf("/c/b.png.456.part", "/c/c.png"), doomed.toSet())
    }

    @Test
    fun aFileJustHandedToAScreenSurvivesTheSizeCap() {
        val doomed = StoreMediaCache.planTrim(
            listOf(CacheEntry("/c/just-now", 300 * mb, now - 60_000)),
            now,
            maxBytes = 200 * mb,
        )
        assertTrue(doomed.isEmpty())
    }

    @Test
    fun theTrimWalksTheFourCacheDirectoriesAndNothingElse() {
        val root = kotlin.io.path.createTempDirectory("store-media-trim").toFile()
        try {
            val stamp = System.currentTimeMillis()
            fun file(rel: String, age: Long) = File(root, rel).apply {
                parentFile.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3))
                setLastModified(stamp - age)
            }
            val oldMedia = file("store/media/a.png", 40 * day)
            val oldAvatar = file("store/avatars/b.img", 40 * day)
            val oldReview = file("store/review/c.png", 40 * day)
            val oldAnnounce = file("store/announce/d.png", 40 * day)
            val freshMedia = file("store/media/e.png", 1 * day)
            val baseline = file("store/baselines/f.zip", 400 * day)

            val cache = StoreMediaCache(StoreCatalogSource.Unconfigured, root = { root.absolutePath })
            cache.trim(root.absolutePath, stamp)

            assertFalse(oldMedia.exists())
            assertFalse(oldAvatar.exists())
            assertFalse(oldReview.exists())
            assertFalse(oldAnnounce.exists())
            assertTrue(freshMedia.exists())
            assertTrue(baseline.exists(), "the trim reached outside the image caches")
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * A screenshot hit moves the file's clock so its age means "last shown". An avatar hit must not: its
     * age is the weekly refresh clock, and bumping it would pin the first picture forever.
     */
    @Test
    fun aScreenshotHitBumpsItsAgeAndAnAvatarHitDoesNot() {
        val root = kotlin.io.path.createTempDirectory("store-media-bump").toFile()
        try {
            val twoDaysAgo = System.currentTimeMillis() - 2 * day
            val url = "https://example.invalid/me.png"
            val shot = File(root, "store/media/a_b.png")
            val avatar = File(root, "store/avatars/${url.hashCode().toUInt().toString(16)}.img")
            for (f in listOf(shot, avatar)) {
                f.parentFile.mkdirs()
                f.writeBytes(byteArrayOf(1, 2, 3))
                f.setLastModified(twoDaysAgo)
            }
            val cache = StoreMediaCache(StoreCatalogSource.Unconfigured, root = { root.absolutePath })

            kotlinx.coroutines.runBlocking {
                // As files, not strings: the cache joins with `/`, and `absolutePath` answers `\` on Windows.
                assertEquals(shot.absoluteFile, cache.screenshot("a/b.png")?.let { File(it).absoluteFile })
                assertEquals(avatar.absoluteFile, cache.avatar(url)?.let { File(it).absoluteFile })
            }

            assertTrue(shot.lastModified() > twoDaysAgo + day, "the hit did not move the screenshot's clock")
            assertEquals(twoDaysAgo / 1000, avatar.lastModified() / 1000, "the avatar's refresh clock moved")
        } finally {
            root.deleteRecursively()
        }
    }
}
