package dev.ide.core.plugins

/**
 * The rules that decide what about plugins may leave the device in analytics (see `docs/analytics.md`, PRIVACY.md):
 * kept apart from the backend that applies them so they can be tested on their own.
 *
 * A plugin is named only when it is ours: built into the IDE, or installed from an app signed with the IDE's own
 * key. Anything else is [OTHER], so a third-party plugin's name never leaves. A language server is named only when
 * it comes from one of OUR INSTALLED plugins: built-in hosts like the user's own language servers register under a
 * built-in plugin, and their definition ids carry names the user typed.
 */
object PluginTelemetry {
    const val OTHER = "other"
    const val NONE = "none"

    private val VERSION = Regex("[0-9A-Za-z.+-]{1,24}")

    /** Ours: an installed plugin whose app is signed like the IDE ([signedLikeIde]), or a built-in one. */
    fun name(id: String, installed: Boolean, signedLikeIde: Boolean, builtIn: Boolean): String =
        if ((installed && signedLikeIde) || (!installed && builtIn)) id else OTHER

    /** [serverId] when [plugin] is one of ours that the user installed (not a built-in, not a user's own server). */
    fun serverName(serverId: String, installedOfficial: Boolean): String =
        if (installedOfficial && !serverId.startsWith("user:")) serverId else OTHER

    /** One installed plugin as the inventory sees it. */
    data class Installed(
        val id: String,
        val version: String,
        val official: Boolean,
        val enabled: Boolean,
        val loaded: Boolean,
        val suspended: Boolean,
    )

    /** The inventory rows: one per installed plugin, named per [name], or a single `plugin=none` row. */
    fun inventory(plugins: List<Installed>): List<Map<String, String>> {
        if (plugins.isEmpty()) return listOf(mapOf("plugin" to NONE))
        return plugins.map { p ->
            val props = LinkedHashMap<String, String>()
            props["plugin"] = if (p.official) p.id else OTHER
            if (p.official) p.version.takeIf { VERSION.matches(it) }?.let { props["version"] = it }
            props["enabled"] = p.enabled.toString()
            props["loaded"] = p.loaded.toString()
            props["suspended"] = p.suspended.toString()
            props
        }
    }

    /** Whether the inventory goes today: only under a consent that covers usage, and at most once a day. */
    fun inventoryDue(consentCoversUsage: Boolean, lastSentDay: String?, today: String): Boolean =
        consentCoversUsage && lastSentDay != today
}
