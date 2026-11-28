package dev.ide.core

import dev.ide.lang.LanguageId
import dev.ide.lsp.LANGUAGE_SERVER_EP
import dev.ide.lsp.LanguageServerConnection
import dev.ide.lsp.LanguageServerContext
import dev.ide.lsp.LanguageServerDefinition
import dev.ide.platform.ExtensionPoint
import dev.ide.plugin.PLUGIN_API_VERSION
import dev.ide.plugin.Plugin
import dev.ide.plugin.PluginManifest
import dev.ide.plugin.PluginRegistration
import dev.ide.plugin.external.DiscoveredPlugin
import dev.ide.plugin.external.PluginOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val LIVE_EP = ExtensionPoint<String>("test.live.ep")

/** A plugin installed while the app runs. */
class LiveFirstBuild : Plugin {
    override fun register(reg: PluginRegistration) {
        reg.register(LIVE_EP, "live-1")
    }
}

/** Its next build. */
class LiveSecondBuild : Plugin {
    override fun register(reg: PluginRegistration) {
        reg.register(LIVE_EP, "live-2")
    }
}

/** A plugin whose only contribution is a language server, like the Dart plugin's. */
class LiveServerPlugin : Plugin {
    override fun register(reg: PluginRegistration) {
        reg.register(LANGUAGE_SERVER_EP, object : LanguageServerDefinition {
            override val id = "live-toy"
            override val languages = setOf(LanguageId("live-toy"))
            override fun start(context: LanguageServerContext): LanguageServerConnection? = null
        })
    }
}

/** Its UI facet. */
class LiveUiFacet : dev.ide.plugin.ui.UiPlugin {
    override val id = "com.example.live"
    override fun contribute(ui: dev.ide.plugin.ui.UiRegistration) = Unit
}

/** A plugin app as the package manager would report it: its origin label is the package, the same every build. */
private class LiveBuild(
    id: String,
    version: String,
    entryPoint: String,
    uiEntryPoints: List<String> = emptyList(),
    dependsOn: List<String> = emptyList(),
    pkg: String = id,
) : DiscoveredPlugin {
    override val manifest = PluginManifest(
        id = id, name = "Live $id", version = version, apiVersion = PLUGIN_API_VERSION, dependsOn = dependsOn,
        entryPoints = listOf(entryPoint), uiEntryPoints = uiEntryPoints, trusted = false,
    )
    override val origin = PluginOrigin("apk", pkg)
    override fun classLoader(): ClassLoader = javaClass.classLoader
}

/**
 * A plugin app installed, allowed, turned off, updated and uninstalled while the app runs is taken up at once,
 * without a restart. Before, each of these only recorded a change for the next launch.
 */
class PluginLiveInstallTest {
    private val id = "com.example.live"

    private fun first() = LiveBuild(id, "1", LiveFirstBuild::class.java.name, uiEntryPoints = listOf(LiveUiFacet::class.java.name))

    @Test
    fun `a plugin installed while the app runs is listed at once and does not run before consent`() {
        ApplicationEnvironment().use { env ->
            val r = env.pluginAppeared(first())

            assertIs<ApplicationEnvironment.PluginArrival.Listed>(r)
            assertTrue(env.pluginCatalog.needsConsent(id), "it waits for the user's answer")
            assertTrue(env.installedPlugins.any { it.manifest.id == id })
            assertFalse(env.isPluginRunning(id))
            assertTrue(env.platform.extensions.extensions(LIVE_EP).isEmpty(), "nothing of it ran")
        }
    }

    @Test
    fun `a plugin allowed before it was uninstalled runs again when it is reinstalled while the app runs`() {
        // The app launched without the plugin, so the launch's catalog kept none of the user's answer about it.
        ApplicationEnvironment(consentedPluginIds = setOf(id)).use { env ->
            assertIs<ApplicationEnvironment.PluginArrival.Listed>(env.pluginAppeared(first()))

            assertFalse(env.pluginCatalog.needsConsent(id), "it was allowed before: nothing to ask")
            assertTrue(env.pluginCatalog.isEnabled(id))
            assertIs<ApplicationEnvironment.PluginReload.Reloaded>(env.loadPluginNow(id))
            assertTrue(env.isPluginRunning(id))
        }
    }

    @Test
    fun `each load while the app runs is a new generation, so an open project can tell it has not taken it up`() {
        ApplicationEnvironment(consentedPluginIds = setOf(id)).use { env ->
            env.pluginAppeared(first())
            env.loadPluginNow(id)
            val atOpen = env.pluginLoadGeneration(id)

            env.pluginRemoved(id)
            env.pluginAppeared(first())
            env.loadPluginNow(id)

            assertTrue(env.isPluginRunning(id))
            assertTrue(env.pluginLoadGeneration(id) != atOpen, "running again, but not the load the project opened with")
        }
    }

    @Test
    fun `a plugin turned off before it was uninstalled stays off when it is reinstalled`() {
        ApplicationEnvironment(disabledPluginIds = setOf(id), consentedPluginIds = setOf(id)).use { env ->
            env.pluginAppeared(first())

            assertFalse(env.pluginCatalog.isEnabled(id))
            assertFalse(env.pluginCatalog.needsConsent(id), "a refusal is not asked again")
        }
    }

