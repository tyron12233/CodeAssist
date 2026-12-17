package dev.ide.lang.kotlin.analysis

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.WorkspaceEdit
import dev.ide.kotlin.syntax.psi.KtAnnotatedExpression
import dev.ide.kotlin.syntax.psi.KtBinaryExpression
import dev.ide.kotlin.syntax.psi.KtBinaryExpressionWithTypeRHS
import dev.ide.kotlin.syntax.psi.KtBlockExpression
import dev.ide.kotlin.syntax.psi.KtBlockStringTemplateEntry
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtConstantExpression
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtFunctionLiteral
import dev.ide.kotlin.syntax.psi.KtIfExpression
import dev.ide.kotlin.syntax.psi.KtIsExpression
import dev.ide.kotlin.syntax.psi.KtLabeledExpression
import dev.ide.kotlin.syntax.psi.KtLambdaExpression
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedDeclaration
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtObjectLiteralExpression
import dev.ide.kotlin.syntax.psi.KtParenthesizedExpression
import dev.ide.kotlin.syntax.psi.KtPostfixExpression
import dev.ide.kotlin.syntax.psi.KtPrefixExpression
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtReturnExpression
import dev.ide.kotlin.syntax.psi.KtSimpleNameStringTemplateEntry
import dev.ide.kotlin.syntax.psi.KtStringTemplateExpression
import dev.ide.kotlin.syntax.psi.KtThrowExpression
import dev.ide.kotlin.syntax.psi.KtTokens
import dev.ide.kotlin.syntax.psi.KtTryExpression
import dev.ide.kotlin.syntax.psi.KtTypeReference
import dev.ide.kotlin.syntax.psi.KtValueArgument
import dev.ide.kotlin.syntax.psi.KtValueArgumentName
import dev.ide.kotlin.syntax.psi.KtWhenExpression
import dev.ide.kotlin.syntax.psi.descendants
import dev.ide.kotlin.syntax.psi.getParentOfType
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.kotlin.KotlinLanguageBackend
import dev.ide.lang.kotlin.parse.KotlinDomNode

/**
 * Inline a local variable: replace every use with its initializer and remove the declaration. Offered on
 * the declaration's name and on any use of it.
 *
 * Locals are found by scope rather than by the resolver: the declaration is the nearest earlier `val` of
 * that name in an enclosing block, and its uses are the references of that name in the rest of that block.
 * That reading is only safe while nothing else in the block takes the name, so the refactoring declines
 * when the name is declared again, when the variable is written to, and when the declaration states a type
 * (the initializer alone might then mean something else at the use).
 */
class KotlinInlineVariableActionProvider : ActionProvider {
    override val languages = setOf(KotlinLanguageBackend.LANGUAGE_ID)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val psi = (ctx.node as? KotlinDomNode)?.psi ?: return emptyList()
        val property = declarationAt(psi, ctx.range.start) ?: return emptyList()
        val block = property.parent as? KtBlockExpression ?: return emptyList()
        val initializer = property.initializer ?: return emptyList()
        if (property.hasDelegate() || property.typeReference != null) return emptyList()
        val name = property.nameIdentifier?.text?.removeSurrounding("`") ?: return emptyList()
        val after = property.textRange.endOffset

        val uses = ArrayList<KtNameReferenceExpression>()
        for (element in block.descendants()) {
            if (element.textRange.startOffset < after) continue
            if (element is KtNamedDeclaration && element.nameIdentifier?.text?.removeSurrounding("`") == name) {
                return emptyList() // the name means something else further down
            }
            if (element !is KtNameReferenceExpression) continue
            if (element.getReferencedName() != name || !isUseOfLocal(element)) continue
            if (isWrittenTo(element)) return emptyList()
            uses += element
        }
        if (uses.isEmpty()) return emptyList()

