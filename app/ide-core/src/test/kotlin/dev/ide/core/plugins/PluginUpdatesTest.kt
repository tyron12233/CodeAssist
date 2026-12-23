package dev.ide.core.plugins

import dev.ide.core.PLUGIN_DOWNLOAD_SERVICE
import dev.ide.core.project.ProjectManager
import dev.ide.plugin.PLUGIN_API_VERSION
import dev.ide.plugin.PluginManifest
import dev.ide.plugin.external.DiscoveredPlugin
import dev.ide.plugin.external.PluginOrigin
import dev.ide.plugin.external.PluginSource
import dev.ide.store.PluginDownload
import dev.ide.store.PluginDownloadService
import dev.ide.store.PluginRelease
import dev.ide.store.StoreResult
import dev.ide.testkit.withTempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginUpdatesTest {

    // ---- which version is offered ----

    private fun published(version: String, minHost: String?, vararg others: PluginRelease, built: Boolean = true) = PluginDownload(
        id = "p", name = "P", version = version, minHostVersion = minHost, downloadUrl = "https://x/$version",
        whatsNew = "new in $version", builtForDevice = built, others = others.toList(),
    )

    private fun release(version: String, minHost: String?, built: Boolean = true) =
        PluginRelease(version, minHost, downloadUrl = "https://x/$version", whatsNew = "new in $version", builtForDevice = built)

    @Test
    fun theNewestVersionIsOfferedWhenItFits() {
        val u = PluginUpdates.against(published("1.2.0", "3.60.0", release("1.1.0", "3.51.0")), have = "1.0.0", host = "3.60.0")
        assertEquals("1.2.0", u.version)
        assertTrue(u.updateAvailable)
        assertNull(u.newerVersion)
        assertNull(u.needsHost)
    }

    @Test
    fun anOlderIdeIsOfferedTheNewestVersionItCanRun() {
        val d = published("1.2.0", "3.60.0", release("1.0.0", "3.40.0"), release("1.1.0", "3.51.0"))
        val u = PluginUpdates.against(d, have = "1.0.0", host = "3.59.0")
        assertEquals("1.1.0", u.version)
        assertEquals("https://x/1.1.0", u.downloadUrl)
        assertEquals("new in 1.1.0", u.whatsNew)
        assertTrue(u.updateAvailable)
        assertEquals("1.2.0", u.newerVersion)
        assertEquals("3.60.0", u.newerNeedsHost)

        val fresh = PluginUpdates.against(d, have = null, host = "3.59.0")
        assertEquals("1.1.0", fresh.version)
        assertNull(fresh.needsHost, "there is a version to install")
        assertEquals("1.2.0", fresh.newerVersion)
    }

    @Test
    fun theOrderTheCatalogListsVersionsInDoesNotMatter() {
        // The row itself holds 1.1.0, for apps that read nothing else; 1.2.0 is among the others.
        val d = published("1.1.0", "3.51.0", release("1.2.0", "3.60.0"))
        val current = PluginUpdates.against(d, have = "1.1.0", host = "3.60.0")
        assertEquals("1.2.0", current.version)
        assertTrue(current.updateAvailable)
        assertEquals("1.1.0", PluginUpdates.against(d, have = null, host = "3.59.0").version)
        val old = PluginUpdates.against(d, have = null, host = "3.50.0")
        assertEquals("1.2.0", old.version)
        assertEquals("3.60.0", old.needsHost)
    }

    @Test
    fun aDowngradeIsNeverOffered() {
        val d = published("1.2.0", "3.60.0", release("1.0.0", null))
        val u = PluginUpdates.against(d, have = "1.1.0", host = "3.59.0")
        assertFalse(u.updateAvailable)
        assertEquals("1.2.0", u.newerVersion)
        assertFalse(PluginUpdates.against(published("1.2.0", null), have = "1.3.0", host = "3.59.0").updateAvailable)
    }

    @Test
    fun nothingThatRunsHereSaysWhichIdeItNeeds() {
        val d = published("1.2.0", "3.60.0")
        val fresh = PluginUpdates.against(d, have = null, host = "3.59.0")
        assertEquals("3.60.0", fresh.needsHost)
        assertNull(fresh.newerVersion)

        val installed = PluginUpdates.against(d, have = "1.1.0", host = "3.59.0")
        assertFalse(installed.updateAvailable, "it could not be used")
        assertEquals("1.2.0", installed.newerVersion)

        val current = PluginUpdates.against(d, have = "1.2.0", host = "3.59.0")
        assertNull(current.newerVersion, "nothing newer than what is installed")
    }

    @Test
    fun aVersionWithNoBuildForThisDeviceIsNotAnUpdate() {
        val only = PluginUpdates.against(published("1.2.0", null, built = false), have = "1.0.0", host = "3.59.0")
        assertFalse(only.updateAvailable)
        val older = PluginUpdates.against(published("1.2.0", null, release("1.1.0", null), built = false), have = "1.0.0", host = "3.59.0")
        assertEquals("1.1.0", older.version)
        assertTrue(older.updateAvailable)
        assertNull(older.newerVersion, "a newer CodeAssist would not help")
    }

    // ---- the daily look ----

    private class Plugin(id: String, version: String) : DiscoveredPlugin {
        override val manifest = PluginManifest(id = id, name = id, version = version, apiVersion = PLUGIN_API_VERSION, entryPoints = listOf("none.Such"), trusted = false)
        override val origin = PluginOrigin("fake", id, signature = "cafe")
        override fun classLoader(): ClassLoader = javaClass.classLoader
    }

    /** The published version of plugin "p"; null while the network is down. */
    private class Published(var version: String?) : PluginDownloadService {
        var fetches = 0
        override fun available() = true
        override fun fetch(): StoreResult<String> {
            fetches++
            return version?.let { StoreResult.Ok(it) } ?: StoreResult.Unavailable("offline")
        }
        override fun parse(body: String) = listOf(PluginDownload(id = "p", name = "P", version = body, downloadUrl = "https://x/$body"))
    }

    private class Launch(root: Path, val service: Published, installed: String?, clock: () -> Long) {
        val notices = ArrayList<String>()
        val revisions = ArrayList<String?>()
        val manager = ProjectManager.desktop(root.resolve("projects"), pluginSources = listOf(object : PluginSource {
            override val id = "fake"
            override fun discover() = listOfNotNull(installed?.let { Plugin("p", it) })
        })).also { it.applicationContainer.registerServiceIfAbsent(PLUGIN_DOWNLOAD_SERVICE) { service } }
        val updates = PluginUpdates(manager, announce = { notices += it }, revise = { revisions += it }, now = clock)

        /** What the app does shortly after a start; the preferences are on disk for the next launch when it returns. */
        fun check() {
            updates.check()
            manager.flushPreferences()
        }
    }

    @Test
    fun aVersionIsAnnouncedOnceAndTheListIsFetchedOnceADay(): Unit = withTempDir("plugin-updates") { root ->
        var time = 1_000_000_000_000L
        val service = Published("1.1.0")
        fun launch(installed: String? = "1.0.0") = Launch(root, service, installed) { time }.also { it.check() }

        val first = launch()
        assertEquals(listOf("P 1.1.0"), first.notices)
        assertEquals(1, first.updates.known.value.count { it.updateAvailable })
        assertEquals(1, service.fetches)

        time += 60_000
        val soon = launch()
        assertEquals(1, service.fetches, "the same day asks nothing")
        assertEquals(1, soon.updates.known.value.count { it.updateAvailable }, "but still knows the update")
        assertEquals(emptyList(), soon.notices, "and does not repeat itself")

        time += PluginUpdates.CHECK_EVERY_MS
        service.version = "1.2.0"
        assertEquals(listOf("P 1.2.0"), launch().notices, "a newer version is news")
        assertEquals(2, service.fetches)

        val updated = launch(installed = "1.2.0")
        assertEquals(emptyList(), updated.notices)
        assertEquals(null, updated.revisions.last(), "the notice goes once nothing is left to update")
    }

    @Test
    fun aFailedLookIsTriedAgainAndAClockSetBackDoesNotStopIt(): Unit = withTempDir("plugin-updates") { root ->
        var time = 1_000_000_000_000L
        val service = Published(null)
        fun launch() = Launch(root, service, "1.0.0") { time }.also { it.check() }
        launch()
        launch()
        assertEquals(2, service.fetches)
        service.version = "1.1.0"
        launch()
        time -= 10 * PluginUpdates.CHECK_EVERY_MS
        launch()
        assertEquals(4, service.fetches)
    }

    @Test
    fun withNoInstalledPluginNothingIsAsked(): Unit = withTempDir("plugin-updates") { root ->
        val service = Published("1.1.0")
        Launch(root, service, null) { 1L }.check()
        assertEquals(0, service.fetches)
    }
}
