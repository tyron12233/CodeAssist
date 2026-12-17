package dev.ide.ui.screens

import dev.ide.ui.distinctKeys
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.AdPlacement
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiChallengeDay
import dev.ide.ui.backend.UiChallengeHistoryEntry
import dev.ide.ui.backend.UiChallengeRank
import dev.ide.ui.components.AdSlot
import dev.ide.ui.components.CircularProgressIndicator
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.match_card_action
import dev.ide.ui.generated.resources.match_tagline
import dev.ide.ui.generated.resources.match_title
import dev.ide.ui.generated.resources.challenge_difficulty_easy
import dev.ide.ui.generated.resources.challenge_difficulty_hard
import dev.ide.ui.generated.resources.challenge_difficulty_medium
import dev.ide.ui.generated.resources.challenge_full_board
import dev.ide.ui.generated.resources.challenge_keep_going
import dev.ide.ui.generated.resources.challenge_longest
import dev.ide.ui.generated.resources.challenge_meta_memory
import dev.ide.ui.generated.resources.challenge_meta_time
import dev.ide.ui.generated.resources.challenge_none_body
import dev.ide.ui.generated.resources.challenge_none_title
import dev.ide.ui.generated.resources.challenge_offline_body
import dev.ide.ui.generated.resources.retry
import dev.ide.ui.generated.resources.challenge_offline_title
import dev.ide.ui.generated.resources.challenge_previous_days
import dev.ide.ui.generated.resources.challenge_sign_in_to_solve
import dev.ide.ui.generated.resources.challenge_signed_out_note
import dev.ide.ui.generated.resources.challenge_solve_today
import dev.ide.ui.generated.resources.challenge_solved
import dev.ide.ui.generated.resources.challenge_solved_cd
import dev.ide.ui.generated.resources.challenge_solved_in
import dev.ide.ui.generated.resources.challenge_solved_open_again
import dev.ide.ui.generated.resources.challenge_stat_attempts
import dev.ide.ui.generated.resources.challenge_stat_featured
import dev.ide.ui.generated.resources.challenge_stat_solved_today
import dev.ide.ui.generated.resources.challenge_streak
import dev.ide.ui.generated.resources.challenge_subtitle
import dev.ide.ui.generated.resources.challenge_title
import dev.ide.ui.generated.resources.challenge_todays_top
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.itemsIndexedKeyed
import dev.ide.ui.joinMeta
import dev.ide.ui.platform.formatIsoDay
import dev.ide.ui.platform.nowMillis
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Motion
import dev.ide.ui.theme.Symbol
import dev.ide.ui.theme.cardShape
import dev.ide.ui.theme.tileShape
import dev.ide.ui.theme.tonalPair
import org.jetbrains.compose.resources.stringResource
import dev.ide.ui.theme.eyebrow

/**
 * The Challenges tab.
 *
 * Everything above the fold works signed out on purpose: the problem, the countdown and the board are
 * the argument for signing in, and hiding them behind an account would mean nobody ever sees it. Only
 * solving needs a session, and the call to action says so.
 */
@Composable
fun DailyChallengeScreen(
    backend: IdeBackend,
    epoch: Int,
    signedIn: Boolean,
    onSolve: () -> Unit,
    onSignIn: () -> Unit,
    onOpenBoard: () -> Unit,
    onOpenArchive: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** Opens Preview Match; null where the host has no match backend, and the card is left out. */
    onOpenMatch: (() -> Unit)? = null,
) {
    var retry by remember { mutableStateOf(0) }
    val state = rememberChallengeTab(backend, epoch, retry)
    val day = state.day

    val settled = !(state.loading && day.problem == null)

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 20.dp, end = 20.dp, top = 12.dp, bottom = 28.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) { distinctKeys {
        item { ChallengeHeader(day, state.profile.streak.current) }

        if (!settled) {
            item { LoadingCard() }
        } else if (!day.scheduled) {
            item { NothingScheduledCard(offline = state.offline, onRetry = { retry++ }) }
        } else {
            item {
                TodayHero(
                    day = day,
                    signedIn = signedIn,
                    onSolve = onSolve,
                    onSignIn = onSignIn,
                )
            }
            if (day.you.solved) item { YourResultCard(day) }
        }

        // After today's problem, which is what the tab is for, and before the board.
        if (onOpenMatch != null && settled) item("match") { PreviewMatchCard(onOpenMatch) }

        if (state.board.rows.isNotEmpty()) {
            item { ChallengeSectionHeader(
                    stringResource(Res.string.challenge_todays_top),
                    onAction = onOpenBoard,
                    actionLabel = stringResource(Res.string.challenge_full_board),
                ) }
            // Keyed on the position, not the rank: a tie is a legitimate leaderboard, and two rows sharing a
            // rank would be a duplicate lazy-list key, which throws out of the measure pass.
            itemsIndexedKeyed(state.board.rows, key = { i, r -> "$i:${r.rank}" }) { _, row -> BoardRow(row) }
        }

        // Below the problem and the board, never above them: the point of the tab is today's problem, and
        // an ad between the reader and it would be the one thing they did not open the tab for. Held back
        // until the day has settled so the slot cannot appear beside a spinner, and it renders nothing at
        // all when the host has no ad network or the reader has turned ads off.
        if (settled) item("ad") { AdSlot(AdPlacement.CHALLENGE) }

        if (state.profile.signedIn) {
            item { StreakStrip(state) }
        }

        val history = state.profile.history.filter { it.date != day.date }
        if (history.isNotEmpty()) {
            item { ChallengeSectionHeader(stringResource(Res.string.challenge_previous_days)) }
            item { ArchiveStrip(history, onOpenArchive) }
        }
    } }
}

