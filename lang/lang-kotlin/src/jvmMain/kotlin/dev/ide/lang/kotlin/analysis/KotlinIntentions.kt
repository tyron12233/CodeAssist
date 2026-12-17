package dev.ide.lang.kotlin.analysis

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.WorkspaceEdit
import dev.ide.kotlin.syntax.psi.KtArrayAccessExpression
import dev.ide.kotlin.syntax.psi.KtBinaryExpression
import dev.ide.kotlin.syntax.psi.KtBlockExpression
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtConstantExpression
import dev.ide.kotlin.syntax.psi.KtDeclaration
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtFile
import dev.ide.kotlin.syntax.psi.KtFunctionLiteral
import dev.ide.kotlin.syntax.psi.KtIfExpression
import dev.ide.kotlin.syntax.psi.KtIsExpression
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtParenthesizedExpression
import dev.ide.kotlin.syntax.psi.KtPrefixExpression
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtStringTemplateExpression
import dev.ide.kotlin.syntax.psi.KtThisExpression
import dev.ide.kotlin.syntax.psi.KtWhenConditionInRange
import dev.ide.kotlin.syntax.psi.KtWhenConditionIsPattern
import dev.ide.kotlin.syntax.psi.KtWhenConditionWithExpression
import dev.ide.kotlin.syntax.psi.KtWhenExpression
import dev.ide.lang.dom.DomNode
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.kotlin.KotlinLanguageBackend
import dev.ide.lang.kotlin.KotlinSourceAnalyzer
import dev.ide.lang.kotlin.parse.KotlinDomNode

/**
 * The second set of Kotlin caret intentions: small rewrites between two equivalent spellings of the same
 * code. Each one is keyed on a narrow anchor (an operator, a keyword, a declaration name) so the list at
 * any caret stays short.
 *
 * All of them decide applicability on the tree alone. Only splitting a declaration needs a type, and it
 * resolves it inside `computeEdits`, which runs for the intention the user picked.
 */
private val KOTLIN = KotlinLanguageBackend.LANGUAGE_ID

private const val STEP = "    "

private val COMPARISON_NEGATION = mapOf(
    "==" to "!=", "!=" to "==", "===" to "!==", "!==" to "===",
    "<" to ">=", ">=" to "<", ">" to "<=", "<=" to ">",
    "in" to "!in", "!in" to "in",
)

/** What an operator becomes when its operands trade places. */
private val FLIPPED = mapOf(
    "==" to "==", "!=" to "!=", "===" to "===", "!==" to "!==",
    "&&" to "&&", "||" to "||", "+" to "+", "*" to "*",
    "<" to ">", ">" to "<", "<=" to ">=", ">=" to "<=",
)

// ---------------------------------------------------------------------------------------------------
// Invert if
// ---------------------------------------------------------------------------------------------------

/**
 * Negate the condition of an `if`/`else` and swap its branches. Offered from the `if` keyword through the
 * end of the condition. An `else if` chain is left alone: swapping would nest the chain under the `then`
 * and change which `if` the trailing `else` belongs to.
 */
class KotlinInvertIfActionProvider : ActionProvider {
    override val languages = setOf(KOTLIN)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val ifExpr = ctx.nearest<KtIfExpression>() ?: return emptyList()
        val condition = ifExpr.condition ?: return emptyList()
        val then = ifExpr.then ?: return emptyList()
        val otherwise = ifExpr.`else` ?: return emptyList()
        if (otherwise is KtIfExpression) return emptyList()
        val offset = ctx.range.start
        if (offset < ifExpr.textRange.startOffset || offset > condition.textRange.endOffset + 1) return emptyList()
        val text = ctx.target.parsed.text()
        val negated = negate(condition, text, embedded = false)
        return listOf(
            intention("Invert 'if' condition") {
                listOf(
                    replace(condition, negated),
                    replace(then, text.of(otherwise)),
                    replace(otherwise, text.of(then)),
                )
            },
        )
    }
}

// ---------------------------------------------------------------------------------------------------
// Flip operator
// ---------------------------------------------------------------------------------------------------

/**
 * Swap the operands of a commutative operator or a comparison, turning the comparison around so the
 * meaning holds (`a < b` to `b > a`). Offered on the operator itself. `+` is skipped when a string literal
 * takes part, where the order is the result.
 */
