package dev.ide.lang.kotlin.symbols

/**
 * Renders a Kotlin type for display from a classifier FQN + already-rendered argument strings. A
 * `kotlin.FunctionN` shows as `(P1, P2) -> R` (and `suspend (…) -> R`), not `Function2<…>`, matching how
 * Kotlin source spells function types. Everything else is `SimpleName<args>` with `?` for nullability; a
 * type-parameter reference renders as its bare name (`T`).
 */
object TypeRendering {

    fun isFunctionType(fqn: String): Boolean {
        return isNumbered(fqn, "Function", fqn.lastIndexOf('.') + 1) || isSuspendFunctionType(fqn) || reflectFunctionArity(fqn) != null
    }

    /** Whether [fqn] reads, from [start] on, [name] and then only digits. Asked of every parameter of every
     *  completion candidate, so it takes no substring. */
    private fun isNumbered(fqn: String, name: String, start: Int = 0): Boolean {
        val digits = start + name.length
        if (digits >= fqn.length || !fqn.startsWith(name, start)) return false
        for (i in digits until fqn.length) if (fqn[i] !in '0'..'9') return false
        return true
    }

    /** The arity of `kotlin.reflect.KFunctionN` / `KSuspendFunctionN`, the type of a function reference (`::foo`),
     *  which is a function type with `FunctionN`'s argument layout; null for anything else. */
    fun reflectFunctionArity(fqn: String): Int? {
        if (!fqn.startsWith("kotlin.reflect.K")) return null
        val tail = fqn.removePrefix("kotlin.reflect.")
        return when {
            tail.startsWith("KSuspendFunction") -> tail.removePrefix("KSuspendFunction").toIntOrNull()
            tail.startsWith("KFunction") -> tail.removePrefix("KFunction").toIntOrNull()
            else -> null
        }
    }

    /** A `suspend (…) -> R` function type, spelled `kotlin.SuspendFunctionN` (the source path produces this
     *  FQN; the binary/metadata path decodes a suspend type as a continuation-expanded plain `FunctionN`, so a
     *  non-match here is NOT proof of non-suspend for a binary callee). Used by the suspend calling-convention
     *  check to recognize a suspend lambda slot. */
    fun isSuspendFunctionType(fqn: String): Boolean {
        return isNumbered(fqn, "SuspendFunction", fqn.lastIndexOf('.') + 1) || isNumbered(fqn, "kotlin.reflect.KSuspendFunction")
    }

    /** Whether [simpleName] is the synthetic key a local/anonymous type is registered under (a `$L<ordinal>`
     *  last segment) — an internal id, never a user-facing name. */
    fun isSyntheticLocalName(simpleName: String): Boolean =
        simpleName.length > 2 && simpleName.startsWith("\$L") && simpleName.drop(2).all { it.isDigit() }

    fun render(
        fqn: String,
        args: List<String>,
        nullable: Boolean,
        isTypeParameter: Boolean = false,
        isExtensionFunctionType: Boolean = false,
    ): String {
        if (isTypeParameter) return fqn + if (nullable) "?" else ""
        // A synthetic local/anonymous type key ([SourceIndexBuilder.localTypeFqn] appends a `$L<ordinal>` last
        // segment) must never leak into display. Without the resolution context to recover a real name this is
        // the safe fallback; the context-aware path ([KotlinType.toString] → [KotlinTypeContext.
        // localTypeDisplayName]) refines it to a local class's real name or `<anonymous : Super>`.
        if (isSyntheticLocalName(fqn.substringAfterLast('.'))) return "<anonymous>" + if (nullable) "?" else ""
        val core = when {
            isFunctionType(fqn) && args.isNotEmpty() -> {
                val suspend = fqn.substringAfterLast('.').startsWith("SuspendFunction")
                val ret = args.last()
                // Receiver function type `T.() -> R`: first arg is the receiver, the rest are value params.
                val arrow = if (isExtensionFunctionType && args.size >= 2) {
                    "${args.first()}.(${args.subList(1, args.size - 1).joinToString(", ")}) -> $ret"
                } else {
                    "(${args.dropLast(1).joinToString(", ")}) -> $ret"
                }
                if (suspend) "suspend $arrow" else arrow
            }

            args.isEmpty() -> fqn.substringAfterLast('.')
            else -> "${fqn.substringAfterLast('.')}<${args.joinToString(", ")}>"
        }
        return when {
            !nullable -> core
            isFunctionType(fqn) && args.isNotEmpty() -> "($core)?" // function types need parens before `?`
            else -> "$core?"
        }
    }
}
