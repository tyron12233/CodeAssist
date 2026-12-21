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

/** [ComposeSelectionCrossedPass] removes the miss-crossed check from `createSubSelections` only, and the rest runs on. */
class ComposeSelectionCrossedPassTest {

    private val pass = ComposeSelectionCrossedPass()

    @Test
    fun handlesOnlyTheMultiSelectionLayout() {
        assertTrue(pass.handles("androidx.compose.foundation.text.selection.MultiSelectionLayout"))
        assertFalse(pass.handles("androidx.compose.foundation.text.selection.SingleSelectionLayout"))
        assertTrue(ArtPatchPasses.handles("androidx.compose.foundation.text.selection.MultiSelectionLayout"))
    }

    @Test
    fun theCheckIsGoneFromCreateSubSelectionsAndTheMethodReturnsWhatFollowedIt() {
        val out = run(synthetic())
        assertEquals(mapOf("createSubSelections" to 0, "other" to 1), throwerCallsIn(out))
        // Defined without the thrower's class on the path: the rewritten method must not reference it at all.
        val loaded = object : ClassLoader(javaClass.classLoader) {
            fun define(): Class<*> = defineClass(TARGET.replace('/', '.'), out, 0, out.size)
        }.define()
        assertEquals("selection", loaded.getMethod("createSubSelections", Any::class.java).invoke(null, "selection"))
    }

    private fun run(bytes: ByteArray): ByteArray {
        val writer = ClassWriter(0)
        ClassReader(bytes).accept(pass.visitor(TARGET.replace('/', '.'), writer), 0)
        return writer.toByteArray()
    }

    /**
     * The shape of the real method: build the message, call the thrower (which returns normally in the bytecode),
     * then fall through to the return. A second method keeps its own call, which the pass must leave alone.
     */
    private fun synthetic(): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, TARGET, null, "java/lang/Object", null)
        fun method(name: String) {
            val mv = cw.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "(Ljava/lang/Object;)Ljava/lang/Object;", null, null)
            mv.visitCode()
            mv.visitLdcInsn("unexpectedly miss-crossed selection")
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, THROWER_OWNER, "throwIllegalStateException", "(Ljava/lang/String;)V", false)
            mv.visitVarInsn(Opcodes.ALOAD, 0)
            mv.visitInsn(Opcodes.ARETURN)
            mv.visitMaxs(1, 1)
            mv.visitEnd()
        }
        method("createSubSelections")
        method("other")
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun throwerCallsIn(bytes: ByteArray): Map<String, Int> {
        val calls = linkedMapOf<String, Int>()
        ClassReader(bytes).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(access: Int, name: String, descriptor: String?, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                if (name == "<init>") return null
                calls[name] = 0
                return object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(opcode: Int, owner: String, methodName: String, methodDescriptor: String, isInterface: Boolean) {
                        if (owner == THROWER_OWNER) calls[name] = calls.getValue(name) + 1
                    }
                }
            }
        }, 0)
        return calls
    }

    private companion object {
        const val TARGET = "androidx/compose/foundation/text/selection/MultiSelectionLayout"
        const val THROWER_OWNER = "androidx/compose/foundation/internal/InlineClassHelperKt"
    }
}