class KotlinFlipBinaryActionProvider : ActionProvider {
    override val languages = setOf(KOTLIN)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val binary = ctx.binaryAtOperator() ?: return emptyList()
        val op = binary.operationReference.text
        val flipped = FLIPPED[op] ?: return emptyList()
        val left = binary.left ?: return emptyList()
        val right = binary.right ?: return emptyList()
        if (op == "+" && plusOperands(binary).any { it is KtStringTemplateExpression }) return emptyList()
        val text = ctx.target.parsed.text()
        return listOf(
            intention("Flip '$op'") {
                listOf(
                    replace(left, text.of(right)),
                    replace(binary.operationReference, flipped),
                    replace(right, text.of(left)),
                )
            },
        )
    }
}

// ---------------------------------------------------------------------------------------------------
// De Morgan
// ---------------------------------------------------------------------------------------------------

/**
 * Rewrite a chain of `&&` as the equivalent `||` and back: `a && b` to `!(!a || !b)`, and `!(a && b)` to
 * `!a || !b`. Offered on the operator; the whole chain of that operator converts together.
 */
class KotlinDeMorganActionProvider : ActionProvider {
    override val languages = setOf(KOTLIN)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val at = ctx.binaryAtOperator() ?: return emptyList()
        val op = at.operationReference.text
        val other = when (op) {
            "&&" -> "||"
            "||" -> "&&"
            else -> return emptyList()
        }
        var top: KtBinaryExpression = at
        while (true) {
            val parent = top.parent as? KtBinaryExpression ?: break
            if (parent.operationReference.text != op) break
            top = parent
        }
        val operands = chainOperands(top, op)
        if (operands.size < 2) return emptyList()
        val text = ctx.target.parsed.text()
        val joined = operands.joinToString(" $other ") { negate(it, text, embedded = true) }

        // `!( chain )` already carries the outer negation, so it cancels instead of doubling.
        val paren = top.parent as? KtParenthesizedExpression
        val outerNot = (paren?.parent as? KtPrefixExpression)?.takeIf { it.operationReference.text == "!" }
        val (target, replacement) = if (outerNot != null) {
            val needsParens = outerNot.parent.let {
                it is KtBinaryExpression || it is KtPrefixExpression || it is KtQualifiedExpression || it is KtIsExpression
            }
            outerNot to if (needsParens) "($joined)" else joined
        } else {
            top to "!($joined)"
        }
        return listOf(intention("Replace '$op' with '$other'") { listOf(replace(target, replacement)) })
    }

    private fun chainOperands(e: KtExpression, op: String): List<KtExpression> {
        if (e is KtBinaryExpression && e.operationReference.text == op) {
            val left = e.left ?: return emptyList()
            val right = e.right ?: return emptyList()
            return chainOperands(left, op) + chainOperands(right, op)
        }
        return listOf(e)
    }
}

// ---------------------------------------------------------------------------------------------------
// Concatenation to template
// ---------------------------------------------------------------------------------------------------

/**
 * Turn a `"a" + b + "c"` chain into a single string template. Offered when the chain starts with a
 * string literal, which is what makes every `+` in it string concatenation without asking the resolver.
 * Raw strings are left alone, since their escaping rules differ.
 */
class KotlinConcatToTemplateActionProvider : ActionProvider {
    override val languages = setOf(KOTLIN)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        var top = nearestPlus(ctx) ?: return emptyList()
        while (true) {
            val parent = top.parent as? KtBinaryExpression ?: break
            if (parent.operationReference.text != "+" || !sameRange(parent.left, top)) break
            top = parent
        }
        val operands = plusOperands(top)
        if (operands.size < 2) return emptyList()
        val text = ctx.target.parsed.text()
        if (operands.first() !is KtStringTemplateExpression) return emptyList()
        if (operands.any { it is KtStringTemplateExpression && text.of(it).startsWith("\"\"\"") }) return emptyList()

