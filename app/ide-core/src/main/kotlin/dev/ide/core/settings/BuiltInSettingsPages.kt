package dev.ide.core.settings

import dev.ide.platform.settings.SettingControl
import dev.ide.platform.settings.SettingsPage
import dev.ide.platform.settings.SettingsScope

/**
 * The built-in Settings pages, declared against the same [SettingsPage] SPI a plugin uses — so built-ins and
 * plugin pages render through one generic path. These are pure *declarations* (control lists); their effects
 * are applied centrally by the backend (it knows the built-in keys), so the hooks stay empty here. A plugin
 * page, by contrast, carries its own [SettingsPage.onChanged]/[SettingsPage.onAction] logic.
 *
 * Control keys are page-local; the host stores them under `settings.<pageId>.<key>` (app scope) — the exact
 * keys [SettingsStore] reads, so a generic write and the typed [IdeSettings] view stay in sync.
 */
object BuiltInSettingsPages {
    const val APPEARANCE = "appearance"
    const val EDITOR = "editor"
    const val COMPLETION = "completion"
    const val ANALYSIS = "analysis"
    const val BUILD = "build"
    /** App-scoped build-runtime page (distinct from the project-scoped [BUILD] page) — holds the
     *  separate-process toggle, which is app-global. See docs/build-process-isolation.md. */
    const val BUILD_RUNTIME = "buildRuntime"
    const val PRIVACY = "privacy"
    /** Project-scoped Compose Preview page — the interpreter sandbox toggles (see `PreviewSandboxPolicy`). */
    const val PREVIEW = "preview"

    /** Toggle key on the [APPEARANCE] page: resume into the last open project on a cold launch (default on).
     *  Read once at startup by the UI app state through [REOPEN_LAST_PROJECT_KEY]. */
    const val REOPEN_LAST_PROJECT = "reopenLastProject"

    /** The launcher icon (Appearance), offered only where an [AppIcons.host] can switch it. */
    const val APP_ICON = "appIcon"
    const val APP_ICON_KEY = "settings.$APPEARANCE.$APP_ICON"
    const val APP_ICON_DEFAULT = "default"
    const val APP_ICON_PUMPKIN = "pumpkin"
    const val APP_ICON_SNOWFLAKE = "snowflake"

    /** Full preference key of [REOPEN_LAST_PROJECT]. */
    const val REOPEN_LAST_PROJECT_KEY = "settings.$APPEARANCE.$REOPEN_LAST_PROJECT"

    /** Choice key on the [EDITOR] page: what closing a tab with unsaved edits does. Read by the UI app state
     *  (`IdeUiState.CLOSE_UNSAVED_PREF`, the same full key), and written by its dialog's "Don't ask again". */
    const val CLOSE_UNSAVED = "closeUnsaved"
    const val CLOSE_UNSAVED_KEY = "settings.$EDITOR.$CLOSE_UNSAVED"
    const val CLOSE_UNSAVED_ASK = "ask"
    const val CLOSE_UNSAVED_SAVE = "save"
    const val CLOSE_UNSAVED_DISCARD = "discard"

    /** Choice key on the [BUILD_RUNTIME] page: the "Low memory mode" override of the detected device tier
     *  (`auto` / `on` / `off`, see [dev.ide.platform.DeviceMemory]). Applied when a project opens. */
    const val LOW_MEMORY_MODE = "lowMemoryMode"

    /** Full preference key of [LOW_MEMORY_MODE]. */
    const val LOW_MEMORY_MODE_KEY = "settings.$BUILD_RUNTIME.$LOW_MEMORY_MODE"

    /** Toggle key on the [BUILD_RUNTIME] page: route builds/runs through the isolated `:build` process. */
    const val SEPARATE_PROCESS = "separateProcess"

    /** Toggle key on the [BUILD_RUNTIME] page: weave the IDE log bridge into DEBUG builds so a running app
     *  forwards its logs to the Logcat tab. Read per build (device only); default on. */
    const val INJECT_APP_LOG = "injectAppLog"

    /** Choice key on the [BUILD_RUNTIME] page: whether a debug build may download libraries already converted to
     *  dex from the public dex repository instead of dexing them on the device. [PREBUILT_AUTO] (default) always,
     *  [PREBUILT_WIFI] only on an unmetered connection, [PREBUILT_OFF] never. Read per build (device only). */
    const val PREBUILT_LIBRARIES = "prebuiltLibraries"
    const val PREBUILT_AUTO = "auto"
    const val PREBUILT_WIFI = "wifi"
    const val PREBUILT_OFF = "off"

    /** Action key on the [BUILD_RUNTIME] page (separate-process-capable hosts only): re-request the runtime
     *  notification permission the isolated build process needs. Handled UI-side (needs the platform permission
     *  launcher) — the SettingsScreen mirrors this key; there's no engine-side effect here. */
    const val BUILD_NOTIFICATIONS = "buildNotifications"

