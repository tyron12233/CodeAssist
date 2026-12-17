package dev.ide.lang.kotlin

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KotlinRegexLiteralTest {

    private fun regexProblems(code: String): List<String> = runBlocking {
        val doc = SnippetDoc(code, DiskFile(srcDir.resolve("R.kt")))
        analyzer.incrementalParser.parseFull(doc)
        analyzer.analyze(doc.file).diagnostics.filter { it.code == KotlinDiagnosticCodes.INVALID_REGEX }
            .map { code.substring(it.range.start, it.range.end) }
    }

    @Test
    fun aBrokenPatternIsFlaggedOnItsLiteral() {
        assertEquals(listOf("\"[a-\""), regexProblems("package demo\nval r = Regex(\"[a-\")\n"))
        assertEquals(listOf("\"(x\""), regexProblems("package demo\nval r = \"(x\".toRegex()\n"))
        assertEquals(
            listOf("\"a{2\""),
            regexProblems("package demo\nimport java.util.regex.Pattern\nval p = Pattern.compile(\"a{2\")\n").map { it },
        )
    }

    @Test
    fun escapesAreReadAsTheStringTheyMake() {
        // `\\d+` in source is the pattern \d+, which is fine; `\\` alone is a dangling backslash.
        assertTrue(regexProblems("package demo\nval r = Regex(\"\\\\d+\\\\.\\\\d*\")\n").isEmpty())
        assertEquals(1, regexProblems("package demo\nval r = Regex(\"abc\\\\\")\n").size)
        assertTrue(regexProblems("package demo\nval r = Regex(\"\"\"\\d+\\s*\"\"\")\n").isEmpty())
    }

    @Test
    fun validPatternsAndTemplatesAreLeftAlone() {
        assertTrue(regexProblems("package demo\nval r = Regex(\"[a-z]+\")\nval s = \"a|b\".toRegex()\n").isEmpty())
        assertTrue(regexProblems("package demo\nfun f(p: String) = Regex(\"[\$p\")\n").isEmpty())
        assertTrue(regexProblems("package demo\nfun compile(s: String) = s\nval x = compile(\"[a-\")\n").isEmpty())
    }

    private fun roomProblems(code: String): List<String> = runBlocking {
        val doc = SnippetDoc(code, DiskFile(srcDir.resolve("Dao.kt")))
        analyzer.incrementalParser.parseFull(doc)
        analyzer.analyze(doc.file).diagnostics.filter { it.code == KotlinDiagnosticCodes.ROOM_QUERY }
            .map { code.substring(it.range.start, it.range.end) }
    }

    @Test
    fun aRoomQueryIsCheckedAgainstTheFunctionsParameters() {
        val dao = "package demo\nannotation class Query(val value: String)\ninterface Dao {\n"
        assertTrue(roomProblems(dao + "    @Query(\"SELECT * FROM user WHERE id = :id\")\n    fun byId(id: Long): Any\n}\n").isEmpty())
        assertEquals(
            listOf(":userId", "id"),
            roomProblems(dao + "    @Query(\"SELECT * FROM user WHERE id = :userId\")\n    fun byId(id: Long): Any\n}\n"),
        )
        assertEquals(listOf("DROP"), roomProblems(dao + "    @Query(\"DROP TABLE user\")\n    fun drop()\n}\n"))
    }

    companion object {
        val srcDir = tempProject(mapOf("Local.kt" to "package demo\n"))
        val analyzer = KotlinSourceAnalyzer(fakeContext(srcDir))
    }
}
