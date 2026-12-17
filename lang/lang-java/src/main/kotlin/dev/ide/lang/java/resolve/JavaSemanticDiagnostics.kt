package dev.ide.lang.java.resolve

import com.intellij.psi.JavaRecursiveElementVisitor
import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiAssignmentExpression
import com.intellij.psi.PsiBreakStatement
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiContinueStatement
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiField
import com.intellij.psi.PsiJavaCodeReferenceElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.LambdaUtil
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiPackageStatement
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.PsiSwitchExpression
import com.intellij.psi.PsiThrowStatement
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiUnaryExpression
import com.intellij.psi.PsiVariable
import com.intellij.psi.controlFlow.ControlFlowFactory
import com.intellij.psi.controlFlow.ControlFlowOptions
import com.intellij.psi.controlFlow.ControlFlowUtil
import com.intellij.psi.controlFlow.LocalsOrMyInstanceFieldsControlFlowPolicy
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.TypeConversionUtil
import dev.ide.lang.dom.Diagnostic
import dev.ide.lang.dom.Severity
import dev.ide.lang.dom.TextRange
import dev.ide.lang.java.parse.JavaDiagnosticCodes
import dev.ide.platform.EngineCancellation
import dev.ide.psi.IntellijPsiHost

/**
 * Resolution- and control-flow-derived semantic diagnostics, hand-rolled over IntelliJ PSI (the heavy
 * `java-analysis-impl` highlight visitor is deliberately not bundled). Computed in one tree walk under one
 * parse-lock acquisition:
 *  - **unresolved reference** — undefined types / methods / fields / variables / imports;
 *  - **assignment-conversion mismatch** — an initializer / `=` / `return` value whose type can't convert to
 *    the target, and a `return` value in a `void` method / missing value in a value-returning one;
 *  - **missing return** — a value-returning method whose body can complete without returning;
 *  - **unreachable statement** — code after a `return`/`throw`/`break`/`continue`;
 *  - **definite assignment** — a local read before it is assigned (and blank-`final` fields, in
 *    [JavaDeclarationChecks]), via IntelliJ's own control-flow;
 *  - **abstract instantiation** — `new` of an abstract class / interface without an anonymous body;
 *  - **argument applicability** — a method call ([checkApplicability]) or `new`
 *    ([checkConstructorApplicability]) whose arguments fit no overload;
 *  - **illegal jump** — an unlabeled `break`/`continue` with no enclosing loop/switch;
 *  - **`var` inference** — a `var` local with no initializer / a `null` initializer;
 *  - **unhandled checked exception** — a checked throw / call / `new` neither caught nor declared;
 *  - **static context** — `this`/`super` or an instance member used where there is no instance.
 *
 * Control-flow checks use IntelliJ's own [ControlFlowUtil] (matching javac's reachability + definite
 * assignment, incl. the `if`-vs-`while(true)` distinction), so they are as accurate as the platform. The type,
 * applicability + exception checks are deliberately narrow to guarantee ZERO false positives: the type check
 * fires only when both types are fully resolved and non-generic ([isCheckable]) and the value is not a poly
 * expression; applicability defers the verdict to the resolver and skips generic/poly cases; the exception
 * check backs off inside lambdas / field + `static` initializers and on unresolved / generic exception types.
 *
 * ART-safety: `resolve()` / `getType()` / control-flow can lazily build decompiled (`Cls`) PSI, i.e.
 * `buildTree`, which must not race another parse on ART — so the whole pass runs under
 * [IntellijPsiHost.withParseLock] (the exclusive action). It is a debounced SEMANTIC-tier pass, not
 * per-keystroke-hot.
 */
internal object JavaSemanticDiagnostics {

