package dev.ide.lang.kotlin.resolve

import dev.ide.kotlin.syntax.psi.KtAnonymousInitializer
import dev.ide.kotlin.syntax.psi.KtBlockExpression
import dev.ide.kotlin.syntax.psi.KtCallableReferenceExpression
import dev.ide.kotlin.syntax.psi.KtCatchClause
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtClassBody
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtDestructuringDeclaration
import dev.ide.kotlin.syntax.psi.KtDoWhileExpression
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtEnumEntry
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtForExpression
import dev.ide.kotlin.syntax.psi.KtFunction
import dev.ide.kotlin.syntax.psi.KtFunctionLiteral
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedDeclaration
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtObjectDeclaration
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtParenthesizedExpression
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtPropertyAccessor
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtSecondaryConstructor
import dev.ide.kotlin.syntax.psi.KtSuperTypeCallEntry
import dev.ide.kotlin.syntax.psi.KtSuperTypeList
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtTypeParameterListOwner
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.kotlin.syntax.psi.containingClassOrObject
import dev.ide.kotlin.syntax.psi.KtWhenExpression
import dev.ide.kotlin.syntax.psi.getParentOfType
import dev.ide.lang.completion.PrefixMatcher
import dev.ide.lang.kotlin.symbols.DefaultImports
import dev.ide.lang.kotlin.symbols.FileContext
import dev.ide.lang.kotlin.symbols.KotlinSymbol
import dev.ide.lang.kotlin.symbols.KotlinSymbolService
import dev.ide.lang.kotlin.symbols.KotlinType
import dev.ide.lang.resolve.Modifier
import dev.ide.lang.resolve.SymbolKind

/** Scope and name resolution: locals, implicit receivers, same-file symbols, enclosing class/companion context, and type-receiver classification. */

/**
 * The chain of implicit `this` receivers in scope at [offset] (innermost first): the receiver of each
 * enclosing receiver-lambda (`apply`/`with`/`run`/DSL builders — `T.() -> R`), the enclosing extension
 * function's receiver, and the enclosing class. Their members are visible without an explicit receiver.
 */
fun KotlinResolver.implicitReceiversAt(offset: Int): List<KotlinType> =
    // Suspend the cache during overload scoring: a scope-function lambda's receiver is resolved via the
    // (mid-resolution) enclosing call, so a scoring-time value can be provisional and must not be cached.
    if (scoringActive) computeImplicitReceiversAt(offset)
    else implicitReceiversCache.getOrPut(offset) { computeImplicitReceiversAt(offset) }

internal fun KotlinResolver.computeImplicitReceiversAt(offset: Int): List<KotlinType> {
    val out = ArrayList<KotlinType>()
    // An `is` check written against `this` (`when (this) { is Circle -> radius() }`) narrows the receiver it
    // was written against — which is whichever receiver is innermost AT THE CHECK, not at the use site. The
    // walk therefore collects the narrowing on the way up and hands it to the FIRST receiver it then finds,
    // which is the same one: any receiver-introducing node between the check and the use site (a `with(x) {}`
    // nested inside the branch) is reached first and takes the slot unnarrowed, as it must. A check further
    // out than the innermost receiver is left alone, which only under-reports.
    var thisNarrowing: KotlinType? = null
    var child: KtElement? = null
    var node: KtElement? = elementAt(offset)
    // Set once the walk leaves a nested (non-`inner`) class, an object or a companion: past that point the
    // outer declarations' receivers have no `this` to be reached through (see [closesOuterInstanceScope]).
    var outerInstanceClosed = false
    // The labels of the receiver lambdas around the offset (`with(a) lambda1@{ ... }`): a check on `this@lambda1`
    // further in narrows that lambda's receiver, found on the way up before the lambda itself is reached.
    val labeledLambdas = HashMap<KtLambdaExpression, String>()
    run {
        var n: KtElement? = node
        while (n != null) {
            if (n is KtLambdaExpression) (n.parent as? dev.ide.kotlin.syntax.psi.KtLabeledExpression)?.getLabelName()
                ?.removeSurrounding("`")?.let { labeledLambdas[n as KtLambdaExpression] = it }
            n = n.parent
        }
    }
    val labelNarrowing = HashMap<String, KotlinType>()
    while (node != null) {
        if (out.isEmpty() && thisNarrowing == null) {
            thisNarrowing = narrowingAtNode(node, child, offset, THIS_SUBJECT)
        }
        if (labeledLambdas.isNotEmpty()) for (label in labeledLambdas.values) {
            if (label !in labelNarrowing) narrowingAtNode(node, child, offset, "this@$label")?.let { labelNarrowing[label] = it }
        }
        val hadReceiver = out.isNotEmpty()
        when (node) {
            // A receiver lambda's implicit `this` — both spellings of it: an extension function type
            // (`ColumnScope.() -> Unit`) and a `fun interface` whose abstract method is a member extension
            // (`MeasurePolicy` is `MeasureScope.measure(…)`, so `Layout { }`'s body has a `MeasureScope`).
            is KtLambdaExpression -> if (!outerInstanceClosed) lambdaReceiverType(node)?.let { recv ->
                // Narrowed by an `is` check on `this@label` between here and the use, when it is not the innermost
                // receiver there (that case is [thisNarrowing]).
                out += labeledLambdas[node]?.let { labelNarrowing[it] } ?: recv
            }

            is KtNamedFunction -> if (!outerInstanceClosed) node.receiverTypeReference?.text
                ?.let { boundedTypeParameterReceiver(node, it) ?: receiverTypeFromText(it, node) }?.let(out::add)
            // An extension PROPERTY's receiver is the implicit `this` of its accessors
            // (`val ColorScheme.codeBlockBackground get() = onSurface.copy(alpha = .15f)`): the same rule as an
            // extension function. A local/plain property has no receiver type and adds nothing. Only the accessors
            // have it: an initializer (`val C.foo: C.D = D()`, EXTENSION_PROPERTY_WITH_BACKING_FIELD) runs with none.
            is KtProperty -> if (!outerInstanceClosed && child is dev.ide.kotlin.syntax.psi.KtPropertyAccessor) node.receiverTypeReference?.text
                ?.let { boundedTypeParameterReceiver(node, it) ?: receiverTypeFromText(it, node) }?.let(out::add)
            // An enclosing class/object receiver. An ANONYMOUS object (`object : Foo { }`) or a LOCAL
            // class/object has no reachable `fqName`, so use the synthetic classifier the source model
            // registered it under — its own + supertype members then become the implicit `this` in the body.
            // An enum entry with a body isn't a local type (it's excluded from that model bucket), so it keeps
            // to its own `fqName` and never borrows a synthetic key (which could collide with a real local type).
            // Past a nested class only a singleton (an `object`, a companion) is still reachable: its members are
            // read through the one instance, never through an outer `this`.
            // A class's own `this` exists only in its BODY: its header (primary-constructor defaults, the
            // supertype list and its constructor arguments) is evaluated before the instance exists.
            is KtClassOrObject -> {
                val inHeader = child != null && child !is KtClassBody
                if (!inHeader && (!outerInstanceClosed || isSingletonScope(node))) {
                    // An enum entry's body is an anonymous subclass of its enum: `this` there also has the enum's
                    // members (`E1 { override fun foo() = outerFun() }`), which the entry's own key does not list.
                    val enumOfEntry = (node as? dev.ide.kotlin.syntax.psi.KtEnumEntry)
                        ?.getParentOfType<KtClassOrObject>(strict = true)?.fqName?.asString()
                    val fqn = node.fqName?.asString()
                        ?: (node as? KtObjectDeclaration)?.let {
                            dev.ide.lang.kotlin.symbols.SourceIndexBuilder.localTypeFqn(
                                it
                            )
                        }
                        ?: (node as? KtClass)?.takeIf { it !is KtEnumEntry }
                            ?.let { dev.ide.lang.kotlin.symbols.SourceIndexBuilder.localTypeFqn(it) }
                    // A generic class's `this` is the class over its own type parameters (`Outer<E>`), not raw.
                    if (fqn != null) out += service.typeByFqn(fqn, (node as? KtClass)?.typeParameters.orEmpty().mapNotNull { tp ->
                        tp.name?.let { KotlinType(it, emptyList(), false, service, isTypeParameter = true) }
                    })
                    if (enumOfEntry != null && enumOfEntry != fqn) out += service.typeByFqn(enumOfEntry)
                }
                // The class's companion object, then each superclass's, are implicit receivers after the instance:
                // a `fun A.Companion.foo()` is a bare call inside `A` and inside a subclass. Singletons, so they
                // stay reachable from the header and from nested classes, where the instance is not.
                // Not from the class's own annotations, which are resolved outside it ([inClassHeaderScope]).
                val inAnnotations = child is dev.ide.kotlin.syntax.psi.KtModifierList && child.parent === node
                if (!(node is KtObjectDeclaration && node.isCompanion()) && !inAnnotations) node.fqName?.asString()?.let { fqn ->
                    for (owner in listOf(fqn) + service.supertypesOf(fqn).map { it.qualifiedName }) {
                        service.companionObjectFqn(owner)?.let { out += service.typeByFqn(it) }
                    }
                }
                if (closesOuterInstanceScope(node)) outerInstanceClosed = true
            }

            else -> {}
        }
        if (!hadReceiver && out.isNotEmpty()) {
            thisNarrowing?.let { out[0] = it }
            thisNarrowing = null
        }
        child = node
        node = node.parent
    }
    return out
}

/**
 * Whether [c] cuts code inside it off from the INSTANCE scope of everything around it: a nested class that is
 * not `inner`, an `object`, a companion object. Inside one there is no outer `this`, so an enclosing class's
 * instance members (and the receivers of enclosing extension functions and lambdas) are not in scope there,
 * which is what the compiler says and what IntelliJ offers. An `inner` class, an anonymous object, a local
 * class and an enum entry keep the outer instance scope.
 */
internal fun closesOuterInstanceScope(c: KtClassOrObject): Boolean {
    if (c is KtEnumEntry) return false
    if (c is KtObjectDeclaration && c.isObjectLiteral()) return false
    if (c.fqName == null) return false // a local class: it captures what surrounds it
    return !(c is KtClass && c.isInner())
}

/** A named `object` or companion: its members stay reachable from code nested inside it, through the instance. */
internal fun isSingletonScope(c: KtClassOrObject): Boolean = c is KtObjectDeclaration && !c.isObjectLiteral()

/** The implicit `this` of `fun <T : CharSequence> T.len() = length`: a receiver that is the function's own
 *  type parameter with an explicit upper bound has that bound's members, so `length` resolves. Null for a
 *  concrete receiver or an unbounded parameter (the caller keeps its plain text lookup). */
private fun KotlinResolver.boundedTypeParameterReceiver(fn: dev.ide.kotlin.syntax.psi.KtCallableDeclaration, receiverText: String): KotlinType? {
    val bare = receiverText.substringBefore('<').removeSuffix("?").trim()
    val tp = fn.typeParameters.firstOrNull { it.name == bare } ?: return null
    // An unbounded one (`val <T> T.u get() = id(this)`) is the type parameter itself, so `this` types as `T` and
    // what is built from it (`id(this)`) stays in terms of `T` for a use site to bind.
    val bound = tp.extendsBound?.text
        ?: return KotlinType(bare, emptyList(), receiverText.trim().endsWith("?"), service, isTypeParameter = true)
    return service.typeFromText(bound, fileContext)
}

