package dev.ide.lang.java.convert

import com.intellij.psi.JavaTokenType
import com.intellij.psi.PsiAnonymousClass
import com.intellij.psi.PsiArrayAccessExpression
import com.intellij.psi.PsiArrayInitializerExpression
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiAssertStatement
import com.intellij.psi.PsiAssignmentExpression
import com.intellij.psi.PsiBlockStatement
import com.intellij.psi.PsiBreakStatement
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassObjectAccessExpression
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiCodeBlock
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiConditionalExpression
import com.intellij.psi.PsiContinueStatement
import com.intellij.psi.PsiDeclarationStatement
import com.intellij.psi.PsiDoWhileStatement
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEllipsisType
import com.intellij.psi.PsiEmptyStatement
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiExpression
import com.intellij.psi.PsiExpressionListStatement
import com.intellij.psi.PsiExpressionStatement
import com.intellij.psi.PsiField
import com.intellij.psi.PsiForStatement
import com.intellij.psi.PsiForeachStatement
import com.intellij.psi.PsiIfStatement
import com.intellij.psi.PsiImportStatement
import com.intellij.psi.PsiImportStaticStatement
import com.intellij.psi.PsiInstanceOfExpression
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiLabeledStatement
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiLocalVariable
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodCallExpression
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiParenthesizedExpression
import com.intellij.psi.PsiPolyadicExpression
import com.intellij.psi.PsiPostfixExpression
import com.intellij.psi.PsiPrefixExpression
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiReferenceExpression
import com.intellij.psi.PsiReturnStatement
import com.intellij.psi.PsiStatement
import com.intellij.psi.PsiSuperExpression
import com.intellij.psi.PsiSwitchLabelStatement
import com.intellij.psi.PsiSwitchStatement
import com.intellij.psi.PsiSynchronizedStatement
import com.intellij.psi.PsiThisExpression
import com.intellij.psi.PsiThrowStatement
import com.intellij.psi.PsiTryStatement
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeCastExpression
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiVariable
import com.intellij.psi.PsiWhileStatement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.util.PsiTreeUtil

/**
 * Java source to Kotlin source, for the "Convert Java file to Kotlin" action.
 *
 * The output is rebuilt from the tree rather than edited from the Java text, so a conversion inside an
 * expression (a cast, a ternary, a `.size()` call) composes with the ones around it. Types come from the
 * Java resolver where it has them: that is how `s.length()` becomes `s.length` while a user method named
 * `length()` stays a call, and how `==` between objects becomes `===`.
 *
 * It aims at code that compiles and reads like Kotlin for the common shapes: classes with fields and
 * constructors, interfaces, enums, statics, the statement forms and the expression forms. What Kotlin has no
 * direct equivalent for is kept as close as it can be and marked with a `TODO(convert)` comment for the
 * user to finish, never silently dropped: a `switch` that falls through, a `for` whose header is not a
 * simple count, a chained assignment used as a value.
 *
 * Nullability is inferred conservatively from what the file itself shows (a `null` initializer or
 * assignment, a null comparison, a `return null`, a `@Nullable`); everything else is taken as non-null, as
 * IntelliJ's converter does. Call under the PSI parse lock.
 */
object JavaToKotlin {

    fun convert(file: PsiJavaFile): String = Converter().file(file)
}

private const val STEP = "    "

private class Converter {
    private val out = StringBuilder()
    private var depth = 0

    // ---- output ----

    private fun line(text: String = "") {
        if (text.isEmpty()) { out.append('\n'); return }
        for (part in text.split('\n')) {
            repeat(depth) { out.append(STEP) }
            out.append(part).append('\n')
        }
    }

    private inline fun indented(block: () -> Unit) {
        depth++
        try { block() } finally { depth-- }
    }

    private inline fun braces(header: String, block: () -> Unit) {
        line("$header {")
        indented(block)
        line("}")
    }

    // ---- file ----

    fun file(file: PsiJavaFile): String {
        leadingComments(file.firstChild)
        if (file.packageName.isNotEmpty()) { line("package ${file.packageName}"); line() }
        val imports = file.importList?.allImportStatements.orEmpty().mapNotNull { statement ->
            when (statement) {
                is PsiImportStaticStatement -> {
                    val owner = statement.importReference?.qualifiedName ?: return@mapNotNull null
                    if (statement.isOnDemand) "import $owner.*" else "import $owner"
                }
                is PsiImportStatement -> {
                    val name = statement.qualifiedName ?: return@mapNotNull null
                    // A type Kotlin has its own name for is written by that name, and importing the Java one
                    // would shadow it.
                    if (!statement.isOnDemand && name in MAPPED_TYPES) return@mapNotNull null
                    if (statement.isOnDemand) "import $name.*" else "import $name"
                }
                else -> null
            }
        }
        if (imports.isNotEmpty()) { imports.forEach(::line); line() }
        file.classes.forEachIndexed { i, cls ->
            if (i > 0) line()
            classDeclaration(cls)
        }
        return out.toString().trimEnd('\n') + "\n"
    }

    /** The comments that sit before [first] at the top of a file (a licence header). */
    private fun leadingComments(first: PsiElement?) {
        var n = first
        var any = false
        while (n is PsiComment || n is PsiWhiteSpace) {
            if (n is PsiComment) { line(n.text); any = true }
            n = n.nextSibling
        }
        if (any) line()
    }

    // ---- classes ----

    private fun classDeclaration(cls: PsiClass) {
        docOf(cls)
        annotationsOf(cls)
        val modifiers = ArrayList<String>()
        visibility(cls)?.let(modifiers::add)
        val nested = cls.containingClass != null
        when {
            cls.isInterface || cls.isEnum || cls.isAnnotationType -> Unit
            cls.hasModifierProperty(PsiModifier.ABSTRACT) -> modifiers += "abstract"
            // Java classes are open unless `final`; Kotlin's are final unless `open`. A subclass in this file is
            // the one case the converter can see that needs it.
            !cls.hasModifierProperty(PsiModifier.FINAL) && hasSubclassInFile(cls) -> modifiers += "open"
        }
        if (nested && !cls.hasModifierProperty(PsiModifier.STATIC) && !cls.isInterface && !cls.isEnum &&
            cls.containingClass?.isInterface != true
        ) modifiers += "inner"
        val keyword = when {
            cls.isAnnotationType -> "annotation class"
            cls.isInterface -> "interface"
            cls.isEnum -> "enum class"
            cls.isRecord -> "data class"
            else -> "class"
        }
        val name = cls.name ?: "Anonymous"
        val typeParameters = typeParametersOf(cls.typeParameters)

        val constructors = cls.constructors.toList()
        val primary = constructors.singleOrNull()?.takeIf { !cls.isInterface }
        val plan = primary?.let { primaryPlan(cls, it) }
        val header = StringBuilder()
        header.append((modifiers + keyword).joinToString(" ")).append(' ').append(name).append(typeParameters)
        if (plan != null && (plan.parameters.isNotEmpty() || visibility(primary) != null)) {
            visibility(primary)?.let { header.append(' ').append(it).append(" constructor") }
            header.append('(').append(plan.parameters.joinToString(", ")).append(')')
        } else if (cls.isRecord) {
            header.append('(').append(cls.recordComponents.joinToString(", ") { "val ${it.name}: ${type(it.type)}" }).append(')')
        }
        val supers = ArrayList<String>()
        for (reference in cls.extendsList?.referenceElements.orEmpty()) {
            val text = classReferenceText(reference.text)
            // An interface extends interfaces, which take no constructor call.
            supers += if (cls.isInterface) text else text + "(" + (plan?.superArguments ?: "") + ")"
        }
        if (constructors.size > 1) {
            // Each secondary constructor calls the superclass itself.
            for (i in supers.indices) supers[i] = supers[i].substringBeforeLast('(')
        }
        for (reference in cls.implementsList?.referenceElements.orEmpty()) supers += classReferenceText(reference.text)
        if (supers.isNotEmpty()) header.append(" : ").append(supers.joinToString(", "))

        val members = membersOf(cls, plan, constructors)
        if (members.isEmpty && !cls.isEnum) { line(header.toString()); return }
        braces(header.toString()) {
            if (cls.isEnum) enumConstants(cls, members.isEmpty)
            members.emit()
        }
    }