    /** [api] is the module's API-level context, used to explain Java API the Android platform lacks; null skips that. */
    fun of(psi: PsiJavaFile, api: dev.ide.lang.resolve.ApiLevelContext? = null): List<Diagnostic> = IntellijPsiHost.withParseLock {
        val out = ArrayList<Diagnostic>()
        psi.accept(object : JavaRecursiveElementVisitor() {
            private var seen = 0

            // Poll between nodes (the whole pass holds the exclusive parse lock), so a completion preempts it
            // instead of waiting for every reference in the file to resolve.
            override fun visitElement(element: PsiElement) {
                if (seen++ % 64 == 0) EngineCancellation.checkCanceled()
                super.visitElement(element)
            }

            // The platform's visitReferenceExpression delegates to visitReferenceElement, so overriding just
            // this one catches BOTH plain code references (types/imports) AND reference expressions (names/
            // member access / calls) exactly once.
            override fun visitReferenceElement(reference: PsiJavaCodeReferenceElement) {
                reportUnresolved(reference, api, out)
                checkInstanceMemberAccess(reference, out)
                super.visitReferenceElement(reference)
            }

            override fun visitThisExpression(expression: PsiThisExpression) {
                super.visitThisExpression(expression)
                checkInstanceKeyword(expression, expression.qualifier, "this", out)
            }

            override fun visitSuperExpression(expression: PsiSuperExpression) {
                super.visitSuperExpression(expression)
                checkInstanceKeyword(expression, expression.qualifier, "super", out)
            }

            override fun visitLocalVariable(variable: PsiLocalVariable) {
                super.visitLocalVariable(variable)
                checkVarInference(variable, out)
                checkAssignment(variable.type, variable.initializer, out)
            }

            override fun visitField(field: PsiField) {
                super.visitField(field)
                checkAssignment(field.type, field.initializer, out)
            }

            override fun visitAssignmentExpression(expression: PsiAssignmentExpression) {
                super.visitAssignmentExpression(expression)
                checkFinalReassignment(expression.lExpression, out) // any op reassigns
                if (expression.operationSign.tokenType == JavaTokenType.EQ) // type check: simple `=` only
                    checkAssignment(expression.lExpression.type, expression.rExpression, out)
            }

            override fun visitUnaryExpression(expression: PsiUnaryExpression) {
                super.visitUnaryExpression(expression)
                val op = expression.operationTokenType
                if (op == JavaTokenType.PLUSPLUS || op == JavaTokenType.MINUSMINUS)
                    checkFinalReassignment(expression.operand, out)
            }

            override fun visitReturnStatement(statement: PsiReturnStatement) {
                super.visitReturnStatement(statement)
                checkReturn(statement, out)
            }

            override fun visitClass(aClass: com.intellij.psi.PsiClass) {
                super.visitClass(aClass)
                JavaDeclarationChecks.checkClass(aClass, out)
            }

            override fun visitMethod(method: PsiMethod) {
                super.visitMethod(method)
                checkControlFlow(method, out)
                JavaDeclarationChecks.checkMethod(method, out)
                JavaLiteralChecks.checkMethod(method, out)
            }

            // A block-bodied lambda and an instance/static initializer are executable scopes of their own,
            // so each gets its own control flow (see [checkScopeFlow]). An expression-bodied lambda declares
            // no local and cannot hold an unreachable statement, so it has nothing to analyze.
            override fun visitLambdaExpression(expression: PsiLambdaExpression) {
                super.visitLambdaExpression(expression)
                val body = expression.body as? PsiCodeBlock ?: return
                checkScopeFlow(expression, body, out)
                checkLambdaMissingReturn(expression, body, out)
            }

            override fun visitClassInitializer(initializer: PsiClassInitializer) {
                super.visitClassInitializer(initializer)
                checkScopeFlow(initializer, initializer.body, out)
            }

            override fun visitThrowStatement(statement: PsiThrowStatement) {
                super.visitThrowStatement(statement)
                val ex = statement.exception ?: return
                reportUnhandled(ex, listOfNotNull(ex.type), out)
            }

            override fun visitMethodCallExpression(expression: PsiMethodCallExpression) {
                super.visitMethodCallExpression(expression)
                val anchor = expression.methodExpression.referenceNameElement ?: return
                expression.resolveMethod()?.let { reportUnhandled(anchor, it.throwsList.referencedTypes.toList(), out) }
                checkApplicability(expression, anchor, out)
                JavaLiteralChecks.checkCall(expression, out)
            }

            override fun visitPolyadicExpression(expression: PsiPolyadicExpression) {
                super.visitPolyadicExpression(expression)
                checkOperandTypes(expression, out)
            }

            override fun visitNewExpression(expression: PsiNewExpression) {
                super.visitNewExpression(expression)
                val anchor = expression.classReference ?: return
                checkInstantiable(expression, anchor, out)
                checkConstructorApplicability(expression, anchor, out)
                val ctor = expression.resolveConstructor() ?: return
                reportUnhandled(anchor, ctor.throwsList.referencedTypes.toList(), out)
            }

            override fun visitBreakStatement(statement: PsiBreakStatement) {
                super.visitBreakStatement(statement)
                // Only an UNLABELED break: a labeled `break x` with no target is an unresolved-label error, not
                // "outside a loop". `findExitedStatement` is the platform's own resolution.
                if (statement.labelIdentifier != null) return
                if (PsiTreeUtil.getParentOfType(statement, PsiErrorElement::class.java) != null) return
                if (statement.findExitedStatement() == null)
                    out += diag(statement, "Break outside switch or loop", JavaDiagnosticCodes.ILLEGAL_JUMP)
            }

            override fun visitContinueStatement(statement: PsiContinueStatement) {
                super.visitContinueStatement(statement)
                if (statement.labelIdentifier != null) return
                if (PsiTreeUtil.getParentOfType(statement, PsiErrorElement::class.java) != null) return
                if (statement.findContinuedStatement() == null)
                    out += diag(statement, "Continue outside of loop", JavaDiagnosticCodes.ILLEGAL_JUMP)
            }
        })
        out
    }

