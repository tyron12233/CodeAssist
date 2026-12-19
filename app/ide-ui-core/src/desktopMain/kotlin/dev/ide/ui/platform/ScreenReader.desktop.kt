package dev.ide.ui.platform

import androidx.compose.runtime.Composable

/** The desktop has no reliable signal for a running screen reader, so the editor keeps its text to itself. */
@Composable
actual fun rememberScreenReaderOn(): Boolean = false
