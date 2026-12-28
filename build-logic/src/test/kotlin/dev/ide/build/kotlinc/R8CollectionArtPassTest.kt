package dev.ide.build.kotlinc

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [R8CollectionArtPass] removes R8's two API 33 calls, and the rewritten methods still give the same results. */
class R8CollectionArtPassTest {

    private val pass = R8CollectionArtPass()

    @Test
    fun handlesR8Only() {
        assertTrue(pass.handles("com.android.tools.r8.shaking.Enqueuer"))
        assertFalse(pass.handles("com.example.Other"))
    }

    @Test
    fun neitherApi33CallSurvives() {
        val calls = callsIn(runPass(synthetic()))
        assertTrue(calls.none { "toArray(Ljava/util/function/IntFunction;)" in it }, calls.toString())
        assertTrue(calls.none { "ByteArrayOutputStream.toString(Ljava/nio/charset/Charset;)" in it }, calls.toString())
    }

    @Test
    fun theRewrittenMethodsGiveTheSameResults() {
        val out = runPass(synthetic())
        val loaded = object : ClassLoader(javaClass.classLoader) {
            fun define(): Class<*> = defineClass("com.android.tools.r8.Synthetic", out, 0, out.size)
        }.define()

        val array = loaded.getMethod("array", java.util.List::class.java, java.util.function.IntFunction::class.java)
            .invoke(null, listOf("a", "b"), java.util.function.IntFunction { n -> arrayOfNulls<String>(n) })
        assertTrue(array is Array<*> && array.isArrayOf<String>(), "the generator's array type is kept")
        assertEquals(listOf("a", "b"), (array as Array<*>).toList())

        val stream = java.io.ByteArrayOutputStream().apply { write("héllo".toByteArray(Charsets.UTF_8)) }
        assertEquals(
            "héllo",
            loaded.getMethod("text", java.io.ByteArrayOutputStream::class.java, java.nio.charset.Charset::class.java)
                .invoke(null, stream, Charsets.UTF_8),
        )
    }

