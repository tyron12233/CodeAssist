package dev.ide.store.bridge

import dev.ide.store.PackagedProject
import dev.ide.store.StoreResult
import dev.ide.store.StoreSubmissionRequest
import dev.ide.store.StoreSubmissionService
import dev.ide.ui.backend.UiPackagedProject
import dev.ide.ui.backend.UiPublishedItem
import dev.ide.ui.backend.UiStoreSubmission
import dev.ide.ui.backend.UiSubmissionDraft
import dev.ide.ui.backend.UiSubmissionStatus
import dev.ide.ui.backend.UiSubmitResult
import kotlinx.coroutines.launch

/**
 * Packaging and publishing, engine-side.
 *
 * Its own class for the same reason as [StoreAccounts] and [StoreInstaller]: it depends on the submission
 * port and nothing else in the IDE, so the interesting parts (what a draft turns into, how a refusal is
 * reported, what the status strings mean) are testable without a project or a host.
 *
 * Packaging and uploading stay separate calls. The submit screen shows what packaging produced, including
 * what it excluded, and only then uploads: the archive becomes public, so the user needs to see what is in
 * it before committing rather than being told afterwards.
 */
class StoreSubmissions(
    private val submissions: StoreSubmissionService,
    /**
     * The project's launcher icon as raster bytes, when one is stored as an image file.
     *
     * The fallback for [UiSubmissionDraft.iconBytes]: it only answers for a project that ships a raster
     * icon, which most do not, and it cannot render the XML ones.
     *
     * A parameter rather than a direct call so this class keeps depending on the submission port alone,
     * and so a test can publish an icon without an Android project on disk.
     */
    private val launcherIcon: (rootPath: String) -> ByteArray? = { null },
) {

    fun available(): Boolean = submissions.submissionsAvailable()

    /**
     * The real packaged archives, by project root.
     *
     * The UI gets a summary DTO, not this: the manifest is a list of every file with its size, which the
     * screen has no use for and which cannot survive the round trip (rebuilding a [PackagedProject] from
     * the summary would upload `file_count: 0` and an empty manifest, and the database's CHECK on
     * `file_count` would reject it). So the engine keeps the real one and the UI hands back a root path.
     */
    private val packed = HashMap<String, PackagedProject>()

    /** The last packaging failure per project, for the screen to show. */
    private val packErrors = HashMap<String, String>()

    /**
     * Guards both maps.
     *
     * `ConcurrentHashMap` is JVM-only and this module runs on iOS too. The maps are written by a packaging
     * call and read by the submit that follows it, which are different coroutines on the same dispatcher.
     */
    private val packLock = dev.ide.store.impl.platform.StoreLock()

    init {
        sweepOnce()
    }

    fun pack(rootPath: String): UiPackagedProject? =
        when (val result = submissions.pack(rootPath)) {
            is StoreResult.Ok -> {
                val replaced = packLock.withLock {
                    packErrors.remove(rootPath)
                    packed.put(rootPath, result.value)
                }
                // Each pack is a new temp zip, so the one it replaces would otherwise stay on disk for good.
                discardArchive(replaced, keep = result.value)
                result.value.toUi(rootPath)
            }
            // Local and specific ("every file was excluded", "too large"), so the reason is kept rather
            // than discarded: the screen has nothing else to explain the empty result with.
            is StoreResult.Unavailable -> { packLock.withLock { packErrors[rootPath] = result.reason }; null }
            is StoreResult.Failed -> { packLock.withLock { packErrors[rootPath] = result.message }; null }
        }

    /** Why the last [pack] of [rootPath] failed, or null if it succeeded or was never tried. */
    fun packError(rootPath: String): String? = packLock.withLock { packErrors[rootPath] }

    fun submit(draft: UiSubmissionDraft, packaged: UiPackagedProject, requiredPlugins: List<String> = emptyList()): UiSubmitResult {
        // The archive the screen showed, not a reconstruction of it: same bytes, same manifest, same hash.
        // Re-packing if it is missing keeps a submit working after the engine was rebuilt underneath the
        // screen, or after a successful submit already deleted it, at the cost of a second zip.
        val archive = packLock.withLock { packed[packaged.rootPath] }
            ?.takeIf { dev.ide.store.impl.platform.StoreFs.isFile(it.archivePath) }
            ?: when (val again = submissions.pack(packaged.rootPath)) {
                is StoreResult.Ok -> again.value.also { fresh ->
                    val replaced = packLock.withLock { packed.put(packaged.rootPath, fresh) }
                    discardArchive(replaced, keep = fresh)
                }
                is StoreResult.Unavailable -> return UiSubmitResult(false, again.reason)
                is StoreResult.Failed -> return UiSubmitResult(false, again.message)
            }
        // Read from the project, not asked for. The app already has an icon, and a form that made the
        // publisher supply it again would mostly produce listings with no icon at all. The screen's
        // rendering wins when it has one: most projects' launcher icons are XML, which only something with a
        // canvas can turn into an image.
        val iconPath = iconFileFor(draft.iconBytes ?: runCatching { launcherIcon(packaged.rootPath) }.getOrNull())
        val request = StoreSubmissionRequest(
            itemSlug = draft.itemSlug,
            title = draft.title.trim(),
            summary = draft.summary.trim(),
            description = draft.description.trim(),
            category = draft.category.trim(),
            language = draft.language?.trim()?.takeIf { it.isNotEmpty() },
            tags = draft.tags.map { it.trim() }.filter { it.isNotEmpty() },
            version = draft.version.trim().ifEmpty { "1.0.0" },
            changelog = draft.changelog?.trim()?.takeIf { it.isNotEmpty() },
            // Only an update can edit a listing, and only a form that had the listing's own text in front
            // of it may say so. Everything else leaves the item's words exactly as they are.
            editsListing = draft.listingEdits && draft.itemSlug != null,
            // The complete set for an update whose form showed the current one; for a new listing whatever was
            // written. An update from a form that never loaded the listing leaves them as they are.
            translations = when {
                draft.itemSlug == null -> draft.translations.toListingTexts()
                draft.listingEdits -> draft.translations.toListingTexts()
                else -> null
            },
            screenshotPaths = draft.screenshotPaths,
            iconPath = iconPath,
            requiredPlugins = requiredPlugins,
        )
        val result = try {
            submissions.submit(request, archive)
        } finally {
            // Written for this one upload and read by nothing after it.
            iconPath?.let { dev.ide.store.impl.platform.StoreFs.delete(it) }
        }
        return when (result) {
            is StoreResult.Ok -> {
                // Sent, so the zip has done its job. A failed submit keeps it: the screen's retry sends the
                // same archive, and the next pack of this project or the startup sweep removes it otherwise.
                val sent = packLock.withLock {
                    if (packed[packaged.rootPath] === archive) packed.remove(packaged.rootPath)
                    archive
                }
                discardArchive(sent, keep = null)
                UiSubmitResult(
                    success = true,
                    message = "Submitted for review",
                    submission = UiStoreSubmission(
                        itemId = result.value.itemSlug,
                        projectName = request.title,
                        version = result.value.version,
                        status = statusOf(result.value.status),
                        note = result.value.reviewNote,
                    ),
                )
            }
            // Both carry sentences meant for the user: quota refusals and duplicate titles come from the
            // database as readable text, and paraphrasing them would lose the only actionable part.
            is StoreResult.Unavailable -> UiSubmitResult(false, result.reason)
            is StoreResult.Failed -> UiSubmitResult(false, result.message)
        }
    }

    /**
     * Delete [old]'s zip, unless it is the same file as [keep].
     *
     * The same path is possible: a pack that produced the same file, or a test double that hands back one
     * archive every time. Deleting it then would delete the archive just stored.
     */
    private fun discardArchive(old: PackagedProject?, keep: PackagedProject?) {
        val path = old?.archivePath ?: return
        if (keep != null && keep.archivePath == path) return
        runCatching { dev.ide.store.impl.platform.StoreFs.delete(path) }
    }

    /**
     * [bytes] written to a temp file for upload, or null.
     *
     * A file because that is what the upload takes, and a temp one because the icon inside the project is
     * the publisher's, not ours to hand out a path to. Failure is silent on purpose: a submission must not
     * stop because an icon could not be read, and the listing falls back to its glyph tile.
     */
    private fun iconFileFor(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        val file = dev.ide.store.impl.platform.StoreFs.tempPath(
            "ca-store-icon-",
            ".${imageExtension(bytes)}",
        )
        return if (dev.ide.store.impl.platform.StoreFs.writeBytes(file, bytes)) file else null
    }

    /**
     * The extension for what [bytes] actually are.
     *
     * The upload names the published object after this file and takes its content type from the extension,
     * so a WebP launcher icon written to a `.png` would be served under a type it is not.
     */
    private fun imageExtension(bytes: ByteArray): String = when {
        bytes.size >= 4 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "png"
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "jpg"
        bytes.size >= 12 && bytes.copyOfRange(0, 4).decodeToString() == "RIFF" &&
            bytes.copyOfRange(8, 12).decodeToString() == "WEBP" -> "webp"
        else -> "png"
    }

    fun mine(): List<UiStoreSubmission> =
        when (val result = submissions.mine()) {
            is StoreResult.Ok -> result.value.map {
                UiStoreSubmission(
                    itemId = it.itemSlug,
                    // The title the submitter gave it, falling back to the slug, which is what the store
                    // knows the listing by when its item row could not be read.
                    projectName = it.itemTitle?.takeIf { t -> t.isNotBlank() } ?: it.itemSlug,
                    version = it.version,
                    status = statusOf(it.status),
                    note = it.reviewNote,
                )
            }
            else -> emptyList()
        }

    /**
     * The account's own listings, with the version a new submission should carry.
     *
     * The store refuses a version code it has already stored for an item (`unique (item_id, version_code)`),
     * and "already stored" includes a submission still waiting for review, so the suggestion steps past
     * everything sent rather than past what is live. Getting this right is what keeps the common case —
     * publish, get reviewed, publish again — from ending in a constraint error the publisher cannot read.
     */
    fun myItems(): List<UiPublishedItem> =
        when (val result = submissions.myItems()) {
            is StoreResult.Ok -> result.value.map {
                UiPublishedItem(
                    slug = it.slug,
                    title = it.title,
                    status = it.status,
                    publishedVersion = it.publishedVersion,
                    suggestedVersion = nextVersionAfter(it.highestVersion),
                    iconPath = it.iconPath,
                    summary = it.summary,
                    description = it.description,
                    category = it.category,
                    tags = it.tags,
                    screenshots = it.screenshots,
                    hiddenByOwner = it.hiddenByOwner,
                    translations = it.translations.mapValues { (_, t) ->
                        dev.ide.ui.backend.UiListingText(t.title, t.summary, t.description)
                    },
                )
            }
            else -> emptyList()
        }

    private fun Map<String, dev.ide.ui.backend.UiListingText>.toListingTexts(): Map<String, dev.ide.store.ListingText> =
        mapValues { (_, t) ->
            dev.ide.store.ListingText(
                t.title?.trim()?.takeIf { it.isNotEmpty() },
                t.summary?.trim()?.takeIf { it.isNotEmpty() },
                t.description?.trim()?.takeIf { it.isNotEmpty() },
            )
        }.filterValues { !it.isEmpty }

    fun withdraw(itemId: String, version: String, reason: String? = null): Boolean =
        submissions.withdraw(itemId, version, reason) is StoreResult.Ok

    /** Null when the submission is gone; otherwise the sentence the backend wrote for the publisher. */
    fun delete(itemId: String, version: String): String? =
        when (val result = submissions.deleteSubmission(itemId, version)) {
            is StoreResult.Ok -> null
            is StoreResult.Unavailable -> result.reason
            is StoreResult.Failed -> result.message
        }

    /** Null when the listing is hidden (or shown again); otherwise the sentence the backend wrote. */
    fun setHidden(itemId: String, hidden: Boolean): String? =
        when (val result = submissions.setItemHidden(itemId, hidden)) {
            is StoreResult.Ok -> null
            is StoreResult.Unavailable -> result.reason
            is StoreResult.Failed -> result.message
        }

    /** Null when the listing and its files are gone; otherwise the sentence the backend wrote. */
    fun deleteItem(itemId: String): String? =
        when (val result = submissions.deleteItem(itemId)) {
            is StoreResult.Ok -> null
            is StoreResult.Unavailable -> result.reason
            is StoreResult.Failed -> result.message
        }

    // ---- the account's own profile ----

    fun profile(): dev.ide.store.StorePublisherProfile? =
        (submissions.myProfile() as? StoreResult.Ok)?.value

    /**
     * [account] with what the publisher row knows about it filled in.
     *
     * A session says who you are and nothing else: the handle, the display name and — the one that
     * decides whether a surface exists at all — whether this account moderates the store are all on the
     * publisher row. The profile read is the only round trip that already happens on sign-in, so it
     * answers all of them and the app needs no second call.
     *
     * Shared rather than written per host because forgetting one field here is silent and specific: drop
     * [StoreAccount.isAdmin] and a real moderator is told the store will not let them moderate; drop the
     * handle and their own profile renders nameless. Each host adds only what is genuinely its own (the
     * Android one binds its push device first), and the mapping is decided once.
     */
    fun adopt(account: dev.ide.store.StoreAccount): dev.ide.store.StoreAccount {
        val profile = profile() ?: return account
        return account.copy(
            handle = profile.handle,
            displayName = profile.displayName,
            avatarUrl = profile.avatarUrl ?: account.avatarUrl,
            verified = profile.verified,
            isAdmin = profile.isModerator,
        )
    }

    /** Null when saved; otherwise the message to show, which the backend wrote for a person to read. */
    fun saveProfile(
        handle: String,
        displayName: String,
        bio: String?,
        location: String?,
        linkUrl: String?,
    ): String? = when (val result = submissions.saveProfile(handle, displayName, bio, location, linkUrl)) {
        is StoreResult.Ok -> null
        is StoreResult.Unavailable -> result.reason
        is StoreResult.Failed -> result.message
    }

    /** Null when the answer is not known, which the form treats as "not yet" rather than as "taken". */
    fun handleAvailable(handle: String): Boolean? =
        (submissions.handleAvailable(handle) as? StoreResult.Ok)?.value

    private fun PackagedProject.toUi(rootPath: String) = UiPackagedProject(
        rootPath = rootPath,
        fileCount = fileCount,
        totalBytes = totalBytes,
        sha256 = sha256,
        excluded = excluded,
        archivePath = archivePath,
    )

    /**
     * Map the backend's status text onto the UI's states.
     *
     * `pending` is the only one the submit path produces today; the rest exist because a moderator sets
     * them later and this list has to render whatever comes back. An unknown value maps to SUBMITTED
     * rather than failing: a new server-side status must not blank the card.
     */
    private fun statusOf(status: String): UiSubmissionStatus = when (status.lowercase()) {
        "approved", "published" -> UiSubmissionStatus.PUBLISHED
        "rejected" -> UiSubmissionStatus.REJECTED
        "changes_requested" -> UiSubmissionStatus.CHANGES_REQUESTED
        "building" -> UiSubmissionStatus.BUILDING
        else -> UiSubmissionStatus.SUBMITTED
    }

    companion object {
        /** Prefixes of the temp files this class (and the packager behind it) writes. */
        internal val TEMP_PREFIXES = listOf("ca-submission-", "ca-store-icon-")

        /** How old a leftover temp file must be before the sweep removes it: no upload takes a day. */
        internal const val STALE_TEMP_MS = 24L * 60 * 60 * 1000

        /** Set once the startup sweep has been started, so a rebuilt engine does not start another. */
        private var swept = false
        private val sweepLock = dev.ide.store.impl.platform.StoreLock()

        /**
         * Remove what earlier runs left in the temp directory, once per process, off the caller's thread.
         *
         * Released builds never deleted a packed zip or an icon, so devices already carry some. Only files
         * older than [STALE_TEMP_MS] go: a younger one may belong to a submit in flight right now.
         */
        private fun sweepOnce() {
            val first = sweepLock.withLock { if (swept) false else { swept = true; true } }
            if (!first) return
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + storeIo).launch {
                runCatching {
                    val dir = dev.ide.store.impl.platform.parentPath(
                        dev.ide.store.impl.platform.StoreFs.tempPath("ca-sweep-", ""),
                    ) ?: return@runCatching
                    sweepStaleTemp(dir, dev.ide.store.impl.platform.nowMillis())
                }
            }
        }

        /** Delete this class's temp files in [dir] last modified more than [STALE_TEMP_MS] before [now]. */
        internal fun sweepStaleTemp(dir: String, now: Long): Int {
            var removed = 0
            for (name in dev.ide.store.impl.platform.StoreFs.list(dir)) {
                if (TEMP_PREFIXES.none { name.startsWith(it) }) continue
                val path = dev.ide.store.impl.platform.joinPath(dir, name)
                if (!dev.ide.store.impl.platform.StoreFs.isFile(path)) continue
                val modified = dev.ide.store.impl.platform.StoreFs.modifiedMillis(path)
                if (modified <= 0 || now - modified < STALE_TEMP_MS) continue
                if (dev.ide.store.impl.platform.StoreFs.delete(path)) removed++
            }
            return removed
        }

        /**
         * The newest submission per listing, by version code.
         *
         * What "newest" has to mean when a decision arrives late: a rejection the publisher has already
         * answered by sending a higher version is not news, and announcing it at the moment they sent that
         * version reads as a decision on the new one.
         */
        fun newestPerItem(subs: List<UiStoreSubmission>): Map<String, String?> =
            subs.groupBy { it.itemId }.mapValues { (_, versions) ->
                versions.maxByOrNull { versionCodeOf(it.version) }?.version
            }

        /**
         * `X.Y.Z` as one sortable number, so "which of these did they send last" is a comparison rather
         * than a three-way parse at every call site.
         *
         * The same shape the store computes into `version_code`, components clamped to three digits, so
         * the answer here and the answer the database sorts by cannot disagree.
         */
        internal fun versionCodeOf(version: String): Int {
            val parts = version.split('.')
            val major = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 999) ?: 0
            val minor = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 999) ?: 0
            val patch = parts.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 999) ?: 0
            return major * 1_000_000 + minor * 1_000 + patch
        }

        /**
         * One step past [version], as the next submission for that item.
         *
         * A patch bump, since that is what a re-publish of the same project usually is, and the publisher
         * can still type something else. Each component is capped at 999 by the store's version code
         * (`major * 1_000_000 + minor * 1_000 + patch`), so a full field rolls into the next one rather
         * than producing a version that sorts BELOW the one it follows. Nothing parseable, or nothing sent
         * yet, starts at 1.0.0.
         */
        internal fun nextVersionAfter(version: String?): String {
            val parts = version.orEmpty().split('.')
            val major = parts.getOrNull(0)?.toIntOrNull() ?: return "1.0.0"
            val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
            val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0
            return when {
                patch < 999 -> "$major.$minor.${patch + 1}"
                minor < 999 -> "$major.${minor + 1}.0"
                else -> "${major + 1}.0.0"
            }
        }
    }
}
