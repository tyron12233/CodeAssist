package dev.ide.android.debug

import android.os.Build
import android.os.Process
import dev.ide.android.support.tools.D8InProcessDexer
import dev.ide.build.DebugLaunch
import dev.ide.build.DebugLauncher
import dev.ide.build.InterpretRunRequest
import dev.ide.build.JdwpListenLine
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Debugs a console program on ART: dexes its classpath and starts it in a forked `dalvikvm` with ART's JVMTI
 * plugin and libjdwp as its agent, listening on a loopback port and suspended until the debugger attaches.
 *
 * The program's own class folders are dexed on every launch; each library jar once, cached under [cacheDir] by
 * its content. The original folders and jars follow the dex files on the classpath, because ART's class loader
 * reads resources from plain folders and archives: a program's resources resolve as they would on a JVM.
 */
class ArtDebugLauncher(
    private val vm: String,
    private val libDir: String,
    private val androidJar: Path,
    private val cacheDir: Path,
    private val workDir: Path,
) : DebugLauncher {

    override fun launch(request: InterpretRunRequest): DebugLaunch {
        if (request.instanceMain) throw IllegalStateException("Debugging a main() that is not static is not supported yet.")
        val dex = dexClasspath(request.classpath)
        val resources = request.classpath.filter { Files.exists(it) }.map { it.toString() }
        val port = ServerSocket(0).use { it.localPort }
        val command = listOf(
            vm,
            "-Xmx$HEAP_MB" + "m",
            "-Xplugin:$libDir/libopenjdkjvmti.so",
            "-agentpath:$libDir/libjdwp.so=transport=dt_socket,server=y,suspend=y,address=127.0.0.1:$port",
            "-Djava.io.tmpdir=${workDir.resolve("tmp").also { Files.createDirectories(it) }}",
            "-cp", (dex + resources).joinToString(":"),
            request.mainClass,
        ) + request.args
        val process = ProcessBuilder(command).start()
        val stdout = process.inputStream.bufferedReader()
        val first = stdout.readLine()
        val announced = first?.let(JdwpListenLine::portOf)
        if (announced == null) {
            process.destroyForcibly()
            val err = runCatching { process.errorStream.bufferedReader().readText() }.getOrDefault("")
            throw IllegalStateException("The debug VM did not start: ${first ?: err.ifBlank { "no output" }}")
        }
        return DebugLaunch(process, announced, stdout)
    }

    /** The dex files to put on the fork's classpath: the program's folders dexed fresh, the jars from the cache. */
    private fun dexClasspath(classpath: List<Path>): List<String> {
        val out = ArrayList<String>()
        val folders = classpath.filter { it.isDirectory() }
        val classFiles = folders.flatMap { dir -> Files.walk(dir).use { s -> s.filter { it.isRegularFile() && it.extension == "class" }.toList() } }
        if (classFiles.isNotEmpty()) {
            val programDex = workDir.resolve("program-dex")
            programDex.toFile().deleteRecursively()
            Files.createDirectories(programDex)
            dex(classFiles, programDex, "the program")
            out += dexFiles(programDex)
        }
        for (jar in classpath.filter { it.isRegularFile() && it.extension in setOf("jar", "zip") }) {
            val cached = cacheDir.resolve(keyOf(jar))
            if (!Files.isDirectory(cached) || dexFiles(cached).isEmpty()) {
                val staging = cacheDir.resolve(keyOf(jar) + ".tmp")
                staging.toFile().deleteRecursively()
                Files.createDirectories(staging)
                dex(listOf(jar), staging, jar.fileName.toString())
                cached.toFile().deleteRecursively()
                Files.move(staging, cached)
            }
            out += dexFiles(cached)
        }
        return out
    }

    private fun dex(inputs: List<Path>, outDir: Path, what: String) {
        val result = D8InProcessDexer().dex(inputs, androidJar, minApi = Build.VERSION.SDK_INT, release = false, outDir = outDir, threads = 0, desugaredLibConfig = null)
        if (!result.success) {
            throw IllegalStateException("Could not prepare $what for debugging:\n" + result.log.takeLast(20).joinToString("\n"))
        }
    }

    /**
     * The `classes*.dex` files in [dir], made read-only: Android 14 and later refuse to load a dex file the app
     * could still write (it aborts the forked VM before `main`).
     */
    private fun dexFiles(dir: Path): List<String> =
        Files.list(dir).use { s -> s.filter { it.fileName.toString().matches(Regex("classes\\d*\\.dex")) }.sorted().toList() }
            .onEach { it.toFile().setWritable(false, false) }
            .map { it.toString() }

    /** A jar's cache key: its path, size and modification time, so a replaced library is dexed again. */
    private fun keyOf(jar: Path): String {
        val attrs = Files.readAttributes(jar, java.nio.file.attribute.BasicFileAttributes::class.java)
        val text = "${jar.toAbsolutePath()}|${attrs.size()}|${attrs.lastModifiedTime().toMillis()}|${Build.VERSION.SDK_INT}"
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
    }

    companion object {
        private const val HEAP_MB = 512

        /** A launcher for this device, or null where ART ships no JDWP agent to load (before Android 10). */
        fun forDevice(androidJar: Path, cacheDir: Path, workDir: Path): ArtDebugLauncher? {
            val bits64 = Process.is64Bit()
            val vm = if (bits64) "/apex/com.android.art/bin/dalvikvm64" else "/apex/com.android.art/bin/dalvikvm32"
            val lib = if (bits64) "/apex/com.android.art/lib64" else "/apex/com.android.art/lib"
            val present = listOf(vm, "$lib/libjdwp.so", "$lib/libopenjdkjvmti.so").all { File(it).exists() }
            return if (present) ArtDebugLauncher(vm, lib, androidJar, cacheDir, workDir) else null
        }
    }
}
