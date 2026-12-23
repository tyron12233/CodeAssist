package dev.ide.core.settings

/**
 * App-global IDE preferences — appearance, editor, completion, and analysis *behaviour*. Persisted as flat
 * key/value pairs in the preferences store (`prefs.properties`, shared with the onboarding/analytics flags).
 *
 * Deliberately **app-global**: these are the same for every project the user opens, like IntelliJ's IDE
 * settings. Per-project, project-shaped settings — the inspection profile (which checks are on + their
 * severities), the dependency conflict policy, and the custom repository list — are NOT here; they live with
 * the project in `IdeServices` (under `.platform/`) so different projects can differ.
 *
 * Every default mirrors the value the code used before settings existed (the hardcoded `110ms` completion
 * debounce, the `200`-item completion cap, the `300ms` reparse delay, dark + violet, …), so an absent or
 * partial prefs file behaves exactly like the old build.
 */
data class IdeSettings(
    // ---- appearance ----
    /** [THEME_LIGHT], [THEME_DARK], or [THEME_SYSTEM] (follow the OS). */
    val themeMode: String = THEME_DARK,
    /** The interface language as a BCP 47 tag from [LANGUAGES], or [LANGUAGE_SYSTEM] to follow the device. */
    val language: String = LANGUAGE_SYSTEM,
    /** [ACCENT_LIME] (the default), [ACCENT_VIOLET], [ACCENT_TEAL], [ACCENT_ORANGE], [ACCENT_PUMPKIN], [ACCENT_AURORA], or [ACCENT_CUSTOM]. */
    val accent: String = ACCENT_LIME,
    /** Seed for [ACCENT_CUSTOM] — an `0xAARRGGBB` ARGB long. Ignored unless [accent] is custom. */
    val accentColor: Long = 0xFF8B5CF6L,
    /** Keep tool window header actions visible at all times (off = only while a tool window is hovered or
     *  active, IntelliJ-style). Pointer hosts only; touch always shows them. */
    val alwaysShowToolWindowActions: Boolean = false,
    /** Show the tool window stripe along the right edge of a wide window (it can also be hidden from its own
     *  context menu; the top bar then carries the primary right tool window's toggle). */
    val rightToolWindowBar: Boolean = true,
    /** Open a program's Run terminal full screen, as on a phone, instead of docking it beside the editor on a
     *  wide window (a tablet, a phone in landscape, the desktop). */
    val runFullScreen: Boolean = false,
    /** Date-windowed seasonal touches (Halloween's bats, winter snow, the Home cards). Each season turns itself off when it
     *  ends; this is the one switch for someone who wants none of them. */
    val seasonalTouches: Boolean = true,

    // ---- editor ----
    /** Code-font zoom, 1.0 = the theme's default size (also driven live by pinch / Ctrl-+ / Ctrl--). */
    val editorFontScale: Float = 1f,
    /** [CODE_FONT_JETBRAINS] (the bundled JetBrains Mono) or [CODE_FONT_MONOSPACE] (the system monospace). */
    val codeFont: String = CODE_FONT_JETBRAINS,
    /** Render programming ligatures (`->`, `!=`, `>=`, …) when the code font provides them (JetBrains Mono
     *  does). On by default — `true` leaves the font's defaults (ligatures show); `false` disables them. */
    val fontLigatures: Boolean = true,
    val inlayHints: Boolean = true,
    /** Fold each multi-line doc comment to one line holding its first sentence, folded to begin with. */
    val renderedDocComments: Boolean = false,
    /** Show how often each type and function is used, after its declaration (a project-wide search each). */
    val usageCounts: Boolean = false,
    val semanticHighlighting: Boolean = true,
    val codeFolding: Boolean = true,
    /** Soft-wrap long lines at the viewport edge (off = one row per line + horizontal scroll). */
    val wordWrap: Boolean = false,
    /** Indent wrapped continuation rows to the line's own indent (IntelliJ-style); only when [wordWrap]. */
    val wrapIndent: Boolean = true,
    /** After a paste, import the pasted names that do not resolve and have exactly one candidate. */
    val importOnPaste: Boolean = true,
    /** Draw a thin line above each function and constructor (IntelliJ's method separators). */
    val methodSeparators: Boolean = false,
    /** Draggable bar along the editor's bottom edge while a line runs past the view; none when [wordWrap]. */
    val horizontalScrollbar: Boolean = true,
    /** The line-number gutter scrolls sideways with the code instead of staying pinned at the left edge. */
    val scrollGutter: Boolean = false,
    /** [CARET_LINE] (the default), [CARET_BLOCK], [CARET_UNDERLINE], or [CARET_CANDLE]. */
    val caretStyle: String = CARET_LINE,
    /** Free (two-axis) touch scrolling: a single drag pans both axes at once (off = orientation-locked). */
    val twoAxisScroll: Boolean = true,
    /** Two-finger pinch zooms the code font (Ctrl-+/-/0 always works regardless). */
    val pinchZoom: Boolean = true,
    /** While typing in the editor on a phone, volume up / down move the caret left / right instead of the volume. */
    val volumeKeysMoveCaret: Boolean = false,
    /** Show who last changed the caret's line (author, when, commit summary) faded after its end. */
    val inlineBlame: Boolean = true,
    /** Allow the soft keyboard's autocorrect / suggestions / auto-space. **On by default** — a normal
     *  keyboard. Turning it OFF marks the field as raw code (a `visible-password` input type) so a typed `.`
     *  doesn't get an auto-inserted space and identifiers aren't "corrected", at the cost of the suggestion
     *  strip (and a password-style keyboard on some IMEs). */
    val softKeyboardSuggestions: Boolean = true,
    /** The coding-symbol bar that sits on the soft keyboard while typing, on the phone and the wide layout alike. */
    val symbolBar: Boolean = true,

    // ---- completion ----
    /** Pop the completion list up automatically while typing; off = only on explicit trigger (Ctrl-Space). */
    val completionAutoPopup: Boolean = true,
    /** Enter (as well as Tab) accepts the highlighted completion; off = Enter always starts a new line. **On by default**, like IntelliJ. */
    val completionEnterAccepts: Boolean = true,
    /** Debounce after a keystroke before the auto-popup requests completion. */
    val completionDelayMs: Int = 110,
    /** Hard ceiling on the number of completions shown after ranking. */
    val completionMaxItems: Int = 200,
    /** Offer postfix templates (`.val`, `.if`, `.notnull`, …) in completion. */
    val postfixTemplates: Boolean = true,
    /** Offer plain words already in the buffer (hippie/word completion) as a fallback. */
    val wordCompletion: Boolean = true,

    // ---- analysis ----
    /** Run diagnostics as you type. Off = the editor never auto-analyzes (errors only surface on build). */
    val analyzeOnTheFly: Boolean = true,
    /** Quiet period after the last edit before the highlighting daemon runs its passes. */
    val reparseDelayMs: Int = 300,
    /** Diagnostic-only: write per-pass and per-stage editor timings to the log (View logs), for finding what
     *  makes a specific file slow. Off by default; equivalent to `-Dide.editor.perf=true` on desktop. */
    val analysisPerfLogging: Boolean = false,

    // ---- code style (Reformat Code) ----
    // The per-language code style profiles live in their own per-language store (see CodeStyleSettings +
    // SettingsStore.loadCodeStyle), edited on the dedicated Code Style screen. Only the editor-behaviour
    // toggle is app-global here.
    /** Reformat the file automatically when it is saved. */
    val formatOnSave: Boolean = false,
) {
    companion object {
        const val THEME_LIGHT = "light"
        const val THEME_DARK = "dark"
        const val THEME_SYSTEM = "system"

        const val LANGUAGE_SYSTEM = "system"
        /**
         * The languages the interface can be switched to, as BCP 47 tag to the language's name for itself.
         *
         * Indonesian is offered only where the runtime still reports it by its legacy code `in` (Android):
         * its strings live in `values-in`, which a runtime reporting `id` (a current JDK) does not match.
         */
        val LANGUAGES: List<Pair<String, String>> = listOf(
            "en" to "English",
            "ar" to "العربية",
            "es" to "Español",
            "id" to "Bahasa Indonesia",
            "ja" to "日本語",
            "pt-BR" to "Português (Brasil)",
            "ru" to "Русский",
            "zh" to "简体中文",
        ).filter { (tag, _) -> tag != "id" || java.util.Locale.forLanguageTag("id").language == "in" }
        const val ACCENT_DYNAMIC = "dynamic"
        const val ACCENT_LIME = "lime"
        const val ACCENT_VIOLET = "violet"
        const val ACCENT_TEAL = "teal"
        const val ACCENT_ORANGE = "orange"
        const val ACCENT_PUMPKIN = "pumpkin"
        const val ACCENT_AURORA = "aurora"
        const val ACCENT_CUSTOM = "custom"

        /** An accent value naming an app theme a plugin ships: `theme:<id>` (see `ContributedAppThemes`). */
        const val ACCENT_THEME_PREFIX = "theme:"
        const val CODE_FONT_JETBRAINS = "jetbrains"
        const val CODE_FONT_MONOSPACE = "monospace"
        // The editor's `CaretStyle` ids; the store accepts only these.
        const val CARET_LINE = "line"
        const val CARET_BLOCK = "block"
        const val CARET_UNDERLINE = "underline"
        const val CARET_CANDLE = "candle"

        // Bounds the UI sliders enforce and the store clamps to (a hand-edited prefs file can't push the
        // editor into an unusable state).
        const val MIN_FONT_SCALE = 0.7f
        const val MAX_FONT_SCALE = 2.0f
        const val MIN_COMPLETION_DELAY_MS = 0
        const val MAX_COMPLETION_DELAY_MS = 1000
        const val MIN_COMPLETION_MAX_ITEMS = 10
        const val MAX_COMPLETION_MAX_ITEMS = 500
        const val MIN_REPARSE_DELAY_MS = 0
        const val MAX_REPARSE_DELAY_MS = 2000
    }
}
