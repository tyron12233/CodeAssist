package dev.ide.ui.screens

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.intl.Locale
import dev.ide.ui.backend.UiFeedSection
import dev.ide.ui.backend.UiListingText
import dev.ide.ui.backend.UiLocalizedFrom
import dev.ide.ui.backend.UiStoreFeed
import dev.ide.ui.backend.UiStoreItem
import dev.ide.ui.backend.UiTranslation

/**
 * The language a Translate tap asks for: the reader's, as one of the tags the translate function offers.
 *
 * Mapped by hand because platform locales are not the tags the server takes: Android still reports
 * Indonesian as the retired code "in", Filipino as "tl", and Chinese with a region or a script rather than
 * as simplified or traditional. A language the server does not offer falls back to English, which is what
 * most of the store is written in anyway.
 */
internal fun translationTarget(locale: Locale = Locale.current): String {
    val language = when (val l = locale.language.lowercase()) {
        "in" -> "id"
        "tl" -> "fil"
        else -> l
    }
    val region = locale.region.uppercase()
    return when {
        language == "pt" && region == "BR" -> "pt-BR"
        language == "zh" && (locale.script.equals("Hant", ignoreCase = true) || region in setOf("TW", "HK", "MO")) -> "zh-TW"
        language in OFFERED -> language
        else -> "en"
    }
}

/**
 * Whether to offer Translate for [text] at all. A reader whose language is not English gets it on
 * everything, since the store is mostly English. An English reader gets it only on text that does not read
 * as English, so the button is not under every review saying something that cannot help.
 */
internal fun offerTranslation(text: String?, target: String): Boolean {
    if (text.isNullOrBlank()) return false
    return target != "en" || looksNonEnglish(text)
}

/**
 * One piece of text's translation: what was fetched, whether it is on screen, and whether a fetch is
 * running. Kept per piece so flipping back to the original and forward again costs nothing.
 */
@Stable
internal class TranslationState {
    var result by mutableStateOf<UiTranslation?>(null)
    var showing by mutableStateOf(false)
    var busy by mutableStateOf(false)

    /** The translated [field] when it is the one on screen, otherwise null (meaning: show the original). */
    fun shown(field: String): String? = if (showing) result?.fields?.get(field) else null

    /** The tap: show the original again, show what was already fetched, or fetch it with [fetch]. */
    suspend fun toggle(fetch: suspend () -> UiTranslation) {
        if (showing) { showing = false; return }
        if (result?.fields?.isNotEmpty() == true) { showing = true; return }
        busy = true
        val fetched = runCatching { fetch() }.getOrElse { UiTranslation(error = it.message) }
        busy = false
        result = fetched
        showing = fetched.fields.isNotEmpty()
    }

    val error: String? get() = result?.error?.takeIf { !showing }
}

/** Mirrors LANGUAGES in supabase/functions/translate/index.ts. A tag missing here is never asked for. */
private val OFFERED = setOf(
    "en", "es", "pt", "fr", "de", "it", "nl", "pl", "tr", "ru", "uk", "ar", "fa", "ur", "hi", "bn", "ta",
    "id", "ms", "fil", "vi", "th", "zh", "ja", "ko", "sw", "ha", "yo", "am",
)

// ---------------------------------------------------------------------------------------------------------
// The owner's own translations. Shown by default where the reader's language has one; the machine Translate
// toggle is for the listings and languages that have none.
// ---------------------------------------------------------------------------------------------------------

/** The reader's language as the store's translations are tagged. Public for the app shell's feed. */
fun storeReaderLanguage(): String = translationTarget()

/**
 * Which of [available] the reader of [target] should see: the same tag, else the same language with or without
 * a region ("pt-BR" reads "pt", and the other way round). Null when none is close enough.
 */
fun pickListingLanguage(available: Collection<String>, target: String): String? {
    if (available.isEmpty()) return null
    if (target in available) return target
    val base = target.substringBefore('-')
    return available.firstOrNull { it == base } ?: available.sorted().firstOrNull { it.substringBefore('-') == base }
}

/**
 * This listing with its owner's [target]-language title and summary, as a card shows it. The original is kept
 * in [UiStoreItem.localized] so the detail screen can show it again. Unchanged when there is no translation
 * for the reader, or it translates only the description (a card shows none).
 */
fun UiStoreItem.localizedFor(target: String): UiStoreItem {
    if (translations.isEmpty() || localized != null) return this
    val lang = pickListingLanguage(translations.keys, target) ?: return this
    val t = translations[lang] ?: return this
    val title = t.title?.takeIf { it.isNotBlank() }
    val summary = t.summary?.takeIf { it.isNotBlank() }
    if (title == null && summary == null) return this
    return copy(
        title = title ?: this.title,
        summary = summary ?: this.summary,
        // The blurb is the original description's first sentence; a translated summary is the honest stand-in.
        blurb = summary ?: blurb,
        localized = UiLocalizedFrom(lang, this.title, this.summary, blurb),
    )
}

/** This listing as its owner published it, undoing [localizedFor]. */
fun UiStoreItem.asPublished(): UiStoreItem = localized?.let {
    copy(title = it.title, summary = it.summary, blurb = it.blurb, localized = null)
} ?: this

/** [localizedFor] over every listing in the feed. Cheap when nothing in it is translated. */
fun UiStoreFeed.localizedFor(target: String): UiStoreFeed {
    fun List<UiStoreItem>.loc() = map { it.localizedFor(target) }
    if (allItems.none { it.translations.isNotEmpty() }) return this
    return copy(
        sections = sections.map { section ->
            when (section) {
                is UiFeedSection.Featured -> section.copy(items = section.items.loc())
                is UiFeedSection.Shelf -> section.copy(items = section.items.loc())
                is UiFeedSection.Catalogue -> section.copy(items = section.items.loc())
                is UiFeedSection.Personalized -> section.copy(items = section.items.loc())
                is UiFeedSection.Bundled -> section.copy(items = section.items.loc())
                is UiFeedSection.Charts -> section.copy(
                    tabs = section.tabs.map { tab ->
                        tab.copy(entries = tab.entries.map { it.copy(item = it.item.localizedFor(target)) })
                    },
                )
                else -> section
            }
        },
    )
}

/**
 * The listing the detail screen shows: the owner's [lang] text over the published one, field by field, with the
 * full description once it has been fetched ([full]). A field the owner left blank stays the original's.
 */
internal fun UiStoreItem.withOwnerText(lang: String, full: UiListingText?): UiStoreItem {
    val base = asPublished()
    val card = base.translations[lang]
    val title = full?.title?.takeIf { it.isNotBlank() } ?: card?.title?.takeIf { it.isNotBlank() }
    val summary = full?.summary?.takeIf { it.isNotBlank() } ?: card?.summary?.takeIf { it.isNotBlank() }
    val description = full?.description?.takeIf { it.isNotBlank() }
    return base.copy(
        title = title ?: base.title,
        summary = summary ?: base.summary,
        description = description ?: base.description,
        localized = UiLocalizedFrom(lang, base.title, base.summary, base.blurb),
    )
}
