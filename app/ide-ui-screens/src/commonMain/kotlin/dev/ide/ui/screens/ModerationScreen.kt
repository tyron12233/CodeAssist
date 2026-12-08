package dev.ide.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiListingState
import dev.ide.ui.backend.UiModerationQueue
import dev.ide.ui.backend.UiPendingSubmission
import dev.ide.ui.backend.UiReportedContent
import dev.ide.ui.backend.UiSubmissionCheckout
import dev.ide.ui.components.Chip
import dev.ide.ui.components.Eyebrow
import dev.ide.ui.components.LinearProgressIndicator
import dev.ide.ui.components.PillChip
import dev.ide.ui.distinctKeys
import dev.ide.ui.generated.resources.*
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.itemsKeyed
import dev.ide.ui.platform.PlatformBackHandler
import dev.ide.ui.theme.Symbol
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Reviewing what people have published to the store, from inside the IDE.
 *
 * A moderator is an ordinary signed-in account whose uuid is in `store_admins`. **Nothing here is what
 * permits anything**: every call behind this screen is re-checked against `store_admins` by the database
 * and refused for anyone else. The entry point is hidden from everybody else because a page of buttons that
 * all fail is worse than no page, not because hiding it is the protection.
 *
 * The hub is an overview (what is waiting, how long the oldest has waited, how many reports are open) over
 * four lists: the queue, reports, Learn reports and recent decisions. Tapping a submission opens
 * [SubmissionReview], a page that shows the listing as the store will draw it, its checks, details and
 * files, with the decision and a Download pinned under it. Deciding moves straight on to the next
 * submission, so working the queue is a loop of read, decide, next.
 *
 * What a decision costs is stated rather than softened: approving copies the archive into the public
 * bucket, publishes the listing with whatever text the version proposed, and tells its publisher it is
 * live. Rejecting sends them the note and nothing else, which is why the note is required.
 */
