package dev.ide.ui.screens

import androidx.compose.ui.graphics.ImageBitmap

/**
 * The decoded store images (icons, screenshots, avatars) the screens have drawn recently, so an item that
 * scrolls back into view, or a listing opened a second time, draws at once instead of reading its file and
 * decoding it again.
 *
 * Before this, every image was decoded at full size (a phone screenshot is 6.5 MB decoded at the median,
 * 40 MB at worst) and dropped the moment its card left composition, so a carousel flung back and forth
 * re-decoded the same files over and over and held ~200 MB of bitmaps on a 1 GB phone. Images are now
 * decoded at the size they are drawn ([dev.ide.ui.editor.preview.decodeImageBytesSampled]) and kept here
 * under a byte budget, least recently used first out.
 *
 * Touched only from the main thread (composition and the `produceState` bodies around their decode), so it
 * needs no locking.
 */
internal object StoreImageCache {

    /** What the cache may hold, in decoded bytes. About a screen and a half of cards at display size. */
    private const val BUDGET_BYTES = 48L * 1024 * 1024

    private class Entry(val bitmap: ImageBitmap, val coverWidth: Int, val coverHeight: Int) {
        val bytes: Long get() = bitmap.width.toLong() * bitmap.height * 4
    }

    // Insertion order is recency: a hit is removed and re-added at the end, eviction takes from the front.
    private val entries = LinkedHashMap<String, Entry>()
    private var total = 0L

    // A remote storage path to the cached file it was downloaded to. Strings only; a resolved file never moves.
    private val files = HashMap<String, String>()

    /** The file [remote] was last resolved to, so a card re-entering composition does not wait on a lookup. */
    fun file(remote: String): String? = files[remote]

    fun rememberFile(remote: String, file: String) {
        if (files.size > 4096) files.clear()
        files[remote] = file
    }

    /**
     * A decode of [path] good enough for a [coverWidth] x [coverHeight] box: one made for a box at least that
     * large. Null when there is none.
     */
    fun get(path: String, coverWidth: Int, coverHeight: Int): ImageBitmap? {
        val key = entries.entries.firstOrNull { (k, e) ->
            k.startsWith("$path|") && e.coverWidth >= coverWidth && e.coverHeight >= coverHeight
        }?.key ?: return null
        val entry = entries.remove(key)!!
        entries[key] = entry
        return entry.bitmap
    }

    /** Any decode of [path], to draw while one of the right size is made. Null when there is none. */
    fun any(path: String): ImageBitmap? =
        entries.entries.lastOrNull { it.key.startsWith("$path|") }?.value?.bitmap

    fun put(path: String, coverWidth: Int, coverHeight: Int, bitmap: ImageBitmap) {
        val key = "$path|$coverWidth|$coverHeight"
        entries.remove(key)?.let { total -= it.bytes }
        val entry = Entry(bitmap, coverWidth, coverHeight)
        // One image bigger than the whole budget is drawn but not kept: it would evict everything else.
        if (entry.bytes > BUDGET_BYTES) return
        entries[key] = entry
        total += entry.bytes
        while (total > BUDGET_BYTES && entries.isNotEmpty()) {
            val oldest = entries.keys.first()
            total -= entries.remove(oldest)!!.bytes
        }
    }

    /**
     * Round a measured size up to a 64 px step, so a card a few pixels different from the last one that drew
     * the same image reuses its decode instead of making another.
     */
    fun bucket(px: Int): Int = if (px <= 0) 0 else ((px + 63) / 64) * 64
}
