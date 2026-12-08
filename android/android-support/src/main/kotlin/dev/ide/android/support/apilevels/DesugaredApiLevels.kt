package dev.ide.android.support.apilevels

import dev.ide.lang.resolve.ApiLevel
import dev.ide.lang.resolve.PlatformApiLevels
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * [base] for a module with core-library desugaring on: a `java.*` class the desugaring runtime carries
 * (`java.time.LocalDate`, `java.util.stream.Stream`, with the `_nio` flavour `java.nio.file.Files`) is compiled
 * into the app by L8 and its calls rewritten to it, so the class and its members answer as [ApiLevel.desugared]
 * and the minSdk check leaves them alone, as lint does with desugaring on. Everything else answers as [base] does.
 *
 * The runtime's own class list is the source: it is exactly what the app gets, whatever flavour or version was
 * declared, where the configuration's `desugar.json` names packages through a compressed alias table.
 */
class DesugaredApiLevels private constructor(
    private val base: PlatformApiLevels,
    private val classes: Set<String>,
) : PlatformApiLevels {
    override val platformLevel: Int get() = base.platformLevel

    override fun classLevel(className: String): ApiLevel? = base.classLevel(className)?.let { mark(className, it) }

    override fun methodLevel(ownerClass: String, name: String, descriptor: String?, arity: Int): ApiLevel? =
        base.methodLevel(ownerClass, name, descriptor, arity)?.let { mark(ownerClass, it) }

    override fun fieldLevel(ownerClass: String, name: String): ApiLevel? =
        base.fieldLevel(ownerClass, name)?.let { mark(ownerClass, it) }

    private fun mark(owner: String, level: ApiLevel): ApiLevel =
        if (!level.desugared && carried(owner)) level.copy(desugared = true) else level

    /** Whether the runtime carries [owner], in any spelling [PlatformApiLevels] accepts (internal, binary, dotted). */
    private fun carried(owner: String): Boolean {
        var name = owner.replace('.', '/')
        if (!name.startsWith("java/")) return false
        // A dotted nested name (`java.util.Map.Entry`): turn the trailing separators into `$` until one matches.
        while (true) {
            if (name in classes) return true
            val slash = name.lastIndexOf('/')
            if (slash <= "java/".length) return false
            name = name.substring(0, slash) + "$" + name.substring(slash + 1)
        }
    }

    override fun equals(other: Any?): Boolean = other is DesugaredApiLevels && other.base == base && other.classes === classes
    override fun hashCode(): Int = base.hashCode() * 31 + System.identityHashCode(classes)

    companion object {
        private val classLists = ConcurrentHashMap<Pair<Path, Long>, Set<String>>()

        /**
         * [base] as a module desugared against [runtimeJar] sees it. The jar's class list is read once per file
         * version, so contexts for the same module stay equal across reads.
         */
        fun of(base: PlatformApiLevels, runtimeJar: Path): PlatformApiLevels {
            val stamp = runCatching { java.nio.file.Files.getLastModifiedTime(runtimeJar).toMillis() }.getOrDefault(0L)
            val classes = classLists.getOrPut(runtimeJar to stamp) {
                runCatching {
                    ZipFile(runtimeJar.toFile()).use { zf ->
                        zf.entries().asSequence().map { it.name }
                            .filter { it.startsWith("java/") && it.endsWith(".class") }
                            .mapTo(HashSet()) { it.removeSuffix(".class") }
                    }
                }.getOrDefault(emptySet())
            }
            return if (classes.isEmpty()) base else DesugaredApiLevels(base, classes)
        }
    }
}