    // --- instantiation checks (abstract `new`, constructor applicability) ---------------------------------

    /** `new Foo(...)` where `Foo` is an abstract class or interface (and not an anonymous-body `new Foo() {}`,
     *  which supplies the implementation) — nothing concrete to instantiate. Array creations, unresolved refs,
     *  enums and annotations (which can't appear after `new` at all) are left to other checks. */
    /**
     * `this`/`super` in static code: `this.getClass()` in `main`. A qualified `Outer.this` is checked only when it
     * names the innermost class (reaching an enclosing instance from a nested class is a different rule).
     */
    private fun checkInstanceKeyword(expr: PsiElement, qualifier: PsiJavaCodeReferenceElement?, keyword: String, out: MutableList<Diagnostic>) {
        if (qualifier != null) {
            val named = qualifier.resolve() as? PsiClass ?: return
            if (named != PsiTreeUtil.getParentOfType(expr, PsiClass::class.java)) return
        }
        if (staticMemberAround(expr) == null) return
        val shown = if (qualifier != null) "${qualifier.referenceName}.$keyword" else keyword
        out += diag(expr, "'$shown' cannot be referenced from a static context", JavaDiagnosticCodes.STATIC_CONTEXT)
    }

    /**
     * An unqualified instance field or method used from static code: `helper()` or `count` inside `main`. The
     * verdict is the resolver's own ([com.intellij.psi.JavaResolveResult.isStaticsScopeCorrect]), which also
     * covers a static nested class reaching for its outer class's instance members, so nothing is guessed here.
     */
    private fun checkInstanceMemberAccess(ref: PsiJavaCodeReferenceElement, out: MutableList<Diagnostic>) {
        val expr = ref as? PsiReferenceExpression ?: return
        if (expr.qualifierExpression != null || expr is PsiMethodReferenceExpression) return
        val result = expr.advancedResolve(false)
        val target = result.element as? PsiMember ?: return
        if (target !is PsiField && target !is PsiMethod) return
        if (target.hasModifierProperty(PsiModifier.STATIC) || (target is PsiMethod && target.isConstructor)) return
        if (result.isStaticsScopeCorrect) return
        val what = if (target is PsiMethod) "method '${target.name}()'" else "field '${target.name}'"
        out += diag(expr.referenceNameElement ?: expr, "Non-static $what cannot be referenced from a static context",
            JavaDiagnosticCodes.STATIC_CONTEXT)
    }

    /**
     * The static member [place] runs in, judged up to its innermost enclosing class: a `static` method, a
     * `static` initializer, or a `static` field's initializer. Null when the code has an instance (an instance
     * member, or the body of a local or anonymous class, whose own members are instance code).
     */
    private fun staticMemberAround(place: PsiElement): PsiElement? {
        var n: PsiElement? = place.parent
        while (n != null) {
            when (n) {
                is PsiClass -> return null
                is PsiMethod, is PsiClassInitializer, is PsiField ->
                    return n.takeIf { (it as PsiModifierListOwner).hasModifierProperty(PsiModifier.STATIC) }
            }
            n = n.parent
        }
        return null
    }

    private fun checkInstantiable(expr: PsiNewExpression, anchor: PsiJavaCodeReferenceElement, out: MutableList<Diagnostic>) {
        if (expr.anonymousClass != null) return
        if (expr.arrayDimensions.isNotEmpty() || expr.arrayInitializer != null) return // `new Runnable[3]` is legal
        val cls = expr.classReference?.resolve() as? PsiClass ?: return                 // unresolved → ref check owns it
        if (cls is PsiTypeParameter || cls.isEnum || cls.isAnnotationType) return
        if (cls.isInterface || cls.hasModifierProperty(PsiModifier.ABSTRACT)) {
            out += diag(anchor.referenceNameElement ?: anchor, "'${cls.name}' is abstract; cannot be instantiated",
                JavaDiagnosticCodes.ABSTRACT_INSTANTIATION)
        }
    }