    private fun hasSubclassInFile(cls: PsiClass): Boolean {
        val file = cls.containingFile ?: return false
        return PsiTreeUtil.findChildrenOfType(file, PsiClass::class.java).any { other ->
            other !== cls && other.extendsList?.referenceElements.orEmpty().any { it.referenceName == cls.name }
        } || PsiTreeUtil.findChildrenOfType(file, PsiAnonymousClass::class.java).any { it.baseClassReference.referenceName == cls.name }
    }

    private fun enumConstants(cls: PsiClass, alone: Boolean) {
        val constants = cls.fields.filterIsInstance<PsiEnumConstant>()
        constants.forEachIndexed { i, constant ->
            val arguments = constant.argumentList?.expressions.orEmpty()
            val call = if (arguments.isEmpty()) "" else "(" + arguments.joinToString(", ") { expression(it) } + ")"
            val last = i == constants.lastIndex
            val end = if (!last) "," else if (alone) "" else ";"
            val body = constant.initializingClass
            if (body == null) {
                line(constant.name + call + end)
            } else {
                braces(constant.name + call) { membersOf(body, null, emptyList()).emit() }
                if (end.isNotEmpty()) out.insert(out.length - 1, end)
            }
        }
        if (!alone) line()
    }

    /** What a class's single constructor becomes: primary-constructor parameters, and what is left for `init`. */
    private class PrimaryPlan(
        val parameters: List<String>,
        val superArguments: String,
        val initStatements: List<PsiStatement>,
        /** Fields declared in the primary constructor, which the class body must not declare again. */
        val promoted: Set<PsiField>,
        /** Fields initialized from a parameter of a different name: `field` to the parameter's name. */
        val initializedFrom: Map<PsiField, String>,
    )

    private fun primaryPlan(cls: PsiClass, constructor: PsiMethod): PrimaryPlan {
        val statements = constructor.body?.statements.orEmpty().toMutableList()
        var superArguments = ""
        (statements.firstOrNull() as? PsiExpressionStatement)?.let { first ->
            val call = first.expression as? PsiMethodCallExpression
            if (call != null && call.methodExpression.text == "super") {
                superArguments = call.argumentList.expressions.joinToString(", ") { expression(it) }
                statements.removeAt(0)
            }
        }
        val promoted = HashMap<PsiParameter, PsiField>()
        val initializedFrom = HashMap<PsiField, String>()
        val remaining = ArrayList<PsiStatement>()
        for (statement in statements) {
            val assignment = (statement as? PsiExpressionStatement)?.expression as? PsiAssignmentExpression
            val target = assignment?.lExpression as? PsiReferenceExpression
            val field = target?.resolve() as? PsiField
            val parameter = (assignment?.rExpression as? PsiReferenceExpression)?.resolve() as? PsiParameter
            val plain = assignment != null && assignment.operationTokenType == JavaTokenType.EQ &&
                (target?.qualifierExpression == null || target.qualifierExpression is PsiThisExpression)
            if (plain && field != null && parameter != null && field.containingClass == cls && field.initializer == null &&
                !field.hasModifierProperty(PsiModifier.STATIC) && field !in initializedFrom && remaining.isEmpty()
            ) {
                if (field.name == parameter.name && field.type == parameter.type && parameter !in promoted) {
                    promoted[parameter] = field
                } else {
                    initializedFrom[field] = parameter.name
                }
            } else {
                remaining += statement
            }
        }
        val parameters = constructor.parameterList.parameters.map { parameter ->
            val field = promoted[parameter]
            if (field == null) parameterText(parameter, constructor)
            else {
                val keyword = if (field.hasModifierProperty(PsiModifier.FINAL)) "val" else "var"
                listOfNotNull(visibility(field), keyword).joinToString(" ") + " " + parameterText(parameter, constructor)
            }
        }
        return PrimaryPlan(parameters, superArguments, remaining, promoted.values.toSet(), initializedFrom)
    }

    private inner class Members(private val blocks: List<() -> Unit>) {
        val isEmpty: Boolean get() = blocks.isEmpty()
        fun emit() = blocks.forEachIndexed { i, block ->
            if (i > 0) line()
            block()
        }
    }

    private fun membersOf(cls: PsiClass, plan: PrimaryPlan?, constructors: List<PsiMethod>): Members {
        val blocks = ArrayList<() -> Unit>()
        val statics = ArrayList<() -> Unit>()
        val interfaceMembers = cls.isInterface
        val instanceFields = ArrayList<PsiField>()
        for (field in cls.fields) {
            if (field is PsiEnumConstant || plan?.promoted?.contains(field) == true) continue
            if (field.hasModifierProperty(PsiModifier.STATIC) || interfaceMembers) statics += { field(field, null, static = true) }
            else instanceFields += field
        }
        if (instanceFields.isNotEmpty()) {
            blocks += { instanceFields.forEach { field(it, plan?.initializedFrom?.get(it), static = false, constructors = constructors) } }
        }
        if (plan != null && plan.initStatements.isNotEmpty()) {
            blocks += { braces("init") { plan.initStatements.forEach(::statement) } }
        }
        for (initializer in cls.initializers) {
            val block: () -> Unit = { braces("init") { blockBody(initializer.body) } }
            if (initializer.hasModifierProperty(PsiModifier.STATIC)) statics += block else blocks += block
        }
        if (plan == null) for (constructor in constructors) blocks += { secondaryConstructor(constructor) }
        for (method in cls.methods) {
            // The compiler's own members (an enum's `values`, a record's accessors) are not written in the source.
            if (method.isConstructor || method is com.intellij.psi.SyntheticElement) continue
            if (method.hasModifierProperty(PsiModifier.STATIC)) statics += { method(method, cls, static = true) }
            else blocks += { method(method, cls, static = false) }
        }
        for (inner in cls.innerClasses) blocks += { classDeclaration(inner) }
        if (statics.isNotEmpty()) {
            blocks += { braces("companion object") { Members(statics).emit() } }
        }
        return Members(blocks)
    }

