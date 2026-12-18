package dev.ide.ui.components

import dev.ide.ui.theme.tracking
import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.block_editing
import dev.ide.ui.generated.resources.block_editing_content
import dev.ide.ui.generated.resources.block_editing_title
import dev.ide.ui.generated.resources.build_and_run
import dev.ide.ui.generated.resources.build_and_run_content
import dev.ide.ui.generated.resources.build_and_run_title
import dev.ide.ui.generated.resources.code_completion
import dev.ide.ui.generated.resources.code_completion_content
import dev.ide.ui.generated.resources.code_completion_title
import dev.ide.ui.generated.resources.command_palette
import dev.ide.ui.generated.resources.command_palette_content
import dev.ide.ui.generated.resources.command_palette_title
import dev.ide.ui.generated.resources.`continue`
import dev.ide.ui.generated.resources.create_your_first_project
import dev.ide.ui.generated.resources.jetpack_compose
import dev.ide.ui.generated.resources.jetpack_compose_content
import dev.ide.ui.generated.resources.jetpack_compose_title
import dev.ide.ui.generated.resources.kotlin_beta
import dev.ide.ui.generated.resources.kotlin_beta_content
import dev.ide.ui.generated.resources.kotlin_beta_title
import dev.ide.ui.generated.resources.maybe_later
import dev.ide.ui.generated.resources.on_device
import dev.ide.ui.generated.resources.on_device_content
import dev.ide.ui.generated.resources.on_device_title
import dev.ide.ui.generated.resources.skip_for_now
import dev.ide.ui.generated.resources.xml
import dev.ide.ui.generated.resources.xml_content
import dev.ide.ui.generated.resources.xml_title
import dev.ide.ui.generated.resources.your_files
import dev.ide.ui.generated.resources.your_files_content
import dev.ide.ui.generated.resources.your_files_title
import dev.ide.ui.icons.CaIcons
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import dev.ide.ui.platform.isMobilePlatform
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Motion
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * One onboarding step. [hero] is the full-bleed feature mock that fills
 * the 250dp hero region (see [OnboardingMocks]); copy/kicker/icon/cta are fixed, as is the order.
 */
private data class OnboardingStep(
    val kicker: StringResource,
    val icon: ImageVector,
    val title: StringResource,
    val body: StringResource,
    val cta: StringResource,
    val hero: @Composable () -> Unit,
)

private val STEPS: List<OnboardingStep> = listOf(
    OnboardingStep(
        kicker = Res.string.on_device,
        icon = CaIcons.layers,
        title = Res.string.on_device_title,
        body = Res.string.on_device_content,
        cta = Res.string.`continue`,
        hero = { IdeMock() },
    ),
    OnboardingStep(
        kicker = Res.string.code_completion,
        icon = CaIcons.sparkle,
        title = Res.string.code_completion_title,
        body = Res.string.code_completion_content,
        cta = Res.string.`continue`,
        hero = { JdtCompletionMock() },
    ),
    OnboardingStep(
        kicker = Res.string.block_editing,
        icon = CaIcons.braces,
        title = Res.string.block_editing_title,
        body = Res.string.block_editing_content,
        cta = Res.string.`continue`,
        hero = { BlocksMock() },
    ),
    OnboardingStep(
        kicker = Res.string.build_and_run,
        icon = CaIcons.hammer,
        title = Res.string.build_and_run_title,
        body = Res.string.build_and_run_content,
        cta = Res.string.`continue`,
        hero = { BuildConsoleMock() },
    ),
    OnboardingStep(
        kicker = Res.string.command_palette,
        icon = CaIcons.command,
        title = Res.string.command_palette_title,
        body = Res.string.command_palette_content,
        cta = Res.string.`continue`,
        hero = { CommandPaletteMock() },
    ),
    OnboardingStep(
        kicker = Res.string.kotlin_beta,
        icon = CaIcons.code,
        title = Res.string.kotlin_beta_title,
        body = Res.string.kotlin_beta_content,
        cta = Res.string.`continue`,
        hero = { KotlinCompletionMock() },
    ),
    OnboardingStep(
        kicker = Res.string.xml,
        icon = CaIcons.docText,
        title = Res.string.xml_title,
        body = Res.string.xml_content,
        cta = Res.string.`continue`,
        hero = { XmlCompletionMock() },
    ),
    OnboardingStep(
        kicker = Res.string.your_files,
        icon = CaIcons.folder,
        title = Res.string.your_files_title,
        body = Res.string.your_files_content,
        cta = Res.string.`continue`,
        hero = { FilesAccessMock() },
    ),
    OnboardingStep(
        kicker = Res.string.jetpack_compose,
        icon = CaIcons.eye,
        title = Res.string.jetpack_compose_title,
        body = Res.string.jetpack_compose_content,
        cta = Res.string.create_your_first_project,
        hero = { ComposePreviewMock() },
    ),
)