@Composable
fun ModerationScreen(
    backend: IdeBackend,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** Opens a published listing by its slug, for a report about one. */
    onOpenItem: (String) -> Unit = {},
    /** Opens a publisher's public page by handle. */
    onOpenPublisher: (String) -> Unit = {},
    /** Opens a downloaded review copy (a project root path) in the editor. */
    onOpenProject: (String) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(ModerationTab.Queue) }
    var epoch by remember { mutableStateOf(0) }
    var queue by remember { mutableStateOf(UiModerationQueue(loading = true)) }
    var reports by remember { mutableStateOf<List<UiReportedContent>>(emptyList()) }
    var learnReports by remember { mutableStateOf<List<dev.ide.ui.backend.UiLearnReport>>(emptyList()) }
    // A refusal, kept as the backend wrote it: "was already approved" is what a second moderator sees, and
    // paraphrasing it would lose the only part that explains anything.
    var notice by remember { mutableStateOf<String?>(null) }
    // The last decision that went through, said back once so moving on to the next one is not silent.
    var decided by remember { mutableStateOf<Decided?>(null) }
    var banning by remember { mutableStateOf<UiReportedContent?>(null) }
    var working by remember { mutableStateOf(false) }
    // The submission open in the review page, by version id: the queue reloads after every decision, and the
    // object it was opened with would go stale while the id does not.
    var reviewing by remember { mutableStateOf<String?>(null) }
    // Review copies by version id, kept here so leaving a submission and coming back finds its download.
    val checkouts = remember { mutableStateMapOf<String, CheckoutState>() }
    // Not a permission check (see above). This route is reachable BY NAME from a notification target, so
    // the screen refuses for itself rather than trusting that its entry point is hidden.
    val allowed = remember { backend.store.moderationAvailable() && backend.store.isModerator() }
    val canDownload = remember { backend.store.canCheckOutSubmissions() }

    LaunchedEffect(epoch) {
        if (!allowed) return@LaunchedEffect
        queue = queue.copy(loading = true, error = null)
        queue = runCatching { backend.store.reviewQueue() }
            .getOrElse { UiModerationQueue(error = it.message ?: "The review queue could not be read") }
        // Decided elsewhere (the web page, a second moderator): back to the hub rather than a stale page.
        val open = reviewing
        if (open != null && queue.error == null && queue.pending.none { it.versionId == open }) reviewing = null
        reports = runCatching { backend.store.openReports() }.getOrDefault(emptyList())
        learnReports = runCatching { backend.learn.reportQueue() }.getOrNull().orEmpty()
    }

    /** Run an action, show a refusal if there is one, and reload either way: the queue moved regardless. */
    fun decide(onSuccess: () -> Unit = {}, action: suspend () -> String?) {
        if (working) return
        working = true
        notice = null
        scope.launch {
            val refusal = runCatching { action() }.getOrElse { it.message ?: "That did not go through" }
            notice = refusal
            if (refusal == null) onSuccess()
            working = false
            epoch++
        }
    }

    PlatformBackHandler(enabled = reviewing != null) { reviewing = null }

    val pending = queue.pending
    val current = reviewing?.let { id -> pending.firstOrNull { it.versionId == id } }
    if (allowed && current != null) {
        val index = pending.indexOf(current)
        // Where a decision moves on to: the next one, or the one before when this was the last.
        val after = (pending.getOrNull(index + 1) ?: pending.getOrNull(index - 1))?.versionId
        val title = current.asStoreItem().title
        SubmissionReview(
            backend = backend,
            submission = current,
            position = index + 1,
            total = pending.size,
            working = working || queue.loading,
            notice = notice ?: decided?.let { decidedText(it) },
            onDismissNotice = { notice = null; decided = null },
            checkout = checkouts[current.versionId] ?: CheckoutState.Idle,
            onBack = { reviewing = null },
            onPrevious = pending.getOrNull(index - 1)?.let { p -> { reviewing = p.versionId } },
            onNext = pending.getOrNull(index + 1)?.let { n -> { reviewing = n.versionId } },
            onApprove = { note, clearIcon ->
                decide(onSuccess = { decided = Decided(true, title, current.version); reviewing = after }) {
                    backend.store.approveSubmission(current.versionId, note, clearIconIfMissing = clearIcon)
                }
            },
            onReject = { note ->
                decide(onSuccess = { decided = Decided(false, title, current.version); reviewing = after }) {
                    backend.store.rejectSubmission(current.versionId, note)
                }
            },
            onDownload = if (canDownload) ({
                val id = current.versionId
                checkouts[id] = CheckoutState.Working
                scope.launch {
                    val result = runCatching { backend.store.checkOutSubmission(id) }
                        .getOrElse { UiSubmissionCheckout(message = it.message ?: "The download failed") }
                    checkouts[id] = result.rootPath?.let { CheckoutState.Done(it) }
                        ?: CheckoutState.Failed(result.message ?: "The download failed")
                }
            }) else null,
            onOpenProject = onOpenProject,
            onOpenPublisher = onOpenPublisher,
        )
        return
    }

    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            DetailTopBar(
                title = stringResource(Res.string.moderation_title),
                isSaved = false,
                onBack = onBack,
            )
            if (!allowed) {
                NotAModerator()
                return@Column
            }
            Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                val now = remember(epoch) { dev.ide.ui.platform.nowMillis() }
                QueueStats(
                    waiting = queue.pendingCount.coerceAtLeast(pending.size),
                    oldest = pending.minOfOrNull { it.submittedAtMs.takeIf { ms -> ms > 0 } ?: Long.MAX_VALUE }
                        ?.takeIf { it != Long.MAX_VALUE }?.let { waitedLabel(it, now) },
                    reports = reports.size + learnReports.size,
                    onWaiting = { tab = ModerationTab.Queue },
                    onReports = { tab = ModerationTab.Reports },
                )
                ModerationTabs(tab, pending.size, reports.size, learnReports.size) { tab = it }
                if (queue.loading || working) LinearProgressIndicator(Modifier.fillMaxWidth())
                (notice ?: decided?.let { decidedText(it) })?.let { text ->
                    ReviewNotice(text, onDismiss = { notice = null; decided = null }, error = notice != null)
                }

                when (tab) {
                    ModerationTab.Queue -> QueueList(
                        backend = backend,
                        queue = queue,
                        now = now,
                        onOpen = { reviewing = it.versionId; decided = null; notice = null },
                        onReload = { epoch++ },
                    )

                    ModerationTab.Reports -> ReportList(
                        reports = reports,
                        enabled = !working,
                        onOpenItem = onOpenItem,
                        onHide = { report, hidden ->
                            val slug = report.itemSlug ?: return@ReportList
                            val author = report.reviewAuthorId ?: return@ReportList
                            decide { backend.store.setReviewHidden(slug, author, hidden) }
                        },
                        onResolve = { report, actioned ->
                            decide { backend.store.resolveReport(report.reportId, actioned) }
                        },
                        onOpenPublisher = onOpenPublisher,
                        onBan = { report, banned ->
                            val handle = report.publisherHandle ?: return@ReportList
                            if (banned) banning = report
                            else decide { backend.store.setPublisherBanned(handle, false) }
                        },
                    )

                    ModerationTab.Learn -> LearnReportList(
                        reports = learnReports,
                        enabled = !working,
                        onResolve = { report, hide -> decide { backend.learn.resolveReport(report.id, hide) } },
                    )

                    ModerationTab.History -> HistoryList(queue.recent)
                }
            }
        }
    }

    banning?.let { report ->
        val handle = report.publisherHandle
        ConfirmBanDialog(
            name = report.publisherName ?: handle.orEmpty(),
            onDismiss = { banning = null },
        ) {
            banning = null
            if (handle != null) decide { backend.store.setPublisherBanned(handle, true) }
        }
    }
}

