package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The Projects Store: a featured, searchable catalog of starter templates and sample projects, browsed from
 * the home screen's Store tab. Today a host serves the bundled project templates through this seam; the same
 * contract is what a remote (submission-backed) catalog later implements, so the UI never changes. A backend
 * that wires no store inherits [StoreService.Unsupported] (the store tab then shows an unavailable state).
 */
/**
 * How many results a search asks for at a time.
 *
 * Large enough that the first page fills a phone screen and most searches never ask for a second, small
 * enough that scrolling pays for what it reads. The backend caps the request at 100 whatever is sent.
 */
const val STORE_SEARCH_PAGE: Int = 30

interface StoreService {
    /** Whether a catalog source is configured. False ⇒ the Store tab renders an unavailable placeholder. */
    fun storeAvailable(): Boolean = false

    /** The store landing payload: featured carousel + filter categories + section shelves. */
    suspend fun catalog(): UiStoreCatalog = UiStoreCatalog()

    /** The first page of [searchPage], for a caller that wants one answer and not a scroll. */
    suspend fun search(query: String, category: String? = null): List<UiStoreItem> =
        searchPage(query, category).items

    /**
     * One page of the store's search, blank [query] meaning "everything".
     *
     * A blank query is the store's browse-all route, not a special case: the backend orders an unranked
     * search by quality, so scrolling an empty query is how a reader reaches a project no shelf happens to
     * carry. Which is why this pages at all. The curated feed is bounded by design, and before this the
     * catalogue behind it had no route in the app that could reach past the shelves.
     *
     * [offset] counts within the remote result set. Bundled templates, which have no offset of their own,
     * ride on the first page only.
     */
    suspend fun searchPage(
        query: String,
        category: String? = null,
        offset: Int = 0,
        limit: Int = STORE_SEARCH_PAGE,
    ): UiStoreSearchPage = UiStoreSearchPage()

    /**
     * The categories a search may filter by, as the store defines them.
     *
     * The store's own list when there is one, so a tile filters on the slug the backend stores rather than
     * on the title a reader sees; the bundled catalog's own categories otherwise.
     */
    suspend fun searchCategories(): List<UiStoreCategory> = emptyList()

    /**
     * Install the store item [id] into the workspace. A [UiStoreItemKind.Template] item is created through the
     * normal template flow (the UI passes the configure-form [args]); a sample/community item downloads its
     * ready-made project. A successful create/install bumps [ProjectService.projectEpoch].
     */
    suspend fun install(id: String, args: Map<String, String> = emptyMap()): UiStoreInstallResult =
        UiStoreInstallResult(false, "Explore is not available in this build")

    /**
     * The server-driven Explore feed: the mode, the store's state, and the ordered sections.
     *
     * Null means no feed is available at all (no remote store configured, and nothing cached), which is
     * different from an empty store — the caller falls back to [catalog]'s bundled shelves rather than
     * rendering the zero-data screen, because "we cannot reach the store" and "nobody has published
     * anything" are opposite claims.
     *
     * [seedItemId] is the locally most-recently-installed item, supplied by the caller because under the
     * anonymous personalization model only the device knows its own install history.
     *
     * The app's build number is NOT a parameter: it belongs to the backend's store source, which knows
     * the installation it is part of. The UI has no way to know it and should not have to pass it.
     *
     * The answer is memoized for a short while, because the Store tab is a tab: leaving it and coming back
     * is a composition away and used to be a full request every time. [refresh] is what a deliberate
     * reload passes to go past that.
     */
    suspend fun feed(seedItemId: String? = null, refresh: Boolean = false): UiStoreFeed? = null

    /**
     * Home's server-driven announcements for a UI showing [localeTag] (`en`, `pt-BR`), highest priority
     * first, with their text resolved for that language and the expired ones already left out. Dismissals are
     * the UI's to apply (see [UiAnnouncement.dismissKey]).
     *
     * With [allowNetwork] false this answers from what is kept on disk and never makes a request, so Home can
     * draw it on its first frame. With it true the backend asks the server, but only when the kept answer is
     * older than a few hours or was asked for a different language or sign-in state; otherwise it is the
     * same answer. Empty when nothing is live, nothing is kept, or this build has no store.
     */
    suspend fun homeAnnouncements(localeTag: String, allowNetwork: Boolean = false): List<UiAnnouncement> = emptyList()

