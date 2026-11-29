package dev.ide.lang.kotlin.resolve

import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtCallableReferenceExpression
import dev.ide.kotlin.syntax.psi.KtDotQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtThisExpression
import dev.ide.lang.kotlin.symbols.KotlinSymbol
import dev.ide.lang.kotlin.symbols.KotlinSymbolService
import dev.ide.lang.kotlin.symbols.KotlinType
import dev.ide.lang.resolve.SymbolKind
import dev.ide.lang.resolve.TypeRef

/**
 * Bidirectional, constraint-based inference of a single call's type arguments — the resolver's stand-in for
 * the compiler's argument-analysis + completion. Explicit type arguments pin verbatim; otherwise every value
 * argument contributes a subtyping constraint on the parameter it fills, a lambda argument is typed TOP-DOWN
 * (its parameters from the callee, via [withLambdaShape]) so its body's result constrains the parameter's
 * functional return BOTTOM-UP, and [expected] (the type the context wants) bounds any return-position variable
 * the arguments underdetermine. The constraint system ([KotlinConstraintSystem]) decomposes and incorporates
 * these, then fixes each variable. Returns only the variables it solved; the caller merges them additively.
 */
internal fun KotlinResolver.inferCallBindings(
    sym: KotlinSymbol,
    call: KtCallExpression,
    expected: KotlinType?
): Map<String, TypeRef> {
    if (sym.typeParameters.isEmpty()) return emptyMap()
    val erasure = methodTypeParamErasure(sym)
    val cs = newConstraintSystem(sym)

    call.typeArgumentList?.arguments?.takeIf { it.isNotEmpty() }?.let { targs ->
        sym.typeParameters.forEachIndexed { i, name ->
            targs.getOrNull(i)?.typeReference?.text?.let { service.typeFromText(it, fileContext, enclosingClassFqnOf(call)) }
                ?.let { cs.fix(name, it) }
        }
        return cs.solve(erasure)
    }

    // Expected return type (top-down): `emptyList<T>() : List<String>` ⇒ T = String. The return must be
    // assignable to the expected type, so `returnType <: expected` bounds the return-position variables.
    val ret = sym.type as? KotlinType
    if (expected != null && !expected.isTypeParameter && ret != null) cs.addSubtypeConstraint(
        ret,
        expected
    )

    call.valueArguments.forEachIndexed { i, arg ->
        val expr = arg.getArgumentExpression() ?: return@forEachIndexed
        val pt = (sym.paramTypes.getOrNull(lambdaParamIndex(call, i, sym))
            ?: sym.paramTypes.lastOrNull()) as? KotlinType
            ?: return@forEachIndexed
        if (expr is KtLambdaExpression) {
            val shape = service.functionalShape(pt) ?: return@forEachIndexed
            val partial = cs.solve() // earlier args' bindings inform this lambda's parameter types
            val inputs = shape.parameterTypes.map { p ->
                (p as? KotlinType)?.let {
                    service.substitute(
                        it,
                        partial
                    )
                }
            }
            // Coercion to Unit ([coercesResultToUnit]): a block whose result is `Unit`, either declared
            // (`() -> Unit`) or already fixed to it by the expected type (`fun f(): Unit = coroutineScope { … }`
            // bounds `<R>` above by `Unit`), DISCARDS its body's result, so that result constrains nothing.
            // Without this the trailing `launch`'s `Job` became a lower bound on an `R` the expected type had
            // capped at `Unit`: a contradiction, and a `Job`-typed call.
            val functionalReturn = (shape.returnType as? KotlinType)?.let { service.substitute(it, partial) }
            val bodyResult = if (coercesResultToUnit(functionalReturn)) null else withLambdaShape(
                expr,
                KotlinSymbolService.FunctionalShape(
                    inputs, shape.returnType, shape.isExtension,
                    // Carried so a lambda scored top-down keeps the receiver its shape provides (a SAM
                    // `fun interface`'s extension receiver has no other route into [expectedLambdaShape]).
                    receiverType = (shape.receiverType as? KotlinType)?.let { service.substitute(it, partial) }
                        ?: shape.receiverType,
                )
            ) {
                inferLambdaResult(expr) as? KotlinType
            }
            cs.addSubtypeConstraint(bodyResult, shape.returnType) // body result ≤ functional return
            // Builder inference (@BuilderInference): when the lambda's parameter is an extension function type
            // whose RECEIVER mentions an unbound type variable (`buildList`'s `MutableList<E>.() -> Unit`),
            // infer that variable from the body's calls on the receiver (`add(1)` ⇒ E = Int).
            if (pt.isExtensionFunctionType) {
                (pt.typeArguments.firstOrNull() as? KotlinType)
                    ?.takeIf { r -> r.typeArguments.any { (it as? KotlinType)?.isTypeParameter == true } }
                    ?.let { inferBuilderVars(it, expr, cs) }
            }
        } else if (expr is KtCallableReferenceExpression && service.functionalShape(pt) != null) {
            // A callable reference fills a functional parameter as a lambda does: its target's result
            // constrains the functional return (`let(regex::find)` ⇒ `R = MatchResult?`). Its own type is a
            // `KFunction`/`KProperty`, which never unifies with `(T) -> R`, so the generic branch bound nothing.
            val shape = service.functionalShape(pt)!!
            val functionalReturn = (shape.returnType as? KotlinType)?.let { service.substitute(it, cs.solve()) }
            if (!coercesResultToUnit(functionalReturn)) {
                callableReferenceResultType(expr, shape)?.let { cs.addSubtypeConstraint(it, shape.returnType) }
            }
        } else {
            // A SPREAD argument (`listOf(*arr)`) passes the array's ELEMENTS to the vararg, whose parameter type
            // is the element type: constraining the whole `Array<String>` against it typed the call `List<Array>`.
            val argType = inferType(expr)?.let { if (arg.getSpreadElement() != null) spreadElementType(it) else it }
            argType?.let { cs.addSubtypeConstraint(it, pt) } // argument ≤ parameter
        }
    }
    // No erasure fallback: return ONLY variables a constraint solved, so the caller's additive merge touches
    // nothing the ad-hoc path already covered (which keeps its own erased-bound fallback).
    return cs.solve()
}

