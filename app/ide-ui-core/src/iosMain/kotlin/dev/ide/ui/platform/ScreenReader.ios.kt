package dev.ide.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import platform.UIKit.UIAccessibilityIsVoiceOverRunning

/** Read when the view is composed: turning VoiceOver on takes effect from the next file opened. */
@Composable
actual fun rememberScreenReaderOn(): Boolean = remember { UIAccessibilityIsVoiceOverRunning() }
