package dev.ide.lang.kotlin

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.index.IndexService
import dev.ide.lang.SourceAnalyzer
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.dom.TextRange
import dev.ide.lang.kotlin.analysis.KotlinBracesActionProvider
import dev.ide.lang.kotlin.analysis.KotlinExplicitTypeActionProvider
import dev.ide.lang.kotlin.analysis.KotlinExtractFunctionActionProvider
import dev.ide.lang.kotlin.analysis.KotlinGenerateEqualsActionProvider
import dev.ide.lang.kotlin.analysis.KotlinGenerateToStringActionProvider
import dev.ide.lang.kotlin.analysis.KotlinFunctionBodyActionProvider
import dev.ide.lang.kotlin.analysis.KotlinIntroduceVariableActionProvider
import dev.ide.lang.kotlin.analysis.KotlinSurroundActionProvider
import dev.ide.lang.kotlin.analysis.KotlinUnwrapActionProvider
import dev.ide.model.Module
import dev.ide.vfs.VirtualFile
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Kotlin caret intentions, each driven the way the engine drives it: build the shared
 * [EditorActionContext] for a caret, ask one provider what it offers, then apply the chosen fix's edits.
 *
 * The caret is written as `|` in the fixture and stripped before parsing.
 */
class KotlinEditorActionsTest {

    // ---- surround with ----------------------------------------------------------------------------

    @Test
    fun composeLayoutsSurroundOnlyComposableCode() {
        val composable = "package demo\n\nimport androidx.compose.runtime.Composable\n\n@Composable\nfun Screen() {\n    Text(\"hi\")|\n}\n"
        val offered = titles(composable, KotlinSurroundActionProvider())
        assertTrue(offered.containsAll(listOf("Surround with Row", "Surround with Column", "Surround with Box")), "got $offered")
        val plain = titles("package demo\nfun f() {\n    println(\"hi\")|\n}\n", KotlinSurroundActionProvider())
        assertTrue(plain.none { it.endsWith("Row") || it.endsWith("Column") || it.endsWith("Box") }, "a plain function lays out nothing; got $plain")
        // A lambda counts: it may be a composable's content (`setContent { }`).
        val inLambda = titles("package demo\nfun f() {\n    run {\n        println(\"hi\")|\n    }\n}\n", KotlinSurroundActionProvider())
        assertTrue("Surround with Column" in inLambda, "got $inLambda")
    }

    @Test
    fun composeLayoutSurroundWrapsAndImports() {
        val result = apply(
            "package demo\n\nimport androidx.compose.runtime.Composable\n\n@Composable\nfun Screen() {\n    Text(\"hi\")|\n}\n",
            KotlinSurroundActionProvider(),
            "Surround with Column",
        )
        assertEquals(
            "package demo\n\nimport androidx.compose.runtime.Composable\nimport androidx.compose.foundation.layout.Column\n\n" +
                "@Composable\nfun Screen() {\n    Column {\n        Text(\"hi\")\n    }\n}\n",
            result,
        )
    }

    @Test
    fun surroundWrapsTheStatementAtTheCaret() {
        val result = apply(
            "package demo\nfun f() {\n    println(\"hi\")|\n}\n",
            KotlinSurroundActionProvider(),
            "Surround with 'if'",
        )
        assertEquals(
            "package demo\nfun f() {\n    if (true) {\n        println(\"hi\")\n    }\n}\n",
            result,
        )
    }

    @Test
    fun surroundOffersEachWrapper() {
        val titles = titles("package demo\nfun f() {\n    println(\"hi\")|\n}\n", KotlinSurroundActionProvider())
        assertEquals(
            listOf("Surround with 'if'", "Surround with 'try/catch'", "Surround with 'run'"),
            titles,
        )
    }

    @Test
    fun surroundWithTryCatchKeepsTheStatementIndent() {
        val result = apply(
            "package demo\nfun f() {\n    println(\"hi\")|\n}\n",
            KotlinSurroundActionProvider(),
            "Surround with 'try/catch'",
        )
        assertEquals(
            "package demo\nfun f() {\n    try {\n        println(\"hi\")\n    } catch (e: Exception) {\n" +
                "        throw e\n    }\n}\n",
            result,
        )
    }

