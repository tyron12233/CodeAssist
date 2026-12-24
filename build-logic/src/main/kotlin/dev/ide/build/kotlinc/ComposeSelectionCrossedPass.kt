package dev.ide.build.kotlinc

import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * Corrects a miss-crossed selection in Compose foundation's `MultiSelectionLayout.createSubSelections` instead of
 * throwing on it, which crashed the app while the user dragged a long-press selection inside a
 * `SelectionContainer`.
 *
 * When a selection starts and ends in the same text, the method requires the handles-crossed flag to agree with
 * the order of the two offsets. In text whose visual order is not its character order (the app's Arabic UI, or
 * a chat line mixing Arabic with code) the two can disagree. Dropping the check is not enough: drawing and
 * copying the selection order the offsets by the same flag, and a range that ends before it starts throws there.
 *
 * The call to the thrower is reached only for a mismatched selection, and the method reads its parameter again
 * after it. So the call becomes `selection = selection.copy(handlesCrossed = !selection.handlesCrossed)`, the
 * correction `SingleSelectionLayout.createSubSelections` makes for the same case. The rest of the class is
 * untouched.
 *
 * Compose 1.12.0-beta01 has no check here and passes the mismatched selection on to the drawing code, so moving
 * to 1.12 does not by itself make this pass unnecessary.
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
                        uncrossSelection()
                        return
                    }
                    super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface)
                }

                private fun uncrossSelection() {
                    super.visitInsn(Opcodes.POP) // the message
                    super.visitVarInsn(Opcodes.ALOAD, SELECTION_PARAMETER)
                    selectionCall("getStart", "()L$ANCHOR;")
                    selectionCall("getEnd", "()L$ANCHOR;")
                    selectionCall("getHandlesCrossed", "()Z")
                    super.visitInsn(Opcodes.ICONST_1)
                    super.visitInsn(Opcodes.IXOR)
                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SELECTION, "copy", "(L$ANCHOR;L$ANCHOR;Z)L$SELECTION;", false)
                    super.visitVarInsn(Opcodes.ASTORE, SELECTION_PARAMETER)
                }

                private fun selectionCall(getter: String, getterDescriptor: String) {
                    super.visitVarInsn(Opcodes.ALOAD, SELECTION_PARAMETER)
                    super.visitMethodInsn(Opcodes.INVOKEVIRTUAL, SELECTION, getter, getterDescriptor, false)
                }

                override fun visitMaxs(maxStack: Int, maxLocals: Int) =
                    super.visitMaxs(maxOf(maxStack, COPY_STACK), maxLocals)
            }
        }
    }

    private companion object {
        const val TARGET = "androidx.compose.foundation.text.selection.MultiSelectionLayout"
        const val METHOD = "createSubSelections"
        const val SELECTION = "androidx/compose/foundation/text/selection/Selection"
        const val ANCHOR = "androidx/compose/foundation/text/selection/Selection\$AnchorInfo"

        /** The local slot of the method's only parameter. */
        const val SELECTION_PARAMETER = 1

        /** The receiver of `copy`, its three arguments, and the constant the flag is flipped with. */
        const val COPY_STACK = 5
        const val THROWER_OWNER = "androidx/compose/foundation/internal/InlineClassHelperKt"
        const val THROWER = "throwIllegalStateException"
        const val THROWER_DESCRIPTOR = "(Ljava/lang/String;)V"
    }
}
