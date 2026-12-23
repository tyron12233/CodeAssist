package dev.ide.core.plugins

import dev.ide.core.PLUGIN_DOWNLOAD_SERVICE
import dev.ide.core.project.ProjectManager
import dev.ide.plugin.PluginVersions
import dev.ide.store.PluginDownload
import dev.ide.store.PluginRelease
import dev.ide.store.StoreResult
import dev.ide.ui.backend.UiPluginDownload
import dev.ide.ui.backend.UiPluginDownloads
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The published plugins against the ones this device has: which can be updated, to what, and telling the user.
 *
 * The list is fetched when the Plugins screen asks for it and at most once a day by itself ([check]); the last one
 * is kept, so an update found yesterday still shows offline. An update is announced once per version: the notice is
 * a single entry in the notification list, and dismissing it stays dismissed until something newer is published.
 */
internal class PluginUpdates(
    private val manager: ProjectManager,
    /** Post the one standing notice, whose text is this. */
    private val announce: (body: String) -> Unit,
    /** Bring the standing notice in line without making it news again; null takes it away. */
    private val revise: (body: String?) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val state = MutableStateFlow<List<UiPluginDownload>>(emptyList())

    val known: StateFlow<List<UiPluginDownload>> get() = state

    /** Fetch the list, falling back to the last one. Blocks on the network. */
    fun fetch(): UiPluginDownloads {
        val service = manager.applicationContainer.getServiceOrNull(PLUGIN_DOWNLOAD_SERVICE)
            ?: return UiPluginDownloads(emptyList(), unavailable = "Plugin downloads are not available in this build.")
        val fetched = service.fetch()
        if (fetched is StoreResult.Ok) {
            runCatching { manager.setPreferences(mapOf(CACHE to fetched.value, CHECKED_AT to now().toString())) }
        }
        val ok = fetched is StoreResult.Ok
        val problem = if (ok) null else "Could not reach the plugin list. Check your connection."
        if (!ok && manager.preference(CACHE) == null) return UiPluginDownloads(emptyList(), unavailable = problem)
        val plugins = refresh()
        return UiPluginDownloads(plugins, unavailable = if (plugins.isEmpty()) problem else null, cached = !ok)
    }

    /** Set the last fetched list against the plugins the device has now. No network. */
    @Synchronized
    fun refresh(): List<UiPluginDownload> {
        val service = manager.applicationContainer.getServiceOrNull(PLUGIN_DOWNLOAD_SERVICE) ?: return emptyList()
        val body = manager.preference(CACHE) ?: return emptyList()
        val installed = manager.env.pluginCatalog.all.associate { it.id to it.version }
        // Installed over already, and only waiting for a restart: there is nothing left to download.
        val replaced = manager.pluginChanges.pending()
            .filter { it.kind == PluginChangeKind.UPDATED || it.kind == PluginChangeKind.UNINSTALLED }
            .mapTo(HashSet()) { it.id }
        val list = service.parse(body).map { d ->
            val listed = against(d, installed[d.id], manager.env.hostVersion)
            if (d.id in replaced) listed.copy(updateAvailable = false) else listed
        }
        state.value = list
        val updates = list.filter { it.updateAvailable }
        revise(updates.takeIf { it.isNotEmpty() }?.let(::describe))
        return list
    }

    /** The daily look, for a launch: fetch when a day has passed, then announce what was not announced yet. */
    fun check() {
        // Nobody without an installed plugin has anything to update, so nothing is asked of the network either.
        if (manager.env.installedPlugins.isEmpty()) return
        if (isDue()) fetch() else refresh()
        val updates = state.value.filter { it.updateAvailable }
        val announced = manager.preference(ANNOUNCED).orEmpty().split('\n').filter { it.isNotBlank() }.toSet()
        val keys = updates.map { "${it.id}@${it.version}" }.toSet()
        if ((keys - announced).isEmpty()) return
        announce(describe(updates))
        manager.setPreference(ANNOUNCED, keys.joinToString("\n"))
    }

    private fun isDue(): Boolean {
        val last = manager.preference(CHECKED_AT)?.toLongOrNull() ?: return true
        // A time ahead of the clock is a clock that was set back; waiting for it could take years.
        return now() - last !in 0 until CHECK_EVERY_MS
    }

    private fun describe(updates: List<UiPluginDownload>): String = updates.joinToString(", ") { "${it.name} ${it.version}" }

    companion object {
        const val NOTICE_KEY = "plugin-updates"
        const val NOTICE_TITLE = "Plugin updates available"
        const val CHECK_EVERY_MS = 24L * 60 * 60 * 1000

        private const val CACHE = "plugins.downloads.cache"
        private const val CHECKED_AT = "plugins.updates.checkedAt"
        private const val ANNOUNCED = "plugins.updates.announced"

        /** [d] as offered to a device that has version [have] of it (null for none) and runs CodeAssist [host]. */
        fun against(d: PluginDownload, have: String?, host: String?): UiPluginDownload {
            val own = PluginRelease(d.version, d.minHostVersion, d.sizeBytes, d.downloadUrl, d.pageUrl, d.whatsNew, d.builtForDevice)
            val newestFirst = (listOf(own) + d.others)
                .sortedWith { a, b -> PluginVersions.compare(b.version, a.version) }
            val fitting = newestFirst.firstOrNull { it.builtForDevice && PluginVersions.satisfies(host, it.minHostVersion) }
            // Nothing runs here: name the newest there is a build for, and the IDE it needs.
            val offered = fitting ?: newestFirst.firstOrNull { it.builtForDevice } ?: own
            val held = newestFirst.firstOrNull { it.builtForDevice && !PluginVersions.satisfies(host, it.minHostVersion) }
                ?.takeIf { have != null || fitting != null }
                ?.takeIf { fitting == null || PluginVersions.compare(fitting.version, it.version) < 0 }
                ?.takeIf { have == null || PluginVersions.compare(have, it.version) < 0 }
            return UiPluginDownload(
                id = d.id, name = d.name, tagline = d.tagline, description = d.description,
                publisher = d.publisher, version = offered.version, sizeBytes = offered.sizeBytes,
                downloadUrl = offered.downloadUrl, pageUrl = offered.pageUrl, capabilities = d.capabilities,
                languages = d.languages,
                installedVersion = have,
                updateAvailable = have != null && fitting != null && PluginVersions.compare(have, fitting.version) < 0,
                needsHost = offered.minHostVersion?.takeIf { have == null && !PluginVersions.satisfies(host, it) },
                whatsNew = offered.whatsNew,
                newerVersion = held?.version,
                newerNeedsHost = held?.minHostVersion,
            )
        }
    }
}