    private fun secondaryConstructor(constructor: PsiMethod) {
        docOf(constructor)
        val statements = constructor.body?.statements.orEmpty().toMutableList()
        var delegation = ""
        (statements.firstOrNull() as? PsiExpressionStatement)?.let { first ->
            val call = first.expression as? PsiMethodCallExpression
            val callee = call?.methodExpression?.text
            if (call != null && (callee == "this" || callee == "super")) {
                delegation = " : $callee(" + call.argumentList.expressions.joinToString(", ") { expression(it) } + ")"
                statements.removeAt(0)
            }
        }
        val header = listOfNotNull(visibility(constructor), "constructor").joinToString(" ") +
            "(" + constructor.parameterList.parameters.joinToString(", ") { parameterText(it, constructor) } + ")" + delegation
        if (statements.isEmpty()) line(header) else braces(header) { statements.forEach(::statement) }
    }

    // ---- fields ----

    private fun field(field: PsiField, fromParameter: String?, static: Boolean, constructors: List<PsiMethod> = emptyList()) {
        docOf(field)
        annotationsOf(field)
        val final = field.hasModifierProperty(PsiModifier.FINAL) || field.containingClass?.isInterface == true
        val initializer = field.initializer
        val constant = static && final && initializer is PsiLiteralExpression && initializer.value != null &&
            (field.type is PsiPrimitiveType || field.type.equalsToText("java.lang.String"))
        val modifiers = ArrayList<String>()
        visibility(field)?.let(modifiers::add)
        if (constant) modifiers += "const"
        val assignedInConstructor = !static && initializer == null && fromParameter == null &&
            constructors.any { c -> assigns(c.body, field) }
        val nullable = isNullable(field) || (initializer == null && fromParameter == null && !assignedInConstructor &&
            field.type !is PsiPrimitiveType)
        val written = type(field.type) + if (nullable && field.type !is PsiPrimitiveType) "?" else ""
        val value = when {
            fromParameter != null -> fromParameter
            initializer != null -> expression(initializer, field.type)
            assignedInConstructor -> null
            else -> defaultValue(field.type)
        }
        val lateAssigned = assignedInConstructor && !final && field.type !is PsiPrimitiveType
        if (lateAssigned) modifiers += "lateinit"
        modifiers += if (final) "val" else "var"
        line(modifiers.joinToString(" ") + " " + field.name + ": " + written + (value?.let { " = $it" } ?: ""))
    }

    private fun assigns(body: PsiElement?, variable: PsiVariable): Boolean {
        if (body == null) return false
        return PsiTreeUtil.findChildrenOfType(body, PsiAssignmentExpression::class.java).any {
            (it.lExpression as? PsiReferenceExpression)?.resolve() == variable
        }
    }

    private fun defaultValue(type: PsiType): String = when (type.canonicalText) {
        "boolean" -> "false"
        "char" -> "'\\u0000'"
        "long" -> "0L"
        "float" -> "0f"
        "double" -> "0.0"
        "int", "short", "byte" -> "0"
        else -> "null"
    }

    // ---- methods ----

    private fun method(method: PsiMethod, owner: PsiClass, static: Boolean) {
        docOf(method)
        annotationsOf(method, skipOverride = true)
        val thrown = method.throwsList.referencedTypes
        if (thrown.isNotEmpty()) line("@Throws(" + thrown.joinToString(", ") { type(it) + "::class" } + ")")
        if (static && !owner.isInterface) line("@JvmStatic")
        val modifiers = ArrayList<String>()
        visibility(method)?.let(modifiers::add)
        val overrides = method.modifierList.hasAnnotation("java.lang.Override") || method.findSuperMethods().isNotEmpty()
        if (overrides) modifiers += "override"
        val body = method.body
        if (method.hasModifierProperty(PsiModifier.ABSTRACT) && !owner.isInterface) modifiers += "abstract"
        else if (!static && !overrides && !owner.isInterface && !owner.isEnum && body != null &&
            !method.hasModifierProperty(PsiModifier.FINAL) && !method.hasModifierProperty(PsiModifier.PRIVATE) &&
            (owner.hasModifierProperty(PsiModifier.ABSTRACT) || hasSubclassInFile(owner))
        ) modifiers += "open"
        modifiers += "fun"
        val typeParameters = typeParametersOf(method.typeParameters).let { if (it.isEmpty()) "" else "$it " }
        val returnType = method.returnType
        val returns = when {
            returnType == null || returnType == PsiType.VOID -> ""
            else -> ": " + type(returnType) + if (returnsNull(method) || isNullable(method)) "?" else ""
        }
        val header = modifiers.joinToString(" ") + " " + typeParameters + method.name +
            "(" + method.parameterList.parameters.joinToString(", ") { parameterText(it, method) } + ")" + returns
        if (body == null) line(header) else braces(header) { blockBody(body) }
    }

    private fun returnsNull(method: PsiMethod): Boolean {
        val body = method.body ?: return false
        return PsiTreeUtil.findChildrenOfType(body, PsiReturnStatement::class.java).any {
            (it.returnValue as? PsiLiteralExpression)?.text == "null" && PsiTreeUtil.getParentOfType(it, PsiMethod::class.java, PsiLambdaExpression::class.java) == method
        }
    }

    private fun parameterText(parameter: PsiParameter, owner: PsiMethod): String {
        val declared = parameter.type
        val nullable = declared !is PsiPrimitiveType && (isNullable(parameter) || comparedToNull(owner.body, parameter))
        return if (declared is PsiEllipsisType) "vararg ${parameter.name}: ${type(declared.componentType)}"
        else "${parameter.name}: ${type(declared)}${if (nullable) "?" else ""}"
    }

    private fun comparedToNull(body: PsiElement?, variable: PsiVariable): Boolean {
        if (body == null) return false
        return PsiTreeUtil.findChildrenOfType(body, PsiPolyadicExpression::class.java).any { comparison ->
            val operands = comparison.operands
            operands.size == 2 && operands.any { it.text == "null" } &&
                operands.any { (it as? PsiReferenceExpression)?.resolve() == variable }
        }
    }

    private fun isNullable(owner: PsiModifierListOwner): Boolean =
        owner.modifierList?.annotations.orEmpty().any { it.qualifiedName?.substringAfterLast('.') == "Nullable" }

