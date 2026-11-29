package dev.ide.lang.kotlin

import dev.ide.lang.dom.Severity
import dev.ide.testkit.TestJars
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `String::trim` is `String.trim(): String`, not `CharSequence.trim(): CharSequence`: both are stdlib extensions
 * that apply to a `String` receiver, and the one declared on the more specific receiver wins. Field report
 * (3.50.0): `text.split(Regex("[·/]")).map(String::trim).map { role -> convert(role) }` read "Type mismatch:
 * inferred type is CharSequence but String was expected" on `role`.
 */
class CallableReferenceStringTrimTest {

    private fun errors(code: String): List<String> {
        val src = tempProject(mapOf("Main.kt" to code))
        val jdk = TestJars.jdkBaseJar(Path.of(System.getProperty("java.io.tmpdir"), "codeassist-jdk-jar"))
        val a = KotlinSourceAnalyzer(fakeContext(src, listOfNotNull(stdlibJarPath(), jdk)))
        val doc = SnippetDoc(code, DiskFile(src.resolve("Main.kt")))
        return runBlocking { a.incrementalParser.parseFull(doc); a.analyze(doc.file).diagnostics }
            .filter { it.severity == Severity.ERROR }.map { "${it.code}: ${it.message}" }
    }

    @Test
    fun fieldReport() = assertEquals(emptyList(), errors("""
        package demo
        fun convert(value: String): String = value

        fun test(text: String): List<String> =
            text.split(Regex("[·/]"))
                .map(String::trim)
                .map { role ->
                    convert(role)
                }
    """.trimIndent()))

    @Test
    fun mappedListIsListOfString() = assertEquals(emptyList(), errors("""
        package demo
        fun test(parts: List<String>) {
            val trimmed: List<String> = parts.map(String::trim)
            val upper: List<String> = parts.map(String::uppercase)
            val first: String = parts.map(String::trim).first()
        }
    """.trimIndent()))

    @Test
    fun referenceAssignedToAFunctionType() = assertEquals(emptyList(), errors("""
        package demo
        fun test() {
            val f: (String) -> String = String::trim
            val g = String::trim
            val s: String = g("  x ")
        }
    """.trimIndent()))

    @Test
    fun charSequenceReceiverStillGetsTheCharSequenceOverload() = assertEquals(emptyList(), errors("""
        package demo
        fun test(parts: List<CharSequence>) {
            val trimmed: List<CharSequence> = parts.map(CharSequence::trim)
        }
    """.trimIndent()))
}
