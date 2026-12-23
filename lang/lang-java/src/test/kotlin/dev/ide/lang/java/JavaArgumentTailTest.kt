package dev.ide.lang.java

import dev.ide.lang.completion.ArgumentTail
import dev.ide.lang.completion.ArgumentTail.CLOSE_PAREN
import dev.ide.lang.completion.ArgumentTail.COMMA
import dev.ide.lang.completion.CompletionItem
import dev.ide.lang.completion.CompletionRequest
import dev.ide.lang.completion.CompletionTrigger
import dev.ide.lang.completion.complete
import dev.ide.lang.incremental.DocumentSnapshot
import dev.ide.lang.java.env.JavaEnvironment
import dev.ide.testkit.TestDocument
import dev.ide.vfs.VirtualFile
import dev.ide.vfs.local.LocalFileSystem
import dev.ide.vfs.local.fileFor
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What Tab adds after a completed call argument, by the rules of IntelliJ's `ExpectedTypesProvider`. */
class JavaArgumentTailTest {
    private lateinit var env: JavaEnvironment
    private lateinit var srcRoot: File
    private lateinit var analyzer: JavaSourceAnalyzer
    private lateinit var fs: LocalFileSystem

    @BeforeTest fun setUp() {
        srcRoot = Files.createTempDirectory("java-src").toFile()
        File(srcRoot, "com/foo").mkdirs()
        File(srcRoot, "com/foo/Calls.java").writeText(
            """
            package com.foo;
            public class Calls {
                public Calls(int a, int b) {}
                public static void two(int a, int b) {}
                public static void many(int a, int... b) {}
                public static void either(int a) {}
                public static void either(int a, int b) {}
                public static void mixed(int a) {}
                public static void mixed(String a, int b) {}
                public static void later(int a, int b) {}
                public static void later(String a, int b, int c) {}
                public static <T> void same(T a) {}
                public static void flag(boolean on, int b) {}
                public static int next() { return 0; }
                public static int twice(int a) { return a; }
            }
            """.trimIndent(),
        )
        env = JavaEnvironment.create(emptyList(), listOf(srcRoot), File(System.getProperty("java.home")))
        analyzer = JavaSourceAnalyzer(env)
        fs = LocalFileSystem(srcRoot.toPath())
    }

    @AfterTest fun tearDown() { env.close(); srcRoot.deleteRecursively() }

    private class Snap(file: VirtualFile, text: CharSequence, version: Long = 1) : DocumentSnapshot by TestDocument(text, file, version)

    private fun items(source: String): List<CompletionItem> = runBlocking {
        val offset = source.indexOf('|')
        val vf = fs.fileFor(File(srcRoot, "com/foo/Use.java").toPath())
        analyzer.complete(
            CompletionRequest(Snap(vf, source.removeRange(offset, offset + 1)), offset, CompletionTrigger.Explicit),
            JavaLanguageBackend.LANGUAGE_ID,
        ).items
    }

    private fun tail(call: String, insert: String): ArgumentTail? {
        val items = items("package com.foo;\nclass Use extends Calls { void use(int count, String name) { $call; } }")
        val item = items.firstOrNull { it.insertText == insert } ?: error("no `$insert` in ${items.map { it.insertText }.take(30)}")
        return item.argumentTail
    }

    @Test fun commaBeforeAnotherParameterAndCloserAfterTheLast() {
        assertEquals(COMMA, tail("two(cou|)", "count"))
        assertEquals(CLOSE_PAREN, tail("two(1, cou|)", "count"))
        assertEquals(COMMA, tail("two(cou|, 2)", "count"))
        assertEquals(COMMA, tail("new Calls(cou|)", "count"))
        assertEquals(CLOSE_PAREN, tail("String s = String.valueOf(cou|)", "count"))
        assertEquals(CLOSE_PAREN, tail("System.out.println(nam|)", "name"))
    }

    @Test fun varargsLeaveItOpen() {
        assertNull(tail("many(cou|)", "count"))
        assertNull(tail("many(1, cou|)", "count"))
        assertNull(tail("many(1, 2, cou|)", "count"))
        assertNull(tail("String.format(nam|)", "name"), "the format may be all there is")
    }

    @Test fun theOverloadsThatTakeTheValueHaveToAgree() {
        assertNull(tail("either(cou|)", "count"), "either(int) ends, either(int, int) goes on")
        assertEquals(CLOSE_PAREN, tail("either(1, cou|)", "count"))
        assertEquals(CLOSE_PAREN, tail("mixed(cou|)", "count"))
        assertEquals(COMMA, tail("mixed(nam|)", "name"))
        assertEquals(CLOSE_PAREN, tail("later(1, cou|)", "count"), "the earlier argument picks the overload")
        assertEquals(COMMA, tail("later(name, cou|)", "count"))
    }

    @Test fun onlyTheEndOfAnArgumentCounts() {
        assertNull(tail("two(nam|.length())", "name"))
        assertEquals(COMMA, tail("two(name.leng|)", "length()"))
        assertNull(tail("two(cou| + 1)", "count"))
        assertNull(tail("int x = cou|", "count"))
    }

    @Test fun onlyAValueThatFitsFinishesTheArgument() {
        assertNull(tail("two(nam|)", "name"), "a String is no int")
        assertNull(tail("same(Strin|)", "String"), "a class name is the start of `String.valueOf`")
        assertEquals(CLOSE_PAREN, tail("same(nam|)", "name"))
        assertEquals(COMMA, tail("flag(tru|)", "true"))
        assertEquals(COMMA, tail("two(nex|)", "next()"))
        assertNull(tail("two(twic|)", "twice()"), "the caret goes inside its parentheses")
    }
}