    private fun typeParametersOf(parameters: Array<PsiTypeParameter>): String {
        if (parameters.isEmpty()) return ""
        return parameters.joinToString(", ", "<", ">") { parameter ->
            val bounds = parameter.extendsListTypes
            if (bounds.isEmpty()) parameter.name.orEmpty() else parameter.name + " : " + type(bounds.first())
        }
    }

    private fun visibility(owner: PsiModifierListOwner?): String? = when {
        owner == null -> null
        owner.hasModifierProperty(PsiModifier.PRIVATE) -> "private"
        owner.hasModifierProperty(PsiModifier.PROTECTED) -> "protected"
        owner.hasModifierProperty(PsiModifier.PUBLIC) -> null
        // Package-private has no Kotlin spelling; `internal` is the nearest that does not widen it to public.
        owner is PsiClass && owner.containingClass == null -> "internal"
        (owner as? com.intellij.psi.PsiMember)?.containingClass?.isInterface == true -> null
        else -> "internal"
    }

    private fun docOf(owner: PsiElement) {
        (owner as? com.intellij.psi.PsiDocCommentOwner)?.docComment?.let { doc ->
            doc.text.lines().forEach { line(it.trim().let { l -> if (l.startsWith("*")) " $l" else l }) }
        }
    }

    private fun annotationsOf(owner: PsiModifierListOwner, skipOverride: Boolean = false) {
        for (annotation in owner.modifierList?.annotations.orEmpty()) {
            val name = annotation.qualifiedName?.substringAfterLast('.') ?: continue
            if (name == "Override" && skipOverride || name == "Nullable" || name == "NonNull" || name == "NotNull") continue
            if (name == "Deprecated") { line("@Deprecated(\"\")"); continue }
            val attributes = annotation.parameterList.attributes
            val arguments = attributes.joinToString(", ") { attribute ->
                val value = attribute.value
                val text = when (value) {
                    is PsiExpression -> expression(value)
                    is com.intellij.psi.PsiArrayInitializerMemberValue ->
                        value.initializers.joinToString(", ", "[", "]") { (it as? PsiExpression)?.let(::expression) ?: it.text }
                    else -> value?.text.orEmpty()
                }
                attribute.name?.let { "$it = $text" } ?: text
            }
            line("@$name" + if (arguments.isEmpty()) "" else "($arguments)")
        }
    }

    // ---- types ----

    private fun type(type: PsiType): String = when (type) {
        is PsiPrimitiveType -> PRIMITIVES[type.canonicalText] ?: type.canonicalText
        is PsiArrayType -> {
            val component = type.componentType
            if (component is PsiPrimitiveType) (PRIMITIVES[component.canonicalText] ?: "Int") + "Array"
            else "Array<" + type(component) + ">"
        }
        is PsiWildcardType -> when {
            type.isExtends -> "out " + type(type.extendsBound)
            type.isSuper -> "in " + type(type.superBound)
            else -> "*"
        }
        is PsiClassType -> {
            val qualified = type.resolve()?.qualifiedName
            val name = MAPPED_TYPES[qualified] ?: type.className ?: type.presentableText
            val arguments = type.parameters
            when {
                arguments.isNotEmpty() -> name + arguments.joinToString(", ", "<", ">") { type(it) }
                // A raw generic type has to name its arguments in Kotlin.
                else -> name + (type.resolve()?.typeParameters?.takeIf { it.isNotEmpty() }
                    ?.joinToString(", ", "<", ">") { "*" } ?: "")
            }
        }
        else -> type.presentableText
    }

    private fun classReferenceText(javaText: String): String = javaText.replace("? extends ", "out ").replace("? super ", "in ").replace("?", "*")

    // ---- statements ----

    private fun blockBody(block: PsiCodeBlock?) {
        var child = block?.firstBodyElement
        while (child != null && child !== block?.rBrace) {
            when (child) {
                is PsiComment -> line(child.text)
                is PsiStatement -> statement(child)
                else -> Unit
            }
            child = child.nextSibling
        }
    }

    private fun body(statement: PsiStatement?) {
        when (statement) {
            null -> Unit
            is PsiBlockStatement -> blockBody(statement.codeBlock)
            else -> statement(statement)
        }
    }

    private fun statement(statement: PsiStatement) {
        when (statement) {
            is PsiEmptyStatement -> Unit
            is PsiBlockStatement -> braces("run") { blockBody(statement.codeBlock) }
            is PsiDeclarationStatement -> for (element in statement.declaredElements) {
                when (element) {
                    is PsiLocalVariable -> localVariable(element)
                    is PsiClass -> classDeclaration(element)
                    else -> line("// TODO(convert): ${element.text}")
                }
            }
            is PsiExpressionStatement -> line(statementExpression(statement.expression))
            is PsiExpressionListStatement -> statement.expressionList.expressions.forEach { line(statementExpression(it)) }
            is PsiIfStatement -> ifStatement(statement)
            is PsiWhileStatement -> braces("while (${expression(statement.condition)})") { body(statement.body) }
            is PsiDoWhileStatement -> {
                line("do {")
                indented { body(statement.body) }
                line("} while (${expression(statement.condition)})")
            }
            is PsiForeachStatement -> braces("for (${statement.iterationParameter.name} in ${expression(statement.iteratedValue)})") {
                body(statement.body)
            }
            is PsiForStatement -> forStatement(statement)
            is PsiSwitchStatement -> switchStatement(statement)
            is PsiTryStatement -> tryStatement(statement)
            is PsiReturnStatement -> line("return" + lambdaLabel(statement) + (statement.returnValue?.let { " " + expression(it, returnTypeAt(statement)) } ?: ""))
            is PsiThrowStatement -> line("throw " + expression(statement.exception))
            is PsiBreakStatement -> line("break" + (statement.labelIdentifier?.let { "@" + it.text } ?: ""))
            is PsiContinueStatement -> line("continue" + (statement.labelIdentifier?.let { "@" + it.text } ?: ""))
            is PsiLabeledStatement -> {
                val mark = out.length
                statement.statement?.let(::statement)
                // The label goes on the loop it names: `outer@ for (...)`.
                val at = mark + depth * STEP.length
                if (at <= out.length) out.insert(at, statement.labelIdentifier.text + "@ ")
            }
            is PsiSynchronizedStatement -> braces("synchronized(${expression(statement.lockExpression)})") { blockBody(statement.body) }
            is PsiAssertStatement -> {
                val message = statement.assertDescription?.let { " { ${expression(it)} }" } ?: ""
                line("assert(${expression(statement.assertCondition)})$message")
            }
            else -> line("// TODO(convert): " + statement.text.replace("\n", " "))
        }
    }

    /** `@name` for a `return` inside a lambda, which in Kotlin would otherwise return from the function. */
    private fun lambdaLabel(statement: PsiReturnStatement): String {
        val lambda = PsiTreeUtil.getParentOfType(statement, PsiMethod::class.java, PsiLambdaExpression::class.java) as? PsiLambdaExpression
            ?: return ""
        val call = (lambda.parent as? com.intellij.psi.PsiExpressionList)?.parent as? PsiMethodCallExpression
        val name = call?.methodExpression?.referenceName
            ?: (lambda.functionalInterfaceType as? PsiClassType)?.className
            ?: return ""
        return "@$name"
    }