    /** IntSlider key on the [BUILD_RUNTIME] page: the heap (MB) the on-device R8 (release/minify) pass runs
     *  with in a forked VM — larger than the app's own heap cap. Read by `ForkedR8Shrinker` (:ide-android),
     *  which steps down + warns in the build log if the device can't grant it. Android-only effect. */
    const val R8_MAX_HEAP = "r8MaxHeapMb"
    const val R8_MAX_HEAP_DEFAULT = 1536

    /** Choice key on the [BUILD_RUNTIME] page: where the release/minify R8 pass runs. Read by
     *  `ForkedR8Shrinker`. [R8_MODE_FORKED] (the default) runs R8 in a separate VM with more memory than the
     *  app cap, falling back to in-process if the device can't; [R8_MODE_INPROCESS] always runs in-process. */
    const val R8_MODE = "r8Mode"
    const val R8_MODE_FORKED = "forked"
    const val R8_MODE_INPROCESS = "inprocess"
    const val R8_MODE_DEFAULT = R8_MODE_FORKED

    /** App preference (NOT a user control): the largest heap (MB) a forked VM grants R8 on this device,
     *  measured once per app version in the background (`0` = forking unavailable, absent = not yet measured).
     *  The host (:ide-android) writes it; the settings UI reads it for the slider's MAX and the shrinker for
     *  its default heap, so the user can only scale DOWN from the real device limit. */
    const val R8_CEILING_PREF = "r8.detectedCeilingMb"

    /** IntSlider key on [BUILD_RUNTIME]: input size (MB) at/above which an on-device debug-dex step (the
     *  dexBuilder archive, or one dex merge invocation) runs in a separate VM instead of the app heap. Read by
     *  `ForkedD8Dexer` (:ide-android), and only when R8 execution is Forked VM. Android-only. Lower = safer on
     *  small heaps but more VM spawns. */
    const val DEX_OFFHEAP_MB = "dexOffHeapMb"
    const val DEX_OFFHEAP_MB_DEFAULT = 8

    /** IntSlider key on [BUILD_RUNTIME]: the most classes merged into Dalvik bytecode in one batch on a large
     *  app (debug, native multidex). Read by `DexMergeTask` via the on-device `AndroidDeviceTools.mergeChunkProvider`.
     *  Smaller = lower peak memory + slightly larger APK; larger = tighter packing + more memory. Android-only. */
    const val DEX_MERGE_BATCH = "dexMergeBatch"
    const val DEX_MERGE_BATCH_DEFAULT = 6000

    /** IntSlider key on [BUILD_RUNTIME]: the most forked dexing VMs (the dex merge / off-heap archive) allowed
     *  to run at once. `0` = auto (sized from available device RAM ÷ the forked-VM heap). Read by `ForkedD8Dexer`
     *  (:ide-android), and only when R8 execution is Forked VM. Higher = faster merges on roomy devices but more
     *  RAM committed at once; `0`/lower is safer on tight devices. Android-only. */
    const val DEX_FORK_CONCURRENCY = "dexForkConcurrency"
    const val DEX_FORK_CONCURRENCY_DEFAULT = 0

    /** Choice key on [BUILD_RUNTIME]: where Kotlin compilation runs. Read by `ForkedKotlinCompiler`
     *  (:ide-android). [KOTLINC_MODE_FORKED] (the default) keeps a Kotlin compiler VM alive alongside the app,
     *  so a compile gets a heap above the app cap and its working set stays off the editor's heap;
     *  [KOTLINC_MODE_INPROCESS] compiles inside the app process. The forked path falls back to in-process on
     *  any failure, so this is a preference, not a requirement. Android-only. */
    const val KOTLINC_MODE = "kotlincMode"
    const val KOTLINC_MODE_FORKED = "forked"
    const val KOTLINC_MODE_INPROCESS = "inprocess"
    const val KOTLINC_MODE_DEFAULT = KOTLINC_MODE_FORKED

    /** IntSlider key on [BUILD_RUNTIME]: the heap (MB) the Kotlin compiler VM runs with. The device may grant
     *  less, in which case the VM starts at the largest heap it can back. Android-only. */
    const val KOTLINC_MAX_HEAP = "kotlincMaxHeapMb"
    const val KOTLINC_MAX_HEAP_DEFAULT = 1536

    /** IntSlider key on [BUILD_RUNTIME]: how many Kotlin compiler VMs may run at once. Each one is RESIDENT
     *  for the session, so a second is another large working set held against the device; raise it only for a
     *  multi-module project whose modules compile in parallel. Android-only. */
    const val KOTLINC_WORKERS = "kotlincWorkers"
    const val KOTLINC_WORKERS_DEFAULT = 1

