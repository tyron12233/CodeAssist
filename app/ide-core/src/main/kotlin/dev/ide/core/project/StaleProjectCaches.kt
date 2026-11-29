package dev.ide.core.project

import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Per-project cache folders that older builds wrote and the current one never reads, because the cache moved to
 * the app's shared root (one copy per device instead of one per project). Nothing deleted them, so a project
 * opened before a move kept its copy for good: on a desktop with a few Compose projects that was over a gigabyte.
 *
 * Only for engines that open projects WITH a shared cache root (the Android and desktop project managers): with
 * no shared root the download cache is legitimately per project. Not for the iOS app either, whose native
 * analysis still keeps its index in the project.
 */
object StaleProjectCaches {

    /** Folders, relative to a project root, that no current code reads. */
    private val UNUSED = listOf(
        ".platform/caches/index", // the library index; now `caches/index` under the shared root
        ".platform/caches/kotlin-ext", // the Kotlin jar scan; now `caches/kotlin-ext` under the shared root
        ".platform/caches/preview-aar", // AARs unpacked for the preview; now `caches/preview-aar` under the shared root
    )

    /** The per-project download cache of older builds, and its negative cache. Still live when an imported
     *  `.caproj` bundled its libraries there, so these are stale only while no library points inside them. */
    private const val DOWNLOADS = ".platform/caches/resolved-deps"
    private const val DOWNLOAD_MISSES = ".platform/caches/resolved-deps-misses"

    /** The stale cache folders under [projectRoot] that exist. */
    fun staleDirs(projectRoot: Path): List<Path> {
        // A linked `.platform` or `.platform/caches` points somewhere else (perhaps the shared store), and a walk
        // through it would delete what lives there: leave the whole project alone.
        if (linkOnPath(projectRoot, ".platform/caches")) return emptyList()
        val out = UNUSED.map { projectRoot.resolve(it) }
            .filterTo(ArrayList()) { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }
        val downloads = projectRoot.resolve(DOWNLOADS)
        if (Files.isDirectory(downloads, LinkOption.NOFOLLOW_LINKS) && !librariesReferToDir(projectRoot, downloads)) {
            out.add(downloads)
            projectRoot.resolve(DOWNLOAD_MISSES).takeIf { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }?.let { out.add(it) }
        }
        return out
    }

    /**
     * Delete the stale cache folders of every project in [projectRoots]; returns the bytes freed. A folder that
     * can't be fully removed leaves only what it couldn't delete, and the next run tries again.
     */
    fun prune(projectRoots: List<Path>): Long {
        var freed = 0L
        for (root in projectRoots) for (dir in staleDirs(root)) freed += deleteTree(dir)
        return freed
    }

    /**
     * Whether any path the project's library table records lies under [dir]. `libraries.json` stores each root
     * absolute, or relative to the project root (`../../.platform/caches/resolved-deps/…` names the shared
     * cache). Every string in the file is checked, not just the known keys: a path missed here would delete a
     * library the project still uses, while a false match only keeps a folder for another day. An unreadable
     * file counts as a reference for the same reason.
     */
    private fun librariesReferToDir(projectRoot: Path, dir: Path): Boolean {
        val file = projectRoot.resolve(".platform/libraries.json")
        if (!Files.isRegularFile(file)) return false
        // Not Files.readString: Android has it only from API 33.
        val text = runCatching { String(Files.readAllBytes(file), Charsets.UTF_8) }.getOrElse { return true }
        // Compared as REAL paths: the same folder can be named two ways (`/sdcard/...` and
        // `/storage/emulated/0/...` on Android), and a textual mismatch would delete jars still in use.
        val targets = listOfNotNull(dir.toAbsolutePath().normalize(), realPath(dir))
        return JSON_STRING.findAll(text).any { m ->
            val value = m.groupValues[1].replace("\\\\", "\\").replace("\\/", "/")
            if ("resolved-deps" !in value) return@any false
            val path = runCatching { Paths.get(value) }.getOrNull() ?: return@any false
            val absolute = (if (path.isAbsolute) path else projectRoot.resolve(path)).toAbsolutePath().normalize()
            val candidates = listOfNotNull(absolute, realPath(absolute))
            candidates.any { c -> targets.any { c.startsWith(it) } }
        }
    }

    /** [p] with every link resolved, or null when it doesn't exist (then only its normalized form can match). */
    private fun realPath(p: Path): Path? = runCatching { p.toRealPath() }.getOrNull()

    /** Whether any folder from [root] down [rel] (inclusive) is a symbolic link. */
    private fun linkOnPath(root: Path, rel: String): Boolean {
        var p = root
        for (part in rel.split('/')) {
            p = p.resolve(part)
            if (Files.isSymbolicLink(p)) return true
        }
        return false
    }

    private val JSON_STRING = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")

    /** Delete [dir] and everything in it, carrying on past what can't be removed; returns the bytes removed. */
    private fun deleteTree(dir: Path): Long {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return 0L
        var freed = 0L
        runCatching {
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (runCatching { Files.delete(file) }.isSuccess) freed += attrs.size()
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE

                override fun postVisitDirectory(d: Path, exc: java.io.IOException?): FileVisitResult {
                    runCatching { Files.delete(d) }
                    return FileVisitResult.CONTINUE
                }
            })
        }
        return freed
    }
}
