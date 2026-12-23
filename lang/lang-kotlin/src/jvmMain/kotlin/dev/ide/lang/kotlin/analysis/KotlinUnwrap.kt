package dev.ide.lang.kotlin.analysis

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.WorkspaceEdit
import dev.ide.kotlin.syntax.psi.KtArrayAccessExpression
import dev.ide.kotlin.syntax.psi.KtBinaryExpression
import dev.ide.kotlin.syntax.psi.KtBinaryExpressionWithTypeRHS
import dev.ide.kotlin.syntax.psi.KtBlockExpression
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtConstantExpression
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtDeclarationWithBody
import dev.ide.kotlin.syntax.psi.KtDoWhileExpression
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtForExpression
import dev.ide.kotlin.syntax.psi.KtFunctionLiteral
import dev.ide.kotlin.syntax.psi.KtIfExpression
import dev.ide.kotlin.syntax.psi.KtIsExpression
import dev.ide.kotlin.syntax.psi.KtLambdaArgument
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtLoopExpression
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtParenthesizedExpression
import dev.ide.kotlin.syntax.psi.KtPostfixExpression
import dev.ide.kotlin.syntax.psi.KtPrefixExpression
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtStringTemplateExpression
import dev.ide.kotlin.syntax.psi.KtThisExpression
import dev.ide.kotlin.syntax.psi.KtTryExpression
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.kotlin.KotlinLanguageBackend
import dev.ide.lang.kotlin.parse.KotlinDomNode

/**
 * Take away the control structure or the trailing-lambda call around the caret and keep what is inside it, or
 * drop its `else`, `catch` or `finally`. Offered for the innermost one, inside the enclosing function.
 *
 * What is inside replaces the whole structure. Among other statements that is every statement of the body; as the
 * body of another structure (`else if`, an unbraced loop body) it is the body with its braces; and where a value
 * is expected it has to be a single expression, or nothing is offered.
 */