/** The member named [name] on the nearest implicit receiver in scope at [offset] — the `this` of an
 *  `apply`/`with`/`run` block, an enclosing extension function's receiver, or the enclosing class — for
 *  highlighting a bare member read (`p.apply { x }`). Innermost receiver first; null when none has it. */
fun KotlinResolver.implicitReceiverMember(name: String, offset: Int): KotlinSymbol? {
    if (name.isEmpty()) return null
    for (recv in implicitReceiversAt(offset)) memberNamed(recv, name)?.let { return it }
    return null
}

/** The simple names of [typeFqn]'s enum constants — for highlighting `Color.RED` as an enum constant. */
fun KotlinResolver.enumConstantNames(typeFqn: String): Set<String> =
    service.enumConstantsOf(typeFqn).mapTo(HashSet()) { it.name }

/** A static/companion member named [name] on type [typeFqn] (`MaterialTheme.colorScheme`, `Type.CONST`),
 *  for member-read highlighting. */
fun KotlinResolver.staticMemberNamed(typeFqn: String, name: String): KotlinSymbol? =
    service.companionMembersFor(typeFqn, name).firstOrNull { it.name == name }
        ?: service.membersNamed(typeFqn, emptyList(), name).firstOrNull()

/** An instance member named [name] on [receiverType] (`obj.prop`), for member-read highlighting. */
fun KotlinResolver.instanceMemberNamed(receiverType: KotlinType, name: String): KotlinSymbol? =
    service.membersNamed(receiverType.qualifiedName, receiverType.typeArguments, name).firstOrNull()

/**
 * The callable a `::` reference points at — `Person::age` (a member property/function of the receiver type),
 * `instance::foo` (a member of the receiver value's type), or `::topFun` (a top-level / local / enclosing
 * callable). Resolves against the receiver's TYPE denotation first (`Type::member`), then its instance type,
 * then a same-file (live-buffer) member the disk model may lag, and finally the top-level scope for a
 * receiver-less reference. Null when the parse-only model can't resolve it (conservative — the caller then
 * neither colors nor flags it). Used by semantic highlighting and to suppress the bare-name unresolved check
 * on a callable-reference selector.
 */
fun KotlinResolver.callableReferenceTarget(e: KtCallableReferenceExpression, expectedArity: Int? = null): KotlinSymbol? {
    val name = e.callableReference?.getReferencedName().orEmpty()
    if (name.isEmpty()) return null
    val receiver = e.receiverExpression
    if (receiver != null) {
        // `Type::member` — a class-name receiver denotes a type: an instance member (an unbound reference
        // `Person::age`), else a static/companion member, else a same-file (unsaved) member.
        typeDenotationFqn(receiver)?.let { fqn ->
            referenceMemberNamed(service.typeByFqn(fqn), name, expectedArity, bound = false)?.let { return it }
            staticMemberNamed(fqn, name)?.let { return it }
            return sameFileTypeMember(fqn, name)
        }
        // `value::member` — an instance receiver: resolve the member against its (bound) type.
        val recvType = inferType(receiver) ?: return null
        val rt = receiverForMembers(recvType, receiver.textRange.startOffset) ?: return null
        if (rt.isTypeParameter) return null
        return referenceMemberNamed(rt, name, expectedArity, bound = true) ?: sameFileTypeMember(rt.qualifiedName, name)
    }
    // `::top` — a receiver-less reference to a top-level / local / enclosing-class callable.
    scopeSymbolsAt(e.textRange.startOffset, name, exactName = true).firstOrNull { it.name == name }
        ?.let { return it }
    return service.topLevelByName(name).firstOrNull { it.name == name }
}

/**
 * The callable a `Type::name` / `value::name` reference picks among everything named [name] on [type].
 *
 * When the reference fills a function-typed parameter, [expectedArity] is that function type's parameter count
 * (an extension function type's receiver included), and only candidates taking that many arguments compete, as
 * in Kotlin: `ids.map(repo::load)` is `load(String)`, not `load()`. An unbound reference (`Type::m`, [bound]
 * false) takes the receiver as its first argument; a bound one (`value::m`) does not.
 *
 * Among the rest, a member beats an extension, and an extension declared on the type itself beats one declared
 * on a supertype: `String::trim` in `map(String::trim)` is `String.trim(): String`, not
 * `CharSequence.trim(): CharSequence`. Then the one taking fewer parameters, then the index's own order. This
 * ranks by receiver only; Kotlin's resolution also weighs which extensions are imported, which this does not see.
 */
internal fun KotlinResolver.referenceMemberNamed(
    type: KotlinType,
    name: String,
    expectedArity: Int? = null,
    bound: Boolean = false,
): KotlinSymbol? {
    val all = service.membersNamed(type.qualifiedName, type.typeArguments, name)
    if (all.size <= 1) return all.firstOrNull()
    fun arity(s: KotlinSymbol): Int =
        s.paramTypes.size + if (bound || dev.ide.lang.resolve.Modifier.STATIC in s.modifiers) 0 else 1
    val fitting = expectedArity?.let { n -> all.filter { arity(it) == n } }?.takeIf { it.isNotEmpty() } ?: all
    // `java.lang.String` and `kotlin.String` are one type to an extension's receiver.
    val own = setOfNotNull(type.qualifiedName, dev.ide.lang.kotlin.symbols.Builtins.kotlinTypeFor(type.qualifiedName))
    fun rank(s: KotlinSymbol): Int = when {
        !s.isExtension -> 0
        s.receiverTypeFqn in own -> 1
        else -> 2
    }
    return fitting.minWithOrNull(compareBy<KotlinSymbol>({ rank(it) }, { it.paramTypes.size }))
}

/** A member named [name] of the class [typeFqn] read straight from the LIVE buffer's PSI — for a same-file
 *  class the disk symbol model hasn't caught up to yet. Covers a primary-constructor `val`/`var` property and
 *  a class-body property/function. Null when the file has no such class or member. */
internal fun KotlinResolver.sameFileTypeMember(typeFqn: String, name: String): KotlinSymbol? {
    val cls = ktFile.declarations.filterIsInstance<KtClassOrObject>()
        .firstOrNull { it.fqName?.asString() == typeFqn } ?: return null
    cls.primaryConstructorParameters.firstOrNull { it.hasValOrVar() && it.name == name }?.let { p ->
        return KotlinSymbol(
            name, SymbolKind.FIELD, type = paramType(p), origin = SOURCE,
            declarationNode = runCatching { parsed.adapt(p) }.getOrNull(),
        )
    }
    for (d in cls.declarations) when (d) {
        is KtProperty -> if (d.name == name && d.receiverTypeReference == null) return sameFileProperty(
            d,
            typeFqn
        )

        is KtNamedFunction -> if (d.name == name && d.receiverTypeReference == null) return sameFileFunction(
            d,
            typeFqn
        )

        else -> {}
    }
    return null
}

/**
 * Locals + parameters in scope at [offset] (declared before it), or with [name], only those called that.
 *
 * Every caller but completion wants one name, and typing a local means inferring its initializer, so with
 * [name] a declaration is skipped on its name BEFORE it is typed: the same answer as filtering the full list,
 * without typing every other local in scope. (Find Usages resolves one reference per file across the project;
 * typing all the locals around each one was most of its time on a phone.)
 */
fun KotlinResolver.localsAt(offset: Int, name: String? = null): List<KotlinSymbol> {
    val out = ArrayList<KotlinSymbol>()
    fun wanted(n: String?): Boolean = name == null || n == name
    fun wantedAny(names: List<String?>): Boolean = name == null || names.any { it == name }
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        when (node) {
            is KtBlockExpression -> node.statements.forEach { st ->
                // A local FUNCTION is in scope from its declaration on AND inside its own body (self-recursion:
                // `fun fact(n: Int): Int = … fact(n - 1)`); everything else only once its declaration closed.
                // An EXTENSION local (`fun String.twice()`) is not callable by bare name — it surfaces on a
                // matching receiver through [scopeMemberExtensions], mirroring [sameFileScopeSymbols].
                if (st is KtNamedFunction) {
                    if (st.receiverTypeReference == null && wanted(st.name) && localFunctionVisibleAt(st, offset)) {
                        out += localFunction(st)
                    }
                    return@forEach
                }
                if (st.textRange.endOffset > offset) return@forEach
                when (st) {
                    is KtProperty -> if (wanted(st.name)) out += localVar(st)
                    is KtDestructuringDeclaration -> if (wantedAny(st.entries.map { it.name })) {
                        out += destructuringLocals(st, inferType(st.initializer))
                    }
                    // A labeled declaration (`L@ val fn = {}`) declares its local all the same.
                    is dev.ide.kotlin.syntax.psi.KtLabeledExpression ->
                        (st.baseExpression as? KtProperty)?.let { if (wanted(it.name)) out += localVar(it) }

                    else -> {}
                }
            }
            // A lambda's value parameters are handled by the KtLambdaExpression branch below (which types
            // `it`/named params from the functional parameter the lambda fills). Skip the KtFunctionLiteral
            // here — it IS a KtFunction, and adding its params via param() (type-from-text only) would
            // shadow the typed copy with an untyped one (`{ inner -> }`'s `inner` becomes null-typed first).
            is KtFunctionLiteral -> {}
            // Inside a parameter's DEFAULT value only the parameters declared before it exist yet
            // (`fun f(a: Int, b: Int = a)`, never `= c` for a later `c`).
            is KtFunction -> {
                val params = node.valueParameters
                val inDefault = params.indexOfFirst { p ->
                    p.defaultValue?.textRange?.let { offset >= it.startOffset && offset <= it.endOffset } == true
                }
                (if (inDefault >= 0) params.subList(0, inDefault) else params)
                    .forEach { if (wanted(it.name)) out += param(it) }
            }
            is KtForExpression -> node.loopParameter?.let { lp ->
                // The loop variable is in scope only in the BODY (not the `in` clause). Gating on that both
                // matches Kotlin scoping AND breaks a recursion: inferring the loop range's type queries
                // locals at the range's own position (in the `in` clause), which then must NOT re-enter this
                // branch — else `for (x in m)` would infer `m` → look up locals → re-infer `m` forever.
                val body = node.body
                val names = lp.destructuringDeclaration?.entries?.map { it.name } ?: listOf(lp.name)
                if (body != null && offset >= body.textRange.startOffset && wantedAny(names)) {
                    // The loop variable's type is the iteration element type (`for (x in list)` → x is the
                    // element); a destructuring loop var (`for ((k, v) in map)`) splits it by componentN.
                    val element = iterationElementType(inferType(node.loopRange))
                    val dd = lp.destructuringDeclaration
                    if (dd != null) out += destructuringLocals(dd, element)
                    else out += loopParam(lp, element)
                }
            }

            is KtCatchClause -> node.catchParameter?.let { if (wanted(it.name)) out += param(it) }
            // `do { val more = next() } while (more)`: the body's locals are in scope in the condition, the one
            // place a block's declarations are visible outside its braces.
            is KtDoWhileExpression -> {
                val body = node.body as? KtBlockExpression
                val condition = node.condition
                if (body != null && condition != null && offset >= condition.textRange.startOffset) {
                    for (st in body.statements) when (st) {
                        is KtProperty -> if (wanted(st.name)) out += localVar(st)
                        is KtDestructuringDeclaration -> if (wantedAny(st.entries.map { it.name })) {
                            out += destructuringLocals(st, inferType(st.initializer))
                        }
                        else -> {}
                    }
                }
            }
            is KtWhenExpression -> node.subjectVariable?.let { if (wanted(it.name)) out += localVar(it) }
            is KtLambdaExpression -> run lambda@{
                // Type the lambda's `it` / named params from the functional parameter it fills, so
                // completion inside `"".let { it.<caret> }` knows `it` is String and `stream().map { it }`
                // knows `it` is the element type. A RECEIVER lambda (`T.() -> R`) has its receiver dropped
                // (an implicit `this`, handled by implicitReceiversAt), so it contributes no value param.
                val params = node.valueParameters
                // The expected shape costs a resolution of the call the lambda is passed to: skip it when this
                // lambda declares nothing called [name].
                val declared = if (params.isEmpty()) listOf("it")
                else params.flatMap { p -> p.destructuringDeclaration?.entries?.map { it.name } ?: listOf(p.name) }
                if (!wantedAny(declared)) return@lambda
                val inputs = expectedLambdaShape(node)?.parameterTypes.orEmpty()
                if (params.isEmpty()) {
                    // The implicit `it` exists only for a single-value-parameter functional type.
                    if (inputs.size == 1) {
                        out += KotlinSymbol(
                            "it",
                            SymbolKind.PARAMETER,
                            type = inputs.first(),
                            origin = SOURCE
                        )
                    }
                } else {
                    params.forEachIndexed { i, p ->
                        val t = service.typeFromText(p.typeReference?.text, fileContext, enclosingClassFqnOf(p))
                            ?: inputs.getOrNull(i)
                        // A destructuring lambda parameter (`forEach { (k, v) -> }`) binds its entries by
                        // componentN of the parameter's type (the Map.Entry / Pair / data class it receives),
                        // not a single `_`.
                        val dd = p.destructuringDeclaration
                        if (dd != null) {
                            out += destructuringLocals(dd, t as? KotlinType)
                        } else {
                            out += KotlinSymbol(
                                p.name ?: "_", SymbolKind.PARAMETER, type = t, origin = SOURCE,
                                declarationNode = runCatching { parsed.adapt(p) }.getOrNull(),
                            )
                        }
                    }
                }
            }

            else -> {}
        }
        node = node.parent
    }
    // Property-accessor scope: `field` (the backing field) and a setter's value parameter, both typed to the
    // enclosing property's type — Kotlin's `field`/`value` soft keywords, available in getter AND setter bodies.
    out += accessorScopeLocals(offset)
    // Non-property primary-constructor parameters, visible only in constructor scope (an `init { }` block, a
    // member property's initializer/delegate, or the superclass delegation call) — see [constructorScopeParams].
    constructorScopeParams(offset).forEach { if (wanted(it.name)) out += param(it) }
    return if (name == null) out else out.filter { it.name == name }
}

