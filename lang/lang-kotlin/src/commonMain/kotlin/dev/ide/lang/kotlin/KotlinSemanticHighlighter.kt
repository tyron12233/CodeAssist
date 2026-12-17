package dev.ide.lang.kotlin

import dev.ide.kotlin.syntax.psi.KtAnnotated
import dev.ide.kotlin.syntax.psi.KtAnnotationEntry
import dev.ide.kotlin.syntax.psi.KtBinaryExpression
import dev.ide.kotlin.syntax.psi.KtBlockExpression
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtCallableReferenceExpression
import dev.ide.kotlin.syntax.psi.KtCatchClause
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtConstructorCalleeExpression
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtDestructuringDeclaration
import dev.ide.kotlin.syntax.psi.KtDestructuringDeclarationEntry
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtEscapeStringTemplateEntry
import dev.ide.kotlin.syntax.psi.KtExpressionWithLabel
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtForExpression
import dev.ide.kotlin.syntax.psi.KtFunction
import dev.ide.kotlin.syntax.psi.KtImportDirective
import dev.ide.kotlin.syntax.psi.KtInstanceExpressionWithLabel
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtObjectDeclaration
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtPropertyAccessor
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtStringTemplateExpression
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtTypeParameter
import dev.ide.kotlin.syntax.psi.KtTypeParameterListOwner
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.kotlin.syntax.psi.KtValueArgumentName
import dev.ide.kotlin.syntax.psi.KtWhenExpression
import dev.ide.kotlin.syntax.psi.getParentOfType
import dev.ide.kotlin.syntax.psi.getStrictParentOfType
import dev.ide.lang.dom.TextRange
import dev.ide.lang.highlight.HighlightKind
import dev.ide.lang.highlight.HighlightModifier
import dev.ide.lang.highlight.SemanticHighlightService
import dev.ide.lang.highlight.SemanticToken
import dev.ide.lang.kotlin.parse.KotlinParsedFile
import dev.ide.lang.kotlin.resolve.*
import dev.ide.lang.kotlin.symbols.KotlinSymbol
import dev.ide.lang.resolve.SymbolKind
import dev.ide.platform.ConcurrentMap
import dev.ide.platform.EngineCancellation
import dev.ide.vfs.VirtualFile
import kotlin.concurrent.Volatile

/**
 * Type-aware Kotlin coloring. One PSI walk over the live parse (the same model
 * [KotlinSourceAnalyzer.semanticDiagnostics] uses), emitting a [SemanticToken] per identifier it can
 * classify CONFIDENTLY off the parse-only symbol model:
 *  - declarations (classes/objects, functions, properties, parameters, type parameters) — exact from PSI;
 *  - call sites resolved to a function — with the Kotlin distinctions the user asked for:
 *    `@Composable` (Android-Studio style), extension, and `suspend`; a call that instead invokes a VALUE of
 *    function type (`block()` in an `inline fun`, a local lambda, a `() -> Unit` property) colors as that value,
 *    so an identifier reads the same where it is called as where it is read;
 *  - local variables / parameters in use, with `var` (mutable) vs `val` (read-only);
 *  - `object` singletons wherever they are NAMED as a value — through their owner (`NavKeys.shoppingListScreen`),
 *    bare after an import, or as a qualifier — not just at their declaration. An object may be named in any case,
 *    so a lowercase one (`data object shoppingListScreen`) is invisible to the lexer's Capitalized-means-type guess;
 *  - destructuring bindings (`val (a, b) = …`, `for ((k, v) in …)`, `{ (a, b) -> }`) at declaration and use;
 *  - type references, separating a type parameter (`T`) from a class;
 *  - import lines — the imported name reads as what it names (a type, a member imported through one, or a
 *    top-level/extension callable, `suspend`/`@Composable`/extension included), not as the lexer's shape guess;
 *  - inside string literals: interpolated variables/expressions (`$name`, `${p.x}` — via the normal walk), plus
 *    the interpolation delimiters (`$`/`${`/`}`) and escape sequences (`\n`, `\uXXXX`) as distinct kinds.
 *
 * Anything it can't resolve cleanly (a member/top-level property read, an unresolved name) is left to the
 * lexical layer — the highlighter never guesses, so it never miscolors. Polls [EngineCancellation] between
 * nodes so completion can preempt the pass; the host retries.
 */
