package dev.ide.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.components.CenteredDialog
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.close
import dev.ide.ui.generated.resources.wadb_done_body
import dev.ide.ui.generated.resources.wadb_done_button
import dev.ide.ui.generated.resources.wadb_done_title
import dev.ide.ui.generated.resources.wadb_guide_intro
import dev.ide.ui.generated.resources.wadb_guide_title
import dev.ide.ui.generated.resources.wadb_mock_dialog_code
import dev.ide.ui.generated.resources.wadb_mock_dialog_title
import dev.ide.ui.generated.resources.wadb_mock_notification_action
import dev.ide.ui.generated.resources.wadb_mock_notification_title
import dev.ide.ui.generated.resources.wadb_pair_failed
import dev.ide.ui.generated.resources.wadb_pair_waiting
import dev.ide.ui.generated.resources.wadb_pair_working
import dev.ide.ui.generated.resources.wadb_step_dev_action
import dev.ide.ui.generated.resources.wadb_step_dev_body
import dev.ide.ui.generated.resources.wadb_step_dev_title
import dev.ide.ui.generated.resources.wadb_step_pair_action
import dev.ide.ui.generated.resources.wadb_step_pair_allow
import dev.ide.ui.generated.resources.wadb_step_pair_body
import dev.ide.ui.generated.resources.wadb_step_pair_notifications
import dev.ide.ui.generated.resources.wadb_step_pair_title
import dev.ide.ui.generated.resources.wadb_step_wd_action
import dev.ide.ui.generated.resources.wadb_step_wd_body
import dev.ide.ui.generated.resources.wadb_step_wd_title
import dev.ide.ui.generated.resources.wadb_step_wifi_action
import dev.ide.ui.generated.resources.wadb_step_wifi_body
import dev.ide.ui.generated.resources.wadb_step_wifi_title
import dev.ide.ui.icons.CaSymbols
import dev.ide.ui.theme.Ca
import dev.ide.ui.theme.Symbol
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** The settings page the guide belongs to (`BuiltInSettingsPages.WIRELESS_ADB`) and the action keys it sends. */
internal const val WIRELESS_ADB_PAGE_ID = "wirelessAdb"
internal const val WIRELESS_ADB_PAIR_KEY = "pair"
internal const val WIRELESS_ADB_FORGET_KEY = "forget"
private const val STATUS_KEY = "status"
private const val OPEN_ABOUT_PHONE_KEY = "openAboutPhone"
private const val OPEN_WIFI_KEY = "openWifi"
private const val OPEN_DEVELOPER_OPTIONS_KEY = "openDeveloperOptions"
/** CodeAssist Wireless Install's notification settings: it posts the pairing notification, not CodeAssist. */
private const val OPEN_NOTIFICATIONS_KEY = "openNotifications"

/** The phone's readiness as the backend reports it (`BuiltInSettingsPages.encodeWirelessAdbStatus`). */
internal data class WirelessAdbStatus(
    val developerOptions: Boolean = false,
    val wifi: Boolean = false,
    /** Null when the host may not read the setting: the step is then not checked. */
    val wirelessDebugging: Boolean? = false,
    val notifications: Boolean = true,
    val pairing: String = "IDLE",
    val paired: Boolean = false,
) {
    companion object {
        fun parse(encoded: String?): WirelessAdbStatus? {
            if (encoded == null || "=" !in encoded) return null
            val m = encoded.split(';').mapNotNull { part ->
                part.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] }
            }.toMap()
            return WirelessAdbStatus(
                developerOptions = m["dev"] == "1",
                wifi = m["wifi"] == "1",
                wirelessDebugging = when (m["wd"]) { "1" -> true; "?" -> null; else -> false },
                notifications = m["notif"] != "0",
                pairing = m["pairing"] ?: "IDLE",
                paired = m["paired"] == "1",
            )
        }
    }
}

private enum class GuideStep { DEVELOPER_OPTIONS, WIFI, WIRELESS_DEBUGGING, PAIR }

/**
 * The step-by-step way into installing over Wireless debugging. Each step checks itself off from the phone's
 * real state (polled once a second, so it updates as the user comes back from Settings), only the first
 * unfinished one is open, and each has the one button that takes the user to the system screen it is about.
 * The pairing step shows what to look for: the system's code dialog, and the notification the code goes into.
 *
 * [repair] is "Pair again" from a page that is already paired: the pairing step then counts only once a new
 * pairing has gone through.
 */