        val parts = operands.map { partOf(it, text) }
        val template = buildString {
            append('"')
            parts.forEachIndexed { i, part ->
                when (part) {
                    is Part.Literal -> append(part.text)
                    is Part.Block -> append("\${").append(part.text).append('}')
                    is Part.Name -> {
                        val next = (parts.getOrNull(i + 1) as? Part.Literal)?.text?.firstOrNull()
                        val glued = next != null && (next.isLetterOrDigit() || next == '_')
                        if (glued || part.text.startsWith("`")) {
                            append("\${").append(part.text).append('}')
                        } else {
                            append('$').append(part.text)
                        }
                    }
                }
            }
            append('"')
        }
        return listOf(intention("Convert concatenation to template") { listOf(replace(top, template)) })
    }

    private fun nearestPlus(ctx: EditorActionContext): KtBinaryExpression? {
        var n: KtElement? = ctx.node.ktPsi()
        while (n != null) {
            if (n is KtBinaryExpression && n.operationReference.text == "+") return n
            // A concatenation further out is not the one being edited.
            if (n is KtBlockExpression || n is KtFunctionLiteral || n is KtDeclaration || n is KtCallExpression) return null
            n = n.parent
        }
        return null
    }

    private fun partOf(operand: KtExpression, text: CharSequence): Part {
        var e = operand
        while (e is KtParenthesizedExpression) e = e.expression ?: break
        val source = text.of(e)
        return when (e) {
            is KtStringTemplateExpression -> Part.Literal(source.substring(1, source.length - 1))
            is KtNameReferenceExpression -> Part.Name(source)
            is KtThisExpression -> if (source == "this") Part.Name(source) else Part.Block(source)
            is KtConstantExpression -> when {
                source.startsWith("'") -> Part.Literal(charAsTemplateText(source))
                source == "true" || source == "false" || source == "null" -> Part.Literal(source)
                source.all { it.isDigit() } -> Part.Literal(source)
                // A suffixed or fractional literal prints differently from how it is written (`1L` is "1").
                else -> Part.Block(source)
            }
            else -> Part.Block(source)
        }
    }

    /** The body of a char literal as it reads inside a string literal. */
    private fun charAsTemplateText(literal: String): String = when (val body = literal.substring(1, literal.length - 1)) {
        "\"" -> "\\\""
        "$" -> "\\$"
        "\\'" -> "'"
        else -> body
    }

    private sealed interface Part {
        val text: String

        class Literal(override val text: String) : Part
        class Name(override val text: String) : Part
        class Block(override val text: String) : Part
    }
}

// ---------------------------------------------------------------------------------------------------
// if <-> when
// ---------------------------------------------------------------------------------------------------

/**
 * Convert an `if`/`else if` chain to a `when` and a `when` back to the chain, offered on the keyword.
 *
 * Going to `when`, a chain that tests one name throughout (`x == 1`, `x is T`, `x in r`, joined by `||`)
 * becomes `when (x)`. Going back, a subject is only expanded when it is a plain name, since the chain
 * mentions it once per branch and anything else would be evaluated more than once.
 */
