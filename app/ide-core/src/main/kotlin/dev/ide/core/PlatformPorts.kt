package dev.ide.core

import dev.ide.analytics.AnalyticsService
import dev.ide.build.ProgramInterpreter
import dev.ide.core.applog.AppLogChannel
import dev.ide.lang.kotlin.compile.KotlinCompilerBackend
import dev.ide.lang.kotlin.compile.KotlinPluginLoader
import dev.ide.platform.ServiceKey
import dev.ide.preview.impl.CustomViewRuntime
import dev.ide.preview.impl.RealViewRuntime

/**
 * APPLICATION-scoped service keys for the desktop-vs-android platform ports (host capabilities the engine
 * needs but doesn't own). The host ([ProjectManager]) registers the launcher-supplied implementations on the
 * application service container, and the engine resolves them there instead of receiving them by constructor
 * injection — so a port is a container service like anything else, and (later) a plugin can resolve one too.
 *
 * A port is registered only when the launcher supplied it (on-device); on the desktop, or in a standalone
 * test with no host, it is absent, so `getServiceOrNull` returns null and the consumer falls back to its
 * in-process default. `getServiceOrNull` is therefore always the resolution call.
 *
 * Every launcher-supplied port is a fully-built object the host registers as-is; a port's own internal
 * settings-reading (e.g. `androidTools`'s forked R8/D8 shrinkers, or `realViewRuntime`'s separate-process
 * toggle, both read via an `AtomicReference` back to `ProjectManager`) is unaffected — only where the object
 * is *stored* moved. The remaining constructor params of [IdeServices] (`sharedCachesRoot`, `buildOnly`,
 * `env`) are configuration/identity, not host capabilities, so they stay. (The `IdeServicesBackend` layer's
 * analytics / build-runner / notifications ports are a separate concern and are not modelled here.)
 */
internal val PROGRAM_INTERPRETER = ServiceKey<ProgramInterpreter>("platform.programInterpreter")
internal val APK_INSTALLER = ServiceKey<ApkInstaller>("platform.apkInstaller")
internal val APP_LOG_CHANNEL = ServiceKey<AppLogChannel>("platform.appLogChannel")
internal val CUSTOM_VIEW_RUNTIME = ServiceKey<CustomViewRuntime>("platform.customViewRuntime")
internal val KOTLIN_PLUGIN_LOADER = ServiceKey<KotlinPluginLoader>("platform.kotlinPluginLoader")
internal val KOTLIN_COMPILER_BACKEND = ServiceKey<KotlinCompilerBackend>("platform.kotlinCompilerBackend")
internal val ANDROID_DEVICE_TOOLS = ServiceKey<AndroidDeviceTools>("platform.androidDeviceTools")
internal val REAL_VIEW_RUNTIME = ServiceKey<RealViewRuntime>("platform.realViewRuntime")

/** Opt-in usage analytics. Registered by the launcher (`:ide-android`) rather than [ProjectManager], because
 *  it is built from the baked-in transport config *after* the manager exists — hence public, unlike the ports
 *  above. Absent (desktop / tests) resolves to the no-op service. Resolved on `IdeServicesBackend`. */
val ANALYTICS_SERVICE = ServiceKey<AnalyticsService>("platform.analytics")

/** The remote Projects Store catalog. Registered by the launcher (`:ide-android`) from the baked-in
 *  Supabase config, for the same reason as [ANALYTICS_SERVICE]. Absent (desktop / tests) resolves to
 *  [dev.ide.store.StoreCatalogSource.Unconfigured], and the store falls back to the bundled catalog. */
val STORE_CATALOG_SOURCE = ServiceKey<dev.ide.store.StoreCatalogSource>("platform.storeCatalog")

/** The store's OAuth account service. Registered by the launcher, which is the only place that knows both
 *  the Supabase config and the redirect this host can actually receive: a deep link on Android, a loopback
 *  URL on desktop. Absent resolves to a service that reports sign-in unavailable, so browsing still works
 *  on a build with no auth configured. */
val STORE_ACCOUNT_SERVICE = ServiceKey<dev.ide.store.StoreAccountService>("platform.storeAccounts")

/** Submissions. Separate from [STORE_ACCOUNT_SERVICE] because submitting needs a signed-in session and
 *  browsing needs neither, so a host can wire the catalog without wiring publishing at all. */
val STORE_SUBMISSION_SERVICE = ServiceKey<dev.ide.store.StoreSubmissionService>("platform.storeSubmissions")

/** Ratings and reviews. Reads are anonymous; writes need the account service, so the launcher builds both. */
val STORE_REVIEW_SERVICE = ServiceKey<dev.ide.store.StoreReviewService>("platform.storeReviews")

/**
 * Shows the store backend which build this is, with a statement the app cannot write for itself (on Android,
 * Play Integrity). The backend serves every build of this open-source app and has no other way to tell an
 * official one from a modified one.
 *
 * [attest] is called when an account is adopted (a sign-in, or a stored session restored at launch) with that
 * account's id, because the statement is made for one account and cannot be reused for another. It must not
 * block: the host does the work on its own thread, and a failure is silent. Absent (desktop, tests, a build with
 * no cloud project configured) nothing is attested.
 */
