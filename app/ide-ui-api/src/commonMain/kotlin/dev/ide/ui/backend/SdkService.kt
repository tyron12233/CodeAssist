package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The SDK manager: download Android platforms, and editor sources/docs for the Android SDK + JDK. */
interface SdkService {
    /** Live download queue + progress. */
    val sdkManagerState: StateFlow<UiSdkManagerState> get() = MutableStateFlow(UiSdkManagerState())

    /** The installable Android SDK source packages. */
    suspend fun sdkPackages(): List<UiSdkPackage> = emptyList()

    /** The compileSdk levels of the open project's Android modules (empty with no project open), so the SDK
     *  Manager can put the platforms the project needs first. */
    suspend fun sdkProjectPlatformLevels(): Set<Int> = emptySet()

    /**
     * The Android platforms a module can be built against: the installed ones, and the ones the SDK repository
     * offers for download. With the repository out of reach it is the installed ones alone.
     */
    suspend fun sdkPlatforms(): List<UiSdkPlatform> = emptyList()

    /** Start downloading one Android package by id; returns immediately. */
    suspend fun installSdkPackage(path: String): String = "Not supported."

    /** The text of SDK license [id] (a package's [UiSdkPackage.license]), or null when unavailable. */
    suspend fun sdkLicenseText(id: String): String? = null

    /** Record that the user accepted SDK license [id]. */
    suspend fun acceptSdkLicense(id: String) {}

    /** Cancel an in-flight SDK/JDK download by id. */
    fun cancelSdkDownload(id: String) {}

    /** Drop the finished entries from the download queue. */
    fun clearSdkDownloads() {}

    /** Current JDK + whether sources are available, or null. */
    fun jdkInfo(): UiJdkInfo? = null

    /** Start downloading a JDK [feature] for its sources; desktop only. */
    suspend fun downloadJdkSources(feature: Int): String = "Not supported."

    /** Android platform-sources status, or null when there's no Android SDK. */
    fun androidSourcesInfo(): UiAndroidSourcesInfo? = null

    /** Download the Android platform sources; returns a status message. */
    suspend fun downloadAndroidSources(): String = "Not supported."
}
