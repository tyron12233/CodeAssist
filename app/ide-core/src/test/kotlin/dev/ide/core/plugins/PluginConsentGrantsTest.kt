package dev.ide.core.plugins

import dev.ide.core.ApplicationEnvironment
import dev.ide.core.InstalledEntryPoint
import dev.ide.plugin.PLUGIN_API_VERSION
import dev.ide.plugin.PluginManifest
import dev.ide.plugin.external.DiscoveredPlugin
import dev.ide.plugin.external.PluginCandidate
import dev.ide.plugin.external.PluginOrigin
import dev.ide.plugin.external.PluginSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class Installed(
    id: String,
    capabilities: List<String> = emptyList(),
    signature: String? = "cafe",
) : DiscoveredPlugin {
    override val manifest = PluginManifest(
        id = id, name = id, apiVersion = PLUGIN_API_VERSION,
        entryPoints = listOf(InstalledEntryPoint::class.java.name), capabilities = capabilities, trusted = false,
    )
    override val origin = PluginOrigin("fake", id, signature = signature)
    override fun classLoader(): ClassLoader = javaClass.classLoader
}

private class Source(private val plugins: List<PluginCandidate>) : PluginSource {
    override val id = "fake"
    override fun discover(): List<PluginCandidate> = plugins
}

/**
 * A consent used to be a bare id, so one "Allow" covered every later build: an update could declare `net` for
 * the first time, or another developer's app could take the id, and it ran with no question. A grant ties the
 * answer to what the consent screen showed.
 */
class PluginConsentGrantsTest {

    private val grant = ConsentGrant("cafe", setOf("ui.toolWindow"))

    @Test
    fun `a grant covers the same build, and one that asks for less`() {
        assertTrue(grant.covers(Installed("a", listOf("ui.toolWindow"))))
        assertTrue(grant.covers(Installed("a")))
        assertTrue(grant.covers(Installed("a", listOf("ui.toolWindow"), signature = "CAFE")), "hex case is not a new signer")
    }

    @Test
    fun `a new capability or a new signer is not covered`() {
        assertFalse(grant.covers(Installed("a", listOf("ui.toolWindow", "net"))))
        assertFalse(grant.covers(Installed("a", listOf("ui.toolWindow"), signature = "beef")))
    }

    @Test
    fun `review keeps old consents, records their grant, and revokes changed plugins`() {
        val review = reviewConsents(
            consented = setOf("old", "same", "grown", "gone"),
            grants = mapOf("same" to grant, "grown" to grant, "gone" to grant),
            installed = listOf(
                Installed("old", listOf("net")),
                Installed("same", listOf("ui.toolWindow")),
                Installed("grown", listOf("ui.toolWindow", "fs.write")),
            ),
        )
        assertEquals(setOf("old", "same", "gone"), review.consented)
        assertEquals(setOf("grown"), review.revoked)
        assertEquals(ConsentGrant("cafe", setOf("net")), review.grants["old"], "a consent from before grants is grandfathered")
        assertEquals(grant, review.grants["gone"], "an uninstalled plugin's grant is kept for a reinstall")
        assertFalse("grown" in review.grants)
    }

    @Test
    fun `grants survive the preference round trip`() {
        val grants = mapOf("a.b" to ConsentGrant("cafe", setOf("net", "fs.write")), "c" to ConsentGrant(null, emptySet()))
        assertEquals(grants, ConsentGrantCodec.decode(ConsentGrantCodec.encode(grants)))
        assertEquals(emptyMap(), ConsentGrantCodec.decode("garbage;;x|y"))
    }

    @Test
    fun `at launch a plugin that grew a capability waits for consent again`() {
        ApplicationEnvironment(
            pluginSources = listOf(Source(listOf(Installed("com.example.grew", listOf("ui.toolWindow", "net"))))),
            consentedPluginIds = setOf("com.example.grew"),
            consentGrants = mapOf("com.example.grew" to grant),
        ).use { env ->
            assertEquals(setOf("com.example.grew"), env.revokedConsents)
            assertFalse(env.isPluginRunning("com.example.grew"))
            assertFalse("com.example.grew" in env.consentGrants)
        }
    }

    @Test
    fun `at launch an unchanged plugin still runs`() {
        ApplicationEnvironment(
            pluginSources = listOf(Source(listOf(Installed("com.example.same", listOf("ui.toolWindow"))))),
            consentedPluginIds = setOf("com.example.same"),
            consentGrants = mapOf("com.example.same" to grant),
        ).use { env ->
            assertTrue(env.revokedConsents.isEmpty())
            assertTrue(env.isPluginRunning("com.example.same"))
        }
    }

    @Test
    fun `an update installed while the app runs that asks for more is stopped and asked about`() {
        val id = "com.example.live"
        ApplicationEnvironment(
            pluginSources = listOf(Source(listOf(Installed(id, listOf("ui.toolWindow"))))),
            consentedPluginIds = setOf(id),
            consentGrants = emptyMap(),
        ).use { env ->
            assertTrue(env.isPluginRunning(id), "a consent from before grants keeps running")
            val revoked = mutableListOf<String>()
            env.onConsentRevoked = { revoked += it }

            val arrival = env.pluginAppeared(Installed(id, listOf("ui.toolWindow", "fs.write")))

            assertIs<ApplicationEnvironment.PluginArrival.Listed>(arrival)
            assertFalse(env.isPluginRunning(id))
            assertEquals(listOf(id), revoked)
            assertTrue(env.pluginCatalog.needsConsent(id), "listed, waiting for the user")

            // Allowing it again records the new build's grant.
            assertEquals(ConsentGrant("cafe", setOf("ui.toolWindow", "fs.write")), env.grantConsent(id))
        }
    }
}
