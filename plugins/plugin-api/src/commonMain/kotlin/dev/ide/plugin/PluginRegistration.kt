// Copyright (C) 2026 tyron12233
// SPDX-License-Identifier: GPL-3.0-or-later WITH Classpath-exception-2.0
// See LICENSE-EXCEPTION: a plugin linking against this file may use any license.
package dev.ide.plugin

import dev.ide.platform.Disposable
import dev.ide.platform.ExtensionPoint
import dev.ide.platform.ExtensionRegistry
import dev.ide.platform.MessageBus
import dev.ide.platform.MessageBusConnection
import dev.ide.platform.PluginId
import dev.ide.platform.ServiceFactory
import dev.ide.platform.ServiceKey
import dev.ide.platform.ServiceLookup
import dev.ide.platform.ServiceScopeLevel
import dev.ide.platform.log.Logger

/**
 * The registrar handed to [Plugin.register]. Every contribution is attributed to this plugin's [pluginId]
 * automatically and tracked for unload, so a plugin never passes a [PluginId] by hand (the imperative host
 * wiring this replaces threaded one at all ~26 call sites). Contributions land on the application registry —
 * the parent that every per-project registry inherits.
 */
interface PluginRegistration {
    /** This plugin's id (== `manifest.pluginId`), injected by the manager. */
    val pluginId: PluginId

    /** Contribute [impl] to [ep]. Returns a [Disposable] (already tracked) that removes exactly this one. */
    fun <T : Any> register(ep: ExtensionPoint<T>, impl: T): Disposable

    /** Contribute a scoped service: a [dev.ide.platform.ServiceDescriptor] on `SERVICE_EP` at [level], built
     *  by [factory]. Collapses the double-passing of the id the raw `register(SERVICE_EP, ...)` requires. */
    fun <T : Any> service(key: ServiceKey<T>, level: ServiceScopeLevel, factory: ServiceFactory<T>): Disposable

    /**
     * Resolution, the counterpart of [service] registration: the APPLICATION-scoped container, read-only. A
     * plugin registers a service to publish a capability, and resolves one to consume a capability the host
     * or another plugin published.
     *
     * Prefer [ServiceLookup.getServiceOrNull]. A key with no service behind it is the normal case, not an
     * error: a host may not supply the capability at all (it is absent on desktop and in tests for most of
     * the host's own ports), and a plugin the user disabled registered nothing. Fall back rather than fail.
     *
     * Two rules follow from [Plugin.register] running once, at startup, before any project is open.
     *
     *  - **Resolve lazily.** Hold this and call it from a callback, not from `register`. Resolving during
     *    load forces the service to be built then, and a WORKSPACE- or MODULE-scoped one cannot be built at
     *    all, because there is no open project to scope it to. Those two scopes are reached from the
     *    `Workspace` or `Module` an extension-point callback is already handed, through its own `service`.
     *  - **Declare the edge.** Resolving what another plugin registers works only once that plugin has run,
     *    so name it in `manifest.dependsOn`. That also makes the user disabling it disable this plugin,
     *    which is what depending on it means.
     *
     * Defaults to [ServiceLookup.Empty], so a host that wires no container answers "nothing registered"
     * instead of failing.
     */
    val appServices: ServiceLookup get() = ServiceLookup.Empty

    /** This plugin's performance numbers for the opt-in report; see [PluginMetrics]. Since SPI 3.11.0. */
    val metrics: PluginMetrics get() = PluginMetrics.None

    /** Escape hatch for the existing `(ExtensionRegistry, PluginId) -> Unit` facades (e.g. `AndroidSupport
     *  .register`, `JdtAnalysisSupport.register`, the EP-backed wrapper registries). They discard their
     *  per-registration [Disposable]s, so their unload relies on the bulk `unregisterAll(pluginId)` sweep —
     *  correct because they attribute to this same [pluginId]. */
    fun contributeVia(block: (ExtensionRegistry, PluginId) -> Unit)

    /** Tie an arbitrary [Disposable] to this plugin's unload (LIFO with the rest of its contributions). */
    fun onDispose(d: Disposable)

    /** The application-wide [MessageBus]. Use it to PUBLISH: a topic this plugin defines itself, for
     *  plugin-to-plugin messaging (`messageBus.syncPublisher(myTopic)`). To subscribe, prefer
     *  [busConnection]: a raw `messageBus.connect()` is NOT tracked, so its subscriptions outlive an unload
     *  unless the plugin disposes it via [onDispose]. */
    val messageBus: MessageBus

    /**
     * A [MessageBusConnection] already tracked for unload (disposed LIFO with the plugin's other
     * contributions), so its subscriptions are removed automatically when the plugin unloads. The normal
     * way for a plugin to listen: `busConnection().subscribe(SomeTopics.CHANGES, listener)`.
     *
     * The IDE's own lifecycle topics live in the api module that owns each payload:
     * [dev.ide.plugin.editor.EditorTopics] (files opening, closing and moving focus, and the caret),
     * `dev.ide.build.BuildTopics` (builds and runs), `dev.ide.analysis.AnalysisTopics` (a file's merged
     * diagnostics), `dev.ide.index.IndexTopics` (index build progress) and
     * `dev.ide.model.event.ProjectTopics` (the open project changing). The lower-level spines are on the
     * same bus: `dev.ide.vfs.VfsTopics` for raw file changes and `dev.ide.model.event.ProjectModelTopics`
     * for model commits.
     *
     * [MessageBusConnection.subscribe] is generic, and Kotlin does not SAM-convert a type-variable
     * parameter, so the listener has to be written as an explicit constructor
     * (`BuildEventListener { ... }`) rather than as a bare lambda.
     */
    fun busConnection(): MessageBusConnection

