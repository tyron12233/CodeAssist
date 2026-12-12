package dev.ide.android.support.tasks

import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.nio.file.Files
import java.nio.file.Path

/**
 * Generates an Android `R` class as **bytecode** straight from an aapt2-generated `R.java`, instead of feeding
 * it to the Java compiler. With `--extra-packages` aapt2 emits the WHOLE resource table once per dependency
 * package — for a dependency-heavy app that is millions of lines across dozens of huge `R` classes, and ecj
 * retains every binding for the whole invocation, OOMing the (heap-capped, in-process) on-device build. An `R`
 * class is nothing but `public static final int` constants (+ `R.styleable` `int[]` arrays), so emitting it
 * directly with ASM is both far cheaper and the way AGP avoids the same cost (its `R.jar`).
 *
 * The parser is line-oriented because aapt2's output is rigid and machine-generated. Both shapes occur:
 * the app's **final** R (`public static final int x=0x…;`, inlinable) and a library's **non-final** R
 * (`--non-final-ids` → `public static int x=0x…;`), where the fields must stay non-`final` so library code
 * `getstatic`s them and the app-generated final ids win at runtime (decoupled-R). A final field is emitted
 * with a `ConstantValue`; a non-final field is assigned in `<clinit>`.
 * ```
 * package com.example;
 * public final class R {
 *   public static final class attr { public static final int dividerVisible=0x7f010000; … }
 *   public static final class styleable {
 *     public static final int[] ActionBar={ 0x7f03004d, 0x7f030054, … };   // values may span lines
 *     public static final int ActionBar_background=0;
 *   }
 * }
 * ```
 */
object RBytecodeGenerator {

    private class IntField(val name: String, val value: Int, val isFinal: Boolean)
    private class ArrayField(val name: String, val values: IntArray, val isFinal: Boolean)
    private class TypeClass(val name: String) {
        val ints = ArrayList<IntField>()
        val arrays = ArrayList<ArrayField>()   // R.styleable int[] arrays
    }

    private class RModel(val pkg: String, val types: List<TypeClass>) {
        /**
         * The same classes with every field non-final, as aapt2's `--non-final-ids` writes them, so callers read
         * the ids instead of inlining them. `styleable` indices included: R8 warns about any final field in an R
         * class when it shrinks resources this way.
         */
        fun nonFinal(): RModel = RModel(pkg, types.map { t ->
            TypeClass(t.name).also { c ->
                t.ints.mapTo(c.ints) { IntField(it.name, it.value, isFinal = false) }
                t.arrays.mapTo(c.arrays) { ArrayField(it.name, it.values, isFinal = false) }
            }
        })
    }

    /**
     * Package every package's `R` classes from [rJavaFiles] into one jar — the AGP `R.jar` artifact
     * (`compile_and_runtime_not_namespaced_r_class_jar`). Returns the total class count. A class-free jar still
     * gets a manifest entry, since a zero-entry `JarOutputStream` throws `No entries` on ART.
     */
    fun writeJar(rJavaFiles: List<Path>, outJar: Path): Int {
        outJar.parent?.let { Files.createDirectories(it) }
        var total = 0
        java.util.jar.JarOutputStream(Files.newOutputStream(outJar)).use { jos ->
            for (rj in rJavaFiles) {
                val model = parse(read(rj))
                if (model.pkg.isEmpty()) continue
                total += emit(model) { name, bytes ->
                    jos.putNextEntry(java.util.jar.JarEntry("$name.class")); jos.write(bytes); jos.closeEntry()
                }
            }
            if (total == 0) {
                jos.putNextEntry(java.util.jar.JarEntry("META-INF/MANIFEST.MF"))
                jos.write("Manifest-Version: 1.0\r\n\r\n".toByteArray()); jos.closeEntry()
            }
        }
        return total
    }

    /**
     * The app's `R.jar` with NON-TRANSITIVE library R classes: the app's own `R` from aapt2's [rJavaFiles] (complete,
     * as always), plus one `R` per dependency library holding only the symbols that library's own `R.txt` lists
     * ([libraries]: package to `R.txt`), with the final ids the app's link assigned them ([appRTxt], aapt2's
     * `--output-text-symbols`). What AGP's `android.nonTransitiveRClass` produces: each library `R` is small, where
     * aapt2's `--extra-packages` gave every library package the app's whole table (seconds to dex on a phone).
     * Fields are final, as in any app `R`, so a `switch` on a library id still compiles, unless [nonFinal]. Returns
     * the class count.
     */
    /** Where [writeAppJar] also writes the app's R and the libraries' R as jars of their own. */
    class SplitJars(val app: Path, val libraries: Path)

