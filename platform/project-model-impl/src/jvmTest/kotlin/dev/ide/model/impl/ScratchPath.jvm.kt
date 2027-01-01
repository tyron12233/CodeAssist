package dev.ide.model.impl

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.io.path.deleteRecursively

// `/`-separated, as common code names every path; `Path.toString` answers backslashes on Windows.
actual fun scratchDir(name: String): String =
    Files.createTempDirectory(name).toAbsolutePath().toString().replace(File.separatorChar, '/')

@OptIn(kotlin.io.path.ExperimentalPathApi::class)
actual fun deleteTree(path: String) {
    runCatching { Paths.get(path).deleteRecursively() }
}
