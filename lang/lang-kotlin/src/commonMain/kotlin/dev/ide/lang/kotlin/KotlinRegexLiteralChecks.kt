package dev.ide.lang.kotlin

import dev.ide.lang.dom.Diagnostic
import dev.ide.lang.dom.Severity
import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtEscapeStringTemplateEntry
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtLiteralStringTemplateEntry
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtQualifiedExpression
import dev.ide.kotlin.syntax.psi.KtStringTemplateExpression
import dev.ide.lang.dom.TextRange
import dev.ide.lang.kotlin.analysis.KotlinChecker
import dev.ide.lang.resolve.RoomQueries

/**
 * Regular expressions written as string literals, checked where they are written rather than when the
 * program first runs them: `Regex("...")`, `"...".toRegex()` and `Pattern.compile("...")`.
 *
 * The pattern is compiled by the platform's own engine, which on a device is the engine the app being
 * written will use. A literal with a template in it has no fixed value and is left alone. A warning, not an
 * error: the code compiles, and engines differ at the edges.
 */
internal fun KotlinSemanticChecks.regexLiteralCheckers(): List<KotlinChecker> = listOf(
    KotlinChecker(KtCallExpression::class) { psi -> report(invalidRegexLiteral(psi as KtCallExpression)) },
    KotlinChecker(KtNamedFunction::class) { psi -> reportAll(roomQueryProblems(psi as KtNamedFunction)) },
)

/**
 * A Room `@Query` on a DAO function, checked by [RoomQueries]: the statement kind, closed quotes and
 * parentheses, and bind variables against the function's parameters. Recognised by the annotation's name
 * and a single string literal argument, so a `Query` of some other library with the same shape gets the same
 * reading; that is why these are warnings.
 */
internal fun roomQueryProblems(function: KtNamedFunction): List<Diagnostic> {
    val entry = function.annotationEntries.firstOrNull { it.shortName?.asString() == "Query" } ?: return emptyList()
    val argument = entry.valueArguments.singleOrNull() ?: return emptyList()
    val template = argument.getArgumentExpression() as? KtStringTemplateExpression ?: return emptyList()
    val sql = literalValue(template) ?: return emptyList()
    val parameters = function.valueParameters.mapNotNull { it.name }
    val result = RoomQueries.check(sql, parameters)
    val out = ArrayList<Diagnostic>()
    // Offsets into the value are offsets into the source only when no escape changed the length.
    val exact = template.entries.none { it is KtEscapeStringTemplateEntry }
    val whole = template.textRange
    val contentStart = whole.startOffset + if (template.text.startsWith("\"\"\"")) 3 else 1
    for (problem in result.problems) {
        val range = if (exact && problem.end > problem.start) TextRange(contentStart + problem.start, contentStart + problem.end)
        else TextRange(whole.startOffset, whole.endOffset)
        out += Diagnostic(range, Severity.WARNING, problem.message, KotlinDiagnosticCodes.ROOM_QUERY)
    }
    // A continuation and a callback are parameters Room fills in, not ones the query binds.
    for (parameter in function.valueParameters) {
        val name = parameter.name ?: continue
        if (name !in result.unusedParameters) continue
        val at = parameter.nameIdentifier?.textRange ?: continue
        out += Diagnostic(
            TextRange(at.startOffset, at.endOffset), Severity.WARNING,
            "Parameter '$name' is not used in the query", KotlinDiagnosticCodes.ROOM_QUERY,
        )
    }
    return out
}

internal fun invalidRegexLiteral(call: KtCallExpression): Diagnostic? {
    val callee = (call.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
    val qualified = (call.parent as? KtQualifiedExpression)?.takeIf { it.textRange.endOffset == call.textRange.endOffset }
    val literal: KtExpression? = when (callee) {
        "Regex" -> call.valueArgumentList?.arguments?.firstOrNull()?.takeIf { it.getArgumentName() == null }?.getArgumentExpression()
        "toRegex" -> qualified?.receiverExpression
        "compile" -> {
            val receiver = qualified?.receiverExpression?.text
            if (receiver == "Pattern" || receiver == "java.util.regex.Pattern") {
                call.valueArgumentList?.arguments?.firstOrNull()?.getArgumentExpression()
            } else null
        }
        else -> null
    }
    val template = literal as? KtStringTemplateExpression ?: return null
    val pattern = literalValue(template) ?: return null
    val problem = try {
        Regex(pattern)
        return null
    } catch (e: Exception) {
        e.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
    }
    val message = if (problem.isEmpty()) "Invalid regular expression" else "Invalid regular expression: $problem"
    val r = template.textRange
    return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, message, KotlinDiagnosticCodes.INVALID_REGEX)
}

/** The string a literal stands for, or null when a template entry or an undefined escape leaves it unknown. */
private fun literalValue(template: KtStringTemplateExpression): String? {
    val out = StringBuilder()
    for (entry in template.entries) {
        when (entry) {
            is KtLiteralStringTemplateEntry -> out.append(entry.text)
            is KtEscapeStringTemplateEntry -> out.append(KotlinLiteralChecks.escapedStringToCharacter(entry.text) ?: return null)
            else -> return null
        }
    }
    return out.toString()
}