    /** Toggle key on the [ANALYSIS] page: write per-pass / per-stage editor timings to the log (diagnostic).
     *  Applied by the backend — it flips the shared `PerfTrace` flag. */
    const val PERF_LOGGING = "perfLogging"

    /** Toggle keys on the [PREVIEW] page — `sandbox` + a capitalized `SandboxCategory.id`. Read by
     *  `ComposePreviewService.sandboxCategories()` per preview open; all default ON (restricted). */
    const val SANDBOX_FILE_IO = "sandboxFileIo"
    const val SANDBOX_NETWORK = "sandboxNetwork"
    const val SANDBOX_ANDROID = "sandboxAndroidSystem"
    const val SANDBOX_PROCESS = "sandboxProcessControl"

    /** Render the Compose `@Preview` in the `:preview` OS process (docs/compose-preview-isolation.md). Default
     *  ON: a runaway recomposition or crash then pegs only `:preview`, not the IDE. The isolated path now sizes
     *  wrap-to-content previews to match the in-process host; `@PreviewParameter` / locale previews still fall
     *  back in-process (not covered yet), as does any remote failure. Read by `ComposePreviewService.previewIsolated()`. */
    const val PREVIEW_ISOLATE = "previewIsolate"

    /** Toggle key on the [PREVIEW] page: inflate an edited XML layout from its text in the real-view preview
     *  (ART hooks in `:preview`, `dev.ide.preview.realview.hook`), skipping aapt2 when nothing else changed.
     *  Default ON; anything it cannot serve falls back to the relink. Read by `IdeServices.realViewPreview`. */
    const val LAYOUT_RAW_INFLATION = "layoutRawInflation"

    // Keys the backend special-cases (routed to a non-generic-store effect).
    const val CONFLICT_POLICY = "conflictPolicy"
    const val ANALYTICS = "analytics"

    /** Toggle key on the [PRIVACY] page: whether the app may remind someone who stopped using it of a project
     *  they left (default on). Read by the launcher that shows them (`ReturnReminders`, :ide-android). */
    const val RETURN_REMINDERS = "returnReminders"

    /** Toggle key on the [PRIVACY] page: the daily-challenge notifications (default on). Read by the launcher
     *  that shows them (`ChallengeReminders`, :ide-android). */
    const val CHALLENGE_REMINDERS = "challengeReminders"
    const val CLEAR_CACHES = "clearCaches"
    const val VIEW_LOGS = "viewLogs"
    const val BACKUP = "backup"

    /** App-scoped page for installing Runs over this device's own Wireless debugging; listed only where the host
     *  registered a [dev.ide.core.WirelessAdbPort] that is not UNSUPPORTED (Android 11+, with the CodeAssist
     *  Wireless Install app on the phone). */
    const val WIRELESS_ADB = "wirelessAdb"
    const val WIRELESS_ADB_PAIR = "pair"
    const val WIRELESS_ADB_FORGET = "forget"

    // Action keys the step-by-step pairing guide (the UI's WirelessAdbGuide) sends; never shown as buttons.
    /** Answers [encodeWirelessAdbStatus] of the phone's readiness. */
    const val WIRELESS_ADB_STATUS = "status"
    const val WIRELESS_ADB_OPEN_ABOUT_PHONE = "openAboutPhone"
    const val WIRELESS_ADB_OPEN_WIFI = "openWifi"
    const val WIRELESS_ADB_OPEN_DEVELOPER_OPTIONS = "openDeveloperOptions"
    /** The notification settings of CodeAssist Wireless Install, which posts the pairing notification. */
    const val WIRELESS_ADB_OPEN_NOTIFICATIONS = "openNotifications"

    /** `dev=1;wifi=1;wd=1;notif=1;pairing=IDLE;paired=0` (`wd=?` when unreadable): data for the guide, not text. */
    fun encodeWirelessAdbStatus(r: dev.ide.core.WirelessAdbPort.Readiness): String {
        fun b(v: Boolean) = if (v) "1" else "0"
        return "dev=${b(r.developerOptions)};wifi=${b(r.wifi)};wd=${r.wirelessDebugging?.let(::b) ?: "?"};" +
            "notif=${b(r.notifications)};pairing=${r.pairing.name};paired=${b(r.paired)}"
    }

    // The fixed status lines a [dev.ide.core.WirelessAdbPort] answers with, here so they are translated like
    // the rest of the page.
    const val WIRELESS_ADB_PAIRING_STARTED = "In Developer options, open Wireless debugging and tap Pair device with " +
        "pairing code. Then type the six-digit code into the CodeAssist notification."
    const val WIRELESS_ADB_NEEDS_NOTIFICATIONS = "Allow notifications for CodeAssist Wireless Install first: the pairing code is typed into one."
    const val WIRELESS_ADB_UNSUPPORTED = "Wireless debugging needs Android 11 or later."
    const val WIRELESS_ADB_FORGOTTEN = "Pairing forgotten. Runs use the system installer again."