    /** Constructor-argument applicability — the `new`-expression mirror of [checkApplicability]. Same
     *  zero-false-positive guards: only when the class resolves, is concrete (the instantiable check owns the
     *  abstract/interface case), is non-generic (diamond/inference skipped), the constructor element resolves
     *  but is an invalid result, and no argument is poly / unresolved / the list incomplete. The implicit
     *  default constructor (null element) is deliberately not reported (under-report over risk). */
    private fun checkConstructorApplicability(expr: PsiNewExpression, anchor: PsiJavaCodeReferenceElement, out: MutableList<Diagnostic>) {
        if (expr.anonymousClass != null) return
        if (expr.arrayDimensions.isNotEmpty() || expr.arrayInitializer != null) return
        val cls = expr.classReference?.resolve() as? PsiClass ?: return
        if (cls.isInterface || cls.hasModifierProperty(PsiModifier.ABSTRACT) || cls.hasTypeParameters()) return
        val argList = expr.argumentList ?: return
        if (PsiTreeUtil.findChildOfType(argList, PsiErrorElement::class.java) != null) return
        if (argList.expressions.any { it.type == null || isPoly(it) }) return
        val result = expr.resolveMethodGenerics()
        val ctor = result.element as? PsiMethod ?: return
        if (result.isValidResult || ctor.hasTypeParameters()) return
        out += diag(anchor.referenceNameElement ?: anchor,
            "Constructor '${cls.name}' cannot be applied to the given arguments", JavaDiagnosticCodes.CANNOT_APPLY)
    }

    // --- unresolved references ----------------------------------------------------------------------------

    private fun reportUnresolved(ref: PsiJavaCodeReferenceElement, api: dev.ide.lang.resolve.ApiLevelContext?, out: MutableList<Diagnostic>) {
        if (PsiTreeUtil.getParentOfType(ref, PsiErrorElement::class.java) != null) return
        if (PsiTreeUtil.getParentOfType(ref, PsiPackageStatement::class.java) != null) return
        // Report only the ROOT unresolved reference: if the qualifier itself doesn't resolve / has no type,
        // that qualifier is the real error and this one is a cascade — skip it.
        if (!qualifierResolvable(ref.qualifier)) return
        // `multiResolve`, not `resolve`: an OVERLOADED method call with no applicable overload (e.g. `Math.max(1)`)
        // has `resolve() == null` even though the name IS a known method — that is an applicability error
        // (checkApplicability), NOT an unresolved symbol. Only an EMPTY candidate set means the name is unknown.
        if (ref.multiResolve(false).isNotEmpty()) return
        val nameEl = ref.referenceNameElement ?: return
        val name = ref.referenceName ?: return
        // A record's implicit component accessor / field is valid but does not resolve here — the standalone
        // PSI core synthesizes no record members (no augment provider) — so suppress the spurious "Cannot
        // resolve" it would otherwise raise on every accessor/component use.
        if (isRecordComponentReference(ref, name)) return
        out += diag(nameEl, "Cannot resolve symbol '$name'" + (javaApiMissingFromAndroid(ref, name, api)?.let { ". $it" } ?: ""), JavaDiagnosticCodes.UNRESOLVED)
    }

    /**
     * [dev.ide.lang.resolve.JavaApiMissingOnAndroid.explain] for member [name] of [ref]'s qualifier, with what
     * to write in Java when known. The qualifier is a class (`Files.writeString`) or an expression of a class
     * type (`path.someNewMethod()`); an unqualified name has no owner to look it up on.
     */
    private fun javaApiMissingFromAndroid(ref: PsiJavaCodeReferenceElement, name: String, api: dev.ide.lang.resolve.ApiLevelContext?): String? {
        if (api == null) return null
        val missing = dev.ide.lang.resolve.JavaApiMissingOnAndroid
        val qualifier = ref.qualifier
        val owner = ((qualifier as? PsiJavaCodeReferenceElement)?.resolve() as? com.intellij.psi.PsiClass)
            ?: ((qualifier as? PsiExpression)?.type as? com.intellij.psi.PsiClassType)?.resolve()
        owner?.qualifiedName?.let { ownerFqn ->
            missing.explain(api, ownerFqn, name)?.let { return it + alternative("$ownerFqn.$name") }
        }
        // Not a member of a class that resolves: the name may be part of a whole type, or package, that Android
        // does not have (`import java.net.http.HttpClient;` fails at `http`). Ask about the full name written.
        var top: PsiJavaCodeReferenceElement = ref
        while (true) top = top.parent as? PsiJavaCodeReferenceElement ?: break
        val written = top.text.filterNot { it.isWhitespace() }
        return missing.explainType(api, written)?.let { it + alternative(written) }
    }

    /** " Use ..." for a Java API Android lacks: the Java way when there is one, else the shared advice. */
    private fun alternative(name: String): String =
        (JAVA_API_ALTERNATIVES[name] ?: dev.ide.lang.resolve.JavaApiMissingOnAndroid.alternative(name))?.let { " $it" }.orEmpty()

    /** What to write IN JAVA in place of a Java API Android lacks, where the shared advice would be vaguer. */
    private val JAVA_API_ALTERNATIVES: Map<String, String> = mapOf(
        "java.nio.file.Files.writeString" to "Use 'Files.write(path, text.getBytes(StandardCharsets.UTF_8))'.",
        "java.nio.file.Files.readString" to "Use 'new String(Files.readAllBytes(path), StandardCharsets.UTF_8)'.",
        "java.lang.Thread.ofPlatform" to "Use 'new Thread(runnable)'.",
        "java.time.Duration.isPositive" to "Use '!duration.isNegative() && !duration.isZero()'.",
    )

