package dev.ide.lang.kotlin.completion

import dev.ide.lang.completion.CaretAction
import dev.ide.lang.completion.CompletionItem
import dev.ide.lang.completion.CompletionItemKind
import dev.ide.lang.completion.CompletionRelevance
import dev.ide.lang.completion.TextEdit
import dev.ide.lang.dom.TextRange
import dev.ide.lang.kotlin.resolve.*
import dev.ide.lang.kotlin.symbols.KotlinSymbol
import dev.ide.lang.kotlin.symbols.KotlinType
import dev.ide.lang.kotlin.symbols.TypeRendering
import dev.ide.lang.resolve.SymbolKind
import dev.ide.lang.resolve.TypeRef

/**
 * Renders resolved [KotlinSymbol]s (and the override-stub / named-argument extras) into neutral
 * [CompletionItem]s for the popup. Pure: every function is a value of its arguments, with no symbol-model or
 * resolver state, so it sits apart from the candidate-gathering and ranking in [KotlinCompletion].
 */
internal object KotlinCompletionItems {

    /** Classifier kinds — a candidate completed as a TYPE (its `type` is its own FQN, so the package/origin
     *  and the redundant self-`detail` are handled specially). */
    private val TYPE_KINDS = setOf(
        SymbolKind.CLASS, SymbolKind.INTERFACE, SymbolKind.ENUM, SymbolKind.ANNOTATION_TYPE, SymbolKind.RECORD,
    )

