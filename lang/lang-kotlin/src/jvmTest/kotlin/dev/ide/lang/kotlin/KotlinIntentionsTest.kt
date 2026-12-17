package dev.ide.lang.kotlin

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.index.IndexService
import dev.ide.lang.SourceAnalyzer
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.dom.TextRange
import dev.ide.lang.kotlin.analysis.KotlinArgumentNamesActionProvider
import dev.ide.lang.kotlin.analysis.KotlinConcatToTemplateActionProvider
import dev.ide.lang.kotlin.analysis.KotlinDeMorganActionProvider
import dev.ide.lang.kotlin.analysis.KotlinFlipBinaryActionProvider
import dev.ide.lang.kotlin.analysis.KotlinIfWhenActionProvider
import dev.ide.lang.kotlin.analysis.KotlinInlineFunctionActionProvider
import dev.ide.lang.kotlin.analysis.KotlinInlineVariableActionProvider
import dev.ide.lang.kotlin.analysis.KotlinInvertIfActionProvider
import dev.ide.lang.kotlin.analysis.KotlinLambdaToReferenceActionProvider
import dev.ide.lang.kotlin.analysis.KotlinSplitJoinDeclarationActionProvider
import dev.ide.lang.kotlin.analysis.KotlinTrailingLambdaActionProvider
import dev.ide.model.Module
import dev.ide.vfs.VirtualFile
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The rewrite intentions of `KotlinIntentions`, each applied at a `|` caret the way the engine applies it.
 */
class KotlinIntentionsTest {

    // ---- invert if --------------------------------------------------------------------------------

    @Test
    fun invertIfSwapsBranchesAndNegatesAComparison() {
        assertEquals(
            "package demo\nfun f(a: Int) {\n    if (a != 1) {\n        two()\n    } else {\n        one()\n    }\n}\n",
            apply(
                "package demo\nfun f(a: Int) {\n    |if (a == 1) {\n        one()\n    } else {\n        two()\n    }\n}\n",
                KotlinInvertIfActionProvider(),
            ),
        )
    }

    @Test
    fun invertIfDropsAnExistingNegation() {
        assertEquals(
            "package demo\nfun f(a: Boolean) = if (a) 2 else 1\n",
            apply("package demo\nfun f(a: Boolean) = i|f (!a) 1 else 2\n", KotlinInvertIfActionProvider()),
        )
    }

    @Test
    fun invertIfParenthesizesACompoundCondition() {
        assertEquals(
            "package demo\nfun f(a: Boolean, b: Boolean) = if (!(a && b)) 2 else 1\n",
            apply("package demo\nfun f(a: Boolean, b: Boolean) = |if (a && b) 1 else 2\n", KotlinInvertIfActionProvider()),
        )
    }

    @Test
    fun invertIfNegatesATypeTest() {
        assertEquals(
            "package demo\nfun f(a: Any) = if (a !is String) 2 else 1\n",
            apply("package demo\nfun f(a: Any) = |if (a is String) 1 else 2\n", KotlinInvertIfActionProvider()),
        )
    }

    @Test
    fun invertIfNeedsAnElseAndLeavesChainsAlone() {
        assertTrue(titles("package demo\nfun f(a: Boolean) {\n    |if (a) one()\n}\n", KotlinInvertIfActionProvider()).isEmpty())
        assertTrue(
            titles(
                "package demo\nfun f(a: Int) {\n    |if (a == 1) one() else if (a == 2) two() else three()\n}\n",
                KotlinInvertIfActionProvider(),
            ).isEmpty(),
        )
    }

    @Test
    fun invertIfIsNotOfferedInsideTheBranches() {
        assertTrue(
            titles(
                "package demo\nfun f(a: Boolean) {\n    if (a) {\n        on|e()\n    } else {\n        two()\n    }\n}\n",
                KotlinInvertIfActionProvider(),
            ).isEmpty(),
        )
    }