    /**
     * A local file holding an announcement image, fetched once and kept: [src] is a path in the store's
     * public media bucket (served from the mirror first) or an `https` URL. Null when it cannot be had.
     */
    suspend fun announcementImage(src: String): String? = null

    /**
     * Live install progress, keyed by item id.
     *
     * Keyed rather than singular so concurrent installs each report their own progress; the UI must not
     * share one value across rows.
     */
    fun installProgress(): kotlinx.coroutines.flow.StateFlow<Map<String, UiInstallProgress>> =
        kotlinx.coroutines.flow.MutableStateFlow(emptyMap())

    /**
     * Count one install of [id].
     *
     * Called by the engine **after** an install actually succeeds, never by the UI on a button press —
     * counting on intent rather than completion inflates the very numbers the charts rank on. [install]
     * already does it, so no UI code should need this; it also blocks briefly on the network, so a caller
     * would have to be off the main thread.
     */
    fun recordInstall(id: String) {}

    // ---- accounts (publishing only; browsing and installing never need one) ----

    /**
     * Which providers this build can sign in with, as their wire names ("github").
     *
     * Empty means sign-in is unavailable and the UI must not offer it: a provider needs an OAuth app
     * registered on the backend, and a button that cannot succeed is worse than no button.
     */
    fun authProviders(): List<String> = emptyList()

    /**
     * Ask the backend which providers to offer, and return the result.
     *
     * [authProviders] answers from cache so it can be read during composition; this is the call that
     * refreshes it. A provider turned on server-side therefore appears the next time a sign-in surface
     * opens, with no app release — which is how a provider awaiting external approval ships disabled.
     */
    suspend fun refreshAuthProviders(): List<String> = authProviders()

    /** The live sign-in state. Safe to collect during composition. */
    fun authState(): kotlinx.coroutines.flow.StateFlow<UiStoreAuthState> =
        kotlinx.coroutines.flow.MutableStateFlow(UiStoreAuthState())

    /**
     * Start a sign-in and return the URL the caller must open in a browser, or null if it cannot start.
     *
     * The engine does not open the browser itself: on Android that is a custom tab owned by the activity,
     * and on desktop it is the system handler, neither of which the engine can reach.
     */
    fun beginSignIn(provider: String): String? = null

    /**
     * Finish a sign-in from the redirect the provider sent back to the app.
     *
     * Called by the host that receives the deep link, not by a screen. Returns immediately and reports
     * through [authState], because the token exchange is a network call and the redirect can arrive while
     * no store screen is on top, or before the UI exists at all.
     */
    fun completeSignIn(redirect: String) {}

    fun signOut() {}

    /**
     * Make the saved account [userId] (one of [UiStoreAuthState.saved]) the one in use, without the browser. Null
     * on success, else a message to show; the account that was in use stays in use then. While it runs,
     * [authState] reports no account, so every screen showing the old account's data reloads.
     */
    suspend fun switchAccount(userId: String): String? = "Switching accounts is not available in this build"

    /**
     * Forget the saved account [userId] on this device and end its session here; its other devices stay signed
     * in. For the account in use this is [signOut].
     */
    fun removeSavedAccount(userId: String) {}

    /**
     * Stop showing a browser sign-in as under way, for a sheet closed while it waited. A redirect that arrives
     * later still completes it.
     */
    fun cancelSignIn() {}

    /** Whether this build can delete the signed-in account (the store sign-in is configured). */
    fun accountDeletionAvailable(): Boolean = false

    /**
     * Permanently delete the signed-in account and everything stored with it, then sign out. Null on success,
     * otherwise a message to show. A network call; the backend runs it off the main thread.
     */
    suspend fun deleteAccount(): String? = "Account deletion is not available in this build"

    // ---- submitting ----

    /**
     * Whether this build can publish at all. False hides every publish entry point.
     *
     * Separate from [authProviders] because they fail differently: no provider means nobody can sign in,
     * while no submission service means a signed-in user still cannot upload.
     */
    fun submissionsAvailable(): Boolean = false

