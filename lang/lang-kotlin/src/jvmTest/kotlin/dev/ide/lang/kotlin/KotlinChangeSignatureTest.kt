package dev.ide.lang.kotlin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class KotlinChangeSignatureTest {
    private val declaration = "fun box(width: Int, height: Int, label: String = \"\") {}\n"

    private fun old() = assertNotNull(KotlinChangeSignature.declarationAt("A.kt", declaration, declaration.indexOf("box"))).parameters

    private fun call(code: String, updated: String): String? {
        val new = assertNotNull(KotlinChangeSignature.parseParameters(updated))
        val edit = KotlinChangeSignature.rewriteCall("B.kt", code, code.indexOf("box"), old(), new) ?: return null
        return code.substring(0, edit.start) + edit.text + code.substring(edit.end)
    }

    @Test
    fun theDeclarationIsReadAndRewritten() {
        val found = assertNotNull(KotlinChangeSignature.declarationAt("A.kt", declaration, declaration.indexOf("box")))
        assertEquals("width: Int, height: Int, label: String = \"\"", found.parametersText)
        val edit = KotlinChangeSignature.rewriteDeclaration(found, assertNotNull(KotlinChangeSignature.parseParameters("height: Int, width: Int")))
        assertEquals("fun box(height: Int, width: Int) {}\n", declaration.substring(0, edit.start) + edit.text + declaration.substring(edit.end))
    }

    @Test
    fun whatDoesNotParseAsParametersIsRefused() {
        assertNull(KotlinChangeSignature.parseParameters("a: Int) { evil() }; fun g(b: Int"))
        assertNull(KotlinChangeSignature.parseParameters("a, b"))
        assertNull(KotlinChangeSignature.parseParameters("a: Int, a: Int"))
        assertEquals(0, assertNotNull(KotlinChangeSignature.parseParameters("")).size)
    }

    @Test
    fun reorderedParametersCarryTheirArguments() {
        assertEquals("val b = box(2, 1)", call("val b = box(1, 2)", "height: Int, width: Int"))
        assertEquals("val b = box(2, 1, \"x\")", call("val b = box(1, label = \"x\", height = 2)", "height: Int, width: Int, label: String = \"\""))
    }

    @Test
    fun aRemovedParameterLosesItsArgumentAndANewOneIsMarked() {
        assertEquals("val b = box(1)", call("val b = box(1, 2, \"x\")", "width: Int"))
        assertEquals("val b = box(1, 2, depth = TODO())", call("val b = box(1, 2)", "width: Int, height: Int, depth: Int"))
        // A new parameter with a default needs nothing at the call.
        assertEquals("val b = box(1, 2)", call("val b = box(1, 2)", "width: Int, height: Int, depth: Int = 0"))
        // An argument after a skipped default has to be named.
        assertEquals("val b = box(1, height = 2)", call("val b = box(1, 2)", "width: Int, depth: Int = 0, height: Int"))
    }

    @Test
    fun aRenameKeepsThePositionAndRenamesNamedArguments() {
        assertEquals("val b = box(1, 2)", call("val b = box(1, 2)", "w: Int, height: Int, label: String = \"\""))
        val new = assertNotNull(KotlinChangeSignature.parseParameters("w: Int, height: Int, label: String = \"\""))
        assertEquals(listOf(0, 1, 2), KotlinChangeSignature.mapping(old(), new))
    }

    @Test
    fun aTrailingLambdaStaysTrailingOnlyWhileItsParameterIsLast() {
        val decl = "fun each(count: Int, action: () -> Unit) {}\n"
        val old = assertNotNull(KotlinChangeSignature.declarationAt("A.kt", decl, decl.indexOf("each"))).parameters
        fun rewrite(code: String, updated: String): String? {
            val edit = KotlinChangeSignature.rewriteCall("B.kt", code, code.indexOf("each"), old, assertNotNull(KotlinChangeSignature.parseParameters(updated))) ?: return null
            return code.substring(0, edit.start) + edit.text + code.substring(edit.end)
        }
        assertEquals("val x = each(3) { go() }", rewrite("val x = each(3) { go() }", "count: Int, step: Int = 1, action: () -> Unit"))
        assertEquals("val x = each({ go() }, 3)", rewrite("val x = each(3) { go() }", "action: () -> Unit, count: Int"))
    }

    @Test
    fun whatIsNotAPlainCallIsLeftAlone() {
        assertNull(call("val r = ::box", "width: Int"))
        assertNull(call("val b = box(1, 2, 3, 4)", "width: Int"))
    }
}
