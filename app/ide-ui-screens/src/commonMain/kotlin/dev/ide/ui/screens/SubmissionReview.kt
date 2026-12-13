package dev.ide.ui.screens

import dev.ide.ui.generated.resources.submit_field_description

import dev.ide.ui.generated.resources.submit_field_summary

import dev.ide.ui.generated.resources.submit_field_title

import dev.ide.ui.generated.resources.mod_translations_cleared

import dev.ide.ui.generated.resources.submit_translations

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.distinctKeys
import dev.ide.ui.itemsKeyed
import dev.ide.ui.backend.StoreService
import dev.ide.ui.backend.UiListingEdit
import dev.ide.ui.backend.UiListingText
import dev.ide.ui.backend.UiPendingSubmission
import dev.ide.ui.backend.UiStoreItem
import dev.ide.ui.backend.UiStoreItemKind
import dev.ide.ui.components.Chip
import dev.ide.ui.components.Eyebrow
import dev.ide.ui.components.ExternalLinkGuard
import dev.ide.ui.components.LinearProgressIndicator
import dev.ide.ui.components.PillChip
import dev.ide.ui.generated.resources.*
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.theme.Symbol
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * One submission, reviewed the way it will be seen.
 *
 * The queue used to be a column of cards that each tried to hold everything, so a reviewer read a file
 * manifest and a diff of field names and had to imagine the listing. This is a page per submission with
 * three views of it:
 *
 *  - **Store page** — the listing exactly as the store will draw it once approved: the real hero, CTA,
 *    screenshots, About and spec table (see [storeListingPreview]), with this version's proposed text,
 *    icon and screenshots applied. Above it, the row it will appear as in search and on shelves.
 *  - **Details** — the checks, who sent it, the submission's facts, what the listing text changes from and
 *    to, and the changelog.
 *  - **Files** — the whole manifest, filterable.
 *
 * The decision is pinned at the bottom of all three, with Download beside it: the archive unpacked as a
 * `review-…` project to open and read (never built from here; see `StoreService.checkOutSubmission`).
 */
@Composable
internal fun SubmissionReview(
    backend: IdeBackend,
    submission: UiPendingSubmission,
    /** 1-based position in the queue, and the queue's size. */
    position: Int,
    total: Int,
    working: Boolean,
    notice: String?,
    onDismissNotice: () -> Unit,
    checkout: CheckoutState,
    onBack: () -> Unit,
    onPrevious: (() -> Unit)?,
    onNext: (() -> Unit)?,
    onApprove: (note: String?, clearIcon: Boolean) -> Unit,
    onReject: (note: String) -> Unit,
    onDownload: (() -> Unit)?,
    onOpenProject: (String) -> Unit,
    onOpenPublisher: (String) -> Unit,
    /** Which view opens first. Always the store page in the app; the snapshots draw the others. */
    startTab: ReviewTab = ReviewTab.Store,
) {
    val c = MaterialTheme.colorScheme
    var tab by remember(submission.versionId) { mutableStateOf(startTab) }
    var approving by remember(submission.versionId) { mutableStateOf(false) }
    var rejecting by remember(submission.versionId) { mutableStateOf(false) }
    val preview = remember(backend, submission.versionId) { submissionPreviewBackend(backend, submission) }
    val item = remember(submission.versionId) { submission.asStoreItem() }
    val checks = submissionChecks(submission, item)

    Column(Modifier.fillMaxSize().background(c.background), horizontalAlignment = Alignment.CenterHorizontally) {
        ReviewTopBar(submission, position, total, onBack, onPrevious, onNext)
        Column(Modifier.widthIn(max = 720.dp).fillMaxWidth().weight(1f)) {
            ReviewTabs(tab, submission.files.size.takeIf { it > 0 } ?: submission.fileCount, checks) { tab = it }
            if (working || checkout is CheckoutState.Working) LinearProgressIndicator(Modifier.fillMaxWidth())
            notice?.let { ReviewNotice(it, onDismissNotice) }
            (checkout as? CheckoutState.Failed)?.let { ReviewNotice(it.message, onDismiss = null, error = true) }
            (checkout as? CheckoutState.Done)?.let {
                ReviewNotice(stringResource(Res.string.mod_downloaded, it.rootPath.substringAfterLast('/')), onDismiss = null)
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // Publisher-written prose with links in it: a moderator is exactly who taps them.
                ExternalLinkGuard {
                    when (tab) {
                        ReviewTab.Store -> StorePreviewTab(preview, item)
                        ReviewTab.Details -> DetailsTab(submission, checks, onOpenPublisher)
                        ReviewTab.Files -> FilesTab(submission)
                    }
                }
            }
        }
        DecisionBar(
            enabled = !working,
            checkout = checkout,
            onDownload = onDownload,
            onOpenProject = onOpenProject,
            onReject = { rejecting = true },
            onApprove = { approving = true },
        )
    }

    if (approving) {
        ApproveSheet(
            submission = submission,
            title = item.title,
            onDismiss = { approving = false },
            onApprove = { note, clear -> approving = false; onApprove(note, clear) },
        )
    }
    if (rejecting) {
        RejectSheet(
            title = item.title,
            onDismiss = { rejecting = false },
            onReject = { note -> rejecting = false; onReject(note) },
        )
    }
}

