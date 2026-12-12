package dev.ide.ui.screens

import dev.ide.ui.LocalBackendText
import dev.ide.ui.distinctKeys
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.AdPlacement
import dev.ide.ui.backend.UiChartEntry
import dev.ide.ui.backend.UiFeedSection
import dev.ide.ui.backend.UiShelfLayout
import dev.ide.ui.backend.UiStoreCollection
import dev.ide.ui.backend.UiStoreFeed
import dev.ide.ui.backend.UiStoreItem
import dev.ide.ui.backend.UiStoreMode
import dev.ide.ui.backend.UiStorePublisher
import dev.ide.ui.generated.resources.store_bundled_subtitle
import dev.ide.ui.generated.resources.store_bundled_title
import dev.ide.ui.generated.resources.store_catalogue_subtitle
import dev.ide.ui.generated.resources.store_collections_title
import dev.ide.ui.generated.resources.store_coming_soon
import dev.ide.ui.generated.resources.store_ghost_switches_on
import dev.ide.ui.generated.resources.store_ghost_next_title
import dev.ide.ui.generated.resources.store_ghost_section_subtitle
import dev.ide.ui.generated.resources.store_ghost_section_title
import dev.ide.ui.generated.resources.store_ghostspec_charts_note
import dev.ide.ui.generated.resources.store_ghostspec_collections_note
import dev.ide.ui.generated.resources.store_ghostspec_rec_note
import dev.ide.ui.generated.resources.store_ghostspec_rec_title
import dev.ide.ui.generated.resources.store_how_publishing_title
import dev.ide.ui.generated.resources.store_meta_offline
import dev.ide.ui.generated.resources.store_top_charts
import dev.ide.ui.generated.resources.store_signin_title
import dev.ide.ui.components.SquareToneButton
import dev.ide.ui.components.inFlight
import dev.ide.ui.components.installActionLabel
import dev.ide.ui.components.AdSlot
import dev.ide.ui.components.BundledTemplateRow
import dev.ide.ui.components.ChartCard
import dev.ide.ui.components.ChartTabRow
import dev.ide.ui.components.CollectionCard
import dev.ide.ui.components.EmptyStoreHero
import dev.ide.ui.components.NotifySwitchRow
import dev.ide.ui.components.PublishingSteps
import dev.ide.ui.components.SubmissionStatusCard
import dev.ide.ui.components.defaultPublishSteps
import dev.ide.ui.components.emptyGhostNote
import dev.ide.ui.components.Eyebrow
import dev.ide.ui.components.EditorialCard
import dev.ide.ui.components.FeaturedHeroCard
import dev.ide.ui.components.GhostShelfCard
import dev.ide.ui.components.LiveDot
import dev.ide.ui.components.PosterCard
import dev.ide.ui.components.PublishPitchBand
import dev.ide.ui.components.SpotlightCard
import dev.ide.ui.components.StoreCountBadge
import dev.ide.ui.components.TrendingSearches
import dev.ide.ui.components.chartMeta
import dev.ide.ui.components.motifFor
import dev.ide.ui.components.storeBlurb
import dev.ide.ui.itemsIndexedKeyed
import dev.ide.ui.joinMeta
import dev.ide.ui.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.theme.LocalExpressiveShapeCycling
import dev.ide.ui.theme.LocalTonalCardFills
import dev.ide.ui.theme.tonalPair
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.store_title
import org.jetbrains.compose.resources.stringResource

/**
 * Explore, rendered from the server-driven feed.
 *
 * The screen's whole job is to dispatch the sections it was given, in the order it was given them. It
 * does not decide which shelves exist, what they are called, or whether the store has enough content for
 * one — all of that is the feed's, so merchandising can move the page without an app release.
 *
 * The three modes differ only in which sections arrive. There is no `if (sparse)` branching over layout
 * here beyond the header: `catalogue`, `publish_pitch` and `ghost_shelves` simply never appear in a
 * populated feed, and `charts` never appears in a sparse one.
 */
