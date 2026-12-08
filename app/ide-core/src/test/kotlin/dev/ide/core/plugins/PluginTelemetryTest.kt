package dev.ide.core.plugins

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What about plugins may leave the device: a plugin that is not ours, or a server the user defined, is never named. */
class PluginTelemetryTest {

    @Test
    fun onlyOurPluginsAreNamed() {
        assertEquals("codeassist-dart", PluginTelemetry.name("codeassist-dart", installed = true, signedLikeIde = true, builtIn = false))
        assertEquals("other", PluginTelemetry.name("com.someone.plugin", installed = true, signedLikeIde = false, builtIn = false))
        assertEquals("kotlin-language", PluginTelemetry.name("kotlin-language", installed = false, signedLikeIde = false, builtIn = true))
        assertEquals("other", PluginTelemetry.name("ghost", installed = false, signedLikeIde = false, builtIn = false))
    }

    @Test
    fun aServerIsNamedOnlyForOurInstalledPlugins() {
        assertEquals("dart", PluginTelemetry.serverName("dart", installedOfficial = true))
        assertEquals("other", PluginTelemetry.serverName("dart", installedOfficial = false))
        // The user's own servers register under a built-in plugin; their ids carry the name the user typed.
        assertEquals("other", PluginTelemetry.serverName("user:my-secret-lsp", installedOfficial = false))
        assertEquals("other", PluginTelemetry.serverName("user:my-secret-lsp", installedOfficial = true))
    }

    @Test
    fun theInventoryNamesOursAndCountsTheRest() {
        val rows = PluginTelemetry.inventory(listOf(
            PluginTelemetry.Installed("codeassist-dart", "0.5.0", official = true, enabled = true, loaded = true, suspended = false),
            PluginTelemetry.Installed("com.someone.secret", "9.9.9", official = false, enabled = false, loaded = false, suspended = true),
        ))
        assertEquals(mapOf("plugin" to "codeassist-dart", "version" to "0.5.0", "enabled" to "true", "loaded" to "true", "suspended" to "false"), rows[0])
        // A third-party plugin: neither its id nor its version.
        assertEquals(mapOf("plugin" to "other", "enabled" to "false", "loaded" to "false", "suspended" to "true"), rows[1])
    }

    @Test
    fun noPluginsIsOneNoneRow() {
        assertEquals(listOf(mapOf("plugin" to "none")), PluginTelemetry.inventory(emptyList()))
    }

    @Test
    fun aVersionThatIsNotAVersionIsLeftOut() {
        val row = PluginTelemetry.inventory(listOf(
            PluginTelemetry.Installed("codeassist-dart", "/data/user/0/x y", official = true, enabled = true, loaded = true, suspended = false),
        )).single()
        assertFalse("version" in row)
    }

    @Test
    fun theInventoryGoesOnceADayAndOnlyUnderUsageConsent() {
        assertTrue(PluginTelemetry.inventoryDue(consentCoversUsage = true, lastSentDay = null, today = "2026-11-29"))
        assertTrue(PluginTelemetry.inventoryDue(consentCoversUsage = true, lastSentDay = "2026-11-28", today = "2026-11-29"))
        assertFalse(PluginTelemetry.inventoryDue(consentCoversUsage = true, lastSentDay = "2026-11-29", today = "2026-11-29"))
        assertFalse(PluginTelemetry.inventoryDue(consentCoversUsage = false, lastSentDay = null, today = "2026-11-29"))
    }
}
