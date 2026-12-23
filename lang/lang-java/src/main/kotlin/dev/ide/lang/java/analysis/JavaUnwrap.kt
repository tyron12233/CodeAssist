package dev.ide.lang.java.analysis

import com.intellij.psi.PsiBlockStatement
import com.intellij.psi.PsiCatchSection
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiDoWhileStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEmptyStatement
import com.intellij.psi.PsiForStatement
import com.intellij.psi.PsiForeachStatement
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiLoopStatement
import com.intellij.psi.PsiMember
import com.intellij.psi.PsiStatement
import com.intellij.psi.PsiSynchronizedStatement
import com.intellij.psi.PsiTryStatement
import com.intellij.psi.util.PsiTreeUtil
import dev.ide.analysis.ActionProvider
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.WorkspaceEdit
import dev.ide.lang.LanguageId
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.java.parse.JavaParsedFile
import dev.ide.psi.IntellijPsiHost

/**
 * Take away the control structure around the caret and keep the statements inside it, or drop its `else`, `catch`
 * or `finally`. Offered for the innermost one, inside the enclosing method or lambda.
 *
 * As IntelliJ does, a `for` keeps its initializer, and a `try` its resources and what its `finally` does.
 */
internal class UnwrapActionProvider : ActionProvider {
    override val languages = setOf(LanguageId("java"))

    override fun actions(ctx: EditorActionContext): List<QuickFix> = IntellijPsiHost.withParseLock {
        val file = (ctx.target.parsed as? JavaParsedFile)?.javaFile ?: return@withParseLock emptyList()
        val text = ctx.target.parsed.text()
        val caret = ctx.range.start
        var n: PsiElement? = file.findElementAt(caret.coerceIn(0, (file.textLength - 1).coerceAtLeast(0)))
        while (n != null) {
            when (n) {
                is PsiIfStatement -> return@withParseLock ifActions(n, caret, text)
                is PsiForStatement -> {
                    val init = n.initialization?.takeIf { it !is PsiEmptyStatement }
                    return@withParseLock listOfNotNull(unwrap("for", n, listOf(init, n.body), text))
                }
                is PsiLoopStatement -> {
                    val name = when (n) {
                        is PsiForeachStatement -> "for"
                        is PsiDoWhileStatement -> "do"
                        else -> "while"
                    }
                    return@withParseLock listOfNotNull(unwrap(name, n, listOf(n.body), text))
                }
                is PsiSynchronizedStatement -> return@withParseLock listOfNotNull(unwrap("synchronized", n, listOf(n.body), text))
                is PsiTryStatement -> return@withParseLock tryActions(n, caret, text)
                is PsiLambdaExpression, is PsiMember, is PsiClass -> return@withParseLock emptyList()
            }
            n = n.parent
        }
        emptyList()
    }

    private fun ifActions(statement: PsiIfStatement, caret: Int, text: CharSequence): List<QuickFix> {
        val then = statement.thenBranch ?: return emptyList()
        val otherwise = statement.elseBranch
        if (otherwise == null || caret <= then.textRange.endOffset) {
            return listOfNotNull(unwrap("if", statement, listOf(then), text))
        }
        val from = then.textRange.endOffset
        return listOfNotNull(
            unwrap("else", statement, listOf(otherwise), text),
            action("Remove 'else'", DocumentEdit(from, statement.textRange.endOffset - from, "")),
        )
    }

    private fun tryActions(statement: PsiTryStatement, caret: Int, text: CharSequence): List<QuickFix> {
        val body = statement.tryBlock ?: return emptyList()
        val resources = statement.resourceList
        val finally = statement.finallyBlock
        val catches = statement.catchSections
        val dropped: Pair<String, Pair<Int, Int>>? = run {
            val section: PsiCatchSection? = catches.firstOrNull { it.textRange.containsOffset(caret) }
            if (section != null && (catches.size > 1 || finally != null || resources != null)) {
                return@run "catch" to (section.textRange.startOffset to section.textRange.endOffset)
            }
            if (finally != null && caret >= finally.textRange.startOffset && (catches.isNotEmpty() || resources != null)) {
                val before = (catches.lastOrNull() ?: body).textRange.endOffset
                return@run "finally" to (before to finally.textRange.endOffset)
            }
            null
        }
        val remove = dropped?.let { (name, range) ->
            var from = range.first
            while (from > 0 && text[from - 1].isWhitespace()) from--
            action("Remove '$name'", DocumentEdit(from, range.second - from, ""))
        }
        val opened = resources?.toList().orEmpty()
        return listOfNotNull(remove, unwrap("try", statement, opened + body + finally, text))
    }