/**
 * Builder inference: constrain the builder [receiverType]'s variable type arguments (`MutableList<E>`,
 * `MutableMap<K, V>`) from the lambda body's calls ON that receiver. Each bare call `member(args)` in the body
 * that names a member of [receiverType] contributes `argType <: memberParamType`, and since the member's
 * parameters are the receiver's type variables (`add(E)`, `put(K, V)`) that binds them — so `buildList { add(1) }`
 * infers `E = Int`. Bounded to the body's top-level bare/`this.` calls (the idiomatic builder shape); a builder
 * whose element type is only observable through more elaborate flow degrades to unbound, never wrong.
 */
private fun KotlinResolver.inferBuilderVars(
    receiverType: KotlinType,
    lambda: KtLambdaExpression,
    cs: KotlinConstraintSystem
) {
    val body = lambda.bodyExpression ?: return

    // Every bare (or `this.`) call ON the builder receiver anywhere in the body constrains its variables — not
    // just top-level statements, so `for (x in xs) add(x)`, `if (c) add(1)`, and inline `repeat(n) { add(it) }`
    // all count. A call with a non-`this` explicit receiver (`other.add(x)`) is NOT on the builder, so skipped.
    fun visit(e: KtElement) {
        if (e is KtCallExpression && isBuilderReceiverCall(e)) {
            (e.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()?.let { name ->
                service.membersNamed(receiverType.qualifiedName, receiverType.typeArguments, name)
                    .firstOrNull { it.kind == SymbolKind.METHOD && it.paramTypes.size == e.valueArguments.size }
                    ?.let { member ->
                        // Fixation on demand: a builder call whose result IS one of the builder's variables
                        // (`get(): S`), used where its type is needed (an argument of another call, a receiver),
                        // fixes that variable to what the calls before it constrained. A later call no longer
                        // widens it: `yield(b); myWith(get()) { }; yield(a)` keeps `S = B`, and `yield(a)` is the
                        // mismatch.
                        val result = member.type as? KotlinType
                        if (result != null && result.isTypeParameter && e.valueArguments.isEmpty() && resultIsDemanded(e)) {
                            cs.solve()[result.qualifiedName]?.let { fixed ->
                                (fixed as? KotlinType)?.takeIf { !it.isTypeParameter }?.let { cs.fix(result.qualifiedName, it) }
                            }
                        }
                        e.valueArguments.forEachIndexed { i, arg ->
                            val pt = member.paramTypes.getOrNull(i) as? KotlinType
                                ?: return@forEachIndexed
                            arg.getArgumentExpression()?.let { inferType(it) }
                                ?.takeIf { !it.isTypeParameter }
                                ?.let { cs.addSubtypeConstraint(it, pt) }
                        }
                    }
            }
        }
        var c = e.firstChild
        while (c != null) {
            visit(c); c = c.nextSibling
        }
    }
    visit(body)
}

/** Whether [call]'s value is consumed where its type has to be known: as a call's argument or as a receiver. */
private fun resultIsDemanded(call: KtCallExpression): Boolean {
    var e: KtElement = call
    val q = call.parent as? KtQualifiedExpression
    if (q != null && q.selectorExpression === call) {
        if (q.parent is KtQualifiedExpression && (q.parent as KtQualifiedExpression).receiverExpression === q) return true
        e = q
    }
    val p = e.parent
    return p is dev.ide.kotlin.syntax.psi.KtValueArgument ||
        (p is KtQualifiedExpression && p.receiverExpression === e)
}

/** A call reached on the IMPLICIT builder receiver: a bare `member(args)` (no qualifier) or an explicit
 *  `this.member(args)` — not `other.member(args)` (a call on some other value). */
private fun isBuilderReceiverCall(call: KtCallExpression): Boolean {
    val q = call.parent as? KtQualifiedExpression ?: return true // bare call → implicit receiver
    return q.selectorExpression === call && q.receiverExpression is KtThisExpression
}

/** A constraint system seeded with [sym]'s type parameters and their declared (erased) upper bounds. */
internal fun KotlinResolver.newConstraintSystem(sym: KotlinSymbol): KotlinConstraintSystem {
    val cs = KotlinConstraintSystem(service)
    val bounds = methodTypeParamErasure(sym)
    sym.typeParameters.forEach { cs.registerVariable(it, bounds[it] as? KotlinType) }
    return cs
}

/** The element type a spread `*arr` contributes to a vararg: `Array<E>` → E, a primitive array → its primitive
 *  (`IntArray` → Int). Null when [arrayType] is not an array, so no constraint is guessed from it. */
internal fun KotlinResolver.spreadElementType(arrayType: KotlinType): KotlinType? {
    if (arrayType.qualifiedName == "kotlin.Array") return arrayType.typeArguments.firstOrNull() as? KotlinType
    val prim = PRIMITIVE_ARRAY_ELEMENTS[arrayType.qualifiedName] ?: return null
    return service.typeByFqn(prim)
}

private val PRIMITIVE_ARRAY_ELEMENTS = mapOf(
    "kotlin.IntArray" to "kotlin.Int", "kotlin.LongArray" to "kotlin.Long", "kotlin.ShortArray" to "kotlin.Short",
    "kotlin.ByteArray" to "kotlin.Byte", "kotlin.CharArray" to "kotlin.Char", "kotlin.FloatArray" to "kotlin.Float",
    "kotlin.DoubleArray" to "kotlin.Double", "kotlin.BooleanArray" to "kotlin.Boolean",
    "kotlin.UIntArray" to "kotlin.UInt", "kotlin.ULongArray" to "kotlin.ULong",
    "kotlin.UShortArray" to "kotlin.UShort", "kotlin.UByteArray" to "kotlin.UByte",
)
