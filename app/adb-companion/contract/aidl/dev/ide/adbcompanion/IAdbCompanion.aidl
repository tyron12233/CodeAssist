// The contract between CodeAssist and CodeAssist Wireless Install (the companion app that installs Runs over this
// phone's own Wireless debugging). Compiled into both apps from this one file; see AdbCompanionContract for the
// constants that go with it. Change it only by adding methods at the end and raising
// AdbCompanionContract.VERSION, so an older companion is recognised and skipped rather than called wrongly.
package dev.ide.adbcompanion;

import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import dev.ide.adbcompanion.IInstallCallback;

interface IAdbCompanion {
    /** AdbCompanionContract.VERSION of the companion's build. */
    int contractVersion();

    /** Pairing state as AdbCompanionContract.STATUS_* keys. */
    Bundle status();

    /** Posts the code-entry notification. Answers one of AdbCompanionContract.PAIRING_*. */
    int startPairing();

    /** Drops the pairing key, so Runs go back to the system installer. */
    void forget();

    /**
     * Installs the APK read from [apk] (named [fileName], for the log) over Wireless debugging and reports through
     * [callback]. Returns at once; the install runs on the companion's own thread.
     */
    void install(in ParcelFileDescriptor apk, String fileName, IInstallCallback callback);
}