/** A decision that went through, for the line that says so. */
private data class Decided(val approved: Boolean, val title: String, val version: String)

@Composable
private fun decidedText(d: Decided): String =
    stringResource(if (d.approved) Res.string.mod_done_approved else Res.string.mod_done_rejected, d.title, d.version)

private enum class ModerationTab { Queue, Reports, Learn, History }

/**
 * The three figures a moderator opens this screen for: how much is waiting, how long the oldest has waited,
 * and how many reports are open. The first two are what decide whether to start now.
 */
@Composable
private fun QueueStats(waiting: Int, oldest: String?, reports: Int, onWaiting: () -> Unit, onReports: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StatTile(waiting.toString(), stringResource(Res.string.mod_stat_waiting), if (waiting > 0) c.primaryContainer else c.surfaceContainerLow, if (waiting > 0) c.onPrimaryContainer else c.onSurface, Modifier.weight(1f), onWaiting)
        StatTile(oldest ?: "—", stringResource(Res.string.mod_stat_oldest), c.surfaceContainerLow, c.onSurface, Modifier.weight(1f), onWaiting)
        StatTile(reports.toString(), stringResource(Res.string.mod_stat_reports), if (reports > 0) c.errorContainer else c.surfaceContainerLow, if (reports > 0) c.onErrorContainer else c.onSurface, Modifier.weight(1f), onReports)
    }
}

@Composable
private fun StatTile(value: String, label: String, fill: Color, content: Color, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(20.dp), color = fill, contentColor = content, modifier = modifier) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(value, style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold), maxLines = 1)
            Text(label, style = MaterialTheme.typography.labelMedium, color = content.copy(alpha = 0.75f), maxLines = 1)
        }
    }
}