    fun writeAppJar(
        rJavaFiles: List<Path>, appRTxt: Path, libraries: List<Pair<String, Path>>, outJar: Path,
        /**
         * Library packages that ship no `R.txt` (a hand-made or damaged AAR): nothing says which resources are
         * theirs, so each gets the app's whole table, as every library package once did. Its code then finds
         * whatever it references, where leaving the package without an `R` would fail it at run time.
         */
        wholeTablePackages: List<String> = emptyList(),
        split: SplitJars? = null,
        /**
         * Every id non-final, app's and libraries' alike, as AGP's `nonFinalResIds`: code then reads each id from
         * its R field instead of carrying it as a literal. R8's optimized resource shrinking, which its command
         * line runs, finds a used resource only through those reads; with final ids it removed the app's own
         * layouts and the app crashed on start (#1819). R8 inlines the values afterwards. The cost, as in AGP: a
         * Java `switch` on an id does not compile against such an R.
         */
        nonFinal: Boolean = false,
    ): Int {
        outJar.parent?.let { Files.createDirectories(it) }
        val appSymbols = HashMap<String, String>()
        runCatching { read(appRTxt) }.getOrDefault("").lineSequence().forEach { raw ->
            val line = raw.trim(); symbolKey(line)?.let { appSymbols[it] = line }
        }
        // Emitted once, then written to each jar that wants them.
        val appClasses = ArrayList<Pair<String, ByteArray>>()
        val libraryClasses = ArrayList<Pair<String, ByteArray>>()
        val appPackages = HashSet<String>()
        for (rj in rJavaFiles) {
            val parsed = parse(read(rj))
            if (parsed.pkg.isEmpty()) continue
            appPackages += parsed.pkg
            val model = if (nonFinal) parsed.nonFinal() else parsed
            emit(model) { name, bytes -> appClasses += name to bytes }
        }
        val merged = LinkedHashMap<String, MutableList<Path>>()
        for ((pkg, rTxt) in libraries) if (pkg.isNotEmpty() && pkg !in appPackages) merged.getOrPut(pkg) { ArrayList() }.add(rTxt)
        for ((pkg, files) in merged) {
            // The library's own symbol names, valued from the app's table (a symbol the app's link dropped is
            // left out rather than given a placeholder id).
            val text = files.asSequence().flatMap { f -> runCatching { read(f) }.getOrDefault("").lineSequence() }
                .mapNotNull { symbolKey(it.trim()) }.distinct().mapNotNull { appSymbols[it] }.joinToString("\n")
            val model = parseSymbols(pkg, listOf(text), isFinal = true).let { if (nonFinal) it.nonFinal() else it }
            if (model.types.isNotEmpty()) emit(model) { name, bytes -> libraryClasses += name to bytes }
        }
        if (wholeTablePackages.isNotEmpty()) {
            val whole = appSymbols.values.joinToString("\n")
            for (pkg in wholeTablePackages.distinct()) {
                if (pkg.isEmpty() || pkg in appPackages || pkg in merged) continue
                val model = parseSymbols(pkg, listOf(whole), isFinal = true).let { if (nonFinal) it.nonFinal() else it }
                if (model.types.isNotEmpty()) emit(model) { name, bytes -> libraryClasses += name to bytes }
            }
        }
        writeClassJar(outJar, appClasses + libraryClasses)
        if (split != null) {
            writeClassJar(split.app, appClasses)
            writeClassJar(split.libraries, libraryClasses)
        }
        return appClasses.size + libraryClasses.size
    }