@Composable
private fun ChallengeHeader(day: UiChallengeDay, streak: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(Res.string.challenge_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                if (day.date.isBlank()) stringResource(Res.string.challenge_subtitle) else formatIsoDay(day.date),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.outline,
            )
        }
        if (streak > 0) StreakFlame(streak)
    }
}

/** The streak, shown as a count beside a flame. Hidden at zero rather than shown as a zero. */
@Composable
private fun StreakFlame(streak: Int) {
    val pair = tonalPair(2)
    Row(
        Modifier.clip(RoundedCornerShape(Ca.radius.pill)).background(pair.container)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Symbol(CaSymbols.localFireDepartment, contentDescription = null, size = 18.dp, tint = pair.onContainer, filled = true)
        Text(
            streak.toString(),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = pair.onContainer,
        )
    }
}

/**
 * Today's problem.
 *
 * The countdown is the only live element: it is what makes the tab feel like it is running rather than
 * showing a page. Everything else is settled the moment the day loads.
 */
@Composable
private fun TodayHero(
    day: UiChallengeDay,
    signedIn: Boolean,
    onSolve: () -> Unit,
    onSignIn: () -> Unit,
) {
    val problem = day.problem ?: return
    val pair = tonalPair(0)
    val now = rememberSecondsTicker()
    val remaining = if (day.nextDropAtMs > 0) day.nextDropAtMs - nowMillis() else 0L

    Column(
        Modifier.fillMaxWidth().clip(cardShape(0)).background(pair.container).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DifficultyPill(problem.difficulty, pair.onContainer)
            Spacer(Modifier.weight(1f))
            if (remaining > 0) {
                Symbol(CaSymbols.schedule, contentDescription = null, size = 16.dp, tint = pair.onContainer.copy(alpha = 0.7f))
                Text(
                    formatCountdown(remaining),
                    style = MaterialTheme.typography.labelLarge,
                    fontFamily = FontFamily.Monospace,
                    color = pair.onContainer.copy(alpha = 0.7f),
                )
            }
        }

        Text(
            problem.title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = pair.onContainer,
        )

        if (problem.tags.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                problem.tags.take(3).forEach { tag ->
                    Text(
                        tag,
                        style = MaterialTheme.typography.labelMedium,
                        color = pair.onContainer.copy(alpha = 0.7f),
                        modifier = Modifier.clip(RoundedCornerShape(Ca.radius.pill))
                            .border(1.dp, pair.onContainer.copy(alpha = 0.25f), RoundedCornerShape(Ca.radius.pill))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            HeroStat(day.solvedCount.toString(), stringResource(Res.string.challenge_stat_solved_today), pair.onContainer)
            HeroStat(problem.featuredLanguage.name, stringResource(Res.string.challenge_stat_featured), pair.onContainer)
            if (day.you.attempts > 0) {
                HeroStat(day.you.attempts.toString(), stringResource(Res.string.challenge_stat_attempts), pair.onContainer)
            }
        }

        val solved = day.you.solved
        Button(
            onClick = if (signedIn) onSolve else onSignIn,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(Ca.radius.pill),
            colors = ButtonDefaults.buttonColors(
                containerColor = pair.onContainer,
                contentColor = pair.container,
            ),
        ) {
            Symbol(
                if (solved) CaSymbols.checkCircle else CaSymbols.bolt,
                contentDescription = null,
                size = 20.dp,
                tint = pair.container,
                filled = true,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(
                    when {
                        !signedIn -> Res.string.challenge_sign_in_to_solve
                        solved -> Res.string.challenge_solved_open_again
                        day.you.attempts > 0 -> Res.string.challenge_keep_going
                        else -> Res.string.challenge_solve_today
                    },
                ),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
        }

        if (!signedIn) {
            Text(
                stringResource(Res.string.challenge_signed_out_note),
                style = MaterialTheme.typography.bodySmall,
                color = pair.onContainer.copy(alpha = 0.7f),
            )
        }
    }
}

@Composable
private fun HeroStat(value: String, label: String, color: Color) {
    Column {
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = color)
        Text(label, style = MaterialTheme.typography.labelSmall, color = color.copy(alpha = 0.7f))
    }
}

/** The server's difficulty word in the reader's language; one this build does not know is shown as sent. */
@Composable
internal fun difficultyLabel(difficulty: String): String = when (difficulty.lowercase()) {
    "easy" -> stringResource(Res.string.challenge_difficulty_easy)
    "medium" -> stringResource(Res.string.challenge_difficulty_medium)
    "hard" -> stringResource(Res.string.challenge_difficulty_hard)
    else -> difficulty
}

@Composable
private fun DifficultyPill(difficulty: String, onContainer: Color) {
    Text(
        difficultyLabel(difficulty).uppercase(),
        style = MaterialTheme.typography.eyebrow,
        fontWeight = FontWeight.Bold,
        color = onContainer,
        modifier = Modifier.clip(RoundedCornerShape(Ca.radius.pill))
            .background(onContainer.copy(alpha = 0.16f))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    )
}

/** The viewer's own standing result, shown only once they have one. */
@Composable
private fun YourResultCard(day: UiChallengeDay) {
    val pair = tonalPair(1)
    Row(
        Modifier.fillMaxWidth().clip(cardShape(1)).background(pair.container).padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Symbol(CaSymbols.checkCircle, contentDescription = null, size = 28.dp, tint = pair.onContainer, filled = true)
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(Res.string.challenge_solved_in, formatSolveTime(day.you.solveMs)),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = pair.onContainer,
            )
            Text(
                listOfNotNull(
                    day.you.timeClass?.let { stringResource(Res.string.challenge_meta_time, it) },
                    day.you.spaceClass?.let { stringResource(Res.string.challenge_meta_memory, it) },
                    formatRuntime(day.you.runtimeNs).takeIf { it != "-" },
                ).joinMeta("  ·  "),
                style = MaterialTheme.typography.bodySmall,
                color = pair.onContainer.copy(alpha = 0.7f),
            )
        }
    }
}