    private fun returnTypeAt(statement: PsiReturnStatement): PsiType? =
        (PsiTreeUtil.getParentOfType(statement, PsiMethod::class.java, PsiLambdaExpression::class.java) as? PsiMethod)?.returnType

    private fun localVariable(variable: PsiLocalVariable) {
        val scope = PsiTreeUtil.getParentOfType(variable, PsiCodeBlock::class.java)
        val reassigned = scope != null && (
            PsiTreeUtil.findChildrenOfType(scope, PsiAssignmentExpression::class.java).any { (it.lExpression as? PsiReferenceExpression)?.resolve() == variable } ||
                PsiTreeUtil.findChildrenOfType(scope, PsiPrefixExpression::class.java).any { isIncrement(it.operationSign.text) && (it.operand as? PsiReferenceExpression)?.resolve() == variable } ||
                PsiTreeUtil.findChildrenOfType(scope, PsiPostfixExpression::class.java).any { (it.operand as? PsiReferenceExpression)?.resolve() == variable }
            )
        val initializer = variable.initializer
        val keyword = if (reassigned || initializer == null) "var" else "val"
        val declared = variable.type
        val nullInitialized = (initializer as? PsiLiteralExpression)?.text == "null"
        val nullable = declared !is PsiPrimitiveType && (nullInitialized || assignedNull(scope, variable))
        val typeText = type(declared) + if (nullable) "?" else ""
        val text = when {
            initializer == null -> "$keyword ${variable.name}: $typeText" +
                (if (declared is PsiPrimitiveType) "" else "").let { it }
            typeIsObvious(declared, initializer) && !nullable -> "$keyword ${variable.name} = ${expression(initializer, declared)}"
            else -> "$keyword ${variable.name}: $typeText = ${expression(initializer, declared)}"
        }
        line(text)
    }

    private fun assignedNull(scope: PsiElement?, variable: PsiVariable): Boolean {
        if (scope == null) return false
        return PsiTreeUtil.findChildrenOfType(scope, PsiAssignmentExpression::class.java).any {
            (it.lExpression as? PsiReferenceExpression)?.resolve() == variable && it.rExpression?.text == "null"
        }
    }

    /** Whether Kotlin infers [declared] from [initializer] by itself, so writing the type would be noise. */
    private fun typeIsObvious(declared: PsiType, initializer: PsiExpression): Boolean {
        if (initializer is PsiNewExpression && initializer.anonymousClass == null && initializer.type == declared) return true
        val actual = initializer.type ?: return false
        if (initializer is PsiLiteralExpression && initializer.text == "null") return false
        // `long x = 1` is an Int literal in Kotlin; only an exact match can drop the type.
        return actual == declared && (initializer is PsiLiteralExpression || initializer is PsiMethodCallExpression || initializer is PsiReferenceExpression)
    }

    private fun ifStatement(statement: PsiIfStatement) {
        line("if (${expression(statement.condition)}) {")
        indented { body(statement.thenBranch) }
        var otherwise = statement.elseBranch
        while (otherwise is PsiIfStatement) {
            line("} else if (${expression(otherwise.condition)}) {")
            indented { body(otherwise.thenBranch) }
            otherwise = otherwise.elseBranch
        }
        if (otherwise != null) {
            line("} else {")
            indented { body(otherwise) }
        }
        line("}")
    }

    private fun forStatement(statement: PsiForStatement) {
        countingRange(statement)?.let { header ->
            braces("for ($header)") { body(statement.body) }
            return
        }
        // Not a simple count: the same loop spelled with `while`. A `continue` in the body would now skip the
        // update, which is why it is flagged.
        val hasContinue = statement.body?.let { PsiTreeUtil.findChildOfType(it, PsiContinueStatement::class.java) } != null
        if (hasContinue) line("// TODO(convert): 'continue' in this loop skips the update step below")
        statement.initialization?.let(::statement)
        braces("while (${statement.condition?.let { expression(it) } ?: "true"})") {
            body(statement.body)
            statement.update?.let(::statement)
        }
    }

    /** `i in a until b` for `for (int i = a; i < b; i++)` and its `<=`, `>`, `>=`, `i--` relatives. */
    private fun countingRange(statement: PsiForStatement): String? {
        val declaration = statement.initialization as? PsiDeclarationStatement ?: return null
        val variable = declaration.declaredElements.singleOrNull() as? PsiLocalVariable ?: return null
        val start = variable.initializer ?: return null
        val condition = statement.condition as? PsiPolyadicExpression ?: return null
        if (condition.operands.size != 2 || (condition.operands[0] as? PsiReferenceExpression)?.resolve() != variable) return null
        val bound = condition.operands[1]
        val op = condition.getTokenBeforeOperand(bound)?.text ?: return null
        val update = (statement.update as? PsiExpressionStatement)?.expression ?: return null
        val (target, step) = when (update) {
            is PsiPostfixExpression -> update.operand to update.operationSign.text
            is PsiPrefixExpression -> update.operand to update.operationSign.text
            else -> return null
        }
        if ((target as? PsiReferenceExpression)?.resolve() != variable) return null
        // The body must not move the counter itself.
        val body = statement.body
        if (body != null && (assigns(body, variable) ||
                PsiTreeUtil.findChildrenOfType(body, PsiPostfixExpression::class.java).any { (it.operand as? PsiReferenceExpression)?.resolve() == variable })
        ) return null
        val from = expression(start)
        val to = expression(bound)
        val range = when {
            step == "++" && op == "<" -> "$from until $to"
            step == "++" && op == "<=" -> "$from..$to"
            step == "--" && op == ">=" -> "$from downTo $to"
            step == "--" && op == ">" -> "$from downTo $to + 1"
            else -> return null
        }
        return "${variable.name} in $range"
    }

    private fun switchStatement(statement: PsiSwitchStatement) {
        val body = statement.body ?: return
        class Case(val labels: MutableList<String>, var isDefault: Boolean, val statements: MutableList<PsiStatement>)
        val cases = ArrayList<Case>()
        var current: Case? = null
        for (child in body.statements) {
            if (child is PsiSwitchLabelStatement) {
                // Labels with nothing between them share one branch.
                val open = current?.takeIf { it.statements.isEmpty() } ?: Case(ArrayList(), false, ArrayList()).also { cases += it; current = it }
                if (child.isDefaultCase) open.isDefault = true
                else child.caseLabelElementList?.elements.orEmpty().forEach { open.labels += (it as? PsiExpression)?.let(::expression) ?: it.text }
            } else {
                current?.statements?.add(child)
            }
        }
        braces("when (${expression(statement.expression)})") {
            for (case in cases) {
                val label = if (case.isDefault) "else" else case.labels.joinToString(", ")
                val statements = case.statements.toMutableList()
                val last = statements.lastOrNull()
                val ends = last is PsiBreakStatement || last is PsiReturnStatement || last is PsiThrowStatement || last is PsiContinueStatement
                if (last is PsiBreakStatement && last.labelIdentifier == null) statements.removeAt(statements.lastIndex)
                braces("$label ->") {
                    statements.forEach(::statement)
                    if (!ends && case !== cases.last()) line("// TODO(convert): this case fell through to the next one in Java")
                }
            }
        }
    }

