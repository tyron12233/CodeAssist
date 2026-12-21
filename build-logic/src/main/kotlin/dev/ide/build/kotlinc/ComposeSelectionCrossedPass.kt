package dev.ide.build.kotlinc

import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Drops Compose foundation's "unexpectedly miss-crossed selection" check from
 * `MultiSelectionLayout.createSubSelections`, which crashed the app while the user dragged a long-press selection
 * inside a `SelectionContainer` (three 3.58.1 crash clusters, all this check).
 *
 * When a selection starts and ends in the same text, the check requires the handles-crossed flag to agree with
 * the order of the two offsets. In text whose visual order is not its character order (the app's Arabic UI, or
 * a chat line mixing Arabic with code) the two can disagree, and the precondition throws on the main thread.
 * Compose 1.12 removed it: that version returns the selection unchanged for a single selectable, which is
 * exactly what 1.11 does right after the check. So the call is replaced by popping its message, and the method
 * falls through to that same return. Nothing else in the class is touched.
 *
 * Remove this pass when the app moves to Compose foundation 1.12 or later.
 */
class ComposeSelectionCrossedPass : ArtPatchPass {

    override val name: String = "compose-selection-crossed"

    override fun handles(classFqn: String): Boolean = classFqn == TARGET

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
            if (name != METHOD) return mv
            return object : MethodVisitor(Opcodes.ASM9, mv) {
                override fun visitMethodInsn(
                    opcode: Int,
                    owner: String,
                    methodName: String,
                    methodDescriptor: String,
                    isInterface: Boolean,
                ) {
                    if (opcode == Opcodes.INVOKESTATIC && owner == THROWER_OWNER && methodName == THROWER &&
                        methodDescriptor == THROWER_DESCRIPTOR
                    ) {
                        super.visitInsn(Opcodes.POP)
                        return
                    }
                    super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface)
                }
            }
        }
    }

    private companion object {
        const val TARGET = "androidx.compose.foundation.text.selection.MultiSelectionLayout"
        const val METHOD = "createSubSelections"
        const val THROWER_OWNER = "androidx/compose/foundation/internal/InlineClassHelperKt"
        const val THROWER = "throwIllegalStateException"
        const val THROWER_DESCRIPTOR = "(Ljava/lang/String;)V"
    }
}