@Composable
fun ExploreFeed(
    feed: UiStoreFeed,
    onOpenItem: (UiStoreItem) -> Unit,
    onInstallItem: (UiStoreItem) -> Unit,
    onOpenSearch: (String?) -> Unit,
    /** Opens the search with a term already typed, from a trending chip. Null leaves the chips inert. */
    onSearchTerm: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
    onOpenCollection: (UiStoreCollection) -> Unit = {},
    onOpenPublisher: (UiStorePublisher) -> Unit = {},
    followedPublishers: Set<String> = emptySet(),
    onToggleFollow: (UiStorePublisher) -> Unit = {},
    onPublish: () -> Unit = {},
    onHowItWorks: () -> Unit = {},
    bundled: List<UiStoreItem> = emptyList(),
    onUseBundled: (UiStoreItem) -> Unit = {},
    /**
     * In-flight installs by item id. Drives the action labels, so a download reports itself wherever the
     * item appears rather than only on the screen the tap happened on.
     *
     * A reader rather than the map itself: each row calls it where it draws its own label, so a progress
     * tick recomposes the row it belongs to, not the whole feed and every chart.
     */
    installing: () -> Map<String, dev.ide.ui.backend.UiInstallProgress> = { emptyMap() },
    /** The signed-in account's in-flight submission, shown above the hero. Null hides the card. */
    submission: dev.ide.ui.backend.UiStoreSubmission? = null,
    onWithdrawSubmission: () -> Unit = {},
    onViewSubmissionNotes: () -> Unit = {},
    onViewListing: () -> Unit = {},
    notifyOnLaunch: Boolean = false,
    onNotifyChange: (Boolean) -> Unit = {},
    /** Why the last notify toggle did not take. Shown in place of the switch's supporting line. */
    notifyMessage: String? = null,
    /** Opens the account sheet. Null hides the entry, for a host with no sign-in. */
    onAccount: (() -> Unit)? = null,
    signedIn: Boolean = false,
    /** The signed-in account's profile picture, drawn on the account entry in place of the glyph. */
    avatarUrl: String? = null,
    /**
     * Where a published screenshot is fetched from, for the cards that can show one.
     *
     * Optional because every other thing this screen draws is already in [feed]; a host that has none
     * (the snapshot tests) gets the abstract motifs, which is what the feed looked like before published
     * artwork reached the client at all.
     */
    backend: dev.ide.ui.backend.IdeBackend? = null,
) {
    // Empty is a FIXED layout rather than a server-driven one: the feed carries no renderable sections
    // by definition, so the client composes the zero-data page and reads only storeState + bundled from
    // the feed. Everything else on this screen is the populated/sparse path.
    if (feed.mode == UiStoreMode.EMPTY) {
        ExploreEmpty(
            feed = feed,
            bundled = bundled,
            onOpenSearch = onOpenSearch,
            onUseBundled = onUseBundled,
            onPublish = onPublish,
            onGuide = onHowItWorks,
            submission = submission,
            onWithdrawSubmission = onWithdrawSubmission,
            onViewSubmissionNotes = onViewSubmissionNotes,
            onViewListing = onViewListing,
            notifyOnLaunch = notifyOnLaunch,
            onNotifyChange = onNotifyChange,
            notifyMessage = notifyMessage,
            onAccount = onAccount,
            signedIn = signedIn,
            avatarUrl = avatarUrl,
            backend = backend,
            modifier = modifier,
        )
        return
    }
    Box(
        modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            Modifier.widthIn(max = 820.dp).fillMaxSize(),
            contentPadding = PaddingValues(bottom = 28.dp),
        ) { distinctKeys {
            item("header") {
                ExploreHeader(
                    // The count badge shows in every mode except populated, where the page speaks for
                    // itself and a number would just be noise.
                    count = feed.state.publishedProjectCount.takeIf { feed.mode != UiStoreMode.POPULATED },
                    onOpenSearch = { onOpenSearch(null) },
                    onAccount = onAccount,
                    signedIn = signedIn,
                    avatarUrl = avatarUrl,
                    backend = backend,
                )
            }

            feed.sections.forEachIndexed { index, section ->
                when (section) {
                    is UiFeedSection.Ticker -> item(section.id) {
                        TrendingSearches(
                            terms = section.terms,
                            onTerm = { term -> onSearchTerm?.invoke(term) ?: onOpenSearch(null) },
                            modifier = Modifier.padding(bottom = 6.dp),
                        )
                    }

                    is UiFeedSection.Featured -> item(section.id) {
                        FeaturedRow(section.items, backend, onOpenItem)
                    }

                    is UiFeedSection.Charts -> item(section.id) {
                        ChartsSection(section, onOpenItem, onInstallItem, installing, backend)
                    }

                    is UiFeedSection.Collections -> item(section.id) {
                        CollectionsRow(section, onOpenCollection)
                    }

                    is UiFeedSection.Categories -> categoriesGrid(section, onOpenSearch)

                    is UiFeedSection.Personalized -> item(section.id) {
                        PersonalizedRow(section, backend, onOpenItem)
                    }

                    is UiFeedSection.Spotlight -> item(section.id) {
                        Column {
                            Spacer(Modifier.height(26.dp))
                            SpotlightCard(
                                publisher = section.publisher,
                                following = section.publisher.id in followedPublishers,
                                onOpen = { onOpenPublisher(section.publisher) },
                                onToggleFollow = { onToggleFollow(section.publisher) },
                            )
                        }
                    }

                    is UiFeedSection.Shelf ->
                        shelfSection(section, onOpenItem, onInstallItem, installing, backend)

                    is UiFeedSection.Catalogue -> {
                        item("head_${section.id}") {
                            SectionHeader(section.title, subtitle = stringResource(Res.string.store_catalogue_subtitle))
                        }
                        // The SAME row the shelves use. The catalogue used to have a card vocabulary of
                        // its own, three times taller and carrying eight text elements; one project is
                        // one project wherever it appears.
                        itemsIndexedKeyed(section.items, key = { _, it -> "cat_${it.id}" }) { i, item ->
                            StoreItemRow(item, i, onOpenItem, onInstallItem, installing()[item.id], backend)
                        }
                    }

                    is UiFeedSection.PublishPitch -> item(section.id) {
                        Column {
                            Spacer(Modifier.height(22.dp))
                            PublishPitchBand(
                                projectCount = section.projectCount,
                                onPublish = onPublish,
                                onHowItWorks = onHowItWorks,
                            )
                        }
                    }

                    is UiFeedSection.Bundled -> {
                        // Rows come from the device's own templates, so an empty list means this build
                        // ships no scaffolds — not that the section was wrong to appear.
                        if (bundled.isNotEmpty()) {
                            item("head_${section.id}") {
                                SectionHeader(
                                    stringResource(Res.string.store_bundled_title),
                                    subtitle = stringResource(Res.string.store_bundled_subtitle),
                                )
                            }
                            itemsIndexedKeyed(bundled, key = { _, it -> "bundled_${it.id}" }) { i, item ->
                                Spacer(Modifier.height(10.dp))
                                BundledTemplateRow(
                                    title = item.title,
                                    meta = listOfNotNull(item.language, stringResource(Res.string.store_meta_offline)).joinMeta(),
                                    iconId = item.iconId,
                                    index = i,
                                    onUse = { onUseBundled(item) },
                                )
                            }
                        }
                    }

                    is UiFeedSection.GhostShelves -> {
                        item("head_${section.id}") {
                            SectionHeader(
                                stringResource(Res.string.store_ghost_section_title),
                                subtitle = stringResource(Res.string.store_ghost_section_subtitle),
                            )
                        }
                        itemsIndexedKeyed(section.shelves, key = { _, it -> "ghost_${it.key}" }) { _, shelf ->
                            Spacer(Modifier.height(12.dp))
                            val spec = ghostSpec(shelf.key, shelf.need)
                            GhostShelfCard(
                                shelf = shelf,
                                // The hand-written copy wins where there is any; a shelf added to the
                                // registry that this build has never heard of still gets its own words
                                // rather than the generic card.
                                title = spec.title ?: shelf.title ?: stringResource(Res.string.store_coming_soon),
                                note = spec.note ?: shelf.note
                                    ?: pluralStringResource(Res.plurals.store_ghost_switches_on, shelf.need, shelf.need),
                                glyph = spec.glyph,
                                slotHeight = spec.slotHeight,
                                slotCount = spec.slotCount,
                            )
                        }
                    }
                }

                // The ad cadence belongs to the PAGE, not to a shelf kind. Hung off the ROWS layout it
                // was both too rare and too often: a feed of carousels and posters showed no ad at all,
                // while a feed of lists showed one after every single shelf. Counted over sections
                // instead, so any feed the server sends gets the same spacing.
                if (adBreakAfter(index)) {
                    item("ad_$index") {
                        AdSlot(AdPlacement.STORE, Modifier.padding(horizontal = 20.dp).padding(top = 16.dp))
                    }
                }
            }
        } }
    }
}

