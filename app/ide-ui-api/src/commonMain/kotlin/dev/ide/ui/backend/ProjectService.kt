package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Project management: the picker, create/open/delete, templates, storage roots, open-tab session. */
interface ProjectService {
    /** Every project the host knows about (for the picker). */
    fun projects(): List<ProjectInfo> = emptyList()

    /**
     * The launcher icon for the Android project rooted at [rootPath] — raster bytes or a render-ready
     * drawable (see [UiProjectIcon]) — or null when the project is not Android or has no resolvable icon.
     * Resolved off the main thread so the picker stays responsive; the UI renders/decodes it per card.
     */
    suspend fun projectIcon(rootPath: String): UiProjectIcon? = null

    /**
     * Whether the Android project at [rootPath] still launches with the new-project template's robot icon,
     * which the store rejects. False when it is not Android, has its own icon, or cannot be read.
     */
    suspend fun projectUsesTemplateIcon(rootPath: String): Boolean = false

    /** The on-disk directory that holds every project, or null. */
    fun projectsRootPath(): String? = null

    /** The whole app storage root (projects + SDK + caches + sibling data). Defaults to [projectsRootPath]. */
    fun storageRootPath(): String? = projectsRootPath()

    /**
     * Whether an earlier version of the app left data on this device. The notices about older projects are
     * for someone who has some; on a fresh install they describe a problem the reader does not have. True
     * when the host cannot tell.
     */
    fun hasLegacyData(): Boolean = true

    /** The templates the Create-Project gallery offers. */
    fun projectTemplates(): List<UiProjectTemplate> = emptyList()

    /**
     * [templateId]'s parameters with what only a lookup can tell: an Android template's Target SDK also lists
     * the platforms that are installed, and the ones the SDK repository offers for download. Null when there is
     * nothing to add to what [projectTemplates] gave (an unknown template, or a host with no SDK manager).
     */
    suspend fun templateParameters(templateId: String): List<UiTemplateParam>? = null

    /** Create a new project from [templateId] with [args]; becomes active (bumps [projectEpoch]). */
    suspend fun createProject(templateId: String, args: Map<String, String>): UiProjectResult =
        UiProjectResult(false, "Project creation not supported by this backend")

    /** Open the existing project rooted at [rootPath]; becomes active (bumps [projectEpoch]). */
    suspend fun openProject(rootPath: String): Boolean = false

    /**
     * The plugins the project at [rootPath] needs that are not working for it on this device, read before it is
     * opened (so the picker can offer them first) or for the open project (its editor notice). Nothing missing,
     * or a host that cannot tell, is [UiProjectPluginCheck.ok].
     */
    suspend fun projectPluginCheck(rootPath: String): UiProjectPluginCheck = UiProjectPluginCheck()

    /** Close the open project and open it again, so it takes up a plugin that arrived since it was opened. */
    suspend fun reopenProject(): Boolean = false

    /** Permanently delete the project rooted at [rootPath] from disk. */
    suspend fun deleteProject(rootPath: String): Boolean = false

    /** Whether [renameProject] is implemented here; the picker hides Rename where it is not. */
    val projectRenameSupported: Boolean get() = false

    /** Give the project rooted at [rootPath] the display name [name]. Its directory, id, modules and settings
     *  stay as they are. False when the name is blank or the model could not be written. */
    suspend fun renameProject(rootPath: String, name: String): Boolean = false

    /** Bumps whenever the active project changes (create/open). The UI keys per-project state on this. */
    val projectEpoch: StateFlow<Int> get() = MutableStateFlow(0)

    /** Back up the user's projects into a single `.zip`, returning its path, or null. */
    suspend fun backupProjects(): String? = null

    /**
     * A breakdown of what's using disk under the app storage root — total plus per-category sizes and
     * per-project sizes — for the Storage screen's usage graph. Walks the managed storage, so it suspends
     * off the main thread. Null when the backend has no project manager.
     */
    suspend fun storageReport(): UiStorageReport? = null

    /**
     * Delete the regenerable storage the category [id] owns (see [UiStorageCategory.id]) — caches, or the
     * app-owned SDK/toolchain dirs. A no-op returning false for a read-only category (project source, other
     * files) or an unknown id; never removes source, config, or keystores. Suspends off the main thread.
     */
    suspend fun clearStorageCategory(id: String): Boolean = false

