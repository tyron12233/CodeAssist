package dev.ide.lang.kotlin

import dev.ide.lang.completion.ArgumentTail
import dev.ide.lang.completion.ArgumentTail.CLOSE_PAREN
import dev.ide.lang.completion.ArgumentTail.COMMA
import dev.ide.lang.completion.CompletionItem
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What Tab adds after a completed call argument, by the rules of IntelliJ's `SmartCompletionTailHandler`. */
class KotlinArgumentTailTest {

    private fun items(code: String): List<CompletionItem> =
        runBlocking { analyzer.completeAtCaret(srcDir, "U.kt", code) }.items

    /** The tail of the item inserting [insert] in the call [call], written in a function with a few values. */
    private fun tail(call: String, insert: String, params: String = "count: Int, name: String, maybe: Int?"): ArgumentTail? =
        inFile("package demo\nfun use($params) { $call }", insert)

    private fun inFile(code: String, insert: String): ArgumentTail? {
        val items = items(code)
        val item = items.firstOrNull { it.insertText == insert } ?: error("no `$insert` in ${items.map { it.insertText }.take(30)}")
        return item.argumentTail
    }

    @Test fun commaBeforeAnotherParameterAndCloserAfterTheLast() {
        assertEquals(COMMA, tail("two(cou|)", "count"))
        assertEquals(CLOSE_PAREN, tail("two(1, cou|)", "count"))
        assertEquals(COMMA, tail("two(cou|, 2)", "count"))
        assertEquals(COMMA, tail("two(cou|", "count"))
    }

    @Test fun optionalParametersLeaveItOpen() {
        assertNull(tail("optional(cou|)", "count"))
        assertEquals(CLOSE_PAREN, tail("optional(1, cou|)", "count"))
    }

    @Test fun varargsAndTrailingLambdasLeaveItOpen() {
        assertNull(tail("many(cou|)", "count"))
        assertNull(tail("manyAfter(cou|)", "count"))
        assertNull(tail("block(cou|)", "count"))
        assertEquals(CLOSE_PAREN, tail("block(1, onDone|)", "onDone", "count: Int, onDone: () -> Unit"))
    }

    @Test fun namedArgumentsCountWhatIsStillMissing() {
        assertEquals(COMMA, tail("two(b = cou|)", "count"))
        assertEquals(CLOSE_PAREN, tail("two(b = 1, a = cou|)", "count"))
        assertEquals(CLOSE_PAREN, tail("two(1, b = cou|)", "count"))
        assertNull(tail("optional(a = cou|)", "count"))
    }

    @Test fun overloadsHaveToAgree() {
        assertNull(tail("either(cou|)", "count"), "either(Int) ends, either(Int, Int) goes on")
        assertEquals(CLOSE_PAREN, tail("shown(nam|)", "name"), "every shown() takes one value")
        assertEquals(CLOSE_PAREN, tail("shown(cou|)", "count"))
    }

    @Test fun onlyTheEndOfAnArgumentCounts() {
        assertNull(tail("two(nam|.length)", "name"))
        assertEquals(COMMA, tail("two(name.leng|)", "length"))
        assertNull(tail("two(cou| + 1)", "count"))
        assertEquals(COMMA, tail("two(1 + cou|)", "count"))
        assertNull(tail("val x = cou|", "count"))
        assertNull(tail("run { cou| }", "count"))
    }

    @Test fun onlyAValueThatFitsFinishesTheArgument() {
        assertNull(tail("two(nam|)", "name"), "a String is no Int")
        assertNull(tail("two(may|)", "maybe"), "an Int? still needs something")
        assertNull(tail("tint(Shad|)", "Shade"), "a class name is the start of `Shade.Dark`")
        assertEquals(CLOSE_PAREN, tail("mark(Mark|)", "MarkObject"))
        assertNull(items("package demo\nfun use() { two(a|) }").first { it.insertText == "a = " }.argumentTail)
        assertNull(tail("two(::nex|)", "next"))
    }

    @Test fun callsAsArguments() {
        assertEquals(COMMA, tail("two(nex|)", "next()"))
        assertNull(tail("two(twic|)", "twice()"), "the caret goes inside its parentheses")
        assertNull(tail("two(nex|())", "next"))
        assertEquals(CLOSE_PAREN, tail("val n: String = shownAs(cou|)", "count"))
    }

    @Test fun genericParametersTakeAnything() {
        assertEquals(CLOSE_PAREN, tail("same(nam|)", "name"))
    }

    @Test fun constructorsAndDelegationCalls() {
        assertEquals(COMMA, tail("Point(cou|)", "count"))
        assertNull(tail("Size(cou|)", "count"), "its second parameter has a default")
        assertEquals(COMMA, inFile("package demo\nclass Sub(width: Int) : Point(wid|)", "width"))
        assertEquals(CLOSE_PAREN, inFile("package demo\nclass Sub(width: Int) : Point(1, wid|)", "width"))
    }

    @Test fun localFunctionsAndLiterals() {
        assertEquals(CLOSE_PAREN, tail("flag(tru|)", "true"))
        assertEquals(COMMA, tail("fun inner(a: Int, b: Int) {}; inner(cou|)", "count"))
    }

    companion object {
        val srcDir: Path = tempProject(
            mapOf(
                "Calls.kt" to """
                    package demo
                    fun two(a: Int, b: Int) {}
                    fun optional(a: Int, b: Int = 0) {}
                    fun many(vararg a: Int) {}
                    fun manyAfter(a: Int, vararg b: Int) {}
                    fun block(a: Int, body: () -> Unit) {}
                    fun either(a: Int) {}
                    fun either(a: Int, b: Int) {}
                    fun shown(a: String) {}
                    fun shown(a: Int) {}
                    fun shownAs(a: Int): String = ""
                    fun flag(on: Boolean) {}
                    enum class Shade { Dark }
                    fun tint(shade: Shade) {}
                    object MarkObject
                    fun mark(m: MarkObject) {}
                    fun next(): Int = 0
                    fun twice(a: Int): Int = a
                    fun <T> same(a: T): T = a
                    open class Point(x: Int, y: Int)
                    class Size(w: Int, h: Int = 0)
                """.trimIndent(),
            ),
        )
        val analyzer = KotlinSourceAnalyzer(fakeContext(srcDir))
    }
}