/** Sections to get through before the first ad break: enough that the store opens on projects. */
private const val AD_FIRST_BREAK_AFTER = 2

/** Sections between one ad break and the next. */
private const val AD_BREAK_EVERY = 4

/** Ad breaks one scroll of the feed may contain, however long the feed is. */
private const val AD_BREAKS_MAX = 3

/**
 * Whether an ad break follows the section at [index].
 *
 * A cap as well as a cadence: a merchandised feed can carry twenty shelves, and "every fourth" alone
 * would turn a long scroll into five ads.
 */
private fun adBreakAfter(index: Int): Boolean {
    if (index < AD_FIRST_BREAK_AFTER) return false
    val since = index - AD_FIRST_BREAK_AFTER
    return since % AD_BREAK_EVERY == 0 && since / AD_BREAK_EVERY < AD_BREAKS_MAX
}

@Composable
private fun ExploreHeader(
    count: Int?,
    onOpenSearch: () -> Unit,
    /**
     * The account / publish entry, or null where the host cannot sign in.
     *
     * It belongs in the header rather than only in the publish pitch: the pitch appears in the empty and
     * sparse feeds and disappears once the store fills up, which would leave a populated store with no way
     * to publish to it at all.
     */
    onAccount: (() -> Unit)? = null,
    signedIn: Boolean = false,
    avatarUrl: String? = null,
    backend: dev.ide.ui.backend.IdeBackend? = null,
) {
    // The profile picture once it is on disk; until then (and if it never loads) the glyph below stands in.
    val avatarFile by produceState<String?>(null, signedIn, avatarUrl, backend) {
        value = if (signedIn && avatarUrl != null && backend != null) {
            runCatching { backend.store.avatarFile(avatarUrl) }.getOrNull()
        } else {
            null
        }
    }
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                stringResource(Res.string.store_title),
                // headlineMedium, not displaySmall. A 36 sp page title above 16 sp rows put a third of the
                // first screen into one word; the store's job is to show projects.
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            if (count != null) StoreCountBadge(count)
            val avatar = avatarFile
            if (onAccount != null && avatar != null && backend != null) {
                val label = stringResource(Res.string.store_signin_title)
                Surface(
                    onClick = onAccount,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.size(46.dp).semantics { contentDescription = label },
                ) {
                    ShotImage(backend, avatar, ContentScale.Crop, Modifier.fillMaxSize().clip(CircleShape))
                }
            } else if (onAccount != null) {
                SquareToneButton(
                    // A filled account glyph once there is an identity behind it, an outline before.
                    glyph = if (signedIn) CaSymbols.accountCircle else CaSymbols.person,
                    contentDescription = stringResource(Res.string.store_signin_title),
                    onClick = onAccount,
                    size = 46.dp,
                    // A circle, not the default diagonal-notch silhouette. That shape exists to MIRROR the
                    // primary action it sits beside on Home; alone in this header it has nothing to mirror
                    // and reads as a lopsided circle next to the pill-shaped count badge. An account
                    // affordance is round everywhere else in the app too.
                    shape = CircleShape,
                )
            }
        }
        SearchEntry(onClick = onOpenSearch, modifier = Modifier.padding(top = 14.dp))
    }
}