        val text = ctx.target.parsed.text()
        val value = text.subSequence(initializer.textRange.startOffset, initializer.textRange.endOffset).toString()
        val loose = bindsLoosely(initializer)
        return listOf(object : QuickFix {
            override val title = "Inline variable '$name'"
            override val kind = CodeActionKind.REFACTOR
            override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
                val edits = ArrayList<DocumentEdit>()
                val (from, to) = declarationSpan(property, text)
                edits += DocumentEdit(from, to - from, "")
                for (use in uses) {
                    val entry = use.parent as? KtSimpleNameStringTemplateEntry
                    edits += when {
                        entry != null -> DocumentEdit(entry.textRange.startOffset, entry.textRange.length, "\${$value}")
                        loose && !isolated(use) -> DocumentEdit(use.textRange.startOffset, use.textRange.length, "($value)")
                        else -> DocumentEdit(use.textRange.startOffset, use.textRange.length, value)
                    }
                }
                return WorkspaceEdit.of(ctx2.target.file, *edits.toTypedArray())
            }
        })
    }

    /** The local declaration the caret names: the one it is on, or the one the reference under it reads. */
    private fun declarationAt(psi: KtElement, offset: Int): KtProperty? {
        var n: KtElement? = psi
        while (n != null) {
            if (n is KtProperty) {
                val nameRange = n.nameIdentifier?.textRange
                if (nameRange != null && offset >= n.textRange.startOffset && offset <= nameRange.endOffset) return n
                break
            }
            if (n is KtBlockExpression) break
            n = n.parent
        }
        val reference = (psi as? KtNameReferenceExpression ?: psi.parent as? KtNameReferenceExpression) ?: return null
        if (!isUseOfLocal(reference)) return null
        val name = reference.getReferencedName()
        val at = reference.textRange.startOffset
        var scope: KtElement? = reference.parent
        while (scope != null) {
            when (scope) {
                is KtBlockExpression -> {
                    val earlier = scope.statements.lastOrNull {
                        it is KtProperty && it.textRange.endOffset <= at &&
                            it.nameIdentifier?.text?.removeSurrounding("`") == name
                    }
                    if (earlier != null) return earlier as KtProperty
                }
                // A parameter of that name is what the reference reads, not an outer local.
                is KtFunctionLiteral -> if (scope.valueParameters.any { it.name == name }) return null
                is KtNamedFunction -> if (scope.valueParameters.any { it.name == name }) return null
                is KtClassOrObject -> return null
                else -> {}
            }
            scope = scope.parent
        }
        return null
    }

    /** False for the spots where a name is not a read of a local: `a.name`, `f(name = 1)`, a type. */
    private fun isUseOfLocal(reference: KtNameReferenceExpression): Boolean {
        val parent = reference.parent
        if (parent is KtValueArgumentName) return false
        if (parent is KtQualifiedExpression && parent.textRange.startOffset != reference.textRange.startOffset) return false
        if (parent is KtCallExpression) {
            val outer = parent.parent
            if (outer is KtQualifiedExpression && outer.textRange.startOffset != parent.textRange.startOffset) return false
        }
        return reference.getParentOfType<KtTypeReference>() == null
    }

    private fun isWrittenTo(reference: KtNameReferenceExpression): Boolean {
        val parent = reference.parent
        if (parent is KtBinaryExpression) {
            val op = parent.operationReference.text
            val isTarget = parent.left?.textRange?.startOffset == reference.textRange.startOffset
            if (isTarget && op in ASSIGNMENTS) return true
        }
        if (parent is KtPrefixExpression || parent is KtPostfixExpression) {
            val op = (parent as? KtPrefixExpression)?.operationReference?.text
                ?: (parent as KtPostfixExpression).operationReference.text
            if (op == "++" || op == "--") return true
        }
        return false
    }

    /** Whether [e] could be regrouped by an operator or a selector sitting next to it. */
    private fun bindsLoosely(e: KtExpression): Boolean = when (e) {
        is KtBinaryExpression, is KtIsExpression, is KtBinaryExpressionWithTypeRHS, is KtIfExpression,
        is KtWhenExpression, is KtTryExpression, is KtLambdaExpression, is KtPrefixExpression,
        is KtThrowExpression, is KtReturnExpression, is KtLabeledExpression, is KtAnnotatedExpression,
        is KtObjectLiteralExpression,
        -> true
        else -> false
    }

    /** Whether nothing next to [use] can regroup what replaces it. */
    private fun isolated(use: KtNameReferenceExpression): Boolean = when (use.parent) {
        is KtValueArgument, is KtParenthesizedExpression, is KtBlockStringTemplateEntry, is KtProperty,
        is KtReturnExpression, is KtBlockExpression,
        -> true
        else -> false
    }

    /** The declaration with its whole line when it has the line to itself, else just the declaration. */
    private fun declarationSpan(property: KtProperty, text: CharSequence): Pair<Int, Int> {
        val start = property.textRange.startOffset
        val end = property.textRange.endOffset
        var lineStart = start
        while (lineStart > 0 && text[lineStart - 1] != '\n') lineStart--
        var lineEnd = end
        while (lineEnd < text.length && text[lineEnd] != '\n') lineEnd++
        val alone = text.subSequence(lineStart, start).isBlank() &&
            text.subSequence(end, lineEnd).all { it.isWhitespace() || it == ';' }
        if (!alone) return start to end
        return lineStart to (if (lineEnd < text.length) lineEnd + 1 else lineEnd)
    }

    private companion object {
        val ASSIGNMENTS = setOf("=", "+=", "-=", "*=", "/=", "%=")
    }
}

