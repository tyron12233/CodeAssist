package dev.ide.ui.editor

import dev.ide.ui.backend.UiFileSymbol
import kotlin.test.Test
import kotlin.test.assertEquals

class MethodSeparatorLinesTest {
    private val text = listOf(
        "class Box {",          // 0
        "    val size = 1",     // 1
        "",                     // 2
        "    fun first() {}",   // 3
        "",                     // 4
        "    /** Doc. */",      // 5
        "    @Deprecated",      // 6
        "    fun second() {}",  // 7
        "}",                    // 8
        "",                     // 9
        "fun top() {}",         // 10
    )
    private val source = text.joinToString("\n")

    private fun lines(vararg symbols: UiFileSymbol) = methodSeparatorLines(
        symbols.toList(),
        lineCount = text.size,
        lineOf = { offset -> source.substring(0, offset).count { it == '\n' } },
        lineText = { text[it] },
    ).toList()

    private fun symbol(name: String, kind: String) = UiFileSymbol(name, null, kind, source.indexOf(name), source.length, 0)

    @Test
    fun aSeparatorSitsAboveEachFunctionAndItsDocComment() {
        assertEquals(
            listOf(3, 5, 10),
            lines(symbol("Box", "class"), symbol("size", "field"), symbol("first", "method"), symbol("second", "method"), symbol("top", "method")),
        )
    }

    @Test
    fun theFirstMemberOfAClassGetsNone() {
        val single = listOf("class A {", "    fun only() {}", "}")
        val joined = single.joinToString("\n")
        val result = methodSeparatorLines(
            listOf(UiFileSymbol("only", null, "method", joined.indexOf("only"), joined.length, 1)),
            lineCount = single.size,
            lineOf = { offset -> joined.substring(0, offset).count { it == '\n' } },
            lineText = { single[it] },
        )
        assertEquals(emptyList(), result.toList())
    }
}