class KotlinIfWhenActionProvider : ActionProvider {
    override val languages = setOf(KOTLIN)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val offset = ctx.range.start
        var n: KtElement? = ctx.node.ktPsi()
        while (n != null) {
            if (n is KtIfExpression && offset >= n.textRange.startOffset && offset <= n.textRange.startOffset + 2) {
                return listOfNotNull(ifToWhen(n, ctx))
            }
            if (n is KtWhenExpression && offset >= n.textRange.startOffset && offset <= n.textRange.startOffset + 4) {
                return listOfNotNull(whenToIf(n, ctx))
            }
            if (n is KtDeclaration) return emptyList()
            n = n.parent
        }
        return emptyList()
    }

    // ---- if to when ----

    private fun ifToWhen(start: KtIfExpression, ctx: EditorActionContext): QuickFix? {
        val text = ctx.target.parsed.text()
        if (isElseIf(start)) return null // offered on the `if` that heads the chain
        val branches = ArrayList<Pair<KtExpression, KtExpression>>()
        var cursor: KtIfExpression = start
        var tail: KtExpression?
        while (true) {
            val condition = cursor.condition ?: return null
            val then = cursor.then ?: return null
            branches += condition to then
            val next = cursor.`else`
            if (next is KtIfExpression) cursor = next else { tail = next; break }
        }
        if (branches.size < 2 && tail == null) return null

        val indent = indentAt(text, start.textRange.startOffset)
        val inner = indent + STEP
        val subject = commonSubject(branches.map { it.first }, text)
        val rendered = buildString {
            append("when")
            if (subject != null) append(" (").append(subject).append(')')
            append(" {\n")
            for ((condition, body) in branches) {
                val label = if (subject != null) {
                    alternatives(condition).joinToString(", ") { subjectCondition(it, text)!!.second }
                } else {
                    text.of(condition)
                }
                append(inner).append(label).append(" -> ").append(entryBody(body, text)).append('\n')
            }
            if (tail != null) append(inner).append("else -> ").append(entryBody(tail, text)).append('\n')
            append(indent).append('}')
        }
        return intention("Replace 'if' with 'when'") { listOf(replace(start, rendered)) }
    }

    private fun isElseIf(ifExpr: KtIfExpression): Boolean {
        var p: KtElement? = ifExpr.parent
        repeat(2) {
            val owner = p as? KtIfExpression
            if (owner != null) return sameRange(owner.`else`, ifExpr)
            p = p?.parent
        }
        return false
    }

    /** The body of a `when` entry: a one-line block collapses to its statement, anything else moves in a level. */
    private fun entryBody(body: KtExpression, text: CharSequence): String {
        val source = text.of(body)
        if (body is KtBlockExpression) {
            val only = body.statements.singleOrNull()
            if (only != null && '\n' !in text.of(only) && "//" !in source && "/*" !in source) return text.of(only)
            if (body.statements.isEmpty() && "//" !in source && "/*" !in source) return "{}"
        }
        return source.replace("\n", "\n$STEP")
    }

    /** `a || b || c` as its alternatives, parentheses dropped. */
    private fun alternatives(condition: KtExpression): List<KtExpression> {
        var e = condition
        while (e is KtParenthesizedExpression) e = e.expression ?: break
        if (e is KtBinaryExpression && e.operationReference.text == "||") {
            val left = e.left ?: return listOf(e)
            val right = e.right ?: return listOf(e)
            return alternatives(left) + alternatives(right)
        }
        return listOf(e)
    }

    /** The one name every condition tests, or null when the chain is not a test of a single name. */
    private fun commonSubject(conditions: List<KtExpression>, text: CharSequence): String? {
        var subject: String? = null
        for (condition in conditions) {
            for (alternative in alternatives(condition)) {
                val (name, _) = subjectCondition(alternative, text) ?: return null
                if (subject == null) subject = name else if (subject != name) return null
            }
        }
        return subject
    }

    /** [e] as `(subject name, when-condition text)`, or null when it does not test a plain name. */
    private fun subjectCondition(e: KtExpression, text: CharSequence): Pair<String, String>? {
        if (e is KtIsExpression) {
            val lhs = e.leftHandSide as? KtNameReferenceExpression ?: return null
            val type = e.typeReference ?: return null
            return text.of(lhs) to (if (e.isNegated) "!is " else "is ") + text.of(type)
        }
        if (e is KtBinaryExpression) {
            val lhs = e.left as? KtNameReferenceExpression ?: return null
            val rhs = e.right ?: return null
            return when (val op = e.operationReference.text) {
                "==" -> text.of(lhs) to text.of(rhs)
                "in", "!in" -> text.of(lhs) to "$op ${text.of(rhs)}"
                else -> null
            }
        }
        return null
    }

    // ---- when to if ----

    private fun whenToIf(whenExpr: KtWhenExpression, ctx: EditorActionContext): QuickFix? {
        val text = ctx.target.parsed.text()
        if (whenExpr.subjectVariable != null) return null
        val entries = whenExpr.entries
        if (entries.isEmpty() || entries.first().isElse) return null
        if (entries.any { it.guard != null }) return null
        if (entries.dropLast(1).any { it.isElse }) return null
        val hasElse = entries.last().isElse
        // Without an `else` the chain is only a statement; as a value it would not compile.
        if (!hasElse && whenExpr.parent !is KtBlockExpression) return null

        val subjectExpr = whenExpr.subjectExpression
        val subject = subjectExpr?.let { text.of(it) }
        if (subjectExpr != null && !(subjectExpr is KtNameReferenceExpression || subjectExpr is KtThisExpression)) return null

        val branches = ArrayList<Pair<String?, KtExpression>>()
        for (entry in entries) {
            val body = entry.expression ?: return null
            if (entry.isElse) {
                branches += null to body
                continue
            }
            val tests = entry.conditions.map { condition ->
                when (condition) {
                    is KtWhenConditionWithExpression -> {
                        val e = condition.expression ?: return null
                        if (subject == null) text.of(e) else "$subject == ${operand(e, text)}"
                    }
                    is KtWhenConditionInRange -> {
                        val range = condition.rangeExpression ?: return null
                        if (subject == null) return null
                        "$subject ${if (condition.isNegated) "!in" else "in"} ${text.of(range)}"
                    }
                    is KtWhenConditionIsPattern -> {
                        val type = condition.typeReference ?: return null
                        if (subject == null) return null
                        "$subject ${if (condition.isNegated) "!is" else "is"} ${text.of(type)}"
                    }
                    else -> return null
                }
            }
            if (tests.isEmpty()) return null
            branches += tests.joinToString(" || ") to body
        }

        val indent = indentAt(text, whenExpr.textRange.startOffset)
        val oneLiners = branches.all { (_, body) -> body !is KtBlockExpression && '\n' !in text.of(body) }
        val rendered = buildString {
            branches.forEachIndexed { i, (test, body) ->
                if (i > 0) append(if (oneLiners) "\n${indent}else " else " else ")
                if (test != null) append("if (").append(test).append(") ")
                append(if (oneLiners) text.of(body) else braced(body, text, indent))
            }
        }
        return intention("Replace 'when' with 'if'") { listOf(replace(whenExpr, rendered)) }
    }

    /** The right side of a generated `subject == e`, parenthesized when `e` binds looser than `==`. */
    private fun operand(e: KtExpression, text: CharSequence): String =
        if (e is KtBinaryExpression || e is KtIsExpression) "(${text.of(e)})" else text.of(e)

    /** [body] as an `if` branch block, one level shallower than it sat inside the `when`. */
    private fun braced(body: KtExpression, text: CharSequence, indent: String): String {
        val source = text.of(body)
        if (body is KtBlockExpression) return dedent(source)
        return "{\n$indent$STEP$source\n$indent}"
    }

    private fun dedent(source: String): String = source.split("\n").mapIndexed { i, line ->
        when {
            i == 0 -> line
            line.startsWith(STEP) -> line.substring(STEP.length)
            line.startsWith("\t") -> line.substring(1)
            else -> line
        }
    }.joinToString("\n")
}

