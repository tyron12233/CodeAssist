package dev.ide.ui.components

import dev.ide.ui.generated.resources.reviews_stars_label
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ide.ui.backend.UiStoreReview
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.review_actions
import dev.ide.ui.generated.resources.review_copy
import dev.ide.ui.generated.resources.review_hide
import dev.ide.ui.generated.resources.review_reply
import dev.ide.ui.generated.resources.review_reply_delete
import dev.ide.ui.generated.resources.review_reply_edit
import dev.ide.ui.generated.resources.review_report
import dev.ide.ui.generated.resources.reviews_helpful
import dev.ide.ui.generated.resources.reviews_helpful_count
import dev.ide.ui.generated.resources.reviews_on_version
import dev.ide.ui.generated.resources.reviews_reader
import dev.ide.ui.generated.resources.reviews_reply
import dev.ide.ui.generated.resources.reviews_yours
import dev.ide.ui.generated.resources.store_show_original
import dev.ide.ui.generated.resources.store_show_translation
import dev.ide.ui.generated.resources.store_translated_by_publisher
import dev.ide.ui.generated.resources.store_translate
import dev.ide.ui.generated.resources.store_translated
import dev.ide.ui.generated.resources.store_translating
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.markdown.linkify
import dev.ide.ui.theme.Symbol
import org.jetbrains.compose.resources.stringResource

/**
 * A row of five stars.
 *
 * [onSelect] makes it an input; null leaves it a read-out. The same component both ways so a rating never
 * looks different from the rating you are about to give.
 */
@Composable
fun StarRow(
    stars: Int,
    modifier: Modifier = Modifier,
    size: androidx.compose.ui.unit.Dp = 16.dp,
    tint: Color = MaterialTheme.colorScheme.primary,
    onSelect: ((Int) -> Unit)? = null,
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(if (onSelect != null) 6.dp else 1.dp)) {
        repeat(5) { i ->
            val filled = i < stars
            Symbol(
                CaSymbols.star,
                // A tappable star says what it gives; a read-only row is summed up by its caller's text.
                contentDescription = if (onSelect != null) stringResource(Res.string.reviews_stars_label, i + 1) else null,
                size = size,
                filled = filled,
                tint = if (filled) tint else MaterialTheme.colorScheme.outlineVariant,
                modifier = if (onSelect != null) {
                    Modifier.clickable { onSelect(i + 1) }.padding(2.dp)
                } else {
                    Modifier
                },
            )
        }
    }
}

/**
 * The star distribution as five bars.
 *
 * Proportional to the most common rating rather than to the total, because the shape of the distribution is
 * the point: whether the fours or the ones dominate is what a reader is looking for, and scaling by total
 * makes every bar short as soon as a project has a spread.
 */
@Composable
fun RatingHistogram(distribution: Map<Int, Int>, modifier: Modifier = Modifier) {
    val peak = (distribution.values.maxOrNull() ?: 0).coerceAtLeast(1)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (star in 5 downTo 1) {
            val n = distribution[star] ?: 0
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    star.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(10.dp),
                )
                Box(
                    Modifier.weight(1f).height(8.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape),
                ) {
                    if (n > 0) {
                        Box(
                            Modifier.fillMaxWidth(n.toFloat() / peak).height(8.dp)
                                .background(MaterialTheme.colorScheme.primary, CircleShape),
                        )
                    }
                }
                Text(
                    n.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.width(28.dp),
                )
            }
        }
    }
}

/**
 * One review.
 *
 * The helpful button is the only control, and it is deliberately not shown on your own review: voting for
 * yourself is refused by the backend anyway, so offering the button would only invite the refusal.
 */
