package dev.ide.deps.impl

/**
 * File names of `-SNAPSHOT` versions as a remote Maven repository stores them.
 *
 * A repository keeps a snapshot's files under timestamped names (`paper-api-1.21.4-R0.1-20250316.123456-42.jar`)
 * in the `1.21.4-R0.1-SNAPSHOT` directory, and that directory's `maven-metadata.xml` names the newest of each.
 * Asking for `paper-api-1.21.4-R0.1-SNAPSHOT.jar` itself is a 404 almost everywhere. A local Maven repository
 * (and this resolver's own cache) keeps the plain `-SNAPSHOT` name instead, which is what the paths here start
 * from.
 */
internal object MavenSnapshots {
    private const val SUFFIX = "-SNAPSHOT"
    private val SNAPSHOT_VERSION = Regex("""<snapshotVersion>(.*?)</snapshotVersion>""", RegexOption.DOT_MATCHES_ALL)
    private val CLASSIFIER = Regex("""<classifier>\s*([^<]*?)\s*</classifier>""")
    private val EXTENSION = Regex("""<extension>\s*([^<]*?)\s*</extension>""")
    private val VALUE = Regex("""<value>\s*([^<]*?)\s*</value>""")
    private val TIMESTAMP = Regex("""<timestamp>\s*([^<]*?)\s*</timestamp>""")
    private val BUILD_NUMBER = Regex("""<buildNumber>\s*([^<]*?)\s*</buildNumber>""")
    private val LOCAL_COPY = Regex("""<localCopy>\s*true\s*</localCopy>""")

    /** The version directory of [rel] (`group/path/name/1.0-SNAPSHOT`) when it is a snapshot's file, else null. */
    fun snapshotDir(rel: String): String? {
        val parts = rel.split('/')
        if (parts.size < 4) return null
        val version = parts[parts.size - 2]
        if (!version.endsWith(SUFFIX)) return null
        val name = parts[parts.size - 3]
        if (!parts.last().startsWith("$name-$version")) return null
        return parts.dropLast(1).joinToString("/")
    }

    fun isSnapshot(rel: String): Boolean = snapshotDir(rel) != null

    /**
     * [rel] with its file name rewritten to the timestamped one [metadata] (the version directory's
     * `maven-metadata.xml`) names for its classifier and extension, or null when [metadata] names none, as in
     * a repository that keeps the plain `-SNAPSHOT` name.
     */
    fun remoteRel(rel: String, metadata: String): String? {
        val dir = snapshotDir(rel) ?: return null
        if (LOCAL_COPY.containsMatchIn(metadata)) return null
        val parts = rel.split('/')
        val version = parts[parts.size - 2]
        val name = parts[parts.size - 3]
        val file = parts.last()
        val rest = file.removePrefix("$name-$version")          // "" + ".jar", or "-sources" + ".jar"
        val dot = rest.indexOf('.')
        if (dot < 0) return null
        val classifier = rest.substring(0, dot).removePrefix("-")
        val extension = rest.substring(dot + 1)

        val listed = SNAPSHOT_VERSION.findAll(metadata).map { it.groupValues[1] }.firstOrNull { entry ->
            (CLASSIFIER.find(entry)?.groupValues?.get(1) ?: "") == classifier &&
                EXTENSION.find(entry)?.groupValues?.get(1) == extension
        }?.let { VALUE.find(it)?.groupValues?.get(1) }?.takeIf { it.isNotEmpty() }
        // Older repositories (Maven 2 metadata) give only the newest timestamp and build number.
        val value = listed ?: run {
            val timestamp = TIMESTAMP.find(metadata)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() } ?: return null
            val build = BUILD_NUMBER.find(metadata)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() } ?: return null
            "${version.removeSuffix(SUFFIX)}-$timestamp-$build"
        }
        return "$dir/$name-$value$rest"
    }
}
