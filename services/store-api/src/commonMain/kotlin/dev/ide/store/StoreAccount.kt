package dev.ide.store

/**
 * Sign-in and submission — the phase-2 half of the store contract.
 *
 * Browsing never touches these. The store is readable and installable anonymously; an account is only
 * needed to publish, rate or report, and the sign-in prompt appears at that moment rather than on launch.
 */

/** Which identity provider a sign-in uses. The store deliberately supports these two only. */
enum class StoreProvider(val wire: String) { GITHUB("github"), GOOGLE("google") }

/**
 * A signed-in account.
 *
 * [handle] and [displayName] come from the publisher row, not the OAuth profile: a publisher can rename
 * themselves without it rewriting their provider identity. They are filled in once the profile has been
 * read, which happens as soon as a session is adopted, and are null until then.
 */
data class StoreAccount(
    val userId: String,
    val email: String? = null,
    val handle: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val verified: Boolean = false,
    val isAdmin: Boolean = false,
)

/**
 * What a host can show the backend about the build it is running.
 *
 * [integrityToken] is the platform's signed statement (on Android, a Play Integrity token), made for
 * [subject]: the backend only accepts a token for the caller it was made for, so one official install cannot
 * vouch for another account. Null when the platform could not produce one, and [error] then says why.
 *
 * [appId], [signer] and [appBuild] are the app's own account of itself. They are used only when there is no
 * token to go on, and count for no more than a modified build's word would.
 */
data class BuildAttestation(
    val integrityToken: String?,
    val error: String?,
    val appId: String,
    val signer: String,
    val appBuild: Int,
) {
    companion object {
        /** The subject of an attestation made signed out. */
        const val ANONYMOUS = "anon"

        /** The text whose SHA-256 (lowercase hex) a token for [subject] carries as its request hash. */
        fun requestText(subject: String): String = "codeassist-attest:v1:$subject"
    }
}

/**
 * Where a provider sends the user back to, defined once.
 *
 * The scheme has to agree in three places that cannot check each other: the Android manifest's
 * intent-filter, the Supabase project's allow-list, and the activity that has to recognise the incoming
 * link as a sign-in rather than a file to open. A typo in any one of them fails at runtime only, so they
 * all read from here.
 */
object StoreAuth {
    /**
     * The mobile redirect, for both phone hosts.
     *
     * Android receives it as a deep link through its intent-filter; iOS receives it as the callback of an
     * `ASWebAuthenticationSession`. One value rather than one per platform, because what has to agree with
     * it is Supabase's `additional_redirect_urls`, which is a list of literal URLs — a second entry would
     * be a second thing to remember to add.
     */
    const val MOBILE_REDIRECT = "codeassist://auth-callback"

    /** The desktop loopback redirect, for a host that can run a one-shot local listener. */
    const val DESKTOP_REDIRECT = "http://127.0.0.1:8976/auth-callback"

    const val SCHEME = "codeassist"
    const val HOST = "auth-callback"

    /**
     * Whether [url] is a sign-in redirect coming back into the app.
     *
     * Checked by prefix rather than parsed, because the tokens arrive in the fragment and a URI parser is
     * not needed to tell a sign-in from a file.
     */
    fun isAuthRedirect(url: String?): Boolean =
        url != null && url.startsWith("$SCHEME://$HOST", ignoreCase = true)
}

/**
 * A link that opens the store, for a host that can receive one.
 *
 * The same scheme as the sign-in redirect under a different host, so the activity can tell the two apart
 * without parsing either: `codeassist://store` opens the Store tab, `codeassist://store/<item id>` opens
 * that item's page. Used by the moderation page to jump from a submission into the app on the same phone,
 * and by anything else that has an item id and wants to hand it to the app.
 *
 * The id is the store's own item id, which for a published item is its slug.
 */
object StoreLink {
    const val HOST = "store"

    /** A link to the store itself. */
    const val PREFIX = "${StoreAuth.SCHEME}://$HOST"

    /** A link to one item, by the id [StoreCatalog] knows it by. */
    fun forItem(itemId: String): String = "$PREFIX/$itemId"

    /**
     * Whether [url] is a store link.
     *
     * The host is matched whole rather than by prefix, so a future `codeassist://storefront` would not be
     * swallowed by this one.
     */
    fun isStoreLink(url: String?): Boolean {
        if (url == null) return false
        if (url.equals(PREFIX, ignoreCase = true)) return true
        val next = url.getOrNull(PREFIX.length)
        return url.startsWith(PREFIX, ignoreCase = true) && (next == '/' || next == '?' || next == '#')
    }