/** Where a submission's review copy stands. Held by the hub, per version, so leaving the page keeps it. */
internal sealed interface CheckoutState {
    data object Idle : CheckoutState
    data object Working : CheckoutState
    data class Done(val rootPath: String) : CheckoutState
    data class Failed(val message: String) : CheckoutState
}

internal enum class ReviewTab { Store, Details, Files }

// ---------------------------------------------------------------------------------------------------------
// The submission as a store listing
// ---------------------------------------------------------------------------------------------------------

/**
 * [base], except that the submission's own image paths resolve from the PRIVATE uploads bucket.
 *
 * The preview draws through the store page's own composables, and they fetch every image with
 * `screenshotFile`, which is anonymous and public-bucket only. Routing is by membership: the version's own
 * screenshots and icon are private, while the fallbacks (the live listing's screenshots and icon, used when
 * this version ships none) are public and keep going through the public cache. Translation is off, because
 * an unapproved listing has nothing on the server to translate.
 */
internal fun submissionPreviewBackend(base: IdeBackend, submission: UiPendingSubmission): IdeBackend {
    val private = (submission.screenshotPaths + listOfNotNull(submission.iconPath)).toSet()
    val store = object : StoreService by base.store {
        override suspend fun screenshotFile(storagePath: String): String? =
            if (storagePath in private) base.store.submissionImageFile(storagePath) else base.store.screenshotFile(storagePath)

        override fun translationAvailable(): Boolean = false
    }
    return object : IdeBackend by base {
        override val store: StoreService = store
    }
}

/**
 * What approving would publish, as the store's own item type.
 *
 * The live listing with this version's proposed edits applied (approval applies them), its version, size
 * and changelog, and its own screenshots and icon, falling back to the listing's where it ships none — which
 * is what approval does too. Ratings are left unknown: the page must not invent a score.
 */
internal fun UiPendingSubmission.asStoreItem(): UiStoreItem {
    val proposed = edits.associate { it.field to it.proposed }
    val tags = proposed["tags"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: listing.tags
    val summary = proposed["summary"] ?: listing.summary
    return UiStoreItem(
        id = listing.slug,
        kind = UiStoreItemKind.Community,
        title = proposed["title"] ?: listing.title,
        summary = summary,
        description = (proposed["description"] ?: listing.description).ifBlank { summary },
        category = proposed["category"] ?: listing.category,
        tags = tags,
        author = submitter?.displayName ?: submitter?.handle?.let { "@$it" },
        authorHandle = submitter?.handle,
        verified = submitter?.verified == true,
        installs = listing.installs,
        version = version,
        downloadBytes = sizeBytes,
        changelog = changelog,
        language = listing.language,
        screenshots = screenshotPaths.ifEmpty { listing.screenshots },
        iconPath = iconPath ?: listing.iconPath,
    )
}

/** True for a listing that has never been approved: approving it puts a new project in the store. */
internal val UiPendingSubmission.isNewListing: Boolean get() = listing.status == "pending" || listing.status == "draft"

@Composable
private fun StorePreviewTab(preview: IdeBackend, item: UiStoreItem) {
    val shots = rememberListingShots(preview, item)
    var lightbox by remember(item.id) { mutableIntStateOf(-1) }
    val now = remember { dev.ide.ui.platform.nowMillis() }
    val c = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) { distinctKeys {
        item("banner") {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)
                    .clip(RoundedCornerShape(16.dp)).background(c.tertiaryContainer)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Symbol(CaSymbols.visibility, contentDescription = null, size = 18.dp, tint = c.onTertiaryContainer)
                Text(
                    stringResource(Res.string.mod_preview_banner),
                    style = MaterialTheme.typography.bodySmall,
                    color = c.onTertiaryContainer,
                )
            }
        }
        item("lists_head") {
            Eyebrow(stringResource(Res.string.mod_preview_in_lists), Modifier.padding(start = 20.dp, top = 10.dp, bottom = 4.dp))
        }
        item("lists_row") {
            // The row it will be, through the shelves' own composable. Taps do nothing: it is a picture.
            StoreItemRow(item, index = 0, onOpenItem = {}, backend = preview)
        }
        item("page_head") {
            Eyebrow(stringResource(Res.string.mod_preview_page), Modifier.padding(start = 20.dp, top = 18.dp, bottom = 10.dp))
        }
        storeListingPreview(preview, item, shots, now) { lightbox = it }
    } }
    if (lightbox >= 0) {
        ScreenshotLightbox(preview, item, shots, lightbox, onClose = { lightbox = -1 }, onIndex = { lightbox = it })
    }
    }
}