    /** The editor tabs open the last time the active project was used. */
    fun openTabs(): UiOpenTabs = UiOpenTabs()

    /** Whether a tab session was ever persisted for the active project (the open-tabs file exists) — true even
     *  when it recorded ZERO tabs. Lets the UI tell a genuine first open (auto-open a default file) from a
     *  project the user deliberately left with no tabs open (respect the empty editor on return). */
    fun hasSavedSession(): Boolean = false

    /** Persist the open editor tabs for the active project. */
    fun saveOpenTabs(tabs: UiOpenTabs) {}

    /**
     * Compatibility details for the currently-open project, or null when it is a native project (one whose
     * model the IDE owns). Drives the editor's compatibility-mode notice, see [UiCompatibilityInfo].
     */
    fun compatibilityInfo(): UiCompatibilityInfo? = null

    /**
     * Details for the currently-open project when it was adopted from a folder nothing recognized, or null
     * for any project the IDE or an importer authored. Drives the editor's "opened for editing only" notice,
     * see [UiUnrecognizedProject].
     */
    fun unrecognizedProjectInfo(): UiUnrecognizedProject? = null

    /**
     * Re-read the open project's build files into the model (modules, dependencies, Android config), then
     * re-resolve dependencies and re-index. Slow (parses plus network resolution), so it suspends off the main
     * thread. No-op returning `ok = false` for a project whose model the IDE itself owns.
     */
    suspend fun syncProject(): UiSyncResult = UiSyncResult(false, "This project has no build files to sync from.")

    /**
     * Import the open project's Kotlin Multiplatform modules for [target] (`"android"` or `"jvm"`, see
     * [UiCompatibilityInfo.kmpTarget]) and re-sync, re-resolving and re-indexing like [syncProject]. The
     * choice is kept with the project. No-op returning `ok = false` when the project has no such choice.
     */
    suspend fun setKmpTarget(target: String): UiSyncResult =
        UiSyncResult(false, "This project has no multiplatform target to choose.")

    /**
     * Convert the open Gradle compatibility-mode project to a native CodeAssist project: the leftover Gradle
     * build files are MOVED to a backup folder and the compatibility marker is dropped, so `module.toml`
     * becomes the sole source of truth (Re-sync no longer applies). The model is unchanged — no re-resolve or
     * re-index needed. No-op returning `ok = false` when the project isn't a compatibility-mode import.
     */
    suspend fun convertToNative(): UiConvertResult = UiConvertResult(false, "Not a Gradle project")

    /** Undo a [convertToNative]: restore the backed-up Gradle build files and re-enter compatibility mode. */
    suspend fun revertToGradle(): UiConvertResult = UiConvertResult(false, "Nothing to revert")

    /**
     * What kind of project, if any, the folder at [path] holds — so the picker can ask the questions that
     * actually apply to it. A CodeAssist workspace is adopted as-is and has no compatibility/convert choice
     * to make; only a foreign build system does.
     */
    suspend fun inspectProjectFolder(path: String): UiProjectFolderKind = UiProjectFolderKind.UNKNOWN

    /**
     * Import the project at [sourceRootPath] into a new workspace under the projects root and open it (bumps
     * [projectEpoch]). A CodeAssist workspace is copied verbatim; a foreign build system (Gradle today) is
     * read statically and opened in compatibility mode. Returns a failure result when the folder is neither,
     * or when no project manager is available.
     */
    suspend fun importExternalProject(sourceRootPath: String): UiProjectResult =
        UiProjectResult(false, "Project import not supported by this backend")

    /**
     * Unpack the `.zip` at [archivePath] for import and list the projects in it, shallowest first (a download
     * wraps its project in a folder; a samples repository holds several). Each one's path then goes to
     * [importExternalProject] like a picked folder. Null when the file is not a zip.
     */
    suspend fun extractProjectArchive(archivePath: String): UiProjectArchive? = null

    /** Drop what [extractProjectArchive] unpacked, when its import is abandoned. */
    suspend fun discardProjectArchive() {}

    /**
     * Export the project at [rootPath] to a shareable `.caproj` package and return its path (under the app's
     * exports dir), or null when packaging failed. The UI then hands the path to [FileActions.share] /
     * [FileActions.exportFile]. Runs off the main thread.
     */
    suspend fun exportProject(rootPath: String, options: UiExportOptions): String? = null

