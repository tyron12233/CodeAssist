package dev.ide.core.perf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Frame windows are split by a handful of screen groups, built from the screen and Home-tab ids the usage counter sees. */
class FrameScreenTest {

    @Test
    fun homeIsSplitByItsTab() {
        val s = FrameScreen()
        assertNull(s.group(), "no group before any screen is noted")
        s.note("screen_projects")
        assertEquals("home", s.group(), "Home's project tab, also the default before a tab is reported")
        s.note("home_store")
        assertEquals("store", s.group())
        s.note("home_ai")
        assertEquals("ai", s.group())
        s.note("home_challenges")
        assertEquals("learn", s.group())
        s.note("tool_build")
        assertEquals("learn", s.group(), "other features leave the group alone")
    }

    @Test
    fun screensFallIntoGroups() {
        val cases = mapOf(
            "editor" to "editor", "run" to "editor", "store_item" to "store", "publisher_profile" to "store",
            "lesson_player" to "learn", "challenge_board" to "learn", "learn_path" to "learn",
            "settings" to "settings", "plugin_screen" to "settings", "keystore_create" to "settings",
            "countdown" to "other", "create_project" to "other",
        )
        for ((screen, group) in cases) assertEquals(group, FrameScreen.groupOf(screen, homeTab = "store"), screen)
    }

    @Test
    fun clearForgetsWhereTheUserIs() {
        val s = FrameScreen()
        s.note("screen_editor")
        s.clear()
        assertNull(s.group(), "consent withdrawn: frames carry no screen")
    }
}