@Composable
internal fun WirelessAdbGuide(visible: Boolean, repair: Boolean, backend: IdeBackend, onClose: () -> Unit) {
    var status by remember { mutableStateOf<WirelessAdbStatus?>(null) }
    var startedHere by remember(visible) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        while (isActive) {
            WirelessAdbStatus.parse(backend.settings.invokeSettingAction(WIRELESS_ADB_PAGE_ID, STATUS_KEY))?.let { status = it }
            delay(1_000)
        }
    }
    fun send(key: String) {
        scope.launch { backend.settings.invokeSettingAction(WIRELESS_ADB_PAGE_ID, key) }
    }

    val s = status ?: WirelessAdbStatus()
    val pairDone = s.paired && (!repair || (startedHere && s.pairing == "IDLE"))
    val done = mapOf(
        GuideStep.DEVELOPER_OPTIONS to (s.developerOptions || pairDone),
        GuideStep.WIFI to (s.wifi || pairDone),
        // Unreadable: nothing to check, so it does not hold the user up.
        GuideStep.WIRELESS_DEBUGGING to (s.wirelessDebugging != false || pairDone),
        GuideStep.PAIR to pairDone,
    )
    val active = GuideStep.entries.firstOrNull { done[it] != true }

    CenteredDialog(visible = visible, onDismiss = onClose) {
        BoxWithConstraints {
            val c = MaterialTheme.colorScheme
            Column(
                Modifier.widthIn(max = 600.dp).heightIn(max = maxHeight * 0.92f).padding(horizontal = 16.dp)
                    .background(c.surface, RoundedCornerShape(Ca.radius.lg))
                    .border(1.dp, c.outlineVariant, RoundedCornerShape(Ca.radius.lg))
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(40.dp).background(c.primaryContainer, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) { Symbol(CaSymbols.phoneAndroid, contentDescription = null, size = 22.dp, tint = c.onPrimaryContainer) }
                    Spacer(Modifier.width(12.dp))
                    Text(
                        stringResource(Res.string.wadb_guide_title), Modifier.weight(1f),
                        color = c.onSurface, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                    )
                    Box(
                        Modifier.size(36.dp).clickable(onClick = onClose),
                        contentAlignment = Alignment.Center,
                    ) { Symbol(CaSymbols.close, contentDescription = stringResource(Res.string.close), size = 20.dp, tint = c.onSurfaceVariant) }
                }
                if (active == null) {
                    DonePanel(onClose)
                    return@Column
                }
                Text(stringResource(Res.string.wadb_guide_intro), color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)

                StepCard(1, stringResource(Res.string.wadb_step_dev_title), done.getValue(GuideStep.DEVELOPER_OPTIONS), active == GuideStep.DEVELOPER_OPTIONS) {
                    StepBody(stringResource(Res.string.wadb_step_dev_body))
                    StepButton(stringResource(Res.string.wadb_step_dev_action)) { send(OPEN_ABOUT_PHONE_KEY) }
                }
                StepCard(2, stringResource(Res.string.wadb_step_wifi_title), done.getValue(GuideStep.WIFI), active == GuideStep.WIFI) {
                    StepBody(stringResource(Res.string.wadb_step_wifi_body))
                    StepButton(stringResource(Res.string.wadb_step_wifi_action)) { send(OPEN_WIFI_KEY) }
                }
                StepCard(3, stringResource(Res.string.wadb_step_wd_title), done.getValue(GuideStep.WIRELESS_DEBUGGING), active == GuideStep.WIRELESS_DEBUGGING) {
                    StepBody(stringResource(Res.string.wadb_step_wd_body))
                    StepButton(stringResource(Res.string.wadb_step_wd_action)) { send(OPEN_DEVELOPER_OPTIONS_KEY) }
                }
                StepCard(4, stringResource(Res.string.wadb_step_pair_title), pairDone, active == GuideStep.PAIR) {
                    StepBody(stringResource(Res.string.wadb_step_pair_body))
                    PairingIllustration()
                    when {
                        !s.notifications -> {
                            StepBody(stringResource(Res.string.wadb_step_pair_notifications))
                            StepButton(stringResource(Res.string.wadb_step_pair_allow)) {
                                send(OPEN_NOTIFICATIONS_KEY)
                            }
                        }
                        startedHere && s.pairing == "PAIRING" -> Progress(stringResource(Res.string.wadb_pair_working))
                        startedHere && s.pairing == "WAITING_FOR_CODE" -> {
                            Progress(stringResource(Res.string.wadb_pair_waiting))
                            StepButton(stringResource(Res.string.wadb_step_pair_action), primary = false) { send(WIRELESS_ADB_PAIR_KEY) }
                        }
                        else -> {
                            if (startedHere && s.pairing == "FAILED") {
                                Text(stringResource(Res.string.wadb_pair_failed), color = c.error, style = MaterialTheme.typography.bodyMedium)
                            }
                            StepButton(stringResource(Res.string.wadb_step_pair_action)) {
                                startedHere = true
                                send(WIRELESS_ADB_PAIR_KEY)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StepCard(number: Int, title: String, done: Boolean, active: Boolean, content: @Composable () -> Unit) {
    val c = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(Ca.radius.md)
    // The step to do next scrolls into view on its own, once it has expanded: on a short screen the pairing
    // step and its picture sit below the fold otherwise.
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(active) {
        if (active) {
            delay(350)
            requester.bringIntoView()
        }
    }
    Column(
        Modifier.fillMaxWidth()
            .bringIntoViewRequester(requester)
            .background(if (active) c.surfaceContainerHigh else c.surface, shape)
            .border(1.dp, if (active) c.primary.copy(alpha = 0.6f) else c.outlineVariant, shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (done) {
                Symbol(CaSymbols.checkCircle, contentDescription = null, size = 26.dp, tint = c.primary, filled = true)
            } else {
                Box(
                    Modifier.size(26.dp).background(if (active) c.primary else c.surfaceContainerHighest, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        number.toString(), color = if (active) c.onPrimary else c.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Text(
                title,
                color = if (active || done) c.onSurface else c.onSurfaceVariant,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
        AnimatedVisibility(active) {
            Column(Modifier.padding(start = 38.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
        }
    }
}

@Composable
private fun StepBody(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun StepButton(label: String, primary: Boolean = true, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(
        Modifier.background(if (primary) c.primary else c.surfaceContainerHighest, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 10.dp),
    ) {
        Text(label, color = if (primary) c.onPrimary else c.onSurface, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun Progress(label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(10.dp))
        Text(label, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyMedium)
    }
}

/** What to look for: the system's "Pair with device" dialog (left) and CodeAssist Wireless Install's notification (right). */
@Composable
private fun PairingIllustration() {
    val c = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(
            Modifier.weight(1f).background(c.surfaceContainerHighest, shape).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(Res.string.wadb_mock_dialog_title), color = c.onSurface, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(stringResource(Res.string.wadb_mock_dialog_code), color = c.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            Text("482 913", color = c.primary, fontFamily = FontFamily.Monospace, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Symbol(CaSymbols.arrowForward, contentDescription = null, modifier = Modifier.padding(horizontal = 8.dp), size = 20.dp, tint = c.onSurfaceVariant)
        Column(
            Modifier.weight(1f).background(c.surfaceContainerHighest, shape).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).background(c.primary, CircleShape))
                Spacer(Modifier.width(6.dp))
                Text("CodeAssist", color = c.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            }
            Text(stringResource(Res.string.wadb_mock_notification_title), color = c.onSurface, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Row(
                Modifier.fillMaxWidth().border(1.dp, c.primary, RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(Res.string.wadb_mock_notification_action), Modifier.weight(1f), color = c.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                Symbol(CaSymbols.arrowForward, contentDescription = null, size = 16.dp, tint = c.primary)
            }
        }
    }
}

@Composable
private fun DonePanel(onClose: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().background(c.primaryContainer, RoundedCornerShape(Ca.radius.md)).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Symbol(CaSymbols.checkCircle, contentDescription = null, size = 28.dp, tint = c.onPrimaryContainer, filled = true)
            Spacer(Modifier.width(10.dp))
            Text(stringResource(Res.string.wadb_done_title), color = c.onPrimaryContainer, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        }
        Text(stringResource(Res.string.wadb_done_body), color = c.onPrimaryContainer, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(2.dp))
        StepButton(stringResource(Res.string.wadb_done_button), onClick = onClose)
    }
}
