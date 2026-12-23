package dev.ide.lang.kotlin.completion

import dev.ide.kotlin.syntax.psi.KtBinaryExpression
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtConstructorDelegationCall
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtLambdaArgument
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtSuperTypeCallEntry
import dev.ide.kotlin.syntax.psi.KtValueArgument
import dev.ide.kotlin.syntax.psi.KtValueArgumentList
import dev.ide.lang.completion.ArgumentTail
import dev.ide.lang.kotlin.resolve.KotlinResolver
import dev.ide.lang.kotlin.resolve.callTargetsWithDefaults
import dev.ide.lang.kotlin.resolve.canonicalTypeForCheck
import dev.ide.lang.kotlin.resolve.delegationCallTargets
import dev.ide.lang.kotlin.resolve.isJavaCallable
import dev.ide.lang.kotlin.symbols.KotlinSymbol
import dev.ide.lang.kotlin.symbols.KotlinType
import dev.ide.lang.kotlin.symbols.TypeRendering

/**
 * What follows the call argument being completed, by IntelliJ's rules (`SmartCompletionTailHandler`): a comma
 * while a later parameter still needs a value, the closing parenthesis after the last one. [parameterTypes] are
 * the types the candidates take there, which a value has to fit to finish the argument.
 */
internal class KotlinArgumentTail(val tail: ArgumentTail, val parameterTypes: List<KotlinType>) {

    companion object {
        /** The tail at [nameRef], or null: not the end of an argument, or the call's overloads disagree. */
        fun at(nameRef: KtNameReferenceExpression?, resolver: KotlinResolver): KotlinArgumentTail? {
            nameRef ?: return null
            var expr: KtExpression = nameRef
            // The selector of `a.b`, then the right side of `x + a.b`, end what they are part of.
            while (true) {
                val parent = expr.parent
                expr = when {
                    parent is KtQualifiedExpression && parent.selectorExpression === expr -> parent
                    parent is KtBinaryExpression && parent.right === expr -> parent
                    else -> break
                }
            }
            val arg = expr.parent as? KtValueArgument ?: return null
            if (arg is KtLambdaArgument || arg.isSpread) return null
            val list = arg.parent as? KtValueArgumentList ?: return null
            val targets = runCatching {
                when (val call = list.parent) {
                    is KtCallExpression -> resolver.callTargetsWithDefaults(call)
                    is KtSuperTypeCallEntry, is KtConstructorDelegationCall -> resolver.delegationCallTargets(call)
                    else -> emptyList()
                }
            }.getOrDefault(emptyList())

            val types = ArrayList<KotlinType>()
            val tails = HashSet<ArgumentTail>()
            for (target in targets) {
                val index = parameterIndex(target, arg, list) ?: continue
                // A Java constructor names its types as Java does (`java.lang.String`).
                (target.paramTypes[index] as? KotlinType)?.let { types += it; types += canonicalTypeForCheck(it) }
                when (val next = after(target, index, arg, list, isJava = resolver.isJavaCallable(target))) {
                    Next.Unknown -> return null
                    Next.Nothing -> Unit
                    is Next.Tail -> tails += next.tail
                }
            }
            return tails.singleOrNull()?.let { KotlinArgumentTail(it, types.distinct()) }
        }

        private sealed interface Next {
            /** Which parameters are optional is not known, so neither is what comes next. */
            object Unknown : Next
            object Nothing : Next
            class Tail(val tail: ArgumentTail) : Next
        }

        /** The parameter [arg] fills in [target], null when it takes no such argument. */
        private fun parameterIndex(target: KotlinSymbol, arg: KtValueArgument, list: KtValueArgumentList): Int? {
            val name = arg.getArgumentName()?.asName?.asString()
            val index = if (name != null) target.paramNames.indexOf(name) else list.arguments.indexOf(arg)
            return index.takeIf { it in target.paramTypes.indices }
        }

        private fun after(target: KotlinSymbol, index: Int, arg: KtValueArgument, list: KtValueArgumentList, isJava: Boolean): Next {
            val last = target.paramTypes.lastIndex
            // Java has no default values, and its methods' symbols say nothing about them.
            fun hasDefault(i: Int): Boolean? =
                if (isJava) false else target.paramHasDefault.takeIf { it.size == target.paramTypes.size }?.get(i)
            if (arg.getArgumentName() != null) {
                val used = list.arguments.mapNotNullTo(hashSetOf(index)) { parameterIndex(target, it, list) }
                val left = target.paramTypes.indices.filter { it !in used }
                if (left.isEmpty()) return Next.Tail(ArgumentTail.CLOSE_PAREN)
                val optional = left.map { hasDefault(it) ?: return Next.Unknown }
                return if (optional.all { it }) Next.Nothing else Next.Tail(ArgumentTail.COMMA)
            }
            // The last vararg takes any number of values, so there may be more.
            if (index == last) return if (target.varargParamIndex == index) Next.Nothing else Next.Tail(ArgumentTail.CLOSE_PAREN)
            for (i in index + 1..last) {
                if (target.varargParamIndex == i) continue
                // A function in last place can follow the parentheses as a lambda.
                val type = target.paramTypes[i] as? KotlinType
                if (i == last && type != null && TypeRendering.isFunctionType(type.qualifiedName)) continue
                if (hasDefault(i) ?: return Next.Unknown) continue
                return Next.Tail(ArgumentTail.COMMA)
            }
            return Next.Nothing
        }
    }
}
