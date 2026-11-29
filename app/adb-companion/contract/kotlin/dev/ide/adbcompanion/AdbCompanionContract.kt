package dev.ide.adbcompanion

/**
 * The constants that go with [IAdbCompanion], compiled into both CodeAssist and the companion from this one file.
 *
 * Why a separate app at all: an install over adb streams the APK into the package manager through a socket and
 * needs no install prompt, which is exactly the shape Google Play's Device and Network Abuse review refuses
 * (versionCode 141). The Play build of CodeAssist therefore holds no adb code and runs none; a user who wants
 * prompt-free installs gets this companion from GitHub, and CodeAssist only hands it an APK its own build made.
 */
object AdbCompanionContract {
    /** Raised whenever [IAdbCompanion] gains a method. CodeAssist uses a companion only at or above its own. */
    const val VERSION = 1

    /** The companion's application id. CodeAssist names it in `<queries>` and binds it explicitly. */
    const val PACKAGE = "com.tyron.code.adb"

    /** The action the companion's service answers. */
    const val ACTION_BIND = "dev.ide.adbcompanion.BIND"

    // status() keys
    /** Boolean: this phone has Wireless debugging (Android 11+). */
    const val STATUS_SUPPORTED = "supported"
    const val STATUS_PAIRED = "paired"
    /** String: a [dev.ide.core.WirelessAdbPort.Pairing] name. */
    const val STATUS_PAIRING = "pairing"
    /** Boolean: the companion may post notifications, which pairing needs (the code is typed into one). */
    const val STATUS_NOTIFICATIONS = "notifications"

    // startPairing() answers
    const val PAIRING_STARTED = 0
    const val PAIRING_NEEDS_NOTIFICATIONS = 1
    const val PAIRING_UNSUPPORTED = 2

    // IInstallCallback.done outcomes
    /** The package manager took it. */
    const val OUTCOME_INSTALLED = 0
    /** The package manager refused it for a reason the system installer would hit too: stop the Run. */
    const val OUTCOME_REJECTED = 1
    /** adb could not be reached or would not let us in: install with the system installer instead. */
    const val OUTCOME_UNAVAILABLE = 2
}