@Composable
fun ReviewCard(
    review: UiStoreReview,
    relativeTime: String?,
    onVote: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    /**
     * Report this review. Null hides the action — for the reader's own review, and when signed out, since
     * the backend refuses both and offering the option would only produce a refusal.
     */
    onReport: (() -> Unit)? = null,
    /** Answer it as the publisher. Null unless the backend said this reader publishes the project. */
    onReply: (() -> Unit)? = null,
    /** Remove the publisher's answer. Null when there is no reply, or the reader did not write it. */
    onDeleteReply: (() -> Unit)? = null,
    /** Hide or restore it. Null unless the backend said this reader moderates. */
    onSetHidden: ((Boolean) -> Unit)? = null,
    /** The review's text as shown: the original, or its translation when the reader asked for one. */
    reviewText: String? = review.review,
    /** The publisher's reply as shown, translated together with the review. */
    replyText: String? = review.reply,
    /** The Translate control, drawn under the text. Null when there is nothing to offer. */
    translate: (@Composable () -> Unit)? = null,
) {
    var menuOpen by remember(review.authorId) { mutableStateOf(false) }
    val copyText = reviewText?.takeIf { it.isNotBlank() }
    val clipboard = LocalClipboardManager.current
    val hasMenu = copyText != null || onReport != null || onReply != null || onSetHidden != null || onDeleteReply != null
    val c = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (review.mine) c.primaryContainer.copy(alpha = 0.45f) else c.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape = CircleShape, color = c.secondaryContainer, modifier = Modifier.size(32.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Symbol(
                            CaSymbols.person,
                            contentDescription = null,
                            size = 17.dp,
                            tint = c.onSecondaryContainer,
                        )
                    }
                }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            // A reviewer who has never published has no display name, and inventing one
                            // from an id would be worse than a neutral label.
                            if (review.mine) {
                                stringResource(Res.string.reviews_yours)
                            } else {
                                review.authorName ?: review.authorHandle ?: stringResource(Res.string.reviews_reader)
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = c.onSurface,
                        )
                        if (review.verified) {
                            Symbol(CaSymbols.verified, contentDescription = null, size = 14.dp, tint = c.primary)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StarRow(review.stars, size = 12.dp)
                        relativeTime?.let {
                            Text(it, style = MaterialTheme.typography.labelSmall, color = c.outline)
                        }
                        review.itemVersion?.let {
                            Text(
                                stringResource(Res.string.reviews_on_version, it),
                                style = MaterialTheme.typography.labelSmall,
                                color = c.outline,
                            )
                        }
                    }
                }
                if (hasMenu) {
                    Box {
                        Surface(
                            onClick = { menuOpen = true },
                            shape = CircleShape,
                            color = androidx.compose.ui.graphics.Color.Transparent,
                            contentColor = c.onSurfaceVariant,
                            modifier = Modifier.size(30.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Symbol(
                                    CaSymbols.moreVert,
                                    contentDescription = stringResource(Res.string.review_actions),
                                    size = 16.dp,
                                    tint = c.onSurfaceVariant,
                                )
                            }
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            copyText?.let { text ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(Res.string.review_copy)) },
                                    onClick = {
                                        menuOpen = false
                                        val reply = replyText?.takeIf { it.isNotBlank() }
                                        clipboard.setText(AnnotatedString(if (reply != null) "$text\n\n$reply" else text))
                                    },
                                )
                            }
                            onReply?.let { reply ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(
                                                if (review.reply != null) {
                                                    Res.string.review_reply_edit
                                                } else {
                                                    Res.string.review_reply
                                                },
                                            ),
                                        )
                                    },
                                    onClick = { menuOpen = false; reply() },
                                )
                            }
                            onDeleteReply?.let { drop ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(Res.string.review_reply_delete)) },
                                    onClick = { menuOpen = false; drop() },
                                )
                            }
                            onSetHidden?.let { setHidden ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            stringResource(Res.string.review_hide),
                                            color = c.error,
                                        )
                                    },
                                    onClick = { menuOpen = false; setHidden(true) },
                                )
                            }
                            onReport?.let { report ->
                                DropdownMenuItem(
                                    text = { Text(stringResource(Res.string.review_report)) },
                                    onClick = { menuOpen = false; report() },
                                )
                            }
                        }
                    }
                }
            }
            // Links open: a review is plain text, not Markdown, but "it is here: https://..." should be tappable.
            // Selectable too, so a reader can copy a command or an address out of it with a long press.
            val linkStyle = SpanStyle(color = c.primary, textDecoration = TextDecoration.Underline)
            reviewText?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(10.dp))
                SelectionContainer {
                    Text(
                        linkify(it, SpanStyle(), linkStyle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.onSurface,
                    )
                }
            }
            replyText?.takeIf { it.isNotBlank() }?.let { reply ->
                Spacer(Modifier.height(12.dp))
                Surface(shape = RoundedCornerShape(14.dp), color = c.surfaceContainerHighest) {
                    Column(Modifier.padding(12.dp)) {
                        Eyebrow(stringResource(Res.string.reviews_reply))
                        Spacer(Modifier.height(4.dp))
                        SelectionContainer {
                            Text(
                                linkify(reply, SpanStyle(), linkStyle),
                                style = MaterialTheme.typography.bodySmall,
                                color = c.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            translate?.let {
                Spacer(Modifier.height(4.dp))
                it()
            }
            if (onVote != null && !review.mine) {
                Spacer(Modifier.height(12.dp))
                Surface(
                    onClick = { onVote(!review.votedByMe) },
                    shape = CircleShape,
                    color = if (review.votedByMe) c.primary else c.surfaceContainerHighest,
                    contentColor = if (review.votedByMe) c.onPrimary else c.onSurfaceVariant,
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Symbol(CaSymbols.thumbUp, contentDescription = null, size = 15.dp, filled = review.votedByMe)
                        Text(
                            if (review.helpful > 0) {
                                stringResource(Res.string.reviews_helpful_count, review.helpful)
                            } else {
                                stringResource(Res.string.reviews_helpful)
                            },
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

/** The big average, beside the histogram. */
@Composable
fun RatingSummary(average: Float, count: Int, distribution: Map<Int, Int>, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (average >= 0f) formatStars(average) else "–",
                style = MaterialTheme.typography.displaySmall.copy(fontSize = 44.sp, lineHeight = 46.sp),
                fontWeight = FontWeight.Light,
                color = c.onSurface,
            )
            StarRow(average.toInt().coerceIn(0, 5), size = 13.dp, modifier = Modifier.padding(top = 2.dp))
            Text(
                if (count == 1) "1" else count.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = c.outline,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        RatingHistogram(distribution, Modifier.weight(1f))
    }
}

/** One decimal, always: "4.0" not "4", so the column of numbers lines up. */
fun formatStars(value: Float): String {
    val rounded = kotlin.math.round(value * 10).toInt()
    return "${rounded / 10}.${rounded % 10}"
}

/**
 * "Translate", and once translated, "Translated automatically · Show original".
 *
 * Stateless: the screen owns what was fetched, so flipping back to the original and forward again does not
 * ask the server twice. Text rather than a button, the way an app store puts it under a review: it is an
 * aside to the words above it, and a filled button would outweigh them.
 */
@Composable
fun TranslateToggle(
    showingTranslation: Boolean,
    busy: Boolean,
    error: String?,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = MaterialTheme.colorScheme
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (showingTranslation) {
                Text(
                    stringResource(Res.string.store_translated),
                    style = MaterialTheme.typography.labelMedium,
                    color = c.outline,
                )
                Text(" · ", style = MaterialTheme.typography.labelMedium, color = c.outline)
            }
            Text(
                stringResource(
                    when {
                        showingTranslation -> Res.string.store_show_original
                        busy -> Res.string.store_translating
                        else -> Res.string.store_translate
                    },
                ),
                style = MaterialTheme.typography.labelLarge,
                color = if (busy) c.outline else c.primary,
                modifier = Modifier
                    .clickable(enabled = !busy, role = Role.Button, onClick = onToggle)
                    .padding(vertical = 10.dp),
            )
        }
        error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = c.error)
        }
    }
}

/**
 * "Translated by the publisher · Show original", and once the original is shown, "Show translation".
 *
 * The owner's own translation, which the listing shows by default for a reader in that language. Worded apart
 * from [TranslateToggle]'s "Translated automatically" because the difference is who wrote it.
 */
@Composable
fun OwnerTranslationToggle(showingOriginal: Boolean, onToggle: () -> Unit, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (!showingOriginal) {
            Text(
                stringResource(Res.string.store_translated_by_publisher),
                style = MaterialTheme.typography.labelMedium,
                color = c.outline,
            )
            Text(" · ", style = MaterialTheme.typography.labelMedium, color = c.outline)
        }
        Text(
            stringResource(if (showingOriginal) Res.string.store_show_translation else Res.string.store_show_original),
            style = MaterialTheme.typography.labelLarge,
            color = c.primary,
            modifier = Modifier.clickable(role = Role.Button, onClick = onToggle).padding(vertical = 10.dp),
        )
    }
}