/** From this window width the tour is a centred card instead of a bottom sheet. */
private val CardFromWidth = 600.dp

/**
 * The first-launch feature tour: a glass bottom sheet (~74% on mobile, a
 * centered card on desktop) that pages through the full-bleed feature mocks with a segmented progress bar.
 * The final page's CTA starts a new project via [onGetStarted]; [onFinish] fires once on finish/skip
 * so the host can persist the "seen" flag and dismiss.
 */
@Composable
fun OnboardingSheet(visible: Boolean, onGetStarted: () -> Unit, onFinish: () -> Unit) {
    // A sheet across a tablet or an unfolded foldable stretched every step to the full width and left the copy
    // no height, so a wide window gets the centred card whatever the platform.
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    if (isMobilePlatform && windowWidth < CardFromWidth) {
        // At least tall enough for a step's 250dp illustration, its copy and the footer, so a small phone
        // (640dp tall) shows the whole step instead of the illustration alone.
        BottomSheet(visible = visible, onDismiss = onFinish, heightFraction = 0.74f, minRestingHeight = 560.dp) {
            MarqueeBody(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                fillPager = true,
                onGetStarted = onGetStarted,
                onFinish = onFinish,
            )
        }
    } else {
        CenteredDialog(visible = visible, onDismiss = onFinish) {
            val shape = RoundedCornerShape(Ca.radius.sheet)
            Column(
                Modifier
                    .width(400.dp)
                    .clip(shape)
                    // Glass needs the blur behind it that a desktop window has. On a tablet the home screen
                    // read straight through the card, so there it is a solid surface.
                    .background(if (isMobilePlatform) MaterialTheme.colorScheme.surfaceContainer else Ide.colors.glassThick)
                    .border(1.dp, Ide.colors.glassEdgeTop, shape)
                    .padding(top = 16.dp),
            ) {
                MarqueeBody(
                    modifier = Modifier.fillMaxWidth(),
                    fillPager = false,
                    onGetStarted = onGetStarted,
                    onFinish = onFinish,
                )
            }
        }
    }
}

/**
 * Segmented progress → hero+copy pager → footer. [fillPager] makes the pager fill the remaining height
 * (mobile sheet, where [modifier] is a `weight`); otherwise it's a fixed height (desktop card wraps).
 *
 * Note: predictive/system back-to-previous-page is intentionally not wired here — `BackHandler` is
 * Android-only and this is shared commonMain code; the pager's own swipe covers going back.
 */
@Composable
private fun MarqueeBody(
    modifier: Modifier,
    fillPager: Boolean,
    onGetStarted: () -> Unit,
    onFinish: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(pageCount = { STEPS.size })
    val page = pager.currentPage
    val last = page == STEPS.lastIndex
    val step = STEPS[page]

    Column(modifier) {
        SegmentedProgress(
            count = STEPS.size,
            current = page,
            onJump = { i -> scope.launch { pager.animateScrollToPage(i) } },
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp),
        )

        val pagerMod = (if (fillPager) Modifier.weight(1f) else Modifier.height(440.dp)).fillMaxWidth()
        HorizontalPager(state = pager, modifier = pagerMod, verticalAlignment = Alignment.Top) { i ->
            val s = STEPS[i]
            val active = i == page
            // The whole page scrolls, not just the copy under the hero: on a small phone (720x1280) the hero
            // alone filled the pager, and a weighted copy column below it got no height at all, so every step's
            // title and text were invisible.
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Hero(active = active, content = s.hero)
                StepCopy(kicker = stringResource(s.kicker), icon = s.icon, title = stringResource(s.title), body = stringResource(s.body), active = active)
            }
        }

        Footer(
            ctaLabel = stringResource(step.cta),
            showArrow = last,
            onPrimary = {
                if (last) { onGetStarted(); onFinish() } else scope.launch { pager.animateScrollToPage(page + 1) }
            },
            skipLabel = stringResource(if (last) Res.string.maybe_later else Res.string.skip_for_now),
            onSkip = onFinish,
        )
    }
}