// ---------------------------------------------------------------------------------------------------
// Split and join a declaration
// ---------------------------------------------------------------------------------------------------

/**
 * Split a local `val x = e` into the declaration and a separate assignment, and join the two back when the
 * assignment is the very next statement. Offered from the `val`/`var` keyword through the name.
 */
class KotlinSplitJoinDeclarationActionProvider : ActionProvider {
    override val languages = setOf(KOTLIN)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val property = ctx.nearest<KtProperty>() ?: return emptyList()
        val block = property.parent as? KtBlockExpression ?: return emptyList()
        val nameRange = property.nameIdentifier?.textRange ?: return emptyList()
        val offset = ctx.range.start
        if (offset < property.textRange.startOffset || offset > nameRange.endOffset) return emptyList()
        if (property.hasDelegate()) return emptyList()
        val text = ctx.target.parsed.text()
        val name = text.subSequence(nameRange.startOffset, nameRange.endOffset).toString()
        val indent = indentAt(text, property.textRange.startOffset)
        val declared = property.typeReference

        val initializer = property.initializer
        if (initializer != null) {
            val initializerNode = ctx.domFor(initializer)
            val initializerText = text.of(initializer)
            return listOf(object : QuickFix {
                override val title = "Split property declaration"
                override val kind = CodeActionKind.REFACTOR
                override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
                    val assignment = "\n$indent$name = $initializerText"
                    if (declared != null) {
                        val from = declared.textRange.endOffset
                        return WorkspaceEdit.of(
                            ctx2.target.file,
                            DocumentEdit(from, property.textRange.endOffset - from, assignment),
                        )
                    }
                    // The declaration loses the initializer its type was inferred from, so it has to be written.
                    val type = initializerNode?.let { ctx2.target.resolver.resolveType(it) }
                        ?.let { renderKotlinType(it) } ?: return WorkspaceEdit.EMPTY
                    val from = nameRange.endOffset
                    return WorkspaceEdit.of(
                        ctx2.target.file,
                        DocumentEdit(from, property.textRange.endOffset - from, ": $type$assignment"),
                    )
                }
            })
        }

        val statements = block.statements
        val at = statements.indexOfFirst { sameRange(it, property) }
        val next = statements.getOrNull(at + 1) as? KtBinaryExpression ?: return emptyList()
        if (at < 0 || next.operationReference.text != "=") return emptyList()
        val target = next.left as? KtNameReferenceExpression ?: return emptyList()
        val value = next.right ?: return emptyList()
        if (text.of(target) != name) return emptyList()
        val from = property.textRange.endOffset
        return listOf(
            intention("Join declaration and assignment") {
                listOf(DocumentEdit(from, value.textRange.startOffset - from, " = "))
            },
        )
    }
}