    /**
     * A resolved symbol as a popup item: a source-like label (`println(message: String)`), the grayed
     * return/value type as detail, the declaring package/class as origin, doc, the auto-import [importEdit],
     * and a smart insert (call parens / trailing lambda) with caret placement. [followingChar] is the first
     * non-space character after the token the editor will replace, so an item won't add a second `(`/`{` when
     * the call syntax is already there (`foo|(x)` must not become `foo()(x)`).
     */
    fun toItem(
        s: KotlinSymbol,
        importEdit: List<TextEdit>,
        followingChar: Char? = null,
        relevance: CompletionRelevance? = null,
        /** The item completes an INFIX operator name (`a downTo█`): insert the bare name + a space (`downTo `)
         *  for the `a downTo b` form, never the call form `downTo()`. The label still shows the signature. */
        infix: Boolean = false,
        /** The item completes the name after `::` (a callable REFERENCE — `::foo`, `String::length`): insert the
         *  BARE name, never the call form (`::foo()`) or a trailing lambda. A `::` reference is a function value. */
        callableRef: Boolean = false,
        /** The item is a segment of an `import`/`package` directive: a callable inserts its BARE name
         *  (`import a.b.map`), never the call form `map()` — unlike a fully-qualified call in code. */
        bareCallable: Boolean = false,
        /** For a TYPE candidate: the number of type parameters the type declares, so a generic type inserts the
         *  angle brackets ready for arguments (`List` → `List<>`). 0 = non-generic (or the position doesn't want
         *  them). Computed by the caller, which has the symbol service. */
        typeParamCount: Int = 0,
        /** For a TYPE candidate that should complete as a CONSTRUCTOR call — a superclass in a supertype list, or
         *  an instantiable class where a value is expected — the number of REQUIRED (non-defaulted, non-vararg)
         *  arguments of its cheapest constructor: `>= 0` inserts the `()` (caret lands inside when `> 0`), `-1`
         *  keeps the bare type (an interface, a non-instantiable type, or a non-constructor position). Computed
         *  by the caller. */
        ctorRequiredArgs: Int = -1,
    ): CompletionItem {
        val isFunction = s.kind == SymbolKind.METHOD || s.kind == SymbolKind.CONSTRUCTOR
        val sig = s.signature
        val hasParams = isFunction && sig != null && sig.startsWith("(") && !sig.startsWith("()")
        // The call syntax may already be present after the caret (`foo|(x)`, `Column| { }`) — don't add a second
        // `(`/`{`; just insert the name and let the existing arguments/lambda stand.
        val callSyntaxFollows = followingChar == '(' || followingChar == '{'
        val (insert, caret) = when {
            // A PACKAGE segment (`import com.tyron.█`, `java.util.█`) is a navigational prefix, never a terminal
            // completion — append `.` so the next segment can be typed/completed right away (unless a `.` already
            // follows the caret, which would otherwise double it).
            s.kind == SymbolKind.PACKAGE ->
                (if (followingChar == '.') s.name else "${s.name}.") to CaretAction.AtEnd
            // An `import`/`package` segment: a callable is a bare name (`import a.b.map`), never `map()`.
            bareCallable -> s.name to CaretAction.AtEnd
            // A callable reference (`::foo`, `String::length`): the bare name is the function value — no `()`, no lambda.
            callableRef -> s.name to CaretAction.AtEnd
            // Infix use (`a downTo b`): the name followed by a space, ready for the right operand — not `downTo()`.
            infix -> "${s.name} " to CaretAction.AtEnd
            isFunction && callSyntaxFollows -> s.name to CaretAction.AtEnd                 // parens/braces already there
            isFunction && hasParams -> "${s.name}()" to CaretAction.At(s.name.length + 1)  // between the parens
            isFunction -> "${s.name}()" to CaretAction.AtEnd                               // no-arg call
            // A TYPE candidate that wants angle brackets and/or a constructor call, composed as `Name<>()`:
            //  - a generic type gets `<>` (`List` → `List<>`, `class Foo : ArrayList<>()`);
            //  - a superclass / instantiable value-position class gets `()` (`class Foo : Base()`, `val v = Foo()`).
            // The caret lands at the first thing to fill: inside `<>` for a generic (type arguments come first),
            // else inside `()` when the constructor needs arguments, else after. Skipped when the call syntax
            // already follows (`: Base█()`), so nothing is doubled.
            s.kind in TYPE_KINDS && !callSyntaxFollows && (typeParamCount > 0 || ctorRequiredArgs >= 0) -> {
                val generic = typeParamCount > 0
                val text = s.name + (if (generic) "<>" else "") + (if (ctorRequiredArgs >= 0) "()" else "")
                val caret = when {
                    generic -> CaretAction.At(s.name.length + 1)                 // inside `<>`
                    ctorRequiredArgs > 0 -> CaretAction.At(s.name.length + 1)     // inside `()`
                    else -> CaretAction.AtEnd
                }
                text to caret
            }
            else -> s.name to CaretAction.AtEnd
        }
        // Read like Kotlin source: the label is `println(message: String)` (name + params adjacent), and the
        // return/value type is the grayed detail on the right (`Unit`).
        val isType = s.kind in TYPE_KINDS
        val label = if (isFunction) s.name + paramListOf(s.signature) else s.name
        val detail = buildString {
            // A type's `type` is itself, so rendering it as the second line just repeats the label (`Text`
            // over `Text`) — skip it; the package is shown as the right-aligned origin instead.
            if (!isType) s.type?.let { append(typeLabel(it)) } // return type (funcs) / declared type (vals, props)
            if (s.isExtension) append(if (isEmpty()) "(extension)" else "  (extension)")
        }.ifBlank { null }
        // Right-aligned origin: a top-level callable's package, a type's package, else its declaring class. The
        // synthetic Kotlin file facade (`StringsKt`, `Foo__BarKt`) is an implementation detail, not a place the
        // user thinks of the symbol living — so fall back to its PACKAGE instead of dropping the origin entirely.
        // A type carries no `packageName`/`declaringClassFqn` (its `type` IS its own FQN), so derive the package
        // from that — this is what disambiguates two same-named, unimported types (`org.w3c.dom.Text` vs
        // `androidx.compose.material3.Text`) in the popup.
        val container = s.packageName
            ?: s.declaringClassFqn?.let { fqn ->
                val simple = fqn.substringAfterLast('.')
                if (simple.endsWith("Kt") || "__" in simple) fqn.substringBeforeLast('.', "").ifEmpty { null } else fqn
            }
            ?: if (isType) (s.type as? KotlinType)?.qualifiedName?.substringBeforeLast('.', "")?.ifEmpty { null } else null
        return CompletionItem(
            label = label,
            insertText = insert,
            kind = itemKind(s.kind),
            detail = detail,
            container = container,
            documentation = s.documentation(), // javadoc/KDoc from attached sources → the popup's doc panel
            sortPriority = proximity(s.kind),
            symbol = s,
            additionalEdits = importEdit,
            caret = caret,
            relevance = relevance,
        )
    }

