package dev.ide.store.bridge

import dev.ide.store.PendingSubmission
import dev.ide.store.StoreModerationService
import dev.ide.store.StoreResult
import dev.ide.store.impl.platform.StoreFs
import dev.ide.store.impl.platform.joinPath
import dev.ide.store.impl.platform.sha256Hex
import dev.ide.ui.backend.UiListingEdit
import dev.ide.ui.backend.UiListingState
import dev.ide.ui.backend.UiModeratedItem
import dev.ide.ui.backend.UiModeratedReport
import dev.ide.ui.backend.UiModeratedVersion
import dev.ide.ui.backend.UiModerationQueue
import dev.ide.ui.backend.UiPendingSubmission
import dev.ide.ui.backend.UiReportedContent
import dev.ide.ui.backend.UiSubmissionFile
import dev.ide.ui.backend.UiSubmissionListing
import dev.ide.ui.backend.UiSubmissionSubmitter

/**
 * Moderation, engine-side.
 *
 * Its own class for the same reason as [StoreAccounts] and [StoreSubmissions]: it depends on the
 * moderation port and nothing else in the IDE, so what is worth testing — which proposed edits are real
 * changes, how a refusal is reported, what a version id resolves to — is testable with no project, engine
 * or host.
 *
 * It holds the queue it last read, because a decision is taken against a version the screen is looking at
 * and the port needs the whole submission (its storage path, its screenshots, its slug) to act on it. The
 * UI hands back an id; resolving that id to the row it came from is this class's job, and a stale id is a
 * "reload the queue" message rather than a null nobody can interpret.
 */
