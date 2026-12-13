package dev.ide.ui.screens

import dev.ide.ui.backend.UiFeedSection
import dev.ide.ui.backend.UiListingText
import dev.ide.ui.backend.UiListingTranslation
import dev.ide.ui.backend.UiStoreFeed
import dev.ide.ui.backend.UiStoreItem
import dev.ide.ui.backend.UiStoreItemKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

/** The owner's translations as a reader sees them: picked by language, shown on cards and the detail screen. */
class OwnerTranslationsTest {

    private val item = UiStoreItem(
        id = "app", kind = UiStoreItemKind.Community, title = "Weather", summary = "Forecasts",
        description = "A long English description.", blurb = "A long English description.", category = "tools",
        translations = mapOf(
            "es" to UiListingTranslation(title = "Tiempo", summary = "Pronósticos", hasDescription = true),
            "pt-BR" to UiListingTranslation(title = "Clima"),
            "ja" to UiListingTranslation(hasDescription = true),
        ),
    )

    @Test
    fun theReadersLanguageIsPickedExactlyThenByBaseLanguage() {
        val tags = item.translations.keys
        assertEquals("es", pickListingLanguage(tags, "es"))
        assertEquals("pt-BR", pickListingLanguage(tags, "pt"), "a Portuguese reader gets the Brazilian text")
        assertEquals("pt", pickListingLanguage(setOf("pt", "pt-BR"), "pt-PT"))
        assertNull(pickListingLanguage(tags, "fr"))
        assertNull(pickListingLanguage(emptySet(), "es"))
    }

    @Test
    fun aCardShowsTheTranslationAndCanBeTurnedBack() {
        val shown = item.localizedFor("es")
        assertEquals("Tiempo" to "Pronósticos", shown.title to shown.summary)
        assertEquals("Pronósticos", shown.blurb, "the translated summary stands in for the English first sentence")
        assertEquals("A long English description.", shown.description, "a card's description is not swapped")
        assertEquals(item, shown.asPublished())
        assertSame(shown, shown.localizedFor("es"), "localizing twice changes nothing")
    }

    @Test
    fun aMissingFieldKeepsTheOriginalAndADescriptionOnlyTranslationLeavesTheCardAlone() {
        val pt = item.localizedFor("pt-BR")
        assertEquals("Clima" to "Forecasts", pt.title to pt.summary)
        assertSame(item, item.localizedFor("ja"))
        assertSame(item, item.localizedFor("fr"))
    }

    @Test
    fun theDetailScreenLayersTheFetchedDescriptionOverTheCard() {
        val beforeFetch = item.localizedFor("es").withOwnerText("es", null)
        assertEquals("Tiempo", beforeFetch.title)
        assertEquals("A long English description.", beforeFetch.description)
        val fetched = item.withOwnerText("es", UiListingText(title = "Tiempo", description = "Una descripción larga."))
        assertEquals("Una descripción larga.", fetched.description)
        assertEquals("Pronósticos", fetched.summary, "a field the fetch lacks comes from the card's preview")
        assertEquals(item, fetched.asPublished().copy(description = item.description))
    }

    @Test
    fun aFeedIsLocalizedOnlyWhereItHasTranslations() {
        val plain = item.copy(id = "plain", translations = emptyMap())
        val feed = UiStoreFeed(sections = listOf(UiFeedSection.Shelf("s", "Shelf", items = listOf(item, plain))))
        val shown = (feed.localizedFor("es").sections.single() as UiFeedSection.Shelf).items
        assertEquals(listOf("Tiempo", "Weather"), shown.map { it.title })
        val untranslated = UiStoreFeed(sections = listOf(UiFeedSection.Shelf("s", "Shelf", items = listOf(plain))))
        assertSame(untranslated, untranslated.localizedFor("es"))
    }

    @Test
    fun aReviewerSeesWhatAnUpdateAddsChangesAndRemoves() {
        val current = mapOf(
            "es" to UiListingText(title = "Tiempo", summary = "Pronósticos"),
            "fr" to UiListingText(title = "Météo"),
            "de" to UiListingText(title = "Wetter"),
            "ja" to UiListingText(title = "天気"),
        )
        val proposed = mapOf(
            "es" to UiListingText(title = "Tiempo ", summary = "Pronósticos del tiempo"),
            "ja" to UiListingText(title = "天気", summary = " "),
            "ko" to UiListingText(title = "날씨"),
            "de" to UiListingText(title = "  "),
        )
        val c = translationChanges(proposed, current)
        assertEquals(listOf("ko"), c.added.map { it.first })
        assertEquals(listOf("es"), c.changed.map { it.first }, "a trailing space is no change, a new summary is")
        assertEquals(listOf("fr", "de").sortedBy { LISTING_LANGUAGE_NAMES.keys.indexOf(it) }, c.removed, "missing or all-blank means removed")
        assertEquals(listOf("ja"), c.unchanged, "a blank field equals an absent one")

        assertEquals(true, translationChanges(current, current).isEmpty, "an approved version reads as no change")
        assertEquals(current.keys.sortedBy { LISTING_LANGUAGE_NAMES.keys.indexOf(it) }, translationChanges(emptyMap(), current).removed)
        assertEquals(true, translationChanges(emptyMap(), emptyMap()).isEmpty)
    }
}
