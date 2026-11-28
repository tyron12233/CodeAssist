package dev.ide.preview.realview.hook

import dev.ide.platform.log.Log
import java.io.File
import java.security.MessageDigest

/**
 * The [AttrTable] a raw-layout render needs (platform + every library's + the project's `<attr>` declarations),
 * built once and kept: parsing every library's `values.xml` (Material alone is megabytes) took about a second, and
 * merging per render was most of a raw inflate.
 *
 * - The platform table is parsed from the bundled `attrs.xml` once per process.
 * - The libraries' table is keyed by their folders' PATHS alone (an exploded AAR never changes in place; a new
 *   version unpacks elsewhere) and also kept on disk under [cacheDir], so a restarted `:preview` reads one file.
 * - The project's own folders are signed by each values file's (path, mtime, size), as they change while editing.
 */
class AttrTableCache(private val cacheDir: File, private val platform: () -> AttrTable) {

    private val log = Log.logger("ide.preview")
    private var platformTable: AttrTable? = null
    private var libraryKey: String? = null
    private var libraryTable: AttrTable? = null
    private var mergedKey: String? = null
    private var merged: AttrTable? = null

    @Synchronized
    fun get(libraryDirs: List<File>, projectDirs: List<File>, pkg: String): AttrTable {
        val t0 = System.nanoTime()
        val base = platformTable ?: platform().also { platformTable = it }
        val libKey = digest("libs v1|$pkg|" + libraryDirs.joinToString("|") { it.path })
        val libs = libraryTable?.takeIf { libraryKey == libKey } ?: loadLibraries(libKey, libraryDirs, pkg).also {
            libraryKey = libKey; libraryTable = it
        }
        val projectFiles = projectDirs.flatMap { valuesFiles(it) }
        val key = libKey + "|" + projectFiles.joinToString("|") { "${it.path}:${it.lastModified()}:${it.length()}" }
        merged?.takeIf { mergedKey == key }?.let { return it }
        val into = HashMap<String, AttrTable.Attr>()
        for (f in projectFiles) runCatching { f.inputStream().use { AttrTable.parse(it, pkg, into) } }
        val table = base + libs + AttrTable(into)
        mergedKey = key; merged = table
        log.info("raw-layout attrs: ${table.size} attributes (${libraryDirs.size} libraries, ${projectFiles.size} project files) in ${(System.nanoTime() - t0) / 1_000_000}ms")
        return table
    }

    private fun loadLibraries(key: String, dirs: List<File>, pkg: String): AttrTable {
        val disk = File(cacheDir, "attrs-$key.txt")
        if (disk.isFile) runCatching { return disk.reader().use { AttrTable.read(it) } }
            .onFailure { log.warn("attr cache unreadable, reparsing: ${it.message}") }
        val into = HashMap<String, AttrTable.Attr>()
        for (dir in dirs) for (f in valuesFiles(dir)) runCatching { f.inputStream().use { AttrTable.parse(it, pkg, into) } }
        val table = AttrTable(into)
        runCatching {
            cacheDir.mkdirs()
            cacheDir.listFiles { f -> f.name.startsWith("attrs-") && f.name.endsWith(".txt") }?.forEach { it.delete() }
            val tmp = File(cacheDir, "attrs-$key.tmp")
            tmp.writer().use { table.write(it) }
            tmp.renameTo(disk)
        }
        return table
    }

    private fun valuesFiles(dir: File): List<File> =
        dir.listFiles { f -> f.isDirectory && f.name.startsWith("values") }.orEmpty().sortedBy { it.name }
            .flatMap { folder -> folder.listFiles { f -> f.name.endsWith(".xml") }.orEmpty().sortedBy { it.name } }

    private fun digest(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
}