    /**
     * [classes] as a jar whose bytes depend on its classes alone: entries in name order, each with the same fixed
     * time. A jar is found in the dex cache by a hash of its bytes, and a jar stamped with the time it was written
     * is a different jar on every build, however little its classes changed.
     */
    private fun writeClassJar(jar: Path, classes: List<Pair<String, ByteArray>>) {
        jar.parent?.let { Files.createDirectories(it) }
        java.util.jar.JarOutputStream(Files.newOutputStream(jar)).use { jos ->
            fun put(name: String, bytes: ByteArray) {
                jos.putNextEntry(java.util.jar.JarEntry(name).apply { time = FIXED_ENTRY_TIME })
                jos.write(bytes); jos.closeEntry()
            }
            if (classes.isEmpty()) put("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".toByteArray())
            classes.sortedBy { it.first }.forEach { (name, bytes) -> put("$name.class", bytes) }
        }
    }

    /** 1980-01-01, the earliest time a zip entry can hold. */
    private const val FIXED_ENTRY_TIME = 315_532_800_000L

    /** `<int|int[]> <type> <name>` of an `R.txt` line, the key a symbol has in every table it appears in. */
    private fun symbolKey(line: String): String? {
        val isArray = line.startsWith("int[] ")
        if (!isArray && !line.startsWith("int ")) return null
        val parts = line.split(Regex("\\s+"), limit = 4)
        return if (parts.size >= 3) "${parts[0]} ${parts[1]} ${parts[2]}" else null
    }

    /**
     * Package the `R` of one aapt2 [rJava] into [outJar], uncompressed: for a local cache file that is read back
     * soon, deflating it costs more than it saves. Returns the class count.
     */
    fun writeUncompressedJar(rJava: Path, outJar: Path): Int {
        outJar.parent?.let { Files.createDirectories(it) }
        val model = parse(read(rJava))
        var total = 0
        java.util.jar.JarOutputStream(Files.newOutputStream(outJar).buffered(1 shl 16)).use { jos ->
            jos.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
            if (model.pkg.isNotEmpty()) total = emit(model) { name, bytes ->
                jos.putNextEntry(java.util.jar.JarEntry("$name.class")); jos.write(bytes); jos.closeEntry()
            }
            if (total == 0) {
                jos.putNextEntry(java.util.jar.JarEntry("META-INF/MANIFEST.MF"))
                jos.write("Manifest-Version: 1.0\r\n\r\n".toByteArray()); jos.closeEntry()
            }
        }
        return total
    }

    /**
     * Package one `R` class per (package, `R.txt`) entry of [symbolTables] into [outJar]. A dependency AAR
     * ships an `R.txt` symbol table but NO `R` classes — the consumer generates them — which is why an app
     * gets them from its own aapt2 link (`--extra-packages`) and a LIBRARY module, which links only its own
     * resources, needs this instead to compile `com.google.android.material.R.attr.x`.
     *
     * Every field is emitted NON-final. The ids in an AAR's `R.txt` are placeholders (`0x0`, since only the
     * final app link assigns real ones), so they must never be inlined into a caller: non-final means the
     * library `getstatic`s them and the app-generated final `R` supplies the values at runtime — the same
     * decoupled-R contract as a library's own R. Returns the total class count.
     * ```
     * int attr fontProviderAuthority 0x0
     * int[] styleable FontFamily { 0x0, 0x0 }
     * int styleable FontFamily_fontProviderAuthority 0
     * ```
     */
    fun writeSymbolJar(symbolTables: List<Pair<String, Path>>, outJar: Path): Int {
        outJar.parent?.let { Files.createDirectories(it) }
        var total = 0
        java.util.jar.JarOutputStream(Files.newOutputStream(outJar)).use { jos ->
            // One package may be contributed by several artifacts (an AAR split across modules); merge their
            // symbols so the emitted `R` holds every field rather than whichever entry came last.
            val merged = LinkedHashMap<String, MutableList<Path>>()
            for ((pkg, rTxt) in symbolTables) if (pkg.isNotEmpty()) merged.getOrPut(pkg) { ArrayList() }.add(rTxt)
            for ((pkg, files) in merged) {
                val model = parseSymbols(pkg, files.mapNotNull { runCatching { read(it) }.getOrNull() })
                if (model.types.isEmpty()) continue
                total += emit(model) { name, bytes ->
                    jos.putNextEntry(java.util.jar.JarEntry("$name.class")); jos.write(bytes); jos.closeEntry()
                }
            }
            if (total == 0) {
                jos.putNextEntry(java.util.jar.JarEntry("META-INF/MANIFEST.MF"))
                jos.write("Manifest-Version: 1.0\r\n\r\n".toByteArray()); jos.closeEntry()
            }
        }
        return total
    }

