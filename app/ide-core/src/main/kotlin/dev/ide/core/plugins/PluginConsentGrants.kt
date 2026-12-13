package dev.ide.core.plugins

import dev.ide.plugin.external.DiscoveredPlugin

/**
 * What the user agreed to when they allowed an installed plugin to run: the capabilities its manifest declared
 * then, and the certificate it was signed with.
 *
 * Consent used to be a bare plugin id, which meant one "Allow" covered every later build that kept the id. An
 * update could declare `fs.write` or `net` for the first time, or a different developer's app could take over
 * the id after an uninstall, and it would run with no question asked. A grant ties the "Allow" to what was on
 * the consent screen, so the question comes back when either changes.
 */
data class ConsentGrant(
    /** Lowercase hex SHA-256 of the signing certificate, or null when the source attests none. */
    val signature: String?,
    val capabilities: Set<String>,
) {
    /**
     * Whether this grant still covers [plugin]: same signer (when both sides have one) and no capability the
     * user was not shown. Dropping a capability needs no new answer.
     */
    fun covers(plugin: DiscoveredPlugin): Boolean {
        val signer = plugin.origin.signature
        if (signature != null && signer != null && !signature.equals(signer, ignoreCase = true)) return false
        return plugin.manifest.capabilities.all { it in capabilities }
    }

    companion object {
        fun of(plugin: DiscoveredPlugin): ConsentGrant =
            ConsentGrant(plugin.origin.signature?.lowercase(), plugin.manifest.capabilities.toSet())
    }
}

/**
 * Grants as one preference value: `id|signature|cap,cap;id|signature|cap` (an empty signature is null). Plugin ids,
 * capability names and hex signatures never contain `|`, `,` or `;`; an entry that does not parse is dropped,
 * which only means that plugin is asked about again.
 */
object ConsentGrantCodec {
    fun encode(grants: Map<String, ConsentGrant>): String =
        grants.entries.sortedBy { it.key }.joinToString(";") { (id, g) ->
            "$id|${g.signature.orEmpty()}|${g.capabilities.sorted().joinToString(",")}"
        }

    fun decode(value: String?): Map<String, ConsentGrant> {
        if (value.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, ConsentGrant>()
        for (entry in value.split(';')) {
            val parts = entry.split('|')
            if (parts.size != 3 || parts[0].isBlank()) continue
            val caps = parts[2].split(',').mapNotNull { it.trim().ifEmpty { null } }.toSet()
            out[parts[0].trim()] = ConsentGrant(parts[1].trim().ifEmpty { null }, caps)
        }
        return out
    }
}

/** The outcome of checking the consented set against what is installed now ([reviewConsents]). */
data class ConsentReview(
    /** The consented ids that still stand. */
    val consented: Set<String>,
    /** Every grant to keep: the ones that still cover their plugin, plus one recorded for each consent that had none. */
    val grants: Map<String, ConsentGrant>,
    /** Consented ids whose plugin changed under the grant: they wait for the user again. */
    val revoked: Set<String>,
)

/**
 * Check [consented] against the [installed] plugins and their [grants].
 *
 * A consent with no grant predates grants: it is kept, and a grant is recorded for the plugin as it is now, so
 * nobody is asked about plugins they already allowed just because this check is new. A consent for a plugin
 * that is not installed is left alone (its grant too): uninstalling and reinstalling the same build should not
 * ask again, and a different build is judged when it appears.
 */
fun reviewConsents(
    consented: Set<String>,
    grants: Map<String, ConsentGrant>,
    installed: Collection<DiscoveredPlugin>,
): ConsentReview {
    val byId = installed.associateBy { it.manifest.id }
    val kept = LinkedHashSet<String>()
    val newGrants = LinkedHashMap(grants)
    val revoked = LinkedHashSet<String>()
    for (id in consented) {
        val plugin = byId[id]
        val grant = grants[id]
        when {
            plugin == null -> kept += id
            grant == null -> { kept += id; newGrants[id] = ConsentGrant.of(plugin) }
            grant.covers(plugin) -> kept += id
            else -> { revoked += id; newGrants.remove(id) }
        }
    }
    return ConsentReview(kept, newGrants, revoked)
}
