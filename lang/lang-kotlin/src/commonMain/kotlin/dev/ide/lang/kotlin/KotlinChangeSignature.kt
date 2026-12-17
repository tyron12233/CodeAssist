package dev.ide.lang.kotlin

import dev.ide.kotlin.syntax.psi.KtCallExpression
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.findElementAt
import dev.ide.lang.kotlin.parse.KotlinParserHost

/**
 * Change Signature for a Kotlin function, as text rewrites: the declaration's parameter list, and each call
 * site's arguments rearranged to match. Returns plain data so the engine can apply it across files without
 * touching the Kotlin tree, as [KotlinPackageRewrite] does for a package move.
 *
 * The new parameter list is what the user typed, read by the Kotlin parser. A parameter that keeps its name
 * keeps its arguments, wherever it moves. One that is new takes its default value when it declares one, so a
 * call need not mention it, and otherwise each call gets `name = TODO()` to fill in: the code still compiles,
 * and every place that needs a decision is marked. A parameter that is gone loses its arguments. A rename
 * is read off a list of the same length whose other names all match and whose type at that position is
 * unchanged, the one case where it is not also readable as a removal and an addition.
 */
object KotlinChangeSignature {

    class Parameter(val name: String, val type: String, val default: String?, val isVararg: Boolean) {
        val text: String get() = (if (isVararg) "vararg " else "") + "$name: $type" + (default?.let { " = $it" } ?: "")
    }

    /** A function declaration: its [name], where its parameter list's contents are, and the parameters. */
    class Declaration(val name: String, val listStart: Int, val listEnd: Int, val parameters: List<Parameter>) {
        val parametersText: String get() = parameters.joinToString(", ") { it.text }
    }

    /** Replace `[start, end)` with [text]. */
    class Edit(val start: Int, val end: Int, val text: String)

    /** The function whose name is at [nameOffset] in [text], or null when there is none there. */
    fun declarationAt(fileName: String, text: String, nameOffset: Int): Declaration? {
        val file = runCatching { KotlinParserHost.parse(fileName, text) }.getOrNull() ?: return null
        var n: KtElement? = file.findElementAt(nameOffset.coerceIn(0, (text.length - 1).coerceAtLeast(0)))
        while (n != null && n !is KtNamedFunction) n = n.parent
        val function = n as? KtNamedFunction ?: return null
        val name = function.nameIdentifier ?: return null
        if (nameOffset < name.textRange.startOffset || nameOffset > name.textRange.endOffset) return null
        val list = function.valueParameterList ?: return null
        return Declaration(
            name.text, list.textRange.startOffset + 1, list.textRange.endOffset - 1, parametersOf(function, text),
        )
    }

    /** [parameters] (`a: Int, b: String = ""`) as the parser reads them, or null when they do not parse. */
    fun parseParameters(parameters: String): List<Parameter>? {
        val source = "fun f($parameters) {}"
        val file = runCatching { KotlinParserHost.parse("Signature.kt", source) }.getOrNull() ?: return null
        val function = file.declarations.singleOrNull() as? KtNamedFunction ?: return null
        val list = function.valueParameterList ?: return null
        // The list must be exactly what was typed: a stray `)` would end it early and parse the rest as a body.
        if (source.substring(list.textRange.startOffset + 1, list.textRange.endOffset - 1) != parameters) return null
        val parsed = parametersOf(function, source)
        if (parsed.size != function.valueParameters.size || parsed.any { it.type.isBlank() }) return null
        if (parsed.map { it.name }.toSet().size != parsed.size) return null
        return parsed
    }

    private fun parametersOf(function: KtNamedFunction, text: String): List<Parameter> =
        function.valueParameters.mapNotNull { p ->
            val name = p.name ?: return@mapNotNull null
            val type = p.typeReference?.let { text.substring(it.textRange.startOffset, it.textRange.endOffset) } ?: return@mapNotNull null
            val default = p.defaultValue?.let { text.substring(it.textRange.startOffset, it.textRange.endOffset) }
            Parameter(name, type, default, p.isVarArg)
        }

    /** The edit that gives [declaration] the parameters [updated]. */
    fun rewriteDeclaration(declaration: Declaration, updated: List<Parameter>): Edit =
        Edit(declaration.listStart, declaration.listEnd, updated.joinToString(", ") { it.text })