    /**
     * Parse `R.txt` symbol lines into the same model [parse] builds from `R.java`. Each line is
     * `int <type> <name> <value>` or `int[] styleable <name> { v, v, … }` — always one line per symbol, so
     * (unlike `R.java`) no array spans lines. Unparseable lines are skipped rather than failing the build: a
     * malformed symbol costs one unresolvable field, a thrown exception costs the whole compile.
     */
    private fun parseSymbols(pkg: String, texts: List<String>, isFinal: Boolean = false): RModel {
        val types = LinkedHashMap<String, TypeClass>()
        val seen = HashSet<String>()
        for (text in texts) for (raw in text.lineSequence()) {
            val line = raw.trim()
            val isArray = line.startsWith("int[] ")
            if (!isArray && !line.startsWith("int ")) continue
            // `int[] styleable FontFamily { 0x0, … }` / `int attr font 0x0` → type, name, value.
            val rest = line.substringAfter(' ').trim()
            val typeName = rest.substringBefore(' ').trim()
            val afterType = rest.substringAfter(' ', "").trim()
            val name = afterType.substringBefore(' ').trim()
            if (typeName.isEmpty() || name.isEmpty()) continue
            if (!seen.add("$typeName.$name.$isArray")) continue
            val value = afterType.substringAfter(' ', "").trim()
            val type = types.getOrPut(typeName) { TypeClass(typeName) }
            if (isArray) {
                val values = value.removePrefix("{").substringBefore('}')
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    .mapNotNull { runCatching { decodeInt(it) }.getOrNull() }
                type.arrays.add(ArrayField(name, values.toIntArray(), isFinal = isFinal))
            } else {
                val v = runCatching { decodeInt(value) }.getOrNull()
                if (v != null) type.ints.add(IntField(name, v, isFinal = isFinal))
            }
        }
        return RModel(pkg, types.values.toList())
    }

    private fun read(p: Path): String = String(Files.readAllBytes(p), Charsets.UTF_8)