    /** All status lines above, for the translation coverage test. */
    val WIRELESS_ADB_STATUS_LINES = listOf(
        WIRELESS_ADB_PAIRING_STARTED, WIRELESS_ADB_NEEDS_NOTIFICATIONS, WIRELESS_ADB_UNSUPPORTED, WIRELESS_ADB_FORGOTTEN,
    )

    /** The conflict-policy choice values (mirror `dev.ide.deps.ConflictPolicy`). */
    const val CONFLICT_NEWEST = "newest"
    const val CONFLICT_PINNED = "pinned"
    const val CONFLICT_FAIL = "failOnConflict"

    private val d = IdeSettings()

    /** All built-in pages in display order. [analyticsAvailable] gates the analytics toggle on the Privacy page,
     *  and [returnReminders] the reminders switch there (only a host that can show them lists it).
     *  Code Style is not here: it has its own dedicated screen (the formatting profiles are per-language). */
    fun all(
        analyticsAvailable: Boolean,
        returnReminders: Boolean = false,
        wirelessAdb: dev.ide.core.WirelessAdbPort? = null,
    ): List<SettingsPage> = listOfNotNull(
        appearance, editor, completion, analysis, preview, build, buildRuntime,
        wirelessAdb?.takeIf { it.state() != dev.ide.core.WirelessAdbPort.State.UNSUPPORTED }?.let(::wirelessAdbPage),
        privacy(analyticsAvailable, returnReminders),
    )

    /** The Wireless debugging page's controls for [paired], in both states (the coverage test lists both). */
    fun wirelessAdbControls(paired: Boolean): List<SettingControl> = if (paired) listOf(
        SettingControl.Action(
            WIRELESS_ADB_PAIR, "Paired with Wireless debugging",
            "Runs install over this phone's Wireless debugging while it is on. When it is off, or the pairing " +
                "has expired, they use the system installer.",
            buttonLabel = "Pair again",
        ),
        SettingControl.Action(
            WIRELESS_ADB_FORGET, "Forget pairing", "Stop installing over Wireless debugging.",
            buttonLabel = "Forget", destructive = true,
        ),
    ) else listOf(
        SettingControl.Action(
            WIRELESS_ADB_PAIR, "Install over Wireless debugging",
            "Pair once with this phone's Wireless debugging and each Run installs your app over it, the way " +
                "Android Studio does: no install prompt, and it keeps working where Android allows only verified " +
                "developers' apps. Needs Wi-Fi.",
            buttonLabel = "Pair",
        ),
    )

    private fun wirelessAdbPage(port: dev.ide.core.WirelessAdbPort) = page(WIRELESS_ADB, "Wireless debugging", "android", 46) {
        wirelessAdbControls(port.state() == dev.ide.core.WirelessAdbPort.State.PAIRED)
    }

