package dev.ide.android.support

/**
 * What to tell the user when the phone refuses to install the app they just built.
 *
 * The system's own message is a constant name and a sentence written for a log
 * (`INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package … signatures do not match newer version; ignoring!`).
 * The cases here are the ones with a cause the user can act on, and the first is the one that matters: a
 * refused update leaves the OLD copy installed, so the phone keeps showing the app as it was (the template's
 * Hello World, typically) and the build looks as if it ignored every edit.
 *
 * Statuses are `PackageInstaller.STATUS_*` values, taken as ints so this stays free of the Android SDK.
 */
object InstallFailures {
    const val STATUS_FAILURE_ABORTED = 3
    const val STATUS_FAILURE_STORAGE = 6

    /**
     * The console text for a failed install of [packageName]: one or more lines, the first the headline.
     * [uninstallOffered] says the host is about to open the system's uninstall prompt for a copy signed with
     * another key, so the text points at that prompt instead of sending the user to Settings.
     */
    fun explain(status: Int, message: String?, packageName: String, uninstallOffered: Boolean = false): String {
        val detail = message.orEmpty()
        return when {
            status == STATUS_FAILURE_ABORTED -> "Install cancelled."
            isSignatureMismatch(detail) ->
                "Install failed: $packageName is already on this phone, signed with a different key, so Android will not replace it.\n" +
                    "The app on the phone is still the old copy, without your changes.\n" +
                    (if (uninstallOffered) "Confirm the uninstall prompt for $packageName, then Run again. Its saved data is removed with it.\n"
                    else "Uninstall $packageName (Settings → Apps), then Run again. Its saved data is removed with it.\n") +
                    "This happens after CodeAssist was reinstalled or its data cleared, or when that copy was built on another device or with another keystore."
            "INSTALL_FAILED_VERSION_DOWNGRADE" in detail ->
                "Install failed: the copy of $packageName on this phone has a higher versionCode than this build, and Android does not install an older version over a newer one.\n" +
                    "The app on the phone is still the old copy. Raise versionCode in the module's settings, or uninstall $packageName, then Run again."
            status == STATUS_FAILURE_STORAGE || "INSUFFICIENT_STORAGE" in detail ->
                "Install failed: the phone does not have enough free storage for $packageName. Free some space, then Run again."
            else -> "Install failed${if (detail.isNotEmpty()) ": $detail" else ""}."
        }
    }

    /** Whether the system refused an update because the installed copy was signed with another key. */
    fun isSignatureMismatch(message: String): Boolean =
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in message ||
            "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE" in message ||
            "signatures do not match" in message.lowercase()
}