    private fun tryStatement(statement: PsiTryStatement) {
        val resources = statement.resourceList?.toList().orEmpty()
        val emitTry: () -> Unit = {
            line("try {")
            indented { blockBody(statement.tryBlock) }
            for (section in statement.catchSections) {
                val parameter = section.parameter ?: continue
                val declared = parameter.type
                val types = if (declared is com.intellij.psi.PsiDisjunctionType) declared.disjunctions else listOf(declared)
                for (caught in types) {
                    line("} catch (${parameter.name}: ${type(caught)}) {")
                    indented { blockBody(section.catchBlock) }
                }
            }
            statement.finallyBlock?.let {
                line("} finally {")
                indented { blockBody(it) }
            }
            line("}")
        }
        if (resources.isEmpty()) { emitTry(); return }
        // try-with-resources: each resource closes around the rest, as `use` does.
        fun nest(index: Int) {
            if (index == resources.size) {
                if (statement.catchSections.isEmpty() && statement.finallyBlock == null) blockBody(statement.tryBlock) else emitTry()
                return
            }
            val resource = resources[index]
            val variable = resource as? com.intellij.psi.PsiResourceVariable
            val opened = variable?.initializer?.let { expression(it) } ?: resource.text
            braces("$opened.use" + (variable?.let { " { ${it.name} ->" }?.removeSuffix(" {") ?: "")) { nest(index + 1) }
        }
        val mark = out.length
        nest(0)
        // `braces` appends " {" to its header; the lambda header already opened one.
        val fixed = out.substring(mark).replace(" -> {\n", " ->\n")
        out.setLength(mark)
        out.append(fixed)
    }

    // ---- expressions ----

    private fun isIncrement(sign: String) = sign == "++" || sign == "--"

    /** An expression in statement position, where an assignment is a statement and needs no value. */
    private fun statementExpression(e: PsiExpression): String = expression(e)

    private fun expression(e: PsiExpression?, expected: PsiType? = null): String {
        if (e == null) return ""
        val text = rawExpression(e, expected)
        // Java widens a number to the type it is assigned to; Kotlin wants the conversion written.
        val actual = e.type
        val widens = expected is PsiPrimitiveType && actual is PsiPrimitiveType && expected != actual &&
            expected.canonicalText in NUMERIC && actual.canonicalText in NUMERIC &&
            e !is PsiLiteralExpression && e !is PsiConditionalExpression && e !is PsiParenthesizedExpression
        if (!widens) return text
        val conversion = ".to" + PRIMITIVES.getValue(expected!!.canonicalText) + "()"
        return (if (bindsLoosely(e)) "($text)" else text) + conversion
    }

    private fun bindsLoosely(e: PsiExpression?): Boolean = when (e) {
        is PsiPolyadicExpression, is PsiConditionalExpression, is PsiTypeCastExpression, is PsiAssignmentExpression,
        is PsiPrefixExpression, is PsiInstanceOfExpression, is PsiLambdaExpression,
        -> true
        else -> false
    }

    private fun rawExpression(e: PsiExpression, expected: PsiType?): String {
        return when (e) {
            is PsiLiteralExpression -> literal(e, expected)
            is PsiParenthesizedExpression -> "(" + expression(e.expression, expected) + ")"
            is PsiThisExpression -> e.qualifier?.let { "this@" + it.referenceName } ?: "this"
            is PsiSuperExpression -> "super"
            is PsiClassObjectAccessExpression -> {
                val operand = e.operand.type
                if (operand is PsiPrimitiveType) (PRIMITIVES[operand.canonicalText] ?: "Int") + "::class.javaPrimitiveType"
                else type(operand).substringBefore('<') + "::class.java"
            }
            is PsiArrayAccessExpression -> expression(e.arrayExpression) + "[" + expression(e.indexExpression) + "]"
            is PsiArrayInitializerExpression -> arrayOf(e.type, e.initializers.toList())
            is PsiNewExpression -> newExpression(e)
            is PsiMethodCallExpression -> methodCall(e)
            is PsiReferenceExpression -> reference(e)
            is PsiAssignmentExpression -> assignment(e)
            is PsiPrefixExpression -> prefix(e)
            is PsiPostfixExpression -> expression(e.operand) + e.operationSign.text
            is PsiConditionalExpression ->
                "if (" + expression(e.condition) + ") " + expression(e.thenExpression, expected) + " else " + expression(e.elseExpression, expected)
            is PsiInstanceOfExpression -> expression(e.operand) + " is " + (e.checkType?.type?.let { type(it) } ?: "Any")
            is PsiTypeCastExpression -> cast(e)
            is PsiPolyadicExpression -> polyadic(e)
            is PsiLambdaExpression -> lambda(e)
            is PsiMethodReferenceExpression -> methodReference(e)
            else -> "TODO(\"convert: " + e.text.replace("\"", "'").replace("\n", " ") + "\")"
        }
    }

    /** An operand that has to stay one unit: parenthesized when it is an `if` or lower-binding than its place. */
    private fun operand(e: PsiExpression?, expected: PsiType? = null): String {
        val text = expression(e, expected)
        return if (e is PsiConditionalExpression || e is PsiAssignmentExpression) "($text)" else text
    }

    private fun receiver(e: PsiExpression?): String {
        val text = expression(e)
        return if (bindsLoosely(e)) "($text)" else text
    }

    /** The arguments of a call, each converted to the parameter type it is passed to where that is known. */
    private fun arguments(arguments: Array<out PsiExpression>, method: PsiMethod?): String {
        val parameters = method?.parameterList?.parameters.orEmpty()
        return arguments.withIndex().joinToString(", ") { (i, argument) ->
            val declared = parameters.getOrNull(i)?.type?.takeIf { it !is PsiEllipsisType }
            operand(argument, declared)
        }
    }

    private fun literal(e: PsiLiteralExpression, expected: PsiType?): String {
        val text = e.text
        val value = e.value
        return when {
            value is String -> if (text.startsWith("\"\"\"")) text else text.replace("$", "\\$")
            value is Char -> text.replace("$", "\\$")
            value is Float -> text.removeSuffix("F").removeSuffix("f").let { if ('.' in it || 'e' in it.lowercase()) "${it}f" else "${it}f" }
            value is Double -> text.removeSuffix("D").removeSuffix("d").let { if ('.' in it || 'e' in it.lowercase() || it.startsWith("0x")) it else "$it.0" }
            value is Long -> text.removeSuffix("l").removeSuffix("L") + "L"
            value is Int -> {
                // Java's leading-zero octal has no Kotlin spelling.
                val digits = if (text.length > 1 && text.startsWith("0") && text[1].isDigit()) value.toString() else text
                when (expected?.canonicalText) {
                    "long" -> "${digits}L"
                    "double" -> "$digits.0"
                    "float" -> "${digits}f"
                    else -> digits
                }
            }
            else -> text
        }
    }

