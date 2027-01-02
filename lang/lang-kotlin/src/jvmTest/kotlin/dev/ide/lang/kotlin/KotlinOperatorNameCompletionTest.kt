package dev.ide.lang.kotlin

import dev.ide.lang.completion.CompletionItem
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The name of an `operator fun` being typed offers the operator conventions (`plus`, `get`, `invoke`, …), in
 * the states a class is actually in while it is being written: the function has no parameter list yet, and the
 * class body may not be closed.
 */
class KotlinOperatorNameCompletionTest {

    private fun items(code: String): List<CompletionItem> {
        val analyzer = KotlinSourceAnalyzer(fakeContext(srcDir, listOf(stdlibJarPath())))
        return runBlocking { analyzer.completeAtCaret(srcDir, "Use.kt", code) }.items
    }

    private fun labels(code: String): List<String> = items(code).map { it.label }

    @Test
    fun aMemberOperatorBeingNamedOffersTheConventions() {
        val n = labels("package demo\nclass Money(val cents: Int) {\n    operator fun p|\n}")
        assertTrue("plus" in n && "plusAssign" in n, "expected the operator names starting with p; got $n")
        assertFalse("package" in n, "a function's name is no place for a keyword; got $n")
    }

    /** As in the report: the class body is still open and the file ends after the name. */
    @Test
    fun theSameInAClassBodyThatIsNotClosedYet() {
        val n = labels("package demo\n  class Calss_1(name:String,age:Int){\n\n      operator fun p|\n\n")
        assertTrue("plus" in n && "plusAssign" in n, "expected the operator names starting with p; got $n")
        assertFalse("package" in n, "a function's name is no place for a keyword; got $n")
    }

    @Test
    fun withNothingTypedYetEveryConventionIsOffered() {
        val n = labels("package demo\nclass Money(val cents: Int) {\n    operator fun |\n}")
        assertTrue(listOf("plus", "minus", "get", "invoke", "compareTo", "contains").all { it in n }, "got $n")
    }

    @Test
    fun anExtensionOperatorIsNamedTheSameWay() {
        val n = labels("package demo\nclass Money(val cents: Int)\noperator fun Money.t|")
        assertTrue("times" in n, "expected `times`; got $n")
    }

    companion object {
        val srcDir: Path = tempProject(mapOf("Util.kt" to "package util\nclass Sample"))
    }
}