/**
 * Whether the local function [fn] is in scope at [offset]: at or after its declaration, or anywhere inside its
 * own body. The second case is what makes SELF-RECURSION resolve (`fun fact(n: Int): Int = … fact(n - 1)`) —
 * without it the callee sat outside the "declared before the caret" window and read as unresolved. A local
 * function declared LATER in the block stays out of scope, matching Kotlin (no forward reference between
 * sibling local functions).
 */
internal fun localFunctionVisibleAt(fn: KtNamedFunction, offset: Int): Boolean {
    val r = fn.textRange
    return r.endOffset <= offset || (offset >= r.startOffset && offset <= r.endOffset)
}

/**
 * The local functions in scope at [offset] — declared in any block enclosing [from] and visible there (see
 * [localFunctionVisibleAt]), optionally narrowed to one [name]. Both plain and EXTENSION locals; callers filter.
 * Allocation-free until something matches (almost no file declares a local function, and this sits on the
 * per-call resolution path): the enclosing blocks are walked by sibling pointer rather than through
 * `KtBlockExpression.statements`, which materializes a list per block per query.
 */
internal fun localFunctionsInScope(
    from: KtElement?,
    offset: Int,
    name: String? = null
): List<KtNamedFunction> {
    var out: MutableList<KtNamedFunction>? = null
    var node: KtElement? = from
    while (node != null) {
        if (node is KtBlockExpression) forEachLocalFunction(node) { fn ->
            if ((name == null || fn.name == name) && localFunctionVisibleAt(fn, offset)) {
                (out ?: ArrayList<KtNamedFunction>(2).also { out = it }) += fn
            }
        }
        node = node.parent
    }
    return out ?: emptyList()
}

/** Apply [action] to each local function declared directly in [block], walking children by sibling pointer so
 *  the common "no local functions here" case costs nothing. */
internal inline fun forEachLocalFunction(block: KtBlockExpression, action: (KtNamedFunction) -> Unit) {
    var child: KtElement? = block.firstChild
    while (child != null) {
        if (child is KtNamedFunction) action(child)
        child = child.nextSibling
    }
}

internal fun KotlinResolver.localFunctionsInScope(offset: Int, name: String? = null): List<KtNamedFunction> =
    localFunctionsInScope(elementAt(offset), offset, name)

/**
 * A symbol for a LOCAL function declaration (`fun helper(x: Int) = …` inside a body). Carries the same shape as
 * [sameFileFunction] — value-parameter types/names, per-parameter defaults, the vararg index, type parameters,
 * `@Composable`/`inline`/`suspend` — minus the owner/package (a local has neither). Previously locals got a
 * name-and-kind-only symbol, so every call-applicability check saw a ZERO-parameter function: `helper(1)` was
 * reported "Too many arguments (expected 0)", a named argument "Cannot find a parameter with this name", and a
 * genuinely missing argument went unreported. The return type stays the DECLARED one; an expression body's
 * inferred type is resolved per call site by [inferredReturnTypeForCall] through [declarationNode].
 */
internal fun KotlinResolver.localFunction(fn: KtNamedFunction): KotlinSymbol {
    val params = fn.valueParameters.map { (it.name ?: "_") to it.typeReference?.text }
    val retText = fn.typeReference?.text
    val owner = enclosingClassFqnOf(fn) // the same for every parameter, so resolved once
    return KotlinSymbol(
        name = fn.name ?: "_", kind = SymbolKind.METHOD,
        type = retText?.let { service.typeFromText(it, fileContext, owner) },
        origin = SOURCE,
        signature = "(" + params.joinToString(", ") { (n, t) -> "$n: ${t ?: "?"}" } + ")" + (retText?.let { ": $it" }
            ?: ""),
        paramTypes = params.map { (_, t) -> service.typeFromText(t, fileContext, owner) },
        paramNames = params.map { (n, _) -> n },
        paramHasDefault = fn.valueParameters.map { it.hasDefaultValue() },
        isInfix = fn.hasModifier(KtTokens.INFIX_KEYWORD),
        varargParamIndex = fn.valueParameters.indexOfFirst { it.isVarArg },
        typeParameters = fn.typeParameters.mapNotNull { it.name },
        isComposable = fn.annotationEntries.any { it.shortName?.asString() == "Composable" },
        isInline = fn.hasModifier(KtTokens.INLINE_KEYWORD),
        isSuspend = fn.hasModifier(KtTokens.SUSPEND_KEYWORD),
        declarationNode = runCatching { parsed.adapt(fn) }.getOrNull(),
    )
}

/**
 * The property-accessor-local bindings in scope at [offset] when it sits inside a getter/setter body: `field`
 * (the backing field, typed to the enclosing property's type) and, in a setter, the accessor's value
 * parameter (`value` by default, or the custom name in `set(v)`), also of the property's type. Empty when
 * [offset] is not inside a property accessor. The property's type comes from its explicit type or, absent
 * one, its initializer (a `field`-referencing property without either doesn't compile, so that gap is moot).
 */
internal fun KotlinResolver.accessorScopeLocals(offset: Int): List<KotlinSymbol> {
    val accessor = elementAt(offset)?.getParentOfType<KtPropertyAccessor>(strict = true)
        ?: return emptyList()
    val prop = accessor.parent as? KtProperty ?: return emptyList()
    val propType =
        service.typeFromText(prop.typeReference?.text, fileContext, enclosingClassFqnOf(prop))
            ?: inferType(prop.initializer)
            // `var x get() = 1; set(q) { … }`: the getter says what the property is, so what the setter takes.
            ?: prop.getter?.takeIf { it !== accessor && !it.hasBlockBody() }?.bodyExpression?.let { inferType(it) }
    val out = ArrayList<KotlinSymbol>(2)
    // An extension property has no backing field: `field` in its accessor is an ordinary name
    // (`val String.x get() = field.foo()` reads the member extension `String.field`). Nor has a property
    // whose type is inferred from its getter (no type, no initializer): `val u get() = field` names no field,
    // so a member `field` of the class is what it reads.
    val typedByGetter = prop.typeReference == null && prop.initializer == null && prop.delegate == null
    if (prop.receiverTypeReference == null && !typedByGetter) out += KotlinSymbol(
        "field", SymbolKind.FIELD, type = propType, origin = SOURCE,
        declarationNode = runCatching { parsed.adapt(prop) }.getOrNull(),
    )
    accessor.valueParameters.firstOrNull()?.let { p ->
        out += KotlinSymbol(
            p.name ?: "value",
            SymbolKind.PARAMETER,
            type = service.typeFromText(p.typeReference?.text, fileContext, enclosingClassFqnOf(p)) ?: propType,
            origin = SOURCE,
            declarationNode = runCatching { parsed.adapt(p) }.getOrNull(),
        )
    }
    return out
}

/**
 * The primary-constructor parameters visible in *constructor scope* at [offset]: an `init { }` block, a member
 * property's initializer/delegate expression, or the superclass delegation call `: Base(arg)` — the positions
 * that run as part of the primary constructor. Only the NON-property parameters are returned (a `val`/`var`
 * parameter is already a member, surfaced elsewhere); a plain parameter is in scope ONLY here, not in a member
 * function or accessor body. Empty at any other position, including a member function body and a bare
 * declaration slot. The first body boundary above the caret decides: an accessor / secondary constructor /
 * member (or top-level) function body means "not constructor scope"; a lambda is transparent (kept walking).
 */
internal fun KotlinResolver.constructorScopeParams(offset: Int): List<KtParameter> {
    var prev: KtElement? = null
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        when (node) {
            // Bodies that do NOT run in the primary constructor — only `val`/`var` params are visible there.
            is KtPropertyAccessor, is KtSecondaryConstructor -> return emptyList()
            is KtNamedFunction -> if (node.parent is KtClassBody || node.parent is KtFile) return emptyList()
            // `init { }` — runs in the primary constructor.
            is KtAnonymousInitializer -> return classCtorParams(node)
            // A member property's initializer / delegate expression (its accessors are excluded above).
            is KtProperty -> if (node.parent is KtClassBody && (prev === node.initializer || prev === node.delegate))
                return classCtorParams(node)
            // The superclass delegation call `: Base(arg)` — its arguments run in the primary constructor.
            is KtSuperTypeCallEntry -> return classCtorParams(node)
            // Interface delegation `: Base by b` — its expression is evaluated by the primary constructor too.
            is dev.ide.kotlin.syntax.psi.KtDelegatedSuperTypeEntry -> return classCtorParams(node)
            // Reached the class without passing through a constructor-scope context (a bare declaration slot).
            is KtClassOrObject -> return emptyList()
        }
        prev = node
        node = node.parent
    }
    return emptyList()
}

