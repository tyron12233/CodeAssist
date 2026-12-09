package dev.ide.store.bridge

import dev.ide.store.StoreCatalogSource
import dev.ide.store.StoreResult
import dev.ide.store.impl.fetchHttps
import dev.ide.store.impl.platform.StoreFs
import dev.ide.store.impl.platform.joinPath
import dev.ide.store.impl.platform.nowMillis
import dev.ide.store.impl.platform.parentPath
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Remote images as local files.
 *
 * The galleries decode files rather than URLs, so this is what turns a published screenshot or a
 * publisher's avatar into something a screen can draw. Three kinds, and they differ in ways that matter:
 * a published screenshot is anonymous and in a public bucket, a submission's is private and needs the
 * moderator's session, and an avatar is not in the store's buckets at all — it is wherever the identity
 * provider serves it, which is why that one is a plain HTTPS GET with its own limits.
 */
class StoreMediaCache(
    private val source: StoreCatalogSource,
    /** The store's cache directory, or null on a host with nowhere to write. */
    private val root: () -> String?,
    /**
     * Fetches a private submission image; answers null on a host with no moderation.
     *
     * A lambda rather than the adapter itself, so a host may declare this cache beside the rest of its
     * media handling and its moderation beside the rest of its moderation, in whichever order reads best.
     */
    private val moderation: () -> StoreModeration? = { null },
) {

    /**
     * One lock per lane.
     *
     * Two jobs at once. It deduplicates: a path always takes the same lane, so two cards asking for the
     * same screenshot download it once and the second finds the file already there. And it caps
     * concurrency: a flung list used to open a socket per visible card, and now opens at most one per lane.
     */
    private val lanes = List(MEDIA_LANES) { Mutex() }

    /**
     * A published screenshot, cached under the store's own directory keyed by its storage path.
     *
     * Published screenshot keys are version-scoped (`slug/version/shot-0.png`, written by approval), so
     * the bytes at a path never change and a cached file cannot go stale.
     */
    suspend fun screenshot(storagePath: String): String? = withContext(storeIo) {
        trimOnce()
        val cached = cachePath("media", storagePath) ?: return@withContext null
        // Safe outside the lane: a download only ever moves a finished file into place (see StoreHttp).
        if (isCached(cached)) return@withContext cached.also(::markUsed)
        laneFor(storagePath).withLock {
            // Re-checked inside the lane: whoever held it may have been fetching this very path.
            if (isCached(cached)) return@withLock cached.also(::markUsed)
            when (source.downloadMedia(storagePath, cached)) {
                is StoreResult.Ok -> cached
                // A screenshot that will not load is not worth an error surface: the gallery simply shows
                // the ones that did.
                else -> null
            }
        }
    }

    /**
     * A screenshot from a submission under review.
     *
     * Kept apart from [screenshot] because the bucket is different and so is the authority: this one is in
     * the PRIVATE uploads bucket and needs the moderator's session, which the anonymous download has no
     * way to present. The cache directory is separate too, so an image from a submission that is later
     * refused is not sitting under the same prefix as published art.
     */
    suspend fun submissionImage(storagePath: String): String? = withContext(storeIo) {
        trimOnce()
        val cached = cachePath("review", storagePath) ?: return@withContext null
        if (isCached(cached)) return@withContext cached.also(::markUsed)
        val fetched = moderation()?.downloadSubmissionImage(storagePath, cached) ?: false
        if (fetched) cached else null
    }

    /**
     * An avatar, by URL rather than by storage path.
     *
     * The URL is not the store's, so it gets three limits of its own: https only, a size cap, and a short
     * timeout. Re-fetched once a week even though the name has not changed, because a provider serves a
     * new picture from the same URL and caching on the URL alone would pin the first face forever.
     */
    suspend fun avatar(url: String): String? = withContext(storeIo) {
        trimOnce()
        if (!url.startsWith("https://")) return@withContext null
        val dir = root() ?: return@withContext null
        val cached = joinPath(dir, "store/avatars/${url.hashCode().toUInt().toString(16)}.img")
        if (isCached(cached) && nowMillis() - StoreFs.modifiedMillis(cached) < AVATAR_CACHE_MS) {
            return@withContext cached
        }
        laneFor(url).withLock {
            if (fetchHttps(url, cached, MAX_AVATAR_BYTES, AVATAR_TIMEOUT_MS)) cached else null
        }
    }

    /**
     * An image on one of Home's announcements: a path in the public media bucket (fetched like a screenshot,
     * the mirror first) or an `https` URL (fetched like an avatar, with the same limits).
     *
     * Unlike a published screenshot, an announcement's image path is chosen by an admin and can be uploaded
     * over, so a kept copy is re-fetched once it is a week old rather than trusted forever.
     */
    suspend fun announcementImage(src: String): String? = withContext(storeIo) {
        trimOnce()
        val external = src.startsWith("https://")
        if (!external && (src.contains(':') || src.startsWith("/") || src.split('/').any { it == ".." })) {
            return@withContext null
        }
        val dir = root() ?: return@withContext null
        val name = if (external) "${src.hashCode().toUInt().toString(16)}.img" else src.replace('/', '_')
        val cached = joinPath(dir, "store/announce/$name")
        val fresh = { isCached(cached) && nowMillis() - StoreFs.modifiedMillis(cached) < ANNOUNCE_CACHE_MS }
        if (fresh()) return@withContext cached
        laneFor(src).withLock {
            if (fresh()) return@withLock cached
            // Fetched beside the kept copy and moved over it, so a refresh that fails leaves the old image.
            val incoming = "$cached.part"
            parentPath(cached)?.let { StoreFs.mkdirs(it) }
            val ok = if (external) {
                fetchHttps(src, incoming, MAX_AVATAR_BYTES * 2, AVATAR_TIMEOUT_MS)
            } else {
                source.downloadMedia(src, incoming) is StoreResult.Ok
            }
            if (ok) {
                StoreFs.delete(cached)
                if (!StoreFs.rename(incoming, cached)) StoreFs.delete(incoming)
            } else {
                StoreFs.delete(incoming)
            }
            cached.takeIf { isCached(it) }
        }
    }

    private fun cachePath(kind: String, storagePath: String): String? =
        root()?.let { joinPath(it, "store/$kind/${storagePath.replace('/', '_')}") }

    private fun isCached(path: String): Boolean = StoreFs.isFile(path) && StoreFs.size(path) > 0

    /**
     * Move a hit's clock forward, so the trim's age reads as "last shown" rather than "first downloaded".
     *
     * At most once a day per file, which keeps a scrolling gallery from writing metadata on every frame.
     * Only for `media` and `review`: an avatar's and an announcement's age is their weekly refresh clock, and
     * bumping it would pin a stale picture forever. Those two are re-fetched while in use, so they stay young
     * for the trim anyway.
     */
    private fun markUsed(path: String) {
        val now = nowMillis()
        if (now - StoreFs.modifiedMillis(path) > TOUCH_AFTER_MS) StoreFs.setModifiedMillis(path, now)
    }

    /**
     * Start the size and age trim, once per process and per cache root, on the IO pool.
     *
     * On the first request rather than at construction, because [root] is not known yet when the host
     * builds this, and a trim that found no root would never run.
     */
    private fun trimOnce() {
        val dir = root() ?: return
        val first = trimLock.withLock { trimmedRoots.add(dir) }
        if (!first) return
        trimScope.launch { runCatching { trim(dir, nowMillis()) } }
    }

    /** Ran by [trimOnce]; internal so a test can run it against a directory of its own. */
    internal fun trim(root: String, now: Long): List<String> {
        val entries = TRIMMED_DIRS.flatMap { kind ->
            val dir = joinPath(root, "store/$kind")
            StoreFs.list(dir).mapNotNull { name ->
                val path = joinPath(dir, name)
                if (!StoreFs.isFile(path)) return@mapNotNull null
                CacheEntry(path, StoreFs.size(path), StoreFs.modifiedMillis(path))
            }
        }
        val doomed = planTrim(entries, now)
        doomed.forEach { StoreFs.delete(it) }
        return doomed
    }

    /** One file in the image caches, as the trim sees it. */
    internal data class CacheEntry(val path: String, val bytes: Long, val modifiedMillis: Long)

    /** The lane a path downloads in. Same path, same lane, which is what makes it deduplicate. */
    private fun laneFor(key: String): Mutex =
        lanes[(key.hashCode().toLong() and 0x7fffffffL).toInt() % lanes.size]

    internal companion object {
        /** Under the cache root: published art, review art, avatars, announcement images. */
        val TRIMMED_DIRS = listOf("media", "review", "avatars", "announce")

        /** A cached image nobody has shown for this long is removed. */
        const val MAX_UNUSED_MS = 30L * 24 * 60 * 60 * 1000

        /** The four directories together are held under this, oldest first out. */
        const val MAX_TOTAL_BYTES = 200L * 1024 * 1024

        /** A hit moves the file's clock at most this often. */
        const val TOUCH_AFTER_MS = 24L * 60 * 60 * 1000

        /** An unfinished download younger than this may still be in progress, so it is never touched. */
        const val PART_STALE_MS = 24L * 60 * 60 * 1000

        /** A file this young may be one a screen was just handed, so the size cap leaves it for next time. */
        const val RECENT_MS = 10L * 60 * 1000

        /**
         * Which of [entries] to delete, at [now].
         *
         * Three rules, in order: an unfinished download (`.part`) goes only once it is a day old, since a
         * younger one may still be written to; anything else unused for [MAX_UNUSED_MS] goes; then, if what
         * is left is still over [maxBytes], the oldest go until it is not, sparing anything from the last
         * few minutes.
         */
        fun planTrim(
            entries: List<CacheEntry>,
            now: Long,
            maxUnusedMs: Long = MAX_UNUSED_MS,
            maxBytes: Long = MAX_TOTAL_BYTES,
        ): List<String> {
            val doomed = ArrayList<String>()
            val kept = ArrayList<CacheEntry>()
            // In-flight downloads count toward the total but are never chosen to make room.
            var total = 0L
            for (e in entries) {
                val age = now - e.modifiedMillis
                when {
                    e.path.endsWith(".part") -> if (age > PART_STALE_MS) doomed += e.path else total += e.bytes
                    age > maxUnusedMs -> doomed += e.path
                    else -> { kept += e; total += e.bytes }
                }
            }
            if (total <= maxBytes) return doomed
            for (e in kept.sortedBy { it.modifiedMillis }) {
                if (total <= maxBytes) break
                if (now - e.modifiedMillis < RECENT_MS) continue
                doomed += e.path
                total -= e.bytes
            }
            return doomed
        }

        /** Roots already trimmed in this process. */
        private val trimmedRoots = HashSet<String>()
        private val trimLock = dev.ide.store.impl.platform.StoreLock()
        private val trimScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + storeIo)

        const val MEDIA_LANES = 4

        /** An avatar is a small square. Anything past this is not one. */
        const val MAX_AVATAR_BYTES = 2L * 1024 * 1024

        const val AVATAR_CACHE_MS = 7L * 24 * 60 * 60 * 1000

        const val AVATAR_TIMEOUT_MS = 8_000

        const val ANNOUNCE_CACHE_MS = 7L * 24 * 60 * 60 * 1000
    }
}