    /**
     * Zip a project for submission, without uploading anything.
     *
     * Deliberately its own step: packaging is local and cheap to redo, and its result is what the submit
     * screen shows before the user commits to publishing. That is what makes "here is exactly what will be
     * uploaded, and here is what was left out" possible.
     */
    suspend fun packProject(rootPath: String): UiPackagedProject? = null

    /**
     * Why the last [packProject] of [rootPath] failed, or null if it succeeded.
     *
     * Separate from [packProject]'s null so the screen can explain an empty result. Packaging fails for
     * specific, actionable reasons ("too large", "every file was excluded") and dropping them would leave
     * the user with a blank panel.
     */
    suspend fun packFailure(rootPath: String): String? = null

    /**
     * The categories a submission may declare, as (slug, title).
     *
     * Read from the backend rather than hardcoded: the slug is what it stores, and the list is content the
     * store owns. Not taken from the Explore feed, because an empty store has no category shelf and an
     * empty store is exactly when the first submission happens.
     */
    suspend fun submitCategories(): List<Pair<String, String>> = emptyList()

    /** Upload a packaged project and create the pending submission. Requires a signed-in account. */
    suspend fun submit(draft: UiSubmissionDraft, packaged: UiPackagedProject): UiSubmitResult =
        UiSubmitResult(false, "Publishing is not available in this build")

    /** The signed-in account's own submissions, newest first. Empty when signed out. */
    suspend fun mySubmissions(): List<UiStoreSubmission> = emptyList()

    /**
     * The listings this account publishes, so a submission can be sent as a new version of one.
     *
     * Empty when signed out, when the build has no store, or when nothing has been published yet: all
     * three mean the same thing to the screen, which is that there is nothing to update.
     */
    suspend fun myPublishedItems(): List<UiPublishedItem> = emptyList()

    /**
     * The listing this project was last published as, by project root, or null.
     *
     * Recorded by [submit] and read by the publish form, so publishing a project a second time offers an
     * update to the listing it already has instead of defaulting to a second listing of the same app.
     * Getting that default wrong is expensive: the publisher retypes the whole listing, and what they get
     * for it is a duplicate that has to be refused.
     */
    suspend fun listingSlugForProject(rootPath: String): String? = null

    /** Withdraw a still-pending submission; [reason] is a [UiWithdrawReason.wire] value, or null when skipped. */
    suspend fun withdrawSubmission(itemId: String, version: String, reason: String? = null): Boolean = false

    /**
     * Delete a submission that was rejected or withdrawn, and the files it uploaded.
     *
     * Returns null when it went, or the reason it did not, which the screen shows as it was written: the
     * refusals here are "that one is still in review" and "that one is published", and both name the next
     * step. A project whose only submission this was goes with it, so the caller reloads both lists.
     */
    suspend fun deleteSubmission(itemId: String, version: String): String? =
        "Publishing is not available in this build"

    /**
     * Hide one of your live listings from the store, or show one you hid again.
     *
     * Returns null when it worked, or a sentence to show as it is (for example that a moderator took the
     * listing down, so it cannot be put back from here).
     */
    suspend fun setListingHidden(itemId: String, hidden: Boolean): String? =
        "Publishing is not available in this build"

    /**
     * Delete one of your listings for good, with every version and the files behind them.
     *
     * Returns null when it went, or a sentence to show as it is. The project on the device is untouched.
     */
    suspend fun deleteListing(itemId: String): String? =
        "Publishing is not available in this build"

    // ---- your own profile ----

    /**
     * The signed-in account's profile, created from the identity provider the first time it is asked for.
     *
     * Null when signed out, when the build has no store, or when the backend could not be reached, which
     * the screen renders as "not signed in" rather than as an error: none of the three has a profile to
     * show and only one of them is worth a message.
     */
    suspend fun myProfile(): UiMyProfile? = null

    /**
     * Save the editable fields. Returns null on success, or a message to show as it stands.
     *
     * A taken handle and a bio that is too long come back through here, because the backend is what knows
     * both, and a form that guessed at the rules would eventually disagree with it.
     */
    suspend fun saveProfile(
        handle: String,
        displayName: String,
        bio: String?,
        location: String?,
        linkUrl: String?,
    ): String? = "Editing a profile is not available in this build"

    /** Whether [handle] is free, for the edit form to answer while it is being typed. */
    suspend fun handleAvailable(handle: String): Boolean? = null

