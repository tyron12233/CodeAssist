package dev.ide.core.services

import kotlin.test.Test
import kotlin.test.assertEquals

/** Each reason [ComposePreviewService] can give maps to its code, and the most fundamental one wins. */
class PreviewRefusalCategoryTest {

    private fun of(vararg reasons: String) = PreviewRefusalCategory.of(reasons.toList())

    @Test
    fun everyReasonTheServiceGivesHasItsCode() {
        assertEquals("syntax", of("the file has syntax errors — fix them to preview"))
        assertEquals("indexing", of("Preparing preview — indexing dependencies…"))
        assertEquals("errors", of("the file has errors — fix them to preview: Type mismatch: \"foo(1)\""))
        assertEquals("no_module", of("no module owns this file"))
        assertEquals("no_module", of("not a Kotlin file"))
        assertEquals("analysis_failed", of("analysis failed: IllegalStateException: boom"))
        assertEquals("missing_callee", of("`Helper` is called but wasn't lowered (its declaration is missing or didn't parse)"))
        assertEquals("not_found", of("`CardPreview` not found as a @Composable (lowered: A/0, B/0)"))
        assertEquals("render_gap", of("`CardPreview` lowered with no diagnostics — it may render; if not, the failure is in the render path"))
        assertEquals("unknown", of("no reason reported (analysis returned nothing)"))
        assertEquals("unknown", of())
        assertEquals("unsupported", of("in Counter: unresolved call `Column` (0 candidates)"))
    }

    @Test
    fun theDetailSaysWhichKindOfCodeWithoutQuotingIt() {
        fun detail(vararg reasons: String) = PreviewRefusalCategory.detail(reasons.toList())
        assertEquals("call_unresolved", detail("in Counter: unresolved/ambiguous call `Secret` (candidates=0) (at A.kt:3:5)"))
        assertEquals("call_ambiguous", detail("in Counter: unresolved/ambiguous call `Secret` (candidates=2, recv=a.B) (at A.kt:3:5)"))
        assertEquals("name", detail("in Counter: unresolved name `secret` (at A.kt:3:5)"))
        assertEquals("index", detail("in Counter: no `get` operator (arity 1) on a.B (at A.kt:3:5)"))
        assertEquals("operator", detail("in Counter: no `plus` on a.B (at A.kt:3:5)"))
        assertEquals("crash", detail("in Counter: lowering failed (NullPointerException): secret"))
        assertEquals("expression", detail("in Counter: KtDoWhileExpression (at A.kt:3:5)"))
        assertEquals("other", detail("in Counter: something new about `secret`"))
        assertEquals(null, detail("the file has errors \u2014 fix them to preview: `secret`"))
        assertEquals(null, detail())
    }

    @Test
    fun theMostFundamentalReasonWins() {
        assertEquals("syntax", of("in Counter: unresolved call `Column`", "the file has syntax errors — fix them to preview"))
        assertEquals("errors", of("in Counter: unresolved call `Column`", "the file has errors — fix them to preview: x"))
    }
}
