package dev.ide.core.backend

import dev.ide.core.BackendContext
import dev.ide.model.impl.ModelPersistence
import dev.ide.model.template.ProjectTemplate
import dev.ide.store.bridge.StoreAccounts
import dev.ide.store.bridge.StoreFeedCache
import dev.ide.store.bridge.StoreFeedMapper
import dev.ide.store.bridge.StoreMediaCache
import dev.ide.store.bridge.StoreInstallHistory
import dev.ide.store.bridge.StoreInstaller
import dev.ide.store.bridge.StoreLikes
import dev.ide.store.bridge.StoreModeration
import dev.ide.store.bridge.StoreReviews
import dev.ide.store.bridge.StoreSearchPaging
import dev.ide.store.bridge.StoreSubmissions
import dev.ide.store.bridge.storeIo
import kotlinx.coroutines.async
import dev.ide.store.bridge.StoreUpdates
import dev.ide.store.bridge.StoreUpdater
import dev.ide.store.bridge.StoreBaselines
import dev.ide.ui.backend.StoreService
import dev.ide.ui.backend.UiStoreCatalog
import dev.ide.ui.backend.UiStoreInstallResult
import dev.ide.ui.backend.UiStoreItem
import dev.ide.ui.backend.UiStoreItemKind
import dev.ide.ui.backend.UiInstallProgress
import dev.ide.ui.backend.UiInstallState
import dev.ide.ui.backend.UiSignInPhase
import dev.ide.ui.backend.UiStoreAccount
import dev.ide.ui.backend.UiStoreAuthState
import dev.ide.ui.backend.UiStoreFeed
import dev.ide.ui.backend.UiStoreSection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * [StoreService] for the home screen's Explore tab.
 *
 * Two sources, and the precedence between them is the whole design:
 *
 *  1. The **bundled** [ProjectTemplate]s. Always present, always work offline, and the only content a
 *     build with no store endpoint has.
 *  2. The **remote** catalog, via [source]. When reachable it supplies the server-driven feed — modes,
 *     shelf ordering, charts — and *overlays* the bundled items by id rather than duplicating them.
 *
 * A remote failure is never an error state here. [feed] returns null and the caller falls back to
 * [catalog]'s bundled shelves, because "we cannot reach the store" and "nobody has published anything"
 * are opposite claims and must not render the same screen.
 *
 * The last good feed is cached on disk, so a cold launch offline shows content immediately instead of a
 * spinner.
 */