@Composable
private fun ModerationTabs(
    selected: ModerationTab,
    waiting: Int,
    reports: Int,
    learnReports: Int,
    onSelect: (ModerationTab) -> Unit,
) {
    LazyRow(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsKeyed(ModerationTab.entries, key = { it.name }) { t ->
            val count = when (t) {
                ModerationTab.Queue -> waiting
                ModerationTab.Reports -> reports
                ModerationTab.Learn -> learnReports
                ModerationTab.History -> 0
            }
            val label = when (t) {
                ModerationTab.Queue -> stringResource(Res.string.moderation_tab_queue)
                ModerationTab.Reports -> stringResource(Res.string.moderation_tab_reports)
                ModerationTab.Learn -> stringResource(Res.string.learn_reports_title)
                ModerationTab.History -> stringResource(Res.string.moderation_tab_history)
            }
            PillChip(
                label = if (count > 0) "$label · $count" else label,
                selected = t == selected,
                onClick = { onSelect(t) },
                height = 38.dp,
            )
        }
    }
}

/** What is waiting, oldest first, one compact row each. The row opens the review page. */
@Composable
private fun QueueList(
    backend: IdeBackend,
    queue: UiModerationQueue,
    now: Long,
    onOpen: (UiPendingSubmission) -> Unit,
    onReload: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    queue.error?.let { reason ->
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(reason, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            OutlinedButton(onReload) { Text(stringResource(Res.string.retry)) }
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) { distinctKeys {
        if (queue.pending.isEmpty() && !queue.loading) {
            item("clear") { EmptyState(stringResource(Res.string.moderation_queue_clear)) }
        }
        itemsKeyed(queue.pending, key = { it.versionId }) { submission ->
            QueueRow(backend, submission, now) { onOpen(submission) }
        }
    } }
}

@Composable
private fun QueueRow(backend: IdeBackend, submission: UiPendingSubmission, now: Long, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val preview = remember(backend, submission.versionId) { submissionPreviewBackend(backend, submission) }
    val item = remember(submission.versionId) { submission.asStoreItem() }
    val flags = remember(submission.versionId) { flagCount(submission) }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(22.dp),
        color = c.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        Row(
            Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val icon = rememberItemIcon(preview, item)
            Box(
                Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(c.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                if (icon != null) icon(Modifier.size(52.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(item.title, style = MaterialTheme.typography.titleMedium, color = c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "v${submission.version} · ${submission.submitter?.label ?: "unknown"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = c.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // FlowRow, not Row: a banned, flagged update with listing changes carries more chips than fit.
                FlowRow(
                    Modifier.padding(top = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (submission.isNewListing) {
                        Chip(stringResource(Res.string.mod_row_new), fill = c.tertiaryContainer, textColor = c.onTertiaryContainer)
                    } else {
                        Chip(stringResource(Res.string.mod_row_update))
                    }
                    if (submission.edits.isNotEmpty()) Chip(stringResource(Res.string.mod_row_edits))
                    if (submission.submitter?.banned == true) {
                        Chip(stringResource(Res.string.moderation_flag_banned), fill = c.errorContainer, textColor = c.onErrorContainer)
                    } else if (flags > 0) {
                        Chip(stringResource(Res.string.mod_row_flags, flags), fill = c.errorContainer, textColor = c.onErrorContainer)
                    }
                }
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(waitedLabel(submission.submittedAtMs, now), style = MaterialTheme.typography.labelLarge, color = c.onSurfaceVariant)
                Symbol(CaSymbols.chevronRight, contentDescription = null, size = 20.dp, tint = c.onSurfaceVariant)
            }
        }
    }
}

/** The last few decisions, read-only. */
@Composable
private fun HistoryList(recent: List<UiPendingSubmission>) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 4.dp, bottom = 32.dp)) { distinctKeys {
        if (recent.isEmpty()) item("none") { EmptyState(stringResource(Res.string.moderation_queue_clear)) }
        itemsKeyed(recent, key = { "done:" + it.versionId }) { DecidedRow(it) }
    } }
}

@Composable
private fun EmptyState(text: String) {
    val c = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 44.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Symbol(CaSymbols.checkCircle, contentDescription = null, size = 34.dp, tint = c.primary)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
    }
}

/**
 * What someone who is not a moderator sees.
 *
 * Said plainly and once, rather than as four panels each reporting their own 403. Nothing here hints at
 * what is in the queue, because the person reading it is not entitled to know.
 */
@Composable
private fun NotAModerator() {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 44.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Symbol(
            CaSymbols.gavel,
            contentDescription = null,
            size = 32.dp,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(Res.string.moderation_not_allowed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A decision already taken. Read-only: the queue is where anything is acted on. */
@Composable
private fun DecidedRow(submission: UiPendingSubmission) {
    val c = MaterialTheme.colorScheme
    val approved = submission.status == "approved"
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Symbol(
            if (approved) CaSymbols.checkCircle else CaSymbols.block,
            contentDescription = null,
            size = 18.dp,
            tint = if (approved) c.primary else c.error,
        )
        Column(Modifier.weight(1f)) {
            Text(
                "${submission.listing.title} ${submission.version}",
                style = MaterialTheme.typography.bodyMedium,
                color = c.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            submission.reviewNote?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 2)
            }
        }
    }
}

@Composable
private fun ReportList(
    reports: List<UiReportedContent>,
    enabled: Boolean,
    onOpenItem: (String) -> Unit,
    onHide: (UiReportedContent, Boolean) -> Unit,
    onResolve: (UiReportedContent, Boolean) -> Unit,
    onOpenPublisher: ((String) -> Unit)? = null,
    onBan: (UiReportedContent, Boolean) -> Unit = { _, _ -> },
) {
    val c = MaterialTheme.colorScheme
    if (reports.isEmpty()) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 44.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Symbol(CaSymbols.checkCircle, contentDescription = null, size = 34.dp, tint = c.primary)
            Text(
                stringResource(Res.string.moderation_reports_none),
                style = MaterialTheme.typography.bodyMedium,
                color = c.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
        itemsKeyed(reports, key = { it.reportId }) { report ->
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = c.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (report.isPublisherReport) {
                                    report.publisherName ?: report.publisherHandle.orEmpty()
                                } else {
                                    report.itemTitle ?: report.itemSlug.orEmpty()
                                },
                                style = MaterialTheme.typography.titleSmall,
                                color = c.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                if (report.isPublisherReport) {
                                    stringResource(Res.string.moderation_report_publisher)
                                } else if (report.isItemReport) {
                                    stringResource(Res.string.moderation_report_project)
                                } else {
                                    stringResource(Res.string.moderation_report_review)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = c.onSurfaceVariant,
                            )
                        }
                        Chip(report.reason, fill = c.errorContainer, textColor = c.onErrorContainer)
                    }
                    if (report.reviewHidden) {
                        Spacer(Modifier.height(6.dp))
                        Chip(stringResource(Res.string.moderation_already_hidden))
                    }
                    // Where the project stands, and how many people flagged it: a held or archived one has
                    // already left the listings, and three reports read differently from one.
                    val stateLabel = when (report.itemState) {
                        UiListingState.ARCHIVED -> stringResource(Res.string.moderation_item_archived)
                        UiListingState.HELD_FOR_REPORTS -> stringResource(Res.string.moderation_item_held)
                        UiListingState.REMOVED -> stringResource(Res.string.moderation_item_removed)
                        else -> null
                    }
                    if (stateLabel != null || (report.isItemReport && report.itemOpenReports > 1) || report.publisherBanned) {
                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            stateLabel?.let { Chip(it) }
                            if (report.isItemReport && report.itemOpenReports > 1) {
                                Chip(pluralStringResource(Res.plurals.mod_open_reports, report.itemOpenReports, report.itemOpenReports))
                            }
                            if (report.publisherBanned) Chip(stringResource(Res.string.moderation_flag_banned))
                        }
                    }
                    report.reviewText?.takeIf { it.isNotBlank() }?.let {
                        Spacer(Modifier.height(10.dp))
                        Surface(shape = RoundedCornerShape(12.dp), color = c.surfaceContainerHighest) {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodyMedium,
                                color = c.onSurface,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            )
                        }
                    }
                    report.detail?.takeIf { it.isNotBlank() }?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(Res.string.moderation_reporter_said, it),
                            style = MaterialTheme.typography.bodySmall,
                            color = c.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        report.itemSlug?.let { slug ->
                            TextButton(onClick = { onOpenItem(slug) }) {
                                Text(stringResource(Res.string.moderation_open_listing))
                            }
                        }
                        // A publisher report: their page (none while banned), and the ban itself.
                        val handle = report.publisherHandle
                        if (report.isPublisherReport && handle != null) {
                            if (!report.publisherBanned && onOpenPublisher != null) {
                                TextButton(onClick = { onOpenPublisher(handle) }) {
                                    Text(stringResource(Res.string.moderation_view_publisher))
                                }
                            }
                            TextButton(onClick = { onBan(report, !report.publisherBanned) }, enabled = enabled) {
                                val name = report.publisherName ?: handle
                                Text(
                                    stringResource(if (report.publisherBanned) Res.string.mod_unban else Res.string.mod_ban, name),
                                    color = if (report.publisherBanned) Color.Unspecified else c.error,
                                )
                            }
                        }
                        // Only for a review report: an item report has no review to hide, and the action
                        // for one is banning the publisher, which is not this screen.
                        if (!report.isItemReport && report.reviewAuthorId != null) {
                            TextButton(
                                onClick = { onHide(report, !report.reviewHidden) },
                                enabled = enabled,
                            ) {
                                Text(
                                    if (report.reviewHidden) {
                                        stringResource(Res.string.moderation_restore_review)
                                    } else {
                                        stringResource(Res.string.moderation_hide_review)
                                    },
                                )
                            }
                        }
                        TextButton(onClick = { onResolve(report, false) }, enabled = enabled) {
                            Text(stringResource(Res.string.moderation_dismiss_report))
                        }
                        TextButton(onClick = { onResolve(report, true) }, enabled = enabled) {
                            Text(stringResource(Res.string.moderation_mark_actioned))
                        }
                    }
                }
            }
        }
    }
}