// ---------------------------------------------------------------------------------------------------------
// Checks
// ---------------------------------------------------------------------------------------------------------

internal enum class CheckLevel { High, Mid, Info }

internal data class SubmissionCheck(val level: CheckLevel, val title: String, val detail: String? = null)

/**
 * What can be flagged without downloading anything: the listing text, the file manifest and the submitter.
 *
 * The rules are the admin page's (`supabase/admin/lib/checks.ts`) where they need only the manifest — AI chat
 * history under `.platform/agent/` and binaries in the source — plus [listingIssues], the same listing rules
 * the publish form warns with. The code checks that need the zip's contents stay on the web page.
 */
@Composable
internal fun submissionChecks(submission: UiPendingSubmission, item: UiStoreItem): List<SubmissionCheck> {
    val out = mutableListOf<SubmissionCheck>()
    if (submission.submitter?.banned == true) {
        out += SubmissionCheck(CheckLevel.High, stringResource(Res.string.mod_check_banned), stringResource(Res.string.mod_check_banned_why))
    }
    val names = submission.files.map { it.path }
    val agent = names.filter { AGENT_HISTORY.containsMatchIn(it) }
    if (agent.isNotEmpty()) {
        out += SubmissionCheck(CheckLevel.High, stringResource(Res.string.mod_check_agent), stringResource(Res.string.mod_check_agent_why, agent.size))
    }
    val binaries = names.filter { BINARY_EXT.containsMatchIn(it) }
    if (binaries.isNotEmpty()) {
        out += SubmissionCheck(CheckLevel.Mid, stringResource(Res.string.mod_check_binaries, binaries.size), binaries.take(4).joinToString(", "))
    }
    listingIssues(item.title, item.summary, item.description).forEach { issue ->
        out += when (issue) {
            ListingIssue.NotEnglish -> SubmissionCheck(CheckLevel.Mid, stringResource(Res.string.mod_check_english))
            ListingIssue.WeakSummary -> SubmissionCheck(CheckLevel.Mid, stringResource(Res.string.mod_check_summary))
            ListingIssue.Spammy -> SubmissionCheck(CheckLevel.High, stringResource(Res.string.mod_check_spam))
        }
    }
    // Translations are written in other languages on purpose, so only the spam rule applies to them.
    if (submission.translations.orEmpty().values.any { t ->
            ListingIssue.Spammy in listingIssues(t.title.orEmpty(), t.summary.orEmpty(), t.description.orEmpty())
        }
    ) {
        out += SubmissionCheck(CheckLevel.High, stringResource(Res.string.mod_check_spam))
    }
    if (item.screenshots.isEmpty()) {
        out += SubmissionCheck(CheckLevel.Mid, stringResource(Res.string.mod_check_no_shots), stringResource(Res.string.mod_check_no_shots_why))
    }
    if (item.iconPath == null) {
        out += SubmissionCheck(CheckLevel.Info, stringResource(Res.string.mod_check_no_icon), stringResource(Res.string.mod_check_no_icon_why))
    }
    return out.sortedBy { it.level.ordinal }
}

/** The non-composable half of [submissionChecks], for the queue's row: how many High/Mid flags there are. */
internal fun flagCount(submission: UiPendingSubmission): Int {
    val item = submission.asStoreItem()
    var n = 0
    if (submission.submitter?.banned == true) n++
    if (submission.files.any { AGENT_HISTORY.containsMatchIn(it.path) }) n++
    if (submission.files.any { BINARY_EXT.containsMatchIn(it.path) }) n++
    n += listingIssues(item.title, item.summary, item.description).size
    if (item.screenshots.isEmpty()) n++
    return n
}

