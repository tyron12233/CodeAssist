package dev.ide.ui.theme

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf

/**
 * Whether decorations should hold still: the seasonal backdrop's snow and fog, the empty-state mascots, the store
 * charts' live dot. Provided once at the app root from [DeviceEffects]. Defaults to false, so a preview or a
 * snapshot with no root animates as before.
 *
 * Only decoration reads this. A progress indicator never does: a spinner that stops reads as a hang (see
 * `ProgressIndicators.kt`), and that is worse on a slow device, where the work it stands for takes longer.
 */
val LocalReducedMotion = compositionLocalOf { false }

/**
 * The host's verdict on whether this device should draw decorations still.
 *
 * A decoration that animates for as long as its screen is open (Home's snow redraws every 80 ms) costs a frame
 * each time. On a recent phone that frame is a few milliseconds; on an older or low-end one it is close to the
 * whole frame budget, and every one of them counts towards the slow-frame rate Play reports. The Android host
 * sets this from what it knows about the device, and from the frames it measures. Other hosts leave it false.
 * Snapshot state, so the UI follows a change made from any thread.
 */
object DeviceEffects {
    private val state = mutableStateOf(false)

    val reduced: Boolean get() = state.value

    fun setReduced(value: Boolean) {
        if (state.value != value) state.value = value
    }
}
