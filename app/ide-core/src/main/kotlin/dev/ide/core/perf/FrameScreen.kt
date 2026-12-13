package dev.ide.core.perf

/**
 * Which part of the app a frame was drawn in, for the frame telemetry (`frame_perf` / `frame_cpu_perf`).
 *
 * Built from the same screen and Home-tab ids the usage counter is fed (`screen_editor`, `home_store`), so it
 * carries nothing the user's consent does not already cover, and it is told them only when that consent covers
 * usage. Coarse on purpose: every group is its own summary window, and a window per screen would multiply the
 * frame events, which are already most of what the app sends. A handful of groups is enough to say where slow
 * frames happen. Thread-safe: written from the UI's feature counter, read from the frame-metrics thread.
 */
internal class FrameScreen {
    @Volatile private var screen: String? = null
    @Volatile private var homeTab: String? = null

    /** A counted feature id; only `screen_*` and `home_*` move the group. */
    fun note(feature: String) {
        when {
            feature.startsWith(SCREEN) -> screen = feature.removePrefix(SCREEN)
            feature.startsWith(HOME) -> homeTab = feature.removePrefix(HOME)
        }
    }

    /** Forget where the user is (consent withdrawn): frames go back to carrying no group. */
    fun clear() {
        screen = null
        homeTab = null
    }

    /** The current group, or null before any screen was noted. */
    fun group(): String? = groupOf(screen ?: return null, homeTab)

    internal companion object {
        private const val SCREEN = "screen_"
        private const val HOME = "home_"

        private val STORE = setOf("store_item", "submit_project", "publishing_guide", "publisher_profile", "you", "moderation")
        private val SETTINGS = setOf(
            "hub", "settings", "code_style", "color_scheme", "editor_symbols", "language_servers", "plugins", "storage",
            "sdk_manager", "keystore_manager", "keystore_create", "keystore_import", "icon_manager", "app_icon_studio",
            "module_config", "plugin_screen",
        )

        /** [screen] and [homeTab] are the ids without their `screen_` / `home_` prefix. */
        fun groupOf(screen: String, homeTab: String?): String = when {
            screen == "projects" -> when (homeTab) {
                "store" -> "store"
                "ai" -> "ai"
                "learn", "challenges" -> "learn"
                else -> "home"
            }
            screen == "editor" || screen == "run" -> "editor"
            screen in STORE -> "store"
            screen.startsWith("learn") || screen.startsWith("lesson") || screen.startsWith("challenge") -> "learn"
            screen in SETTINGS -> "settings"
            else -> "other"
        }
    }
}
