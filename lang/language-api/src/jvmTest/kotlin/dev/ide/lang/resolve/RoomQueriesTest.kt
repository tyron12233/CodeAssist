package dev.ide.lang.resolve

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RoomQueriesTest {
    @Test
    fun aQueryWhoseBindVariablesMatchItsParametersIsClean() {
        val r = RoomQueries.check("SELECT * FROM user WHERE id = :id AND name LIKE :name", listOf("id", "name"))
        assertTrue(r.problems.isEmpty())
        assertTrue(r.unusedParameters.isEmpty())
    }

    @Test
    fun aBindVariableWithNoParameterIsPointedAt() {
        val sql = "SELECT * FROM user WHERE id = :userId"
        val r = RoomQueries.check(sql, listOf("id"))
        assertEquals(listOf(":userId"), r.problems.map { sql.substring(it.start, it.end) })
        assertEquals(listOf("id"), r.unusedParameters)
    }

    @Test
    fun quotedTextIsNotReadAsBindVariablesOrParentheses() {
        val r = RoomQueries.check("SELECT * FROM t WHERE a = ':x (' AND b IN (:b)", listOf("b"))
        assertTrue(r.problems.isEmpty(), r.problems.map { it.message }.toString())
    }

    @Test
    fun structureProblemsAreReported() {
        assertEquals(listOf("Unclosed '(' in query"), RoomQueries.check("SELECT (1", emptyList()).problems.map { it.message })
        assertEquals(1, RoomQueries.check("DROP TABLE user", emptyList()).problems.size)
        assertEquals(1, RoomQueries.check("SELECT 'abc", emptyList()).problems.size)
    }

    @Test
    fun keywordsAreFoundOutsideQuotesAndBindVariables() {
        val sql = "select name from user where note = 'from' and id = :limit"
        assertEquals(listOf("select", "from", "where", "and"), RoomQueries.keywordRanges(sql).map { sql.substring(it.first, it.last + 1) })
    }
}