    private val appearance = page(APPEARANCE, "Appearance", "moon", 0) {
        listOfNotNull(
            SettingControl.Choice(
                "themeMode", "Theme", "Use a fixed theme or follow the operating system",
                default = d.themeMode,
                options = listOf(
                    SettingControl.Choice.Option(IdeSettings.THEME_LIGHT, "Light"),
                    SettingControl.Choice.Option(IdeSettings.THEME_DARK, "Dark"),
                    SettingControl.Choice.Option(IdeSettings.THEME_SYSTEM, "System"),
                ),
            ),
            SettingControl.Choice(
                "language", "Language", "The language of the interface. System default follows the device",
                default = d.language,
                options = listOf(SettingControl.Choice.Option(IdeSettings.LANGUAGE_SYSTEM, "System default")) +
                    IdeSettings.LANGUAGES.map { (tag, name) -> SettingControl.Choice.Option(tag, name) },
            ),
            SettingControl.Choice(
                "accent", "Accent", "The interface highlight color the whole expressive theme is generated from",
                default = d.accent,
                options = listOf(
                    SettingControl.Choice.Option(IdeSettings.ACCENT_DYNAMIC, "Dynamic"),
                    SettingControl.Choice.Option(IdeSettings.ACCENT_LIME, "Lime"),
                    SettingControl.Choice.Option(IdeSettings.ACCENT_VIOLET, "Violet"),
                    SettingControl.Choice.Option(IdeSettings.ACCENT_TEAL, "Teal"),
                    SettingControl.Choice.Option(IdeSettings.ACCENT_ORANGE, "Orange (Legacy)"),
                    SettingControl.Choice.Option(IdeSettings.ACCENT_PUMPKIN, "Pumpkin"),
                    SettingControl.Choice.Option(IdeSettings.ACCENT_AURORA, "Aurora"),
                    SettingControl.Choice.Option(IdeSettings.ACCENT_CUSTOM, "Custom"),
                    // App themes plugins ship, after the IDE's own. Read per call, so a plugin's appear once its
                    // UI has loaded, and go when it is turned off.
                ) + dev.ide.ui.theme.colors.ContributedAppThemes.all.map {
                    SettingControl.Choice.Option(IdeSettings.ACCENT_THEME_PREFIX + it.id, it.name)
                },
            ),
            SettingControl.Color(
                "accentColor", "Custom color", "Pick any color; the full Material You theme regenerates from it",
                default = d.accentColor,
            ),
            // Read per call, so it appears once the host has installed its switcher.
            AppIcons.host?.let { host ->
                SettingControl.Choice(
                    APP_ICON, "App icon",
                    "The icon your launcher shows. Some launchers take a few seconds to update, and may remove a home screen shortcut to the old icon",
                    default = host.current(),
                    options = listOf(
                        SettingControl.Choice.Option(APP_ICON_DEFAULT, "Default"),
                        SettingControl.Choice.Option(APP_ICON_PUMPKIN, "Pumpkin"),
                        SettingControl.Choice.Option(APP_ICON_SNOWFLAKE, "Snowflake"),
                    ),
                )
            },
            SettingControl.Toggle(
                "toolWindowActions", "Always show tool window actions",
                "Keep the buttons in tool window headers visible. Off shows them only while the pointer is over a tool window or it is the one you're working in (mouse and trackpad only)",
                default = d.alwaysShowToolWindowActions,
            ),
            SettingControl.Toggle(
                "rightToolWindowBar", "Right tool window bar",
                "Show the tool window icons along the right edge on wide screens. Off moves the AI chat's button into the top bar",
                default = d.rightToolWindowBar,
            ),
            SettingControl.Toggle(
                "runFullScreen", "Full-screen Run output",
                "Open a running program's output full screen, as on a phone in portrait. Off docks it beside the editor on wide screens and phones in landscape",
                default = d.runFullScreen,
            ),
            SettingControl.Toggle(
                "seasonal", "Seasonal touches",
                "Small decorations around holidays, like bats after a successful build at Halloween or snow in winter. Your theme and editor only change if you choose to dress up",
                default = d.seasonalTouches,
            ),
            SettingControl.Toggle(
                REOPEN_LAST_PROJECT, "Reopen last project on launch",
                "Open the project you were working on when the app starts. Off starts on the project list instead",
                default = true, group = "Startup",
            ),
        )
    }

    private val editor = page(EDITOR, "Editor", "code", 10) {
        listOf(
            SettingControl.IntSlider("fontScale", "Font size", default = (d.editorFontScale * 100).toInt(), min = 70, max = 200, step = 5, unit = "%"),
            SettingControl.Choice(
                "codeFont", "Code font",
                default = d.codeFont,
                options = listOf(
                    SettingControl.Choice.Option(IdeSettings.CODE_FONT_JETBRAINS, "JetBrains Mono"),
                    SettingControl.Choice.Option(IdeSettings.CODE_FONT_MONOSPACE, "System monospace"),
                ),
            ),
            SettingControl.Choice(
                "caretStyle", "Caret style", "How the text cursor is drawn",
                default = d.caretStyle,
                options = listOf(
                    SettingControl.Choice.Option(IdeSettings.CARET_LINE, "Line"),
                    SettingControl.Choice.Option(IdeSettings.CARET_BLOCK, "Block"),
                    SettingControl.Choice.Option(IdeSettings.CARET_UNDERLINE, "Underline"),
                    SettingControl.Choice.Option(IdeSettings.CARET_CANDLE, "Candle"),
                ),
            ),
            SettingControl.Toggle("fontLigatures", "Font ligatures", "Render programming ligatures (-> != >= …) when the code font has them", default = d.fontLigatures),
            SettingControl.Toggle("inlayHints", "Inlay hints", "Inferred types and parameter-name hints, shown inline", default = d.inlayHints),
            SettingControl.Toggle("semanticHighlighting", "Semantic highlighting", "Type-aware coloring layered over the lexer", default = d.semanticHighlighting),
            SettingControl.Toggle("codeFolding", "Code folding", "Fold imports, bodies, and block comments", default = d.codeFolding),
            SettingControl.Toggle("wordWrap", "Word wrap", "Soft-wrap long lines at the viewport edge instead of scrolling horizontally", default = d.wordWrap),
            SettingControl.Toggle("wrapIndent", "Indent wrapped lines", "Align a wrapped line's continuation rows to its indentation (when word wrap is on)", default = d.wrapIndent),
            SettingControl.Toggle("horizontalScrollbar", "Horizontal scrollbar", "Show a draggable bar along the bottom edge while a line runs past the view (word wrap leaves nothing to scroll)", default = d.horizontalScrollbar),
            SettingControl.Toggle("scrollGutter", "Scroll line numbers with the code", "Let the line number bar slide off screen when you scroll sideways, instead of staying pinned at the left edge", default = d.scrollGutter),
            SettingControl.Toggle("inlineBlame", "Who changed this line", "In a Git project, show who last changed the caret's line, when, and why, faded after its end", default = d.inlineBlame),
            SettingControl.Choice(
                CLOSE_UNSAVED, "Closing a tab with unsaved changes", "Ask first, or always save or discard the changes without asking",
                default = CLOSE_UNSAVED_ASK,
                options = listOf(
                    SettingControl.Choice.Option(CLOSE_UNSAVED_ASK, "Ask"),
                    SettingControl.Choice.Option(CLOSE_UNSAVED_SAVE, "Save"),
                    SettingControl.Choice.Option(CLOSE_UNSAVED_DISCARD, "Don't save"),
                ),
                group = "Tabs",
            ),
            SettingControl.Toggle("twoAxisScroll", "Two-axis scrolling", "Drag in any direction to scroll both axes at once (touch)", default = d.twoAxisScroll, group = "Gestures"),
            SettingControl.Toggle("pinchZoom", "Pinch to zoom", "Pinch with two fingers to change the code font size", default = d.pinchZoom, group = "Gestures"),
            SettingControl.Toggle("volumeKeysMoveCaret", "Volume keys move the cursor", "While typing on a phone, volume up moves the cursor left and volume down moves it right, instead of changing the volume", default = d.volumeKeysMoveCaret, group = "Gestures"),
            SettingControl.Toggle("softKeyboardSuggestions", "Keyboard suggestions", "Let the soft keyboard autocorrect, suggest, and auto-space (a normal keyboard). Turn off for raw code input, so a typed '.' doesn't get an auto-inserted space, at the cost of the suggestion strip.", default = d.softKeyboardSuggestions, group = "Keyboard"),
            SettingControl.Toggle("symbolBar", "Symbol bar above the keyboard", "Show a row of coding symbols on top of the soft keyboard while typing, on phones, foldables and tablets alike", default = d.symbolBar),
        )
    }