    /** The item id in [url], or null if it names the store itself (or is not a store link at all). */
    fun itemId(url: String?): String? {
        if (!isStoreLink(url)) return null
        return url!!.substring(PREFIX.length)
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .ifEmpty { null }
    }
}

/**
 * A link that carries a Preview Match invite: `codeassist://match/<code>` opens the game and joins the friendly
 * round of whoever is hosting that code. The code alone works too (it can be typed in the lobby); the link is
 * for a chat where tapping is easier than typing.
 */
object MatchLink {
    const val HOST = "match"
    const val PREFIX = "${StoreAuth.SCHEME}://$HOST"

    fun forCode(code: String): String = "$PREFIX/$code"

    /** Matched by whole host, like [StoreLink], so `codeassist://matches` is not taken for one. */
    fun isMatchLink(url: String?): Boolean {
        if (url == null) return false
        if (url.equals(PREFIX, ignoreCase = true)) return true
        val next = url.getOrNull(PREFIX.length)
        return url.startsWith(PREFIX, ignoreCase = true) && (next == '/' || next == '?' || next == '#')
    }

    /** The invite code in [url], upper-cased, or null when it names the game itself or is not a match link. */
    fun code(url: String?): String? {
        if (!isMatchLink(url)) return null
        return url!!.substring(PREFIX.length)
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .filter { it.isLetterOrDigit() }
            .uppercase()
            .ifEmpty { null }
    }
}

/**
 * One step of an OAuth sign-in.
 *
 * The flow cannot complete in one call: the client has to open a browser, the user consents, and the
 * provider redirects back into the app. So [begin] hands back a URL to open and [complete] takes the
 * redirect it eventually receives.
 */
data class StoreAuthChallenge(
    /** Open this in a browser / custom tab. */
    val authorizeUrl: String,
    /** The redirect the provider will send the user back to; the host must be able to receive it. */
    val redirectUrl: String,
)

/**
 * The account port.
 *
 * Session persistence is the implementation's problem, not the caller's: [current] answers from a stored
 * refresh token where one exists, so a signed-in user stays signed in across launches.
 */
interface StoreAccountService {
    fun authAvailable(): Boolean = false

    /**
     * The providers this build can actually sign in with.
     *
     * Not the same as [StoreProvider.entries]: a provider needs an OAuth app registered on the Supabase
     * project before it works, and offering a button that cannot succeed is worse than not offering it.
     * The launcher decides, because it is what knows which credentials were configured.
     */
    fun providers(): List<StoreProvider> = emptyList()

    /**
     * The signed-in account, or null.
     *
     * Cheap while a session is live, but NOT on the first call after a restart: an implementation that
     * remembers the sign-in has to exchange its stored credential for a session, which is a network round
     * trip with a network timeout behind it. Call it off the main thread and off the startup path;
     * [hasStoredSession] answers "is anyone signed in" without going anywhere.
     */
    fun current(): StoreAccount? = null

    /**
     * Whether a session is live, or can be restored from a stored credential, WITHOUT a network call.
     *
     * The cheap half of [current]: it says a restore is worth starting, not that it will succeed (the
     * stored credential may have been revoked, which only the exchange finds out).
     */
    fun hasStoredSession(): Boolean = false

    /**
     * Start a sign-in with [provider]; the caller opens [StoreAuthChallenge.authorizeUrl]. Once any account is
     * saved on the device, the provider is asked to show its account picker, so a second account can be added.
     */
    fun begin(provider: StoreProvider): StoreResult<StoreAuthChallenge> =
        StoreResult.Unavailable("Sign-in is not available in this build")

    /**
     * Finish a sign-in from the redirect the provider sent back.
     *
     * [redirect] is the whole URL, because Supabase returns the tokens in the fragment or as a `code`
     * depending on the flow, and picking them apart is the implementation's job.
     */
    fun complete(redirect: String): StoreResult<StoreAccount> =
        StoreResult.Unavailable("Sign-in is not available in this build")

    fun signOut() {}

    /**
     * Permanently delete the signed-in account and everything stored with it: the publisher profile, published
     * projects and their files, reviews, likes, follows, challenge results, AI points and usage, and push
     * registrations. Signs out on success. Google Play requires this for apps that create accounts.
     */
    fun deleteAccount(): StoreResult<Unit> = StoreResult.Unavailable("Sign-in is not available in this build")