/** The non-property primary-constructor parameters of the class enclosing [e]. */
private fun classCtorParams(e: KtElement): List<KtParameter> =
    e.getParentOfType<KtClassOrObject>(strict = true)
        ?.primaryConstructorParameters?.filter { !it.hasValOrVar() }.orEmpty()

/**
 * Whether the receiver [expr] is a type/static reference (`String.`, `Locale.`, a qualified type)
 * rather than a value/instance (`listOf("").`, `someVar.`, a call, a literal). Drives instance-vs-static
 * member filtering at the `.`: a value is shadowing if a local/param of that name is in scope.
 */
fun KotlinResolver.isTypeReceiver(expr: KtExpression): Boolean = typeDenotationFqn(expr) != null

/**
 * If [expr] denotes a TYPE / static reference (`String`, `java.util.Locale`, the Android `R.layout`, an
 * `Outer.Inner`) rather than a value/instance, the resolved FQN; else null. A simple capitalized name
 * resolves through imports/classpath (unless a local of that name shadows it); a qualified expression
 * resolves either as a fully-qualified type by its own text or as a nested type through a resolved outer
 * — so `R.layout.<caret>` (where `layout` is lower-case) is still recognized as static navigation.
 *
 * A singleton is excluded via [KotlinSymbolService.isSingletonObject], NOT [KotlinSymbolService.isObject]:
 * the latter deliberately reports false for a COMPANION, because a bare `Foo.` denotes the class. But an
 * EXPLICITLY spelled `Foo.Companion` / `Duration.Companion` / a named `Foo.Factory` denotes the singleton
 * INSTANCE, whose members are instance members — classifying it as a type receiver filtered completion down
 * to statics and left `import kotlin.time.Duration.Companion.<caret>` (and `Duration.Companion.<caret>`
 * anywhere else) with nothing to offer.
 */
fun KotlinResolver.typeDenotationFqn(expr: KtExpression): String? = when (expr) {
    is KtParenthesizedExpression -> expr.expression?.let { typeDenotationFqn(it) }
    is KtNameReferenceExpression -> {
        val name = expr.getReferencedName()
        when {
            name.firstOrNull()?.isUpperCase() != true -> null // type names are capitalized
            localsAt(expr.textRange.startOffset, name).isNotEmpty() -> null // a value shadows the type
            // An `object` singleton (`CardDefaults`, `MaterialTheme`, a local `object`) is an INSTANCE, not a
            // type — its members are reached like an instance's, so it is NOT a type/static receiver. A local
            // `class Foo` in scope resolves by its synthetic FQN first (it isn't a resolvable type name).
            // The ENCLOSING class is passed so a NESTED type named by its simple name from inside the
            // enclosing body denotes a type (`Lvl` inside `object Api { enum class Lvl { A, B } }`) — without
            // it `Lvl.A` had no type denotation, so `unresolvedMember`'s enum-constant escape never fired and
            // the constant read "Unresolved reference: A".
            else -> (localTypesInScope(expr.textRange.startOffset)[name] ?: service.resolveTypeName(
                name,
                fileContext,
                enclosingClassFqn(expr.textRange.startOffset)
            ))
                ?.takeIf { service.isKnownType(it) && !service.isSingletonObject(it) }
        }
    }

    is KtQualifiedExpression -> {
        val sel = (expr.selectorExpression as? KtNameReferenceExpression)?.getReferencedName()
        when {
            sel == null -> null
            // (a) fully-qualified type by its own text: `java.util.Locale` (but not a qualified singleton)
            sel.firstOrNull()?.isUpperCase() == true && service.isKnownType(expr.text) &&
                !service.isSingletonObject(expr.text) -> expr.text
            // (b) nested type through a resolved outer: `R.layout`, `Outer.Inner` — but a nested SINGLETON
            // (`Foo.Companion`, `object Outer { object Inner }`) is an instance, same as (a).
            else -> {
                // A nested type can also hang off an `object` QUALIFIER (`Api.Lvl` where `Api` is an object),
                // which [typeDenotationFqn] itself rejects since a bare `Api` is the instance. Only probed for
                // a CAPITALIZED selector — one that could name a type at all — so the common member selector
                // (`MaterialTheme.colorScheme`) costs exactly what it did before.
                val container = typeDenotationFqn(expr.receiverExpression)
                    ?: if (sel.firstOrNull()?.isUpperCase() == true) objectQualifierFqn(expr.receiverExpression) else null
                container?.let { "$it.$sel".takeIf { f -> service.isKnownType(f) && !service.isSingletonObject(f) } }
            }
        }
    }

    else -> null // calls, literals, `this`, `super` → instances
}

/** The `object` singleton an expression names when it stands in the QUALIFIER half of a nested-type lookup:
 *  `Api.Lvl` names the nested enum even though `Api` is an object. A BARE `Api` is the INSTANCE, which is why
 *  [typeDenotationFqn] excludes singletons — but here the name is a qualifier, not a value. The singleton
 *  filter still applies to the RESULT of the nested lookup, so `Foo.Companion` is never a type denotation. */
private fun KotlinResolver.objectQualifierFqn(expr: KtExpression): String? = when (expr) {
    is KtParenthesizedExpression -> expr.expression?.let { objectQualifierFqn(it) }
    is KtNameReferenceExpression -> {
        val name = expr.getReferencedName()
        val offset = expr.textRange.startOffset
        if (localsAt(offset, name).isNotEmpty()) null // a value of that name shadows the object
        else (localTypesInScope(offset)[name]
            ?: service.resolveTypeName(name, fileContext, enclosingClassFqn(offset)))
            ?.takeIf { service.isSingletonObject(it) }
    }
    is KtQualifiedExpression -> (expr.selectorExpression as? KtNameReferenceExpression)?.let { sel ->
        (typeDenotationFqn(expr.receiverExpression) ?: objectQualifierFqn(expr.receiverExpression))
            ?.let { "$it.${sel.getReferencedName()}" }
            ?.takeIf { service.isSingletonObject(it) }
    }
    else -> null
}

/**
 * The FQN of the `object` singleton a BARE [name] denotes at [offset] — a local `object`, a same-file or
 * nested one reached by simple name, an imported one (`import nav.NavKeys.shoppingListScreen`) — or null when
 * [name] isn't one. A value in scope of that name shadows it, as does anything the name resolves to that
 * isn't a singleton.
 *
 * The counterpart of [typeDenotationFqn], which deliberately EXCLUDES objects: a bare object reference is the
 * INSTANCE (a value), not a type/static receiver. Case-blind — an object may be named in any case
 * (`data object shoppingListScreen`), so the capitalized-name shortcut that guards the type paths can't be
 * used here.
 */
fun KotlinResolver.objectDenotationFqn(name: String, offset: Int): String? {
    if (name.isEmpty()) return null
    if (localsAt(offset, name).isNotEmpty()) return null // a value of that name shadows the object
    localTypesInScope(offset)[name]?.let { return it.takeIf { fqn -> service.isObject(fqn) } }
    return service.resolveTypeName(name, fileContext, enclosingClassFqn(offset))
        ?.takeIf { service.isObject(it) }
}

/** Whether [name] is a type parameter declared by an enclosing function / class / property at [offset]
 *  (`fun <T>`, `class C<T>`, `val <T> List<T>.x`) — so a generic type reference isn't flagged unresolved. */
fun KotlinResolver.isTypeParameterInScope(name: String, offset: Int): Boolean {
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        // An object expression may not declare type parameters (TYPE_PARAMETERS_IN_OBJECT), and K2 does not put
        // the ones written there in scope of its body: `object<T> { fun f(t: T) }` leaves `T` unresolved. Only
        // the list itself (`<T, K : Comparable<K>>`) sees them.
        if (node is KtObjectDeclaration && node.isObjectLiteral() &&
            node.typeParameterList?.textRange?.let { offset >= it.startOffset && offset < it.endOffset } != true
        ) { node = node.parent; continue }
        if (node is KtTypeParameterListOwner && node.typeParameters.any { it.name == name }) return true
        // A `where AA : …` naming no declared parameter makes `AA` one anyway (K2 reports only the constraint,
        // NAME_IN_CONSTRAINT_IS_NOT_A_TYPE_PARAMETER, and the declaration then uses `AA` as a type parameter).
        if (node is KtTypeParameterListOwner && node.typeParameterList != null &&
            node.typeConstraints.any { it.subjectTypeParameterName?.getReferencedName() == name } &&
            service.resolveTypeName(name, fileContext, null)?.let { service.isKnownType(it) } != true) return true
        node = node.parent
    }
    return false
}

/**
 * The declared upper bound of the type parameter [name] in scope at [offset], resolved to a type — so a value
 * whose type is a bare `T` (`<T : Bound>`) enumerates the members of `Bound` (Kotlin resolves `t.member`
 * against a type parameter's upper bound). Reads the parameter's `: Bound` clause and any matching `where T :
 * Bound` constraint on the nearest enclosing type-parameter-list owner (function / class / property) that
 * declares [name]; a bound that is itself another type parameter (`<R, T : R>`) is followed to its own bound.
 * Returns null when [name] is not a type parameter in scope, has no explicit bound, or the bound is itself
 * unresolvable — the caller then enumerates no members (a bare unbounded `T` has only `Any?`'s, as before).
 */
fun KotlinResolver.typeParameterUpperBound(
    name: String,
    offset: Int,
    seen: MutableSet<String> = HashSet()
): KotlinType? {
    if (!seen.add(name)) return null // guard a cyclic `<T : R, R : T>`
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        if (node is KtTypeParameterListOwner) {
            val tp = node.typeParameters.firstOrNull { it.name == name }
            if (tp != null) {
                val boundTexts = buildList {
                    tp.extendsBound?.text?.let { add(it) }
                    node.typeConstraints.forEach { c ->
                        if (c.subjectTypeParameterName?.getReferencedName() == name) c.boundTypeReference?.text?.let {
                            add(
                                it
                            )
                        }
                    }
                }
                for (text in boundTexts) {
                    val t = service.typeFromText(text, fileContext) ?: continue
                    if (service.isKnownType(t.qualifiedName)) return t
                    // The bound is itself a type parameter (`<R, T : R>`) → resolve THAT one's bound.
                    if (isTypeParameterInScope(
                            t.qualifiedName,
                            offset
                        )
                    ) typeParameterUpperBound(t.qualifiedName, offset, seen)?.let { return it }
                }
                return null // declared here (an inner owner shadows an outer one) but no resolvable bound
            }
        }
        node = node.parent
    }
    return null
}

/** Every resolvable upper bound of the type parameter [name] in scope at [offset]: its `: Bound` and each
 *  `where T : Bound`. [typeParameterUpperBound] answers with the first; a member may come from any of them. */
