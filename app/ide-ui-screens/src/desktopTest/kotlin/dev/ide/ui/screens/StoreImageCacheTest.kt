package dev.ide.ui.screens

import androidx.compose.ui.graphics.ImageBitmap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

class StoreImageCacheTest {

    @Test
    fun aLargerDecodeServesASmallerBox() {
        val big = ImageBitmap(512, 512)
        StoreImageCache.put("t/a.png", 512, 512, big)
        assertSame(big, StoreImageCache.get("t/a.png", 256, 256))
        assertNull(StoreImageCache.get("t/a.png", 1024, 1024), "a smaller decode must not stand in for a bigger box")
        assertNull(StoreImageCache.get("t/a.png-other", 64, 64), "keys are per path, not prefixes of each other")
    }

    @Test
    fun theBudgetEvictsLeastRecentlyUsed() {
        // 2048 x 2048 x 4 = 16 MB each; the budget is 48 MB, so the fourth put evicts the least recently used.
        val one = ImageBitmap(2048, 2048); StoreImageCache.put("t/1", 2048, 2048, one)
        StoreImageCache.put("t/2", 2048, 2048, ImageBitmap(2048, 2048))
        StoreImageCache.put("t/3", 2048, 2048, ImageBitmap(2048, 2048))
        assertNotNull(StoreImageCache.get("t/1", 2048, 2048)) // touch 1, so 2 is now the oldest
        StoreImageCache.put("t/4", 2048, 2048, ImageBitmap(2048, 2048))
        assertNotNull(StoreImageCache.get("t/1", 2048, 2048))
        assertNull(StoreImageCache.get("t/2", 2048, 2048))
    }

    @Test
    fun bucketsRoundUpTo64() {
        assertEquals(0, StoreImageCache.bucket(0))
        assertEquals(64, StoreImageCache.bucket(1))
        assertEquals(192, StoreImageCache.bucket(168))
    }
}
