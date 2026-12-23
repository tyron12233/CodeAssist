package dev.ide.store.impl

import dev.ide.platform.JsonReader
import dev.ide.store.PluginDownload
import dev.ide.store.PluginDownloadService
import dev.ide.store.PluginRelease
import dev.ide.store.StoreResult
import dev.ide.store.impl.platform.StoreHttp

/**
 * The downloadable plugins, from the `plugin_catalog` table (supabase/migrations/20261105000100). Reads only,
 * with the publishable key: row-level security serves the visible rows and nothing else.
 *
 * A plugin that carries native code per ABI (the NDK plugin's compiler) lists one APK per ABI in
 * `abi_downloads` (`{"arm64-v8a": {"url": ..., "size": ...}}`, migration 20261105000200). The row is offered as
 * the build for the first of [deviceAbis] it has, in the device's preference order, and as its plain
 * `download_url` (which older apps read) when it has none of them.
 *
 * The row's own columns hold the version for apps that read nothing else. `other_versions` (migration
 * 20261223000200) lists the rest, newer and older, each with the same per-version fields; a row without it just
 * has none.
 */
class SupabasePluginDownloads(
    url: String,
    private val apiKey: String,
    connectTimeoutMs: Int = 10_000,
    readTimeoutMs: Int = 15_000,
    /** This device's ABIs, most preferred first (Android's `Build.SUPPORTED_ABIS`); empty off a device. */
    private val deviceAbis: List<String> = emptyList(),
) : PluginDownloadService {
    private val http = StoreHttp(connectTimeoutMs, readTimeoutMs)
    private val base = url.trimEnd('/')
    private val configured = url.isNotBlank() && apiKey.isNotBlank()

    override fun available(): Boolean = configured

    override fun fetch(): StoreResult<String> {
        if (!configured) return StoreResult.Unavailable("Plugin downloads are not configured in this build")
        val r = http.request(
            method = "GET",
            url = "$base/rest/v1/plugin_catalog?select=*&order=sort.asc,name.asc",
            headers = mapOf("apikey" to apiKey, "Authorization" to "Bearer $apiKey", "Accept" to "application/json"),
        )
        if (r.error != null) return StoreResult.Unavailable(r.error)
        if (r.status !in 200..299) return StoreResult.Failed("Could not load the plugin list", r.status)
        return StoreResult.Ok(r.body)
    }

    override fun parse(body: String): List<PluginDownload> =
        JsonReader.arr(JsonReader.parseOrNull(body)).mapNotNull { row ->
            val id = JsonReader.str(row, "id") ?: return@mapNotNull null
            val own = release(row) ?: return@mapNotNull null
            PluginDownload(
                id = id,
                name = JsonReader.str(row, "name") ?: id,
                tagline = JsonReader.str(row, "tagline").orEmpty(),
                description = JsonReader.str(row, "description").orEmpty(),
                publisher = JsonReader.str(row, "publisher").orEmpty(),
                version = own.version,
                minHostVersion = own.minHostVersion,
                sizeBytes = own.sizeBytes,
                downloadUrl = own.downloadUrl,
                pageUrl = own.pageUrl,
                iconUrl = JsonReader.str(row, "icon_url")?.takeIf { it.startsWith("https://") },
                capabilities = JsonReader.strings(row, "capabilities"),
                languages = JsonReader.str(row, "languages").orEmpty(),
                whatsNew = own.whatsNew,
                builtForDevice = own.builtForDevice,
                others = JsonReader.arr(JsonReader.obj(row)?.get("other_versions"))
                    .mapNotNull { release(it) }
                    .filter { it.version.isNotBlank() },
            )
        }

    /** The per-version fields of [row], which is a catalog row or one of its `other_versions`. */
    private fun release(row: Any?): PluginRelease? {
        val builds = JsonReader.obj(JsonReader.obj(row)?.get("abi_downloads")).orEmpty()
        val perAbi = forThisDevice(builds)
        val download = perAbi?.first
            ?: JsonReader.str(row, "download_url")?.takeIf { it.startsWith("https://") }
            ?: return null
        return PluginRelease(
            version = JsonReader.str(row, "version").orEmpty(),
            minHostVersion = JsonReader.str(row, "min_host_version"),
            sizeBytes = (if (perAbi != null) perAbi.second else JsonReader.long(row, "size_bytes")).takeIf { it > 0 },
            downloadUrl = download,
            pageUrl = JsonReader.str(row, "page_url")?.takeIf { it.startsWith("https://") },
            whatsNew = JsonReader.str(row, "whats_new").orEmpty().trim(),
            builtForDevice = perAbi != null || builds.isEmpty() || deviceAbis.isEmpty(),
        )
    }

    /** The https URL and size of the build for the first of [deviceAbis] that [builds] lists, or null. */
    private fun forThisDevice(builds: Map<*, *>): Pair<String, Long>? {
        for (abi in deviceAbis) {
            val entry = builds[abi] ?: continue
            val url = JsonReader.str(entry, "url")?.takeIf { it.startsWith("https://") } ?: continue
            return url to JsonReader.long(entry, "size")
        }
        return null
    }
}
