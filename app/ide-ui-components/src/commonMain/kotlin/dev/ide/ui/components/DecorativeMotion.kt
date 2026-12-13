package dev.ide.ui.components

import androidx.compose.animation.core.InfiniteRepeatableSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import dev.ide.ui.theme.LocalReducedMotion

/**
 * A float that loops for decoration only (a mascot rocking, a dot pulsing), or [still] when this device draws
 * decorations still ([LocalReducedMotion]). Read it in a draw or graphics-layer block, as the looping value is,
 * so neither form recomposes anything. Never for a progress indicator: see [LocalReducedMotion].
 */
@Composable
internal fun decorativeFloat(
    label: String,
    initialValue: Float,
    targetValue: Float,
    animationSpec: InfiniteRepeatableSpec<Float>,
    still: Float = initialValue,
): State<Float> {
    if (LocalReducedMotion.current) return remember(still) { mutableFloatStateOf(still) }
    return rememberInfiniteTransition(label = label).animateFloat(initialValue, targetValue, animationSpec, label = label)
}