    /**
     * Export the project at [rootPath] as a Gradle project (sources plus generated build scripts, zipped
     * under the app exports dir) so it can be opened in Android Studio or built with `gradle`. Best effort:
     * the scripts are derived from the project model, and whatever has no Gradle equivalent comes back in
     * [UiGradleExport.notes]. Null when the export failed. Runs off the main thread.
     */
    suspend fun exportGradleProject(rootPath: String): UiGradleExport? = null

    /**
     * What the export screen can offer for the project at [rootPath]: its modules (with the share of the
     * package each accounts for) and what bundling the resolved dependencies would cost. Walks the project
     * tree, so it suspends. Null when [rootPath] holds no readable project.
     */
    suspend fun exportPlan(rootPath: String): UiExportPlan? = null

    /**
     * Read the `.caproj` at [archivePath] for the import preview (manifest, contents, icon) without
     * extracting it. Returns null when the file isn't a readable package.
     */
    suspend fun previewImportPackage(archivePath: String): UiImportPreview? = null

    /**
     * Import the `.caproj` at [archivePath] into a new workspace and open it (bumps [projectEpoch]). A
     * non-blank [projectName] overrides the name in the package, for both the project and the directory it
     * lands in. Returns a failure result when the package is invalid or its format is unsupported.
     */
    suspend fun importPackage(archivePath: String, projectName: String? = null): UiProjectResult =
        UiProjectResult(false, "Project import not supported by this backend")

    /** Where [importPackage] would put a project imported under [projectName], so the import preview can show
     *  the destination before committing. Checks the projects directory for name collisions, so it suspends.
     *  Null when this backend has no projects directory. */
    suspend fun importDestination(projectName: String): String? = null

    /** Raw bytes of the image at [path], for previewing a file the user picked outside any project (the
     *  export screen's screenshots). Null when it isn't a readable image of a sane size. */
    suspend fun imageBytes(path: String): ByteArray? = null
}

/** Why a plugin a project needs is not working for it. */
enum class UiProjectPluginState {
    /** Not on this device: it has to be downloaded. */
    NOT_INSTALLED,

    /** On this device, turned off. */
    TURNED_OFF,

    /** Installed, and not allowed to run yet. */
    NEEDS_PERMISSION,

    /** On this device and allowed, but it did not load. */
    FAILED,

    /** Running, but it arrived after the open project was opened: opening the project again takes it up. */
    NOT_LOADED,
}

/** A plugin a project needs: [name] as it was when the project last had it. */
data class UiProjectPlugin(val id: String, val name: String, val state: UiProjectPluginState)

/**
 * What a project needs from this device's plugins and does not get: the plugins it was last opened with that are
 * missing ([plugins]), or, for a project with no such record, the module types nothing here provides
 * ([unknownModuleTypes]).
 */
data class UiProjectPluginCheck(
    val plugins: List<UiProjectPlugin> = emptyList(),
    val unknownModuleTypes: List<String> = emptyList(),
) {
    val ok: Boolean get() = plugins.isEmpty() && unknownModuleTypes.isEmpty()
}

/**
 * The Storage screen's usage report: a total plus per-category and per-project sizes, all in bytes so the
 * UI can draw proportional segments and format the numbers itself. Titles/descriptions are NOT carried here
 * — the UI resolves them (and each category's color) from [UiStorageCategory.id], keeping user-facing text
 * in the localized resource bundle. [openProjectRootPath] is the currently-open project (so the screen can
 * refuse to delete it), or null when none is open.
 */
data class UiStorageReport(
    val storageRootPath: String,
    val totalBytes: Long,
    val categories: List<UiStorageCategory>,
    val projects: List<UiStorageProject>,
    val openProjectRootPath: String?,
)

/**
 * One slice of storage. [id] is a stable key (e.g. `"dependencies"`, `"sdk"`, `"projects"`) the UI maps to a
 * title, description, and color. [clearable] shows a Clear action; [destructive] means it needs a
 * confirmation first (the SDK/toolchain). Read-only categories (project source, other files) have both false.
 */
data class UiStorageCategory(
    val id: String,
    val bytes: Long,
    val colorId: String,
    val clearable: Boolean,
    val destructive: Boolean,
)

/** One managed project in the Storage screen's delete list. [bytes] is the full size freed by deleting it. */
data class UiStorageProject(
    val name: String,
    val rootPath: String,
    val bytes: Long,
    val isAndroid: Boolean,
)
