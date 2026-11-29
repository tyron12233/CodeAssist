package dev.ide.adbcompanion;

/** How an IAdbCompanion.install is going. Called on the companion's install thread. */
oneway interface IInstallCallback {
    void log(String line);

    /** [outcome] is one of AdbCompanionContract.OUTCOME_*; [message] says why for anything but OUTCOME_INSTALLED. */
    void done(int outcome, String message);
}