fun KotlinResolver.typeParameterUpperBounds(name: String, offset: Int): List<KotlinType> {
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        if (node is KtTypeParameterListOwner) {
            val tp = node.typeParameters.firstOrNull { it.name == name }
            if (tp != null) {
                val texts = ArrayList<String>()
                tp.extendsBound?.text?.let { texts += it }
                node.typeConstraints.forEach { c ->
                    if (c.subjectTypeParameterName?.getReferencedName() == name) c.boundTypeReference?.text?.let { texts += it }
                }
                return texts.mapNotNull { service.typeFromText(it, fileContext) }.filter { service.isKnownType(it.qualifiedName) }
            }
        }
        node = node.parent
    }
    return emptyList()
}

/**
 * [type] as a receiver for MEMBER access: a bare type-parameter classifier in scope at [offset] is replaced by
 * its resolved upper bound ([typeParameterUpperBound]) so `t.member` sees the bound's members; any other type
 * is returned unchanged. Null only when [type] IS a type parameter in scope with no resolvable bound (the
 * caller then enumerates nothing, matching the pre-existing back-off). [type]'s nullability is preserved.
 */
fun KotlinResolver.receiverForMembers(type: KotlinType, offset: Int): KotlinType? {
    if (!isTypeParameterInScope(type.qualifiedName, offset)) return type
    return typeParameterUpperBound(type.qualifiedName, offset)?.withNullable(type.nullable)
}

internal fun KotlinResolver.enclosingClassOrObject(offset: Int): KtClassOrObject? {
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        if (node is KtClassOrObject) return node; node = node.parent
    }
    return null
}

/** Whether a bare [name] resolves to anything in scope (local, implicit-receiver member, top-level,
 *  import, or a known type). Used by the unresolved-reference diagnostic. */
fun KotlinResolver.bareNameResolves(name: String, offset: Int): Boolean {
    if (localsAt(offset, name).isNotEmpty()) return true
    // A reified type parameter used in expression position (`T::class`) is in scope, not unresolved.
    if (isTypeParameterInScope(name, offset)) return true
    // A named LOCAL class/object in scope (`class Foo` / `object O` declared in this or an enclosing block):
    // referenced as `Foo()` / `O.member`, resolvable by simple name only within its scope.
    if (localTypesInScope(offset).containsKey(name)) return true
    // Top-level declarations in THIS live file (the module index is disk-based and may lag the buffer):
    // functions/properties AND classes/objects/typealiases (a same-file `object Foo` / `class Foo` is a
    // resolvable bare reference — `Foo()` / `Foo.bar` — before the index has caught up to the buffer).
    val topNames = caches.topLevelNames
        ?: ktFile.declarations.mapNotNullTo(HashSet()) { (it as? KtNamedDeclaration)?.name }.also { caches.topLevelNames = it }
    if (name in topNames) return true
    // A project `typealias` declared in ANOTHER file (`typealias DiskFile = DiskVirtualFile`, used as
    // `DiskFile(path)` across the package). The same-file case is the live-buffer scan just above, which is
    // why only the cross-file one read as unresolved. Suppression only, so a genuinely missing import of an
    // alias under-reports rather than the reverse.
    if (service.isProjectTypeAlias(name)) return true
    if (service.isNestedTypeAliasInScope(name, enclosingClassFqn(offset))) return true
    // Members of an ENCLOSING class of the live buffer — the symbol service indexes disk, not the file
    // being edited, so a same-file member (`field`, `helper()`) won't appear in membersOf() below.
    if (enclosingClassMembersContain(offset, name)) return true
    // A member (or inherited member) of an implicit `this` receiver resolves bare; an EXTENSION on that
    // receiver only resolves when it is actually in scope (imported / same-package / default) — Kotlin
    // requires a top-level extension to be imported even when its receiver type IS the implicit `this`
    // (`ComponentActivity.setContent` inside a `ComponentActivity` still needs `import
    // androidx.activity.compose.setContent`). Without this gate an un-imported extension was treated as
    // resolved, so no `kt.unresolved` diagnostic (and thus no "Import" quick-fix) fired, yet the code didn't
    // compile. Mirrors the member-access rule in [KotlinSemanticChecks.unresolvedMember] (`16.dp`).
    if (implicitReceiversAt(offset).any { recv ->
            service.membersNamed(recv.qualifiedName, recv.typeArguments, name)
                .any { !it.isExtension || extensionInScope(it) }
        }
    ) return true
    // A function-typed implicit receiver (`fun Function1<Int, Unit>.f() { invoke(11) }`, `f.apply { invoke() }`) has
    // the `invoke` its function type defines.
    if (name == "invoke" && implicitReceiversAt(offset).any { dev.ide.lang.kotlin.symbols.TypeRendering.isFunctionType(it.qualifiedName) }) return true
    // An `inner` class of an implicit receiver's class (or of a supertype): K2's receiver scope holds its
    // constructor, so `fun A.B.f() = C()` builds `A.B.C` through the extension receiver.
    if (name.firstOrNull()?.isUpperCase() == true && innerClassOfReceiver(name, offset) != null) return true
    // An enclosing class's companion member, or an enclosing enum's `values()`/`valueOf()`/`entries`, read bare
    // from a scope that has no instance of it (the enum's own companion object).
    if (enclosingCompanionMember(name, offset) != null) return true
    // A LOCAL extension function called bare on an implicit `this` of its receiver type — in practice its own
    // recursive self-call (`fun String.twice(): String = if (n == 0) this else twice()`). Locals of that shape
    // are deliberately kept out of [localsAt] (an extension is not bare-callable in general), so without this
    // the recursion read as unresolved. Needs no import check: a local is always in its own scope.
    if (localFunctionsInScope(offset, name).any { it.receiverTypeReference != null } &&
        implicitReceiversAt(offset).any { recv -> scopeMemberExtensions(offset, recv, name, exactName = true).any { it.name == name } }
    ) return true
    // A top-level callable (`remember`, `mutableStateOf`) resolves bare only when it is actually in
    // scope — explicitly imported, star-imported, same-package, or default-imported. A classpath
    // callable that was never imported stays unresolved, as Kotlin reports (mirrors the extension rule).
    // A `private` top-level from ANOTHER file is out of scope (this file's own privates already resolved above
    // via `ktFile.declarations`), so a cross-file private reference stays unresolved — as the compiler reports.
    if (service.topLevelByName(name).any {
            Modifier.PRIVATE !in it.modifiers && topLevelInScope(it, fileContext) &&
                !(it.packageName != null && aliasedAway("${it.packageName}.$name"))
        }
    ) return true
    // An explicit import brings [name] into scope, but ONLY as what it NAMES. A TYPE/object import, an
    // object/enum-entry MEMBER import (its owner is a type), or a non-extension top-level callable (line 501
    // usually resolved that) is usable bare. But an import of a pure EXTENSION
    // (`import androidx.activity.compose.setContent`) does NOT make it usable without its receiver — and no
    // implicit receiver of the right type is in scope here (checked above) — so it stays unresolved, exactly
    // as Kotlin reports. Only a POSITIVELY-confirmed pure extension falls through; anything unrecognized
    // (a typealias, an unresolved category) resolves, so this never false-positives.
    // An import of another file's `private` top-level declaration names nothing visible here (the import line
    // itself is flagged by [KotlinSemanticChecks.privateTopLevelImports]), so it brings nothing into scope.
    val matchingImports = fileContext.imports.filter { !it.isStar && it.simpleName == name && !privateInAnotherFile(it.fqn) }
    if (matchingImports.isNotEmpty()) {
        val extPackages = service.extensionPackages(name)
        val hasNonExtensionTopLevel = service.topLevelByName(name).any { it.receiverTypeFqn == null }
        val allPureExtension = matchingImports.all { imp ->
            val owner = imp.fqn.substringBeforeLast('.', "")
            owner in extPackages && !hasNonExtensionTopLevel &&
                !service.typeFqnKnown(imp.fqn) &&                              // not a type/object import
                !(owner.isNotEmpty() && service.typeFqnKnown(owner))           // not an object/enum member import
        }
        if (!allPureExtension) return true
        // else: every matching import is a confirmed pure extension with no applicable receiver → not resolvable.
    }
    // A different-package project type isn't in scope until imported (resolveTypeName resolves a project type
    // bare only same-package), so an unimported same-module type is flagged by the bare-reference diagnostic. The
    // ENCLOSING class is passed so a NESTED-class constructor (`Plan(1)` inside `class Game { private class Plan }`)
    // resolves by simple name.
    if (service.resolveTypeName(name, fileContext, enclosingClassFqn(offset))?.let { service.isKnownType(it) && !privateInAnotherFile(it) && !aliasedAway(it) } == true) return true
    // A STAR import of a class puts its bare-callable members in scope: `import org.junit.Assert.*` makes
    // `assertEquals(…)` a call to a Java static. The by-name spelling (`import org.junit.Assert.assertEquals`)
    // was settled by the explicit-import rule above, which never looks the member up; a star import names
    // nothing, so only the container's own members can answer. Last, because it is the one probe here that
    // reads a container's members, and everything commoner has already had its say.
    return importedSingletonMembers(name, exactName = true).any { it.name == name }
}

/**
 * Whether [fqn] names project-source top-level declarations that are ALL `private` to files other than this
 * one: a `private` top-level declaration is visible only inside its own file, so here it names nothing usable.
 * Files are compared by name, as [KotlinSemanticChecks.privateTopLevelImports] does.
 */
internal fun KotlinResolver.privateInAnotherFile(fqn: String): Boolean {
    val files = service.privateTopLevelSourceFiles(fqn) ?: return false
    val here = fileContext.path.substringAfterLast('/')
    if (files.any { it.substringAfterLast('/') == here }) return false
    // The same simple name may also reach a visible type through another import or this package
    // (`import pack1.*` holding a private `SomeClass` beside `import pack2.*` holding a public one).
    val name = fqn.substringAfterLast('.')
    val others = ArrayList<String>()
    fileContext.imports.forEach { imp ->
        if (imp.isStar) others += "${imp.packageName}.$name" else if (imp.simpleName == name) others += imp.fqn
    }
    others += if (fileContext.packageName.isEmpty()) name else "${fileContext.packageName}.$name"
    return others.none { it != fqn && service.isKnownType(it) && service.privateTopLevelSourceFiles(it) == null }
}

/**
 * Whether [fqn] is imported only under ANOTHER name (`import a.y as AY`): the alias then replaces the original
 * name in this file, which a star import or the file's own package no longer supplies.
 */
internal fun KotlinResolver.aliasedAway(fqn: String): Boolean {
    val name = fqn.substringAfterLast('.')
    // A NESTED declaration is still reached by its own name inside its outer class, whatever an import calls it.
    if (service.isKnownType(fqn.substringBeforeLast('.', ""))) return false
    var renamed = false
    for (imp in fileContext.imports) {
        if (imp.isStar || imp.fqn != fqn) continue
        if (imp.alias == null || imp.alias == name) return false
        renamed = true
    }
    return renamed
}

/**
 * Whether a top-level callable [sym] is in scope at the use site: Kotlin resolves a top-level
 * function/property only when its package is imported (explicitly or via a star/default import) or is the
 * file's own package. No package info → don't guess a rejection (treat as in scope). Mirrors the
 * extension-visibility rule in [KotlinSourceAnalyzer.extensionInScope].
 */