class StoreModeration(
    private val moderation: StoreModerationService,
    private val extractor: dev.ide.store.impl.PayloadExtractor = dev.ide.store.impl.PayloadExtractor(),
) {

    fun available(): Boolean = moderation.moderationAvailable()

    /**
     * Whether the signed-in account moderates.
     *
     * Read during composition, so it must not go to the network on the calling thread: the port caches the
     * answer per account and only the first call after a sign-in costs anything. That first call is made
     * from the profile read, which is already off the main thread.
     */
    fun isModerator(): Boolean = available() && moderation.amIModerator()

    /**
     * The last queue read, so a decision can find the row behind an id the UI handed back.
     *
     * Guarded rather than concurrent-by-type: `ConcurrentHashMap` is JVM-only and this runs on iOS too.
     * The queue is read on one dispatcher and acted on from the UI, so the two do meet.
     */
    private val known = HashMap<String, PendingSubmission>()
    private val knownLock = dev.ide.store.impl.platform.StoreLock()

    /** Drop the last queue read, for an account switch: the rows were the other account's to act on. */
    fun forgetQueue() = knownLock.withLock { known.clear() }

    fun queue(): UiModerationQueue {
        if (!available()) return UiModerationQueue(error = "Moderation is not available in this build")
        return when (val result = moderation.queue()) {
            is StoreResult.Ok -> {
                // Both lists, because a decision can be taken on a row from either: `recent` is where a
                // moderator looks when they want to see what they just did.
                knownLock.withLock {
                    (result.value.pending + result.value.recent).forEach { known[it.versionId] = it }
                }
                UiModerationQueue(
                    pending = result.value.pending.map { it.toUi() },
                    recent = result.value.recent.map { it.toUi() },
                    pendingCount = result.value.pendingCount,
                )
            }
            is StoreResult.Unavailable -> UiModerationQueue(error = result.reason)
            is StoreResult.Failed -> UiModerationQueue(error = result.message)
        }
    }

    /** Null when it went; otherwise the sentence to show, written by the backend for a person to read. */
    fun approve(versionId: String, note: String?, clearIconIfMissing: Boolean): String? {
        val submission = knownLock.withLock { known[versionId] } ?: return STALE
        return message(moderation.approve(submission, note, clearIconIfMissing))
    }

    fun reject(versionId: String, note: String): String? {
        val submission = knownLock.withLock { known[versionId] } ?: return STALE
        return message(moderation.reject(submission, note))
    }

    fun reports(): List<UiReportedContent> =
        when (val result = moderation.reports()) {
            is StoreResult.Ok -> result.value.map {
                UiReportedContent(
                    reportId = it.reportId,
                    reason = it.reason,
                    detail = it.detail,
                    itemSlug = it.itemSlug,
                    itemTitle = it.itemTitle,
                    isItemReport = it.isItemReport,
                    reviewAuthorId = it.reviewAuthorId,
                    reviewStars = it.reviewStars,
                    reviewText = it.reviewText,
                    reviewHidden = it.reviewStatus == "hidden",
                    itemState = it.itemStatus?.let { s -> listingState(s, it.itemHoldKind) },
                    itemOpenReports = it.itemOpenReports,
                    isPublisherReport = it.isPublisherReport,
                    publisherHandle = it.publisherHandle,
                    publisherName = it.publisherName,
                    publisherBanned = it.publisherBanned,
                )
            }
            else -> emptyList()
        }

    fun resolveReport(reportId: String, actioned: Boolean): String? =
        message(moderation.resolveReport(reportId, actioned))

    fun item(slug: String): UiModeratedItem? =
        (moderation.item(slug) as? StoreResult.Ok)?.value?.let { m ->
            UiModeratedItem(
                slug = m.slug,
                title = m.title,
                state = listingState(m.status, m.holdKind),
                holdReason = m.holdReason,
                purgeAtMs = m.purgeAt?.let { parseInstantMs(it) },
                editorsChoice = m.editorsChoice,
                publisherHandle = m.publisherHandle,
                publisherName = m.publisherName,
                publisherBanned = m.publisherBanned,
                publisherVerified = m.publisherVerified,
                versions = m.versions.map { UiModeratedVersion(it.version, it.versionCode, it.current) },
                openReports = m.openReports.map { UiModeratedReport(it.reason, it.detail) },
            )
        }

    fun setEditorsChoice(slug: String, on: Boolean): String? = message(moderation.setEditorsChoice(slug, on))

    fun archive(slug: String, archived: Boolean, reason: String?): String? =
        message(moderation.archive(slug, archived, reason))

    fun remove(slug: String, reason: String): String? = message(moderation.remove(slug, reason))

    fun rollback(slug: String, versionCode: Int, reason: String): String? =
        message(moderation.rollback(slug, versionCode, reason))

    fun setPublisherBanned(handle: String, banned: Boolean): String? =
        message(moderation.setPublisherBanned(handle, banned))

    fun setPublisherVerified(handle: String, verified: Boolean): String? =
        message(moderation.setPublisherVerified(handle, verified))

    /** The backend's listing status (and why an unlisted one is held) as the UI's state. */
    private fun listingState(status: String, holdKind: String?): UiListingState = when (status) {
        "approved" -> UiListingState.LISTED
        "unlisted" -> if (holdKind == "reports") UiListingState.HELD_FOR_REPORTS else UiListingState.ARCHIVED
        "removed" -> UiListingState.REMOVED
        else -> UiListingState.OTHER
    }

    fun setReviewHidden(itemSlug: String, authorId: String, hidden: Boolean): String? =
        message(moderation.setReviewHidden(itemSlug, authorId, hidden))

    /** Fetch a private submission image to [intoPath]. The caller owns the cache path and its naming. */
    fun downloadSubmissionImage(storagePath: String, intoPath: String): Boolean =
        moderation.downloadObject("store-uploads", storagePath, intoPath) is StoreResult.Ok

    /**
     * Put a pending submission on disk as a project a moderator can open and read.
     *
     * Fetched from the private uploads bucket with the moderator's session, checked against the sha256 the
     * row recorded (the download itself does not check), and unpacked through the install path's
     * [dev.ide.store.impl.PayloadExtractor] — so the same zip-slip, size and shape checks gate an archive
     * nobody has vetted yet, and executables and build output are dropped exactly as an install drops them.
     *
     * It deliberately stops there. Nothing is built or run: a one-tap download-build-run chain is what Play's
     * DDL scorer rejected in versionCode 94 (13d41a0ce). Opening it and choosing to build are the moderator's
     * own later steps, the same separation an ordinary store install has.
     *
     * The directory is `review-{slug}-{version}` and is REPLACED by a second download (deleted through the
     * extractor's own [dev.ide.store.impl.PayloadExtractor.safeName], which folds the version's dots, so the
     * delete matches the directory that is really there). It does not count an install: that counter ranks
     * the trending chart. Failures come back as sentences, because they are review findings.
     */
    fun checkOut(versionId: String, projectsRoot: String, adopt: (String) -> Boolean): Checkout {
        val submission = knownLock.withLock { known[versionId] } ?: return Checkout(message = STALE)
        if (submission.status != "pending") {
            return Checkout(message = "Only a submission waiting for review can be downloaded here.")
        }
        val archive = StoreFs.tempPath("ca-review-", ".zip")
        try {
            when (val got = moderation.downloadObject("store-uploads", submission.storagePath, archive)) {
                is StoreResult.Ok -> Unit
                is StoreResult.Unavailable -> return Checkout(message = got.reason)
                is StoreResult.Failed -> return Checkout(message = got.message)
            }
            val expected = submission.sha256?.lowercase()
            if (expected != null) {
                val bytes = StoreFs.readBytes(archive)
                    ?: return Checkout(message = "The downloaded archive could not be read")
                if (sha256Hex(bytes) != expected) {
                    return Checkout(message = "The archive does not match the checksum it was submitted with. That alone is a reason to reject.")
                }
            }
            val name = "review-${submission.listing.slug}-${submission.version}"
            val existing = joinPath(projectsRoot, dev.ide.store.impl.PayloadExtractor.safeName(name))
            if (StoreFs.exists(existing)) StoreFs.deleteRecursively(existing)
            val dir = when (val extracted = extractor.extract(archive, projectsRoot, name)) {
                is StoreResult.Ok -> extracted.value
                is StoreResult.Unavailable -> return Checkout(message = extracted.reason)
                is StoreResult.Failed -> return Checkout(message = extracted.message)
            }
            if (!adopt(dir)) {
                StoreFs.deleteRecursively(dir)
                return Checkout(message = "That archive is not a project CodeAssist can open, which is worth rejecting for.")
            }
            return Checkout(rootPath = dir)
        } finally {
            StoreFs.delete(archive)
        }
    }

    /** Where a review copy landed, or why there is none. Exactly one is set. */
    data class Checkout(val rootPath: String? = null, val message: String? = null)

    private fun <T> message(result: StoreResult<T>): String? = when (result) {
        is StoreResult.Ok -> null
        is StoreResult.Unavailable -> result.reason
        is StoreResult.Failed -> result.message
    }

    private fun PendingSubmission.toUi() = UiPendingSubmission(
        versionId = versionId,
        version = version,
        status = status,
        sizeBytes = sizeBytes,
        sha256 = sha256,
        fileCount = fileCount.takeIf { it > 0 } ?: files.size,
        files = files.map { UiSubmissionFile(it.path, it.sizeBytes) },
        changelog = changelog,
        submittedAtMs = parseInstantMs(createdAt),
        reviewNote = reviewNote,
        screenshotPaths = screenshotPaths,
        iconPath = iconPath,
        edits = editsAgainst(listingPatch, listing),
        translations = proposedTranslations?.mapValues { (_, t) -> dev.ide.ui.backend.UiListingText(t.title, t.summary, t.description) },
        submitter = submitter?.let {
            UiSubmissionSubmitter(
                userId = it.userId,
                handle = it.handle,
                displayName = it.displayName,
                verified = it.verified,
                banned = it.banned,
            )
        },
        listing = UiSubmissionListing(
            slug = listing.slug,
            title = listing.title,
            summary = listing.summary,
            description = listing.description,
            category = listing.category,
            language = listing.language,
            tags = listing.tags,
            status = listing.status,
            iconPath = listing.iconPath,
            screenshots = listing.screenshots,
            installs = listing.installs,
            translations = listing.translations.mapValues { (_, t) -> dev.ide.ui.backend.UiListingText(t.title, t.summary, t.description) },
        ),
    )

    internal companion object {
        private const val STALE =
            "That submission is no longer in the queue you are looking at. Reload and try again."

        /**
         * The proposed edits that are actually changes.
         *
         * A patch may repeat what the listing already says — the publish form sends every field it showed,
         * and most of them come back unchanged — and a reviewer reading the listing back to itself learns
         * nothing. A blank proposal is not a change either: the backend reads an empty field as "leave it
         * alone", never as "remove the summary", so showing it as a deletion would misrepresent it.
         *
         * Ordered as the form presents them rather than by whatever order the JSON arrived in, so two
         * submissions of the same project read the same way.
         */
        internal fun editsAgainst(
            patch: Map<String, String>,
            listing: dev.ide.store.SubmissionListing,
        ): List<UiListingEdit> {
            if (patch.isEmpty()) return emptyList()
            val current = mapOf(
                "title" to listing.title,
                "summary" to listing.summary,
                "description" to listing.description,
                "category" to listing.category,
                "tags" to listing.tags.joinToString(", "),
            )
            return listOf("title", "summary", "description", "category", "tags").mapNotNull { field ->
                val proposed = patch[field]?.trim() ?: return@mapNotNull null
                val now = current[field]?.trim().orEmpty()
                // Tags are the one field whose empty proposal IS a change: a publisher removing their last
                // tag has nothing else to say it with, and the backend applies an empty array as written.
                if (proposed.isEmpty() && field != "tags") return@mapNotNull null
                if (proposed == now) return@mapNotNull null
                UiListingEdit(field, now, proposed)
            }
        }

        /**
         * An ISO-8601 timestamp as epoch millis, or 0.
         *
         * Postgres writes `2026-09-14T04:11:07.481123+00:00`, whose fractional second has six digits;
         * `Instant.parse` takes that. A value it cannot read is 0 rather than an exception, because a
         * timestamp is decoration on a queue card and a queue that will not load is not.
         */
        internal fun parseInstantMs(iso: String?): Long = parseIsoMillis(iso)
    }
}
