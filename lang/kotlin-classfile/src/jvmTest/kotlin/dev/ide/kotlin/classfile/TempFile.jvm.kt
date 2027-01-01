package dev.ide.kotlin.classfile

import java.io.File

actual fun writeTempFile(name: String, bytes: ByteArray): String? = runCatching {
    val file = File.createTempFile(name, ".bin")
    file.deleteOnExit()
    file.writeBytes(bytes)
    // `/`-separated like every path in common code; `absolutePath` answers backslashes on Windows.
    file.absolutePath.replace(File.separatorChar, '/')
}.getOrNull()