/** 8 weighted segments; filled up to and including [current], tappable to jump, color-animated. */
@Composable
private fun SegmentedProgress(count: Int, current: Int, onJump: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(count) { i ->
            val color by animateColorAsState(if (i <= current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest, tween(Motion.BASE), label = "seg$i")
            Box(
                Modifier
                    .weight(1f)
                    .height(18.dp) // a comfortable tap target; the visible bar stays 4dp
                    .clickable(remember { MutableInteractionSource() }, indication = null) { onJump(i) },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(Ca.radius.pill)).background(color))
            }
        }
    }
}

/** 250dp full-bleed hero: the feature mock and a bottom fade into the sheet. */
@Composable
private fun Hero(active: Boolean, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().height(250.dp).padding(top = 14.dp).clipToBounds()) {
        // ca-pop: scale 0.96 → 1, translateY 5 → 0 (transform-only; visible at rest if the clock is frozen).
        val pop by animateFloatAsState(if (active) 1f else 0f, tween(Motion.BASE, easing = Motion.spring), label = "pop")
        Box(
            Modifier.fillMaxSize().graphicsLayer {
                val sc = 0.96f + 0.04f * pop
                scaleX = sc; scaleY = sc
                translationY = (1f - pop) * 5.dp.toPx()
            },
        ) { content() }
        // Bottom fade blends the opaque mock into the glass sheet surface.
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(56.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Ide.colors.glassThick))),
        )
    }
}

@Composable
private fun KickerChip(text: String, icon: ImageVector, modifier: Modifier) {
    Row(
        modifier
            .height(26.dp)
            .clip(RoundedCornerShape(Ca.radius.pill))
            .background(Ide.colors.glassThick)
            .border(1.dp, Ide.colors.glassEdge, RoundedCornerShape(Ca.radius.pill))
            .padding(start = 9.dp, end = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
        Text(text, color = MaterialTheme.colorScheme.primary, fontFamily = Ide.type.uiFamily, fontSize = 11.5f.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun StepCopy(kicker: String, icon: ImageVector, title: String, body: String, active: Boolean) {
    // ca-fade-up: translateY 9 → 0 (transform-only).
    val up by animateFloatAsState(if (active) 1f else 0f, tween(Motion.BASE, easing = Motion.quiet), label = "fadeUp")
    Column(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 6.dp)
            .graphicsLayer { translationY = (1f - up) * 9.dp.toPx() },
    ) {
        // Above the headline it introduces. Laid over the mock, it ran through whatever the mock drew there.
        KickerChip(kicker, icon, Modifier)
        Spacer(Modifier.height(10.dp))
        Text(
            title,
            color = MaterialTheme.colorScheme.onSurface,
            fontFamily = Ide.type.uiFamily,
            fontSize = 29.sp,
            lineHeight = 31.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = tracking((-0.5).sp),
            style = MaterialTheme.typography.headlineMedium.copy(lineBreak = LineBreak.Heading),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            body,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = Ide.type.uiFamily,
            fontSize = 15.5f.sp,
            lineHeight = 23.sp,
            fontWeight = FontWeight.Normal,
            style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Paragraph),
        )
    }
}

@Composable
private fun ColumnScope.Footer(
    ctaLabel: String,
    showArrow: Boolean,
    onPrimary: () -> Unit,
    skipLabel: String,
    onSkip: () -> Unit,
) {
    Column(
        // The BottomSheet primitive insets its content above the system nav bar, so the footer only needs
        // its own breathing room below the skip row.
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 8.dp).padding(bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PrimaryCta(label = ctaLabel, showArrow = showArrow, onClick = onPrimary)
        Box(
            Modifier
                .heightIn(min = 48.dp)
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onSkip),
            contentAlignment = Alignment.Center,
        ) {
            Text(skipLabel, color = MaterialTheme.colorScheme.outline, fontFamily = Ide.type.uiFamily, fontSize = 13.5f.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** Full-width accent CTA, 52dp, with spring press-scale and an optional trailing arrow on the last page. */
@Composable
private fun PrimaryCta(label: String, showArrow: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .pressScale(interaction)
            .height(52.dp)
            .clip(RoundedCornerShape(Ca.radius.control))
            .background(MaterialTheme.colorScheme.primary)
            .clickable(interaction, indication = null, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = MaterialTheme.colorScheme.onPrimary, fontFamily = Ide.type.uiFamily, fontSize = 16.5f.sp, fontWeight = FontWeight.SemiBold)
        if (showArrow) Icon(CaIcons.arrowRight, null, Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onPrimary)
    }
}