    private fun arrayOf(type: PsiType?, elements: List<PsiExpression>): String {
        val component = (type as? PsiArrayType)?.componentType
        val items = elements.joinToString(", ") { expression(it, component) }
        return if (component is PsiPrimitiveType) (PRIMITIVES[component.canonicalText] ?: "Int").replaceFirstChar { it.lowercase() } + "ArrayOf($items)"
        else "arrayOf($items)"
    }

    private fun newExpression(e: PsiNewExpression): String {
        e.arrayInitializer?.let { return arrayOf(e.type, it.initializers.toList()) }
        val dimensions = e.arrayDimensions
        if (dimensions.isNotEmpty()) {
            var component = (e.type as? PsiArrayType)?.deepComponentType
            fun build(index: Int): String {
                val size = expression(dimensions[index])
                val last = index == dimensions.lastIndex
                return when {
                    !last -> "Array($size) { ${build(index + 1)} }"
                    component is PsiPrimitiveType && (e.type as PsiArrayType).arrayDimensions == dimensions.size ->
                        (PRIMITIVES[component!!.canonicalText] ?: "Int") + "Array($size)"
                    else -> "arrayOfNulls<" + (component?.let { type(it) } ?: "Any") + ">($size)"
                }
            }
            return build(0)
        }
        val arguments = arguments(e.argumentList?.expressions.orEmpty(), e.resolveConstructor())
        val anonymous = e.anonymousClass
        if (anonymous != null) {
            val base = anonymous.baseClassReference
            val isInterface = (base.resolve() as? PsiClass)?.isInterface == true
            val header = "object : " + classReferenceText(base.text) + if (isInterface) "" else "($arguments)"
            val mark = out.length
            val saved = depth
            // Rendered through the shared writer, then lifted out as this expression's text.
            braces(header) { membersOf(anonymous, null, emptyList()).emit() }
            depth = saved
            val rendered = out.substring(mark)
            out.setLength(mark)
            val indent = STEP.repeat(depth)
            return rendered.trimEnd('\n').lines().joinToString("\n") { it.removePrefix(indent) }
        }
        val reference = e.classReference ?: return "TODO(\"convert: ${e.text}\")"
        val name = MAPPED_TYPES[(reference.resolve() as? PsiClass)?.qualifiedName] ?: reference.referenceName ?: reference.text
        val typeArguments = reference.parameterList?.typeArguments.orEmpty()
        val generics = if (typeArguments.isEmpty() || typeArguments.any { it is com.intellij.psi.PsiDiamondType }) ""
        else typeArguments.joinToString(", ", "<", ">") { type(it) }
        val qualifier = e.qualifier?.let { receiver(it) + "." } ?: ""
        return "$qualifier$name$generics($arguments)"
    }

    private fun methodCall(e: PsiMethodCallExpression): String {
        val callee = e.methodExpression
        val name = callee.referenceName ?: return e.text
        val arguments = e.argumentList.expressions
        val qualifier = callee.qualifierExpression
        val method = e.resolveMethod()
        val owner = method?.containingClass?.qualifiedName

        if (qualifier != null && qualifier.text == "System.out" && (name == "println" || name == "print")) {
            return name + "(" + arguments.joinToString(", ") { operand(it) } + ")"
        }
        if (qualifier != null && arguments.isEmpty()) {
            // Members Kotlin maps to properties or renames on the types it maps.
            val property = when {
                name == "length" && (owner == "java.lang.String" || owner == "java.lang.CharSequence" || owner == "java.lang.StringBuilder" || owner == "java.lang.AbstractStringBuilder") -> "length"
                name == "size" && owner != null && owner.startsWith("java.util.") -> "size"
                name == "getClass" -> "javaClass"
                name == "getMessage" && isThrowable(method?.containingClass) -> "message"
                name == "getCause" && isThrowable(method?.containingClass) -> "cause"
                name == "keySet" && owner == "java.util.Map" -> "keys"
                name == "values" && owner == "java.util.Map" -> "values"
                name == "entrySet" && owner == "java.util.Map" -> "entries"
                name == "getKey" && owner == "java.util.Map.Entry" -> "key"
                name == "getValue" && owner == "java.util.Map.Entry" -> "value"
                (name == "name" || name == "ordinal") && owner == "java.lang.Enum" -> name
                else -> null
            }
            if (property != null) return receiver(qualifier) + "." + property
            val conversion = NUMBER_CONVERSIONS[name]
            if (conversion != null && owner != null && owner.startsWith("java.lang.")) return receiver(qualifier) + "." + conversion + "()"
        }
        if (qualifier != null && arguments.size == 1) {
            if (name == "equals") return receiver(qualifier) + " == " + operand(arguments[0])
            if (name == "charAt" && owner == "java.lang.String" || name == "get" && (owner == "java.util.List" || owner == "java.util.Map")) {
                return receiver(qualifier) + "[" + expression(arguments[0]) + "]"
            }
        }
        val rendered = arguments(arguments, method)
        val typeArguments = callee.parameterList?.typeArguments.orEmpty()
        val generics = if (typeArguments.isEmpty()) "" else typeArguments.joinToString(", ", "<", ">") { type(it) }
        val target = when {
            qualifier == null -> name
            else -> receiver(qualifier) + "." + name
        }
        return "$target$generics($rendered)"
    }

    private fun isThrowable(cls: PsiClass?): Boolean {
        var current = cls
        var guard = 0
        while (current != null && guard++ < 16) {
            if (current.qualifiedName == "java.lang.Throwable") return true
            current = current.superClass
        }
        return false
    }

    private fun reference(e: PsiReferenceExpression): String {
        val name = e.referenceName ?: return e.text
        val qualifier = e.qualifierExpression
        if (qualifier == null) {
            // A boxed type named for its statics (`Integer.parseInt`) is the Java class, not Kotlin's `Int`.
            val boxed = (e.resolve() as? PsiClass)?.qualifiedName?.takeIf { it in BOXED_TYPES }
            return boxed ?: name
        }
        if (name == "length" && qualifier.type is PsiArrayType) return receiver(qualifier) + ".size"
        if (name == "MAX_VALUE" || name == "MIN_VALUE") {
            val boxed = ((qualifier as? PsiReferenceExpression)?.resolve() as? PsiClass)?.qualifiedName
            MAPPED_TYPES[boxed]?.takeIf { boxed in BOXED_TYPES }?.let { return "$it.$name" }
        }
        return receiver(qualifier) + "." + name
    }

