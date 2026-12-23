package dev.ide.lang.java.analysis

import dev.ide.analysis.ActionProvider
import dev.ide.analysis.CodeActionKind
import dev.ide.analysis.EditorActionContext
import dev.ide.analysis.FixContext
import dev.ide.analysis.QuickFix
import dev.ide.analysis.WorkspaceEdit
import dev.ide.lang.LanguageId
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassInitializer
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiTypeParameter
import dev.ide.lang.incremental.DocumentEdit
import dev.ide.lang.java.parse.JavaParsedFile
import dev.ide.psi.IntellijPsiHost

/**
 * The "generate member" intentions for Java: a constructor, `equals`/`hashCode`, `toString`, and accessors,
 * each written from the enclosing class's own instance fields.
 *
 * All four are offered with the caret in a class body but outside any method, which is where a member is
 * about to be written. Reading the fields needs real declarations (a type, a name, and the modifiers that
 * say whether it is an instance field), so these read the class's PSI rather than pattern-matching
 * declaration text. The generated code is plain Java 8, since the on-device toolchain
 * targets a language level where `var`, records and `Objects.requireNonNull` overloads cannot be assumed.
 */
private val GENERATE_LANGUAGES = setOf(LanguageId("java"))

/** One instance field: what every generator needs to know about it. */
private class Field(val name: String, val type: String, val isArray: Boolean, val isPrimitive: Boolean)

/** `public <Class>(<type> <name>, ...)` assigning every instance field, inserted at the end of the body. */
internal class GenerateConstructorActionProvider : ActionProvider {
    override val languages = GENERATE_LANGUAGES

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val site = generationSite(ctx) ?: return emptyList()
        if (site.fields.isEmpty()) return emptyList()
        // A constructor taking exactly these fields already exists; offering a duplicate would not compile.
        if (site.fields.size in site.constructorArities) {
            return emptyList()
        }
        return listOf(
            generated("Generate constructor", site) { member, body ->
                val params = site.fields.joinToString(", ") { "${it.type} ${it.name}" }
                buildString {
                    append("${member}public ${site.name}($params) {\n")
                    for (f in site.fields) append("${body}this.${f.name} = ${f.name};\n")
                    append("$member}\n")
                }
            },
        )
    }
}

/** `equals` and `hashCode` over every instance field, generated as a pair so they cannot disagree. */
internal class GenerateEqualsHashCodeActionProvider : ActionProvider {
    override val languages = GENERATE_LANGUAGES

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val site = generationSite(ctx) ?: return emptyList()
        if (site.fields.isEmpty()) return emptyList()
        if ("equals" in site.methodNames || "hashCode" in site.methodNames) {
            return emptyList()
        }
        return listOf(
            generated("Generate 'equals()' and 'hashCode()'", site) { member, body ->
                buildString {
                    append("${member}@Override\n")
                    append("${member}public boolean equals(Object o) {\n")
                    append("${body}if (this == o) return true;\n")
                    append("${body}if (o == null || getClass() != o.getClass()) return false;\n")
                    append("$body${site.name} that = (${site.name}) o;\n")
                    for (f in site.fields) append("${body}if (${comparison(f)}) return false;\n")
                    append("${body}return true;\n")
                    append("$member}\n")
                    append('\n')
                    append("${member}@Override\n")
                    append("${member}public int hashCode() {\n")
                    append("${body}int result = 1;\n")
                    for (f in site.fields) append("${body}result = 31 * result + ${hashOf(f)};\n")
                    append("${body}return result;\n")
                    append("$member}\n")
                }
            },
        )
    }

    /** The "not equal" test for one field: `==` for primitives, `Arrays.equals` for arrays, else null-safe. */
    private fun comparison(f: Field): String = when {
        f.isArray -> "!java.util.Arrays.equals(${f.name}, that.${f.name})"
        f.isPrimitive -> "${f.name} != that.${f.name}"
        else -> "${f.name} != null ? !${f.name}.equals(that.${f.name}) : that.${f.name} != null"
    }

    private fun hashOf(f: Field): String = when {
        f.isArray -> "java.util.Arrays.hashCode(${f.name})"
        f.type == "boolean" -> "(${f.name} ? 1 : 0)"
        f.type == "long" -> "(int) (${f.name} ^ (${f.name} >>> 32))"
        f.type == "float" -> "Float.floatToIntBits(${f.name})"
        f.type == "double" -> "(int) (Double.doubleToLongBits(${f.name}) ^ (Double.doubleToLongBits(${f.name}) >>> 32))"
        f.isPrimitive -> "(int) ${f.name}"
        else -> "(${f.name} != null ? ${f.name}.hashCode() : 0)"
    }
}

