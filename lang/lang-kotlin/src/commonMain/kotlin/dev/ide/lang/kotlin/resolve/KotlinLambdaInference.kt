package dev.ide.lang.kotlin.resolve

import dev.ide.kotlin.syntax.psi.KtAnnotatedExpression
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtCallableReferenceExpression
import dev.ide.kotlin.syntax.psi.KtDotQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtLabeledExpression
import dev.ide.kotlin.syntax.psi.KtLambdaArgument
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtParenthesizedExpression
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtPropertyAccessor
import dev.ide.kotlin.syntax.psi.KtReturnExpression
import dev.ide.kotlin.syntax.psi.KtValueArgument
import dev.ide.kotlin.syntax.psi.KtValueArgumentList
import dev.ide.kotlin.syntax.psi.ValueArgument
import dev.ide.kotlin.syntax.psi.collectDescendantsOfType
import dev.ide.kotlin.syntax.psi.getStrictParentOfType
import dev.ide.lang.kotlin.symbols.KotlinSymbol
import dev.ide.lang.kotlin.symbols.KotlinSymbolService
import dev.ide.lang.kotlin.symbols.KotlinType
import dev.ide.lang.kotlin.symbols.TypeRendering
import dev.ide.lang.resolve.TypeRef

/** Lambda inference: expected functional type, receiver and parameter types, and the enclosing-call parameter slot. */

/** A lambda fills a functional parameter (a Kotlin `(…) -> R` or a Java SAM); bind its result type
 *  parameter from the lambda's inferred result (`map { … }`'s `R`, `let`'s `R`). */
internal fun KotlinResolver.bindLambdaReturn(
    pt: KotlinType,
    lambda: KtLambdaExpression,
    bindings: MutableMap<String, TypeRef>
) {
    val r = service.functionalShape(pt)?.returnType as? KotlinType ?: return
    if (r.isTypeParameter) inferLambdaResult(lambda)?.let { bindFunctionalResult(r, it, bindings) }
}

/** A callable reference fills a functional parameter as a lambda does: its target's result binds the
 *  parameter's result type parameter (`let(regex::find)` ⇒ `R = MatchResult?`, `map(P::age)` ⇒ `R = Int`).
 *  False when [pt] is not functional, so the caller types the reference as an ordinary value instead. */
internal fun KotlinResolver.bindCallableReferenceReturn(
    pt: KotlinType,
    ref: KtCallableReferenceExpression,
    bindings: MutableMap<String, TypeRef>
): Boolean {
    val shape = service.functionalShape(pt) ?: return false
    val r = shape.returnType as? KotlinType ?: return false
    if (r.isTypeParameter) callableReferenceResultType(ref, shape)?.let { bindFunctionalResult(r, it, bindings) }
    return true
}

private fun bindFunctionalResult(r: KotlinType, result: TypeRef, bindings: MutableMap<String, TypeRef>) {
    // A NULLABLE functional return `R?` (the `mapNotNull` `transform: (T) -> R?` shape, `R : Any`) absorbs
    // one level of the result's nullability: `{ … : Note? }` binds R = Note, so the call's `List<R>` is
    // `List<Note>`, not `List<Note?>` (which would make the elements spuriously nullable). A bare `R`
    // (`map { … }`, `let { … }`) keeps the result's nullability unchanged.
    val bound = if (r.nullable && result is KotlinType) result.withNullable(false) else result
    bindings.getOrPut(r.qualifiedName) { bound }
}

/**
 * Kotlin's COERCION TO UNIT: a lambda whose expected functional return type is `Unit` DISCARDS its body's
 * result. The last expression's type neither has to fit that return nor tells inference anything about it, so
 * `forEach { list.add(x) }` is fine despite `add` returning `Boolean`, and `fun f(): Unit = coroutineScope
 * { launch { … } }` fixes `coroutineScope`'s `<R>` to `Unit` rather than to the trailing `launch`'s `Job`.
 * Exactly `Unit` counts: a `Unit?` return keeps the value, and a still-free type VARIABLE is one inference
 * has yet to fix (the call sites substitute what is known before asking).
 */
internal fun coercesResultToUnit(functionalReturn: TypeRef?): Boolean {
    val r = functionalReturn as? KotlinType ?: return false
    return !r.isTypeParameter && !r.nullable && r.qualifiedName == "kotlin.Unit"
}

