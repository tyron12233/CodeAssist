package dev.ide.plugin.impl

import dev.ide.platform.ExtensionRegistry
import dev.ide.platform.MessageBus
import dev.ide.platform.PluginId
import dev.ide.platform.ServiceLookup
import dev.ide.platform.impl.CompositeDisposable
import dev.ide.platform.impl.MessageBusImpl
import dev.ide.plugin.Plugin
import java.nio.file.Path

/**
 * Loads and unloads [Plugin]s over one [ExtensionRegistry]. The host builds a manager over its application
 * registry and hands it the built-in plugin set; each plugin's contributions register through a
 * [PluginRegistrationImpl] that attributes them to the plugin and tracks them for unload.
 *
 * Load order is the topological order of `manifest.dependsOn`, so what used to be implicit registration
 * sequencing (e.g. the JDT language backend registering before the others, so it is the resolution fallback)
 * becomes a declared, enforced edge. Unload disposes a plugin's tracked [dev.ide.platform.Disposable]s (LIFO)
 * and then bulk-unregisters anything it contributed through a facade (`unregisterAll`); both paths are
 * list-removals, so running both is idempotent.
 */
class PluginManager(
    private val registry: ExtensionRegistry,
    /** The bus handed to each plugin's [PluginRegistrationImpl] so it can publish/subscribe. Defaults to a
     *  private bus (standalone tests); the host passes its application-wide `PlatformCore.messageBus`. */
    private val bus: MessageBus = MessageBusImpl(),
    /** The running IDE's version, exposed to each plugin as [PluginRegistration.hostVersion]. Null in a
     *  standalone test and on a host that has no version to report. */
    private val hostVersion: String? = null,
    /** The APPLICATION-scoped service container, handed to each plugin as
     *  [PluginRegistration.appServices] so it can resolve what the host and the plugins ahead of it in load
     *  order registered. Defaults to nothing registered (a standalone test); the host passes its
     *  `ApplicationContainer`. */
    private val appServices: ServiceLookup = ServiceLookup.Empty,
    /** Where each plugin's [PluginRegistration.dataDir] is created, one subdirectory per plugin id. Null in a
     *  standalone test, which gets a per-process temporary root instead, so a plugin under test can still
     *  write; a host passes a directory under its own app storage, which is backed up and cleaned up with it. */
    private val dataRoot: Path? = null,
    /**
     * Where each plugin's packaged native libraries were unpacked, by plugin id, for the plugins the host
     * installed from a package that carries any. Empty for built-ins (their libraries are the IDE's own) and
     * in a standalone test, and a plugin missing from it is simply handed no directory.
     */
    private val nativeLibraryDirs: Map<String, Path> = emptyMap(),
    /** Where each plugin's [PluginRegistration.privateDataDir] is created, as [dataRoot] is for `dataDir`: the
     *  host's private storage. Null in a standalone test, which gets a per-process temporary root. */
    private val privateDataRoot: Path? = null,
    /** Each plugin's [PluginRegistration.metrics], by id. The host stamps the id itself, so a plugin can only
     *  report as itself. Defaults to recording nothing (a standalone test). */
    private val metricsFor: (PluginId) -> dev.ide.plugin.PluginMetrics = { dev.ide.plugin.PluginMetrics.None },
) {

    /** How long each plugin's `register` took, in ms, by id: for the host's performance report. */
    private val loadTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** [loadTimes] as it stands: the plugins loaded so far and the ms each one's `register` took. */
    val loadTimesMs: Map<String, Long> get() = HashMap(loadTimes)

    private class Loaded(val plugin: Plugin, val teardown: CompositeDisposable)

    // Insertion-ordered so unloadAll() can reverse the actual load order.
    private val loaded = LinkedHashMap<PluginId, Loaded>()

    /** The ids currently loaded, in load order. */
    val loadedIds: List<PluginId> get() = loaded.keys.toList()

    /** Load [plugins] in dependency order. Throws on a duplicate id, a missing dependency, or a cycle. */
    fun loadAll(plugins: List<Plugin>) {
        for (p in topoSort(plugins)) load(p)
    }

    /**
     * Load [plugins] in dependency order, routing a plugin whose `register` throws to [onError] instead of
     * failing the whole load. The failed plugin's partial registration is rolled back and everything that
     * transitively depends on it is skipped (also through [onError]), so the rest of the set still loads.
     *
     * This is the path for plugins the IDE did not write: a third-party plugin that throws on load must cost
     * the user that plugin, not the launch. [onError] can still rethrow for a set that must not fail, which
     * is how the host keeps its own built-ins strict while tolerating installed ones.
     */
    fun loadAll(plugins: List<Plugin>, onError: (Plugin, Throwable) -> Unit) {
        val failed = HashSet<String>()
        for (p in topoSort(plugins)) {
            val blocker = p.manifest.dependsOn.firstOrNull { it in failed }
            if (blocker != null) {
                failed.add(p.manifest.id)
                onError(p, IllegalStateException("plugin '$blocker' it depends on failed to load"))
                continue
            }
            try {
                load(p)
            } catch (t: Throwable) {
                failed.add(p.manifest.id)
                onError(p, t)
            }
        }
    }

    /**
     * Load one plugin now (its `dependsOn` are assumed already loaded). If `register` throws, whatever the
     * plugin managed to contribute first is unregistered before the throw propagates, so a half-registered
     * plugin never survives as an untracked contribution on the registry.
     */
    fun load(plugin: Plugin) = load(plugin, nativeLibraryDirs[plugin.manifest.pluginId.value])

    /**
     * [load], handing the plugin [nativeLibraryDir] as where its packaged native libraries were unpacked. For a
     * plugin loaded after the manager was built (a new build of it replacing the old one), whose libraries are
     * somewhere the constructor's map could not know.
     */
    fun load(plugin: Plugin, nativeLibraryDir: Path?) {
        val id = plugin.manifest.pluginId
        // A built-in that forgot to override `manifest` would otherwise register everything it contributes
        // under the empty id, which unload cannot find again and the Plugins screen cannot show. An
        // installed plugin never reaches this: the loader has already put the packaged manifest over it.
        require(id.value.isNotBlank()) {
            "plugin ${plugin.javaClass.name} declares no manifest id; a built-in must override Plugin.manifest"
        }
        require(id !in loaded) { "plugin '${id.value}' already loaded" }
        val teardown = CompositeDisposable()
        // Recorded before register(), not after: a throw part-way through leaves contributions on the
        // registry that only unload() can sweep, and unload() needs the entry to find them.
        loaded[id] = Loaded(plugin, teardown)
        val startedNs = System.nanoTime()
        try {
            plugin.register(
                PluginRegistrationImpl(
                    id, registry, teardown, bus, hostVersion, appServices,
                    dataRoot ?: defaultDataRoot(),
                    nativeLibraryDir,
                    privateDataRoot ?: defaultPrivateDataRoot(),
                    metricsFor(id),
                )
            )
            loadTimes[id.value] = (System.nanoTime() - startedNs) / 1_000_000
        } catch (t: Throwable) {
            unload(id)
            throw t
        }
    }

    /** Unload one plugin: dispose its tracked contributions, sweep any facade contributions by id, then
     *  dispose the plugin itself. A no-op if [id] is not loaded. */
    fun unload(id: PluginId) {
        val entry = loaded.remove(id) ?: return
        runCatching { entry.teardown.dispose() }
        registry.unregisterAll(id)
        runCatching { entry.plugin.dispose() }
    }

    /** Unload everything in reverse load order. */
    fun unloadAll() {
        for (id in loaded.keys.toList().asReversed()) unload(id)
    }

    /**
     * Topologically sort [plugins] by `manifest.dependsOn` (dependencies first). DFS post-order with the
     * plugins visited as roots in declaration order, so the result is deterministic and independent plugins
     * keep their declared relative order. Throws [IllegalArgumentException] on a duplicate id, a `dependsOn`
     * referencing a plugin not in [plugins], or a dependency cycle.
     *
     * An `optionalDependsOn` that is in [plugins] orders the same way; one that is not is skipped. An optional
     * edge that would close a cycle is dropped rather than failing the launch: it promised nothing.
     */
    private fun topoSort(plugins: List<Plugin>): List<Plugin> {
        val byId = LinkedHashMap<String, Plugin>()
        for (p in plugins) {
            require(byId.put(p.manifest.id, p) == null) { "duplicate plugin id '${p.manifest.id}'" }
        }
        for (p in plugins) {
            for (dep in p.manifest.dependsOn) {
                require(dep in byId) { "plugin '${p.manifest.id}' depends on missing plugin '$dep'" }
            }
        }

        val ordered = ArrayList<Plugin>(plugins.size)
        val placed = HashSet<String>()
        val onStack = HashSet<String>()

        fun visit(p: Plugin) {
            if (p.manifest.id in placed) return
            require(onStack.add(p.manifest.id)) { "plugin dependency cycle at '${p.manifest.id}'" }
            for (dep in p.manifest.dependsOn) visit(byId.getValue(dep))
            for (dep in p.manifest.optionalDependsOn) {
                val target = byId[dep] ?: continue
                if (dep !in onStack) visit(target)
            }
            onStack.remove(p.manifest.id)
            placed.add(p.manifest.id)
            ordered.add(p)
        }

        for (p in plugins) visit(p)
        return ordered
    }
}