private val AGENT_HISTORY = Regex("""(^|/)\.platform/agent/""")
private val BINARY_EXT = Regex("""\.(jar|aar|so|dex|apk|aab|exe|dll|bin|zip|7z|rar)$""", RegexOption.IGNORE_CASE)

@Composable
private fun ChecksCard(checks: List<SubmissionCheck>) {
    val c = MaterialTheme.colorScheme
    ReviewCard(stringResource(Res.string.mod_checks_title)) {
        if (checks.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Symbol(CaSymbols.checkCircle, contentDescription = null, size = 20.dp, tint = c.primary)
                Text(stringResource(Res.string.mod_checks_clear), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            }
            return@ReviewCard
        }
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            checks.forEach { check ->
                val (glyph, tint) = when (check.level) {
                    CheckLevel.High -> CaSymbols.error to c.error
                    CheckLevel.Mid -> CaSymbols.warning to c.tertiary
                    CheckLevel.Info -> CaSymbols.info to c.onSurfaceVariant
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Symbol(glyph, contentDescription = null, size = 20.dp, tint = tint)
                    Column(Modifier.weight(1f)) {
                        Text(check.title, style = MaterialTheme.typography.titleSmall, color = c.onSurface)
                        check.detail?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------
// Details and files
// ---------------------------------------------------------------------------------------------------------

@Composable
private fun DetailsTab(submission: UiPendingSubmission, checks: List<SubmissionCheck>, onOpenPublisher: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    val now = remember { dev.ide.ui.platform.nowMillis() }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp)) { distinctKeys {
        item("checks") { ChecksCard(checks) }
        item("publisher") {
            val s = submission.submitter
            ReviewCard(stringResource(Res.string.mod_detail_publisher)) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .then(if (s?.handle != null) Modifier.clickable { onOpenPublisher(s.handle!!) } else Modifier)
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(c.secondaryContainer), contentAlignment = Alignment.Center) {
                        Text(
                            (s?.displayName ?: s?.handle ?: "?").take(1).uppercase(),
                            style = MaterialTheme.typography.titleMedium,
                            color = c.onSecondaryContainer,
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(s?.label ?: "unknown", style = MaterialTheme.typography.titleSmall, color = c.onSurface)
                            if (s?.verified == true) Symbol(CaSymbols.verified, contentDescription = null, size = 15.dp, tint = c.primary)
                        }
                        s?.handle?.let { Text("@$it", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant) }
                    }
                    if (s?.banned == true) {
                        Chip(stringResource(Res.string.moderation_flag_banned), fill = c.errorContainer, textColor = c.onErrorContainer)
                    }
                    if (s?.handle != null) Symbol(CaSymbols.chevronRight, contentDescription = null, size = 20.dp, tint = c.onSurfaceVariant)
                }
            }
        }
        item("submission") {
            ReviewCard(stringResource(Res.string.mod_detail_submission)) {
                FactRow(
                    stringResource(Res.string.mod_detail_status),
                    stringResource(if (submission.isNewListing) Res.string.mod_detail_kind_new else Res.string.mod_detail_kind_update),
                )
                FactRow(
                    stringResource(Res.string.mod_detail_version),
                    submission.version,
                )
                if (submission.submittedAtMs > 0) {
                    FactRow(
                        stringResource(Res.string.mod_detail_submitted),
                        releaseAge(submission.submittedAtMs, now) ?: "",
                    )
                }
                FactRow(stringResource(Res.string.mod_detail_size), moderationSize(submission.sizeBytes))
                FactRow(stringResource(Res.string.mod_detail_files), submission.fileCount.toString())
                FactRow(stringResource(Res.string.mod_detail_slug), submission.listing.slug, mono = true)
                if (!submission.isNewListing) {
                    FactRow(stringResource(Res.string.mod_detail_installs), submission.listing.installs.toString())
                }
                submission.sha256?.let { FactRow(stringResource(Res.string.mod_detail_sha), it, mono = true) }
            }
        }
        if (submission.edits.isNotEmpty()) {
            item("edits") {
                ReviewCard(stringResource(Res.string.moderation_listing_edit)) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        submission.edits.forEach { EditDiff(it) }
                    }
                }
            }
        }
        // The owner's translations against the listing's: a new language in full, a changed one field by field,
        // and the languages the version removes, which are visible only against what the listing has now.
        submission.translations?.let { proposed -> translationChanges(proposed, submission.listing.translations) }
            ?.takeIf { !it.isEmpty }
            ?.let { changes ->
                item("translations") {
                    ReviewCard(stringResource(Res.string.submit_translations)) {
                        TranslationChangesBody(changes)
                    }
                }
            }
        submission.changelog?.takeIf { it.isNotBlank() }?.let { log ->
            item("changelog") {
                ReviewCard(stringResource(Res.string.moderation_changelog)) {
                    Text(log, style = MaterialTheme.typography.bodyMedium, color = c.onSurface)
                }
            }
        }
    } }
}