internal class StoreBackend(
    private val ctx: BackendContext,
    private val source: dev.ide.store.StoreCatalogSource = dev.ide.store.StoreCatalogSource.Unconfigured,
    private val accounts: dev.ide.store.StoreAccountService = dev.ide.store.StoreAccountService.Unsupported,
    private val submissions: dev.ide.store.StoreSubmissionService =
        dev.ide.store.StoreSubmissionService.Unsupported,
    /** Told when a submission's review state changes or an install ends. Null in tests and on hosts with no storage. */
    private val notifications: NotificationCenter? = null,
    private val moderationService: dev.ide.store.StoreModerationService =
        dev.ide.store.StoreModerationService.Unsupported,
    private val reviewService: dev.ide.store.StoreReviewService =
        dev.ide.store.StoreReviewService.Unsupported,
) : StoreService {

    private fun templates(): List<ProjectTemplate> =
        ctx.servicesOrNull?.projectTemplates() ?: ctx.manager?.projectTemplates() ?: emptyList()

    override fun storeAvailable(): Boolean = templates().isNotEmpty()

    override suspend fun catalog(): UiStoreCatalog = withContext(Dispatchers.Default) {
        val (sampleTemplates, starterTemplates) = templates().partition { isSample(it) }
        val starters = starterTemplates.map { toItem(it, UiStoreItemKind.Template) }
        val samples = sampleTemplates.map { toItem(it, UiStoreItemKind.Sample) }
        // Featured = the curated highlights, falling back to the first few starters so the carousel is
        // never empty on a host that contributes its own (uncurated) templates.
        val featured = starters.filter { it.featured }.ifEmpty { starters.take(3) }
        val categories = buildList {
            (starters + samples).map { it.category }.distinct().forEach(::add)
            add(CATEGORY_COMMUNITY)
        }
        val sections = listOf(
            UiStoreSection("templates", "Starter templates", "Spin up a new project from a curated scaffold", starters),
            UiStoreSection("samples", "Sample projects", "Complete, documented example apps you can build and run", samples),
            UiStoreSection("community", "Community", "Projects shared by the community", emptyList()),
        )
        UiStoreCatalog(featured = featured, categories = categories, sections = sections)
    }

    /**
     * One page of search, over the remote catalogue and the bundled templates together.
     *
     * The two sources page differently, so they are combined rather than interleaved: the bundled
     * templates are a fixed local list and ride on the first page only, ahead of the remote hits,
     * while [offset] counts purely within the remote result set. Anything else would need a cursor that
     * means two things at once.
     *
     * A bundled template the store also publishes is dropped from the bundled half when the same page
     * carries its remote row, because the remote row IS that template with the store's metadata over it
     * ([StoreFeedMapper] overlays them by id) and the two would otherwise read as two projects.
     *
     * With no remote store the bundled list is the whole result and is paged locally, so the caller's
     * scroll behaves the same either way.
     */
    override suspend fun searchPage(
        query: String,
        category: String?,
        offset: Int,
        limit: Int,
    ): dev.ide.ui.backend.UiStoreSearchPage {
        val local = withContext(Dispatchers.Default) { bundledMatches(query, category) }
        if (!source.configured()) return StoreSearchPaging.local(local, offset, limit)
        val result = withContext(storeIo) {
            source.search(
                dev.ide.store.StoreQuery(
                    text = query.trim(),
                    // Lowercased because the store's categories are slugs and the column is matched
                    // exactly: a caller that had only the bundled catalog to go on passes a display name
                    // ("Kotlin"), and an unnormalised one matches nothing at all rather than narrowing.
                    category = category?.lowercase(),
                    limit = limit,
                    offset = offset,
                ),
                source.appBuild ?: 0,
            )
        }
        return StoreSearchPaging.page(local, result, bundledBySlug(), offset, limit)
    }

    /**
     * The categories a search filters by: the store's own list, or the bundled catalog's.
     *
     * The store's slugs are what [searchPage] sends, so a tile that says "Android apps" has to carry
     * `android-apps` to filter anything. With no remote store the bundled categories are their own ids,
     * which is what the local filter matches on.
     */
    override suspend fun searchCategories(): List<dev.ide.ui.backend.UiStoreCategory> {
        if (source.configured()) {
            val remote = withContext(storeIo) { source.categories() }
            if (remote is dev.ide.store.StoreResult.Ok && remote.value.isNotEmpty()) {
                return remote.value.map { (slug, title) -> dev.ide.ui.backend.UiStoreCategory(slug, title) }
            }
        }
        return withContext(Dispatchers.Default) {
            catalog().categories.map { dev.ide.ui.backend.UiStoreCategory(it, it) }
        }
    }

    /** The bundled templates matching a query, in the order the catalog lists them. */
    private fun bundledMatches(query: String, category: String?): List<UiStoreItem> {
        val all = templates().map { toItem(it, if (isSample(it)) UiStoreItemKind.Sample else UiStoreItemKind.Template) }
        val q = query.trim().lowercase()
        return all.filter { item -> matchesCategory(item, category) && matchesQuery(item, q) }
    }

    /**
     * The server-driven Explore feed, or null when there is no remote store to ask.
     *
     * Order of attempts: memo, network, then the on-disk cache. A cached feed is marked
     * [UiStoreFeed.fromCache] so the UI can say so rather than presenting stale ranks as live.
     *
     * Memoized, and the memo is the point: the Store tab is a tab, so the screen leaves composition every
     * time the reader looks at their projects, so "fetch when the screen appears" was a full request per
     * visit, and the deep-link lookup made a second one of its own. The window is short, because the feed
     * is ranked content that moves; a feed that came off the disk cache is held for much less than that,
     * since the only reason it is being shown is that the network was down a moment ago.
     *
     * The lock is held across the fetch on purpose: two screens asking at once make one request and share
     * the answer, rather than racing to write the same cache file.
     */
    override suspend fun feed(seedItemId: String?, refresh: Boolean): UiStoreFeed? {
        // The caller rarely knows a seed (the Explore route has none to give), so fall back to the
        // device's own most recent install. Without this the personalized shelf is unreachable in the
        // shipping app however well the server computes it, which is what it was. Read on the store's own
        // dispatcher: it comes off disk.
        if (!source.configured()) return null
        val seed = seedItemId ?: withContext(storeIo) { history.mostRecent() }
        return feedCache.feed(seed, refresh)
    }

    /**
     * Count one install, deduplicated server-side by the anonymous install id.
     *
     * Never throws, but it does **block** on a short HTTP POST, so it has to be called from a background
     * context. [install] does the counting itself, from the IO context, which is the only place it should
     * happen: the count belongs to a finished install, not to a tap.
     */
    override fun recordInstall(id: String) {
        // Remembered before the network call and regardless of it: the seed is about this device, and a
        // store that cannot be reached is exactly when the cached feed still needs one.
        history.remember(id)
        // The install count on the card just changed, and so did the seed the personalized shelf is built
        // from, so the memoized feed is now describing the store as it was before this install.
        feedCache.clear()
        if (!source.configured()) return
        val installId = ctx.manager?.preference(INSTALL_ID_PREF) ?: return
        runCatching { source.recordInstall(id, installId) }
    }

    /**
     * The feed, its disk cache and the payload coordinates it carries.
     *
     * Shared with the iOS host: the ordering (memo, network, cache), the `fromCache` marking and the
     * "null is not an empty store" rule are the same wherever the app runs.
     */
    private val feedCache = StoreFeedCache(
        source = source,
        cachePath = { ctx.manager?.storageRoot?.let { java.io.File(it.toFile(), "store/explore-feed.json").absolutePath } },
        bundled = { bundledBySlug() },
    )

    /** Beside the feed cache it is read with, because the two are read on the same request. */
    private val history = StoreInstallHistory {
        ctx.manager?.storageRoot?.let { java.io.File(it.toFile(), "store/installed.txt").absolutePath }
    }

    // ---- likes, and the Saved shelf they back ----

    /**
     * The same preference key the UI's local list already used, so an existing device's saves survive this
     * becoming an account-backed feature instead of silently starting empty.
     */
    private val likeStore = StoreLikes(
        reviews = reviewService,
        readLocal = {
            // Both separators: the UI's former local-only list wrote this same preference newline-separated,
            // and reading one of those as a single id would turn someone's whole saved shelf into one
            // nonexistent entry. The first write normalises it to commas.
            ctx.manager?.preference(LIKES_PREF)?.split(',', '\n')?.map { it.trim() }
                ?.filter { it.isNotEmpty() }?.toSet().orEmpty()
        },
        writeLocal = { ids -> ctx.manager?.setPreference(LIKES_PREF, ids.joinToString(",")) },
    )

    override fun isLiked(itemId: String): Boolean = likeStore.isLiked(itemId)

    override suspend fun setLike(itemId: String, liked: Boolean): String? =
        withContext(storeIo) { likeStore.setLiked(itemId, liked) }

    override suspend fun likedItems(): Set<String> = withContext(storeIo) { likeStore.reconcile() }

    /**
     * The image caches, shared with the iOS host.
     *
     * Published art, a submission's private art and an avatar differ in bucket, authority and limits, and
     * the caching, the per-path lanes and the weekly avatar refresh are the same on every host.
     */
    private val media = StoreMediaCache(
        source = source,
        root = { ctx.manager?.storageRoot?.toFile()?.absolutePath },
        // By name, not by value: the moderation adapter is declared further down with the rest of the
        // moderation surface, and a property cannot read one that has not been initialised yet.
        moderation = { moderationState },
    )

    override suspend fun screenshotFile(storagePath: String): String? = media.screenshot(storagePath)

    /**
     * Home's announcements, kept on disk beside the feed and refreshed at most every few hours (see
     * [dev.ide.store.bridge.AnnouncementCache]). Signed in means a stored session, which is known without the
     * network and so does not change between a cold start's first frame and its restored session.
     */
    private val announcements = dev.ide.store.bridge.AnnouncementCache(
        source = source,
        cachePath = { ctx.manager?.storageRoot?.let { java.io.File(it.toFile(), "store/home-announcements.json").absolutePath } },
        signedIn = { runCatching { accounts.hasStoredSession() }.getOrDefault(false) },
    )

    override suspend fun homeAnnouncements(localeTag: String, allowNetwork: Boolean): List<dev.ide.ui.backend.UiAnnouncement> =
        announcements.announcements(localeTag, allowNetwork)

    override suspend fun announcementImage(src: String): String? = media.announcementImage(src)

    override suspend fun avatarFile(url: String): String? = media.avatar(url)

    // ---- publisher profiles ----

    override suspend fun publisherProfile(handle: String): dev.ide.ui.backend.UiPublisherProfile? =
        withContext(storeIo) {
            when (val result = reviewService.publisherProfile(handle)) {
                is dev.ide.store.StoreResult.Ok -> result.value?.let { p ->
                    dev.ide.ui.backend.UiPublisherProfile(
                        handle = p.handle,
                        displayName = p.displayName,
                        bio = p.bio,
                        avatarUrl = p.avatarUrl,
                        location = p.location,
                        linkUrl = p.linkUrl,
                        verified = p.verified,
                        followers = p.followers,
                        following = p.following,
                        joinedAt = p.joinedAt,
                        projectCount = p.projectCount,
                        totalInstalls = p.totalInstalls,
                        totalLikes = p.totalLikes,
                        averageRating = p.averageRating,
                        items = p.items.map { StoreFeedMapper.itemToUi(it) },
                    )
                }
                // A failure is a page that says why, not a missing publisher: "no such publisher" is
                // Ok(null) and must not be confused with "could not load".
                is dev.ide.store.StoreResult.Unavailable ->
                    dev.ide.ui.backend.UiPublisherProfile(handle, handle, error = result.reason)
                is dev.ide.store.StoreResult.Failed ->
                    dev.ide.ui.backend.UiPublisherProfile(handle, handle, error = result.message)
            }
        }

    override suspend fun setFollowing(handle: String, following: Boolean): String? = withContext(storeIo) {
        when (val result = reviewService.setFollowing(handle, following)) {
            is dev.ide.store.StoreResult.Ok -> null
            is dev.ide.store.StoreResult.Unavailable -> result.reason
            is dev.ide.store.StoreResult.Failed -> result.message
        }
    }

    // ---- launch notification ----

    override fun launchNotificationEnabled(): Boolean =
        ctx.manager?.preference(LAUNCH_NOTIFY_PREF) == "true"

    /**
     * Subscribe or unsubscribe from the "projects have arrived" broadcast.
     *
     * The preference is written only when the server accepted the change, so a switch that appears on
     * cannot mean a device the backend will never notify. Without a push token there is nothing to
     * subscribe — that is a real answer, not a failure to hide.
     */
    override suspend fun setLaunchNotification(enabled: Boolean): String? = withContext(storeIo) {
        val installId = ctx.manager?.preference(INSTALL_ID_PREF)
            ?: return@withContext "This build has no install id to register"
        val token = ctx.manager?.preference(PUSH_TOKEN_PREF)
            ?: return@withContext "Push isn't set up on this device yet"

        val topics = if (enabled) listOf(LAUNCH_TOPIC) else emptyList()
        when (val result = source.setTopics(installId, token, topics)) {
            is dev.ide.store.StoreResult.Ok -> {
                ctx.manager?.setPreference(LAUNCH_NOTIFY_PREF, enabled.toString())
                null
            }
            is dev.ide.store.StoreResult.Unavailable -> result.reason
            is dev.ide.store.StoreResult.Failed -> result.message
        }
    }

    // ---- ratings and reviews ----

    private val reviewState = StoreReviews(reviewService)

    override fun reviewsAvailable(): Boolean = reviewState.available()

    override fun translationAvailable(): Boolean = reviewState.translationAvailable()

    override suspend fun translateListing(itemId: String, target: String): dev.ide.ui.backend.UiTranslation =
        withContext(storeIo) { reviewState.translateListing(itemId, target) }

    override suspend fun listingTranslation(itemId: String, lang: String): dev.ide.ui.backend.UiListingText? =
        withContext(storeIo) {
            (source.listingTranslation(itemId, lang) as? dev.ide.store.StoreResult.Ok)?.value
                ?.let { dev.ide.ui.backend.UiListingText(it.title, it.summary, it.description) }
        }

    override suspend fun translateReview(
        itemId: String,
        authorId: String,
        target: String,
    ): dev.ide.ui.backend.UiTranslation = withContext(storeIo) { reviewState.translateReview(itemId, authorId, target) }

    override suspend fun reviews(
        itemId: String,
        sort: dev.ide.ui.backend.UiReviewSort,
        limit: Int,
        offset: Int,
    ): dev.ide.ui.backend.UiReviewPage =
        withContext(storeIo) { reviewState.page(itemId, sort, limit, offset) }

    override suspend fun rate(itemId: String, stars: Int, review: String?): String? = withContext(storeIo) {
        // The versions are context the reader never types but a publisher wants: which build of the IDE and
        // which release of the project the review is about.
        reviewState.rate(
            itemId = itemId,
            stars = stars,
            review = review,
            appVersion = source.appBuild?.toString(),
            itemVersion = versionOf(itemId),
        )
    }

    override suspend fun deleteMyReview(itemId: String): Boolean =
        withContext(storeIo) { reviewState.deleteMine(itemId) }

    override suspend fun voteReview(itemId: String, authorId: String, helpful: Boolean): String? =
        withContext(storeIo) { reviewState.vote(itemId, authorId, helpful) }

    override suspend fun replyToReview(itemId: String, authorId: String, body: String): String? =
        withContext(storeIo) { reviewState.reply(itemId, authorId, body) }

    override suspend fun deleteReply(itemId: String, authorId: String): String? =
        withContext(storeIo) { reviewState.deleteReply(itemId, authorId) }

    override suspend fun reportReview(
        itemId: String,
        authorId: String,
        reason: dev.ide.ui.backend.UiReportReason,
        detail: String?,
    ): String? = withContext(storeIo) { reviewState.report(itemId, authorId, reason, detail) }

    override suspend fun reportItem(
        itemId: String,
        reason: dev.ide.ui.backend.UiReportReason,
        detail: String?,
    ): String? = withContext(storeIo) { reviewState.reportItem(itemId, reason, detail) }

    override suspend fun reportPublisher(
        handle: String,
        reason: dev.ide.ui.backend.UiReportReason,
        detail: String?,
    ): String? = withContext(storeIo) { reviewState.reportPublisher(handle, reason, detail) }

    override suspend fun setReviewHidden(itemId: String, authorId: String, hidden: Boolean): String? =
        withContext(storeIo) { reviewState.setHidden(itemId, authorId, hidden) }

    /** The version the catalog last advertised for [itemId], when it said. */
    private fun versionOf(itemId: String): String? = feedCache.payload(itemId)?.version

    // ---- accounts ----
    //
    // Delegated: sign-in state depends on the account port and nothing else in the IDE, so it lives in a
    // class that can be built and tested without a project, an engine or a host.

    // Declared before [accountState] because that one restores a stored session as soon as it is built,
    // and the restore runs [adoptAccount], which reads the profile through this.
    private val submissionState = StoreSubmissions(
        submissions,
        // The publisher is never asked for an icon: their project already has one.
        launcherIcon = { rootPath -> ctx.manager?.launcherIconBytes(rootPath) },
    )

    private val accountState = StoreAccounts(accounts, source, onSignedIn = ::adoptAccount)

    /**
     * What a known account needs doing to it, once, on the thread that learned about it.
     *
     * The device binding is the important half. Registration for push runs anonymously (it has to: a
     * review decision has to reach a device whose user signed out days ago), so the device row carries no
     * account until this binds it, and a notification addressed to an account reaches nothing until then.
     *
     * The profile read is what gives the account a name: the publisher row holds the handle and display
     * name, the session does not, and asking for it creates one from the identity provider if this
     * account has never published.
     */
    private fun adoptAccount(account: dev.ide.store.StoreAccount): dev.ide.store.StoreAccount {
        claimLegacyListings(account.userId)
        bindPushDevice(account.userId)
        // Likewise the host's: which build this account is being used from (see BuildAttestor).
        runCatching {
            ctx.manager?.applicationContainer?.getServiceOrNull(dev.ide.core.BUILD_ATTESTOR)?.attest(account.userId)
        }
        // The profile half is shared with the iOS host: the fields it fills in (the handle, the name, and
        // whether this account moderates) are the same wherever the app runs, and the device binding
        // above is the only part that is this host's.
        return submissionState.adopt(account)
    }

    /**
     * Bind this device's push token to the signed-in account.
     *
     * Silent and idempotent. The token is written by the host when FCM hands it over, which can be after
     * a session is restored, so this is also called from the host once the token exists.
     */
    internal fun bindPushDevice(userId: String) {
        val manager = ctx.manager ?: return
        val token = manager.preference(PUSH_TOKEN_PREF) ?: return
        // Once per (token, account), not per launch: a session is restored on every cold start, and on a
        // phone that kills the IDE while the user runs their app that was hundreds of identical binds a day.
        // Only a confirmed bind is remembered; `false` means the device row is not registered yet.
        val pair = "$token|$userId"
        if (manager.preference(PUSH_BOUND_PREF) == pair) return
        val bound = runCatching { accounts.bindPushDevice(token) }.getOrNull()
        if ((bound as? dev.ide.store.StoreResult.Ok)?.value == true) manager.setPreference(PUSH_BOUND_PREF, pair)
    }

    override fun authProviders(): List<String> = accountState.authProviders()

    override fun authState(): kotlinx.coroutines.flow.StateFlow<UiStoreAuthState> = accountState.authState()

    /**
     * Ask the backend which providers to offer, then report them.
     *
     * Called when a sign-in surface opens rather than at startup: it is the only moment the answer matters,
     * and it means a provider enabled server-side appears on the next sheet open without an app release.
     */
    override suspend fun refreshAuthProviders(): List<String> = withContext(storeIo) {
        accountState.refreshProviders()
        accountState.authProviders()
    }

    override fun beginSignIn(provider: String): String? = accountState.beginSignIn(provider)

    override fun completeSignIn(redirect: String) = accountState.completeSignIn(redirect)

    override fun signOut() {
        ctx.manager?.setPreference(PUSH_BOUND_PREF, "")
        accountState.signOut()
    }

    // The push binding needs no reset on a switch: it is remembered per (token, account), so adopting the other
    // account binds the device to it, which is also why only the account in use gets review notifications.
    override suspend fun switchAccount(userId: String): String? = withContext(storeIo) {
        moderationState.forgetQueue()
        accountState.switchAccount(userId)
    }

    override fun removeSavedAccount(userId: String) {
        if (authState().value.account?.userId == userId) ctx.manager?.setPreference(PUSH_BOUND_PREF, "")
        accountState.removeSavedAccount(userId)
    }

    override fun cancelSignIn() = accountState.cancelSignIn()

    override fun accountDeletionAvailable(): Boolean = accounts.authAvailable()

    override suspend fun deleteAccount(): String? = withContext(storeIo) { accountState.deleteAccount() }

    // ---- submitting ----

    override fun submissionsAvailable(): Boolean = submissionState.available()

    override suspend fun packProject(rootPath: String): dev.ide.ui.backend.UiPackagedProject? =
        withContext(storeIo) { submissionState.pack(rootPath) }

    override suspend fun packFailure(rootPath: String): String? = submissionState.packError(rootPath)

    override suspend fun submitCategories(): List<Pair<String, String>> = withContext(storeIo) {
        when (val result = source.categories()) {
            is dev.ide.store.StoreResult.Ok -> result.value
            // No list means the form cannot offer a valid slug, so it offers none rather than guessing.
            else -> emptyList()
        }
    }

    override suspend fun submit(
        draft: dev.ide.ui.backend.UiSubmissionDraft,
        packaged: dev.ide.ui.backend.UiPackagedProject,
    ): dev.ide.ui.backend.UiSubmitResult = withContext(storeIo) {
        val result = submissionState.submit(draft, packaged, requiredPluginsOf(packaged.rootPath))
        result.submission?.let { sub ->
            // Remember which listing this project belongs to, so the next publish of it offers an update
            // rather than a second listing. Here because this is the only place that holds both halves:
            // the screen knows the project, the backend knows the slug it was published under.
            ctx.manager?.setPreference(listingKey(packaged.rootPath, authState().value.account?.userId), sub.itemId)
            // Keyed on the item and version, so re-submitting the same version updates the entry rather
            // than stacking a second one, and a later review decision replaces this with its outcome.
            notifications?.post(
                kind = dev.ide.ui.backend.UiNotificationKind.STORE_SUBMISSION,
                title = "${draft.title} ${sub.version} is in review",
                body = "A moderator reviews every submission. Nothing is public until it is approved.",
                target = dev.ide.ui.backend.UiNotificationTarget.Submissions,
                key = "submission:${sub.itemId}:${sub.version}",
            )
        }
        result
    }

    /**
     * The account's submissions, and a notification for anything whose state changed since last time.
     *
     * The change has to be noticed here because there is nothing to push it: a review happens on someone
     * else's schedule, days later, with the app closed. Comparing on each read is what turns that into
     * something the user finds out about at all.
     *
     * Only the newest submission per listing can produce one. Reading this list is what happens
     * immediately after publishing an update, and the approval of the version that update replaces is
     * usually being noticed for the first time right then: "your app is live" arriving one second after
     * sending a new version for review reads as a decision on that version, which it is not. The state is
     * still recorded, so the same decision cannot surface later either.
     */
    override suspend fun mySubmissions(): List<dev.ide.ui.backend.UiStoreSubmission> = withContext(storeIo) {
        val current = submissionState.mine()
        val newest = StoreSubmissions.newestPerItem(current)
        current.forEach { sub ->
            val seenKey = "store.submission.seen.${sub.itemId}.${sub.version}"
            // Blank is "never seen": the preference store can only write a key, so deleting a submission
            // blanks the one it left behind rather than removing it.
            val previous = ctx.manager?.preference(seenKey)?.takeIf { it.isNotEmpty() }
            if (previous == sub.status.name) return@forEach
            ctx.manager?.setPreference(seenKey, sub.status.name)
            // The first sighting of a submission this device did not create is not news; only a change
            // from a state we had already recorded is.
            if (previous == null) return@forEach
            // A decision the publisher has already answered by sending a newer version is not news either.
            if (newest[sub.itemId] != sub.version) return@forEach
            notifications?.post(
                kind = dev.ide.ui.backend.UiNotificationKind.STORE_SUBMISSION,
                title = submissionHeadline(sub),
                body = sub.note,
                target = dev.ide.ui.backend.UiNotificationTarget.Submissions,
                key = "submission:${sub.itemId}:${sub.version}",
            )
        }
        current
    }

    override suspend fun myPublishedItems(): List<dev.ide.ui.backend.UiPublishedItem> =
        withContext(storeIo) { submissionState.myItems() }

    override suspend fun listingSlugForProject(rootPath: String): String? = withContext(storeIo) {
        val manager = ctx.manager ?: return@withContext null
        val auth = authState().value
        val userId = auth.account?.userId
        if (userId != null) {
            manager.preference(listingKey(rootPath, userId))?.takeIf { it.isNotBlank() }?.let { return@withContext it }
        }
        // Remembered before accounts could be switched, so without saying whose listing it is. With one account
        // on the device it can only be that one's, and it is moved under it; with several it is not offered,
        // because offering one account another's listing to update ends in a refusal from the server.
        val legacy = manager.preference(listingKey(rootPath, null))?.takeIf { it.isNotBlank() } ?: return@withContext null
        when {
            userId == null -> legacy
            auth.saved.size <= 1 -> legacy.also {
                manager.setPreference(listingKey(rootPath, userId), it)
                manager.setPreference(listingKey(rootPath, null), "")
            }
            else -> null
        }
    }

    /**
     * Where a project's listing slug is remembered, per account: a project published by one account is not
     * the next account's to update. Null [userId] is the key every build before saved accounts wrote.
     *
     * The path itself is the key. `Properties` escapes what it has to on the way out and reverses it on
     * the way in, so a path with spaces or a colon in it round-trips, and a readable preferences file is
     * worth more here than a hash nobody can trace back to a project.
     */
    private fun listingKey(rootPath: String, userId: String?) =
        if (userId == null) "store.project.listing.$rootPath" else "store.project.listing.$userId.$rootPath"

    /**
     * Move the listings remembered before accounts could be switched under [userId], while it is the only account
     * saved here: then they can only be its own. Once a second account is saved that is no longer certain, and
     * [listingSlugForProject] stops offering them.
     */
    private fun claimLegacyListings(userId: String) {
        val manager = ctx.manager ?: return
        if (runCatching { accounts.savedAccounts().size }.getOrDefault(0) > 1) return
        val prefix = "store.project.listing."
        for (key in manager.preferenceKeys(prefix)) {
            val rest = key.removePrefix(prefix)
            if (ACCOUNT_KEYED.matches(rest)) continue
            val slug = manager.preference(key)?.takeIf { it.isNotBlank() } ?: continue
            val keyed = listingKey(rest, userId)
            if (manager.preference(keyed).isNullOrBlank()) manager.setPreference(keyed, slug)
            manager.setPreference(key, "")
        }
    }

    /** Blank out what this device remembers about [slug]: blank reads back as absent everywhere it is read. */
    private fun forgetListing(slug: String) {
        val manager = ctx.manager ?: return
        val stale = manager.preferenceKeys("store.project.listing.").filter { manager.preference(it) == slug } +
            manager.preferenceKeys("store.submission.seen.$slug.")
        manager.setPreferences(stale.associateWith { "" })
    }

    // ---- your own profile ----

    override suspend fun myProfile(): dev.ide.ui.backend.UiMyProfile? = withContext(storeIo) {
        val profile = submissionState.profile()
        // The profile is the first authenticated call the You screen makes, so it is where a session that
        // died while the app was open is noticed. Without this the screen keeps its signed-in state and
        // reports the account as unreachable, which sends the user looking at their connection.
        if (profile == null) accountState.recheckSession()
        profile?.also(::noticeVerification)?.let {
            dev.ide.ui.backend.UiMyProfile(
                handle = it.handle,
                displayName = it.displayName,
                bio = it.bio,
                location = it.location,
                linkUrl = it.linkUrl,
                avatarUrl = it.avatarUrl,
                verified = it.verified,
                followers = it.followers,
                publishedCount = it.publishedCount,
                pendingCount = it.pendingCount,
                totalInstalls = it.totalInstalls,
                totalLikes = it.totalLikes,
                averageRating = it.averageRating,
                isModerator = it.isModerator,
                moderationQueue = it.moderationQueue,
            )
        }
    }

    /**
     * Raise a notification the first time a profile read comes back verified.
     *
     * The push is the primary path and this is the same fallback [mySubmissions] is for a review decision:
     * verification is granted days later by someone else, and a device that was unreachable when the row
     * was claimed would otherwise never hear about it.
     *
     * Only a change from a state this device had already recorded counts. A first sighting is not news:
     * an account that was verified before this install existed did not just become verified.
     */
    private fun noticeVerification(profile: dev.ide.store.StorePublisherProfile) {
        // Keyed by account, matching the dedupe key the backend's own push carries, so a user who got both
        // sees one entry rather than the same sentence twice.
        val account = accounts.current()?.userId ?: profile.handle
        val seenKey = "$VERIFIED_SEEN_PREF$account"
        val previous = ctx.manager?.preference(seenKey)
        if (previous == profile.verified.toString()) return
        ctx.manager?.setPreference(seenKey, profile.verified.toString())
        if (previous != "false" || !profile.verified) return
        notifications?.post(
            kind = dev.ide.ui.backend.UiNotificationKind.SYSTEM,
            title = "You are verified",
            body = "Your projects now carry the verified tick in the store.",
            target = dev.ide.ui.backend.UiNotificationTarget.Screen("You"),
            key = "publisher:verified:$account",
        )
    }

    override suspend fun saveProfile(
        handle: String,
        displayName: String,
        bio: String?,
        location: String?,
        linkUrl: String?,
    ): String? = withContext(storeIo) {
        submissionState.saveProfile(handle, displayName, bio, location, linkUrl)
    }

    override suspend fun handleAvailable(handle: String): Boolean? = withContext(storeIo) {
        submissionState.handleAvailable(handle)
    }

    /**
     * What the change actually means, in the words a submitter would use.
     *
     * The version is named, as it is in the backend's own push. A publisher who has sent three versions
     * has three things this sentence could be about, and the one time it matters most is when a decision
     * about an older one arrives late.
     */
    private fun submissionHeadline(sub: dev.ide.ui.backend.UiStoreSubmission): String {
        val what = "${sub.projectName} ${sub.version}"
        return when (sub.status) {
            dev.ide.ui.backend.UiSubmissionStatus.PUBLISHED -> "$what is live in the store"
            dev.ide.ui.backend.UiSubmissionStatus.REJECTED -> "$what was not accepted"
            dev.ide.ui.backend.UiSubmissionStatus.CHANGES_REQUESTED -> "$what needs changes"
            dev.ide.ui.backend.UiSubmissionStatus.BUILDING -> "$what is being built"
            dev.ide.ui.backend.UiSubmissionStatus.SUBMITTED -> "$what is in review"
        }
    }

    override suspend fun withdrawSubmission(itemId: String, version: String, reason: String?): Boolean =
        withContext(storeIo) { submissionState.withdraw(itemId, version, reason) }

    /**
     * Delete a rejected or withdrawn submission.
     *
     * The remembered state goes with it, so a later submission of the same version number is judged on its
     * own: without that, resubmitting `1.0.1` after deleting a rejected `1.0.1` would compare against the
     * rejection and announce a decision the publisher never got.
     */
    override suspend fun deleteSubmission(itemId: String, version: String): String? = withContext(storeIo) {
        submissionState.delete(itemId, version).also { error ->
            if (error == null) ctx.manager?.setPreference("store.submission.seen.$itemId.$version", "")
        }
    }

    override suspend fun setListingHidden(itemId: String, hidden: Boolean): String? =
        withContext(storeIo) { submissionState.setHidden(itemId, hidden) }

    /**
     * Delete a listing for good.
     *
     * What this device remembers about it goes too: the projects that were published as it (so publishing
     * one again starts a new listing instead of offering an update to a slug that no longer exists) and the
     * review states last seen for its versions.
     */
    override suspend fun deleteListing(itemId: String): String? = withContext(storeIo) {
        submissionState.deleteItem(itemId).also { error ->
            if (error == null) forgetListing(itemId)
        }
    }

    // ---- moderation ----
    //
    // Delegated like the rest: [StoreModeration] depends on the moderation port alone, so which proposed
    // edits count as changes is testable without a project, an engine or a host.

    private val moderationState = StoreModeration(moderationService)

    override fun moderationAvailable(): Boolean = moderationState.available()

    /**
     * Whether the signed-in account moderates.
     *
     * Read during composition, so it answers from the session the sign-in already adopted rather than
     * asking anything: [adoptAccount] put the profile's answer on the account. That also means it is false
     * for the moment between a session being restored and its profile landing, which is correct — an entry
     * point that appeared before the app knew who was signed in would be a guess.
     */
    override fun isModerator(): Boolean =
        moderationState.available() && accountState.authState().value.account?.isAdmin == true

    override suspend fun reviewQueue(): dev.ide.ui.backend.UiModerationQueue =
        withContext(storeIo) { moderationState.queue() }

    override suspend fun approveSubmission(
        versionId: String,
        note: String?,
        clearIconIfMissing: Boolean,
    ): String? = withContext(storeIo) { moderationState.approve(versionId, note, clearIconIfMissing) }

    override suspend fun rejectSubmission(versionId: String, note: String): String? =
        withContext(storeIo) { moderationState.reject(versionId, note) }

    override suspend fun openReports(): List<dev.ide.ui.backend.UiReportedContent> =
        withContext(storeIo) { moderationState.reports() }

    override suspend fun resolveReport(reportId: String, actioned: Boolean): String? =
        withContext(storeIo) { moderationState.resolveReport(reportId, actioned) }

    override suspend fun moderatedItem(slug: String): dev.ide.ui.backend.UiModeratedItem? =
        withContext(storeIo) { moderationState.item(slug) }

    override suspend fun setEditorsChoice(slug: String, on: Boolean): String? =
        withContext(storeIo) { moderationState.setEditorsChoice(slug, on) }

    override suspend fun archiveItem(slug: String, archived: Boolean, reason: String?): String? =
        withContext(storeIo) { moderationState.archive(slug, archived, reason) }

    override suspend fun removeItem(slug: String, reason: String): String? =
        withContext(storeIo) { moderationState.remove(slug, reason) }

    override suspend fun rollbackItem(slug: String, versionCode: Int, reason: String): String? =
        withContext(storeIo) { moderationState.rollback(slug, versionCode, reason) }

    override suspend fun setPublisherBanned(handle: String, banned: Boolean): String? =
        withContext(storeIo) { moderationState.setPublisherBanned(handle, banned) }

    override suspend fun setPublisherVerified(handle: String, verified: Boolean): String? =
        withContext(storeIo) { moderationState.setPublisherVerified(handle, verified) }

    override suspend fun submissionImageFile(storagePath: String): String? =
        media.submissionImage(storagePath)

    override fun canCheckOutSubmissions(): Boolean = moderationState.available() && ctx.manager?.projectsRoot != null

    /**
     * A pending submission as a project in the workspace (see [StoreModeration.checkOut]). Adopted without
     * opening, and never built: opening is the UI's move once the moderator asks for it.
     */
    override suspend fun checkOutSubmission(versionId: String): dev.ide.ui.backend.UiSubmissionCheckout =
        withContext(storeIo) {
            val manager = ctx.manager
            val root = manager?.projectsRoot?.toFile()?.absolutePath
                ?: return@withContext dev.ide.ui.backend.UiSubmissionCheckout(message = "There is no projects folder to unpack into")
            val result = moderationState.checkOut(versionId, root) { dir ->
                // Paths.get, not Path.of: the latter is API 34 and this ships in an APK whose floor is 26.
                manager?.adoptProjectInPlace(java.nio.file.Paths.get(dir)) == true
            }
            dev.ide.ui.backend.UiSubmissionCheckout(result.rootPath, result.message)
        }

    /**
     * The bundled catalog keyed by the id a remote row would use, for the overlay.
     *
     * Keys are the bare template id (`sample-calculator`), matching `store_items.slug`, NOT the
     * `sample:`/`template:`-prefixed id the bundled [catalog] emits for its own rows.
     */
    private fun bundledBySlug(): Map<String, UiStoreItem> =
        templates().associate { t ->
            t.id.value to toItem(t, if (isSample(t)) UiStoreItemKind.Sample else UiStoreItemKind.Template)
        }

    /**
     * Download, verify and unpack a community project into the workspace.
     *
     * Templates and samples never reach here: the UI routes anything with a `templateId` through the
     * Create-Project flow, because that scaffold is already on the device.
     *
     * Counting happens last, and only on success. Counting a tap instead would inflate the very numbers
     * the trending chart ranks on, with the items that fail to install ranking highest.
     */
    override suspend fun install(id: String, args: Map<String, String>): UiStoreInstallResult = outlivingCaller {
        // The feed's coordinates when this item was on it; otherwise the store's own row for the slug, so a
        // project opened from a search or a profile installs as well as one opened from Explore.
        val payload = feedCache.payload(id)
            ?: withContext(storeIo) { storeUpdates.current(id)?.let(StoreInstaller.Payload::of) }
            ?: return@outlivingCaller UiStoreInstallResult(false, "That project has nothing to download yet")
        // The screens offer the plugin first; this is for any other way in (a link, an older screen). The
        // download would only be a project this IDE cannot open.
        missingPlugins(payload.requiredPlugins).firstOrNull()?.let { missing ->
            return@outlivingCaller UiStoreInstallResult(false, "This project needs the '$missing' plugin. Get it under Plugins, then install.")
        }
        installPayload(payload)
    }

    /**
     * Where installs and updates run: on the backend's own lifetime, not the caller's. They are started from a
     * listing's coroutine scope, and leaving the page cancelled the download itself, leaving the button on
     * Downloading. Now leaving only stops the caller waiting for the answer; the work carries on, its progress
     * still lands in [progressState], and coming back finds it running. Runs on the caller's dispatcher, as
     * the work did when it ran in the caller.
     */
    private suspend fun <T> outlivingCaller(block: suspend kotlinx.coroutines.CoroutineScope.() -> T): T {
        val dispatcher = kotlinx.coroutines.currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor] ?: storeIo
        return installWork.async(dispatcher, block = block).await()
    }

    private val installWork = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())

    /** Which of [ids] this device does not have, built in or installed, turned on or off. */
    private fun missingPlugins(ids: List<String>): List<String> {
        if (ids.isEmpty()) return emptyList()
        val present = ctx.manager?.env?.pluginCatalog?.all?.mapTo(HashSet()) { it.id } ?: return emptyList()
        return ids.filterNot { it in present }
    }

    /**
     * The installed plugins the project at [rootPath] needs, when it is the open project (the submit screen
     * publishes the open project). Empty when it is not open: there is no model to read them from, and a
     * listing that says nothing is no worse than one from before this was recorded.
     */
    private fun requiredPluginsOf(rootPath: String): List<String> = runCatching {
        val services = ctx.servicesOrNull ?: return emptyList()
        val env = ctx.manager?.env ?: return emptyList()
        val open = services.workspaceRoot.toRealPath()
        if (java.nio.file.Paths.get(rootPath).toRealPath() != open) return emptyList()
        val installed = env.installedPlugins.mapTo(HashSet()) { it.manifest.id }
        dev.ide.core.plugins.RequiredPlugins.of(services.store.workspace.projects, env.platform.extensions, installed)
    }.getOrDefault(emptyList())

    /** Unpack [payload] into a new project folder, and remember it (and its baseline) as this item's install. */
    private suspend fun installPayload(payload: StoreInstaller.Payload): UiStoreInstallResult {
        val id = payload.itemId
        val projectsRoot = ctx.manager?.projectsRoot?.toFile()
            ?: return UiStoreInstallResult(false, "There is no projects folder to install into")

        val manager = ctx.manager
        // Everything here, the counting included, stays on the IO context: recordInstall performs a
        // blocking POST, and this is called from a UI scope, so counting outside would run it on the main
        // thread — where it throws, gets swallowed, and the install silently never counts.
        //
        // ProjectManager.list() rescans on every call, so the unpacked project is already visible to the
        // picker; the UI only has to be told to ask again (CodeAssistAppState.refreshProjects).
        val before = progressState.value[id]
        return settleProgressOnAbort(id, before) { withContext(storeIo) {
            val result = installer.install(
                payload = payload,
                projectsRoot = projectsRoot.absolutePath,
                adopt = { dir ->
                    // Paths.get, not Path.of: the latter is API 34 and this code ships in the APK, whose
                    // floor is 26, so it would dex clean and throw NoSuchMethodError on most devices.
                    val ok = manager?.adoptProjectInPlace(java.nio.file.Paths.get(dir)) ?: false
                    if (ok) null else "That download isn't a project CodeAssist can open"
                },
                onProgress = { p -> progressState.value = progressState.value + (p.itemId to p) },
                // The archive is the base a later update merges the user's edits against.
                keepArchiveAt = storeUpdates.archivePath(id),
            )
            // Remembered with the directory it landed in, so the next launch still knows this item is on
            // the device and where. That is what turns its button into an Open that has something to open.
            if (result.success) {
                history.remember(id, result.rootPath)
                recordInstall(id)
                // What this install put on disk, so a later version can be recognised and, if the copy is left
                // untouched, applied in place. A failure only costs that: the install itself stands.
                result.rootPath?.let { root -> runCatching { storeUpdates.recordInstall(payload, root) } }
                cachedUpdates = null
            }
            // After everything else, and never able to fail the install it reports on.
            runCatching { notifications?.postInstallOutcome(id, payload.title, result) }
            result
        } }
    }

    /**
     * Runs an install or update so that an abort (the screen that started it left, cancelling its scope, or
     * the download threw) never leaves the item's button on Downloading for the rest of the session: the
     * entry goes back to what it was before, which the installer's own FAILED and INSTALLED reports already
     * do for every outcome it returns normally.
     */
    private suspend fun <T> settleProgressOnAbort(itemId: String, before: UiInstallProgress?, block: suspend () -> T): T {
        var done = false
        try {
            return block().also { done = true }
        } finally {
            if (!done) {
                val now = progressState.value[itemId]
                if (now?.state == UiInstallState.DOWNLOADING || now?.state == UiInstallState.IMPORTING) {
                    progressState.value = if (before == null) progressState.value - itemId else progressState.value + (itemId to before)
                }
            }
        }
    }

    // ---- updates to installed projects ----

    private val baselines = StoreBaselines {
        ctx.manager?.storageRoot?.let { java.io.File(it.toFile(), "store/baselines").absolutePath }
    }

    private val storeUpdates by lazy {
        StoreUpdates(
            source = source,
            baselines = baselines,
            updater = StoreUpdater(source),
            appBuild = { source.appBuild ?: 0 },
            toUi = { StoreFeedMapper.itemToUi(it, bundledBySlug()) },
        )
    }

    /** The last answer to [availableUpdates] and when it was taken: Home asks every time it is shown. */
    @Volatile private var cachedUpdates: Pair<Long, List<dev.ide.ui.backend.UiStoreUpdate>>? = null

    /** Where [itemId] is installed on this device, or null. */
    private fun installedRoot(itemId: String): String? =
        progressState.value[itemId]?.takeIf { it.state == UiInstallState.INSTALLED }?.rootPath?.takeIf(::isProject)

    override suspend fun versionHistory(itemId: String): List<dev.ide.ui.backend.UiVersionNote> = withContext(storeIo) {
        when (val r = source.versionHistory(itemId)) {
            is dev.ide.store.StoreResult.Ok -> r.value.map {
                dev.ide.ui.backend.UiVersionNote(it.version, it.versionCode, it.changelog, it.publishedAt)
            }
            else -> emptyList()
        }
    }

    override suspend fun updateFor(itemId: String): dev.ide.ui.backend.UiStoreUpdate? {
        val root = installedRoot(itemId) ?: return null
        return withContext(storeIo) { runCatching { storeUpdates.check(itemId, root) }.getOrNull() }
    }

    override suspend fun availableUpdates(): List<dev.ide.ui.backend.UiStoreUpdate> {
        cachedUpdates?.let { (at, list) -> if (System.currentTimeMillis() - at < UPDATES_MEMO_MS) return list }
        val installed = withContext(storeIo) { progressState.value.values }
            .filter { it.state == UiInstallState.INSTALLED && it.rootPath != null }
            .map { it.itemId to it.rootPath!! }
        if (installed.isEmpty()) return emptyList()
        // The in-memory memo dies with the process, and on a phone that kills the IDE in the background each
        // cold start re-asked the store about every installed project (one search each, hundreds a day from a
        // single device). A check that found nothing is remembered on disk for [UPDATES_NONE_PERSIST_MS], for
        // the same set of installed projects: an install or a delete changes the set and asks again.
        val installedKey = installed.map { it.first }.sorted().joinToString(",")
        val now = System.currentTimeMillis()
        val lastNone = ctx.manager?.preference(UPDATES_NONE_PREF)
        if (lastNone != null) {
            val at = lastNone.substringBefore('|').toLongOrNull()
            if (at != null && now - at in 0 until UPDATES_NONE_PERSIST_MS && lastNone.substringAfter('|') == installedKey) {
                cachedUpdates = now to emptyList()
                return emptyList()
            }
        }
        val found = withContext(storeIo) {
            kotlinx.coroutines.coroutineScope {
                installed.map { (id, root) ->
                    async { runCatching { storeUpdates.check(id, root) }.getOrNull() }
                }.mapNotNull { it.await() }
            }
        }
        cachedUpdates = System.currentTimeMillis() to found
        // Only a clean "nothing newer" is remembered, so an update that exists keeps showing on every launch.
        // A check that could not reach the store also comes back empty; it is remembered too, which at worst
        // delays a real update by the persist window.
        ctx.manager?.setPreference(UPDATES_NONE_PREF, if (found.isEmpty()) "$now|$installedKey" else "")
        return found
    }

    override suspend fun mergeUpdate(itemId: String): dev.ide.ui.backend.UiStoreMergeResult = outlivingCaller {
        val root = installedRoot(itemId)
            ?: return@outlivingCaller dev.ide.ui.backend.UiStoreMergeResult(false, "That project isn't installed on this device")
        releaseIfLoaded(root)
        // Back to Installed at the same folder whatever happened, a cancelled or thrown merge included.
        val result = try {
            withContext(storeIo) {
                storeUpdates.merge(itemId, root) { p -> progressState.value = progressState.value + (p.itemId to p) }
            }
        } finally {
            progressState.value = progressState.value +
                (itemId to UiInstallProgress(itemId, UiInstallState.INSTALLED, 1f, rootPath = root))
        }
        if (result.success) cachedUpdates = null
        if (result.success && result.conflicts.isNotEmpty()) {
            withContext(storeIo) { runCatching { openConflictsFirst(root, result.conflicts) } }
        }
        result
    }

    /**
     * Put the files a merge left conflicts in at the front of the project's saved tabs, caret on the first
     * marker, so opening the project lands on what needs deciding instead of an empty editor. The user's own
     * tabs stay, after them. Same `#v2` format the editor's session is saved in (see ProjectBackend).
     */
    private fun openConflictsFirst(root: String, conflicts: List<String>) {
        val file = java.io.File(root, ".platform/open-tabs.txt")
        val existing = if (file.isFile) file.readText().split('\n') else emptyList()
        val oldTabs = if (existing.firstOrNull()?.trim() == "#v2") existing.drop(2).filter { it.isNotBlank() } else emptyList()
        val fronts = conflicts.take(5).mapNotNull { rel ->
            val f = java.io.File(root, rel)
            if (!f.isFile) return@mapNotNull null
            val caret = f.readText().indexOf("<<<<<<<").coerceAtLeast(0)
            "${f.absolutePath}\t$caret\t0\ttext"
        }
        if (fronts.isEmpty()) return
        val frontPaths = fronts.map { it.substringBefore('\t') }.toSet()
        val kept = oldTabs.filter { it.substringBefore('\t') !in frontPaths }
        file.parentFile?.mkdirs()
        file.writeText(buildString {
            append("#v2\n0\n")
            (fronts + kept).forEach { append(it).append('\n') }
        })
    }

    /**
     * Let go of [root] if it is the project still loaded behind the picker, before an update writes into it.
     *
     * Leaving the editor does not unload a project: its engine stays, with its open buffers, and the IDE does
     * not see writes made underneath it, so its next save or build would put the old text back. Refusing
     * ("close it first") was what the first version did, and a user who had just closed it could not get
     * past it. So, as a delete does: anything typed but not yet saved is written first (the update then
     * counts it as the user's own edit, which the merge keeps), and the engine is closed. The store screen
     * is not the editor, so nothing on screen is using it.
     */
    private suspend fun releaseIfLoaded(root: String) {
        val loaded = ctx.servicesOrNull ?: return
        val same = runCatching {
            loaded.workspaceRoot.toFile().canonicalPath == java.io.File(root).canonicalPath
        }.getOrDefault(false)
        if (!same) return
        withContext(storeIo) {
            runCatching { loaded.flushOpenDocuments() }
            ctx.closeEngine()
        }
    }

    override suspend fun localChanges(itemId: String): dev.ide.ui.backend.UiLocalChanges? {
        val root = installedRoot(itemId) ?: return null
        return withContext(storeIo) {
            // Typed but not yet saved counts as changed: written out first, or the answer would miss it.
            ctx.servicesOrNull?.takeIf {
                runCatching { it.workspaceRoot.toFile().canonicalPath == java.io.File(root).canonicalPath }.getOrDefault(false)
            }?.let { runCatching { it.flushOpenDocuments() } }
            storeUpdates.localChanges(itemId, root)
        }
    }

    override suspend fun update(itemId: String, asCopy: Boolean): UiStoreInstallResult = outlivingCaller {
        val root = installedRoot(itemId)
            ?: return@outlivingCaller UiStoreInstallResult(false, "That project isn't installed on this device")
        if (asCopy) {
            val payload = withContext(storeIo) { storeUpdates.current(itemId)?.let(StoreInstaller.Payload::of) }
                ?: return@outlivingCaller UiStoreInstallResult(false, "The store can't be reached right now")
            // The new copy becomes the install this listing tracks; the old one stays a project of its own.
            return@outlivingCaller installPayload(payload)
        }
        releaseIfLoaded(root)
        // Back to Installed at the same folder whatever happened (a cancelled or thrown update included), so the
        // button is Open again rather than stuck on a progress state from the attempt.
        val result = try {
            withContext(storeIo) {
                storeUpdates.applyInPlace(itemId, root) { p -> progressState.value = progressState.value + (p.itemId to p) }
            }
        } finally {
            progressState.value = progressState.value +
                (itemId to UiInstallProgress(itemId, UiInstallState.INSTALLED, 1f, rootPath = root))
        }
        if (result.success) cachedUpdates = null
        result
    }

    override fun installProgress(): kotlinx.coroutines.flow.StateFlow<Map<String, UiInstallProgress>> =
        progressState

    /**
     * Live install progress, seeded with what this device already has.
     *
     * Seeded, rather than starting empty, because "installed" is a fact about the workspace and not about
     * this session: a store row for a project already on disk has to offer Open after a relaunch too. The
     * ledger drops entries that are no longer projects, so a deleted project goes back to offering Install.
     *
     * Read once, lazily, off a file of at most fifty short lines: the same shape of read `isLiked` already
     * does during composition. A delete later in the session goes through [forgetDeletedInstalls].
     */
    private val progressState by lazy {
        val installed = history.installedPaths(::isProject)
            .mapValues { (id, path) -> UiInstallProgress(id, UiInstallState.INSTALLED, 1f, rootPath = path) }
        kotlinx.coroutines.flow.MutableStateFlow(installed)
    }

    /** Whether [path] still holds a project, the same test the picker lists by. */
    private fun isProject(path: String): Boolean =
        runCatching { ModelPersistence.exists(path) }.getOrDefault(false)

    /**
     * Drop the installs whose project is gone, so their rows offer Install again. Called after a project is
     * deleted: [progressState] is read once per session, and a row that still said Open would open the
     * deleted folder, or what is left of it, as an empty project.
     */
    fun forgetDeletedInstalls() {
        val before = progressState.value
        val after = before.filterValues { p ->
            p.state != UiInstallState.INSTALLED || p.rootPath?.let(::isProject) == true
        }
        progressState.value = after
        // The update baseline (`store/baselines/<slug>.baseline` and `.zip`) of every install that is gone.
        // Keyed by slug, and an id tracks exactly one install, so a slug still in [after] is still in use and
        // keeps its own. The ledger is read too: [progressState] is seeded lazily from it with deleted
        // projects already left out, so a delete made before the store was ever opened shows up only there.
        val gone = (before.keys - after.keys) +
            history.installedPaths { true }.filterValues { !isProject(it) }.keys
        gone.filter { it !in after }.forEach { id -> runCatching { baselines.forget(id) } }
    }

    private val installer = StoreInstaller(source)

    /**
     * Payload coordinates from the last feed, so an install needs no second round trip.
     *
     * Taken from the catalog row and never from the archive: the size and hash are what the server
     * promised, and checking the download against them is the point.
     */
    /** Sample projects are registered as `sample-`-prefixed templates so they share the create path but list
     *  under "Sample projects" rather than "Starter templates". */
    private fun isSample(t: ProjectTemplate): Boolean = t.id.value.startsWith("sample-")

    private fun matchesCategory(item: UiStoreItem, category: String?): Boolean = when (category) {
        null -> true
        CATEGORY_COMMUNITY -> item.kind == UiStoreItemKind.Community
        else -> item.category.equals(category, ignoreCase = true)
    }

    private fun matchesQuery(item: UiStoreItem, q: String): Boolean = q.isEmpty() ||
        item.title.lowercase().contains(q) ||
        item.summary.lowercase().contains(q) ||
        item.category.lowercase().contains(q) ||
        item.tags.any { it.lowercase().contains(q) }

    private fun toItem(t: ProjectTemplate, kind: UiStoreItemKind): UiStoreItem {
        val meta = CURATION[t.id.value]
        return UiStoreItem(
            id = "${if (kind == UiStoreItemKind.Sample) "sample" else "template"}:${t.id.value}",
            kind = kind,
            title = t.displayName,
            summary = t.description,
            category = t.category.displayName,
            iconId = t.iconId,
            tags = meta?.tags ?: listOf(t.category.displayName),
            featured = meta?.featured ?: false,
            accentColor = meta?.accent,
            installs = meta?.installs ?: -1,
            templateId = t.id.value,
            available = true,
            highlights = meta?.highlights ?: emptyList(),
            language = meta?.language ?: t.category.displayName.takeIf { it == "Java" || it == "Kotlin" },
            previewKey = t.id.value.takeIf { it in PREVIEW_SAMPLES },
        )
    }

    /** Per-template curation layered over the template's own metadata (featured flag, brand accent, tags,
     *  a soft usage count, "what you get" highlights, and the primary language) — all shown in the store. */
    private data class Curation(
        val featured: Boolean = false,
        val accent: Long? = null,
        val tags: List<String> = emptyList(),
        val installs: Int = -1,
        val highlights: List<String> = emptyList(),
        val language: String? = null,
    )

    private companion object {
        /** How long Home's list of updates is reused. Each check is one search per installed project. */
        const val UPDATES_MEMO_MS = 10L * 60 * 1000

        /** How long a check that found no updates is trusted across process restarts. */
        const val UPDATES_NONE_PERSIST_MS = 6L * 60 * 60 * 1000

        /** `<epoch ms>|<sorted installed ids>` of the last check that found no updates. */
        const val UPDATES_NONE_PREF = "store.updates.none"

        const val CATEGORY_COMMUNITY = "Community"

        /** The anonymous install id the analytics service already generates; reused for install dedupe. */
        const val INSTALL_ID_PREF = "analytics.install.id"

        /** Whether this install asked to hear about new projects. Mirrors the server-side topic. */
        const val LAUNCH_NOTIFY_PREF = "store.notify.launch"

        /** Where the host parks the FCM token; the engine reads it to manage subscriptions. */
        const val PUSH_TOKEN_PREF = "store.push.token"

        /** The `token|userId` pair last bound on the server, so a restored session does not bind it again. */
        const val PUSH_BOUND_PREF = "store.push.bound"

        /** A listing key written per account: `<account uuid>.<project path>`, as [listingKey] makes it. */
        val ACCOUNT_KEYED = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\..*")

        /** The broadcast topic name, matched by `store_push_claim`'s topic join. */
        const val LAUNCH_TOPIC = "store-launch"

        /** Whether this account was verified the last time its profile was read, by account id. */
        const val VERIFIED_SEEN_PREF = "store.profile.verified."

        /** Shared with the UI's former local-only list, so existing saves carry over. */
        const val LIKES_PREF = "store.favorites"

        /** Sample template ids that ship a built-in preview screenshot ([UiStoreItem.previewKey]). */
        val PREVIEW_SAMPLES = setOf("sample-snake", "sample-tictactoe", "sample-memory", "sample-2048")

        val CURATION: Map<String, Curation> = mapOf(
            "compose-app" to Curation(
                featured = true, accent = 0xFF3FBDD9, tags = listOf("Jetpack Compose", "Material 3", "Kotlin"), installs = 12800, language = "Kotlin",
                highlights = listOf("Jetpack Compose UI", "Material 3 theming", "A ready-to-run Activity", "Builds to an installable APK"),
            ),
            "android-material-you" to Curation(
                featured = true, accent = 0xFFB487F7, tags = listOf("Material You", "Views", "Kotlin"), installs = 6400, language = "Kotlin",
                highlights = listOf("Material You (dynamic color)", "XML layouts + Views", "A ready-to-run Activity"),
            ),
            "android-app" to Curation(
                featured = true, accent = 0xFF3DDC84, tags = listOf("Android", "Activity", "XML layouts"), installs = 21500, language = "Kotlin",
                highlights = listOf("An Activity + XML layout", "Resources wired up", "Builds to an installable APK"),
            ),
            "kotlin-console" to Curation(tags = listOf("Kotlin", "Console"), installs = 9300, language = "Kotlin", highlights = listOf("A top-level main()", "Full editor intelligence", "Runs in the console")),
            "java-console" to Curation(tags = listOf("Java", "Console"), installs = 8100, language = "Java", highlights = listOf("A main() entry point", "Full editor intelligence", "Runs in the console")),
            "android-library" to Curation(tags = listOf("Android", "AAR"), installs = 3200, language = "Kotlin", highlights = listOf("A reusable android-lib module", "Publishes as an AAR")),
            // Sample projects (complete, runnable examples).
            "sample-calculator" to Curation(
                accent = 0xFFF89820, tags = listOf("Java", "Parser", "REPL"), installs = 4200, language = "Java",
                highlights = listOf("An interactive read-eval-print loop", "A recursive-descent expression parser", "Operator precedence + parentheses", "No dependencies, thoroughly documented"),
            ),
            "sample-notes" to Curation(
                accent = 0xFF7F52FF, tags = listOf("Kotlin", "CRUD", "CLI"), installs = 5600, language = "Kotlin",
                highlights = listOf("A command loop: add/list/done/rm/find", "Reads input a line at a time", "Model split from view (testable)", "No dependencies, thoroughly documented"),
            ),
            "sample-weather" to Curation(
                accent = 0xFF3FBDD9, tags = listOf("Kotlin", "CLI", "Data"), installs = 3100, language = "Kotlin",
                highlights = listOf("Type a city, get its forecast", "Reads input in a loop", "Shows how to swap in a real API", "No dependencies"),
            ),
            // Jetpack Compose sample games (complete, runnable Compose apps).
            "sample-snake" to Curation(
                accent = 0xFF00E676, tags = listOf("Jetpack Compose", "Game", "Canvas"), installs = 7400, language = "Kotlin",
                highlights = listOf("Canvas rendering + a game loop", "Swipe gesture controls", "Live score + high score", "A neon Material 3 look"),
            ),
            "sample-tictactoe" to Curation(
                accent = 0xFF22D3EE, tags = listOf("Jetpack Compose", "Game", "Material 3"), installs = 5200, language = "Kotlin",
                highlights = listOf("Two-player game logic", "Animated marks + winning-line highlight", "State hoisting done right", "Material 3 theming"),
            ),
            "sample-memory" to Curation(
                accent = 0xFF7C3AED, tags = listOf("Jetpack Compose", "Game", "Animation"), installs = 4300, language = "Kotlin",
                highlights = listOf("3D card-flip animation", "Match logic + move/timer counters", "A colorful gradient UI", "A great intro to Compose animation"),
            ),
            "sample-2048" to Curation(
                accent = 0xFFEDC22E, tags = listOf("Jetpack Compose", "Game", "Puzzle"), installs = 6100, language = "Kotlin",
                highlights = listOf("Swipe-to-merge tile logic", "Animated tile colors", "Score + best tracking", "Clean grid-state modeling"),
            ),
        )
    }
}

