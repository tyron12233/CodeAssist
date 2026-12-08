package dev.ide.core.sync

import dev.ide.core.EngineContext
import dev.ide.model.LanguageLevel
import dev.ide.model.impl.ExternalModelApplier
import dev.ide.model.sync.BUILD_FILE_WRITER_EP
import dev.ide.model.sync.BuildFileWriter
import dev.ide.model.sync.ExternalProjectModel
import dev.ide.model.sync.IMPORT_CONTRIBUTOR_EP
import dev.ide.model.sync.ModelOwnership
import dev.ide.model.sync.PROJECT_IMPORTER_EP
import dev.ide.model.sync.ProjectImporter
import dev.ide.model.sync.SyncMessage
import dev.ide.model.sync.SyncReason
import dev.ide.model.sync.SyncRequest
import dev.ide.model.sync.SyncSeverity
import dev.ide.platform.ExtensionRegistry
import dev.ide.platform.ProgressReporter
import dev.ide.platform.log.Log
import java.nio.file.Path

/** What a sync did: whether it ran, a one-line message for the UI, and the importer notes to surface. */
internal data class ProjectSyncOutcome(
    val ok: Boolean,
    val message: String,
    val notes: List<String> = emptyList(),
    /** True when the model changed, so the caller re-resolves dependencies and re-indexes. */
    val modelChanged: Boolean = false,
)

/**
 * WORKSPACE-scoped driver for projects whose model comes from a foreign build system: it picks the
 * [ProjectImporter] that claims the workspace, runs it, applies the resulting snapshot to the live model
 * ([ExternalModelApplier]), and records what it read so staleness can be detected later.
 *
 * Everything build-system-specific lives in the importer; this class owns the parts that are the same for
 * every one of them: selection, the transaction, persistence, the repositories file, the marker, the stamp.
 */
internal class ProjectSyncService(private val ctx: EngineContext) {


    /**
     * The importer that claims this workspace, or null for a native project. Asks every importer to detect the
     * workspace on disk each call: sync and conversion want that. A reader on the UI thread uses
     * [cachedImporter].
     */
    fun importer(): ProjectImporter? = importerFor(ctx.platform.extensions, ctx.workspaceRoot)

    /** The recorded owner of this workspace (present for an imported project, including legacy Gradle ones). */
    fun marker(): ExternalProjectMarker.Info? = ExternalProjectMarker.read(ctx.workspaceRoot)

    /** [importer] as last detected, for a caller that may be on the UI thread. See [detected]. */
    fun cachedImporter(): ProjectImporter? = detected().importer

    /** True when the build files own the model, so the IDE's own model is a projection of them. See [detected]. */
    fun isExternal(): Boolean = detected().external

    /** Detect the workspace now, off the UI thread, so the editor's first reads find the answer remembered. */
    fun warm() {
        runCatching { detected() }.onFailure { log.warn("detecting the project's build system failed", it) }
    }

    /**
     * The last detection: which importer claims the workspace, and whether its build files own the model.
     *
     * Detecting stats several files per importer and reads the marker, and the UI asks on the main thread
     * through `IdeBackend.project` on every recomposition. On a phone whose storage the open index pass keeps
     * busy, one detection on main took 10 to 15 seconds (3.51.2 and 3.52.0 `main_stall` reports). So a caller
     * computes it only the first time, or after the marker is written or cleared; [warm] does that at project
     * open, and a sync does it after writing the marker. An answer older than [DETECT_TTL_NS] is still returned,
     * and a refresh starts in the background, so a build file created or deleted outside a sync shows within a
     * moment without anyone waiting on the disk. The UI thread never detects once there is an answer: after a
     * marker change it, too, gets the last answer while the refresh runs.
     */
    private fun detected(): Detected {
        val generation = ExternalProjectMarker.generation
        val last = memo
        if (last != null && last.generation == generation) {
            if (System.nanoTime() - last.at >= DETECT_TTL_NS) refreshInBackground()
            return last
        }
        if (last != null && dev.ide.core.BackgroundThreads.onUiThread()) {
            refreshInBackground()
            return last
        }
        return detect(generation)
    }