class KotlinUnwrapActionProvider : ActionProvider {
    override val languages = setOf(KotlinLanguageBackend.LANGUAGE_ID)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val text = ctx.target.parsed.text()
        val caret = ctx.range.start
        var n: KtElement? = (ctx.node as? KotlinDomNode)?.psi
        while (n != null) {
            when (n) {
                is KtIfExpression -> return ifActions(n, caret, text)
                is KtLoopExpression -> return listOfNotNull(n.body?.let { unwrap(keywordOf(n), n, it, text) })
                is KtTryExpression -> return tryActions(n, caret, text)
                is KtLambdaExpression -> return lambdaActions(n, text)
                is KtFunctionLiteral -> Unit
                is KtDeclarationWithBody, is KtClassOrObject -> return emptyList()
                else -> Unit
            }
            n = n.parent
        }
        return emptyList()
    }

    private fun ifActions(expr: KtIfExpression, caret: Int, text: CharSequence): List<QuickFix> {
        val then = expr.then ?: return emptyList()
        val otherwise = expr.`else`
        if (otherwise == null || caret <= then.textRange.endOffset) return listOfNotNull(unwrap("if", expr, then, text))
        var top: KtIfExpression = expr
        while (true) top = branchOwner(top) as? KtIfExpression ?: break
        val from = then.textRange.endOffset
        // An `if` whose value is used needs its `else`.
        val remove = if (top.parent is KtBlockExpression) {
            action("Remove 'else'", DocumentEdit(from, expr.textRange.endOffset - from, ""))
        } else {
            null
        }
        return listOfNotNull(unwrap("else", expr, otherwise, text), remove)
    }

    private fun tryActions(expr: KtTryExpression, caret: Int, text: CharSequence): List<QuickFix> {
        fun holds(e: KtElement) = caret >= e.textRange.startOffset && caret <= e.textRange.endOffset
        val finally = expr.finallyBlock
        val removable = expr.catchClauses.firstOrNull { holds(it) }?.takeIf { expr.catchClauses.size > 1 || finally != null }
            ?: finally?.takeIf { holds(it) && expr.catchClauses.isNotEmpty() }
        val remove = removable?.let {
            var from = it.textRange.startOffset
            while (from > 0 && text[from - 1].isWhitespace()) from--
            action("Remove '${if (it === finally) "finally" else "catch"}'", DocumentEdit(from, it.textRange.endOffset - from, ""))
        }
        // What `finally` does still has to happen, after the rest.
        val after = finally?.finalExpression?.takeIf { it.statements.isNotEmpty() }
        return listOfNotNull(remove, unwrap("try", expr, expr.tryBlock, text, after))
    }

    /** The call a trailing lambda belongs to, with its receiver. A lambda passed any other way is a value. */
    private fun lambdaActions(lambda: KtLambdaExpression, text: CharSequence): List<QuickFix> {
        val call = (lambda.parent as? KtLambdaArgument)?.parent as? KtCallExpression ?: return emptyList()
        val name = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return emptyList()
        // Only as the selector: in `run { }.trim()` the call is the receiver, and what follows it stays.
        val qualified = (call.parent as? KtQualifiedExpression)?.takeIf { it.selectorExpression?.textRange == call.textRange }
        return listOfNotNull(unwrap(name, qualified ?: call, lambda, text))
    }

    private fun unwrap(
        name: String,
        whole: KtExpression,
        body: KtExpression,
        text: CharSequence,
        after: KtBlockExpression? = null,
    ): QuickFix? {
        val replacement = when {
            whole.parent is KtBlockExpression -> {
                val parts = listOfNotNull(statementsOf(body, whole, text), after?.let { statementsOf(it, whole, text) })
                if (parts.isEmpty()) return null
                parts.joinToString("\n" + lineIndentAt(text, whole.textRange.startOffset))
            }
            after != null -> return null
            branchOwner(whole) != null && body is KtBlockExpression -> text.of(body)
            else -> valueOf(body, whole, text) ?: return null
        }
        return action("Unwrap '$name'", DocumentEdit(whole.textRange.startOffset, whole.textRange.length, replacement))
    }

    /** Everything in [body], comments included, indented for the place of [whole]. Null when it is empty. */
    private fun statementsOf(body: KtExpression, whole: KtExpression, text: CharSequence): String? {
        var (start, end) = contentOf(body) ?: return null
        while (start < end && text[start].isWhitespace()) start++
        while (end > start && text[end - 1].isWhitespace()) end--
        if (start == end) return null
        val target = lineIndentAt(text, whole.textRange.startOffset)
        val lineStart = lineStartAt(text, start)
        val opensLine = text.subSequence(lineStart, start).isBlank()
        // A comment beside the opening brace says nothing about how far in the body is; its first statement does.
        val sample = if (opensLine) start else blockOf(body)?.statements?.firstOrNull()?.textRange?.startOffset ?: start
        val from = if (text.subSequence(lineStartAt(text, sample), sample).isBlank()) lineIndentAt(text, sample) else target
        return editedText(text, start, end, reindentEdits(text, start, end, from, target, body))
    }

    /** [body] as one expression that can stand where [whole] does, or null when it is not one. */
    private fun valueOf(body: KtExpression, whole: KtExpression, text: CharSequence): String? {
        val block = blockOf(body)
        val value = if (block == null) body else block.statements.singleOrNull() ?: return null
        val isStatement = value is KtDeclaration || value is KtLoopExpression ||
            (value is KtBinaryExpression && value.operationReference.text in ASSIGNMENTS)
        if (isStatement) return null
        val (start, end) = contentOf(body) ?: return null
        // A comment has nowhere to go inside an expression.
        if (block != null && text.subSequence(start, end).trim().length != value.textRange.length) return null
        val code = text.of(value)
        val holder = whole.parent
        val binds = holder is KtQualifiedExpression || holder is KtPrefixExpression || holder is KtPostfixExpression ||
            holder is KtIsExpression || holder is KtBinaryExpressionWithTypeRHS || holder is KtArrayAccessExpression ||
            (holder is KtBinaryExpression && holder.operationReference.text !in ASSIGNMENTS)
        val simple = value is KtNameReferenceExpression || value is KtCallExpression || value is KtConstantExpression ||
            value is KtQualifiedExpression || value is KtStringTemplateExpression || value is KtThisExpression ||
            value is KtParenthesizedExpression || value is KtArrayAccessExpression
        return if (binds && !simple) "($code)" else code
    }

    /** The offsets between the braces of [body], after a lambda's parameters; the whole of an unbraced one. */
    private fun contentOf(body: KtExpression): Pair<Int, Int>? = when (body) {
        is KtLambdaExpression -> body.functionLiteral.let { literal ->
            literal.rBrace?.let { (literal.arrow ?: literal.lBrace).textRange.endOffset to it.textRange.startOffset }
        }
        is KtBlockExpression -> {
            val open = body.lBrace
            val close = body.rBrace
            if (open == null || close == null) null else open.textRange.endOffset to close.textRange.startOffset
        }
        else -> body.textRange.startOffset to body.textRange.endOffset
    }

    private fun blockOf(body: KtExpression): KtBlockExpression? =
        body as? KtBlockExpression ?: (body as? KtLambdaExpression)?.bodyExpression

    /** The `if` or loop that [e] is a branch or the body of, or null. */
    private fun branchOwner(e: KtExpression): KtExpression? {
        val owner = e.parent?.parent ?: return null
        val branches = when (owner) {
            is KtIfExpression -> listOf(owner.then, owner.`else`)
            is KtLoopExpression -> listOf(owner.body)
            else -> return null
        }
        return owner.takeIf { branches.any { it != null && it.textRange == e.textRange } }
    }

    private fun keywordOf(loop: KtLoopExpression): String = when (loop) {
        is KtForExpression -> "for"
        is KtDoWhileExpression -> "do"
        else -> "while"
    }

    private fun action(title: String, edit: DocumentEdit): QuickFix = object : QuickFix {
        override val title = title
        override val kind = CodeActionKind.REFACTOR
        override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit = WorkspaceEdit.of(ctx.target.file, edit)
    }

    private fun CharSequence.of(e: KtElement): String =
        subSequence(e.textRange.startOffset, e.textRange.endOffset).toString()

    private companion object {
        val ASSIGNMENTS = setOf("=", "+=", "-=", "*=", "/=", "%=")
    }
}