internal fun KotlinResolver.topLevelInScope(sym: KotlinSymbol, ctx: FileContext): Boolean {
    val pkg =
        sym.packageName ?: sym.declaringClassFqn?.substringBeforeLast('.', "")?.ifEmpty { null }
        ?: return true
    if (pkg == ctx.packageName || DefaultImports.isDefaultImported(pkg)) return true
    return ctx.imports.any { imp -> if (imp.isStar) imp.packageName == pkg else imp.fqn == "$pkg.${sym.name}" }
}

/**
 * The scope level an in-scope top-level [sym] is reached through, lower first: an explicit import (0) outranks the
 * file's own package (1), which outranks a star import (2) and the default imports (3). K2 stops at the first
 * level that has the name, so `import a.X` with `import b.*` reads `a.X`.
 */
internal fun topLevelScopeRank(sym: KotlinSymbol, ctx: FileContext): Int {
    val pkg = sym.packageName ?: sym.declaringClassFqn?.substringBeforeLast('.', "")?.ifEmpty { null } ?: return 1
    val fqn = if (pkg.isEmpty()) sym.name else "$pkg.${sym.name}"
    if (ctx.imports.any { !it.isStar && it.fqn == fqn }) return 0
    if (pkg == ctx.packageName) return 1
    if (ctx.imports.any { it.isStar && it.packageName == pkg }) return 2
    return 3
}

/** Whether [name] is a member (function/property or a constructor `val/var` param) of any class enclosing
 *  [offset] in the live buffer — including an enclosing enum's own CONSTANTS, which are bare-accessible within
 *  its body (`fun opp() = LEFT`, `when (this) { LEFT -> … }`). Resolves same-file members the disk-based symbol
 *  service can't see yet. */
internal fun KotlinResolver.enclosingClassMembersContain(offset: Int, name: String): Boolean {
    var node: KtElement? = elementAt(offset)
    var child: KtElement? = null
    while (node != null) {
        // The class's own annotations are resolved outside it (see [inClassHeaderScope]).
        if (node is KtClassOrObject && !(child is dev.ide.kotlin.syntax.psi.KtModifierList && child.parent === node)) {
            if (node.declarations.any {
                    (it is KtNamedFunction && it.name == name) || (it is KtProperty && it.name == name) ||
                        (it is KtEnumEntry && it.name == name)
                }) return true
            if (node.primaryConstructorParameters.any { it.hasValOrVar() && it.name == name }) return true
        }
        child = node
        node = node.parent
    }
    return false
}

/** The KIND of an enclosing-class member named [name] in the LIVE buffer (the disk model can lag an edit):
 *  `true` = a member FUNCTION (a candidate un-invoked call), `false` = a VALUE (a property, a `val`/`var`
 *  constructor parameter, or an enum constant → a legitimate bare read), `null` = no such member. A value
 *  anywhere on the enclosing chain wins (never mis-flag a value read); otherwise a function if one was seen. */
internal fun KotlinResolver.enclosingClassMemberKind(offset: Int, name: String): Boolean? {
    var node: KtElement? = elementAt(offset)
    var sawFunction = false
    while (node != null) {
        if (node is KtClassOrObject) {
            for (d in node.declarations) {
                if ((d is KtProperty && d.name == name) ||
                    (d is KtEnumEntry && d.name == name)
                ) return false
                if (d is KtNamedFunction && d.name == name) sawFunction = true
            }
            if (node.primaryConstructorParameters.any { it.hasValOrVar() && it.name == name }) return false
        }
        node = node.parent
    }
    return if (sawFunction) true else null
}

/**
 * Whether [name] resolves through a COMPANION object in scope at [offset] — a companion's members (and the
 * companion's own name, `companion object Factory`) are bare-accessible throughout the enclosing class's body.
 * Three sources, so the unresolved-reference diagnostic doesn't need the old blanket "any enclosing class has
 * a companion → back off" rule (which silently suppressed EVERY unresolved bare name in such a class — the
 * common `class MyViewModel { … companion object { … } }` shape, where a missing `viewModelScope`/`withContext`
 * import was never reported):
 *  - the LIVE buffer's own companion declarations (an edit is seen before the disk model catches up);
 *  - the symbol model's view of the enclosing class's companion ([KotlinSymbolService.companionMembersFor] —
 *    the companion's inherited members plus compiler-plugin synthetics like `serializer()`);
 *  - a SUPERTYPE's companion, whose members are bare-accessible in a subclass body too.
 *
 * Backs off (returns true) when an enclosing class's supertype can't be resolved: that supertype may declare a
 * companion contributing [name], and erring toward "resolved" keeps the check false-positive-free.
 */
fun KotlinResolver.companionMemberInScope(name: String, offset: Int): Boolean {
    if (name.isEmpty()) return false
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        if (node is KtClassOrObject) {
            // `companion object Factory` referenced by its own name (`Factory.create()`).
            if (node.companionObjects.any { it.name == name }) return true
            for (comp in node.companionObjects) {
                if (comp.declarations.any { it is KtNamedDeclaration && it.name == name }) return true
                // A companion with a supertype we can't enumerate could inherit `name` → back off.
                if (comp.superTypeListEntries.isNotEmpty() && !supertypesResolvable(comp)) return true
            }
            val fqn = node.fqName?.asString()
            if (fqn != null) {
                if (service.companionMembersFor(fqn, name).any { it.name == name }) return true
                if (service.supertypesOf(fqn).any { sup ->
                        service.companionMembersFor(sup.qualifiedName, name).any { it.name == name }
                    }
                ) return true
            }
            if (node.superTypeListEntries.isNotEmpty() && !supertypesResolvable(node)) return true
        }
        node = node.parent
    }
    return false
}

/** Whether every supertype named in [cls]'s supertype list resolves to a known type (or is a type parameter) —
 *  i.e. the inherited scope is fully enumerable. False when any entry's name can't be resolved. */
private fun KotlinResolver.supertypesResolvable(cls: KtClassOrObject): Boolean =
    cls.superTypeListEntries.all { entry ->
        val userType = entry.typeReference?.typeElement as? KtUserType ?: return@all true
        val name = userType.referenceExpression?.getReferencedName() ?: return@all true
        if (isTypeParameterInScope(name, entry.textRange.startOffset)) return@all true
        // The whole qualified spelling (`O.B`, not just `B`), resolved in the scope the supertype list sees: the
        // classes around [cls], whose nested types a supertype may name bare (`companion object : Beta()` inside
        // `class O { class Beta; class A }`). Resolving only the last segment at file level read every
        // `class C : O.B()` as having an unknown supertype, which turned the unresolved-reference check off for
        // the whole class body.
        val qualified = buildString {
            var t: KtUserType? = userType
            val parts = ArrayList<String>(2)
            while (t != null) { parts += t.referenceExpression?.getReferencedName() ?: return@all false; t = t.qualifier }
            for (i in parts.indices.reversed()) { append(parts[i]); if (i > 0) append('.') }
        }
        val outer = cls.containingClassOrObject?.fqName?.asString()
        service.resolveTypeName(qualified, fileContext, outer)?.let { service.isKnownType(it) } == true
    }

/** Named LOCAL types in scope at [offset] (simple name → the synthetic FQN they were registered under): a
 *  `class`/`object` declared as a statement in this block or an enclosing one. So a `LocalClass()` / a local
 *  `object`'s member reference resolves + isn't false-flagged. Anonymous objects (nameless) aren't included —
 *  they're referenced by the `object … { }` expression, not by name. */
/** An extension's receiver type [text] as [decl] sees it: a LOCAL class in scope there (`fun LocalA.LocalB.f()` in
 *  the block declaring `class LocalA`) is keyed by its local classifier, which no file-level lookup can name. */
private fun KotlinResolver.receiverTypeFromText(text: String, decl: KtElement): KotlinType? {
    val head = text.substringBefore('<').substringBefore('.').substringBefore('?').trim()
    if (head.firstOrNull()?.isUpperCase() == true && decl.parent is KtBlockExpression) {
        localTypesInScope(decl.textRange.startOffset)[head]?.let { local ->
            service.typeFromText(local + text.trim().removePrefix(head), fileContext)?.let { return it }
        }
    }
    // A member extension's receiver may name a type nested in its class (`fun Base.hoo()` beside `inner class Base`).
    return service.typeFromText(text, fileContext, enclosingClassFqnOf(decl))
}

/** The FQN of the `inner` class [name] an implicit receiver at [offset] can construct: declared by the receiver's
 *  class or one of its supertypes. Null when none does. */
internal fun KotlinResolver.innerClassOfReceiver(name: String, offset: Int): String? {
    for (recv in implicitReceiversAt(offset)) {
        val chain = sequenceOf(recv.qualifiedName) + service.supertypesOf(recv.qualifiedName).asSequence().map { it.qualifiedName }
        for (fqn in chain) {
            val cls = (service.classDeclaration(fqn) as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? KtClassOrObject ?: continue
            if (cls.declarations.any { it is dev.ide.kotlin.syntax.psi.KtClass && it.isInner() && it.name == name }) return "$fqn.$name"
        }
    }
    return null
}

fun KotlinResolver.localTypesInScope(offset: Int): Map<String, String> {
    val out = HashMap<String, String>()
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        if (node is KtBlockExpression) {
            for (st in node.statements) {
                if (st is KtClassOrObject && st !is KtEnumEntry &&
                    st.fqName == null && st.name != null
                ) out.getOrPut(st.name!!) { dev.ide.lang.kotlin.symbols.SourceIndexBuilder.localTypeFqn(st) }
            }
        }
        node = node.parent
    }
    return out
}

/** A bare-accessible member of an enclosing class's companion object named [name] (`fun f() = CONST` inside the
 *  class), resolved through the companion's distinct classifier. Null when no enclosing companion has it. */
fun KotlinResolver.enclosingCompanionMember(name: String, offset: Int): KotlinSymbol? {
    if (name.isEmpty()) return null
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        if (node is KtClassOrObject && node.companionObjects.isNotEmpty()) {
            node.fqName?.asString()?.let { fqn ->
                service.companionMembersFor(fqn, name).firstOrNull { it.name == name }
                    ?.let { return it }
            }
        }
        enclosingEnumStatics(node, name).firstOrNull()?.let { return it }
        node = node.parent
    }
    return null
}

/** An enclosing `enum class`'s synthesized statics (`values()`, `valueOf()`, `entries`), which its body and
 *  its companion reach without a qualifier, as they do a companion's members. Empty for anything else. */
private fun KotlinResolver.enclosingEnumStatics(node: KtElement?, name: String?): List<KotlinSymbol> {
    val cls = node as? KtClass ?: return emptyList()
    if (!cls.isEnum()) return emptyList()
    val fqn = cls.fqName?.asString() ?: return emptyList()
    if (name != null && name != "values" && name != "valueOf" && name != "entries") return emptyList()
    return service.membersNamed(fqn, emptyList(), name ?: "")
        .filter { Modifier.STATIC in it.modifiers && (name == null || it.name == name) }
}

/** All bare-accessible members of every enclosing class's companion object — for completion of an unqualified
 *  reference inside the class body (`CONST`, a companion `factory()`). */
