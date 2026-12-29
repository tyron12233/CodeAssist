package dev.ide.lang.kotlin.compile

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.security.MessageDigest
import kotlin.metadata.KmDeclarationContainer
import kotlin.metadata.Visibility
import kotlin.metadata.isInline
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.localDelegatedProperties
import kotlin.metadata.visibility

/**
 * The ABI snapshot of a compiled `.class`, used by [IncrementalKotlinCompiler]'s fast path: a hash that
 * changes iff a change to this class could force a dependent to recompile. When a recompiled class's
 * snapshot equals its previous one, dependents are provably unaffected, so only the edited file is rebuilt.
 *
 * For an ordinary class the snapshot covers what ANOTHER SOURCE FILE can see: the class header, its
 * non-private field/method signatures, and its `@kotlin.Metadata` (which carries Kotlin-level shape erased from
 * the bytecode: nullability, variance, default-argument presence, the declaration set, `internal` visibility)
 * with the private declarations taken out. Method bodies are excluded, so editing one leaves the snapshot
 * stable, and so does adding, removing or changing a private function or property, or a local `by` delegate:
 * the metadata lists all of those, and hashing it whole sent every such edit to a full module compile.
 *
 * Some classes cannot be named from another file at all ([FILE_LOCAL]): a local or anonymous class (a lambda,
 * an `object :` expression, a suspend lambda's state machine), a class Kotlin declares `private`, and the
 * holders the compiler generates per file or class (`$WhenMappings`, Compose's `ComposableSingletons$…`). What
 * they look like, and whether they exist, is the file's own business.
 *
 * A source that declares an inline function (or inline property accessor) is the exception to all of that:
 * callers bake its body into their own bytecode, and with it copies of the anonymous classes it creates, so the
 * body of every class the file compiles to is part of its ABI. Those are hashed whole ([snapshotSource]), so
 * any change at all re-snapshots and forces a full module recompile.
 *
 * `.class` bytes are deterministic (no timestamps), so an unchanged class always re-snapshots identically.
 */
object KotlinAbi {

    /** The snapshot of a class no other source file can refer to; see the class doc. */
    const val FILE_LOCAL = "local"

    /**
     * The snapshots of the classes ONE source file compiled to (output-relative path → class bytes). They are
     * taken together because an inline declaration in any of them makes the bodies of all of them ABI: an
     * anonymous object created inside an inline function is its own class file, and a caller in another file
     * may carry a copy of its methods.
     */
    fun snapshotSource(classes: Map<String, ByteArray>): Map<String, String> {
        val inline = classes.values.any { hasInlineDeclarations(it) }
        return classes.mapValues { (_, bytes) -> if (inline) whole(bytes) else surface(bytes, allowFileLocal = true) }
    }

    /**
     * The snapshot of one class taken on its own, for a class no source is on record for. Never [FILE_LOCAL]:
     * without the file it came from there is no telling whether that file declares something inline.
     */
    fun snapshot(classBytes: ByteArray): String =
        if (hasInlineDeclarations(classBytes)) whole(classBytes) else surface(classBytes, allowFileLocal = false)

    /** Inline bodies are part of the ABI → hash everything (any change re-snapshots). */
    private fun whole(classBytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(classBytes)
        return "w:" + hex(md)
    }

    private fun surface(classBytes: ByteArray, allowFileLocal: Boolean): String {
        val md = MessageDigest.getInstance("SHA-256")
        val reader = AbiReader(md)
        reader.read(classBytes)
        if (allowFileLocal && (reader.fileLocal || declaredPrivate(classBytes))) return FILE_LOCAL
        return "a:" + hex(md)
    }

    /** Whether Kotlin declares this class `private` (file-private at top level) or local. */
    private fun declaredPrivate(classBytes: ByteArray): Boolean {
        val annotation = extractMetadata(classBytes) ?: return false
        val md = runCatching { KotlinClassMetadata.readLenient(annotation) }.getOrNull() as? KotlinClassMetadata.Class ?: return false
        return hidden(md.kmClass.visibility)
    }

    private fun hidden(v: Visibility): Boolean =
        v == Visibility.PRIVATE || v == Visibility.PRIVATE_TO_THIS || v == Visibility.LOCAL