    // ---- flip -------------------------------------------------------------------------------------

    @Test
    fun flipTurnsAComparisonAround() {
        assertEquals(
            "package demo\nfun f(a: Int, b: Int) = b > a\n",
            apply("package demo\nfun f(a: Int, b: Int) = a |< b\n", KotlinFlipBinaryActionProvider(), "Flip '<'"),
        )
    }

    @Test
    fun flipSwapsEqualityOperands() {
        assertEquals(
            "package demo\nfun f(a: Int?) = null == a\n",
            apply("package demo\nfun f(a: Int?) = a =|= null\n", KotlinFlipBinaryActionProvider(), "Flip '=='"),
        )
    }

    @Test
    fun flipIsOnlyOfferedOnTheOperator() {
        assertTrue(titles("package demo\nfun f(a: Int, b: Int) = |a < b\n", KotlinFlipBinaryActionProvider()).isEmpty())
    }

    @Test
    fun flipSkipsSubtractionAndStringConcatenation() {
        assertTrue(titles("package demo\nfun f(a: Int, b: Int) = a |- b\n", KotlinFlipBinaryActionProvider()).isEmpty())
        assertTrue(titles("package demo\nfun f(a: Int) = \"n=\" |+ a\n", KotlinFlipBinaryActionProvider()).isEmpty())
    }

    // ---- De Morgan --------------------------------------------------------------------------------

    @Test
    fun deMorganConvertsAConjunction() {
        assertEquals(
            "package demo\nfun f(a: Boolean, b: Int) = !(!a || b != 1)\n",
            apply("package demo\nfun f(a: Boolean, b: Int) = a |&& b == 1\n", KotlinDeMorganActionProvider(), "Replace '&&' with '||'"),
        )
    }

    @Test
    fun deMorganCancelsAnOuterNegation() {
        assertEquals(
            "package demo\nfun f(a: Boolean, b: Boolean, c: Boolean) = !a && !b && !c\n",
            apply(
                "package demo\nfun f(a: Boolean, b: Boolean, c: Boolean) = !(a ||| b || c)\n",
                KotlinDeMorganActionProvider(),
                "Replace '||' with '&&'",
            ),
        )
    }

    // ---- concatenation to template ----------------------------------------------------------------

    @Test
    fun concatenationBecomesATemplate() {
        assertEquals(
            "package demo\nfun f(name: String, n: Int) = \"Hi \$name, you are \${n + 1}!\"\n",
            apply(
                "package demo\nfun f(name: String, n: Int) = \"Hi \" |+ name + \", you are \" + (n + 1) + \"!\"\n",
                KotlinConcatToTemplateActionProvider(),
            ),
        )
    }

    @Test
    fun aNameGluedToFollowingLettersGetsBraces() {
        assertEquals(
            "package demo\nfun f(n: Int) = \"\${n}px wide, \${n.toLong()} 3\"\n",
            apply(
                "package demo\nfun f(n: Int) = \"\" |+ n + \"px wide, \" + n.toLong() + \" \" + 3\n",
                KotlinConcatToTemplateActionProvider(),
            ),
        )
    }

    @Test
    fun concatenationNeedsALeadingStringLiteral() {
        assertTrue(titles("package demo\nfun f(a: Int, b: Int) = a |+ b\n", KotlinConcatToTemplateActionProvider()).isEmpty())
        assertTrue(titles("package demo\nfun f(a: Int) = a |+ \"x\"\n", KotlinConcatToTemplateActionProvider()).isEmpty())
    }

    // ---- if to when -------------------------------------------------------------------------------

    @Test
    fun ifChainOnOneNameBecomesAWhenWithSubject() {
        assertEquals(
            "package demo\nfun f(x: Any) {\n    when (x) {\n        1, 2 -> one()\n        is String -> {\n            two()\n            three()\n        }\n" +
                "        else -> four()\n    }\n}\n",
            apply(
                "package demo\nfun f(x: Any) {\n    |if (x == 1 || x == 2) {\n        one()\n    } else if (x is String) {\n        two()\n        three()\n" +
                    "    } else {\n        four()\n    }\n}\n",
                KotlinIfWhenActionProvider(),
            ),
        )
    }

