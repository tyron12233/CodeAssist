package dev.ide.android.support.tools

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.zip.ZipFile

/**
 * The artifacts core-library desugaring needs: the desugar runtime ([runtimeJar], `desugar_jdk_libs.jar` or a
 * flavour such as `desugar_jdk_libs_nio.jar`, which L8 dexes into the APK) and the configuration jar
 * ([configJar], which holds the `desugar.json` D8/R8/L8 read). An app declares the runtime in its
 * `coreLibraryDesugaring` dependencies and its POM brings the matching configuration; [fromJars] tells the two
 * apart.
 */
data class DesugarLib(val runtimeJar: Path, val configJar: Path) {
    /**
     * Extract `META-INF/desugar/d8/desugar.json` from [configJar] into [out] (the form D8/R8/L8 read via
     * `--desugared-lib` / `addDesugaredLibraryConfiguration`), returning it; null when the entry is absent.
     */
    fun extractConfigJson(out: Path): Path? {
        ZipFile(configJar.toFile()).use { zf ->
            val e = zf.getEntry(CONFIG_ENTRY) ?: return null
            out.parent?.let { Files.createDirectories(it) }
            zf.getInputStream(e).use { ins -> Files.copy(ins, out, StandardCopyOption.REPLACE_EXISTING) }
        }
        return out
    }

    companion object {
        private const val CONFIG_ENTRY = "META-INF/desugar/d8/desugar.json"

        /**
         * The runtime and configuration among [jars] (what a `coreLibraryDesugaring` declaration resolved to),
         * or null unless there is exactly one of each: none (not resolved), or two runtimes (the standard one and
         * `_nio` both declared), which L8 cannot pair. Told apart by content, not by name: the configuration is
         * the jar that holds `desugar.json`, whatever flavour (`_nio`, `_minimal`) or version its file is called.
         */
        fun fromJars(jars: List<Path>): DesugarLib? {
            val existing = jars.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }.distinct()
            val (configs, runtimes) = existing.partition(::hasConfig)
            return if (configs.size == 1 && runtimes.size == 1) DesugarLib(runtimes.single(), configs.single()) else null
        }

        private fun hasConfig(jar: Path): Boolean =
            runCatching { ZipFile(jar.toFile()).use { it.getEntry(CONFIG_ENTRY) != null } }.getOrDefault(false)
    }
}
