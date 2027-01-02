package dev.ide.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ide.ui.backend.IdeBackend
import dev.ide.ui.backend.UiSdkDownload
import dev.ide.ui.backend.UiSdkManagerState
import dev.ide.ui.backend.UiSdkPackage
import dev.ide.ui.backend.UiSdkPlatform
import dev.ide.ui.generated.resources.Res
import dev.ide.ui.generated.resources.create_download_option
import dev.ide.ui.generated.resources.modcfg_platform_download_sized
import dev.ide.ui.generated.resources.retry
import dev.ide.ui.generated.resources.sdk_download_extracting
import dev.ide.ui.generated.resources.sdk_download_installing
import dev.ide.ui.generated.resources.sdk_downloading
import dev.ide.ui.generated.resources.sdk_downloading_detail
import dev.ide.ui.generated.resources.sdk_fail_unknown
import dev.ide.ui.icons.CaIcons
import org.jetbrains.compose.resources.stringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Downloading an Android platform from where it turns out to be missing (a module whose compileSdk has no
 * platform installed), without a trip to the SDK Manager: the packages that can be fetched, the shared
 * download queue's progress, and the license a package waits on. [onInstalled] runs when a download lands,
 * for the screen to read again what it showed as missing.
 */
@Stable
internal class PlatformDownloadState(
    private val backend: IdeBackend,
    private val scope: CoroutineScope,
    private val onInstalled: () -> Unit,
) {
    private var platforms: List<UiSdkPlatform> by mutableStateOf(emptyList())
    private var progress: UiSdkManagerState by mutableStateOf(backend.sdk.sdkManagerState.value)

    /** The license the user is being asked to accept before a download starts, or null. */
    var licensePrompt: LicensePrompt? by mutableStateOf(null)
        private set

    init {
        scope.launch { load() }
        scope.launch { backend.sdk.sdkManagerState.collect { progress = it } }
        scope.launch {
            backend.sdk.sdkManagerState
                .map { state -> state.downloads.count { it.status == "DONE" } }
                .distinctUntilChanged()
                .drop(1) // what had already finished when the screen opened is not news
                .collect { load(); onInstalled() }
        }
    }

    private suspend fun load() {
        platforms = runCatching { backend.sdk.sdkPlatforms() }.getOrDefault(emptyList())
    }

    /** The package that provides API [level], or null when it is installed or cannot be downloaded (offline). */
    fun packageFor(level: Int): UiSdkPackage? = platforms.firstOrNull { it.level == level }?.download

    /** [pkg]'s entry in the download queue: in flight, or how its last attempt ended. */
    fun download(pkg: UiSdkPackage): UiSdkDownload? = progress.downloads.lastOrNull { it.id == pkg.path }

    /** Start [pkg]'s download, first asking for its license when the user has not accepted it yet. */
    fun start(pkg: UiSdkPackage) {
        val license = pkg.license
        scope.launch {
            if (license != null && !pkg.licenseAccepted) {
                licensePrompt = LicensePrompt(pkg, license, runCatching { backend.sdk.sdkLicenseText(license) }.getOrNull())
            } else {
                backend.sdk.installSdkPackage(pkg.path)
            }
        }
    }

    fun acceptLicense() {
        val prompt = licensePrompt ?: return
        licensePrompt = null
        scope.launch {
            backend.sdk.acceptSdkLicense(prompt.license)
            load() // the package's license state changed
            backend.sdk.installSdkPackage(prompt.pkg.path)
        }
    }

    fun declineLicense() {
        licensePrompt = null
    }
}

@Composable
internal fun rememberPlatformDownloadState(
    backend: IdeBackend,
    onInstalled: () -> Unit,
    scope: CoroutineScope = rememberCoroutineScope(),
): PlatformDownloadState {
    val installed by rememberUpdatedState(onInstalled)
    return remember(backend, scope) { PlatformDownloadState(backend, scope) { installed() } }
}

/**
 * Under a "compileSdk N is not installed" line: the button that downloads Android SDK Platform N, its progress
 * while it runs, and Retry when it did not finish. Nothing at all when the platform cannot be downloaded from
 * here (no connection, or the repository does not have it), which leaves the line's own advice standing.
 */
@Composable
internal fun MissingPlatformDownload(level: Int, state: PlatformDownloadState) {
    val pkg = state.packageFor(level) ?: return
    val entry = state.download(pkg)
    val running = entry != null && entry.status != "DONE" && entry.status != "FAILED"
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (running) {
            val fraction = entry!!.fraction
            if (fraction in 0.0..1.0) LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                when (entry.status) {
                    "EXTRACTING" -> stringResource(Res.string.sdk_download_extracting)
                    "INSTALLING" -> stringResource(Res.string.sdk_download_installing)
                    else -> if (entry.detail.isBlank()) stringResource(Res.string.sdk_downloading) else stringResource(Res.string.sdk_downloading_detail, entry.detail)
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
            )
        } else {
            val failed = entry?.status == "FAILED"
            if (failed) {
                // The SDK Manager's own wording for why (no connection, no space, …), so the two agree.
                Text(
                    entry?.failure?.let { failureSentence(it) } ?: stringResource(Res.string.sdk_fail_unknown),
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                )
            }
            FilledTonalButton(onClick = { state.start(pkg) }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(CaIcons.download, null, Modifier.size(18.dp))
                    val size = downloadSize(pkg.sizeBytes)
                    Text(
                        when {
                            failed -> stringResource(Res.string.retry)
                            // The line above names the platform; the button only has to say what it does.
                            size.isEmpty() -> stringResource(Res.string.create_download_option)
                            else -> stringResource(Res.string.modcfg_platform_download_sized, size)
                        },
                    )
                }
            }
        }
    }
}