    /**
     * Tell the backend that this session owns the device holding [pushToken].
     *
     * Push registration is anonymous and has to be: a review decision has to reach a device whose user
     * signed out days ago, and registration happens at launch, before any session is restored. So the
     * device row carries no account until this binds it, and a notification addressed to an account
     * reaches an unbound device never. Re-registering with a session would bind it too, but registration
     * replaces the device's topic list wholesale and would silently unsubscribe it from every broadcast.
     *
     * Lives on this port because it is a statement about the session, and the session is what this owns.
     * False means the backend has no device with that token, so registration has not happened yet.
     */
    fun bindPushDevice(pushToken: String): StoreResult<Boolean> =
        StoreResult.Unavailable("Sign-in is not available in this build")

    /**
     * Hand the backend the platform's statement about which build this is, as the current session (or as
     * nobody, signed out).
     *
     * The backend is shared by every build of this open-source app, and it can only tell an official one
     * from a modified one by a statement the app cannot write itself (see [BuildAttestation]). The answer is
     * whether the backend took this for an official build. Nothing in the app depends on it: it is the
     * backend's to act on.
     *
     * Lives on this port for the reason [bindPushDevice] does: it is a statement about the session.
     */
    fun attestBuild(attestation: BuildAttestation): StoreResult<Boolean> =
        StoreResult.Unavailable("Sign-in is not available in this build")

    // ---- several accounts on one device ----
    //
    // Signing in while signed in ADDS an account: the one in use stays saved, and [switchTo] goes back to it
    // without the browser. [signOut] and [deleteAccount] act on the account in use only.

    /**
     * Every account saved on this device, in the order they were added, including the one in use. Read from
     * storage, never the network, so a list can be drawn from it at any time.
     */
    fun savedAccounts(): List<StoreAccount> = emptyList()

    /**
     * Make the saved account [userId] the one in use, exchanging its stored credential for a session (a network
     * call). On failure the account that was in use stays in use; a credential the server refused is forgotten.
     */
    fun switchTo(userId: String): StoreResult<StoreAccount> =
        StoreResult.Unavailable("Switching accounts is not available in this build")

    /**
     * Forget the saved account [userId] on this device and end its session here. For the account in use this is
     * [signOut].
     */
    fun removeSaved(userId: String) {}

    /** Remember what the profile read learned about [account] (handle, name, moderator), for [savedAccounts]. */
    fun noteProfile(account: StoreAccount) {}

    companion object {
        val Unsupported: StoreAccountService = object : StoreAccountService {}
    }
}

/** What a submission is asking the moderators to publish. */
data class StoreSubmissionRequest(
    /** Null for a first submission (a new item is created); set to publish a new version of one you own. */
    val itemSlug: String? = null,
    val title: String,
    val summary: String,
    val description: String,
    val category: String,
    val language: String? = null,
    val tags: List<String> = emptyList(),
    val highlights: List<String> = emptyList(),
    /**
     * Local image files to publish with the project, at most six.
     *
     * Uploaded to the PRIVATE bucket with the archive and copied to the public one on approval, exactly as
     * the payload is: a submitter writing straight to the public bucket would be free image hosting no
     * moderator ever sees.
     */
    val screenshotPaths: List<String> = emptyList(),
    /**
     * The project's own launcher icon, as a local image file. Null when it has none to publish.
     *
     * Travels the same private-bucket-then-approval route as the screenshots, and for the same reason.
     * The engine resolves it from the project rather than asking the submitter for one: the app already
     * has an icon, and a store that made you upload it again would mostly be a store of default glyphs.
     */
    val iconPath: String? = null,
    val version: String = "1.0.0",
    val changelog: String? = null,
    /**
     * The installed plugins the project needs to open, worked out by the IDE from the project rather than
     * asked for. Sent with the version, so a device without one is offered the plugin before the install.
     */
    val requiredPlugins: List<String> = emptyList(),
    /**
     * Whether the listing fields above are an EDIT to the item, rather than a repeat of what it says.
     *
     * Only meaningful with [itemSlug] set. A new version does not rewrite its listing by itself: the text
     * belongs to the item row, and a submission that quietly overwrote it would publish an edit nobody
     * reviewed. Set, the fields travel with the version as a proposed change and are applied when a
     * moderator approves it. Left false, the item keeps every word it has.
     */
    val editsListing: Boolean = false,
    /**
     * The owner's translations of the listing, by language tag, as the COMPLETE set: a language missing here is
     * removed when the version is approved. Null leaves the listing's translations as they are, which is what
     * a form that never loaded them must send. Travels with the version and is applied on approval, like
     * every other listing edit, so a moderator sees it first.
     */
    val translations: Map<String, ListingText>? = null,
)