class KotlinSemanticHighlighter(
    private val parsedFor: (VirtualFile) -> KotlinParsedFile?,
    private val resolverFor: (KotlinParsedFile) -> KotlinResolver,
    private val refresh: () -> Unit,
    /** Content stamp of OTHER source files (cross-file deps); a change invalidates the per-declaration cache,
     *  since a reference here can resolve to — and recolor against — a symbol edited in another file. */
    private val externalStampFor: (String) -> Long = { 0L },
) : SemanticHighlightService {

    // Per-top-level-declaration token cache (see [IncrementalDecls]). An edit re-colors only the changed
    // declaration and reuses every other declaration's tokens, re-anchored to its shifted offset — so a
    // keystroke no longer re-resolves the WHOLE file. One instance per analyzer (this cache is its state).
    // [anchored] holds absolute tokens, as of the declaration's start then. Re-anchored only when the declaration
    // moved: every declaration before the edit keeps its offset, and rebuilding its tokens anyway was most of
    // what a keystroke allocated here once resolution was reused.
    private class DeclTokens(
        val facts: IncrementalDecls.Facts,
        @Volatile var anchored: Anchored,
        /** Per-MEMBER tokens for a top-level class/object (relative to each member's own start), so a keystroke
         *  in one method re-colors that method alone instead of the whole class — which, for the common
         *  one-class-per-file shape, was the whole file. Null for any other declaration. */
        val members: List<MemberTokens>? = null,
    )

    /** A declaration's absolute tokens and the start offset they are anchored at, swapped as one. */
    private class Anchored(val tokens: List<SemanticToken>, val base: Int)

    private class MemberTokens(val text: String, val rel: List<SemanticToken>)
    private class Snapshot(
        val imports: IncrementalDecls.Imports,
        val fileText: String,
        val externalStamp: Long,
        val decls: List<DeclTokens>
    )

    private val cache = ConcurrentMap<String, Snapshot>()

    /** Drop [path]'s cached tokens; its next request recomputes them. */
    fun forget(path: String) {
        cache.remove(path)
    }

    /** Drop every file's cached tokens (memory pressure). */
    fun clear() = cache.clear()

    override suspend fun highlight(file: VirtualFile): List<SemanticToken> =
        KotlinPerf.trace("kt.highlight") {
            val parsed = parsedFor(file) ?: return@trace emptyList()
            KotlinPerf.span("refresh") { refresh() } // cross-file freshness: a decl just typed in another open file resolves here
            val resolver = KotlinPerf.span("resolver") { resolverFor(parsed) }
            val ktFile = parsed.ktFile
            val out = ArrayList<SemanticToken>(256)
            // Non-declaration top-level children (package / imports / file annotations) — cheap, recomputed each
            // time. They precede every declaration in a Kotlin file, so emitting them first keeps document order.
            for (child in ktFile.children) if (child !is KtDeclaration) collectInto(
                child,
                resolver,
                out
            )

            val topDecls = ktFile.declarations
            val curImports = IncrementalDecls.importsOf(ktFile)
            val curFileText = ktFile.text
            val externalStamp = externalStampFor(file.path)
            val prev = cache[file.path]?.takeIf { it.externalStamp == externalStamp }
            // Recompute only the declarations this edit can affect (changed ones + dependents of a signature/import
            // change); reuse the rest re-anchored. Same dependency plan the diagnostics pass uses (see IncrementalDecls).
            val plan = KotlinPerf.span("scopeCheck") {
                IncrementalDecls.plan(
                    prev?.decls?.map { it.facts },
                    prev?.imports,
                    prev?.fileText,
                    topDecls,
                    curImports,
                    curFileText
                )
            }
            val recompute: Set<Int>? = (plan as? IncrementalDecls.Plan.Partial)?.recompute
            val fineReuseIndex: Int? = (plan as? IncrementalDecls.Plan.Partial)?.fineReuse
            val newEntries = ArrayList<DeclTokens>(topDecls.size)
            KotlinPerf.span("walk") {
                for ((i, d) in topDecls.withIndex()) {
                    val base = d.textRange.startOffset
                    if (recompute != null && i !in recompute) {
                        val cached =
                            prev!!.decls[i] // unaffected → reuse this declaration's tokens, re-anchored
                        var anchored = cached.anchored
                        if (anchored.base != base) {
                            val delta = base - anchored.base
                            anchored = Anchored(anchored.tokens.map { shift(it, delta) }, base)
                            cached.anchored = anchored
                        }
                        out += anchored.tokens
                        newEntries += cached
                    } else if (d is KtClassOrObject && d.declarations.isNotEmpty()) {
                        // A class re-colors member by member. Its unchanged members are reused ONLY when this
                        // is the single body-only change ([fineReuseIndex]); a dependent's members have
                        // unchanged text but a changed resolution context, so they must re-resolve.
                        val prevMembers =
                            if (fineReuseIndex == i) prev?.decls?.getOrNull(i)?.members else null
                        val (abs, members) = collectClass(d, prevMembers, resolver)
                        out += abs
                        newEntries += DeclTokens(
                            IncrementalDecls.factsOf(d),
                            Anchored(abs, base),
                            members = members,
                        )
                    } else {
                        val abs = ArrayList<SemanticToken>()
                        collectInto(d, resolver, abs)
                        out += abs
                        newEntries += DeclTokens(IncrementalDecls.factsOf(d), Anchored(abs, base))
                    }
                }
            }
            cache[file.path] = Snapshot(curImports, curFileText, externalStamp, newEntries)
            return@trace out
        }

    /**
     * Color one top-level class/object, reusing the tokens of unchanged MEMBERS. Returns the class's tokens
     * (absolute offsets) plus the per-member cache. The frame — the class node, its modifiers, type parameters,
     * primary constructor, supertype list and the class-body braces — is re-colored every time (it is small and
     * carries the signature the edit may have touched); each member is reused when its text is byte-identical.
     * Frame + members is exactly the subtree walk it replaces, since [collectInto]'s `stopAt` prunes precisely
     * the member subtrees that are then walked individually.
     */
    private fun collectClass(
        cls: KtClassOrObject,
        prevMembers: List<MemberTokens>?,
        resolver: KotlinResolver,
    ): Pair<List<SemanticToken>, List<MemberTokens>> {
        val members = cls.declarations
        val out = ArrayList<SemanticToken>(128)
        collectInto(cls, resolver, out, stopAt = members.toHashSet())
        val aligned = prevMembers != null && prevMembers.size == members.size
        val newMembers = ArrayList<MemberTokens>(members.size)
        for ((i, m) in members.withIndex()) {
            val mBase = m.textRange.startOffset
            val text = m.text
            val prevM = if (aligned) prevMembers[i] else null
            if (prevM != null && prevM.text == text) {
                prevM.rel.forEach { out += shift(it, mBase) }
                newMembers += prevM
            } else {
                val abs = ArrayList<SemanticToken>()
                collectInto(m, resolver, abs)
                out += abs
                newMembers += MemberTokens(text, abs.map { shift(it, -mBase) })
            }
        }
        return out to newMembers
    }

    /** Shift a token's range by [delta] (relative⇄absolute re-anchoring; [SemanticToken] has no copy()). */
    private fun shift(t: SemanticToken, delta: Int): SemanticToken =
        SemanticToken(TextRange(t.range.start + delta, t.range.end + delta), t.kind, t.modifiers)

    /** Walk [root]'s subtree depth-first, emitting a [SemanticToken] per classifiable identifier into [out] —
     *  the same classification the whole-file pass used, now scoped to a subtree so it runs per declaration.
     *  [stopAt] prunes the subtrees the caller colors separately (a class's members), exactly as the diagnostic
     *  driver's own `stopAt` does, so the union of frame + parts is identical to one whole-subtree walk. */
    private fun collectInto(
        root: KtElement,
        resolver: KotlinResolver,
        out: MutableList<SemanticToken>,
        stopAt: Set<KtElement> = emptySet(),
    ) {
        var seen = 0
        fun emit(
            range: dev.ide.kotlin.syntax.psi.TextRange?,
            kind: HighlightKind,
            mods: Set<HighlightModifier> = emptySet()
        ) {
            if (range == null) return
            out += SemanticToken(TextRange(range.startOffset, range.endOffset), kind, mods)
        }

        fun walk(psi: KtElement) {
            if (psi in stopAt) return
            if (seen++ % 64 == 0) EngineCancellation.checkCanceled()
            when (psi) {
                is KtObjectDeclaration ->
                    emit(
                        psi.nameIdentifier?.textRange,
                        HighlightKind.OBJECT,
                        setOf(HighlightModifier.DECLARATION)
                    )

                is KtClass ->
                    emit(
                        psi.nameIdentifier?.textRange,
                        classKind(psi),
                        setOf(HighlightModifier.DECLARATION)
                    )

                is KtNamedFunction ->
                    emit(
                        psi.nameIdentifier?.textRange, HighlightKind.FUNCTION,
                        declMods(HighlightModifier.DECLARATION) + functionMods(psi) + extensionIf(
                            psi.receiverTypeReference != null
                        )
                    )

                is KtProperty -> {
                    // A when-subject `val` (`when (val x = …)`) is a KtProperty whose parent is the
                    // KtWhenExpression, not a block — it is still a local binding, not a class property.
                    val local = psi.parent is KtBlockExpression || psi.parent is KtWhenExpression
                    val const = psi.hasModifier(KtTokens.CONST_KEYWORD)
                    val depr =
                        if (isDeprecatedDecl(psi)) setOf(HighlightModifier.DEPRECATED) else emptySet()
                    emit(
                        psi.nameIdentifier?.textRange,
                        when {
                            // `const val` — a compile-time constant
                            const -> HighlightKind.CONSTANT
                            local -> HighlightKind.LOCAL_VARIABLE
                            else -> HighlightKind.PROPERTY
                        },
                        declMods(HighlightModifier.DECLARATION) + mutability(psi.isVar) + extensionIf(
                            psi.receiverTypeReference != null
                        ) + depr
                    )
                }

                // A property accessor's `get`/`set` keyword (`var x = 1` then `    private set`). The lexer
                // colors the visibility modifier (`private`) but leaves the accessor keyword itself uncolored;
                // emit it as a keyword so `get`/`set` read like keywords (semantic wins over lexical on overlap).
                is KtPropertyAccessor ->
                    emit(psi.namePlaceholder.textRange, HighlightKind.KEYWORD)

                // A primary-constructor `val`/`var` parameter IS a member property (`data class`/`value class`/
                // regular class) — color it like a property (matching its uses `p.name` and IntelliJ), not a
                // plain parameter. A plain parameter (no `val`/`var`) stays a parameter.
                is KtParameter ->
                    if (psi.hasValOrVar()) emit(
                        psi.nameIdentifier?.textRange, HighlightKind.PROPERTY,
                        declMods(HighlightModifier.DECLARATION) + mutability(psi.isMutable)
                    ) else emit(
                        psi.nameIdentifier?.textRange, HighlightKind.PARAMETER,
                        declMods(HighlightModifier.DECLARATION) + paramMutability(psi)
                    )

                // A destructuring entry `val (a, b) = …` / `for ((k, v) in …)` / `{ (a, b) -> }` — each name is a
                // local binding (never a class member, so always LOCAL_VARIABLE), read-only unless the `var` form.
                is KtDestructuringDeclarationEntry ->
                    emit(
                        psi.nameIdentifier?.textRange,
                        HighlightKind.LOCAL_VARIABLE,
                        declMods(HighlightModifier.DECLARATION) + mutability(psi.isVar)
                    )

                is KtTypeParameter ->
                    emit(
                        psi.nameIdentifier?.textRange,
                        HighlightKind.TYPE_PARAMETER,
                        setOf(HighlightModifier.DECLARATION)
                    )

                // The `@` of an annotation usage (`@Composable`, `@field:Foo`). The annotation NAME is colored
                // by classifyTypeRef when the walk descends into the entry; adding just the `@` here (the entry's
                // range starts at it) makes the whole `@Foo` read as one annotation unit.
                is KtAnnotationEntry -> {
                    val at = psi.textRange.startOffset
                    emit(dev.ide.kotlin.syntax.psi.TextRange(at, at + 1), HighlightKind.ANNOTATION)
                    if (psi.shortName?.asString() == "Query") classifyRoomQuery(psi, ::emit)
                }

                // `this` / `super` (optionally labeled, `this@Outer`): color the keyword itself so it reads as a
                // keyword even inside a string template (`"$this"` / `"${this}"`), where the lexer colored the
                // whole literal as a string and left the `this` uncolored. The label (if any) is colored too.
                // More specific than the generic KtExpressionWithLabel branch below, so it must precede it.
                is KtInstanceExpressionWithLabel -> {
                    emit(psi.instanceReference.textRange, HighlightKind.KEYWORD)
                    psi.getTargetLabel()?.let { emit(it.textRange, HighlightKind.LABEL) }
                }

                // A Kotlin label: a definition (`loop@ for …`), a jump target (`break@loop`, `continue@loop`,
                // `return@loop`). All share KtExpressionWithLabel; we color its target-label token. Unlabeled
                // `return`/… have a null target → no token. (`this`/`super` handled by the branch above.)
                is KtExpressionWithLabel ->
                    emit(psi.getTargetLabel()?.textRange, HighlightKind.LABEL)

                // The three resolution-heavy categories get their own [KotlinPerf] bucket so a slow-highlight
                // trace pins the cost on call-callee resolution vs infix resolution vs member/name inference.
                is KtCallExpression -> KotlinPerf.span("hl.call") {
                    classifyCall(
                        psi,
                        resolver,
                        ::emit
                    )
                }

                is KtBinaryExpression -> KotlinPerf.span("hl.infix") {
                    classifyInfix(
                        psi,
                        resolver,
                        ::emit
                    )
                }
                // A named-argument label (`foo(name = x)`) is a parameter reference — color it like a parameter.
                is KtValueArgumentName -> emit(
                    psi.referenceExpression.textRange,
                    HighlightKind.PARAMETER,
                    emptySet()
                )

                is KtUserType -> classifyTypeRef(psi, ::emit)
                is KtNameReferenceExpression -> KotlinPerf.span("hl.ref") {
                    classifyReference(
                        psi,
                        resolver,
                        ::emit
                    )
                }

                is KtStringTemplateExpression -> classifyStringTemplate(psi, ::emit)
                // An import line. The lexical layer can only guess by shape — a Capitalized leaf reads as a
                // type, a callable leaf (`import kotlinx.coroutines.withContext`) stays uncolored — so classify
                // the imported name off the symbol model. This OWNS its subtree (no descent): the qualifier
                // segments are package names, which the generic reference path would try (and fail) to resolve.
                is KtImportDirective -> {
                    KotlinPerf.span("hl.import") { classifyImport(psi, resolver, ::emit) }
                    return
                }

                else -> {}
            }
            var c = psi.firstChild
            while (c != null) {
                walk(c); c = c.nextSibling
            }
        }
        walk(root)
    }

    /** Color a string literal's non-literal parts: escape sequences (`\n`, `\$`, `\uXXXX`) and the interpolation
     *  delimiters (`$` of `$name`, `${`/`}` of `${expr}`). Every Kotlin string is a template expression, so this
     *  also covers escapes in plain strings. The interpolated EXPRESSION itself (`name`, `p.x`) is a normal PSI
     *  subtree the main walk descends into and classifies — so we emit only the delimiters here, never the value. */
    /**
     * The SQL inside a Room `@Query("...")`: its keywords as keywords and its `:name` bind variables as
     * parameters, so the query reads as code rather than as one flat string. Only for a literal with no
     * escapes or templates, where an offset in the text is an offset in the source.
     */
    private fun classifyRoomQuery(
        entry: KtAnnotationEntry,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit,
    ) {
        val template = entry.valueArguments.singleOrNull()?.getArgumentExpression() as? KtStringTemplateExpression ?: return
        if (template.entries.any { it !is dev.ide.kotlin.syntax.psi.KtLiteralStringTemplateEntry }) return
        val source = template.text
        val quote = if (source.startsWith("\"\"\"")) 3 else 1
        if (source.length < quote * 2) return
        val sql = source.substring(quote, source.length - quote)
        val base = template.textRange.startOffset + quote
        for (keyword in dev.ide.lang.resolve.RoomQueries.keywordRanges(sql)) {
            emit(dev.ide.kotlin.syntax.psi.TextRange(base + keyword.first, base + keyword.last + 1), HighlightKind.KEYWORD, emptySet())
        }
        for (bind in dev.ide.lang.resolve.RoomQueries.bindVariableRanges(sql)) {
            emit(dev.ide.kotlin.syntax.psi.TextRange(base + bind.first, base + bind.last + 1), HighlightKind.PARAMETER, emptySet())
        }
    }

    private fun classifyStringTemplate(
        psi: KtStringTemplateExpression,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit
    ) {
        for (entry in psi.entries) {
            if (entry is KtEscapeStringTemplateEntry) {
                emit(entry.textRange, HighlightKind.STRING_ESCAPE, emptySet())
                continue
            }
            // A `$name` / `${…}` entry: color just its delimiter leaf tokens (identified by element type, so an
            // unclosed `${` while typing simply has no end token to color — never a stray brace). A literal-text
            // entry has none of these tokens, so nothing is emitted for it (the lexical string color shows through).
            var child = entry.firstChild
            while (child != null) {
                when (child.elementType) {
                    KtTokens.SHORT_TEMPLATE_ENTRY_START,
                    KtTokens.LONG_TEMPLATE_ENTRY_START,
                    KtTokens.LONG_TEMPLATE_ENTRY_END ->
                        emit(child.textRange, HighlightKind.STRING_TEMPLATE_ENTRY, emptySet())

                    in KtTokens.KEYWORDS -> {
                        emit(child.textRange, HighlightKind.KEYWORD, emptySet())
                    }

                    else -> {}
                }
                child = child.nextSibling
            }
        }
    }

    /**
     * Color an import's imported NAME (and its `as` alias) for what it actually names: a type, a member
     * imported through one (`java.lang.Math.max`, `Foo.Companion.TAG`, an enum entry), or a package-level
     * callable (`kotlinx.coroutines.withContext` → a `suspend` function; `androidx.lifecycle.viewModelScope`
     * → an extension property). A star import's leaf is a package, and a name the model can't resolve is left
     * to the lexical layer — so an unresolvable import simply stays as the lexer drew it.
     */
    private fun classifyImport(
        imp: KtImportDirective,
        resolver: KotlinResolver,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit
    ) {
        if (imp.isAllUnder) return // `import pkg.*` — the last segment is a package, not a name
        val leafRef = when (val ref = imp.importedReference) {
            is KtQualifiedExpression -> ref.selectorExpression as? KtNameReferenceExpression
            is KtNameReferenceExpression -> ref
            else -> null
        } ?: return
        val fqn = imp.importedFqName?.asString()?.takeIf { '.' in it } ?: return
        val (kind, mods) = importedClassification(fqn, resolver) ?: return
        emit(leafRef.textRange, kind, mods)
        // `import a.b.c as d` — the alias denotes the same thing, so it reads the same.
        imp.alias?.nameIdentifier?.let { emit(it.textRange, kind, mods) }
    }

    /** What an import's fully-qualified [fqn] names, or null when the parse-only model can't tell. The probe
     *  order follows Kotlin naming convention — a lowercase leaf is looked up as a CALLABLE first, a
     *  Capitalized one as a TYPE — so the common case costs one lookup family, not all three. */
    private fun importedClassification(
        fqn: String,
        resolver: KotlinResolver
    ): Pair<HighlightKind, Set<HighlightModifier>>? {
        val leaf = fqn.substringAfterLast('.')
        val owner = fqn.substringBeforeLast('.', "")
        if (leaf.isEmpty() || owner.isEmpty()) return null
        val callableFirst = leaf.firstOrNull()?.isLowerCase() == true
        if (callableFirst) packageCallable(owner, leaf, resolver)?.let { return it }
        // An imported `object` reads as an object, not a class — `import nav.NavKeys.shoppingListScreen` names
        // the singleton, and the use sites it puts in scope are colored that way too.
        if (resolver.service.typeFqnKnown(fqn))
            return (if (resolver.service.isObject(fqn)) HighlightKind.OBJECT else HighlightKind.CLASS) to emptySet()
        // A member imported THROUGH a type: an object/companion member, a Java static (`java.lang.Math.max`),
        // an enum entry (`java.time.DayOfWeek.MONDAY`). The LONGEST type prefix owns the leaf.
        var prefix = owner
        while (prefix.isNotEmpty()) {
            if (resolver.service.typeFqnKnown(prefix)) {
                if (leaf in resolver.enumConstantNames(prefix)) return HighlightKind.ENUM_CONSTANT to emptySet()
                return resolver.staticMemberNamed(prefix, leaf)?.let(::symbolClassification)
            }
            prefix = prefix.substringBeforeLast('.', "")
        }
        return if (callableFirst) null else packageCallable(owner, leaf, resolver)
    }

    /** The classification of a top-level / extension callable [name] declared in package [owner], or null. */
    private fun packageCallable(
        owner: String,
        name: String,
        resolver: KotlinResolver
    ): Pair<HighlightKind, Set<HighlightModifier>>? =
        resolver.service.packageCallables(owner, name).firstOrNull()?.let(::symbolClassification)

    /** A resolved symbol's highlight kind + its orthogonal facts (composable / extension / suspend / deprecated). */
    private fun symbolClassification(sym: KotlinSymbol): Pair<HighlightKind, Set<HighlightModifier>> {
        val mods = HashSet<HighlightModifier>(4)
        if (sym.isComposable) mods += HighlightModifier.COMPOSABLE
        if (sym.isExtension) mods += HighlightModifier.EXTENSION
        if (sym.isSuspend) mods += HighlightModifier.SUSPEND
        if (sym.isDeprecated) mods += HighlightModifier.DEPRECATED
        val kind = when (sym.kind) {
            SymbolKind.METHOD -> HighlightKind.FUNCTION
            SymbolKind.ENUM_CONSTANT -> HighlightKind.ENUM_CONSTANT
            SymbolKind.CLASS -> HighlightKind.CLASS
            else -> HighlightKind.PROPERTY
        }
        return kind to mods
    }

    private fun classKind(c: KtClass): HighlightKind = when {
        c.isInterface() -> HighlightKind.INTERFACE
        c.isEnum() -> HighlightKind.ENUM
        c.isAnnotation() -> HighlightKind.ANNOTATION
        else -> HighlightKind.CLASS
    }

    private fun functionMods(fn: KtNamedFunction): Set<HighlightModifier> {
        val m = HashSet<HighlightModifier>(3)
        if (fn.annotationEntries.any { it.shortName?.asString() == "Composable" }) m += HighlightModifier.COMPOSABLE
        if (fn.hasModifier(KtTokens.SUSPEND_KEYWORD)) m += HighlightModifier.SUSPEND
        if (isDeprecatedDecl(fn)) m += HighlightModifier.DEPRECATED
        return m
    }

    /** A declaration carrying `@Deprecated` (by annotation simple name) — its own name renders struck through. */
    private fun isDeprecatedDecl(d: KtAnnotated): Boolean =
        d.annotationEntries.any { it.shortName?.asString() == "Deprecated" }

    private fun declMods(vararg m: HighlightModifier): Set<HighlightModifier> = m.toSet()
    private fun extensionIf(b: Boolean): Set<HighlightModifier> =
        if (b) setOf(HighlightModifier.EXTENSION) else emptySet()

    private fun mutability(isVar: Boolean): Set<HighlightModifier> =
        setOf(if (isVar) HighlightModifier.MUTABLE else HighlightModifier.READONLY)

    /** A primary-constructor `val`/`var` property param is read-only/mutable; a plain param is neither. */
    private fun paramMutability(p: KtParameter): Set<HighlightModifier> = when {
        p.hasValOrVar() && p.isMutable -> setOf(HighlightModifier.MUTABLE)
        p.hasValOrVar() -> setOf(HighlightModifier.READONLY)
        else -> emptySet()
    }

    /** Classify a call's callee: a resolved function (+ composable/extension/suspend), or a capitalized
     *  constructor invocation. The callee is also a name reference, so [classifyReference] skips call callees. */
    private fun classifyCall(
        call: KtCallExpression,
        resolver: KotlinResolver,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit
    ) {
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return
        val sym = resolver.calleeFunctionOf(call)
        if (sym != null) {
            val mods = HashSet<HighlightModifier>(4)
            if (sym.isComposable) mods += HighlightModifier.COMPOSABLE
            if (sym.isExtension) mods += HighlightModifier.EXTENSION
            if (sym.isSuspend) mods += HighlightModifier.SUSPEND
            if (sym.isDeprecated) mods += HighlightModifier.DEPRECATED
            emit(callee.textRange, HighlightKind.METHOD, mods)
            return
        }

        // No function resolved — but a call needn't name one: a VALUE of function type is invoked through the
        // `invoke` convention (`block()` inside an `inline fun`, a local `val f = { … }`, a `val cb: () -> Unit`
        // member). Kotlin resolves those against the value in scope, which is also why a local/parameter SHADOWS
        // a same-named function here, so the value reading is tried before the constructor guess below. Without
        // it the identifier was colored where it is READ (`h(f)`, `f.invoke()`) and left to the lexer where it is
        // CALLED (`f()`) — the same name, two colors, in one function body.
        if (classifyValueRead(callee, resolver, emit)) return

        // A capitalized callee that names no value is a constructor / object invoke (`Foo(...)`, `Color(...)`).
        if (callee.getReferencedName().firstOrNull()?.isUpperCase() == true) {
            emit(callee.textRange, HighlightKind.CONSTRUCTOR, emptySet())
        }
    }

    /** An infix call (`a combine b`, `0 until n`): color the operator identifier as the resolved function, with
     *  its extension/suspend/composable facts. Operator-token binaries (`+`, `<`) are left to the lexical layer. */
    private fun classifyInfix(
        e: KtBinaryExpression,
        resolver: KotlinResolver,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit
    ) {
        if (e.operationToken != KtTokens.IDENTIFIER) return
        val sym = resolver.resolveInfixFunction(e) ?: return
        val mods = HashSet<HighlightModifier>(3)
        if (sym.isComposable) mods += HighlightModifier.COMPOSABLE
        if (sym.isExtension) mods += HighlightModifier.EXTENSION
        if (sym.isSuspend) mods += HighlightModifier.SUSPEND
        emit(e.operationReference.textRange, HighlightKind.METHOD, mods)
    }

    /** A type-position name: an annotation usage (`@Foo`), an in-scope type parameter (`T`), or a class. Only
     *  the LEAF of a qualified type (`a.b.C` → `C`) is colored; the qualifier segments (packages/owners) are
     *  KtUserType children visited separately and skipped here, so a package name isn't miscolored as a class. */
    private fun classifyTypeRef(
        userType: KtUserType,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit
    ) {
        // a qualifier segment of an enclosing type
        if (userType.parent is KtUserType) return
        val ref = userType.referenceExpression ?: return
        val name = ref.getReferencedName()
        val kind = when {
            isAnnotationName(userType) -> HighlightKind.ANNOTATION
            isTypeParameterInScope(userType, name) -> HighlightKind.TYPE_PARAMETER
            else -> HighlightKind.CLASS
        }
        emit(ref.textRange, kind, emptySet())
    }

    /** Whether [userType] is the type of an annotation entry (`@Foo`, `@pkg.Foo`) — i.e. it sits under the
     *  annotation's constructor callee, not in an annotation argument (`@Foo(Bar::class)` keeps `Bar` a class). */
    private fun isAnnotationName(userType: KtUserType): Boolean =
        userType.getStrictParentOfType<KtConstructorCalleeExpression>()?.parent is KtAnnotationEntry

    /** A bare/member reference in value position: locals & parameters (with var/val) from the PSI scope, and now
     *  resolved member reads (`obj.prop`, `Color.RED`, `point.x`) colored as property / field / enum-constant.
     *  Call callees, named-arg labels, type refs, this/super are handled elsewhere. */
    private fun classifyReference(
        ref: KtNameReferenceExpression,
        resolver: KotlinResolver,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit
    ) {
        val parent = ref.parent
        if (parent is KtCallExpression && parent.calleeExpression === ref) return // a call callee (classifyCall)
        if (parent is KtUserType || parent is KtValueArgumentName) return
        if (parent is KtInstanceExpressionWithLabel) return // this/super
        if (parent is KtQualifiedExpression && parent.selectorExpression === ref) {
            classifyMemberSelector(ref, parent, resolver, emit); return
        }
        // A callable reference `Person::age` / `String::length` / `::topFun`: color the referenced callable
        // (`age`) like a property/method; a type-denoting receiver (`Person`) reads as a class. An instance
        // receiver (`instance::foo`) falls through to the local/parameter coloring below.
        if (parent is KtCallableReferenceExpression) {
            if (parent.callableReference === ref) {
                classifyCallableRef(ref, parent, resolver, emit); return
            }
            if (parent.receiverExpression === ref && resolver.typeDenotationFqn(ref) != null) {
                emit(ref.textRange, HighlightKind.CLASS, emptySet()); return
            }
        }
        classifyValueRead(ref, resolver, emit)
    }

    /**
     * Color [ref] for the VALUE it names — a local, a parameter, a destructuring entry, `it`, a member read
     * through an implicit receiver, an enclosing-class / same-file top-level property, or an `object`
     * singleton. Returns whether a token was emitted (false = nothing here names a value, so the caller may
     * try another reading, and an unresolved name is left to the lexical layer).
     *
     * Shared by the plain read path ([classifyReference]) and the CALL path ([classifyCall]): a value of
     * function type is invoked through the `invoke` convention (`block()` inside an `inline fun`, a local
     * `val f = { … }`, a `val cb: () -> Unit` member), which resolves to no function symbol — so the call
     * path would otherwise emit nothing and leave the name to the lexer, coloring the very same identifier
     * differently where it is CALLED than where it is read.
     */
    private fun classifyValueRead(
        ref: KtNameReferenceExpression,
        resolver: KotlinResolver,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit
    ): Boolean {
        val name = ref.getReferencedName()
        if (name.isEmpty()) return false
        val offset = ref.textRange.startOffset
        when (val decl = localOrParamDecl(name, offset, ref)) {
            is KtParameter -> {
                emit(ref.textRange, HighlightKind.PARAMETER, paramMutability(decl)); return true
            }

            is KtProperty -> {
                emit(ref.textRange, HighlightKind.LOCAL_VARIABLE, mutability(decl.isVar)); return true
            }

            is KtDestructuringDeclarationEntry -> {
                emit(ref.textRange, HighlightKind.LOCAL_VARIABLE, mutability(decl.isVar)); return true
            }
        }
        // The implicit lambda parameter `it` (`x.let { it }`, `x.also { it }`) is synthetic — no `KtParameter`,
        // so the PSI scan above misses it. The resolver synthesizes it ONLY when an enclosing no-arg lambda fills
        // a single-value-parameter functional type, so gating on that is sound (it's never a stray `it`). Immutable.
        if (name == "it" && resolver.localsAt(offset, "it")
                .any { it.kind == SymbolKind.PARAMETER }
        ) {
            emit(ref.textRange, HighlightKind.PARAMETER, setOf(HighlightModifier.READONLY)); return true
        }
        // `field` inside a property accessor is the backing-field soft keyword (`get() = field`, `set(v) { field
        // = v }`). No real local/param named `field` shadowed it above, so color it as a keyword.
        if (name == "field" && ref.getStrictParentOfType<KtPropertyAccessor>() != null) {
            emit(ref.textRange, HighlightKind.KEYWORD, emptySet()); return true
        }
        // A bare member read resolved through an implicit receiver — the `this` of an `apply`/`with`/`run` block,
        // an enclosing extension receiver, or the enclosing class (`p.apply { x }`). Colored like the qualified
        // form (`p.x`) would be in [classifyMemberSelector]; a method ref without a call is left to the lexer.
        val member = resolver.implicitReceiverMember(name, offset)
        if (member != null) {
            when (member.kind) {
                SymbolKind.FIELD -> emit(
                    ref.textRange,
                    HighlightKind.PROPERTY,
                    deprecationMods(member)
                )

                SymbolKind.ENUM_CONSTANT -> emit(
                    ref.textRange,
                    HighlightKind.ENUM_CONSTANT,
                    deprecationMods(member)
                )

                // a member / top-level / unresolved name → leave to the lexical layer
                else -> return false
            }
            return true
        }
        // Fallback (pure PSI): a bare read of an ENCLOSING-CLASS member property through the implicit `this`
        // (`nickname = _nickname` inside an `init` block). The resolver's implicit-receiver lookup can miss this
        // where a receiver scope isn't set up (an init block) or before the index is ready; a syntactic match
        // against the enclosing class's declared members colors it regardless. Runs AFTER the resolver lookup so
        // a nearer `apply`/`with` receiver member still wins.
        enclosingClassMemberProperty(name, ref)?.let { isVar ->
            emit(ref.textRange, HighlightKind.PROPERTY, mutability(isVar)); return true
        }
        // A bare read of a SAME-FILE TOP-LEVEL property — the Compose ImageVector backing-property pattern, where
        // `val edit`'s getter reads/writes a `private var _edit` declared BELOW it. Top-level declarations are
        // order-independent (unlike a local, which [localOrParamDecl] matches only before the offset), so this
        // matches regardless of declaration order. Runs last, so a nearer local / receiver / class member wins.
        topLevelPropertyInFile(name, ref)?.let { isVar ->
            emit(ref.textRange, HighlightKind.PROPERTY, mutability(isVar)); return true
        }
        // A bare reference to an `object` singleton — an imported one (`import nav.NavKeys.shoppingListScreen`),
        // a nested one named from inside its owner, a local `object`. It denotes the INSTANCE, so none of the
        // value lookups above resolve it; a lowercase-named one (`data object shoppingListScreen`) is invisible
        // to the lexer's Capitalized-means-type guess too, which is why it read as plain text.
        if (resolver.objectDenotationFqn(name, offset) != null) {
            emit(ref.textRange, HighlightKind.OBJECT, emptySet()); return true
        }
        return false
    }

    /** Whether [name] is a SAME-FILE top-level property (order-independent), returning its mutability (`var` →
     *  true), or null if none. Pure PSI: colors a same-file top-level property read that the local / implicit-
     *  receiver / enclosing-class lookups don't cover (e.g. a `_edit` backing property used above its own decl). */
    private fun topLevelPropertyInFile(name: String, from: KtElement): Boolean? =
        (from.containingFile as? KtFile)?.declarations
            ?.filterIsInstance<KtProperty>()
            ?.firstOrNull { it.name == name }?.isVar

    /** Whether [name] is a property of an enclosing class — a member `val`/`var`, a `val`/`var` primary-
     *  constructor param, or a property of an enclosing class's COMPANION object (companion members are bare-
     *  accessible inside the class) — returning its mutability (`var` → true), or null if none. Pure PSI: colors
     *  an enclosing-class / companion member read even where the resolver's implicit-receiver lookup can't. */
    private fun enclosingClassMemberProperty(name: String, from: KtElement): Boolean? {
        var cls = from.getStrictParentOfType<KtClassOrObject>()
        while (cls != null) {
            cls.body?.declarations?.filterIsInstance<KtProperty>()
                ?.firstOrNull { it.name == name }?.let { return it.isVar }
            (cls as? KtClass)?.primaryConstructorParameters
                ?.firstOrNull { it.hasValOrVar() && it.name == name }?.let { return it.isMutable }
            // A companion object's members are accessible bare from the enclosing class (`rainbowColors` inside
            // a member fun refers to the companion's `val rainbowColors`).
            for (comp in cls.companionObjects) {
                comp.body?.declarations?.filterIsInstance<KtProperty>()
                    ?.firstOrNull { it.name == name }?.let { return it.isVar }
            }
            cls = cls.getStrictParentOfType<KtClassOrObject>()
        }
        return null
    }

    /** A callable reference's referenced callable (`Person::age`, `String::length`, `::topFun`): colored as a
     *  method (function) or property/enum-constant when it resolves off the receiver type or top-level scope.
     *  Left to the lexer when the parse-only model can't resolve it. */
    private fun classifyCallableRef(
        ref: KtNameReferenceExpression,
        cr: KtCallableReferenceExpression,
        resolver: KotlinResolver,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit
    ) {
        val sym = resolver.callableReferenceTarget(cr) ?: return
        when (sym.kind) {
            SymbolKind.METHOD -> {
                val mods = HashSet<HighlightModifier>(4)
                if (sym.isComposable) mods += HighlightModifier.COMPOSABLE
                if (sym.isExtension) mods += HighlightModifier.EXTENSION
                if (sym.isSuspend) mods += HighlightModifier.SUSPEND
                if (sym.isDeprecated) mods += HighlightModifier.DEPRECATED
                emit(ref.textRange, HighlightKind.METHOD, mods)
            }

            SymbolKind.FIELD -> emit(ref.textRange, HighlightKind.PROPERTY, deprecationMods(sym))
            SymbolKind.ENUM_CONSTANT -> emit(
                ref.textRange,
                HighlightKind.ENUM_CONSTANT,
                deprecationMods(sym)
            )

            else -> {}
        }
    }

    /** A member read `receiver.name` (not a call) resolved off the receiver type: an enum constant, else a
     *  property/field. A type/static receiver (`Color.RED`, `Companion.X`) and an instance receiver
     *  (`point.x`) are both handled; an unresolvable receiver/member is left to the lexical layer. */
    private fun classifyMemberSelector(
        ref: KtNameReferenceExpression,
        q: KtQualifiedExpression,
        resolver: KotlinResolver,
        emit: (dev.ide.kotlin.syntax.psi.TextRange?, HighlightKind, Set<HighlightModifier>) -> Unit
    ) {
        val name = ref.getReferencedName()
        if (name.isEmpty()) return
        val receiver = q.receiverExpression
        val typeFqn = resolver.typeDenotationFqn(receiver)
        val ownerFqn: String
        val member = if (typeFqn != null) {
            if (resolver.enumConstantNames(typeFqn).contains(name)) {
                emit(ref.textRange, HighlightKind.ENUM_CONSTANT, emptySet()); return
            }
            ownerFqn = typeFqn
            resolver.staticMemberNamed(typeFqn, name)
        } else {
            val inferred = resolver.inferType(receiver) ?: return
            // A bare type-parameter receiver (`t.member` where `t: T`, `<T : Bound>`) highlights its members
            // against the parameter's upper bound — whether or not the inferred `T` is MARKED (a class field's
            // `T` is, a function parameter's isn't). Resolve the bound first, then skip a LEAKED (not-in-scope)
            // type parameter, whose concrete members can't be known.
            val recvType =
                resolver.receiverForMembers(inferred, receiver.textRange.startOffset) ?: return
            if (recvType.isTypeParameter) return
            ownerFqn = recvType.qualifiedName
            resolver.instanceMemberNamed(recvType, name)
        } ?: run {
            // Not a member at all: a NESTED `object` named through its owner (`NavKeys.shoppingListScreen`).
            // It denotes the singleton INSTANCE, so no member lookup finds it — and since an object may be
            // named in any case, a lowercase one (`data object shoppingListScreen`) would otherwise be left
            // to the lexer, which colors only Capitalized names.
            if (resolver.service.isObject("$ownerFqn.$name"))
                emit(ref.textRange, HighlightKind.OBJECT, emptySet())
            return
        }
        // A property/field read (a method ref without a call is rare; leave it to the lexical layer).
        if (member.kind == SymbolKind.FIELD || member.kind == SymbolKind.ENUM_CONSTANT) {
            val kind =
                if (member.kind == SymbolKind.ENUM_CONSTANT) HighlightKind.ENUM_CONSTANT else HighlightKind.PROPERTY
            emit(ref.textRange, kind, deprecationMods(member))
        }
    }

    /** The DEPRECATED modifier when [sym] is `@Deprecated` (UI renders strikethrough), else nothing. */
    private fun deprecationMods(sym: KotlinSymbol): Set<HighlightModifier> =
        if (sym.isDeprecated) setOf(HighlightModifier.DEPRECATED) else emptySet()

    /** The nearest local property / parameter named [name] declared before [offset], or null if it resolves
     *  to a class member / top level (the walk stops at the enclosing class). Mirrors the analyzer's lookup. */
    private fun localOrParamDecl(name: String, offset: Int, from: KtElement): KtElement? {
        var node: KtElement? = from.parent
        while (node != null) {
            when (node) {
                is KtBlockExpression ->
                    for (st in node.statements) {
                        if (st is KtProperty && st.name == name && st.textRange.endOffset <= offset) return st
                        // `val (a, b) = …` — a destructuring statement binds each of its entries as a local.
                        if (st is KtDestructuringDeclaration && st.textRange.endOffset <= offset)
                            st.entries.firstOrNull { it.name == name }?.let { return it }
                    }

                is KtFunction -> {
                    node.valueParameters.firstOrNull { it.name == name }?.let { return it }
                    // A lambda destructuring param `{ (a, b) -> }` — the entries live on the parameter.
                    node.valueParameters.forEach { p ->
                        p.destructuringDeclaration?.entries?.firstOrNull { it.name == name }
                            ?.let { return it }
                    }
                }

                // A property accessor's value parameter (`set(value) { field = value }`) — the setter's `value`.
                // A `KtPropertyAccessor` is NOT a `KtFunction`, so it needs its own branch.
                is KtPropertyAccessor ->
                    node.valueParameters.firstOrNull { it.name == name }?.let { return it }

                is KtForExpression -> {
                    node.loopParameter?.takeIf { it.name == name }?.let { return it }
                    // `for ((k, v) in …)` — the loop parameter is itself a destructuring.
                    node.destructuringDeclaration?.entries?.firstOrNull { it.name == name }
                        ?.let { return it }
                }

                is KtCatchClause -> node.catchParameter?.takeIf { it.name == name }
                    ?.let { return it }

                // A when-subject variable (`when (val x = …) { … }`) is in scope across every branch. It lives on
                // the KtWhenExpression, not as a block statement, so the KtBlockExpression branch never sees it.
                // The offset guard keeps a self-reference inside its own initializer from binding to it.
                is KtWhenExpression ->
                    node.subjectVariable?.takeIf { it.name == name && it.textRange.endOffset <= offset }
                        ?.let { return it }

                is KtClassOrObject -> {
                    // Plain (non-val/var) primary-constructor params are visible in init blocks / property
                    // initializers — resolve them here (a val/var param IS a member property, colored via the
                    // implicit-receiver path, so it is intentionally left to that path).
                    (node as? KtClass)?.primaryConstructor?.valueParameters
                        ?.firstOrNull { it.name == name && !it.hasValOrVar() }?.let { return it }
                    // A local class / anonymous object CAPTURES enclosing-function locals, so keep walking past
                    // it — unless this class declares a member of the same name (which shadows the outer local;
                    // that member is colored by the implicit-receiver path). A member/top-level class has no
                    // enclosing-function locals up its parent chain, so continuing simply finds nothing.
                    val shadows = node.body?.declarations?.any {
                        (it is KtProperty && it.name == name) || (it is KtNamedFunction && it.name == name)
                    } == true ||
                            (node as? KtClass)?.primaryConstructorParameters?.any { it.hasValOrVar() && it.name == name } == true
                    if (shadows) return null
                }
            }
            node = node.parent
        }
        return null
    }

    /** Whether [name] is declared as a type parameter of an enclosing function/class (`fun <T> …`, `class C<T>`). */
    private fun isTypeParameterInScope(from: KtElement, name: String): Boolean {
        var owner = from.getParentOfType<KtTypeParameterListOwner>(strict = true)
        while (owner != null) {
            if (owner.typeParameters.any { it.name == name }) return true
            owner = owner.getParentOfType<KtTypeParameterListOwner>(strict = true)
        }
        return false
    }
}