    /**
     * [annotation] with the declarations another file cannot see taken out: private functions, properties,
     * constructors and type aliases, and the local delegated properties of method bodies. Written back out
     * through the metadata library, so nothing it knows about is lost; null when it cannot be read strictly
     * (a metadata version newer than the library) or is not a kind that lists declarations, and the caller
     * then hashes the annotation as it is.
     */
    private fun withoutPrivateDeclarations(annotation: Metadata): Metadata? = runCatching {
        when (val md = KotlinClassMetadata.readStrict(annotation)) {
            is KotlinClassMetadata.Class -> {
                val c = md.kmClass
                c.functions.removeAll { hidden(it.visibility) }
                c.properties.removeAll { hidden(it.visibility) }
                c.constructors.removeAll { hidden(it.visibility) }
                c.typeAliases.removeAll { hidden(it.visibility) }
                c.localDelegatedProperties.clear()
                md.write()
            }
            is KotlinClassMetadata.FileFacade -> { strip(md.kmPackage); md.write() }
            is KotlinClassMetadata.MultiFileClassPart -> { strip(md.kmPackage); md.write() }
            else -> null
        }
    }.getOrNull()

    private fun strip(p: kotlin.metadata.KmPackage) {
        p.functions.removeAll { hidden(it.visibility) }
        p.properties.removeAll { hidden(it.visibility) }
        p.typeAliases.removeAll { hidden(it.visibility) }
        p.localDelegatedProperties.clear()
    }