    @Test
    fun `allowing it loads it in place, with its UI`() {
        ApplicationEnvironment().use { env ->
            env.pluginAppeared(first())
            env.setPluginChoices(disabled = emptySet(), consented = setOf(id))

            val r = env.loadPluginNow(id)

            assertIs<ApplicationEnvironment.PluginReload.Reloaded>(r)
            assertNotNull(r.ui)
            assertTrue(env.isPluginRunning(id))
            assertEquals(listOf("live-1"), env.platform.extensions.extensions(LIVE_EP))
            assertTrue(env.enabledUiPlugins.any { it.id == id })
            assertFalse(env.pluginCatalog.needsConsent(id))
        }
    }

    @Test
    fun `turning it off unloads it in place`() {
        ApplicationEnvironment().use { env ->
            env.pluginAppeared(first())
            env.setPluginChoices(emptySet(), setOf(id))
            env.loadPluginNow(id)

            assertEquals(null, env.unloadPluginNow(id))

            assertFalse(env.isPluginRunning(id))
            assertTrue(env.platform.extensions.extensions(LIVE_EP).isEmpty())
            assertTrue(env.enabledUiPlugins.none { it.id == id })
            assertTrue(env.installedPlugins.any { it.manifest.id == id }, "still installed, just off")
        }
    }

    @Test
    fun `a new build of a running plugin replaces it in place`() {
        ApplicationEnvironment().use { env ->
            env.pluginAppeared(first())
            env.setPluginChoices(emptySet(), setOf(id))
            env.loadPluginNow(id)

            val r = env.pluginAppeared(LiveBuild(id, "2", LiveSecondBuild::class.java.name))

            assertIs<ApplicationEnvironment.PluginArrival.Reloaded>(r)
            assertEquals(listOf("live-2"), env.platform.extensions.extensions(LIVE_EP))
            assertEquals("2", env.installedPlugins.single { it.manifest.id == id }.manifest.version)
        }
    }

    @Test
    fun `uninstalling it unloads it and drops it from the lists`() {
        ApplicationEnvironment().use { env ->
            env.pluginAppeared(first())
            env.setPluginChoices(emptySet(), setOf(id))
            env.loadPluginNow(id)

            assertEquals(id, env.pluginRemoved(id))

            assertFalse(env.isPluginRunning(id))
            assertTrue(env.platform.extensions.extensions(LIVE_EP).isEmpty())
            assertTrue(env.installedPlugins.none { it.manifest.id == id })
            assertTrue(env.pluginCatalog.manifest(id) == null)
        }
    }

    @Test
    fun `a language server of a plugin turned on while the app runs is connected at once, and withdrawn when it is turned off`() {
        ApplicationEnvironment().use { env ->
            env.pluginAppeared(LiveBuild(id, "1", LiveServerPlugin::class.java.name))
            env.setPluginChoices(emptySet(), setOf(id))
            assertFalse(env.languageServers.hasServers)

            env.loadPluginNow(id)
            assertTrue(env.languageServers.hasServers, "turning the plugin on connects its server, with no restart")

            env.unloadPluginNow(id)
            assertFalse(env.languageServers.hasServers, "turning it off takes the server back")
        }
    }

    @Test
    fun `a new build of a running plugin keeps its language server connected`() {
        ApplicationEnvironment().use { env ->
            env.pluginAppeared(LiveBuild(id, "1", LiveServerPlugin::class.java.name))
            env.setPluginChoices(emptySet(), setOf(id))
            env.loadPluginNow(id)

            assertIs<ApplicationEnvironment.PluginArrival.Reloaded>(env.pluginAppeared(LiveBuild(id, "2", LiveServerPlugin::class.java.name)))

            assertTrue(env.languageServers.hasServers, "the new build's server replaces the old one")
        }
    }

    @Test
    fun `uninstalling a plugin withdraws its language server`() {
        ApplicationEnvironment().use { env ->
            env.pluginAppeared(LiveBuild(id, "1", LiveServerPlugin::class.java.name))
            env.setPluginChoices(emptySet(), setOf(id))
            env.loadPluginNow(id)

            env.pluginRemoved(id)

            assertFalse(env.languageServers.hasServers)
        }
    }

    @Test
    fun `a plugin that needs one that is not loaded waits, and nothing of it runs`() {
        ApplicationEnvironment().use { env ->
            env.pluginAppeared(LiveBuild(id, "1", LiveFirstBuild::class.java.name, dependsOn = listOf("com.example.absent")))
            env.setPluginChoices(emptySet(), setOf(id))

            val r = env.loadPluginNow(id)

            assertIs<ApplicationEnvironment.PluginReload.Failed>(r)
            assertTrue(r.reason.contains("com.example.absent"))
            assertFalse(env.isPluginRunning(id))
            assertTrue(env.platform.extensions.extensions(LIVE_EP).isEmpty())
        }
    }

    @Test
    fun `a plugin claiming a built-in's id is not taken up`() {
        ApplicationEnvironment().use { env ->
            val builtIn = env.pluginCatalog.all.first { !env.pluginCatalog.isExternal(it.id) }.id
            val r = env.pluginAppeared(LiveBuild(builtIn, "1", LiveFirstBuild::class.java.name, pkg = "com.example.impostor"))

            assertIs<ApplicationEnvironment.PluginArrival.NeedsRestart>(r)
            assertTrue(env.installedPlugins.none { it.origin.label == "com.example.impostor" })
        }
    }
}