/**
 * Say how the install of store project [itemId] ended. Installs outlive the page that started them, so the
 * listing's button is not something the user is necessarily looking at when one finishes: this is what tells
 * them, in the list and (on a host with a tray) as a banner. Tapping a finished one opens the project; a failed
 * one goes back to the listing, where it can be tried again.
 *
 * Keyed by item, so a retry replaces the failure it follows instead of sitting beside it.
 */
internal fun NotificationCenter.postInstallOutcome(itemId: String, title: String, result: UiStoreInstallResult) {
    val name = title.ifBlank { "The project" }
    val root = result.rootPath
    if (result.success && root != null) {
        post(
            kind = dev.ide.ui.backend.UiNotificationKind.STORE_INSTALL,
            title = "$name is installed",
            body = "Tap to open the project.",
            target = dev.ide.ui.backend.UiNotificationTarget.Project(root),
            key = "install:$itemId",
        )
    } else if (!result.success) {
        post(
            kind = dev.ide.ui.backend.UiNotificationKind.STORE_INSTALL,
            title = "$name could not be installed",
            body = result.message.ifBlank { null },
            target = dev.ide.ui.backend.UiNotificationTarget.StoreItem(itemId),
            key = "install:$itemId",
            level = dev.ide.ui.backend.UiNotificationLevel.ERROR,
        )
    }
}