    @Test
    fun surroundIsNotOfferedOutsideAFunctionBody() {
        assertTrue(titles("package demo\n|\nfun f() {}\n", KotlinSurroundActionProvider()).isEmpty())
    }

    // The fixtures below mark a selection with [ and ], and hold the body of one function.

    private fun inFunction(body: String) = "package demo\nfun g() = 1\nfun use(a: Any?) {}\nfun f(c: Boolean) {\n$body\n}\n"

    private fun surround(body: String, wrapper: String): String =
        applyRange(inFunction(body), KotlinSurroundActionProvider(), "Surround with '$wrapper'")

    @Test
    fun aSelectionOffersEveryWrapper() {
        assertEquals(
            listOf("if", "if/else", "try/catch", "try/finally", "try/catch/finally", "for", "while", "do/while", "run")
                .map { "Surround with '$it'" },
            titlesRange(inFunction("    [use(1)]"), KotlinSurroundActionProvider()),
        )
    }

    @Test
    fun surroundWritesEachWrapper() {
        val expected = mapOf(
            "if/else" to "    if (true) {\n        use(1)\n    } else {\n\n    }",
            "try/finally" to "    try {\n        use(1)\n    } finally {\n\n    }",
            "try/catch/finally" to "    try {\n        use(1)\n    } catch (e: Exception) {\n        throw e\n    } finally {\n\n    }",
            "for" to "    for (item in items) {\n        use(1)\n    }",
            "while" to "    while (true) {\n        use(1)\n    }",
            "do/while" to "    do {\n        use(1)\n    } while (true)",
        )
        for ((wrapper, code) in expected) assertEquals(inFunction(code), surround("    [use(1)]", wrapper))
    }

    @Test
    fun surroundTakesWholeStatementsFromAnyPartOfThem() {
        val expected = inFunction("    use(0)\n    if (true) {\n        use(1)\n\n        use(2)\n    }\n    use(3)")
        // Part of the first and of the last, then whole lines with the line break after them.
        assertEquals(expected, surround("    use(0)\n    us[e(1)\n\n    us]e(2)\n    use(3)", "if"))
        assertEquals(expected, surround("    use(0)\n[    use(1)\n\n    use(2)\n]    use(3)", "if"))
    }

    @Test
    fun surroundStaysInTheInnermostBlock() {
        assertEquals(
            inFunction("    run {\n        if (true) {\n            use(1)\n            use(2)\n        }\n    }"),
            surround("    run {\n[        use(1)\n        use(2)\n]    }", "if"),
        )
    }

    @Test
    fun surroundKeepsCommentsSelectedWithTheCode() {
        assertEquals(
            inFunction("    if (true) {\n        // before\n        use(1) // after\n    }"),
            surround("[    // before\n    use(1) // aft]er", "if"),
        )
    }

    @Test
    fun surroundLeavesTheContentOfARawStringAlone() {
        val raw = "    use(\"\"\"\n  a\n\n b\"\"\")"
        assertEquals(inFunction("    if (true) {\n    $raw\n    }"), surround("[$raw]", "if"))
    }

    @Test
    fun aDeclarationUsedLaterMovesOutOfTheWrapper() {
        assertEquals(
            inFunction("    val a: Int\n    if (true) {\n        a = g()\n        use(1)\n    } else {\n\n    }\n    use(a)"),
            surround("[    val a = g()\n    use(1)]\n    use(a)", "if/else"),
        )
        assertEquals(
            inFunction("    var a: Int = 0\n    if (true) {\n        a = g()\n    }\n    use(a)"),
            surround("[    var a = g()]\n    use(a)", "if"),
        )
        assertEquals(
            inFunction("    fun h() = 2\n    if (true) {\n        use(1)\n    }\n    h()"),
            surround("[    fun h() = 2\n    use(1)]\n    h()", "if"),
        )
    }

