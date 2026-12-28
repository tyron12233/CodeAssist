package dev.ide.build.kotlinc

import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Backports the Java 11 methods R8 calls that Android added in API 33 or never, for the R8 a forked VM runs.
 *
 * That R8 is dexed on its own into an asset, with no core-library desugaring, so on Android 12 and older the
 * calls resolve to nothing. `Collection.toArray(IntFunction)` sits in the shrinker's set-up, so EVERY minified
 * build whose R8 ran in the forked VM failed there with `NoSuchMethodError`; a phone with too little RAM to
 * fork runs the app's own (desugared) copy of R8 and never saw it, which is how it went unnoticed.
 *
 *  - `c.toArray(generator)` becomes `c.toArray((Object[]) generator.apply(0))`, the method's own default body.
 *    That holds one more value on the stack than the call it replaces, so the method's max stack is raised.
 *  - `out.toString(charset)` becomes `charset.decode(ByteBuffer.wrap(out.toByteArray())).toString()`, which
 *    decodes exactly as `new String(bytes, charset)` does (malformed input replaced, not thrown).
 *
 *  - `Files.readString(path[, charset])` becomes `charset.decode(ByteBuffer.wrap(Files.readAllBytes(path))).toString()`
 *    and `Files.writeString(path, text[, charset], options)` becomes
 *    `Files.write(path, text.toString().getBytes(charset), options)`. NO Android release has either method, so
 *    this one is not confined to old devices: R8 9.x reads every keep-rule file with `Files.readString`, and a
 *    release build failed on Android 14 with `NoSuchMethodError: No static method readString`. The forms
 *    without a charset push UTF-8 themselves, which is one more value on the stack. (Malformed input is replaced
 *    where `readString` would throw; a keep-rule file that is not UTF-8 then fails in the parser instead.)
 *
 *  - `map.keySet()` on a `ConcurrentHashMap`, compiled against a JDK, names the method by the return type the
 *    JDK declares: `keySet()Ljava/util/concurrent/ConcurrentHashMap$KeySetView;`. Android declares it as
 *    returning `Set` and only carries the `KeySetView` form from Android 9, so on Android 8.0 and 8.1 the call is
 *    a `NoSuchMethodError` (seen on an API 26 emulator with a three-line program). R8 9.x has the call in
 *    `LazyLoadedDexApplication.forEachProgramType`. Nothing a build runs today gets there: D8 merges, a release
 *    R8 run and L8 all complete on API 26 without it. It is rewritten anyway, so that a later R8 calling that
 *    method on a path builds do take cannot fail only on Android 8. It becomes `keySet()Ljava/util/Set;`,
 *    followed by a cast to `KeySetView`: that is what the method returns everywhere, and the cast leaves the
 *    verifier with the type the code after it was compiled for.
 *
 * All sites are plain invoke instructions here. A method reference to either would sit in an
 * `invokedynamic`'s bootstrap arguments and be missed; the scan of the built asset's method table is what
 * says there is none (see `R8CollectionArtPassTest`, which also runs the pass over the
 * real R8 jar and fails if any of these calls, or a method reference to one, is left).
 */
class R8CollectionArtPass : ArtPatchPass {

    override val name: String = "r8-java11-collection-backport"

    override fun handles(classFqn: String): Boolean = classFqn.startsWith("com.android.tools.r8.")

    override fun visitor(classFqn: String, next: ClassVisitor): ClassVisitor = Rewriter(next)