    /** Whether [ref]/[name] names a record's implicit component: `p.x` / `p.x()` where `p`'s type is a record
     *  with a component `x`, or a bare `x` inside an enclosing record's body. Narrow — a matching record
     *  component must exist — so it never hides a genuine unresolved symbol (a name that IS a component is not
     *  an error to begin with; it simply can't be resolved in this synthesizer-less core). */
    private fun isRecordComponentReference(ref: PsiJavaCodeReferenceElement, name: String): Boolean {
        val qualifier = (ref as? PsiReferenceExpression)?.qualifierExpression
        if (qualifier != null) {
            val cls = (qualifier.type as? PsiClassType)?.resolve() ?: return false
            return cls.isRecord && cls.recordComponents.any { it.name == name }
        }
        if (ref !is PsiReferenceExpression) return false
        // Walk STRICTLY-enclosing classes (the 2-arg `getParentOfType` is strict): the 3-arg form with
        // `strict = false` would return `cls` itself and loop forever.
        var cls = PsiTreeUtil.getParentOfType(ref, PsiClass::class.java)
        while (cls != null) {
            if (cls.isRecord && cls.recordComponents.any { it.name == name }) return true
            cls = PsiTreeUtil.getParentOfType(cls, PsiClass::class.java)
        }
        return false
    }

    private fun qualifierResolvable(qualifier: PsiElement?): Boolean = when (qualifier) {
        null -> true
        is PsiReferenceExpression -> qualifier.resolve() != null || qualifier.type != null
        is PsiJavaCodeReferenceElement -> qualifier.resolve() != null
        is PsiExpression -> qualifier.type != null
        else -> true
    }

    // --- `var` inference ----------------------------------------------------------------------------------

    /** A `var` local whose type can't be inferred: no initializer (`var a;`) or a `null` one (`var a = null;`).
     *  Both are hard javac errors. Only fires when the type element is genuinely inferred (`isInferredType`), so
     *  a non-`var` declaration or a `var` with a real initializer is untouched; enhanced-for / lambda `var`
     *  parameters aren't `PsiLocalVariable`s, so they never reach here. */
    private fun checkVarInference(v: PsiLocalVariable, out: MutableList<Diagnostic>) {
        val te = v.typeElement
        if (te == null || !te.isInferredType) return
        val init = v.initializer
        val msg = when {
            init == null -> "Cannot infer type: 'var' on a variable without an initializer"
            init.type?.equalsToText("null") == true -> "Cannot infer type: variable initializer is 'null'"
            else -> return
        }
        out += diag(te, msg, JavaDiagnosticCodes.CANNOT_INFER_VAR)
    }

    // --- assignment-conversion checks ---------------------------------------------------------------------

    private fun checkAssignment(expected: PsiType?, value: PsiExpression?, out: MutableList<Diagnostic>) {
        if (value == null) return
        val valueType = value.type ?: return                        // unresolved value → ref check handles it
        if (!isCheckable(expected) || !isCheckable(valueType)) return
        if (isPoly(value)) return
        if (TypeConversionUtil.areTypesAssignmentCompatible(expected, value)) return
        out += diag(
            value,
            "Incompatible types: '${valueType.presentableText}' cannot be converted to " +
                "'${expected!!.presentableText}'",
            JavaDiagnosticCodes.TYPE_MISMATCH,
        )
    }

    /** Flag an assignment/increment to a `final` variable that is *definitely* already assigned — a final
     *  parameter, or a final local with an initializer. Blank finals and final fields (legally assigned once in
     *  a constructor/initializer) need definite-assignment flow analysis, so are NOT flagged (zero false positives). */
    private fun checkFinalReassignment(lhs: com.intellij.psi.PsiExpression?, out: MutableList<Diagnostic>) {
        val ref = lhs as? PsiReferenceExpression ?: return
        val v = ref.resolve() as? PsiVariable ?: return
        if (!v.hasModifierProperty(PsiModifier.FINAL)) return
        val illegal = when (v) {
            is PsiParameter -> true
            is PsiLocalVariable -> v.initializer != null
            else -> false // final field / other → blank-final rules, skip
        }
        if (illegal) {
            out += diag(ref.referenceNameElement ?: ref, "Cannot assign a value to final variable '${v.name}'",
                JavaDiagnosticCodes.FINAL_REASSIGNMENT)
        }
    }

