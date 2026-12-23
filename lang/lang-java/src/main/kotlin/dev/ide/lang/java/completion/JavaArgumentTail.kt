package dev.ide.lang.java.completion

import com.intellij.psi.PsiCallExpression
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiEllipsisType
import com.intellij.psi.PsiExpressionList
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiTypes
import com.intellij.psi.PsiVariable
import com.intellij.psi.util.PsiUtil
import com.intellij.psi.util.TypeConversionUtil
import dev.ide.lang.completion.ArgumentTail
import dev.ide.lang.completion.CaretAction
import dev.ide.lang.completion.CompletionItem
import dev.ide.lang.completion.CompletionItemKind
import dev.ide.lang.java.env.JavaEnvironment
import dev.ide.lang.java.resolve.JavaSymbol

/**
 * What follows the call argument being completed, by IntelliJ's rules (`ExpectedTypesProvider`): a comma before
 * another parameter, the closing parenthesis after the last one, nothing where a vararg makes either possible.
 * [overloads] are the parameter the argument fills, and what follows it, in each method the call may mean.
 */
internal class JavaArgumentTail private constructor(private val overloads: List<Overload>) {

    private class Overload(val parameter: PsiType, val tail: ArgumentTail?)

    /** The tail for [item] as the whole argument: the one every overload that takes it agrees on. */
    fun after(item: CompletionItem): ArgumentTail? {
        if (item.caret != CaretAction.AtEnd) return null
        val type = valueType(item) ?: return null
        return overloads.filter { accepts(it.parameter, type) }.mapTo(HashSet()) { it.tail }.singleOrNull()
    }

    private fun valueType(item: CompletionItem): PsiType? {
        if (item.kind == CompletionItemKind.KEYWORD) return when (item.label) {
            "true", "false" -> PsiTypes.booleanType()
            "null" -> PsiTypes.nullType()
            else -> null
        }
        return when (val psi = (item.symbol as? JavaSymbol)?.psi) {
            is PsiVariable -> psi.type
            is PsiMethod -> psi.returnType?.takeIf { it != PsiTypes.voidType() && item.insertText == "${psi.name}()" }
            else -> null
        }
    }

    companion object {
        fun at(ref: PsiReferenceExpression?, env: JavaEnvironment): JavaArgumentTail? {
            val list = ref?.parent as? PsiExpressionList ?: return null
            val call = list.parent as? PsiCallExpression ?: return null
            val args = list.expressions
            val index = args.indexOfFirst { it === ref }
            if (index < 0) return null
            val overloads = env.facade.resolveHelper.getReferencedMethodCandidates(call, false).mapNotNull { candidate ->
                val method = candidate.element as? PsiMethod ?: return@mapNotNull null
                val params = method.parameterList.parameters
                fun typeAt(i: Int): PsiType? {
                    val param = params.getOrNull(i) ?: params.lastOrNull()?.takeIf { it.isVarArgs } ?: return null
                    val type = candidate.substitutor.substitute(param.type) ?: return null
                    return if (type is PsiEllipsisType) type.componentType else type
                }
                val parameter = typeAt(index) ?: return@mapNotNull null
                val earlierFit = (0 until index).all { i ->
                    val given = args[i].type
                    given == null || typeAt(i)?.let { accepts(it, given) } == true
                }
                if (!earlierFit) return@mapNotNull null
                val tail = when {
                    index >= params.size || params[index].isVarArgs -> null
                    index == params.size - 1 -> ArgumentTail.CLOSE_PAREN
                    index == params.size - 2 && params[index + 1].isVarArgs -> null
                    else -> ArgumentTail.COMMA
                }
                Overload(parameter, tail)
            }
            return if (overloads.all { it.tail == null }) null else JavaArgumentTail(overloads)
        }

        /** Type arguments are left out, and a type parameter takes (or gives) anything: what it stands for here
         *  is not worked out. */
        private fun accepts(parameter: PsiType, value: PsiType): Boolean {
            if (isTypeParameter(parameter) || isTypeParameter(value)) return true
            return TypeConversionUtil.isAssignable(TypeConversionUtil.erasure(parameter), TypeConversionUtil.erasure(value))
        }

        private fun isTypeParameter(type: PsiType): Boolean =
            (PsiUtil.resolveClassInClassTypeOnly(type) as PsiClass?) is PsiTypeParameter
    }
}
