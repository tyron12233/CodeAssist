package dev.ide.android.support.tools

import com.android.tools.r8.ArchiveClassFileProvider
import com.android.tools.r8.ClassFileResourceProvider
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.ProgramResource
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/**
 * Process-wide cache of D8 [ClassFileResourceProvider]s for the library (bootclasspath) and desugaring-classpath
 * jars, mirroring AGP's `ClassFileProviderFactory` registered in the dex task's `sharedState`.
 *
 * Building a provider parses the jar's central directory and indexes its class descriptors ONCE; reusing the
 * same instance across D8 invocations means `android.jar` (~26 MB, thousands of classes) and every stable
 * library jar are opened and indexed a single time instead of re-parsed for every one of the dozens of library
 * archives a build dexes — the dominant cost of a cold `dexBuilder` (previously O(libraries²) jar opens, since
 * with desugaring each library also gets every other library as its classpath). D8 reads individual class bytes
 * lazily through the provider, so sharing costs only the retained descriptor index, not the class data.
 *
 * Keyed by path + size + mtime, so a rebuilt jar (rare) re-indexes rather than serving stale bytes. A dex
 * invocation takes its jars through a [lease]; see [DexClasspathCache] for what that guarantees. Thread-safe:
 * providers are shared across the parallel dex workers, and both `ArchiveClassFileProvider` (a
 * [java.util.zip.ZipFile] under the hood) and the retained descriptor set are safe for concurrent reads.
 */
internal object SharedDexClasspath {
    /** What the cache keeps between invocations, so a long multi-project session doesn't accumulate open archive
     *  handles without limit. Not a bound on one build: a bigger library set keeps all of its own jars. */
    private const val KEEP_ENTRIES = 384

    private val cache = DexClasspathCache(KEEP_ENTRIES) { jar ->
        runCatching { NonClosingArchiveProvider(ArchiveClassFileProvider(jar)) }.getOrNull()
    }

    /** Take the providers of one dex invocation; close the lease when that invocation has returned. */
    fun lease(): DexClasspathCache.Lease = cache.lease()

    /**
     * Close and drop the cached providers: each an open archive handle (a [java.util.zip.ZipFile]) plus the
     * retained class-descriptor index for android.jar or a library. The cache is otherwise process-wide and
     * held for the whole session, so this is how a host reclaims that standing heap + file descriptors between
     * builds or under memory pressure (see `AndroidSupport.releaseDexCaches`, wired to a build/preview service's
     * `onTrimMemory`). Providers rebuild lazily on the next lease, so the only re-cost after a clear is
     * re-indexing android.jar once. A provider a running invocation holds is left alone.
     */
    fun clear() = cache.clear()
}

/**
 * Opened jars shared by dex invocations, least recently used first out, holding about [keep] of them.
 *
 * Two rules keep a build with more jars than [keep] working. A provider is closed only while no [Lease] holds
 * it: closing one that a running D8 reads through fails that library ("D8 dexing failed"). And releasing a lease
 * trims the cache to [keep] or to the size of that lease, whichever is larger: every library of a build is
 * desugared against nearly the same jars in the same order, so trimming below that set would evict each jar just
 * before the next library asks for it, and re-index all of them for every library.
 */
internal class DexClasspathCache(
    private val keep: Int,
    private val open: (Path) -> ClassFileResourceProvider?,
) {
    private class Entry(val provider: ClassFileResourceProvider) {
        var leases = 0
        fun close() { (provider as? Closeable)?.let { runCatching { it.close() } } }
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(64, 0.75f, /* accessOrder = */ true)

    /** The providers one dex invocation reads through. They stay open until [close]. */
    inner class Lease : Closeable {
        private val held = LinkedHashSet<Entry>()

        /**
         * A shared provider for [jar], or null when it isn't an openable archive (a directory, missing, or a
         * zero-entry/corrupt zip); the caller then falls back to D8's `addLibraryFiles`/`addClasspathFiles`.
         */
        fun provider(jar: Path): ClassFileResourceProvider? {
            if (!Files.isRegularFile(jar)) return null
            val key = runCatching {
                val a = Files.readAttributes(jar, BasicFileAttributes::class.java)
                "$jar|${a.size()}|${a.lastModifiedTime().toMillis()}"
            }.getOrElse { jar.toString() }
            synchronized(lock) { entries[key]?.let { return hold(it) } }
            // Build outside the lock: indexing android.jar is slow, and holding the lock would serialize the
            // parallel dex workers on the first (cold) lookup. A lost race just builds a duplicate to discard.
            val built = Entry(open(jar) ?: return null)
            synchronized(lock) {
                entries[key]?.let { built.close(); return hold(it) }
                entries[key] = built
                return hold(built)
            }
        }

        private fun hold(entry: Entry): ClassFileResourceProvider {
            if (held.add(entry)) entry.leases++
            return entry.provider
        }

        override fun close() {
            synchronized(lock) {
                val size = held.size
                held.forEach { it.leases-- }
                held.clear()
                evict(maxOf(keep, size))
            }
        }
    }

    fun lease(): Lease = Lease()

    fun clear() = synchronized(lock) { evict(0) }

    /** Close the least recently used providers no lease holds until at most [limit] entries are left. */
    private fun evict(limit: Int) {
        val it = entries.values.iterator()
        while (entries.size > limit && it.hasNext()) {
            val entry = it.next()
            if (entry.leases > 0) continue
            it.remove()
            entry.close()
        }
    }
}

/**
 * Wraps an [ArchiveClassFileProvider] so D8's per-compilation `finished()` callback does NOT close the shared
 * archive — `ArchiveClassFileProvider.finished()` closes its `ZipFile`, which would break the next invocation
 * that reuses this provider. [DexClasspathCache] owns the lifecycle and closes it on eviction instead.
 */
private class NonClosingArchiveProvider(private val delegate: ArchiveClassFileProvider) : ClassFileResourceProvider, Closeable {
    override fun getClassDescriptors(): MutableSet<String> = delegate.classDescriptors
    override fun getProgramResource(descriptor: String): ProgramResource? = delegate.getProgramResource(descriptor)
    override fun finished(handler: DiagnosticsHandler) { /* shared across invocations: closing is the cache's job */ }
    override fun close() = delegate.close()
}