/** `toString` listing every instance field, in the `Class{field=value}` shape. */
internal class GenerateToStringActionProvider : ActionProvider {
    override val languages = GENERATE_LANGUAGES

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val site = generationSite(ctx) ?: return emptyList()
        if (site.fields.isEmpty()) return emptyList()
        if ("toString" in site.methodNames) return emptyList()
        return listOf(
            generated("Generate 'toString()'", site) { member, body ->
                val parts = site.fields.mapIndexed { i, f ->
                    val lead = if (i == 0) "" else ", "
                    val value = if (f.isArray) "java.util.Arrays.toString(${f.name})" else f.name
                    "\"$lead${f.name}=\" + $value"
                }
                buildString {
                    append("${member}@Override\n")
                    append("${member}public String toString() {\n")
                    append("${body}return \"${site.name}{\" + ${parts.joinToString(" + ")} + \"}\";\n")
                    append("$member}\n")
                }
            },
        )
    }
}

/** A getter and, for a non-final field, a setter for each instance field that has neither. */
internal class GenerateAccessorsActionProvider : ActionProvider {
    override val languages = GENERATE_LANGUAGES

    override fun actions(ctx: EditorActionContext): List<QuickFix> {
        val site = generationSite(ctx) ?: return emptyList()
        val existing = site.methodNames
        val missing = site.fields.filter { accessorName("get", it) !in existing && accessorName("is", it) !in existing }
        if (missing.isEmpty()) return emptyList()
        return listOf(
            generated("Generate getters and setters", site) { member, body ->
                buildString {
                    for (f in missing) {
                        val suffix = f.name.replaceFirstChar { it.uppercaseChar() }
                        val prefix = if (f.type == "boolean") "is" else "get"
                        append("${member}public ${f.type} $prefix$suffix() {\n")
                        append("${body}return ${f.name};\n")
                        append("$member}\n")
                        append('\n')
                        if (!site.finalFields.contains(f.name)) {
                            append("${member}public void set$suffix(${f.type} ${f.name}) {\n")
                            append("${body}this.${f.name} = ${f.name};\n")
                            append("$member}\n")
                            append('\n')
                        }
                    }
                }.trimEnd('\n') + "\n"
            },
        )
    }

    private fun accessorName(prefix: String, f: Field) =
        prefix + f.name.replaceFirstChar { it.uppercaseChar() }
}

// ---------------------------------------------------------------------------------------------------
// Shared
// ---------------------------------------------------------------------------------------------------

/**
 * Where a member is about to be generated: the class's name, its instance fields, the members it already
 * has, and the insert point. Plain data read off the PSI under the parse lock, so an action built from it
 * holds no tree.
 */
private class Site(
    val name: String,
    val fields: List<Field>,
    val finalFields: Set<String>,
    val methodNames: Set<String>,
    val constructorArities: Set<Int>,
    val insertAt: Int,
    val indent: String,
)

/**
 * The class to generate into, or null when the caret is not at a member position: outside any class, or
 * inside a method body, an initializer or a lambda (where the user is writing statements, not members).
 */
