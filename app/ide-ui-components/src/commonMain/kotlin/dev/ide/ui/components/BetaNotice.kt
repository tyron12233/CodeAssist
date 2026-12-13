package dev.ide.ui.components

import dev.ide.ui.theme.Ide
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.beta_notice
import dev.ide.ui.generated.resources.beta_notice_content
import dev.ide.ui.generated.resources.submit_suggestion
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import org.jetbrains.compose.resources.stringResource
import dev.ide.ui.theme.eyebrow

/**
 * Single source of truth for the Beta program: the version label shown in-app and the destination the
 * "Submit suggestions" action opens. Change [FEEDBACK_URL] in one place when the feedback channel moves.
 */
object BetaInfo {
    /** Short label rendered in the Beta badge/banner. */
    const val LABEL: String = "Beta"

    /** Where "Submit suggestions" sends the user (opened via FileActions.openUrl). */
    const val FEEDBACK_URL: String = "https://github.com/tyron12233/CodeAssist/issues/new"

    /** What "Learn more" on the analytics consent prompt opens: the privacy policy. */
    const val PRIVACY_URL: String = "https://github.com/tyron12233/CodeAssist/blob/main/PRIVACY.md"

    /** The Discord community invite (opened via FileActions.openUrl from the Projects screen). */
    const val DISCORD_URL: String = "https://discord.gg/y2gycT6pDW"

    /** Where the "Sponsor" action sends the user (the GitHub Sponsors page). */
    const val SPONSOR_URL: String = "https://github.com/sponsors/tyron12233"

    /** The GitHub repository the "Star on GitHub" action opens. */
    const val REPO_URL: String = "https://github.com/tyron12233/CodeAssist"
}

/** A compact pill button (amber outline) that opens the feedback channel. */
@Composable
private fun SubmitSuggestionsButton(onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Row(
        Modifier
            .pressScale(interaction)
            .background(Ide.colors.warning.copy(alpha = 0.18f), RoundedCornerShape(Ca.radius.pill))
            .clickable(interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(CaIcons.lightbulb, null, Modifier.size(16.dp), tint = Ide.colors.warning)
        Text(
            stringResource(Res.string.submit_suggestion),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold
        )
    }
}