/**
 * One file that will go into the submitted zip.
 *
 * Surfaced to the caller so the submit screen can show exactly what is about to be uploaded — the design
 * calls for the file list and total size to be confirmed, and a user publishing their own project has a
 * right to see precisely what leaves the device.
 */
data class PackagedFile(val path: String, val sizeBytes: Long)

/**
 * A project packaged and ready to submit, before anything is uploaded.
 *
 * [excluded] is the interesting half: it names what was deliberately left out (build output, `.git`,
 * keystores, `local.properties`) so the confirmation step can prove a keystore is not in the archive
 * rather than merely promising it.
 */
data class PackagedProject(
    val files: List<PackagedFile>,
    val excluded: List<String>,
    val totalBytes: Long,
    val sha256: String,
    /** Where the built zip landed on disk; the caller uploads and then deletes it. */
    val archivePath: String,
) {
    val fileCount: Int get() = files.size
}

/**
 * One listing the signed-in account publishes, as the submit screen needs it to offer an UPDATE.
 *
 * Carries the listing's own text as well as its identity, because an update form that could not show what
 * the listing already says is a form that asks for it to be typed again. Every field here is what the
 * store has now; what the publisher changes travels with the new version as an edit for review (see
 * [StoreSubmissionRequest.editsListing]).
 */
data class StorePublishedItem(
    val slug: String,
    val title: String,
    /** The item's own review state: `approved`, `pending`, `rejected`, `unpublished`. */
    val status: String,
    /** The version people can install right now, or null while the first one is still under review. */
    val publishedVersion: String? = null,
    /** The highest version this account has SENT for the item, approved or not. Null when none parses. */
    val highestVersion: String? = null,
    /**
     * The listing's published app icon, as a path in the public media bucket.
     *
     * Null for an item whose first version is still in review: the icon is copied into the public bucket
     * by approval, so before then there is nothing a client may read.
     */
    val iconPath: String? = null,
    /** The listing's one-line summary, as the store has it now. */
    val summary: String = "",
    /** The listing's long description, as the store has it now. */
    val description: String = "",
    /** The category slug the listing sits under. */
    val category: String = "",
    val tags: List<String> = emptyList(),
    /**
     * The screenshots the listing shows, as paths in the public media bucket.
     *
     * Offered so an update can keep them: the store records the screenshots a version was approved with,
     * so a version that ships none leaves the gallery as it was, and a version that ships one replaces the
     * whole gallery with it.
     */
    val screenshots: List<String> = emptyList(),
    /**
     * Whether the publisher hid this listing themselves, which is what lets them show it again.
     *
     * A listing a moderator took down is also `unpublished`, but without this, and stays down.
     */
    val hiddenByOwner: Boolean = false,
    /** The listing's translations as the store has them now, by language tag; prefilled into an update. */
    val translations: Map<String, ListingText> = emptyMap(),
)

/**
 * The signed-in account's own publisher profile: the row a reader sees, as its owner sees it.
 *
 * Distinct from [StoreAccount], which is the session. This is the public identity the store shows next to
 * a project, and the only part of it the owner can change is the first five fields.
 */
data class StorePublisherProfile(
    val handle: String,
    val displayName: String,
    val bio: String? = null,
    val location: String? = null,
    val linkUrl: String? = null,
    /** From the identity provider. Not owner-editable, which is why it is not in the group above. */
    val avatarUrl: String? = null,
    val verified: Boolean = false,
    val banned: Boolean = false,
    val followers: Int = 0,
    /** Listings that are live. */
    val publishedCount: Int = 0,
    /** Versions still waiting on a moderator. */
    val pendingCount: Int = 0,
    val totalInstalls: Int = 0,
    val totalLikes: Int = 0,
    /** Weighted across the account's catalogue; null until something has been rated. */
    val averageRating: Float? = null,
    /**
     * Whether this account is a store moderator.
     *
     * Carried on the profile because the profile is already read the moment a session is adopted, so the
     * app learns it without a second call. It is not a permission: every moderator function re-checks
     * `store_is_admin()` in its own body. It is what decides whether a moderation surface is drawn at all.
     */
    val isModerator: Boolean = false,
    /** How many submissions are waiting for a decision, store-wide. Zero for a non-moderator. */
    val moderationQueue: Int = 0,
)

