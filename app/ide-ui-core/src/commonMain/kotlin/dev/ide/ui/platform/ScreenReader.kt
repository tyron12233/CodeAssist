package dev.ide.ui.platform

import androidx.compose.runtime.Composable

/**
 * Whether a screen reader (TalkBack, VoiceOver) is reading the screen now, followed live where the platform says
 * when it turns on or off. Views that are expensive to describe to one (the code editor hands it the whole
 * document) describe themselves only while this is true.
 */
@Composable
expect fun rememberScreenReaderOn(): Boolean