    private fun checkReturn(statement: PsiReturnStatement, out: MutableList<Diagnostic>) {
        val method = PsiTreeUtil.getParentOfType(
            statement, PsiMethod::class.java, PsiLambdaExpression::class.java,
        ) as? PsiMethod ?: return
        if (method.isConstructor) return
        val returnType = method.returnType ?: return
        val value = statement.returnValue
        val isVoid = returnType.equalsToText("void")
        when {
            isVoid && value != null ->
                out += diag(value, "Cannot return a value from a method with void result type", JavaDiagnosticCodes.RETURN_VALUE)
            !isVoid && value == null ->
                out += diag(statement, "Missing return value", JavaDiagnosticCodes.RETURN_VALUE)
            !isVoid && value != null -> checkAssignment(returnType, value, out)
        }
    }

    // --- control flow (missing return, unreachable, definite assignment) --------------------------------

    /**
     * The executable scope an element belongs to: the nearest enclosing lambda, method, initializer block or
     * field initializer. Definite assignment is a per-scope property, since each of those bodies gets its own
     * control flow, so this is the key that decides which flow owns a given declaration or read.
     *
     * The walk stops at the first such ancestor, so a local declared inside a lambda (or inside a method of an
     * anonymous / local class) reports that inner scope, never the method lexically wrapping it.
     */
    private fun executableScopeOf(element: PsiElement): PsiElement? {
        var cur: PsiElement? = element
        while (cur != null && cur !is PsiJavaFile) {
            if (cur is PsiLambdaExpression || cur is PsiMethod || cur is PsiClassInitializer || cur is PsiField) return cur
            cur = cur.parent
        }
        return null
    }

    /**
     * Reachability and definite assignment over one executable scope: [body] is the code block to build the
     * flow from, [owner] the scope that owns it ([executableScopeOf] of anything declared directly in it).
     *
     * IntelliJ's `ControlFlowAnalyzer` models a nested lambda / anonymous- or local-class body as an opaque
     * step in the enclosing flow: it emits a synthetic read for every variable the nested body mentions, but
     * none of the writes inside it (the body may run at any time, or never). A local both declared and
     * assigned inside such a body therefore shows up in the enclosing flow as a read with no write before it,
     * i.e. a "might not have been initialized" on code that is plainly fine, which is what a listener or
     * lambda that declares its own local looks like. Symmetrically, an outer local merely captured by a
     * nested body is read-before-write in the nested flow, which never sees its assignment.
     *
     * Both directions are the same mistake, judging a variable by a flow that is not its own, so a read is
     * reported only when the flow being analyzed is the variable's own scope. Every scope is analyzed (methods
     * here, lambdas and initializer blocks from their own visitors), so nothing is lost by the restriction:
     * the genuine read-before-write inside a lambda is found by the lambda's flow.
     */
    private fun checkScopeFlow(owner: PsiElement, body: PsiElement, out: MutableList<Diagnostic>) {
        val policy = LocalsOrMyInstanceFieldsControlFlowPolicy.getInstance()
        // Reachability and definite assignment disagree about constant conditions, so each gets the flow
        // that matches its JLS rule.
        //
        // Reachability (JLS 14.21) deliberately exempts `if`: `if (false) { ... }` and the dead arm of
        // `if (true) ... else ...` are REACHABLE, the carve-out that makes `if (DEBUG) { ... }` legal
        // conditional compilation. `while (false) { ... }` has no such exemption and stays an error. The
        // default flow folds constant `if` conditions, so it must not drive this check.
        runCatching {
            ControlFlowFactory.getControlFlow(body, policy, ControlFlowOptions.NO_CONST_EVALUATE)
        }.getOrNull()?.let { reachability ->
            runCatching { ControlFlowUtil.getUnreachableStatement(reachability) }.getOrNull()?.let { unreachable ->
                out += diag(unreachable, "Unreachable statement", JavaDiagnosticCodes.UNREACHABLE)
            }
        }
        // Definite assignment (JLS 16.1) DOES read constant conditions (`int a; if (true) a = 1;` leaves `a`
        // definitely assigned), so the read-before-write pass keeps the constant-evaluating flow.
        // `getReadBeforeWriteLocals` is IntelliJ's own definite-assignment computation for locals, so
        // "might not have been initialized" is as precise as the platform.
        val flow = runCatching { ControlFlowFactory.getInstance(body.project).getControlFlow(body, policy) }
            .getOrNull() ?: return
        runCatching { ControlFlowUtil.getReadBeforeWriteLocals(flow) }.getOrDefault(emptyList()).forEach { ref ->
            // The flow policy also tracks `this.field`, so this list can include instance fields read in
            // a method that doesn't assign them, but such a field is legally assigned in a constructor
            // (checked separately in JavaDeclarationChecks). Restrict to true LOCALS to stay zero-FP.
            val local = ref.resolve() as? PsiLocalVariable ?: return@forEach
            if (executableScopeOf(local) !== owner) return@forEach // another scope's variable (see the KDoc)
            val name = ref.referenceName ?: return@forEach
            out += diag(ref, "Variable '$name' might not have been initialized", JavaDiagnosticCodes.NOT_INITIALIZED)
        }
        // A blank-final LOCAL assigned on a path where it may already be assigned. Restricted to blank
        // finals (final-with-initializer + final params are handled by checkFinalReassignment) and to
        // locals (fields need cross-constructor analysis), so no double-report / field FP.
        runCatching { ControlFlowUtil.getInitializedTwice(flow) }.getOrDefault(emptyList()).forEach { info ->
            val v = (info.expression as? PsiReferenceExpression)?.resolve() as? PsiVariable ?: return@forEach
            if (v is PsiLocalVariable && v.hasModifierProperty(PsiModifier.FINAL) && v.initializer == null &&
                executableScopeOf(v) === owner
            ) {
                out += diag(info.expression, "Variable '${v.name}' might already have been assigned",
                    JavaDiagnosticCodes.FINAL_REASSIGNMENT)
            }
        }
    }