internal fun KotlinResolver.enclosingCompanionMembers(offset: Int): List<KotlinSymbol> {
    val out = ArrayList<KotlinSymbol>()
    var node: KtElement? = elementAt(offset)
    while (node != null) {
        if (node is KtClassOrObject && node.companionObjects.isNotEmpty())
            node.fqName?.asString()?.let { out += service.companionMembersFor(it) }
        for (n in listOf("values", "valueOf", "entries")) out += enclosingEnumStatics(node, n)
        node = node.parent
    }
    return out
}

/** Whether a constructor of the LOCAL class [fqn] can take [call]'s arguments: one whose arity fits and whose
 *  parameters accept the argument types that are known. */
internal fun KotlinResolver.localConstructorTakes(fqn: String, call: KtCallExpression): Boolean {
    val cls = service.sourceClass(fqn) ?: return true
    if (cls.constructors.isEmpty()) return call.valueArguments.isEmpty()
    val n = call.valueArguments.size
    if (call.valueArguments.any { it.isNamed() || it.getSpreadElement() != null }) return true
    return cls.constructors.any { c ->
        c.varargParamIndex >= 0 || n in c.paramHasDefault.count { !it }..c.paramTexts.size && call.valueArguments.withIndex().all { (i, arg) ->
            val pt = service.typeFromText(c.paramTexts.getOrNull(i)?.second, c.ctx, fqn) ?: return@all true
            val at = arg.getArgumentExpression()?.let { inferType(it) } ?: return@all true
            pt.isTypeParameter || at.isTypeParameter || pt.isAssignableFrom(at) || !service.isKnownType(pt.qualifiedName) || !service.isKnownType(at.qualifiedName)
        }
    }
}

/** A [name] used as a constructor call (a simple `Foo` or a qualified `pkg.Foo`/`Outer.Inner`, its last
 *  segment capitalized) → the resolved type FQN (a known type not shadowed by a local), else null. Drives
 *  constructor-argument validation. */
fun KotlinResolver.constructorTypeFqn(name: String, offset: Int): String? {
    if (name.substringAfterLast('.').firstOrNull()?.isUpperCase() != true) return null
    if ('.' !in name && localsAt(offset, name).isNotEmpty()) return null
    if ('.' !in name) localTypesInScope(offset)[name]?.let { local ->
        // A local class that cannot take the call leaves it to a same-named class further out that can (K2's tower
        // moves on: `class X(y: Int)` in a function, `X("")` constructs the top-level `X(x: String)`).
        val call = elementAt(offset)?.getParentOfType<KtCallExpression>(strict = false)?.takeIf { it.calleeExpression?.textRange?.startOffset == offset }
        if (call == null || localConstructorTakes(local, call)) return local
        val outer = service.resolveTypeName(name, fileContext, null)?.takeIf { it != local && service.isKnownType(it) }
        return outer ?: local
    }
    // A different-package project type isn't a resolvable bare constructor call until imported, so `Foo()` for
    // such a type is flagged unresolved (and arg-validation backs off) rather than silently resolving.
    // The ENCLOSING class is passed so a NESTED type constructed by its simple name from inside the enclosing
    // body resolves (`Level(21, "x")` inside `object Api { data class Level(…) }`). Without it the name named no
    // constructor here, while the bare-name path (`typeOfName`) DID resolve it through the enclosing chain — so
    // the call fell through to the classifier-as-value type and [notCallable] reported "Expression 'Level' of
    // type Level cannot be invoked as a function".
    service.resolveTypeName(name, fileContext, enclosingClassFqn(offset))
        ?.takeIf { service.isKnownType(it) }?.let { return it }
    // A project `typealias` constructed by its own name (`DiskFile(path)`). See [typeAliasTargetFqn].
    return service.typeAliasTargetFqn(name, fileContext)
}

fun KotlinResolver.enclosingClassFqn(offset: Int): String? = elementAt(offset)?.let { enclosingClassFqnOf(it) }

/** The FQN of the innermost `KtClassOrObject` lexically containing [element] — the enclosing-class half of
 *  [dev.ide.lang.kotlin.symbols.KotlinSymbolService.resolveTypeName]'s nested-type scoping, walked straight
 *  from the PSI parent chain. Preferred over [enclosingClassFqn] wherever the element is already in hand: the
 *  declaration-typing paths run per parameter/local on every diagnostics and completion pass, and this skips
 *  the `elementAt` offset lookup. */
internal fun enclosingClassFqnOf(element: KtElement): String? {
    var node: KtElement? = element
    var child: KtElement? = null
    while (node != null) {
        // A class's header is resolved outside the class: its supertype types and its own annotations see the
        // outer scope and the type parameters, not the class's nested classifiers (K2's class-header scopes;
        // `class MyClass(...) : Base by prop { interface Base }` names the outer `Base`). The arguments of a
        // supertype constructor call are not header types and keep the class's static scope.
        if (node is KtClassOrObject && child != null && inClassHeaderScope(node, child, element)) {
            child = node
            node = node.parent
            continue
        }
        // A local class or an anonymous `object` has no FQN of its own, but the source model registers it under
        // a synthetic one ([dev.ide.lang.kotlin.symbols.SourceIndexBuilder.localTypeFqn]) nested under the named
        // owner. Returning that keeps the scope walk going: its own nested types, its supertypes' nested types
        // (`object : Outer() { fun f(n: Nested) }`), and the named classes around it (a `private class Private`
        // of the class whose member declares the object). Returning null here cut the walk off at the first
        // unnamed class, and all of those read as unresolved.
        if (node is KtClassOrObject) return node.fqName?.asString()
            ?: if (node is dev.ide.kotlin.syntax.psi.KtEnumEntry) null
            else dev.ide.lang.kotlin.symbols.SourceIndexBuilder.localTypeFqn(node)
        child = node
        node = node.parent
    }
    return null
}

/**
 * Whether [element], reached through [child] (a direct child of [cls]), stands in [cls]'s header proper: the type
 * of a supertype entry, or an annotation of the class itself. Those are resolved in the scope around the class.
 */
internal fun inClassHeaderScope(cls: KtClassOrObject, child: KtElement, element: KtElement): Boolean = when (child) {
    is dev.ide.kotlin.syntax.psi.KtSuperTypeList -> child.entries.any { e ->
        val t = e.typeReference ?: return@any false
        t.textRange.startOffset <= element.textRange.startOffset && element.textRange.endOffset <= t.textRange.endOffset
    }
    is dev.ide.kotlin.syntax.psi.KtModifierList -> cls !is dev.ide.kotlin.syntax.psi.KtEnumEntry && child.parent === cls
    else -> false
}

/** The candidate set for a bare name-reference completion: locals, enclosing members, top-level.
 *  [exactName] is the RESOLUTION-probe mode (a call target's known name): equality filtering plus the
 *  exact top-level lookup, so the probe never materializes the graded matcher's wider candidate net. */
fun KotlinResolver.scopeSymbolsAt(
    offset: Int,
    namePrefix: String = "",
    exactName: Boolean = false,
    /** Completion's own name filter for the local part (locals, receivers' members, this file's declarations),
     *  in place of the prefix one: IntelliJ matches those at any word of a name. The top-level part is still
     *  looked up by prefix. */
    localNameFilter: ((String) -> Boolean)? = null,
    /** False leaves the classpath's top-level callables out (the project's own stay): for a caller that keeps
     *  only values a user declares. With an empty prefix that query is uncapped, every top-level function of
     *  every library materialized. */
    classpathTopLevel: Boolean = true,
): List<KotlinSymbol> {
    val out = ArrayList<KotlinSymbol>()
    // The resolution probe wants one name, and only completion needs every local typed.
    out += localsAt(offset, if (exactName && namePrefix.isNotEmpty()) namePrefix else null)
    // Same-file declarations from the LIVE buffer — a just-typed `fun helper()` / `val x` / `class Foo`.
    // The symbol service indexes DISK and is not refreshed mid-session, so these would otherwise not
    // complete until the file is saved AND the analyzer rebuilt. Mirrors the live-buffer resolution in
    // [bareNameResolves] so a reference that ISN'T flagged unresolved also COMPLETES.
    out += sameFileScopeSymbols(offset, if (exactName && namePrefix.isNotEmpty()) namePrefix else null)
    // Members of every implicit `this` (apply/with/run block, extension fn, enclosing class).
    // A resolution probe asks for ONE name, so the receivers' members are looked up by it: listing every member
    // and extension of each receiver (every `Any` extension on the classpath, each bound to the receiver) only
    // for the exact-name filter below to keep one was the largest allocation of a diagnostics pass. The
    // name-filtered lookup keeps the same symbols in the same order.
    val probe = exactName && namePrefix.isNotEmpty()
    implicitReceiversAt(offset).forEach { recv ->
        out += if (probe) service.membersForCompletion(recv.qualifiedName, recv.typeArguments, namePrefix, exactName = true)
        else service.membersOf(recv.qualifiedName, recv.typeArguments, null).filterIsInstance<KotlinSymbol>()
    }
    // Bare-accessible members of an enclosing class's companion object (`CONST`, a companion `factory()`).
    out += enclosingCompanionMembers(offset)
    // Members an `import` brought in through an `object`/companion — `import …CardDefaults.cardColors` makes
    // `cardColors()` a bare call, `import …KeyEventType.Companion.KeyUp` makes `KeyUp` a bare read. Added after
    // the locals/receivers/companion above, so a name declared closer still wins.
    out += importedSingletonMembers(namePrefix, exactName)
    // Named local types in scope (`class Foo` / `object O` in a body) — offered by simple name.
    localTypesInScope(offset).forEach { (simple, fqn) ->
        out += KotlinSymbol(
            simple,
            SymbolKind.CLASS,
            type = service.typeByFqn(fqn),
            origin = SOURCE
        )
    }
    // Locals/implicit members are small, so filter them here; the classpath top-level universe is large, so
    // [topLevelCallables] filters by prefix itself rather than materializing all of it (empty = all).
    val m = PrefixMatcher(namePrefix)
    val scoped = when {
        namePrefix.isEmpty() -> out
        exactName -> out.filter { it.name == namePrefix }
        localNameFilter != null -> out.filter { m.matches(it.name) || localNameFilter(it.name) }
        else -> out.filter { m.matches(it.name) }
    }
    // A `private` top-level declaration is file-scoped: from ANOTHER file it must not be offered. Same-file
    // privates are already in `out`/`scoped` (added by [sameFileScopeSymbols] from the live buffer), so dropping
    // private from the project-wide top-level results here removes exactly the cross-file ones without losing the
    // current file's. (The symbol service stays unfiltered so RESOLUTION of a same-file private still works.)
    val topLevel = (if (exactName) service.topLevelByName(namePrefix)
        else if (!classpathTopLevel) service.sourceTopLevelCallables(namePrefix)
        else service.topLevelCallables(namePrefix))
        .filterNot { Modifier.PRIVATE in it.modifiers }
    return scoped + topLevel
}

/**
 * Symbols for declarations visible by simple name in the LIVE buffer that the disk-based symbol model may
 * not carry yet: this file's top-level functions/properties/types plus the members of every enclosing
 * class. Extensions are excluded (not callable by bare name). Signatures match [KotlinSymbolService]'s
 * `toSymbol` so the completion de-dup folds a live symbol together with its already-indexed disk twin.
 */