/**
 * Reported Learn content: one card per reported question, answer or solution, with how many reports it has
 * and why. Three open reports hide an item automatically, so "Keep" is also how an auto-hide is undone.
 */
@Composable
private fun LearnReportList(
    reports: List<dev.ide.ui.backend.UiLearnReport>,
    enabled: Boolean,
    onResolve: (dev.ide.ui.backend.UiLearnReport, hide: Boolean) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 32.dp)) { distinctKeys {
        if (reports.isEmpty()) {
            item("clear") {
                Text(stringResource(Res.string.moderation_reports_none), color = c.onSurfaceVariant, modifier = Modifier.padding(vertical = 24.dp))
            }
        }
        itemsKeyed(reports.size, key = { reports[it].id }) { i ->
            val r = reports[i]
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
                color = c.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        listOfNotNull(r.kind, r.reason, stringResource(Res.string.learn_reports_n, r.reports),
                            if (r.hidden) stringResource(Res.string.learn_hidden_label) else null).joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium, color = c.primary,
                    )
                    Text(r.excerpt, style = MaterialTheme.typography.bodyMedium, maxLines = 6)
                    r.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant) }
                    Text(
                        listOfNotNull(r.lessonTitle, r.authorHandle?.let { "@$it" }).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = c.outline,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { onResolve(r, true) }, enabled = enabled) { Text(stringResource(Res.string.learn_hide)) }
                        TextButton(onClick = { onResolve(r, false) }, enabled = enabled) { Text(stringResource(Res.string.learn_keep)) }
                    }
                }
            }
        }
    } }
}