    /**
     * The `override fun foo(...): T` / `override val bar: T` header for an inherited member [m].
     *
     * Carries the parts of the overridden signature that an override MUST repeat, because dropping any of them
     * doesn't compile: `suspend` ("Non-suspend function 'load' cannot override suspend function"), the
     * type-parameter list with its bounds (a dropped `<T>` leaves `T` unresolved; a DIFFERENT bound, including
     * none where the supertype had one, makes it override nothing), `vararg` (an override taking `Int` where
     * the supertype takes `vararg Int` overrides nothing), and `@Composable` (part of the function's type).
     * `operator`/`infix` are deliberately absent: those are inherited by an override, so repeating them is
     * optional noise.
     */
    private fun overrideHeader(m: KotlinSymbol, isVar: Boolean = false): String {
        val ret = (m.type as? KotlinType)?.toString()?.takeIf { it.isNotBlank() && it != "Unit" }
        val tail = ret?.let { ": $it" } ?: ""
        // A mutable property stays mutable: a `val` cannot override a `var` (VAR_OVERRIDDEN_BY_VAL).
        // A member EXTENSION keeps its receiver (`fun StyleScope.applyStyle()`): without it the stub declares a
        // different member that overrides nothing.
        val name = receiverPrefixOf(m) + m.name
        if (m.kind != SymbolKind.METHOD) return (if (isVar) "override var " else "override val ") + name + tail
        val annotations = if (m.isComposable) "@Composable " else ""
        val suspend = if (m.isSuspend) "suspend " else ""
        return annotations + "override ${suspend}fun${typeParameterListOf(m)} $name" +
            paramListOf(m.signature, m.varargParamIndex) + tail
    }

    /** `Receiver.` for a member extension, `""` otherwise. A receiver still naming a type parameter (the
     *  member's own `<T> T.x()`, or a class parameter the subtype left unbound) is written as that parameter;
     *  a function-type receiver is parenthesized, as Kotlin requires. */
    private fun receiverPrefixOf(m: KotlinSymbol): String {
        val fqn = m.receiverTypeFqn ?: return ""
        val text = m.receiverTypeParam
            ?: KotlinType(fqn, m.receiverTypeArgs, nullable = m.receiverNullable).toString()
        val nullable = if (m.receiverTypeParam != null && m.receiverNullable) "?" else ""
        return if ("->" in text) "($text)$nullable." else "$text$nullable."
    }

    /** ` <T, R : Number>` for a generic member (note the leading space), or `""`. A `kotlin.Any` bound is
     *  rendered as NO bound: the symbol model substitutes `Any` for an UNBOUNDED parameter, and `T : Any` is a
     *  real (narrower) bound, so emitting it where the supertype left `T` unbounded is itself a mismatch. An
     *  unbounded parameter round-trips correctly, a `T : Number` bound is kept, and the rare explicitly-`Any`
     *  bound degrades to the unbounded form. */
    private fun typeParameterListOf(m: KotlinSymbol): String {
        if (m.typeParameters.isEmpty()) return ""
        return m.typeParameters.mapIndexed { i, name ->
            val bound = (m.typeParameterBounds.getOrNull(i) as? KotlinType)
                ?.takeIf { it.qualifiedName != "kotlin.Any" }?.toString()
            if (bound.isNullOrBlank()) name else "$name : $bound"
        }.joinToString(", ", prefix = " <", postfix = ">")
    }

    /** The full `override` stub for an inherited member [m] — a function body / property getter that throws
     *  `TODO(...)`. Shared by completion's [overrideItem] and the implement-members quick-fix. */
    fun overrideStubText(m: KotlinSymbol, isVar: Boolean = false): String {
        val header = overrideHeader(m, isVar)
        val todo = "TODO(\"Not yet implemented\")"
        return when {
            m.kind == SymbolKind.METHOD -> "$header {\n    $todo\n}"
            isVar -> "$header\n    get() = $todo\n    set(value) {}"
            else -> "$header\n    get() = $todo"
        }
    }

