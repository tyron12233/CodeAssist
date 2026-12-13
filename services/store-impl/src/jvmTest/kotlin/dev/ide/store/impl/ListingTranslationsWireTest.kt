package dev.ide.store.impl

import dev.ide.platform.JsonReader
import dev.ide.store.ListingText
import dev.ide.store.StoreSubmissionRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The owner's translations on the wire: what a version sends in `listing_patch.translations` (a CHECK refuses
 * anything else, after the archive uploaded), what a feed item carries, and what the moderation queue reads.
 */
class ListingTranslationsWireTest {

    private fun request(
        itemSlug: String? = "my-app-ab12",
        editsListing: Boolean = true,
        translations: Map<String, ListingText>? = null,
    ) = StoreSubmissionRequest(
        itemSlug = itemSlug, title = "My App", summary = "Does one thing", description = "Long",
        category = "utilities", tags = listOf("kotlin"), editsListing = editsListing, translations = translations,
    )

    @Test
    fun anUpdateSendsTheCompleteSetCleanedOfWhatTheServerWouldRefuse() {
        val json = SupabaseSubmissionService.listingPatchJson(
            request(
                translations = mapOf(
                    "es" to ListingText(title = " Mi App ", summary = "", description = null),
                    "xx" to ListingText(title = "unknown language"),
                    "ja" to ListingText(),
                ),
            ),
        )!!
        val t = JsonReader.obj(JsonReader.parseOrNull(json))!!["translations"]
        assertEquals(mapOf("es" to mapOf("title" to "Mi App")), t)
    }

    @Test
    fun anUpdateThatRemovesEveryTranslationSaysSo() {
        val json = SupabaseSubmissionService.listingPatchJson(request(translations = emptyMap()))!!
        assertTrue("\"translations\":{}" in json, json)
    }

    @Test
    fun anUpdateFromAFormThatNeverLoadedThemLeavesThemAlone() {
        val json = SupabaseSubmissionService.listingPatchJson(request(translations = null))!!
        assertTrue("translations" !in json, json)
        // Not editing the listing at all: no patch, translations or not.
        assertNull(SupabaseSubmissionService.listingPatchJson(request(editsListing = false, translations = mapOf("es" to ListingText("Hola")))))
    }

    @Test
    fun aNewListingCarriesItsTranslationsAloneOnItsFirstVersion() {
        val json = SupabaseSubmissionService.listingPatchJson(
            request(itemSlug = null, editsListing = false, translations = mapOf("pt-BR" to ListingText(summary = "Faz uma coisa"))),
        )
        assertEquals("""{"translations":{"pt-BR":{"summary":"Faz uma coisa"}}}""", json)
        assertNull(SupabaseSubmissionService.listingPatchJson(request(itemSlug = null, editsListing = false, translations = emptyMap())))
    }

    @Test
    fun aFeedItemCarriesItsTranslationsPreviews() {
        val item = SupabaseStoreSource.parseItem(
            JsonReader.parseOrNull(
                """{"id":"app","title":"App","summary":"S","translations":{"es":{"title":"Aplicación","hasDescription":true},"de":{}}}""",
            ),
        )!!
        assertEquals(setOf("es"), item.translations.keys, "an entry with nothing in it is dropped")
        assertEquals("Aplicación", item.translations.getValue("es").title)
        assertTrue(item.translations.getValue("es").hasDescription)
        assertTrue(SupabaseStoreSource.parseItem(JsonReader.parseOrNull("""{"id":"b","title":"B"}"""))!!.translations.isEmpty())
    }

    @Test
    fun theOwnersCurrentTranslationsAreReadForAnUpdate() {
        val parsed = SupabaseSubmissionService.parseTranslations(
            JsonReader.parseOrNull("""[{"lang":"es","title":"Hola","summary":null,"description":"Desc"},{"lang":"ja"}]"""),
        )
        assertEquals(mapOf("es" to ListingText("Hola", null, "Desc")), parsed)
    }
}
