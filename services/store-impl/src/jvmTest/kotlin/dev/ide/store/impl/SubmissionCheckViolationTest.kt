package dev.ide.store.impl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A listing column's check constraint reached a user verbatim ("new row for relation \"store_items\" violates
 * check constraint \"store_items_summary_check\""). The form now enforces the limits; this is the backstop for
 * a client that does not.
 */
class SubmissionCheckViolationTest {

    @Test
    fun theSummaryLimitIsSaidAsASentence() {
        val raw = "new row for relation \"store_items\" violates check constraint \"store_items_summary_check\""
        assertEquals("The summary must be between 1 and 160 characters", SupabaseSubmissionService.checkViolation(raw))
    }

    @Test
    fun aListingPatchThatIsTooLongNamesEveryLimit() {
        val raw = "new row for relation \"store_item_versions\" violates check constraint \"store_versions_listing_patch_shape\""
        val said = SupabaseSubmissionService.checkViolation(raw)!!
        listOf("70", "160", "8000").forEach { assert(it in said) { said } }
    }

    @Test
    fun otherMessagesPassThrough() {
        assertNull(SupabaseSubmissionService.checkViolation("store: already has 3 submissions under review"))
        assertNull(SupabaseSubmissionService.checkViolation("violates check constraint \"something_else\""))
    }
}