    /**
     * An `override fun/val …` stub for an inherited member, body `TODO(...)`, with the caret selecting the TODO.
     * [indent] is the member line's leading whitespace, prepended to the stub's continuation lines so a nested
     * member's body and closing brace align to its column (the raw stub is indent-relative, and the editor
     * inserts completion text verbatim without re-indenting). [leadingDelete] is the span of any
     * `override`/`fun`/`val` + modifiers the user already typed before the name — supplied so accepting after
     * `override fun onCr|` REPLACES that text instead of inserting a second `override fun` beside it.
     */
    fun overrideItem(
        m: KotlinSymbol, indent: String = "", leadingDelete: TextRange? = null, isVar: Boolean = false,
    ): CompletionItem {
        val header = overrideHeader(m, isVar)
        val todo = "TODO(\"Not yet implemented\")"
        // Re-indent the stub's continuation lines to the member's column (the same way the implement-members
        // quick-fix does), since the editor inserts completion text verbatim without re-indenting.
        val insert = overrideStubText(m, isVar).replace("\n", "\n$indent")
        val sel = insert.indexOf(todo)
        return CompletionItem(
            // As IntelliJ shows it (`OverrideKeywordHandler`'s PlaceholderBodyRenderer): a function carries a
            // `{...}` placeholder body.
            label = if (m.kind == SymbolKind.METHOD) "$header {...}" else header,
            insertText = insert,
            kind = if (m.kind == SymbolKind.METHOD) CompletionItemKind.METHOD else CompletionItemKind.FIELD,
            detail = "override",
            sortPriority = -2,
            symbol = m,
            additionalEdits = leadingDelete?.let { listOf(TextEdit(it, "")) } ?: emptyList(),
            caret = if (sel >= 0) CaretAction.Select(sel, todo.length) else CaretAction.AtEnd,
        )
    }

    /** An `override val name: Type` stub for a primary-constructor parameter overriding an inherited open
     *  property. [overrideAlreadyTyped] drops the leading `override ` when the user has already typed it (so
     *  accepting after `class Foo(override |)` inserts `val name: Type`, not a duplicate keyword). A supertype
     *  `var` is overridden by a `var` ([isVar]): a `val` cannot override it. */
    fun ctorOverrideParam(m: KotlinSymbol, overrideAlreadyTyped: Boolean, isVar: Boolean = false): CompletionItem {
        val ret = (m.type as? KotlinType)?.toString()?.takeIf { it.isNotBlank() && it != "Unit" }
        val body = (if (isVar) "var " else "val ") + m.name + (ret?.let { ": $it" } ?: "")
        val header = "override $body"
        return CompletionItem(
            label = header,
            insertText = if (overrideAlreadyTyped) body else header,
            kind = CompletionItemKind.FIELD,
            detail = "override",
            sortPriority = -2,
            symbol = m,
            caret = CaretAction.AtEnd,
        )
    }

    /** A named-argument label. [bareName] inserts only the parameter name (the caret is on an already-named
     *  argument, so ` = ` is present and must not be duplicated); otherwise it inserts `name = `. */
    fun namedArgItem(p: ParamInfo, bareName: Boolean = false): CompletionItem = CompletionItem(
        label = "${p.name} =",
        insertText = if (bareName) p.name else "${p.name} = ",
        kind = CompletionItemKind.PARAMETER,
        detail = p.type?.let { typeLabel(it) },
        sortPriority = -1,
    )

    /** A named argument with its value already written (`flag = true`, `p = null`, `size = size`). */
    fun namedArgValueItem(p: ParamInfo, value: String): CompletionItem = CompletionItem(
        label = "${p.name} = $value",
        insertText = "${p.name} = $value",
        kind = CompletionItemKind.PARAMETER,
        detail = p.type?.let { typeLabel(it) },
        sortPriority = -1,
    )

    /** Ranking/sort weight by symbol kind: locals and parameters first, then members, then library types. */
    fun proximity(kind: SymbolKind): Int = when (kind) {
        SymbolKind.LOCAL_VARIABLE, SymbolKind.PARAMETER -> 0
        SymbolKind.FIELD, SymbolKind.METHOD -> 1
        SymbolKind.CLASS, SymbolKind.INTERFACE, SymbolKind.ENUM -> 3
        else -> 2
    }