    @Test
    fun ifChainOnMixedConditionsBecomesASubjectlessWhen() {
        assertEquals(
            "package demo\nfun f(a: Boolean, b: Boolean) = when {\n    a -> 1\n    b -> 2\n    else -> 3\n}\n",
            apply("package demo\nfun f(a: Boolean, b: Boolean) = |if (a) 1 else if (b) 2 else 3\n", KotlinIfWhenActionProvider()),
        )
    }

    @Test
    fun ifToWhenIsOfferedOnTheHeadOfTheChainOnly() {
        assertTrue(
            titles("package demo\nfun f(a: Boolean, b: Boolean) = if (a) 1 else |if (b) 2 else 3\n", KotlinIfWhenActionProvider()).isEmpty(),
        )
        assertTrue(titles("package demo\nfun f(a: Boolean) {\n    |if (a) one()\n}\n", KotlinIfWhenActionProvider()).isEmpty())
    }

    // ---- when to if -------------------------------------------------------------------------------

    @Test
    fun whenWithSubjectBecomesAnIfChain() {
        assertEquals(
            "package demo\nfun f(x: Any) = if (x == 1 || x == 2) \"low\"\nelse if (x is String) \"text\"\nelse if (x in 3..9) \"mid\"\nelse \"other\"\n",
            apply(
                "package demo\nfun f(x: Any) = |when (x) {\n    1, 2 -> \"low\"\n    is String -> \"text\"\n    in 3..9 -> \"mid\"\n    else -> \"other\"\n}\n",
                KotlinIfWhenActionProvider(),
            ),
        )
    }

    @Test
    fun whenWithBlocksBecomesABracedChain() {
        assertEquals(
            "package demo\nfun f(a: Boolean, b: Boolean) {\n    if (a) {\n        one()\n        two()\n    } else if (b) {\n        three()\n    } else {\n        four()\n    }\n}\n",
            apply(
                "package demo\nfun f(a: Boolean, b: Boolean) {\n    |when {\n        a -> {\n            one()\n            two()\n        }\n        b -> three()\n" +
                    "        else -> four()\n    }\n}\n",
                KotlinIfWhenActionProvider(),
            ),
        )
    }

    @Test
    fun whenOnACallSubjectIsLeftAlone() {
        assertTrue(
            titles("package demo\nfun g() = 1\nfun f() = |when (g()) {\n    1 -> 1\n    else -> 2\n}\n", KotlinIfWhenActionProvider()).isEmpty(),
        )
    }

    // ---- split and join ---------------------------------------------------------------------------

    @Test
    fun splitWritesTheInferredType() {
        assertEquals(
            "package demo\nfun f() {\n    val count: Int\n    count = 1 + 2\n    println(count)\n}\n",
            apply("package demo\nfun f() {\n    val |count = 1 + 2\n    println(count)\n}\n", KotlinSplitJoinDeclarationActionProvider()),
        )
    }

    @Test
    fun splitKeepsADeclaredType() {
        assertEquals(
            "package demo\nfun f() {\n    val count: Long\n    count = 1\n}\n",
            apply("package demo\nfun f() {\n    val |count: Long = 1\n}\n", KotlinSplitJoinDeclarationActionProvider()),
        )
    }

    @Test
    fun joinFoldsTheNextAssignmentIn() {
        assertEquals(
            "package demo\nfun f() {\n    val count: Int = 1 + 2\n}\n",
            apply("package demo\nfun f() {\n    val |count: Int\n    count = 1 + 2\n}\n", KotlinSplitJoinDeclarationActionProvider()),
        )
    }