    @Test
    fun aLastDeclarationIsInitializedFromTheWrapper() {
        assertEquals(
            inFunction("    val a = try {\n        use(1)\n        g()\n    } catch (e: Exception) {\n        throw e\n    }\n    use(a)"),
            surround("[    use(1)\n    val a = g()]\n    use(a)", "try/catch"),
        )
        assertEquals(
            inFunction("    val (a, b) = run {\n        1 to 2\n    }\n    use(a)"),
            surround("[    val (a, b) = 1 to 2]\n    use(a)", "run"),
        )
    }

    @Test
    fun aDeclarationMovesOutOfALayoutWhole() {
        // The layout's lambda cannot assign a `val` declared above it.
        assertEquals(
            inFunction("    run {\n        val a = g()\n        val b = a + 1\n        Column {\n            use(1)\n            use(b)\n        }\n        use(b)\n    }"),
            applyRange(
                inFunction("    run {\n[        val a = g()\n        use(1)\n        val b = a + 1\n        use(b)]\n        use(b)\n    }"),
                KotlinSurroundActionProvider(), "Surround with Column",
            ).replace("\nimport androidx.compose.foundation.layout.Column\n", ""),
        )
    }

    @Test
    fun surroundTakesACommentThatOpensALambda() {
        assertEquals(
            inFunction("    run {\n        if (true) {\n            // why\n            use(1)\n        }\n    }"),
            surround("    run {\n[        // why\n        use(1)\n]    }", "if"),
        )
    }

    @Test
    fun aDeclarationNobodyUsesLaterStaysInside() {
        assertEquals(
            inFunction("    if (true) {\n        val a = g()\n        use(a)\n    }\n    use(1)"),
            surround("[    val a = g()\n    use(a)]\n    use(1)", "if"),
        )
    }

    // ---- unwrap -----------------------------------------------------------------------------------

    private fun unwrap(body: String, title: String): String =
        apply(inFunction(body), KotlinUnwrapActionProvider(), title)

    private fun unwrapTitles(body: String) = titles(inFunction(body), KotlinUnwrapActionProvider())