    // ---- ratings and reviews ----

    // ---- launch notification ----

    /**
     * Whether this install asked to be told when projects arrive in the store.
     *
     * Local, so the switch renders correctly offline and on first paint; the server side is a broadcast
     * topic on the device row.
     */
    fun launchNotificationEnabled(): Boolean = false

    /**
     * Turn the "tell me when projects arrive" subscription on or off.
     *
     * Returns null on success, or a message to show. It can fail for a mundane reason — no network, or push
     * never configured — and a switch that silently flips back is worse than one that says why.
     */
    suspend fun setLaunchNotification(enabled: Boolean): String? =
        "Notifications are not available in this build"

    /** Whether reviews can be read at all. False hides the tab rather than showing an empty one. */
    fun reviewsAvailable(): Boolean = false

    /**
     * The reviews panel for an item.
     *
     * Signed out still returns a page: reviews are part of the catalog, and only [UiReviewPage.mine] and
     * the per-review `votedByMe` flags need a session.
     */
    suspend fun reviews(
        itemId: String,
        sort: UiReviewSort = UiReviewSort.HELPFUL,
        limit: Int = 20,
        offset: Int = 0,
    ): UiReviewPage = UiReviewPage()

    /**
     * Leave or replace the reader's review. One per account per project, so this edits rather than adds.
     *
     * Returns null on success, or a message to show. A signed-out caller gets the sign-in message rather
     * than silence, because the UI's next move is to offer sign-in.
     */
    suspend fun rate(itemId: String, stars: Int, review: String? = null): String? =
        "Reviews are not available in this build"

    suspend fun deleteMyReview(itemId: String): Boolean = false

    /**
     * The newer version of [itemId], if this device has it installed and the store has moved past it. Null
     * when it is not installed, is current, or the store cannot be reached.
     */
    suspend fun updateFor(itemId: String): UiStoreUpdate? = null

    /**
     * [itemId]'s published versions with their release notes, newest first. Empty when the store cannot be
     * reached or the item is a bundled one with no versions, which the page answers with the live version's
     * notes alone.
     */
    suspend fun versionHistory(itemId: String): List<UiVersionNote> = emptyList()

    /** Every installed store project the store has a newer version of: Home's Updates segment. */
    suspend fun availableUpdates(): List<UiStoreUpdate> = emptyList()

    /** What the user changed in [itemId]'s installed project; null when it is not installed. */
    suspend fun localChanges(itemId: String): UiLocalChanges? = null

    /**
     * Update [itemId] to the store's current version. [asCopy] installs it as a separate project beside the
     * existing one, which is left exactly as it is; otherwise the existing project is updated in place, which
     * is refused when [localChanges] says it would overwrite the user's work.
     */
    suspend fun update(itemId: String, asCopy: Boolean): UiStoreInstallResult =
        UiStoreInstallResult(false, "Updates are not available in this build")

    /**
     * Update [itemId] in place while keeping what the user changed: their edits and the new version are
     * merged file by file. Possible when [UiLocalChanges.canMerge]; overlapping changes come back as
     * [UiStoreMergeResult.conflicts].
     */
    suspend fun mergeUpdate(itemId: String): UiStoreMergeResult =
        UiStoreMergeResult(false, "Updates are not available in this build")

    /** Whether the Translate buttons can do anything in this build. False hides them. */
    fun translationAvailable(): Boolean = false

    /**
     * A listing's summary and description in [target] (a language tag such as "es" or "pt-BR"). Keyed
     * "summary" and "description"; a field the listing does not have is absent.
     */
    suspend fun translateListing(itemId: String, target: String): UiTranslation =
        UiTranslation(error = "Translation is not available in this build")

    /**
     * The owner's own [lang] translation of listing [itemId], description included, or null when it has none
     * (or this build cannot ask). Cards already carry the title and summary; the detail screen asks for this
     * when [UiStoreItem.translations] says there is a description.
     */
    suspend fun listingTranslation(itemId: String, lang: String): UiListingText? = null

    /** One review and the publisher's reply to it in [target], keyed "review" and "reply". */
    suspend fun translateReview(itemId: String, authorId: String, target: String): UiTranslation =
        UiTranslation(error = "Translation is not available in this build")