@Composable
private fun FeaturedRow(
    items: List<UiStoreItem>,
    backend: dev.ide.ui.backend.IdeBackend?,
    onOpenItem: (UiStoreItem) -> Unit,
) {
    val state = rememberLazyListState()
    // The one run on this page that keeps the tonal colours. Everywhere else the cards are neutral so
    // the content carries the colour; the featured row IS the colour, and a neutral hero in front of a
    // neutral page is the "same grey card twice" the store looked like before.
    CompositionLocalProvider(LocalTonalCardFills provides true) {
        LazyRow(
            state = state,
            flingBehavior = rememberSnapFlingBehavior(state),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            itemsIndexedKeyed(items, key = { _, it -> it.id }) { i, item ->
                FeaturedHeroCard(
                    title = item.title,
                    subtitle = listOfNotNull(item.author, item.language).joinMeta().ifBlank { item.category },
                    pair = tonalPair(i),
                    motif = remember(item.id) { motifFor(item.id) },
                    verified = item.verified,
                    rating = item.rating,
                    installs = item.installs,
                    iconId = item.iconId,
                    icon = rememberItemIconSlot(backend, item),
                    shots = rememberItemShots(backend, item),
                    onClick = { onOpenItem(item) },
                )
            }
        }
    }
}

/**
 * Top charts.
 *
 * The selected tab is local state: switching tabs is not a navigation event and must not re-fetch — all
 * three tabs arrived in the same payload.
 */
