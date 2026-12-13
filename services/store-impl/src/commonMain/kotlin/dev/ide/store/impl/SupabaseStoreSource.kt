package dev.ide.store.impl

import dev.ide.platform.JsonReader
import dev.ide.store.RemoteCatalog
import dev.ide.store.RemoteCategory
import dev.ide.store.RemoteItemKind
import dev.ide.store.RemoteSection
import dev.ide.store.RemoteStoreItem
import dev.ide.store.StoreCatalogSource
import dev.ide.store.StoreQuery
import dev.ide.store.StoreResult
import dev.ide.store.impl.platform.StoreFs
import dev.ide.store.impl.platform.StoreHttp

/**
 * The catalog transport: Supabase PostgREST over [StoreHttp].
 *
 * Which socket that is, is the platform's business (`HttpURLConnection` on the JVM and ART,
 * `NSURLSession` on iOS); everything in this file — the RPC names, the bodies, and which status means
 * offline rather than rejected — is the same wherever it runs.
 *
 * Two RPCs carry the whole read side: `store_catalog(p_app_build)` returns the entire Explore screen as
 * one document, and `store_search(...)` returns a ranked list. Both are anonymous — the publishable key
 * is all this needs, and row-level security is what confines the response to approved rows. See
 * `supabase/migrations/20260901000500_store_api.sql`.
 */
