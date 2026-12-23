package dev.ide.android

import dev.ide.core.settings.AppIcons
import dev.ide.core.settings.BuiltInSettingsPages
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import dev.ide.core.project.CaprojFormat
import dev.ide.core.IdeServicesBackend
import dev.ide.ui.CodeAssistApp
import dev.ide.ui.editor.preview.OffscreenPreviewRenderer
import dev.ide.ui.ext.AppKeys
import dev.ide.ui.ext.PreviewSnapshots
import dev.ide.android.preview.SurfaceComposer
import dev.ide.ui.backend.FileActions
import dev.ide.ui.backend.IdeBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * How long after the engine comes up the Ads SDK starts. Long enough to clear the launch work that matters
 * (the first composition, the project reopen and the editor's first frames), short enough that an ad slot on
 * the first screen fills while the user is still on it.
 */
private const val ADS_STARTUP_DELAY_MS = 5_000L

/**
 * The Android host. Bootstraps the real on-device engine ([AndroidIde]) off the main thread, then renders the
 * shared Compose IDE UI ([CodeAssistApp]) over the resulting [IdeBackend] — the same path the desktop runs.
 * The SAF/FileProvider plumbing lives in [AndroidFileOps]; the small host helpers (splash, "Save As" contract,
 * ad init, source-root search) in AndroidHostUi. This activity is just lifecycle + the Compose host + the SAF
 * launchers (which must be remembered in composition). A splash shows while the engine starts.
 */
open class MainActivity : ComponentActivity() {

    @Volatile private var session: AndroidIde.Session? = null

    /** This window's frame timing, reported to [session]'s backend. Main thread. */
    private var frameMetrics: AutoCloseable? = null

    /** Set once [onDestroy] has run: a session finished after that has nobody to close it. */
    private var destroyed = false
    private val sessionLock = Any()

    /** Take the engine a bootstrap finished, unless this activity is gone. Called on the bootstrap's thread. */
    private fun adoptSession(finished: AndroidIde.Session): Boolean = synchronized(sessionLock) {
        if (!destroyed) session = finished
        !destroyed
    }

    /** A file handed in by another app ("Open with" / "Share to"), pending import once the engine is up. */
    private val inbound = mutableStateOf<Uri?>(null)

    /** Android file/SAF/FileProvider plumbing (byte-level import / share / export / install / reveal). */
    private val fileOps by lazy { AndroidFileOps(this) }

    /** UMP consent flow (gathers ad consent before AdMob init; drives the "Manage ad consent" Settings entry). */
    private val adConsent by lazy { AdConsentManager(this) }

    @OptIn(org.jetbrains.compose.resources.ExperimentalResourceApi::class)
    private fun shareResourceContext() = org.jetbrains.compose.resources.setResourceReaderAndroidContext(applicationContext)

    /** True in the plugin sandbox's process: a throwaway IDE for a plugin build, with no ads. */
    private val inSandbox by lazy { dev.ide.android.plugins.SandboxProcess.isSandbox(this) }

    /**
     * A store sign-in redirect that arrived before the engine finished booting.
     *
     * The browser can come back while `bootstrap` is still running (it runs off the main thread and takes
     * seconds on a cold start), and the account service does not exist until it finishes, so the link is
     * held here and delivered when the session appears.
     */
    private var pendingAuthRedirect: String? = null

    /**
     * A store item id from a `codeassist://store/...` link, pending the composition that can act on it.
     *
     * Held outside composition for the same reason [inbound] is: the link can arrive by `onNewIntent` on a
     * warm activity, or on the launch intent before anything is composed.
     */
    private val storeLink = mutableStateOf<String?>(null)

    /** A Preview Match invite code from a `codeassist://match/...` link, held like [storeLink] and for the same reason. */
    private val matchInvite = mutableStateOf<String?>(null)

    /** What a tapped tray notification is about, pending the composition that can open it. Held here for the
     *  same reason [storeLink] is. */
    private val notificationTarget = mutableStateOf<dev.ide.ui.backend.UiNotificationTarget?>(null)

    /** Whether the user has a project open in the editor, as the shared UI reports it. A source file handed in
     *  by "Open with" goes into that project, and waits while there is none. */
    private val projectOpen = mutableStateOf(false)

    /** Whether the UMP consent flow has settled (success or failure). Ads wait for it, see [ADS_STARTUP_DELAY_MS]. */
    private val adConsentResolved = mutableStateOf(false)

    /** Where the system splash put its icon, once it hands over (API 31+); see [handOverSplash]. */
    private val splashIcon = mutableStateOf<SplashIcon?>(null)

    /** Whether the in-app splash has faded out. */
    private val splashDone = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        // Whether this device draws decorations still (Home's snow and the like), before its first frame.
        AndroidDeviceEffects.decide(this)
        // Debug builds log every disk read or write, network call and marked slow call on the main thread
        // (`adb logcat -s StrictMode`), so a new one is seen during development rather than in the field's
        // main_stall reports. Logged only: nothing crashes, and release builds are untouched.
        if (BuildConfig.DEBUG) {
            android.os.StrictMode.setThreadPolicy(
                android.os.StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads().detectDiskWrites().detectNetwork().detectCustomSlowCalls()
                    .penaltyLog()
                    // What the platform's default policy does, kept so debug behaves as release does.
                    .penaltyDeathOnNetwork()
                    .build(),
            )
        }
        // Edge-to-edge with default (auto) bar styles; the system-bar ICON appearance is then driven reactively
        // by the app theme via `PlatformSystemBars` (light icons in dark mode, dark icons in light mode) — a fixed
        // `SystemBarStyle.dark` here forced light icons even in light mode.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        MainThreadInterruptGuard.install()
        // Not on Android 13: asking for the splash view makes the platform transfer its surface to the app, and on
        // 13 that transfer can hide a starting-window leash that is already gone, a NullPointerException inside
        // ActivityThread on the first draw (every report of it is SDK 33). There the system removes its splash on
        // our first frame instead, as it does below 12, and [LaunchSplash] starts from its own centred logo.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Build.VERSION.SDK_INT != Build.VERSION_CODES.TIRAMISU) {
            splashScreen.setOnExitAnimationListener(::handOverSplash)
        }
        // Compose resources find their Context through a ContentProvider, and providers only start in the app's
        // main process. The plugin sandbox runs this activity in its own process, where every stringResource()
        // threw "Android context is not initialized" on the first frame; hand the context over directly.
        if (inSandbox) shareResourceContext()
        // Lets Settings offer "App icon"; the engine shared with the desktop has no launcher of its own.
        AppIcons.host = AndroidAppIcons(applicationContext)
        // Before extractStream: a sign-in redirect is an ACTION_VIEW with a URI, which would otherwise be
        // taken for a file to import.
        if (!takeAuthRedirect(intent) && !takeStoreLink(intent) && !takeMatchLink(intent) && !takeAgentReturn(intent) && !takeNotificationTap(intent)) {
            inbound.value = extractStream(intent)
        }
        // Gather UMP consent BEFORE initializing the Ads SDK (mediation + EEA/UK requirement). Failure resolves
        // too, so a consent hiccup never blocks the IDE. The SDK itself starts later, once launch has settled
        // (see the LaunchedEffect below the ad host).
        // The plugin sandbox (this activity's subclass, in its own process) shows no ads, so it asks for no
        // ad consent either.
        // The consent SDK reads its preferences file when it is first asked (measured with StrictMode on the
        // main thread here): it is asked on a thread of its own, and the flow starts on main once that is done.
        if (!inSandbox) Thread({
            val consent = adConsent
            runOnUiThread {
                if (!isFinishing && !isDestroyed) consent.gather(this) { adConsentResolved.value = true }
            }
        }, "ad-consent").apply { isDaemon = true }.start()

        setContent {
            var backend by remember { mutableStateOf<IdeBackend?>(null) }
            var error by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(Unit) {
                runCatching { withContext(Dispatchers.IO) { AndroidIde.bootstrap(applicationContext, ::adoptSession) } }.onSuccess { s ->
                    backend = s.backend
                    // Bring the launcher in line with the saved choice. They only disagree after something
                    // reset one and not the other, such as a backup restored onto a fresh install.
                    // PackageManager binder calls, on every launch with a saved choice: off main.
                    s.backend.settings.preference(BuiltInSettingsPages.APP_ICON_KEY)?.let { icon ->
                        launch(Dispatchers.IO) { runCatching { AppIcons.host?.apply(icon) } }
                    }
                    frameMetrics = AndroidFrameMetrics.register(this@MainActivity, s.backend)
                    // A redirect that landed mid-bootstrap now has somewhere to go.
                    deliverAuthRedirect()
                }.onFailure { e -> error = e.stackTraceToString() }
            }

            // POST_NOTIFICATIONS (Android 13+/API 33) is asked for at the FIRST build, not here at launch, so the
            // request lands in context — see BuildNotificationGate (:ide-ui). Nothing to request in this activity.
            // Activity results arrive on the main thread, but reading a picked document is I/O against whatever
            // provider owns it, and a cloud one (Drive, a slow SD card) can take seconds: importUri on main showed
            // up in ANR reports. Every content-resolver read or write below runs on IO and calls back on main.
            val hostScope = rememberCoroutineScope()
            var pendingTarget by remember { mutableStateOf<String?>(null) }
            var pendingCallback by remember { mutableStateOf<((List<String>) -> Unit)?>(null) }
            val importLauncher =
                rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                    val b = backend
                    val target = pendingTarget
                    val cb = pendingCallback
                    pendingTarget = null; pendingCallback = null
                    if (b == null || target == null || uris.isEmpty()) { cb?.invoke(emptyList()); return@rememberLauncherForActivityResult }
                    hostScope.launch {
                        val created = withContext(Dispatchers.IO) { uris.mapNotNull { fileOps.importUri(it, target, b) } }
                        cb?.invoke(created)
                    }
                }
            var pendingPick by remember { mutableStateOf<((String?) -> Unit)?>(null) }
            val pickLauncher =
                rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    val cb = pendingPick
                    pendingPick = null
                    if (uri == null) { cb?.invoke(null); return@rememberLauncherForActivityResult }
                    hostScope.launch {
                        val path = withContext(Dispatchers.IO) { fileOps.copyUriToCache(uri) }
                        cb?.invoke(path)
                    }
                }
            // Camera capture for the AI chat: the camera app writes into a FileProvider URI we hand it.
            var pendingPhoto by remember { mutableStateOf<Pair<File, (String?) -> Unit>?>(null) }
            val photoLauncher =
                rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
                    val pending = pendingPhoto
                    pendingPhoto = null
                    val (file, cb) = pending ?: return@rememberLauncherForActivityResult
                    cb(if (saved && file.length() > 0) file.absolutePath else null)
                }
            // Directory picker (Gradle import): SAF hands back a content:// tree, so copy it into local
            // storage off the main thread and return that path — the copy can be large, hence the coroutine.
            var pendingPickDir by remember { mutableStateOf<((String?) -> Unit)?>(null) }
            val pickDirLauncher =
                rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                    val cb = pendingPickDir
                    pendingPickDir = null
                    if (uri == null) { cb?.invoke(null); return@rememberLauncherForActivityResult }
                    Toast.makeText(this@MainActivity, "Copying project…", Toast.LENGTH_SHORT).show()
                    hostScope.launch {
                        val path = withContext(Dispatchers.IO) { fileOps.copyTreeToCache(uri) }
                        cb?.invoke(path)
                    }
                }
            // "Save As" export: the user picks a destination (Files/Drive/Downloads); we copy the bytes there.
            var pendingExport by remember { mutableStateOf<String?>(null) }
            val exportLauncher =
                rememberLauncherForActivityResult(ExportDocumentContract()) { uri ->
                    val src = pendingExport
                    pendingExport = null
                    if (uri != null && src != null) hostScope.launch {
                        val ok = withContext(Dispatchers.IO) { fileOps.exportTo(uri, src) }
                        Toast.makeText(
                            this@MainActivity,
                            if (ok) "Exported ${File(src).name}" else "Couldn't export file",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            val fileActions = remember {
                object : FileActions {
                    override val canImport: Boolean = true
                    override fun importInto(targetDir: String, onImported: (List<String>) -> Unit) {
                        pendingTarget = targetDir
                        pendingCallback = onImported
                        try {
                            importLauncher.launch(arrayOf("text/*", "application/json", "application/xml", "*/*"))
                        } catch (e: ActivityNotFoundException) {
                            pendingTarget = null; pendingCallback = null
                            Toast.makeText(this@MainActivity, "No file manager available to import from", Toast.LENGTH_SHORT).show()
                        }
                    }

                    override val canPickFile: Boolean = true
                    override fun pickFile(extensions: List<String>, onPicked: (String?) -> Unit) {
                        pendingPick = onPicked
                        // Custom extensions (e.g. .caproj) have no registered MIME, so when any of them lacks one fall
                        // back to */* and let the caller validate the picked file (narrowing to the known ones would
                        // hide the rest); only all-known extensions narrow the SAF picker. No extensions means any
                        // file: an empty MIME list matches nothing, and the picker opens with no items and no roots.
                        val mimes = extensions.mapNotNull { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
                        val any = extensions.isEmpty() || mimes.size < extensions.size
                        try {
                            pickLauncher.launch(if (any) arrayOf("*/*") else mimes.toTypedArray())
                        } catch (e: ActivityNotFoundException) {
                            // Some ROMs ship no SAF/documents provider; don't crash — signal cancel + tell the user.
                            pendingPick = null
                            onPicked(null)
                            Toast.makeText(this@MainActivity, "No file manager available to pick a file", Toast.LENGTH_SHORT).show()
                        }
                    }

                    override val canTakePhoto: Boolean =
                        packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
                    override fun takePhoto(onTaken: (String?) -> Unit) {
                        val (file, uri) = runCatching { fileOps.newCameraTarget() }.getOrElse { onTaken(null); return }
                        pendingPhoto = file to onTaken
                        try {
                            photoLauncher.launch(uri)
                        } catch (e: ActivityNotFoundException) {
                            pendingPhoto = null
                            onTaken(null)
                            Toast.makeText(this@MainActivity, "No camera app available", Toast.LENGTH_SHORT).show()
                        }
                    }

                    override val canPasteImage: Boolean = true
                    override fun hasClipboardImage(): Boolean = fileOps.clipboardHasImage()
                    override fun pasteImage(onPasted: (String?) -> Unit) {
                        // The clipboard is read here on main; copying the image out of its provider is not.
                        val uri = fileOps.clipboardImageUri() ?: return onPasted(null)
                        hostScope.launch { onPasted(withContext(Dispatchers.IO) { fileOps.copyUriToCache(uri) }) }
                    }

                    override val canPickDirectory: Boolean = true
                    override fun pickDirectory(onPicked: (String?) -> Unit) {
                        pendingPickDir = onPicked
                        try {
                            pickDirLauncher.launch(null)
                        } catch (e: ActivityNotFoundException) {
                            pendingPickDir = null
                            onPicked(null)
                            Toast.makeText(this@MainActivity, "No file manager available to pick a folder", Toast.LENGTH_SHORT).show()
                        }
                    }

                    override val canShare: Boolean = true
                    override fun share(path: String) = fileOps.shareFile(path)

                    override val canExport: Boolean = true
                    override fun exportFile(path: String) {
                        pendingExport = path
                        try {
                            exportLauncher.launch(File(path).name)
                        } catch (e: ActivityNotFoundException) {
                            pendingExport = null
                            Toast.makeText(this@MainActivity, "No file manager available to export to", Toast.LENGTH_SHORT).show()
                        }
                    }

                    override val canOpenUrl: Boolean = true
                    override fun openUrl(url: String) = fileOps.openInBrowser(url)

                    override val canReveal: Boolean = true
                    override fun reveal(path: String) = fileOps.openInFiles(path)

                    override val canInstallApk: Boolean = true
                    override fun installApk(path: String) = fileOps.promptInstall(path)
                }
            }

            // Android advertising bridge (native ads via AdMob + mediation). The consent hooks drive the
            // Settings "Manage ad consent" entry (UMP privacy options) and reopen the form on request.
            val adHost = remember {
                AndroidAdHost(
                    privacyOptionsRequiredProvider = { adConsent.privacyOptionsRequired },
                    onShowPrivacyOptions = { adConsent.showPrivacyOptions(this@MainActivity) },
                    // The full-screen build interstitial needs the foreground Activity to show().
                    activityProvider = { this@MainActivity },
                    // `lastUpdateTime` changes on a fresh install and on every update, and is identical across
                    // launches in between — the shared AdController turns ads back on once per new value.
                    installStamp = runCatching {
                        packageManager.getPackageInfo(packageName, 0).lastUpdateTime.toString()
                    }.getOrNull(),
                )
            }
            // Pooled native ads hold this Activity's context; destroy them with it.
            DisposableEffect(adHost) { onDispose { adHost.close() } }
            // Start the Ads SDK only after the engine is up and launch has had time to settle. Initializing it
            // and loading the first ad stand up a WebView and run SDK work on the main thread, about a second of
            // dropped frames that used to land exactly while the project was opening. Slots shown before this
            // wait (see AndroidAdHost.start); one that is gone by then never requests.
            val engineUp = backend != null
            LaunchedEffect(engineUp, adConsentResolved.value) {
                if (!engineUp || !adConsentResolved.value || inSandbox) return@LaunchedEffect
                delay(ADS_STARTUP_DELAY_MS)
                // Off the main thread, as the SDK asks: initialize() loads WebView classes and builds package
                // contexts synchronously before its async part, and that stall showed up in ANR reports.
                if (adConsent.canRequestAds) withContext(Dispatchers.IO) { initAds(applicationContext) }
                adHost.start()
            }

            // A `.caproj` package or a `.zip` handed in via "Open with" goes to project import (a package's preview,
            // or the project inside the zip); any other inbound file is copied into the open project's first
            // source root. With no project open it waits for one (said once): a project closed behind Home is
            // still loaded, and the file used to be copied into it without a word about where it went.
            var importPackagePath by remember { mutableStateOf<String?>(null) }
            var waitingAnnounced by remember { mutableStateOf<Uri?>(null) }
            val open = projectOpen.value
            LaunchedEffect(backend, inbound.value, open) {
                val b = backend
                val uri = inbound.value
                if (b != null && uri != null) {
                    // Provider queries, the tree walk and the copy are all I/O, so none of them run on main.
                    val (name, type) = withContext(Dispatchers.IO) {
                        (fileOps.queryDisplayName(uri) ?: "") to runCatching { contentResolver.getType(uri) }.getOrNull()
                    }
                    val archive = name.endsWith(".zip", ignoreCase = true) ||
                        type in setOf("application/zip", "application/x-zip-compressed")
                    if (name.endsWith(".${CaprojFormat.EXTENSION}", ignoreCase = true) || archive) {
                        val path = withContext(Dispatchers.IO) { fileOps.copyInboundToCache(uri, name) }
                        if (path != null) importPackagePath = path
                        else Toast.makeText(this@MainActivity, "Couldn't open the project file", Toast.LENGTH_SHORT).show()
                    } else if (!open) {
                        if (waitingAnnounced != uri) {
                            waitingAnnounced = uri
                            val shown = name.ifBlank { "the file" }
                            Toast.makeText(this@MainActivity, "Open a project to add $shown to it", Toast.LENGTH_LONG).show()
                        }
                        return@LaunchedEffect
                    } else {
                        val projectName = b.project.name
                        val path = withContext(Dispatchers.IO) {
                            firstSourceRoot(b.files.fileTree())?.let { target -> fileOps.importUri(uri, target, b) }
                        }
                        Toast.makeText(
                            this@MainActivity,
                            if (path != null) "Imported ${File(path).name} into $projectName" else "Couldn't import file",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    waitingAnnounced = null
                    inbound.value = null
                }
            }

            val b = backend
            // On-device Compose preview: render @Preview composables through the interpreter. The backend instance
            // is stable across project switches (it swaps services internally), so one host suffices.
            val previewHost = remember(b) { (b as? IdeServicesBackend)?.let { AndroidComposePreviewHost(it, applicationContext) } }
            // The same previews rendered off screen, for the AI agent to look at a file the user has not opened.
            DisposableEffect(b, previewHost) {
                val registration = b?.let {
                    PreviewSnapshots.registerHeadless(OffscreenPreviewRenderer(it, previewHost, SurfaceComposer(applicationContext)))
                }
                onDispose { registration?.dispose() }
            }
            androidx.compose.foundation.layout.Box {
                if (b != null) StatusBand(inSandbox, b.agent) {
                    CodeAssistApp(
                        b,
                        fileActions = fileActions,
                        adHost = adHost,
                        composePreviewHost = previewHost,
                        importPackagePath = importPackagePath,
                        openStoreItemId = storeLink.value,
                        onStoreItemIdHandled = { storeLink.value = null },
                        openMatchInvite = matchInvite.value,
                        onMatchInviteHandled = { matchInvite.value = null },
                        openNotificationTarget = notificationTarget.value,
                        onNotificationTargetHandled = { notificationTarget.value = null },
                        onProjectOpenChange = { projectOpen.value = it },
                    )
                }
                // Over the app while it composes its first frames, then fades out (see LaunchSplash).
                if (!splashDone.value) {
                    LaunchSplash(
                        systemIcon = splashIcon.value,
                        ready = b != null,
                        error = error,
                        onFinished = {
                            splashDone.value = true
                            // Below API 31 the window background is the logo (the starting window's splash);
                            // left there it would be drawn under the app on every frame.
                            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(SplashBackground.toArgb()))
                        },
                    )
                }
            }
        }
    }

    /**
     * The system splash is up and our first frame is drawn under it. Read where its icon sits, let
     * [LaunchSplash] redraw the logo at exactly that spot, and only then take the system's view away, so the
     * logo never moves or blinks between the two. Without this listener the system removes its splash on our
     * first frame, wherever its icon was.
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.S)
    private fun handOverSplash(view: android.window.SplashScreenView) {
        view.iconView?.takeIf { it.width > 0 }?.let { icon ->
            val at = IntArray(2)
            icon.getLocationInWindow(at)
            val side = icon.width * icon.scaleX
            splashIcon.value = SplashIcon(at[0] + side / 2f, at[1] + icon.height * icon.scaleY / 2f, side)
        }
        // One frame for Compose to redraw at the new spot, one for that frame to reach the screen.
        val decor = window.decorView
        decor.postOnAnimation { decor.postOnAnimation { view.remove() } }
    }

    /**
     * An app shortcut pressed while nothing in the Compose content has focus. With a focused node the root
     * listener in [CodeAssistApp] already had it; this only sees a key the content left unconsumed.
     */
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        // Volume keys as cursor keys, when the editor has taken them (opt-in setting, keyboard up). Both the press
        // (and its auto-repeat) and the release are swallowed, so the volume panel never shows.
        val caret = dev.ide.ui.platform.VolumeKeyCaret.handler
        val dir = when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_VOLUME_UP -> -1
            android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> 1
            else -> 0
        }
        if (caret != null && dir != 0) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN) caret(dir)
            return true
        }
        return super.dispatchKeyEvent(event) || AppKeys.onKey(androidx.compose.ui.input.key.KeyEvent(event))
    }

    /** The app's shortcuts in Android's Keyboard Shortcuts list (Meta+/). */
    override fun onProvideKeyboardShortcuts(
        data: MutableList<android.view.KeyboardShortcutGroup>,
        menu: android.view.Menu?,
        deviceId: Int,
    ) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        data.addAll(AppKeyboardShortcuts.groups())
    }

    override fun onStart() {
        super.onStart()
        if (!inSandbox) ReturnReminders.used(this, entering = true, returnRemindersEnabled(), returnRemindersHoldout())
        if (!inSandbox) ChallengeReminders.used(this, challengeRemindersEnabled())
    }

    override fun onStop() {
        // Leaving is when a reminder is scheduled from: the app was in use until now.
        if (!inSandbox) ReturnReminders.used(this, entering = false, returnRemindersEnabled(), returnRemindersHoldout())
        if (!inSandbox) ChallengeReminders.used(this, challengeRemindersEnabled())
        super.onStop()
    }

    /** The switch in Settings, or null before the engine is up, when the last value read stands. */
    private fun returnRemindersEnabled(): Boolean? {
        val settings = session?.backend?.settings ?: return null
        return runCatching { settings.preference(ReturnReminders.ENABLED_PREF) != "false" }.getOrNull()
    }

    /** The daily-challenge switch in Settings, or null before the engine is up, when the last value read stands. */
    private fun challengeRemindersEnabled(): Boolean? {
        val settings = session?.backend?.settings ?: return null
        return runCatching { settings.preference(ChallengeReminders.ENABLED_PREF) != "false" }.getOrNull()
    }

    private fun returnRemindersHoldout(): Boolean? =
        runCatching { session?.backend?.settings?.preference(ReturnReminders.HOLDOUT_PREF)?.toBooleanStrictOrNull() }.getOrNull()

    /** Any touch or key reaching this window: lets an ad on screen tell a user from a phone left on the desk. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        UserPresence.touched()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (takeAuthRedirect(intent)) return
        if (takeStoreLink(intent)) return
        if (takeMatchLink(intent)) return
        if (takeAgentReturn(intent)) return
        if (takeNotificationTap(intent)) return
        extractStream(intent)?.let { inbound.value = it }
    }

    /**
     * Claim [intent] if it is a store link, and return whether it was claimed.
     *
     * The URI is cleared off the intent for the same reason the sign-in redirect is: this activity also
     * handles `file` and `content` VIEW intents, and a `codeassist://store/...` left sitting in
     * `getIntent()` would be read as a file to import on the next configuration change.
     */
    private fun takeStoreLink(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val url = intent.data?.toString()
        if (!dev.ide.store.StoreLink.isStoreLink(url)) return false
        // A bare `codeassist://store` names no item, which the app reads as "the Store tab".
        storeLink.value = dev.ide.store.StoreLink.itemId(url) ?: ""
        intent.data = null
        return true
    }

    /** Claim [intent] if it is a Preview Match invite link. A link with no code in it only brings the app forward. */
    private fun takeMatchLink(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val url = intent.data?.toString()
        if (!dev.ide.store.MatchLink.isMatchLink(url)) return false
        dev.ide.store.MatchLink.code(url)?.let { matchInvite.value = it }
        intent.data = null
        return true
    }

    /** Claim [intent] if a tray notification was tapped: its target is opened once the UI can act on it. */
    private fun takeNotificationTap(intent: Intent?): Boolean =
        NotificationTargets.take(intent) { target -> target?.let { notificationTarget.value = it } }

    /**
     * Claim [intent] if it is the "Back to CodeAssist" link from the OpenRouter sign-in page. Arriving here already
     * brought the app forward, which is all it is for; the URI is cleared so it is never read as a file to open.
     */
    private fun takeAgentReturn(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val data = intent.data ?: return false
        if (data.scheme != "codeassist" || data.host != "agent") return false
        intent.data = null
        return true
    }

    /**
     * Claim [intent] if it is a store sign-in redirect, and return whether it was claimed.
     *
     * The URI is cleared off the intent once claimed: the activity is also the handler for `file` and
     * `content` VIEW intents, and a stale `codeassist://auth-callback` sitting in `getIntent()` would be
     * read as a file to import on the next configuration change. The tokens are in the fragment, so the
     * link is also not something to keep around.
     */
    private fun takeAuthRedirect(intent: Intent?): Boolean {
        if (intent?.action != Intent.ACTION_VIEW) return false
        val url = intent.data?.toString()
        if (!dev.ide.store.StoreAuth.isAuthRedirect(url)) return false
        pendingAuthRedirect = url
        intent.data = null
        deliverAuthRedirect()
        return true
    }

    /**
     * Hand a held redirect to the engine.
     *
     * Through the store service rather than the account port directly, so the sign-in state has one owner:
     * the engine reports the outcome on its auth flow, which is what any screen is watching. Returns
     * immediately; the token exchange happens off this thread.
     */
    private fun deliverAuthRedirect() {
        val store = session?.backend?.store ?: return
        val url = pendingAuthRedirect ?: return
        pendingAuthRedirect = null
        store.completeSignIn(url)
    }

    override fun onDestroy() {
        super.onDestroy()
        // Close the *active* engine (a project switch may have swapped it), not just the initial one. Off main:
        // it flushes analytics over the network and closes the project's stores.
        val open = synchronized(sessionLock) {
            destroyed = true
            session.also { session = null }
        }
        frameMetrics?.close()
        frameMetrics = null
        open?.let(AndroidIde::closeInBackground)
    }

    private fun extractStream(intent: Intent?): Uri? = when (intent?.action) {
        Intent.ACTION_VIEW -> intent.data
        Intent.ACTION_SEND -> @Suppress("DEPRECATION") (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
        else -> null
    }
}