@Composable
private fun ChartsSection(
    section: UiFeedSection.Charts,
    onOpenItem: (UiStoreItem) -> Unit,
    onInstallItem: (UiStoreItem) -> Unit,
    installing: () -> Map<String, dev.ide.ui.backend.UiInstallProgress> = { emptyMap() },
    /** Where a published app icon is fetched from. Null (the snapshot tests) keeps the glyph tiles. */
    backend: dev.ide.ui.backend.IdeBackend? = null,
) {
    var selected by rememberSaveable(section.id) { mutableStateOf(section.tabs.firstOrNull()?.key.orEmpty()) }
    val tab = section.tabs.firstOrNull { it.key == selected } ?: section.tabs.firstOrNull() ?: return
    Column {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 26.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                LocalBackendText.current.trOrNull(section.title) ?: stringResource(Res.string.store_top_charts),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            LiveDot()
        }
        ChartTabRow(section.tabs, tab.key, onSelect = { selected = it })
        Spacer(Modifier.height(12.dp))
        ChartCard(
            entries = tab.entries,
            // The tab says what it ranks on; the key is only a fallback for a server that predates it.
            metaFor = { chartMeta(it, tab.metric ?: tab.key) },
            actionFor = { installActionLabel(it.item, installing()[it.item.id]) },
            onOpen = { onOpenItem(it.item) },
            onAction = { if (!installing()[it.item.id].inFlight) onInstallItem(it.item) },
            iconFor = { rememberItemIcon(backend, it.item) },
        )
    }
}

@Composable
private fun CollectionsRow(section: UiFeedSection.Collections, onOpen: (UiStoreCollection) -> Unit) {
    val state = rememberLazyListState()
    Column {
        SectionHeader(section.title, subtitle = section.subtitle)
        LazyRow(
            state = state,
            flingBehavior = rememberSnapFlingBehavior(state),
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexedKeyed(section.items, key = { _, it -> it.id }) { i, c ->
                CollectionCard(collection = c, index = i, onOpen = { onOpen(c) })
            }
        }
    }
}

