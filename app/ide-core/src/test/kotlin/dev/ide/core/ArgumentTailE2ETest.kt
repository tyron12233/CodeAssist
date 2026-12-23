package dev.ide.core

import dev.ide.model.LanguageLevel
import dev.ide.model.template.TemplateArgs
import dev.ide.testkit.withTempDir
import dev.ide.ui.backend.UiArgumentTail
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

/** What Tab adds after a completed argument, all the way from a project with its libraries to the editor's item. */
class ArgumentTailE2ETest {

    @Test
    fun kotlinAndJavaCallsReachTheEditorWithTheirTail() = withTempDir("ide-argument-tail") { dir ->
        IdeServices.createProjectAt(
            dir, "kotlin-console", mapOf(TemplateArgs.NAME to "tail"),
            IdeServices.defaultDesktopSdk(), LanguageLevel.JAVA_17,
        ).use { ide ->
            runBlocking {
                withTimeoutOrNull(5_000) { ide.indexStatus.first { it.building } }
                withTimeoutOrNull(180_000) { ide.indexStatus.first { !it.building } }
            }
            val backend = IdeServicesBackend(initial = ide)
            try {
                val root = ide.sourceRoots(ide.modules().first()).first()
                fun kotlin(call: String, insert: String = "count") = tail(backend, root.resolve("Use.kt"), "fun use(count: Int, name: String, all: List<Int>) { $call }", insert)
                assertEquals(UiArgumentTail.Comma, kotlin("maxOf(cou|, 2)"))
                assertEquals(UiArgumentTail.CloseParen, kotlin("println(cou|)"))
                assertEquals(UiArgumentTail.CloseParen, kotlin("all.take(cou|)"))
                assertEquals(UiArgumentTail.CloseParen, kotlin("name.repeat(cou|)"))
                // `listOf(element)` ends here and the vararg one has no say, as in IntelliJ.
                assertEquals(UiArgumentTail.CloseParen, kotlin("listOf(cou|)"))
                assertEquals(null, kotlin("listOf(1, cou|)"))
                assertEquals(null, kotlin("val x = cou|"))
                // Compiled Java methods, which say nothing about defaults because Java has none.
                assertEquals(UiArgumentTail.Comma, kotlin("Math.max(cou|)"))
                assertEquals(UiArgumentTail.CloseParen, kotlin("Math.max(1, cou|)"))
                assertEquals(UiArgumentTail.Comma, kotlin("java.util.Collections.nCopies(cou|)"))
                assertEquals(UiArgumentTail.Comma, kotlin("StackTraceElement(nam|)", "name"))

                fun java(call: String) = tail(backend, root.resolve("Use.java"), "class Use { void use(int count, String name) { $call; } }", "count")
                assertEquals(UiArgumentTail.Comma, java("Math.max(cou|)"))
                assertEquals(UiArgumentTail.CloseParen, java("System.out.println(cou|)"))
                assertEquals(null, java("name.substring(cou|)"))
            } finally {
                backend.close()
            }
        }
    }

    private fun tail(backend: IdeServicesBackend, file: Path, marked: String, insert: String): UiArgumentTail? {
        val offset = marked.indexOf('|')
        val text = marked.removeRange(offset, offset + 1)
        val items = runBlocking { backend.editor.complete(file.toString(), text, offset) }.items
        return (items.firstOrNull { it.insertText == insert } ?: error("no `$insert` for $marked in ${items.map { it.insertText }.take(20)}")).argumentTail
    }
}