    /** Mark a review useful, or take it back. Returns null on success or a message to show. */
    suspend fun voteReview(itemId: String, authorId: String, helpful: Boolean): String? =
        "Reviews are not available in this build"

    /**
     * Answer a review as the project's publisher. Returns null on success, or a message to show.
     *
     * Only offered when [UiReviewPage.canReply]; the backend refuses anyone else and says why.
     */
    suspend fun replyToReview(itemId: String, authorId: String, body: String): String? =
        "Reviews are not available in this build"

    suspend fun deleteReply(itemId: String, authorId: String): String? =
        "Reviews are not available in this build"

    /**
     * Flag a review for a moderator. Returns null on success, or a message to show.
     *
     * Reporting the same thing twice succeeds quietly: a reporter cannot read the queue, so telling them it
     * was already reported would only invite them to try again.
     */
    suspend fun reportReview(
        itemId: String,
        authorId: String,
        reason: UiReportReason,
        detail: String? = null,
    ): String? = "Reviews are not available in this build"

    /** Flag a publisher (a spam account, someone pretending to be someone else). Quiet when repeated. */
    suspend fun reportPublisher(
        handle: String,
        reason: UiReportReason,
        detail: String? = null,
    ): String? = "Reporting is not available in this build"

    /** Flag a whole project rather than one of its reviews. */
    suspend fun reportItem(
        itemId: String,
        reason: UiReportReason,
        detail: String? = null,
    ): String? = "Reviews are not available in this build"

    /** Hide or restore a review. Only offered when [UiReviewPage.canModerate]. */
    suspend fun setReviewHidden(itemId: String, authorId: String, hidden: Boolean): String? =
        "Reviews are not available in this build"

    // ---- likes ----

    /**
     * Like a project, or take it back. Returns null on success, or a message to show.
     *
     * The like and the saved-for-later bookmark are one thing: saving a project is the signal that you rate
     * it, so the store counts saves publicly rather than asking twice for one opinion.
     */
    suspend fun setLike(itemId: String, liked: Boolean): String? =
        "Likes are not available in this build"

    /**
     * Every project the reader has liked.
     *
     * Answers from the device first so the Saved shelf paints offline, then reconciles with the account —
     * likes made on another device belong here too.
     */
    suspend fun likedItems(): Set<String> = emptySet()

    /** Whether [itemId] is liked, from the local list. Safe to read during composition. */
    fun isLiked(itemId: String): Boolean = false

    /**
     * A remote screenshot as a local file path, downloading and caching it on first use.
     *
     * The galleries decode files rather than URLs, so this is what turns a published screenshot into
     * something they can render. Null when it could not be fetched, and the gallery shows what it has.
     */
    suspend fun screenshotFile(storagePath: String): String? = null

    /**
     * An avatar as a local file path, downloading and caching it on first use.
     *
     * Separate from [screenshotFile] because an avatar is not in the store's own bucket: it is the URL the
     * identity provider serves, carried on the publisher row. Null when it could not be fetched, and the
     * caller draws initials instead.
     */
    suspend fun avatarFile(url: String): String? = null

    // ---- publisher profiles ----

    /** A publisher's page, or null when there is no such publisher. */
    suspend fun publisherProfile(handle: String): UiPublisherProfile? = null

    /** Follow or unfollow a publisher. Returns null on success, or a message to show. */
    suspend fun setFollowing(handle: String, following: Boolean): String? =
        "Following is not available in this build"

    // ---- moderation ----

    /**
     * Whether this build has a moderation transport. False hides every moderation surface outright.
     *
     * Separate from [isModerator] because they fail differently: a build with no moderation service can
     * never show the screen, while one that has it shows it only to the accounts allowed to use it.
     */
    fun moderationAvailable(): Boolean = false

    /**
     * Whether the signed-in account moderates the store. Safe to read during composition.
     *
     * Answers from what the profile read already learned, so it costs nothing; false while signed out,
     * for a build with no store, and for every account that is not a moderator. It decides what to DRAW —
     * the backend re-checks every moderator call against `store_admins` regardless of what this says.
     */
    fun isModerator(): Boolean = false