    private val completion = page(COMPLETION, "Code Completion", "sparkle", 20) {
        listOf(
            SettingControl.Toggle("autoPopup", "Auto-show suggestions", "Pop the list up while typing (off = Ctrl-Space only)", default = d.completionAutoPopup),
            SettingControl.Toggle("postfixTemplates", "Postfix templates", "Offer .val / .if / .notnull / … completions", default = d.postfixTemplates),
            SettingControl.Toggle("wordCompletion", "Word completion", "Offer words already in the file as a fallback", default = d.wordCompletion),
            SettingControl.IntSlider("delayMs", "Auto-popup delay", "How long after a keystroke the list appears", default = d.completionDelayMs, min = IdeSettings.MIN_COMPLETION_DELAY_MS, max = IdeSettings.MAX_COMPLETION_DELAY_MS, step = 10, unit = "ms", advanced = true),
            SettingControl.IntSlider("maxItems", "Maximum suggestions", default = d.completionMaxItems, min = IdeSettings.MIN_COMPLETION_MAX_ITEMS, max = IdeSettings.MAX_COMPLETION_MAX_ITEMS, step = 10, advanced = true),
        )
    }

    private val analysis = page(ANALYSIS, "Analysis & Inspections", "lightbulb", 30) {
        listOf(
            SettingControl.Toggle("onTheFly", "Analyze on the fly", "Show diagnostics as you type (off = on build only)", default = d.analyzeOnTheFly),
            SettingControl.IntSlider("reparseDelayMs", "Reparse delay", "Quiet period after a keystroke before re-analysis", default = d.reparseDelayMs, min = IdeSettings.MIN_REPARSE_DELAY_MS, max = IdeSettings.MAX_REPARSE_DELAY_MS, step = 50, unit = "ms", advanced = true),
            SettingControl.Toggle(PERF_LOGGING, "Log analysis timings", "Diagnostic: write per-pass (semantic / diagnostics / folds / inlay / previews) and per-stage timings to the log so you can find what makes a file slow. Read them in Privacy → View logs. Off by default.", default = d.analysisPerfLogging, advanced = true),
        )
    }