    /**
     * A block-bodied lambda whose functional interface returns a value, but whose body can complete without
     * returning one (`Supplier<Integer> s = () -> { if (c) return 1; }`). The method-level
     * [checkControlFlow] never saw these: a lambda body is not a [PsiMethod], and the enclosing method's flow
     * treats it as an opaque step.
     *
     * The expected type comes from the target type rather than from a declaration, so the check backs off
     * whenever that type is unavailable: a target that is unresolved or not a functional interface, or an
     * inference that produced nothing. A body holding a syntax error backs off too, since the recovered flow
     * of a broken body is not a sound basis for "can complete normally".
     */
    private fun checkLambdaMissingReturn(lambda: PsiLambdaExpression, body: PsiCodeBlock, out: MutableList<Diagnostic>) {
        val returnType = runCatching { LambdaUtil.getFunctionalInterfaceReturnType(lambda) }.getOrNull() ?: return
        if (returnType.equalsToText("void")) return
        if (PsiTreeUtil.findChildOfType(body, PsiErrorElement::class.java) != null) return
        // Same flow as the method check: constant conditions are not folded, so a trailing `if (c) return x;`
        // is still a missing return, matching javac.
        val flow = runCatching { ControlFlowFactory.getControlFlowNoConstantEvaluate(body) }.getOrNull() ?: return
        if (runCatching { ControlFlowUtil.returnPresent(flow) }.getOrDefault(true)) return
        val anchor = body.rBrace ?: return
        out += diag(anchor, "Missing return statement", JavaDiagnosticCodes.MISSING_RETURN)
    }

    private fun checkControlFlow(method: PsiMethod, out: MutableList<Diagnostic>) {
        val body = method.body ?: return
        checkScopeFlow(method, body, out)
        // Missing return — a value-returning method whose end is reachable. Uses the no-constant-evaluate flow,
        // matching javac (`if (cond) return x;` at the end is still "missing return").
        val returnType = method.returnType
        if (!method.isConstructor && returnType != null && !returnType.equalsToText("void")) {
            val flow = runCatching { ControlFlowFactory.getControlFlowNoConstantEvaluate(body) }.getOrNull() ?: return
            val returns = runCatching { ControlFlowUtil.returnPresent(flow) }.getOrDefault(true)
            if (!returns) {
                val anchor = body.rBrace ?: method.nameIdentifier ?: return
                out += diag(anchor, "Missing return statement", JavaDiagnosticCodes.MISSING_RETURN)
            }
        }
    }

    // --- unhandled checked exceptions ---------------------------------------------------------------------

    private fun reportUnhandled(anchor: PsiElement, thrown: List<PsiType>, out: MutableList<Diagnostic>) {
        val unhandled = thrown.filterIsInstance<PsiClassType>()
            .filter { JavaExceptions.isChecked(it) && !JavaExceptions.isHandled(anchor, it) }
        if (unhandled.isEmpty()) return
        val names = unhandled.joinToString(", ") { it.presentableText }
        out += diag(anchor, "Unhandled exception: $names", JavaDiagnosticCodes.UNHANDLED_EXCEPTION)
    }

    // --- argument applicability ("cannot be applied to …") ------------------------------------------------

