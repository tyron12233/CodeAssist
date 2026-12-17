package dev.ide.lang.resolve

/**
 * What can be said about a Room `@Query` string without a database schema: that it is one of the statements
 * Room accepts, that its quotes and parentheses close, and that its `:name` bind variables and the
 * function's parameters match up. The last is what Room's own processor rejects at build time ("Cannot find
 * method parameters for :x", "Unused parameter"), so it is worth knowing while the query is being typed.
 *
 * Language-neutral: the Kotlin and Java backends each find the annotation and the parameter names, and hand
 * the query text here.
 */
object RoomQueries {

    /** A problem at `[start, end)` of the query text. */
    class Problem(val start: Int, val end: Int, val message: String)

    class Result(val problems: List<Problem>, val unusedParameters: List<String>)

    private val STATEMENTS = setOf("SELECT", "INSERT", "UPDATE", "DELETE", "WITH", "REPLACE")

    /** Words worth setting apart when the query is highlighted. */
    val KEYWORDS: Set<String> = STATEMENTS + setOf(
        "FROM", "WHERE", "AND", "OR", "NOT", "IN", "IS", "NULL", "LIKE", "BETWEEN", "ORDER", "BY", "GROUP",
        "HAVING", "LIMIT", "OFFSET", "JOIN", "INNER", "LEFT", "OUTER", "CROSS", "ON", "AS", "SET", "VALUES",
        "INTO", "DISTINCT", "ASC", "DESC", "UNION", "ALL", "EXISTS", "CASE", "WHEN", "THEN", "ELSE", "END",
        "COUNT", "SUM", "AVG", "MIN", "MAX",
    )

    fun check(sql: String, parameters: List<String>): Result {
        val problems = ArrayList<Problem>()
        val used = HashSet<String>()
        var depth = 0
        var i = 0
        var firstWord: IntRange? = null
        while (i < sql.length) {
            val c = sql[i]
            when {
                c == '\'' || c == '"' || c == '`' -> {
                    val close = sql.indexOf(c, i + 1)
                    if (close < 0) {
                        problems += Problem(i, sql.length, "Unclosed $c in query")
                        i = sql.length
                    } else {
                        i = close + 1
                    }
                }
                c == '(' -> { depth++; i++ }
                c == ')' -> {
                    if (depth == 0) problems += Problem(i, i + 1, "Unmatched ')' in query") else depth--
                    i++
                }
                c == ':' && i + 1 < sql.length && isNameStart(sql[i + 1]) -> {
                    var end = i + 1
                    while (end < sql.length && isNamePart(sql[end])) end++
                    val name = sql.substring(i + 1, end)
                    used += name
                    if (name !in parameters) {
                        problems += Problem(i, end, "No parameter named '$name' for bind variable ':$name'")
                    }
                    i = end
                }
                isNameStart(c) -> {
                    var end = i
                    while (end < sql.length && isNamePart(sql[end])) end++
                    if (firstWord == null) firstWord = i until end
                    i = end
                }
                else -> i++
            }
        }
        if (depth > 0) problems += Problem(sql.length, sql.length, "Unclosed '(' in query")
        val first = firstWord
        if (first != null && sql.substring(first.first, first.last + 1).uppercase() !in STATEMENTS) {
            problems += Problem(first.first, first.last + 1, "A Room query starts with SELECT, INSERT, UPDATE or DELETE")
        }
        return Result(problems, parameters.filter { it !in used })
    }

    /** The ranges of [sql] that are keywords, outside quotes: what an editor colours inside the string. */
    fun keywordRanges(sql: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            when {
                c == '\'' || c == '"' || c == '`' -> {
                    val close = sql.indexOf(c, i + 1)
                    i = if (close < 0) sql.length else close + 1
                }
                isNameStart(c) -> {
                    var end = i
                    while (end < sql.length && isNamePart(sql[end])) end++
                    val bound = i > 0 && sql[i - 1] == ':'
                    if (!bound && sql.substring(i, end).uppercase() in KEYWORDS) out += i until end
                    i = end
                }
                else -> i++
            }
        }
        return out
    }

    /** The ranges of [sql] that are `:name` bind variables, outside quotes. */
    fun bindVariableRanges(sql: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        var i = 0
        while (i < sql.length) {
            val c = sql[i]
            when {
                c == '\'' || c == '"' || c == '`' -> {
                    val close = sql.indexOf(c, i + 1)
                    i = if (close < 0) sql.length else close + 1
                }
                c == ':' && i + 1 < sql.length && isNameStart(sql[i + 1]) -> {
                    var end = i + 1
                    while (end < sql.length && isNamePart(sql[end])) end++
                    out += i until end
                    i = end
                }
                else -> i++
            }
        }
        return out
    }

    private fun isNameStart(c: Char) = c.isLetter() || c == '_'
    private fun isNamePart(c: Char) = c.isLetterOrDigit() || c == '_'
}
