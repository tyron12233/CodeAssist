package dev.ide.lang.kotlin.compile

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * A jar shipped as the classpath resource [resource] and extracted to a real file on demand, for consumers
 * that need one on disk.
 *
 * An extracted copy outlives the app version that wrote it: the temp directory is the app's cache directory on
 * a device, which an update keeps. So [cached] puts each copy in a directory named by its content, and an
 * update that ships a different jar extracts it instead of finding the old one under the same name.
 */
internal class BundledJar(private val resource: String, private val fileName: String, private val cacheName: String) {

    @Volatile private var cachedPath: Path? = null

    /** False only in a stripped-down test classpath. */
    fun isBundled(): Boolean = BundledJar::class.java.getResource(resource) != null

    /** The jar in the process-wide temp cache under [tempRoot], or null when the resource is absent. */
    fun cached(tempRoot: Path = Paths.get(System.getProperty("java.io.tmpdir"))): Path? {
        cachedPath?.let { if (it.startsWith(tempRoot) && Files.isRegularFile(it)) return it }
        return runCatching {
            val bytes = BundledJar::class.java.getResourceAsStream(resource)?.use { it.readBytes() } ?: return null
            val key = MessageDigest.getInstance("SHA-256").digest(bytes).take(8)
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            val dir = tempRoot.resolve("codeassist").resolve(cacheName).resolve(key)
            val target = dir.resolve(fileName)
            if (!Files.isRegularFile(target) || Files.size(target) != bytes.size.toLong()) {
                Files.createDirectories(dir)
                val tmp = Files.createTempFile(dir, cacheName, ".tmp")
                Files.write(tmp, bytes)
                runCatching { Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE) }
                    .getOrElse { Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING) }
            }
            target.also { cachedPath = it }
        }.getOrNull()
    }
}
