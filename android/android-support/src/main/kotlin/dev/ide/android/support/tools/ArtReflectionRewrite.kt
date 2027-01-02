package dev.ide.android.support.tools

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Handle
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Rewrites classpath jars to drop calls to JDK reflection methods that ART lacks, so processor/plugin code
 * that is D8-dexed and run through a `DexClassLoader` on device (see `ArtKotlinPluginLoader`) doesn't die with
 * a `NoSuchMethodError`. This is the runtime-dex counterpart to the build-time `ArtPatchPass` framework: those
 * passes only reach classes dexed INTO the app at build time, whereas a KSP processor's jars are extracted +
 * dexed at runtime, so they need their own ART fix-up here.
 *
 * Two methods are handled today. `java.nio.file.Path.of(...)` (both overloads) is a JDK-11 API that only
 * reached ART in Android 14 (API 34); bundled KSP/processor bytecode calling it dies on Android 13 and below
 * with `No static method of(...) in class Ljava/nio/file/Path;` (issue #1872). It is rewritten to the
 * ART-present `java.nio.file.Paths.get(...)`, which has identical descriptors — including `Path.of` method
 * handles (constant-dynamic / lambda bootstrap arguments and `ldc` handles), not just direct calls.
 *
 * The other is `java.lang.reflect.AccessibleObject.trySetAccessible()` — a JDK-9 API that
 * is absent on many ART versions. androidx.room's XProcessing (`KSTypeJavaPoetExt`) calls it on a private
 * JavaPoet constructor, which crashes Room's KSP processor on device with:
 * `NoSuchMethodError: No virtual method trySetAccessible()Z in class Ljava/lang/reflect/Constructor;`.
 *
 * Each `INVOKEVIRTUAL <reflectType>.trySetAccessible ()Z` is replaced INLINE with the ART-present
 * `setAccessible(true)` followed by a pushed `true` (the boolean result `trySetAccessible` would have
 * returned). The rewrite references only methods that resolve against `android.jar`, so no shim class has to
 * ride on the dexed classpath. (`trySetAccessible` swallows an inaccessible-object failure and returns false;
 * on ART there is no module system to make a non-platform constructor inaccessible, so an unconditional
 * `setAccessible(true)` is the faithful equivalent.)
 *
 * Only the ART loaders route through this. The desktop loaders leave jars untouched — a real JVM has
 * `trySetAccessible`, so `DefaultKspProcessorLoader` loads the original bytes.
 */
object ArtReflectionRewrite {

    /** Bump whenever the rewrite set changes: loaders mix this into their dex cache key, so a device that
     *  already cached dex patched by an older rewrite set re-dexes instead of reusing the stale cache. */
    const val CACHE_VERSION = 2

    private const val METHOD = "trySetAccessible"
    private val METHOD_BYTES = METHOD.toByteArray(Charsets.UTF_8)

    private const val PATH_OWNER = "java/nio/file/Path"
    private const val PATHS_OWNER = "java/nio/file/Paths"
    private val PATH_OF_DESCRIPTORS = setOf(
        "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
        "(Ljava/net/URI;)Ljava/nio/file/Path;",
    )
    private val PATH_OWNER_BYTES = PATH_OWNER.toByteArray(Charsets.UTF_8)
    // The constant-pool Utf8 entry for the bare name `of` (2-byte length prefix + bytes), so a class that
    // merely mentions the Path type or an unrelated `of` elsewhere is less likely to be rewritten needlessly.
    private val OF_NAME_BYTES = byteArrayOf(0, 2, 'o'.code.toByte(), 'f'.code.toByte())
    private val PATH_OF_DESCRIPTOR_BYTES = PATH_OF_DESCRIPTORS.map { it.toByteArray(Charsets.UTF_8) }

    // `setAccessible(boolean)` is declared on AccessibleObject but callable via any subclass owner, so we emit
    // the replacement with the SAME owner the original `trySetAccessible` call used — a valid inherited-method
    // invokevirtual on all of these.
    private val REFLECT_OWNERS = setOf(
        "java/lang/reflect/AccessibleObject",
        "java/lang/reflect/Constructor",
        "java/lang/reflect/Method",
        "java/lang/reflect/Field",
    )

    /**
     * Return an ART-safe classpath equivalent to [jars]: a jar that references [METHOD] is rewritten into
     * [outDir] with the call patched out; a jar that doesn't reference it is passed through as its ORIGINAL
     * path (no copy). [outDir] is created on demand and only ever holds rewritten jars.
     *
     * The rewritten name carries the classpath INDEX, because a tool classpath can hold two same-named jars
     * (a module using two bundled KSP processors gets each closure's own `annotations-13.0.jar`), and writing
     * both to `outDir/<name>` would have one silently overwrite the other, substituting its classes for the
     * other's.
     */
    fun patch(jars: List<Path>, outDir: Path): List<Path> =
        jars.mapIndexed { index, jar ->
            if (references(jar)) rewriteInto(jar, outDir, "$index-${jar.fileName}") else jar
        }

    /** True if any `.class` entry of [jar] mentions [METHOD] or a `Path.of` overload in its constant pool. */
    private fun references(jar: Path): Boolean {
        ZipInputStream(BufferedInputStream(Files.newInputStream(jar))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.endsWith(".class") && needsRewrite(zis.readBytes())) {
                    return true
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return false
    }

    /** Stream [jar] into [outDir]/[name], rewriting each `.class` entry that references a handled method; everything
     *  else is copied byte-for-byte. */
    private fun rewriteInto(jar: Path, outDir: Path, name: String): Path {
        Files.createDirectories(outDir)
        val out = outDir.resolve(name)
        ZipInputStream(BufferedInputStream(Files.newInputStream(jar))).use { zis ->
            ZipOutputStream(BufferedOutputStream(Files.newOutputStream(out))).use { zos ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val content = zis.readBytes()
                        val bytes =
                            if (entry.name.endsWith(".class") && needsRewrite(content))
                                rewriteClass(content)
                            else content
                        zos.putNextEntry(ZipEntry(entry.name)) // fresh entry: CRC/size/compression recomputed
                        zos.write(bytes)
                        zos.closeEntry()
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        return out
    }

    private fun needsRewrite(classBytes: ByteArray): Boolean =
        containsBytes(classBytes, METHOD_BYTES) ||
            (containsBytes(classBytes, PATH_OWNER_BYTES) && containsBytes(classBytes, OF_NAME_BYTES) &&
                PATH_OF_DESCRIPTOR_BYTES.any { containsBytes(classBytes, it) })

    private fun rewriteClass(bytes: ByteArray): ByteArray {
        // COMPUTE_MAXS only (not COMPUTE_FRAMES): the inlined `iconst_1` transiently deepens the stack by one,
        // so maxStack may need to grow, but the rewrite adds no branches/labels — existing stack-map frames stay
        // valid — and COMPUTE_FRAMES would need a class hierarchy we can't resolve for arbitrary processor jars.
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        ClassReader(bytes).accept(Rewriter(writer), 0)
        return writer.toByteArray()
    }

    private class Rewriter(next: ClassVisitor) : ClassVisitor(Opcodes.ASM9, next) {
        override fun visitMethod(
            access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?,
        ): MethodVisitor? {
            val mv = super.visitMethod(access, name, descriptor, signature, exceptions) ?: return null
            return object : MethodVisitor(Opcodes.ASM9, mv) {
                override fun visitMethodInsn(
                    opcode: Int, owner: String?, mName: String?, mDesc: String?, isInterface: Boolean,
                ) {
                    if (opcode == Opcodes.INVOKESTATIC && owner == PATH_OWNER && mName == "of" && mDesc in PATH_OF_DESCRIPTORS) {
                        // Paths.get has the identical descriptor for both overloads, so the stack is unchanged.
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, PATHS_OWNER, "get", mDesc, false)
                        return
                    }
                    if (opcode == Opcodes.INVOKEVIRTUAL && mName == METHOD && mDesc == "()Z" && owner in REFLECT_OWNERS) {
                        // The receiver (an AccessibleObject subtype) is already on the stack. Replace the call
                        // with `setAccessible(true)` and leave `true` as its result — same net stack effect.
                        super.visitInsn(Opcodes.ICONST_1)
                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, "setAccessible", "(Z)V", false)
                        super.visitInsn(Opcodes.ICONST_1)
                        return
                    }
                    super.visitMethodInsn(opcode, owner, mName, mDesc, isInterface)
                }

                override fun visitInvokeDynamicInsn(
                    name: String?, descriptor: String?, bootstrapMethodHandle: Handle?,
                    vararg bootstrapMethodArguments: Any?,
                ) {
                    // A `Path.of` method reference (e.g. `Path::of`) rides here as a bootstrap argument,
                    // not as a method instruction — remap it too or it still resolves against Path on ART.
                    super.visitInvokeDynamicInsn(
                        name, descriptor,
                        bootstrapMethodHandle?.let { remapHandle(it) },
                        *bootstrapMethodArguments.map { if (it is Handle) remapHandle(it) else it }.toTypedArray(),
                    )
                }

                override fun visitLdcInsn(value: Any?) {
                    super.visitLdcInsn(if (value is Handle) remapHandle(value) else value)
                }
            }
        }
    }

    // `Path` is an interface and `Paths` a class, so the moved handle says "not an interface" whatever the
    // original said (javac writes `Path.of` as an interface method reference). Carried over, the handle would
    // be an interface method reference to a class: IncompatibleClassChangeError the first time it is resolved.
    private fun remapHandle(handle: Handle): Handle =
        if (handle.tag == Opcodes.H_INVOKESTATIC && handle.owner == PATH_OWNER && handle.name == "of" &&
            handle.desc in PATH_OF_DESCRIPTORS
        ) Handle(handle.tag, PATHS_OWNER, "get", handle.desc, false)
        else handle

    /** Naive substring scan — fine for a one-shot per-class gate on a short [needle]. */
    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }
}
