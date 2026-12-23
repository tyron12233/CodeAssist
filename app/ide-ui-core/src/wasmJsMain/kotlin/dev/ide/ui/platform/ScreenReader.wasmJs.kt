package dev.ide.ui.platform

import androidx.compose.runtime.Composable

/** A page is not told whether a screen reader is running, so the editor keeps its text to itself. */
@Composable
actual fun rememberScreenReaderOn(): Boolean = false