internal fun KotlinResolver.inferLambdaResult(lambda: KtLambdaExpression): TypeRef? {
    val statements = lambda.bodyExpression?.statements ?: return null
    // An empty lambda body (`{ }`) has result type Unit. This is what makes `remember { }` type as Unit — and
    // in turn makes a `by`-delegate on it invalid (Unit has no getValue/setValue). A non-empty body's result is
    // its last statement's type.
    if (statements.isEmpty()) return service.typeByFqn("kotlin.Unit")
    val returns = returnsToItself(lambda)
    // A bare `return@label` aimed at this lambda returns Unit from it, which makes the whole lambda's result
    // Unit and coerces the last statement away: `run { if (p) return@run; completed() }` is a `Unit`, not the
    // `String` its last line computes.
    if (returns.any { it.returnedExpression == null }) return service.typeByFqn("kotlin.Unit")
    val returned = returns.mapNotNull { it.returnedExpression }
    if (returned.isEmpty()) return inferType(statements.last())
    // `return@label value` is how a lambda yields a value from anywhere in its body, and its result is the
    // common type of all of them AND the last expression. The last statement may itself be one of the returns
    // (`map { …; return@map x + y }`), which as an expression is `Nothing`: the join leaves a `Nothing` out, so
    // the value it carries is what counts. Typing the lambda from its last statement alone made that
    // `List<Nothing>`, and ignored a `return@map "s"` earlier in the body altogether.
    return inferBranchUnion(returned + statements.last())
}

/**
 * The `return@label` expressions in [lambda] that return FROM it: the label is the explicit one (`f@{ … }`) or the
 * name of the call the lambda is passed to (`run`, `map`), and the nearest enclosing lambda is this one. A plain
 * `return` leaves the enclosing function, not the lambda, so it is not here.
 */