/** What a submission's translations change against the listing's, language by language. */
internal data class TranslationChanges(
    val added: List<Pair<String, UiListingText>>,
    /** Language, what it says now, what it will say. */
    val changed: List<Triple<String, UiListingText, UiListingText>>,
    val removed: List<String>,
    val unchanged: List<String>,
) {
    val isEmpty: Boolean get() = added.isEmpty() && changed.isEmpty() && removed.isEmpty()
}

/**
 * [proposed] is the COMPLETE set the listing will have, so a language in [current] that it lacks, or sends
 * with every field blank, is removed. Fields compare trimmed, with blank as absent, because that is how the
 * server stores them. Languages come in the publish form's order.
 */
internal fun translationChanges(proposed: Map<String, UiListingText>, current: Map<String, UiListingText>): TranslationChanges {
    fun String?.clean() = this?.trim()?.takeIf { it.isNotEmpty() }
    fun UiListingText.clean() = UiListingText(title.clean(), summary.clean(), description.clean())
        .takeIf { it.title != null || it.summary != null || it.description != null }
    val next = proposed.mapNotNull { (lang, t) -> t.clean()?.let { lang to it } }.toMap()
    val now = current.mapNotNull { (lang, t) -> t.clean()?.let { lang to it } }.toMap()
    val order = LISTING_LANGUAGE_NAMES.keys.toList()
    fun sorted(langs: Collection<String>) = langs.sortedWith(compareBy({ order.indexOf(it).let { i -> if (i < 0) Int.MAX_VALUE else i } }, { it }))
    val (same, differs) = sorted(next.keys.filter { it in now }).partition { next[it] == now[it] }
    return TranslationChanges(
        added = sorted(next.keys.filter { it !in now }).map { it to next.getValue(it) },
        changed = differs.map { Triple(it, now.getValue(it), next.getValue(it)) },
        removed = sorted(now.keys.filter { it !in next }),
        unchanged = same,
    )
}

@Composable
private fun TranslationChangesBody(changes: TranslationChanges) {
    val c = MaterialTheme.colorScheme
    val nothing = stringResource(Res.string.moderation_edit_nothing)
    val fields = listOf(
        stringResource(Res.string.submit_field_title) to UiListingText::title,
        stringResource(Res.string.submit_field_summary) to UiListingText::summary,
        stringResource(Res.string.submit_field_description) to UiListingText::description,
    )
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (changes.removed.isNotEmpty()) {
            val everything = changes.added.isEmpty() && changes.changed.isEmpty() && changes.unchanged.isEmpty()
            Text(
                if (everything) stringResource(Res.string.mod_translations_cleared)
                else stringResource(Res.string.mod_translations_removed, changes.removed.joinToString { listingLanguageName(it) }),
                style = MaterialTheme.typography.bodyMedium,
                color = c.error,
            )
        }
        changes.added.forEach { (lang, t) ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${listingLanguageName(lang)} · ${stringResource(Res.string.mod_translation_new)}", style = MaterialTheme.typography.labelLarge, color = c.onSurface)
                fields.forEach { (label, get) ->
                    get(t)?.let { DiffSide(label, it, c.primaryContainer.copy(alpha = 0.6f), c.onSurface) }
                }
            }
        }
        changes.changed.forEach { (lang, was, now) ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(listingLanguageName(lang), style = MaterialTheme.typography.labelLarge, color = c.onSurface)
                fields.forEach { (label, get) ->
                    if (get(was) != get(now)) {
                        DiffSide("$label · ${stringResource(Res.string.mod_edit_now)}", get(was) ?: nothing, c.errorContainer.copy(alpha = 0.45f), c.onSurfaceVariant)
                        DiffSide("$label · ${stringResource(Res.string.mod_edit_proposed)}", get(now) ?: nothing, c.primaryContainer.copy(alpha = 0.6f), c.onSurface)
                    }
                }
            }
        }
        if (changes.unchanged.isNotEmpty()) {
            Text(
                stringResource(Res.string.mod_translations_unchanged, changes.unchanged.joinToString { listingLanguageName(it) }),
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
            )
        }
    }
}

