package dev.ide.android.support.tools

import dev.ide.lang.jdt.compat.InstalledAppMain
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a forked VM needs to run a tool out of the installed app under the app's own class-loader arrangement
 * ([InstalledAppMain], which says why that matters on Android 12): the context ART recorded when it verified
 * the app at install, read back out of the app's `.odex`.
 */
object InstalledAppFork {

    /**
     * The arguments that go between a fork's `-cp <dex holding InstalledAppMain>` and the tool's own main class,
     * or null when this app's install record cannot be used: no `.odex` at [odex] (the app was never verified
     * for that instruction set), no context in it, or a context [InstalledAppMain] cannot rebuild.
     *
     * [dexPath] is the app's APKs in class-path order (`base.apk`, then its splits).
     */
    fun mainPrefix(dexPath: List<String>, odex: Path): List<String>? {
        if (dexPath.isEmpty()) return null
        val recorded = recordedContext(odex) ?: return null
        if (runCatching { InstalledAppMain.parse(recorded) }.isFailure) return null
        return listOf(InstalledAppMain::class.java.name, dexPath.joinToString(":"), recorded)
    }

    /**
     * The `classpath` entry of the oat header in [odex], e.g.
     * `PCL[]{PCL[/system_ext/framework/androidx.window.sidecar.jar*3539530913]}`; null when the file is missing,
     * unreadable or carries none.
     *
     * The header's key-value store is a run of NUL-terminated `key`, `value` strings near the start of the
     * file's oat data, so the entry is found by its key between two NULs. Only the head of the file is read: the
     * store sits in the first page or two, and an `.odex` can be hundreds of megabytes.
     */
    fun recordedContext(odex: Path): String? = runCatching {
        if (!Files.isRegularFile(odex)) return null
        val head = Files.newInputStream(odex).use { ins ->
            val buffer = ByteArray(HEAD_BYTES)
            var n = 0
            while (n < buffer.size) {
                val read = ins.read(buffer, n, buffer.size - n)
                if (read < 0) break
                n += read
            }
            buffer.copyOf(n)
        }
        recordedContext(head)
    }.getOrNull()

    internal fun recordedContext(head: ByteArray): String? {
        var at = indexOf(head, KEY, 0)
        while (at >= 0) {
            val start = at + KEY.size
            var end = start
            while (end < head.size && head[end] != 0.toByte()) end++
            if (end < head.size && end > start) {
                val value = String(head, start, end - start, Charsets.UTF_8)
                // Any oat header has the key; the check keeps a chance match elsewhere from passing as one.
                if (CONTEXT_START.any { value.startsWith(it) }) return value
            }
            at = indexOf(head, KEY, at + 1)
        }
        return null
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray, from: Int): Int {
        outer@ for (i in from..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private const val HEAD_BYTES = 256 * 1024
    private val KEY = "\u0000classpath\u0000".toByteArray(Charsets.US_ASCII)
    private val CONTEXT_START = listOf("PCL[", "DLC[", "IMC[")

    /** Whether [result] is the bootstrap refusing to start the tool, as opposed to the tool failing. */
    fun refused(result: ToolResult): Boolean =
        !result.success && result.log.any { it.trimStart().startsWith(InstalledAppMain.UNSUPPORTED_PREFIX) }
}

/**
 * Whether a run through the PREFERRED way of forking a tool says that way does not work here, so the same work
 * should go to the other one: the bootstrap refused, the VM never reached a verdict, or it could not link the
 * tool. A tool that ran and reported a failure of its own (a duplicate class, a keep-rule error) is not that.
 */
private fun preferredForkUnusable(result: ToolResult): Boolean =
    !result.success && (result.processFailed || InstalledAppFork.refused(result) || ForkedDexPolicy.toolLinkageFailure(result))

/**
 * A forked dexer with two ways to launch: [preferred] (the installed app's own D8 with the JIT on, see
 * [InstalledAppMain]) and [safe] (the D8 asset, with whatever options make it reliable on this device). The
 * first run that shows [preferred] does not work here sends that run, and every later one, to [safe];
 * [onDemoted] hears about it once.
 */
class TieredForkDexer(
    private val preferred: Dexer,
    private val safe: Dexer,
    private val onDemoted: (ToolResult) -> Unit = {},
) : Dexer {
    @Volatile
    private var demoted = false

    override fun dex(
        inputs: List<Path>, androidJar: Path, minApi: Int, release: Boolean, outDir: Path, threads: Int, desugaredLibConfig: Path?,
    ): ToolResult = run(outDir) { it.dex(inputs, androidJar, minApi, release, outDir, threads, desugaredLibConfig) }

    override fun dexArchive(
        inputs: List<Path>, classpath: List<Path>, androidJar: Path, minApi: Int, release: Boolean, outDir: Path,
        threads: Int, desugaredLibConfig: Path?,
    ): ToolResult = run(outDir) { it.dexArchive(inputs, classpath, androidJar, minApi, release, outDir, threads, desugaredLibConfig) }

    private fun run(outDir: Path, work: (Dexer) -> ToolResult): ToolResult {
        if (demoted) return work(safe)
        val first = work(preferred)
        if (!preferredForkUnusable(first)) return first
        if (!demoted) { demoted = true; onDemoted(first) }
        ForkedDexPolicy.clearDexOutput(outDir)
        return work(safe)
    }
}

/** [TieredForkDexer] for R8 and L8. */
class TieredForkShrinker(
    private val preferred: Shrinker,
    private val safe: Shrinker,
    private val onDemoted: (ToolResult) -> Unit = {},
) : Shrinker {
    @Volatile
    private var demoted = false

    override val heapProfile: String get() = safe.heapProfile

    override fun shrink(request: ShrinkRequest): ToolResult = run(request.outDir) { it.shrink(request) }

    override fun l8(request: L8Request): ToolResult = run(request.outDir) { it.l8(request) }

    private fun run(outDir: Path, work: (Shrinker) -> ToolResult): ToolResult {
        if (demoted) return work(safe)
        val first = work(preferred)
        if (!preferredForkUnusable(first)) return first
        if (!demoted) { demoted = true; onDemoted(first) }
        ForkedDexPolicy.clearDexOutput(outDir)
        return work(safe)
    }
}
