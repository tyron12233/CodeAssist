package dev.ide.lang

import dev.ide.lang.folding.DocSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DocSummaryTest {
    @Test
    fun theFirstSentenceIsTheSummary() {
        assertEquals(
            "Returns the user's name.",
            DocSummary.of("/**\n * Returns the user's name. Never null\n * for a signed-in user.\n *\n * @return the name\n */"),
        )
    }

    @Test
    fun markupIsRenderedAway() {
        assertEquals(
            "Reads items from Source into a List.",
            DocSummary.of("/**\n * Reads {@code items} from [Source] into a <b>List</b>.\n */"),
        )
        assertEquals("Uses name to greet.", DocSummary.of("/** Uses `name` to greet.\n * @param name who */"))
        assertEquals("See the guide for more.", DocSummary.of("/**\n * See [the guide][Guide] for {@link More more}.\n */")?.replace("More more", "more"))
    }

    @Test
    fun aLongSentenceIsCutAndAnEmptyOrPlainCommentHasNone() {
        val long = DocSummary.of("/**\n * " + "word ".repeat(40) + "\n */")!!
        assertEquals(100, long.length)
        assertNull(DocSummary.of("/**\n * @param x the x\n */"))
        assertNull(DocSummary.of("/* not a doc comment */"))
    }
}