    /** [kept], in order, in place of [whole]. Null when they come to nothing. */
    private fun unwrap(name: String, whole: PsiStatement, kept: List<PsiElement?>, text: CharSequence): QuickFix? {
        val range = whole.textRange
        val indent = generateLineIndent(text, range.startOffset)
        val present = kept.filterNotNull()
        val replacement = if (whole.parent is PsiCodeBlock) {
            present.mapNotNull { statementsOf(it, indent, text) }.ifEmpty { return null }.joinToString("\n$indent")
        } else {
            // The body of another structure (`else if`, an unbraced loop body) holds one statement or one block.
            val only = present.singleOrNull() ?: return null
            text.subSequence(only.textRange.startOffset, only.textRange.endOffset).toString()
        }
        return action("Unwrap '$name'", DocumentEdit(range.startOffset, range.length, replacement))
    }

    /** Everything in [kept], comments included, without its braces and at [indent]. Null when it is empty. */
    private fun statementsOf(kept: PsiElement, indent: String, text: CharSequence): String? {
        val block = kept as? PsiCodeBlock ?: (kept as? PsiBlockStatement)?.codeBlock
        var start = kept.textRange.startOffset
        var end = kept.textRange.endOffset
        if (block != null) {
            start = block.lBrace?.textRange?.endOffset ?: return null
            end = block.rBrace?.textRange?.startOffset ?: return null
        }
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        if (start == end || kept is PsiEmptyStatement) return null
        // A comment beside the opening brace says nothing about how far in the body is; its first statement does.
        val sample = if (opensLine(text, start)) start else block?.statements?.firstOrNull()?.textRange?.startOffset ?: start
        val from = if (opensLine(text, sample)) generateLineIndent(text, sample) else indent
        val code = reindented(text, start, end, from, indent, textBlocks(kept))
        // `try (R r = open())` holds its resource without the `;` a statement needs.
        return if (block == null && kept !is PsiStatement) "$code;" else code
    }

    private fun opensLine(text: CharSequence, offset: Int): Boolean {
        var i = offset
        while (i > 0 && (text[i - 1] == ' ' || text[i - 1] == '\t')) i--
        return i == 0 || text[i - 1] == '\n'
    }

    /** The ranges of the text blocks in [e], whose lines are content rather than layout. */
    private fun textBlocks(e: PsiElement): List<Pair<Int, Int>> =
        PsiTreeUtil.findChildrenOfType(e, PsiLiteralExpression::class.java)
            .filter { it.isTextBlock }
            .map { it.textRange.startOffset to it.textRange.endOffset }

    /** `[start, end)` with every line after the first taken from the indent [from] to [to]. */
    private fun reindented(
        text: CharSequence,
        start: Int,
        end: Int,
        from: String,
        to: String,
        fixed: List<Pair<Int, Int>>,
    ): String = buildString {
        var line = start
        while (line < end) {
            var next = line
            while (next < end && text[next] != '\n') next++
            if (next < end) next++
            val code = text.subSequence(line, next)
            val shifts = line > start && fixed.none { (s, e) -> line > s && line < e } && code.startsWith(from)
            append(if (shifts && code.isNotBlank()) to + code.substring(from.length) else code)
            line = next
        }
    }

    private fun action(title: String, edit: DocumentEdit): QuickFix = object : QuickFix {
        override val title = title
        override val kind = CodeActionKind.REFACTOR
        override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit = WorkspaceEdit.of(ctx.target.file, edit)
    }
}