/** One proposed field change: what the store says now, struck through in tone, over what it will say. */
@Composable
private fun EditDiff(edit: UiListingEdit) {
    val c = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(edit.field.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.labelLarge, color = c.onSurface)
        DiffSide(stringResource(Res.string.mod_edit_now), edit.current.ifBlank { stringResource(Res.string.moderation_edit_nothing) }, c.errorContainer.copy(alpha = 0.45f), c.onSurfaceVariant)
        DiffSide(stringResource(Res.string.mod_edit_proposed), edit.proposed.ifBlank { stringResource(Res.string.moderation_edit_nothing) }, c.primaryContainer.copy(alpha = 0.6f), c.onSurface)
    }
}

@Composable
private fun DiffSide(label: String, text: String, fill: Color, textColor: Color) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(fill).padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = textColor, modifier = Modifier.width(62.dp).padding(top = 2.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = textColor, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun FactRow(label: String, value: String, mono: Boolean = false) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, modifier = Modifier.width(96.dp))
        SelectionContainer(Modifier.weight(1f)) {
            Text(
                value,
                style = if (mono) MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyMedium,
                color = c.onSurface,
            )
        }
    }
}

@Composable
private fun FilesTab(submission: UiPendingSubmission) {
    val c = MaterialTheme.colorScheme
    var filter by remember(submission.versionId) { mutableStateOf("") }
    val shown = remember(submission.versionId, filter) {
        val q = filter.trim()
        submission.files.filter { q.isEmpty() || it.path.contains(q, ignoreCase = true) }.sortedBy { it.path }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp)) { distinctKeys {
        item("note") {
            Text(
                stringResource(Res.string.mod_files_note),
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
            )
        }
        item("filter") {
            OutlinedTextField(
                value = filter,
                onValueChange = { filter = it },
                singleLine = true,
                label = { Text(stringResource(Res.string.mod_files_filter)) },
                leadingIcon = { Symbol(CaSymbols.search, contentDescription = null, size = 20.dp) },
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
        }
        if (shown.isEmpty()) {
            item("none") {
                Text(stringResource(Res.string.mod_files_none), style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
            }
        }
        itemsKeyed(shown.size, key = { "f:" + shown[it].path }) { i ->
            val file = shown[i]
            val flagged = AGENT_HISTORY.containsMatchIn(file.path) || BINARY_EXT.containsMatchIn(file.path)
            Row(
                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Symbol(
                    if (flagged) CaSymbols.warning else CaSymbols.notes,
                    contentDescription = null,
                    size = 16.dp,
                    tint = if (flagged) c.error else c.outline,
                )
                Text(
                    file.path,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = if (flagged) c.error else c.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(moderationSize(file.sizeBytes), style = MaterialTheme.typography.labelSmall, color = c.outline)
            }
        }
    } }
}

// ---------------------------------------------------------------------------------------------------------
// Chrome: top bar, tabs, notice, cards, decision bar
// ---------------------------------------------------------------------------------------------------------

@Composable
private fun ReviewTopBar(
    submission: UiPendingSubmission,
    position: Int,
    total: Int,
    onBack: () -> Unit,
    onPrevious: (() -> Unit)?,
    onNext: (() -> Unit)?,
) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RoundIcon(CaSymbols.arrowBack, stringResource(Res.string.back), onBack)
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(
                submission.asStoreItemTitle(),
                style = MaterialTheme.typography.titleMedium,
                color = c.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "v${submission.version} · ${submission.submitter?.label ?: "unknown"}",
                style = MaterialTheme.typography.bodySmall,
                color = c.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (total > 1) {
            Text(
                stringResource(Res.string.mod_review_position, position, total),
                style = MaterialTheme.typography.labelLarge,
                color = c.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            RoundIcon(CaSymbols.chevronLeft, stringResource(Res.string.mod_review_previous), onPrevious)
            RoundIcon(CaSymbols.chevronRight, stringResource(Res.string.mod_review_next), onNext)
        }
    }
}

private fun UiPendingSubmission.asStoreItemTitle(): String =
    edits.firstOrNull { it.field == "title" }?.proposed?.takeIf { it.isNotBlank() } ?: listing.title

@Composable
private fun RoundIcon(glyph: Char, description: String, onClick: (() -> Unit)?) {
    val c = MaterialTheme.colorScheme
    Box(
        Modifier.size(44.dp).clip(CircleShape).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Symbol(glyph, description, size = 22.dp, tint = if (onClick != null) c.onSurface else c.onSurface.copy(alpha = 0.3f))
    }
}

@Composable
private fun ReviewTabs(selected: ReviewTab, files: Int, checks: List<SubmissionCheck>, onSelect: (ReviewTab) -> Unit) {
    val serious = checks.count { it.level != CheckLevel.Info }
    LazyRow(
        Modifier.fillMaxWidth().padding(bottom = 6.dp),
        contentPadding = PaddingValues(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { distinctKeys {
        item("store") {
            PillChip(stringResource(Res.string.mod_review_tab_store), selected == ReviewTab.Store, { onSelect(ReviewTab.Store) }, leadingGlyph = CaSymbols.visibility)
        }
        item("details") {
            // The flag count rides on Details: it is where the checks are, and a reviewer on the store page
            // should see that there is something to read before approving.
            val label = stringResource(Res.string.mod_review_tab_details) +
                if (serious > 0) " · " + stringResource(Res.string.mod_row_flags, serious) else ""
            PillChip(label, selected == ReviewTab.Details, { onSelect(ReviewTab.Details) }, leadingGlyph = if (serious > 0) CaSymbols.warning else CaSymbols.info)
        }
        item("files") {
            PillChip(stringResource(Res.string.mod_review_tab_files, files), selected == ReviewTab.Files, { onSelect(ReviewTab.Files) }, leadingGlyph = CaSymbols.folder)
        }
    } }
}

@Composable
internal fun ReviewNotice(text: String, onDismiss: (() -> Unit)?, error: Boolean = false) {
    val c = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (error) c.errorContainer else c.secondaryContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
    ) {
        Row(Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = if (error) c.onErrorContainer else c.onSecondaryContainer,
                modifier = Modifier.weight(1f),
            )
            if (onDismiss != null) RoundIcon(CaSymbols.close, stringResource(Res.string.dismiss), onDismiss)
        }
    }
}

@Composable
private fun ReviewCard(title: String, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(18.dp)) {
            Eyebrow(title)
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

/**
 * The decision, pinned under every tab.
 *
 * Download sits apart from the two verdicts, and both verdicts open a sheet rather than acting: approval has
 * no undo and publishes at once, and a rejection is nothing without its note.
 */
@Composable
private fun DecisionBar(
    enabled: Boolean,
    checkout: CheckoutState,
    onDownload: (() -> Unit)?,
    onOpenProject: (String) -> Unit,
    onReject: () -> Unit,
    onApprove: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    Surface(color = c.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            HorizontalDivider(color = c.outlineVariant.copy(alpha = 0.5f))
            Row(
                Modifier.widthIn(max = 720.dp).fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (checkout) {
                    is CheckoutState.Done -> FilledTonalButton(onClick = { onOpenProject(checkout.rootPath) }) {
                        Symbol(CaSymbols.folderOpen, contentDescription = null, size = 18.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(Res.string.mod_open_project), maxLines = 1)
                    }
                    else -> if (onDownload != null) {
                        val busy = checkout is CheckoutState.Working
                        FilledTonalButton(onClick = onDownload, enabled = !busy) {
                            Symbol(if (busy) CaSymbols.downloading else CaSymbols.download, contentDescription = null, size = 18.dp)
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(if (busy) Res.string.mod_downloading else Res.string.mod_download), maxLines = 1)
                        }
                    }
                }
                OutlinedButton(onClick = onReject, enabled = enabled, modifier = Modifier.weight(1f)) {
                    Text(stringResource(Res.string.moderation_reject), color = if (enabled) c.error else Color.Unspecified, maxLines = 1)
                }
                Button(onClick = onApprove, enabled = enabled, modifier = Modifier.weight(1f)) {
                    Text(stringResource(Res.string.moderation_approve), maxLines = 1)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------
// Decision sheets
// ---------------------------------------------------------------------------------------------------------

/**
 * Confirming an approval: what it does, an optional note, and — only when this version ships no icon while
 * the listing has one — whether to keep the listing's icon. Only the publisher knows whether they removed
 * theirs, so the sheet asks rather than guesses, defaulting to keep.
 */
@Composable
internal fun ApproveSheet(
    submission: UiPendingSubmission,
    title: String,
    onDismiss: () -> Unit,
    onApprove: (note: String?, clearIcon: Boolean) -> Unit,
) {
    val asksAboutIcon = submission.iconPath == null && submission.listing.iconPath != null
    var note by remember { mutableStateOf("") }
    var clearIcon by remember { mutableStateOf(false) }
    DecisionSheet(onDismiss) {
        Text(stringResource(Res.string.mod_approve_title, title, submission.version), style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(Res.string.mod_approve_body, submission.submitter?.label ?: "the publisher"),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (asksAboutIcon) {
            Text(stringResource(Res.string.mod_icon_question), style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillChip(stringResource(Res.string.moderation_icon_keep), !clearIcon, { clearIcon = false })
                PillChip(stringResource(Res.string.moderation_icon_clear), clearIcon, { clearIcon = true })
            }
        }
        OutlinedTextField(
            value = note,
            onValueChange = { if (it.length <= 1000) note = it },
            label = { Text(stringResource(Res.string.mod_approve_note)) },
            minLines = 2,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { onApprove(note.trim().ifEmpty { null }, clearIcon) },
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text(stringResource(Res.string.moderation_approve)) }
    }
}

/** One canned rejection reason: its chip label and the sentence it puts in the note. */
private data class CannedReason(val label: StringResource, val text: StringResource)

/** The admin page's reasons (`components/review/DecisionBar.tsx`), so both surfaces send the same sentences. */
private val CANNED_REASONS = listOf(
    CannedReason(Res.string.mod_reason_english, Res.string.mod_reason_english_text),
    CannedReason(Res.string.mod_reason_screenshots, Res.string.mod_reason_screenshots_text),
    CannedReason(Res.string.mod_reason_summary, Res.string.mod_reason_summary_text),
    CannedReason(Res.string.mod_reason_starter, Res.string.mod_reason_starter_text),
    CannedReason(Res.string.mod_reason_notyours, Res.string.mod_reason_notyours_text),
    CannedReason(Res.string.mod_reason_spam, Res.string.mod_reason_spam_text),
    CannedReason(Res.string.mod_reason_privacy, Res.string.mod_reason_privacy_text),
    CannedReason(Res.string.mod_reason_icon, Res.string.mod_reason_icon_text),
)

/**
 * Writing the rejection. A reason chip adds its sentence to the note and a second tap takes it out again;
 * the note stays editable, because a good rejection says what is wrong with THIS project. The button stays
 * off until there is a note, as the database requires.
 */
@Composable
internal fun RejectSheet(title: String, onDismiss: () -> Unit, onReject: (String) -> Unit) {
    var note by remember { mutableStateOf("") }
    val texts = CANNED_REASONS.associate { it.label to stringResource(it.text) }
    DecisionSheet(onDismiss) {
        Text(stringResource(Res.string.moderation_reject_title, title), style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(Res.string.moderation_reject_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Eyebrow(stringResource(Res.string.mod_reject_reasons))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CANNED_REASONS.forEach { reason ->
                val sentence = texts.getValue(reason.label)
                val on = sentence in note
                PillChip(
                    label = stringResource(reason.label),
                    selected = on,
                    onClick = {
                        note = if (on) {
                            note.replace(sentence, "").lines().filter { it.isNotBlank() }.joinToString("\n\n")
                        } else {
                            listOf(note.trim(), sentence).filter { it.isNotEmpty() }.joinToString("\n\n")
                        }
                    },
                    height = 34.dp,
                )
            }
        }
        OutlinedTextField(
            value = note,
            onValueChange = { note = it },
            label = { Text(stringResource(Res.string.moderation_reject_note)) },
            minLines = 3,
            maxLines = 8,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = { onReject(note.trim()) },
            enabled = note.isNotBlank(),
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text(stringResource(Res.string.moderation_reject)) }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun DecisionSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) { content() }
    }
}

/** The same shape [StoreItemScreen] uses, so a size reads the same on both screens. */
internal fun moderationSize(bytes: Long): String {
    val mb = bytes / 1_048_576.0
    if (mb >= 1.0) {
        val tenths = (mb * 10).toLong()
        return "${tenths / 10}.${tenths % 10} MB"
    }
    return "${(bytes / 1024).coerceAtLeast(1)} KB"
}

/** How long something has waited, compactly: `3d`, `5h`, `now`. */
@Composable
internal fun waitedLabel(sinceMs: Long, now: Long): String {
    if (sinceMs <= 0) return ""
    val hours = ((now - sinceMs) / 3_600_000L).coerceAtLeast(0)
    return when {
        hours >= 24 -> stringResource(Res.string.mod_waited_days, (hours / 24).toInt())
        hours >= 1 -> stringResource(Res.string.mod_waited_hours, hours.toInt())
        else -> stringResource(Res.string.mod_waited_now)
    }
}