    /**
     * When a call's name refers to a method (one or more overloads) but NO overload applies to the given
     * arguments — wrong arity or incompatible types — report it, deferring the applicability VERDICT to the
     * resolver (`ResolveResult.isValidResult`) rather than judging by hand. Uses `multiResolve` so the
     * OVERLOADED case works: `resolve()` is null when several overloads match by name but none applies, which
     * previously slipped past both this check and the unresolved-ref check. Guarded to be false-positive-free:
     * the name must have candidates (an empty set is a genuine unresolved symbol, owned by [reportUnresolved]);
     * no candidate may be generic and the call may carry no explicit type args; no argument may be a poly /
     * target-typed / not-yet-resolved expression; and the argument list must be syntactically complete.
     */
    private fun checkApplicability(call: PsiMethodCallExpression, anchor: PsiElement, out: MutableList<Diagnostic>) {
        val candidates = call.methodExpression.multiResolve(false)
        if (candidates.isEmpty()) return                 // unknown name → unresolved-ref check owns it
        if (candidates.any { it.isValidResult }) return  // some overload applies → fine
        val methods = candidates.mapNotNull { it.element as? PsiMethod }
        if (methods.isEmpty()) return
        // Generics/inference are inferred from arguments — skip if any candidate is generic (avoids FPs where
        // the resolver is stricter than javac about inference), or the call has explicit type args.
        if (methods.any { it.hasTypeParameters() } || call.typeArgumentList.typeArguments.isNotEmpty()) return
        val argList = call.argumentList
        if (PsiTreeUtil.findChildOfType(argList, PsiErrorElement::class.java) != null) return
        if (argList.expressions.any { it.type == null || isPoly(it) }) return
        val name = call.methodExpression.referenceName ?: return
        out += diag(anchor, "'$name' cannot be applied to the given arguments", JavaDiagnosticCodes.CANNOT_APPLY)
    }

    // --- operator operand types ("operator '-' cannot be applied to 'String'") ----------------------------

    private fun checkOperandTypes(expr: PsiPolyadicExpression, out: MutableList<Diagnostic>) {
        if (expr.operationTokenType !in NUMERIC_OPS) return
        val operands = expr.operands
        // Any uncertain operand (target-typed or not-yet-resolved) → skip the whole expression (no risk).
        if (operands.any { isPoly(it) || it.type == null }) return
        for (operand in operands) {
            val t = operand.type ?: continue
            if (!isNumericType(t)) {
                out += diag(operand, "Operator cannot be applied to '${t.presentableText}'", JavaDiagnosticCodes.BAD_OPERAND)
            }
        }
    }

    /** A numeric type — a numeric primitive or its boxed wrapper (the operands the arithmetic/relational
     *  operators accept, after unboxing). */
    private fun isNumericType(t: PsiType): Boolean = when {
        t is PsiPrimitiveType -> PRIMITIVE_NUMERICS.any { t.equalsToText(it) }
        else -> BOXED_NUMERICS.any { t.equalsToText(it) }
    }

    // --- shared -------------------------------------------------------------------------------------------

    private fun diag(element: PsiElement, message: String, code: String): Diagnostic {
        val r = element.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.ERROR, message, code = code)
    }

    /** A poly / target-typed expression (see the type-mismatch note); its type depends on context. */
    private fun isPoly(expr: PsiExpression): Boolean = when (expr) {
        is PsiLambdaExpression, is PsiMethodReferenceExpression,
        is PsiConditionalExpression, is PsiSwitchExpression -> true
        is PsiParenthesizedExpression -> expr.expression?.let { isPoly(it) } ?: false
        is PsiMethodCallExpression -> {
            val m = expr.resolveMethod()
            m != null && m.hasTypeParameters() && expr.typeArgumentList.typeArguments.isEmpty()
        }
        is PsiNewExpression -> {
            val pl = expr.classReference?.parameterList
            pl != null && pl.typeArguments.isEmpty() && pl.text.trim() == "<>" // diamond
        }
        else -> false
    }

    /** Concrete enough to judge an assignment conversion (see the type-mismatch note). */
    private fun isCheckable(type: PsiType?): Boolean = when (type) {
        null -> false
        is PsiPrimitiveType -> true
        is PsiArrayType -> isCheckable(type.componentType)
        is PsiClassType -> {
            val resolved = type.resolve()
            resolved != null && resolved !is PsiTypeParameter && type.parameters.all { isCheckable(it) }
        }
        else -> false
    }

    // Arithmetic + relational operators whose operands must be numeric (`+` excluded — it is also string
    // concatenation; `== !=`, `&& || & | ^`, and shifts excluded — their operand rules aren't purely numeric).
    private val NUMERIC_OPS: Set<com.intellij.psi.tree.IElementType> = setOf(
        JavaTokenType.MINUS, JavaTokenType.ASTERISK, JavaTokenType.DIV, JavaTokenType.PERC,
        JavaTokenType.LT, JavaTokenType.GT, JavaTokenType.LE, JavaTokenType.GE,
    )
    private val PRIMITIVE_NUMERICS = listOf("byte", "short", "int", "long", "float", "double", "char")
    private val BOXED_NUMERICS = listOf(
        "java.lang.Byte", "java.lang.Short", "java.lang.Integer", "java.lang.Long",
        "java.lang.Float", "java.lang.Double", "java.lang.Character",
    )
}
