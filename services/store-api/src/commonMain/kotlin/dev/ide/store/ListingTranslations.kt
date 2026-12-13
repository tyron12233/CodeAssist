package dev.ide.store

/**
 * A listing's text in one language, written by its owner. A null field falls back to the listing's own, so a
 * publisher can translate only the title and summary and leave the description in its original language.
 */
data class ListingText(
    val title: String? = null,
    val summary: String? = null,
    val description: String? = null,
) {
    /** Whether every field is blank: such an entry means "no translation in this language". */
    val isEmpty: Boolean get() = title.isNullOrBlank() && summary.isNullOrBlank() && description.isNullOrBlank()
}

/**
 * What a listing in a feed carries for one language: the title and summary a card shows, and whether there is a
 * translated description to fetch ([StoreCatalogSource.listingTranslation]) when the listing is opened. The
 * full description is not in the feed, which already carries every listing's original description.
 */
data class ListingTranslationPreview(
    val title: String? = null,
    val summary: String? = null,
    val hasDescription: Boolean = false,
)

/**
 * The languages a translation may be written in, by the tag the app uses for its UI language. Must match the
 * server's `store_translation_languages()` and the machine translator's list, or a publish is refused.
 */
val LISTING_TRANSLATION_LANGUAGES: List<String> = listOf(
    "en", "es", "pt", "pt-BR", "fr", "de", "it", "nl", "pl", "tr", "ru", "uk", "ar", "fa", "ur", "hi", "bn",
    "ta", "id", "ms", "fil", "vi", "th", "zh", "zh-TW", "ja", "ko", "sw", "ha", "yo", "am",
)