    private fun parse(text: String): RModel {
        var pkg = ""
        val types = ArrayList<TypeClass>()
        var cur: TypeClass? = null
        var arrName: String? = null            // non-null while accumulating a multi-line int[] literal
        var arrFinal = false
        val arrVals = ArrayList<Int>()

        fun finishArray() {
            cur?.arrays?.add(ArrayField(arrName!!, arrVals.toIntArray(), arrFinal))
            arrName = null; arrVals.clear()
        }
        fun collect(values: String) =
            values.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { arrVals.add(decodeInt(it)) }

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (arrName != null) {                              // inside an int[] literal
                collect(line.substringBefore('}'))
                if (line.contains('}')) finishArray()
                continue
            }
            when {
                line.startsWith("package ") ->
                    pkg = line.removePrefix("package ").substringBefore(';').trim()
                // Nested type: `public static [final] class <type> {`. The outer `public final class R` lacks
                // `static`, so it is skipped here and synthesized in [emit]. (`int[]` is matched before `int `.)
                line.startsWith("public static") && " class " in line -> {
                    val name = line.substringAfter(" class ").substringBefore('{').trim()
                    cur = TypeClass(name).also { types.add(it) }
                }
                line.startsWith("public static") && "int[] " in line -> {
                    arrFinal = "final" in line.substringBefore("int[]")
                    val rest = line.substringAfter("int[] ")
                    arrName = rest.substringBefore('=').trim()
                    arrVals.clear()
                    val after = rest.substringAfter('{', "")
                    if (after.isNotEmpty()) {
                        collect(after.substringBefore('}'))
                        if (after.contains('}')) finishArray()
                    }
                }
                line.startsWith("public static") && "int " in line -> {
                    val isFinal = "final" in line.substringBefore("int ")
                    val rest = line.substringAfter("int ").substringBefore(';')
                    val name = rest.substringBefore('=').trim()
                    cur?.ints?.add(IntField(name, decodeInt(rest.substringAfter('=')), isFinal))
                }
            }
        }
        return RModel(pkg, types)
    }

    /** Resource ids are unsigned hex (`0x7f…`, < 2^31 so they fit a positive int); styleable indices decimal. */
    private fun decodeInt(token: String): Int = java.lang.Long.decode(token.trim().removeSuffix(",").trim()).toInt()

    private fun emit(model: RModel, sink: (internalName: String, bytes: ByteArray) -> Unit): Int {
        val rName = "${model.pkg.replace('.', '/')}/R"
        // Outer `R` class: no fields, just declares its nested types.
        sink(rName, classBytes { cw ->
            cw.visit(Opcodes.V1_8, CLASS_ACCESS, rName, null, "java/lang/Object", null)
            model.types.forEach { cw.visitInnerClass("$rName\$${it.name}", rName, it.name, INNER_ACCESS) }
            emitDefaultCtor(cw)
        })
        for (t in model.types) {
            val internal = "$rName\$${t.name}"
            sink(internal, classBytes { cw ->
                // ACC_STATIC for a nested class lives ONLY in the InnerClasses attribute, never in the class's
                // own access_flags — so the class is PUBLIC|FINAL|SUPER and the `static` is recorded below.
                cw.visit(Opcodes.V1_8, CLASS_ACCESS, internal, null, "java/lang/Object", null)
                cw.visitInnerClass(internal, rName, t.name, INNER_ACCESS)
                // final id → ConstantValue (inlinable); non-final id → plain field, assigned in <clinit>.
                t.ints.forEach { f ->
                    cw.visitField(fieldAccess(f.isFinal), f.name, "I", null, if (f.isFinal) f.value else null).visitEnd()
                }
                // `R.styleable` arrays are never constants — always built in <clinit>, regardless of `final`.
                t.arrays.forEach { a -> cw.visitField(fieldAccess(a.isFinal), a.name, "[I", null, null).visitEnd() }
                emitDefaultCtor(cw)
                emitClinit(cw, internal, t.ints.filterNot { it.isFinal }, t.arrays)
            })
        }
        return 1 + model.types.size
    }

    private inline fun classBytes(build: (ClassWriter) -> Unit): ByteArray {
        val cw = ClassWriter(ClassWriter.COMPUTE_MAXS)
        build(cw)
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun emitDefaultCtor(cw: ClassWriter) {
        val mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null)
        mv.visitCode()
        mv.visitVarInsn(Opcodes.ALOAD, 0)
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /** Assign non-final scalar ids and build every `int[]` array — nothing to emit if both are empty. */
    private fun emitClinit(cw: ClassWriter, internal: String, nonFinalInts: List<IntField>, arrays: List<ArrayField>) {
        if (nonFinalInts.isEmpty() && arrays.isEmpty()) return
        val mv = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null)
        mv.visitCode()
        for (f in nonFinalInts) {
            pushInt(mv, f.value)
            mv.visitFieldInsn(Opcodes.PUTSTATIC, internal, f.name, "I")
        }
        for (a in arrays) {
            pushInt(mv, a.values.size)
            mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT)
            a.values.forEachIndexed { i, v ->
                mv.visitInsn(Opcodes.DUP)
                pushInt(mv, i)
                pushInt(mv, v)
                mv.visitInsn(Opcodes.IASTORE)
            }
            mv.visitFieldInsn(Opcodes.PUTSTATIC, internal, a.name, "[I")
        }
        mv.visitInsn(Opcodes.RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    private fun pushInt(mv: MethodVisitor, v: Int) = when {
        v == -1 -> mv.visitInsn(Opcodes.ICONST_M1)
        v in 0..5 -> mv.visitInsn(Opcodes.ICONST_0 + v)
        v in Byte.MIN_VALUE..Byte.MAX_VALUE -> mv.visitIntInsn(Opcodes.BIPUSH, v)
        v in Short.MIN_VALUE..Short.MAX_VALUE -> mv.visitIntInsn(Opcodes.SIPUSH, v)
        else -> mv.visitLdcInsn(v)
    }

    /** `public static [final]` for a field, mirroring the source's id finality. */
    private fun fieldAccess(isFinal: Boolean): Int =
        Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or (if (isFinal) Opcodes.ACC_FINAL else 0)

    /** A class's own `access_flags` (outer R and each nested type): no ACC_STATIC here. */
    private const val CLASS_ACCESS = Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL or Opcodes.ACC_SUPER
    /** An `InnerClasses` attribute entry for a `public static final` nested type. */
    private const val INNER_ACCESS = Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL
}