    @Test
    fun splitIsForLocalsOnly() {
        assertTrue(titles("package demo\nval |count = 1\n", KotlinSplitJoinDeclarationActionProvider()).isEmpty())
    }

    // ---- trailing lambda --------------------------------------------------------------------------

    @Test
    fun lambdaMovesOutOfTheParentheses() {
        assertEquals(
            "package demo\nfun f(xs: List<Int>) = xs.fold(0) { a, b -> a + b }\n",
            apply("package demo\nfun f(xs: List<Int>) = xs.fo|ld(0, { a, b -> a + b })\n", KotlinTrailingLambdaActionProvider()),
        )
        assertEquals(
            "package demo\nfun f(xs: List<Int>) = xs.map { it + 1 }\n",
            apply("package demo\nfun f(xs: List<Int>) = xs.ma|p({ it + 1 })\n", KotlinTrailingLambdaActionProvider()),
        )
    }

    @Test
    fun lambdaMovesIntoTheParentheses() {
        assertEquals(
            "package demo\nfun f(xs: List<Int>) = xs.fold(0, { a, b -> a + b })\n",
            apply("package demo\nfun f(xs: List<Int>) = xs.fo|ld(0) { a, b -> a + b }\n", KotlinTrailingLambdaActionProvider()),
        )
        assertEquals(
            "package demo\nfun f(xs: List<Int>) = xs.map({ it + 1 })\n",
            apply("package demo\nfun f(xs: List<Int>) = xs.ma|p { it + 1 }\n", KotlinTrailingLambdaActionProvider()),
        )
    }

    @Test
    fun trailingLambdaIsNotOfferedFromInsideTheBody() {
        assertTrue(
            titles("package demo\nfun f(xs: List<Int>) = xs.map { it +| 1 }\n", KotlinTrailingLambdaActionProvider()).isEmpty(),
        )
    }

    // ---- inline variable -------------------------------------------------------------------------

    @Test
    fun inlineReplacesEveryUseAndDropsTheDeclaration() {
        assertEquals(
            "package demo\nfun f(a: Int) {\n    println(a.toString())\n    println(\"got \${a.toString()}\")\n}\n",
            apply(
                "package demo\nfun f(a: Int) {\n    val |text = a.toString()\n    println(text)\n    println(\"got \$text\")\n}\n",
                KotlinInlineVariableActionProvider(),
            ),
        )
    }

    @Test
    fun inlineFromAUseParenthesizesWhereTheValueCouldRegroup() {
        assertEquals(
            "package demo\nfun f(a: Int, b: Int) {\n    println((a + b) * 2)\n    println(a + b)\n}\n",
            apply(
                "package demo\nfun f(a: Int, b: Int) {\n    val sum = a + b\n    println(su|m * 2)\n    println(sum)\n}\n",
                KotlinInlineVariableActionProvider(),
            ),
        )
    }

    @Test
    fun inlineLeavesMemberAndArgumentNamesAlone() {
        assertEquals(
            "package demo\nclass P(val size: Int)\nfun g(size: Int) = size\nfun f(p: P) {\n    println(p.size + g(size = 3))\n}\n",
            apply(
                "package demo\nclass P(val size: Int)\nfun g(size: Int) = size\nfun f(p: P) {\n    val |size = 3\n    println(p.size + g(size = size))\n}\n",
                KotlinInlineVariableActionProvider(),
            ),
        )
    }

    @Test
    fun inlineDeclinesWhenTheNameIsReassignedOrRedeclared() {
        assertTrue(
            titles("package demo\nfun f() {\n    var |n = 1\n    n = 2\n    println(n)\n}\n", KotlinInlineVariableActionProvider()).isEmpty(),
        )
        assertTrue(
            titles(
                "package demo\nfun f(xs: List<Int>) {\n    val |n = 1\n    println(n)\n    xs.forEach { n -> println(n) }\n}\n",
                KotlinInlineVariableActionProvider(),
            ).isEmpty(),
        )
    }

