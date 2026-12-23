package dev.ide.lang.java

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.AnalysisTarget
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.index.IndexService
import dev.ide.lang.SourceAnalyzer
import dev.ide.lang.dom.ParsedFile
import dev.ide.lang.dom.TextRange
import dev.ide.lang.java.analysis.UnwrapActionProvider
import dev.ide.lang.java.env.JavaEnvironment
import dev.ide.model.Module
import dev.ide.vfs.local.LocalFileSystem
import java.io.File
import java.nio.file.Files
import dev.ide.vfs.VirtualFile
import kotlin.test.Test
import kotlin.test.assertEquals

/** "Unwrap" and "Remove" for Java control structures. The caret is marked with `|`. */
class JavaUnwrapTest {

    private val provider = UnwrapActionProvider()

    private fun inMethod(body: String) =
        "package app;\nclass A {\n    void use(Object o) {}\n    void f(boolean c) throws Exception {\n$body\n    }\n}\n"

    private fun unwrap(body: String, title: String) = apply(inMethod(body), provider, title)

    private fun unwrapTitles(body: String) = titles(inMethod(body), provider)

    @Test
    fun keepsWhatIsInside() {
        val body = " {\n            // why\n            us|e(1);\n\n            if (c) {\n                use(2);\n            }\n            // end\n        }"
        val kept = "        // why\n        use(1);\n\n        if (c) {\n            use(2);\n        }\n        // end\n        use(3);"
        val heads = mapOf(
            "if" to "if (c)", "while" to "while (c)", "for" to "for (String s : new String[0])", "synchronized" to "synchronized (this)",
        )
        for ((name, head) in heads) {
            assertEquals(inMethod(kept), unwrap("        $head$body\n        use(3);", "Unwrap '$name'"))
        }
        assertEquals(inMethod(kept), unwrap("        do$body while (c);\n        use(3);", "Unwrap 'do'"))
        assertEquals(inMethod(kept), unwrap("        try$body catch (Exception e) {\n        }\n        use(3);", "Unwrap 'try'"))
    }

    @Test
    fun aForKeepsItsInitializer() {
        assertEquals(
            inMethod("        int i = 0;\n        use(i);"),
            unwrap("        for (int i = 0; i < 3; i++) {\n            us|e(i);\n        }", "Unwrap 'for'"),
        )
        assertEquals(inMethod("        use(1);"), unwrap("        for (;;) us|e(1);", "Unwrap 'for'"))
    }

    @Test
    fun aTryKeepsItsResourcesAndItsFinally() {
        assertEquals(
            inMethod("        java.io.StringReader r = new java.io.StringReader(\"\");\n        use(r);\n        use(2);"),
            unwrap(
                "        try (java.io.StringReader r = new java.io.StringReader(\"\")) {\n            us|e(r);\n        } finally {\n            use(2);\n        }",
                "Unwrap 'try'",
            ),
        )
    }

    @Test
    fun theElseBranchUnwrapsOrGoes() {
        val code = "        if (c) {\n            use(1);\n        } else {\n            us|e(2);\n        }"
        assertEquals(listOf("Unwrap 'else'", "Remove 'else'"), unwrapTitles(code))
        assertEquals(inMethod("        use(2);"), unwrap(code, "Unwrap 'else'"))
        assertEquals(inMethod("        if (c) {\n            use(1);\n        }"), unwrap(code, "Remove 'else'"))
    }

    @Test
    fun anElseIfUnwrapsToAnElse() {
        assertEquals(
            inMethod("        if (c) {\n            use(1);\n        } else {\n            use(2);\n            use(3);\n        }"),
            unwrap("        if (c) {\n            use(1);\n        } else if (!c) {\n            us|e(2);\n            use(3);\n        }", "Unwrap 'if'"),
        )
    }

    @Test
    fun catchAndFinallyGoOnlyWhenTheTryStaysValid() {
        val both = "        try {\n            use(1);\n        } catch (Exception e) {\n            use(%s2);\n        } finally {\n            use(%s3);\n        }"
        assertEquals(
            inMethod("        try {\n            use(1);\n        } finally {\n            use(3);\n        }"),
            unwrap(both.format("|", ""), "Remove 'catch'"),
        )
        assertEquals(
            inMethod("        try {\n            use(1);\n        } catch (Exception e) {\n            use(2);\n        }"),
            unwrap(both.format("", "|"), "Remove 'finally'"),
        )
        assertEquals(
            listOf("Unwrap 'try'"),
            unwrapTitles("        try {\n            use(1);\n        } catch (Exception e) {\n            us|e(2);\n        }"),
        )
    }

    @Test
    fun aTextBlockKeepsItsLines() {
        val block = "use(\"\"\"\n                a\n            \"\"\");"
        assertEquals(inMethod("        $block"), unwrap("        if (|c) {\n            $block\n        }", "Unwrap 'if'"))
    }

    @Test
    fun nothingIsOfferedOutsideAStructure() {
        assertEquals(emptyList(), unwrapTitles("        us|e(1);"))
        assertEquals(emptyList(), unwrapTitles("        if (|c) {\n        }"))
        assertEquals(emptyList(), unwrapTitles("        if (c) {\n            Runnable r = () -> { us|e(1); };\n        }"))
    }

    // ---- harness ----

    private fun titles(codeWithCaret: String, provider: ActionProvider): List<String> =
        withTarget(codeWithCaret) { ctx -> provider.actions(ctx).map { it.title } }

    private fun apply(codeWithCaret: String, provider: ActionProvider, title: String): String =
        withTarget(codeWithCaret) { ctx ->
            val fix = provider.actions(ctx).firstOrNull { it.title == title }
                ?: error("no action '$title', got ${provider.actions(ctx).map { it.title }}")
            val text = ctx.target.parsed.text().toString()
            val edits = kotlinx.coroutines.runBlocking { fix.computeEdits(Ctx(ctx.target)) }.edits.values.flatten()
            var out = text
            for (e in edits.sortedByDescending { it.offset }) {
                out = out.substring(0, e.offset) + e.newText + out.substring(e.offset + e.oldLength)
            }
            out
        }

    private fun <T> withTarget(codeWithCaret: String, block: (EditorActionContext) -> T): T {
        val at = codeWithCaret.indexOf('|')
        require(at >= 0) { "the fixture must mark the caret with |" }
        val src = codeWithCaret.removeRange(at, at + 1)
        val dir = Files.createTempDirectory("java-unwrap").toFile()
        val source = File(dir, "app/Sample.java").also { it.parentFile.mkdirs(); it.writeText(src) }
        val env = JavaEnvironment.create(emptyList(), listOf(dir), File(System.getProperty("java.home")))
        return try {
            val analyzer = JavaSourceAnalyzer(env)
            val file = LocalFileSystem(dir.toPath()).fileFor(source.path) as VirtualFile
            val parsed = kotlinx.coroutines.runBlocking { analyzer.parsedFile(file) }
            block(EditorActionContext.of(Target(file, parsed, analyzer), TextRange(at, at)))
        } finally {
            env.close()
            dir.deleteRecursively()
        }
    }

    private class Target(
        override val file: VirtualFile,
        override val parsed: ParsedFile,
        override val resolver: SourceAnalyzer,
    ) : AnalysisTarget {
        override val documentVersion = 1L
        override val index: IndexService get() = error("unwrapping does not query the index")
        override val module: Module get() = error("unwrapping does not read the module")
        override fun checkCanceled() {}
    }

    private class Ctx(override val target: AnalysisTarget) : FixContext {
        override fun checkCanceled() {}
    }
}