    /** `Stream.toArray(IntFunction)` shares the name and descriptor, is on every supported device, and is not a
     *  `Collection`: rewriting it made R8 fail with `IncompatibleClassChangeError`. */
    @Test
    fun aStreamsToArrayIsLeftAlone() {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "com/android/tools/r8/Streams", null, "java/lang/Object", null)
        cw.visitMethod(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "array",
            "(Ljava/util/stream/Stream;Ljava/util/function/IntFunction;)[Ljava/lang/Object;", null, null,
        ).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/stream/Stream", "toArray", "(Ljava/util/function/IntFunction;)[Ljava/lang/Object;", true)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(2, 2)
            visitEnd()
        }
        cw.visitEnd()
        assertEquals(
            listOf("java/util/stream/Stream.toArray(Ljava/util/function/IntFunction;)[Ljava/lang/Object;"),
            callsIn(runPass(cw.toByteArray())),
        )
    }

    /** `Files.readString`/`writeString` exist in no Android release; all four overloads are replaced and still work. */
    @Test
    fun filesReadStringAndWriteStringAreReplacedAndStillWork() {
        val out = runPass(syntheticFiles())
        val calls = callsIn(out)
        assertTrue(calls.none { "Files.readString" in it || "Files.writeString" in it }, calls.toString())

        val loaded = object : ClassLoader(javaClass.classLoader) {
            fun define(): Class<*> = defineClass("com.android.tools.r8.SyntheticFiles", out, 0, out.size)
        }.define()
        val path = java.nio.file.Path::class.java
        val text = CharSequence::class.java
        val charset = java.nio.charset.Charset::class.java
        val options = Array<java.nio.file.OpenOption>::class.java
        val none = arrayOf<java.nio.file.OpenOption>()
        val file = java.nio.file.Files.createTempFile("r8-files-pass", ".txt")
        try {
            assertEquals(file, loaded.getMethod("write", path, text, options).invoke(null, file, StringBuilder("héllo"), none))
            assertEquals("héllo", String(java.nio.file.Files.readAllBytes(file), Charsets.UTF_8))
            assertEquals("héllo", loaded.getMethod("read", path).invoke(null, file))

            assertEquals(file, loaded.getMethod("write", path, text, charset, options).invoke(null, file, "wörld", Charsets.ISO_8859_1, none))
            assertEquals("wörld", String(java.nio.file.Files.readAllBytes(file), Charsets.ISO_8859_1))
            assertEquals("wörld", loaded.getMethod("read", path, charset).invoke(null, file, Charsets.ISO_8859_1))
        } finally {
            java.nio.file.Files.deleteIfExists(file)
        }
    }

    /**
     * `ConcurrentHashMap.keySet()` is called by the name Android has on every version (returning `Set`), not the
     * JDK's (returning `KeySetView`), which Android 8 lacks; the result is still a `KeySetView` to the code after.
     */
    @Test
    fun concurrentHashMapKeySetIsCalledByTheNameAndroid8Has() {
        val map = "java/util/concurrent/ConcurrentHashMap"
        val view = "java/util/concurrent/ConcurrentHashMap\$KeySetView"
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "com/android/tools/r8/SyntheticKeys", null, "java/lang/Object", null)
        // static KeySetView keys(ConcurrentHashMap m) { return m.keySet(); }
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "keys", "(L$map;)L$view;", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, map, "keySet", "()L$view;", false)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(1, 1)
            visitEnd()
        }
        // The one-argument keySet(V) has been on Android since API 24 and must be left alone.
        cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "keys", "(L$map;Ljava/lang/Object;)L$view;", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, map, "keySet", "(Ljava/lang/Object;)L$view;", false)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(2, 2)
            visitEnd()
        }
        cw.visitEnd()
        val writer = ClassWriter(0)
        ClassReader(cw.toByteArray()).accept(pass.visitor("com.android.tools.r8.SyntheticKeys", writer), 0)
        val out = writer.toByteArray()
        assertEquals(listOf("$map.keySet()Ljava/util/Set;", "$map.keySet(Ljava/lang/Object;)L$view;"), callsIn(out))

        val loaded = object : ClassLoader(javaClass.classLoader) {
            fun define(): Class<*> = defineClass("com.android.tools.r8.SyntheticKeys", out, 0, out.size)
        }.define()
        val source = java.util.concurrent.ConcurrentHashMap<String, Int>().apply { put("a", 1); put("b", 2) }
        val keys = loaded.getMethod("keys", java.util.concurrent.ConcurrentHashMap::class.java).invoke(null, source)
        assertTrue(keys is java.util.concurrent.ConcurrentHashMap.KeySetView<*, *>)
        assertEquals(setOf("a", "b"), (keys as Set<*>).toSet())
    }

    /**
     * The pass run over the R8 this build bundles: no call the pass exists to remove may be left, as an invoke
     * instruction or as a method reference in an `invokedynamic` (which the pass does not rewrite, so one
     * appearing after an R8 upgrade has to fail here and not on a device).
     */
    @Test
    fun theBundledR8IsLeftWithNoneOfTheCalls() {
        val jar = java.io.File(com.android.tools.r8.R8::class.java.protectionDomain.codeSource.location.toURI())
        val banned = { owner: String, name: String, descriptor: String ->
            (owner == "java/nio/file/Files" && (name == "readString" || name == "writeString")) ||
                (owner == "java/util/concurrent/ConcurrentHashMap" && name == "keySet" && descriptor.endsWith("KeySetView;")) ||
                (owner == "java/io/ByteArrayOutputStream" && name == "toString" && descriptor == "(Ljava/nio/charset/Charset;)Ljava/lang/String;") ||
                (name == "toArray" && descriptor == "(Ljava/util/function/IntFunction;)[Ljava/lang/Object;" &&
                    owner.startsWith("java/util/") && !owner.startsWith("java/util/stream/"))
        }
        val left = ArrayList<String>()
        var rewritten = 0
        java.util.zip.ZipFile(jar).use { zip ->
            for (entry in zip.entries()) {
                if (!entry.name.endsWith(".class") || !entry.name.startsWith("com/android/tools/r8/")) continue
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                val writer = ClassWriter(0)
                ClassReader(bytes).accept(pass.visitor(entry.name.removeSuffix(".class").replace('/', '.'), writer), 0)
                val patched = writer.toByteArray()
                if (!patched.contentEquals(bytes)) rewritten++
                ClassReader(patched).accept(object : ClassVisitor(Opcodes.ASM9) {
                    override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor =
                        object : MethodVisitor(Opcodes.ASM9) {
                            override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                                if (banned(owner, name, descriptor)) left += "${entry.name}: $owner.$name$descriptor"
                            }
                            override fun visitInvokeDynamicInsn(name: String, descriptor: String, bootstrap: org.objectweb.asm.Handle, vararg arguments: Any?) {
                                for (h in arguments.filterIsInstance<org.objectweb.asm.Handle>()) {
                                    if (banned(h.owner, h.name, h.desc)) left += "${entry.name}: method reference to ${h.owner}.${h.name}${h.desc}"
                                }
                            }
                        }
                }, 0)
            }
        }
        assertTrue(rewritten > 0, "the pass rewrote nothing in ${jar.name}; is this still the R8 jar?")
        assertTrue(left.isEmpty(), "calls ART cannot resolve are left in ${jar.name}:\n" + left.joinToString("\n"))
    }

    /** `read(Path)`, `read(Path, Charset)`, `write(Path, CharSequence, OpenOption[])` and
     *  `write(Path, CharSequence, Charset, OpenOption[])`, each one `Files` call with javac's exact max stack. */
    private fun syntheticFiles(): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "com/android/tools/r8/SyntheticFiles", null, "java/lang/Object", null)
        fun method(name: String, descriptor: String, target: String) {
            val args = org.objectweb.asm.Type.getArgumentTypes(descriptor).size
            cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, descriptor, null, null).apply {
                visitCode()
                for (i in 0 until args) visitVarInsn(Opcodes.ALOAD, i)
                visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", target, descriptor, false)
                visitInsn(Opcodes.ARETURN)
                visitMaxs(args, args)
                visitEnd()
            }
        }
        val p = "Ljava/nio/file/Path;"; val c = "Ljava/nio/charset/Charset;"; val o = "[Ljava/nio/file/OpenOption;"
        method("read", "($p)Ljava/lang/String;", "readString")
        method("read", "($p$c)Ljava/lang/String;", "readString")
        method("write", "(${p}Ljava/lang/CharSequence;$o)$p", "writeString")
        method("write", "(${p}Ljava/lang/CharSequence;$c$o)$p", "writeString")
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun runPass(bytes: ByteArray): ByteArray {
        val writer = ClassWriter(0)
        ClassReader(bytes).accept(pass.visitor("com.android.tools.r8.Synthetic", writer), 0)
        return writer.toByteArray()
    }

    /**
     * `static Object[] array(List l, IntFunction g) { return l.toArray(g); }` and
     * `static String text(ByteArrayOutputStream o, Charset c) { return o.toString(c); }`, each with the exact
     * max stack javac gives it, so the pass has to raise the first one itself.
     */
    private fun synthetic(): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, "com/android/tools/r8/Synthetic", null, "java/lang/Object", null)
        cw.visitMethod(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "array",
            "(Ljava/util/List;Ljava/util/function/IntFunction;)[Ljava/lang/Object;", null, null,
        ).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "toArray", "(Ljava/util/function/IntFunction;)[Ljava/lang/Object;", true)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(2, 2)
            visitEnd()
        }
        cw.visitMethod(
            Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "text",
            "(Ljava/io/ByteArrayOutputStream;Ljava/nio/charset/Charset;)Ljava/lang/String;", null, null,
        ).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/io/ByteArrayOutputStream", "toString", "(Ljava/nio/charset/Charset;)Ljava/lang/String;", false)
            visitInsn(Opcodes.ARETURN)
            visitMaxs(2, 2)
            visitEnd()
        }
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun callsIn(bytes: ByteArray): List<String> {
        val calls = ArrayList<String>()
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String?, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor =
                object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                        calls.add("$owner.$name$descriptor")
                    }
                }
        }, 0)
        return calls
    }
}