    /** The callee's LAST value parameter when it is a (non-vararg) function type — the slot a trailing lambda
     *  fills (`Column`'s `@Composable () -> Unit` content, `forEach`'s `(T) -> Unit`). Null otherwise, so only
     *  genuinely lambda-taking calls get the `{ }` insert. */
    /**
     * The trailing-lambda form of a call item, offered beside the plain call as IntelliJ's Kotlin completion
     * does: for a function whose last parameter is a function type and whose other parameters all have
     * defaults (`forEach`, `remember`, `application(exitProcessOnExit = true, content)`), a second item labelled
     * `name {...}` inserts `name { | }`, the caret between the braces. The plain item stays the parenthesized
     * call (`name(|)`). Null when the call can't be written as a bare trailing lambda: a required parameter
     * precedes the lambda (or whether one does isn't known), the last parameter is a vararg, or the position
     * doesn't take a call ([toItem]'s flags), or the call syntax is already there.
     */
    fun trailingLambdaVariant(
        s: KotlinSymbol,
        plain: CompletionItem,
        followingChar: Char? = null,
        infix: Boolean = false,
        callableRef: Boolean = false,
        bareCallable: Boolean = false,
    ): CompletionItem? {
        if (s.kind != SymbolKind.METHOD || infix || callableRef || bareCallable) return null
        if (followingChar == '(' || followingChar == '{') return null
        trailingLambdaParam(s) ?: return null
        val leading = s.paramTypes.size - 1
        if (leading > 0 && (s.paramHasDefault.size != s.paramTypes.size || !s.paramHasDefault.take(leading).all { it })) {
            return null
        }
        return plain.copy(
            label = "${s.name} {...} " + paramListOf(s.signature),
            insertText = "${s.name} {  }",
            caret = CaretAction.At(s.name.length + 3), // `name { | }`
        )
    }

    private fun trailingLambdaParam(s: KotlinSymbol): KotlinType? {
        if (s.paramTypes.isEmpty()) return null
        if (s.varargParamIndex >= 0 && s.varargParamIndex == s.paramTypes.lastIndex) return null // last is vararg, not a lambda
        val last = s.paramTypes.last() as? KotlinType ?: return null
        return last.takeIf { TypeRendering.isFunctionType(it.qualifiedName) }
    }

    /**
     * Extract the parameter list `(message: String)` from a `(message: String): Unit` signature, with every
     * parameter type in Kotlin terms. A Java method's signature is decoded from bytecode with Java's names
     * (`(index: int, items: String[])`), which a label must not show and an override stub must not write:
     * `override fun test(value: int)` does not compile.
     */
    private fun paramListOf(sig: String?, varargIndex: Int = -1): String {
        if (sig.isNullOrEmpty()) return "()"
        val i = sig.lastIndexOf("): ")
        val list = when {
            i >= 0 -> sig.substring(0, i + 1)
            sig.startsWith("(") -> sig // a constructor's "(params)" with no return
            else -> "()"
        }
        if (!list.startsWith("(") || !list.endsWith(")")) return list
        if (varargIndex < 0 && isKotlinParamList(list)) return list
        val parts = splitParams(list.substring(1, list.length - 1))
        // A `vararg` parameter is rendered with its ELEMENT type (the source model keeps the declared text; the
        // `@Metadata` decode reads `varargElementType`; a Java `String[]` loses its `[]` here), so the keyword is
        // the only thing missing, and without it the stub takes an `Int` where the supertype takes `vararg Int`,
        // which overrides nothing.
        return parts.mapIndexed { idx, part ->
            val vararg = idx == varargIndex
            val kotlin = kotlinParam(part, vararg)
            if (!vararg) kotlin else kotlin.takeWhile { it.isWhitespace() } + "vararg " + kotlin.trimStart()
        }.joinToString(",", prefix = "(", postfix = ")")
    }

    /**
     * Whether [list], a parenthesized parameter list, already reads as [paramListOf] would write it: every
     * parameter is `name: Type` with one space after the colon and no Java type name or `[]` array. True of
     * nearly every Kotlin callable, and it saves taking the list apart for each completion row.
     */
    private fun isKotlinParamList(list: String): Boolean {
        val end = list.length - 1
        var depth = 0
        var typeStart = -1
        for (i in 1..end) {
            val c = list[i]
            if (i == end || (c == ',' && depth == 0)) {
                if (typeStart >= 0) {
                    if (i == typeStart || list[typeStart].isWhitespace() || list[i - 1].isWhitespace()) return false
                    for (name in JAVA_TYPE_NAMES) {
                        if (i - typeStart == name.length && list.startsWith(name, typeStart)) return false
                    }
                }
                typeStart = -1
                continue
            }
            when (c) {
                '[' -> return false
                '<', '(' -> depth++
                '>' -> if (depth > 0 && list[i - 1] != '-') depth--
                ')' -> if (depth > 0) depth--
                ':' -> if (typeStart < 0) {
                    if (list[i + 1] != ' ') return false
                    typeStart = i + 2
                }
            }
        }
        return true
    }

