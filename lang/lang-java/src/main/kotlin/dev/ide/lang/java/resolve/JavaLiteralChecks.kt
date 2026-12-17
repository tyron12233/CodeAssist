package dev.ide.lang.java.resolve

import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import dev.ide.lang.dom.Diagnostic
import dev.ide.lang.dom.Severity
import dev.ide.lang.dom.TextRange
import dev.ide.lang.java.parse.JavaDiagnosticCodes
import dev.ide.lang.resolve.RoomQueries

/**
 * What a string literal means to the API it is handed to, checked where it is written: a regular expression
 * given to `Pattern.compile` or one of `String`'s regex methods, and the SQL of a Room `@Query`.
 *
 * Both are warnings. The code compiles either way, the regex engine on a desktop JVM and on a device differ
 * at the edges, and a `Query` annotation is recognised by its name. Call under the PSI parse lock.
 */
internal object JavaLiteralChecks {

    private val STRING_REGEX_METHODS = setOf("matches", "replaceAll", "replaceFirst", "split")

    fun checkCall(call: PsiMethodCallExpression, out: MutableList<Diagnostic>) {
        val name = call.methodExpression.referenceName ?: return
        val pattern = call.argumentList.expressions.firstOrNull() ?: return
        val owner = when {
            name == "compile" -> "java.util.regex.Pattern"
            name in STRING_REGEX_METHODS -> "java.lang.String"
            else -> return
        }
        // Only a literal: anything computed has no value to check here.
        val literal = pattern as? PsiLiteralExpression ?: return
        val value = literal.value as? String ?: return
        if (call.resolveMethod()?.containingClass?.qualifiedName != owner) return
        val problem = try {
            Regex(value)
            return
        } catch (e: Exception) {
            e.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        }
        out += warning(literal, if (problem.isEmpty()) "Invalid regular expression" else "Invalid regular expression: $problem", JavaDiagnosticCodes.INVALID_REGEX)
    }

    fun checkMethod(method: PsiMethod, out: MutableList<Diagnostic>) {
        val annotation = method.modifierList.annotations.firstOrNull {
            it.nameReferenceElement?.referenceName == "Query"
        } ?: return
        val value = annotation.findAttributeValue("value") as? PsiExpression ?: return
        // A long query is usually several literals joined with `+`, which is still one constant.
        val sql = JavaPsiFacade.getInstance(method.project).constantEvaluationHelper
            .computeConstantExpression(value) as? String ?: return
        val parameters = method.parameterList.parameters
        val result = RoomQueries.check(sql, parameters.map { it.name })
        val literal = value as? PsiLiteralExpression
        val exact = literal != null && literal.text.length == sql.length + 2
        for (problem in result.problems) {
            out += if (exact && problem.end > problem.start) {
                val start = value.textRange.startOffset + 1
                Diagnostic(TextRange(start + problem.start, start + problem.end), Severity.WARNING, problem.message, code = JavaDiagnosticCodes.ROOM_QUERY)
            } else {
                warning(value, problem.message, JavaDiagnosticCodes.ROOM_QUERY)
            }
        }
        for (parameter in parameters) {
            if (parameter.name !in result.unusedParameters) continue
            val at = parameter.nameIdentifier ?: continue
            out += warning(at, "Parameter '${parameter.name}' is not used in the query", JavaDiagnosticCodes.ROOM_QUERY)
        }
    }

    private fun warning(element: PsiElement, message: String, code: String): Diagnostic {
        val r = element.textRange
        return Diagnostic(TextRange(r.startOffset, r.endOffset), Severity.WARNING, message, code = code)
    }
}
