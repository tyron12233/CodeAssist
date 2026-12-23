package dev.ide.lang.kotlin.analysis

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.WorkspaceEdit
import dev.ide.kotlin.syntax.psi.KtBlockExpression
import dev.ide.kotlin.syntax.psi.KtClassOrObject
import dev.ide.kotlin.syntax.psi.KtDestructuringDeclaration
import dev.ide.kotlin.syntax.psi.KtElement
import dev.ide.kotlin.syntax.psi.KtExpression
import dev.ide.kotlin.syntax.psi.KtFunctionLiteral
import dev.ide.kotlin.syntax.psi.KtNameReferenceExpression
import dev.ide.kotlin.syntax.psi.KtNamedFunction
import dev.ide.kotlin.syntax.psi.KtProperty
import dev.ide.kotlin.syntax.psi.collectDescendantsOfType
import dev.ide.lang.dom.DomNode
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.kotlin.KotlinLanguageBackend
import dev.ide.lang.kotlin.KotlinSourceAnalyzer
import dev.ide.lang.kotlin.completion.kotlinImportEdit
import dev.ide.lang.kotlin.parse.KotlinDomNode

private const val COMPOSE_LAYOUT_PACKAGE = "androidx.compose.foundation.layout"
private val COMPOSE_LAYOUTS = listOf("Row", "Column", "Box")

/**
 * Wrap the selected statements, or the statement at the caret, in a control structure. The wrapped text keeps
 * its shape and gains one level of indentation. A selection offers every wrapper; a caret offers the common ones,
 * so the menu at an ordinary position stays short.
 *
 * A declaration among them that later code still uses would go out of scope inside the wrapper, so it moves out,
 * as in IntelliJ: `val a = f()` becomes `val a: T` above and `a = f()` inside, or, when it is the last statement
 * and the wrapper has a value, `val a = try { f() } ...`. A loop declares nothing for the code after it, so
 * nothing moves out of one.
 */