    /** `name: Type` with Type in Kotlin's spelling; [vararg] drops the one array level the keyword stands for. */
    private fun kotlinParam(part: String, vararg: Boolean): String {
        val colon = part.indexOf(':')
        if (colon < 0) return part
        val type = part.substring(colon + 1).trim()
        val element = if (vararg && type.endsWith("[]")) type.removeSuffix("[]").trim() else type
        return part.substring(0, colon + 1) + " " + javaTypeTextToKotlin(element)
    }

    /**
     * A Java type as Kotlin writes it: `int` -> `Int`, `Object` -> `Any`, `int[]` -> `IntArray`, `String[][]` ->
     * `Array<Array<String>>`. Kotlin type text passes through unchanged (it never has `[]` or a lowercase
     * primitive name).
     */
    internal fun javaTypeTextToKotlin(type: String): String {
        if (type.endsWith("[]")) {
            val element = type.removeSuffix("[]").trim()
            if (!element.endsWith("[]")) JAVA_PRIMITIVE_ARRAYS[element]?.let { return it }
            return "Array<${javaTypeTextToKotlin(element)}>"
        }
        return JAVA_TO_KOTLIN_NAMES[type] ?: type
    }

    private val JAVA_TO_KOTLIN_NAMES = mapOf(
        "int" to "Int", "long" to "Long", "short" to "Short", "byte" to "Byte", "boolean" to "Boolean",
        "char" to "Char", "float" to "Float", "double" to "Double", "void" to "Unit", "Object" to "Any",
    )

    private val JAVA_TYPE_NAMES = JAVA_TO_KOTLIN_NAMES.keys.toTypedArray()

    private val JAVA_PRIMITIVE_ARRAYS = mapOf(
        "int" to "IntArray", "long" to "LongArray", "short" to "ShortArray", "byte" to "ByteArray",
        "boolean" to "BooleanArray", "char" to "CharArray", "float" to "FloatArray", "double" to "DoubleArray",
    )

    /** Split a rendered parameter list on the commas that SEPARATE parameters, so a comma nested in a generic
     *  argument list or a function type stays put (`a: Map<String, Int>, b: (Int, Int) -> Unit` is two
     *  parameters, not four). The `>` of an `->` arrow is not a closing bracket. */
    private fun splitParams(params: String): List<String> {
        if (params.isBlank()) return emptyList()
        val out = ArrayList<String>(4)
        var depth = 0
        var start = 0
        params.forEachIndexed { i, c ->
            when (c) {
                '<', '(', '[' -> depth++
                '>' -> if (depth > 0 && params.getOrNull(i - 1) != '-') depth--
                ')', ']' -> if (depth > 0) depth--
                ',' -> if (depth == 0) { out += params.substring(start, i); start = i + 1 }
            }
        }
        out += params.substring(start)
        return out
    }

    /** A short type label for the popup: `List<String>?`, `Greeter`, … (simple name + args + nullability). */
    private fun typeLabel(type: TypeRef): String =
        (type as? KotlinType)?.toString() ?: type.qualifiedName.substringAfterLast('.')

    private fun itemKind(kind: SymbolKind): CompletionItemKind = when (kind) {
        SymbolKind.METHOD -> CompletionItemKind.METHOD
        SymbolKind.CONSTRUCTOR -> CompletionItemKind.CONSTRUCTOR
        SymbolKind.FIELD -> CompletionItemKind.FIELD
        SymbolKind.LOCAL_VARIABLE -> CompletionItemKind.VARIABLE
        SymbolKind.PARAMETER -> CompletionItemKind.PARAMETER
        SymbolKind.CLASS -> CompletionItemKind.CLASS
        SymbolKind.INTERFACE -> CompletionItemKind.INTERFACE
        SymbolKind.ENUM -> CompletionItemKind.ENUM
        SymbolKind.ENUM_CONSTANT -> CompletionItemKind.ENUM_CONSTANT
        SymbolKind.ANNOTATION_TYPE -> CompletionItemKind.ANNOTATION_TYPE
        SymbolKind.RECORD -> CompletionItemKind.RECORD
        SymbolKind.PACKAGE -> CompletionItemKind.PACKAGE
        SymbolKind.TYPE_PARAMETER -> CompletionItemKind.TYPE_PARAMETER
    }
}