    @Test
    fun inlineIsNotOfferedOnAParameterOrAnUnusedLocal() {
        assertTrue(titles("package demo\nfun f(n: Int) {\n    println(|n)\n}\n", KotlinInlineVariableActionProvider()).isEmpty())
        assertTrue(titles("package demo\nfun f() {\n    val |n = 1\n}\n", KotlinInlineVariableActionProvider()).isEmpty())
    }

    // ---- argument names --------------------------------------------------------------------------

    @Test
    fun argumentNamesAreAddedToEveryPositionalArgument() {
        assertEquals(
            "package demo\nfun box(width: Int, height: Int, label: String) {}\nfun f() {\n    box(width = 1, height = 2, label = \"a\")\n}\n",
            apply(
                "package demo\nfun box(width: Int, height: Int, label: String) {}\nfun f() {\n    bo|x(1, height = 2, \"a\")\n}\n",
                KotlinArgumentNamesActionProvider(),
            ),
        )
    }

    @Test
    fun argumentNamesSkipVarargsAndAlreadyNamedCalls() {
        assertTrue(titles("package demo\nfun f() {\n    listO|f(1, 2)\n}\n", KotlinArgumentNamesActionProvider()).isEmpty())
        assertTrue(
            titles(
                "package demo\nfun box(width: Int) {}\nfun f() {\n    bo|x(width = 1)\n}\n",
                KotlinArgumentNamesActionProvider(),
            ).isEmpty(),
        )
    }

    // ---- lambda to reference ---------------------------------------------------------------------

    @Test
    fun aForwardingLambdaBecomesAReference() {
        assertEquals(
            "package demo\nfun twice(n: Int) = n * 2\nfun f(xs: List<Int>) = xs.map(::twice)\n",
            apply("package demo\nfun twice(n: Int) = n * 2\nfun f(xs: List<Int>) = xs.map { tw|ice(it) }\n", KotlinLambdaToReferenceActionProvider()),
        )
        assertEquals(
            "package demo\nfun add(a: Int, b: Int) = a + b\nfun f(xs: List<Int>) = xs.fold(0, ::add)\n",
            apply(
                "package demo\nfun add(a: Int, b: Int) = a + b\nfun f(xs: List<Int>) = xs.fold(0) { a, b -> ad|d(a, b) }\n",
                KotlinLambdaToReferenceActionProvider(),
            ),
        )
    }

    @Test
    fun aLambdaThatDoesMoreThanForwardIsLeftAlone() {
        val provider = KotlinLambdaToReferenceActionProvider()
        assertTrue(titles("package demo\nfun twice(n: Int) = n * 2\nfun f(xs: List<Int>) = xs.map { tw|ice(it + 1) }\n", provider).isEmpty())
        assertTrue(titles("package demo\nfun add(a: Int, b: Int) = a + b\nfun f(xs: List<Int>) = xs.fold(0) { a, b -> ad|d(b, a) }\n", provider).isEmpty())
        // Overloads: the reference might not pick the one the call did.
        assertTrue(
            titles(
                "package demo\nfun show(n: Int) = 1\nfun show(s: String) = 2\nfun f(xs: List<Int>) = xs.map { sh|ow(it) }\n",
                provider,
            ).isEmpty(),
        )
    }

    // ---- inline function -------------------------------------------------------------------------

    @Test
    fun inlineFunctionSubstitutesArgumentsAndDropsTheDeclaration() {
        assertEquals(
            "package demo\n\nfun f(a: Int) {\n    println((a + 1) * 2)\n    println((3 * 2) + 1)\n}\n",
            apply(
                "package demo\n\nprivate fun dou|ble(n: Int) = n * 2\n\nfun f(a: Int) {\n    println(double(a + 1))\n    println(double(3) + 1)\n}\n",
                KotlinInlineFunctionActionProvider(),
            ),
        )
    }