    // Per-project: whether preview code may escape the sandbox is a property of the project you're editing
    // (your own app vs. an untrusted sample), not of the device. Applies to previews opened after a change.
    private val preview = page(PREVIEW, "Preview", "image", 35, scope = SettingsScope.PROJECT) {
        listOf(
            SettingControl.Toggle(
                SANDBOX_FILE_IO, "Block file access",
                "Stop previewed code from reading or writing files (java.io / java.nio / kotlin.io). Blocked calls return null and are listed on the preview's problem chip. Applies to newly opened previews.",
                default = true, group = "Preview sandbox",
            ),
            SettingControl.Toggle(
                SANDBOX_NETWORK, "Block network access",
                "Stop previewed code from opening sockets or HTTP connections (java.net, OkHttp, Ktor).",
                default = true, group = "Preview sandbox",
            ),
            SettingControl.Toggle(
                SANDBOX_ANDROID, "Block Android system calls",
                "Stop previewed code from launching activities/services, sending broadcasts, using system services, ContentResolver, or SharedPreferences. Resource and density reads stay available.",
                default = true, group = "Preview sandbox",
            ),
            SettingControl.Toggle(
                SANDBOX_PROCESS, "Block process & reflection",
                "Stop previewed code from exec'ing processes, calling System.exit, loading native libraries, or invoking members reflectively.",
                default = true, group = "Preview sandbox",
            ),
            SettingControl.Toggle(
                PREVIEW_ISOLATE, "Render in a separate process",
                "Render the @Preview in the :preview OS process instead of the IDE, so a runaway recomposition or crash can't take down the IDE. Falls back to the in-process renderer for @PreviewParameter / locale previews and on any remote failure. Turn off to always render in-process (more interactive, but a preview crash can affect the IDE).",
                default = true, group = "Preview process",
            ),
            SettingControl.Toggle(
                LAYOUT_RAW_INFLATION, "Skip aapt2 for layout-only edits",
                "Render an edited XML layout straight from its text instead of recompiling the project's resources first, so the preview follows typing faster. Anything it can't render that way (a new id, a changed values file, a resource it can't find) is relinked as before.",
                default = true, group = "Layout preview",
            ),
        )
    }

    private val build = page(BUILD, "Build & Dependencies", "hammer", 40, scope = SettingsScope.PROJECT) {
        listOf(
            SettingControl.Choice(
                CONFLICT_POLICY, "Dependency conflicts", "Which version wins when two are requested in the graph",
                default = CONFLICT_NEWEST,
                options = listOf(
                    SettingControl.Choice.Option(CONFLICT_NEWEST, "Newest"),
                    SettingControl.Choice.Option(CONFLICT_PINNED, "Direct wins"),
                    SettingControl.Choice.Option(CONFLICT_FAIL, "Fail on conflict"),
                ),
            ),
        )
    }