    @Test
    fun unwrapKeepsWhatIsInside() {
        val body = " {\n        // why\n        us|e(1)\n\n        if (c) {\n            use(2)\n        }\n        // end\n    }"
        val kept = inFunction("    use(0)\n    // why\n    use(1)\n\n    if (c) {\n        use(2)\n    }\n    // end\n    use(3)")
        val heads = mapOf("if" to "if (c)", "for" to "for (i in 0..1)", "while" to "while (c)", "run" to "run", "let" to "g().let")
        for ((name, head) in heads) {
            assertEquals(kept, unwrap("    use(0)\n    $head$body\n    use(3)", "Unwrap '$name'"))
        }
        assertEquals(kept, unwrap("    use(0)\n    do$body while (c)\n    use(3)", "Unwrap 'do'"))
        assertEquals(kept, unwrap("    use(0)\n    try$body catch (e: Exception) {\n    }\n    use(3)", "Unwrap 'try'"))
        assertEquals(kept, unwrap("    use(0)\n    g().let { x ->${body.removePrefix(" {")}\n    use(3)", "Unwrap 'let'"))
    }

    @Test
    fun unwrapHandlesOneLineAndUnbracedBodies() {
        assertEquals(inFunction("    use(1)"), unwrap("    if (c) { us|e(1) }", "Unwrap 'if'"))
        assertEquals(inFunction("    use(1)"), unwrap("    if (c) us|e(1)", "Unwrap 'if'"))
    }

    @Test
    fun unwrapLeavesTheContentOfARawStringAlone() {
        val raw = "use(\"\"\"\n            a\n\"\"\")"
        assertEquals(inFunction("    $raw"), unwrap("    if (|c) {\n        $raw\n    }", "Unwrap 'if'"))
    }

    @Test
    fun theElseBranchUnwrapsOrGoes() {
        val code = "    if (c) {\n        use(1)\n    } else {\n        us|e(2)\n    }"
        assertEquals(listOf("Unwrap 'else'", "Remove 'else'"), unwrapTitles(code))
        assertEquals(inFunction("    use(2)"), unwrap(code, "Unwrap 'else'"))
        assertEquals(inFunction("    if (c) {\n        use(1)\n    }"), unwrap(code, "Remove 'else'"))
    }

    @Test
    fun anElseIfUnwrapsToAnElse() {
        assertEquals(
            inFunction("    if (c) {\n        use(1)\n    } else {\n        use(2)\n        use(3)\n    }"),
            unwrap("    if (c) {\n        use(1)\n    } else if (!c) {\n        us|e(2)\n        use(3)\n    }", "Unwrap 'if'"),
        )
    }

    @Test
    fun aValueUnwrapsOnlyToOneExpression() {
        assertEquals(inFunction("    val x = g()"), unwrap("    val x = if (c) { g|() } else { 2 }", "Unwrap 'if'"))
        assertEquals(inFunction("    val x = 2 * (g() + 1)"), unwrap("    val x = 2 * run { g|() + 1 }", "Unwrap 'run'"))
        // Its `else` has to stay, and two statements are not a value.
        assertEquals(listOf("Unwrap 'else'"), unwrapTitles("    val x = if (c) { 1 } else { g|() }"))
        assertEquals(emptyList(), unwrapTitles("    val x = run { us|e(1); g() }"))
        assertEquals(emptyList(), unwrapTitles("    val x = run { g|() /* why */ }"))
        assertEquals(emptyList(), unwrapTitles("    val x = if (|c) { }"))
    }

    @Test
    fun unwrapKeepsWhatIsCalledOnTheResult() {
        assertEquals(inFunction("    val s = g().toString()"), unwrap("    val s = run { g|() }.toString()", "Unwrap 'run'"))
        assertEquals(inFunction("    g().toString()"), unwrap("    run { g|() }.toString()", "Unwrap 'run'"))
        assertEquals(inFunction("    val s = use(1)"), unwrap("    val s = g().let { us|e(1) }", "Unwrap 'let'"))
    }

    @Test
    fun unwrappingATryKeepsWhatFinallyDoes() {
        val code = "    try {\n        us|e(1)\n    } finally {\n        use(2)\n    }"
        assertEquals(inFunction("    use(1)\n    use(2)"), unwrap(code, "Unwrap 'try'"))
    }

    @Test
    fun catchAndFinallyGoOnlyWhenTheTryStaysValid() {
        val both = "    try {\n        use(1)\n    } catch (e: Exception) {\n        use(%s2)\n    } finally {\n        use(%s3)\n    }"
        assertEquals(
            inFunction("    try {\n        use(1)\n    } finally {\n        use(3)\n    }"),
            unwrap(both.format("|", ""), "Remove 'catch'"),
        )
        assertEquals(
            inFunction("    try {\n        use(1)\n    } catch (e: Exception) {\n        use(2)\n    }"),
            unwrap(both.format("", "|"), "Remove 'finally'"),
        )
        assertEquals(listOf("Unwrap 'try'"), unwrapTitles("    try {\n        use(1)\n    } catch (e: Exception) {\n        us|e(2)\n    }"))
    }

    @Test
    fun unwrapStopsAtTheFunctionAndAtALambdaValue() {
        assertEquals(emptyList(), unwrapTitles("    us|e(1)"))
        assertEquals(emptyList(), unwrapTitles("    if (c) {\n        fun h() {\n            us|e(1)\n        }\n    }"))
        assertEquals(emptyList(), unwrapTitles("    run {\n        use({ g|() })\n    }"))
    }

    // ---- introduce variable -----------------------------------------------------------------------

    @Test
    fun introduceVariableNamesTheValueAfterTheCall() {
        val result = apply(
            "package demo\nfun g() = 1\nfun f() {\n    println(g|())\n}\n",
            KotlinIntroduceVariableActionProvider(),
            "Introduce local variable 'g1'",
        )
        assertEquals(
            "package demo\nfun g() = 1\nfun f() {\n    val g1 = g()\n    println(g1)\n}\n",
            result,
        )
    }

    @Test
    fun introduceVariableIsNotOfferedOnABareName() {
        val titles = titles(
            "package demo\nfun f() {\n    val a = 1\n    println(a|)\n}\n",
            KotlinIntroduceVariableActionProvider(),
        )
        assertTrue(titles.isEmpty(), "a bare name reference is not worth extracting, got $titles")
    }

    @Test
    fun introduceVariableTakesTheWholeQualifiedCallNotItsReceiver() {
        val result = apply(
            "package demo\nfun f() {\n    println(\"a\".trim|())\n}\n",
            KotlinIntroduceVariableActionProvider(),
            null,
        )
        // The generated name is deduplicated against the buffer, and `trim` occurs in the expression
        // being replaced, so the fresh name is `trim1`.
        assertEquals(
            "package demo\nfun f() {\n    val trim1 = \"a\".trim()\n    println(trim1)\n}\n",
            result,
        )
    }

    // ---- function body form -----------------------------------------------------------------------

    @Test
    fun convertsASingleReturnBlockToAnExpressionBody() {
        val result = apply(
            "package demo\nfun |f(): Int {\n    return 1 + 2\n}\n",
            KotlinFunctionBodyActionProvider(),
            "Convert to expression body",
        )
        assertEquals("package demo\nfun f(): Int = 1 + 2\n", result)
    }

    @Test
    fun convertsAnExpressionBodyToABlock() {
        val result = apply(
            "package demo\nfun |f(): Int = 1 + 2\n",
            KotlinFunctionBodyActionProvider(),
            "Convert to block body",
        )
        assertEquals("package demo\nfun f(): Int {\n    return 1 + 2\n}\n", result)
    }

    @Test
    fun aMultiStatementBlockHasNoExpressionForm() {
        val titles = titles(
            "package demo\nfun |f(): Int {\n    println(\"x\")\n    return 1\n}\n",
            KotlinFunctionBodyActionProvider(),
        )
        assertTrue(titles.isEmpty(), "expected no conversion for a multi-statement body, got $titles")
    }

    @Test
    fun theConversionIsOfferedOnTheSignatureNotDeepInTheBody() {
        val titles = titles(
            "package demo\nfun f(): Int {\n    return 1 |+ 2\n}\n",
            KotlinFunctionBodyActionProvider(),
        )
        assertTrue(titles.isEmpty(), "expected nothing from inside the body, got $titles")
    }

    // ---- braces -----------------------------------------------------------------------------------

    @Test
    fun addsBracesToASingleStatementIfBranch() {
        val result = apply(
            "package demo\nfun f(b: Boolean) {\n    if (b) println|(\"y\")\n}\n",
            KotlinBracesActionProvider(),
            "Add braces to 'if'",
        )
        assertEquals(
            "package demo\nfun f(b: Boolean) {\n    if (b) {\n        println(\"y\")\n    }\n}\n",
            result,
        )
    }

    @Test
    fun removesBracesFromASingleStatementBlock() {
        val result = apply(
            "package demo\nfun f(b: Boolean) {\n    if (b) {\n        println|(\"y\")\n    }\n}\n",
            KotlinBracesActionProvider(),
            "Remove braces from 'if'",
        )
        assertEquals("package demo\nfun f(b: Boolean) {\n    if (b) println(\"y\")\n}\n", result)
    }

    @Test
    fun theElseBranchIsNamedAsElse() {
        val titles = titles(
            "package demo\nfun f(b: Boolean) {\n    if (b) println(\"y\") else println|(\"n\")\n}\n",
            KotlinBracesActionProvider(),
        )
        assertEquals(listOf("Add braces to 'else'"), titles)
    }

    @Test
    fun aLoopBodyIsNamedAfterItsLoop() {
        val titles = titles(
            "package demo\nfun f() {\n    for (i in 1..2) println|(i)\n}\n",
            KotlinBracesActionProvider(),
        )
        assertEquals(listOf("Add braces to 'for'"), titles)
    }

    @Test
    fun bracesAreNotRemovedAroundAMultiLineStatement() {
        val titles = titles(
            "package demo\nfun f(b: Boolean) {\n    if (b) {\n        println|(\n            \"y\",\n        )\n    }\n}\n",
            KotlinBracesActionProvider(),
        )
        assertTrue(titles.isEmpty(), "a multi-line statement should keep its braces, got $titles")
    }

    // ---- explicit type ----------------------------------------------------------------------------

    @Test
    fun specifiesTheInferredTypeOnADeclaration() {
        val result = apply(
            "package demo\nfun f() {\n    val a| = 1\n}\n",
            KotlinExplicitTypeActionProvider(),
            "Specify explicit type",
        )
        assertEquals("package demo\nfun f() {\n    val a: Int = 1\n}\n", result)
    }

    @Test
    fun removesAnExplicitType() {
        val result = apply(
            "package demo\nfun f() {\n    val a|: Int = 1\n}\n",
            KotlinExplicitTypeActionProvider(),
            "Remove explicit type",
        )
        assertEquals("package demo\nfun f() {\n    val a = 1\n}\n", result)
    }

    @Test
    fun theTypeIntentionIsOfferedOnlyOnTheName() {
        val titles = titles("package demo\nfun f() {\n    val a = |1\n}\n", KotlinExplicitTypeActionProvider())
        assertTrue(titles.isEmpty(), "expected nothing with the caret on the initializer, got $titles")
    }

    @Test
    fun aDeclarationWithNoInitializerCannotGainAType() {
        val titles = titles(
            "package demo\nclass C {\n    lateinit var a|\n}\n",
            KotlinExplicitTypeActionProvider(),
        )
        assertTrue(titles.isEmpty(), "nothing to infer from, got $titles")
    }

    // ---- generate members -------------------------------------------------------------------------

    @Test
    fun generatesEqualsAndHashCodeOverEveryProperty() {
        val result = apply(
            "package demo\nclass P(val a: Int, val b: String) {\n    |\n}\n",
            KotlinGenerateEqualsActionProvider(),
            "Generate 'equals()' and 'hashCode()'",
        )
        assertTrue("\n    override fun equals(other: Any?): Boolean {" in result, "member indent:\n$result")
        assertTrue("\n        if (this === other) return true" in result, "body indent:\n$result")
        assertTrue("if (other !is P) return false" in result, result)
        assertTrue("if (a != other.a) return false" in result, result)
        assertTrue("if (b != other.b) return false" in result, result)
        assertTrue("override fun hashCode(): Int {" in result, result)
        // `Any?.hashCode()` needs a null-safe call, and the first property seeds the accumulator.
        assertTrue("var result = (a?.hashCode() ?: 0)" in result, result)
        assertTrue("result = 31 * result + (b?.hashCode() ?: 0)" in result, result)
    }

    @Test
    fun generatesToStringInTheDataClassShape() {
        val result = apply(
            "package demo\nclass P(val a: Int) {\n    |\n}\n",
            KotlinGenerateToStringActionProvider(),
            "Generate 'toString()'",
        )
        assertTrue("""override fun toString(): String = "P(a=${'$'}a)"""" in result, result)
    }

    @Test
    fun aDataClassGetsThemFromTheCompiler() {
        val src = "package demo\ndata class P(val a: Int) {\n    |\n}\n"
        assertTrue(titles(src, KotlinGenerateEqualsActionProvider()).isEmpty())
        assertTrue(titles(src, KotlinGenerateToStringActionProvider()).isEmpty())
    }

    @Test
    fun anExistingMemberIsNotGeneratedTwice() {
        val src = "package demo\nclass P(val a: Int) {\n    override fun toString(): String = \"P\"\n    |\n}\n"
        assertTrue(titles(src, KotlinGenerateToStringActionProvider()).isEmpty())
    }

    @Test
    fun aBodylessClassGainsOneAroundTheGeneratedMember() {
        val result = apply(
            "package demo\nclass |P(val a: Int)\n",
            KotlinGenerateToStringActionProvider(),
            "Generate 'toString()'",
        )
        assertEquals(
            "package demo\nclass P(val a: Int) {\n    override fun toString(): String = \"P(a=${'$'}a)\"\n}\n",
            result,
        )
    }

    @Test
    fun bodyPropertiesCountAlongsideConstructorOnes() {
        val result = apply(
            "package demo\nclass P(val a: Int) {\n    val b: Int = 2\n    |\n}\n",
            KotlinGenerateToStringActionProvider(),
            "Generate 'toString()'",
        )
        assertTrue("P(a=${'$'}a, b=${'$'}b)" in result, result)
    }

    @Test
    fun nothingIsGeneratedInsideAFunctionBody() {
        val src = "package demo\nclass P(val a: Int) {\n    fun m() {\n        |\n    }\n}\n"
        assertTrue(titles(src, KotlinGenerateEqualsActionProvider()).isEmpty())
        assertTrue(titles(src, KotlinGenerateToStringActionProvider()).isEmpty())
    }

    @Test
    fun aPropertylessClassHasNothingToGenerate() {
        val src = "package demo\nclass P {\n    |\n}\n"
        assertTrue(titles(src, KotlinGenerateEqualsActionProvider()).isEmpty())
        assertTrue(titles(src, KotlinGenerateToStringActionProvider()).isEmpty())
    }

    // ---- extract function -------------------------------------------------------------------------

    @Test
    fun extractsSelectedStatementsIntoAPrivateFunction() {
        val result = applyRange(
            "package demo\nfun f() {\n[    println(\"a\")\n    println(\"b\")]\n}\n",
            KotlinExtractFunctionActionProvider(),
            "Extract function 'extracted'",
        )
        assertEquals(
            "package demo\nfun f() {\n    extracted()\n}\n\nprivate fun extracted() {\n" +
                "    println(\"a\")\n    println(\"b\")\n}\n",
            result,
        )
    }

    @Test
    fun aLocalTheSelectionReadsBecomesAParameter() {
        val result = applyRange(
            "package demo\nfun f() {\n    val n: Int = 1\n[    println(n)]\n}\n",
            KotlinExtractFunctionActionProvider(),
            "Extract function 'extracted'",
        )
        assertTrue("extracted(n)" in result, "expected the local passed as an argument:\n$result")
        assertTrue("private fun extracted(n: Int) {" in result, "expected a typed parameter:\n$result")
    }

    @Test
    fun aLocalDeclaredInsideAndUsedAfterIsNotExtractable() {
        // Handing the value back needs a return plus a declaration at the call site, so this is not offered.
        val titles = titlesRange(
            "package demo\nfun f() {\n[    val n = 1]\n    println(n)\n}\n",
            KotlinExtractFunctionActionProvider(),
        )
        assertTrue(titles.isEmpty(), "expected no extraction, got $titles")
    }

    @Test
    fun aLocalDeclaredAndUsedOnlyInsideNeedsNoParameter() {
        val result = applyRange(
            "package demo\nfun f() {\n[    val n = 1\n    println(n)]\n}\n",
            KotlinExtractFunctionActionProvider(),
            "Extract function 'extracted'",
        )
        assertTrue("private fun extracted() {" in result, "expected no parameters:\n$result")
        assertTrue("val n = 1" in result, result)
    }

    @Test
    fun aPartialSelectionWidensToWholeStatements() {
        val result = applyRange(
            "package demo\nfun f() {\n    prin[tln(\"a\")\n    printl]n(\"b\")\n}\n",
            KotlinExtractFunctionActionProvider(),
            "Extract function 'extracted'",
        )
        assertTrue("println(\"a\")\n    println(\"b\")" in result, "both statements expected:\n$result")
        assertTrue("    extracted()\n}" in result, "one call replaces both:\n$result")
    }

    @Test
    fun theNameIsDeduplicatedAgainstTheFile() {
        val result = applyRange(
            "package demo\nfun extracted() {}\nfun f() {\n[    println(\"a\")]\n}\n",
            KotlinExtractFunctionActionProvider(),
            "Extract function 'extracted1'",
        )
        assertTrue("private fun extracted1()" in result, result)
    }

    @Test
    fun extractIsNotOfferedWithoutASelection() {
        assertTrue(
            titles("package demo\nfun f() {\n    println|(\"a\")\n}\n", KotlinExtractFunctionActionProvider())
                .isEmpty(),
        )
    }

    // ---- harness ----------------------------------------------------------------------------------

    /** The intention titles [provider] offers at the `|` caret in [code]. */
    private fun titles(code: String, provider: ActionProvider): List<String> = runBlocking {
        val (clean, offset) = split(code)
        provider.actions(contextFor(clean, offset)).map { it.title }
    }

    /**
     * Apply the intention named [title] (or the only one, when null) at the `|` caret and return the
     * resulting text. Edits land descending by offset, which is the host's contract.
     */
    private fun apply(code: String, provider: ActionProvider, title: String?): String = runBlocking {
        val (clean, offset) = split(code)
        val ctx = contextFor(clean, offset)
        val fixes = provider.actions(ctx)
        val fix: QuickFix = when {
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

    /** The titles [provider] offers for the `[`..`]` selection in [code]. */
    private fun titlesRange(code: String, provider: ActionProvider): List<String> = runBlocking {
        val (clean, range) = splitRange(code)
        provider.actions(contextFor(clean, range.start, range.end)).map { it.title }
    }

    /** Apply the intention named [title] for the `[`..`]` selection and return the resulting text. */
    private fun applyRange(code: String, provider: ActionProvider, title: String): String = runBlocking {
        val (clean, range) = splitRange(code)
        val ctx = contextFor(clean, range.start, range.end)
        val fixes = provider.actions(ctx)
        val fix = fixes.firstOrNull { it.title == title }
            ?: error("no intention titled \"$title\"; offered ${fixes.map { f -> f.title }}")
        val edits = fix.computeEdits(Ctx(ctx.target)).edits.values.flatten()
        val sb = StringBuilder(clean)
        for (e in edits.sortedByDescending { it.offset }) {
            sb.replace(e.offset, e.offset + e.oldLength, e.newText.toString())
        }
        sb.toString()
    }

    private fun splitRange(code: String): Pair<String, TextRange> {
        val open = code.indexOf('[')
        require(open >= 0) { "the fixture must mark the selection with [ and ]" }
        val withoutOpen = code.removeRange(open, open + 1)
        val close = withoutOpen.indexOf(']')
        require(close >= 0) { "the fixture must close the selection with ]" }
        return withoutOpen.removeRange(close, close + 1) to TextRange(open, close)
    }

    private fun split(code: String): Pair<String, Int> {
        val at = code.indexOf('|')
        require(at >= 0) { "the fixture must mark the caret with |" }
        return code.removeRange(at, at + 1) to at
    }

    private suspend fun contextFor(code: String, offset: Int, end: Int = offset): EditorActionContext {
        val doc = SnippetDoc(code, DiskFile(srcDir.resolve("Use.kt")))
        val parsed = analyzer.incrementalParser.parseFull(doc)
        analyzer.analyze(doc.file)
        return EditorActionContext.of(
            Target(parsed, doc.file, analyzer),
            TextRange(offset, end),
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
        val srcDir: Path = tempProject(
            mapOf(
                "Local.kt" to "package demo\n",
                // Stand-ins that put Compose's layouts "on the classpath" for the surround-with-layout actions.
                "Layout.kt" to "package androidx.compose.foundation.layout\ninterface RowScope\n",
                "Composable.kt" to "package androidx.compose.runtime\nannotation class Composable\n",
            ),
        )
        val analyzer = KotlinSourceAnalyzer(fakeContext(srcDir))
    }
}