private fun returnsToItself(lambda: KtLambdaExpression): List<KtReturnExpression> {
    val body = lambda.bodyExpression ?: return emptyList()
    if (!body.text.contains("return@")) return emptyList()
    val labels = HashSet<String>()
    (lambda.parent as? KtLabeledExpression)?.getLabelName()?.let { labels += it }
    // The implicit label is the name of the call the lambda is passed to (`run`, `forEach`).
    val arg = lambda.parent as? KtValueArgument ?: lambda.parent?.parent as? KtValueArgument
    val call = (arg?.parent as? KtValueArgumentList)?.parent as? KtCallExpression ?: arg?.parent as? KtCallExpression
    (call?.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()?.let { labels += it }
    if (labels.isEmpty()) return emptyList()
    return body.collectDescendantsOfType<KtReturnExpression>().filter { r ->
        r.getLabelName() in labels && r.getStrictParentOfType<KtLambdaExpression>() === lambda
    }
}

/** The `(P…) -> R` type a lambda is expected to be (from the parameter it fills), receiver-bound — used
 *  to type the lambda's `it`/named parameters. */
/**
 * When [lambda] fills an EXTENSION-function-typed parameter (`RowScope.() -> Unit`), the receiver type its
 * body has as an implicit `this` (the Compose-scope content-lambda case); null for a plain lambda.
 *
 * Also covers the SAM form of the same thing: a parameter of `fun interface` type whose abstract method is a
 * member extension (`Layout`'s `MeasurePolicy` is `MeasureScope.measure(…)`) converts a lambda that likewise
 * gets that receiver — see [KotlinSymbolService.FunctionalShape.receiverType]. The full-shape lookup only runs
 * when the expected type isn't an extension function type, so the common Compose content lambda still answers
 * from the cheap path.
 */
fun KotlinResolver.lambdaReceiverType(lambda: KtLambdaExpression): KotlinType? =
    expectedFunctionTypeFor(lambda)?.takeIf { it.isExtensionFunctionType }?.typeArguments?.firstOrNull() as? KotlinType
        ?: expectedLambdaShape(lambda)?.receiverType as? KotlinType

/**
 * The functional type a lambda is expected to be from its DECLARED context (not a call argument): the type
 * annotation of the `val`/`var` it initializes (`val f: (Int) -> Boolean = { it }`), a function/accessor
 * expression body's declared return type (`fun f(): (Int) -> Boolean = { it }`), a parameter's default value,
 * or a `return` inside a function with a declared functional return type. This is what types the implicit `it`
 * (and named params) of a lambda that isn't an argument to a call. Null when the context declares no functional
 * type. Unwraps enclosing parentheses / labels / annotations first (`= label@{ … }`, `= ({ … })`).
 */
internal fun KotlinResolver.contextualFunctionType(lambda: KtLambdaExpression): KotlinType? {
    var expr: KtExpression = lambda
    var parent = expr.parent
    while (parent is KtParenthesizedExpression || parent is KtLabeledExpression || parent is KtAnnotatedExpression) {
        expr = parent as KtExpression
        parent = expr.parent
    }
    val declaredText: String? = when (val p = parent) {
        is KtProperty -> if (p.initializer === expr) p.typeReference?.text else null
        is KtParameter -> if (p.defaultValue === expr) p.typeReference?.text else null
        is KtNamedFunction -> if (p.bodyExpression === expr) p.typeReference?.text else null
        is KtPropertyAccessor ->
            if (p.bodyExpression === expr) p.typeReference?.text
                ?: p.property?.typeReference?.text else null

        is KtReturnExpression -> p.getStrictParentOfType<KtNamedFunction>()?.typeReference?.text
        else -> null
    }
    val type = service.typeFromText(declaredText, fileContext) ?: return null
    return type.takeIf { TypeRendering.isFunctionType(it.qualifiedName) }
}

internal fun KotlinResolver.expectedFunctionTypeFor(lambda: KtLambdaExpression): KotlinType? {
    // A lambda declared with an explicit functional type (a `val`/param/return annotation) is typed by that
    // type, not by an enclosing call — so `val f: Scope.() -> Unit = { }` establishes its receiver.
    contextualFunctionType(lambda)?.let { return it }
    infixLambdaFunctionType(lambda)?.let { return it }
    val (call, argIndex) = enclosingCallAndParamIndex(lambda) ?: return null
    // A CONSTRUCTOR is not a function callee, so it falls to [constructorCallee] — a lambda argument of
    // `EditorPainter(paint = { … })` carries a receiver exactly as a function's does.
    val sym = resolveCalleeFunction(call) ?: constructorCallee(call) ?: return null
    val raw = sym.paramTypes.getOrNull(lambdaParamIndex(call, argIndex, sym)) as? KotlinType
        ?: return null
    if (!TypeRendering.isFunctionType(raw.qualifiedName)) return null
    // Bind the function's type params from the NON-lambda value args (with(x){…} binds T from x), and — for an
    // EXTENSION scope function (`x.apply { }`/`x.run { }`, `fun <T> T.apply(T.() -> Unit)`) — the extension
    // receiver's type param from the actual receiver (T = typeof(x)), so the block's receiver `this` is the
    // concrete type (`MutableList<Int>`), not an unbound `T`. Without it a member call in the block
    // (`apply { add(x) }`) can't resolve its receiver. (Skip lambdas to avoid recursing into this lambda.)
    // The call's EXPLICIT type arguments fix their parameters outright (`buildMap<String, Int> { }` makes the
    // block's receiver a `MutableMap<String, Int>`); value arguments bind the rest.
    val bindings = HashMap<String, TypeRef>(bindingsFromValueArgs(sym, call) + bindingsFromTypeArgs(sym, call))
    sym.receiverTypeParam?.let { tp ->
        val recv =
            (call.parent as? KtDotQualifiedExpression)?.takeIf { it.selectorExpression === call }?.receiverExpression
        recv?.let { inferType(it) }?.let { bindings.getOrPut(tp) { it } }
    }
    bindFromExpectedType(sym, call, raw, bindings)
    return service.substitute(raw, bindings) as? KotlinType
}

/**
 * A type variable the arguments leave open and the lambda's type [raw] needs is fixed from the call's EXPECTED
 * type when one reaches it: `val d: DIV = jsObject { tabIndex }` makes `T` a `DIV`, so the builder's receiver is
 * one. Only a concrete, known expected type binds, and only variables still unbound.
 */
private fun KotlinResolver.bindFromExpectedType(sym: KotlinSymbol, call: KtCallExpression, raw: KotlinType, bindings: MutableMap<String, TypeRef>) {
    if (sym.typeParameters.none { it !in bindings && mentionsTypeParam(raw, it) }) return
    val ret = sym.type as? KotlinType ?: return
    val expected = expectedTypeAt(call.textRange.startOffset)
        ?.takeIf { !it.isTypeParameter && it.qualifiedName != "kotlin.Any" && service.isKnownType(it.qualifiedName) } ?: return
    val fromExpected = HashMap<String, TypeRef>()
    unify(ret, if (ret.nullable) expected else expected.withNullable(false), fromExpected)
    for ((k, v) in fromExpected) if (k in sym.typeParameters && (v as? KotlinType)?.isTypeParameter == false) bindings.getOrPut(k) { v }
}

/** The value-parameter types a lambda receives (in order), from the functional parameter it fills — for
 *  inlay hints on `{ x -> … }` / the implicit `it`. Handles both a Kotlin function-type parameter and a
 *  Java SAM (`stream().map { it }`). Empty when the expected type is unknown. */
fun KotlinResolver.lambdaParameterTypes(lambda: KtLambdaExpression): List<TypeRef?> =
    expectedLambdaShape(lambda)?.parameterTypes ?: emptyList()

/** The functional shape (value-param types + result) a lambda is expected to satisfy — its parameter slot
 *  in the enclosing call, resolved to a Kotlin function type or a Java SAM, with the call's non-lambda
 *  arguments already used to bind the function's type parameters. */
internal fun KotlinResolver.expectedLambdaShape(lambda: KtLambdaExpression): KotlinSymbolService.FunctionalShape? {
    // A shape pushed TOP-DOWN by bidirectional inference / overload resolution wins — it types the lambda's
    // parameters from the candidate under evaluation without re-resolving the (mid-resolution) enclosing call.
    // This is the ONE place [lambdaShapeOverrides] is read, so record the consult for the dependency-tracked
    // scoring-time callee cache (see [KotlinResolver.scoringCalleeCache]).
    val override = lambdaShapeOverrides[lambda]
    recordOverrideConsult(lambda, override)
    override?.let { return it }
    // A lambda declared with an explicit functional type (`val isOdd: (Int) -> Boolean = { it % 2 != 0 }`, a
    // typed parameter default, a function expression body) is typed by that declaration — its `it`/named params
    // come from the declared `(P…) -> R`, not from an enclosing call (there is none).
    contextualFunctionType(lambda)?.let { ft -> service.functionalShape(ft)?.let { return it } }
    infixLambdaFunctionType(lambda)?.let { ft -> service.functionalShape(ft)?.let { return it } }
    val (call, argIndex) = enclosingCallAndParamIndex(lambda) ?: return null
    // A SAM constructor (`Comparator<String> { a, b -> … }`, a project `fun interface`) has no callee FUNCTION —
    // the lambda IS the interface's single-abstract-method body. Fall back to that method's shape.
    val sym = resolveCalleeFunction(call) ?: constructorCallee(call) ?: valueInvokeCallee(call)
        ?: return arrayInitShape(call) ?: samConstructorShape(call)
    val raw = sym.paramTypes.getOrNull(lambdaParamIndex(call, argIndex, sym)) as? KotlinType
        ?: return arrayInitShape(call) ?: samConstructorShape(call)
    // Bind the function's type params from the NON-lambda value args (`with(x){…}` binds T from x) AND the call's
    // EXPLICIT type arguments (`Comparator<String> { … }` → T = String — a SAM constructor's only value argument
    // is the lambda, so value-arg inference alone leaves T unbound), so the block's receiver/params are concrete.
    val bindings =
        HashMap<String, TypeRef>(bindingsFromValueArgs(sym, call) + bindingsFromTypeArgs(sym, call))
    // Widen a still-free type parameter to its recorded lower bound: `reduce`'s operation is `(acc: S, T) -> S`
    // with `T : S`, so the receiver binding `T = Int` makes `S ≥ Int` — the block's `acc` is `Int`, not a bare
    // `S`. Only extensions with a sibling upper bound (`reduce`, `getOrElse`) carry these, so it's a no-op elsewhere.
    for ((p, lb) in sym.typeParamLowerBounds) bindings.getOrPut(p) { lb }
    bindFromExpectedType(sym, call, raw, bindings)
    val bound = service.substitute(raw, bindings) as? KotlinType ?: return null
    return service.functionalShape(bound)
}

/** The `invoke` a call on a VALUE runs (`x { … }`, `(impl) { … }` with an `operator fun ABuilder<…>.invoke(block: B.() -> Unit)`):
 *  a member or an in-scope extension of the callee's type, bound to that type, that takes the call's arguments. */
private fun KotlinResolver.valueInvokeCallee(call: KtCallExpression): KotlinSymbol? {
    val type = inferType(call.calleeExpression)?.takeIf { !it.isTypeParameter } ?: return null
    if (dev.ide.lang.kotlin.symbols.TypeRendering.isFunctionType(type.qualifiedName)) return null
    val n = call.valueArguments.size
    return service.membersNamed(type.qualifiedName, type.typeArguments, "invoke")
        .filter { it.kind == dev.ide.lang.resolve.SymbolKind.METHOD && (!it.isExtension || extensionInScope(it)) }
        .let { all -> all.firstOrNull { it.paramTypes.size == n } ?: all.singleOrNull() }
}

/** Bind a callee's type parameters from the call's EXPLICIT type arguments (`Comparator<String> { … }` →
 *  `T = String`). Complements [bindingsFromValueArgs] for a call whose only value argument is the lambda itself,
 *  where value-argument inference has nothing to bind from. */
internal fun KotlinResolver.bindingsFromTypeArgs(
    sym: KotlinSymbol,
    call: KtCallExpression
): Map<String, TypeRef> {
    if (sym.typeParameters.isEmpty()) return emptyMap()
    val args = call.typeArgumentList?.arguments ?: return emptyMap()
    val bindings = HashMap<String, TypeRef>()
    sym.typeParameters.forEachIndexed { i, tp ->
        args.getOrNull(i)?.typeReference?.text?.let { service.typeFromText(it, fileContext, enclosingClassFqnOf(call)) }
            ?.let { bindings[tp] = it }
    }
    return bindings
}

/** A SAM-constructor call `Interface<Args> { … }` (`Comparator<String> { a, b -> … }`, or a project
 *  `fun interface`): the callee names a functional interface and the lambda IS its single-abstract-method
 *  body, so the lambda's parameter/result types are that method's, with the interface's type parameters bound
 *  from the call's explicit type arguments. Null when the callee doesn't name a (single-abstract-method)
 *  interface — then it's an ordinary call, not a SAM constructor. */
/** `Array(size) { init }` — its init lambda is `(index: Int) -> T`. The intrinsic `Array` constructor isn't a
 *  resolvable function symbol (a constructor, not a top-level fun), so [expectedLambdaShape] special-cases it
 *  to type the lambda's index parameter (`it` / a named `i`) as `Int` — which then lets the element type
 *  ([constructorResultType]) infer from a body that uses the index (`Array(n) { i -> i * i }`). */
internal fun KotlinResolver.arrayInitShape(call: KtCallExpression): KotlinSymbolService.FunctionalShape? {
    val name =
        (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
    if (name != "Array" || service.resolveTypeName(name, fileContext) != "kotlin.Array") return null
    return KotlinSymbolService.FunctionalShape(
        listOf(service.typeByFqn("kotlin.Int")),
        null,
        isExtension = false
    )
}

internal fun KotlinResolver.samConstructorShape(call: KtCallExpression): KotlinSymbolService.FunctionalShape? {
    val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
    val fqn = service.resolveTypeName(callee.getReferencedName(), fileContext) ?: return null
    if (service.isInterfaceType(fqn) != true) return null
    var typeArgs = call.typeArgumentList?.arguments.orEmpty()
        .mapNotNull { it.typeReference?.text?.let { t -> service.typeFromText(t, fileContext) } }
    // No explicit type arguments: the type the context expects (`fun c(): Comparator<String> = Comparator { a,
    // b -> … }`, an argument slot typed `Comparator<in T>`) supplies them, so `a`/`b` are `String`, not unknown.
    if (typeArgs.isEmpty()) expectedTypeAt(call.textRange.startOffset)
        ?.takeIf { sameSimpleName(it.qualifiedName, fqn) }
        ?.let { e -> typeArgs = e.typeArguments.mapNotNull { it as? KotlinType } }
    return service.functionalShape(service.typeByFqn(fqn, typeArgs))
}

/** The call a lambda argument belongs to + its parameter index. `KtCallExpression.valueArguments`
 *  ALREADY includes the trailing lambda, so the index is its position in that list. */
/** The function type a lambda written as the RIGHT operand of an infix call fills (`x checkType { … }`,
 *  `x shouldSatisfy { … }`): the infix function's single parameter, its receiver type parameter bound from the
 *  left operand. Null for any other position or an unresolved infix function. */
internal fun KotlinResolver.infixLambdaFunctionType(lambda: KtLambdaExpression): KotlinType? {
    var e: KtElement = lambda
    while (e.parent is KtLabeledExpression || e.parent is KtAnnotatedExpression || e.parent is KtParenthesizedExpression) {
        e = e.parent as KtElement
    }
    val bin = e.parent as? dev.ide.kotlin.syntax.psi.KtBinaryExpression ?: return null
    if (bin.right !== e || bin.operationToken != dev.ide.kotlin.syntax.psi.KtTokens.IDENTIFIER) return null
    val sym = resolveInfixFunction(bin) ?: return null
    val raw = sym.paramTypes.firstOrNull() as? KotlinType ?: return null
    if (!TypeRendering.isFunctionType(raw.qualifiedName) && !raw.isExtensionFunctionType) return null
    val bindings = HashMap<String, TypeRef>()
    sym.receiverTypeParam?.let { tp -> bin.left?.let { inferType(it) }?.let { bindings[tp] = it } }
    return service.substitute(raw, bindings) as? KotlinType
}

internal fun KotlinResolver.enclosingCallAndParamIndex(lambda: KtLambdaExpression): Pair<KtCallExpression, Int>? {
    // A labeled or annotated lambda (`build l1@{ emit(1) }`, `run @Ann { }`) sits one node down from its argument:
    // it fills the same parameter and gets the same receiver.
    var arg: KtElement = lambda
    while (arg.parent is KtLabeledExpression || arg.parent is KtAnnotatedExpression) arg = arg.parent as KtElement
    val valueArg = arg.parent as? ValueArgument ?: return null
    val call = when (val p = arg.parent) {
        is KtLambdaArgument -> p.parent as? KtCallExpression
        is KtValueArgument -> (p.parent as? KtValueArgumentList)?.parent as? KtCallExpression
        else -> null
    } ?: return null
    return call to call.valueArguments.indexOf(valueArg).coerceAtLeast(0)
}

/** The declared parameter index a value-argument at [argIndex] fills: a named argument by its name, a
 *  trailing lambda by Kotlin's trailing-lambda rule (the LAST parameter — so a defaulted leading param like
 *  `modifier` doesn't misalign `Column { }`/`LazyColumn { }`'s content receiver), a positional argument at or
 *  past a vararg by the vararg itself (it absorbs them all: `remember(a, b, c, d) { }` binds `b`..`d` to
 *  `keys`, not to `calculation`), else its positional index. */
internal fun KotlinResolver.lambdaParamIndex(
    call: KtCallExpression,
    argIndex: Int,
    sym: KotlinSymbol
): Int {
    val arg = call.valueArguments.getOrNull(argIndex)
    arg?.getArgumentName()?.asName?.identifier?.let { n ->
        sym.paramNames.indexOf(n).takeIf { it >= 0 }?.let { return it }
    }
    val paramCount = maxOf(sym.paramTypes.size, sym.paramNames.size)
    if (arg is KtLambdaArgument) return (paramCount - 1).coerceAtLeast(0)
    val vararg = sym.varargParamIndex
    if (vararg in 0..<argIndex) return vararg
    return argIndex
}

/** The same classifier under its Kotlin or JVM spelling (`kotlin.Comparator` aliases `java.util.Comparator`),
 *  for matching an expected type against a SAM-constructor callee. */
internal fun sameSimpleName(a: String, b: String): Boolean = a.substringAfterLast('.') == b.substringAfterLast('.')

/** Whether every type argument of [t] is a known type with no type variable in it. An expected type taken from
 *  a still-generic parameter slot (`submit(task: Callable<T>)`) carries the callee's own `T`, which says
 *  nothing about the argument and must not pin it. */
internal fun concreteArgs(t: KotlinType): Boolean {
    fun concrete(r: dev.ide.lang.resolve.TypeRef?): Boolean {
        val k = r as? KotlinType ?: return false
        return !k.isTypeParameter && k.typeArguments.all(::concrete)
    }
    return t.typeArguments.all(::concrete)
}