class KotlinSurroundActionProvider : ActionProvider {
    override val languages = setOf(KotlinLanguageBackend.LANGUAGE_ID)

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val target = surroundTarget(ctx) ?: return emptyList()
        val selected = ctx.range.start != ctx.range.end
        val out = ArrayList<QuickFix>()
        // Android Studio's Compose surround templates (WR / WC / WB), offered in composable code only.
        if (inComposableCode(ctx)) {
            COMPOSE_LAYOUTS.mapTo(out) { surround(ctx, target, Wrapper(it, "$it {", assignsOutside = false, import = "$COMPOSE_LAYOUT_PACKAGE.$it")) }
        }
        WRAPPERS.filter { selected || it.common }.mapTo(out) { surround(ctx, target, it) }
        return out
    }

    /**
     * What goes around the statements. [after] is the text from the closing brace on, given the indent of the
     * structure and of its body.
     */
    private class Wrapper(
        val name: String,
        val open: String,
        val quoted: Boolean = false,
        val common: Boolean = false,
        /** The wrapper evaluates to its last statement, so a declaration can be initialized from it. */
        val hasValue: Boolean = false,
        val loop: Boolean = false,
        /** The body may not run, so a `var` moved out of it needs a value to start with. */
        val mayNotRun: Boolean = false,
        /**
         * Whether the body can assign a `val` declared above it. A lambda that does not promise to run exactly once
         * cannot, so a declaration moves out of one whole, with the selected declarations it is computed from.
         */
        val assignsOutside: Boolean = true,
        val import: String? = null,
        val after: (indent: String, inner: String) -> String = { _, _ -> "}" },
    )

    private fun surround(ctx: EditorActionContext, target: Target, wrapper: Wrapper): QuickFix = object : QuickFix {
        override val title = "Surround with " + if (wrapper.quoted) "'${wrapper.name}'" else wrapper.name
        override val kind = CodeActionKind.REFACTOR
        override suspend fun computeEdits(ctx2: FixContext): WorkspaceEdit {
            val text = ctx.target.parsed.text()
            val indent = lineIndentAt(text, target.start)
            val inner = indent + indentStep(indent)
            val moved = if (wrapper.loop) MovedOut() else moveOut(ctx, ctx2, target, wrapper, text)
            val shift = target.block?.let { reindentEdits(text, target.start, target.end, indent, inner, it) }.orEmpty()
                .filter { line -> moved.edits.none { line.offset >= it.offset && line.offset < it.offset + it.oldLength } }
            val body = editedText(text, target.start, target.end, shift + moved.edits).trim()
            if (body.isEmpty()) return WorkspaceEdit.EMPTY
            val wrapped = buildString {
                for (declaration in moved.declarations) append(declaration).append('\n').append(indent)
                append(moved.assignTo).append(wrapper.open).append('\n')
                append(inner).append(body).append('\n')
                append(indent).append(wrapper.after(indent, inner))
            }
            val imports = listOfNotNull(wrapper.import?.let { kotlinImportEdit(text, it) })
                .map { DocumentEdit(it.range.start, it.range.end - it.range.start, it.newText) }
            return WorkspaceEdit.of(
                ctx2.target.file,
                DocumentEdit(target.start, target.end - target.start, wrapped),
                *imports.toTypedArray(),
            )
        }
    }

    /** What leaves the wrapped statements, and what is left in its place. */
    private class MovedOut(
        /** Declarations written above the wrapper. */
        val declarations: List<String> = emptyList(),
        /** Edits to the statements, in document offsets. */
        val edits: List<DocumentEdit> = emptyList(),
        /** `val a = `, when the wrapper itself becomes the initializer. */
        val assignTo: String = "",
    )

    private fun moveOut(
        ctx: EditorActionContext,
        ctx2: FixContext,
        target: Target,
        wrapper: Wrapper,
        text: CharSequence,
    ): MovedOut {
        val block = target.block ?: return MovedOut()
        val usedLater = if (wrapper.assignsOutside) target.namesUsedAfter else withWhatTheyRead(target)
        if (usedLater.isEmpty()) return MovedOut()
        val declarations = ArrayList<String>()
        val edits = ArrayList<DocumentEdit>()
        var assignTo = ""
        for (statement in target.statements) {
            if (namesOf(statement).none { it in usedLater }) continue
            val range = statement.textRange
            val initializer = when (statement) {
                is KtProperty -> statement.initializer
                is KtDestructuringDeclaration -> statement.initializer
                else -> null
            }
            if (initializer == null || !wrapper.assignsOutside) {
                // Nothing to leave behind: a function, a class, a `by` property, or a bare declaration.
                declarations += text.subSequence(range.startOffset, range.endOffset).toString()
                var end = range.endOffset
                while (end < target.end && text[end].isWhitespace()) end++
                edits += DocumentEdit(range.startOffset, end - range.startOffset, "")
                continue
            }
            val valueStart = initializer.textRange.startOffset
            if (wrapper.hasValue && statement === target.statements.last()) {
                assignTo = text.subSequence(range.startOffset, valueStart).toString().trimEnd() + " "
                edits += DocumentEdit(range.startOffset, valueStart - range.startOffset, "")
                continue
            }
            // `val (a, b) = f()` cannot be declared first and assigned later.
            if (statement !is KtProperty) continue
            val nameRange = statement.nameIdentifier?.textRange ?: continue
            val declared = statement.typeReference
            val type = declared?.let { text.subSequence(it.textRange.startOffset, it.textRange.endOffset).toString() }
                ?: ctx.nodeOf(initializer)?.let { ctx2.target.resolver.resolveType(it) }?.let { renderKotlinType(it) }
                // A type that cannot be written leaves the declaration where it is.
                ?: continue
            val head = text.subSequence(range.startOffset, nameRange.endOffset)
            val start = if (statement.isVar && wrapper.mayNotRun) defaultValue(type)?.let { " = $it" }.orEmpty() else ""
            declarations += "$head: $type$start"
            val name = text.subSequence(nameRange.startOffset, nameRange.endOffset)
            edits += DocumentEdit(range.startOffset, valueStart - range.startOffset, "$name = ")
        }
        return MovedOut(declarations, edits, assignTo)
    }

    /** The names used after [target], and the names its own statements declare that those are computed from. */
    private fun withWhatTheyRead(target: Target): Set<String> {
        val names = HashSet(target.namesUsedAfter)
        for (statement in target.statements.asReversed()) {
            if (namesOf(statement).none { it in names }) continue
            statement.collectDescendantsOfType<KtNameReferenceExpression>().mapTo(names) { it.getReferencedName() }
        }
        return names
    }

    /** The statements to wrap: `[start, end)` in the document, and the block they are in. */
    private class Target(
        val start: Int,
        val end: Int,
        val block: KtBlockExpression?,
        val statements: List<KtExpression>,
    ) {
        /** The names the wrapped statements declare that the rest of the block still refers to. */
        val namesUsedAfter: Set<String> by lazy {
            val declared = statements.flatMapTo(HashSet()) { namesOf(it) }
            if (block == null || declared.isEmpty()) return@lazy emptySet()
            block.statements.filter { it.textRange.startOffset >= end }
                .flatMap { it.collectDescendantsOfType<KtNameReferenceExpression>() }
                .mapNotNullTo(HashSet()) { ref -> ref.getReferencedName().takeIf { it in declared } }
        }
    }

    private fun surroundTarget(ctx: EditorActionContext): Target? {
        val text = ctx.target.parsed.text()
        val target = selectedStatements(ctx, text) ?: caretStatement(ctx) ?: return null
        if (text.subSequence(target.start, target.end).isBlank()) return null
        return target
    }

    private fun caretStatement(ctx: EditorActionContext): Target? {
        val node = ctx.enclosingStatement() ?: return null
        val psi = (node as? KotlinDomNode)?.psi as? KtExpression
        return Target(node.range.start, node.range.end, psi?.parent as? KtBlockExpression, listOfNotNull(psi))
    }

    /**
     * The whole statements the selection touches, in the innermost block that holds all of it, with the comments
     * selected around them. Null without a selection, or when it touches none.
     */
    private fun selectedStatements(ctx: EditorActionContext, text: CharSequence): Target? {
        var from = ctx.range.start.coerceIn(0, text.length)
        var to = ctx.range.end.coerceIn(from, text.length)
        while (from < to && text[from].isWhitespace()) from++
        while (to > from && text[to - 1].isWhitespace()) to--
        if (from == to) return null
        var n: KtElement? = (ctx.target.parsed.nodeAt(from) as? KotlinDomNode)?.psi
        while (n != null) {
            if (n is KtBlockExpression && n.textRange.startOffset <= from && n.textRange.endOffset >= to) {
                val touched = n.statements.filter { it.textRange.endOffset > from && it.textRange.startOffset < to }
                if (touched.isNotEmpty()) return covering(n, touched, from, to, text)
            }
            n = n.parent
        }
        return null
    }

    private fun covering(
        block: KtBlockExpression,
        statements: List<KtExpression>,
        from: Int,
        to: Int,
        text: CharSequence,
    ): Target {
        var start = statements.first().textRange.startOffset
        var end = statements.last().textRange.endOffset
        if (from < start && (text.startsWith("//", from) || text.startsWith("/*", from))) start = from
        if (to > end) {
            // To the end of its line, so half a comment is not left behind the closing brace.
            var lineEnd = to
            while (lineEnd < text.length && text[lineEnd] != '\n') lineEnd++
            val limit = block.statements.firstOrNull { it.textRange.startOffset >= end }?.textRange?.startOffset
                ?: block.rBrace?.textRange?.startOffset ?: block.textRange.endOffset
            val tail = text.subSequence(end, minOf(lineEnd, limit).coerceAtLeast(end))
            if (tail.split("/*").size == tail.split("*/").size) end += tail.trimEnd().length
        }
        return Target(start, end, block, statements)
    }

    /**
     * Whether the code at the caret composes UI: Compose's layouts are on the classpath, and the nearest
     * enclosing function is `@Composable` or a lambda sits in between (the content of `setContent { }`, a
     * `Column { }`, or another composable's slot).
     */
    private fun inComposableCode(ctx: EditorActionContext): Boolean {
        val analyzer = ctx.target.resolver as? KotlinSourceAnalyzer ?: return false
        // `Row` itself is a function; `RowScope` is the class that says the layouts are on the classpath.
        if (!analyzer.isKnownType("$COMPOSE_LAYOUT_PACKAGE.RowScope")) return false
        var n: KtElement? = (ctx.node as? KotlinDomNode)?.psi
        while (n != null) {
            when (n) {
                is KtFunctionLiteral -> return true
                is KtNamedFunction -> return n.annotationEntries.any { it.shortName?.asString() == "Composable" }
            }
            n = n.parent
        }
        return false
    }

    private companion object {
        val CATCH = { indent: String, inner: String -> "} catch (e: Exception) {\n${inner}throw e\n$indent}" }

        val WRAPPERS = listOf(
            Wrapper("if", "if (true) {", quoted = true, common = true, mayNotRun = true),
            Wrapper("if/else", "if (true) {", quoted = true) { indent, _ -> "} else {\n\n$indent}" },
            Wrapper("try/catch", "try {", quoted = true, common = true, hasValue = true, mayNotRun = true, after = CATCH),
            Wrapper("try/finally", "try {", quoted = true, hasValue = true, mayNotRun = true) { indent, _ ->
                "} finally {\n\n$indent}"
            },
            Wrapper("try/catch/finally", "try {", quoted = true, hasValue = true, mayNotRun = true) { indent, inner ->
                CATCH(indent, inner) + " finally {\n\n$indent}"
            },
            Wrapper("for", "for (item in items) {", quoted = true, loop = true),
            Wrapper("while", "while (true) {", quoted = true, loop = true),
            Wrapper("do/while", "do {", quoted = true, loop = true) { _, _ -> "} while (true)" },
            Wrapper("run", "run {", quoted = true, common = true, hasValue = true),
        )

        /** The names [statement] declares for the statements after it. */
        fun namesOf(statement: KtExpression): List<String> = when (statement) {
            is KtProperty -> listOfNotNull(statement.name)
            is KtDestructuringDeclaration -> statement.entries.mapNotNull { it.name }
            is KtNamedFunction -> listOfNotNull(statement.name)
            is KtClassOrObject -> listOfNotNull(statement.name)
            else -> emptyList()
        }

        /** A value a `var` of [type] can start with, for the types that have an obvious one. */
        fun defaultValue(type: String): String? = when {
            type.endsWith("?") -> "null"
            else -> when (type) {
                "Int", "Short", "Byte" -> "0"
                "Long" -> "0L"
                "Float" -> "0f"
                "Double" -> "0.0"
                "Boolean" -> "false"
                "String" -> "\"\""
                else -> null
            }
        }
    }
}

/** The DOM node wrapping [psi], which is what the resolver takes. */
private fun EditorActionContext.nodeOf(psi: KtElement): DomNode? = (node as? KotlinDomNode)?.owner?.adapt(psi)