private fun generationSite(ctx: EditorActionContext): Site? = IntellijPsiHost.withParseLock {
    val file = (ctx.target.parsed as? JavaParsedFile)?.javaFile ?: return@withParseLock null
    val length = file.textLength
    var n: PsiElement? = file.findElementAt(ctx.range.start.coerceIn(0, (length - 1).coerceAtLeast(0)))
    var type: PsiClass? = null
    while (n != null) {
        if (n is PsiLambdaExpression || n is PsiClassInitializer) return@withParseLock null
        if (n is PsiCodeBlock && n.parent is PsiMethod) return@withParseLock null
        if (n is PsiClass && n !is PsiTypeParameter) { type = n; break }
        n = n.parent
    }
    val decl = type ?: return@withParseLock null
    // An enum, annotation, interface or record has different member shapes; an anonymous class has no name.
    if (decl is PsiAnonymousClass || decl.isEnum || decl.isAnnotationType || decl.isInterface || decl.isRecord) {
        return@withParseLock null
    }
    val name = decl.name ?: return@withParseLock null
    val close = decl.rBrace?.textRange?.startOffset ?: return@withParseLock null

    val fields = ArrayList<Field>()
    val finals = HashSet<String>()
    for (field in decl.fields) {
        if (field.hasModifierProperty(PsiModifier.STATIC)) continue
        val type = field.type
        // `int[] a` and `int a[]` both declare an array; the written type covers only the first form.
        val written = field.typeElement?.text ?: type.presentableText
        val writtenDims = written.count { it == '[' }
        fields.add(
            Field(
                name = field.name,
                type = written + "[]".repeat((type.arrayDimensions - writtenDims).coerceAtLeast(0)),
                isArray = type is PsiArrayType,
                isPrimitive = type is PsiPrimitiveType,
            ),
        )
        if (field.hasModifierProperty(PsiModifier.FINAL)) finals.add(field.name)
    }
    val text = ctx.target.parsed.text()
    val indent = generateLineIndent(text, (decl.nameIdentifier ?: decl).textRange.startOffset)
    Site(
        name = name,
        fields = fields,
        finalFields = finals,
        methodNames = decl.methods.mapTo(HashSet()) { it.name },
        constructorArities = decl.constructors.mapTo(HashSet()) { it.parameterList.parametersCount },
        insertAt = close,
        indent = indent,
    )
}

/** The leading whitespace of the line containing [offset]. */
internal fun generateLineIndent(text: CharSequence, offset: Int): String {
    var start = offset.coerceIn(0, text.length)
    while (start > 0 && text[start - 1] != '\n') start--
    var end = start
    while (end < text.length && (text[end] == ' ' || text[end] == '\t')) end++
    return text.subSequence(start, end).toString()
}

/**
 * A [QuickFix] inserting a generated member at [Site.insertAt], with a blank line before it when the class
 * body is not empty.
 *
 * [render] is handed the two indents it needs: `member` for a member's own lines and `body` for the
 * statements inside it, both derived from the class's indentation so a nested class generates correctly.
 */
private fun generated(
    title: String,
    site: Site,
    render: (member: String, body: String) -> String,
): QuickFix = object : QuickFix {
    override val title = title
    override val kind = CodeActionKind.REFACTOR
    override suspend fun computeEdits(ctx: FixContext): WorkspaceEdit {
        val text = ctx.target.parsed.text()
        val at = site.insertAt.coerceIn(0, text.length)
        val needsBlank = precedingIsMember(text, at)
        val member = site.indent + INDENT
        val generated = render(member, member + INDENT)
        return WorkspaceEdit.of(
            ctx.target.file,
            DocumentEdit(at, 0, (if (needsBlank) "\n" else "") + generated + site.indent),
        )
    }
}

/** One indentation level in generated code. */
private const val INDENT = "    "

/** True when the text before [at] holds a member, i.e. the class body is not empty. */
private fun precedingIsMember(text: CharSequence, at: Int): Boolean {
    var i = at - 1
    while (i >= 0 && text[i].isWhitespace()) i--
    return i >= 0 && text[i] != '{'
}