internal fun KotlinResolver.sameFileScopeSymbols(offset: Int, name: String? = null): List<KotlinSymbol> {
    val out = ArrayList<KotlinSymbol>()
    // With [name] (a resolution probe), a declaration of another name is skipped before it is typed: typing a
    // property infers its initializer, and a probe wants one name.
    fun wanted(n: String?): Boolean = name == null || n == name
    for (d in ktFile.declarations) when (d) {
        is KtNamedFunction -> if (d.receiverTypeReference == null && wanted(d.name)) out += cachedSameFileSymbol(d, null) { sameFileFunction(d, null) }
        is KtProperty -> if (d.receiverTypeReference == null && wanted(d.name)) out += cachedSameFileSymbol(d, null) { sameFileProperty(d, null) }
        is KtClassOrObject -> if (d.name == null || wanted(d.name)) out += cachedSameFileSymbol(d, null) { sameFileType(d) }
        else -> {}
    }
    var node: KtElement? = elementAt(offset)
    // See [computeImplicitReceiversAt]: once the walk leaves a nested class, an object or a companion, the
    // instance members of the classes further out are not in scope. Their nested CLASSIFIERS still are.
    var outerInstanceClosed = false
    var child: KtElement? = null
    while (node != null) {
        if (node is KtClassOrObject) {
            val ownerFqn = node.fqName?.asString()
            // In the class HEADER (a primary-constructor default, the supertype list) there is no instance yet.
            val inHeader = child != null && child !is KtClassBody
            val outerClosedBefore = outerInstanceClosed && !isSingletonScope(node)
            val instanceVisible = !inHeader && !outerClosedBefore
            for (d in node.declarations) when (d) {
                is KtNamedFunction -> if (instanceVisible && d.receiverTypeReference == null && wanted(d.name)) {
                    out += cachedSameFileSymbol(d, ownerFqn) { sameFileFunction(d, ownerFqn) }
                }

                is KtProperty -> if (instanceVisible && d.receiverTypeReference == null && wanted(d.name)) {
                    out += cachedSameFileSymbol(d, ownerFqn) { sameFileProperty(d, ownerFqn) }
                }

                // A nested class, object or interface of an enclosing class is in scope by its simple name
                // anywhere inside that class (`class C { class Nested; fun f() = Nested() }`).
                is KtClassOrObject -> if (d !is KtEnumEntry && !(d is KtObjectDeclaration && d.isCompanion()) &&
                    d.name != null && wanted(d.name)
                ) out += cachedSameFileSymbol(d, ownerFqn) { sameFileType(d) }

                else -> {}
            }
            if (closesOuterInstanceScope(node)) outerInstanceClosed = true
            // The primary constructor's properties are still readable in the supertype list, as the constructor's
            // parameters they are there (`class L(val d: Named) : Named by d`, `: Base(d)`).
            val ctorPropertiesVisible = instanceVisible || (inHeader && child is KtSuperTypeList && !outerClosedBefore)
            if (ctorPropertiesVisible) node.primaryConstructorParameters.filter { it.hasValOrVar() && wanted(it.name) }.forEach { p ->
                out += KotlinSymbol(
                    p.name ?: "_", SymbolKind.FIELD,
                    type = paramType(p), origin = SOURCE,
                    owner = ownerFqn?.let {
                        KotlinSymbol(
                            it.substringAfterLast('.'),
                            SymbolKind.CLASS,
                            origin = SOURCE
                        )
                    },
                    declarationNode = runCatching { parsed.adapt(p) }.getOrNull(),
                )
            }
        }
        child = node
        node = node.parent
    }
    return out
}

/**
 * [build]'s symbol for [decl] under [ownerFqn], built once per snapshot ([KotlinResolverCaches.sameFileSymbols]).
 * Not cached while a same-file property is being typed: a property symbol built then can carry that
 * inference's re-entrant null, and pinning it would leave the property untyped for the snapshot.
 */
internal inline fun KotlinResolver.cachedSameFileSymbol(
    decl: KtElement, ownerFqn: String?, build: () -> KotlinSymbol,
): KotlinSymbol {
    val key = KotlinResolverCaches.SameFileKey(decl, ownerFqn)
    caches.sameFileSymbols[key]?.let { return it }
    val sym = build()
    if (caches.inferringSameFileProperty.isEmpty()) caches.sameFileSymbols[key] = sym
    return sym
}

internal fun KotlinResolver.sameFileFunction(fn: KtNamedFunction, ownerFqn: String?): KotlinSymbol {
    val params = fn.valueParameters.map { (it.name ?: "_") to it.typeReference?.text }
    val retText = fn.typeReference?.text
    val sig =
        "(" + params.joinToString(", ") { (n, t) -> "$n: ${t ?: "?"}" } + ")" + (retText?.let { ": $it" }
            ?: "")
    return KotlinSymbol(
        name = fn.name ?: "_", kind = SymbolKind.METHOD,
        // Resolved with [ownerFqn] as the enclosing class, so a signature naming a NESTED class of the owner
        // (`fun f(t: T): T` inside `object Api { class T }`) types by simple name — as [sameFileProperty] does.
        type = retText?.let { service.typeFromText(it, fileContext, ownerFqn) },
        owner = ownerFqn?.let {
            KotlinSymbol(
                it.substringAfterLast('.'),
                SymbolKind.CLASS,
                origin = SOURCE
            )
        },
        origin = SOURCE, signature = sig,
        paramTypes = params.map { (_, t) -> service.typeFromText(t, fileContext, ownerFqn) },
        paramNames = params.map { (n, _) -> n },
        paramHasDefault = fn.valueParameters.map { it.hasDefaultValue() },
        isInfix = fn.hasModifier(KtTokens.INFIX_KEYWORD),
        varargParamIndex = fn.valueParameters.indexOfFirst { it.isVarArg },
        isComposable = fn.annotationEntries.any { it.shortName?.asString() == "Composable" },
        isInline = fn.hasModifier(KtTokens.INLINE_KEYWORD),
        isDeprecated = fn.annotationEntries.any { it.shortName?.asString() == "Deprecated" },
        // Type parameters (`fun <reified T> foo()` → ["T"]) — mirror toSymbol so a generic same-file call keeps
        // its type parameters for explicit-type-argument resolution (reified-generics lowering reads them).
        typeParameters = fn.typeParameters.mapNotNull { it.name },
        // Top-level callables carry their package for import-visibility; members don't (mirror toSymbol).
        packageName = if (ownerFqn == null) fileContext.packageName.ifEmpty { null } else null,
        declarationNode = runCatching { parsed.adapt(fn) }.getOrNull(),
    )
}

internal fun KotlinResolver.sameFileProperty(p: KtProperty, ownerFqn: String?): KotlinSymbol {
    val retText = p.typeReference?.text
    return KotlinSymbol(
        name = p.name ?: "_", kind = SymbolKind.FIELD,
        // A `by`-delegated member/top-level property types as its delegate's `value` (the State/Lazy
        // convention), the same as [localVar] — the value lives in the delegate, not the initializer. The type is
        // resolved with [ownerFqn] as the enclosing class, so a member typed as a NESTED class of the owner
        // (`var pending: Plan?` inside `class Game { private class Plan }`) resolves by simple name.
        type = retText?.let { service.typeFromText(it, fileContext, ownerFqn) }
            ?: inferredSameFilePropertyType(p),
        owner = ownerFqn?.let {
            KotlinSymbol(
                it.substringAfterLast('.'),
                SymbolKind.CLASS,
                origin = SOURCE
            )
        },
        origin = SOURCE, signature = retText?.let { ": $it" } ?: "",
        isDeprecated = p.annotationEntries.any { it.shortName?.asString() == "Deprecated" },
        packageName = if (ownerFqn == null) fileContext.packageName.ifEmpty { null } else null,
        declarationNode = runCatching { parsed.adapt(p) }.getOrNull(),
    )
}

/**
 * The type of a same-file property that declares none — inferred from its initializer, or from a `by`
 * delegate's `value` — with a guard against typing it through itself or through a chain of its neighbours.
 *
 * A property with no declared type is typed by RESOLVING its initializer, and resolving anything walks the
 * file scope, which types the file's other properties, each of which resolves ITS initializer. Nothing in
 * that loop repeats a declaration, so a plain re-entrancy check never fires: the descent is as deep as the
 * file has such properties, and an `object` of a hundred `val x = build(…)` lines overflowed the stack on it
 * -- `CaIcons.kt` in this repository, found by sweeping the checkers over the repository's own sources. The
 * analysis runs on every keystroke, so that is a dead editor pane, and on ART a swallowed StackOverflowError
 * can take the process with it.
 *
 * Past the cap the answer is "unknown", which every check is built to back off from. A property whose type
 * depends on a chain of [MAX_SAME_FILE_PROPERTY_DEPTH] others is not a thing real code does; a file with a
 * hundred INDEPENDENT ones is, and that one never nests at all.
 */
private fun KotlinResolver.inferredSameFilePropertyType(p: KtProperty): KotlinType? {
    val guard = caches.inferringSameFileProperty
    if (!guard.add(p)) return null
    if (guard.size > MAX_SAME_FILE_PROPERTY_DEPTH) {
        guard.remove(p)
        return null
    }
    return try {
        // With neither, a getter's expression body is the value (`val x get() = 1`), or its declared return type.
        (inferType(p.initializer) ?: p.delegateExpression?.let(::delegatedValueType)
            ?: p.getter?.takeIf { p.initializer == null && p.delegateExpression == null }?.let { g ->
                g.typeReference?.text?.let { service.typeFromText(it, fileContext, enclosingClassFqnOf(p)) }
                    ?: g.takeIf { !it.hasBlockBody() }?.bodyExpression?.let { body ->
                        // A getter that returns `null` makes the property a `Nothing?`.
                        if (unwrapParens(body).let { it is dev.ide.kotlin.syntax.psi.KtConstantExpression && it.text == "null" }) service.typeByFqn("kotlin.Nothing").withNullable(true)
                        else inferType(body)
                    }
            })
            // The anonymous-object escape rule, as for a member read through the symbol service.
            ?.let { approximateEscapingLocalType(it, p) }
    } finally {
        guard.remove(p)
    }
}

/**
 * How deep [inferredSameFilePropertyType] may nest before it answers "unknown" instead of recursing.
 *
 * Matches [dev.ide.lang.kotlin.symbols.KotlinSymbolService]'s body-inference cap, which the same chain
 * alternates with, and is measured the same way: 32 still overflowed, 12 did not.
 */
private const val MAX_SAME_FILE_PROPERTY_DEPTH = 12

internal fun KotlinResolver.sameFileType(c: KtClassOrObject): KotlinSymbol {
    val cls = c as? KtClass
    val kind = when {
        cls?.isInterface() == true -> SymbolKind.INTERFACE
        cls?.isEnum() == true -> SymbolKind.ENUM
        cls?.isAnnotation() == true -> SymbolKind.ANNOTATION_TYPE
        else -> SymbolKind.CLASS
    }
    return KotlinSymbol(
        name = c.name ?: "_", kind = kind,
        type = c.fqName?.asString()?.let { service.typeByFqn(it) },
        origin = SOURCE,
        declarationNode = runCatching { parsed.adapt(c) }.getOrNull(),
    )
}


/** A value parameter's name + (resolved) type — for named-argument completion and arg expected-type. */
data class ParamInfo(val name: String, val type: KotlinType?)