    private fun detect(generation: Long): Detected {
        val importer = importer()
        val external = if (importer == null) marker() != null else importer.ownership == ModelOwnership.EXTERNAL
        return Detected(generation, System.nanoTime(), importer, external).also { memo = it }
    }

    private fun refreshInBackground() {
        if (!refreshing.compareAndSet(false, true)) return
        try {
            detectThread.execute {
                try {
                    runCatching { detect(ExternalProjectMarker.generation) }
                        .onFailure { log.warn("refreshing the project's build system failed", it) }
                } finally {
                    refreshing.set(false)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            refreshing.set(false)
        }
    }

    private class Detected(val generation: Long, val at: Long, val importer: ProjectImporter?, val external: Boolean)

    @Volatile
    private var memo: Detected? = null

    private val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The build-file writer for this project's importer, or null when declarations can't be written back. */
    fun writer(): BuildFileWriter? {
        val id = importer()?.id ?: return null
        return ctx.platform.extensions.extensions(BUILD_FILE_WRITER_EP).lastOrNull { it.id == id }
    }

    /** True when a watched build file changed (or was added or deleted) since the last sync. */
    fun isStale(): Boolean {
        val importer = importer() ?: return false
        return SyncStamp.isStale(
            ctx.workspaceRoot, importer.id.value, SyncStamp.match(ctx.workspaceRoot, importer.syncFiles())
        )
    }

    /**
     * Re-read the build files into the open model. Adds modules the build files declare, refreshes each
     * module's dependencies and facets from them, and removes the modules they no longer declare (the build
     * files are the source of truth for an [ModelOwnership.EXTERNAL] project). Model, persistence, and the
     * recorded state only: the caller re-resolves dependencies and re-indexes.
     */
    suspend fun sync(
        reason: SyncReason = SyncReason.MANUAL,
        progress: ProgressReporter = NoSyncProgress,
        /** Modules to rebuild from the snapshot instead of refreshing (see [ExternalModelApplier.apply]). */
        recreate: Set<String> = emptySet(),
    ): ProjectSyncOutcome {
        val importer = importer()
            ?: return ProjectSyncOutcome(false, "No build files to sync from were found.")
        val previous = SyncSnapshot.read(ctx.workspaceRoot, importer.id.value)
        val request = SyncRequest(ctx.workspaceRoot, progress, reason, previous)
        val outcome = runCatching {
            importer.resolve(request)
        }.getOrElse { e ->
            log.error("${importer.displayName} sync failed", e)
            return ProjectSyncOutcome(false, "${importer.displayName} sync failed: ${e.message ?: e.javaClass.simpleName}")
        }
        val model = outcome.model ?: return ProjectSyncOutcome(
            false,
            outcome.messages.firstOrNull { it.severity == SyncSeverity.ERROR }?.text
                ?: "Couldn't read the ${importer.displayName} build files.",
            notes(outcome.messages),
        )

        val contributed = contributeTo(ctx.platform.extensions, importer, request, model)
        val report = applyToModel(contributed, importer, recreate, previous)
        SyncSnapshot.write(ctx.workspaceRoot, importer.id.value, contributed)
        ExternalRepositories.merge(ctx.workspaceRoot, model.repositories)
        record(importer, outcome.messages)
        // The marker just changed: detect again here, off the UI thread, so its next read finds the answer.
        runCatching { detect(ExternalProjectMarker.generation) }

        return ProjectSyncOutcome(
            ok = true,
            message = summary(importer.displayName, report),
            notes = notes(outcome.messages),
            modelChanged = report.changed,
        )
    }

    /**
     * Apply [model] to the workspace and persist it. A module the build files no longer declare is removed
     * for an externally-owned project; for an IDE-owned one nothing is removed, since the IDE model is then
     * the source of truth and the snapshot is only additive.
     */
    private fun applyToModel(
        model: ExternalProjectModel,
        importer: ProjectImporter,
        recreate: Set<String>,
        previous: ExternalProjectModel?,
    ): ExternalModelApplier.Report {
        val report = ExternalModelApplier(ctx.store).apply(
            model,
            defaultLanguageLevel(),
            previous = previous,
            removeAbsent = importer.ownership == ModelOwnership.EXTERNAL,
            recreate = recreate,
        )
        ctx.store.save()
        return report
    }

    /**
     * The importer to sync before a build: one that asked for it ([ProjectImporter.syncBeforeBuild]) and whose
     * watched files changed since its last sync. Null when the build can start as the model is. Reads the disk.
     */
    fun importerToSyncBeforeBuild(): ProjectImporter? =
        importer()?.takeIf { it.syncBeforeBuild && isStale() }

    /** The language level a module with none of its own inherits: the project's existing one. */
    private fun defaultLanguageLevel(): LanguageLevel =
        ctx.modules().firstOrNull()?.languageLevel ?: LanguageLevel.JAVA_17

    /** Write the marker (owner + notes) and stamp the build files this sync read. */
    private fun record(importer: ProjectImporter, messages: List<SyncMessage>) {
        if (importer.ownership == ModelOwnership.EXTERNAL) {
            ExternalProjectMarker.write(
                ctx.workspaceRoot,
                importer.id.value,
                "Imported from ${importer.displayName}. The build files were read statically, not executed, " +
                    "so dependencies and versions are extracted as far as they can be read.",
                notes(messages),
            )
        }
        SyncStamp.write(
            ctx.workspaceRoot, importer.id.value, SyncStamp.match(ctx.workspaceRoot, importer.syncFiles())
        )
    }

    private fun notes(messages: List<SyncMessage>): List<String> =
        messages.filter { it.severity != SyncSeverity.INFO }.map { it.text }

    private fun summary(displayName: String, report: ExternalModelApplier.Report): String = buildString {
        append("Synced from $displayName")
        if (report.added.isNotEmpty()) append(" · ${report.added.size} module${plural(report.added.size)} added")
        if (report.updated.isNotEmpty()) append(" · ${report.updated.size} module${plural(report.updated.size)} updated")
        if (report.removed.isNotEmpty()) append(" · ${report.removed.size} module${plural(report.removed.size)} removed")
    }

    private fun plural(n: Int) = if (n == 1) "" else "s"

    companion object {
        private val log = Log.logger("ide.sync")

        /** How old a remembered detection gets before a read starts a background refresh of it. */
        private const val DETECT_TTL_NS = 3_000_000_000L

        /** Where those refreshes run: one lowered thread, shared by every open workspace. */
        private val detectThread = dev.ide.core.BackgroundThreads.single("project-detect")

        /**
         * The importer claiming [root], highest [dev.ide.model.sync.Detection.confidence] first. Static so the
         * import flow can select one before any engine exists for the folder.
         */
        fun importerFor(extensions: ExtensionRegistry, root: Path): ProjectImporter? =
            extensions.extensions(PROJECT_IMPORTER_EP)
                .mapNotNull { importer ->
                    runCatching { importer.detect(root) }.getOrNull()?.let { importer to it }
                }
                .maxByOrNull { it.second.confidence }
                ?.first

        /**
         * Let every [ImportContributor] claiming [importer]'s build system add to [model], in registration
         * order, each seeing the previous one's result.
         *
         * Static and shared for the same reason as [importerFor]: the first import of a folder happens before
         * any engine exists for it, and a contributor that ran only on later syncs would mean a project
         * imported the first time and one re-synced afterwards disagreed about what is in it.
         *
         * A contributor that throws, or that answers null through a Java caller, is skipped with its
         * predecessor's model kept. Enriching a snapshot is an addition, and failing at it must not cost the
         * user the import.
         */
        fun contributeTo(
            extensions: ExtensionRegistry,
            importer: ProjectImporter,
            request: SyncRequest,
            model: ExternalProjectModel,
        ): ExternalProjectModel =
            extensions.extensions(IMPORT_CONTRIBUTOR_EP)
                .filter { it.buildSystems.isEmpty() || importer.id in it.buildSystems }
                .fold(model) { current, contributor ->
                    runCatching { contributor.contribute(request, current) }
                        .onFailure { log.error("import contributor ${contributor.javaClass.name} failed", it) }
                        .getOrNull() ?: current
                }
    }
}