fun interface BuildAttestor {
    fun attest(userId: String?)
}

val BUILD_ATTESTOR = ServiceKey<BuildAttestor>("platform.buildAttestor")

/** Moderation: the review queue and the decisions on it. Needs a signed-in session, and the database only
 *  answers an account listed in `store_admins`, so on almost every install this resolves to a service whose
 *  every surface is hidden. Absent (desktop / tests) is the same as not being a moderator. */
val STORE_MODERATION_SERVICE = ServiceKey<dev.ide.store.StoreModerationService>("platform.storeModeration")

/** Daily coding challenges. Registered by the launcher, which is the only place that knows both the
 *  Supabase config and where the judge is deployed. Absent (desktop / tests) resolves to a service that
 *  reports challenges unavailable, and the tab explains itself rather than failing. */
val DAILY_CHALLENGE_SERVICE = ServiceKey<dev.ide.store.DailyChallengeService>("platform.dailyChallenges")

/** The "Get plugins" page's list of downloadable plugins (the backend's `plugin_catalog`). Absent (tests,
 *  unconfigured builds) leaves the page saying the list is unavailable. */
val PLUGIN_DOWNLOAD_SERVICE = ServiceKey<dev.ide.store.PluginDownloadService>("platform.pluginDownloads")

/** What the host can tell about, and do with, an installed plugin app: its install facts, its system page,
 *  uninstalling it. Android only; absent elsewhere, where the detail page leaves those rows out. */
val PLUGIN_PACKAGES = ServiceKey<dev.ide.core.plugins.PluginPackages>("platform.pluginPackages")

/** Learn's online half: the published lesson catalog (later account progress and lesson discussions).
 *  Registered by the launcher. Absent (tests, unconfigured builds) leaves Learn on its bundled catalog. */
val LEARN_REMOTE_SERVICE = ServiceKey<dev.ide.store.LearnRemoteService>("platform.learnRemote")

/** CodeAssist Free AI: the points wallet and the proxy's address. Registered by the launcher next to the store
 *  account service, whose session it borrows. Absent resolves to a service that reports the tier unavailable,
 *  and the agent offers bring-your-own-key providers only. */
val AI_CREDITS_SERVICE = ServiceKey<dev.ide.store.AiCreditsService>("platform.aiCredits")

/**
 * A host that can raise an OS-level notification.
 *
 * Optional: the in-app notification center works without it, and on a host with no notification surface
 * (desktop today, tests) there is nothing to register. The center posts to it as well as to its own list,
 * so the host decides what deserves interrupting the user and what only belongs in the list.
 */
val NOTIFICATION_PRESENTER = ServiceKey<NotificationPresenter>("platform.notificationPresenter")

/** Implemented by the launcher; see [NOTIFICATION_PRESENTER]. */
interface NotificationPresenter {
    fun present(notification: dev.ide.ui.backend.UiNotification)
}

/**
 * A host that reminds someone who stopped using the app of what they left (see
 * [dev.ide.core.reengage.ReturnNudges]). It is told how each build ended, which is what the reminders are
 * decided from; the deciding and the showing happen in the launcher, when the engine may not be running.
 *
 * Optional: a host with no notifications (desktop, tests) registers none.
 */
val RETURN_NUDGE_HOST = ServiceKey<ReturnNudgeHost>("platform.returnNudges")

/** Implemented by the launcher; see [RETURN_NUDGE_HOST]. */
interface ReturnNudgeHost {
    /** A build or run of the project at [projectRoot] ended. A build the user stopped is not reported. */
    fun buildFinished(projectRoot: String, projectName: String, succeeded: Boolean)

    /** The project at [projectRoot] became the one that is open. */
    fun projectOpened(projectRoot: String, projectName: String) {}
}

/**
 * A host that reminds the user of the daily coding challenge: that today's problem is out, and that it closes
 * soon when a streak rides on it (see [dev.ide.core.reengage.ChallengeNudges]). Told what the user does with the
 * challenges; deciding and showing happen in the launcher, when the engine may not be running.
 *
 * Days are UTC epoch days, the challenge's calendar. Optional: a host with no notifications registers none.
 */
val CHALLENGE_REMINDER_HOST = ServiceKey<ChallengeReminderHost>("platform.challengeReminders")

/** Implemented by the launcher; see [CHALLENGE_REMINDER_HOST]. */
interface ChallengeReminderHost {
    /** The user opened the Challenges tab. */
    fun challengesOpened()

    /** The user opened the problem of [day], which starts its solve clock. */
    fun challengeStarted(day: Long)

    /** [day] is solved, as a read of it or an accepted submission said; [streak] counts it. */
    fun challengeSolved(day: Long, streak: Int)
}