    private fun hex(md: MessageDigest): String =
        md.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }.substring(0, 32)

    /** True when the class's `@kotlin.Metadata` declares any inline function or inline property accessor. */
    private fun hasInlineDeclarations(classBytes: ByteArray): Boolean {
        val annotation = extractMetadata(classBytes) ?: return false
        val md = runCatching { KotlinClassMetadata.readLenient(annotation) }.getOrNull() ?: return false
        val container: KmDeclarationContainer = when (md) {
            is KotlinClassMetadata.Class -> md.kmClass
            is KotlinClassMetadata.FileFacade -> md.kmPackage
            is KotlinClassMetadata.MultiFileClassPart -> md.kmPackage
            else -> return false
        }
        if (container.functions.any { it.isInline }) return true
        return container.properties.any { it.getter.isInline || it.setter?.isInline == true }
    }

    /** Read the raw `@kotlin.Metadata` annotation off [classBytes] (null when the class is plain Java). */
    private fun extractMetadata(classBytes: ByteArray): Metadata? {
        var found: MetadataBuilder? = null
        val cv = object : ClassVisitor(Opcodes.ASM9) {
            override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
                if (descriptor != "Lkotlin/Metadata;") return null
                val b = MetadataBuilder(); found = b; return b.visitor()
            }
        }
        runCatching { ClassReader(classBytes).accept(cv, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }
        return found?.build()
    }

    /** Accumulates the few `@kotlin.Metadata` members needed to reconstruct a [Metadata] instance. */
    private class MetadataBuilder {
        private var kind = 1
        private var mv = IntArray(0)
        private val d1 = ArrayList<String>()
        private val d2 = ArrayList<String>()
        private var extraInt = 0
        private var extraString = ""
        private var packageName = ""

        fun visitor(): AnnotationVisitor = object : AnnotationVisitor(Opcodes.ASM9) {
            override fun visit(name: String?, value: Any?) {
                when (name) {
                    "k" -> kind = value as? Int ?: kind
                    "xi" -> extraInt = value as? Int ?: extraInt
                    "xs" -> extraString = value as? String ?: extraString
                    "pn" -> packageName = value as? String ?: packageName
                    "mv" -> if (value is IntArray) mv = value   // ASM delivers primitive arrays via visit()
                }
            }
            override fun visitArray(name: String?): AnnotationVisitor = object : AnnotationVisitor(Opcodes.ASM9) {
                override fun visit(n: String?, value: Any?) {
                    when (name) {
                        "mv" -> if (value is Int) mv += value
                        "d1" -> if (value is String) d1.add(value)
                        "d2" -> if (value is String) d2.add(value)
                    }
                }
            }
        }

        fun build(): Metadata = Metadata(
            kind = kind, metadataVersion = mv, data1 = d1.toTypedArray(), data2 = d2.toTypedArray(),
            extraInt = extraInt, extraString = extraString, packageName = packageName,
        )
    }

    /** Digests the public-surface members of an ordinary (non-inline) class, ignoring bodies and privates. */
    private class AbiReader(private val md: MessageDigest) {
        /** Set by [read]: the class is local/anonymous, or a per-file holder the compiler generates. */
        var fileLocal = false
            private set

        fun read(classBytes: ByteArray) {
            val metadata = extractMetadata(classBytes)?.let { withoutPrivateDeclarations(it) }
            val cv = object : ClassVisitor(Opcodes.ASM9) {
                override fun visit(version: Int, access: Int, name: String?, signature: String?, superName: String?, interfaces: Array<out String>?) {
                    // Class version is excluded on purpose: a tooling/jvmTarget bump that only shifts the
                    // class-file version must not masquerade as an API change.
                    feed("C", access and ABI_CLASS_FLAGS, name, signature, superName, interfaces?.sorted()?.joinToString(","))
                    val simple = name.orEmpty().substringAfterLast('/')
                    val synthetic = access and Opcodes.ACC_SYNTHETIC != 0
                    if (simple.startsWith("ComposableSingletons$") ||
                        (synthetic && (simple.endsWith("\$WhenMappings") || simple.endsWith("\$EntriesMappings")))
                    ) fileLocal = true
                }
                // An EnclosingMethod attribute: a local or anonymous class, which only its own file can name.
                override fun visitOuterClass(owner: String?, name: String?, descriptor: String?) { fileLocal = true }
                override fun visitField(access: Int, name: String?, descriptor: String?, signature: String?, value: Any?): FieldVisitor? {
                    if (access and Opcodes.ACC_PRIVATE == 0) feed("F", access, name, descriptor, signature, value?.toString())
                    return null
                }
                override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                    // `access$foo` is the door a private member gets when a nested class or lambda of the same
                    // class uses it; it comes and goes with code in this file and nothing else can call it.
                    val accessor = access and Opcodes.ACC_SYNTHETIC != 0 && name.orEmpty().startsWith("access$")
                    if (access and Opcodes.ACC_PRIVATE == 0 && !accessor) feed("M", access, name, descriptor, signature, exceptions?.sorted()?.joinToString(","))
                    return null   // no MethodVisitor → bodies are never inspected
                }
                override fun visitAnnotation(descriptor: String?, visible: Boolean): AnnotationVisitor? {
                    // Fold @kotlin.Metadata in: it encodes Kotlin shape (nullability, defaults, declaration set,
                    // `internal`) the erased JVM signatures above miss. Body-only edits leave it unchanged.
                    if (descriptor != "Lkotlin/Metadata;") return null
                    feed("A", 0, descriptor)
                    if (metadata != null) {
                        // The declarations another file can see, re-encoded; private ones never reach the hash.
                        feed("km", metadata.kind, metadata.metadataVersion.joinToString(","), metadata.extraString, metadata.packageName, metadata.extraInt.toString())
                        metadata.data1.forEach { feed("d1", 0, it) }
                        metadata.data2.forEach { feed("d2", 0, it) }
                        return null
                    }
                    return object : AnnotationVisitor(Opcodes.ASM9) {
                        // Primitive arrays (e.g. the `mv` IntArray) arrive here, not via visitArray — render
                        // their *contents*, never Object.toString() (which is a nondeterministic identity hash).
                        override fun visit(name: String?, value: Any?) { feed("av", 0, name, render(value)) }
                        override fun visitArray(name: String?): AnnotationVisitor {
                            feed("ar", 0, name)
                            return object : AnnotationVisitor(Opcodes.ASM9) {
                                override fun visit(n: String?, value: Any?) { feed("ai", 0, render(value)) }
                            }
                        }
                    }
                }
            }
            runCatching { ClassReader(classBytes).accept(cv, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }
        }

        private fun feed(tag: String, access: Int, vararg parts: String?) {
            md.update(tag.toByteArray(Charsets.UTF_8)); md.update(access.toByte())
            for (p in parts) { md.update(0); md.update((p ?: "").toByteArray(Charsets.UTF_8)) }
        }

        /** Deterministic rendering of an annotation value — flattening primitive arrays by content. */
        private fun render(v: Any?): String = when (v) {
            null -> ""
            is IntArray -> v.joinToString(",")
            is ByteArray -> v.joinToString(",")
            is BooleanArray -> v.joinToString(",")
            is CharArray -> v.joinToString(",")
            is ShortArray -> v.joinToString(",")
            is LongArray -> v.joinToString(",")
            is FloatArray -> v.joinToString(",")
            is DoubleArray -> v.joinToString(",")
            is Array<*> -> v.joinToString(",") { render(it) }
            else -> v.toString()
        }
    }

    /** Class-access bits that matter to the ABI (visibility/finality/kind); strips noise like ACC_SUPER. */
    private const val ABI_CLASS_FLAGS =
        Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED or Opcodes.ACC_PRIVATE or Opcodes.ACC_FINAL or
            Opcodes.ACC_ABSTRACT or Opcodes.ACC_INTERFACE or Opcodes.ACC_ENUM or Opcodes.ACC_ANNOTATION or
            Opcodes.ACC_STATIC
}