// ---------------------------------------------------------------------------------------------------
// Trailing lambda
// ---------------------------------------------------------------------------------------------------

/**
 * Move a call's last lambda argument out of the parentheses, and a trailing lambda back in. Offered on the
 * call up to the lambda's opening brace, not from inside the lambda body.
 */
class KotlinTrailingLambdaActionProvider : ActionProvider {
    override val languages = setOf(KOTLIN)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val offset = ctx.range.start
        var n: KtElement? = ctx.node.ktPsi()
        while (n != null) {
            if (n is KtCallExpression) actionFor(n, offset, ctx.target.parsed.text())?.let { return listOf(it) }
            if (n is KtDeclaration && n !is KtFunctionLiteral) return emptyList()
            n = n.parent
        }
        return emptyList()
    }

    private fun actionFor(call: KtCallExpression, offset: Int, text: CharSequence): QuickFix? {
        val argumentList = call.valueArgumentList
        val trailing = call.lambdaArguments

        if (trailing.isEmpty()) {
            val arguments = argumentList?.arguments ?: return null
            val last = arguments.lastOrNull() ?: return null
            val lambda = last.getArgumentExpression() as? KtLambdaExpression ?: return null
            if (last.getArgumentName() != null) return null
            if (offset < call.textRange.startOffset || offset > lambda.textRange.startOffset + 1) return null
            val lambdaText = text.of(lambda)
            val edit = if (arguments.size == 1) {
                DocumentEdit(argumentList.textRange.startOffset, argumentList.textRange.length, " $lambdaText")
            } else {
                val previousEnd = arguments[arguments.size - 2].textRange.endOffset
                DocumentEdit(previousEnd, argumentList.textRange.endOffset - previousEnd, ") $lambdaText")
            }
            return intention("Move lambda out of parentheses") { listOf(edit) }
        }

        val lambdaArgument = trailing.singleOrNull() ?: return null
        val lambda = lambdaArgument.getArgumentExpression() as? KtLambdaExpression ?: return null
        if (offset < call.textRange.startOffset || offset > lambda.textRange.startOffset + 1) return null
        val lambdaText = text.of(lambda)
        val end = lambdaArgument.textRange.endOffset
        val edit = if (argumentList != null) {
            val closing = argumentList.textRange.endOffset - 1
            val separator = if (argumentList.arguments.isEmpty()) "" else ", "
            DocumentEdit(closing, end - closing, "$separator$lambdaText)")
        } else {
            val from = (call.typeArgumentList ?: call.calleeExpression ?: return null).textRange.endOffset
            DocumentEdit(from, end - from, "($lambdaText)")
        }
        return intention("Move lambda into parentheses") { listOf(edit) }
    }
}

// ---------------------------------------------------------------------------------------------------
// Argument names
// ---------------------------------------------------------------------------------------------------

/**
 * Name the positional arguments of the call at the caret after the parameters they fill. The one rewrite
 * here that needs the resolver to list, so it asks only once the tree shows a call with a positional
 * argument under the caret.
 */
class KotlinArgumentNamesActionProvider : ActionProvider {
    override val languages = setOf(KOTLIN)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val call = ctx.nearest<KtCallExpression>() ?: return emptyList()
        val arguments = call.valueArgumentList?.arguments ?: return emptyList()
        if (arguments.none { it.getArgumentName() == null }) return emptyList()
        val analyzer = ctx.target.resolver as? KotlinSourceAnalyzer ?: return emptyList()
        val fix = analyzer.argumentNamesFix(ctx.target.file, ctx.range.start) ?: return emptyList()
        return listOf(intention(fix.title) { fix.edits })
    }
}

// ---------------------------------------------------------------------------------------------------
// Lambda to reference
// ---------------------------------------------------------------------------------------------------

/**
 * Replace a lambda that only forwards its parameters to one function with a reference to that function.
 * Asks the resolver only once the tree shows a lambda whose whole body is a single call.
 */
class KotlinLambdaToReferenceActionProvider : ActionProvider {
    override val languages = setOf(KOTLIN)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val lambda = ctx.nearest<KtLambdaExpression>() ?: return emptyList()
        if (lambda.bodyExpression?.statements?.singleOrNull() !is KtCallExpression) return emptyList()
        val analyzer = ctx.target.resolver as? KotlinSourceAnalyzer ?: return emptyList()
        val fix = analyzer.lambdaToReferenceFix(ctx.target.file, ctx.range.start) ?: return emptyList()
        return listOf(intention(fix.title) { fix.edits })
    }
}

