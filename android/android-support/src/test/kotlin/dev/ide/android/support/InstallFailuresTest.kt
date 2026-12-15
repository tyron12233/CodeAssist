package dev.ide.android.support

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A refused install says what the user can do about it, most of all when the old copy is what stays. */
class InstallFailuresTest {
    private val pkg = "com.example.app"

    @Test
    fun aSignatureMismatchSaysTheOldCopyIsStillInstalledAndHowToReplaceIt() {
        val system = "INSTALL_FAILED_UPDATE_INCOMPATIBLE: Existing package com.example.app signatures do not match newer version; ignoring!"
        val text = InstallFailures.explain(5, system, pkg)
        assertTrue("signed with a different key" in text, text)
        assertTrue("still the old copy" in text, text)
        assertTrue("Uninstall com.example.app (Settings" in text, text)
        // Where the host opens the system's uninstall prompt itself, the text points at that instead.
        val offered = InstallFailures.explain(5, system, pkg, uninstallOffered = true)
        assertTrue("Confirm the uninstall prompt for com.example.app" in offered, offered)
        assertFalse("Settings" in offered, offered)
        // Some system images send only the sentence, without the constant.
        assertTrue(InstallFailures.isSignatureMismatch("Package com.example.app signatures do not match previously installed version"))
        assertFalse(InstallFailures.isSignatureMismatch("INSTALL_FAILED_INVALID_APK: no certificates"))
    }

    @Test
    fun aDowngradeAndAFullDiskAreNamed() {
        assertTrue("higher versionCode" in InstallFailures.explain(5, "INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected", pkg))
        assertTrue("free storage" in InstallFailures.explain(InstallFailures.STATUS_FAILURE_STORAGE, null, pkg))
    }

    @Test
    fun anythingElseKeepsTheSystemsMessage() {
        assertEquals("Install cancelled.", InstallFailures.explain(InstallFailures.STATUS_FAILURE_ABORTED, "User rejected", pkg))
        assertEquals("Install failed: INSTALL_FAILED_INVALID_APK.", InstallFailures.explain(4, "INSTALL_FAILED_INVALID_APK", pkg))
        assertEquals("Install failed.", InstallFailures.explain(1, null, pkg))
    }
}