/**
 * Inline a function: replace every call with the function's expression, its arguments substituted for the
 * parameters, and remove the declaration. Offered on the name of a `private` or local function, the two
 * cases where every call is in this file and can be seen without a project-wide search.
 *
 * It is deliberately narrow. The body has to be one expression (an expression body or a lone `return`),
 * the function must not be generic, overloaded, recursive or referenced as `::name`, and every call has to
 * pass plain positional or named arguments. An argument that is more than a name or a literal is only
 * substituted where its parameter is used once, since repeating it would evaluate it again.
 */
class KotlinInlineFunctionActionProvider : ActionProvider {
    override val languages = setOf(KotlinLanguageBackend.LANGUAGE_ID)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val psi = (ctx.node as? KotlinDomNode)?.psi ?: return emptyList()
        val function = psi.getParentOfType<KtNamedFunction>() ?: return emptyList()
        val nameRange = function.nameIdentifier?.textRange ?: return emptyList()
        val offset = ctx.range.start
        if (offset < nameRange.startOffset || offset > nameRange.endOffset) return emptyList()
        if (!function.isLocal && !function.hasModifier(KtTokens.PRIVATE_KEYWORD)) return emptyList()
        if (function.typeParameters.isNotEmpty() || function.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return emptyList()
        val name = function.name ?: return emptyList()
        val parameters = function.valueParameters
        if (parameters.any { it.isVarArg || it.hasDefaultValue() || it.name == null }) return emptyList()
        val parameterNames = parameters.map { it.name!! }
        val body = expressionBodyOf(function) ?: return emptyList()

        val text = ctx.target.parsed.text()
        val file = function.containingKtFile
        val calls = ArrayList<KtCallExpression>()
        for (element in file.descendants()) {
            if (element is KtNamedFunction && element !== function && element.name == name &&
                element.textRange != function.textRange
            ) return emptyList() // an overload: a call could mean either
            if (element !is KtNameReferenceExpression || element.getReferencedName() != name) continue
            val call = element.parent as? KtCallExpression
            val inside = element.textRange.startOffset >= function.textRange.startOffset &&
                element.textRange.endOffset <= function.textRange.endOffset
            if (inside) return emptyList() // recursive
            if (call == null || call.calleeExpression?.textRange != element.textRange) {
                // `a.name`, `f(name = 1)` and types are other things; anything else is a use we cannot rewrite.
                if (element.parent is KtValueArgumentName || element.getParentOfType<KtTypeReference>() != null) continue
                val qualified = element.parent as? KtQualifiedExpression
                if (qualified != null && qualified.textRange.startOffset != element.textRange.startOffset) continue
                return emptyList()
            }
            val outer = call.parent
            if (outer is KtQualifiedExpression && outer.textRange.startOffset != call.textRange.startOffset) continue
            calls += call
        }
        if (calls.isEmpty()) return emptyList()

        // Where each parameter is read in the body, as offsets into the body's own text.
        val bodyStart = body.textRange.startOffset
        val bodyText = text.subSequence(bodyStart, body.textRange.endOffset).toString()
        val reads = ArrayList<Triple<Int, Int, Int>>() // start, end (in body text), parameter index
        for (element in body.descendants() + sequenceOf(body)) {
            if (element is KtNamedDeclaration && element.nameIdentifier?.text in parameterNames) return emptyList()
            if (element !is KtNameReferenceExpression) continue
            val index = parameterNames.indexOf(element.getReferencedName())
            if (index < 0) continue
            val parent = element.parent
            if (parent is KtValueArgumentName) continue
            if (parent is KtQualifiedExpression && parent.textRange.startOffset != element.textRange.startOffset) continue
            if (parent is KtSimpleNameStringTemplateEntry) return emptyList()
            reads += Triple(element.textRange.startOffset - bodyStart, element.textRange.endOffset - bodyStart, index)
        }
        val readCounts = IntArray(parameters.size).also { counts -> reads.forEach { counts[it.third]++ } }

        val replacements = ArrayList<DocumentEdit>()
        for (call in calls) {
            if (call.lambdaArguments.isNotEmpty() || call.typeArgumentList != null) return emptyList()
            val passed = call.valueArgumentList?.arguments.orEmpty()
            if (passed.size != parameters.size) return emptyList()
            val arguments = arrayOfNulls<KtExpression>(parameters.size)
            passed.forEachIndexed { i, argument ->
                val named = argument.getArgumentName()?.referenceExpression?.getReferencedName()
                val index = if (named != null) parameterNames.indexOf(named) else i
                if (index < 0 || arguments[index] != null) return emptyList()
                arguments[index] = argument.getArgumentExpression() ?: return emptyList()
            }
            val argumentTexts = arguments.mapIndexed { i, argument ->
                argument ?: return emptyList()
                val simple = argument is KtNameReferenceExpression || argument is KtConstantExpression ||
                    argument is KtStringTemplateExpression && argument.isPlain
                if (!simple && readCounts[i] != 1) return emptyList()
                val source = text.subSequence(argument.textRange.startOffset, argument.textRange.endOffset).toString()
                if (bindsLoosely(argument)) "($source)" else source
            }
            val inlined = StringBuilder(bodyText)
            for ((start, end, index) in reads.sortedByDescending { it.first }) inlined.replace(start, end, argumentTexts[index])
            val isolated = when (call.parent) {
                is KtValueArgument, is KtParenthesizedExpression, is KtBlockStringTemplateEntry, is KtProperty,
                is KtReturnExpression, is KtBlockExpression, is KtNamedFunction,
                -> true
                else -> false
            }
            val result = if (bindsLoosely(body) && !isolated) "($inlined)" else inlined.toString()
            replacements += DocumentEdit(call.textRange.startOffset, call.textRange.length, result)
        }

        return listOf(object : QuickFix {
            override val title = "Inline function '$name'"
            override val kind = CodeActionKind.REFACTOR
            override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
                val (from, to) = wholeLines(function.textRange.startOffset, function.textRange.endOffset, text)
                return WorkspaceEdit.of(ctx2.target.file, DocumentEdit(from, to - from, ""), *replacements.toTypedArray())
            }
        })
    }

    /** The one expression the function evaluates to, or null when its body is more than that. */
    private fun expressionBodyOf(function: KtNamedFunction): KtExpression? {
        val body = function.bodyExpression ?: return null
        if (body !is KtBlockExpression) return body
        return when (val only = body.statements.singleOrNull()) {
            is KtReturnExpression -> only.returnedExpression
            else -> null
        }
    }

    private fun bindsLoosely(e: KtExpression): Boolean = when (e) {
        is KtBinaryExpression, is KtIsExpression, is KtBinaryExpressionWithTypeRHS, is KtIfExpression,
        is KtWhenExpression, is KtTryExpression, is KtLambdaExpression, is KtPrefixExpression,
        is KtThrowExpression, is KtLabeledExpression, is KtAnnotatedExpression, is KtObjectLiteralExpression,
        -> true
        else -> false
    }

    /** [start, end) widened to whole lines, with one of the blank lines around it, when nothing shares them. */
    private fun wholeLines(start: Int, end: Int, text: CharSequence): Pair<Int, Int> {
        var lineStart = start
        while (lineStart > 0 && text[lineStart - 1] != '\n') lineStart--
        var lineEnd = end
        while (lineEnd < text.length && text[lineEnd] != '\n') lineEnd++
        if (!text.subSequence(lineStart, start).isBlank() || !text.subSequence(end, lineEnd).isBlank()) return start to end
        var to = if (lineEnd < text.length) lineEnd + 1 else lineEnd
        // A declaration is usually followed by a blank line that belonged to it.
        var next = to
        while (next < text.length && (text[next] == ' ' || text[next] == '\t')) next++
        if (next < text.length && text[next] == '\n') to = next + 1
        return lineStart to to
    }
}