@Composable
private fun PersonalizedRow(
    section: UiFeedSection.Personalized,
    backend: dev.ide.ui.backend.IdeBackend?,
    onOpenItem: (UiStoreItem) -> Unit,
) {
    val state = rememberLazyListState()
    Column {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 26.dp, bottom = 10.dp)) {
            Text(
                LocalBackendText.current.tr(section.title),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            section.subtitle?.let {
                Text(
                    LocalBackendText.current.tr(it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        LazyRow(
            state = state,
            flingBehavior = rememberSnapFlingBehavior(state),
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexedKeyed(section.items, key = { _, it -> it.id }) { i, item ->
                PosterCard(
                    item = item,
                    index = i,
                    onOpen = { onOpenItem(item) },
                    preview = rememberItemIcon(backend, item),
                )
            }
        }
    }
}

/**
 * A server-defined shelf, drawn the way its layout says.
 *
 * This is the whole reason the store can gain a shelf without an app release: the feed decides the
 * title, the contents and the look, and the only thing fixed here is the vocabulary of looks. A layout
 * this build does not know has already become [UiShelfLayout.ROWS] in the parser, so there is no
 * "unknown layout" case to handle — a new look degrades to a list rather than to nothing.
 */
private fun LazyListScope.shelfSection(
    section: UiFeedSection.Shelf,
    onOpenItem: (UiStoreItem) -> Unit,
    onInstallItem: (UiStoreItem) -> Unit,
    installing: () -> Map<String, dev.ide.ui.backend.UiInstallProgress>,
    backend: dev.ide.ui.backend.IdeBackend?,
) {
    item("head_${section.id}") { ShelfHeader(section) }

    when (section.layout) {
        // One lazy item per row, so a long list is not composed all at once.
        UiShelfLayout.ROWS -> {
            itemsIndexedKeyed(section.items, key = { _, it -> "${section.id}_${it.id}" }) { i, item ->
                StoreItemRow(item, i, onOpenItem, onInstallItem, installing()[item.id], backend)
            }
        }

        UiShelfLayout.CAROUSEL -> item(section.id) {
            val state = rememberLazyListState()
            LazyRow(
                state = state,
                flingBehavior = rememberSnapFlingBehavior(state),
                contentPadding = PaddingValues(horizontal = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                itemsIndexedKeyed(section.items, key = { _, it -> it.id }) { i, item ->
                    PosterCard(
                        item = item,
                        index = i,
                        onOpen = { onOpenItem(item) },
                        preview = rememberItemIcon(backend, item),
                    )
                }
            }
        }

        UiShelfLayout.POSTER -> item(section.id) {
            val state = rememberLazyListState()
            LazyRow(
                state = state,
                flingBehavior = rememberSnapFlingBehavior(state),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Not the featured hero again: a poster shelf shows what a project LOOKS like, so its
                // card is the screenshot, with the name set over it.
                itemsIndexedKeyed(section.items, key = { _, it -> it.id }) { i, item ->
                    EditorialCard(
                        title = item.title,
                        author = item.author.orEmpty(),
                        blurb = remember(item.id, item.blurb, item.description, item.title, item.summary) {
                            storeBlurb(item.blurb ?: item.description, item.title, fallback = item.summary)
                        },
                        pair = tonalPair(i),
                        verified = item.verified,
                        rating = item.rating,
                        installs = item.installs,
                        iconId = item.iconId,
                        icon = rememberItemIconSlot(backend, item),
                        shot = rememberItemShots(backend, item, max = 1).firstOrNull(),
                        onClick = { onOpenItem(item) },
                    )
                }
            }
        }

        UiShelfLayout.GRID -> {
            val rows = section.items.chunked(2)
            itemsIndexedKeyed(rows, key = { i, _ -> "grid_${section.id}_$i" }) { rowIndex, row ->
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    row.forEachIndexed { colIndex, item ->
                        PosterCard(
                            item = item,
                            index = rowIndex * 2 + colIndex,
                            onOpen = { onOpenItem(item) },
                            modifier = Modifier.weight(1f),
                            fillWidth = true,
                            preview = rememberItemIcon(backend, item),
                        )
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }

        // Numbered like a chart, but with no movement arrows: this shelf has no previous snapshot behind
        // it, and drawing a flat arrow for every row would claim a history that does not exist.
        UiShelfLayout.RANK -> item(section.id) {
            Spacer(Modifier.height(4.dp))
            ChartCard(
                entries = section.items.mapIndexed { i, it ->
                    UiChartEntry(rank = i + 1, previousRank = null, item = it)
                },
                metaFor = { chartMeta(it, "installs") },
                actionFor = { installActionLabel(it.item, installing()[it.item.id]) },
                onOpen = { onOpenItem(it.item) },
                onAction = { if (!installing()[it.item.id].inFlight) onInstallItem(it.item) },
                showMovement = false,
                iconFor = { rememberItemIcon(backend, it.item) },
            )
        }
    }
}

@Composable
private fun ShelfHeader(section: UiFeedSection.Shelf) {
    if (section.eyebrow != null) {
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 26.dp)) {
            Eyebrow(LocalBackendText.current.tr(section.eyebrow!!))
        }
        SectionHeaderTight(section.title.orEmpty(), section.subtitle)
    } else {
        SectionHeader(section.title.orEmpty(), subtitle = section.subtitle)
    }
}

/** The same header with the top padding removed, for when an eyebrow already opened the block. */
@Composable
private fun SectionHeaderTight(title: String, subtitle: String?) {
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 8.dp)) {
        Text(
            LocalBackendText.current.tr(title),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (subtitle != null) {
            Text(
                LocalBackendText.current.tr(subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

private fun LazyListScope.categoriesGrid(
    section: UiFeedSection.Categories,
    onOpenSearch: (String?) -> Unit,
) {
    item("head_${section.id}") { SectionHeader(section.title) }
    val rows = section.categories.chunked(2)
    itemsIndexedKeyed(rows, key = { i, _ -> "catrow_${section.id}_$i" }) { rowIndex, row ->
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            row.forEachIndexed { colIndex, cat ->
                val i = rowIndex * 2 + colIndex
                dev.ide.ui.components.CategoryTile(
                    name = cat.title,
                    count = cat.count,
                    glyph = CaSymbols.forIconId(cat.id),
                    pair = tonalPair(i),
                    shape = dev.ide.ui.theme.cardShape(i),
                    // The slug, not the title: it is what a search filters on.
                    onClick = { onOpenSearch(cat.id) },
                    modifier = Modifier.weight(1f),
                )
            }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
    }
}

/** Which glyph, note and slot proportions a ghost shelf uses. The note names the threshold, not a date. */
private data class GhostSpec(
    val title: String?,
    val note: String?,
    val glyph: Char,
    val slotHeight: androidx.compose.ui.unit.Dp,
    val slotCount: Int,
)

/** Null members mean "this build has no copy for that shelf"; the server's own words are used instead. */
@Composable
private fun ghostSpec(key: String, need: Int): GhostSpec = when (key) {
    "charts" -> GhostSpec(
        title = stringResource(Res.string.store_top_charts),
        note = stringResource(Res.string.store_ghostspec_charts_note, need),
        glyph = CaSymbols.trendingUp,
        slotHeight = 46.dp,
        slotCount = 3,
    )
    "collections" -> GhostSpec(
        title = stringResource(Res.string.store_collections_title),
        note = stringResource(Res.string.store_ghostspec_collections_note),
        glyph = CaSymbols.rocketLaunch,
        slotHeight = 72.dp,
        slotCount = 2,
    )
    "recommendations" -> GhostSpec(
        title = stringResource(Res.string.store_ghostspec_rec_title),
        note = stringResource(Res.string.store_ghostspec_rec_note),
        glyph = CaSymbols.hub,
        slotHeight = 60.dp,
        slotCount = 3,
    )
    // A shelf the registry gained after this build shipped: same frame, the server's own copy.
    else -> GhostSpec(
        title = null,
        note = null,
        glyph = CaSymbols.hub,
        slotHeight = 60.dp,
        slotCount = 3,
    )
}

/**
 * The zero-data Explore page.
 *
 * Composition order matters and is the opposite of the sparse state's: with nothing published there is
 * no content to lead with, so the publish argument comes first. (In sparse, content leads and the pitch
 * follows — see the sparse handoff's Rule 2.)
 *
 * `acceptingSubmissions = false` — an instance with publishing locked down — drops the hero and the
 * publishing steps and leaves the header, search, bundled templates and ghost shelves. One boolean, and
 * it is the difference between a useful page and an insulting one on a locked instance.
 */
@Composable
private fun ExploreEmpty(
    feed: UiStoreFeed,
    bundled: List<UiStoreItem>,
    onOpenSearch: (String?) -> Unit,
    onUseBundled: (UiStoreItem) -> Unit,
    onPublish: () -> Unit,
    onGuide: () -> Unit,
    submission: dev.ide.ui.backend.UiStoreSubmission?,
    onWithdrawSubmission: () -> Unit,
    onViewSubmissionNotes: () -> Unit,
    onViewListing: () -> Unit,
    notifyOnLaunch: Boolean,
    notifyMessage: String? = null,
    onNotifyChange: (Boolean) -> Unit,
    /** The same account entry the populated header carries. Its absence here was the whole bug. */
    onAccount: (() -> Unit)? = null,
    signedIn: Boolean = false,
    avatarUrl: String? = null,
    backend: dev.ide.ui.backend.IdeBackend? = null,
    modifier: Modifier = Modifier,
) {
    val accepting = feed.state.acceptingSubmissions
    Box(
        modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            Modifier.widthIn(max = 820.dp).fillMaxSize(),
            contentPadding = PaddingValues(bottom = 28.dp),
        ) { distinctKeys {
            item("header") {
                ExploreHeader(
                    count = feed.state.publishedProjectCount,
                    onOpenSearch = { onOpenSearch(null) },
                    onAccount = onAccount,
                    signedIn = signedIn,
                    avatarUrl = avatarUrl,
                    backend = backend,
                )
            }

            // Above the hero: once the user has submitted, their own submission outranks the pitch.
            if (submission != null) {
                item("submission") {
                    SubmissionStatusCard(
                        submission = submission,
                        onWithdraw = onWithdrawSubmission,
                        onViewNotes = onViewSubmissionNotes,
                        onViewListing = onViewListing,
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }

            if (accepting) {
                item("hero") {
                    EmptyStoreHero(
                        hasSubmission = submission != null,
                        onPublish = onPublish,
                        onGuide = onGuide,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                item("steps_head") { SectionHeader(stringResource(Res.string.store_how_publishing_title)) }
                item("steps") { PublishingSteps(defaultPublishSteps()) }
            }

            // Directly under the hero, not at the foot of the page.
            //
            // This is the answer to the sentence the hero just made ("nobody has published yet"), and it
            // was sitting below the publishing steps, the bundled list AND three placeholder shelves: past
            // everything, on the one page that has the least reason to be scrolled to the end.
            item("notify") {
                Spacer(Modifier.height(18.dp))
                NotifySwitchRow(
                    checked = notifyOnLaunch,
                    onCheckedChange = onNotifyChange,
                    message = notifyMessage,
                )
                Spacer(Modifier.height(4.dp))
            }

            if (bundled.isNotEmpty()) {
                item("bundled_head") {
                    SectionHeader(
                        stringResource(Res.string.store_bundled_title),
                        subtitle = stringResource(Res.string.store_bundled_subtitle),
                    )
                }
                itemsIndexedKeyed(bundled, key = { _, it -> "bundled_${it.id}" }) { i, item ->
                    Spacer(Modifier.height(10.dp))
                    BundledTemplateRow(
                        title = item.title,
                        meta = listOfNotNull(item.language, stringResource(Res.string.store_meta_offline)).joinMeta(),
                        iconId = item.iconId,
                        index = i,
                        onUse = { onUseBundled(item) },
                    )
                }
            }

            // Past the pitch, the notify switch and the bundled scaffolds: the empty store's whole job
            // is to explain itself and offer what IS on the device, and the ad comes after all of it.
            item("ad") {
                AdSlot(AdPlacement.STORE, Modifier.padding(horizontal = 20.dp).padding(top = 20.dp))
            }

            item("ghosts_head") { SectionHeader(stringResource(Res.string.store_ghost_next_title)) }
            // No progress counters here: at zero there is nothing to be partway toward, so each note
            // states the CONDITION that fills the shelf instead.
            itemsIndexedKeyed(EMPTY_GHOSTS, key = { _, k -> "ghost_$k" }) { _, key ->
                Spacer(Modifier.height(12.dp))
                val spec = ghostSpec(key, need = 0)
                GhostShelfCard(
                    shelf = null,
                    // EMPTY_GHOSTS only names shelves this build has copy for, so the fallback is unused.
                    title = spec.title ?: key,
                    note = emptyGhostNote(key),
                    glyph = spec.glyph,
                    slotHeight = spec.slotHeight,
                    slotCount = spec.slotCount,
                )
            }

        } }
    }
}

/** The three shelves the empty page previews, in the order the populated page will show them. */
private val EMPTY_GHOSTS = listOf("charts", "collections", "recommendations")