/**
 * This device's own Wireless debugging as a way to install a Run (Android 11+), through the separate
 * CodeAssist Wireless Install app: it pairs with Wireless debugging once, then installs over adb, which needs no
 * install prompt and is the route Android's developer verification leaves open for developers. The IDE itself
 * holds no adb code (Google Play refused a build that did), so the Android launcher's port only talks to that
 * app, and answers [State.UNSUPPORTED] while it is not installed: the settings page is then not listed.
 * Absent on other hosts.
 *
 * Narrow on purpose. Anything in the application container is reachable from plugin code, so this only reports
 * state and starts or forgets pairing. The install itself stays inside the launcher's installer, behind its
 * check that the APK is one this IDE built.
 */
val WIRELESS_ADB = ServiceKey<WirelessAdbPort>("platform.wirelessAdb")

/** Implemented by the Android launcher; see [WIRELESS_ADB]. */
interface WirelessAdbPort {
    enum class State {
        /** Below Android 11: there is no Wireless debugging to pair with. */
        UNSUPPORTED,
        NOT_PAIRED,
        PAIRED,
    }

    fun state(): State

    /** Where the phone is on the way to pairing, which the step-by-step guide checks off live. */
    data class Readiness(
        val developerOptions: Boolean,
        val wifi: Boolean,
        /** Null when this app may not read the setting. */
        val wirelessDebugging: Boolean?,
        /** The app that posts the pairing notification may post it. */
        val notifications: Boolean,
        val pairing: Pairing,
        val paired: Boolean,
    )

    enum class Pairing {
        IDLE,
        /** The code notification is up; the user is fetching the code. */
        WAITING_FOR_CODE,
        PAIRING,
        /** The last code did not pair (wrong code, or the dialog was closed); the notification asks again. */
        FAILED,
    }

    /**
     * The system screens the guide sends the user to. [NOTIFICATIONS] is the notification settings of the app
     * that posts the pairing notification.
     */
    enum class SystemScreen { ABOUT_PHONE, WIFI, DEVELOPER_OPTIONS, NOTIFICATIONS }

    fun readiness(): Readiness

    fun openSystemScreen(screen: SystemScreen)

    /** Starts pairing (the host walks the user through it); returns one of the fixed lines for the settings page. */
    fun startPairing(): String

    /** Drops the pairing, so Runs go back to the system installer. Returns a fixed status line. */
    fun forget(): String
}

/**
 * A host that can restart the whole application.
 *
 * Plugins are loaded once per process, so a plugin the user installs, updates, uninstalls or toggles takes
 * effect by starting again (see [dev.ide.core.plugins.PluginChanges]). Optional: where no launcher registered
 * one (desktop, tests) the Plugins screen states the restart as something for the user to do, rather than
 * offering a button that cannot work.
 */
val APP_RESTARTER = ServiceKey<AppRestarter>("platform.appRestarter")

/**
 * A host that can run a second, throwaway copy of the IDE with a plugin under development loaded straight from
 * its build output: the plugin's "Run". On Android it is the same installed app in its own process, with its own
 * home (projects, preferences, caches), so the plugin can crash or freeze it without touching the IDE the
 * developer is working in, and nothing is installed or restarted to try a change. Absent (desktop, tests) means
 * a plugin project offers only "Install plugin".
 */
val PLUGIN_SANDBOX = ServiceKey<PluginSandbox>("platform.pluginSandbox")

/** Implemented by the launcher; see [PLUGIN_SANDBOX]. */
interface PluginSandbox {
    /**
     * Stop any sandbox already running and start a fresh one that loads the plugin in [apk], writing progress
     * to [log]. Returns false when it could not be started, having said why through [log].
     */
    fun launch(apk: java.nio.file.Path, log: (String) -> Unit): Boolean

    companion object {
        /**
         * Begins the [dev.ide.platform.log.LogRecord.source] of a record the sandbox's plugin logged, relayed into
         * the real IDE's log so its developer reads it where they work (`sandbox:<plugin id>`). The real IDE shows
         * those in its Logs viewer and nothing more: the sandbox already put up its own error dialog, and its
         * errors are not the real IDE's to report.
         */
        const val LOG_SOURCE_PREFIX = "sandbox:"

        /** True for a record relayed from the sandbox; see [LOG_SOURCE_PREFIX]. */
        fun isRelayed(record: dev.ide.platform.log.LogRecord): Boolean = record.source?.startsWith(LOG_SOURCE_PREFIX) == true
    }
}

/** Implemented by the launcher; see [APP_RESTARTER]. */
interface AppRestarter {
    /** Take the app down, every process of it, and bring its UI back up. Does not return on a host that
     *  really restarts, so the caller must have finished whatever has to survive (saving open files). */
    fun restart()

    /**
     * An installed plugin was loaded, reloaded or unloaded in the UI process while the app runs: bring the
     * app's other processes that load plugins for themselves up to date without restarting the UI. A host with
     * no such processes does nothing.
     */
    fun refreshPluginProcesses() {}
}