    /** What is waiting for a decision, and the last few decisions. */
    suspend fun reviewQueue(): UiModerationQueue =
        UiModerationQueue(error = "Moderation is not available in this build")

    /**
     * Approve a submission and publish it.
     *
     * Returns null on success, or the reason it did not go, which is shown as it was written: "was already
     * approved" is what a second moderator sees, and it is the useful thing to say.
     *
     * [clearIconIfMissing] answers the one question the engine cannot: a version that ships no app icon
     * usually means the publisher took theirs off, but a client too old to upload one, or an icon a
     * moderator set by hand, would be lost without anyone deciding that. The screen asks.
     */
    suspend fun approveSubmission(
        versionId: String,
        note: String? = null,
        clearIconIfMissing: Boolean = false,
    ): String? = "Moderation is not available in this build"

    /**
     * Refuse a submission, with the reason its publisher is sent.
     *
     * The note is required. It is the whole of what a rejection tells the person who receives it, and the
     * backend refuses one without it too.
     */
    suspend fun rejectSubmission(versionId: String, note: String): String? =
        "Moderation is not available in this build"

    /** Open reports, oldest first. */
    suspend fun openReports(): List<UiReportedContent> = emptyList()

    /**
     * Close a report. [actioned] when something was done about it.
     *
     * Separate from hiding the review it flagged: a moderator may hide one and still want the flag in the
     * queue while they decide about the account behind it.
     */
    suspend fun resolveReport(reportId: String, actioned: Boolean): String? =
        "Moderation is not available in this build"

    /**
     * A moderator's view of project [slug]: its listing state, whether it is an Editor's Choice, its publisher,
     * the versions it can be rolled back to and its open reports. Null for anyone who is not a moderator, or
     * when it could not be read.
     */
    suspend fun moderatedItem(slug: String): UiModeratedItem? = null

    /** Put project [slug] in Editor's Choice, or take it out. Null when it went, else why not. */
    suspend fun setEditorsChoice(slug: String, on: Boolean): String? = "Moderation is not available in this build"

    /**
     * Archive project [slug]: off Explore, search and shelves, while its page, its link and the copies people
     * installed stay. [reason] is sent to its publisher and is required. With [archived] false, an archived,
     * held or removed project goes back in the listings.
     */
    suspend fun archiveItem(slug: String, archived: Boolean, reason: String?): String? =
        "Moderation is not available in this build"

    /** Remove project [slug] from the store at once; it is deleted for good after 30 days unless restored. */
    suspend fun removeItem(slug: String, reason: String): String? = "Moderation is not available in this build"

    /** Serve project [slug]'s earlier approved version [versionCode] from now on, telling its publisher [reason]. */
    suspend fun rollbackItem(slug: String, versionCode: Int, reason: String): String? =
        "Moderation is not available in this build"

    /** Ban or unban publisher [handle]: a banned publisher's projects leave the store. */
    suspend fun setPublisherBanned(handle: String, banned: Boolean): String? = "Moderation is not available in this build"

    /** Give or take the verified tick of publisher [handle]. */
    suspend fun setPublisherVerified(handle: String, verified: Boolean): String? =
        "Moderation is not available in this build"

    /**
     * A file from a submission under review, as a local path, or null.
     *
     * The twin of [screenshotFile] for content that is NOT public yet: a pending submission's screenshots
     * live in the private bucket and need the moderator's session, so the anonymous media cache cannot
     * reach them.
     */
    suspend fun submissionImageFile(storagePath: String): String? = null

    /** Whether [checkOutSubmission] works on this host. False hides the moderator's Download button. */
    fun canCheckOutSubmissions(): Boolean = false

    /**
     * Download a PENDING submission and unpack it into the workspace as `review-{slug}-{version}`, so a
     * moderator can open and read the project before deciding.
     *
     * Verified against its recorded sha256 and unpacked through the same extractor an install uses (which
     * drops executables and build output). It is never built or run from here: opening it and building are
     * separate steps the moderator takes. It does not count an install.
     */
    suspend fun checkOutSubmission(versionId: String): UiSubmissionCheckout =
        UiSubmissionCheckout(message = "Moderation is not available in this build")

    companion object {
        /** A store that advertises nothing — the default for backends that wire no catalog. */
        val Unsupported: StoreService = object : StoreService {}
    }
}