class SupabaseStoreSource(
    url: String,
    private val apiKey: String,
    /** This installation's build number; null disables build filtering. */
    override val appBuild: Int? = null,
    connectTimeoutMs: Int = 10_000,
    readTimeoutMs: Int = 20_000,
    /**
     * Where the public buckets are mirrored (Cloudflare R2, see `supabase/functions/r2-mirror`), serving
     * `<base>/<bucket>/<path>`. Blank reads Supabase directly. Files are tried here first and fetched from
     * Supabase when the mirror does not have them, fails, or serves bytes that do not match the checksum, so a
     * mirror that lags or goes down costs egress, never an install.
     */
    mediaBaseUrl: String = "",
    /** `android`, `ios` or `desktop`: which app this is, for announcements targeted at one of them. */
    override val platform: String? = null,
) : StoreCatalogSource {

    private val http = StoreHttp(connectTimeoutMs, readTimeoutMs)
    private val base = url.trimEnd('/')
    private val configured = url.isNotBlank() && apiKey.isNotBlank()
    private val mirror = mediaBaseUrl.trim().trimEnd('/')

    /** Where to fetch a public object from, in order: the mirror (when there is one), then Supabase. */
    private fun publicSources(bucket: String, path: String): List<Pair<String, Map<String, String>>> = buildList {
        if (mirror.isNotEmpty()) add("$mirror/$bucket/$path" to emptyMap())
        // The publishable key is sent to Supabase only, so the request is attributable there.
        add("$base/storage/v1/object/public/$bucket/$path" to mapOf("apikey" to apiKey))
    }

    override fun configured(): Boolean = configured

    override fun catalog(appBuild: Int): StoreResult<RemoteCatalog> {
        val body = """{"p_app_build":$appBuild}"""
        return when (val r = rpc("store_catalog", body)) {
            is StoreResult.Ok -> {
                val parsed = JsonReader.parseOrNull(r.value)
                    ?: return StoreResult.Failed("Catalog response was not valid JSON")
                StoreResult.Ok(parseCatalog(parsed))
            }
            is StoreResult.Unavailable -> StoreResult.Unavailable(r.reason)
            is StoreResult.Failed -> StoreResult.Failed(r.message, r.status)
        }
    }

    override fun search(query: StoreQuery, appBuild: Int): StoreResult<List<RemoteStoreItem>> {
        val body = buildString {
            append('{')
            append(""""p_query":""").append(jsonStr(query.text)).append(',')
            append(""""p_category":""").append(query.category?.let { jsonStr(it) } ?: "null").append(',')
            append(""""p_kind":""").append(query.kind?.let { jsonStr(it.name.lowercase()) } ?: "null").append(',')
            append(""""p_min_rating":""").append(query.minRating).append(',')
            append(""""p_sort":""").append(jsonStr(query.sort.wire)).append(',')
            append(""""p_limit":""").append(query.limit).append(',')
            append(""""p_offset":""").append(query.offset).append(',')
            append(""""p_app_build":""").append(appBuild)
            append('}')
        }
        return when (val r = rpc("store_search", body)) {
            is StoreResult.Ok -> {
                val parsed = JsonReader.parseOrNull(r.value)
                    ?: return StoreResult.Failed("Search response was not valid JSON")
                StoreResult.Ok(JsonReader.arr(parsed).mapNotNull(::parseItem))
            }
            is StoreResult.Unavailable -> StoreResult.Unavailable(r.reason)
            is StoreResult.Failed -> StoreResult.Failed(r.message, r.status)
        }
    }

    override fun versionHistory(slug: String): StoreResult<List<dev.ide.store.RemoteVersionNote>> =
        when (val r = rpc("store_version_history", """{"p_slug":${jsonStr(slug)}}""")) {
            is StoreResult.Ok -> {
                val parsed = JsonReader.parseOrNull(r.value)
                    ?: return StoreResult.Failed("Version history was not valid JSON")
                StoreResult.Ok(JsonReader.arr(parsed).mapNotNull(::parseVersionNote))
            }
            is StoreResult.Unavailable -> StoreResult.Unavailable(r.reason)
            is StoreResult.Failed -> StoreResult.Failed(r.message, r.status)
        }

    /**
     * The Explore feed document, straight from `store_explore()`.
     *
     * Returned unparsed so the caller can cache the exact bytes it renders.
     */
    override fun feedDocument(seedSlug: String?): StoreResult<String> {
        val body = buildString {
            append("""{"p_app_build":""").append(appBuild?.toString() ?: "null")
            if (seedSlug != null) append(""","p_seed_slug":""").append(jsonStr(seedSlug))
            append('}')
        }
        return rpc("store_explore", body)
    }

    /**
     * Home's announcements, straight from `home_announcements(...)`, unparsed so the caller can cache the
     * exact bytes. Anonymous like the feed: the server filters by the parameters, not by who asks.
     */
    override fun homeAnnouncementsDocument(locale: String, signedIn: Boolean): StoreResult<String> {
        val body = buildString {
            append('{')
            append(""""p_app_build":""").append(appBuild?.toString() ?: "null").append(',')
            append(""""p_platform":""").append(platform?.let { jsonStr(it) } ?: "null").append(',')
            append(""""p_locale":""").append(jsonStr(locale)).append(',')
            append(""""p_signed_in":""").append(signedIn)
            append('}')
        }
        return rpc("home_announcements", body)
    }

    /**
     * Stream an approved payload out of the public `store-payloads` bucket.
     *
     * Public means a plain unauthenticated GET, which is why the bucket exists: no signing round trip and
     * the CDN can cache it. The publishable key is still sent so the request is attributable.
     *
     * Hashed **while streaming**, so a 10 MB archive is never held in memory twice and the verification
     * costs no second pass. A hash mismatch deletes the file and fails: an unverified zip must not reach
     * the extractor.
     */
    override fun downloadPayload(
        storagePath: String,
        expectedSha256: String?,
        expectedBytes: Long,
        intoPath: String,
        onProgress: (Float) -> Unit,
    ): StoreResult<Unit> {
        if (!configured) return StoreResult.Unavailable("No store endpoint configured")
        val sources = publicSources("store-payloads", storagePath)
        var outcome: StoreResult<Unit> = StoreResult.Unavailable("No source to download from")
        for ((url, headers) in sources) {
            val reply = http.download(
                url = url,
                headers = headers,
                intoPath = intoPath,
                expectedBytes = expectedBytes,
                hash = expectedSha256 != null,
                onProgress = onProgress,
            )
            outcome = when {
                reply.error != null -> StoreResult.Unavailable(reply.error)
                reply.status !in 200..299 ->
                    if (reply.status == 429 || reply.status >= 500) {
                        StoreResult.Unavailable("Download unavailable (HTTP ${reply.status})")
                    } else {
                        StoreResult.Failed("The project could not be downloaded (HTTP ${reply.status})", reply.status)
                    }
                expectedSha256 != null && !expectedSha256.equals(reply.sha256, ignoreCase = true) ->
                    StoreResult.Failed("The download did not match its checksum")
                else -> StoreResult.Ok(Unit)
            }
            if (outcome is StoreResult.Ok) break
            // Whatever this source left behind must not be mistaken for the file by the next one or the caller.
            StoreFs.delete(intoPath)
        }
        if (outcome is StoreResult.Ok) onProgress(1f)
        return outcome
    }

    override fun downloadMedia(storagePath: String, intoPath: String): StoreResult<Unit> {
        if (!configured) return StoreResult.Unavailable("No store endpoint configured")
        var outcome: StoreResult<Unit> = StoreResult.Unavailable("No source to download from")
        for ((url, headers) in publicSources("store-media", storagePath)) {
            // Bounded: this writes a remote body to the user's disk, and a screenshot that needs more than
            // this is not one worth caching. Truncated output is deleted rather than left to decode as garbage.
            val reply = http.download(
                url = url,
                headers = headers,
                intoPath = intoPath,
                limitBytes = MAX_MEDIA_BYTES,
            )
            outcome = when {
                reply.error != null -> StoreResult.Unavailable(reply.error)
                reply.tooLarge -> StoreResult.Failed("Image is too large", 0)
                reply.status !in 200..299 -> StoreResult.Failed("Image unavailable (HTTP ${reply.status})", reply.status)
                else -> StoreResult.Ok(Unit)
            }
            if (outcome is StoreResult.Ok) break
            StoreFs.delete(intoPath)
        }
        return outcome
    }

    /**
     * Fire-and-forget. A failure here is swallowed on purpose: the count is a nice-to-have and an install
     * must never fail because the counter was unreachable.
     */
    override fun recordInstall(slug: String, installId: String) {
        if (!configured) return
        runCatching {
            rpc("store_record_install", """{"p_slug":${jsonStr(slug)},"p_install_id":${jsonStr(installId)}}""")
        }
    }

    /**
     * The submittable categories, straight off the table.
     *
     * A plain table read rather than an RPC because that is all it is: `store_categories` is granted
     * `select` to anon and its read policy is unconditional, so there is nothing for a function to add.
     */
    override fun categories(): StoreResult<List<Pair<String, String>>> {
        if (!configured) return StoreResult.Unavailable("No store endpoint configured")
        return when (val body = get("/rest/v1/store_categories?select=slug,title&order=sort_order")) {
            is StoreResult.Ok -> {
                val rows = JsonReader.arr(JsonReader.parseOrNull(body.value)).mapNotNull { row ->
                    val slug = JsonReader.str(row, "slug") ?: return@mapNotNull null
                    slug to (JsonReader.str(row, "title") ?: slug)
                }
                if (rows.isEmpty()) StoreResult.Unavailable("No categories") else StoreResult.Ok(rows)
            }
            is StoreResult.Unavailable -> StoreResult.Unavailable(body.reason)
            is StoreResult.Failed -> StoreResult.Failed(body.message, body.status)
        }
    }

    /**
     * One language of a listing's translations, read straight off `store_item_translations` through the listing's
     * slug. A plain table read: the table's read policy is the listing's own, so a pending listing's text is
     * not served to anyone but its owner and the moderators.
     */
    override fun listingTranslation(slug: String, lang: String): StoreResult<dev.ide.store.ListingText?> {
        if (!configured) return StoreResult.Unavailable("No store endpoint configured")
        if (lang !in dev.ide.store.LISTING_TRANSLATION_LANGUAGES || !SLUG.matches(slug)) return StoreResult.Ok(null)
        val path = "/rest/v1/store_items?slug=eq.$slug&select=store_item_translations(title,summary,description)" +
            "&store_item_translations.lang=eq.$lang" // both checked above: nothing to escape
        return when (val body = get(path)) {
            is StoreResult.Ok -> {
                val row = JsonReader.arr(JsonReader.parseOrNull(body.value)).firstOrNull()
                val t = JsonReader.arr(JsonReader.obj(row)?.get("store_item_translations")).firstOrNull()
                StoreResult.Ok(
                    t?.let {
                        dev.ide.store.ListingText(
                            title = JsonReader.str(it, "title"),
                            summary = JsonReader.str(it, "summary"),
                            description = JsonReader.str(it, "description"),
                        )
                    }?.takeIf { !it.isEmpty },
                )
            }
            is StoreResult.Unavailable -> StoreResult.Unavailable(body.reason)
            is StoreResult.Failed -> StoreResult.Failed(body.message, body.status)
        }
    }

    override fun authProviders(): StoreResult<List<String>> =
        when (val r = rpc("store_auth_providers", "{}")) {
            is StoreResult.Ok -> {
                val names = JsonReader.arr(JsonReader.parseOrNull(r.value)).mapNotNull { it as? String }
                // An empty list would mean "nobody can sign in", which is a real answer the backend is
                // entitled to give (every provider withheld), so it is passed through rather than defaulted.
                StoreResult.Ok(names)
            }
            is StoreResult.Unavailable -> StoreResult.Unavailable(r.reason)
            is StoreResult.Failed -> StoreResult.Failed(r.message, r.status)
        }

    /** GET a PostgREST path. Same error mapping as [rpc]: a 5xx reads as offline, not as a bad request. */
    private fun get(path: String): StoreResult<String> = reply(
        http.request(
            method = "GET",
            url = "$base$path",
            headers = mapOf("apikey" to apiKey, "Authorization" to "Bearer $apiKey"),
        ),
    )

    /**
     * Register for push. Fire-and-forget in effect: a failure means this launch is not push-reachable,
     * which the next launch retries, and nothing the user is doing should fail because of it.
     */
    override fun registerDevice(
        installId: String,
        token: String,
        platform: String,
        appBuild: Int?,
        topics: List<String>,
    ): StoreResult<Unit> {
        val body = buildString {
            append('{')
            append(""""p_install_id":""").append(jsonStr(installId)).append(',')
            append(""""p_token":""").append(jsonStr(token)).append(',')
            append(""""p_platform":""").append(jsonStr(platform)).append(',')
            append(""""p_app_build":""").append(appBuild?.toString() ?: "null").append(',')
            append(""""p_topics":[""")
            topics.forEachIndexed { i, t -> if (i > 0) append(','); append(jsonStr(t)) }
            append("]}")
        }
        return when (val r = rpc("store_register_device", body)) {
            is StoreResult.Ok -> StoreResult.Ok(Unit)
            is StoreResult.Unavailable -> StoreResult.Unavailable(r.reason)
            is StoreResult.Failed -> StoreResult.Failed(r.message, r.status)
        }
    }

    /**
     * Re-register with a new topic list.
     *
     * The same RPC as registration, because the row is keyed by token and the upsert replaces `topics`
     * wholesale — so subscribing and unsubscribing are one call with a different list.
     */
    override fun setTopics(installId: String, token: String, topics: List<String>): StoreResult<Unit> =
        registerDevice(installId = installId, token = token, topics = topics)

    override fun forgetDevice(token: String): StoreResult<Unit> =
        when (val r = rpc("store_forget_device", """{"p_token":${jsonStr(token)}}""")) {
            is StoreResult.Ok -> StoreResult.Ok(Unit)
            is StoreResult.Unavailable -> StoreResult.Unavailable(r.reason)
            is StoreResult.Failed -> StoreResult.Failed(r.message, r.status)
        }

    /** POST to a PostgREST RPC endpoint, returning the raw response body. */
    private fun rpc(name: String, body: String): StoreResult<String> {
        if (!configured) return StoreResult.Unavailable("No store endpoint configured")
        return reply(
            http.request(
                method = "POST",
                url = "$base/rest/v1/rpc/$name",
                headers = mapOf(
                    "Content-Type" to "application/json",
                    "apikey" to apiKey,
                    "Authorization" to "Bearer $apiKey",
                ),
                body = body,
            ),
        )
    }

    /** The one status-to-[StoreResult] mapping every read in this file shares. */
    private fun reply(r: dev.ide.store.impl.platform.HttpReply): StoreResult<String> = when {
        // No network is the ordinary case on a phone, so this is Unavailable, not Failed.
        r.error != null -> StoreResult.Unavailable(r.error)
        r.status in 200..299 -> StoreResult.Ok(r.body)
        // A 5xx or a rate limit is the server having a bad day, not the catalog being wrong: treat it like
        // offline so the caller falls back to the bundled catalog quietly.
        r.status == 429 || r.status >= 500 -> StoreResult.Unavailable("Store unavailable (HTTP ${r.status})")
        else -> StoreResult.Failed(errorMessage(r.body) ?: "Store rejected the request", r.status)
    }

    /** PostgREST reports problems as `{"message":…,"details":…}`; surface the message if there is one. */
    private fun errorMessage(body: String): String? =
        JsonReader.parseOrNull(body)?.let { JsonReader.str(it, "message") }?.takeIf { it.isNotBlank() }

    companion object {
        internal fun parseCatalog(root: Any?): RemoteCatalog = RemoteCatalog(
            version = JsonReader.int(root, "version", 1),
            generatedAt = JsonReader.str(root, "generatedAt"),
            categories = JsonReader.arr(JsonReader.obj(root)?.get("categories")).mapNotNull(::parseCategory),
            featured = JsonReader.arr(JsonReader.obj(root)?.get("featured")).mapNotNull(::parseItem),
            sections = JsonReader.arr(JsonReader.obj(root)?.get("sections")).mapNotNull(::parseSection),
        )

        private fun parseCategory(v: Any?): RemoteCategory? {
            val id = JsonReader.str(v, "id") ?: return null
            return RemoteCategory(
                id = id,
                title = JsonReader.str(v, "title") ?: id,
                summary = JsonReader.str(v, "summary"),
                icon = JsonReader.str(v, "icon"),
                color = JsonReader.str(v, "color"),
                count = JsonReader.int(v, "count"),
            )
        }

        private fun parseSection(v: Any?): RemoteSection? {
            val id = JsonReader.str(v, "id") ?: return null
            return RemoteSection(
                id = id,
                title = JsonReader.str(v, "title") ?: id,
                summary = JsonReader.str(v, "summary"),
                items = JsonReader.arr(JsonReader.obj(v)?.get("items")).mapNotNull(::parseItem),
            )
        }

        /**
         * One item. A row without an id or a title is dropped rather than rendered half-blank — the rest
         * of the shelf is still worth showing.
         */
        internal fun parseItem(v: Any?): RemoteStoreItem? {
            val id = JsonReader.str(v, "id") ?: return null
            val title = JsonReader.str(v, "title") ?: return null
            val summary = JsonReader.str(v, "summary").orEmpty()
            return RemoteStoreItem(
                id = id,
                kind = RemoteItemKind.of(JsonReader.str(v, "kind")),
                title = title,
                summary = summary,
                description = JsonReader.str(v, "description") ?: summary,
                blurb = JsonReader.str(v, "blurb"),
                category = JsonReader.str(v, "category").orEmpty(),
                language = JsonReader.str(v, "language"),
                tags = JsonReader.strings(v, "tags"),
                highlights = JsonReader.strings(v, "highlights"),
                accent = JsonReader.str(v, "accent"),
                icon = JsonReader.str(v, "icon"),
                author = JsonReader.str(v, "author"),
                authorHandle = JsonReader.str(v, "authorHandle"),
                verified = JsonReader.bool(v, "verified"),
                templateId = JsonReader.str(v, "templateId"),
                featured = JsonReader.bool(v, "featured"),
                installs = JsonReader.int(v, "installs"),
                likes = JsonReader.int(v, "likes"),
                // Absent (not 0) when nothing is rated — the backend omits the key deliberately.
                rating = JsonReader.float(v, "rating"),
                ratingCount = JsonReader.int(v, "ratingCount"),
                version = JsonReader.str(v, "version"),
                versionCode = JsonReader.int(v, "versionCode"),
                storagePath = JsonReader.str(v, "storagePath"),
                sizeBytes = JsonReader.long(v, "sizeBytes", -1L),
                sha256 = JsonReader.str(v, "sha256"),
                changelog = JsonReader.str(v, "changelog"),
                publishedAt = JsonReader.str(v, "publishedAt"),
                updatedAt = JsonReader.str(v, "updatedAt"),
                screenshots = JsonReader.strings(v, "screenshots"),
                iconPath = JsonReader.str(v, "iconPath"),
                requiredPlugins = JsonReader.strings(v, "requiredPlugins"),
                translations = parseTranslationPreviews(JsonReader.obj(v)?.get("translations")),
            )
        }

        /** `{lang: {title, summary, hasDescription}}`; an entry with nothing in it is dropped. */
        internal fun parseTranslationPreviews(v: Any?): Map<String, dev.ide.store.ListingTranslationPreview> =
            JsonReader.obj(v).orEmpty().mapNotNull { (lang, entry) ->
                val preview = dev.ide.store.ListingTranslationPreview(
                    title = JsonReader.str(entry, "title")?.takeIf { it.isNotBlank() },
                    summary = JsonReader.str(entry, "summary")?.takeIf { it.isNotBlank() },
                    hasDescription = JsonReader.bool(entry, "hasDescription"),
                )
                if (preview.title == null && preview.summary == null && !preview.hasDescription) null else lang to preview
            }.toMap()

        /** A listing slug, as `store_items` constrains it; anything else is never sent in a URL. */
        private val SLUG = Regex("^[a-z0-9][a-z0-9-]{1,60}$")

        /** A screenshot larger than this is not cached; see `downloadMedia`. */
        private const val MAX_MEDIA_BYTES = 8L * 1024 * 1024

        /** Minimal JSON string escaping — enough for the scalars these RPC bodies carry. */
        /** One version's notes; a row without a version is dropped. */
        internal fun parseVersionNote(v: Any?): dev.ide.store.RemoteVersionNote? {
            val version = JsonReader.str(v, "version") ?: return null
            return dev.ide.store.RemoteVersionNote(
                version = version,
                versionCode = JsonReader.int(v, "versionCode"),
                changelog = JsonReader.str(v, "changelog")?.takeIf { it.isNotBlank() },
                publishedAt = JsonReader.str(v, "publishedAt"),
            )
        }

        internal fun jsonStr(s: String): String {
            val sb = StringBuilder(s.length + 2)
            sb.append('"')
            for (c in s) when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> sb.append(c)
            }
            sb.append('"')
            return sb.toString()
        }
    }
}
