package dev.ide.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ide.agent.ui.generated.resources.Res
import dev.ide.agent.ui.generated.resources.chat_fallback_add
import dev.ide.agent.ui.generated.resources.chat_fallback_hint
import dev.ide.agent.ui.generated.resources.chat_fallback_move_up
import dev.ide.agent.ui.generated.resources.chat_fallback_need_provider
import dev.ide.agent.ui.generated.resources.chat_fallback_remove
import dev.ide.agent.ui.generated.resources.chat_fallback_title
import dev.ide.agent.ui.generated.resources.chat_fetching_models
import dev.ide.ui.backend.UiAgentConfig
import dev.ide.ui.backend.UiAgentFallback
import dev.ide.ui.backend.UiAgentProvider
import dev.ide.ui.components.*
import dev.ide.ui.icons.CaIcons
import dev.ide.ui.theme.Ca
import org.jetbrains.compose.resources.stringResource

/** Whether [provider] can answer a request as it is set up now. */
internal fun providerReady(provider: UiAgentProvider, cfg: UiAgentConfig, freeSignedIn: Boolean): Boolean = when (provider.id) {
    FREE_AI_PROVIDER -> freeSignedIn
    "gateway" -> cfg.gatewayBaseUrl.isNotBlank()
    else -> provider.apiKey.isNotBlank() || provider.backupKeys.any { it.isNotBlank() }
}

/**
 * The models the chat moves on to, in order, when the chosen one hits a limit or is down. Adding one picks a
 * provider that is set up, then a model of it: [onAdd] opens the model list, which the page hosts.
 */
@Composable
internal fun FallbackModels(
    cfg: UiAgentConfig,
    ready: List<UiAgentProvider>,
    /** A provider's models are being read, after a tap on Add. */
    loading: Boolean,
    onAdd: (UiAgentProvider) -> Unit,
    onChange: (List<UiAgentFallback>) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(Ca.radius.md)
    var menu by remember { mutableStateOf(false) }
    val list = cfg.fallbacks
    Text(
        stringResource(Res.string.chat_fallback_title),
        color = scheme.onSurface, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
    )
    Text(stringResource(Res.string.chat_fallback_hint), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(scheme.surfaceContainerHigh, shape)
            .border(1.dp, scheme.outlineVariant, shape).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        list.forEachIndexed { i, entry ->
            val provider = cfg.providers.firstOrNull { it.id == entry.providerId }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${i + 1}", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                Column(Modifier.weight(1f).padding(start = 4.dp)) {
                    Text(
                        provider?.models?.firstOrNull { it.id == entry.model }?.displayName ?: entry.model.substringAfterLast('/'),
                        color = scheme.onSurface, style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        provider?.displayName ?: entry.providerId,
                        color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (i > 0) {
                    IconButtonCa(
                        CaIcons.chevronUp, stringResource(Res.string.chat_fallback_move_up),
                        { onChange(list.toMutableList().apply { add(i - 1, removeAt(i)) }) },
                        iconSize = 14, boxSize = 30,
                    )
                }
                IconButtonCa(
                    CaIcons.close, stringResource(Res.string.chat_fallback_remove),
                    { onChange(list.filterIndexed { j, _ -> j != i }) },
                    iconSize = 14, boxSize = 30,
                )
            }
        }
        when {
            loading -> Text(stringResource(Res.string.chat_fetching_models), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            ready.isEmpty() -> Text(stringResource(Res.string.chat_fallback_need_provider), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            else -> Box {
                Text(
                    stringResource(Res.string.chat_fallback_add),
                    color = scheme.primary, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(Ca.radius.pill))
                        .clickable { if (ready.size == 1) onAdd(ready.single()) else menu = true }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                )
                CaDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    ready.forEach { p ->
                        DropdownMenuItem(
                            text = { Text(p.displayName, style = MaterialTheme.typography.bodyMedium) },
                            onClick = { menu = false; onAdd(p) },
                        )
                    }
                }
            }
        }
    }
}