    private class Rewriter(next: ClassVisitor) : ClassVisitor(Opcodes.ASM9, next) {
        override fun visitMethod(
            access: Int,
            name: String?,
            descriptor: String?,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor {
            val mv = super.visitMethod(access, name, descriptor, signature, exceptions)
            return object : MethodVisitor(Opcodes.ASM9, mv) {
                private var deeper = false

                override fun visitMethodInsn(
                    opcode: Int,
                    owner: String,
                    methodName: String,
                    methodDescriptor: String,
                    isInterface: Boolean,
                ) {
                    val instance = opcode == Opcodes.INVOKEINTERFACE || opcode == Opcodes.INVOKEVIRTUAL
                    if (instance && methodName == "toArray" && methodDescriptor == TO_ARRAY_GENERATOR && isCollection(owner)) {
                        // [collection, generator] -> [collection, Object[]] -> [Object[]]
                        super.visitInsn(Opcodes.ICONST_0)
                        super.visitMethodInsn(Opcodes.INVOKEINTERFACE, INT_FUNCTION, "apply", "(I)Ljava/lang/Object;", true)
                        super.visitTypeInsn(Opcodes.CHECKCAST, "[Ljava/lang/Object;")
                        super.visitMethodInsn(Opcodes.INVOKEINTERFACE, COLLECTION, "toArray", "([Ljava/lang/Object;)[Ljava/lang/Object;", true)
                        deeper = true
                        return
                    }
                    if (opcode == Opcodes.INVOKEVIRTUAL && owner == BYTE_STREAM && methodName == "toString" &&
                        methodDescriptor == "(L$CHARSET;)Ljava/lang/String;"
                    ) {
                        // [stream, charset] -> [charset, bytes] -> [charset, buffer] -> [chars] -> [string]
                        super.visitInsn(Opcodes.SWAP)
                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, BYTE_STREAM, "toByteArray", "()[B", false)
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, BYTE_BUFFER, "wrap", "([B)L$BYTE_BUFFER;", false)
                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, CHARSET, "decode", "(L$BYTE_BUFFER;)Ljava/nio/CharBuffer;", false)
                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/nio/CharBuffer", "toString", "()Ljava/lang/String;", false)
                        return
                    }
                    if (opcode == Opcodes.INVOKEVIRTUAL && owner == CONCURRENT_HASH_MAP && methodName == "keySet" &&
                        methodDescriptor == "()L$KEY_SET_VIEW;"
                    ) {
                        // [map] -> [set] -> [key set view]
                        super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, CONCURRENT_HASH_MAP, "keySet", "()Ljava/util/Set;", false)
                        super.visitTypeInsn(Opcodes.CHECKCAST, KEY_SET_VIEW)
                        return
                    }
                    if (opcode == Opcodes.INVOKESTATIC && owner == FILES && rewriteFiles(methodName, methodDescriptor)) return
                    super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface)
                }

                /** Emits the replacement for a `Files.readString`/`writeString` call; false for any other method. */
                private fun rewriteFiles(methodName: String, methodDescriptor: String): Boolean {
                    when (methodName + methodDescriptor) {
                        "readString(L$PATH;)L$STRING;" -> {
                            // [path] -> [bytes] -> [buffer] -> [buffer, utf8] -> [utf8, buffer] -> [chars] -> [string]
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, FILES, "readAllBytes", "(L$PATH;)[B", false)
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, BYTE_BUFFER, "wrap", "([B)L$BYTE_BUFFER;", false)
                            super.visitFieldInsn(Opcodes.GETSTATIC, STANDARD_CHARSETS, "UTF_8", "L$CHARSET;")
                            super.visitInsn(Opcodes.SWAP)
                            decodeToString()
                            deeper = true
                        }
                        "readString(L$PATH;L$CHARSET;)L$STRING;" -> {
                            // [path, charset] -> [charset, path] -> [charset, bytes] -> [charset, buffer] -> [string]
                            super.visitInsn(Opcodes.SWAP)
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, FILES, "readAllBytes", "(L$PATH;)[B", false)
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, BYTE_BUFFER, "wrap", "([B)L$BYTE_BUFFER;", false)
                            decodeToString()
                        }
                        "writeString(L$PATH;L$CHAR_SEQUENCE;[L$OPEN_OPTION;)L$PATH;" -> {
                            // [path, text, options] -> [path, options, text] -> [path, options, string]
                            //   -> [path, options, string, utf8] -> [path, options, bytes] -> [path, bytes, options]
                            super.visitInsn(Opcodes.SWAP)
                            super.visitMethodInsn(Opcodes.INVOKEINTERFACE, CHAR_SEQUENCE, "toString", "()L$STRING;", true)
                            super.visitFieldInsn(Opcodes.GETSTATIC, STANDARD_CHARSETS, "UTF_8", "L$CHARSET;")
                            writeBytes()
                            deeper = true
                        }
                        "writeString(L$PATH;L$CHAR_SEQUENCE;L$CHARSET;[L$OPEN_OPTION;)L$PATH;" -> {
                            // [path, text, charset, options] -> [path, options, text, charset, options]
                            //   -> [path, options, text, charset] -> [path, options, charset, text]
                            //   -> [path, options, charset, string] -> [path, options, string, charset]
                            super.visitInsn(Opcodes.DUP_X2)
                            super.visitInsn(Opcodes.POP)
                            super.visitInsn(Opcodes.SWAP)
                            super.visitMethodInsn(Opcodes.INVOKEINTERFACE, CHAR_SEQUENCE, "toString", "()L$STRING;", true)
                            super.visitInsn(Opcodes.SWAP)
                            writeBytes()
                            deeper = true
                        }
                        else -> return false
                    }
                    return true
                }

                /** [charset, buffer] -> [string] */
                private fun decodeToString() {
                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, CHARSET, "decode", "(L$BYTE_BUFFER;)Ljava/nio/CharBuffer;", false)
                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/nio/CharBuffer", "toString", "()L$STRING;", false)
                }

                /** [path, options, string, charset] -> [path, options, bytes] -> [path, bytes, options] -> [path] */
                private fun writeBytes() {
                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, STRING, "getBytes", "(L$CHARSET;)[B", false)
                    super.visitInsn(Opcodes.SWAP)
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, FILES, "write", "(L$PATH;[B[L$OPEN_OPTION;)L$PATH;", false)
                }

                override fun visitMaxs(maxStack: Int, maxLocals: Int) {
                    super.visitMaxs(if (deeper) maxStack + 1 else maxStack, maxLocals)
                }
            }
        }
    }

    private companion object {
        /**
         * `Stream.toArray(IntFunction)` has the same name and erased descriptor, exists since API 24 and must be
         * left alone: rewritten, it fails with `IncompatibleClassChangeError` (a stream is no `Collection`). R8
         * calls the method on `java.util.List` and on `java.util.stream.Stream` only (method table of the asset).
         */
        fun isCollection(owner: String): Boolean = owner.startsWith("java/util/") && !owner.startsWith("java/util/stream/")

        const val TO_ARRAY_GENERATOR = "(Ljava/util/function/IntFunction;)[Ljava/lang/Object;"
        const val INT_FUNCTION = "java/util/function/IntFunction"
        const val COLLECTION = "java/util/Collection"
        const val BYTE_STREAM = "java/io/ByteArrayOutputStream"
        const val CHARSET = "java/nio/charset/Charset"
        const val BYTE_BUFFER = "java/nio/ByteBuffer"
        const val CONCURRENT_HASH_MAP = "java/util/concurrent/ConcurrentHashMap"
        const val KEY_SET_VIEW = "java/util/concurrent/ConcurrentHashMap\$KeySetView"
        const val FILES = "java/nio/file/Files"
        const val PATH = "java/nio/file/Path"
        const val OPEN_OPTION = "java/nio/file/OpenOption"
        const val STRING = "java/lang/String"
        const val CHAR_SEQUENCE = "java/lang/CharSequence"
        const val STANDARD_CHARSETS = "java/nio/charset/StandardCharsets"
    }
}