    /**
     * A directory this plugin owns, created on first read. When the plugin is uninstalled the IDE lists what it
     * left here (with [privateDataDir]) under the Plugins screen and Storage, and deletes it when the user says
     * so, not before: someone uninstalling to reinstall a differently signed build keeps their data.
     *
     * For state that is not a setting: a cache, a downloaded index or ruleset, a small database, a log of the
     * plugin's own. [dev.ide.platform.settings.PreferenceStore] covers string key/value and nothing else, and
     * a plugin that picks its own path lands somewhere the IDE neither cleans up nor backs up, differently in
     * every plugin.
     *
     * Application-scoped, so it survives a project switch and is shared across the user's projects. Content
     * belonging to ONE project belongs in that project instead, through
     * [dev.ide.model.ModuleResources] or the file system.
     *
     * Reading it creates it, so a plugin can write immediately. It is not shared between plugins: the
     * platform derives it from [pluginId] and a caller cannot ask for another plugin's.
     *
     * On a device this is on shared storage (the app's external files), which a file manager can browse and
     * which cannot hold a symbolic link or anything that must stay out of another app's reach. Such files go
     * in [privateDataDir].
     */
    val dataDir: HostPath

    /**
     * A directory this plugin owns on the IDE's PRIVATE storage, created on first read: on a device, the app's
     * internal files, which no other app and no file manager can read, and which (unlike [dataDir]) can hold
     * symbolic links. For an unpacked toolchain that links back into [nativeLibraryDir], a package cache with
     * links between its entries, or anything sensitive. On a desktop host it is a directory beside [dataDir].
     *
     * Everything said of [dataDir] holds here too: derived from [pluginId], application-scoped, and offered
     * for deletion (never deleted unasked) once the plugin is uninstalled. A plugin that kept such files in a
     * path of its own under the app's data should move them here, so they stop outliving it.
     *
     * Added in SPI `3.4.0`. On an older host the property does not exist and reading it throws
     * `NoSuchMethodError` (an `AbstractMethodError` on some runtimes), which a plugin that must also run
     * there catches and falls back from.
     */
    val privateDataDir: HostPath

    /** A [Logger] whose records are attributed to this plugin (via [pluginId]) so the in-app Logs viewer can
     *  filter by plugin. The attribution is set by the platform and cannot be forged by the caller. */
    fun logger(tag: String): Logger

    /**
     * Where this plugin's own packaged native libraries were unpacked at install time, or null when the host
     * unpacks none (a built-in, a desktop host, a test).
     *
     * A plugin that ships an executable or a JNI library packages it the way an Android app does, as
     * `src/main/jniLibs/<abi>/lib<name>.so`, and the installer extracts it into a directory outside the app's
     * writable storage. That matters beyond convenience: since Android 10 an app may not `exec()` or
     * `dlopen()` a file it wrote into its own data area, so this directory is the ONLY place a plugin can run
     * a binary from. A toolchain a plugin downloads into [dataDir] can be read but never executed.
     *
     * The directory is read-only and shared with nothing: it belongs to the plugin's own package. Resolve a
     * single library through [nativeLibrary] rather than composing the file name here, and keep this for the
     * cases that need the directory itself, such as handing a child process a search path for its siblings.
     */
    val nativeLibraryDir: HostPath? get() = null

    /**
     * This plugin's packaged native library [name], named the plain way (`"clang"` for a packaged
     * `libclang.so`), or null when the plugin ships no such library for this device's ABI.
     *
     * The mapping from the plain name to the packaged file name is the platform's, so a plugin neither writes
     * `lib` and `.so` itself nor has to know which ABI the installer chose. A null answer is the normal
     * result on a device whose ABI the plugin did not build for, and is worth reporting as "unsupported on
     * this device" rather than treating as a broken install.
     *
     * [name] is a name, not a path: anything carrying a directory separator is refused rather than reduced,
     * so there is no spelling of it that reaches outside [nativeLibraryDir].
     */
    fun nativeLibrary(name: String): HostPath? = null

    /**
     * The running IDE's version, or null when the host supplied none (the desktop launcher, a standalone
     * test). This is the same value the loader compares against a manifest's `minHostVersion`, so a plugin
     * that branches on it and one that declares a floor agree about what they are running on.
     *
     * Prefer `minHostVersion` for "I need a newer IDE than this": the loader refuses to load the plugin and
     * puts the reason on its row in the Plugins screen, which no runtime check can do. Read this for the
     * softer cases, such as adapting behaviour or reporting the host in a diagnostic.
     */
    val hostVersion: String? get() = null
}