/** The outcome of a submission. [reviewNote] carries a rejection reason once a moderator has answered. */
data class StoreSubmissionStatus(
    val itemSlug: String,
    val version: String,
    val status: String,
    val reviewNote: String? = null,
    val submittedAt: String? = null,
    /** The listing's title. Null only for a row read back before the item row existed. */
    val itemTitle: String? = null,
)

/**
 * The submission port.
 *
 * Packaging is separate from uploading on purpose. [pack] is local and cheap to re-run; the submit screen
 * shows its result and only then does [submit] send anything. That split is what makes "show the file
 * list and total size for confirmation" possible.
 */
interface StoreSubmissionService {
    fun submissionsAvailable(): Boolean = false

    /** Zip [projectRoot] into a submittable archive, excluding build output and secrets. */
    fun pack(projectRoot: String): StoreResult<PackagedProject> =
        StoreResult.Unavailable("Submissions are not available in this build")

    /** Upload [packaged] and create the pending item/version rows. Requires a signed-in account. */
    fun submit(request: StoreSubmissionRequest, packaged: PackagedProject): StoreResult<StoreSubmissionStatus> =
        StoreResult.Unavailable("Submissions are not available in this build")

    /** The signed-in account's own submissions, newest first — the "under review" list. */
    fun mine(): StoreResult<List<StoreSubmissionStatus>> = StoreResult.Ok(emptyList())

    /**
     * The listings this account publishes, so a submission can be offered as an update to one of them.
     *
     * Separate from [mine], which answers "what is under review": an item whose only version was approved
     * months ago has nothing in that list and is exactly what someone wants to update.
     */
    fun myItems(): StoreResult<List<StorePublishedItem>> = StoreResult.Ok(emptyList())

    /**
     * Withdraw a still-pending submission. [reason] is the publisher's optional answer to "why", one of
     * `fix`, `listing`, `slow`, `changed_mind` (null when they skipped it); the store drops any other value.
     */
    fun withdraw(itemSlug: String, version: String, reason: String? = null): StoreResult<Unit> =
        StoreResult.Unavailable("Submissions are not available in this build")

    /**
     * Delete a submission that was rejected or withdrawn, and the uploaded files behind it.
     *
     * Not offered for a pending one (withdraw it first) or an approved one (it is the listing's published
     * history). Deleting the only submission of a project that never went live takes the project with it,
     * which is the point: a refused first submission otherwise sits in the publisher's lists forever and
     * counts against their item quota.
     */
    fun deleteSubmission(itemSlug: String, version: String): StoreResult<Unit> =
        StoreResult.Unavailable("Submissions are not available in this build")

    /**
     * Hide a live listing from the store, or show one its publisher hid again.
     *
     * Hidden is the existing `unpublished` state: nobody else can find, open or install it, and people who
     * already installed it keep their copy. Only a listing its owner hid can be shown again this way; one a
     * moderator took down cannot. [StoreResult.Failed] carries a sentence to show as it is.
     */
    fun setItemHidden(itemSlug: String, hidden: Boolean): StoreResult<Unit> =
        StoreResult.Unavailable("Submissions are not available in this build")

    /**
     * Delete one of this account's listings for good: every version, the files behind them, and its
     * ratings, likes and install count. Works in any state, including one a moderator took down.
     *
     * The project on the device is untouched. [StoreResult.Failed] carries a sentence to show as it is.
     */
    fun deleteItem(itemSlug: String): StoreResult<Unit> =
        StoreResult.Unavailable("Submissions are not available in this build")

    /**
     * The caller's own profile, created from the identity provider if this account has none yet.
     *
     * Get-or-create rather than a plain read: the publisher row is what a handle and a display name live
     * on, and until this existed it was written by the submit flow alone, named after a fragment of a
     * user id. An account that has signed in has an identity to show whether or not it has published.
     */
    fun myProfile(): StoreResult<StorePublisherProfile?> =
        StoreResult.Unavailable("Submissions are not available in this build")

    /** Save the owner-editable half of the profile. [StoreResult.Failed] carries a message to show as it is. */
    fun saveProfile(
        handle: String,
        displayName: String,
        bio: String? = null,
        location: String? = null,
        linkUrl: String? = null,
    ): StoreResult<StorePublisherProfile?> =
        StoreResult.Unavailable("Submissions are not available in this build")

    /** Whether [handle] is free, for the form to answer while it is being typed. Your own handle is free. */
    fun handleAvailable(handle: String): StoreResult<Boolean> =
        StoreResult.Unavailable("Submissions are not available in this build")

    companion object {
        val Unsupported: StoreSubmissionService = object : StoreSubmissionService {}
    }
}
