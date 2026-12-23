package dev.ide.core.services

/**
 * A fixed code for why a Compose preview could not be interpreted, for analytics. The reasons themselves can't be
 * sent: [ComposePreviewService] phrases them for the panel and quotes the user's source in them. The codes follow
 * those phrasings, so a new reason added there belongs here too ([PreviewRefusalCategoryTest] holds each one).
 */
object PreviewRefusalCategory {

    /** The category of [reasons] (a preview's diagnostics): the most fundamental one present, in this order. */
    fun of(reasons: List<String>): String {
        fun any(p: (String) -> Boolean) = reasons.any(p)
        return when {
            reasons.isEmpty() -> UNKNOWN
            any { it.startsWith("the file has syntax errors") } -> SYNTAX
            any { it.startsWith("Preparing preview") } -> INDEXING
            any { it.startsWith("the file has errors") } -> ERRORS
            any { it.startsWith("no module owns") || it.startsWith("not a Kotlin file") } -> NO_MODULE
            any { it.startsWith("analysis failed") || it.startsWith("Couldn't analyze") } -> ANALYSIS_FAILED
            any { "is called but wasn't lowered" in it } -> MISSING_CALLEE
            any { "not found as a @Composable" in it } -> NOT_FOUND
            any { "lowered with no diagnostics" in it } -> RENDER_GAP
            any { it.startsWith("no reason reported") } -> UNKNOWN
            // Everything else is a lowering diagnostic: a construct or call the interpreter can't take yet.
            else -> UNSUPPORTED
        }
    }

    /**
     * The kind of code an [UNSUPPORTED] preview stopped at, from the first lowering diagnostic in [reasons], or null
     * for any other category. Only these fixed codes: a diagnostic names the user's own functions and files.
     */
    fun detail(reasons: List<String>): String? {
        if (of(reasons) != UNSUPPORTED) return null
        val reason = reasons.first().let { if (it.startsWith("in ")) it.substringAfter(": ") else it }
        fun starts(vararg prefixes: String) = prefixes.any { reason.startsWith(it) }
        return when {
            starts("unresolved/ambiguous call") -> if ("candidates=0" in reason) "call_unresolved" else "call_ambiguous"
            starts("unresolved name") -> "name"
            starts("unresolved property") -> "property"
            starts("unresolved infix", "infix ") -> "infix"
            starts("not enough information") -> "inference"
            starts("no value passed", "Cannot find a parameter") -> "arguments"
            starts("callable reference", "class literal") -> "reference"
            starts("property delegate") -> "delegate"
            starts("super ", "`super`", "`this`") -> "receiver"
            starts("indexed ", "no `get`", "no `set`") -> "index"
            starts("no `", "operator ", "unary ", "range over", "augmented", "increment") -> "operator"
            starts("object literal", "anonymous object") -> "object"
            starts("lowering failed") -> "crash"
            // An expression the lowering has no case for is reported by its own syntax class.
            starts("Kt") -> "expression"
            else -> "other"
        }
    }

    const val SYNTAX = "syntax"
    const val INDEXING = "indexing"
    const val ERRORS = "errors"
    const val NO_MODULE = "no_module"
    const val ANALYSIS_FAILED = "analysis_failed"
    const val MISSING_CALLEE = "missing_callee"
    const val NOT_FOUND = "not_found"
    const val RENDER_GAP = "render_gap"
    const val UNSUPPORTED = "unsupported"
    const val UNKNOWN = "unknown"
}