    // App-global (not per-project): running the build in its own process is about this device's memory
    // headroom + your robustness preference, the same for every project. Default ON. The effect is applied
    // by the backend (it reads `settings.buildRuntime.separateProcess`); see docs/build-process-isolation.md.
    private val buildRuntime = page(BUILD_RUNTIME, "Build Runtime", "hammer", 45) {
        listOf(
            SettingControl.Choice(
                LOW_MEMORY_MODE, "Low memory mode",
                "Use smaller caches, skip background warm-ups, and free memory whenever the IDE leaves the screen, so the system is less likely to close it. Auto turns this on for devices with little memory. Takes effect the next time you open a project.",
                default = dev.ide.platform.DeviceMemory.MODE_AUTO,
                options = listOf(
                    SettingControl.Choice.Option(dev.ide.platform.DeviceMemory.MODE_AUTO, "Auto"),
                    SettingControl.Choice.Option(dev.ide.platform.DeviceMemory.MODE_ON, "On"),
                    SettingControl.Choice.Option(dev.ide.platform.DeviceMemory.MODE_OFF, "Off"),
                ),
            ),
            SettingControl.Toggle(
                SEPARATE_PROCESS, "Build in a separate process",
                "Run builds and your program in an isolated process so an out-of-memory crash can't take down the IDE. Off = build in-process (uses less memory, no isolation). Takes effect the next time you open a project.",
                default = true,
            ),
            SettingControl.Choice(
                PREBUILT_LIBRARIES, "Download prebuilt libraries",
                "Download libraries that are already converted for Android and indexed for the editor, instead of doing both on this device. A new project builds several times faster and its code completion is ready sooner. Wi-Fi only does that work on this device while you're on mobile data. Applies on the next build.",
                default = PREBUILT_AUTO,
                options = listOf(
                    SettingControl.Choice.Option(PREBUILT_AUTO, "Automatically"),
                    SettingControl.Choice.Option(PREBUILT_WIFI, "Wi-Fi only"),
                    SettingControl.Choice.Option(PREBUILT_OFF, "Off"),
                ),
            ),
            SettingControl.Toggle(
                INJECT_APP_LOG, "Forward app logs",
                "On a debug build, inject a small log bridge into your app so its logs (logcat, println, crashes) stream to the Logcat tab. Debug builds only — release builds are never modified. Applies on the next build.",
                default = true,
            ),
            // The Build Runtime page's R8 controls are rendered dynamically by SettingsBackend (the slider's
            // max is this device's measured forked-VM limit, and it's hidden in In-process mode), so these
            // static descriptors only supply keys / scope / defaults — their descriptions aren't shown.
            SettingControl.Choice(
                R8_MODE, "R8 execution", null,
                default = R8_MODE_DEFAULT,
                options = listOf(
                    SettingControl.Choice.Option(R8_MODE_FORKED, "Forked VM"),
                    SettingControl.Choice.Option(R8_MODE_INPROCESS, "In-process"),
                ),
            ),
            SettingControl.IntSlider(
                R8_MAX_HEAP, "R8 forked-VM heap", null,
                default = R8_MAX_HEAP_DEFAULT, min = 768, max = 4096, step = 128, unit = "MB",
            ),
            // Rendered dynamically by SettingsBackend (rich descriptions); these descriptors only carry the
            // key / default / scope for the write path. Debug-build dexing memory knobs (R8 above = release).
            SettingControl.IntSlider(
                DEX_OFFHEAP_MB, "Off-heap dexing threshold", null,
                default = DEX_OFFHEAP_MB_DEFAULT, min = 2, max = 64, step = 2, unit = "MB", advanced = true,
            ),
            SettingControl.IntSlider(
                DEX_MERGE_BATCH, "Dex merge batch size", null,
                default = DEX_MERGE_BATCH_DEFAULT, min = 1000, max = 20000, step = 1000, advanced = true,
            ),
            SettingControl.IntSlider(
                DEX_FORK_CONCURRENCY, "Max concurrent dex forks", null,
                default = DEX_FORK_CONCURRENCY_DEFAULT, min = 0, max = 4, step = 1, advanced = true,
            ),
            SettingControl.Choice(
                KOTLINC_MODE, "Kotlin compiler execution",
                "Keep a Kotlin compiler VM running alongside the IDE so compiles get more memory than the app is allowed and don't compete with the editor. Off = compile inside the IDE process. Applies on the next build.",
                default = KOTLINC_MODE_DEFAULT,
                options = listOf(
                    SettingControl.Choice.Option(KOTLINC_MODE_FORKED, "Compiler VM"),
                    SettingControl.Choice.Option(KOTLINC_MODE_INPROCESS, "In-process"),
                ),
            ),
            SettingControl.IntSlider(
                KOTLINC_MAX_HEAP, "Kotlin compiler VM heap",
                "Memory the Kotlin compiler VM may use. The device may grant less, in which case the largest heap it can back is used.",
                default = KOTLINC_MAX_HEAP_DEFAULT, min = 768, max = 4096, step = 128, unit = "MB",
            ),
            SettingControl.IntSlider(
                KOTLINC_WORKERS, "Kotlin compiler VMs",
                "How many Kotlin compiler VMs run at once. Each stays resident for the session, so raise this only for a project whose modules compile in parallel.",
                default = KOTLINC_WORKERS_DEFAULT, min = 1, max = 3, step = 1, advanced = true,
            ),
        )
    }

    private fun privacy(analyticsAvailable: Boolean, returnReminders: Boolean) = page(PRIVACY, "Privacy & Data", "info", 50) {
        buildList {
            if (returnReminders) {
                add(SettingControl.Toggle(RETURN_REMINDERS, "Reminders", "An occasional notification about a project you left unfinished. At most one a week.", default = true, group = "Privacy"))
                add(SettingControl.Toggle(CHALLENGE_REMINDERS, "Daily challenge reminders", "When today's challenge is out, if you've played lately, and a few hours before it closes if your streak is on the line. Never at night.", default = true, group = "Privacy"))
            }
            if (analyticsAvailable) {
                add(SettingControl.Toggle(ANALYTICS, "Share performance analytics", "Anonymous performance metrics only — never your code or file names", default = false, group = "Privacy"))
            }
            add(SettingControl.Action(CLEAR_CACHES, "Clear caches", "Free regenerable dependency / language / preview caches (never source)", buttonLabel = "Clear", group = "Storage"))
            add(SettingControl.Action(VIEW_LOGS, "View logs", "Recent editor, analysis, and build activity", buttonLabel = "Open", group = "Storage"))
            add(SettingControl.Action(BACKUP, "Back up projects", "Export every project to a single zip", buttonLabel = "Back up", group = "Storage"))
        }
    }

    /** Small builder for an anonymous built-in [SettingsPage] (empty hooks; effects are applied by the backend). */
    private fun page(
        id: String, title: String, iconId: String, order: Int,
        scope: SettingsScope = SettingsScope.APPLICATION,
        controlsProvider: () -> List<SettingControl>,
    ): SettingsPage = object : SettingsPage {
        override val id = id
        override val title = title
        override val iconId = iconId
        override val scope = scope
        override val order = order
        override fun controls() = controlsProvider()
    }

    /** Whether [page] is the built-in Analysis page that wants the inspection list appended. */
    fun isInspectionsPage(page: SettingsPage): Boolean = page.id == ANALYSIS
}