@Composable
private fun ChallengeSectionHeader(title: String, onAction: (() -> Unit)? = null, actionLabel: String = "") {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (onAction != null) {
            Text(
                actionLabel,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable(onClick = onAction).padding(4.dp),
            )
        }
    }
}

/**
 * One leaderboard row.
 *
 * The complexity class sits next to the runtime because that is the comparison the feature is about: a
 * slower run in a better class is the result worth understanding.
 */
@Composable
fun BoardRow(row: UiChallengeRank, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val highlight = row.isYou
    val background =
        if (highlight) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
    val onBackground =
        if (highlight) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface

    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(Ca.radius.md)).background(background)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RankBadge(row.rank, onBackground)
        Column(Modifier.weight(1f)) {
            Text(
                row.displayName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (highlight) FontWeight.Bold else FontWeight.Medium,
                color = onBackground,
                maxLines = 1,
            )
            Text(
                row.timeClass + "  ·  " + formatRuntime(row.runtimeNs) + "  ·  " + row.language.name,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = onBackground.copy(alpha = 0.7f),
                maxLines = 1,
            )
        }
        Text(
            row.score.toString(),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = onBackground,
        )
        if (onClick != null) {
            Symbol(CaSymbols.chevronRight, contentDescription = null, size = 20.dp, tint = onBackground.copy(alpha = 0.6f))
        }
    }
}

/** The top three get the medal tint; everyone else gets their number. */
@Composable
private fun RankBadge(rank: Int, fallback: Color) {
    val medal = when (rank) {
        1 -> Color(0xFFFFC107)
        2 -> Color(0xFFB0BEC5)
        3 -> Color(0xFFCD7F32)
        else -> null
    }
    Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
        if (medal != null) {
            Box(Modifier.size(32.dp).clip(CircleShape).background(medal.copy(alpha = 0.22f)))
            Symbol(CaSymbols.workspacePremium, contentDescription = null, size = 20.dp, tint = medal, filled = true)
        } else {
            Text(
                rank.toString(),
                style = MaterialTheme.typography.labelLarge,
                fontFamily = FontFamily.Monospace,
                color = fallback.copy(alpha = 0.7f),
            )
        }
    }
}