    private fun assignment(e: PsiAssignmentExpression): String {
        val target = expression(e.lExpression)
        val value = e.rExpression
        val sign = e.operationSign.text
        val shift = SHIFT_ASSIGNMENTS[sign]
        if (shift != null) return "$target = $target $shift ${operand(value)}"
        val text = "$target $sign ${expression(value, e.lExpression.type.takeIf { sign == "=" })}"
        // An assignment is not a value in Kotlin; one used as a value needs the user's eye.
        val asValue = e.parent !is PsiExpressionStatement && e.parent !is PsiExpressionListStatement && e.parent !is PsiLambdaExpression
        return if (asValue) "$text /* TODO(convert): assignment used as a value */" else text
    }

    private fun prefix(e: PsiPrefixExpression): String {
        val sign = e.operationSign.text
        return when (sign) {
            "~" -> receiver(e.operand) + ".inv()"
            "!" -> negatedEquals(e.operand) ?: "!" + (if (e.operand is PsiInstanceOfExpression || e.operand is PsiPolyadicExpression) "(" + expression(e.operand) + ")" else operand(e.operand))
            else -> sign + operand(e.operand)
        }
    }

    /** `!a.equals(b)` as `a != b`, where the plain rewrite of `equals` would read `!a == b`. */
    private fun negatedEquals(operand: PsiExpression?): String? {
        val call = operand as? PsiMethodCallExpression ?: return null
        val qualifier = call.methodExpression.qualifierExpression ?: return null
        val argument = call.argumentList.expressions.singleOrNull() ?: return null
        if (call.methodExpression.referenceName != "equals") return null
        return receiver(qualifier) + " != " + operand(argument)
    }

    private fun cast(e: PsiTypeCastExpression): String {
        val target = e.castType?.type ?: return expression(e.operand)
        if (target is PsiPrimitiveType) {
            val name = PRIMITIVES[target.canonicalText] ?: return expression(e.operand)
            // A cast between primitives is a conversion call; a cast from a boxed value is a real cast.
            return if (e.operand?.type is PsiPrimitiveType) receiver(e.operand) + ".to$name()" else operand(e.operand) + " as $name"
        }
        return operand(e.operand) + " as " + type(target)
    }

    private fun polyadic(e: PsiPolyadicExpression): String {
        val operands = e.operands
        val result = StringBuilder(operand(operands.first()))
        for (i in 1 until operands.size) {
            val sign = e.getTokenBeforeOperand(operands[i])?.text ?: "+"
            val left = operands[i - 1]
            val right = operands[i]
            val op = when (sign) {
                "==", "!=" -> {
                    val values = left.type is PsiPrimitiveType || right.type is PsiPrimitiveType ||
                        left.text == "null" || right.text == "null" || isEnum(left.type) || isEnum(right.type)
                    if (values) sign else sign + "="
                }
                else -> INFIX_OPERATORS[sign] ?: sign
            }
            result.append(' ').append(op).append(' ').append(operand(right))
        }
        return result.toString()
    }

    private fun isEnum(type: PsiType?): Boolean = (type as? PsiClassType)?.resolve()?.isEnum == true

    private fun lambda(e: PsiLambdaExpression): String {
        val parameters = e.parameterList.parameters.joinToString(", ") { it.name }
        val header = if (parameters.isEmpty()) "" else "$parameters -> "
        // Where the lambda is not an argument, nothing tells Kotlin which Java interface it implements.
        val sam = if (e.parent is com.intellij.psi.PsiExpressionList) "" else
            (e.functionalInterfaceType as? PsiClassType)?.let { type(it).substringBefore('<') + " " } ?: ""
        return when (val body = e.body) {
            is PsiExpression -> "$sam{ $header${expression(body)} }"
            is PsiCodeBlock -> {
                val mark = out.length
                val saved = depth
                depth = 0
                indented { blockBody(body) }
                depth = saved
                val rendered = out.substring(mark).trimEnd('\n')
                out.setLength(mark)
                // Relative to the line the lambda starts on: whoever writes that line indents the rest with it.
                "$sam{ ${header.trimEnd()}\n$rendered\n}".replace("{ \n", "{\n")
            }
            else -> "$sam{ $header}"
        }
    }

    private fun methodReference(e: PsiMethodReferenceExpression): String {
        val qualifier = e.qualifier?.text.orEmpty()
        if (e.isConstructor) return "::" + qualifier.substringBefore('<')
        val name = e.referenceName ?: return e.text
        return (if (qualifier == "this") "this" else qualifier.substringBefore('<')) + "::" + name
    }

    private companion object {
        val PRIMITIVES = mapOf(
            "int" to "Int", "long" to "Long", "short" to "Short", "byte" to "Byte", "char" to "Char",
            "boolean" to "Boolean", "float" to "Float", "double" to "Double", "void" to "Unit",
        )

        /** Java types Kotlin has its own name for. The collections map to the mutable views, as Java's are. */
        val MAPPED_TYPES: Map<String?, String> = mapOf(
            "java.lang.Object" to "Any", "java.lang.String" to "String", "java.lang.Integer" to "Int",
            "java.lang.Long" to "Long", "java.lang.Short" to "Short", "java.lang.Byte" to "Byte",
            "java.lang.Character" to "Char", "java.lang.Boolean" to "Boolean", "java.lang.Float" to "Float",
            "java.lang.Double" to "Double", "java.lang.Number" to "Number", "java.lang.CharSequence" to "CharSequence",
            "java.lang.Iterable" to "Iterable", "java.lang.Throwable" to "Throwable", "java.lang.Comparable" to "Comparable",
            "java.util.List" to "MutableList", "java.util.Set" to "MutableSet", "java.util.Map" to "MutableMap",
            "java.util.Collection" to "MutableCollection", "java.util.Iterator" to "MutableIterator",
            "java.util.Map.Entry" to "MutableMap.MutableEntry",
        )

        val BOXED_TYPES = setOf(
            "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte", "java.lang.Character",
            "java.lang.Boolean", "java.lang.Float", "java.lang.Double", "java.lang.String", "java.lang.Object",
        )

        val NUMERIC = setOf("int", "long", "short", "byte", "float", "double")

        val INFIX_OPERATORS = mapOf("<<" to "shl", ">>" to "shr", ">>>" to "ushr", "&" to "and", "|" to "or", "^" to "xor")

        val SHIFT_ASSIGNMENTS = mapOf(
            "<<=" to "shl", ">>=" to "shr", ">>>=" to "ushr", "&=" to "and", "|=" to "or", "^=" to "xor",
        )

        val NUMBER_CONVERSIONS = mapOf(
            "intValue" to "toInt", "longValue" to "toLong", "doubleValue" to "toDouble", "floatValue" to "toFloat",
            "shortValue" to "toShort", "byteValue" to "toByte",
        )
    }
}
