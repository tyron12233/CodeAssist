package dev.ide.ui.editor

import dev.ide.ui.backend.UiFileSymbol
import kotlin.test.Test
import kotlin.test.assertEquals

class QuickDefinitionTest {
    private val text = "package demo\n\nclass Box {\n    fun area(): Int {\n        return 1\n    }\n\n    val size = 2\n}\n"

    @Test
    fun aDeclarationIsShownToItsEndWithoutItsIndent() {
        val name = text.indexOf("area")
        val end = text.indexOf("    }") + 5
        val symbols = listOf(
            UiFileSymbol("Box", null, "class", text.indexOf("Box"), text.length - 1, 0),
            UiFileSymbol("area", null, "method", name, end, 1),
        )
        assertEquals(4 to "fun area(): Int {\n    return 1\n}", definitionExcerpt(text, name, symbols))
    }

    @Test
    fun aLongDeclarationIsCutOff() {
        val body = (1..60).joinToString("\n") { "    line$it()" }
        val source = "fun big() {\n$body\n}\n"
        val symbols = listOf(UiFileSymbol("big", null, "method", 4, source.length - 1, 0))
        val (line, excerpt) = definitionExcerpt(source, 4, symbols)
        assertEquals(1, line)
        assertEquals(41, excerpt.split('\n').size)
        assertEquals("…", excerpt.substringAfterLast('\n'))
    }

    @Test
    fun withoutStructureAFewLinesFromTheTargetAreShown() {
        val (line, excerpt) = definitionExcerpt(text, text.indexOf("size"), emptyList())
        assertEquals(8, line)
        // The closing brace of the class is at column 0, so there is no shared indent to take off.
        assertEquals("    val size = 2\n}", excerpt)
    }
}
