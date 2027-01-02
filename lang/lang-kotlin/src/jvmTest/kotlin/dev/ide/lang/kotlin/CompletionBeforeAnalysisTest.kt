package dev.ide.lang.kotlin

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * On a keystroke completion comes first and the analysis of the same text after it. Completion reads a copy of
 * the buffer with a marker spliced in at the caret, and with the caret in a declaration's header the marker is
 * part of the declaration: `class Point constructor|(val x: Int)` is, for completion, a class with no
 * constructor and some stray text. The analysis that follows is of the text as it is, and must not be held
 * against the copy's declarations: that left `Point(1).x` unresolved in a file with nothing wrong in it, until
 * the next edit somewhere else.
 */
class CompletionBeforeAnalysisTest {

    /** Complete at the `|` in [code], then analyze the same text with the same analyzer, as the editor does. */
    private fun errorsAfterCompletingAt(code: String): List<String> {
        val text = code.replaceFirst("|", "")
        val srcDir = tempProject(mapOf("Main.kt" to text))
        val analyzer = KotlinSourceAnalyzer(fakeContext(srcDir))
        val doc = SnippetDoc(text, DiskFile(srcDir.resolve("Main.kt")))
        analyzer.liveOverlayProvider = { mapOf(doc.file.path to text) }
        return runBlocking {
            analyzer.completeAtCaret(srcDir, "Main.kt", code)
            analyzer.incrementalParser.parseFull(doc)
            analyzer.analyze(doc.file).diagnostics
        }.filter { it.code != KotlinDiagnosticCodes.REDUNDANT_CONSTRUCTOR_KEYWORD }
            .map { "${it.code}: ${text.substring(it.range.start, it.range.end)}" }
    }

    private val use = "\n\nfun main() {\n    println(Point(1).x)\n}\n"

    @Test
    fun theCaretAfterAConstructorKeyword() =
        assertEquals(emptyList(), errorsAfterCompletingAt("package demo\n\nclass Point constructor|(val x: Int)$use"))

    @Test
    fun theCaretAfterAClassName() =
        assertEquals(emptyList(), errorsAfterCompletingAt("package demo\n\nclass Point|(val x: Int)$use"))

    @Test
    fun theCaretAfterAConstructorPropertyName() =
        assertEquals(emptyList(), errorsAfterCompletingAt("package demo\n\nclass Point(val x|: Int)$use"))

    @Test
    fun theCaretAfterAFunctionName() =
        assertEquals(
            emptyList(),
            errorsAfterCompletingAt("package demo\n\nfun greet|(name: String): String = name\n\nfun main() {\n    println(greet(\"a\"))\n}\n"),
        )

    @Test
    fun theCaretInABodyStillSeesTheFilesOwnDeclarations() =
        assertEquals(
            emptyList(),
            errorsAfterCompletingAt("package demo\n\nclass Point(val x: Int)\n\nfun main() {\n    val p = Point(1)\n    println(p.x|)\n}\n"),
        )
}
