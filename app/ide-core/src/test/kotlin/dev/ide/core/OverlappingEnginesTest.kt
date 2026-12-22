package dev.ide.core

import dev.ide.core.project.ProjectManager
import dev.ide.testkit.withTempDir
import dev.ide.ui.ext.KeymapHost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * A new activity can start its engine before the old activity's has closed. Closing the old one then must not take
 * away what the new one is already using in the state they share.
 */
class OverlappingEnginesTest {

    @Test
    fun closingAnEngineLeavesTheKeymapOfALaterOneInstalled() {
        withTempDir("ide-overlap-keymap") { dir ->
            val old = ProjectManager.desktop(dir.resolve("projects"))
            val next = ProjectManager.desktop(dir.resolve("projects"))
            val spec = KeymapHost.shortcutSpec("editor.reformat")
            old.dispose()
            assertTrue(KeymapHost.isInstalled, "the later engine's keymap must survive")
            assertEquals(spec, KeymapHost.shortcutSpec("editor.reformat"))
            next.dispose()
            assertFalse(KeymapHost.isInstalled, "the last engine takes its keymap with it")
        }
    }

    @Test
    fun aClosingEngineHandsItsServerPortToTheNextOne() {
        withTempDir("ide-overlap-mcp") { dir ->
            val manager = ProjectManager.desktop(dir.resolve("projects"))
            manager.setPreference("settings.ai.mcpServer", "true")
            val old = IdeServicesBackend(initial = null, manager = manager)
            try {
                assumeTrue(old.agent.mcpHost.value.running, "the server's fixed port is taken on this machine")
                val next = IdeServicesBackend(initial = null, manager = manager)
                try {
                    assertFalse(next.agent.mcpHost.value.running, "the port is still the old engine's")
                    old.close()
                    assertTrue(next.agent.mcpHost.value.running, "the next engine takes the port over")
                } finally {
                    next.close()
                }
                val port = old.agent.mcpHost.value.port
                java.net.ServerSocket(port, 1, java.net.InetAddress.getLoopbackAddress()).close()
            } finally {
                old.close()
                manager.dispose()
            }
        }
    }
}
