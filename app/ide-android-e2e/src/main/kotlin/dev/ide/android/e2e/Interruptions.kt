package dev.ide.android.e2e

import androidx.test.uiautomator.By

/**
 * Sheets and overlays that can sit on top of the flow under test: first-run sheets the seed missed, the
 * learn-tour offer, the notification prompt, and test interstitial ads (the `profile` build serves Google's
 * test units). Each entry is a label that proves the interruption is up, and the control that dismisses it.
 */
object Interruptions {
    private val sheets = listOf(
        "A new build system" to "Got it",
        "A real IDE. On your phone." to "Skip for now",
        "Help improve CodeAssist" to "No thanks",
        "Learn CodeAssist in a few minutes" to "Not now",
        "Show build notifications?" to "Not now",
        "Builds will run in the app" to "Got it",
    )

    /** Dismisses whatever is up, repeatedly, until a short quiet period passes with nothing to dismiss. */
    fun dismissAll(test: E2eTest, quietMs: Long = 2_500) {
        var quietSince = System.currentTimeMillis()
        val deadline = quietSince + 30_000
        while (System.currentTimeMillis() < deadline && System.currentTimeMillis() - quietSince < quietMs) {
            if (dismissOne(test)) quietSince = System.currentTimeMillis() else Thread.sleep(250)
        }
    }

    fun dismissOne(test: E2eTest): Boolean {
        for ((proof, dismiss) in sheets) {
            if (test.findNow(proof) != null && test.clickIfPresent(dismiss)) return true
        }
        // A plugin installed on the device asks to run when the app comes back (a test that cleared the app's data
        // also cleared its answer). The plugins a test is about are consented through its seed, so this one is not
        // part of the test: leave it off.
        if (test.findNow(Regex("Allow .+ to run\\?")) != null && test.clickIfPresent("Don't allow")) return true
        // Google test interstitial: close control is an ImageButton described "Interstitial close button".
        test.device.findObject(By.desc("Interstitial close button"))?.let { it.click(); return true }
        // The other test format: a full-screen "Test Ad" page whose close control is described just "Close".
        if (test.findNow("Test Ad") != null) {
            test.device.findObject(By.desc("Close"))?.let { it.click(); return true }
        }
        return false
    }
}