// ---------------------------------------------------------------------------------------------------
// Shared helpers
// ---------------------------------------------------------------------------------------------------

/**
 * [e] negated, as source. With [embedded] the result is about to sit beside another operator, so a
 * cancelled `!( ... )` keeps its parentheses.
 */
private fun negate(e: KtExpression, text: CharSequence, embedded: Boolean): String {
    val source = text.of(e)
    return when (e) {
        is KtPrefixExpression -> {
            val base = e.baseExpression
            when {
                e.operationReference.text != "!" || base == null -> "!($source)"
                base is KtParenthesizedExpression && !embedded -> base.expression?.let { text.of(it) } ?: text.of(base)
                else -> text.of(base)
            }
        }
        is KtBinaryExpression -> {
            val op = e.operationReference
            val opposite = COMPARISON_NEGATION[op.text] ?: return "!($source)"
            text.subSequence(e.textRange.startOffset, op.textRange.startOffset).toString() + opposite +
                text.subSequence(op.textRange.endOffset, e.textRange.endOffset)
        }
        is KtIsExpression -> {
            val lhs = e.leftHandSide
            val type = e.typeReference
            if (lhs == null || type == null) "!($source)"
            else "${text.of(lhs)} ${if (e.isNegated) "is" else "!is"} ${text.of(type)}"
        }
        is KtConstantExpression -> when (source) {
            "true" -> "false"
            "false" -> "true"
            else -> "!($source)"
        }
        is KtNameReferenceExpression, is KtCallExpression, is KtQualifiedExpression,
        is KtArrayAccessExpression, is KtThisExpression,
        -> "!$source"
        else -> "!($source)"
    }
}

/** The operands of a left-leaning `a + b + c` chain, in order. */
private fun plusOperands(e: KtExpression): List<KtExpression> {
    if (e is KtBinaryExpression && e.operationReference.text == "+") {
        val left = e.left ?: return listOf(e)
        val right = e.right ?: return listOf(e)
        return plusOperands(left) + right
    }
    return listOf(e)
}

/** The binary expression whose operator the caret is on. */
private fun EditorActionContext.binaryAtOperator(): KtBinaryExpression? {
    val offset = range.start
    var n: KtElement? = node.ktPsi()
    while (n != null) {
        if (n is KtBinaryExpression) {
            val op = n.operationReference.textRange
            if (offset >= op.startOffset && offset <= op.endOffset) return n
        }
        if (n is KtBlockExpression || n is KtDeclaration) return null
        n = n.parent
    }
    return null
}

private fun intention(title: String, edits: () -> List<DocumentEdit>): QuickFix = object : QuickFix {
    override val title = title
    override val kind = CodeActionKind.REFACTOR
    override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit =
        WorkspaceEdit.of(ctx.target.file, *edits().toTypedArray())
}

private fun replace(element: KtElement, newText: String): DocumentEdit =
    DocumentEdit(element.textRange.startOffset, element.textRange.length, newText)

private fun CharSequence.of(element: KtElement): String =
    subSequence(element.textRange.startOffset, element.textRange.endOffset).toString()

private fun sameRange(a: KtElement?, b: KtElement?): Boolean =
    a != null && b != null && a.textRange.startOffset == b.textRange.startOffset &&
        a.textRange.endOffset == b.textRange.endOffset

private fun DomNode.ktPsi(): KtElement? = (this as? KotlinDomNode)?.psi

private fun EditorActionContext.domFor(psi: KtElement): DomNode? {
    val owner = (node as? KotlinDomNode)?.owner ?: return null
    return if (psi is KtFile) owner else owner.adapt(psi)
}

private inline fun <reified T : KtElement> EditorActionContext.nearest(): T? {
    var n: KtElement? = node.ktPsi()
    while (n != null) {
        if (n is T) return n
        n = n.parent
    }
    return null
}

private fun indentAt(text: CharSequence, offset: Int): String {
    var start = offset.coerceIn(0, text.length)
    while (start > 0 && text[start - 1] != '\n') start--
    var end = start
    while (end < text.length && (text[end] == ' ' || text[end] == '\t')) end++
    return text.subSequence(start, end).toString()
}