    /**
     * Which old parameter each new one continues, by index into [old] (null for a new parameter). By name
     * first; then, for lists of equal length that differ in exactly one position and agree on its type, that
     * position is a rename.
     */
    fun mapping(old: List<Parameter>, updated: List<Parameter>): List<Int?> {
        val byName = updated.map { u -> old.indexOfFirst { it.name == u.name }.takeIf { it >= 0 } }
        if (old.size != updated.size) return byName
        val unmatchedNew = byName.withIndex().filter { it.value == null }.map { it.index }
        val unmatchedOld = old.indices.filter { it !in byName }
        if (unmatchedNew.size == 1 && unmatchedOld.size == 1 && unmatchedNew[0] == unmatchedOld[0] &&
            old[unmatchedOld[0]].type == updated[unmatchedNew[0]].type
        ) {
            return byName.toMutableList().also { it[unmatchedNew[0]] = unmatchedOld[0] }
        }
        return byName
    }

    /**
     * The edit that rearranges the call whose callee name is at [calleeOffset] in [text] from the [old]
     * parameters to [updated], or null when it is not a call that can be rearranged safely: not a call at
     * all (a `::reference`), one that spreads an array, or one whose arguments do not line up with [old].
     */
    fun rewriteCall(fileName: String, text: String, calleeOffset: Int, old: List<Parameter>, updated: List<Parameter>): Edit? {
        val file = runCatching { KotlinParserHost.parse(fileName, text) }.getOrNull() ?: return null
        var n: KtElement? = file.findElementAt(calleeOffset.coerceIn(0, (text.length - 1).coerceAtLeast(0)))
        while (n != null && n !is KtCallExpression) n = n.parent
        val call = n as? KtCallExpression ?: return null
        val callee = call.calleeExpression ?: return null
        if (calleeOffset < callee.textRange.startOffset || calleeOffset > callee.textRange.endOffset) return null
        if (old.any { it.isVararg } || updated.any { it.isVararg }) return null

        // What each old parameter was given, as source text.
        val given = arrayOfNulls<String>(old.size)
        val list = call.valueArgumentList
        var positional = 0
        for (argument in list?.arguments.orEmpty()) {
            val expression = argument.getArgumentExpression() ?: return null
            val value = text.substring(expression.textRange.startOffset, expression.textRange.endOffset)
            if (argument.text.trimStart().startsWith("*")) return null
            val named = argument.getArgumentName()?.referenceExpression?.getReferencedName()
            val index = if (named != null) old.indexOfFirst { it.name == named } else positional++
            if (index !in old.indices || given[index] != null) return null
            given[index] = value
        }
        val trailing = call.lambdaArguments.singleOrNull()
        if (call.lambdaArguments.size > 1) return null
        var trailingIndex = -1
        if (trailing != null) {
            trailingIndex = old.lastIndex
            if (trailingIndex < 0 || given[trailingIndex] != null) return null
            given[trailingIndex] = text.substring(trailing.textRange.startOffset, trailing.textRange.endOffset)
        }

        val from = mapping(old, updated)
        val parts = ArrayList<String>()
        var mustName = false
        var keptTrailing: String? = null
        updated.forEachIndexed { i, parameter ->
            val source = from[i]
            val value = source?.let { given[it] }
            when {
                // Still the last parameter and still a lambda after the parentheses: it stays there.
                value != null && source == trailingIndex && i == updated.lastIndex -> keptTrailing = value
                value != null -> parts += if (mustName) "${parameter.name} = $value" else value
                // Left to its default, old or new: every argument after it has to say which parameter it is.
                source != null || parameter.default != null -> mustName = true
                else -> parts += "${parameter.name} = TODO()".also { mustName = true }
            }
        }
        val arguments = parts.joinToString(", ")
        val start = list?.textRange?.startOffset ?: (call.typeArgumentList ?: callee).textRange.endOffset
        val end = (trailing ?: list ?: return null).textRange.endOffset
        val replacement = when {
            keptTrailing == null -> "($arguments)"
            arguments.isEmpty() -> " $keptTrailing"
            else -> "($arguments) $keptTrailing"
        }
        return Edit(start, end, replacement)
    }
}