    @Test
    fun inlineFunctionTakesASingleReturnAndNamedArguments() {
        assertEquals(
            "package demo\n\nfun f() = (2 - 1) * 3\n",
            apply(
                "package demo\n\nprivate fun di|ff(a: Int, b: Int): Int {\n    return a - b\n}\n\nfun f() = diff(b = 1, a = 2) * 3\n",
                KotlinInlineFunctionActionProvider(),
            ),
        )
    }

    @Test
    fun inlineFunctionDeclinesWhatItCannotDoSafely() {
        val provider = KotlinInlineFunctionActionProvider()
        // Public: callers may be in other files.
        assertTrue(titles("package demo\nfun dou|ble(n: Int) = n * 2\nfun f() = double(1)\n", provider).isEmpty())
        // The argument would be evaluated twice.
        assertTrue(titles("package demo\nfun g() = 1\nprivate fun s|q(n: Int) = n * n\nfun f() = sq(g())\n", provider).isEmpty())
        // More than one expression.
        assertTrue(
            titles("package demo\nprivate fun lo|g(n: Int): Int {\n    println(n)\n    return n\n}\nfun f() = log(1)\n", provider).isEmpty(),
        )
        // Recursive.
        assertTrue(titles("package demo\nprivate fun fa|ct(n: Int): Int = if (n < 2) 1 else n * fact(n - 1)\nfun f() = fact(3)\n", provider).isEmpty())
    }

    // ---- harness ----------------------------------------------------------------------------------

    private fun titles(code: String, provider: ActionProvider): List<String> = runBlocking {
        val (clean, offset) = split(code)
        provider.actions(contextFor(clean, offset)).map { it.title }
    }

    private fun apply(code: String, provider: ActionProvider, title: String? = null): String = runBlocking {
        val (clean, offset) = split(code)
        val ctx = contextFor(clean, offset)
        val fixes = provider.actions(ctx)
        val fix = when {
            title != null -> fixes.firstOrNull { it.title == title }
                ?: error("no intention titled \"$title\"; offered ${fixes.map { f -> f.title }}")
            else -> fixes.singleOrNull() ?: error("expected one intention, got ${fixes.map { f -> f.title }}")
        }
        val edits = fix.computeEdits(Ctx(ctx.target)).edits.values.flatten()
        val sb = StringBuilder(clean)
        for (e in edits.sortedByDescending { it.offset }) {
            sb.replace(e.offset, e.offset + e.oldLength, e.newText.toString())
        }
        sb.toString()
    }

    private fun split(code: String): Pair<String, Int> {
        val at = code.indexOf('|')
        require(at >= 0) { "the fixture must mark the caret with |" }
        return code.removeRange(at, at + 1) to at
    }

    private suspend fun contextFor(code: String, offset: Int): EditorActionContext {
        val doc = SnippetDoc(code, DiskFile(srcDir.resolve("Use.kt")))
        val parsed = analyzer.incrementalParser.parseFull(doc)
        analyzer.analyze(doc.file)
        return EditorActionContext.of(
            Target(parsed, doc.file, analyzer),
            TextRange(offset, offset),
            KotlinLanguageBackend.LANGUAGE_ID,
        )
    }

    private class Target(
        override val parsed: ParsedFile,
        override val file: VirtualFile,
        override val resolver: SourceAnalyzer,
    ) : AnalysisTarget {
        override val documentVersion = 1L
        override val index: IndexService get() = error("the intentions under test do not query the index")
        override val module: Module get() = error("the intentions under test do not read the module")
        override fun checkCanceled() {}
    }

    private class Ctx(override val target: AnalysisTarget) : FixContext {
        override fun checkCanceled() {}
    }

    companion object {
        val srcDir: Path = tempProject(mapOf("Local.kt" to "package demo\nfun one() {}\nfun two() {}\nfun three() {}\nfun four() {}\n"))
        val analyzer = KotlinSourceAnalyzer(fakeContext(srcDir))
    }
}
