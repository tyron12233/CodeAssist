package dev.ide.lang.kotlin

import dev.ide.kotlin.syntax.psi.KtStringTemplateEntry
import dev.ide.kotlin.syntax.psi.KtLoopExpression
import dev.ide.kotlin.syntax.psi.KtContainerNodeForControlStructureBody
import dev.ide.kotlin.syntax.psi.KtWhenEntry
import dev.ide.kotlin.syntax.psi.KtAnnotatedExpression
import dev.ide.kotlin.syntax.psi.KtLabeledExpression
import dev.ide.kotlin.syntax.psi.KtPropertyDelegate
import dev.ide.lang.kotlin.resolve.flowProvenTypes
import dev.ide.lang.kotlin.resolve.flowProvenNonNull
import dev.ide.lang.kotlin.resolve.importedSingletonMembers
import dev.ide.kotlin.syntax.psi.KtAnnotated
import dev.ide.kotlin.syntax.psi.KtAnnotationEntry
import dev.ide.kotlin.syntax.psi.KtArrayAccessExpression
import dev.ide.kotlin.syntax.psi.KtBinaryExpression
import dev.ide.kotlin.syntax.psi.KtBinaryExpressionWithTypeRHS
import dev.ide.kotlin.syntax.psi.KtBlockExpression
import dev.ide.kotlin.syntax.psi.KtBlockStringTemplateEntry
import dev.ide.kotlin.syntax.psi.KtBreakExpression
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtCallableDeclaration
import dev.ide.kotlin.syntax.psi.KtCallableReferenceExpression
import dev.ide.kotlin.syntax.psi.KtCatchClause
import dev.ide.kotlin.syntax.psi.KtClass
import dev.ide.kotlin.syntax.psi.KtClassBody
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtConstantExpression
import dev.ide.kotlin.syntax.psi.KtContinueExpression
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtDelegatedSuperTypeEntry
import dev.ide.kotlin.syntax.psi.KtDestructuringDeclaration
import dev.ide.kotlin.syntax.psi.KtDoWhileExpression
import dev.ide.kotlin.syntax.psi.KtDotQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtDoubleColonExpression
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtEnumEntry
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtForExpression
import dev.ide.kotlin.syntax.psi.KtFunction
import dev.ide.kotlin.syntax.psi.KtFunctionLiteral
import dev.ide.kotlin.syntax.psi.KtFunctionType
import dev.ide.kotlin.syntax.psi.KtImportDirective
import dev.ide.kotlin.syntax.psi.KtWhileExpressionBase
import dev.ide.kotlin.syntax.psi.KtTypeAlias
import dev.ide.kotlin.syntax.psi.KtIfExpression
import dev.ide.kotlin.syntax.psi.KtInstanceExpressionWithLabel
import dev.ide.kotlin.syntax.psi.KtIsExpression
import dev.ide.kotlin.syntax.psi.KtLambdaArgument
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtLiteralStringTemplateEntry
import dev.ide.kotlin.syntax.psi.KtModifierKeywordToken
import dev.ide.kotlin.syntax.psi.KtModifierList
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedDeclaration
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtNullableType
import dev.ide.kotlin.syntax.psi.KtObjectDeclaration
import dev.ide.kotlin.syntax.psi.KtPackageDirective
import dev.ide.kotlin.syntax.psi.KtParameter
import dev.ide.kotlin.syntax.psi.KtParameterList
import dev.ide.kotlin.syntax.psi.KtParenthesizedExpression
import dev.ide.kotlin.syntax.psi.KtPostfixExpression
import dev.ide.kotlin.syntax.psi.KtPrefixExpression
import dev.ide.kotlin.syntax.psi.KtPrimaryConstructor
import dev.ide.kotlin.syntax.psi.KtProjectionKind
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtPropertyAccessor
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtReturnExpression
import dev.ide.kotlin.syntax.psi.KtSafeQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtSecondaryConstructor
import dev.ide.kotlin.syntax.psi.KtSimpleNameExpression
import dev.ide.kotlin.syntax.psi.KtStringTemplateEntryWithExpression
import dev.ide.kotlin.syntax.psi.KtStringTemplateExpression
import dev.ide.kotlin.syntax.psi.KtSuperExpression
import dev.ide.kotlin.syntax.psi.KtSuperTypeEntry
import dev.ide.kotlin.syntax.psi.KtThisExpression
import dev.ide.kotlin.syntax.psi.KtThrowExpression
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtTryExpression
import dev.ide.kotlin.syntax.psi.KtTypeElement
import dev.ide.kotlin.syntax.psi.KtTypeParameter
import dev.ide.kotlin.syntax.psi.KtTypeParameterListOwner
import dev.ide.kotlin.syntax.psi.KtTypeProjection
import dev.ide.kotlin.syntax.psi.KtTypeReference
import dev.ide.kotlin.syntax.psi.KtUnaryExpression
import dev.ide.kotlin.syntax.psi.KtUserType
import dev.ide.kotlin.syntax.psi.KtValueArgument
import dev.ide.kotlin.syntax.psi.KtValueArgumentName
import dev.ide.kotlin.syntax.psi.KtWhenCondition
import dev.ide.kotlin.syntax.psi.KtWhenConditionIsPattern
import dev.ide.kotlin.syntax.psi.KtWhenConditionWithExpression
import dev.ide.kotlin.syntax.psi.KtWhenExpression
import dev.ide.kotlin.syntax.psi.KtWhileExpression
import dev.ide.kotlin.syntax.psi.findElementAt
import dev.ide.kotlin.syntax.psi.getStrictParentOfType
import dev.ide.lang.dom.Diagnostic
import dev.ide.lang.dom.Severity
import dev.ide.lang.dom.TextRange
import dev.ide.lang.kotlin.analysis.KotlinChecker
import dev.ide.lang.kotlin.parse.hasAncestor
import dev.ide.lang.kotlin.parse.inTypeReference
import dev.ide.lang.kotlin.parse.unwrapParen
import dev.ide.lang.kotlin.parse.KotlinDomNode
import dev.ide.lang.kotlin.resolve.calleeFunctionOf
import dev.ide.lang.kotlin.resolve.*
import dev.ide.lang.kotlin.resolve.enclosingClassFqnOf
import dev.ide.lang.kotlin.resolve.resolveCalleeFunction
import dev.ide.lang.kotlin.symbols.Builtins
import dev.ide.lang.kotlin.symbols.DefaultImports
import dev.ide.lang.kotlin.symbols.FileContext
import dev.ide.lang.kotlin.symbols.KotlinSymbol
import dev.ide.lang.kotlin.symbols.KotlinSymbolService
import dev.ide.lang.kotlin.symbols.KotlinType
import dev.ide.lang.kotlin.symbols.OptInLevel
import dev.ide.lang.kotlin.symbols.OptInMarker
import dev.ide.lang.kotlin.symbols.TypeRendering
import dev.ide.lang.resolve.ApiLevelContext
import dev.ide.lang.resolve.JavaApiMissingOnAndroid
import dev.ide.lang.resolve.Modifier
import dev.ide.lang.resolve.SymbolKind
import dev.ide.lang.resolve.TypeRef
import dev.ide.kotlin.syntax.psi.Variance

/**
 * The Kotlin editor's semantic diagnostics: the per-declaration checks (unresolved references, type
 * mismatches, call applicability, modifier and declaration validity, when-exhaustiveness, and so on)
 * plus the incremental-analyze engine that reuses unchanged declarations' results across keystrokes.
 * Extracted from [KotlinSourceAnalyzer]; one instance is held per analyzer (the incremental cache lives
 * here), built over the module's [KotlinSymbolService] with a fresh [KotlinResolver] per file. Every
 * check is conservative: it backs off when the parse-only symbol model cannot decide, so it never
 * false-positives. See [semanticDiagnostics] for the incremental-reuse contract.
 */
internal class KotlinSemanticChecks(
    internal val service: KotlinSymbolService,
    /** The module's API-level check inputs (Android minSdk, or a JVM module's Java release), read each pass;
     *  null skips the check. */
    private val apiContext: () -> ApiLevelContext? = { null },
    /** The module's missing-permission check inputs (an Android module's declared permissions + SDK levels),
     *  read each pass; null skips the check. */
    private val permissionContext: () -> dev.ide.lang.resolve.PermissionContext? = { null },
    /** The module's explicit API mode, read each pass. */
    internal val explicitApiMode: () -> KotlinExplicitApiMode = { KotlinExplicitApiMode.DISABLED },
) {

    private val apiLevelCheck = KotlinApiLevelCheck(service)
    private val permissionCheck = KotlinPermissionCheck(service)

    /** The whole-file checks (duplicate declarations, unused/conflicting imports, unused privates). Cheap (no
     *  type resolution), so [IncrementalSemanticAnalysis] recomputes them every analyze rather than caching. */
    fun fileLevelDiagnostics(ktFile: KtFile, referenced: Set<String>? = null): List<Diagnostic> {
        // Names used in the body, for unused-import / unused-private: [referenced] when the caller already
        // gathered them (per declaration, across edits), else a walk of the whole file.
        val refNames = referenced ?: referencedNames(ktFile)
        val out = ArrayList<Diagnostic>()
        out += duplicateDeclarations(ktFile.declarations)
        out += unusedImports(ktFile, refNames)
        out += conflictingImports(ktFile)
        out += unresolvedImports(ktFile)
        out += allUnderImportFromSingleton(ktFile)
        out += privateTopLevelImports(ktFile)
        ktFile.importDirectives.forEach { out += importVisibility(it, ktFile.name) }
        ktFile.packageDirective?.let { pd -> packageConflictsWithClassifier(pd)?.let { out += it } }
        out += membersCannotBeImported(ktFile)
        invalidPackageCharacters(ktFile)?.let { out += it }
        unusedPrivateDeclarations(ktFile, refNames, out)
        return out
    }

    /**
     * The semantic checkers, one per PSI element kind, run by a [dev.ide.lang.kotlin.analysis.KotlinCheckerDriver]
     * in a single read-only walk (replacing the old hand-written dispatch). Only declaration-LOCAL checks live
     * here; whole-file ones (unused-private, unused-import, top-level duplicates) are in [fileLevelDiagnostics]
     * so a body edit elsewhere can't leave a stale reused result. Registration order is the report order.
     *
     * Gating mirrors the checks' preconditions: `if (resolveReady)` guards the checks that need the classpath
     * index (unresolved symbol/type, inheritance) so "dumb mode" (index still building) never false-positives;
     * `if (!skipCrossStatement)` guards the two whole-body local checks (unused-local / var-could-be-val), which
     * the incremental path runs once over a function instead of per statement (see [localDeclarationChecks]).
     * The `KtDeclaration` checker runs for every declaration node (class/member/parameter), like the old
     * pre-dispatch modifier check. Built once; the checkers are stateless beyond the per-pass caches on `this`.
     */
    fun checkers(): List<KotlinChecker> = listOf(
        KotlinChecker(KtDeclaration::class) { psi ->
            KotlinPerf.span("sem.modifiers") {
                reportAll(modifierConflicts(psi as KtDeclaration))
                if (psi is KtTypeParameterListOwner) reportAll(duplicateTypeParameters(psi))
                reportAll(KotlinModifierChecks.check(psi))
            }
        },
        KotlinChecker(KtNameReferenceExpression::class) { psi ->
            psi as KtNameReferenceExpression
            KotlinPerf.span("sem.nameRef") {
                if (resolveReady) {
                    val unresolved = unresolvedMember(psi, resolver) ?: uninitializedParameterRead(psi)
                        ?: unresolvedBareReference(psi, resolver) ?: nestedThroughTypeAlias(psi, resolver)
                    report(unresolved)
                    // Only when the reference DOES resolve: a class used as a value must be initialized
                    // (`GridCells.Fixed` → `GridCells.Fixed(2)`), and a function name used as a value must be
                    // invoked (`LazyColumn` → `LazyColumn()`). The two are mutually exclusive by construction.
                    if (unresolved == null) {
                        report(classifierUsedAsValue(psi, resolver) ?: functionUsedAsValue(psi, resolver))
                        report(
                            memberAccessVisibility(psi, resolver) ?: constructorCallVisibility(psi, resolver)
                                ?: importedNestedVisibility(psi, resolver) ?: instanceMemberViaType(psi, resolver)
                                ?: ambiguousCallableReference(psi, resolver) ?: invisibleSetter(psi, resolver)
                        )
                    }
                }
            }
        },
        KotlinChecker(KtUserType::class) { psi ->
            psi as KtUserType
            KotlinPerf.span("sem.type") {
                if (resolveReady) {
                    report(
                        unresolvedTypeReference(psi, resolver, localAliases) ?: unresolvedQualifiedType(psi, resolver)
                            ?: qualifiedTypeVisibility(psi, resolver)
                            ?: superConstructorVisibility(psi, resolver)
                    )
                    report(
                        typeArgumentCountMismatch(psi, resolver) ?: missingTypeArguments(psi, resolver)
                            ?: psi.typeArgumentList?.takeIf { psi.qualifier == null && psi.parent !is KtUserType }
                                ?.let { args -> psi.referencedName?.let { typeAliasArgumentCount(it, args, resolver) } }
                    )
                    reportAll(typeArgumentBoundViolation(psi, resolver))
                    if (psi.qualifier == null && psi.parent !is KtUserType) {
                        psi.referencedName?.let { reportAll(typeAliasArgumentBounds(it, psi.typeArguments, psi, resolver)) }
                    }
                    reportAll(useSiteProjectionMisuse(psi, resolver))
                    report(optInTypeUsage(psi, resolver))
                }
            }
        },
        KotlinChecker(KtProperty::class) { psi ->
            psi as KtProperty
            KotlinPerf.span("sem.prop") {
                // `typeMismatch` infers the initializer's type — the per-declaration resolution cost — so it's
                // split out from the cheap syntactic property checks to make that cost visible.
                KotlinPerf.span("prop.typeMismatch") { report(typeMismatch(psi.typeReference?.text, psi.initializer, resolver)) }
                if (!skipCrossStatement) report(unusedLocal(psi))
                report(missingInitializer(psi))
                // The file's top-level initialization order is judged once, from its first property.
                (psi.parent as? KtFile)?.let { file ->
                    if (file.declarations.firstOrNull { it is KtProperty } === psi) {
                        reportAll(uninitializedMemberReads(memberReadsBeforeInitialization(file.declarations, emptySet(), inPlace = { calledInPlaceIn(file, it) })))
                    }
                }
                report(noTypeNoInitializer(psi))
                report(lateinitMisuse(psi))
                report(abstractMisuse(psi))
                if (!skipCrossStatement) report(varCouldBeVal(psi))
                report(delegateOperatorNotInScope(psi, resolver))
                report(constMisuse(psi))
                reportAll(KotlinConstChecks.constInitializer(psi))
                report(KotlinModifierChecks.privateSetter(psi))
                report(localNameShadowing(psi)) // a cheap per-declaration ancestor walk, not a whole-body scan
                report(exposedPrivateType(psi))
                reportAll(KotlinInlineChecks.nonPublicCallFromPublicInline(psi))
            }
        },
        KotlinChecker(KtParameter::class) { psi ->
            psi as KtParameter
            KotlinPerf.span("sem.param") {
                report(typeMismatch(psi.typeReference?.text, psi.defaultValue, resolver))
                report(valVarOnParameter(psi))
                // A `const val` constructor parameter is a class member, which can never be a constant.
                if (psi.hasValOrVar() && psi.parent?.parent is KtPrimaryConstructor) psi.modifierList?.getModifier(KtTokens.CONST_KEYWORD)?.let { m ->
                    val r = m.textRange
                    report(Diagnostic(
                        TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                        "Const 'val' are only allowed on top level, in named objects, or in companion objects", KotlinDiagnosticCodes.CONST_MISUSE,
                    ))
                }
            }
        },
        KotlinChecker(KtNamedFunction::class) { psi ->
            psi as KtNamedFunction
            KotlinPerf.span("sem.func") {
                report(abstractMisuse(psi))
                report(functionWithoutBody(psi))
                report(KotlinModifierChecks.operatorModifier(psi))
                report(KotlinModifierChecks.anonymousFunctionWithName(psi))
                report(KotlinModifierChecks.infixModifier(psi))
                // a block-body function must return a value (missing-return); an expression body is type-checked.
                if (psi.hasBlockBody()) report(missingReturn(psi, resolver))
                else report(typeMismatch(psi.typeReference?.text, psi.bodyExpression, resolver))
                report(previewMisuse(psi))
                report(exposedPrivateType(psi))
                reportAll(unusedParameters(psi)) // function-level (whole-body), so not gated by skipCrossStatement
                reportAll(uninitializedVariables(psi, resolver)) // CFG definite-assignment (whole-body)
                reportAll(KotlinInlineChecks.usageIsNotInlinable(psi))
                reportAll(KotlinInlineChecks.nonPublicCallFromPublicInline(psi))
            }
        },
        KotlinChecker(KtAnnotationEntry::class) { psi ->
            KotlinPerf.span("sem.annotationArgs") {
                reportAll(KotlinConstChecks.annotationArguments(psi as KtAnnotationEntry))
                reportAll(annotationNumericArguments(psi, resolver))
                report(KotlinModifierChecks.annotationTarget(psi))
            }
        },
        KotlinChecker(dev.ide.kotlin.syntax.psi.KtTypeParameter::class) { psi ->
            KotlinPerf.span("sem.variance") { report(KotlinModifierChecks.varianceOnTypeParameter(psi as dev.ide.kotlin.syntax.psi.KtTypeParameter)) }
        },
        KotlinChecker(dev.ide.kotlin.syntax.psi.KtLabeledExpression::class) { psi ->
            KotlinPerf.span("sem.labels") { report(KotlinModifierChecks.multipleLabels(psi as dev.ide.kotlin.syntax.psi.KtLabeledExpression)) }
        },
        KotlinChecker(dev.ide.kotlin.syntax.psi.KtModifierList::class) { psi ->
            KotlinPerf.span("sem.annotations") { reportAll(KotlinModifierChecks.repeatedAnnotations(psi as dev.ide.kotlin.syntax.psi.KtModifierList)) }
        },
        KotlinChecker(KtProperty::class) { psi ->
            if (!(psi as KtProperty).isLocal) reportAll(KotlinModifierChecks.propertyRepeatedAnnotations(psi))
        },
        KotlinChecker(dev.ide.kotlin.syntax.psi.KtParameter::class) { psi ->
            psi as dev.ide.kotlin.syntax.psi.KtParameter
            if (psi.hasValOrVar() && psi.parent?.parent is dev.ide.kotlin.syntax.psi.KtPrimaryConstructor) {
                reportAll(KotlinModifierChecks.propertyRepeatedAnnotations(psi))
            }
        },
        KotlinChecker(KtFunctionLiteral::class) { psi ->
            KotlinPerf.span("sem.lambda") { reportAll(unusedLambdaParameters(psi as KtFunctionLiteral)) }
        },
        KotlinChecker(KtReturnExpression::class) { psi ->
            val ret = psi as KtReturnExpression
            KotlinPerf.span("sem.return") {
                report(returnTypeMismatch(ret, resolver) ?: KotlinStructuralChecks.unresolvedReturnLabel(ret))
                report(KotlinStructuralChecks.returnNotAllowed(ret) { lambdaNotInlined(it, resolver.takeIf { resolveReady }) })
            }
        },
        KotlinChecker(KtBinaryExpression::class) { psi ->
            psi as KtBinaryExpression
            KotlinPerf.span("sem.binary") {
                report(valReassignment(psi))
                report(variableExpected(psi, resolver))
                report(assignmentInExpression(psi))
                report(uselessElvis(psi, resolver))
                report(assignmentTypeMismatch(psi, resolver) ?: numericCompoundAssignment(psi, resolver))
                report(senselessNullComparison(psi, resolver))
                if (resolveReady) report(KotlinEqualityChecks.binary(this@KotlinSemanticChecks, psi, resolver) ?: incomparableEquality(psi, resolver) ?: forbiddenIdentityEquals(psi, resolver))
                if (resolveReady) report(unresolvedInfixOperator(psi, resolver))
                if (resolveReady) {
                    report(undefinedBinaryOperator(psi, resolver) ?: operatorOnNullable(psi, resolver))
                    report(valMemberReassignment(psi, resolver) ?: indexedAssignmentWithoutSet(psi, resolver))
                }
            }
        },
        KotlinChecker(KtWhenExpression::class) { psi ->
            psi as KtWhenExpression
            KotlinPerf.span("sem.when") {
                report(whenNotExhaustive(psi, resolver))
                reportAll(duplicateWhenBranches(psi))
                if (resolveReady) reportAll(incompatibleWhenConditions(psi, resolver) + KotlinEqualityChecks.whenConditions(this@KotlinSemanticChecks, psi, resolver))
            }
        },
        KotlinChecker(KtBinaryExpressionWithTypeRHS::class) { psi ->
            psi as KtBinaryExpressionWithTypeRHS
            KotlinPerf.span("sem.cast") {
                report(uselessCast(psi, resolver))
                if (resolveReady) report(castNeverSucceeds(psi, resolver))
            }
        },
        KotlinChecker(KtIsExpression::class) { psi ->
            KotlinPerf.span("sem.isCheck") { if (resolveReady) report(impossibleIsCheck(psi as KtIsExpression, resolver) ?: uselessIsCheck(psi, resolver)) }
        },
        // A destructuring (`val (a, b) = …`, `for ((k, v) in …)`, `{ (k, v) -> }`) needs a componentN() per
        // entry; gated on resolveReady since library/builtin component operators come from the classpath.
        KotlinChecker(KtDestructuringDeclaration::class) { psi ->
            KotlinPerf.span("sem.destructuring") { if (resolveReady) reportAll(destructuringMismatch(psi as KtDestructuringDeclaration, resolver)) }
        },
        KotlinChecker(KtCallExpression::class) { psi ->
            psi as KtCallExpression
            // `Pair<String, String>::first`, `Map<Int, *>::class`: a generic TYPE on the left of `::` parses as a
            // call with type arguments and no argument list at all. Nothing is called, so no call check applies.
            if (psi.valueArgumentList == null && psi.lambdaArguments.isEmpty()) return@KotlinChecker
            KotlinPerf.span("sem.call") {
                KotlinPerf.span("call.argCount") {
                    // The same-file PSI arity check first (precise for a unique same-file function); then the
                    // overload-aware applicability check (wrong-typed / too-many args for an overloaded, library,
                    // or member call); then the missing-required check (which the applicability check defers to).
                    val countBad = argumentCountMismatch(psi, resolver)
                    val firstBad = if (countBad == null) callNotApplicableFirst(psi, resolver) else null
                    val notApplicable = if (countBad == null) callNotApplicable(firstBad) else callNotApplicable(psi, resolver)
                    // K2 reports every resolution diagnostic of an inapplicable candidate (FirCallResolver's
                    // InapplicableCandidate carries them all): a missing parameter or a surplus argument does not
                    // hide the type mismatches of the arguments that did land on a parameter, nor the reverse.
                    val mismatches = notApplicable.filter { it.code == KotlinDiagnosticCodes.TYPE_MISMATCH }
                    if (countBad != null) {
                        report(countBad)
                        reportAll(mismatches)
                    } else if (notApplicable.isNotEmpty()) {
                        reportAll(notApplicable)
                        // Only for the one candidate: with several, K2 reports the call as NONE_APPLICABLE instead.
                        if (firstBad?.second != null && mismatches.size == notApplicable.size) report(missingRequiredArgument(psi, resolver))
                    } else {
                        val other = countBad ?: missingRequiredArgument(psi, resolver) ?: nullArgumentForNonNull(psi, resolver)
                        if (other != null) report(other)
                        else if (resolveReady) {
                            // K2 reports every argument a projected receiver's member cannot take.
                            reportAll(memberProjectedOut(psi, resolver) + projectedArgumentMismatch(psi, resolver) +
                                inferenceContradiction(psi, resolver))
                        }
                    }
                }
                KotlinPerf.span("call.ambiguity") { if (resolveReady) report(overloadAmbiguity(psi, resolver)) }
                KotlinPerf.span("call.typeArgBounds") {
                    if (resolveReady) {
                        val count = callTypeArgumentCount(psi, resolver)
                        if (count != null) report(count) else {
                            reportAll(callTypeArgumentBoundViolation(psi, resolver))
                            (psi.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()?.let { name ->
                                reportAll(typeAliasArgumentBounds(name, psi.typeArgumentList?.arguments.orEmpty(), psi, resolver))
                            }
                        }
                    }
                }
                KotlinPerf.span("call.notCallable") { report(notCallable(psi, resolver) ?: objectInvoked(psi, resolver)) }
                KotlinPerf.span("call.extReceiver") { if (resolveReady) report(extensionWithoutReceiver(psi, resolver)) }
                KotlinPerf.span("call.lambdaParams") { if (resolveReady) report(lambdaArgumentParameterCount(psi, resolver)) }
                KotlinPerf.span("call.ctor") {
                    report(
                        constructorCallMismatch(psi, resolver) ?: sameFileConstructorMismatch(psi, resolver)
                            ?: projectConstructorMismatch(psi, resolver),
                    )
                }
                KotlinPerf.span("call.namedArgs") { reportAll(unknownNamedArguments(psi, resolver)) }
                KotlinPerf.span("call.propertyAccess") { report(usePropertyAccess(psi, resolver)) }
                KotlinPerf.span("call.composable") { report(composableInvocation(psi, resolver)) }
                KotlinPerf.span("call.suspend") { report(suspendInvocation(psi, resolver)) }
                KotlinPerf.span("call.deprecation") { if (resolveReady) report(KotlinDeprecationChecks.call(this@KotlinSemanticChecks, psi, resolver) ?: deprecatedCall(psi, resolver)) }
                KotlinPerf.span("call.optIn") { if (resolveReady) report(optInCallUsage(psi, resolver)) }
                KotlinPerf.span("call.newApi") { if (resolveReady) apiContext()?.let { report(apiLevelCheck.call(psi, resolver, it)) } }
                KotlinPerf.span("call.permission") { if (resolveReady) permissionContext()?.let { report(permissionCheck.call(psi, resolver, it)) } }
                KotlinPerf.span("call.inferType") { report(cannotInferType(psi, resolver)) }
                KotlinPerf.span("call.abstractInst") { if (resolveReady) report(abstractInstantiation(psi, resolver)) }
                KotlinPerf.span("call.dslScope") { if (resolveReady) report(dslScopeViolation(psi, resolver)) }
            }
        },
        // `unsafeNullableAccess` infers the receiver's type — another per-node resolution cost, so spanned.
        KotlinChecker(KtDotQualifiedExpression::class) { psi ->
            KotlinPerf.span("sem.qualified") {
                // An impossible smart cast is the precise form of what would otherwise read as an unsafe call.
                val impossible = if (resolveReady) smartCastImpossible(psi as KtDotQualifiedExpression, resolver) else null
                report(impossible ?: unsafeNullableAccess(psi as KtDotQualifiedExpression, resolver))
            }
            KotlinPerf.span("sem.newApi") {
                if (resolveReady) apiContext()?.let { report(apiLevelCheck.accessorProperty(psi as KtDotQualifiedExpression, resolver, it)) }
            }
            KotlinPerf.span("sem.permission") {
                if (resolveReady) permissionContext()?.let { report(permissionCheck.accessorProperty(psi as KtDotQualifiedExpression, resolver, it)) }
            }
        },
        KotlinChecker(KtSafeQualifiedExpression::class) { psi ->
            KotlinPerf.span("sem.safeCall") { report(redundantSafeCall(psi as KtSafeQualifiedExpression, resolver)) }
        },
        KotlinChecker(KtPostfixExpression::class) { psi ->
            psi as KtPostfixExpression
            KotlinPerf.span("sem.notNull") { report(redundantNotNull(psi, resolver)) }
            KotlinPerf.span("sem.valIncDec") { report(valIncDecReassignment(psi) ?: incrementTargetExpected(psi) ?: (if (resolveReady) valMemberIncDec(psi, resolver) else null)) }
            KotlinPerf.span("sem.unaryOp") { if (resolveReady) report(undefinedUnaryOperator(psi, resolver)) }
        },
        KotlinChecker(KtPrefixExpression::class) { psi ->
            psi as KtPrefixExpression
            KotlinPerf.span("sem.valIncDec") { report(valIncDecReassignment(psi) ?: incrementTargetExpected(psi) ?: (if (resolveReady) valMemberIncDec(psi, resolver) else null)) }
            KotlinPerf.span("sem.unaryOp") { if (resolveReady) report(undefinedUnaryOperator(psi, resolver)) }
        },
        KotlinChecker(KtTryExpression::class) { psi ->
            KotlinPerf.span("sem.tryCatch") { if (resolveReady) reportAll(unreachableCatch(psi as KtTryExpression, resolver)) }
        },
        KotlinChecker(KtCatchClause::class) { psi ->
            KotlinPerf.span("sem.tryCatch") { if (resolveReady) report(catchesNonThrowable(psi as KtCatchClause, resolver)) }
        },
        KotlinChecker(KtThrowExpression::class) { psi ->
            KotlinPerf.span("sem.throw") { if (resolveReady) report(throwsNonThrowable(psi as KtThrowExpression, resolver)) }
        },
        // The structural checks: read off the tree, so they run with or without an index.
        KotlinChecker(KtBreakExpression::class) { psi ->
            KotlinPerf.span("sem.jump") { report(KotlinStructuralChecks.jumpOutsideLoop(psi as KtBreakExpression)) }
        },
        KotlinChecker(KtContinueExpression::class) { psi ->
            KotlinPerf.span("sem.jump") { report(KotlinStructuralChecks.jumpOutsideLoop(psi as KtContinueExpression)) }
        },
        KotlinChecker(KtThisExpression::class) { psi ->
            KotlinPerf.span("sem.this") { report(KotlinStructuralChecks.thisWithoutReceiver(psi as KtThisExpression)) }
        },
        KotlinChecker(KtIfExpression::class) { psi ->
            psi as KtIfExpression
            KotlinPerf.span("sem.if") {
                report(KotlinStructuralChecks.ifWithoutElseAsValue(psi))
                if (resolveReady) report(conditionNotBoolean(psi.condition, resolver))
            }
        },
        KotlinChecker(KtWhileExpressionBase::class) { psi ->
            KotlinPerf.span("sem.loop") { if (resolveReady) report(conditionNotBoolean((psi as KtWhileExpressionBase).condition, resolver)) }
        },
        KotlinChecker(KtForExpression::class) { psi ->
            KotlinPerf.span("sem.loop") { if (resolveReady) report(forLoopMismatch(psi as KtForExpression, resolver)) }
        },
        KotlinChecker(KtStringTemplateExpression::class) { psi ->
            KotlinPerf.span("sem.template") { reportAll(redundantTemplateBraces(psi as KtStringTemplateExpression)) }
        },
        KotlinChecker(KtPrimaryConstructor::class) { psi ->
            KotlinPerf.span("sem.ctorKeyword") { report(redundantConstructorKeyword(psi as KtPrimaryConstructor)) }
        },
        // Conflicting declarations within a scope below the file: a parameter list, a block (locals), or a
        // class body. (Top-level conflicts are a file-level check in fileLevelDiagnostics.)
        KotlinChecker(KtParameterList::class) { psi ->
            KotlinPerf.span("sem.dup") { reportAll(duplicateParams(psi as KtParameterList)) }
            KotlinPerf.span("sem.varargs") { reportAll(KotlinModifierChecks.multipleVarargs(psi as KtParameterList)) }
        },
        KotlinChecker(KtBlockExpression::class) { psi ->
            psi as KtBlockExpression
            KotlinPerf.span("sem.block") {
                reportAll(duplicateDeclarations(psi.statements.filterIsInstance<KtDeclaration>()))
                reportAll(unreachableCode(psi, resolver))
                reportAll(unusedExpressions(psi))
            }
        },
        KotlinChecker(KtClassBody::class) { psi ->
            KotlinPerf.span("sem.dup") {
                // A primary constructor's `val`/`var` parameters are properties of the class body's scope.
                val ctorProperties = (psi.parent as? KtClass)?.primaryConstructorParameters.orEmpty().filter { it.hasValOrVar() }
                reportAll(duplicateDeclarations(ctorProperties + (psi as KtClassBody).declarations))
                (psi.parent as? KtClass)?.let { reportAll(duplicateConstructors(it)) }
            }
            KotlinPerf.span("sem.initOrder") {
                val ctorParams = (psi.parent as? KtClassOrObject)?.primaryConstructor?.valueParameters.orEmpty().mapNotNullTo(HashSet()) { it.name }
                val reassigned = ArrayList<KtNameReferenceExpression>()
                reportAll(uninitializedMemberReads(memberReadsBeforeInitialization((psi as KtClassBody).declarations, ctorParams, reassigned, inPlace = { calledInPlaceIn(psi.containingKtFile, it) })))
                reportAll(reassigned.map { ref ->
                    val r = ref.textRange
                    Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Val cannot be reassigned", KotlinDiagnosticCodes.VAL_REASSIGN)
                })
            }
        },
        // Declaration-site variance conflicts (an `out` param in an `in` position, etc.). On KtClass (only a
        // class/interface can declare variant type parameters); resolution-gated because nested-generic
        // composition resolves other classifiers' variance.
        KotlinChecker(KtClass::class) { psi ->
            KotlinPerf.span("sem.enumCompanion") { reportAll(KotlinInitializationChecks.uninitializedEnumCompanion(psi as KtClass)) }
            KotlinPerf.span("sem.variance") { if (resolveReady) reportAll(declarationSiteVarianceConflicts(psi as KtClass, resolver)) }
            KotlinPerf.span("sem.dataClass") { reportAll(KotlinStructuralChecks.dataClassShape(psi as KtClass)) }
            KotlinPerf.span("sem.annotationClass") { reportAll(KotlinModifierChecks.nullableAnnotationMember(psi as KtClass)) }
        },
        // Class/object-level inheritance correctness (abstract-not-implemented, nothing-to-override,
        // override-required). Resolution-gated: needs the supertype closure, so it runs only when ready.
        KotlinChecker(KtClassOrObject::class) { psi ->
            psi as KtClassOrObject
            KotlinPerf.span("sem.inherit") {
                if (resolveReady) {
                    val diags = ArrayList<Diagnostic>()
                    inheritanceDiagnostics(psi, resolver, diags)
                    reportAll(diags)
                }
            }
            KotlinPerf.span("sem.superInit") { reportAll(supertypeNotInitialized(psi, resolver)) }
            KotlinPerf.span("sem.headerAccess") { reportAll(KotlinInitializationChecks.instanceAccessBeforeSuperCall(psi)) }
            KotlinPerf.span("sem.classPlacement") { report(KotlinModifierChecks.classPlacement(psi)) }
            KotlinPerf.span("sem.finalSuper") { reportAll(finalSupertype(psi, resolver)) }
            KotlinPerf.span("sem.superCtor") { if (resolveReady) reportAll(supertypeConstructorCall(psi, resolver)) }
        },
    ) + declarationPortedCheckers() + expressionPortedCheckers() + round6PortedCheckers() + inheritanceClashCheckers() + delegationCallCheckers() + boundCheckers() + lambdaArgumentCheckers() + callableReferenceCheckers() + round7PortedCheckers() + round8PortedCheckers() + round9PortedCheckers() + callableReferenceInferenceCheckers() + lambdaInputInferenceCheckers() + lambdaUnitReturnCheckers() + unsafeOperatorCheckers() + annotationArgumentTypeCheckers() + callableReferenceBoundCheckers() + regexLiteralCheckers()

    /**
     * A class-type supertype written WITHOUT its constructor call — Kotlin's SUPERTYPE_NOT_INITIALIZED
     * (`class C : Base` must be `class C : Base()`). Fires only when the supertype must be initialized in the
     * supertype list — i.e. the declaring type has a primary constructor (explicit or implicit); a class with
     * ONLY secondary constructors initializes it via `: super(...)` instead, and an interface's supertypes are
     * never initialized. The supertype must resolve to a CLASS (an interface is bare-legal; abstract classes
     * still need `()`); an unknown or type-parameter supertype backs off. Star/generic supertypes still count.
     */
    private fun supertypeNotInitialized(cls: KtClassOrObject, resolver: KotlinResolver): List<Diagnostic> {
        if (cls is KtClass && (cls.isInterface() || cls.isAnnotation())) return emptyList()
        if (cls is KtClass && cls.primaryConstructor == null && cls.secondaryConstructors.isNotEmpty()) return emptyList()
        val out = ArrayList<Diagnostic>()
        for (entry in cls.superTypeListEntries) {
            if (entry !is KtSuperTypeEntry) continue // a call entry has `()`; a delegated entry is `by` (interfaces)
            val userType = entry.typeReference?.typeElement as? KtUserType ?: continue
            val name = userType.referenceExpression?.getReferencedName() ?: continue
            if (resolver.isTypeParameterInScope(name, entry.textRange.startOffset)) continue
            val fqn = service.resolveTypeName(name, resolver.fileContext) ?: continue
            if (service.isInterfaceType(fqn) != false) continue // interface (bare-legal) or unknown → back off
            if (service.isFinalType(fqn) == true) continue // a final supertype is reported by finalSupertype instead
            val r = entry.textRange
            out += Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "This type has a constructor, and thus must be initialized here", KotlinDiagnosticCodes.SUPERTYPE_NOT_INITIALIZED,
            )
        }
        return out
    }

    /**
     * A supertype that resolves to a plain FINAL class — Kotlin's FINAL_SUPERTYPE ("This type is final, so it
     * cannot be extended"). Kotlin classes are final by default, so `class Cow : Animal()` is illegal unless
     * `Animal` is `open`/`abstract`/`sealed` (or an interface). Fires for both the bare (`: Animal`) and the
     * initialized (`: Animal()`) supertype forms; an interface, an `open`/`abstract`/`sealed` class, a
     * type-parameter bound, or an unresolved name backs off ([KotlinSymbolService.isFinalType] returns
     * false/null), so the parse-only model never false-positives.
     */
    private fun finalSupertype(cls: KtClassOrObject, resolver: KotlinResolver): List<Diagnostic> {
        if (cls is KtEnumEntry) return emptyList() // an enum entry's supertype is its own enum (implicit)
        if (cls is KtClass && (cls.isInterface() || cls.isAnnotation())) return emptyList() // an interface extending a class is a different error
        val out = ArrayList<Diagnostic>()
        for (entry in cls.superTypeListEntries) {
            if (entry is KtDelegatedSuperTypeEntry) continue // `: Iface by impl` is interface delegation, never a class
            val userType = entry.typeReference?.typeElement as? KtUserType ?: continue
            val name = userType.referenceExpression?.getReferencedName() ?: continue
            if (resolver.isTypeParameterInScope(name, entry.textRange.startOffset)) continue
            // The whole written name, from where it is written: a nested `FinalNested` or a qualified `B.Inner`.
            val fqn = entry.typeReference?.let { classifierFqnOf(it, resolver) } ?: continue
            if (service.isFinalType(fqn) != true) continue // open/abstract/sealed/interface/unknown → back off
            val r = (entry.typeReference ?: entry).textRange // underline just the type name, not its `()`
            out += Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "This type is final, so it cannot be extended.", KotlinDiagnosticCodes.FINAL_SUPERTYPE,
            )
        }
        return out
    }

    /** Validate a `@Preview` composable: the target must be `@Composable`, and a previewed composable must have
     *  no required value parameters (each must default or be fed by `@PreviewParameter`) or it can't be rendered.
     *  Best-effort and conservative (detects direct `@Preview` + built-in MultiPreview annotations by name). */
    private fun previewMisuse(fn: KtNamedFunction): Diagnostic? {
        val previewAnn = fn.annotationEntries.firstOrNull { e ->
            val n = e.shortName?.asString()
            n == "Preview" || (n != null && n in dev.ide.lang.kotlin.interp.PreviewConstants.builtinMultiPreviews)
        } ?: return null
        if (fn.annotationEntries.none { it.shortName?.asString() == "Composable" }) {
            val r = previewAnn.textRange
            return Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.WARNING,
                "A @Preview function must be annotated @Composable to render",
                KotlinDiagnosticCodes.PREVIEW_NOT_COMPOSABLE,
            )
        }
        val unfed = fn.valueParameters.firstOrNull { p ->
            p.defaultValue == null && p.annotationEntries.none { it.shortName?.asString() == "PreviewParameter" }
        } ?: return null
        val r = unfed.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.WARNING,
            "Preview parameter '${unfed.name}' has no default and no @PreviewParameter — the preview can't be rendered",
            KotlinDiagnosticCodes.PREVIEW_PARAMETERS,
        )
    }

    // --- inheritance / override correctness (all resolution-gated; see KotlinResolver.inheritanceProblems) ---

    /**
     * The class/object inheritance diagnostics in one pass: unimplemented inherited abstract members (concrete
     * declarations only), an `override` that overrides nothing, a member that hides an inherited one but is
     * missing `override`, and an `override` whose `suspend`-ness contradicts the member it overrides.
     * Conservative throughout — [KotlinResolver.inheritanceProblems] backs off (emits nothing) whenever the
     * supertype closure can't be resolved, so the parse-only model never false-positives.
     */
    /** Whether the abstract member [m] is declared in a CLASS (not an interface, not an enum): K2's
     *  `isFromInterfaceOrEnum` negated. An owner that cannot be told counts as an interface, the common case. */
    private fun declaredInAbstractClass(m: KotlinSymbol, resolver: KotlinResolver): Boolean {
        val decl = (m.declaration() as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi
        val psiOwner = (decl as? KtElement)?.getStrictParentOfType<KtClassOrObject>()
        if (psiOwner != null) return psiOwner is KtClass && !psiOwner.isInterface() && !psiOwner.isEnum()
        val fqn = m.declaringClassFqn?.replace('$', '.') ?: (m.owner?.type as? KotlinType)?.qualifiedName ?: return false
        if (service.isInterfaceType(fqn) != false) return false
        return service.enumConstantsOf(fqn).isEmpty()
    }

    private fun inheritanceDiagnostics(cls: KtClassOrObject, resolver: KotlinResolver, out: MutableList<Diagnostic>) {
        if (cls is KtEnumEntry) return // an enum entry's abstract impls belong to the enum constant's own body
        val report = resolver.inheritanceProblems(cls, concrete = isConcreteImplementor(cls))
        if (report.isEmpty) return
        // K2 tells an abstract CLASS's member apart from an interface's (or an enum's): two diagnostics, so a
        // suppression or a test directive naming one leaves the other.
        val (fromClass, fromInterface) = report.missing.partition { declaredInAbstractClass(it, resolver) }
        for ((missing, code) in listOf(
            fromInterface to KotlinDiagnosticCodes.ABSTRACT_NOT_IMPLEMENTED,
            fromClass to KotlinDiagnosticCodes.ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED,
        )) {
            if (missing.isEmpty()) continue
            val names = missing.joinToString(", ") { if (it.kind == SymbolKind.METHOD) "${it.name}()" else it.name }
            val word = if (missing.size == 1) "member" else "members"
            val noun = if (cls is KtObjectDeclaration) "Object" else "Class"
            out += Diagnostic(
                declNameRange(cls), Severity.ERROR,
                "$noun '${cls.name ?: "<anonymous>"}' must implement abstract $word: $names",
                code,
            )
        }
        report.overridesNothing.forEach { m ->
            out += Diagnostic(
                memberNameRange(m), Severity.ERROR,
                "'${m.name}' overrides nothing", KotlinDiagnosticCodes.NOTHING_TO_OVERRIDE,
            )
        }
        report.needsOverride.forEach { (m, _) ->
            out += Diagnostic(
                memberNameRange(m), Severity.ERROR,
                "'${m.name}' hides a supertype member and must be marked with the 'override' modifier",
                KotlinDiagnosticCodes.OVERRIDE_REQUIRED,
            )
        }
        report.overridesFinal.forEach { (m, superMember) ->
            val where = superMember.declaringClassFqn?.let { " in '${it.substringAfterLast('.')}'" } ?: ""
            out += Diagnostic(
                memberNameRange(m), Severity.ERROR,
                "'${m.name}'$where is final and cannot be overridden", KotlinDiagnosticCodes.OVERRIDING_FINAL,
            )
        }
        report.overrideCandidates.forEach { (m, candidates) -> overrideReturnTypeMismatch(m, candidates, resolver)?.let { out += it } }
        report.weakenedAccess.forEach { (m, superMember, theirs) ->
            // A narrowed setter is flagged on the setter's own visibility keyword.
            val owner: dev.ide.kotlin.syntax.psi.KtModifierListOwner = if (theirs == "public setter") (m as KtProperty).setter ?: m else m
            val mod = owner.modifierList?.let {
                it.getModifier(KtTokens.PRIVATE_KEYWORD) ?: it.getModifier(KtTokens.PROTECTED_KEYWORD) ?: it.getModifier(KtTokens.INTERNAL_KEYWORD)
            }
            val r = (mod ?: m).textRange
            // `internal` and `protected` are not comparable: overriding one with the other changes access.
            val verb = if (theirs == "public" || theirs == "public setter") "weaken" else "change"
            val where = (superMember.owner?.name ?: superMember.declaringClassFqn?.substringAfterLast('.'))?.let { " in '$it'" } ?: ""
            out += Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "Cannot $verb access privilege ${mod?.text ?: "it"} for '${m.name}'$where", KotlinDiagnosticCodes.CANNOT_WEAKEN_ACCESS,
            )
        }
        report.suspendMismatch.forEach { (m, superMember) ->
            val (self, other) =
                if (superMember.isSuspend) "Non-suspend" to "suspend" else "Suspend" to "non-suspend"
            // The compiler's own wording, down to naming the overridden member by its rendered signature; the
            // declaring class is named only when the symbol carries it (a binary member always does).
            val suspendPrefix = if (superMember.isSuspend) "suspend " else ""
            val rendered = superMember.signature?.let { "${suspendPrefix}fun ${superMember.name}$it" } ?: superMember.name
            val where = superMember.declaringClassFqn?.let { " defined in '$it'" } ?: ""
            out += Diagnostic(
                memberNameRange(m), Severity.ERROR,
                "$self function '${m.name}' cannot override $other function '$rendered'$where",
                KotlinDiagnosticCodes.SUSPEND_OVERRIDE,
            )
        }
    }

    /** A concrete, instantiable declaration that MUST implement its inherited abstract members — a plain class
     *  or any object; NOT an interface / abstract / sealed / enum / annotation class / `expect` declaration. */
    private fun isConcreteImplementor(cls: KtClassOrObject): Boolean {
        if (cls.hasModifier(KtTokens.EXPECT_KEYWORD)) return false
        return when (cls) {
            is KtObjectDeclaration -> true
            is KtClass -> !cls.isInterface() && !cls.isEnum() && !cls.isAnnotation() &&
                !cls.hasModifier(KtTokens.ABSTRACT_KEYWORD) && !cls.hasModifier(KtTokens.SEALED_KEYWORD)
            else -> false
        }
    }

    /** A constructor call `Type(...)` on an `interface` or `abstract`/`sealed` class — which cannot be created.
     *  Conservative: fires only when [Type] resolves to a known non-instantiable type, has no companion object
     *  (a companion `invoke` would make the call valid), is not a SAM conversion, and is not shadowed by a
     *  same-named factory FUNCTION. */
    private fun abstractInstantiation(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
        // `Expect<Int>::and`: a generic type on the left of `::` parses as a call with type arguments and no
        // argument list. Nothing is constructed.
        if (call.valueArgumentList == null && call.lambdaArguments.isEmpty()) return null
        // A factory FUNCTION of the same name (`MutableList(…)`, a user factory) means this is a call, not a
        // constructor — callTargets surfaces it as a METHOD. Only flag a pure constructor call. This exclusion
        // is checked FIRST because it is the cheap one: `callTargets` is memoized per snapshot (the
        // applicability checks earlier in `sem.call` already populated it), whereas the type resolution below
        // is not — and every ORDINARY call (`repaint()`, `g.drawString(…)`, `println(…)`) binds to a method, so
        // running the type probes on it only to discard the answer was the check's whole cost. Same condition,
        // same verdict as when it ran last; only the order changed.
        if (runCatching { resolver.callTargets(call) }.getOrDefault(emptyList()).any { it.kind == SymbolKind.METHOD }) return null
        val name = callee.getReferencedName()
        // WITH the enclosing class: a nested type is reached by its simple name from inside its owner, and
        // dropping that argument sends the lookup straight past it to whatever else answers to the name. The
        // stdlib's `UByteArray` -- which declares a nested `class Iterator` and calls `Iterator(storage)` --
        // was told it could not instantiate an interface, because `kotlin.collections.Iterator` is what the
        // file-level lookup found.
        // QUALIFIED first, when the call is one: `Field.Number(…)` names `Field`'s nested `Number`, and
        // resolving only the selector sends the lookup to whatever else answers to `Number` -- here
        // `kotlin.Number`, which is abstract, so a perfectly ordinary sealed hierarchy was told it could not
        // be instantiated. A nested type whose simple name is a built-in's (`Number`, `Error`, `Function`)
        // is exactly what a sealed UI/result hierarchy is made of.
        val qualified = (call.parent as? KtQualifiedExpression)
            ?.takeIf { it.selectorExpression === call }
            ?.receiverExpression?.text?.trim()
            ?.takeIf { it.isNotEmpty() && it.none { c -> c == '(' || c == ' ' } }
            ?.let { "$it.$name" }
        val fqn = qualified?.let { service.resolveTypeName(it, resolver.fileContext, enclosingClassFqnOf(callee)) }
            ?.takeIf { service.isKnownType(it) }
            ?: service.resolveTypeName(name, resolver.fileContext, enclosingClassFqnOf(callee))
            ?: return null
        if (service.isNonInstantiableType(fqn) != true) return null
        if (service.typeHasCompanionObject(fqn)) return null
        // An aliased import (`import b.I as I2`) binds the alias to EVERY declaration named `b.I`, a top-level
        // `fun I()` included, and `I2()` then calls that function: an interface has no constructor to compete.
        if (qualified == null) resolver.fileContext.imports.firstOrNull { !it.isStar && it.alias == name }?.let { imp ->
            if (service.topLevelByName(imp.lastSegment).any { it.kind == SymbolKind.METHOD && it.packageName == imp.packageName }) return null
        }
        // SAM conversion: `Runnable { … }`, `Comparator(::cmp)`, `OnClickListener { … }` build a functional-
        // interface instance from a single function value — valid Kotlin (any Java single-abstract-method
        // interface; a Kotlin `fun interface`). Only INTERFACES are SAM-convertible (an abstract class with a
        // trailing lambda is still an error), so back off only when the callee is an interface invoked with a
        // lone functional argument.
        if (service.isInterfaceType(fqn) == true && (isSamConversion(call) || isFunctionValueArgument(call, resolver))) return null
        val r = callee.textRange
        // K2's two wordings: INTERFACE_AS_FUNCTION for an interface, CREATING_AN_INSTANCE_OF_ABSTRACT_CLASS else.
        val message = if (service.isInterfaceType(fqn) == true) "Interface '$name' does not have constructors"
        else "Cannot create an instance of an abstract class '$name'"
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR, message, KotlinDiagnosticCodes.ABSTRACT_INSTANTIATION,
        )
    }

    /** A SAM conversion: the call's SOLE argument is a function value — a lambda (`Runnable { … }`), a callable
     *  reference (`Comparator(::cmp)`), or an anonymous function (`Runnable(fun() { … })`). Those forms are only
     *  meaningful as a SAM conversion / functional argument, so a functional interface is being constructed. */
    /** A SAM constructor handed a function-typed VALUE rather than a literal: `MyRunnable(x)` where
     *  `val x = { i: Int -> i > 1 }`, `Comparator(comparatorFun)` for a `(Int, Int) -> Int` parameter. */
    private fun isFunctionValueArgument(call: KtCallExpression, resolver: KotlinResolver): Boolean {
        val arg = call.valueArguments.singleOrNull()?.getArgumentExpression() ?: return false
        // An argument of unknown type may well be a function value: back off rather than call it abstract.
        val t = runCatching { resolver.inferType(arg) }.getOrNull() ?: return true
        return TypeRendering.isFunctionType(t.qualifiedName) || t.isExtensionFunctionType
    }

    private fun isSamConversion(call: KtCallExpression): Boolean {
        val args = call.valueArguments // includes the trailing lambda argument
        val arg = args.singleOrNull()?.getArgumentExpression() ?: return false
        return arg is KtLambdaExpression ||
            arg is KtCallableReferenceExpression ||
            (arg is KtNamedFunction && arg.name == null)
    }

    /**
     * A CLASSIFIER (a class/interface) used as a VALUE without being initialized — the reported `columns =
     * GridCells.Fixed` (where `Fixed` is a `class Fixed(count: Int)`), or a bare `val x = Foo`. A class name in
     * value position is not itself a value: it must be instantiated (`GridCells.Fixed(2)`); only a class WITH a
     * companion object refers to that companion. The compiler's "Classifier 'X' does not have a companion object,
     * and thus must be initialized here". Conservative — fires only when the reference CONFIDENTLY resolves to a
     * known classifier that is neither an object, a companion, nor a companion-bearing class, sits in a plain
     * value position (not a constructor call, a further `.member`/`::` access, a type reference, or an import),
     * and — for a bare name — is not shadowed by a value binding in scope.
     */
    private fun classifierUsedAsValue(ref: KtNameReferenceExpression, resolver: KotlinResolver): Diagnostic? {
        val name = ref.getReferencedName()
        // Classifiers are conventionally capitalized; the gate keeps this off the hot path for the many lowercase
        // value reads (locals, properties, calls) that can never be a classifier.
        if (name.isEmpty() || !name[0].isUpperCase() || name == "Companion") return null
        if (inImportOrPackage(ref) || inTypeReference(ref)) return null
        if (ref.parent is KtInstanceExpressionWithLabel) return null // this/super
        if (hasAncestor(ref) { it is KtAnnotationEntry }) return null

        // The full value expression + the name to resolve: for `Outer.Inner` it's the enclosing dot-qualified
        // expression ("Outer.Inner"); for a bare `Foo` it's the reference itself.
        val parent = ref.parent
        val full: KtExpression
        val qualifiedName: String
        when {
            parent is KtDotQualifiedExpression && parent.selectorExpression === ref -> { full = parent; qualifiedName = parent.text }
            parent is KtQualifiedExpression && parent.selectorExpression === ref -> return null // `a?.X` selector
            parent is KtQualifiedExpression && parent.receiverExpression === ref -> return null // `X.member` — X is a receiver
            else -> { full = ref; qualifiedName = name }
        }
        // Value-position guards on the FULL expression: not a call callee, a further-member receiver, a `::`
        // reference, or inside a type reference.
        val fp = full.parent
        if (fp is KtCallExpression && fp.calleeExpression === full) return null              // `Foo(...)` / `X.Y(...)`
        if (fp is KtQualifiedExpression && fp.receiverExpression === full) return null        // `X.Y.more`
        if (fp is KtDoubleColonExpression) return null               // `Foo::class` / `Foo::member`
        if (inTypeReference(full)) return null
        // The subject of a `where T : A` constraint names a type parameter, not a value.
        if (fp is dev.ide.kotlin.syntax.psi.KtTypeConstraint) return null

        // Resolve to a classifier; back off unless it is confidently a known class that is NOT a valid value.
        // The ENCLOSING class is passed so a NESTED declaration wins over a same-named one at file/package
        // level, as Kotlin scopes it: a nested `object Cfg` beside a top-level `class Cfg` used to resolve to
        // the class, and every read of the object was flagged as a classifier used as a value.
        val fqn = runCatching {
            service.resolveTypeName(qualifiedName, resolver.fileContext, resolver.enclosingClassFqn(ref.textRange.startOffset))
        }.getOrNull() ?: return null
        if (!service.isKnownType(fqn)) return null
        if (service.isObject(fqn) || service.typeHasCompanionObject(fqn)) return null
        if (fqn.substringAfterLast('.') == "Companion") return null

        // A bare name might be shadowed by a value in scope (a local/param, an enclosing member, an in-scope
        // top-level value/function, or a local type) — then it's a legitimate value read, not a classifier. A
        // qualified `X.Y` can't be shadowed this way.
        if (full === ref) {
            val off = ref.textRange.startOffset
            if (resolver.localsAt(off, name).isNotEmpty()) return null
            if (resolver.enclosingClassMembersContain(off, name)) return null
            if (resolver.localTypesInScope(off).containsKey(name)) return null
            // A value brought in by a star import of a class (`import TestEnum.*`, an enum entry `Annotation`).
            if (resolver.importedSingletonMembers(name, exactName = true).any { it.name == name && it.kind != SymbolKind.METHOD }) return null
            if (service.topLevelByName(name).any {
                    (it.kind == SymbolKind.FIELD || it.kind == SymbolKind.METHOD) && resolver.topLevelInScope(it, resolver.fileContext)
                }
            ) return null
        }

        // A PROPERTY of the receiver's value outranks a nested classifier in value position: `D.E` where
        // `object D { class E }` and `val D.E get() = ""` reads the property (K2's qualifier priority).
        if (full is KtDotQualifiedExpression) resolver.inferType(full.receiverExpression)?.let { recv ->
            if (service.membersNamed(recv.qualifiedName, recv.typeArguments, name)
                    .any { it.name == name && it.kind == SymbolKind.FIELD && (!it.isExtension || extensionInScope(it, resolver.fileContext)) }
            ) return null
        }
        val r = full.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Classifier '$name' does not have a companion object, and thus must be initialized here",
            KotlinDiagnosticCodes.CLASSIFIER_AS_VALUE,
        )
    }

    /**
     * A FUNCTION name used as a VALUE without being invoked: a bare `LazyColumn` / `remember` / `foo` in value
     * position where a call was meant (`LazyColumn` must be `LazyColumn()`; a function is a value only through a
     * `::` reference). The compiler's "Function invocation 'X(...)' expected". Conservative, the complement of
     * [classifierUsedAsValue]: it fires only when the bare reference sits in a plain value position (not a call
     * callee, a `::` reference, a qualified receiver/selector, a type/import/annotation, `this`/`super`), and the
     * name resolves CONFIDENTLY and EXCLUSIVELY to a function: a same-file top-level `fun`, or an in-scope
     * top-level function, with NO competing value binding of the same name (a local/param, an enclosing-class
     * member, an implicit-receiver member, a local type, a same-file property/class, or a known classifier).
     * Member functions of `this` used bare are a deliberate conservative MISS (an enclosing/implicit member of
     * unknown kind backs the check off, so a member VALUE read is never mis-flagged).
     */
    private fun functionUsedAsValue(ref: KtNameReferenceExpression, resolver: KotlinResolver): Diagnostic? {
        val name = ref.getReferencedName()
        if (name.isEmpty()) return null
        if (inImportOrPackage(ref) || inTypeReference(ref)) return null
        if (ref.parent is KtInstanceExpressionWithLabel) return null // this/super
        if (hasAncestor(ref) { it is KtAnnotationEntry }) return null
        // Value-position guards: not a call callee (`f(...)`), a `::` reference, a qualified receiver/selector, or
        // a named-argument label. Any OTHER position is a value read, where a bare function name is illegal.
        val parent = ref.parent
        if (parent is KtCallExpression && parent.calleeExpression === ref) return null
        if (parent is KtQualifiedExpression) return null
        if (parent is KtCallableReferenceExpression) return null
        if (parent is KtDoubleColonExpression) return null
        if (parent is KtValueArgumentName) return null

        val off = ref.textRange.startOffset
        val ctx = resolver.fileContext
        // Resolve [name] in value position and classify EVERY candidate: a VALUE (a property, a parameter/local
        // `val`/`var`, a local class/object, a known type) makes this a legitimate read → back off; a FUNCTION (a
        // top-level / member / in-scope extension function) makes it an un-invoked call. Flag ONLY when there is a
        // function candidate AND no value candidate — so a bare member/extension function (`setContent` inside a
        // ComponentActivity) IS flagged, while a bare property read (`dp`, a member `val`) is never mis-flagged.
        var function = false
        for (local in resolver.localsAt(off, name)) {
            if (local.kind == SymbolKind.METHOD) function = true else return null // a local `fun` vs a `val`/param
        }
        if (resolver.isTypeParameterInScope(name, off)) return null        // a reified `T` in value position
        if (resolver.localTypesInScope(off).containsKey(name)) return null  // a local class/object (a classifier)
        // A known classifier of this name is the [classifierUsedAsValue] case (or a valid object read), not ours.
        // Resolved from where it is written: a nested `object NoLocation` is in scope through its outer classes.
        if (service.resolveTypeName(name, ctx, enclosingClassFqnOf(ref))?.let { service.isKnownType(it) } == true) return null

        // Same-file top-level declarations (the disk model can lag the live buffer): a property/object/class of
        // this name is a value → back off; a same-file `fun` is a function candidate.
        val sameFile = ref.containingKtFile.declarations.filter {
            it is KtNamedDeclaration && it.name == name
        }
        if (sameFile.any { it !is KtNamedFunction }) return null
        if (sameFile.any { it is KtNamedFunction }) function = true

        // Members of an implicit `this` (enclosing class, apply/with/run receiver) plus extensions in scope on
        // it: a member/extension PROPERTY of this name is a value read → back off; a function is a candidate.
        // Only in-scope extensions count (an un-imported one is unresolved — its own diagnostic — never here).
        for (recv in resolver.implicitReceiversAt(off)) {
            val candidates = service.membersNamedForCheck(recv.qualifiedName, recv.typeArguments, name)
                .filter { !it.isExtension || extensionInScope(it, ctx) } +
                resolver.scopeMemberExtensions(off, recv, name, exactName = true).filter { it.name == name }
            for (c in candidates) if (c.kind == SymbolKind.METHOD) function = true else return null
        }
        // Enclosing-class members of the LIVE buffer, kind-aware (a member `val`/ctor-param/enum const → value).
        when (resolver.enclosingClassMemberKind(off, name)) {
            true -> function = true
            false -> return null
            null -> {}
        }

        // In-scope top-level callables of this name: a top-level `val` is a value read → back off; only functions
        // are candidates. A not-yet-built index returns nothing, so no candidate is found and the check backs off.
        val topLevels = service.topLevelByName(name)
            .filter { Modifier.PRIVATE !in it.modifiers && resolver.topLevelInScope(it, ctx) }
        if (topLevels.any { it.kind != SymbolKind.METHOD }) return null
        if (topLevels.isNotEmpty()) function = true

        // No function candidate → it's unresolved (its own diagnostic) or a form we don't model.
        if (!function) return null

        val r = ref.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Function invocation '$name(...)' expected",
            KotlinDiagnosticCodes.FUNCTION_CALL_EXPECTED,
        )
    }

    /** The class/object NAME identifier range (for an anonymous object, a short range over its `object` keyword). */
    internal fun declNameRange(cls: KtClassOrObject): TextRange {
        cls.nameIdentifier?.let { return TextRange(it.textRange.startOffset, it.textRange.endOffset) }
        val s = cls.textRange.startOffset
        return TextRange(s, minOf(s + 6, cls.textRange.endOffset))
    }

    internal fun memberNameRange(m: KtCallableDeclaration): TextRange {
        val r = (m.nameIdentifier ?: m).textRange
        return TextRange(r.startOffset, r.endOffset)
    }

    /** Emit unused-local / var-could-be-val for every LOCAL property anywhere in [root]'s subtree. These read
     *  sibling statements (an unused `val` becomes used by an edit elsewhere in the block), so they live OUTSIDE
     *  the per-statement cache and are recomputed over the whole function on any body edit. Cheap (PSI name
     *  scans, no resolution). */
    fun localDeclarationChecks(root: KtElement, out: MutableList<Diagnostic>) {
        fun rec(p: KtElement) {
            if (p is KtProperty && p.parent is KtBlockExpression) {
                unusedLocal(p)?.let { out += it }
                varCouldBeVal(p)?.let { out += it }
            }
            var c = p.firstChild
            while (c != null) { rec(c); c = c.nextSibling }
        }
        rec(root)
    }

    /** Unused `private` declarations — a whole-file check (its used-ness depends on references ANYWHERE in the
     *  file, so it can't be cached per declaration). Recurses the file flagging each private decl absent from
     *  [refNames]; locals can't carry a visibility modifier, so only top-level/member declarations match. */
    private fun unusedPrivateDeclarations(file: KtFile, refNames: Set<String>, out: MutableList<Diagnostic>) {
        // Found from each `private` keyword in the text rather than by walking the tree: a walk reads every
        // function body in the file (a local class's members can be private too), and on a lazily parsed file
        // that expands all of them on every edit. The keywords come in document order, as the walk visited them.
        val text = file.text
        var last: KtElement? = null
        var at = text.indexOf(PRIVATE, 0)
        while (at >= 0) {
            var token = file.findElementAt(at)
            if (token != null && token.textOffset == at && token.elementType == KtTokens.PRIVATE_KEYWORD) {
                // The keyword token sits in a node of its own type, which the modifier list holds.
                while (token!!.parent?.elementType == KtTokens.PRIVATE_KEYWORD) token = token.parent
                val decl = (token.parent as? KtModifierList)?.parent
                if (decl !== last && decl is KtNamedDeclaration && (decl is KtProperty || decl is KtNamedFunction) && isPrivateDeclaration(decl)) {
                    last = decl
                    unusedPrivate(decl, refNames)?.let { out += it }
                }
            }
            at = text.indexOf(PRIVATE, at + PRIVATE.length)
        }
    }

    /** Every identifier referenced in the file body (outside import/package directives), for the
     *  unused-import and unused-private checks. A declaration's own name identifier is NOT a reference. */
    private fun referencedNames(file: KtFile): Set<String> = HashSet<String>().also { referencedNamesIn(file, it) }

    /** [referencedNames] over [root]'s subtree, into [names]. */
    fun referencedNamesIn(root: KtElement, names: MutableSet<String>) {
        if (root is KtImportDirective || root is KtPackageDirective) return
        // KtSimpleNameExpression covers plain references AND operation references (`a shl b` → `shl`),
        // so an infix function imported and used as an operator still counts as referenced.
        if (root is KtSimpleNameExpression) names += root.getReferencedName()
        var c = root.firstChild
        while (c != null) { referencedNamesIn(c, names); c = c.nextSibling }
    }

    /**
     * Same-scope redeclarations among [decls] — `val x = 1; val x = 2`, two properties of the same name, or
     * two functions with the same name AND signature (receiver + parameter types; overloads that differ in
     * parameter types are fine). Conservative: keys are textual (`Int` ≠ `kotlin.Int` won't merge), classes/
     * objects/enum entries and property-vs-function clashes are left alone. Every member of a clashing group
     * is flagged (matching the editor underlining each).
     */
    private fun duplicateDeclarations(decls: List<KtDeclaration>): List<Diagnostic> {
        // Not `size < 2`: a single destructuring (`val (x, x) = …`) can conflict with itself across its entries.
        if (decls.isEmpty()) return emptyList()
        val byKey = LinkedHashMap<String, MutableList<KtNamedDeclaration>>()
        fun record(key: String, d: KtNamedDeclaration) { byKey.getOrPut(key) { ArrayList() }.add(d) }
        for (d in decls) {
            when (d) {
                // A destructuring `val (a, b) = …` binds each entry as a local in the property namespace, so an
                // entry clashes with a same-scope `val`/other entry of that name (`val a = …; val (a, b) = …`, or
                // `val (a, a) = …`). `_` is the ignore hole — never a real binding, so it never conflicts.
                is KtDestructuringDeclaration -> d.entries.forEach { e ->
                    val name = e.name
                    if (e.nameIdentifier != null && name != null && name != "_") record("P::$name", e)
                }
                is KtProperty -> {
                    val name = d.name
                    // `val _ = …` is the ignore hole (a discarded value), never a real binding — never conflicts.
                    if (d.nameIdentifier != null && name != null && name != "_")
                        record("P:${d.receiverTypeReference?.text ?: ""}:$name", d)
                }
                // A primary constructor's `val`/`var` parameter (passed in by the class-body caller) is a property,
                // and so is an enum entry: both share the plain property namespace.
                is KtParameter -> if (d.hasValOrVar() && d.nameIdentifier != null) d.name?.let { record("P::$it", d) }
                is KtEnumEntry -> if (d.nameIdentifier != null) d.name?.let { record("P::$it", d) }
                is KtNamedFunction -> {
                    val name = d.name
                    // `vararg` is PART of the signature, not decoration on it: `maxOf(a: Int, b: Int)` and
                    // `maxOf(a: Int, vararg other: Int)` are two legal overloads, and a key built from the
                    // parameter TYPES alone collapses them into one and reports both as conflicting. The
                    // stdlib's generated `_Comparisons.kt` pairs every numeric `minOf`/`maxOf` that way.
                    // Type parameters compare by their BOUNDS, and their count is part of the signature: `fun <T>
                    // foo(a: T)` and `fun <T : Number> foo(a: T)` are two overloads, as are `fun <T> foo()` and
                    // `fun foo()`. Keyed on the text alone, every pair of generic functions whose parameters happen
                    // to be written `T` read as one declaration twice.
                    // The types compare as K2 sees them: a type alias of this file expanded, annotations dropped, and
                    // a type parameter named by its position and bounds (`List<T1>` and `List<T2>` are one type).
                    if (d.nameIdentifier != null && name != null) {
                        val sig = OverloadSignature(this, d)
                        record("F<${d.typeParameters.size}>:${sig.key(d.receiverTypeReference?.text).takeIf { d.receiverTypeReference != null } ?: ""}:$name(${d.valueParameters.joinToString(",") { p -> (if (p.isVarArg) "vararg " else "") + sig.key(p.typeReference?.text) }})", d)
                    }
                }
                // Classifiers share one namespace: two classes, a class and an object, a class and a typealias.
                // (A class and a FUNCTION of the same name is the factory idiom, and is legal.)
                // An unnamed companion is named `Companion`, so two of them (or one beside an `object Companion`) clash.
                is KtClassOrObject -> if (d !is KtEnumEntry && (d.nameIdentifier != null || (d is KtObjectDeclaration && d.isCompanion())) &&
                    !d.hasModifier(KtTokens.EXPECT_KEYWORD) && !d.hasModifier(KtTokens.ACTUAL_KEYWORD)
                ) d.name?.let { record("C:$it", d) }
                is KtTypeAlias -> if (d.nameIdentifier != null && !d.hasModifier(KtTokens.ACTUAL_KEYWORD)) d.name?.let { record("C:$it", d) }
                else -> {}
            }
        }
        // A `@Deprecated(level = HIDDEN)` declaration is invisible to resolution, so it clashes with nothing, but
        // only among FINAL non-local declarations: K2 still reports the pair when either one is `open`/`abstract`
        // (an override could see both) and between local functions. A non-private interface member is open too.
        val groups = byKey.values.map { g ->
            val exempt = g.size > 1 && g.none { it.parent is KtBlockExpression } &&
                g.none {
                    it.hasModifier(KtTokens.OPEN_KEYWORD) || it.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
                        (((it.parent as? KtClassBody)?.parent as? KtClass)?.isInterface() == true && !it.hasModifier(KtTokens.PRIVATE_KEYWORD))
                }
            if (exempt) g.filterNot { isHiddenDeprecated(it) } else g
        }
        return conflicts(groups) + constructorFunctionConflicts(decls, byKey, groups) + propertyClassifierConflicts(byKey, groups)
    }

    /**
     * A property (or enum entry) and a classifier of the same name in one non-local scope (`val A = 10` beside
     * `object A`, `class FOO` beside `val FOO`): a bare `A` could be either, which the compiler reports as a
     * redeclaration of both. An extension property is reached through its receiver only, and does not count.
     */
    private fun propertyClassifierConflicts(
        byKey: Map<String, List<KtNamedDeclaration>>, groups: List<List<KtNamedDeclaration>>,
    ): List<Diagnostic> {
        val reported = groups.filter { it.size > 1 }.flatten().toHashSet()
        val out = ArrayList<Diagnostic>()
        for ((key, props) in byKey) {
            if (!key.startsWith("P::")) continue
            val name = key.removePrefix("P::")
            val classifiers = byKey["C:$name"] ?: continue
            if ((props + classifiers).any { it.parent is KtBlockExpression }) continue
            for (d in props + classifiers) {
                if (!reported.add(d)) continue
                out += conflictDiagnostic(d)
            }
        }
        return out
    }

    /**
     * A class's constructor and a function of the class's name with the same parameter types in one scope
     * (`class Test5(val x: Int)` beside `fun Test5(x: Int)`): both are called `Test5(1)`, so the compiler reports
     * each as a conflicting overload. A factory function whose parameters differ is the usual idiom and is fine.
     * Only a non-generic class is keyed (its constructors carry no type parameters of their own to compare), and
     * a function `@Deprecated(level = HIDDEN)` at the top level or in a class is invisible to the call, as it is
     * to [duplicateDeclarations]; the class's own deprecation does not hide its constructors. A type alias of such a
     * class in the same scope (`typealias CC = C` beside `fun CC(x: Int)`) is called the same way, and clashes too.
     */
    private fun constructorFunctionConflicts(
        decls: List<KtDeclaration>, byKey: Map<String, List<KtNamedDeclaration>>, groups: List<List<KtNamedDeclaration>>,
    ): List<Diagnostic> {
        val out = ArrayList<Diagnostic>()
        val reported = groups.filter { it.size > 1 }.flatten().toHashSet()
        // A type alias of a class of the same scope (`typealias CC = C`) is called like the class: `CC(1)`.
        val aliasesOf = HashMap<String, MutableList<KtTypeAlias>>()
        for (d in decls) {
            if (d !is KtTypeAlias || d.typeParameters.isNotEmpty() || d.nameIdentifier == null) continue
            val rhs = d.typeReference?.typeElement as? KtUserType ?: continue
            if (rhs.qualifier != null || rhs.typeArgumentList != null) continue
            rhs.referencedName?.let { aliasesOf.getOrPut(it) { ArrayList() } += d }
        }
        for (cls in decls) {
            if (cls !is KtClass || cls is KtEnumEntry || cls.isInterface() || cls.isAnnotation() || cls.isEnum() || cls.typeParameters.isNotEmpty()) continue
            if (cls.hasModifier(KtTokens.EXPECT_KEYWORD) || cls.hasModifier(KtTokens.ACTUAL_KEYWORD)) continue
            if (cls.nameIdentifier == null) continue
            val alias = cls.name?.let { aliasesOf[it] }.orEmpty()
            for (named in listOf<KtNamedDeclaration>(cls) + alias) {
                val name = named.name ?: continue
                val ctors = ArrayList<Pair<KtElement, List<KtParameter>>>()
                cls.primaryConstructor?.let { ctors += it to it.valueParameters }
                cls.secondaryConstructors.forEach { ctors += it to it.valueParameters }
                if (ctors.isEmpty()) ctors += cls to emptyList()
                val sig = OverloadSignature(this, cls.containingFile as? KtFile)
                for ((ctor, params) in ctors) {
                    if (params.any { it.typeReference == null }) continue
                    val key = "F<0>::$name(${params.joinToString(",") { p -> (if (p.isVarArg) "vararg " else "") + sig.key(p.typeReference?.text) }})"
                    val fns = byKey[key].orEmpty().filter { it is KtNamedFunction }
                        .filterNot { it.parent !is KtBlockExpression && isHiddenDeprecated(it) && !it.hasModifier(KtTokens.OPEN_KEYWORD) }
                    if (fns.isEmpty()) continue
                    if (ctor !is KtClass && (ctor as KtDeclaration).annotationEntries.any { it.shortName?.asString() == "Deprecated" && it.text.contains("HIDDEN") }) continue
                    val at = when {
                        named is KtTypeAlias -> named
                        ctor is KtClass -> ctor.nameIdentifier ?: ctor
                        ctor is KtPrimaryConstructor -> ctor
                        else -> (ctor as KtSecondaryConstructor).let { it.valueParameterList ?: it }
                    }
                    val r = at.textRange
                    if (named !is KtTypeAlias || reported.add(named)) {
                        out += Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Conflicting overloads: constructor of '$name'", KotlinDiagnosticCodes.CONFLICTING_DECLARATION)
                    }
                    for (f in fns) {
                        if (!reported.add(f)) continue
                        val fr = (f.nameIdentifier ?: f).textRange
                        out += Diagnostic(TextRange(fr.startOffset, fr.endOffset), Severity.ERROR, "Conflicting overloads: '$name'", KotlinDiagnosticCodes.CONFLICTING_DECLARATION)
                    }
                }
            }
        }
        return out
    }

    /** `@Deprecated(…, level = DeprecationLevel.HIDDEN)`: the declaration is invisible to resolution, so it
     *  clashes with nothing. */
    private fun isHiddenDeprecated(d: KtNamedDeclaration): Boolean =
        d.annotationEntries.any { it.shortName?.asString() == "Deprecated" && it.text.contains("HIDDEN") }

    /** Duplicate parameter names within one parameter list (`fun f(x: Int, x: String)`, `{ a, a -> }`). The
     *  `_` placeholder (an unused lambda parameter, `{ _, _ -> … }`) is the ignore hole, not a real binding, so
     *  repeats of it never conflict. */
    private fun duplicateParams(list: KtParameterList): List<Diagnostic> {
        if (list.parameters.size < 2) return emptyList()
        val byName = LinkedHashMap<String, MutableList<KtNamedDeclaration>>()
        for (p in list.parameters) {
            if (p.nameIdentifier == null) continue
            val name = p.name ?: continue
            if (name == "_") continue
            byName.getOrPut(name) { ArrayList() }.add(p)
        }
        return conflicts(byName.values)
    }

    /** Two constructors of one class with the same parameter types (`constructor()` written twice, or a secondary
     *  repeating the primary's types): conflicting overloads, whatever their defaults. */
    private fun duplicateConstructors(cls: KtClass): List<Diagnostic> {
        // A `@Deprecated(level = HIDDEN)` constructor is invisible to calls, and so clashes with nothing.
        fun hidden(d: KtDeclaration) = d.annotationEntries.any { it.shortName?.asString() == "Deprecated" && it.text.contains("HIDDEN") }
        val ctors = ArrayList<Pair<KtElement, List<KtParameter>>>()
        cls.primaryConstructor?.takeIf { !hidden(it) }?.let { ctors += it to it.valueParameters }
        cls.secondaryConstructors.filterNot { hidden(it) }.forEach { ctors += it to it.valueParameters }
        if (ctors.size < 2) return emptyList()
        val out = ArrayList<Diagnostic>()
        val groups = ctors.groupBy { (_, params) ->
            if (params.any { it.typeReference == null }) null
            else params.joinToString(",") { (if (it.isVarArg) "vararg " else "") + it.typeReference!!.text }
        }
        for ((key, group) in groups) {
            if (key == null || group.size < 2) continue
            for ((ctor, _) in group) {
                val at = (ctor as? KtSecondaryConstructor)?.let { it.valueParameterList ?: it } ?: ctor
                val r = at.textRange
                out += Diagnostic(
                    TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                    "Conflicting overloads: constructor of '${cls.name}'", KotlinDiagnosticCodes.CONFLICTING_DECLARATION,
                )
            }
        }
        return out
    }

    /** `fun <T, T> f()`, `class P<T, T>`: a type parameter declared twice in one list is a redeclaration. */
    private fun duplicateTypeParameters(owner: KtTypeParameterListOwner): List<Diagnostic> {
        val params = owner.typeParameters
        if (params.size < 2) return emptyList()
        return conflicts(params.filter { it.nameIdentifier != null && it.name != null }.groupBy { it.name }.values)
    }

    /** "Conflicting declarations" on [d]'s name, or on `companion object` for an unnamed companion. */
    private fun conflictDiagnostic(d: KtNamedDeclaration): Diagnostic {
        val named = d.nameIdentifier?.textRange
        val start = named?.startOffset ?: d.textRange.startOffset
        val end = named?.endOffset ?: (d as? KtObjectDeclaration)?.objectKeyword?.textRange?.endOffset ?: d.textRange.endOffset
        return Diagnostic(
            TextRange(start, end), Severity.ERROR,
            "Conflicting declarations: '${d.name}'", KotlinDiagnosticCodes.CONFLICTING_DECLARATION,
        )
    }

    private fun conflicts(groups: Collection<List<KtNamedDeclaration>>): List<Diagnostic> {
        val out = ArrayList<Diagnostic>()
        for (group in groups) {
            if (group.size < 2) continue
            for (d in group) out += conflictDiagnostic(d)
        }
        return out
    }

    /**
     * `val x = …; x = …` — assigning to an immutable binding. Conservative: only a plain `=` to a SIMPLE name
     * (not `this.x =`, not `x += …` which may desugar to a legal `plusAssign` on a `val`) that resolves to a
     * nearby local `val` or a parameter (function/lambda/for/catch, all immutable). Resolution stops
     * at the enclosing class so a (possibly `var`) member never trips it.
     */
    private fun valReassignment(expr: KtBinaryExpression): Diagnostic? {
        if (expr.operationToken != KtTokens.EQ) return null
        val lhs = expr.left as? KtNameReferenceExpression ?: return null
        val decl = nearestLocalDecl(lhs.getReferencedName(), lhs.textRange.startOffset, lhs) ?: return null
        val immutable = when (decl) {
            // A `val` WITHOUT an initializer permits one deferred assignment (`val x: Int; x = 1`), so only a
            // `val` that already has a value is truly un-reassignable. (Double deferred-assignment isn't caught.)
            is KtProperty -> !decl.isVar && (decl.hasInitializer() || decl.hasDelegate())
            is KtParameter -> true
            else -> false
        }
        if (!immutable) return null
        val r = lhs.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Val cannot be reassigned", KotlinDiagnosticCodes.VAL_REASSIGN)
    }

    /** `x++` / `x--` / `++x` / `--x` on a `val` local or parameter — inc/dec desugars to a reassignment, and
     *  (unlike `+=`, which can be a `plusAssign` on a `val`) there is NO operator that lets a `val` stand in, so
     *  this is always an error. Same immutable resolution as [valReassignment]; backs off at the class boundary. */
    private fun valIncDecReassignment(expr: KtUnaryExpression): Diagnostic? {
        if (expr.operationToken !in INCDEC) return null
        val ref = expr.baseExpression as? KtNameReferenceExpression ?: return null
        val decl = nearestLocalDecl(ref.getReferencedName(), ref.textRange.startOffset, ref) ?: return null
        val immutable = when (decl) {
            is KtProperty -> !decl.isVar && (decl.hasInitializer() || decl.hasDelegate())
            is KtParameter -> true
            else -> false
        }
        if (!immutable) return null
        val r = ref.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Val cannot be reassigned", KotlinDiagnosticCodes.VAL_REASSIGN)
    }

    /** An assignment whose left side can't be assigned to (Kotlin's VARIABLE_EXPECTED): `foo() = 1`, `5 = x`,
     *  `(a + b) = c`. Assignable targets are a name, an indexed access (`a[i]`), or a property selector (`a.b`);
     *  a call, a literal, or anything else is not. (A `val` reassignment to a NAME is a separate check.) */
    private fun variableExpected(e: KtBinaryExpression, resolver: KotlinResolver): Diagnostic? {
        if (e.operationToken != KtTokens.EQ && e.operationToken !in ASSIGN_OPS) return null
        val lhs = e.left?.let { unwrapParen(it) } ?: return null
        val assignable = when (lhs) {
            is KtNameReferenceExpression -> true
            is KtArrayAccessExpression -> true
            is KtQualifiedExpression -> lhs.selectorExpression is KtNameReferenceExpression // `a.b` yes, `a.b()` no
            else -> false
        }
        if (assignable) return null
        // A COMPOUND assignment does not need an assignable target. `a += b` is `a.plusAssign(b)` whenever the
        // left side's type declares that operator, and only falls back to `a = a + b` when it does not -- so
        // `out.getOrPut(k) { HashSet() } += v`, which mutates the set the call returned, is ordinary Kotlin and
        // was being reported as "Variable expected". Whether a `plusAssign` exists is a type question this
        // check does not ask, so it backs off for everything but a LITERAL, which can never have one.
        if (e.operationToken != KtTokens.EQ && lhs !is KtConstantExpression) return null
        // `1 += f()` is `1.plusAssign(f())` when an `operator fun Int.plusAssign` is in scope, and needs no variable:
        // K2 resolves the assign operator first and falls back to `1 = 1 + f()` only when there is none. Only a
        // FUNCTION is an operator (a property of function type named `plusAssign` is NOT_FUNCTION_AS_OPERATOR).
        if (e.operationToken != KtTokens.EQ) {
            val assignOp = COMPOUND_ASSIGN_OPERATOR_NAMES[e.operationToken] ?: return null
            val type = resolver.inferType(lhs) ?: return null
            val ctx = resolver.fileContext
            if (service.membersNamedForCheck(type.qualifiedName, type.typeArguments, assignOp)
                    .any { it.name == assignOp && it.kind == SymbolKind.METHOD && (!it.isExtension || extensionInScope(it, ctx)) }
            ) return null
        }
        val r = lhs.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Variable expected", KotlinDiagnosticCodes.VARIABLE_EXPECTED)
    }

    private val COMPOUND_ASSIGN_OPERATOR_NAMES = mapOf(
        KtTokens.PLUSEQ to "plusAssign", KtTokens.MINUSEQ to "minusAssign", KtTokens.MULTEQ to "timesAssign",
        KtTokens.DIVEQ to "divAssign", KtTokens.PERCEQ to "remAssign",
    )

    /** Non-last statements in [block] whose value is unused and which have no side effect — a bare name reference,
     *  a bare literal, or a comparison (`a == b`, `a < b`). Only NON-last statements, so a block's trailing value
     *  expression is never flagged; qualified reads / calls are excluded (a getter could have an effect). */
    private fun unusedExpressions(block: KtBlockExpression): List<Diagnostic> {
        val stmts = block.statements
        if (stmts.size < 2) return emptyList()
        val out = ArrayList<Diagnostic>()
        for (i in 0 until stmts.lastIndex) {
            val st = stmts[i]
            val pure = when (val e = unwrapParen(st)) {
                is KtNameReferenceExpression -> true
                is KtConstantExpression -> true
                is KtBinaryExpression -> e.operationToken in COMPARISON_OPS
                else -> false
            }
            if (pure) {
                val r = st.textRange
                out += Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, "The expression is unused", KotlinDiagnosticCodes.UNUSED_EXPRESSION)
            }
        }
        return out
    }

    /** Two `when` branches with the same CONSTANT-like condition (`1 -> …; 1 -> …`, `Color.RED -> …; Color.RED -> …`):
     *  the later one is dead. Restricted to deterministic conditions (literals, name/enum-constant references) so a
     *  possibly-side-effecting call condition is never flagged. */
    private fun duplicateWhenBranches(w: KtWhenExpression): List<Diagnostic> {
        val seen = HashSet<String>()
        val out = ArrayList<Diagnostic>()
        for (entry in w.entries) {
            if (entry.isElse) continue
            for (cond in entry.conditions) {
                if (cond !is KtWhenConditionWithExpression) continue
                val expr = cond.expression?.let { unwrapParen(it) } ?: continue
                val constant = when (expr) {
                    is KtConstantExpression -> true
                    is KtNameReferenceExpression -> true
                    is KtQualifiedExpression -> expr.selectorExpression is KtNameReferenceExpression // Enum.X
                    is KtStringTemplateExpression -> expr.entries.all { it is KtLiteralStringTemplateEntry }
                    else -> false
                }
                if (!constant) continue
                if (!seen.add(expr.text)) {
                    val r = cond.textRange
                    out += Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, "Duplicate branch condition '${expr.text}'", KotlinDiagnosticCodes.DUPLICATE_WHEN_BRANCH)
                }
            }
        }
        return out
    }

    /** `g()++` / `5++` — an increment/decrement of something that can't be assigned to (Kotlin's VARIABLE_EXPECTED).
     *  Assignable operands (name / `a[i]` / `a.b`) are fine; a `val` operand is the separate [valIncDecReassignment]. */
    private fun incrementTargetExpected(expr: KtUnaryExpression): Diagnostic? {
        if (expr.operationToken !in INCDEC) return null
        val operand = expr.baseExpression?.let { unwrapParen(it) } ?: return null
        val assignable = when (operand) {
            is KtNameReferenceExpression -> true
            is KtArrayAccessExpression -> true
            is KtQualifiedExpression -> operand.selectorExpression is KtNameReferenceExpression
            else -> false
        }
        if (assignable) return null
        val r = operand.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Variable expected", KotlinDiagnosticCodes.VARIABLE_EXPECTED)
    }

    /** A misuse of the `const` modifier — Kotlin's const errors. Purely syntactic: `const` on a `var`, on a local
     *  variable, on an extension property, with a custom getter/delegate, without an initializer, or with an
     *  initializer that clearly isn't a compile-time constant (a call / constructor / complex expression). A bare
     *  name / `Enum.X` / arithmetic-of-literals initializer is left alone (it may be another `const val`). */
    private fun constMisuse(prop: KtProperty): Diagnostic? {
        val mod = prop.modifierList?.getModifier(KtTokens.CONST_KEYWORD) ?: return null
        val r = mod.textRange
        fun d(msg: String) = Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, msg, KotlinDiagnosticCodes.CONST_MISUSE)
        if (prop.isVar) return d("Modifier 'const' is applicable only to 'val'")
        // `const` on a local variable is the wrong target, reported by KotlinModifierChecks.
        if (prop.parent is KtBlockExpression) return null
        // Only the top level, a named object and a companion object hold constants (CONST_VAL_NOT_TOP_LEVEL_OR_OBJECT).
        val holder = (prop.parent as? KtClassBody)?.parent
        if (holder != null && !(holder is KtObjectDeclaration && !holder.isObjectLiteral())) {
            return d("Const 'val' are only allowed on top level, in named objects, or in companion objects")
        }
        if (prop.receiverTypeReference != null) return d("Modifier 'const' is not applicable to an extension property")
        // Each on the element K2's FirConstPropertyChecker reports it on (the getter, the delegate, the initializer),
        // which is also what an `@Suppress` on that element covers.
        fun at(e: KtElement, msg: String) = e.textRange.let {
            Diagnostic(TextRange(it.startOffset, it.endOffset), Severity.ERROR, msg, KotlinDiagnosticCodes.CONST_MISUSE)
        }
        prop.getter?.let { return at(it, "A 'const val' may not have a custom getter or a delegate") }
        prop.delegate?.let { return at(it, "A 'const val' may not have a custom getter or a delegate") }
        val init = prop.initializer ?: return d("A 'const val' must have an initializer")
        if (!isCompileTimeConstant(init)) return at(init, "A 'const val' initializer must be a compile-time constant")
        return null
    }

    /** Whether [e] is (conservatively) a compile-time constant: a literal, a string template whose interpolations are
     *  themselves constants (`"$BASE/path"` — Kotlin constant-folds those), an arithmetic/prefix of constants, or a
     *  bare name / `A.B` reference (which MAY be another `const val` — not flagged to avoid FP). */
    private fun isCompileTimeConstant(e: KtExpression): Boolean = when (val u = unwrapParen(e)) {
        is KtConstantExpression -> true
        // An annotation on the expression (`@Suppress(...) y`) does not change its value.
        is KtAnnotatedExpression -> u.baseExpression?.let { isCompileTimeConstant(it) } == true
        is KtStringTemplateExpression -> u.entries.all { entry ->
            // Literal text and escapes are constant; `$x` / `${...}` only if the interpolated expression is.
            entry !is KtStringTemplateEntryWithExpression || entry.expression?.let { isCompileTimeConstant(it) } == true
        }
        is KtNameReferenceExpression -> true // possibly a const val or an enum: conservative
        // `0.div(0)`, `5.mod(2)`: K2's evaluator folds neither (a division by zero, an extension function).
        is KtQualifiedExpression -> !KotlinRound8Const.nonConstLiteralCall(u)
        // Identity is not something the compiler evaluates: `1 === 2` is never a constant, nor is an elvis, an
        // integer division by a literal zero, or a `null` operand.
        is KtBinaryExpression -> u.operationToken != KtTokens.EQEQEQ && u.operationToken != KtTokens.EXCLEQEQEQ &&
            u.operationToken != KtTokens.ELVIS && !KotlinRound8Const.integerDivisionByZero(u) &&
            u.left?.let { !KotlinRound8Const.isNullLiteral(it) && isCompileTimeConstant(it) } == true &&
            u.right?.let { !KotlinRound8Const.isNullLiteral(it) && isCompileTimeConstant(it) } == true
        is KtPrefixExpression -> u.baseExpression?.let { isCompileTimeConstant(it) } == true
        else -> false
    }

    /** A local `val`/`var` whose name shadows a visible outer local variable or parameter — Kotlin's NAME_SHADOWING
     *  (`fun f(x: Int) { val x = 5 }`). Only local shadowing is flagged (shadowing a member/top-level is not); `_`
     *  is exempt. Resolution-free. */
    private fun localNameShadowing(prop: KtProperty): Diagnostic? {
        if (prop.parent !is KtBlockExpression) return null
        val name = prop.name ?: return null
        if (name == "_") return null
        val id = prop.nameIdentifier ?: return null
        val offset = prop.textRange.startOffset
        var node: KtElement? = prop.parent?.parent // start ABOVE the declaring block (an outer scope shadows)
        while (node != null) {
            when (node) {
                is KtBlockExpression -> if (node.statements.any { it is KtProperty && it.name == name && it.textRange.endOffset <= offset }) return shadowDiag(id, name)
                is KtFunction -> if (node.valueParameters.any { it.name == name }) return shadowDiag(id, name)
                is KtForExpression -> if (node.loopParameter?.name == name) return shadowDiag(id, name)
                is KtCatchClause -> if (node.catchParameter?.name == name) return shadowDiag(id, name)
                is KtClassOrObject -> return null // a member: not warned as shadowing
            }
            node = node.parent
        }
        return null
    }

    private fun shadowDiag(id: KtElement, name: String): Diagnostic {
        val r = id.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, "Name shadowed: '$name'", KotlinDiagnosticCodes.NAME_SHADOWING)
    }

    /** An assignment used where a value is expected (`val b = (x = 5)`, `f(x = 5)` as a positional arg, `x = (y = 1)`)
     *  — Kotlin's ASSIGNMENT_IN_EXPRESSION_CONTEXT. Detected at the clear expression positions (a property
     *  initializer, a return/throw value, a value argument, or an operand of another expression). */
    private fun assignmentInExpression(e: KtBinaryExpression): Diagnostic? {
        if (e.operationToken != KtTokens.EQ && e.operationToken !in ASSIGN_OPS) return null
        var child: KtElement = e
        var parent = e.parent
        while (parent is KtParenthesizedExpression) { child = parent; parent = parent.parent }
        val inExprContext = when (parent) {
            is KtProperty -> parent.initializer === child
            is KtReturnExpression -> parent.returnedExpression === child
            is KtThrowExpression -> parent.thrownExpression === child
            is KtValueArgument -> parent.getArgumentExpression() === child
            is KtBinaryExpression -> parent.operationToken !in ASSIGN_OPS && parent.operationToken != KtTokens.EQ // an operand of a non-assignment binary
            is KtBinaryExpressionWithTypeRHS -> true
            // A `when` branch condition is a value compared with the subject (or a range it must be in).
            is dev.ide.kotlin.syntax.psi.KtWhenConditionWithExpression, is dev.ide.kotlin.syntax.psi.KtWhenConditionInRange -> true
            else -> false
        }
        if (!inExprContext) return null
        val r = e.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Assignments are not expressions, and only expressions are allowed here", KotlinDiagnosticCodes.ASSIGNMENT_IN_EXPRESSION)
    }

    /** `catch` clauses ordered so a later one is unreachable because an earlier one catches a supertype
     *  (`catch (e: Exception) {} catch (e: IllegalStateException) {}`). resolveReady (needs the supertype closure). */
    private fun unreachableCatch(t: KtTryExpression, resolver: KotlinResolver): List<Diagnostic> {
        if (t.catchClauses.size < 2) return emptyList()
        val seen = ArrayList<KotlinType>()
        val out = ArrayList<Diagnostic>()
        for (clause in t.catchClauses) {
            val typeRef = clause.catchParameter?.typeReference ?: continue
            val type = service.typeFromText(typeRef.text.removeSuffix("?").trim(), resolver.fileContext, enclosingClassFqnOf(typeRef))
            if (type == null || type.isTypeParameter || !service.isKnownType(type.qualifiedName)) continue
            if (seen.any { it.isAssignableFrom(type) }) {
                val r = typeRef.textRange
                out += Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, "This catch is unreachable: a supertype is caught by an earlier clause", KotlinDiagnosticCodes.UNREACHABLE_CATCH)
            }
            seen.add(type)
        }
        return out
    }

    /**
     * A function declared WITHOUT a body where Kotlin requires one — "Function 'x' without a body must be
     * abstract". Purely syntactic (no resolution, so it runs in dumb mode too): fires when a [KtNamedFunction]
     * has no block/expression body and is NOT `abstract`/`external`/`expect`, and its container is NOT an
     * interface or annotation class (whose members are implicitly abstract) nor an `expect`/`external` container.
     * A member of an *abstract class* still needs a body unless it is itself `abstract`, so only the function's
     * own modifiers exempt it there.
     */
    /**
     * Whether [decl] or any declaration enclosing it is `expect` or `external` — the two forms whose members
     * carry no body and no initializer because the implementation lives elsewhere.
     *
     * Walked over `KtClassOrObject`, not `KtClass`: an `object` is a `KtObjectDeclaration`, and
     * `expect object Foo { fun bar(): Int }` is an ordinary multiplatform seam. Walked over the whole chain
     * because `expect` propagates inward to nested declarations.
     */
    private fun declaredOrEnclosingExpectExternal(decl: KtDeclaration): Boolean {
        if (decl.hasModifier(KtTokens.EXPECT_KEYWORD) || decl.hasModifier(KtTokens.EXTERNAL_KEYWORD)) return true
        var node: KtElement? = decl.parent
        while (node != null) {
            if (node is KtClassOrObject &&
                (node.hasModifier(KtTokens.EXPECT_KEYWORD) || node.hasModifier(KtTokens.EXTERNAL_KEYWORD))
            ) return true
            node = node.parent
        }
        return false
    }

    private fun functionWithoutBody(fn: KtNamedFunction): Diagnostic? {
        if (fn.hasBody()) return null
        if (fn.hasModifier(KtTokens.ABSTRACT_KEYWORD) || fn.hasModifier(KtTokens.EXTERNAL_KEYWORD) ||
            fn.hasModifier(KtTokens.EXPECT_KEYWORD) || fn.hasModifier(KtTokens.ACTUAL_KEYWORD)
        ) return null
        val container = fn.getStrictParentOfType<KtClassOrObject>()
        if (container is KtClass && (container.isInterface() || container.isAnnotation())) return null
        // `expect`/`external` on ANY enclosing declaration, and an OBJECT counts. This tested
        // `container is KtClass`, so `expect object StoreFs { fun exists(path: String): Boolean }` -- a
        // perfectly ordinary multiplatform seam -- had every one of its members reported as needing a body.
        // `expect` also propagates INWARD, so a member of a nested declaration inherits it from any ancestor.
        if (declaredOrEnclosingExpectExternal(fn)) return null
        val anchor = fn.nameIdentifier ?: return null
        val r = anchor.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Function '${fn.name}' without a body must be abstract", KotlinDiagnosticCodes.FUNCTION_NO_BODY,
        )
    }

    /** Reads of a local declared without an initializer that is not assigned on every path to them, Kotlin's
     *  "Variable must be initialized" (see
     *  [KotlinDefiniteAssignment]), and assignments to a deferred local `val` that may not be its first. */
    private fun uninitializedMemberReads(refs: List<KtNameReferenceExpression>): List<Diagnostic> = refs.map { ref ->
        val r = ref.textRange
        Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Variable '${ref.getReferencedName()}' must be initialized before it is used",
            KotlinDiagnosticCodes.UNINITIALIZED_VARIABLE,
        )
    }

    private fun uninitializedVariables(fn: KtNamedFunction, resolver: KotlinResolver): List<Diagnostic> =
        uninitializedVariablesIn(fn.bodyBlockExpression ?: return emptyList(), resolver)

    /** [uninitializedVariables] over any block body: a function's, an accessor's, an initializer's. */
    internal fun uninitializedVariablesIn(body: KtBlockExpression, resolver: KotlinResolver): List<Diagnostic> {
        val uninitialized = KotlinDefiniteAssignment(resolver).uninitializedReads(body).map { ref ->
            val r = ref.textRange
            Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "Variable '${ref.getReferencedName()}' must be initialized before it is used",
                KotlinDiagnosticCodes.UNINITIALIZED_VARIABLE,
            )
        }
        // A `val` declared without a value and assigned where an earlier assignment may already have run.
        val reassigned = KotlinValReassignFlow(resolver).reassignments(body).map { ref ->
            val r = ref.textRange
            Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Val cannot be reassigned", KotlinDiagnosticCodes.VAL_REASSIGN)
        }
        return uninitialized + reassigned
    }

    /** The nearest in-scope local property / parameter named [name] declared before [offset], or null if the
     *  binding is a class member / top-level (resolution backs off at the class boundary). */
    internal fun nearestLocalDecl(name: String, offset: Int, from: KtElement): KtElement? {
        var node: KtElement? = from.parent
        while (node != null) {
            when (node) {
                is KtBlockExpression ->
                    node.statements.firstOrNull { it is KtProperty && it.name == name && it.textRange.endOffset <= offset }?.let { return it }
                is KtFunction -> node.valueParameters.firstOrNull { it.name == name }?.let { return it }
                is KtForExpression -> node.loopParameter?.takeIf { it.name == name }?.let { return it }
                is KtCatchClause -> node.catchParameter?.takeIf { it.name == name }?.let { return it }
                is KtClassOrObject -> return null
            }
            node = node.parent
        }
        return null
    }

    /**
     * A block-body function whose declared return type needs a value but whose body can fall off the end without
     * returning one. Uses the control-flow reachability analysis ([KotlinControlFlow]): it flags only when EVERY
     * path is proven to fall through (`blockLiveness == LIVE`). A body where all paths return/throw (`DEAD`) or
     * where reachability can't be decided (`UNKNOWN` — e.g. a `when` of unknown exhaustiveness) is left alone, so
     * this never false-positives — while now catching partial-return bodies the old heuristic missed
     * (`if (c) return 1` with no `else`), which it couldn't because it backed off on the first `return`.
     */
    private fun missingReturn(fn: KtNamedFunction, resolver: KotlinResolver): Diagnostic? {
        val declared = service.typeFromText(fn.typeReference?.text ?: return null, resolver.fileContext, enclosingClassFqnOf(fn))
            ?: return null
        // `Nothing` is no exception: a `fun f(): Nothing { }` whose body can complete has no value to give back.
        if (declared.qualifiedName == "kotlin.Unit") return null
        // A type parameter is no `Unit` either (`fun <T> f(): T {}` falls off with no `T` to give back); an unknown
        // type might be a library alias of `Unit`, which this cannot see.
        val typeParameter = declared.isTypeParameter || (declared.typeArguments.isEmpty() && !declared.nullable &&
            resolver.isTypeParameterInScope(fn.typeReference!!.text.trim(), fn.textRange.startOffset + 1))
        if (!typeParameter && !service.isKnownType(declared.qualifiedName)) return null
        val body = fn.bodyBlockExpression ?: return null
        // With a type-parameter return type a generic call in the body may infer to `Nothing` (`decodeIn(typeFrom)`
        // with captured arguments), ending the body where reachability does not see it: every call must have a type
        // known not to be that.
        if (typeParameter && hasCallOfOpenType(body, resolver)) return null
        if (KotlinControlFlow(resolver).blockLiveness(body) != Liveness.LIVE) return null
        val anchor = fn.nameIdentifier ?: fn.typeReference ?: return null
        val r = anchor.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "A 'return' expression required in a function with a block body ('{...}')", KotlinDiagnosticCodes.MISSING_RETURN,
        )
    }

    /** Whether [body] calls a generic function (whose result inference may make `Nothing`), or something whose type
     *  is not known or is a type parameter or `Nothing`. */
    private fun hasCallOfOpenType(body: KtElement, resolver: KotlinResolver): Boolean {
        var open = false
        fun visit(e: KtElement) {
            if (open) return
            if (e is KtCallExpression) {
                val callee = runCatching { resolver.resolveCalleeFunction(e) }.getOrNull()
                // A call through a receiver is typed as the whole `recv.call()`.
                val whole = (e.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression === e } ?: e
                val t = resolver.inferType(whole)
                if (callee == null || callee.typeParameters.isNotEmpty() ||
                    t == null || t.isTypeParameter || t.qualifiedName == "kotlin.Nothing") { open = true; return }
            }
            var c = e.firstChild
            while (c != null) { visit(c); c = c.nextSibling }
        }
        visit(body)
        return open
    }

    /**
     * UNINITIALIZED_PARAMETER: a parameter's default value reading a LATER parameter of the same function
     * (`fun foo(x: Int = y, y: Int)`). The later one is in scope there but has no value yet.
     */
    private fun uninitializedParameterRead(ref: KtNameReferenceExpression): Diagnostic? {
        val parent = ref.parent
        if (parent is KtQualifiedExpression && parent.selectorExpression === ref) return null
        if (parent is KtCallExpression && parent.calleeExpression === ref) return null
        // `System::nanoTime` names a member, and `f(x = 1)` a parameter of the callee: neither reads a value here.
        if (parent is KtCallableReferenceExpression || parent is KtValueArgumentName) return null
        val name = ref.getReferencedName()
        val offset = ref.textRange.startOffset
        // Outward to the parameter whose default value this is, through lambdas and local functions inside it
        // (they read the same scope), stopping where something nearer declares the name.
        var node: KtElement? = ref.parent
        while (node != null && node !is KtFile) {
            when (node) {
                is KtClassOrObject -> return null
                is KtFunctionLiteral -> if (node.valueParameters.any { it.name == name } || (name == "it" && node.valueParameters.isEmpty())) return null
                is KtBlockExpression -> if (node.statements.any { (it as? KtNamedDeclaration)?.name == name && it.textRange.endOffset <= offset }) return null
                is KtNamedFunction -> if (node.valueParameters.any { it.name == name && !(it.defaultValue?.textRange?.contains(offset) ?: false) }) {
                    // A parameter of a local function, read in its body.
                    if (node.bodyExpression?.textRange?.contains(offset) == true) return null
                }
                is KtParameter -> {
                    val default = node.defaultValue
                    if (default != null && default.textRange.contains(offset)) {
                        val list = node.parent as? KtParameterList
                        val owner = list?.parent
                        if (list != null && (owner is KtNamedFunction || owner is KtPrimaryConstructor || owner is KtSecondaryConstructor)) {
                            val params = list.parameters
                            val at = params.indexOf(node)
                            // Itself or a later parameter: in scope, not yet initialized.
                            if (params.drop(at).any { it.name == name }) {
                                val r = ref.textRange
                                return Diagnostic(
                                    TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                                    "Parameter '$name' is uninitialized here", KotlinDiagnosticCodes.UNINITIALIZED_VARIABLE,
                                )
                            }
                            // An earlier parameter (or anything else) answers to the name here.
                            if (params.take(at).any { it.name == name }) return null
                        }
                    }
                }
            }
            node = node.parent
        }
        return null
    }

    /** A LOCAL `val`/`var` never referenced anywhere in its declaring block (a warning). Skips `_` and
     *  destructuring (modelled separately); counts any same-name reference as a use (so it never over-reports).
     *  Uses the per-block usage scan ([usageOf]) so N locals in one block cost ONE block walk, not N (this was
     *  the dominant cost of the analyze pass on a large function body — see [usageOf]). */
    private fun unusedLocal(prop: KtProperty): Diagnostic? {
        val name = prop.name ?: return null
        if (name == "_") return null
        val block = prop.parent as? KtBlockExpression ?: return null // local declarations only
        val nameId = prop.nameIdentifier ?: return null
        if ((usageOf(block).refCounts[name] ?: 0) > 0) return null
        val r = nameId.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, "Variable '$name' is never used", KotlinDiagnosticCodes.UNUSED_LOCAL)
    }

    /** A block's reference-name counts + reassigned-name set, computed in ONE walk and memoized per analyze
     *  pass — so [unusedLocal] / [varCouldBeVal] over N locals in a block cost one walk, not N (they used to
     *  each re-walk the whole block, which was O(locals × blockSize) and dominated a large function's analyze). */
    private class BlockUsage(val refCounts: Map<String, Int>, val reassigned: Set<String>)
    private val blockUsageMemo = HashMap<KtBlockExpression, BlockUsage>()

    /** Reset the per-pass caches (PSI-keyed, so they must not survive a reparse). Called at the start of each
     *  analyze pass by [IncrementalSemanticAnalysis.diagnostics]. */
    fun resetPassCaches() {
        blockUsageMemo.clear(); round7Memo.clear(); round8Memo.clear(); round9Memo.clear()
        passExplicitApiMode = null
    }

    /** [explicitApiMode] read once per pass: the host answers from its project model, not per declaration. */
    private var passExplicitApiMode: KotlinExplicitApiMode? = null
    internal fun explicitApiModeThisPass(): KotlinExplicitApiMode =
        passExplicitApiMode ?: explicitApiMode().also { passExplicitApiMode = it }

    /** The per-pass tables of the ninth round of ported rules ([Round9Memo]). */
    internal val round9Memo = Round9Memo()

    /** The per-pass tables of the seventh round of ported rules ([Round7Memo]). */
    internal val round7Memo = Round7Memo()

    /** The per-pass tables of the eighth round of ported rules ([Round8Memo]). */
    internal val round8Memo = Round8Memo()


    private fun usageOf(block: KtBlockExpression): BlockUsage = blockUsageMemo.getOrPut(block) {
        val refs = HashMap<String, Int>()
        val reassigned = HashSet<String>()
        fun rec(p: KtElement) {
            when (p) {
                is KtNameReferenceExpression -> { val n = p.getReferencedName(); refs[n] = (refs[n] ?: 0) + 1 }
                is KtBinaryExpression -> if (p.operationToken in ASSIGN_OPS) (p.left as? KtNameReferenceExpression)?.let { reassigned += it.getReferencedName() }
                is KtPrefixExpression -> if (p.operationToken in INCDEC) (p.baseExpression as? KtNameReferenceExpression)?.let { reassigned += it.getReferencedName() }
                is KtPostfixExpression -> if (p.operationToken in INCDEC) (p.baseExpression as? KtNameReferenceExpression)?.let { reassigned += it.getReferencedName() }
            }
            var c = p.firstChild
            while (c != null) { rec(c); c = c.nextSibling }
        }
        rec(block)
        BlockUsage(refs, reassigned)
    }

    /** Count bare name references (`KtNameReferenceExpression`) under [root], reusing the per-block memo when
     *  [root] is a block body. Member selectors (`obj.name`) count `name` too — harmless here, it only ever
     *  causes a use to be OVER-counted, i.e. a false "used" (safe: no false unused-flag). */
    private fun referenceCounts(root: KtElement): Map<String, Int> {
        if (root is KtBlockExpression) return usageOf(root).refCounts
        val refs = HashMap<String, Int>()
        fun rec(p: KtElement) {
            if (p is KtNameReferenceExpression) { val n = p.getReferencedName(); refs[n] = (refs[n] ?: 0) + 1 }
            var c = p.firstChild; while (c != null) { rec(c); c = c.nextSibling }
        }
        rec(root)
        return refs
    }

    /** Value parameters of [fn] that its body never references. Skips `override` (the signature is contractual),
     *  `operator`/`external`/`abstract`/`expect`/`actual` and bodyless functions (no body to use them in),
     *  `main`, and `_`. A parameter referenced only in a sibling parameter's default value counts as used. */
    private fun unusedParameters(fn: KtNamedFunction): List<Diagnostic> {
        if (fn.name == "main") return emptyList()
        for (kw in UNUSED_PARAM_EXEMPT_MODIFIERS) if (fn.hasModifier(kw)) return emptyList()
        // An interface member's parameters are contractual (an implementor uses them) even with a default body.
        if (fn.getStrictParentOfType<KtClass>()?.isInterface() == true) return emptyList()
        val body = fn.bodyExpression ?: return emptyList() // abstract / interface / expect → nothing to use
        val params = fn.valueParameters
        if (params.isEmpty()) return emptyList()
        val refs = HashMap<String, Int>(referenceCounts(body))
        for (p in params) p.defaultValue?.let { d -> referenceCounts(d).forEach { (k, v) -> refs[k] = (refs[k] ?: 0) + v } }
        return params.mapNotNull { p -> unusedParamDiag(p, refs) }
    }

    /** Explicit value parameters of a lambda that its body never references (`list.map { x -> 1 }`). The
     *  implicit `it` (no `KtParameter`) is never flagged; `_` and destructuring entries are skipped. */
    private fun unusedLambdaParameters(lambda: KtFunctionLiteral): List<Diagnostic> {
        val params = lambda.valueParameters
        if (params.isEmpty()) return emptyList() // implicit `it` or no params
        if (params.any { it.destructuringDeclaration != null }) return emptyList() // skip destructured lambdas
        val body = lambda.bodyExpression ?: return emptyList()
        val refs = referenceCounts(body)
        return params.mapNotNull { p -> unusedParamDiag(p, refs) }
    }

    private fun unusedParamDiag(p: KtParameter, refs: Map<String, Int>): Diagnostic? {
        val name = p.name ?: return null
        if (name == "_") return null
        if (p.hasValOrVar()) return null // a `val`/`var` parameter is a property (public state), not "unused"
        if (p.annotationEntries.isNotEmpty()) return null // an annotated param may be used by a processor/framework
        if ((refs[name] ?: 0) > 0) return null
        val nameId = p.nameIdentifier ?: return null
        val r = nameId.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, "Parameter '$name' is never used", KotlinDiagnosticCodes.UNUSED_PARAMETER)
    }

    /** `==`/`!=` between two types that can NEVER be equal — so the comparison is always false. Strictly
     *  conservative to avoid false positives over the parse-only model: BOTH operands must infer to a known,
     *  non-nullable, DEFINITELY-FINAL type (a curated builtin value type, or an enum — finals can't have a
     *  subtype that bridges them), with different classifiers, neither assignable to the other, and not a
     *  numeric/numeric pair (integer literals adapt). So `"x" == 5` / `Color.RED == Status.OK` flag; anything
     *  involving an interface, open class, `Any`, a type parameter, or a null literal backs off. */
    private fun incomparableEquality(e: KtBinaryExpression, resolver: KotlinResolver): Diagnostic? {
        if (e.operationToken != KtTokens.EQEQ && e.operationToken != KtTokens.EXCLEQ) return null
        val left = e.left ?: return null
        val right = e.right ?: return null
        if (isNullLiteral(left) || isNullLiteral(right)) return null
        val lt = resolver.inferType(left) ?: return null
        val rt = resolver.inferType(right) ?: return null
        if (lt.nullable || rt.nullable || lt.isTypeParameter || rt.isTypeParameter) return null
        if (lt.qualifiedName == rt.qualifiedName) return null
        if (lt.isAssignableFrom(rt) || rt.isAssignableFrom(lt)) return null // a subtype relation → may be equal
        if (lt.qualifiedName in NUMERIC && rt.qualifiedName in NUMERIC) return null // integer-literal adaptation
        if (!comparisonFinal(lt) || !comparisonFinal(rt)) return null // an interface/open class could bridge them
        val r = e.textRange
        // Two different built-in value types is the compiler's EQUALITY_NOT_APPLICABLE, an error; two enums
        // stays the warning it is there.
        val builtins = lt.qualifiedName in FINAL_VALUE_TYPES && rt.qualifiedName in FINAL_VALUE_TYPES &&
            (isLiteral(left) || isLiteral(right)) && plainlyTyped(left) && plainlyTyped(right)
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), if (builtins) Severity.ERROR else Severity.WARNING,
            "Comparing incompatible types '${renderType(lt)}' and '${renderType(rt)}': always ${if (e.operationToken == KtTokens.EXCLEQ) "true" else "false"}",
            KotlinDiagnosticCodes.INCOMPARABLE_EQUALITY,
        )
    }

    /** `x == null` / `x != null` where `x` is PROVABLY non-null — the comparison is constant. Kotlin's
     *  SENSELESS_COMPARISON warning. Reuses [provablyNonNull]: a literal, `this`, an explicitly non-null
     *  local/parameter, or a value flow-smart-cast to non-null (`if (x != null) { … x == null … }`). */
    private fun senselessNullComparison(e: KtBinaryExpression, resolver: KotlinResolver): Diagnostic? {
        if (e.operationToken != KtTokens.EQEQ && e.operationToken != KtTokens.EXCLEQ) return null
        val left = e.left ?: return null
        val right = e.right ?: return null
        val operand = when {
            isNullLiteral(right) && !isNullLiteral(left) -> left
            isNullLiteral(left) && !isNullLiteral(right) -> right
            else -> return null // not a `<expr> ==/!= null`, or `null == null`
        }
        if (!provablyNonNull(operand, resolver)) return null
        val always = if (e.operationToken == KtTokens.EXCLEQ) "true" else "false"
        val r = e.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.WARNING,
            "Condition is always '$always': the compared value can never be null", KotlinDiagnosticCodes.SENSELESS_COMPARISON,
        )
    }

    /**
     * An `is`/`!is` check whose result is statically known — Kotlin's USELESS_IS_CHECK. Two sound cases:
     *  - ALWAYS TRUE: the operand's type is (non-null) already a subtype of the target (`x is String` / `x is Any`
     *    where `x: String`);
     *  - ALWAYS FALSE: the operand and target are unrelated DEFINITELY-FINAL types (`x is Int` where `x: String`),
     *    reusing [comparisonFinal] (a curated final value type or an enum — an interface / open class could bridge).
     * Conservative: both types must be known, non-type-parameter, and non-generic (a parameterized target is an
     * unchecked cast); a nullable operand skips the always-true case. `!is` flips the verdict.
     */
    private fun uselessIsCheck(e: KtIsExpression, resolver: KotlinResolver): Diagnostic? {
        val typeRef = e.typeReference ?: return null
        if (typeRef.text.contains('<')) return null // a parameterized target → unchecked, don't judge
        val target = service.typeFromText(typeRef.text.removeSuffix("?").trim(), resolver.fileContext, enclosingClassFqnOf(typeRef))
            ?: return null
        val operand = resolver.inferType(e.leftHandSide) ?: return null
        if (operand.isTypeParameter || target.isTypeParameter) return null
        if (!service.isKnownType(operand.qualifiedName) || !service.isKnownType(target.qualifiedName)) return null
        val alwaysTrue = !operand.nullable && (target.qualifiedName == operand.qualifiedName || target.isAssignableFrom(operand))
        val alwaysFalse = target.qualifiedName != operand.qualifiedName &&
            !target.isAssignableFrom(operand) && !operand.isAssignableFrom(target) &&
            comparisonFinal(operand) && comparisonFinal(target)
        val holds = when {
            alwaysTrue -> !e.isNegated  // `x is String` true, `x !is String` false
            alwaysFalse -> e.isNegated  // `x is Int` false, `x !is Int` true
            else -> return null
        }
        val r = e.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.WARNING,
            "Check for instance is always '$holds'", KotlinDiagnosticCodes.USELESS_IS_CHECK,
        )
    }

    /** A type whose value set can't overlap a DIFFERENT such type's: a curated builtin final value type, or an
     *  enum (enums are final and distinct). Used by [incomparableEquality]; deliberately excludes interfaces /
     *  open classes (a single subtype could implement both) and `Any`. */
    internal fun comparisonFinal(t: KotlinType): Boolean =
        t.qualifiedName in FINAL_VALUE_TYPES || runCatching { service.enumConstantsOf(t.qualifiedName).isNotEmpty() }.getOrDefault(false)

    internal val FINAL_VALUE_TYPES = setOf(
        "kotlin.String", "kotlin.Boolean", "kotlin.Char",
        "kotlin.Int", "kotlin.Long", "kotlin.Short", "kotlin.Byte", "kotlin.Double", "kotlin.Float",
    )

    /** `class A constructor(x: Int)` → `class A(x: Int)`: the keyword is there to hang a modifier or an
     *  annotation on (`private constructor`, `@Inject constructor`), and with neither it says nothing. Purely
     *  syntactic. A constructor without its parameter list is still being written and is left alone. */
    private fun redundantConstructorKeyword(ctor: KtPrimaryConstructor): Diagnostic? {
        val keyword = ctor.constructorKeyword ?: return null
        if (ctor.modifierList != null || ctor.valueParameterList == null) return null
        val r = keyword.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.HINT,
            "Redundant 'constructor' keyword", KotlinDiagnosticCodes.REDUNDANT_CONSTRUCTOR_KEYWORD,
        )
    }

    /** `"${name}"` → `"$name"`: a block template entry wrapping a BARE name, where dropping the braces wouldn't
     *  merge into the following text (no identifier char follows). Purely syntactic — never a false positive. */
    private fun redundantTemplateBraces(t: KtStringTemplateExpression): List<Diagnostic> {
        val entries = t.entries
        val out = ArrayList<Diagnostic>()
        for ((i, entry) in entries.withIndex()) {
            if (entry !is KtBlockStringTemplateEntry) continue
            val nameRef = entry.expression as? KtNameReferenceExpression ?: continue // `${a.b}`/`${f()}` keep braces
            val nextChar = (entries.getOrNull(i + 1) as? KtLiteralStringTemplateEntry)?.text?.firstOrNull()
            if (nextChar != null && (nextChar.isLetterOrDigit() || nextChar == '_')) continue // `${a}b` ≠ `$ab`
            val n = nameRef.getReferencedName()
            val r = entry.textRange
            out += Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.HINT,
                "Redundant braces in string template: '\${$n}' can be '\$$n'", KotlinDiagnosticCodes.REDUNDANT_STRING_TEMPLATE,
            )
        }
        return out
    }

    /** A `!!` on a value that is already non-null (`"x"!!`, `this!!`, a `val s: String` then `s!!`). Conservative
     *  about PLATFORM types (a Java value typed non-null is really flexibly-nullable, so `!!` on it is NOT
     *  redundant): only flags when the operand is PROVABLY non-null Kotlin ([provablyNonNull]). */
    private fun redundantNotNull(e: KtPostfixExpression, resolver: KotlinResolver): Diagnostic? {
        if (e.operationToken != KtTokens.EXCLEXCL) return null
        val base = e.baseExpression ?: return null
        if (!provablyNonNull(base, resolver)) return null
        val opRange = e.operationReference.textRange
        return Diagnostic(
            TextRange(opRange.startOffset, opRange.endOffset), Severity.WARNING,
            "Redundant non-null assertion ('!!') on a non-null value", KotlinDiagnosticCodes.REDUNDANT_NOT_NULL,
        )
    }

    /** A `?.` whose receiver is already non-null (`"x"?.length`, a `val s: String` then `s?.length`). Same
     *  platform-type conservatism as [redundantNotNull]. */
    private fun redundantSafeCall(e: KtSafeQualifiedExpression, resolver: KotlinResolver): Diagnostic? {
        val receiver = e.receiverExpression
        if (!provablyNonNull(receiver, resolver)) return null
        val op = e.operationTokenNode.textRange
        return Diagnostic(
            TextRange(op.startOffset, op.endOffset), Severity.WARNING,
            "Redundant safe call ('?.') on a non-null receiver", KotlinDiagnosticCodes.REDUNDANT_SAFE_CALL,
        )
    }

    /** Whether [expr] is PROVABLY a non-null Kotlin value — with zero platform-type risk. True for a literal
     *  (string/number/boolean/char, but not the `null` literal), `this`, a name reference to a local/param whose
     *  declared type is an EXPLICIT non-null annotation, OR a name that flow-analysis smart-casts to non-null
     *  ([KotlinResolver.smartCastNonNull], gated by the Kotlin stability rules — a `val` local / parameter guarded
     *  by an enclosing null check). An inferred/platform type or an unstable value is skipped (back off). */
    private fun provablyNonNull(expr: KtExpression, resolver: KotlinResolver): Boolean = when (expr) {
        is KtStringTemplateExpression -> true
        is KtConstantExpression -> expr.text.trim() != "null"
        is KtThisExpression -> true
        is KtNameReferenceExpression -> explicitNonNullLocalOrParam(expr) || resolver.smartCastNonNull(expr, strict = true)
        else -> false
    }

    /** A name reference to a block-local `val`/`var` or a function/lambda parameter whose type is written
     *  explicitly and is non-null. An inferred type (no annotation) is skipped — it could be a Java platform
     *  type, where `!!`/`?.` is legitimate. Class/constructor properties are skipped (back off). */
    private fun explicitNonNullLocalOrParam(ref: KtNameReferenceExpression): Boolean {
        val name = ref.getReferencedName()
        val offset = ref.textRange.startOffset
        var node: KtElement? = ref.parent
        while (node != null) {
            when (node) {
                is KtBlockExpression -> node.statements.firstOrNull { it is KtProperty && it.name == name && it.textRange.endOffset <= offset }
                    ?.let { return isExplicitNonNull((it as KtProperty).typeReference) }
                is KtFunction -> node.valueParameters.firstOrNull { it.name == name }?.let { return isExplicitNonNull(it.typeReference) }
                is KtClassOrObject -> return false // class/ctor property — could be platform-typed; back off
            }
            node = node.parent
        }
        return false
    }

    private fun isExplicitNonNull(tr: KtTypeReference?): Boolean {
        val t = tr?.text?.trim() ?: return false // no explicit annotation → could be a platform type → back off
        return !t.endsWith("?")
    }

    /** Stdlib extensions whose declared receiver is NULLABLE, so calling them on a nullable value is legal.
     *  See [unsafeNullableAccess] for why this is a name list and what would replace it. */
    private val NULLABLE_RECEIVER_EXTENSIONS = setOf(
        "isNullOrBlank", "isNullOrEmpty", "orEmpty", "toString", "toBoolean", "hashCode",
    )

    private val UNUSED_PARAM_EXEMPT_MODIFIERS = listOf(
        // override / open / abstract → the signature is a contract (an overrider uses the params); operator has
        // a fixed convention shape; external / expect / actual bodies live elsewhere.
        KtTokens.OVERRIDE_KEYWORD, KtTokens.OPEN_KEYWORD, KtTokens.ABSTRACT_KEYWORD, KtTokens.OPERATOR_KEYWORD,
        KtTokens.EXTERNAL_KEYWORD, KtTokens.EXPECT_KEYWORD, KtTokens.ACTUAL_KEYWORD,
    )

    /**
     * A property that Kotlin requires to be initialized but isn't: a top-level or member property with a backing
     * field and no initializer or delegate (`class C { val x: Int }`). Skips locals (deferred init is legal),
     * `abstract`/`lateinit`/`expect`/`external`, extension properties, and members of an interface or an expect
     * class.
     *
     * A property has a backing field when an accessor that is not written out (`get;`, `private set`, or none at
     * all) would read or write one, or when a written accessor names `field` (K2's `hasBackingField`); one whose
     * accessors never touch `field` has nothing to initialize (`var x: Int get() = 1; set(v) {}`).
     *
     * A class member assigned in an `init { }` block or a secondary constructor (`val x: Int; init { x = 1 }`) is
     * legal deferred initialization, so it backs off there, except in the two cases Kotlin rejects whatever the
     * constructor does: a `var` with a custom setter (the assignment would call the setter, not initialize the
     * field), and an `open` property of a class that can be subclassed (an override could have no field).
     */
    private fun missingInitializer(prop: KtProperty): Diagnostic? {
        if (prop.hasInitializer() || prop.hasDelegate()) return null
        if (prop.typeReference == null) return null // no type AND no initializer won't parse as a property
        // An extension property has no field to initialize; one without accessors is still an error (K2 names it
        // EXTENSION_PROPERTY_MUST_HAVE_ACCESSORS_OR_BE_ABSTRACT).
        if (prop.receiverTypeReference != null && (prop.getter != null || prop.setter != null)) return null
        if (prop.hasModifier(KtTokens.ABSTRACT_KEYWORD) || prop.hasModifier(KtTokens.LATEINIT_KEYWORD) ||
            prop.hasModifier(KtTokens.EXPECT_KEYWORD) || prop.hasModifier(KtTokens.EXTERNAL_KEYWORD)
        ) return null
        if (!hasBackingField(prop)) return null
        val customSetter = prop.isVar && prop.setter?.bodyExpression != null
        val owner = prop.parent
        when (owner) {
            // A top-level `val g: Int` may be initialized by a later top-level initializer (`val h = 1.also { g = 2 }`).
            is KtFile -> if (!customSetter) prop.name?.let { n ->
                if (owner.declarations.any { it is KtProperty && it !== prop && it.initializer?.let { i -> assignsName(i, n) } == true }) return null
            }
            is KtClassBody -> {
                val cls = owner.parent as? KtClassOrObject ?: return null
                if (cls is KtClass && cls.isInterface()) return null
                // Same `expect object` blind spot as [functionWithoutBody]: an `expect` declaration's
                // properties have no initializer by construction, and an `object` is not a `KtClass`.
                if (declaredOrEnclosingExpectExternal(prop)) return null
                val subclassable = cls is KtClass && (cls.hasModifier(KtTokens.OPEN_KEYWORD) ||
                    cls.hasModifier(KtTokens.ABSTRACT_KEYWORD) || cls.hasModifier(KtTokens.SEALED_KEYWORD))
                val openInOpenClass = subclassable && prop.hasModifier(KtTokens.OPEN_KEYWORD)
                // Deferred initialization in the constructor (`val x: Int; init { x = … }` or a secondary
                // constructor body) is legal. Conservative: any assignment to the name in an init block or
                // secondary constructor backs off (no full definite-assignment analysis), so a real "not on
                // every path" gap is missed rather than false-flagged — matching the parse-only model's contract.
                if (!customSetter && !openInOpenClass) prop.name?.let { if (assignedInConstructor(cls, it)) return null }
            }
            else -> return null // local / other: deferred init is legal
        }
        val nameId = prop.nameIdentifier ?: return null
        val r = nameId.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Property must be initialized", KotlinDiagnosticCodes.MUST_BE_INITIALIZED)
    }

    /** Whether [name] is the target of a plain assignment (`name = …` or `this.name = …`) anywhere in one of
     *  [cls]'s `init { }` blocks, secondary-constructor bodies or property initializers (which run as part of the
     *  constructor: `val y = run { x = 1; 2 }`): the deferred-initialization forms. */
    private fun assignedInConstructor(cls: KtClassOrObject, name: String): Boolean {
        val bodies = ArrayList<KtElement>()
        cls.getAnonymousInitializers().mapNotNullTo(bodies) { it.body }
        cls.secondaryConstructors.mapNotNullTo(bodies) { it.bodyExpression }
        cls.declarations.filterIsInstance<KtProperty>().mapNotNullTo(bodies) { it.initializer }
        return bodies.any { assignsName(it, name) }
    }

    /** Whether [root]'s subtree contains a plain `=` assignment whose target is the simple name [name] or
     *  `this.[name]` (an augmented assign / `field` is not deferred initialization of the property). */
    private fun assignsName(root: KtElement, name: String): Boolean {
        var found = false
        fun rec(e: KtElement) {
            if (found) return
            if (e is KtBinaryExpression && e.operationToken == KtTokens.EQ) {
                when (val lhs = e.left?.let { unwrapParen(it) }) {
                    is KtNameReferenceExpression -> if (lhs.getReferencedName() == name) { found = true; return }
                    is KtDotQualifiedExpression -> if (lhs.receiverExpression is KtThisExpression &&
                        (lhs.selectorExpression as? KtNameReferenceExpression)?.getReferencedName() == name
                    ) { found = true; return }
                    else -> {}
                }
            }
            var c = e.firstChild
            while (c != null && !found) { rec(c); c = c.nextSibling }
        }
        rec(root)
        return found
    }

    /**
     * A `val`/`var` with NO type annotation AND no initializer, delegate, or accessor (`val test`) — Kotlin's
     * PROPERTY/VARIABLE_WITH_NO_TYPE_NO_INITIALIZER. Purely syntactic (no resolution), so it runs in dumb mode
     * too. Disjoint from [missingInitializer] (which handles a TYPED property with no initializer). `lateinit`
     * has its own diagnostic ([lateinitMisuse]); destructuring entries / loop / catch parameters are never
     * `KtProperty`, so they don't reach here.
     */
    private fun noTypeNoInitializer(prop: KtProperty): Diagnostic? {
        if (prop.typeReference != null) return null
        if (prop.hasInitializer() || prop.hasDelegate()) return null
        if (prop.getter != null || prop.setter != null) return null
        if (prop.hasModifier(KtTokens.LATEINIT_KEYWORD)) return null // reported by lateinitMisuse
        val nameId = prop.nameIdentifier ?: return null
        val isMember = prop.parent is KtFile || prop.parent is KtClassBody
        val msg = if (isMember) "This property must either have a type annotation, be initialized or be delegated"
        else "This variable must either have a type annotation or be initialized"
        val r = nameId.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, msg, KotlinDiagnosticCodes.NO_TYPE_NO_INITIALIZER)
    }

    /**
     * Misuse of the `lateinit` modifier, all syntactic: it is allowed only on a mutable (`var`) property with
     * an explicit, non-nullable type and no initializer or delegate. (Local `lateinit` is legal since Kotlin
     * 1.2, so a local var is not flagged here for the modifier itself.) The diagnostic is anchored on the
     * `lateinit` keyword.
     */
    private fun lateinitMisuse(prop: KtProperty): Diagnostic? {
        val range = modifierRange(prop, KtTokens.LATEINIT_KEYWORD) ?: return null
        fun d(msg: String) = Diagnostic(range, Severity.ERROR, msg, KotlinDiagnosticCodes.LATEINIT)
        if (!prop.isVar) return d("'lateinit' modifier is allowed only on mutable properties")
        if (prop.hasInitializer()) return d("'lateinit' modifier is not allowed on properties with an initializer")
        if (prop.hasDelegate()) return d("'lateinit' modifier is not allowed on delegated properties")
        val typeRef = prop.typeReference ?: return d("'lateinit' modifier requires the property to have an explicit type")
        if (typeRef.typeElement is KtNullableType) return d("'lateinit' modifier is not allowed on properties of nullable types")
        val local = prop.parent is KtBlockExpression
        val what = if (local) "local variables" else "properties"
        // A primitive or unsigned type has no null to stand for "not yet initialized". Judged by the written
        // name, unless the file declares something of that name itself.
        val typeName = typeRef.text.filterNot { it.isWhitespace() }.removePrefix("kotlin.")
        val ownName = Regex("""\b(class|interface|object|typealias)\s+${Regex.escape(typeName)}\b""").containsMatchIn(prop.containingFile.sourceText)
        if (!ownName && typeName in LATEINIT_PRIMITIVES) return d("'lateinit' modifier is not allowed on $what of primitive types")
        if (!ownName && typeName in LATEINIT_UNSIGNED) return d("'lateinit' modifier is not allowed on $what of unsigned types")
        if (prop.accessors.any { it.bodyExpression != null }) return d("'lateinit' modifier is not allowed on properties with a custom getter or setter")
        if (prop.receiverTypeReference != null) return d("'lateinit' modifier is not allowed on extension properties")
        if (prop.hasModifier(KtTokens.ABSTRACT_KEYWORD)) return d("'lateinit' modifier is not allowed on abstract properties")
        return null
    }

    /**
     * Misuse of the `abstract` modifier on a member, all syntactic:
     *  - an abstract function with a body, or an abstract property with an initializer / delegate / accessor body
     *    (an abstract member declares no implementation);
     *  - an `abstract` member inside a plain (non-abstract, non-sealed, non-interface) class — Kotlin's
     *    ABSTRACT_*_IN_NON_ABSTRACT_CLASS. Enum/expect/external containers can carry abstract members, so they
     *    back off. Anchored on the `abstract` keyword.
     */
    private fun abstractMisuse(decl: KtDeclaration): Diagnostic? {
        val range = modifierRange(decl, KtTokens.ABSTRACT_KEYWORD) ?: return null
        fun d(msg: String) = Diagnostic(range, Severity.ERROR, msg, KotlinDiagnosticCodes.ABSTRACT_MODIFIER)
        when (decl) {
            is KtNamedFunction -> if (decl.bodyExpression != null) return d("Abstract function '${decl.name}' cannot have a body")
            is KtProperty -> {
                if (decl.hasInitializer()) return d("Abstract property '${decl.name}' cannot have an initializer")
                if (decl.hasDelegate()) return d("Abstract property '${decl.name}' cannot be delegated")
                if (decl.getter?.bodyExpression != null || decl.setter?.bodyExpression != null)
                    return d("Abstract property '${decl.name}' cannot have an accessor with a body")
            }
            else -> return null
        }
        // An abstract member is only legal in a container that can hold one.
        val cls = (decl.parent as? KtClassBody)?.parent as? KtClass ?: return null
        if (cls.isInterface() || cls.isSealed() || cls.isEnum() ||
            cls.hasModifier(KtTokens.ABSTRACT_KEYWORD) || cls.hasModifier(KtTokens.EXPECT_KEYWORD) ||
            cls.hasModifier(KtTokens.EXTERNAL_KEYWORD)
        ) return null
        val kind = if (decl is KtNamedFunction) "function" else "property"
        return d("Abstract $kind '${decl.name}' in non-abstract class '${cls.name}'")
    }

    /**
     * `val`/`var` on a parameter outside a primary constructor (`fun f(val x: Int)`, a lambda/catch/secondary-
     * constructor parameter) — Kotlin's VAL_OR_VAR_ON_*_PARAMETER. Property parameters are legal only on a
     * primary constructor. Anchored on the `val`/`var` keyword.
     */
    private fun valVarOnParameter(param: KtParameter): Diagnostic? {
        val kw = param.valOrVarKeyword ?: return null
        if (param.parent?.parent is KtPrimaryConstructor) return null
        val place = when (param.parent?.parent) {
            is KtSecondaryConstructor -> "a secondary constructor parameter"
            is KtFunction -> "a function parameter"
            else -> "this parameter"
        }
        val r = kw.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "'${kw.text}' is not allowed on $place", KotlinDiagnosticCodes.VAL_VAR_PARAMETER,
        )
    }

    /** The text range of [decl]'s [kw] modifier keyword (e.g. `lateinit`, `abstract`), or null if absent. */
    private fun modifierRange(decl: KtDeclaration, kw: KtModifierKeywordToken): TextRange? {
        val el = decl.modifierList?.getModifier(kw) ?: return null
        val r = el.textRange
        return TextRange(r.startOffset, r.endOffset)
    }

    /**
     * Modifier-list errors on a declaration, all syntactic (no resolution):
     *  - a repeated modifier (`open open fun`) — REPEATED_MODIFIER;
     *  - two incompatible inheritance modifiers (`final` with `open`/`abstract`/`sealed`) — INCOMPATIBLE_MODIFIERS;
     *  - more than one visibility modifier (`private public`) — REDUNDANT/INCOMPATIBLE visibility.
     * Each offending keyword is flagged on its own range (so the editor underlines each).
     */
    /** Whether a repeat of [entry] is an error: its annotation class is declared in this file without
     *  `@Repeatable`/`@JvmRepeatable`, or it is a well-known annotation that is not repeatable. An annotation this
     *  file does not declare may be `@Repeatable` where it is declared, so it is left alone. */
    private fun isKnownNonRepeatable(entry: KtAnnotationEntry, decl: KtDeclaration): Boolean {
        val name = entry.shortName?.asString() ?: return false
        val local = decl.containingKtFile.declarations.firstOrNull { it is KtClass && it.isAnnotation() && it.name == name } as? KtClass
        if (local != null) return local.annotationEntries.none { it.shortName?.asString().let { n -> n == "Repeatable" || n == "JvmRepeatable" } }
        return name in NON_REPEATABLE_ANNOTATIONS
    }

    private fun modifierConflicts(decl: KtDeclaration): List<Diagnostic> {
        val ml = decl.modifierList ?: return emptyList()
        val present = LinkedHashMap<KtModifierKeywordToken, KtElement>()
        val annotations = HashSet<String>()
        val out = ArrayList<Diagnostic>()
        var c = ml.firstChild
        while (c != null) {
            val et = c.elementType
            // A modifier list holds two different things, and they need two different keys.
            //
            // MEMBERSHIP in the modifier-keyword set, not a type test: `KtModifierKeywordToken` is a
            // typealias for `SyntaxElementType` in the vendored vocabulary (its own doc says the alias
            // "gives up the checking they had"), so `is KtModifierKeywordToken` was true of EVERY child of
            // the list -- annotations included. Keyed by element type, which is the same `ANNOTATION_ENTRY`
            // for all of them, that made every annotation after the first a repeat of the one before:
            // `@Composable @Preview fun` reported a bogus Repeated '@Preview' modifier. It fired 7,713 times
            // sweeping the Kotlin standard library's own sources.
            //
            // Annotations still have to be checked -- a repeated one IS an error -- but keyed by their TEXT,
            // which is what distinguishes `@Deprecated @Deprecated` from `@Deprecated @Suppress`. Text is
            // also the limit of what can be known here: a `@Repeatable` annotation may legitimately appear
            // twice, and that is a resolution question this check does not ask.
            if (et in KtTokens.MODIFIER_KEYWORDS) {
                if (present.containsKey(et)) {
                    val r = c.textRange
                    out += Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Repeated '${c.text}' modifier", KotlinDiagnosticCodes.MODIFIERS)
                } else {
                    present[et] = c
                }
            } else if (c is KtAnnotationEntry) {
                val key = c.text.trim()
                if (key in annotations && isKnownNonRepeatable(c, decl)) {
                    val r = c.textRange
                    out += Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Repeated '$key' modifier", KotlinDiagnosticCodes.MODIFIERS)
                } else {
                    annotations += key
                }
            }
            c = c.nextSibling
        }
        fun flag(a: KtElement, b: KtElement, msg: String) {
            for (e in listOf(a, b)) {
                val r = e.textRange
                out += Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, msg, KotlinDiagnosticCodes.MODIFIERS)
            }
        }
        for ((x, y) in INCOMPATIBLE_MODIFIERS) {
            val ex = present[x]; val ey = present[y]
            if (ex != null && ey != null) flag(ex, ey, "Modifier '${ex.text}' is incompatible with '${ey.text}'")
        }
        val visible = VISIBILITY_MODIFIERS.mapNotNull { present[it] }
        if (visible.size > 1) for (e in visible) {
            val r = e.textRange
            out += Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Multiple visibility modifiers", KotlinDiagnosticCodes.MODIFIERS)
        }
        return out
    }

    /** A LOCAL `var` never reassigned could be a `val` (a hint). Reassignment = `name = …`, an augmented
     *  assignment, or `++`/`--` anywhere in the declaring block. Uses the per-block usage scan ([usageOf]). */
    private fun varCouldBeVal(prop: KtProperty): Diagnostic? {
        if (!prop.isVar) return null
        val name = prop.name ?: return null
        val block = prop.parent as? KtBlockExpression ?: return null // locals only
        if (name in usageOf(block).reassigned) return null
        val nameId = prop.nameIdentifier ?: return null
        val r = nameId.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.HINT, "Variable '$name' is never reassigned and can be a 'val'", KotlinDiagnosticCodes.VAR_COULD_BE_VAL)
    }

    private fun isPrivateDeclaration(d: KtNamedDeclaration): Boolean =
        d.hasModifier(KtTokens.PRIVATE_KEYWORD) &&
            !d.hasModifier(KtTokens.OPERATOR_KEYWORD) && !d.hasModifier(KtTokens.OVERRIDE_KEYWORD)

    /** A `private` top-level / member function or property never referenced in the file (a warning). `private`
     *  is file- or class-scoped, so a whole-file reference scan is sound. */
    private fun unusedPrivate(decl: KtNamedDeclaration, refNames: Set<String>): Diagnostic? {
        // only top-level or class-body members (not a local, not a primary-constructor parameter)
        if (decl.parent !is KtFile && decl.parent !is KtClassBody) return null
        val name = decl.name ?: return null
        if (name in refNames) return null
        val kind = if (decl is KtNamedFunction) "Function" else "Property"
        val nameId = decl.nameIdentifier ?: return null
        val r = nameId.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, "$kind '$name' is never used", KotlinDiagnosticCodes.UNUSED_PRIVATE)
    }

    /** An import whose name is never referenced in the body (a warning). Skips star imports and imports of
     *  operator/convention names (used implicitly via `+`, `[]`, `in`, destructuring, which aren't visible here). */
    private fun unusedImports(file: KtFile, refNames: Set<String>): List<Diagnostic> {
        val out = ArrayList<Diagnostic>()
        for (imp in file.importDirectives) {
            if (imp.isAllUnder) continue // star import: can't tell
            val fq = imp.importedFqName ?: continue
            val name = imp.aliasName ?: fq.shortName().asString()
            if (name.isEmpty() || name in OPERATOR_NAMES || name in refNames) continue
            val r = (imp.importedReference ?: imp).textRange
            out += Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, "Unused import directive", KotlinDiagnosticCodes.UNUSED_IMPORT)
        }
        return out
    }

    /**
     * Explicit imports whose target does not exist — Kotlin's "Unresolved reference" on the import line (`import
     * com.example.ordersystem.models.Food` when that package/type isn't anywhere on the classpath). Deliberately
     * narrow, to stay false-positive-free where it matters:
     *  - Runs ONLY when a WIRED classpath index has finished building ([classpathIndexReady]). With no index, or
     *    in "dumb mode" while it's still building, imports are trusted (any false positive there is transient and
     *    clears once indexing completes — acceptable by design).
     *  - Both CLASSIFIER-style imports (a Capitalized final segment) AND lowercase CALLABLE imports (a top-level
     *    or extension function/property — `import kotlinx.coroutines.flow.map`) are checked, each by its own
     *    existence rule. Callables were once skipped because the class-name index answers by NAME only; the
     *    per-package callable index ([KotlinSymbolService.callablePackages], proven complete + package-precise by
     *    `KotlinCallableIndexCompletenessTest`) now makes a package-precise callable check safe.
     *  - A classifier's existence is checked by NAME via the class-name index ([typeFqnKnown]), so a library type
     *    the index holds by name only (no bytecode shape) still resolves — matching how the codebase already
     *    trusts such types. A callable's existence is checked by PACKAGE + name ([callablePackages]).
     *  - A member/nested/enum-entry import into a REAL type backs off (an ancestor segment is a known type — a
     *    static/companion/object member or a Java static import like `java.lang.Math.max`), a Capitalized
     *    top-level factory function of that name backs off, so only a genuinely dead path is reported.
     */
    private fun unresolvedImports(file: KtFile): List<Diagnostic> {
        if (!service.classpathIndexReady()) return emptyList()
        val out = ArrayList<Diagnostic>()
        for (imp in file.importDirectives) {
            if (imp.isAllUnder) continue
            val fq = imp.importedFqName?.asString()?.takeIf { it.isNotBlank() } ?: continue
            if ('.' !in fq) continue
            val leaf = fq.substringAfterLast('.')
            val resolves = if (leaf.firstOrNull()?.isUpperCase() == true)
                importedClassifierResolves(fq, leaf)
            else
                importedCallableResolves(fq, leaf)
            if (resolves) continue
            val ref = imp.importedReference ?: continue
            val r = ref.textRange
            // A Java class Android does not have (`java.net.http.HttpClient`) is said to be that, with what to use.
            val why = JavaApiMissingOnAndroid.explainType(apiContext(), fq)?.let { ". $it" + javaApiAlternative(fq) }.orEmpty()
            out += Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "Unresolved reference: $leaf$why", KotlinDiagnosticCodes.UNRESOLVED,
            )
        }
        return out
    }

    /** Whether a Capitalized import [fqn] (final segment [leaf]) names something real: the type itself (incl. a
     *  nested type via [KotlinSymbolService.isKnownType]), a member/nested/enum-entry of a known parent type, or a
     *  Capitalized top-level factory function. See [unresolvedImports] for the rationale. */
    private fun importedClassifierResolves(fqn: String, leaf: String): Boolean {
        if (service.typeFqnKnown(fqn)) return true
        val parent = fqn.substringBeforeLast('.', "")
        if (parent.isNotEmpty() && service.typeFqnKnown(parent)) return true
        if (service.topLevelByName(leaf).isNotEmpty()) return true
        // A Capitalized top-level EXTENSION callable. Capitalization is a naming CONVENTION, not a rule the
        // language enforces, so the first letter cannot decide what an import names: `import
        // androidx.compose.material.icons.filled.Add` is a `val Icons.Filled.Add: ImageVector`, and every
        // Compose Material icon has that shape. [topLevelByName] queries the `top:` key only, and an
        // extension is indexed under `ext:`/`name:`, never `top:` — so without this the whole icon family
        // (`Add`, `Search`, `Warning`, …) was reported unresolved on the import line, which since 3.14 also
        // refuses every preview in the file. Same receiver-blind lookup the lowercase branch ends with.
        return parent.isNotEmpty() && parent in service.callablePackages(leaf)
    }

    /** Whether a lowercase (callable-style) import [fqn] (final segment [leaf]) names something real: a lowercase
     *  TYPE (rare but legal), a member imported THROUGH a known enclosing type (any ANCESTOR segment is a type — a
     *  static/companion/object member or `java.lang.Math.max`), or a top-level / extension callable named [leaf]
     *  declared in the parent PACKAGE ([KotlinSymbolService.callablePackages]). The ancestor-type back-off errs
     *  toward NOT flagging (a member the callable index can't see is trusted, never a false error). See
     *  [unresolvedImports]. */
    private fun importedCallableResolves(fqn: String, leaf: String): Boolean {
        if (service.typeFqnKnown(fqn)) return true // a lowercase type declared with this exact name
        val parent = fqn.substringBeforeLast('.', "")
        if (parent.isEmpty()) return true
        // Member/static/companion import: any ancestor being a known TYPE means `leaf` imports through it.
        var prefix = parent
        while (prefix.isNotEmpty()) {
            if (service.typeFqnKnown(prefix)) return true
            prefix = prefix.substringBeforeLast('.', "")
        }
        return parent in service.callablePackages(leaf)
    }

    /**
     * Two or more explicit imports that bring the SAME simple name (or alias) into scope but resolve to
     * DIFFERENT fully-qualified targets — Kotlin's `CONFLICTING_IMPORT` (`import java.util.Date` +
     * `import java.sql.Date`: a bare `Date` is then ambiguous, and the file does not compile until one is
     * aliased or removed). Every member of a conflicting group is flagged (matching the editor underlining
     * each). Conservative — purely textual on the import list, so it never resolves anything:
     *  - star imports are skipped (they don't conflict at import time; use-site ambiguity is a separate matter);
     *  - an ALIAS changes the effective name, so `import java.sql.Date as SqlDate` no longer collides;
     *  - identical duplicate imports (same target) are NOT a conflict (a single distinct target), they're
     *    merely redundant — left to the unused/duplicate handling, not flagged as ambiguous.
     */
    private fun conflictingImports(file: KtFile): List<Diagnostic> {
        val byName = LinkedHashMap<String, MutableList<KtImportDirective>>()
        for (imp in file.importDirectives) {
            if (imp.isAllUnder) continue // star import: no name brought in at import time
            val fq = imp.importedFqName ?: continue
            val name = imp.aliasName ?: fq.shortName().asString()
            if (name.isEmpty()) continue
            byName.getOrPut(name) { ArrayList() }.add(imp)
        }
        val out = ArrayList<Diagnostic>()
        for ((name, imports) in byName) {
            // Kotlin's CONFLICTING_IMPORT is CLASSIFIER-only: same-named CALLABLES (functions/properties) form a
            // legal OVERLOAD SET, not a conflict. Classifiers are Capitalized by convention, so a lowercase name
            // (`import a.process; import b.process`) is never flagged — the false positive — while a genuine type
            // clash (`java.util.Date` vs `java.sql.Date`) still is. (A same-named capitalized factory function is
            // a rare residual; resolving classifier-ness precisely needs the classpath, which may be absent here.)
            // Only a genuine ambiguity: two DIFFERENT classifiers sharing one name. Decided by what each target IS
            // when the model knows (a lowercase `class someFun` clashes too); a target known to be a top-level
            // FUNCTION (a capitalized factory, `fun X()`) overloads instead of conflicting. With nothing known,
            // the capitalization convention is the guess.
            val targets = imports.mapNotNullTo(HashSet()) { it.importedFqName?.asString() }
            if (targets.size < 2) continue
            val classifiers = targets.count { service.isKnownType(it) }
            if (classifiers < 2) {
                if (!name.first().isUpperCase()) continue
                val functions = service.topLevelByName(name).filter { it.kind == SymbolKind.METHOD }
                    .mapNotNullTo(HashSet()) { f -> f.packageName?.let { "$it.$name" } }
                // A name imported out of a known class or object that is not a nested type of it is a member (a
                // companion's `fun Inner(x: String)`), a callable, which never conflicts with a classifier.
                val members = targets.filterTo(HashSet()) { !service.isKnownType(it) && service.isKnownType(it.substringBeforeLast('.')) }
                if (targets.count { it !in functions && it !in members && !service.isKnownType(it) } + classifiers < 2) continue
                if (targets.any { it in functions && !service.isKnownType(it) }) continue
            }
            for (imp in imports) {
                val r = (imp.importedReference ?: imp).textRange
                out += Diagnostic(
                    TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                    "Conflicting import, imported name '$name' is ambiguous", KotlinDiagnosticCodes.CONFLICTING_IMPORT,
                )
            }
        }
        return out
    }

    /**
     * Statements in [block] that follow a statement which never completes normally: a bare `return`/`throw`/
     * `break`/`continue` or a `Nothing`-typed terminal (`TODO()`). Only DIRECT block statements count as
     * terminators (an `if (c) return` doesn't end the block), so this stays false-positive-free. Reported as
     * one warning spanning the dead range.
     */
    private fun unreachableCode(block: KtBlockExpression, resolver: KotlinResolver): List<Diagnostic> {
        // The control-flow analysis marks every statement after the first that never completes normally — now
        // including branch-level terminators (`if (c) return else return`, an exhaustive-with-else `when` whose
        // arms all jump), not just a top-level `return`/`throw`/`Nothing`-call. Dead statements are contiguous.
        val dead = KotlinControlFlow(resolver).deadStatements(block)
        if (dead.isEmpty()) return emptyList()
        val first = dead.first()
        val last = dead.last()
        return listOf(Diagnostic(TextRange(first.textRange.startOffset, last.textRange.endOffset), Severity.WARNING, "Unreachable code", KotlinDiagnosticCodes.UNREACHABLE))
    }

    /**
     * An argument-count mismatch for a call to a function declared in THIS file, the only place the exact
     * arity is readable from the PSI (default values, varargs, trailing lambda), so it's safe. A unique
     * same-file candidate by name (skipped if overloaded or has a vararg) whose required/maximum arity the
     * call violates is flagged.
     */
    /**
     * A call (member, top-level, or constructor — source OR binary) that omits a REQUIRED argument: `Button { }`
     * without `onClick`. Delegates to [KotlinResolver.missingRequiredArgument], which is sound across overloads
     * and backs off whenever per-parameter defaults aren't known. Reported as `kt.argumentCount` (the same code
     * as the same-file check), so quick-fixes keyed on it apply uniformly. The span is the argument list, or the
     * callee name for a bare trailing-lambda call (`Button { }`, which has no `(...)`).
     */
    private fun missingRequiredArgument(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val missing = runCatching { resolver.missingRequiredArgument(call) }.getOrNull() ?: return null
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
        val r = call.valueArgumentList?.textRange ?: callee.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "No value passed for required parameter $missing of '${callee.getReferencedName()}'", KotlinDiagnosticCodes.ARGUMENT_COUNT,
        )
    }

    private fun argumentCountMismatch(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
        if (call.parent is KtQualifiedExpression && (call.parent as KtQualifiedExpression).selectorExpression === call) return null // member call: receiver unknown
        if (call.valueArguments.any { it.isNamed() || it.getSpreadElement() != null }) return null // named/spread: arity rules differ
        val name = callee.getReferencedName()
        val candidates = call.containingKtFile.declarations.filterIsInstance<KtNamedFunction>()
            .filter { it.name == name && it.receiverTypeReference == null }
        val fn = candidates.singleOrNull() ?: return null // overloaded or not same-file → don't guess
        // A class of the same name makes the call a possible CONSTRUCTOR call (`class Foo` beside the factory
        // `fun Foo(x: Int)`), which this function's arity says nothing about.
        if (resolver.constructorTypeFqn(name, callee.textRange.startOffset) != null) return null
        // A LOCAL function of the same name SHADOWS that top-level one, so its arity is not this call's
        // (`fun f() { fun g() {}; g() }` beside a top-level `fun g(a: Int)`). The local is judged by the
        // resolved-symbol checks instead. Only reached once a same-named top-level function exists, so the
        // scope walk stays off the common path.
        if (localFunctionsInScope(call, call.textRange.startOffset, name).isNotEmpty()) return null
        // So does a member of an enclosing class or an implicit receiver.
        if (resolver.enclosingClassMembersContain(call.textRange.startOffset, name)) return null
        // So does a nearer function-typed VALUE (a parameter `f: (T) -> R`, a local, a class property): the call
        // is its `invoke`, judged by the resolved-symbol checks.
        if (runCatching { resolver.nearerValueInvokeTargets(call, name) }.getOrNull() != null) return null
        val params = fn.valueParameters
        if (params.any { it.isVarArg }) return null
        val required = params.count { !it.hasDefaultValue() && !it.isVarArg }
        val max = params.size
        val n = call.valueArguments.size
        if (n in required..max) return null
        val r = call.valueArgumentList?.textRange ?: callee.textRange
        val msg = if (n > max) "Too many arguments for '$name' (expected ${if (required == max) "$max" else "$required..$max"})"
        else "No value passed for ${required - n} required argument(s) of '$name'"
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, msg, KotlinDiagnosticCodes.ARGUMENT_COUNT)
    }

    /**
     * A constructor call (`TextView(this)`, `Foo(1, 2)`) whose arguments don't fit any of the type's
     * constructors. Conservative — designed to never false-positive over the parse-only model:
     *  - only a capitalized callee that resolves to a KNOWN type whose constructors are enumerable;
     *  - **count**: flagged only when NO constructor has the argument count AND none could be variadic
     *    (an array/vararg param makes the arity open); skipped entirely for binary Kotlin classes (their
     *    metadata doesn't surface default arguments, so a same-arity check would be unsound);
     *  - **type**: an argument whose inferred type is not assignable to the parameter type of the unique
     *    arity-matching constructor (same [isMismatch] rule as a declaration's `val a: T = …` — both types
     *    must be fully-known concrete types, so an unmodeled/partial hierarchy backs off instead of
     *    false-flagging). Named/spread arguments are skipped.
     */
    private fun constructorCallMismatch(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
        if (call.valueArguments.any { it.isNamed() || it.getSpreadElement() != null }) return null
        // The type name: a bare `Foo(…)`, or a qualified `pkg.Foo(…)`/`Outer.Inner(…)` where the call is the
        // selector (the receiver text + the callee name). `constructorTypeFqn` rejects it unless it resolves to
        // a known type, so a real member call (`list.add(x)`, `obj.method()`) is left to other checks.
        val parent = call.parent
        val name = if (parent is KtQualifiedExpression && parent.selectorExpression === call) {
            parent.receiverExpression.text + "." + callee.getReferencedName()
        } else {
            callee.getReferencedName()
        }
        val fqn = resolver.constructorTypeFqn(name, callee.textRange.startOffset) ?: return null
        if (service.hasKotlinMetadata(fqn)) return null // binary Kotlin: default args not visible → don't guess
        val ctors = service.constructorsOf(fqn)
        if (ctors.isEmpty()) return null
        val n = call.valueArguments.size
        // A vararg/array parameter (the display keeps `[]`) makes the arity open — don't flag the count.
        val variadic = ctors.any { it.signature?.contains("[]") == true }
        if (!variadic && ctors.none { it.paramTypes.size == n } && !(name == callee.getReferencedName() && defaultImportedConstructorTakes(name, fqn, n))) {
            val arities = ctors.map { it.paramTypes.size }.distinct().sorted().joinToString("/")
            val r = call.valueArgumentList?.textRange ?: callee.textRange
            return Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "No constructor of '$name' takes $n argument(s) (expected $arities)", KotlinDiagnosticCodes.CONSTRUCTOR_ARGS,
            )
        }
        // Per-argument type check against the unique arity-matching constructor.
        val match = ctors.singleOrNull { it.paramTypes.size == n } ?: return null
        for ((i, arg) in call.valueArguments.withIndex()) {
            val expr = arg.getArgumentExpression() ?: continue
            val pt = match.paramTypes.getOrNull(i) as? KotlinType ?: continue
            val at = resolver.inferType(expr) ?: continue
            if (isMismatch(pt, at)) {
                val r = expr.textRange
                return mismatchDiagnostic(r.startOffset, r.endOffset, at, pt)
            }
        }
        return null
    }

    /** Whether the default-imported classifier named [name] (`kotlin.Array`), when it is not [ownFqn] itself, has
     *  a constructor of [n] parameters. */
    internal fun defaultImportedConstructorTakes(name: String, ownFqn: String?, n: Int): Boolean {
        val fallback = Builtins.DEFAULT_SIMPLE_TYPES[name]?.takeIf { it != ownFqn } ?: return false
        val ctors = service.constructorsOf(fallback).ifEmpty {
            service.builtinShapeFor(fallback)?.members?.filter { it.kind == SymbolKind.CONSTRUCTOR }.orEmpty()
        }
        return ctors.any { it.paramTypes.size == n }
    }

    /**
     * The same check as [constructorCallMismatch] but for a class declared in THIS file, where the PSI gives
     * exact arity (default values + varargs) — the binary path can't (the typeShape index/decode has no source
     * class, and binary metadata hides defaults). A bare `Foo(args)` whose callee is a same-file `KtClass`
     * ([sameFileClassNamed] scopes the name: a NESTED or sibling class first, then the file's top level): its
     * argument count must fit some constructor's required..max, and each argument's inferred type must be
     * assignable to the corresponding parameter of the unique arity-fitting constructor (the [isMismatch]
     * rule). Backs off on overloads it can't reason about: a companion object (a possible `invoke` operator),
     * any variadic constructor, and non-instantiable kinds.
     */
    private fun sameFileConstructorMismatch(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
        if (call.parent is KtQualifiedExpression && (call.parent as KtQualifiedExpression).selectorExpression === call) return null
        if (call.valueArguments.any { it.isNamed() || it.getSpreadElement() != null }) return null
        val name = callee.getReferencedName()
        if (name.firstOrNull()?.isUpperCase() != true) return null
        // A LOCAL class in scope that can take the call is what it constructs, whatever the file declares further out.
        resolver.localTypesInScope(callee.textRange.startOffset)[name]?.let { local ->
            if (resolver.localConstructorTakes(local, call)) return null
        }
        val cls = sameFileClassNamed(call, name)
            ?: identityAliasTarget(call.containingKtFile, name)?.let { sameFileClassNamed(call, it) } ?: return null
        if (cls.isInterface() || cls.isAnnotation() || cls.isEnum() || cls.companionObjects.isNotEmpty()) return null
        // A FUNCTION of the class's name is the factory idiom (`class Foo` beside `fun Foo(x: Int)`), and the
        // call may be to it; the constructors alone cannot say the arguments are wrong.
        if (runCatching { resolver.callTargets(call) }.getOrDefault(emptyList()).any { it.kind == SymbolKind.METHOD }) return null
        if (call.containingKtFile.declarations.any { it is KtNamedFunction && it.name == name }) return null
        val ctors = constructorParameterLists(cls)
        if (ctors.any { params -> params.any { it.isVarArg } }) return null // open arity → don't guess
        val n = call.valueArguments.size
        // K2 resolves a call level by level and takes the first level with an APPLICABLE candidate: when the
        // file's own `class Array<E>(e: E)` cannot take `Array(1) { }`, the default-imported `kotlin.Array`
        // constructor further out can, and the call is that one (kt15161).
        if (ctors.none { n in it.count { p -> !p.hasDefaultValue() }..it.size } &&
            defaultImportedConstructorTakes(name, cls.fqName?.asString(), n)
        ) return null
        // A LOCAL class that cannot take the call leaves it to the file's class of that name further out, when that
        // one can (K2's tower moves on to the next level: `class X(y: Int)` in a function, `X("")` is the top-level
        // `X(x: String)`).
        if (cls.parent !is dev.ide.kotlin.syntax.psi.KtFile && cls.getStrictParentOfType<dev.ide.kotlin.syntax.psi.KtBlockExpression>() != null) {
            val outer = call.containingKtFile.declarations.filterIsInstance<dev.ide.kotlin.syntax.psi.KtClass>().singleOrNull { it.name == name }
            if (outer != null && outer !== cls && constructorParameterLists(outer).any { params ->
                    n in params.count { p -> !p.hasDefaultValue() }..params.size && call.valueArguments.withIndex().all { (i, arg) ->
                        val expr = arg.getArgumentExpression() ?: return@all true
                        val pt = service.typeFromText(params.getOrNull(i)?.typeReference?.text, resolver.fileContext, null) ?: return@all true
                        !isMismatch(pt, resolver.inferType(expr) ?: return@all true)
                    }
                }) return null
        }
        if (ctors.none { n in it.count { p -> !p.hasDefaultValue() }..it.size }) {
            val arities = ctors.flatMap { it.count { p -> !p.hasDefaultValue() }..it.size }.distinct().sorted().joinToString("/")
            val r = call.valueArgumentList?.textRange ?: callee.textRange
            return Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "No constructor of '$name' takes $n argument(s) (expected $arities)", KotlinDiagnosticCodes.CONSTRUCTOR_ARGS,
            )
        }
        // Type-check against the unique constructor whose arity fits.
        val match = ctors.singleOrNull { n in it.count { p -> !p.hasDefaultValue() }..it.size } ?: return null
        for ((i, arg) in call.valueArguments.withIndex()) {
            val expr = arg.getArgumentExpression() ?: continue
            val pt = service.typeFromText(match.getOrNull(i)?.typeReference?.text, resolver.fileContext, enclosingClassFqnOf(expr))
                ?: continue
            val at = resolver.inferType(expr) ?: continue
            if (isMismatch(pt, at)) {
                val r = expr.textRange
                return mismatchDiagnostic(r.startOffset, r.endOffset, at, pt)
            }
        }
        return null
    }

    /**
     * The same-file `KtClass` that a bare capitalized callee names, scoped the way Kotlin scopes a classifier:
     * the LEXICALLY enclosing classes innermost-out — so a NESTED class (`Level` inside `object Api { data
     * class Level(…) }`) or a sibling nested class is found before the file's top level, which is tried last.
     * Only the first scope that claims the name is consulted; an inner scope's declaration shadows an outer
     * one, and reaching past it would judge the call against a class it doesn't mean.
     *
     * A nested classifier is also INHERITED, so each enclosing class's own body is followed by its supertype
     * chain (`N` inside `class Sub : Base()` where `Base` declares `class N`) — matching the order Kotlin
     * resolves them in. Only supertypes declared in THIS file are followed, since exact arity needs the PSI;
     * a supertype from elsewhere is a miss, never a wrong verdict.
     *
     * Null when the claiming scope can't be judged: two same-named classes there, or a non-constructible
     * `object` of that name (which shadows an outer class but is not what `Level(…)` calls).
     */
    /**
     * The class a top-level typealias of this file stands for when it passes its own type parameters straight
     * through, in order (`typealias C<T> = Cons<T>`, `typealias N = Num`): a constructor call through it is a call of
     * that class's constructor, with nothing to substitute. Null for any other alias.
     */
    internal fun identityAliasTarget(file: KtFile, name: String): String? {
        val alias = file.declarations.firstOrNull { it is dev.ide.kotlin.syntax.psi.KtTypeAlias && it.name == name }
            as? dev.ide.kotlin.syntax.psi.KtTypeAlias ?: return null
        val user = alias.typeReference?.typeElement as? KtUserType ?: return null
        if (user.qualifier != null) return null
        val own = alias.typeParameters.map { it.name ?: return null }
        val passed = user.typeArguments.map { (it.typeReference?.typeElement as? KtUserType)?.takeIf { u -> u.typeArguments.isEmpty() }?.referencedName ?: return null }
        if (own != passed) return null
        return user.referencedName?.takeIf { it != name }
    }

    internal fun sameFileClassNamed(call: KtCallExpression, name: String): KtClass? {
        val file = call.containingKtFile
        // Every class/object in the file by SIMPLE name, for following a supertype reference to its PSI.
        val byName = HashMap<String, KtClassOrObject>()
        fun collect(decls: List<KtDeclaration>) {
            for (d in decls) if (d is KtClassOrObject && d !is KtEnumEntry) {
                d.name?.let { byName.getOrPut(it) { d } }
                collect(d.declarations)
            }
        }
        collect(file.declarations)

        // The scopes to consult, innermost-out: each enclosing class's own body, then its supertype chain's
        // bodies, and the file's top level last.
        val scopes = ArrayList<List<KtDeclaration>>()
        var node: KtElement? = call
        while (node != null) {
            if (node is KtClassOrObject) {
                scopes += node.declarations
                val seen = HashSet<KtClassOrObject>()
                val queue = ArrayDeque<KtClassOrObject>().apply { add(node) }
                while (queue.isNotEmpty()) {
                    val cls = queue.removeFirst()
                    if (!seen.add(cls)) continue // a cyclic supertype list in mid-edit code
                    for (entry in cls.superTypeListEntries) {
                        val ref = entry.typeReference?.text?.substringBefore('<')?.substringAfterLast('.')?.trim()
                        val sup = ref?.let { byName[it] } ?: continue
                        if (sup in seen) continue
                        scopes += sup.declarations
                        queue.add(sup)
                    }
                }
            }
            node = node.parent
        }
        scopes += file.declarations
        for (decls in scopes) {
            val hits = decls.filterIsInstance<KtClass>().filter { it.name == name }
            if (hits.isNotEmpty()) return hits.singleOrNull()
            if (decls.any { it is KtObjectDeclaration && it.name == name }) return null
        }
        return null
    }

    /** A same-file class's constructor parameter lists: the primary (or an implicit no-arg when there are no
     *  explicit constructors at all) plus every secondary constructor. */
    internal fun constructorParameterLists(cls: KtClass): List<List<KtParameter>> {
        val lists = ArrayList<List<KtParameter>>()
        cls.primaryConstructor?.let { lists.add(it.valueParameters) }
        cls.secondaryConstructors.forEach { c: KtSecondaryConstructor -> lists.add(c.valueParameters) }
        if (lists.isEmpty()) lists.add(emptyList()) // no explicit constructor → implicit no-arg
        return lists
    }

    /** Why a single overload candidate does NOT accept a call's arguments — or [Ok] when it does. Drives
     *  [callNotApplicable]'s cross-overload verdict + message selection. */
    private sealed interface Applicability {
        object Ok : Applicability
        object TooMany : Applicability        // a positional argument falls past the (non-vararg) arity
        object MissingRequired : Applicability // a required parameter is unfilled (deferred to missingRequiredArgument)
        object NamedUnknown : Applicability    // a named argument matches no parameter (deferred to unknownNamedArguments)
        object LambdaNotApplicable : Applicability // a trailing lambda with no function-typed last parameter to land on
        /** A positional argument's type isn't assignable to its parameter; [prefix] = how many leading
         *  arguments this overload matched (higher = better fit, used to pick the overload to report against). */
        class TypeBad(val arg: KtExpression, val expected: KotlinType, val actual: KotlinType, val prefix: Int) : Applicability {
            /** The mismatched arguments after the first, in order. */
            val more = ArrayList<TypeBad>()
        }
    }

    /**
     * A call to a regular function or member whose arguments fit NONE of the resolved overloads — Kotlin's
     * TOO_MANY_ARGUMENTS / ARGUMENT_TYPE_MISMATCH / NONE_APPLICABLE for the non-constructor case (constructors
     * go through [constructorCallMismatch]; a missing required argument through [missingRequiredArgument]). This
     * catches what the narrow same-file [argumentCountMismatch] misses: an OVERLOADED or library callable like
     * Compose's `Text(...)` invoked as `Text("x", 1231)`, where no overload takes `(String, Int)`.
     *
     * Conservative over the parse-only model — judged across the full overload set from the index-backed
     * [KotlinResolver.callTargets], and flagged only when EVERY candidate is provably inapplicable:
     *  - only METHOD candidates are judged; but if the callee ALSO resolves to a CONSTRUCTOR (a class with a
     *    same-named factory function — Compose's `BorderStroke(w, color)` beside the class's `(w, brush)`
     *    constructor, or `Color(...)`), the whole check backs off: the constructor may accept an argument no
     *    function overload does (`SolidColor` fits `brush: Brush` but not `color: Color`), and the method-only
     *    verdict can't see it, so judging by the functions alone would false-flag a valid call. The
     *    constructor side is owned by [constructorCallMismatch]/[sameFileConstructorMismatch];
     *  - backs off entirely on a spread argument (arity opaque) or if ANY candidate has unknown per-parameter
     *    defaults (its `paramHasDefault` size ≠ its arity — Java bytecode / a stale cache might accept the call);
     *  - the per-argument type check is the same [isMismatch] rule used everywhere else (both types fully-known
     *    concrete, numeric/numeric + `Nothing` excused, type parameters skipped), so an unmodeled type backs off.
     * Reports the most specific failure: a positional TYPE mismatch against the best-fitting overload (the one
     * that matched the most leading arguments — so `Text("x", 1231)` blames the `1231`, not the `"x"`), else a
     * "too many arguments". Reused codes (`kt.typeMismatch` / `kt.argumentCount`) keep quick-fixes uniform.
     */
    private fun callNotApplicable(call: KtCallExpression, resolver: KotlinResolver): List<Diagnostic> =
        callNotApplicable(callNotApplicableFirst(call, resolver))

    private fun callNotApplicable(firstBad: Pair<Diagnostic, Applicability.TypeBad?>?): List<Diagnostic> {
        val (first, tb) = firstBad ?: return emptyList()
        // A call with one candidate has each of its mismatched arguments reported, as the compiler does; with
        // several it is the call that fits none of them.
        if (tb == null) return listOf(first)
        return listOf(first) + tb.more.map { m ->
            val r = m.arg.textRange
            mismatchDiagnostic(r.startOffset, r.endOffset, m.actual, m.expected)
        }
    }

    /** The call's first applicability error, with the type mismatch behind it when the call has one candidate. */
    private fun callNotApplicableFirst(call: KtCallExpression, resolver: KotlinResolver): Pair<Diagnostic, Applicability.TypeBad?>? {
        val spread = call.valueArguments.any { it.getSpreadElement() != null }
        // A spread is judged only against one source candidate with a vararg, each spread landing in it by position
        // or by its name: the spread argument must then be an array of fitting elements.
        if (spread && call.valueArguments.withIndex().any { (i, a) ->
                a.getSpreadElement() != null && a.getArgumentName() == null && call.valueArguments.take(i).any { it.getArgumentName() != null }
            }) return null
        val targets = runCatching { resolver.callTargets(call) }.getOrDefault(emptyList())
        // A same-named constructor overload might accept the call even when no function does — the method-only
        // judgment below is unsound then, so defer to the constructor checks (see kdoc).
        if (targets.any { it.kind == SymbolKind.CONSTRUCTOR }) return null
        val candidates = targets.filter { it.kind == SymbolKind.METHOD }
        if (candidates.isEmpty()) return null
        if (spread) {
            val c = candidates.distinctBy { it.paramTypes.size to it.varargParamIndex }.singleOrNull() ?: return null
            if (!c.origin.fromSource || c.varargParamIndex < 0) return null
            val firstSpread = call.valueArguments.indexOfFirst { it.getSpreadElement() != null && it.getArgumentName() == null }
            if (firstSpread in 0 until c.varargParamIndex) return null
        }
        val verdicts = ArrayList<Applicability>(candidates.size)
        for (c in candidates) verdicts += applicability(c, call, resolver) ?: return null // unjudgeable → back off
        if (verdicts.any { it is Applicability.Ok }) return null // some overload accepts the call
        // Prefer the precise type mismatch from the overload that matched the most leading arguments.
        verdicts.filterIsInstance<Applicability.TypeBad>().maxByOrNull { it.prefix }?.let { tb ->
            val distinct = candidates.distinctBy { c ->
                val at = (c.declaration() as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi?.textRange?.startOffset
                if (c.origin.fromSource && at != null) Pair(c.origin.file?.toString(), at) else c
            }
            val r = tb.arg.textRange
            return mismatchDiagnostic(r.startOffset, r.endOffset, tb.actual, tb.expected) to tb.takeIf { distinct.size == 1 }
        }
        // The trailing lambda can't be placed in ANY overload (every one's last parameter is non-functional) —
        // `Text("Title") { }`. Reported only when unanimous, so a sibling overload that DOES take a lambda (which
        // failed for another reason) doesn't get blamed here; the span is the offending lambda.
        if (verdicts.all { it is Applicability.LambdaNotApplicable }) {
            val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
            // A slot of type `Any` takes the lambda; what K2 reports is that nothing types its untyped parameters
            // (CANNOT_INFER_VALUE_PARAMETER_TYPE, [lambdaToNonFunctionParameter]), not a missing function type.
            if (candidates.all { c ->
                    (c.paramTypes.lastOrNull() as? KotlinType)?.qualifiedName.let { it == "kotlin.Any" || it == "java.lang.Object" }
                }) return null
            val r = (call.valueArguments.lastOrNull() as? KtLambdaArgument)?.textRange ?: return null
            return Pair<Diagnostic, Applicability.TypeBad?>(Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "'${callee.getReferencedName()}' has no function-type parameter for this trailing lambda", KotlinDiagnosticCodes.ARGUMENT_COUNT,
            ), null)
        }
        // No candidate failed on a type; defer the named/missing cases to their dedicated checks and only own the
        // "too many arguments" verdict (which no other check reports for an overloaded / library / member call).
        if (verdicts.all { it is Applicability.TooMany }) {
            val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
            val arities = candidates.mapNotNull { c ->
                if (c.varargParamIndex >= 0) null else maxOf(c.paramTypes.size, c.paramNames.size)
            }.distinct().sorted().joinToString("/")
            val r = call.valueArgumentList?.textRange ?: callee.textRange
            val expected = if (arities.isEmpty()) "" else " (expected $arities)"
            return Pair<Diagnostic, Applicability.TypeBad?>(Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "Too many arguments for '${callee.getReferencedName()}'$expected", KotlinDiagnosticCodes.ARGUMENT_COUNT,
            ), null)
        }
        return null
    }

    /**
     * A call that fits TWO OR MORE overloads with no most-specific one to pick — Kotlin's
     * OVERLOAD_RESOLUTION_AMBIGUITY (`f(1, 1)` where both `f(Int, Any)` and `f(Any, Int)` apply; `p(null)` where
     * both `p(String?)` and `p(Int?)` apply). The counterpart to [callNotApplicable] (which owns the NONE-apply
     * case): here two-plus candidates ARE applicable but none is more specific than the rest.
     *
     * Ruthlessly conservative so it never false-positives over the parse-only model:
     *  - only same-EXACT-arity, vararg-free candidates are compared (defaults/varargs make specificity subtle);
     *  - every compared PARAMETER must be a known, concrete, non-type-parameter, non-functional type, and every
     *    ARGUMENT must be a null literal or concretely typed — otherwise applicability may have skipped a slot;
     *  - identical signatures are de-duplicated (the same declaration surfaced twice is not an ambiguity);
     *  - if a unique most-specific candidate exists ([uniqueMostSpecific]) the call resolves — not flagged.
     */
    private fun overloadAmbiguity(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val args = call.valueArguments
        for (a in args) {
            if (a.getSpreadElement() != null) return null
            if (a.getArgumentName() != null) return null // named args → positional map invalid; back off
            // A lambda or an empty argument is never judged below; deciding it first skips resolving the call.
            if (a is KtLambdaArgument || a.getArgumentExpression() == null) return null
        }
        val n = args.size
        val candidates = runCatching { resolver.callTargets(call) }.getOrDefault(emptyList())
            .filter { it.kind == SymbolKind.METHOD }
        if (candidates.size < 2) return null
        // Only exact-arity, non-vararg overloads are compared; fewer than two of them can never be ambiguous.
        if (candidates.count { it.paramTypes.size == n && it.varargParamIndex < 0 } < 2) return null
        val applicable = ArrayList<KotlinSymbol>()
        for (c in candidates) {
            val v = applicability(c, call, resolver) ?: return null // unjudgeable → back off
            if (v is Applicability.Ok) applicable += c
        }
        var distinct = applicable
            .filter { it.paramTypes.size == n && it.varargParamIndex < 0 }
            // By the KOTLIN type of each parameter: Java's `int` and `Integer` are both `Int` to a Kotlin caller,
            // so JUnit 5's `assertEquals(int, int)` / `(int, Integer)` / `(Integer, int)` / `(Integer, Integer)`
            // are one signature here, not four rivals. kotlinc picks among them without complaint.
            .distinctBy { c ->
                c.paramTypes.joinToString(",") { p ->
                    (p as? KotlinType)?.qualifiedName?.let { Builtins.kotlinTypeFor(it) ?: it } ?: "?"
                }
            }
        if (distinct.size < 2) return null
        // Every compared parameter must be precisely comparable, else specificity isn't decidable → back off.
        if (distinct.any { c -> c.paramTypes.any { p -> p !is KotlinType || p.isTypeParameter || isFunctional(p) || !service.isKnownType(p.qualifiedName) } }) return null
        // Every argument must be a null literal or a concretely-typed value (applicability skips unknown/functional).
        val argTypes = args.map { a ->
            val e = a.getArgumentExpression() ?: return null
            if (isNullLiteral(e)) null
            else resolver.inferType(e)?.takeIf { !it.isTypeParameter && !isFunctional(it) && service.isKnownType(it.qualifiedName) } ?: return null
        }
        // Numeric-exact refinement: isMismatch excuses ALL numeric/numeric pairs (for integer-literal adaptation),
        // so `println(anInt)` admits the Byte/Short/Long/… overloads too. A non-literal numeric argument is really
        // applicable only to the SAME numeric parameter or a non-numeric (supertype) one — drop the rest so the
        // exact overload (`println(Int)`) is the unique winner instead of a false Byte-vs-Short ambiguity.
        distinct = distinct.filter { c ->
            argTypes.indices.all { i ->
                val an = argTypes[i]?.let { Builtins.kotlinTypeFor(it.qualifiedName) ?: it.qualifiedName }
                if (an == null || an !in NUMERIC_RANK) return@all true
                val pn = (c.paramTypes.getOrNull(i) as? KotlinType)?.let { Builtins.kotlinTypeFor(it.qualifiedName) ?: it.qualifiedName } ?: return@all true
                pn !in NUMERIC_RANK || pn == an
            }
        }
        // A `null` argument only fits a parameter that takes null: `println(null)` is `println(Any?)`, not a
        // tie with `println(Int)`. A Java parameter is a platform type and still takes it.
        distinct = distinct.filter { c ->
            val java = c.declaringClassFqn?.let { service.isJavaType(it) } == true
            java || argTypes.indices.all { i -> argTypes[i] != null || (c.paramTypes.getOrNull(i) as? KotlinType)?.nullable != false }
        }
        // A member always wins over an extension of the same name, so only members can tie with each other.
        distinct.filter { !it.isExtension }.let { members -> if (members.isNotEmpty()) distinct = members }
        if (distinct.size < 2) return null
        if (uniqueMostSpecific(distinct) != null) return null // a most-specific overload resolves it
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
        val r = callee.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Overload resolution ambiguity: '${callee.getReferencedName()}' matches multiple functions", KotlinDiagnosticCodes.OVERLOAD_AMBIGUITY,
        )
    }

    /** The single candidate that is at-least-as-specific as EVERY other (each of its parameter types is a subtype
     *  of the corresponding parameter type of the other), or null when zero or several such maximal candidates
     *  exist (the ambiguous case). Mirrors Kotlin's most-specific-candidate rule over value-parameter types. */
    private fun uniqueMostSpecific(cands: List<KotlinSymbol>): KotlinSymbol? =
        cands.filter { a -> cands.all { b -> a === b || atLeastAsSpecific(a, b) } }.singleOrNull()

    /** Whether [a] is at least as specific as [b]: same arity and each of [a]'s parameter types is [b]'s type or
     *  a subtype of it (a value of [a]'s parameter could be passed where [b]'s is expected). Numeric parameters
     *  are ordered by NUMERIC_RANK (`Int` more specific than `Long` …) so that a numeric-coercible argument — for
     *  which applicability treats every numeric overload as applicable — still has a unique most-specific overload
     *  (`println(Int)` for `println(anInt)`), rather than a false ambiguity between the incomparable numerics. */
    private fun atLeastAsSpecific(a: KotlinSymbol, b: KotlinSymbol): Boolean {
        if (a.paramTypes.size != b.paramTypes.size) return false
        return a.paramTypes.indices.all { i ->
            val ap = a.paramTypes[i] as? KotlinType ?: return false
            val bp = b.paramTypes[i] as? KotlinType ?: return false
            // Canonicalize JVM names to Kotlin classifiers (`java.lang.Integer` → `kotlin.Int`), as isMismatch
            // does — otherwise a numeric overload from bytecode wouldn't match NUMERIC_RANK and would look
            // incomparable, producing a false ambiguity on `println(anInt)`.
            val apn = Builtins.kotlinTypeFor(ap.qualifiedName) ?: ap.qualifiedName
            val bpn = Builtins.kotlinTypeFor(bp.qualifiedName) ?: bp.qualifiedName
            val ar = NUMERIC_RANK[apn]
            val br = NUMERIC_RANK[bpn]
            when {
                bpn == apn -> true
                bpn == "kotlin.Any" -> true                              // Any is the top type; anything ⪯ Any
                ar != null && br != null -> ar <= br                     // both numeric → smaller is more specific
                ar != null && bpn in NUMERIC_SUPERTYPES -> true          // a numeric ⪯ Number/Comparable
                else -> bp.isAssignableFrom(ap)
            }
        }
    }

    private val NUMERIC_SUPERTYPES = setOf("kotlin.Number", "kotlin.Comparable")

    /** Evaluate one overload [c] against [call]: map each argument to a parameter (named by name, a trailing
     *  lambda to the last parameter, the rest by position), type-check the positional non-vararg ones, and
     *  report the first blocking reason. Returns null when [c] can't be judged soundly (unknown defaults). */
    private fun applicability(c: KotlinSymbol, call: KtCallExpression, resolver: KotlinResolver): Applicability? {
        // `paramHasDefault` is sometimes incomplete for an index-decoded member (a library interface member
        // reached via the type-shape index). That only makes the MISSING-REQUIRED verdict unreliable — the
        // positional TYPE-mismatch check below uses only `paramTypes`, so we still run it and just skip the
        // missing-required judgment when defaults are unknown (return Ok rather than back off from the call
        // entirely). This is what lets `items(list) { }` bound to the in-scope `items(count: Int, …)` member
        // report the `MutableList<String>` vs `Int` mismatch (matching the compiler) even though that member's
        // decoded defaults are missing.
        val defaultsKnown = c.paramTypes.isEmpty() || c.paramHasDefault.size == c.paramTypes.size
        val paramCount = maxOf(c.paramTypes.size, c.paramNames.size)
        val vararg = c.varargParamIndex
        // A trailing lambda must land on the LAST parameter (Kotlin's rule), which must therefore be a function
        // type or a SAM. If there's no parameter for it, or the last parameter is a KNOWN non-functional, non-SAM
        // type (`Text("x") { }` → the last param is `TextStyle`), the lambda can't be placed in this overload.
        // An unknown last-param type (or a vararg, whose arity is open) backs off — could legitimately take it.
        val trailingLambda = call.valueArguments.lastOrNull() as? KtLambdaArgument
        if (trailingLambda != null && vararg < 0) {
            if (paramCount == 0) return Applicability.LambdaNotApplicable
            val lpt = c.paramTypes.getOrNull(paramCount - 1) as? KotlinType
            // `Any`/`Any?` (and a type parameter, never known here) takes a lambda as it takes any value: `fun foo(a:
            // Any)` called as `foo { }` is valid.
            // Not a lambda with untyped parameters, though: nothing in `Any` says what `{ x -> }`'s `x` is.
            val untypedParams = trailingLambda.getLambdaExpression()?.valueParameters?.any { it.typeReference == null } == true
            val takesAnyValue = (lpt?.qualifiedName == "kotlin.Any" || lpt?.qualifiedName == "java.lang.Object") && !untypedParams
            if (lpt != null && service.isKnownType(lpt.qualifiedName) && !isFunctional(lpt) && service.functionalShape(lpt) == null &&
                !takesAnyValue)
                return Applicability.LambdaNotApplicable
        }
        val supplied = HashSet<Int>()
        var typeBad: Applicability.TypeBad? = null
        var prefix = 0
        // Type arguments written at the call (`checkSubtype<Int>(x)`) are taken verbatim, so a parameter typed
        // by one of them is that type exactly.
        val explicit: Map<String, TypeRef> = call.typeArgumentList?.arguments
            ?.takeIf { c.typeParameters.isNotEmpty() && it.size == c.typeParameters.size }
            ?.let { resolver.inferTypeArguments(c, call).takeIf { b -> b.size == c.typeParameters.size } }
            .orEmpty()
        call.valueArguments.forEachIndexed { i, arg ->
            val named = arg.getArgumentName()?.asName?.identifier
            val idx = when {
                named != null -> c.paramNames.indexOf(named).let { if (it < 0) return Applicability.NamedUnknown else it }
                arg is KtLambdaArgument -> (paramCount - 1).coerceAtLeast(0)
                else -> i
            }
            // A positional argument past the fixed arity with no vararg to absorb it → too many.
            if (named == null && arg !is KtLambdaArgument && idx >= paramCount && vararg < 0) return Applicability.TooMany
            supplied += idx
            // Type-check a positional/named argument bound to a non-vararg parameter slot. The vararg slot (and
            // anything folding into it) is open-typed here — left to other reasoning.
            if (arg !is KtLambdaArgument && (vararg < 0 || idx < vararg)) {
                val expr = arg.getArgumentExpression()
                val pt = (c.paramTypes.getOrNull(idx) as? KotlinType)?.let { p ->
                    when {
                        // A parameter typed by a builder lambda's still-open type variable, which an earlier
                        // statement of the lambda has already fixed on demand (`otvOwner.constrain(x)` after
                        // `otvOwner.provide().foo()`): the argument must fit what it was fixed to.
                        p.typeArguments.isEmpty() && p.qualifiedName !in c.typeParameters &&
                            (p.isTypeParameter || !service.isKnownType(p.qualifiedName)) ->
                            resolver.postponedVariableFixedAt(call, p.qualifiedName)
                                ?.let { t -> if (p.nullable) t.withNullable(true) else t } ?: p
                        explicit.isEmpty() -> p
                        // Checked against a written type argument only where the argument's own type is read, not
                        // inferred: these calls (`checkSubtype<Int>(x)`) are mostly asking what a smart cast or an
                        // inference made of `x`, which is where this model is weakest.
                        expr == null || !typeReadOffTheTree(expr, resolver) -> p
                        // A symbol read back from the index may name its type parameter without marking it one.
                        p.typeArguments.isEmpty() && p.qualifiedName in explicit ->
                            (explicit.getValue(p.qualifiedName) as? KotlinType)?.let { t -> if (p.nullable) t.withNullable(true) else t } ?: p
                        explicit.keys.any { resolver.mentionsTypeParam(p, it) } -> service.substitute(p, explicit) as? KotlinType ?: p
                        else -> p
                    }
                }
                val at = expr?.let { resolver.inferType(it) }
                // A FUNCTIONAL argument (lambda / callable reference / function-typed value) is left unchecked:
                // its shape vs. the expected type is too imprecise to flag soundly, and these dominate Compose
                // call sites. For a NON-function argument we DO check: against a non-function parameter with the
                // ordinary assignability rule, and against a FUNCTION parameter as a category error — a concrete
                // non-function value can never be a `() -> R` (the `onClick = handler()` missing-lambda mistake,
                // which otherwise silently binds a `Unit`/null the clickable NPE-crashes on at tap time).
                if (expr != null && pt != null && isFunctionLiteral(expr) && neverAFunction(pt)) {
                    // A lambda or anonymous function handed to a parameter no function value can fill.
                    // Inference types a lambda from what is expected of it, so it may have no type of its own here.
                    val shown = at ?: KotlinType("kotlin.Function")
                    Applicability.TypeBad(expr, pt, shown, prefix).let { tb -> typeBad?.more?.add(tb) ?: run { typeBad = tb } }
                } else if (expr != null && pt != null && at != null && !isFunctional(at)) {
                    // A parameter typed by one of the callee's own type parameters is checked against that
                    // parameter's upper bound (`f("s")` for `fun <T : Number> f(x: T)`).
                    val bound = calleeTypeParameterBound(c, pt, resolver)
                    val bad = when {
                        isFunctional(pt) -> isConcreteNonFunction(at)
                        bound != null -> !pt.nullable && !at.nullable && boundViolated(at, bound)
                        else -> (isMismatch(pt, at) ||
                            (plainNonNullSourceParameter(c, idx) && nullableForNonNull(pt, at, expr, resolver)) ||
                            (explicitNonNullTypeArgumentParameter(c, idx, call) && nullableForNonNull(
                                (c.paramTypes.getOrNull(idx) as? KotlinType)?.let { explicit[it.qualifiedName] as? KotlinType } ?: pt,
                                at, expr, resolver,
                            )) ||
                            (plainNonNullSourceParameter(c, idx, nullableToo = true) && typeArgumentMismatch(pt, expr, resolver) != null) ||
                            ((plainNumericSourceParameter(c, idx) != null || pt !== c.paramTypes.getOrNull(idx)) &&
                                numericMismatch(pt, at, expr, resolver))) &&
                            !flowFits(pt, expr, resolver)
                    }
                    if (bad) Applicability.TypeBad(expr, bound ?: pt, at, prefix).let { tb -> typeBad?.more?.add(tb) ?: run { typeBad = tb } }
                    else if (typeBad == null) prefix++ // a matched leading argument (only before the first mismatch)
                }
            } else if (arg !is KtLambdaArgument && vararg >= 0 && idx >= vararg && arg.getSpreadElement() == null && (named == null || idx == vararg)) {
                // An array handed to a vararg slot without `*` is ONE argument of the element type.
                val expr = arg.getArgumentExpression()
                val pt = c.paramTypes.getOrNull(vararg) as? KotlinType
                val at = expr?.let { resolver.inferType(it) }
                val numericBad = expr != null && pt != null && plainNumericSourceParameter(c, vararg) != null &&
                    numericMismatch(pt, at, expr, resolver)
                // One element of a SOURCE vararg (whose parameter type is the element type as written): it must fit
                // that element type like any other argument (`foo(1, 2)` for `vararg y: String`).
                // Not after a named argument: `foo2(1, p2 = arrayOf(..), 4.0)` puts `4.0` in its own position, past the vararg.
                val elementBad = named == null && expr != null && pt != null && at != null && c.origin.fromSource &&
                    (0 until i).none { call.valueArguments[it].getArgumentName() != null } &&
                    !pt.isTypeParameter && !isFunctional(pt) && !isFunctional(at) && isMismatch(pt, at) && !flowFits(pt, expr, resolver)
                if (expr != null && pt != null && at != null && ((named == null && arrayForVarargElement(pt, at)) || (named != null && namedVarargArrayMismatch(pt, at)) || numericBad || elementBad)) {
                    Applicability.TypeBad(expr, pt, at, prefix).let { tb -> typeBad?.more?.add(tb) ?: run { typeBad = tb } }
                } else if (named != null && idx == vararg && expr != null && pt != null && at != null && singleElementForNamedVararg(pt, at)) {
                    // In named form a vararg takes an array, never a single element (K2's
                    // ASSIGNING_SINGLE_ELEMENT_TO_VARARG_IN_NAMED_FORM_FUNCTION_ERROR, reported with ARGUMENT_TYPE_MISMATCH).
                    val arrayType = KotlinType("kotlin.Array", listOf(pt.withProjection("out")))
                    Applicability.TypeBad(expr, arrayType, at, prefix).let { tb -> typeBad?.more?.add(tb) ?: run { typeBad = tb } }
                }
            } else if (arg !is KtLambdaArgument && vararg >= 0 && idx >= vararg && arg.getSpreadElement() != null && (named == null || idx == vararg)) {
                // `*value` in a vararg slot spreads an array: the value must be one, of elements that fit (K2 checks
                // the spread argument against `Array<out E>`, the vararg parameter's own type).
                val expr = arg.getArgumentExpression()
                val pt = c.paramTypes.getOrNull(vararg) as? KotlinType
                val at = expr?.let { resolver.inferType(it) }
                if (expr != null && pt != null && at != null && (spreadOfNonArray(at) || namedVarargArrayMismatch(pt, at))) {
                    val arrayType = KotlinType("kotlin.Array", listOf(pt.withProjection("out")))
                    Applicability.TypeBad(expr, arrayType, at, prefix).let { tb -> typeBad?.more?.add(tb) ?: run { typeBad = tb } }
                }
            }
        }
        typeBad?.let { return it }
        if (!defaultsKnown) return Applicability.Ok // defaults unknown → can't judge missing-required; type check passed
        val missing = c.paramTypes.indices.any {
            it !in supplied && it != vararg && c.paramHasDefault.getOrElse(it) { true } == false
        }
        return if (missing) Applicability.MissingRequired else Applicability.Ok
    }

    /** A Kotlin function type (`(T) -> R`), a receiver function type, or a `@Composable` function type — a
     *  functional argument/parameter slot, excluded from the positional type check (see [applicability]). */
    internal fun isFunctional(t: KotlinType): Boolean =
        t.qualifiedName.startsWith("kotlin.Function") || t.isExtensionFunctionType || t.isComposable ||
            TypeRendering.reflectFunctionArity(t.qualifiedName) != null

    /** Whether [t] is a KNOWN, concrete, non-function type — a value that can NEVER satisfy a function-typed
     *  parameter (`Unit` from `onClick = handler()`, an `Int`, a data class). Gates the function-expected
     *  mismatch so an un-inferred / type-parameter / `Nothing` argument (whose type can't be pinned) never
     *  false-positives; the caller already excluded a functional [t]. */
    internal fun isConcreteNonFunction(t: KotlinType): Boolean =
        !t.isTypeParameter && t.qualifiedName != "kotlin.Nothing" &&
            !TypeRendering.isFunctionType(t.qualifiedName) &&
            // A callable reference's `KFunctionN` / `KPropertyN` IS a function type, through a supertype the
            // model may not carry.
            !t.qualifiedName.startsWith("kotlin.reflect.") &&
            service.isKnownType(canonicalTypeForCheck(t).qualifiedName) &&
            // A class that implements a function type (`class F : (Int) -> Unit`) is one.
            service.supertypesOf(t.qualifiedName).none { TypeRendering.isFunctionType(it.qualifiedName) }

    /**
     * An assignment (`x = expr`) whose right-hand side type isn't assignable to the target's declared type
     * (`var n: Int = 0; n = "s"`). Only the property INITIALIZER was type-checked before ([typeMismatch]); a
     * later assignment went unchecked. Same conservative [isMismatch] rule (both types fully-known concrete);
     * the target must be a simple/qualified reference whose type the resolver pins (else it backs off). Plain
     * `=` only — augmented assignments (`+=`, …) have operator semantics that aren't modeled here.
     */
    private fun assignmentTypeMismatch(expr: KtBinaryExpression, resolver: KotlinResolver): Diagnostic? {
        if (expr.operationToken != KtTokens.EQ) return null
        val left = expr.left ?: return null
        if (left is KtArrayAccessExpression) return indexedAssignmentMismatch(left, expr.right ?: return null, resolver)
        if (left !is KtNameReferenceExpression && left !is KtDotQualifiedExpression) return null
        val right = expr.right ?: return null
        val declared = assignmentTargetType(left, resolver) ?: return null
        // Numbers are judged strictly only for a local whose number type is written: that target type is a fact.
        val localNumber = left is KtNameReferenceExpression &&
            (nearestLocalDecl(left.getReferencedName(), left.textRange.startOffset, left) as? KtProperty)
                ?.typeReference?.text?.trim()?.removePrefix("kotlin.") in setOf("Int", "Long", "Short", "Byte", "Double", "Float")
        return valueMismatch(
            declared, right, resolver, platformTarget = isJavaDeclaredProperty(left, resolver), strictNumeric = localNumber,
        ) ?: lambdaAgainstFunctionType(declared, right, resolver)
    }

    /**
     * `a[i] = v` is `a.set(i, v)`: the value must fit the `set` operator's last parameter, with the operator's
     * own type parameters bound from the indices (`prefs[COUNT] = "x"` where `set(key: Key<T>, value: T)` and
     * `COUNT: Key<Int>`) and the receiver's from its type (`MutableMap<String, Int>`). Reported only when every
     * `set` of that arity has a known value type and none accepts the value; an unknown receiver, an unbound
     * type parameter or an untyped value backs off.
     */
    private fun indexedAssignmentMismatch(left: KtArrayAccessExpression, right: KtExpression, resolver: KotlinResolver): Diagnostic? {
        val receiver = left.arrayExpression ?: return null
        val recvType = resolver.inferType(receiver)?.let { resolver.receiverForMembers(it, receiver.textRange.startOffset) } ?: return null
        if (recvType.isTypeParameter) return null
        val indices = left.indexExpressions
        val ctx = resolver.fileContext
        val setters = service.membersNamedForCheck(recvType.qualifiedName, recvType.typeArguments, "set")
            .filter { it.kind == SymbolKind.METHOD && it.paramTypes.size == indices.size + 1 && (!it.isExtension || extensionInScope(it, ctx)) }
        if (setters.isEmpty()) return null
        val actual = resolver.inferType(right) ?: return null
        var expected: KotlinType? = null
        for (setter in setters) {
            val bindings = resolver.bindingsFromArgExprs(setter, indices)
            val valueType = service.substitute(setter.paramTypes.last() ?: return null, bindings) as? KotlinType ?: return null
            if (valueType.isTypeParameter) return null
            if (setter.typeParameters.any { resolver.mentionsTypeParam(valueType, it) }) return null
            if (!isMismatch(valueType, actual)) return null
            expected = expected ?: valueType
        }
        val r = right.textRange
        return mismatchDiagnostic(r.startOffset, r.endOffset, actual, expected ?: return null)
    }

    /**
     * Whether the assignment target is a property a JAVA class declares: a bean accessor seen as a property
     * (`paint.shader`, from `setShader(Shader)`) or a Java field. Its type is a platform type (`Shader!`), and
     * Kotlin lets `null` through to it. The parse-only model has no platform types, so without this the
     * accessor's parameter read as plain non-null `Shader` and `paint.shader = null` (the usual way to clear a
     * gradient) was "Null can not be a value of a non-null type Shader".
     *
     * A qualified target asks its receiver's type; a bare name that is not a local asks the enclosing class,
     * which is how `shader = null` inside a Java subclass resolves.
     */
    private fun isJavaDeclaredProperty(left: KtExpression, resolver: KotlinResolver): Boolean {
        val (ownerType, name) = when (left) {
            is KtDotQualifiedExpression -> {
                val selector = left.selectorExpression as? KtNameReferenceExpression ?: return false
                val recv = resolver.inferType(left.receiverExpression) ?: return false
                recv to selector.getReferencedName()
            }
            is KtNameReferenceExpression -> {
                val name = left.getReferencedName()
                if (resolver.localsAt(left.textRange.startOffset, name).isNotEmpty()) return false
                val cls = enclosingClassFqnOf(left) ?: return false
                (service.typeByFqn(cls) ?: return false) to name
            }
            else -> return false
        }
        if (ownerType.isTypeParameter) return false
        val property = service.membersNamedForCheck(ownerType.qualifiedName, ownerType.typeArguments, name)
            .firstOrNull { it.kind == SymbolKind.FIELD } ?: return false
        val declaring = property.declaringClassFqn ?: return false
        return service.isJavaType(declaring)
    }

    /** See [KotlinResolver.assignmentTargetDeclaredType]: the target's declared type, never a smart-cast one. */
    private fun assignmentTargetType(left: KtExpression, resolver: KotlinResolver): KotlinType? =
        resolver.assignmentTargetDeclaredType(left)

    /**
     * A Java bean accessor called explicitly on a Java receiver where Kotlin's synthetic-property syntax reads
     * better — Kotlin's USE_PROPERTY_ACCESS_SYNTAX (`view.setText("x")` → `view.text = "x"`, `view.getText()` →
     * `view.text`). A WARNING, never an error. Conservative over the parse-only model:
     *  - only a member call `recv.getX()` / `recv.isX()` (0 args) / `recv.setX(v)` (1 positional arg);
     *  - the receiver must be a plain JAVA type ([KotlinSymbolService.isJavaType]) — a Kotlin `fun getX()` is a
     *    real function, not an accessor, so it's left alone;
     *  - the corresponding synthetic property must actually resolve on the receiver (so the suggested form is
     *    valid), which it does only for a Java type's bean accessors (see [KotlinSymbolService.membersFromShape]).
     */
    private fun usePropertyAccess(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
        val qualified = call.parent as? KtDotQualifiedExpression ?: return null
        if (qualified.selectorExpression !== call) return null // must be `recv.accessor(...)`
        if (call.valueArguments.any { it.isNamed() || it.getSpreadElement() != null || it is KtLambdaArgument }) return null
        val name = callee.getReferencedName()
        val args = call.valueArguments.size
        val isSetter: Boolean
        val candidates: List<String> // candidate Kotlin property names (the setter may pair with an `is` getter)
        when {
            name.length > 3 && name.startsWith("get") && name[3].isUpperCase() && args == 0 ->
                { isSetter = false; candidates = listOf(decapitalizeAccessor(name.substring(3))) }
            name.length > 2 && name.startsWith("is") && name[2].isUpperCase() && args == 0 ->
                { isSetter = false; candidates = listOf(name) }
            name.length > 3 && name.startsWith("set") && name[3].isUpperCase() && args == 1 ->
                { isSetter = true; candidates = listOf(decapitalizeAccessor(name.substring(3)), "is" + name.substring(3)) }
            else -> return null
        }
        // An assignment can only stand where a statement does: a setter whose result is used (a builder chain's
        // `.setContentTitle(t)`, a value) cannot become `x = v`.
        if (isSetter && qualified.parent !is KtBlockExpression) return null
        val recvType = resolver.inferType(qualified.receiverExpression) ?: return null
        if (recvType.isTypeParameter || !service.isJavaType(recvType.qualifiedName)) return null
        if (isSetter) {
            // Kotlin makes a Java `setX` a property's setter only when it returns void and a `getX`/`isX` exists:
            // a builder's `setSmallIcon(icon)` returns the builder, and a set-only accessor has no property at all.
            val setters = service.membersNamedForCheck(recvType.qualifiedName, recvType.typeArguments, name)
                .filter { it.kind == SymbolKind.METHOD && it.paramTypes.size == 1 }
            if (setters.none { (it.type as? KotlinType)?.qualifiedName == "kotlin.Unit" }) return null
            val suffix = name.substring(3)
            val hasGetter = listOf("get$suffix", "is$suffix").any { getter ->
                service.membersNamedForCheck(recvType.qualifiedName, recvType.typeArguments, getter)
                    .any { it.kind == SymbolKind.METHOD && it.paramTypes.isEmpty() }
            }
            if (!hasGetter) return null
        }
        // Only when the synthetic property actually resolves — so applying the suggestion can't break the code.
        var propType: KotlinType? = null
        val prop = candidates.firstOrNull { cand ->
            val field = service.membersNamedForCheck(recvType.qualifiedName, recvType.typeArguments, cand)
                .firstOrNull { it.kind == SymbolKind.FIELD }
            propType = field?.type as? KotlinType
            field != null
        } ?: return null
        // A setter only when the value fits the PROPERTY's type, which is the most-derived getter's: `EditText.text`
        // is `Editable` (EditText narrows `getText()`), so `et.setText("x")` must stay a call, `et.text = "x"` does
        // not compile. A value whose type is unknown backs off too.
        if (isSetter) {
            val arg = call.valueArguments.firstOrNull()?.getArgumentExpression() ?: return null
            val argType = resolver.inferType(arg) ?: return null
            if (isMismatch(propType ?: return null, argType)) return null
        }
        val suggestion = if (isSetter) {
            "$prop = ${call.valueArguments.firstOrNull()?.getArgumentExpression()?.text ?: "value"}"
        } else prop
        return Diagnostic(
            TextRange(callee.textRange.startOffset, call.textRange.endOffset), Severity.WARNING,
            "Use property access syntax: '$suggestion'", KotlinDiagnosticCodes.USE_PROPERTY_ACCESS,
        )
    }

    private fun decapitalizeAccessor(suffix: String): String =
        dev.ide.lang.kotlin.symbols.decapitalizeJavaAccessor(suffix)

    /**
     * A bare `name(...)` call where `name` is not callable — it resolves to a VALUE (a local/parameter/property)
     * of a non-function type, so it can't be invoked (Kotlin's FUNCTION_EXPECTED: `val x = 5; x()`). Conservative:
     *  - only a bare callee (a member call `a.b()` is left to [unresolvedMember]);
     *  - backs off if ANY function/constructor overload by that name is in scope (it's callable);
     *  - backs off when the value's type is unknown (an unresolved name is [unresolvedBareReference]'s job), a
     *    function type, or carries an `invoke` operator (so a functional value / callable object isn't flagged).
     */
    private fun notCallable(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
        val parent = call.parent
        if (parent is KtQualifiedExpression && parent.selectorExpression === call) return null // member call
        // A capitalized callee that resolves to a known TYPE is a CONSTRUCTOR call, not a value invocation —
        // never "not callable" (a class with no explicit constructor, esp. cross-file where callTargets may not
        // yet carry the synthesized no-arg ctor; and so an abstract type isn't mislabeled "not a function").
        if (resolver.constructorTypeFqn(callee.getReferencedName(), callee.textRange.startOffset) != null) return null
        val callable = runCatching { resolver.callTargets(call) }.getOrDefault(emptyList())
        if (callable.any { it.kind == SymbolKind.METHOD || it.kind == SymbolKind.CONSTRUCTOR }) return null
        // A namesake FUNCTION reachable through an implicit `this` but UNIMPORTED (`itemsIndexed` inside
        // `LazyColumn { }` is an extension on the implicit `LazyListScope` the file never imports) is not a
        // value: [KotlinResolver.callTargets] refuses it (the compiler cannot bind it either), while
        // `inferType` answers with its RETURN type, so the call read "Expression 'itemsIndexed' of type Unit
        // cannot be invoked as a function" on top of the unresolved-reference error. One error, not two
        // contradictory ones. A local/parameter of that name still wins, since it IS a value and is where
        // `inferType` typed it from, so `val f = 5; f()` stays flagged.
        val name = callee.getReferencedName()
        val calleeOffset = callee.textRange.startOffset
        if (resolver.localsAt(calleeOffset, name).isEmpty() &&
            resolver.implicitReceiverMember(name, calleeOffset)?.kind == SymbolKind.METHOD
        ) return null
        val type = resolver.inferType(callee) ?: return null // unknown → unresolvedBareReference handles it
        if (type.isTypeParameter || isInvocable(type) || !service.isKnownType(type.qualifiedName)) return null
        // An `operator fun B.invoke()` declared as a MEMBER extension of an implicit receiver in scope (`with(a)
        // { b() }`, an interface or class body that declares it, an extension function on the declaring type):
        // the call binds to it exactly as `b.invoke()` would.
        if (resolver.scopeMemberExtensions(calleeOffset, type, "invoke").any { it.name == "invoke" }) return null
        val r = callee.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Expression '${callee.getReferencedName()}' of type ${renderType(type)} cannot be invoked as a function", KotlinDiagnosticCodes.NOT_CALLABLE,
        )
    }

    /** Whether a value of [type] can be invoked with `()`: a Kotlin function type, a receiver function type, or
     *  a type declaring an `invoke` operator. Kept permissive so a callable value is never flagged. */
    internal fun isInvocable(type: KotlinType): Boolean {
        if (type.qualifiedName.startsWith("kotlin.Function") || type.isExtensionFunctionType) return true
        if (service.membersNamedForCheck(type.qualifiedName, type.typeArguments, "invoke").isNotEmpty()) return true
        // A class or interface with a function type among its supertypes (`interface A : (String) -> Unit`)
        // inherits that function type's `invoke`.
        return service.supertypesOf(type.qualifiedName).any { TypeRendering.isFunctionType(it.qualifiedName) }
    }

    /**
     * A `when (subject) { … }` used AS AN EXPRESSION that is not exhaustive and has no `else` — Kotlin's
     * NO_ELSE_IN_WHEN. Handles the cases the parse-only model can decide soundly:
     *  - **Boolean** subject → needs both `true` and `false`;
     *  - **enum** subject → needs every constant (enumerated via the index-backed [KotlinSymbolService.enumConstantsOf]);
     *  - **sealed** subject whose subclasses are all in THIS file → needs every subclass (`is Sub`).
     * Backs off entirely on a subjectless `when`, a statement-position `when` (no exhaustiveness requirement), a
     * nullable subject (the extra `null` branch isn't modeled), and any other / cross-file-sealed subject type —
     * so it never false-positives.
     */
    /**
     * A `when` that is not exhaustive where it has to be (NO_ELSE_IN_WHEN). K2 demands exhaustiveness of every
     * `when` whose value is used, and, since 1.7, of every `when` STATEMENT over an enum, sealed or Boolean
     * subject. A `when` with no subject is exhaustive only through an `else`; one over a value of a
     * plain type (a string, a number) likewise, since its constants can never cover the type.
     */
    private fun whenNotExhaustive(expr: KtWhenExpression, resolver: KotlinResolver): Diagnostic? {
        if (expr.entries.any { it.isElse }) return null
        val used = whenValueUsed(expr)
        val subject = expr.subjectExpression
        if (subject == null) {
            if (!used) return null
            return whenDiag(expr, "'when' expression must be exhaustive. Add an 'else' branch.")
        }
        // Back off if any branch uses a condition we can't map to a concrete label/type — a range (`in …`), a
        // negated `!is`, or a computed expression. We can't tell what it covers, so we must not claim
        // non-exhaustiveness (soundness over completeness).
        val type = resolver.inferType(subject) ?: return null
        // A string or a number has no set of values a `when` can list, so what its conditions are (string
        // templates, ranges, computed values) does not matter: without an `else` (or an `is` of its own type)
        // a used one is not exhaustive. Only the other subjects need every condition to be one we can read.
        val plain = type.qualifiedName in NON_EXHAUSTIVE_SUBJECT_TYPES &&
            expr.entries.none { e -> e.conditions.any { it is KtWhenConditionIsPattern } }
        if (!plain && expr.entries.any { e -> e.conditions.any { !isModeledWhenCondition(it) } }) return null
        val found = subjectWhenNotExhaustive(expr, subject, type, used, resolver) ?: return null
        // The flow questions are asked only of a `when` about to be reported, since they are the costly part.
        // A subject smart cast to a narrower type is exhaustive over that type, which the inferred type does
        // not show: back off from any subject the flow narrows.
        val subjectRef = unwrapParen(subject) as? KtNameReferenceExpression ?: return found
        // K2 also counts the cases an earlier check has already ruled out (`if (s != A) return`, `s !is B`):
        // back off when the subject is compared or type-checked anywhere else in the function.
        if (subjectCheckedElsewhere(expr, subjectRef.getReferencedName())) return null
        if (resolver.flowProvenTypes(subjectRef, deep = true).isNotEmpty()) return null
        return found
    }

    /** The written type (whitespace removed) of the local variable or parameter [subject] names, also through a
     *  `!!`, or the `when (val x: T = ...)` subject's own; null for anything else. */
    private fun declaredLocalType(subject: KtExpression, resolver: KotlinResolver): String? {
        var e = unwrapParen(subject)
        if (e is KtProperty) return e.typeReference?.text?.filterNot { it.isWhitespace() }
        if (e is KtPostfixExpression && e.operationToken == KtTokens.EXCLEXCL) e = e.baseExpression?.let { unwrapParen(it) } ?: return null
        val ref = e as? KtNameReferenceExpression ?: return null
        val local = resolver.localsAt(ref.textRange.startOffset, ref.getReferencedName()).firstOrNull() ?: return null
        val psi = (local.declaration() as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi
        val typeRef = when (psi) {
            is KtParameter -> psi.typeReference
            is KtProperty -> psi.typeReference
            else -> null
        } ?: return null
        return typeRef.text.filterNot { it.isWhitespace() }
    }

    private fun subjectWhenNotExhaustive(
        expr: KtWhenExpression, subject: KtExpression, type: KotlinType, used: Boolean, resolver: KotlinResolver,
    ): Diagnostic? {
        val covered = coveredConstants(expr)
        // A nullable subject needs a `null` branch on top of the type's own cases. Only claimed when nothing
        // could have smart cast the value to non-null on the way here.
        // A `null` branch answers for the `?` only; the type's own cases still have to be covered (`E.A, null` on
        // an `E?` is missing `B`).
        val nullCovered = "null" in covered
        if (type.nullable && !nullCovered && !nullableSubjectIsReliable(subject, resolver)) return null
        val missingNull = type.nullable && !nullCovered
        // `Nothing` has no values, so a `when` over it is exhaustive with no branch at all; `Nothing?` still needs
        // its `null`.
        if (type.qualifiedName == "kotlin.Nothing") {
            return if (missingNull) whenDiag(expr, "'when' expression must be exhaustive. Add the necessary 'null' branch or an 'else' branch instead.") else null
        }
        if (type.qualifiedName == "kotlin.Boolean") {
            if ("true" in covered && "false" in covered && !missingNull) return null
            return whenDiag(expr, "'when' expression must be exhaustive. Add ${missingCasesText(listOfNotNull("'true'".takeIf { "true" !in covered }, "'false'".takeIf { "false" !in covered }), missingNull)}.")
        }
        if (type.qualifiedName in NON_EXHAUSTIVE_SUBJECT_TYPES) {
            // A string or a number: no set of constants covers it, so only an `is` of its own type would.
            if (!used || expr.entries.any { e -> e.conditions.any { it is KtWhenConditionIsPattern } }) return null
            return whenDiag(expr, "'when' expression must be exhaustive. Add an 'else' branch.")
        }
        // `Any` and `CharSequence` have open-ended subtypes: only an `is` of the type itself (or of a supertype)
        // covers them, nullable included when the type is (`is Any?`).
        OPEN_SUBJECT_SUPERTYPES[type.qualifiedName]?.let { supers ->
            if (!used) return null
            // Only a subject whose type is WRITTEN that way: an inferred `Any` can be a join this model widened.
            val declared = declaredLocalType(subject, resolver) ?: return null
            if (declared.removeSuffix("?") !in supers) return null
            val coversAll = expr.entries.any { e ->
                e.conditions.any { c ->
                    c is KtWhenConditionIsPattern && !c.isNegated && c.typeReference?.text?.filterNot { it.isWhitespace() }?.let { t ->
                        t.removeSuffix("?") in supers && (!missingNull || t.endsWith("?"))
                    } == true
                }
            }
            if (coversAll) return null
            return whenDiag(expr, "'when' expression must be exhaustive. Add an 'else' branch.")
        }
        if (type.qualifiedName.startsWith("kotlin.") && service.isBuiltinType(type.qualifiedName)) return null
        val enumConsts = runCatching { service.enumConstantsOf(type.qualifiedName) }.getOrDefault(emptyList())
        if (enumConsts.isNotEmpty()) {
            // `is E` (or a supertype) covers everything; `is E.A` names an entry, which is an error of its own and
            // covers nothing.
            // An `is` of the enum or one of its supertypes covers every entry; one of an unrelated type (`is String`,
            // an IMPOSSIBLE_IS_CHECK of its own) covers none.
            val coversAllTypes = setOf(type.qualifiedName.substringAfterLast('.'), "Any") +
                service.supertypesOf(type.qualifiedName).map { it.qualifiedName.substringAfterLast('.') }
            if (coveredTypeNames(expr).any { it in coversAllTypes }) return null
            val missing = enumConsts.map { it.name }.filter { it !in covered }
            if (missing.isEmpty() && !missingNull) return null
            return whenDiag(expr, "'when' expression must be exhaustive. Add ${missingCasesText(missing.map { "'$it'" }, missingNull)}.")
        }
        // Cross-file sound: a sealed type's subclasses are same-module, so the project model enumerates them
        // ALL (null → not a known source sealed type → back off, e.g. a library sealed class).
        val sealedSubs = service.sealedSubclassesOf(type.qualifiedName) ?: return null
        // A sealed type with no subclasses has no value a branch could list: only `is` of itself covers it.
        if (sealedSubs.isEmpty()) {
            if (type.qualifiedName.substringAfterLast('.') in coveredTypeNames(expr)) return null
            return whenDiag(expr, "'when' expression must be exhaustive. Add the necessary 'is ${type.qualifiedName.substringAfterLast('.')}' branch or an 'else' branch instead.")
        }
        // An `object` subclass is matched by VALUE as often as by type (`R.Loading ->`, `Loading ->`), and that
        // covers it just the same; only `is` patterns were counted, so `when (r) { R.Loading -> …; is R.Ok -> … }`
        // read as missing `Loading`.
        val coveredTypes = coveredTypeNames(expr) + covered
        // A subclass that is itself sealed is covered by branches for all of ITS subclasses (`Ev.Ui.Click ->`,
        // `is Ev.Ui.Scroll ->` cover `Ev.Ui`), as Kotlin's exhaustiveness checker expands it.
        fun isCovered(fqn: String, depth: Int = 0): Boolean {
            if (fqn.substringAfterLast('.') in coveredTypes) return true
            // An enum subclass is covered by a branch for each of its entries (`C.A ->`, `C.B ->`).
            val entries = runCatching { service.enumConstantsOf(fqn) }.getOrDefault(emptyList())
            if (entries.isNotEmpty() && entries.all { it.name in covered }) return true
            // A branch on any SUPERTYPE covers it too: in a sealed-interface hierarchy one class can sit under two
            // sealed parents (`class H : G(), C`), and `is G` covers `H` wherever `C` lists it.
            if (service.supertypesOf(fqn).any { it.qualifiedName.substringAfterLast('.') in coveredTypes }) return true
            if (depth > 8) return false
            val subs = service.sealedSubclassesOf(fqn)?.takeIf { it.isNotEmpty() } ?: return false
            return subs.all { isCovered(it, depth + 1) }
        }
        val missing = sealedSubs.filter { !isCovered(it) }
        if (missing.isEmpty() && !missingNull) return null
        return whenDiag(expr, "'when' expression must be exhaustive. Add ${missingCasesText(missing.map { "'is ${it.substringAfterLast('.')}'" }, missingNull)}.")
    }

    private fun subjectCheckedElsewhere(expr: KtWhenExpression, name: String): Boolean {
        val owner: KtElement = expr.getStrictParentOfType<KtNamedFunction>() ?: expr.getStrictParentOfType<KtClassOrObject>() ?: return true
        val start = expr.textRange.startOffset - owner.textRange.startOffset
        val end = expr.textRange.endOffset - owner.textRange.startOffset
        val text = owner.text
        if (start < 0 || end > text.length) return true
        // Only a check that runs before the `when` can narrow it; inside a loop, a later one can too.
        var inLoop = false
        var node: KtElement? = expr.parent
        while (node != null && node !== owner) {
            if (node is KtLoopExpression) inLoop = true
            node = node.parent
        }
        val outside = if (inLoop) text.substring(0, start) + text.substring(end) else text.substring(0, start)
        val n = Regex.escape(name)
        // A comparison with `null` only narrows nullability, which the subject's type already accounts for.
        if (Regex("""\b$n\s*!?is\b""").containsMatchIn(outside)) return true
        if (Regex("""\b$n\s*[!=]==?\s*([\w.]+)""").findAll(outside).any { it.groupValues[1] != "null" }) return true
        return Regex("""([\w.]+)\s*[!=]==?\s*$n\b""").findAll(outside).any { it.groupValues[1] != "null" }
    }

    private fun missingCasesText(cases: List<String>, missingNull: Boolean): String {
        val all = cases + listOfNotNull("'null'".takeIf { missingNull })
        if (all.isEmpty()) return "an 'else' branch"
        return "the necessary ${all.joinToString(", ")} branch${if (all.size > 1) "es" else ""} or an 'else' branch instead"
    }

    /** A nullable subject the flow could not have narrowed: not a plain or qualified name whose value is checked
     *  against null (or scoped through `?.let` and friends) anywhere in the function. */
    private fun nullableSubjectIsReliable(subject: KtExpression, resolver: KotlinResolver): Boolean {
        val s = unwrapParen(subject)
        val name = when (s) {
            is KtNameReferenceExpression -> s.getReferencedName()
            is KtDotQualifiedExpression -> (s.selectorExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return true
            else -> return true
        }
        if (s is KtNameReferenceExpression && resolver.flowProvenNonNull(s)) return false
        if (hasUnmodeledNullGuard(subject, name)) return false
        val fn = subject.getStrictParentOfType<KtNamedFunction>() ?: return false
        val n = Regex.escape(name)
        return !Regex("""\b$n\s*(!!|[!=]==?\s*null|\?\.|\?:)|null\s*[!=]==?\s*$n\b|\b$n\s+(is|!is|as)\b|\b$n\s*=[^=]""").containsMatchIn(fn.text)
    }

    private fun whenDiag(expr: KtWhenExpression, msg: String): Diagnostic {
        val kw = expr.whenKeyword.textRange
        return Diagnostic(TextRange(kw.startOffset, kw.endOffset), Severity.ERROR, msg, KotlinDiagnosticCodes.WHEN_EXHAUSTIVE)
    }

    /** A syntactic, false-positive-free subset of "this `when` is used as an expression" (its value is consumed):
     *  a property initializer, a `return`, a call argument, an operand of a binary expression, or an expression
     *  function body. A `when` that is a block statement (its parent is a [KtBlockExpression]) needs no
     *  exhaustiveness, so it isn't flagged; ambiguous nestings simply aren't reported. */
    private fun whenUsedAsExpression(expr: KtWhenExpression): Boolean = when (val parent = expr.parent) {
        is KtProperty -> parent.initializer === expr
        is KtReturnExpression -> parent.returnedExpression === expr
        is KtValueArgument -> true
        is KtBinaryExpression -> parent.left === expr || parent.right === expr
        is KtNamedFunction -> parent.bodyExpression === expr && !parent.hasBlockBody()
        else -> false
    }

    /**
     * [whenUsedAsExpression] widened the way K2 decides it: the value of a branch, of the last statement of a
     * branch's block, or of a `try` block is used when the enclosing `when`/`if`/`try` is; a property accessor's
     * expression body, an operand, a receiver, a string template entry and a thrown value are used. A lambda's
     * last statement is not followed (whether it is used depends on the lambda's expected type).
     */
    /** Whether the `when`'s value is used, by K2's rule ([KotlinStructuralChecks.usedAsExpression]). */
    private fun whenValueUsed(expr: KtExpression): Boolean = KotlinStructuralChecks.usedAsExpression(expr)

    /** A `when` branch condition this check can reason about: a simple label (a name / qualified name / literal,
     *  for enum + Boolean) or a non-negated `is` pattern (for sealed). A range (`in …`), a negated `!is`, or a
     *  computed-expression label is NOT modeled — its presence makes [whenNotExhaustive] back off. */
    private fun isModeledWhenCondition(c: KtWhenCondition): Boolean = when (c) {
        is KtWhenConditionWithExpression ->
            c.expression.let { it is KtNameReferenceExpression || it is KtDotQualifiedExpression || it is KtConstantExpression }
        is KtWhenConditionIsPattern -> !c.isNegated
        else -> false
    }

    /** The constant/literal labels a `when`'s branches cover: a bare name (`RED`), the selector of a qualified
     *  one (`Color.RED` → `RED`), or a literal (`true`/`false`). */
    private fun coveredConstants(expr: KtWhenExpression): Set<String> {
        val out = HashSet<String>()
        for (e in expr.entries) for (c in e.conditions) {
            if (c is KtWhenConditionWithExpression) when (val ce = c.expression) {
                is KtNameReferenceExpression -> out += ce.getReferencedName()
                is KtDotQualifiedExpression -> (ce.selectorExpression as? KtNameReferenceExpression)?.let { out += it.getReferencedName() }
                is KtConstantExpression -> out += ce.text
                else -> {}
            }
        }
        return out
    }

    /** The simple type names a `when`'s `is`-pattern branches cover (`is Loading` → `Loading`). */
    private fun coveredTypeNames(expr: KtWhenExpression): Set<String> {
        val out = HashSet<String>()
        for (e in expr.entries) for (c in e.conditions) {
            if (c is KtWhenConditionIsPattern) c.typeReference?.text?.let { out += it.substringBefore('<').substringAfterLast('.').trim() }
        }
        return out
    }

    /** The simple name a qualified expression selects (`a.b` / `a.b()` → `b`), or null. */
    private fun selectorName(expr: KtDotQualifiedExpression): String? =
        when (val sel = expr.selectorExpression) {
            is KtNameReferenceExpression -> sel.getReferencedName()
            is KtCallExpression -> (sel.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
            else -> null
        }

    /**
     * `x.member` where `member` exists only because a check narrowed `x` (`if (x is String) x.length`, or
     * `if (x != null) x.foo()` for a member of the non-null type), but `x` is a value K2 will not smart cast
     * ([smartCastInstability]: a `var` or an open, custom-getter or delegated property, a delegated local, or a
     * local `var` a closure may change). The editor's own narrowing is position-based and applies regardless, so
     * without this the member resolved and nothing was reported where the compiler reports SMARTCAST_IMPOSSIBLE.
     *
     * Reported only when the member is missing on the declared type (an `is` check) or the declared type is
     * nullable and the member is a real member of the non-null one (a null check: an extension that accepts the
     * nullable receiver, `let`, resolves without a smart cast). Any write of the name between the check and the
     * use stands the check back, since K2 then knows the assigned value instead.
     */
    private fun smartCastImpossible(expr: KtDotQualifiedExpression, resolver: KotlinResolver): Diagnostic? {
        val ref = unwrapParen(expr.receiverExpression) as? KtNameReferenceExpression ?: return null
        val member = selectorName(expr) ?: return null
        val name = ref.getReferencedName()
        val offset = ref.textRange.startOffset
        val narrowing = resolver.isNarrowingWithSite(name, offset)
        // Cheap gate first: most receivers are not narrowed at all.
        val nullSite = if (narrowing == null) resolver.nullCheckSiteAt(name, offset) ?: return null else null
        val declared = resolver.declaredTypeOfName(ref)?.takeIf { !it.isTypeParameter } ?: return null
        if (!service.isKnownType(declared.qualifiedName)) return null
        val ctx = resolver.fileContext
        val selectorAt = expr.selectorExpression?.textRange?.startOffset ?: return null
        fun has(t: KotlinType, membersOnly: Boolean): Boolean =
            service.membersNamedForCheck(t.qualifiedName, t.typeArguments, member)
                .any { it.name == member && (!it.isExtension || (!membersOnly && extensionInScope(it, ctx))) } ||
                (!membersOnly && resolver.scopeMemberExtensions(selectorAt, t, member).any { it.name == member })
        val target: KotlinType
        val site: Int
        val viaIs: Boolean
        val isType = narrowing?.first
        if (isType != null && !isType.isTypeParameter && isType.qualifiedName != declared.qualifiedName &&
            service.isKnownType(isType.qualifiedName) && !has(declared, membersOnly = false)
        ) {
            if (!has(isType, membersOnly = false)) return null
            target = isType; site = narrowing.second; viaIs = true
        } else {
            if (!declared.nullable) return null
            val nonNull = declared.withNullable(false)
            if (!has(nonNull, membersOnly = true)) return null
            target = nonNull
            site = narrowing?.second ?: nullSite ?: return null
            viaIs = false
        }
        if (resolver.reassignedBefore(ref, site)) return null
        val reason = resolver.smartCastInstability(ref, if (viaIs) target else null) ?: return null
        val r = ref.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Smart cast to '${renderType(target)}' is impossible, because '$name' is a ${reason.description}",
            KotlinDiagnosticCodes.SMARTCAST_IMPOSSIBLE,
        )
    }

    /**
     * `recv.member` on a nullable receiver without `?.`/`!!` (`val s: String? = …; s.length`). Conservative:
     * smart-casts are not modeled, so if the receiver is a simple name with any null-guard in the enclosing
     * function (`s != null`, `s ?:`, `s?.`, `s!!`), this backs off entirely to avoid the common false positive.
     */
    private fun unsafeNullableAccess(expr: KtDotQualifiedExpression, resolver: KotlinResolver): Diagnostic? {
        val receiver = expr.receiverExpression
        val recvType = resolver.inferType(receiver) ?: return null
        // `map[key]` is `V?` whatever the model's `get` says; nothing else is nullable without saying so.
        // Only for a plain MEMBER of the value type: an extension of that name may be declared on the nullable
        // type (`val State?.inFlight`), which is exactly how such a read is usually made safe.
        val mapRead = !recvType.nullable && receiver is KtArrayAccessExpression && isMapRead(receiver, resolver) &&
            selectorName(expr)?.let { n ->
                service.membersNamedForCheck(recvType.qualifiedName, recvType.typeArguments, n)
                    .filter { it.name == n }.let { ms -> ms.isNotEmpty() && ms.none { it.isExtension } }
            } == true
        if (!recvType.nullable && !mapRead) return null
        // A receiver whose type is not known (an unresolved class, or a callee's type variable that inference left
        // open, as when the call that would fix it does not resolve) has no members to judge the selector by:
        // whether it takes null is not known, and K2 reports the unresolved name instead.
        if (!recvType.isTypeParameter && !service.isKnownType(canonicalTypeForCheck(recvType).qualifiedName)) return null
        if (recvType.isTypeParameter && !resolver.isTypeParameterInScope(recvType.qualifiedName, receiver.textRange.startOffset)) return null
        // An extension DECLARED on a nullable receiver may be called on a nullable value -- that is the whole
        // point of `fun CharSequence?.isNullOrBlank()`, and flagging it underlines the very guard a reader
        // writes to make the next line safe:
        //
        //     if (doc.isNullOrBlank()) return     // <- "only safe (?.) calls are allowed"
        //
        // Matched by NAME, because the symbol model carries an extension's receiver as a bare FQN with no
        // nullability: teaching it otherwise is a wire-format change ([KotlinSymbol.receiverTypeFqn] is
        // externalized), and these are stdlib names whose receivers are fixed. Same trade as the
        // `requireNotNull`/`check` list in the null-flow pass. A user-declared `fun Foo?.bar()` is still
        // flagged -- a known gap, and the one the format change would close.
        if (selectorName(expr) in NULLABLE_RECEIVER_EXTENSIONS) return null
        // `String?.equals(other: String?, ignoreCase)` is the one stdlib `equals` a nullable receiver may call.
        if (selectorName(expr) == "equals" && recvType.qualifiedName == "kotlin.String") return null
        if (callAcceptsNullableReceiver(expr, resolver)) return null
        if (receiver is KtNameReferenceExpression) {
            // Flow is now the authority: `smartCastNonNull` precisely models the direct guards (if/else, early
            // exit, `&&`/`||`, elvis, `!!`, `require`, `is`, and — for a `var` — reassignment). Only forms it does
            // NOT model (a `when`-based guard, or a scope function like `s?.let { … }`) suppress the error, so a
            // useless or absent guard no longer hides a real unsafe call (`if (s == null) {}; s.length` now errors).
            if (resolver.smartCastNonNull(receiver)) return null
            if (hasUnmodeledNullGuard(expr, receiver.getReferencedName())) return null
        } else {
            // A qualified receiver (`b.s`): a member deref is smart-cast by a dominating null guard on that exact
            // access path (`if (b.s != null) b.s.length`). Suppress on that, and on a when/scope-function guard.
            val path = receiver.text
            if (resolver.pathGuardedNonNullAt(path, receiver.textRange.startOffset)) return null
            if (hasUnmodeledNullGuard(expr, path)) return null
        }
        // A member the type does not have at all is an unresolved reference (K2 resolves the name before it asks
        // whether the call is safe), which [unresolvedMember] reports on the selector.
        selectorName(expr)?.let { sel ->
            val nonNull = recvType.withNullable(false)
            if (!recvType.isTypeParameter && service.isKnownType(nonNull.qualifiedName) &&
                sel != "hashCode" && sel != "equals" && sel != "toString" &&
                // A function-typed value with a receiver (`i.doIt()` for `doIt: Int.() -> Int`) is an invoke.
                resolver.localsAt(expr.textRange.startOffset, sel).isEmpty() &&
                service.membersNamedForCheck(nonNull.qualifiedName, nonNull.typeArguments, sel).none { it.name == sel } &&
                resolver.scopeMemberExtensions(expr.textRange.startOffset, nonNull, sel, exactName = true).none { it.name == sel }
            ) return null
        }
        val r = receiver.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Only safe (?.) or non-null asserted (!!) calls are allowed on a nullable receiver", KotlinDiagnosticCodes.UNSAFE_NULLABLE,
        )
    }

    /**
     * Whether the call in [expr]'s selector resolves to an extension DECLARED to accept a nullable receiver:
     * a source `fun Foo?.bar()`, a receiver that is an unbounded (or nullable-bounded) type parameter
     * (`fun <T> T?.orDefault(d: T)`, `fun <T> T.twice()`), or a classpath extension on an unbounded type
     * parameter (`infix fun <A, B> A.to(that: B)`). A SOURCE declaration is read from its PSI, which carries
     * the `?` the symbol model drops. A classpath `fun <T : Any> T.x()` keys its bound as plain `Any` and is
     * spared too: under-reporting there is the conservative side.
     */
    private fun callAcceptsNullableReceiver(expr: KtDotQualifiedExpression, resolver: KotlinResolver): Boolean {
        // A property read: an extension PROPERTY declared on a nullable receiver (`val <K> K?.vfoo0`) takes one too.
        (expr.selectorExpression as? KtNameReferenceExpression)?.getReferencedName()?.let { sel ->
            return service.topLevelByName(sel).any { it.kind == SymbolKind.FIELD && extensionAcceptsNull(it) } ||
                resolver.ktFile.declarations.any { d ->
                    d is KtProperty && d.name == sel && d.receiverTypeReference != null &&
                        (resolver.sameFileProperty(d, null).let { extensionAcceptsNull(it) } ||
                            d.receiverTypeReference!!.text.trim().let { r -> r.endsWith("?") || d.typeParameters.any { tp -> tp.name == r && (tp.extendsBound == null || tp.extendsBound!!.text.trim().endsWith("?")) } })
                }
        }
        val call = expr.selectorExpression as? KtCallExpression ?: return false
        val callee = runCatching { resolver.resolveCalleeFunction(call) }.getOrNull() ?: return false
        // On a nullable receiver a member is not applicable at all, so an extension declared on the nullable
        // type is the one Kotlin binds even when the type also has a same-named member (`fun Any?.foo()` beside
        // `Foo.foo()`, called on a `Foo?`).
        if (!callee.isExtension) {
            return runCatching { resolver.callTargets(call) }.getOrDefault(emptyList())
                .any { it.isExtension && it.kind == SymbolKind.METHOD && extensionAcceptsNull(it) }
        }
        return extensionAcceptsNull(callee)
    }

    internal fun extensionAcceptsNull(sym: KotlinSymbol): Boolean {
        if (!sym.isExtension) return false
        if (sym.receiverNullable) return true
        val decl = (sym.declaration() as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? KtCallableDeclaration
        if (decl != null && sym.origin.fromSource) {
            val recv = decl.receiverTypeReference?.text?.trim() ?: return false
            if (recv.endsWith("?")) return true
            val tp = decl.typeParameters.firstOrNull { it.name == recv.substringBefore('<').trim() } ?: return false
            val bound = tp.extendsBound?.text?.trim() ?: return true // an unbounded `T` admits null
            return bound.endsWith("?")
        }
        val tp = sym.receiverTypeParam ?: return false
        val bound = sym.typeParameterBounds.getOrNull(sym.typeParameters.indexOf(tp)) as? KotlinType
        return bound == null || bound.nullable || bound.qualifiedName == "kotlin.Any"
    }

    /** Whether the enclosing function guards [name] with a construct the flow analysis does NOT model: a scope
     *  function (`let`/`also`/`run`/`apply`/`takeIf`/`takeUnless`) on it, whose lambda may smart-cast it in ways
     *  the walk does not follow (`s?.takeIf { … }`). [unsafeNullableAccess] backs off for those. A `when` that
     *  tests the value used to back off here too; the flow walk now reads `when` branches itself. */
    internal fun hasUnmodeledNullGuard(from: KtElement, name: String): Boolean {
        val fn = from.getStrictParentOfType<KtNamedFunction>() ?: from.containingFile
        val text = fn.text ?: return true
        val n = Regex.escape(name)
        // A scope function invoked on the value (`s.let`, `s?.also`, …) — flow doesn't follow the receiver in.
        return Regex("\\b$n\\b\\s*\\??\\.(let|also|run|apply|takeIf|takeUnless)\\b").containsMatchIn(text)
    }

    /**
     * A declared-type vs. initializer type mismatch (`val a: Int = ""`). Conservative to avoid false
     * positives over the parse-only model: flags only when BOTH the declared type and the inferred initializer
     * type are fully-known concrete types (no type parameters, no unknown names) and the value is not
     * assignable to the declaration. Numeric/numeric pairs are skipped entirely (integer literals adapt to
     * the expected numeric type, e.g. `val a: Long = 5`, which is not modeled here) and `Nothing`
     * (`TODO()`/`throw`) is assignable to everything, so it's skipped too.
     */
    private val UNSIGNED = setOf("kotlin.UInt", "kotlin.ULong", "kotlin.UShort", "kotlin.UByte")

    internal val NUMERIC = setOf(
        "kotlin.Int", "kotlin.Long", "kotlin.Short", "kotlin.Byte", "kotlin.Double", "kotlin.Float",
    )

    private val ASSIGN_OPS = setOf(
        KtTokens.EQ, KtTokens.PLUSEQ, KtTokens.MINUSEQ, KtTokens.MULTEQ, KtTokens.DIVEQ, KtTokens.PERCEQ,
    )
    private val INCDEC = setOf(KtTokens.PLUSPLUS, KtTokens.MINUSMINUS)
    private val COMPARISON_OPS = setOf(
        KtTokens.EQEQ, KtTokens.EXCLEQ, KtTokens.EQEQEQ, KtTokens.EXCLEQEQEQ,
        KtTokens.LT, KtTokens.GT, KtTokens.LTEQ, KtTokens.GTEQ,
    )

    private val LATEINIT_PRIMITIVES = setOf("Int", "Long", "Short", "Byte", "Char", "Boolean", "Float", "Double")
    private val LATEINIT_UNSIGNED = setOf("UInt", "ULong", "UShort", "UByte")

    private val VISIBILITY_MODIFIERS = listOf(
        KtTokens.PUBLIC_KEYWORD, KtTokens.PRIVATE_KEYWORD, KtTokens.PROTECTED_KEYWORD, KtTokens.INTERNAL_KEYWORD,
    )

    // Inheritance-modifier pairs that cannot co-occur (Kotlin's INCOMPATIBLE_MODIFIERS). `final` excludes every
    // form of openness; `abstract` and `open`/`sealed` together is merely redundant, so it's left alone here.
    private val INCOMPATIBLE_MODIFIERS = listOf(
        KtTokens.FINAL_KEYWORD to KtTokens.OPEN_KEYWORD,
        KtTokens.FINAL_KEYWORD to KtTokens.ABSTRACT_KEYWORD,
        KtTokens.FINAL_KEYWORD to KtTokens.SEALED_KEYWORD,
        // The rest of the compiler's table (ModifierCheckerHelpers): each pair is an error wherever it appears.
        KtTokens.OPEN_KEYWORD to KtTokens.SEALED_KEYWORD,
        KtTokens.IN_KEYWORD to KtTokens.OUT_KEYWORD,
        KtTokens.DATA_KEYWORD to KtTokens.OPEN_KEYWORD,
        KtTokens.DATA_KEYWORD to KtTokens.INNER_KEYWORD,
        KtTokens.DATA_KEYWORD to KtTokens.ABSTRACT_KEYWORD,
        KtTokens.DATA_KEYWORD to KtTokens.SEALED_KEYWORD,
        KtTokens.DATA_KEYWORD to KtTokens.INLINE_KEYWORD,
        KtTokens.DATA_KEYWORD to KtTokens.VALUE_KEYWORD,
        KtTokens.DATA_KEYWORD to KtTokens.EXPECT_KEYWORD,
        KtTokens.CONST_KEYWORD to KtTokens.ABSTRACT_KEYWORD,
        KtTokens.CONST_KEYWORD to KtTokens.OPEN_KEYWORD,
        KtTokens.CONST_KEYWORD to KtTokens.OVERRIDE_KEYWORD,
        KtTokens.PRIVATE_KEYWORD to KtTokens.OVERRIDE_KEYWORD,
        KtTokens.CROSSINLINE_KEYWORD to KtTokens.NOINLINE_KEYWORD,
        KtTokens.SEALED_KEYWORD to KtTokens.INNER_KEYWORD,
        KtTokens.EXPECT_KEYWORD to KtTokens.ACTUAL_KEYWORD,
    )

    // Convention/operator function names: imported for use via `+`, `[]`, `in`, `by`, destructuring, etc.,
    // which don't surface the name as a textual reference — so an unused-import check must not flag them.
    private val PRIVATE = "private"

    private val OPERATOR_NAMES = setOf(
        "plus", "minus", "times", "div", "rem", "mod", "plusAssign", "minusAssign", "timesAssign", "divAssign",
        "remAssign", "inc", "dec", "unaryPlus", "unaryMinus", "not", "get", "set", "invoke", "contains",
        "iterator", "next", "hasNext", "compareTo", "equals", "rangeTo", "rangeUntil", "provideDelegate",
        "getValue", "setValue", "component1", "component2", "component3", "component4", "component5",
    )

    private fun typeMismatch(declaredText: String?, init: KtExpression?, resolver: KotlinResolver): Diagnostic? {
        if (declaredText == null || init == null) return null
        // The declared type is resolved in the SAME lexical scope as the initializer it is compared against.
        // Without the enclosing class a nested type loses to a same-named built-in, so `fun rewrite(): Result?`
        // inside `object KotlinPackageRewrite { class Result }` read as `kotlin.Result?` while the returned
        // value inferred the nested one -- "inferred type is Result but Result? was expected", on both sides
        // of the same name.
        val declared = service.typeFromText(declaredText, resolver.fileContext, enclosingClassFqnOf(init))
        return valueMismatch(declared, init, resolver) ?: declaredLambdaMismatch(declaredText, init, resolver)
    }

    /** `return <expr>` whose value type isn't assignable to the enclosing block-body function's declared
     *  return type (`fun f(): Int { return "" }`), OR a value returned from a function whose return type is
     *  `Unit` — explicitly (`fun f(): Unit`) or implicitly (a block body with no declared type) — which is
     *  Kotlin's RETURN_TYPE_MISMATCH (`fun f() { return 5 }`). Skips labeled returns (they target a lambda). */
    private fun returnTypeMismatch(ret: KtReturnExpression, resolver: KotlinResolver): Diagnostic? {
        if (ret.getTargetLabel() != null) return labeledReturnMismatch(ret, resolver)
        val value = ret.returnedExpression ?: return returnWithoutValue(ret, resolver)
        // An unlabeled `return` leaves the nearest named function, accessor, constructor or initializer, lambdas
        // in between included (a non-local return): its value is judged against what that one returns.
        var target: KtElement? = ret.parent
        var throughLambda = false
        while (target != null) {
            when (target) {
                is KtFunctionLiteral -> throughLambda = true
                is KtNamedFunction -> break
                is KtPropertyAccessor, is KtSecondaryConstructor, is dev.ide.kotlin.syntax.psi.KtClassInitializer -> break
                is KtClassOrObject -> return null
            }
            target = target.parent
        }
        when (target) {
            // `return` is not allowed in an initializer at all, which is the diagnostic that matters there.
            is dev.ide.kotlin.syntax.psi.KtClassInitializer -> return null
            is KtSecondaryConstructor -> return if (throughLambda) null else unitReturnMismatch(value, resolver.inferType(value))
            is KtPropertyAccessor -> {
                // A getter is left by a non-local return through an inline lambda (`get() = run { return x }`) as by
                // its own return; a setter's `Unit` is judged only for a return of its own.
                if (!target.isGetter) return if (throughLambda) null else unitReturnMismatch(value, resolver.inferType(value))
                if (target.returnTypeReference != null) return null
                val prop = target.parent as? KtProperty ?: return null
                val text = prop.typeReference?.text ?: return null
                return valueMismatch(service.typeFromText(text, resolver.fileContext, enclosingClassFqnOf(prop)), value, resolver)
            }
        }
        val fn = target as? KtNamedFunction ?: return null
        // A lambda's own value never leaves it through a non-local return; an expression body only through one.
        if (!fn.hasBlockBody() && !throughLambda) return null
        // An expression body with no written type has the type of the body, in which a `return` is `Nothing`
        // (`fun f() = run { return "" }` is a `Nothing` function, and `""` does not fit it).
        if (!fn.hasBlockBody() && fn.typeReference == null) return valueMismatch(implicitExpressionBodyType(fn, resolver), value, resolver)
        val actual = resolver.inferType(value)
        val declaredText = fn.typeReference?.text
        // A block body with no declared return type has the type Unit; returning a value from it is an error.
        if (declaredText == null) return unitReturnMismatch(value, actual)
        val declared = service.typeFromText(declaredText, resolver.fileContext, enclosingClassFqnOf(fn))
        if (declared?.qualifiedName == "kotlin.Unit") return unitReturnMismatch(value, actual)
        return valueMismatch(declared, value, resolver)
    }

    /** A value returned where `Unit` was expected (see [returnTypeMismatch]). Conservative: the returned value's
     *  type must be a fully-known, non-`Unit`/`Nothing`, non-type-parameter type — so an unmodeled expression
     *  (whose type the parse-only model can't pin) never false-flags. */
    internal fun unitReturnMismatch(value: KtExpression, actual: KotlinType?): Diagnostic? {
        if (actual == null || actual.isTypeParameter) return null
        if (actual.qualifiedName == "kotlin.Unit" || actual.qualifiedName == "kotlin.Nothing") return null
        if (!service.isKnownType(actual.qualifiedName)) return null
        val r = value.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Type mismatch: inferred type is ${renderType(actual)} but Unit was expected", KotlinDiagnosticCodes.TYPE_MISMATCH,
        )
    }

    /**
     * Destructuring diagnostics: each entry needs a `componentN()` on the destructured value's type, and an
     * explicitly-typed entry (`val (a: Int, b) = …`) must accept its component's type. Conservative:
     *  - the source type must be inferable, known, and CONFIRMED destructurable (it has a `component1()`, or it
     *    is a project source class we fully model) — so a library type whose `componentN` extension the
     *    parse-only model can't see is never false-flagged as non-destructurable;
     *  - a `_` entry requires no component (the compiler skips it);
     *  - the type check reuses [isMismatch], which itself backs off on any unknown/type-parameter type.
     * This catches the classic too-many-entries mistake (`val (a, b, c) = pair`) and a wrong entry type.
     */
    private fun destructuringMismatch(d: KtDestructuringDeclaration, resolver: KotlinResolver): List<Diagnostic> {
        val source = resolver.destructuringSourceType(d) ?: return emptyList()
        if (source.isTypeParameter || !service.isKnownType(source.qualifiedName)) return emptyList()
        val destructurable = resolver.componentTypeFor(source, 0) != null || service.isSourceClass(source.qualifiedName)
        if (!destructurable) return emptyList()
        val out = ArrayList<Diagnostic>()
        d.entries.forEachIndexed { i, e ->
            val name = e.name
            if (name == null || name == "_") return@forEachIndexed // an ignored entry calls no componentN
            val comp = resolver.componentTypeFor(source, i)
            if (comp == null) {
                val r = e.textRange
                out += Diagnostic(
                    TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                    "Destructuring of '${renderType(source)}' requires a 'component${i + 1}()' function",
                    KotlinDiagnosticCodes.DESTRUCTURING,
                )
            } else {
                val declared = e.typeReference?.text?.let { service.typeFromText(it, resolver.fileContext, enclosingClassFqnOf(e)) }
                if (declared != null && isMismatch(declared, comp)) {
                    val r = (e.typeReference ?: e).textRange
                    out += mismatchDiagnostic(r.startOffset, r.endOffset, comp, declared)
                }
            }
        }
        return out
    }

    /** Whether [actual] is a confidently-incompatible value for a declaration of type [declared].
     *  Both must be fully-known concrete types; numeric/numeric and `Nothing` are excused (see [typeMismatch]). */
    internal fun isMismatch(declared: KotlinType?, actual: KotlinType?): Boolean {
        if (declared == null || actual == null) return false
        if (declared.isTypeParameter || actual.isTypeParameter) return false
        if (actual.qualifiedName == "kotlin.Nothing") return false
        // An object literal whose SUPERTYPE doesn't resolve (`object : ViewOutlineProvider() { }` with the
        // import still missing) has an incomplete supertype closure, so it looks assignable to nothing. The
        // unresolved reference IS the error; adding "inferred type is <anonymous : ViewOutlineProvider> but
        // ViewOutlineProvider was expected" on top of it underlined the whole literal and buried the one
        // finding that carries an Import fix.
        if (brokenLocalClosure(declared) || brokenLocalClosure(actual)) return false
        // A type read from Java bytecode keeps its JVM name (`java.lang.String`); it IS the Kotlin type it maps
        // to. Canonicalize both sides so a `java.lang.String` target accepts a `kotlin.String` value (and is
        // `isKnownType`), matching the mapping member/supertype lookup already applies (`Builtins.kotlinTypeFor`).
        val d = canonicalTypeForCheck(declared)
        val a = canonicalTypeForCheck(actual)
        // A function type is synthetic, never a "known type", so the check below always backed off on one.
        // Judge it the way an argument for a function-type parameter is judged: only a value that can never be
        // a function (a known, non-function class that implements no function type) is a mismatch.
        if (isFunctional(d) || TypeRendering.isFunctionType(d.qualifiedName)) {
            return !isFunctional(a) && isConcreteNonFunction(a)
        }
        // A function value (a lambda's `() -> Int`) is never an instance of a concrete class that implements no
        // function type: no conversion applies outside an argument position.
        if ((isFunctional(a) || TypeRendering.isFunctionType(a.qualifiedName)) && a.typeArguments.isNotEmpty()) {
            return isConcreteNonFunction(d) && !d.isAssignableFrom(a) && service.isInterfaceType(d.qualifiedName) != true
        }
        if (!service.isKnownType(d.qualifiedName) || !service.isKnownType(a.qualifiedName)) return false
        // Base types compatible — but a generic TYPE ARGUMENT may still definitely clash (`List<String>` vs
        // `List<Int>`). No variance can bridge two unrelated final argument types, so that is a real mismatch.
        // A Java collection (`java.util.List` from `Collectors.toList()`) is the platform type `(Mutable)List`,
        // so it fills a declared `MutableList` as well as a `List`.
        // An intersection fits a declaration one of its components fits.
        if (a.intersection.any { c -> !isMismatch(declared, c) }) return false
        if (d.isAssignableFrom(a) || sameClassifier(d, a)) return genericArgsMismatch(d, a)
        // An unsigned literal adapts among the unsigned types the way an integer literal does (`val n: ULong = 1u`).
        if (d.qualifiedName in UNSIGNED && a.qualifiedName in UNSIGNED) return false
        return !(d.qualifiedName in NUMERIC && a.qualifiedName in NUMERIC)
    }

    /** Whether [t] is a local/anonymous type whose declared supertype doesn't resolve, i.e. one this model
     *  cannot answer assignability for (see [KotlinSymbolService.hasUnresolvedSupertype]). The synthetic-key
     *  test comes first so an ordinary type never reaches the source-model lookup. */
    private fun brokenLocalClosure(t: KotlinType): Boolean =
        isSyntheticLocalTypeFqn(t.qualifiedName) && service.hasUnresolvedSupertype(t.qualifiedName)

    /** Whether same-classifier generic types clash on a type argument — each compared position holding two
     *  UNRELATED FINAL types (`List<String>` vs `List<Int>`, `Map<String, …>` vs `Map<Int, …>`). Requires the
     *  same base classifier and arity (a subtype base's argument positions may not align → back off), and recurses
     *  into nested arguments. Only unrelated finals count, so covariance/contravariance/invariance is irrelevant
     *  (none can relate two disjoint final types) — no variance model needed and no false positive. */
    private fun genericArgsMismatch(d: KotlinType, a: KotlinType): Boolean {
        if (!sameClassifier(d, a) || d.typeArguments.size != a.typeArguments.size) return false
        val variances by lazy { service.classTypeParameterVariance(d.qualifiedName) }
        return d.typeArguments.indices.any { i ->
            // A nested argument read from Java bytecode keeps its JVM name (`java.lang.String`), the same class
            // as the Kotlin one it is compared with.
            val da = (d.typeArguments[i] as? KotlinType)?.let(::canonicalTypeForCheck) ?: return@any false
            val aa = (a.typeArguments[i] as? KotlinType)?.let(::canonicalTypeForCheck) ?: return@any false
            when {
                da.projection == "*" || aa.projection == "*" -> false               // a star accepts any argument
                da.isTypeParameter || aa.isTypeParameter -> false
                aa.qualifiedName == "kotlin.Nothing" -> false
                !service.isKnownType(da.qualifiedName) || !service.isKnownType(aa.qualifiedName) -> false
                sameClassifier(da, aa) -> genericArgsMismatch(da, aa)                // same base → check nested args
                da.isAssignableFrom(aa) || aa.isAssignableFrom(da) -> false          // a subtype relation → variance may allow it
                da.qualifiedName in NUMERIC && aa.qualifiedName in NUMERIC -> false  // numeric adaptation
                comparisonFinal(da) && comparisonFinal(aa) -> true                   // two disjoint finals → clash
                // A declared built-in value type in an `out` or invariant position: only that type itself (or
                // Nothing) can fill it, and the two are unrelated, so `List<String>` against `List<Path>` is a
                // clash however open `Path` is. The relation was decided on the built-in's own supertype chain,
                // which the model knows in full. Not the reverse (a built-in INFERRED against an open declared
                // type: `List<Serializable> = listOf("a")` is valid through a JVM supertype the model may lack),
                // and not an `in` position, which needs the declared built-in to be a subtype of the inferred one.
                da.qualifiedName in FINAL_VALUE_TYPES ->
                    (da.projection.ifEmpty { variances.getOrNull(i).orEmpty() }) != "in"
                else -> false
            }
        }
    }

    /** Whether [d] and [a] name the same classifier, counting a Java collection as the Kotlin one it is seen
     *  as: a `java.util.List` from Java code (`stream.collect(Collectors.toList())`) is the platform type
     *  `(Mutable)List`, so it is compared argument by argument with a declared `List` or `MutableList`. */
    private fun sameClassifier(d: KotlinType, a: KotlinType): Boolean =
        d.qualifiedName == a.qualifiedName ||
            Builtins.javaTypeFor(d.qualifiedName) == a.qualifiedName ||
            Builtins.javaTypeFor(a.qualifiedName) == d.qualifiedName

    /**
     * The `null` literal assigned where a known NON-nullable type is expected — Kotlin's NULL_FOR_NONNULL_TYPE
     * (`var s: String = null`, `s = null`, `return null` in a non-null function). The `null` literal has no
     * inferred type (`inferType` returns null), so the plain [isMismatch] path backs off; this catches it
     * directly. Conservative: the target must be a fully-known, non-nullable, non-type-parameter type — a
     * nullable target (`String?`), a type parameter, or an unknown/aliased type backs off.
     */
    internal fun nullForNonNull(target: KotlinType?, value: KtExpression?): Diagnostic? {
        if (target == null || value == null || !isNullLiteral(value)) return null
        if (target.nullable) return null
        // `T & Any` refuses `null` whatever `T` is.
        if (!target.definitelyNonNull && (target.isTypeParameter || !service.isKnownType(canonicalTypeForCheck(target).qualifiedName))) return null
        val r = value.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Null can not be a value of a non-null type ${renderType(target)}", KotlinDiagnosticCodes.TYPE_MISMATCH,
        )
    }

    /** Whether [expr] (ignoring parentheses) is the `null` literal. */
    internal fun isNullLiteral(expr: KtExpression): Boolean {
        val e = unwrapParen(expr)
        return e is KtConstantExpression && e.text.trim() == "null"
    }

    internal fun mismatchDiagnostic(start: Int, end: Int, actual: KotlinType, declared: KotlinType) = Diagnostic(
        TextRange(start, end), Severity.ERROR,
        "Type mismatch: inferred type is ${renderType(actual)} but ${renderType(declared)} was expected",
        KotlinDiagnosticCodes.TYPE_MISMATCH,
    )

    internal fun renderType(t: KotlinType): String {
        // A synthetic local/anonymous type key must not leak into the message — show `<anonymous …>` / the
        // local class's real name instead of the internal `$L<ordinal>` id.
        service.localTypeDisplayName(t.qualifiedName)?.let { return it + if (t.nullable) "?" else "" }
        // A function type reads far better as `(P) -> R` than `Function1<P, R>` — `kotlin.FunctionN`'s type
        // arguments are the N parameter types followed by the return type (a receiver function type's first
        // argument is the receiver: `T.(…) -> R`).
        if (t.qualifiedName.startsWith("kotlin.Function") && t.typeArguments.isNotEmpty()) {
            val simple = t.typeArguments.map { it.qualifiedName.substringAfterLast('.') }
            val ret = simple.last()
            val params = simple.dropLast(1)
            val head = if (t.isExtensionFunctionType && params.isNotEmpty())
                "${params.first()}.(${params.drop(1).joinToString(", ")})"
            else "(${params.joinToString(", ")})"
            val fn = "$head -> $ret"
            return if (t.nullable) "($fn)?" else fn
        }
        val simple = t.qualifiedName.substringAfterLast('.')
        val args = if (t.typeArguments.isEmpty()) ""
        else t.typeArguments.joinToString(", ", "<", ">") { it.qualifiedName.substringAfterLast('.') }
        return simple + args + if (t.nullable) "?" else ""
    }

    /**
     * A cast (`x as T`) whose operand is already exactly type `T` — Kotlin's USELESS_CAST ("No cast needed").
     * Conservative: only an unchecked `as` cast (not `as?`) where both the operand's inferred type and the
     * target are fully-known concrete types that are structurally identical (FQN + nullability + type
     * arguments). A type-parameter / unknown / generics-differing case backs off, so a real narrowing or
     * unchecked cast is never flagged. A warning (not an error), matching Kotlin.
     */
    private fun uselessCast(expr: KtBinaryExpressionWithTypeRHS, resolver: KotlinResolver): Diagnostic? {
        if (expr.operationReference.getReferencedNameElementType() != KtTokens.AS_KEYWORD) return null // skip `as?`
        val typeRef = expr.right ?: return null
        val target = service.typeFromText(typeRef.text, resolver.fileContext, enclosingClassFqnOf(typeRef)) ?: return null
        val actual = resolver.inferType(expr.left) ?: return null
        if (actual.isTypeParameter || target.isTypeParameter) return null
        if (!service.isKnownType(actual.qualifiedName) || !service.isKnownType(target.qualifiedName)) return null
        if (!sameType(actual, target)) return null
        val r = expr.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, "No cast needed", KotlinDiagnosticCodes.USELESS_CAST)
    }

    /**
     * A cast (`x as T`) between two DEFINITELY-final, unrelated types — Kotlin's CAST_NEVER_SUCCEEDS
     * ("This cast can never succeed"). Reuses [incomparableEquality]'s soundness bar: both the operand's inferred
     * type and the target must be known, non-type-parameter, [comparisonFinal] (a curated builtin value type or
     * an enum — no subtype can bridge them), with different classifiers and no subtype relation, and not a
     * numeric/numeric pair. Only an unchecked `as` (not `as?`, which yields null); a NULLABLE target is skipped
     * (a `null` value could satisfy it). Anything involving an interface/open class/`Any` backs off.
     */
    private fun castNeverSucceeds(expr: KtBinaryExpressionWithTypeRHS, resolver: KotlinResolver): Diagnostic? {
        if (expr.operationReference.getReferencedNameElementType() != KtTokens.AS_KEYWORD) return null // skip `as?`
        val typeRef = expr.right ?: return null
        if (typeRef.text.trim().endsWith("?")) return null // `as T?` — a null value could satisfy it
        val target = service.typeFromText(typeRef.text, resolver.fileContext, enclosingClassFqnOf(typeRef)) ?: return null
        val actual = resolver.inferType(expr.left) ?: return null
        if (actual.isTypeParameter || target.isTypeParameter) return null
        if (actual.qualifiedName == target.qualifiedName) return null
        if (actual.isAssignableFrom(target) || target.isAssignableFrom(actual)) return null // a subtype relation
        if (actual.qualifiedName in NUMERIC && target.qualifiedName in NUMERIC) return null
        if (!comparisonFinal(actual) || !comparisonFinal(target)) return null // interface/open could bridge them
        val r = expr.textRange
        // A WARNING, as K2 reports CAST_NEVER_SUCCEEDS: the cast compiles and throws at run time.
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.WARNING,
            "This cast can never succeed: '${renderType(actual)}' cannot be '${renderType(target)}'",
            KotlinDiagnosticCodes.CAST_NEVER_SUCCEEDS,
        )
    }

    /** Structural type equality: same FQN, nullability, and (recursively) type arguments. */
    private fun sameType(a: KotlinType, b: KotlinType): Boolean {
        if (a.qualifiedName != b.qualifiedName || a.nullable != b.nullable) return false
        if (a.typeArguments.size != b.typeArguments.size) return false
        return a.typeArguments.indices.all { i ->
            val x = a.typeArguments[i] as? KotlinType
            val y = b.typeArguments[i] as? KotlinType
            if (x == null || y == null) (x?.qualifiedName == y?.qualifiedName) else sameType(x, y)
        }
    }

    /**
     * An elvis (`x ?: y`) whose left operand can never be null — Kotlin's USELESS_ELVIS. To stay
     * false-positive-free over the parse-only model (a Java platform type can be inferred non-null when it is
     * actually nullable), this fires ONLY when the left operand is STRUCTURALLY non-null: a `!!` assertion or a
     * non-`null` literal (`s!! ?: x`, `"a" ?: x`). A warning, matching Kotlin.
     */
    private fun uselessElvis(expr: KtBinaryExpression, resolver: KotlinResolver): Diagnostic? {
        if (expr.operationToken != KtTokens.ELVIS) return null
        val left = expr.left
        val nonNull = isStructurallyNonNull(left) || (left is KtNameReferenceExpression && resolver.smartCastNonNull(left, strict = true))
        if (!nonNull) return null
        val op = expr.operationReference.textRange
        return Diagnostic(
            TextRange(op.startOffset, expr.textRange.endOffset), Severity.WARNING,
            "Elvis operator (?:) always returns the left operand of non-nullable type", KotlinDiagnosticCodes.USELESS_ELVIS,
        )
    }

    /** Whether [expr] is structurally guaranteed non-null: a `!!` assertion, or a literal other than `null`. */
    private fun isStructurallyNonNull(expr: KtExpression?): Boolean = when (val e = expr?.let { unwrapParen(it) }) {
        is KtPostfixExpression -> e.operationToken == KtTokens.EXCLEXCL
        is KtConstantExpression -> e.text != "null"
        is KtStringTemplateExpression -> true
        else -> false
    }

    /**
     * A bare reference (no explicit receiver) in value position whose name resolves to nothing: a likely typo
     * or missing import, whether it's a call (`prinltn("x")`), a constructor / composable call (`Foo()`,
     * `Greeting()`), an assignment target, or a plain read (`val x = bogus` / a bare `ComponentActivity`).
     * Both lower- and upper-case names are checked (a capitalized name resolves via a type/object/import, a
     * same-file class, or a constructor — [KotlinResolver.bareNameResolves] knows all of these). Skipped for:
     * member selectors (handled by [unresolvedMember]), the receiver of a qualified expression (could be a
     * package or a type's static access — but see the gate at the end), type-position references (handled by
     * [unresolvedTypeReference]) and annotations, import/package directives, named-argument labels, the
     * implicit lambda `it`, a property accessor's `field`, and a name that resolves through a companion object
     * in scope ([KotlinResolver.companionMemberInScope]).
     */
    /**
     * An infix call `left name right` whose function is not in scope: a missing import for an infix EXTENSION
     * (`enter togetherWith exit` without `import androidx.compose.animation.togetherWith`), or a name that
     * names nothing at all.
     *
     * The dotted spelling of the very same call is checked by [unresolvedMember], but an infix operation
     * reference is a `KtOperationReferenceExpression`, a SIBLING of `KtNameReferenceExpression` rather than a
     * subclass, so the name-reference checker never visited one and every infix call read as resolved.
     *
     * Conservative in the same places [unresolvedMember] is: an unknown or type-parameter receiver, or a name
     * that resolves to anything in scope, backs off. A same-named callable that is in scope but NOT declared
     * `infix` backs off too: Kotlin reports that as a missing `infix` modifier, a different problem from an
     * unresolved name.
     */
    private fun unresolvedInfixOperator(e: KtBinaryExpression, resolver: KotlinResolver): Diagnostic? {
        if (e.operationToken != KtTokens.IDENTIFIER) return null // a real operator token, not an infix call
        e.right ?: return null // `a foo` half typed: a syntax error, not an unresolved name
        val ref = e.operationReference
        val name = ref.getReferencedName()
        if (name.isEmpty()) return null
        // An ALIASED import renames the callable (`import a.b.togetherWith as combine`), so the name written
        // here is not the declared one and no lookup by it can find the function. Back off rather than flag a
        // call that resolves.
        if (resolver.fileContext.imports.any { it.alias == name }) return null
        val left = e.left ?: return null
        val inferred = resolver.inferType(left) ?: return null // unknown receiver, cannot judge
        val recvType = resolver.receiverForMembers(inferred, left.textRange.startOffset) ?: return null
        if (recvType.isTypeParameter) return null
        // A plain member resolves outright; an extension only when it is actually imported / same-package /
        // default-imported, which is the whole point of the check. Probed FIRST because it is the memoized
        // lookup: an in-scope infix (`to`, `until`, a member) then costs one cached query and returns, and the
        // scope walk below runs only for a name that is going nowhere.
        val ctx = resolver.fileContext
        val matching = service.membersNamedForCheck(recvType.qualifiedName, recvType.typeArguments, name)
            .filter { it.name == name }
        if (matching.any { !it.isExtension || extensionInScope(it, ctx) }) return null
        // A member extension needs no import: it is in scope through its own dispatch receiver (an enclosing
        // class or companion), or through an import of its singleton container.
        if (resolver.scopeMemberExtensions(ref.textRange.startOffset, recvType, name).any { it.name == name })
            return null
        // Only flag when the receiver type is enumerable: an unknown type yields an empty member set and would
        // produce a false "unresolved" (mirrors [unresolvedMember]).
        if (!service.isKnownType(recvType.qualifiedName)) return null
        // A VALUE of function type of that name (`1 ext 2` with `ext: Int.(Int) -> Unit`) is its `invoke`: it
        // resolves, and what K2 reports is the missing `infix` ([infixModifierRequired]).
        if (resolver.localsAt(ref.textRange.startOffset, name).any { v ->
                (v.type as? KotlinType)?.let { dev.ide.lang.kotlin.symbols.TypeRendering.isFunctionType(it.qualifiedName) } == true
            }) return null
        val r = ref.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Unresolved reference: $name", KotlinDiagnosticCodes.UNRESOLVED,
        )
    }

    private fun unresolvedBareReference(expr: KtNameReferenceExpression, resolver: KotlinResolver): Diagnostic? {
        val parent = expr.parent
        // `a.b` selector, or the callee `b` of `a.b()` — a member, resolved by unresolvedMember (not here).
        if (parent is KtQualifiedExpression && parent.selectorExpression === expr) return null
        if (parent is KtCallExpression && parent.calleeExpression === expr) {
            (parent.parent as? KtQualifiedExpression)?.let { if (it.selectorExpression === parent) return null }
        }
        // `x.foo` / `x.foo()` — the receiver `x` of a qualified expression. Usually left alone: it may be a
        // package segment (`androidx.compose.…`), which is not an error. But it may ALSO be a TYPE the file
        // forgot to import, used for companion/static access (`FontWeight.Bold` with no
        // `import …FontWeight`), which Kotlin reports as "Unresolved reference", and which the selector's
        // [unresolvedMember] can't flag (it can't type the unresolved receiver, so it backs off). Defer the
        // decision: flag such a receiver only on positive evidence that it names something real and out of
        // scope (the gate near the end), never on a bare package qualifier.
        // The receiver of a callable reference (`value::member`, `Type::member`) takes the same evidence-only
        // treatment as the receiver of a qualified expression.
        val isQualifiedReceiver = parent is KtQualifiedExpression && parent.receiverExpression === expr ||
            parent is KtCallableReferenceExpression && parent.receiverExpression === expr
        // A callable reference: the member of `Type::member` resolves against its receiver ([unresolvedMember]
        // judges it), while `::top` and the receiver name are bare names (both the receiver and the referenced
        // callable are children of the `::`).
        if (parent is KtCallableReferenceExpression && parent.receiverExpression !== expr &&
            !(parent.callableReference === expr && parent.receiverExpression == null)
        ) return null
        if (parent is KtValueArgumentName) return null // a named-argument label, not a reference
        // `this`/`super` parse as a KtNameReferenceExpression under a KtInstanceExpressionWithLabel — they are
        // keywords (a receiver, typed by the resolver), never an unresolved name.
        if (parent is KtInstanceExpressionWithLabel) return null
        if (inImportOrPackage(expr) || inTypeReference(expr)) return null
        val name = expr.getReferencedName()
        if (name.isEmpty()) return null
        // `it` inside a lambda: unresolved only when no enclosing lambda can declare it ([implicitItProvablyAbsent]).
        if (name == "it" && hasAncestor(expr) { it is KtLambdaExpression } && !implicitItProvablyAbsent(expr, resolver)) return null
        val off = expr.textRange.startOffset
        // `_` names no value: an underscore parameter (`{ _, b -> }`) declares nothing, and no declaration may be
        // called `_` (UNDERSCORE_IS_RESERVED), so reading one is an unresolved reference wherever it stands.
        if (name.all { it == '_' } && !(parent is KtCallExpression && parent.calleeExpression === expr)) {
            val r = expr.textRange
            return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Unresolved reference: $name", KotlinDiagnosticCodes.UNRESOLVED)
        }
        if (resolver.bareNameResolves(name, off) || resolver.companionMemberInScope(name, off)) {
            // Unless all it reaches is HIDDEN-deprecated, which resolution does not see ([onlyHiddenCandidates]).
            if (!onlyHiddenCandidates(name, off, expr, resolver)) return null
            val r = expr.textRange
            return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Unresolved reference: $name", KotlinDiagnosticCodes.UNRESOLVED)
        }
        // A qualified-expression receiver (see above) is flagged only on POSITIVE evidence that it names
        // something real that isn't in scope, or nothing at all that a receiver may legitimately be:
        //  - a known, unimported LIBRARY type (`FontWeight.Bold` with no import),
        //  - a contributed SYNTHETIC class (Android `R`/`BuildConfig`, a ViewBinding) used from outside the
        //    package that generates it (`R.string.app_name` in a subpackage with no `import <namespace>.R`),
        //    which needs the import to compile exactly as a source class would,
        //  - an importable project SOURCE type from another package (`Holder.TAG` with no `import demo.Holder`),
        //    which Kotlin requires an import for just as it does for a library type,
        //  - a known top-level / extension CALLABLE that no import brings into scope (`viewModelScope.launch { }`
        //    without `import androidx.lifecycle.viewModelScope`), which Kotlin reports as unresolved too, or
        //  - a lower-case name that is neither a package qualifier nor a generated class, i.e. a plain VALUE
        //    read whose declaration is gone ([danglingValueReceiver]).
        if (isQualifiedReceiver && !service.hasLibraryType(name) && !service.hasSyntheticType(name) &&
            !service.hasProjectSourceType(name) && !unimportedCallableReceiver(name) &&
            !danglingValueReceiver(name, expr, resolver) && !namesPrivateInAnotherFile(name, resolver)
        ) return null
        if (namesPrivateInAnotherFile(name, resolver)) return privateInAnotherFileDiagnostic(expr, name)
        val r = expr.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Unresolved reference: $name", KotlinDiagnosticCodes.UNRESOLVED)
    }

    /**
     * Whether a bare [name] standing in RECEIVER position (`viewModelScope.launch { }`,
     * `LocalContext.current`) names a package-level CALLABLE the classpath knows but no import brings into
     * scope: a missing import, which Kotlin reports as "Unresolved reference". The caller has already
     * established that the name resolves to nothing here; this only rules out the innocent receiver shapes:
     *  - a PACKAGE qualifier, the leftmost segment of a fully-qualified reference (`kotlinx.coroutines.delay(1)`),
     *    parses as a receiver too, so a known root package ([KotlinSymbolService.isRootPackage]) is never flagged;
     *  - a generated / not-yet-built same-package class (`R`, `BuildConfig`), ruled out by the evidence itself,
     *    since [KotlinSymbolService.callablePackages] answers for CALLABLES and a class name is not one (a TYPE
     *    receiver is handled by `hasLibraryType` instead).
     *
     * Deliberately NOT restricted to lowercase names. It was, on the assumption that a Capitalized receiver is
     * either a type or a generated class, but Compose names every CompositionLocal as a Capitalized top-level
     * VAL (`LocalContext`, `LocalDensity`, `LocalLifecycleOwner`), which is neither, so `LocalContext.current`
     * with no import fell through both gates and went unreported. The positive index evidence below is what
     * makes this safe, not the case of the first letter.
     *
     * Gated on a finished classpath index (the [unresolvedImports] gate): a still-building index answers
     * "no such callable" for everything, and this check needs a POSITIVE existence answer to fire at all.
     */
    private fun unimportedCallableReceiver(name: String): Boolean {
        if (!service.classpathIndexReady()) return false
        if (service.callablePackages(name).isEmpty()) return false
        return !service.isRootPackage(name)
    }

    /**
     * Whether a bare [name] standing in RECEIVER position (`user.name`, `binding.root`, `state.value`) is a
     * plain VALUE read that resolves to nothing: the shape a RENAME leaves behind. Rename `val user` and every
     * `user.name` after it is dead, but neither this check's sibling nor [unresolvedMember] could say so: the
     * member check backs off because it cannot type the receiver, and the bare-reference check treated any
     * unknown receiver as innocent. So a renamed variable's usages stayed unmarked, which is how the compile
     * error was first met at build time instead of in the editor.
     *
     * The caller has already established that [name] resolves to nothing in scope; this rules out the shapes a
     * receiver may legitimately have while naming no value:
     *  - a PACKAGE qualifier: the leftmost segment of a fully-qualified reference (`kotlinx.coroutines.delay(1)`)
     *    parses as a receiver. Three things rule that out: a known root package
     *    ([KotlinSymbolService.isRootPackage]); a segment of one of the file's own imports (which names a package
     *    this project uses); and a chain that reaches a Capitalized segment (`unknownpkg.Foo.bar`), since a
     *    package path is spelled to a TYPE while a value chain reads members off a value. The last one is what
     *    keeps a package the index does not happen to know from being reported;
     *  - a TYPE, generated or otherwise: `R.string.x`, `BuildConfig.DEBUG`, `ActivityMainBinding.inflate(…)`,
     *    or a same-package class the disk index has not caught up to. Kotlin capitalizes every type name and
     *    lower-cases every value and package name, so restricting to a lower-case initial excludes them all;
     *    a Capitalized receiver keeps its existing, evidence-only treatment (`hasLibraryType`).
     *
     * Gated on a finished classpath index: a still-building index answers "not a package" for everything, and
     * this rule reads that negative answer as evidence.
     */
    private fun danglingValueReceiver(
        name: String, expr: KtNameReferenceExpression, resolver: KotlinResolver,
    ): Boolean {
        if (!service.classpathIndexReady()) return false
        if (!name[0].isLowerCase()) return false
        if (service.isRootPackage(name)) return false
        if (resolver.fileContext.imports.any { imp -> imp.fqn.splitToSequence('.').any { it == name } }) return false
        // A Capitalized segment further down the chain means the chain is spelled to a TYPE, so everything left
        // of it is a package path (`unknownpkg.Foo.bar`), not a value read. The cost is a false NEGATIVE on a
        // value chain ending in a Capitalized member (`config.MAX_SIZE`), which is the safe direction.
        return qualifiedChainSelectors(expr).none { it.isNotEmpty() && it[0].isUpperCase() }
    }

    /** The selector names of the qualified chain [expr] heads: `a.b.C.d()` from `a` yields `[b, C, d]`. */
    private fun qualifiedChainSelectors(expr: KtNameReferenceExpression): List<String> {
        val out = ArrayList<String>(2)
        var node: KtElement = expr
        var parent = node.parent
        while (parent is KtQualifiedExpression && parent.receiverExpression === node) {
            when (val sel = parent.selectorExpression) {
                is KtNameReferenceExpression -> out += sel.getReferencedName()
                is KtCallExpression -> (sel.calleeExpression as? KtNameReferenceExpression)
                    ?.let { out += it.getReferencedName() }
                else -> {}
            }
            node = parent
            parent = node.parent
        }
        return out
    }

    /**
     * A TYPE reference whose simple name resolves to nothing in scope — a missing import or a typo
     * (`val a: ComponentActivity` / `class X : AnyClass()` with no matching import). The outermost SIMPLE
     * (unqualified) user type is checked. Conservative back-offs that are NOT errors: an explicitly-imported
     * name, a generic type parameter in scope, a project `typealias`, and annotation type references (their own
     * rules). Qualified / nested names (`java.util.Locale`, `Outer.Inner`) are left to other checks.
     */
    /**
     * A type reference whose explicit type-argument list has the wrong count for its classifier (`Map<Int>`,
     * `List<A, B>`, `Int<String>`). Conservative: only a simple (non-qualified) user type with an explicit
     * `<…>`, resolving to a KNOWN class, and — to dodge a classpath decode gap that under-reports type params
     * — the "expected 0" case is flagged only for SOURCE classes (where the count is read straight from PSI).
     */
    private fun typeArgumentCountMismatch(userType: KtUserType, resolver: KotlinResolver): Diagnostic? {
        val argList = userType.typeArgumentList ?: return null // no `<>` → not a wrong-count case
        if (userType.qualifier != null || userType.parent is KtUserType) return qualifiedSegmentTypeArgumentCount(userType, argList, resolver)
        val ref = userType.referenceExpression ?: return null
        val name = ref.getReferencedName()
        if (name.isEmpty()) return null
        val ctx = resolver.fileContext
        if (service.isProjectTypeAlias(name)) return null // a typealias has its own (aliased) arity
        if (resolver.isTypeParameterInScope(name, userType.textRange.startOffset)) return null
        // A nested or inner class is named bare inside the class around it.
        val fqn = service.resolveTypeName(name, ctx, enclosingClassFqnOf(userType)) ?: return null
        if (!service.isKnownType(fqn)) return null // unknown classifier → back off
        // The builtin collections come from `.kotlin_builtins`, which doesn't surface type parameters through
        // the shape index (returns []); their arities are fixed and well-known, so fall back to a hardcoded map
        // for them (makes the common `Map<Int>` / `List<A, B>` mistakes flag).
        val decoded = service.classTypeParameters(fqn).size
        val expected = if (decoded == 0) (BUILTIN_TYPE_ARITY[fqn] ?: 0) else decoded
        val actual = argList.arguments.size
        if (actual == expected) return null
        // `expected == 0` for a non-source class that isn't a known builtin could be a classpath decode gap → back off.
        if (expected == 0 && !service.isSourceClass(fqn) && fqn !in BUILTIN_TYPE_ARITY) return null
        val r = argList.textRange
        val msg = if (expected == 0) "Type '$name' does not take type arguments"
        else "$expected type argument${if (expected == 1) "" else "s"} expected for '$name', but $actual found"
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, msg, KotlinDiagnosticCodes.TYPE_ARGUMENT_COUNT)
    }

    /**
     * One segment of a qualified type naming project-source classes (`Outer<A>.Inner<B>.Inner2`), whose type
     * arguments do not fit its own class: each segment takes only the type parameters its class declares, an
     * inner class's outer arguments going on the outer segment (`B<*>.C` for an inner `B` of `A<T>` gives `B` an
     * argument it does not take). A segment the chain does not reach through source classes is not judged.
     */
    private fun qualifiedSegmentTypeArgumentCount(segment: KtUserType, argList: dev.ide.kotlin.syntax.psi.KtTypeArgumentList, resolver: KotlinResolver): Diagnostic? {
        val path = generateSequence(segment) { it.qualifier }.toList().asReversed()
        val names = path.map { it.referencedName ?: return null }
        val enclosing = enclosingClassFqnOf(segment)
        // The head: the shortest prefix that names a source class (anything before it is a package).
        var fqn: String? = null
        var head = -1
        for (i in names.indices) {
            val r = service.resolveTypeName(names.subList(0, i + 1).joinToString("."), resolver.fileContext, enclosing)
            if (r != null && service.sourceClass(r) != null) { fqn = r; head = i; break }
        }
        if (fqn == null || path.indexOf(segment) < head) return null
        for (j in head + 1..path.indexOf(segment)) {
            fqn = "$fqn.${names[j]}"
            if (service.sourceClass(fqn) == null) return null
        }
        if (service.isProjectTypeAlias(names.last())) return null
        val cls = (service.sourceClass(fqn!!)?.node as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? KtClassOrObject ?: return null
        val expected = (cls as? KtClass)?.typeParameters?.size ?: 0
        val actual = argList.arguments.size
        if (actual == expected) return null
        val r = argList.textRange
        val name = names[path.indexOf(segment)]
        val msg = if (expected == 0) "Type '$name' does not take type arguments"
        else "$expected type argument${if (expected == 1) "" else "s"} expected for '$name', but $actual found"
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, msg, KotlinDiagnosticCodes.TYPE_ARGUMENT_COUNT)
    }

    /**
     * A type argument that violates its type parameter's declared UPPER BOUND — Kotlin's UPPER_BOUND_VIOLATED
     * (`Box<String>` where `class Box<T : Number>`). Conservative: only when the classifier's bounds are known
     * ([KotlinSymbolService.classTypeParameterBounds]) and the violation is DEFINITE — the argument is a final
     * type not in the bound's hierarchy (its supertype closure is complete), or a nullable argument under a
     * non-nullable bound. A star projection, a type-parameter argument, or an unknown/interface-bounded case
     * backs off (see [boundViolated]).
     */
    private fun typeArgumentBoundViolation(userType: KtUserType, resolver: KotlinResolver): List<Diagnostic> {
        if (userType.parent is KtUserType) return emptyList() // a qualifier segment
        val argList = userType.typeArgumentList ?: return emptyList()
        val name = userType.referenceExpression?.getReferencedName()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        if (service.isProjectTypeAlias(name) || resolver.isTypeParameterInScope(name, userType.textRange.startOffset)) return emptyList()
        val fqn = service.resolveTypeName(name, resolver.fileContext) ?: return emptyList()
        val bounds = service.classTypeParameterBounds(fqn)
        if (bounds.isEmpty() || bounds.all { it == null }) return emptyList()
        return checkArgsAgainstBounds(argList.arguments, bounds, resolver, service.classTypeParameters(fqn))
    }

    /** As [typeArgumentBoundViolation] but for a call's EXPLICIT type arguments (`g<String>()` where
     *  `fun <T : Number> g()`), checked against the resolved callee's own type-parameter bounds. */
    private fun callTypeArgumentBoundViolation(call: KtCallExpression, resolver: KotlinResolver): List<Diagnostic> {
        val args = call.typeArgumentList?.arguments ?: return emptyList()
        if (args.isEmpty()) return emptyList()
        val callee = resolver.calleeFunctionOf(call)
        // Overloads that differ only in their bounds (`fun <T : Bar> nameOf()` and `fun <T : Foo> nameOf()`):
        // the explicit arguments pick the one whose bounds they satisfy, so a violation needs every candidate
        // of that arity to reject them.
        val rivals = runCatching { resolver.callTargets(call) }.getOrDefault(emptyList())
            .filter { it.kind == SymbolKind.METHOD && it.typeParameters.size == args.size }
        if (rivals.size > 1 && rivals.any { checkArgsAgainstBounds(args, sourceBounds(it, resolver) ?: it.typeParameterBounds.map { b -> b as? KotlinType }, resolver).isEmpty() }) {
            return emptyList()
        }
        // A constructor call (`B<Int>()`) takes its class's type parameters, bounds and all.
        val constructed = if (callee == null) constructedSourceClass(call, resolver) else null
        val bounds = callee?.let { sourceBounds(it, resolver) ?: it.typeParameterBounds.map { b -> b as? KotlinType } }
            ?: constructed?.let { service.classTypeParameterBounds(it) }
            ?: return emptyList()
        if (bounds.isEmpty() || bounds.all { it == null }) return emptyList()
        val params = callee?.typeParameters ?: constructed?.let { service.classTypeParameters(it) }.orEmpty()
        return checkArgsAgainstBounds(args, bounds, resolver, params)
    }

    /** A source function's type-parameter bounds as WRITTEN: an unbounded parameter has none (its implicit bound
     *  is `Any?`, which takes `Nothing?`), where the symbol model reports `Any`. Null for a non-source callee. */
    private fun sourceBounds(callee: KotlinSymbol, resolver: KotlinResolver): List<KotlinType?>? {
        val fn = (callee.declaration() as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? KtNamedFunction ?: return null
        // Its bound texts resolve in its own file's scope; only this file's is at hand.
        if (fn.containingKtFile !== resolver.ktFile) return null
        val ctx = resolver.fileContext
        return fn.typeParameters.map { tp ->
            (tp.extendsBound?.text ?: fn.typeConstraints.firstOrNull { it.subjectTypeParameterName?.getReferencedName() == tp.name }?.boundTypeReference?.text)
                ?.let { service.typeFromText(it, ctx, enclosingClassFqnOf(fn)) }
        }
    }

    /** How many upper bounds the type parameter [name] in scope at [at] declares (its `: B` plus its `where` lines). */
    private fun typeParameterBoundCount(at: KtElement, name: String): Int {
        var node: KtElement? = at
        while (node != null) {
            if (node is KtTypeParameterListOwner) {
                val tp = node.typeParameters.firstOrNull { it.name == name }
                if (tp != null) return (if (tp.extendsBound != null) 1 else 0) +
                    node.typeConstraints.count { it.subjectTypeParameterName?.getReferencedName() == name }
            }
            node = node.parent as? KtElement
        }
        return 0
    }

    /**
     * [params] are the declaration's own type parameters, positional with [args]: a bound that names one of them
     * (`T : Element<K>`) is judged with the written arguments put in (`Element<BetaKey>`), by [KotlinStrictSubtyping],
     * so only a proven mismatch is reported.
     */
    internal fun checkArgsAgainstBounds(
        args: List<KtTypeProjection>, bounds: List<KotlinType?>, resolver: KotlinResolver, params: List<String> = emptyList(),
    ): List<Diagnostic> {
        val out = ArrayList<Diagnostic>()
        // The written arguments, by parameter, where each is a plain known type.
        val written: Map<String, KotlinType>? = if (params.size != args.size) null else HashMap<String, KotlinType>().also { m ->
            for ((i, a) in args.withIndex()) {
                if (a.projectionKind != KtProjectionKind.NONE) continue
                val t = a.typeReference?.let { service.typeFromText(it.text, resolver.fileContext, enclosingClassFqnOf(it)) } ?: continue
                // Every part known: an argument naming a type parameter anywhere (`List<T>` in a typealias) is not judged.
                if (!fullyKnown(t)) continue
                m[params[i]] = t
            }
        }
        args.forEachIndexed { i, proj ->
            val rawBound = bounds.getOrNull(i)
            if (rawBound != null && written != null && proj.projectionKind == KtProjectionKind.NONE) {
                val marked = service.markTypeParameters(rawBound, params.toSet())
                if (marked != null && mentionsParams(marked, params)) {
                    val mentioned = params.filter { mentionsParams(marked, listOf(it)) }
                    val arg = written[params[i]]
                    if (arg != null && mentioned.all { it in written }) {
                        val bound = substituteKeepingNullability(marked, written)
                        if (KotlinStrictSubtyping(service).subtype(arg, bound) == false) {
                            val r = proj.textRange
                            out += Diagnostic(
                                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                                "Type argument is not within its bounds: should be a subtype of '${renderType(bound)}'",
                                KotlinDiagnosticCodes.UPPER_BOUND_VIOLATED,
                            )
                        }
                        return@forEachIndexed
                    }
                    // Not every parameter it names has a written argument: the base type alone is judged below.
                }
            }
            if (proj.projectionKind == KtProjectionKind.STAR) return@forEachIndexed
            val bound = bounds.getOrNull(i) ?: return@forEachIndexed
            val argRef = proj.typeReference ?: return@forEachIndexed
            // A type parameter in scope (which may shadow a class of the same name, `interface A<out A : …> :
            // Base<A, K>`) is judged by the type-parameter-aware bound check, not as a classifier.
            val bare = argRef.text.trim().removeSuffix("?")
            // A type parameter in scope (which may shadow a class of the same name, `class H<E : String> : F<E>`
            // beside a `class E`) stands for its own upper bound; an unbounded one, or one bounded by another
            // parameter, cannot be judged here.
            val asTypeParameter = bare.all { it.isLetterOrDigit() || it == '_' } && resolver.isTypeParameterInScope(bare, argRef.textRange.startOffset)
            // A parameter with several bounds (`where E : X, E : Y`) is their intersection, which one bound cannot speak for.
            if (asTypeParameter && typeParameterBoundCount(argRef, bare) > 1) return@forEachIndexed
            // An unambiguous type parameter is [KotlinBoundChecks]'s; only one that shadows a class of its name (which
            // that check leaves alone) is judged here.
            if (asTypeParameter && service.resolveTypeName(bare, resolver.fileContext, enclosingClassFqnOf(argRef))?.let { service.isKnownType(it) } != true) return@forEachIndexed
            val argType = (if (asTypeParameter) resolver.typeParameterUpperBound(bare, argRef.textRange.startOffset)?.takeIf { !it.isTypeParameter } ?: return@forEachIndexed
                else service.typeFromText(argRef.text, resolver.fileContext, enclosingClassFqnOf(argRef)))
                ?: return@forEachIndexed
            if (boundViolated(argType, bound)) {
                val r = argRef.textRange
                out += Diagnostic(
                    TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                    "Type argument is not within its bounds: should be a subtype of '${renderType(bound)}'",
                    KotlinDiagnosticCodes.UPPER_BOUND_VIOLATED,
                )
            }
        }
        return out
    }

    /** [t] and every type argument in it name known classes (no type parameter, nothing unresolved). */
    private fun fullyKnown(t: KotlinType): Boolean =
        !t.isTypeParameter && service.isKnownType(t.qualifiedName) &&
            t.typeArguments.all { a -> (a as? KotlinType)?.let { isStar(it) || fullyKnown(it) } == true }

    private fun mentionsParams(t: KotlinType, params: List<String>): Boolean =
        (t.typeArguments.isEmpty() && t.qualifiedName in params) ||
            t.typeArguments.any { (it as? KotlinType)?.let { a -> mentionsParams(a, params) } == true }

    /** Whether [arg] DEFINITELY violates the upper [bound]: a base-type violation provable when [arg]'s
     *  supertype closure is completely known ([KotlinSymbolService.supertypeClosureKnown]), or a nullable arg
     *  under a non-nullable bound. A type-parameter argument, an unknown classifier, or a classpath type
     *  whose chain may still be indexing backs off (return false) so this never false-positives. */
    internal fun boundViolated(arg: KotlinType, bound: KotlinType): Boolean {
        if (arg.isTypeParameter || bound.isTypeParameter) return false
        if (!service.isKnownType(arg.qualifiedName) || !service.isKnownType(bound.qualifiedName)) return false
        return when (typeWithinBound(arg, bound)) {
            false -> true                                        // base type is definitely not within (final arg)
            true -> !bound.nullable && arg.nullable && boundConstrainsNullability(bound)
            null -> false                                        // undecidable → back off
        }
    }

    /**
     * Whether a satisfied [bound] still rules out a NULLABLE argument.
     *
     * `java.lang.Object` does not. It is what a Java type parameter's erased, implicit bound decodes to, and
     * Kotlin reads a Java `<T>` as `T : Any!` — flexible, constraining nothing. `List<KotlinType?>` and
     * `List<TypeRef?>` are ordinary Kotlin that the sweep reported 19 times across 14 files, because
     * `kotlin.collections.List`'s parameter bound is read off the `java.util.List` shape.
     *
     * A Kotlin `T : Any` is a different declaration that means what it says, so `Box<String?>` where
     * `class Box<T : Any>` stays flagged: that one decodes as `kotlin.Any`, not `java.lang.Object`.
     */
    private fun boundConstrainsNullability(bound: KotlinType): Boolean = bound.qualifiedName != "java.lang.Object"

    /** Whether [arg]'s base type is within [bound]: true (definitely), false (definitely not — only for a final
     *  arg whose supertype closure is complete), or null (undecidable). */
    private fun typeWithinBound(arg: KotlinType, bound: KotlinType): Boolean? {
        val an = Builtins.kotlinTypeFor(arg.qualifiedName) ?: arg.qualifiedName
        val bn = Builtins.kotlinTypeFor(bound.qualifiedName) ?: bound.qualifiedName
        if (bn == "kotlin.Any" || an == bn) return true
        if (bound.isAssignableFrom(arg)) return true
        if (an in NUMERIC_RANK && bn in NUMERIC_SUPERTYPES) return true
        if (service.supertypesOf(an).any { (Builtins.kotlinTypeFor(it.qualifiedName) ?: it.qualifiedName) == bn }) return true
        // Not within the bound as far as we can see -- but "not seen" is only "not a subtype" when the
        // closure we searched was COMPLETE. Finality was the old proxy for that, and it was the wrong
        // question: `Number` is not final, yet its hierarchy is known exactly, so `Test<Number>` where
        // `Test<K : CharSequence>` went unreported while the identical `Test<Int>` was flagged.
        return if (service.supertypeClosureKnown(arg.qualifiedName) || comparisonFinal(arg)) false else null
    }

    /** Fixed arities of the builtin collection/array types (their type parameters aren't surfaced by the shape
     *  index, see [typeArgumentCountMismatch]). Non-generic builtins (`String`, `Int`) are deliberately ABSENT
     *  — they'd be `0`, but an absent entry there backs the check off rather than risk a decode-gap false flag. */
    private val BUILTIN_TYPE_ARITY = mapOf(
        "kotlin.collections.Iterable" to 1, "kotlin.collections.MutableIterable" to 1,
        "kotlin.collections.Collection" to 1, "kotlin.collections.MutableCollection" to 1,
        "kotlin.collections.List" to 1, "kotlin.collections.MutableList" to 1,
        "kotlin.collections.Set" to 1, "kotlin.collections.MutableSet" to 1,
        "kotlin.collections.Map" to 2, "kotlin.collections.MutableMap" to 2,
        "kotlin.collections.Iterator" to 1, "kotlin.collections.MutableIterator" to 1,
        "kotlin.collections.ListIterator" to 1, "kotlin.collections.MutableListIterator" to 1,
        "kotlin.Comparable" to 1, "kotlin.Array" to 1,
    )

    /** The fixed arity of a builtin generic type, or null when [fqn] is not one of them. */
    internal fun builtinTypeArity(fqn: String): Int? = BUILTIN_TYPE_ARITY[fqn]

    // --- variance / projection misuse (declaration-site TYPE_VARIANCE_CONFLICT + use-site CONFLICTING/REDUNDANT_PROJECTION) ---

    /** Declaration-site variance of the well-known builtin generics (not surfaced by the shape index). `"out"`/
     *  `"in"`/`""` per type parameter. Read-only collections are covariant; MUTABLE ones invariant (`add`/`set`
     *  consume the element); `Comparable` contravariant; `Map` is `[inv K, out V]`; `Array` invariant. */
    private val BUILTIN_TYPE_VARIANCE = mapOf(
        "kotlin.collections.Iterable" to listOf("out"), "kotlin.collections.MutableIterable" to listOf("out"),
        "kotlin.collections.Collection" to listOf("out"), "kotlin.collections.MutableCollection" to listOf(""),
        "kotlin.collections.List" to listOf("out"), "kotlin.collections.MutableList" to listOf(""),
        "kotlin.collections.Set" to listOf("out"), "kotlin.collections.MutableSet" to listOf(""),
        "kotlin.collections.Iterator" to listOf("out"), "kotlin.collections.MutableIterator" to listOf("out"),
        "kotlin.collections.ListIterator" to listOf("out"), "kotlin.collections.MutableListIterator" to listOf(""),
        "kotlin.collections.Map" to listOf("", "out"), "kotlin.collections.MutableMap" to listOf("", ""),
        "kotlin.Comparable" to listOf("in"), "kotlin.Array" to listOf(""),
        "kotlin.sequences.Sequence" to listOf("out"),
    )

    /** A variance position for the declaration-site walk. UNKNOWN = an unresolved-variance slot, which never
     *  yields a conflict (so an unknown classifier in a member signature backs off instead of false-positive). */
    private enum class VPos {
        OUT, IN, INV, UNKNOWN;
        fun flip() = when (this) { OUT -> IN; IN -> OUT; else -> this } // INV/UNKNOWN unchanged
    }

    /** Compose the incoming [pos] with a nested slot's declaration-site variance ([slot]: `"out"`/`"in"`/`""`
     *  invariant, or null = unknown): `out` keeps, `in` flips, invariant erases to INV, unknown erases to UNKNOWN. */
    private fun composeVariance(pos: VPos, slot: String?): VPos = when (slot) {
        "out" -> pos
        "in" -> pos.flip()
        "" -> if (pos == VPos.UNKNOWN) VPos.UNKNOWN else VPos.INV
        else -> VPos.UNKNOWN
    }

    /**
     * Declaration-site variance conflicts (Kotlin's TYPE_VARIANCE_CONFLICT): an `out` (covariant) type parameter
     * must occur only in `out` positions, an `in` (contravariant) one only in `in` positions. Positions: a
     * function's value parameters (and receiver) are `in`, its return type `out`; a `val` property is `out`, a
     * `var` property invariant; supertype arguments are `out`. Nested generics COMPOSE (via [composeVariance]),
     * a function type `(A) -> B` contributes A at `in` and B at `out` (syntactic), a use-site projection on an
     * argument overrides its slot, and a star projection erases the occurrence. `@UnsafeVariance` suppresses it.
     *
     * Conservative: variance is known only for source classes ([KotlinSymbolService.classTypeParameterVariance])
     * and the builtins ([BUILTIN_TYPE_VARIANCE]); an unknown classifier's slot becomes UNKNOWN (no conflict), so
     * a classpath generic backs the composition off rather than false-positive. Private members and plain
     * (non-`val`/`var`) constructor parameters are exempt; a member's own type parameter shadows the class's.
     */
    private fun declarationSiteVarianceConflicts(cls: KtClass, resolver: KotlinResolver): List<Diagnostic> {
        val params = cls.typeParameters
            .filter { it.variance != Variance.INVARIANT }
            .mapNotNull { tp -> tp.name?.let { it to tp.variance } }
            .toMap()
        if (params.isEmpty()) return emptyList()
        val out = ArrayList<Diagnostic>()
        for (member in cls.declarations) {
            if (member.hasModifier(KtTokens.PRIVATE_KEYWORD)) continue
            val scoped = shadowedRemoved(params, member)
            if (scoped.isEmpty()) continue
            // A member's own type parameters' bounds are consumed (`in`), as K2's FirClassVarianceChecker reads them.
            if (member is KtNamedFunction || member is KtProperty) {
                typeParameterBounds(member as KtTypeParameterListOwner).forEach { walkVariance(it, VPos.IN, scoped, resolver, out) }
            }
            when (member) {
                is KtNamedFunction -> {
                    walkVariance(member.receiverTypeReference, VPos.IN, scoped, resolver, out)
                    member.valueParameters.forEach { walkVariance(it.typeReference, VPos.IN, scoped, resolver, out) }
                    walkVariance(member.typeReference ?: implicitTypeOfGenericCall(member.bodyExpression.takeIf { !member.hasBlockBody() }, resolver), VPos.OUT, scoped, resolver, out)
                }
                is KtProperty -> {
                    walkVariance(member.receiverTypeReference, VPos.IN, scoped, resolver, out)
                    val invariant = member.isVar || member.hasModifier(KtTokens.LATEINIT_KEYWORD)
                    val type = member.typeReference ?: implicitTypeOfGenericCall(member.initializer.takeIf { !member.hasDelegate() }, resolver)
                    walkVariance(type, if (invariant) VPos.INV else VPos.OUT, scoped, resolver, out)
                }
                else -> {}
            }
        }
        // The class's own type parameters' bounds are produced (`out` position).
        typeParameterBounds(cls).forEach { walkVariance(it, VPos.OUT, params, resolver, out) }
        // Primary-constructor `val`/`var` parameters are properties; plain params are private (exempt).
        cls.primaryConstructor?.valueParameters?.forEach { p ->
            if (!p.hasValOrVar() || p.hasModifier(KtTokens.PRIVATE_KEYWORD)) return@forEach
            walkVariance(p.typeReference, if (p.isMutable) VPos.INV else VPos.OUT, params, resolver, out)
        }
        // Supertype type arguments are produced (`out` position).
        cls.superTypeListEntries.forEach { walkVariance(it.typeReference, VPos.OUT, params, resolver, out) }
        return out
    }

    /**
     * Whether the `private` [member] of [cls] is PRIVATE TO THIS: its signature uses one of [cls]'s `in`/`out` type
     * parameters in a position its variance forbids (`private fun foo(): I` in `class Test<in I>`), which only a
     * private member may do, and then only through `this`. The positions are [declarationSiteVarianceConflicts]'.
     */
    internal fun isPrivateToThis(cls: KtClass, member: KtDeclaration, resolver: KotlinResolver): Boolean {
        val params = cls.typeParameters
            .filter { it.variance != Variance.INVARIANT }
            .mapNotNull { tp -> tp.name?.let { it to tp.variance } }
            .toMap()
        if (params.isEmpty()) return false
        val scoped = shadowedRemoved(params, member)
        if (scoped.isEmpty()) return false
        val out = ArrayList<Diagnostic>()
        when (member) {
            is KtNamedFunction -> {
                walkVariance(member.receiverTypeReference, VPos.IN, scoped, resolver, out)
                member.valueParameters.forEach { walkVariance(it.typeReference, VPos.IN, scoped, resolver, out) }
                walkVariance(member.typeReference, VPos.OUT, scoped, resolver, out)
            }
            is KtProperty -> {
                walkVariance(member.receiverTypeReference, VPos.IN, scoped, resolver, out)
                val invariant = member.isVar || member.hasModifier(KtTokens.LATEINIT_KEYWORD)
                walkVariance(member.typeReference, if (invariant) VPos.INV else VPos.OUT, scoped, resolver, out)
            }
            else -> {}
        }
        return out.isNotEmpty()
    }

    /** The implicit type of a member initialized by `f<A>()`, a call of a project function `fun <T> f(): T` with an
     *  explicit type argument: that written argument, whose type the member then has. Null for anything else. */
    private fun implicitTypeOfGenericCall(e: KtExpression?, resolver: KotlinResolver): KtTypeReference? {
        val call = unwrapParen(e ?: return null) as? KtCallExpression ?: return null
        val args = call.typeArguments
        if (args.isEmpty()) return null
        val fn = (resolver.calleeFunctionOf(call)?.takeIf { it.origin.fromSource }?.declaration() as? KotlinDomNode)?.psi as? KtNamedFunction ?: return null
        if (fn.typeParameters.size != args.size) return null
        val ret = fn.typeReference?.typeElement as? KtUserType ?: return null
        if (ret.qualifier != null || ret.typeArgumentList != null) return null
        val idx = fn.typeParameters.indexOfFirst { it.name == ret.referencedName }
        if (idx < 0) return null
        return args[idx].takeIf { it.projectionKind == KtProjectionKind.NONE }?.typeReference
    }

    /** The bounds written for [owner]'s type parameters, inline (`<X : B>`) and in its `where` clause. */
    private fun typeParameterBounds(owner: KtTypeParameterListOwner): List<KtTypeReference> {
        val out = ArrayList<KtTypeReference>()
        owner.typeParameters.forEach { tp -> tp.extendsBound?.let { out += it } }
        owner.typeConstraints.forEach { c -> c.boundTypeReference?.let { out += it } }
        return out
    }

    /** [params] minus any name shadowed by [member]'s own type parameters (a member `fun <T> f()` shadows the
     *  class's `T` within it, so that name is unconstrained there). */
    private fun shadowedRemoved(params: Map<String, Variance>, member: KtDeclaration): Map<String, Variance> {
        val own = (member as? KtTypeParameterListOwner)?.typeParameters?.mapNotNull { it.name }?.toSet().orEmpty()
        return if (own.isEmpty()) params else params.filterKeys { it !in own }
    }

    /** Walk a member type reference at variance [pos], recording any variant-parameter occurrence in a wrong
     *  position. `@UnsafeVariance` and an UNKNOWN position short-circuit the walk. */
    private fun walkVariance(typeRef: KtTypeReference?, pos: VPos, params: Map<String, Variance>, resolver: KotlinResolver, out: MutableList<Diagnostic>) {
        if (typeRef == null || pos == VPos.UNKNOWN) return
        if (typeRef.annotationEntries.any { it.shortName?.asString() == "UnsafeVariance" }) return
        walkVarianceElement(typeRef.typeElement, pos, params, resolver, out)
    }

    private fun walkVarianceElement(el: KtTypeElement?, pos: VPos, params: Map<String, Variance>, resolver: KotlinResolver, out: MutableList<Diagnostic>) {
        when (el) {
            null -> {}
            is KtNullableType -> walkVarianceElement(el.innerType, pos, params, resolver, out)
            is KtFunctionType -> {
                walkVariance(el.receiverTypeReference, pos.flip(), params, resolver, out) // receiver consumed → in
                el.parameters.forEach { walkVariance(it.typeReference, pos.flip(), params, resolver, out) } // params → in
                walkVariance(el.returnTypeReference, pos, params, resolver, out) // return → out
            }
            is KtUserType -> {
                val name = el.referenceExpression?.getReferencedName()
                if (el.qualifier == null && name != null && params.containsKey(name)) {
                    recordVarianceUse(el, name, params.getValue(name), pos, out) // a direct occurrence of the param
                    return
                }
                val args = el.typeArgumentList?.arguments ?: return
                if (args.isEmpty()) return
                // A type alias of this file is read through its expansion, as K2 checks the fully expanded type.
                if (el.qualifier == null && name != null) sameFileTypeAlias(el, name, args.size)?.let { alias ->
                    walkAliasVariance(el, alias, pos, params, resolver, out)
                    return
                }
                val declared = name?.let { declaredVarianceOf(el, it, resolver) } // null → classifier variance unknown
                args.forEachIndexed { i, proj ->
                    val slotPos = when (proj.projectionKind) {
                        KtProjectionKind.STAR -> return@forEachIndexed // T does not occur under a star projection
                        KtProjectionKind.OUT -> composeVariance(pos, "out")
                        KtProjectionKind.IN -> composeVariance(pos, "in")
                        KtProjectionKind.NONE -> if (declared == null) VPos.UNKNOWN else composeVariance(pos, declared.getOrNull(i))
                    }
                    walkVariance(proj.typeReference, slotPos, params, resolver, out)
                }
            }
            else -> {}
        }
    }

    /** The top-level type alias of [el]'s file named [name] with [arity] type parameters, when the name means it
     *  (no class of the file shares it). */
    private fun sameFileTypeAlias(el: KtUserType, name: String, arity: Int): KtTypeAlias? {
        val file = el.containingFile as? KtFile ?: return null
        var alias: KtTypeAlias? = null
        for (d in file.declarations) {
            if (d is KtClassOrObject && d.name == name) return null
            if (d is KtTypeAlias && d.name == name) alias = d
        }
        return alias?.takeIf { it.typeParameters.size == arity }
    }

    /**
     * The variance walk over a use of the type alias [alias] at [pos] (`A<S>` with `typealias A<T> = Inv<T>`), the
     * way FirClassVarianceChecker walks the fully expanded type: each argument of the expanded class type sits at
     * that class's slot variance, and a conflict there is TYPE_VARIANCE_CONFLICT_IN_EXPANDED_TYPE, reported on the
     * use's argument of the same index (K2 pairs the expansion's arguments with the written ones by position).
     * Deeper in the expansion a conflict is the plain TYPE_VARIANCE_CONFLICT_ERROR. Aliases of aliases are
     * followed when they pass their parameters on unchanged; anything else backs off.
     */
    private fun walkAliasVariance(
        use: KtUserType, alias: KtTypeAlias, pos: VPos, params: Map<String, Variance>, resolver: KotlinResolver, out: MutableList<Diagnostic>,
    ) {
        if (use.typeArguments.any { it.projectionKind != KtProjectionKind.NONE }) return
        var env = HashMap<String, KtTypeReference>()
        for ((i, p) in alias.typeParameters.withIndex()) env[p.name ?: return] = use.typeArguments[i].typeReference ?: return
        var rhs = alias.typeReference?.typeElement as? KtUserType ?: return
        var depth = 0
        // Through an alias of an alias whose arguments are the outer alias's own parameters.
        while (true) {
            val n = rhs.referenceExpression?.getReferencedName() ?: return
            if (rhs.qualifier != null || n in env) break
            val next = sameFileTypeAlias(rhs, n, rhs.typeArguments.size) ?: break
            if (++depth > 4) return
            val nextEnv = HashMap<String, KtTypeReference>()
            for ((i, p) in next.typeParameters.withIndex()) {
                val argRef = rhs.typeArguments[i].takeIf { it.projectionKind == KtProjectionKind.NONE }?.typeReference ?: return
                val argName = (argRef.typeElement as? KtUserType)?.takeIf { it.qualifier == null && it.typeArgumentList == null }?.referencedName
                nextEnv[p.name ?: return] = env[argName] ?: return
            }
            env = nextEnv
            rhs = next.typeReference?.typeElement as? KtUserType ?: return
        }
        val name = rhs.referenceExpression?.getReferencedName() ?: return
        val declared = declaredVarianceOf(rhs, name, resolver) ?: return
        rhs.typeArguments.forEachIndexed { j, proj ->
            val slotPos = when (proj.projectionKind) {
                KtProjectionKind.STAR -> return@forEachIndexed
                KtProjectionKind.OUT -> composeVariance(pos, "out")
                KtProjectionKind.IN -> composeVariance(pos, "in")
                KtProjectionKind.NONE -> composeVariance(pos, declared.getOrNull(j))
            }
            val source = use.typeArguments.getOrNull(j)?.typeReference ?: use
            walkExpandedArgument(proj.typeReference?.typeElement, slotPos, env, source, inAbbreviation = true, params, resolver, out, 0)
        }
    }

    /** One argument of an expanded alias: a parameter of the alias stands for the written argument it was given. */
    private fun walkExpandedArgument(
        el: KtTypeElement?, pos: VPos, env: Map<String, KtTypeReference>, source: KtElement, inAbbreviation: Boolean,
        params: Map<String, Variance>, resolver: KotlinResolver, out: MutableList<Diagnostic>, depth: Int,
    ) {
        if (pos == VPos.UNKNOWN || depth > 6) return
        var t = el
        while (t is KtNullableType) t = t.innerType
        val user = t as? KtUserType ?: return
        val name = user.referenceExpression?.getReferencedName() ?: return
        if (user.qualifier == null && user.typeArgumentList == null) {
            val written = env[name] ?: return
            val w = written.typeElement as? KtUserType
            val wName = w?.referencedName
            if (w != null && w.qualifier == null && w.typeArgumentList == null && wName != null && params.containsKey(wName)) {
                recordVarianceConflict(source, wName, params.getValue(wName), pos, out,
                    if (inAbbreviation) KotlinDiagnosticCodes.TYPE_VARIANCE_CONFLICT_IN_EXPANDED_TYPE else KotlinDiagnosticCodes.VARIANCE_CONFLICT)
            } else {
                walkVariance(written, pos, params, resolver, out)
            }
            return
        }
        if (user.qualifier != null) return
        val declared = declaredVarianceOf(user, name, resolver) ?: return
        user.typeArguments.forEachIndexed { k, proj ->
            val slotPos = when (proj.projectionKind) {
                KtProjectionKind.STAR -> return@forEachIndexed
                KtProjectionKind.OUT -> composeVariance(pos, "out")
                KtProjectionKind.IN -> composeVariance(pos, "in")
                KtProjectionKind.NONE -> composeVariance(pos, declared.getOrNull(k))
            }
            walkExpandedArgument(proj.typeReference?.typeElement, slotPos, env, source, inAbbreviation = false, params, resolver, out, depth + 1)
        }
    }

    private fun recordVarianceConflict(at: KtElement, name: String, declared: Variance, pos: VPos, out: MutableList<Diagnostic>, code: String) {
        val conflict = when (declared) {
            Variance.OUT_VARIANCE -> pos == VPos.IN || pos == VPos.INV
            Variance.IN_VARIANCE -> pos == VPos.OUT || pos == VPos.INV
            else -> false
        }
        if (!conflict) return
        val declStr = if (declared == Variance.OUT_VARIANCE) "out" else "in"
        val occStr = when (pos) { VPos.OUT -> "out"; VPos.IN -> "in"; else -> "invariant" }
        val r = at.textRange
        out += Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Type parameter '$name' is declared as '$declStr' but occurs in '$occStr' position", code,
        )
    }

    private fun recordVarianceUse(el: KtUserType, name: String, declared: Variance, pos: VPos, out: MutableList<Diagnostic>) {
        val conflict = when (declared) {
            Variance.OUT_VARIANCE -> pos == VPos.IN || pos == VPos.INV
            Variance.IN_VARIANCE -> pos == VPos.OUT || pos == VPos.INV
            else -> false
        }
        if (!conflict) return
        val declStr = if (declared == Variance.OUT_VARIANCE) "out" else "in"
        val occStr = when (pos) { VPos.OUT -> "out"; VPos.IN -> "in"; else -> "invariant" }
        val r = (el.referenceExpression ?: el).textRange
        out += Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Type parameter '$name' is declared as '$declStr' but occurs in '$occStr' position",
            KotlinDiagnosticCodes.VARIANCE_CONFLICT,
        )
    }

    /** The declaration-site variance of the classifier named [name] in [userType] (`"out"`/`"in"`/`""` per
     *  parameter), or null when unknown (a type-parameter name, an unresolvable name, or a classpath binary) so
     *  the caller backs off. Builtins first, then the source model. */
    internal fun declaredVarianceOf(userType: KtUserType, name: String, resolver: KotlinResolver): List<String>? {
        if (resolver.isTypeParameterInScope(name, userType.textRange.startOffset)) return null
        val fqn = service.resolveTypeName(name, resolver.fileContext) ?: return null
        BUILTIN_TYPE_VARIANCE[fqn]?.let { return it }
        return service.classTypeParameterVariance(fqn).ifEmpty { null }
    }

    /**
     * Use-site projection misuse: a projection conflicting with the type parameter's declaration-site variance
     * (Kotlin's CONFLICTING_PROJECTION, an error — `List<in String>`, `Comparable<out T>`), or one matching it
     * and thus redundant (REDUNDANT_PROJECTION, a warning — `List<out String>`). Per type-argument on a simple
     * user type whose classifier's variance is known ([declaredVarianceOf]); an invariant slot (where a
     * projection IS meaningful, `Array<out Any>`), an unknown classifier, a star/plain argument, or an arity gap
     * backs off.
     */
    private fun useSiteProjectionMisuse(userType: KtUserType, resolver: KotlinResolver): List<Diagnostic> {
        if (userType.parent is KtUserType) return emptyList() // a qualifier segment
        val args = userType.typeArgumentList?.arguments ?: return emptyList()
        if (args.isEmpty()) return emptyList()
        val name = userType.referenceExpression?.getReferencedName()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val declared = declaredVarianceOf(userType, name, resolver) ?: return emptyList()
        val out = ArrayList<Diagnostic>()
        args.forEachIndexed { i, proj ->
            val use = when (proj.projectionKind) {
                KtProjectionKind.IN -> "in"
                KtProjectionKind.OUT -> "out"
                else -> return@forEachIndexed // NONE / STAR: nothing to check
            }
            val decl = declared.getOrNull(i)?.takeIf { it.isNotBlank() } ?: return@forEachIndexed // invariant/unknown slot
            val r = proj.textRange
            if (decl == use) {
                out += Diagnostic(
                    TextRange(r.startOffset, r.endOffset), Severity.WARNING,
                    "Projection is redundant: the corresponding type parameter of '$name' is already declared as '$decl'",
                    KotlinDiagnosticCodes.REDUNDANT_PROJECTION,
                )
            } else {
                out += Diagnostic(
                    TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                    "Projection '$use' conflicts with the variance '$decl' of the corresponding type parameter of '$name'",
                    KotlinDiagnosticCodes.CONFLICTING_PROJECTION,
                )
            }
        }
        return out
    }

    private fun unresolvedTypeReference(userType: KtUserType, resolver: KotlinResolver, localAliases: Set<String>): Diagnostic? {
        // A qualified type (`java.util.Locale`, `Outer.Inner`) or a qualifier SEGMENT of one (the `gen` in
        // `gen.Txt`) — left alone; only a standalone simple name is checked.
        if (userType.qualifier != null || userType.parent is KtUserType) return null
        // Annotation type references (`@Foo`) ARE checked here — an unknown/unimported annotation is as much an
        // error as any unresolved type. They resolve through the same paths below (import / same-package /
        // builtin / star-import / `resolveTypeName`), so a real annotation (`@Composable`, `@Deprecated`, a
        // same-package annotation class) never false-positives, while `@Undefined` is flagged.
        val ref = userType.referenceExpression ?: return null
        val name = ref.getReferencedName()
        if (name.isEmpty()) return null
        // `_` asks inference for a CALL's type argument (`f<_, String>(1, "a")`); anywhere else, or backticked,
        // it names nothing.
        if (name == "_" && !ref.text.startsWith("`") && isCallTypeArgument(userType)) return null
        val ctx = resolver.fileContext
        // Explicitly imported → trust it, unless the import names another file's private declaration.
        if (ctx.imports.any { !it.isStar && it.simpleName == name && !resolver.privateInAnotherFile(it.fqn) }) return null
        // The compiler makes up `kotlin.coroutines.SuspendFunctionN` and `kotlin.reflect.KFunctionN` (and the
        // `KSuspendFunctionN` family) like `kotlin.FunctionN`, so no jar holds them; they resolve wherever their
        // package is star-imported.
        SYNTHETIC_FUNCTION_FAMILIES.firstOrNull { (pkg, re) -> re.matches(name) && ctx.imports.any { it.isStar && it.packageName == pkg } }
            ?.let { return null }
        if (name in localAliases || service.isProjectTypeAlias(name)) return null // a typealias, not a class
        // A class's own header (supertypes, type-parameter bounds) does not see the class's nested classifiers.
        val enclosing = headerAwareEnclosingClassFqn(userType)
        if (service.isNestedTypeAliasInScope(name, enclosing)) return null
        val off = userType.textRange.startOffset
        // An outer class's type parameter is shut out of a nested class, object or companion between them.
        if (resolver.isTypeParameterInScope(name, off) && typeParameterVisible(name, userType) != false) return null
        if (resolver.localTypesInScope(off).containsKey(name)) return null // a local `class Foo` / `object O` in scope
        // In scope (imported / same-package / default / builtin / star-imported) → resolves; don't flag. A
        // DIFFERENT-package project type needs an import too (resolveTypeName resolves a project SOURCE type bare
        // only when same-package), so an unimported same-module type is flagged (with an "Import" quick-fix). The
        // ENCLOSING class is passed so a member/return typed as a NESTED class of it (`pending: Plan?` inside
        // `class Game { private class Plan }`) resolves by simple name instead of being falsely flagged.
        val resolved = service.resolveTypeName(name, ctx, enclosing)
        if (resolved != null && service.isKnownType(resolved) && !resolver.privateInAnotherFile(resolved) &&
            !resolver.aliasedAway(resolved)
        ) return null
        // `Function1<Int, Unit>` is the default-imported `kotlin.Function1`, which is synthetic (the compiler
        // makes the FunctionN family up) and so never a known type the lookup above can find.
        if (TypeRendering.isFunctionType("kotlin.$name") && !name.startsWith("Suspend")) return null
        if (namesPrivateInAnotherFile(name, resolver)) return privateInAnotherFileDiagnostic(ref, name)
        val r = ref.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Unresolved reference: $name", KotlinDiagnosticCodes.UNRESOLVED)
    }

    private fun inImportOrPackage(expr: KtElement): Boolean =
        hasAncestor(expr) { it is KtImportDirective || it is KtPackageDirective }

    /** Whether the source class [ownerFqn] declares an `inner typealias` [name]: only an inner one is reached through
     *  an instance (`c.P(1, 1)`); a plain nested alias through an instance is unresolved. */
    private fun innerTypeAliasOf(ownerFqn: String, name: String): Boolean {
        val cls = (service.sourceClass(ownerFqn)?.node as? dev.ide.lang.kotlin.parse.KotlinDomNode)?.psi as? KtClassOrObject ?: return false
        return cls.declarations.any { it is dev.ide.kotlin.syntax.psi.KtTypeAlias && it.name == name && it.hasModifier(KtTokens.INNER_KEYWORD) }
    }

    private fun unresolvedMember(expr: KtNameReferenceExpression, resolver: KotlinResolver): Diagnostic? {
        val parent = expr.parent
        // `recv.name` (property) or `recv.name(...)` (call — expr is the callee under the selector call).
        val receiver = when {
            parent is KtQualifiedExpression && parent.selectorExpression === expr -> parent.receiverExpression
            parent is KtCallExpression && parent.calleeExpression === expr ->
                (parent.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression === parent }?.receiverExpression
            // `Type::member` / `value::member`: the member is looked up on the receiver the same way.
            parent is KtCallableReferenceExpression && parent.callableReference === expr -> parent.receiverExpression
            else -> null
        } ?: return null
        val inferred = resolver.inferType(receiver) ?: return null // unknown receiver → don't flag
        // A bare type-parameter receiver declared in scope (`t.member` where `t: T`, `<T : Bound>`) validates
        // against the parameter's upper bound — whether or not the inferred `T` is metadata/source-MARKED (a
        // class field's `T` is marked, a function parameter's isn't; both must resolve). `receiverForMembers`
        // returns the bound (in-scope + bounded), null (in-scope but unbounded → can't enumerate → back off),
        // or `inferred` unchanged (not a scope type parameter). Run FIRST so the marked-T back-off below only
        // catches a LEAKED `T` (a stdlib/library generic inference left unbound, not declared here): its
        // universal `T`-receiver extensions (`let`/`run`/…) would falsely "resolve" everything, so back off.
        // A member extension declared on that very type parameter by an enclosing class (`abstract fun T.foo()`
        // in `class A<T : Any>`, called as `x.foo()` on an `x: T`): looked up before the receiver is widened to
        // the parameter's bound, which no longer names it.
        if ((inferred.isTypeParameter || ('.' !in inferred.qualifiedName && resolver.isTypeParameterInScope(inferred.qualifiedName, receiver.textRange.startOffset))) &&
            resolver.scopeMemberExtensions(expr.textRange.startOffset, inferred, expr.getReferencedName(), exactName = true)
                .any { it.name == expr.getReferencedName() }
        ) return null
        val recvType = resolver.receiverForMembers(inferred, receiver.textRange.startOffset) ?: return null
        if (recvType.isTypeParameter) return null
        // A `Nothing` receiver (`todo().bar(1)`) is never evaluated: the call is dead code, and K2 resolves it
        // against `Nothing`, which takes any member.
        if (recvType.qualifiedName == "kotlin.Nothing") return null
        val name = expr.getReferencedName()
        if (name.isEmpty()) return null // an incomplete `recv.` — not a real member reference (and avoids a full scan)
        // An ALIASED import (`import other.baz as bazbaz`) names the extension by a name no lookup can find.
        if (resolver.fileContext.imports.any { it.alias == name }) return null
        // A callable reference may name a classifier the receiver's scope reaches in ways a member lookup does
        // not (`Foo::InnerAlias` through a typealias of an inner class): left to the compiler.
        if (parent is KtCallableReferenceExpression &&
            (service.isProjectTypeAlias(name) || service.resolveTypeName(name, resolver.fileContext, null)?.let { service.isKnownType(it) } == true)
        ) return null
        // An inner class declared in a SUPERTYPE is reached through the subclass's instance too (`b::InnerInA`).
        if (name.firstOrNull()?.isUpperCase() == true && supertypeDeclaresClassifier(recvType.qualifiedName, name)) return null
        // `Owner.Nested` — a nested type/object reached through a member selector (Compose's `Icons.Filled`,
        // `Icons.AutoMirrored`, `Icons.AutoMirrored.Filled`): a classifier, not an instance member, so it never
        // appears in membersOf. Probe the candidate nested FQN (mirrors KotlinResolver.nestedType) so a chain
        // bottoming out at an icon extension property (`Icons.AutoMirrored.Filled.List`) isn't falsely flagged.
        // Except through a VALUE (`p.Nested()` with `p: Outer`): a nested class, object or enum is reached
        // through its outer class's name only; only an `inner` class is reached through an instance.
        if (name.isNotEmpty() && service.isKnownType("${recvType.qualifiedName}.$name") &&
            !nestedClassThroughValue(receiver, "${recvType.qualifiedName}.$name", resolver)
        ) return null
        // `Outer.TA` / `Outer.TA()`: a typealias nested in the receiver type, when the receiver names that class
        // itself. Through an alias (`C.Self.Nested` with `typealias Self = C`) nothing nested is reachable.
        resolver.typeDenotationFqn(receiver)?.let { owner ->
            val written = (unwrapParen(receiver) as? KtNameReferenceExpression)?.getReferencedName()
                ?: (unwrapParen(receiver) as? KtQualifiedExpression)?.selectorExpression?.text
            if (written == owner.substringAfterLast('.') && service.isProjectTypeAliasFqn("$owner.$name")) return null
        }
        // A static enum-constant access (`SomeEnum.A`): the entry resolves on the enum type, but enum entries
        // aren't instance members so membersNamed misses them. Resolve via the TYPE DENOTATION (not the
        // inferred [recvType], which can be a value shadowing the type — e.g. an enum `E` shadowed by the
        // top-level `kotlin.math.E`, whose type is Double) so it isn't false-flagged.
        resolver.typeDenotationFqn(receiver)?.let { if (name in resolver.enumConstantNames(it)) return null }
        // `super.member` (e.g. `super.onCreate(...)`): a SOURCE supertype's members are fully enumerable, but a
        // binary/framework supertype (`ComponentActivity`) reaches inherited members through boot-classpath
        // ancestors (`android.app.Activity`) the symbol reader may not have read — its chain enumeration is
        // best-effort, so don't risk a false "unresolved" on a valid override call.
        // The one binary supertype that IS known in full is the implicit `Any` of a class that names none.
        val implicitAny = recvType.qualifiedName == "kotlin.Any" &&
            receiver.getStrictParentOfType<KtClassOrObject>()?.superTypeListEntries?.isEmpty() == true
        if (unwrapParen(receiver) is KtSuperExpression && service.sourceClass(recvType.qualifiedName) == null && !implicitAny) return null
        // A member-extension in scope (`fun Map<…>.printMap()` declared in this class, `Modifier.weight` inside a
        // `Row { }`) resolves on a matching receiver WITHOUT an import — its dispatch receiver is an implicit
        // `this` here — so it must not be flagged unresolved (the import gate below applies only to top-level
        // extensions). Checked first since these never need an import.
        if (resolver.scopeMemberExtensions(expr.textRange.startOffset, recvType, name).any { it.name == name && !hiddenFromUse(it, expr) }) return null
        // `s.f()` invoking a parameter/local/property of extension function type (`f: String.() -> Int`) with `s`
        // as its receiver: `f` is a value in scope, not a member of `s`'s type.
        if (parent is KtCallExpression && resolver.receiverValueInvokeTargets(parent, name, recvType).isNotEmpty()) return null
        // Does the receiver have a member named `name`? Push the NAME into the lookup so only same-named
        // members/extensions are materialized + receiver-bound — not the type's whole extension set (the
        // `kotlin.Any` bucket alone is thousands on a Compose classpath). A `Type.member` reference (`Color.Red`)
        // also sees the type's companion-object members/statics, which instance membersNamed doesn't list.
        // A JVM type named by its Java FQN (`java.lang.String.valueOf`, `java.lang.Integer.parseInt`) reaches its
        // statics through the Java spelling only — the mapped Kotlin classifier's API omits them, so
        // `membersNamedForCheck` misses them. Mirror the completion gate (spelled as the FQN, a type receiver) so
        // a bare `String.valueOf` stays flagged (Kotlin reports it) while the explicit FQN resolves.
        val typeStatics = resolver.mappedJavaStatics(receiver, recvType, name)
        // A typealias the receiver's class declares (`c.P(1, 1)` with `inner typealias P = Pair<T, T>` in `C`).
        if (name.firstOrNull()?.isUpperCase() == true && innerTypeAliasOf(recvType.qualifiedName, name)) return null
        // An intersection (`B & A` after a smart cast) has the members of every component.
        if (recvType.intersection.any { c -> service.membersNamedForCheck(c.qualifiedName, c.typeArguments, name).any { it.name == name } }) return null
        // A HIDDEN-deprecated declaration is invisible to resolution ([hiddenFromUse]).
        val matching = (service.membersNamedForCheck(recvType.qualifiedName, recvType.typeArguments, name) +
            (if (resolver.isTypeReceiver(receiver)) service.companionMembersFor(recvType.qualifiedName, name).filter { it.name == name } else emptyList()) +
            typeStatics).filterNot { it.name == name && hiddenFromUse(it, expr) }
        // An extension declared ON THE COMPANION, reached through the class name: `String.CASE_INSENSITIVE_ORDER`
        // is `val String.Companion.CASE_INSENSITIVE_ORDER`, and `fun Foo.Companion.create()` is the usual way
        // to add a factory to a class one does not own. The companion is a classifier of its own, so neither
        // the class's members nor the companion's own list it. A built-in's companion has no shape to ask for
        // its name, and is always called `Companion`.
        if (resolver.isTypeReceiver(receiver)) {
            val companion = service.companionObjectFqn(recvType.qualifiedName)
                ?: "${recvType.qualifiedName}.Companion".takeIf { recvType.qualifiedName.startsWith("kotlin.") }
            if (companion != null && service.extensionsFor(companion, emptyList(), name, exactName = true)
                    .any { it.name == name && extensionInScope(it, resolver.fileContext) }
            ) return null
        }
        if (matching.isNotEmpty()) {
            // A plain member resolves outright. An EXTENSION resolves only when it is actually in scope —
            // imported, same-package, or default-imported — so an unimported `16.dp` / `14.sp` (the extension is
            // on the classpath but not brought in) stays unresolved, as Kotlin reports.
            val ctx = resolver.fileContext
            if (matching.any { !it.isExtension || extensionInScope(it, ctx) }) return null
        }
        // No same-named member. Flag ONLY if the receiver type is actually enumerable — an unknown type (which
        // membersNamed can't see into) must not yield a false "unresolved" (the old `membersOf(…)` returned an
        // empty set for an unknown type and was skipped; `isKnownType` is that same guard without enumerating).
        if (!service.isKnownType(recvType.qualifiedName)) return null
        // A type parameter with several bounds (`where T : CharSequence, T : Comparable<T>`) has the members
        // of ALL of them; [recvType] is only the first.
        if (inferred.qualifiedName != recvType.qualifiedName) {
            val ctx = resolver.fileContext
            val elsewhere = resolver.typeParameterUpperBounds(inferred.qualifiedName, receiver.textRange.startOffset).any { b ->
                b.qualifiedName != recvType.qualifiedName &&
                    service.membersNamedForCheck(b.qualifiedName, b.typeArguments, name).any { !it.isExtension || extensionInScope(it, ctx) }
            }
            if (elsewhere) return null
        }
        // A smart cast can leave a value with several types at once (`x !is A -> {}` then `is B -> x.foo()`
        // makes `x` an `A & B`); the inferred type is only one of them, so ask the flow for the rest.
        (unwrapParen(receiver) as? KtNameReferenceExpression)?.let { ref ->
            val ctx = resolver.fileContext
            if (resolver.flowProvenTypes(ref, deep = true).any { t ->
                    service.membersNamedForCheck(t.qualifiedName, t.typeArguments, name).any { !it.isExtension || extensionInScope(it, ctx) }
                }
            ) return null
        }
        val r = expr.textRange
        // Refine a would-be "unresolved" into the precise INVISIBLE_REFERENCE when the ONLY declaration of this
        // name on the (library) receiver is `internal` — inaccessible across the module boundary, not missing.
        service.invisibleInternalMemberOwner(recvType.qualifiedName, name)?.let { owner ->
            return Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "Cannot access '$name': it is internal in '${owner.substringAfterLast('.')}'",
                KotlinDiagnosticCodes.INVISIBLE_REFERENCE,
            )
        }
        val message = "Unresolved reference: $name" + (javaApiMissingFromAndroid(recvType.qualifiedName, name)?.let { ". $it" } ?: "")
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, message, KotlinDiagnosticCodes.UNRESOLVED)
    }

    /** [JavaApiMissingOnAndroid.explain] for [name] on [ownerFqn], with what to write in Kotlin when known. */
    private fun javaApiMissingFromAndroid(ownerFqn: String, name: String): String? {
        val why = JavaApiMissingOnAndroid.explain(apiContext(), ownerFqn, name) ?: return null
        return why + javaApiAlternative("$ownerFqn.$name")
    }

    /** " Use ..." for a Java API Android lacks: the Kotlin way when there is one, else the shared advice. */
    private fun javaApiAlternative(name: String): String =
        (JAVA_API_ALTERNATIVES[name] ?: JavaApiMissingOnAndroid.alternative(name))?.let { " $it" }.orEmpty()

    /**
     * Whether an extension [sym] is in scope at the use site. Kotlin resolves an extension only when it is
     * imported (explicitly or via a star/default import) or declared in the file's own package, so a
     * classpath extension that was never imported (`16.dp` without `import androidx.compose.ui.unit.dp`) does
     * NOT resolve. No package info → don't guess a rejection (treat as in scope). Mirrors the interpreter's
     * `KotlinTreeResolver.extensionInScope`.
     */
    internal fun extensionInScope(sym: KotlinSymbol, ctx: FileContext): Boolean {
        val pkg = sym.packageName ?: sym.declaringClassFqn?.substringBeforeLast('.', "")?.ifEmpty { null } ?: return true
        if (pkg == ctx.packageName || DefaultImports.isDefaultImported(pkg)) return true
        return ctx.imports.any { imp -> if (imp.isStar) imp.packageName == pkg else imp.fqn == "$pkg.${sym.name}" }
    }

    /**
     * A named argument (`foo(bar = 1)`) whose name matches no parameter of any function/constructor the call
     * could resolve to — a typo like `Text(colour = …)`. Conservative to avoid false positives over the
     * parse-only model: it backs off entirely when the target is uncertain — a member call whose receiver
     * can't be typed, a callee that resolves to nothing, or any plausible target whose parameter names were
     * stripped (Java bytecode surfaces `p0`/`p1`, so a name can't be validated). A genuinely zero-parameter
     * target contributes no names but doesn't suppress the check. A name is flagged only when it definitely
     * belongs to no candidate overload.
     */
    private fun unknownNamedArguments(call: KtCallExpression, resolver: KotlinResolver): List<Diagnostic> {
        val named = call.valueArguments.mapNotNull { it.getArgumentName() }
        if (named.isEmpty()) return emptyList()
        // A member call we can't type → the target is unknown; don't risk a false positive.
        val parent = call.parent
        if (parent is KtQualifiedExpression && parent.selectorExpression === call &&
            resolver.inferType(parent.receiverExpression) == null
        ) return emptyList()
        val targets = resolver.callTargets(call)
        if (targets.isEmpty()) return emptyList()
        // A target whose parameter NAMES are unavailable (count mismatch / synthetic / blank) makes the check
        // unsound: the actually-resolved overload's names may be unknowable. Skip the whole call then.
        if (targets.any { t ->
                t.paramTypes.isNotEmpty() &&
                    (t.paramNames.size != t.paramTypes.size || t.paramNames.any { it.isEmpty() || isSyntheticParamName(it) })
            }
        ) return emptyList()
        val known = targets.flatMapTo(HashSet()) { it.paramNames.filter { n -> n.isNotEmpty() } }
        // `Case2(a = x)` where `Case2`'s companion declares `operator fun invoke(a: A)`: the call may bind to
        // that invoke, so its parameter names count too.
        (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
            ?.let { resolver.constructorTypeFqn(it, call.textRange.startOffset) }
            ?.let { fqn -> service.companionMembersFor(fqn, "invoke").forEach { inv -> known += inv.paramNames } }
        return named.mapNotNull { argName ->
            val id = argName.asName?.identifier ?: return@mapNotNull null
            if (id in known) return@mapNotNull null
            val ref = (argName as? KtValueArgumentName)?.referenceExpression ?: return@mapNotNull null
            val r = ref.textRange
            Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, "Cannot find a parameter with this name: $id", KotlinDiagnosticCodes.NAMED_ARGUMENT)
        }
    }

    /** ASM surfaces stripped Java parameters as `p0`, `p1`, … — useless as named arguments and not validatable. */
    private fun isSyntheticParamName(n: String): Boolean = n.length >= 2 && n[0] == 'p' && n.drop(1).all { it.isDigit() }

    /**
     * A call to a `@Composable` function from a non-`@Composable` context — Compose's calling-convention error
     * (the compiler's `COMPOSABLE_INVOCATION`: "@Composable invocations can only happen from the context of a
     * @Composable function"). Conservative: it fires only when the callee is confidently `@Composable` AND the
     * surrounding context is confidently non-composable. An unknown lambda context (the parse-only model can't
     * resolve the enclosing call/expected type) backs off, so this never false-positives. Inline lambdas
     * (`repeat`/`with`/`forEach`) are transparent — a composable call inside one within a composable scope is fine.
     */
    private fun composableInvocation(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        // The error fires only when a @Composable callee is invoked from a NON_COMPOSABLE context, so check the
        // context FIRST: it's a cheap ancestor walk (the @Composable test is syntactic), whereas resolving the
        // callee is overload resolution against scope + classpath. In a real Compose UI file most calls sit in a
        // @Composable function/lambda, so this skips the expensive callee resolution for the vast majority.
        if (resolver.composableContextAt(call.textRange.startOffset) != ComposableContext.NON_COMPOSABLE) return null
        val callee = resolver.calleeFunctionOf(call) ?: return null
        if (!callee.isComposable) return null // a non-composable call from a plain context → nothing to flag
        val anchor = call.calleeExpression ?: call
        val r = anchor.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "@Composable invocation can only happen from the context of a @Composable function",
            KotlinDiagnosticCodes.COMPOSABLE_INVOCATION,
        )
    }

    /**
     * A call to a `suspend` function from a non-suspend context, Kotlin's coroutine calling-convention error
     * ("Suspend function … should be called only from a coroutine or another suspend function"). Mirrors
     * [composableInvocation]: it fires only when the surrounding context is CONFIDENTLY non-suspend AND the
     * callee is confidently `suspend`. A [SuspendContext.UNKNOWN] context backs off, so this never false-positives
     * over the parse-only model, crucially on coroutine builders (`launch`/`withContext` are binary, and the
     * metadata path can't prove their lambda is a suspend slot, so [KotlinResolver.suspendContextAt] returns
     * UNKNOWN there rather than NON_SUSPEND). Inline lambdas (`repeat`/`coroutineScope`/`with`) are transparent.
     */
    private fun suspendInvocation(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        // Context first (a cheap ancestor walk), like composableInvocation, before the costlier callee resolution.
        if (resolver.suspendContextAt(call.textRange.startOffset) != SuspendContext.NON_SUSPEND) return null
        val callee = resolver.calleeFunctionOf(call) ?: return null
        if (!callee.isSuspend) return null
        val anchor = call.calleeExpression ?: call
        val r = anchor.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "Suspend function '${callee.name}' can only be called from a coroutine or another suspend function",
            KotlinDiagnosticCodes.SUSPEND_CONTEXT,
        )
    }

    /**
     * A call to a `@Deprecated` function / method / constructor — Kotlin's DEPRECATION warning. Fires only when
     * the callee resolves confidently to a symbol carrying `isDeprecated` (source `@Deprecated`, or Java
     * `ACC_DEPRECATED`); an unresolved/unknown callee backs off, so this never false-positives. Warning-level:
     * the deprecation LEVEL isn't tracked and the default (and vast majority) is WARNING. Property/type-reference
     * deprecation is a separate concern (a bare `@Deprecated` val read / type usage is not resolved here).
     */
    private fun deprecatedCall(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val callee = resolver.calleeFunctionOf(call) ?: return null
        if (!callee.isDeprecated) return null
        val anchor = call.calleeExpression ?: return null
        val r = anchor.textRange
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.WARNING,
            "'${callee.name}' is deprecated", KotlinDiagnosticCodes.DEPRECATION,
        )
    }

    /**
     * A call to an experimental API — a callee gated by one or more `@RequiresOptIn` markers (its own or its
     * declaring type's) — from a site that has NOT opted in. Kotlin's OPT_IN_USAGE (`@RequiresOptIn(level =
     * WARNING)`) / OPT_IN_USAGE_ERROR (level ERROR, the default). Conservative on both ends: a marker is only
     * recognized when [KotlinSymbolService.optInLevelOf] can decide it (unknown → no report), and opt-in
     * recognition errs toward "opted in" (a loose simple-name match of `@OptIn(M::class)` / a propagating `@M`),
     * so an actually-opted-in usage is never falsely flagged.
     */
    private fun optInCallUsage(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val callee = resolver.calleeFunctionOf(call) ?: return null
        // A top-level callee the file cannot see is not what the call binds to: `contract("x")` on a builder
        // with its own `contract` member must not be charged with `kotlin.contracts.contract`'s opt-in.
        if (callee.owner == null && !callee.isExtension && !resolver.topLevelInScope(callee, resolver.fileContext)) return null
        return reportOptInUsage(service.optInMarkersOf(callee), call.calleeExpression ?: call)
    }

    /** A reference to an experimental TYPE (`@ExperimentalFoo class Bar`) from a site that hasn't opted in. */
    private fun optInTypeUsage(userType: KtUserType, resolver: KotlinResolver): Diagnostic? {
        if (userType.qualifier != null || userType.parent is KtUserType) return null
        val ref = userType.referenceExpression ?: return null
        val name = ref.getReferencedName()
        if (name.isEmpty() || resolver.isTypeParameterInScope(name, userType.textRange.startOffset)) return null
        val fqn = service.resolveTypeName(name, resolver.fileContext) ?: return null
        return reportOptInUsage(service.optInMarkersOfType(fqn), ref)
    }

    /** Report the strongest unsatisfied [markers] at [anchor], or null when none apply / all are opted in. */
    private fun reportOptInUsage(markers: List<OptInMarker>, anchor: KtElement): Diagnostic? {
        if (markers.isEmpty()) return null
        val unsatisfied = markers.filterNot { optedIn(anchor, it.fqn.substringAfterLast('.')) }
        if (unsatisfied.isEmpty()) return null
        val error = unsatisfied.firstOrNull { it.level == OptInLevel.ERROR }
        val marker = error ?: unsatisfied.first()
        val simple = marker.fqn.substringAfterLast('.')
        val r = anchor.textRange
        val severity = if (error != null) Severity.ERROR else Severity.WARNING
        val code = if (error != null) KotlinDiagnosticCodes.OPT_IN_USAGE_ERROR else KotlinDiagnosticCodes.OPT_IN_USAGE
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), severity,
            "This declaration is experimental and its usage must be marked with '@OptIn($simple::class)' or '@$simple'",
            code,
        )
    }

    /** Whether the use at [useSite] is opted in to the marker [markerSimple] — an enclosing declaration (or the
     *  file) carries `@OptIn(marker::class)` / `@UseExperimental(...)`, or is itself annotated with the marker
     *  (propagation). Matched by SIMPLE name — deliberately loose so a genuine opt-in is never missed (a miss
     *  here would falsely flag opted-in code); the marker-existence side is what stays strict. */
    private fun optedIn(useSite: KtElement, markerSimple: String): Boolean {
        var node: KtElement? = useSite
        while (node != null) {
            when (node) {
                is KtFile ->
                    if (annotationsOptIn(node.fileAnnotationList?.annotationEntries.orEmpty() + node.annotationEntries, markerSimple)) return true
                is KtAnnotated ->
                    if (annotationsOptIn(node.annotationEntries, markerSimple)) return true
            }
            node = node.parent
        }
        return false
    }

    private fun annotationsOptIn(entries: List<KtAnnotationEntry>, markerSimple: String): Boolean {
        for (entry in entries) {
            val name = entry.shortName?.asString() ?: continue
            if (name == markerSimple) return true // a propagating `@Marker` on the enclosing declaration/file
            if (name == "OptIn" || name == "UseExperimental") {
                val hit = entry.valueArguments.any { va ->
                    val text = va.getArgumentExpression()?.text ?: return@any false
                    // Every `Marker::class` / `pkg.Marker::class` in the argument, so the named array form
                    // `@OptIn(markerClass = [A::class, B::class])` counts as well as a vararg list.
                    CLASS_LITERAL.findAll(text).any { it.groupValues[1].substringAfterLast('.') == markerSimple }
                }
                if (hit) return true
            }
        }
        return false
    }

    /**
     * A generic call whose type arguments can't be inferred — Kotlin's "Not enough information to infer type
     * variable T" (`val text by remember { mutableStateOf() }`: the inner `mutableStateOf()` has no argument to
     * pin `T`, no explicit type argument, and no expected type, so its result type is undetermined). The check
     * lives in [KotlinResolver.uninferableTypeParameters] (shared with the interpreter) and is conservative —
     * it reports a parameter only when nothing at the site could have inferred it.
     */
    private fun cannotInferType(call: KtCallExpression, resolver: KotlinResolver): Diagnostic? {
        val uninferable = resolver.uninferableTypeParameters(call)
        if (uninferable.isEmpty()) return null
        val anchor = call.calleeExpression ?: call
        val r = anchor.textRange
        val vars = uninferable.joinToString(", ")
        val msg = if (uninferable.size == 1) "Not enough information to infer type variable $vars"
        else "Not enough information to infer type variables $vars"
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, msg, KotlinDiagnosticCodes.CANNOT_INFER_TYPE)
    }

    /**
     * A `by`-delegated property whose delegate-accessor operator isn't in scope — Kotlin desugars `val x by d`
     * to `d.getValue(thisRef, prop)` (and a `var` write to `d.setValue(…)`), so the operator must be callable.
     * For Compose's `MutableState` it is an EXTENSION in `androidx.compose.runtime`: `val text by remember {
     * mutableStateOf(0) }` does not compile without `import androidx.compose.runtime.getValue`. The detection
     * lives in [KotlinResolver.missingDelegateOperators] (shared with the interpreter) and is conservative —
     * an unmodeled operator never flags, so it only fires when the operator exists on the classpath but isn't
     * brought into scope.
     */
    private fun delegateOperatorNotInScope(prop: KtProperty, resolver: KotlinResolver): Diagnostic? {
        val anchor = prop.delegateExpression ?: return null
        val r = anchor.textRange
        // A delegate whose type is a terminal type (Unit/Nothing) can never provide the operators — e.g.
        // `var x by remember { }`, whose empty lambda makes the delegate Unit. There's nothing to import, so
        // report it with a message about the type rather than the "import the extension" wording below.
        resolver.nonDelegatableType(prop)?.let { typeName ->
            val ops = if (prop.isVar) "getValue'/'setValue" else "getValue"
            return Diagnostic(
                TextRange(r.startOffset, r.endOffset), Severity.ERROR,
                "Type '$typeName' can't be used as a property delegate: it has no '$ops' operator",
                KotlinDiagnosticCodes.DELEGATE_OPERATOR,
            )
        }
        val missing = resolver.missingDelegateOperators(prop)
        if (missing.isEmpty()) return null
        val ops = missing.joinToString("' and '")
        return Diagnostic(
            TextRange(r.startOffset, r.endOffset), Severity.ERROR,
            "This delegate has no '$ops' operator in scope; import the delegate's '$ops' extension to use it",
            KotlinDiagnosticCodes.DELEGATE_OPERATOR,
        )
    }
}

/**
 * What to write IN KOTLIN in place of a Java API that Android lacks, where Kotlin has its own answer; the
 * advice that reads the same in either language is [JavaApiMissingOnAndroid.alternative].
 */
private val JAVA_API_ALTERNATIVES: Map<String, String> = mapOf(
    "java.nio.file.Files.writeString" to "Use 'path.writeText(text)' (kotlin.io.path) or 'Files.write(path, text.toByteArray())'.",
    "java.nio.file.Files.readString" to "Use 'path.readText()' (kotlin.io.path) or 'String(Files.readAllBytes(path))'.",
    "java.lang.StringBuilder.repeat" to "Use 'append(text.repeat(count))', or 'repeat(count) { append(text) }'.",
    "java.lang.Thread.ofPlatform" to "Use 'kotlin.concurrent.thread { }', or the 'Thread' constructor.",
    "java.time.Duration.isPositive" to "Use '!duration.isNegative && !duration.isZero'.",
)

/** Synthetic function-type families by the package that declares them, for [KotlinSemanticChecks]. */
private val SYNTHETIC_FUNCTION_FAMILIES = listOf(
    "kotlin.coroutines" to Regex("SuspendFunction\\d+"),
    "kotlin.reflect" to Regex("K(Suspend)?Function\\d+"),
)

/** Whether [userType] is a type argument written on a call (`f<_>(x)`), not in a declared type. */
private fun isCallTypeArgument(userType: KtUserType): Boolean {
    val list = (userType.parent as? dev.ide.kotlin.syntax.psi.KtTypeReference)?.parent?.parent
        as? dev.ide.kotlin.syntax.psi.KtTypeArgumentList ?: return false
    return list.parent is dev.ide.kotlin.syntax.psi.KtCallExpression
}

/** Whether [prop] has a backing field: an accessor left to its default uses one, and a written one does when
 *  its body names `field`. */
internal fun hasBackingField(prop: KtProperty): Boolean {
    fun usesField(acc: dev.ide.kotlin.syntax.psi.KtPropertyAccessor?): Boolean {
        val body = acc?.bodyExpression ?: return true
        // A setter parameter or a local named `field` hides the backing field (`set(field) { y = field }`).
        val params = generateSequence(acc.firstChild) { it.nextSibling }
            .filterIsInstance<dev.ide.kotlin.syntax.psi.KtParameterList>().flatMap { it.parameters }
        if (params.any { it.name == "field" }) return false
        var found = false
        var shadowed = false
        fun rec(e: KtElement) {
            if (found || shadowed) return
            if (e is KtProperty && e.name == "field") { shadowed = true; return }
            if (e is KtNameReferenceExpression && e.getReferencedName() == "field") {
                // `this.field` is a member called so, not the backing field.
                val parent = e.parent
                if (!(parent is KtQualifiedExpression && parent.selectorExpression === e)) { found = true; return }
            }
            if (e is KtClassOrObject || e is KtNamedFunction) return
            var c = e.firstChild
            while (c != null && !found) { rec(c); c = c.nextSibling }
        }
        rec(body)
        return found
    }
    return usesField(prop.getter) || (prop.isVar && usesField(prop.setter))
}

/** Subject types no set of `when` constants can cover: a `when` over one needs an `else` to be exhaustive. */
/** A `when` subject type whose subtypes no set of branches enumerates, mapped to the `is` types (written short
 *  or qualified) that cover it whole: itself and its supertypes. */
private val OPEN_SUBJECT_SUPERTYPES = mapOf(
    "kotlin.Any" to setOf("Any", "kotlin.Any"),
    "kotlin.CharSequence" to setOf("Any", "kotlin.Any", "CharSequence", "kotlin.CharSequence"),
)

private val NON_EXHAUSTIVE_SUBJECT_TYPES = setOf(
    "kotlin.String", "kotlin.Int", "kotlin.Long", "kotlin.Short", "kotlin.Byte", "kotlin.Char", "kotlin.Double",
    "kotlin.Float", "kotlin.UInt", "kotlin.ULong",
)

/** A class literal's class name in source text: `Marker` of `Marker::class`, `pkg.Marker` of `pkg.Marker::class`. */
private val CLASS_LITERAL = Regex("""([A-Za-z_][A-Za-z0-9_.]*)\s*::\s*class""")

/** Annotations every Kotlin/JVM/Compose project meets that may not be repeated on one element. */
private val NON_REPEATABLE_ANNOTATIONS = setOf(
    "Deprecated", "Suppress", "JvmStatic", "JvmField", "JvmName", "JvmOverloads", "JvmInline", "Volatile",
    "Transient", "Synchronized", "Throws", "Target", "Retention", "MustBeDocumented", "DslMarker",
    "RequiresOptIn", "PublishedApi", "Composable", "Stable", "Immutable",
)
