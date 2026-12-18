package dev.ide.ui

/**
 * [path] reduced to one spelling per file, for telling whether two paths name the same file without asking the
 * file system: `.` and `..` resolved, doubled and trailing slashes dropped, and Android's names for the shared
 * storage (`/sdcard`, `/mnt/sdcard`, `/storage/self/primary`) folded into `/storage/emulated/0`, which they all
 * lead to.
 */
fun filePathKey(path: String): String {
    val unified = path.replace('\\', '/')
    val absolute = unified.startsWith('/')
    val parts = ArrayList<String>()
    for (part in unified.split('/')) {
        when (part) {
            "", "." -> {}
            ".." -> if (parts.isNotEmpty() && parts.last() != "..") parts.removeAt(parts.lastIndex) else if (!absolute) parts += part
            else -> parts += part
        }
    }
    val joined = (if (absolute) "/" else "") + parts.joinToString("/")
    for (alias in SHARED_STORAGE_ALIASES) {
        if (joined == alias || joined.startsWith("$alias/")) return SHARED_STORAGE + joined.removePrefix(alias)
    }
    return joined
}

private const val SHARED_STORAGE = "/storage/emulated/0"
private val SHARED_STORAGE_ALIASES = listOf("/sdcard", "/mnt/sdcard", "/storage/self/primary", "/mnt/user/0/primary")