@Composable
private fun StreakStrip(state: ChallengeTabState) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        StatTile(stringResource(Res.string.challenge_streak), state.profile.streak.current.toString(), CaSymbols.localFireDepartment, 0, Modifier.weight(1f))
        StatTile(stringResource(Res.string.challenge_longest), state.profile.streak.longest.toString(), CaSymbols.trendingUp, 1, Modifier.weight(1f))
        StatTile(stringResource(Res.string.challenge_solved), state.profile.streak.totalSolved.toString(), CaSymbols.checkCircle, 2, Modifier.weight(1f))
    }
}

@Composable
private fun StatTile(label: String, value: String, glyph: Char, index: Int, modifier: Modifier = Modifier) {
    val pair = tonalPair(index)
    Column(
        modifier.clip(tileShape(index)).background(pair.container).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Symbol(glyph, contentDescription = null, size = 18.dp, tint = pair.onContainer, filled = true)
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = pair.onContainer)
        Text(label, style = MaterialTheme.typography.labelSmall, color = pair.onContainer.copy(alpha = 0.7f))
    }
}

/** Past days, so an unsolved one is still reachable as practice. */
@Composable
private fun ArchiveStrip(history: List<UiChallengeHistoryEntry>, onOpen: (String) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // Position-keyed for the same reason as the board above: the dates come from the server and a repeat
        // would take the screen down rather than draw twice.
        itemsIndexedKeyed(history, key = { i, e -> "$i:${e.date}" }) { _, entry ->
            val pair = tonalPair(if (entry.solved) 1 else 0)
            val faded = if (entry.solved) 1f else 0.55f
            Column(
                Modifier.width(150.dp).clip(RoundedCornerShape(Ca.radius.lg))
                    .background(pair.container.copy(alpha = faded))
                    .clickable { onOpen(entry.date) }
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        formatIsoDay(entry.date, short = true),
                        style = MaterialTheme.typography.labelSmall,
                        color = pair.onContainer.copy(alpha = 0.7f),
                        modifier = Modifier.weight(1f),
                    )
                    if (entry.solved) {
                        Symbol(CaSymbols.check, contentDescription = stringResource(Res.string.challenge_solved_cd), size = 16.dp, tint = pair.onContainer)
                    }
                }
                Text(
                    entry.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = pair.onContainer,
                    maxLines = 2,
                )
                Text(
                    if (entry.solved) entry.timeClass.orEmpty() else difficultyLabel(entry.difficulty),
                    style = MaterialTheme.typography.labelSmall,
                    color = pair.onContainer.copy(alpha = 0.7f),
                )
            }
        }
    }
}

@Composable
private fun LoadingCard() {
    Box(
        Modifier.fillMaxWidth().height(180.dp).clip(cardShape(0))
            .background(MaterialTheme.colorScheme.surfaceContainerLow),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(strokeWidth = 3.dp, modifier = Modifier.size(28.dp))
    }
}

/**
 * Shown when there is genuinely nothing to solve.
 *
 * Distinguishes "we could not reach the server" from "no problem is scheduled", because they need
 * different things from the reader.
 */
/** The way into Preview Match: a live round against another player. */
@Composable
private fun PreviewMatchCard(onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(cardShape(0)).background(MaterialTheme.colorScheme.surfaceContainerLow)
            .clickable(onClick = onOpen).padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Symbol(CaSymbols.bolt, contentDescription = null, size = 28.dp, tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                stringResource(Res.string.match_title),
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface,
            )
            Text(stringResource(Res.string.match_tagline), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
        }
        Text(
            stringResource(Res.string.match_card_action),
            style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun NothingScheduledCard(offline: Boolean, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(cardShape(0)).background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Symbol(
            if (offline) CaSymbols.cloudDownload else CaSymbols.schedule,
            contentDescription = null,
            size = 32.dp,
            tint = MaterialTheme.colorScheme.outline,
        )
        Text(
            stringResource(if (offline) Res.string.challenge_offline_title else Res.string.challenge_none_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            stringResource(if (offline) Res.string.challenge_offline_body else Res.string.challenge_none_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline,
            textAlign = TextAlign.Center,
        )
        if (offline) {
            Button(onClick = onRetry, modifier = Modifier.padding(top = 4.dp)) { Text(stringResource(Res.string.retry)) }
        }
    }
}
