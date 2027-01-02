package dev.ide.ui.backend

/**
 * Thrown by [IdeBackend.analyze] when a higher-priority call (code completion) preempted the analysis pass
 * before it finished — they share one serialized engine thread. The buffer's diagnostics are left unchanged;
 * the caller should retry shortly (once the interactive call frees the engine), so a settled buffer still
 * gets a full pass.
 */
class AnalysisPreempted : RuntimeException("analysis preempted by a higher-priority engine call")

/**
 * The seam between the reusable Compose UI and whatever drives it. The UI never touches IdeServices,
 * the project model, JDT, or `java.nio` directly — it talks only to this port, in platform-neutral
 * terms (paths are opaque strings). The desktop host implements it over IdeServices; an Android host
 * would implement the same contract.
 */
interface IdeBackend {
    /** The active project's identity (name, root, module count) — the one cross-cutting field on the root. */
    val project: ProjectInfo

    /** Files & VFS: the workspace tree and file/directory operations. */
    val files: FileService

    /** The notification center. Defaults to [NotificationService.Unsupported] for hosts without storage. */
    val notifications: NotificationService get() = NotificationService.Unsupported

    /** Editor language services: completion, analysis, hints, navigation, rename, code actions. */
    val editor: EditorService

    /** The projectional (block) editor. */
    val blocks: BlockService

    /** Resource + Compose preview rendering. */
    val preview: PreviewService

    /** Indexing status + symbol/member/text search. */
    val search: SearchService

    /** Build & run: console state, run tasks, interactive I/O, and the run sandbox prompts. */
    val build: BuildService

    /** The debugger: breakpoints and the session of a Debug run. */
    val debug: DebugService get() = DebugService.Unsupported

    /** Dependency management (Maven, local libraries, repositories). */
    val deps: DependencyService

    /** Module configuration + management (source roots, facets, add/remove modules). */
    val modules: ModuleService

    /** Signing keystores: create/import/validate/manage, and assign a keystore to a build type. */
    val signing: SigningService

    /** Project management (the picker, create/open/delete, templates, open-tab session). */
    val projects: ProjectService

    /** The Projects Store: the featured/searchable catalog of templates + sample projects. Optional — a
     *  backend that wires no catalog inherits [StoreService.Unsupported]. */
    val store: StoreService get() = StoreService.Unsupported

    /** The interactive Learn experience: lesson tracks, step-by-step content, auto-checked exercises, and
     *  local progress. Optional — a backend that wires no content inherits [LearnService.Unsupported]. */
    val learn: LearnService get() = LearnService.Unsupported

    /** Daily coding challenges. Unsupported when no challenge backend is configured. */
    val challenges: ChallengeService get() = ChallengeService.Unsupported

    /** Preview Match: live rounds against another player. Unsupported when no match backend is configured. */
    val matches: MatchService get() = MatchService.Unsupported

    /** The SDK manager (Android SDK + JDK sources/docs). */
    val sdk: SdkService

    /** IDE settings, settings pages, inspections, and app preferences. */
    val settings: SettingsService

    /** The IntelliJ-style UI action surface (toolbar / menus / command palette). */
    val actions: ActionService

    /** The critical-error dialog, the logs viewer, and opt-in analytics. */
    val diagnostics: DiagnosticsService

    /** The AI coding agent (chat + tool use). Optional — a backend that wires none inherits [AgentService.Unsupported]. */
    val agent: AgentService get() = AgentService.Unsupported

    /** Version control: the working copy, branches, history, and the forge account remotes authenticate with.
     *  Optional; a backend that wires no engine inherits [VcsService.Unsupported]. */
    val vcs: VcsService get() = VcsService.Unsupported

    /** User editor customizations: the keyboard symbol bar (and, later, live-template macros + recorded macros).
     *  Optional — a backend that wires no store inherits [CustomizationService.Unsupported]. */
    val customize: CustomizationService get() = CustomizationService.Unsupported

    /** Icon browsing, import, and the app-icon studio. */
    val icons: IconService get() = IconService.Unsupported

    /**
     * The Compose UI facets (tool windows, actions, screens) contributed by the currently-ENABLED plugins. The
     * shell registers these into `UiPluginHost` at startup — a plugin's UI is thus governed by the same
     * enable/disable decision as its engine half, so a disabled plugin contributes no UI. Empty by default (a
     * backend that wires no plugins).
     */
    fun uiPlugins(): List<dev.ide.ui.ext.UiPlugin> = emptyList()
}

// ---- logging DTOs ----

/**
 * One in-memory log record for the Logs viewer. [level] is `DEBUG`/`INFO`/`WARN`/`ERROR`; [stackTrace] is
 * present when the record carried an exception (the viewer lets the user expand it). [timestampMs] is
 * wall-clock (epoch millis) for grouping by time; [tag] names the subsystem (`ide.editor`, `ide.backend`…).
 */
data class UiLogEntry(
    val level: String,
    val tag: String,
    val message: String,
    val timestampMs: Long,
    /** Host-formatted local time-of-day label (e.g. `14:03:21.482`) — the UI is platform-neutral. */
    val timeLabel: String,
    val thread: String,
    val stackTrace: String? = null,
    /** The id of the plugin that emitted this record, or null for IDE/core logs. Lets the viewer filter by
     *  plugin so a plugin's own output is separable from the IDE's. */
    val source: String? = null,
)

// ---- editor-session DTOs ----

/**
 * One persisted editor tab: the file [path] plus the per-tab view state to restore next launch — the caret
 * [caret] (a document offset), the [scrollLine] to scroll back to (0-based first-visible document line;
 * best-effort), and the [viewMode] surface (`"text"` | `"blocks"` | `"preview"` | `"split"`). The extra
 * fields default to "top of file, plain text", so a bare-path tab (or an old session file) restores sensibly.
 */
data class UiOpenTab(
    val path: String,
    val caret: Int = 0,
    val scrollLine: Int = 0,
    val viewMode: String = "text",
)

/**
 * The editor tabs persisted for a project: the open [tabs] in tab order + the active tab's index (-1 if none).
 * [paths] is a convenience view over [tabs] for callers that only care about the open-file set.
 */
data class UiOpenTabs(val tabs: List<UiOpenTab> = emptyList(), val activeIndex: Int = -1) {
    val paths: List<String> get() = tabs.map { it.path }

    companion object {
        /** Build a session from bare file [paths] (no per-tab view state) — the pre-caret/scroll shape. */
        fun ofPaths(paths: List<String>, activeIndex: Int = -1): UiOpenTabs =
            UiOpenTabs(paths.map { UiOpenTab(it) }, activeIndex)
    }
}

// ---- project-management DTOs ----

/** A project template surfaced in the Create-Project gallery; [parameters] drive the configure form. */
data class UiProjectTemplate(
    val id: String,
    val displayName: String,
    val description: String,
    /** "Android" | "Java" | "Other" — buckets the gallery. */
    val category: String,
    /** Icon id resolved by `TreeIcons` (e.g. `module.android`, `java`). */
    val iconId: String,
    val parameters: List<UiTemplateParam>,
    /** Whether the configure form asks for a base package. */
    val usesPackageName: Boolean = true,
    /** The cards the configure form puts [parameters] in, in order. A parameter no section names goes in a
     *  last card of its own, so a template that declares none still gets a form. */
    val sections: List<UiTemplateSection> = emptyList(),
)

/**
 * One group of a template's settings in the create flow: a [title], a line saying what the settings in it are
 * for, and the [keys] of the parameters it holds. Each is a step of its own after the one that names the
 * project, unless it is [withProject], which puts it on that first step. [scale] says its choices are points
 * on one ordered scale (an Android app's minimum and target levels), to show as a scale to pick a point on.
 */
data class UiTemplateSection(
    val title: String,
    val description: String? = null,
    val keys: List<String> = emptyList(),
    val scale: Boolean = false,
    val withProject: Boolean = false,
)

/** One configurable input of a template, neutral to the model layer that produced it. */
sealed interface UiTemplateParam {
    val key: String
    val label: String
    val help: String?

    data class Text(
        override val key: String,
        override val label: String,
        val default: String = "",
        val placeholder: String = "",
        /** "none" | "identifier" | "package" | "project" — drives client-side validation. */
        val validation: String = "none",
        override val help: String? = null,
    ) : UiTemplateParam

    data class Choice(
        override val key: String,
        override val label: String,
        val options: List<Option>,
        val defaultIndex: Int = 0,
        override val help: String? = null,
    ) : UiTemplateParam {
        /** [download] is the SDK package picking this option needs and the device does not have yet (an
         *  Android platform that is not installed): the form says so, and fetches it when the project is
         *  created. Null for an option that needs nothing. */
        data class Option(val value: String, val label: String, val download: UiSdkPackage? = null)
    }

    data class Toggle(
        override val key: String,
        override val label: String,
        val default: Boolean = false,
        override val help: String? = null,
    ) : UiTemplateParam
}

/** Outcome of a create: [success] + a human message (the reason on failure) + the new project's root path. */
data class UiProjectResult(val success: Boolean, val message: String, val rootPath: String? = null)

/**
 * What an "Import project" folder pick turned out to be. Drives which follow-up question the picker asks:
 * a [CODE_ASSIST] workspace is adopted as-is, a [GRADLE] folder still has to choose compatibility vs convert,
 * and [UNKNOWN] is reported rather than silently doing nothing.
 */
enum class UiProjectFolderKind { CODE_ASSIST, GRADLE, UNKNOWN }

/** A `.zip` unpacked for import: the projects found in it, or why it could not be unpacked ([error]). */
data class UiProjectArchive(val projects: List<UiArchiveProject>, val error: String? = null)

/** One project inside a [UiProjectArchive]: its unpacked [path], where it sat in the zip, and what it is. */
data class UiArchiveProject(val path: String, val relativePath: String, val kind: UiProjectFolderKind)

// ---- Projects Store DTOs ----

/**
 * What a [UiStoreItem] is, which decides how opening it behaves. [Template] launches the Create-Project flow
 * pre-selected to its [UiStoreItem.templateId]; [Sample] and [Community] are downloadable ready-made projects
 * installed through [StoreService.install].
 */
enum class UiStoreItemKind { Template, Sample, Community }

/**
 * One entry in the Projects Store, neutral to where the catalog came from (bundled templates today, a remote
 * backend later). [category] buckets it for filtering ("Android", "Java", "Kotlin", "Games", ...); [iconId]
 * resolves through the UI's `TreeIcons` registry; [accentColor] is an optional ARGB brand color for the
 * featured hero. [available] false marks a preview/coming-soon item that can be browsed but not yet installed.
 */
data class UiStoreItem(
    val id: String,
    val kind: UiStoreItemKind,
    val title: String,
    val summary: String,
    val description: String = summary,
    /** First sentence of [description], truncated server-side so clients agree where it ends. */
    val blurb: String? = null,
    val category: String,
    val iconId: String = "file",
    val tags: List<String> = emptyList(),
    val author: String? = null,
    /** The publisher's handle, which is the address of their profile. Null for a bundled item. */
    val authorHandle: String? = null,
    val featured: Boolean = false,
    val accentColor: Long? = null,
    /** Downloads / stars, shown as a soft stat on the card. Negative hides it. */
    val installs: Int = -1,
    /** Public like count. -1 when unknown (a bundled item nobody can like). */
    val likes: Int = -1,
    /** Mean rating out of 5. Negative hides the rating entirely, which is what a catalog with no ratings
     *  yet reports — a card showing "0.0 stars" would read as "rated badly", not as "not rated". */
    val rating: Float = -1f,
    /** How many ratings [rating] averages over. */
    val ratingCount: Int = 0,
    /** The published version, `X.Y.Z`. Null for a bundled item, which has no version of its own. */
    val version: String? = null,
    /** Download size of the item's payload in bytes. Negative hides the figure. */
    val downloadBytes: Long = -1,
    /** Whether the publisher carries the verified badge. */
    val verified: Boolean = false,
    /** The item's README, rendered on its own tab. Null hides the tab rather than showing an empty one. */
    val readme: String? = null,
    /** Release notes for [version], rendered on its own tab. Null hides the tab. */
    val changelog: String? = null,
    /** ISO 8601 publish time; the UI renders the relative string ("Published 3 days ago"). */
    val publishedAt: String? = null,
    /** For a [UiStoreItemKind.Template] item: the template id the Create-Project flow opens with. */
    val templateId: String? = null,
    val available: Boolean = true,
    /** Short "what you get" bullet points, shown on the detail screen. */
    val highlights: List<String> = emptyList(),
    /** The project's primary language ("Kotlin" | "Java" | ...), shown in the detail screen's specs. */
    val language: String? = null,
    /** A key for a built-in preview screenshot the store renders on the card + detail (null = none). */
    val previewKey: String? = null,
    /** Explore screenshots for the detail gallery: built-in preview keys or on-disk image paths. Empty = none.
     *  Populated from a `.caproj`'s `store` section once the community catalog is wired (hosting is deferred). */
    val screenshots: List<String> = emptyList(),
    /**
     * The project's own launcher icon as a store media path, or null.
     *
     * Separate from [iconId], which names a glyph in the UI's registry. Where this is set the listing draws
     * the real app icon; where it is not, the glyph tile is the honest fallback rather than a blank square.
     */
    val iconPath: String? = null,
    /**
     * Ids of the plugins the project needs to open. The store offers to get any this device lacks before it
     * offers the install: without the plugin the download would be a project the IDE cannot open.
     */
    val requiredPlugins: List<String> = emptyList(),
    /**
     * The owner's translations, by language tag (`es`, `pt-BR`): the title and summary a card shows, and
     * whether a translated description can be fetched ([StoreService.listingTranslation]). Empty for nearly
     * every listing. The UI picks the reader's language (see `localizedFor`); the item itself stays original.
     */
    val translations: Map<String, UiListingTranslation> = emptyMap(),
    /**
     * Set on a copy the UI made to show the reader's language: which language, and the original text it
     * replaced, so the listing can be shown as published again. Null on an item as the store sent it.
     */
    val localized: UiLocalizedFrom? = null,
)

/** What a localized [UiStoreItem] replaced: the original title, summary and blurb, and the language shown. */
data class UiLocalizedFrom(
    val lang: String,
    val title: String,
    val summary: String,
    val blurb: String? = null,
)

/** One language of a listing as a feed carries it. A null field means "show the original's". */
data class UiListingTranslation(
    val title: String? = null,
    val summary: String? = null,
    val hasDescription: Boolean = false,
)

/** A titled shelf of store items (e.g. "Starter templates", "Sample projects"). */
data class UiStoreSection(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val items: List<UiStoreItem> = emptyList(),
)

/** The store landing payload: a featured carousel, the filter categories, and the section shelves. */
data class UiStoreCatalog(
    val featured: List<UiStoreItem> = emptyList(),
    val categories: List<String> = emptyList(),
    val sections: List<UiStoreSection> = emptyList(),
)

/** Outcome of installing a store item: [success] + a human message + the new project's root path when created. */
data class UiStoreInstallResult(val success: Boolean, val message: String, val rootPath: String? = null)

// ---- Learn DTOs ----

/**
 * The Learn landing payload: the ordered lesson [tracks] (e.g. "Kotlin Basics", "Java Basics") and the
 * [paths] that string tracks together into a longer goal. Neutral to where the content came from (the
 * bundled catalog, or a newer one downloaded from the server). [version] identifies that content, so the
 * screen can tell a refreshed catalog from the one it already shows. The heavy per-lesson step content is
 * loaded lazily through [LearnService.lesson]; a track here only carries its lesson summaries.
 */
data class UiLearnCatalog(
    val tracks: List<UiLearnTrack> = emptyList(),
    val paths: List<UiLearnPath> = emptyList(),
    val version: Long = 0L,
)

/**
 * A learning path: an ordered sequence of tracks toward one goal ("Android developer"). [trackIds] name
 * tracks in the same catalog; an id the catalog does not carry is skipped when shown.
 */
data class UiLearnPath(
    val id: String,
    val title: String,
    val subtitle: String,
    val iconId: String = "school",
    val accentColor: Long? = null,
    val trackIds: List<String> = emptyList(),
)

/**
 * A learning track: a themed sequence of lessons. [language] is `"kotlin"` | `"java"` | `"none"` (a
 * concept-only track); [category] groups tracks on the Learn screen ("Kotlin", "Java", "Android", …).
 * [accentColor] is an optional ARGB brand color for the track card / hero.
 */
data class UiLearnTrack(
    val id: String,
    val title: String,
    val subtitle: String,
    val iconId: String = "lightbulb",
    val accentColor: Long? = null,
    val language: String = "none",
    val category: String = "General",
    val lessons: List<UiLessonSummary> = emptyList(),
    /** `"Beginner"` | `"Intermediate"` | `"Advanced"`, or blank when the track does not say. */
    val level: String = "",
    /** Track ids recommended before this one. Advisory only: nothing is locked behind them. */
    val prerequisites: List<String> = emptyList(),
)

/** One lesson as shown in a track list — light metadata; the steps load on open. */
data class UiLessonSummary(
    val id: String,
    val title: String,
    val summary: String,
    val iconId: String = "docText",
    val estMinutes: Int = 5,
    val stepCount: Int = 1,
    /** `"lesson"`, `"checkpoint"` (a scored review quiz at the end of a track) or `"capstone"` (a larger
     *  graded project that pulls the track together). */
    val kind: String = UiLessonKind.LESSON,
)

/** The values of [UiLessonSummary.kind] and [UiLesson.kind]. */
object UiLessonKind {
    const val LESSON = "lesson"
    const val CHECKPOINT = "checkpoint"
    const val CAPSTONE = "capstone"
}

/** A fully-loaded lesson: its ordered [steps]. [language] mirrors the track's for the interactive editor. */
data class UiLesson(
    val id: String,
    val trackId: String,
    val title: String,
    val summary: String,
    val language: String = "none",
    val steps: List<UiLessonStep> = emptyList(),
    /** See [UiLessonSummary.kind]. A checkpoint's player scores the quizzes answered right first time. */
    val kind: String = UiLessonKind.LESSON,
)

/**
 * One step in a lesson. [Concept] is read-only explanation; [Interactive] is an editable exercise the app
 * compiles/runs and auto-checks ([LearnService.check]); [Quiz] is a multiple-choice check (graded client-side
 * against [Quiz.correctIndex]).
 */
sealed interface UiLessonStep {
    val id: String
    val title: String

    data class Concept(
        override val id: String,
        override val title: String,
        val blocks: List<UiContentBlock> = emptyList(),
    ) : UiLessonStep

    data class Interactive(
        override val id: String,
        override val title: String,
        val blocks: List<UiContentBlock> = emptyList(),
        /** The pre-filled buffer the learner edits (a complete, compilable file). */
        val starterCode: String,
        /** `"kotlin"` | `"kotlin-coroutines"` | `"java"` (compiled and run), or `"xml-layout"` (an Android
         *  layout, checked against its structure and shown in a live preview instead of run). */
        val language: String,
        /** Progressive hints, revealed one at a time. */
        val hints: List<String> = emptyList(),
        /** A known-good answer, revealable when stuck. */
        val solution: String = starterCode,
    ) : UiLessonStep

    data class Quiz(
        override val id: String,
        override val title: String,
        val prompt: String,
        val options: List<String>,
        val correctIndex: Int,
        val explanation: String = "",
    ) : UiLessonStep
}

/** A piece of rendered lesson content. [Text] supports tiny inline markup (`**bold**`, `` `code` ``). */
sealed interface UiContentBlock {
    data class Text(val md: String) : UiContentBlock

    /** A read-only code sample (syntax-highlighted). [language] is `"kotlin"` | `"java"` | `"xml"` | `"plain"`. */
    data class Code(val code: String, val language: String = "kotlin") : UiContentBlock

    /** A highlighted aside. [kind] is `"tip"` | `"note"` | `"warn"`. */
    data class Callout(val kind: String, val text: String) : UiContentBlock

    /**
     * An embedded, live-rendered Android layout preview — Android lessons use it to *show* the UI they teach,
     * not just print the XML. [xml] is a self-contained layout fragment (declare `xmlns:android` on the root);
     * it renders through the owned layout engine (built-in + Material widgets), so it needs no open project or
     * SDK. When [interactive] the learner gets an editable XML field above the preview and watches it re-render
     * as they type. [caption] is an optional label shown under the device frame.
     */
    data class LayoutPreview(
        val xml: String,
        val interactive: Boolean = false,
        val caption: String = "",
    ) : UiContentBlock

    /**
     * An embedded, live-rendered Jetpack Compose preview — Compose lessons use it to *show* the composable
     * they teach rendering as real UI, not just print the source. [code] is a self-contained Kotlin file with
     * its `androidx.compose.*` imports, a `@Composable` function, and a `@Preview @Composable` entry; it renders
     * through the platform [dev.ide.ui.ComposePreviewHost] (the same on-device/desktop interpreter the editor's
     * Compose preview uses). When [interactive] the learner gets an editable Kotlin field above the frame and
     * watches it re-render as they type. [caption] is an optional label shown under the frame.
     *
     * Unlike [LayoutPreview] (owned engine, no dependencies), lowering Compose needs `androidx.compose.*` on a
     * classpath, so the backend resolves it once into a hidden scratch project (cached offline afterward) — the
     * first Compose lesson shows a brief "Preparing" gate. With no host (e.g. a non-launcher build) the block
     * degrades to a read-only Kotlin code sample.
     */
    data class ComposePreview(
        val code: String,
        val interactive: Boolean = false,
        val caption: String = "",
    ) : UiContentBlock
}

/**
 * Outcome of auto-checking an [UiLessonStep.Interactive] exercise. [compiled] false ⇒ the code didn't build
 * (see [diagnostics]); [passed] ⇒ compiled, ran, and produced the expected result. [output] is the program's
 * captured stdout (shown to the learner); [message] is human feedback.
 */
data class UiExerciseResult(
    val passed: Boolean,
    val compiled: Boolean,
    val output: String = "",
    val message: String = "",
    val diagnostics: List<String> = emptyList(),
    /**
     * Which of the [UiExerciseVerdict]s [message] words, so the UI can say it in the learner's language from its
     * own resources, filled in with [args]. Empty for a message that has none, which is then shown as it is.
     */
    val verdict: String = "",
    val args: List<String> = emptyList(),
)

/**
 * The verdicts a checked exercise comes back with, and the [UiExerciseResult.args] each one carries. The
 * English [UiExerciseResult.message] says the same thing, for a client that does not know a verdict.
 */
object UiExerciseVerdict {
    const val CORRECT = "correct"
    /** args: the expected output. */
    const val EXPECTED_OUTPUT = "expected_output"
    /** args: each fragment the output must include. */
    const val MUST_INCLUDE = "must_include"
    const val RETRY = "retry"
    /** args: each construct the source must use. */
    const val USE_SOURCE = "use_source"
    const val NO_COMPILE = "no_compile"
    /** args: the first diagnostic, or none. */
    const val NO_RUN = "no_run"
    /** args: case number, case count, its input (empty for none), the expected output. */
    const val TEST_FAILED_EXPECTED = "test_failed_expected"
    /** args: case number, case count, its input (empty for none), then each fragment the output must include. */
    const val TEST_FAILED_INCLUDE = "test_failed_include"
    /** args: case count. */
    const val TESTS_PASSED = "tests_passed"
    /** args: case count, then each construct the source must use. */
    const val TESTS_PASS_USE_SOURCE = "tests_pass_use_source"
    const val NO_EXERCISE = "no_exercise"
    const val OPEN_FROM_LEARN = "open_from_learn"
    const val RUNNER_UNSUPPORTED = "runner_unsupported"
    const val RUNNER_UNAVAILABLE = "runner_unavailable"
    /** args: the reason. */
    const val RUNNER_PREPARE_FAILED = "runner_prepare_failed"
    /** args: the reason. */
    const val SAVE_FAILED = "save_failed"
    /** args: the reason. */
    const val RUNNER_FAILED = "runner_failed"
    const val XML_MALFORMED = "xml_malformed"
    /** args: each unmet rule's label, as authored (translate each through the backend text table). */
    const val LAYOUT_NEEDS = "layout_needs"
    const val LAYOUT_NO_RENDER = "layout_no_render"
    const val LAYOUT_PROBLEM = "layout_problem"
    const val IDE_DONE = "ide_done"
    /** args: each unmet condition's label, as authored (translate each through the backend text table). */
    const val IDE_TODO = "ide_todo"
}

/** Local learning progress: for each lesson id, the set of completed step ids. */
data class UiLearnProgress(val completedByLesson: Map<String, Set<String>> = emptyMap())

/**
 * The signed-in learner's account side. [available] is whether this build has accounts at all (false hides
 * every account surface); [signedIn] false with [available] true is the cue to offer sign-in. [streak] counts
 * consecutive days with a completed step, in the learner's own time zone; [activeToday] says today already
 * counts. [badges] are finished tracks.
 */
data class UiLearnAccount(
    val signedIn: Boolean,
    val available: Boolean = true,
    val streak: Int = 0,
    val bestStreak: Int = 0,
    val activeToday: Boolean = false,
    val badges: List<UiLearnBadge> = emptyList(),
)

/** A finished track, shown as a badge. [earnedAt] is ISO-8601, or blank when not yet confirmed by the server. */
data class UiLearnBadge(
    val trackId: String,
    val title: String,
    val iconId: String,
    val accentColor: Long? = null,
    val earnedAt: String = "",
)

/** What a public profile shows about someone's learning. */
data class UiLearnPublicProfile(
    val badges: List<UiLearnBadge> = emptyList(),
    val streak: Int = 0,
    val bestStreak: Int = 0,
    val lessonsStarted: Int = 0,
)

/** Where to send "Resume" on the Learn banner: the last-visited lesson + step, with display labels + fraction. */
data class UiResumePoint(
    val trackId: String,
    val lessonId: String,
    val stepIndex: Int,
    val trackTitle: String,
    val lessonTitle: String,
    val fractionComplete: Float,
)

/**
 * A `@Preview @Composable` target (one variant) in the open editor file. A function with several `@Preview`
 * annotations, a MultiPreview annotation, or `@PreviewParameter` expands to several of these. [variantId]
 * uniquely identifies the variant for selection; [functionName] + [arity] key the render.
 */
data class UiComposePreview(
    val functionName: String,
    val offset: Int,
    val variantId: String = functionName,
    val label: String = functionName,
    val group: String? = null,
    val arity: Int = 0,
    val config: UiPreviewConfig = UiPreviewConfig(),
    /** This preview's parameter is fed by a `@PreviewParameter` provider (rendered for each sample value). */
    val hasParameter: Boolean = false,
)

/**
 * The render-affecting `@Preview` arguments the preview surface honors (a UI-facing projection of the parsed
 * annotation). Null/absent means "keep the surface default". [nightMode] is the derived night bit of `uiMode`.
 */
data class UiPreviewConfig(
    val widthDp: Int? = null,
    val heightDp: Int? = null,
    val showBackground: Boolean = false,
    val backgroundColor: Long? = null,
    val fontScale: Float? = null,
    val nightMode: Boolean? = null,
    val locale: String? = null,
    val apiLevel: Int? = null,
    val showSystemUi: Boolean = false,
    val device: String? = null,
)

/** The outcome of running a Compose preview: [ok] = interpretable/rendered; [message] explains the status. */
data class UiPreviewResult(val ok: Boolean, val message: String)

// ---- dependency-management DTOs ----

/** Live resolve progress, mirrored from the engine (mirrors [BuildState]'s role for the console).
 *  [log] is a bounded, ordered history of resolution activity (POMs walked, artifacts downloaded), surfaced
 *  when the user expands the editor's resolve bar. */
data class DepsResolveState(
    val resolving: Boolean = false,
    val message: String = "",
    val fraction: Double = -1.0,
    val log: List<String> = emptyList(),
    /**
     * Declared dependencies that currently have no resolved artifact on disk — the project's persistent
     * dependency-health error state (kept after [resolving] goes false, unlike [message]/[fraction]). When
     * non-empty the UI surfaces a project-level error banner and builds of the affected modules are blocked
     * until it's resolved. Each carries a best-effort [UiUnresolvedDependency.reason].
     */
    val unresolved: List<UiUnresolvedDependency> = emptyList(),
    /**
     * Declared dependencies that resolved without failing yet contribute nothing to the module: no artifact
     * of their own and no transitives. Not an error (nothing failed, and retrying can't change the outcome)
     * and never build-blocking, but the declaration looks healthy while the classpath stays empty, so it has
     * to be said out loud. Kept alongside [unresolved] for the same reason: it survives [resolving].
     */
    val warnings: List<UiDependencyWarning> = emptyList(),
)

/** A declared dependency the engine couldn't resolve, with the module that declares it and a why. */
data class UiUnresolvedDependency(
    val module: String,
    val coordinate: String,
    val reason: String,
)

/** A declared dependency that resolved to nothing useful, with the module that declares it and a why. */
data class UiDependencyWarning(
    val module: String,
    val coordinate: String,
    val message: String,
)

/** A dependency-declaring module for the screen's module switcher. */
data class UiDepModule(
    val name: String,
    val buildSystem: String,
    /** True when the module accepts Android archives (`.aar`) — i.e. it's an Android app/library module. */
    val acceptsAar: Boolean,
    val dependencyCount: Int,
)

/** A repository search hit, pre-judged for compatibility with the target module. */
/**
 * What one artifact search produced: the hits, and whether every index was unreachable.
 *
 * [indexUnavailable] is never true alongside hits — it means the search found nothing AND had nothing to
 * search, which is the one case the picker must not report as "no results".
 */
data class UiArtifactSearch(val hits: List<UiArtifactHit>, val indexUnavailable: Boolean = false)

data class UiArtifactHit(
    val coordinate: String,        // "group:name:version"
    val packaging: String,         // "jar" | "aar" | "pom" | …
    val compatible: Boolean,
    val incompatibleReason: String? = null,
)

/** What a node in the dependency graph *is* — drives its icon and the compatibility rules. */
enum class UiDepKind { Jar, Aar, Module, Sdk, Platform }

/**
 * One node in a module's dependency picture — a declared dependency or one pulled in transitively. The
 * graph/tree is reconstructed from [children] (the coordinates this node depends on); the same node list
 * backs the flat List view, the Tree view (expanding [declared] roots through [children]), and the Graph.
 */
data class UiDependencyNode(
    val coordinate: String,        // "group:name:version" (or the module name for a module dependency)
    val group: String,
    val name: String,
    val version: String,
    val kind: UiDepKind,
    /** True for a directly-declared dependency; false when it's only present transitively. */
    val declared: Boolean,
    /** The declared scope (e.g. `implementation`), for declared entries; null for transitives. */
    val scope: String? = null,
    val compatible: Boolean = true,
    val incompatibleReason: String? = null,
    /** Its `group:name` is requested at more than one version somewhere in the graph. */
    val inConflict: Boolean = false,
    /** A file-based local library (a jar/aar with no Maven coordinate) rather than a resolved artifact. */
    val local: Boolean = false,
    val children: List<String> = emptyList(),
    /** Declared transitive exclusions (`group:name`, `*` wildcards allowed). Only set on declared roots. */
    val exclusions: List<String> = emptyList(),
    /** Build-variant config this declaration is scoped to (e.g. `debug`); null = shared (all variants). */
    val variant: String? = null,
)

/** A resolved version clash: [artifact] (`group:name`) was requested at [requested]; [chosen] won. */
data class UiVersionConflict(val artifact: String, val requested: List<String>, val chosen: String)

/** One downloaded/cached version of a library artifact and the disk space [bytes] it occupies. Backs the
 *  Dependencies editor's "downloaded versions" list, where old ones can be deleted to reclaim storage. */
data class UiCachedVersion(val version: String, val bytes: Long)

/** Everything the Dependencies screen renders for one module. */
data class UiModuleDeps(
    val moduleName: String,
    val buildSystem: String,
    val acceptsAar: Boolean,
    /** Declared dependencies in declaration order (the List/Tree view roots). */
    val declared: List<UiDependencyNode>,
    /** Every node in the resolved graph (declared + transitive), deduplicated by coordinate. */
    val nodes: List<UiDependencyNode>,
    val conflicts: List<UiVersionConflict> = emptyList(),
    /** Each entry is a cycle expressed as a coordinate path (last == first). */
    val cycles: List<List<String>> = emptyList(),
    /** Coordinates that couldn't be resolved from any repository. */
    val unresolved: List<String> = emptyList(),
)

/** Outcome of an add: [success] + a human message (the reason, when blocked) + how many artifacts landed. */
data class UiAddResult(val success: Boolean, val message: String, val added: Int = 0)

/** A runnable/assemblable task offered by the Run picker. [group] buckets them (e.g. `run`, `android`). */
data class RunTaskOption(val id: String, val label: String, val group: String)

enum class RunStatus { Idle, Running, Succeeded, Failed }

enum class StepStatus { Pending, Running, Done, UpToDate, NoSource, Skipped, Failed }

data class BuildStepUi(val name: String, val status: StepStatus)

/**
 * A structured diagnostic streamed from a build tool (compiler / aapt2 / d8 / signer) while the build
 * runs — the build console's parallel to the editor's [UiDiagnostic]. [kind] is an open id (compiler /
 * resource / dex / packaging / …) driving the icon + grouping; [source] is the producing tool; [file]/
 * [line]/[column] point into the project when known (line/column 1-based, -1 when absent); [detail] is
 * extra context (a snippet or the raw tool line); [task] is the emitting build task.
 */
data class BuildDiagnosticUi(
    val severity: UiSeverity,
    val message: String,
    val kind: String = "generic",
    val source: String = "",
    val file: String? = null,
    val line: Int = -1,
    val column: Int = -1,
    val detail: String? = null,
    val task: String? = null,
)

/**
 * The kind of text in a [ConsoleChunk]: program output, user-typed input (echoed back), a runner notice, or what
 * the program wrote to its error stream. Crosses process boundaries by ordinal, so new kinds go at the end; a
 * reader that doesn't know one shows it as [OUTPUT].
 */
enum class ConsoleChunkKind { OUTPUT, INPUT, SYSTEM, ERROR }

/** A run of console text of one [kind]. Adjacent same-kind chunks are coalesced by the producer. */
data class ConsoleChunk(val text: String, val kind: ConsoleChunkKind)

/** Whether an interactive run is compiling, executing, or done. */
enum class RunPhase { Building, Running, Finished }

/**
 * Live state of an interactive console run (the full-screen Run terminal) — distinct from [BuildState]
 * (build steps/diagnostics): this is the program's own stdio + lifecycle. Null until a console run starts.
 * [id] changes per run (the UI keys navigation on it); [transcript] is the program's output interleaved
 * with echoed input; [acceptsInput] is true while the program is executing and can read stdin; [exitCode]
 * is set when it finishes (null if it never started — e.g. a compile failure).
 */
data class RunConsoleUi(
    val id: Int,
    val moduleName: String,
    val mainClass: String,
    val phase: RunPhase = RunPhase.Building,
    val transcript: List<ConsoleChunk> = emptyList(),
    val acceptsInput: Boolean = false,
    val exitCode: Int? = null,
    /** The latest frame of a windowed program's UI, or null for a console run (the common case). */
    val frame: RunFrameUi? = null,
)

/**
 * One frame of a windowed program: raw RGBA_8888 pixels, row-major, in the file at [path].
 *
 * A path rather than the bytes, and rather than a platform image type: the pixels come from another process
 * over the shared filesystem, and this type crosses into multiplatform UI code. [seq] increases monotonically,
 * so a screen redrawing slower than the program repaints can tell a new frame from the one it already drew.
 */
class RunFrameUi(val path: String, val width: Int, val height: Int, val seq: Long)

/** Severity of a [BuildLogLine] — drives the per-line color and the Log tab's level filter. */
enum class UiLogLevel { Debug, Info, Warn, Error }

/**
 * One line of the build's raw transcript (see [BuildState.log]) — the build console's structured log row.
 * [level] colors it and feeds the level filter; [task] is the build task that produced it (null for
 * engine/general lines) so the console can group output by task; [timeLabel] is the host-formatted local
 * time of day (e.g. `14:03:21.482`), empty when untimed.
 */
data class BuildLogLine(
    val message: String,
    val level: UiLogLevel = UiLogLevel.Info,
    val task: String? = null,
    val timeLabel: String = "",
    val timestampMs: Long = 0,
)

data class BuildState(
    val status: RunStatus = RunStatus.Idle,
    val moduleName: String = "",
    val steps: List<BuildStepUi> = emptyList(),
    /** The raw transcript, oldest first — leveled, time-stamped, and task-attributed (see [BuildLogLine]).
     *  The console groups it by task and filters by level/text; [diagnostics] is the structured layer over it. */
    val log: List<BuildLogLine> = emptyList(),
    /** Structured diagnostics, appended live as tools report them (see [BuildDiagnosticUi]). The raw text
     *  transcript still lives in [log]; this is the typed layer a UI groups, counts, and links from. */
    val diagnostics: List<BuildDiagnosticUi> = emptyList(),
    val elapsedMs: Long = 0,
    /** An informational notice shown above the step graph (e.g. the first-build dex-cache warning). */
    val banner: String? = null,
    /**
     * The user stopped this build or run. Its [status] still ends as [RunStatus.Failed], which everything that
     * waits for a build to finish relies on; this only changes how it reads ("Stopped", not "Failed").
     */
    val stopped: Boolean = false,
) {
    /**
     * The data-class equality, with each list's size compared before its elements. A StateFlow compares every
     * new state with the last, and the UI collects this one in several places on the main thread: element by
     * element, one appended log line cost a walk of the whole log in each, the stalls seen on long builds.
     * Lists of different sizes are never equal, so the answer is the same.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BuildState) return false
        return status == other.status && moduleName == other.moduleName && elapsedMs == other.elapsedMs &&
            stopped == other.stopped && banner == other.banner &&
            sameList(steps, other.steps) && sameList(log, other.log) && sameList(diagnostics, other.diagnostics)
    }

    override fun hashCode(): Int {
        var h = status.hashCode()
        h = 31 * h + moduleName.hashCode()
        h = 31 * h + steps.hashCode()
        h = 31 * h + log.hashCode()
        h = 31 * h + diagnostics.hashCode()
        h = 31 * h + elapsedMs.hashCode()
        h = 31 * h + (banner?.hashCode() ?: 0)
        h = 31 * h + stopped.hashCode()
        return h
    }

    private companion object {
        fun sameList(a: List<*>, b: List<*>): Boolean = a === b || (a.size == b.size && a == b)
    }
}

/**
 * One logcat-style line forwarded from a running (debug) app for the "Logcat" console tab. [level] colors it
 * and feeds the level filter (reusing [UiLogLevel]; a logcat Verbose folds to [UiLogLevel.Debug]); [tag] is
 * the logcat tag (or `System.out`/`AndroidRuntime`); [timeLabel] is the host-formatted local time of day.
 */
data class AppLogLineUi(
    val message: String,
    val level: UiLogLevel = UiLogLevel.Info,
    val tag: String = "",
    val pid: Int = 0,
    val tid: Int = 0,
    val timeLabel: String = "",
    val timestampMs: Long = 0,
)

/** Live app-log state for the Logcat tab: the recent [lines], whether an app is [connected], and which app. */
data class AppLogUi(
    val lines: List<AppLogLineUi> = emptyList(),
    val connected: Boolean = false,
    val packageName: String? = null,
) {
    /** The data-class equality with [lines]' sizes compared first; see [BuildState.equals]. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AppLogUi) return false
        return connected == other.connected && packageName == other.packageName &&
            (lines === other.lines || (lines.size == other.lines.size && lines == other.lines))
    }

    override fun hashCode(): Int {
        var h = lines.hashCode()
        h = 31 * h + connected.hashCode()
        h = 31 * h + (packageName?.hashCode() ?: 0)
        return h
    }
}

/** A running program asking permission for a guarded operation. [category] is a guard-category id
 *  (network / file_read / file_write / reflection / exec); [detail] is the concrete target (host/path/…). */
data class UiPermissionRequest(val id: Int, val category: String, val detail: String)

/** The user's answer to a [UiPermissionRequest]: deny, or allow for this one call / this run / always (persisted). */
enum class UiPermissionDecision { DENY, ALLOW_ONCE, ALLOW_RUN, ALLOW_ALWAYS }

// ---- AI agent DTOs ----

enum class UiAgentRole { USER, ASSISTANT }
enum class UiAgentPermissionMode { ASK_EACH, AUTO_ACCEPT, PLAN_ONLY }
enum class UiAgentToolStatus { RUNNING, OK, ERROR, DENIED }

/** One tool call in a streamed assistant turn, with its live status. [changes] are the files it changed, for
 *  an inline diff. */
data class UiAgentToolCall(
    val id: String,
    val title: String,
    val status: UiAgentToolStatus,
    val detail: String = "",
    val changes: List<UiAgentFileChange> = emptyList(),
    /** What the agent asked the tool for: the call's arguments as sent (JSON). */
    val input: String = "",
    /** What the tool gave back, as the agent read it (capped for size). */
    val output: String = "",
    /** What the agent was shown: a preview screenshot, an image it opened. */
    val images: List<UiAgentToolImage> = emptyList(),
)

/** An image a tool showed the agent, base64-encoded. */
data class UiAgentToolImage(val mediaType: String, val base64: String)

/**
 * One file's change, before and after (null = the file did not exist on that side). The UI renders the diff
 * itself. Very large files arrive truncated, so a diff of them is a preview, not a patch.
 */
data class UiAgentFileChange(val path: String, val before: String?, val after: String?)

enum class UiAgentAttachmentKind { IMAGE, FILE, SELECTION }

/**
 * Something attached to a user message. An [UiAgentAttachmentKind.IMAGE] carries [mediaType] + [base64] (already
 * downscaled by whoever picked it); a FILE carries [path]; a SELECTION carries [path], the selected [text] and its
 * 1-based [startLine]..[endLine]. [name] is the short label shown on the chip.
 */
data class UiAgentAttachment(
    val kind: UiAgentAttachmentKind,
    val name: String,
    val path: String? = null,
    val mediaType: String? = null,
    val base64: String? = null,
    val text: String? = null,
    val startLine: Int? = null,
    val endLine: Int? = null,
)

/** A file the composer can @-mention: [label] is shown, [insert] is what goes into the message after the `@`. */
data class UiAgentMention(val label: String, val insert: String, val detail: String = "")

/** A slash command the composer offers (`/name`). */
data class UiAgentCommand(val name: String, val description: String)

enum class UiAgentTodoStatus { PENDING, IN_PROGRESS, DONE }

/** One step of the agent's visible plan for the current task. */
data class UiAgentTodo(val content: String, val status: UiAgentTodoStatus)

/** A saved conversation, for the history list. */
data class UiAgentSessionSummary(val id: String, val title: String, val updatedAtMs: Long, val messageCount: Int)

/** A saved conversation in any project, for the AI tab's recent chats. */
data class UiAgentRecentChat(
    val projectRoot: String,
    val sessionId: String,
    val title: String,
    val updatedAtMs: Long,
    val messageCount: Int,
)

/**
 * What one turn cost. [input] is the prompt tokens the provider billed at full rate; [cacheRead] is the part it
 * served from its prompt cache (a fraction of that rate) and [cacheWrite] the part it wrote into the cache this
 * turn. A healthy agentic loop shows cacheRead growing turn over turn with input staying small — a run where
 * cacheRead stays at zero means something upstream is changing the prompt prefix and caching is doing nothing.
 */
data class UiAgentUsage(
    val input: Int = 0,
    val output: Int = 0,
    val cacheRead: Int = 0,
    val cacheWrite: Int = 0,
)

/**
 * One step of an assistant turn, in the order it happened. A turn that writes, calls tools, then writes again is
 * three segments, so the transcript can show it as it ran rather than all text after all tools. Consecutive tool
 * calls share one [Tools] segment, whose [Tools.ids] point into [UiAgentMessage.toolCalls].
 */
sealed interface UiAgentSegment {
    data class Text(val text: String) : UiAgentSegment
    data class Thinking(val text: String) : UiAgentSegment
    data class Tools(val ids: List<String>) : UiAgentSegment
}

/**
 * One chat message. Assistant messages stream: [text], [thinking], and [toolCalls] fill in as events arrive, and
 * [segments] records the order they arrived in. [text] and [thinking] stay the whole turn's text (steps separated by
 * a blank line), for copying and for anything that does not care about order.
 */
data class UiAgentMessage(
    val id: Long,
    val role: UiAgentRole,
    val text: String = "",
    val thinking: String = "",
    val toolCalls: List<UiAgentToolCall> = emptyList(),
    val streaming: Boolean = false,
    /** An error surfaced as a message bubble rather than a banner. */
    val isError: Boolean = false,
    /** When [isError], whether re-running the last turn is worth offering (a transient failure). */
    val canRetry: Boolean = false,
    /** Token and prompt-cache accounting for a finished assistant turn; null while streaming or unreported. */
    val usage: UiAgentUsage? = null,
    /** Images, files and selections the user attached to this message. */
    val attachments: List<UiAgentAttachment> = emptyList(),
    /** While the run is paused for a rate limit or pacing, when it resumes (epoch ms) and why; null otherwise. */
    val waitUntilMs: Long? = null,
    val waitReason: String = "",
    /** When [isError] came from a model the account cannot use, a model that should work instead. */
    val suggestedModel: String? = null,
    /** Set on a message that is only a note that the chat moved to another model. */
    val modelSwitch: UiAgentModelSwitch? = null,
    /** On a user message: the files the agent changed while answering it can be reverted ([AgentService.undoTurn]). */
    val canUndo: Boolean = false,
    /** On a user message: its changes were reverted. */
    val undone: Boolean = false,
    /** The turn's steps in order. Empty for a message saved before steps were recorded, or one with only text. */
    val segments: List<UiAgentSegment> = emptyList(),
)

/** The observable chat transcript. */
data class UiAgentChatState(
    val messages: List<UiAgentMessage> = emptyList(),
    val busy: Boolean = false,
    /** Attachments queued for the next message (from the composer or an editor action like "Ask AI"). */
    val pendingAttachments: List<UiAgentAttachment> = emptyList(),
    /** The agent's current plan, as it last reported it. */
    val todos: List<UiAgentTodo> = emptyList(),
    /** The saved conversation this transcript belongs to, or null before the first message. */
    val sessionId: String? = null,
    /**
     * A new-app conversation that has not created its project yet (see [AgentService.startNewApp]): the agent can
     * only choose a template and create the project, and nothing is saved until it has.
     */
    val creatingApp: Boolean = false,
)

data class UiAgentModel(val id: String, val displayName: String)
data class UiAgentProvider(
    val id: String,
    val displayName: String,
    val models: List<UiAgentModel>,
    val defaultModel: String,
    /** The user's stored API key for this provider (shown masked + editable in the key manager). */
    val apiKey: String = "",
    /** Further keys, tried in order when [apiKey] (or the key before) hits a limit or is rejected. */
    val backupKeys: List<String> = emptyList(),
    /** The key field's hint (the shape of this provider's keys), or blank. */
    val keyPlaceholder: String = "",
    /** Where the user creates a key for this provider, or null. */
    val keyUrl: String? = null,
)

/** Provider/model selection and permission mode, for the chat drawer header, key manager, and settings. */
data class UiAgentConfig(
    val providers: List<UiAgentProvider> = emptyList(),
    val selectedProvider: String = "",
    val model: String = "",
    val configured: Boolean = false,
    val mode: UiAgentPermissionMode = UiAgentPermissionMode.ASK_EACH,
    /** For the "Custom gateway" (OpenAI-compatible) entry: its base URL and model name. */
    val gatewayBaseUrl: String = "",
    val gatewayModel: String = "",
    /** An optional extra CA certificate (PEM) to trust for the gateway endpoint — for a custom host behind a
     *  private/regional CA not in the system trust store (e.g. GigaChat's Russian Trusted Root CA). */
    val gatewayCaCert: String = "",
    /** The reasoning levels the current model accepts, lowest first; empty when it has no such setting. */
    val effortLevels: List<String> = emptyList(),
    /** The level in force for the current model, or blank to leave it to the provider. */
    val effort: String = "",
    /** Models to move on to, in order, when the chosen one cannot answer. */
    val fallbacks: List<UiAgentFallback> = emptyList(),
)

/** One entry of the fallback list: a model of a configured provider. */
data class UiAgentFallback(val providerId: String, val model: String)

/**
 * The chat moved from one model to another, because [reason] (an error kind such as `RATE_LIMIT`, or blank when the
 * chosen model simply came back).
 */
data class UiAgentModelSwitch(val from: String, val to: String, val reason: String = "")

/** A pending write-permission prompt (ASK_EACH mode). [changes] previews what the call would do, when known. */
data class UiAgentPermissionRequest(
    val id: Int,
    val tool: String,
    val summary: String,
    val path: String?,
    val changes: List<UiAgentFileChange> = emptyList(),
)

enum class UiAgentPermissionDecision { DENY, ALLOW_ONCE, ALLOW_SESSION }

/**
 * An unexpected error surfaced as a non-fatal dialog (IntelliJ "Internal Error" style). [title] is a short
 * heading (the exception type), [message] a one-line summary, [detail] the full stack trace text for the
 * expandable section (local display only — what we *send* for analytics is separately scrubbed), and
 * [timeLabel] when it happened. [id] round-trips back through [IdeBackend.dismissError].
 */
data class UiError(
    val id: Int,
    val title: String,
    val message: String,
    val detail: String,
    val timeLabel: String,
)

/** State of one unit of indexing work, mirrored from the engine for the index-status dialog. */
enum class IndexWorkState { PENDING, ACTIVE, DONE }

/** One unit of indexing work shown in the index-status dialog: a library/SDK artifact, or the source file
 *  currently being scanned. */
data class IndexWorkItem(val label: String, val state: IndexWorkState = IndexWorkState.PENDING)

/** One indexer's contribution to the current/last build, mirrored from the engine for the index-status
 *  dialog: cumulative time spent in that index and the entries it produced. [id] is the stable index-kind
 *  identifier (e.g. `java.classNames`), never a file/project name. */
data class IndexerUiStat(val id: String, val indexMs: Long, val entries: Long)

/** Aggregate stats for the last completed index build, mirrored from the engine for the index-status dialog. */
data class IndexUiBuildStats(
    val libMs: Long = 0,
    val sourceMs: Long = 0,
    val artifacts: Int = 0,
    val artifactsBuilt: Int = 0,
    val artifactsReused: Int = 0,
    val sourceFiles: Int = 0,
    val sourceParsed: Int = 0,
)

data class IndexUiStatus(
    val building: Boolean = false,
    val message: String = "",
    val fraction: Double = -1.0,
    /** The phase currently running ("Libraries & SDK", "Project source"), for the index-status dialog. */
    val phase: String = "",
    /** The worklist for the index-status dialog (library/SDK artifacts + the current source file). Empty when idle. */
    val items: List<IndexWorkItem> = emptyList(),
    /** Units finished / total in the current phase (0 total ⇒ unknown). */
    val processed: Int = 0,
    val total: Int = 0,
    /** Per-indexer time/entry breakdown (slowest first). Grows live during a build; stays populated with the
     *  last build's breakdown when idle. */
    val breakdown: List<IndexerUiStat> = emptyList(),
    /** Aggregate stats for the last completed build (non-null once one has finished). */
    val stats: IndexUiBuildStats? = null,
)

/** A search hit. For go-to-symbol [filePath]/[offset] are set (navigable); for members they're null. */
data class SymbolHit(
    val name: String,
    val detail: String,
    val kind: String,
    val filePath: String? = null,
    val offset: Int? = null,
)

/** Find-in-files options. Default is a case-insensitive literal substring search. */
data class UiSearchOptions(
    val caseSensitive: Boolean = false,
    val wholeWord: Boolean = false,
    val regex: Boolean = false,
)

/**
 * One full-text match: [filePath]/[fileName] for grouping, the 1-based [line]/[col], the matched line's
 * [lineText] with the hit at `[matchStart, matchEnd)` (column indices into [lineText]), and the absolute
 * document [offset] the editor navigates to.
 */
data class UiTextMatch(
    val filePath: String,
    val fileName: String,
    val line: Int,
    val col: Int,
    val lineText: String,
    val matchStart: Int,
    val matchEnd: Int,
    val offset: Int,
)

// ---- module-configuration DTOs (the Module Settings editor) ----

/** A configurable module for the settings screen's switcher. */
data class UiModuleRef(val name: String, val typeDisplay: String)

/** A Maven repository libraries resolve from. [builtin] repos (Maven Central, Google) can't be removed. */
data class UiRepository(val name: String, val url: String, val builtin: Boolean)

/**
 * A module type a new module can be created as, for the New-Module dialog. [defaultFacets] are the
 * starter facet panels (codec-derived, editable) the dialog prefills; [languageLevels] are the selectable
 * Java levels with [defaultLanguageLevel] preselected.
 */
data class UiModuleTypeOption(
    val id: String,
    val displayName: String,
    val languageLevels: List<String>,
    val defaultLanguageLevel: String,
    val defaultFacets: List<UiFacetConfig>,
)

/**
 * The editable configuration of one module. [facets] is rendered as one collapsible panel each; its
 * [UiConfigField]s are derived from the facet codec's value shape, so the renderer is generic.
 */
data class UiModuleConfig(
    val name: String,
    val typeId: String,
    val typeDisplay: String,
    val languageLevel: String,
    /** The selectable language-level options (enum names). */
    val languageLevels: List<String>,
    val outputDir: String,
    val sourceSets: List<UiSourceSetInfo>,
    val facets: List<UiFacetConfig>,
    /** The console Run configuration (which main class to launch), or null for a module that runs through
     *  the APK pipeline rather than a `main` (Android app/library). */
    val runConfig: UiRunConfig? = null,
    /** The module's explicit platform-SDK override name, or "" when it follows the module-type default. This
     *  is what determines whether a Java/Kotlin module compiles/completes against the core-Java platform or
     *  the Android SDK — the fix for a console app pulling in `android.*`. */
    val platformSdk: String = "",
    /** The platform SDK actually in effect (the override, or the type default when none). For display so the
     *  "Auto" option can show what it resolves to. */
    val resolvedSdk: String = "",
    /** The platform SDKs installed in the workspace, offered in the picker (plus an implicit "Auto"). */
    val availableSdks: List<UiSdkOption> = emptyList(),
    /** Set when an Android module's compileSdk has no installed platform, so it compiles and completes
     *  against another level; the screen points at the SDK Manager. */
    val missingPlatform: UiMissingPlatform? = null,
    /**
     * A Kotlin Multiplatform module's targets (`android`, `jvm`) and the one it is shaped for, when it records more
     * than one. Switching applies to every multiplatform module of the project (see `ProjectService.setKmpTarget`).
     */
    val kmpTargets: List<String> = emptyList(),
    val kmpActiveTarget: String? = null,
    /** Features this module does not have yet that Module Settings can add (see `ModuleService.addModuleFeature`). */
    val addableFeatures: List<UiModuleFeature> = emptyList(),
)

/** A feature a module can gain from Module Settings: [id] goes back to `addModuleFeature`. */
data class UiModuleFeature(val id: String, val title: String, val description: String)

/** An Android module's compileSdk ([compileSdk]) is not installed, so it uses the [usedLevel] platform. */
data class UiMissingPlatform(val compileSdk: Int, val usedLevel: Int)

/** A selectable platform SDK: [name] is the value persisted to `module.toml`, [label] the display text. */
data class UiSdkOption(val name: String, val label: String)

data class UiSourceSetInfo(val name: String, val scope: String, val roots: List<String>)

/**
 * A console (Java/Kotlin) module's Run configuration. [mainClass] is the user's override (empty = auto-detect);
 * [detectedMainClasses] are the entry points found in the module's sources (offered as a picker); [autoDetected]
 * is the one used when no override is set (shown as the field's placeholder), or null when none was found.
 */
data class UiRunConfig(
    val mainClass: String,
    val detectedMainClasses: List<String>,
    val autoDetected: String?,
)

/** One facet panel (e.g. the `[android]` table) with a generic, codec-derived field list. */
data class UiFacetConfig(val table: String, val title: String, val fields: List<UiConfigField>)

/** A configurable field, typed by the underlying value so the UI picks the right control. */
sealed interface UiConfigField {
    val key: String
    val label: String

    data class Text(override val key: String, override val label: String, val value: String) : UiConfigField
    data class Bool(override val key: String, override val label: String, val value: Boolean) : UiConfigField
    data class Number(override val key: String, override val label: String, val value: Long) : UiConfigField
    data class StringList(override val key: String, override val label: String, val values: List<String>) : UiConfigField
    /** A repeatable inline-table list (Android build types / product flavors): each row is its own field list. */
    data class TableList(override val key: String, override val label: String, val rows: List<List<UiConfigField>>) : UiConfigField
}

/**
 * The changes to persist. [facetValues] maps a facet table (e.g. `"android"`) to the full value map the
 * facet codec decodes — the UI rebuilds it from the (possibly edited) [UiConfigField]s.
 */
data class UiModuleConfigEdit(
    val languageLevel: String? = null,
    val facetValues: Map<String, Map<String, Any?>> = emptyMap(),
    /** The console Run main-class override to persist: null = leave unchanged, blank = clear (auto-detect),
     *  otherwise the FQN to launch. */
    val mainClass: String? = null,
    /** The platform-SDK override to persist: null = leave unchanged, blank = clear (follow the module-type
     *  default), otherwise the SDK name to pin. */
    val platformSdk: String? = null,
)

data class UiConfigResult(val success: Boolean, val message: String)

/**
 * A module's current app identity, the starting values of the rename-package-and-app-name refactor.
 * [packageName] is the Android namespace, or for another module the package its sources share; null when
 * there is none to rename. [appName] is the launcher label's text, null when the module has none.
 * [applicationId] is the app's id as built (null for a non-app module).
 */
data class UiAppIdentity(
    val module: String,
    val packageName: String?,
    val appName: String?,
    val applicationId: String?,
)

/** A rename of [module]'s package and/or app name. A null field leaves that part alone. [changeApplicationId]
 *  moves the app's id with the package; off, the app keeps the id it has. */
data class UiAppRenameRequest(
    val module: String,
    val newPackage: String?,
    val newAppName: String?,
    val changeApplicationId: Boolean = true,
)

/** What a rename would do: [files] (workspace-relative) that change, [moved] of them by changing directory,
 *  and [notes] the user should read first. [error] set means the request can't run, and nothing else is. */
data class UiAppRenamePreview(
    val error: String? = null,
    val files: List<String> = emptyList(),
    val moved: Int = 0,
    val notes: List<String> = emptyList(),
)

/** A finished rename. [movedPaths] maps each moved file's old absolute path to its new one, so open editor
 *  tabs can follow. */
data class UiAppRenameResult(
    val success: Boolean,
    val message: String,
    val movedPaths: Map<String, String> = emptyMap(),
)

/**
 * The Android `buildFeatures` of one module — the toggles shown on the Build Features tab. Null when the
 * module is not an Android module (the tab then explains build features apply only to Android modules).
 */
data class UiBuildFeatures(val moduleName: String, val features: List<UiBuildFeature>)

/** One toggleable build feature. [note] is an optional aside (e.g. that enabling it adds dependencies). */
data class UiBuildFeature(
    val id: String,
    val title: String,
    val description: String,
    val enabled: Boolean,
    val note: String? = null,
)

/**
 * The Kotlin compiler plugins available to one module — the toggles shown on the Compiler plugins tab (Compose,
 * Kotlin Serialization, Parcelize). Null when the module is not an Android module (compiler plugins are wired
 * through the Android build today). Enabling one persists the enable-state and adds its runtime dependency.
 */
data class UiCompilerPlugins(val moduleName: String, val plugins: List<UiCompilerPlugin>)

/**
 * One toggleable compiler plugin. [applied] reflects whether the plugin currently activates for the module's
 * classpath (a plugin auto-applies once its runtime is present, so an enabled plugin whose dependency resolved
 * shows applied). [note] is an optional aside (e.g. that it auto-applies from the classpath).
 */
data class UiCompilerPlugin(
    val id: String,
    val title: String,
    val description: String,
    val enabled: Boolean,
    val applied: Boolean,
    val note: String? = null,
)

/**
 * A toolchain problem that will break the build for a module, surfaced as an editor banner rather than left to
 * appear as a wall of errors in generated code.
 *
 * Today's only source is a bundled KSP processor whose generated code needs a newer runtime than the module
 * declares: the IDE always runs the processor version it ships (executed code cannot be downloaded), so the
 * two have to agree. [fixLabel] describes the version change that resolves it ("Update x to 2.60.1", or
 * "Downgrade" when the module pins something newer than the IDE bundles) and [detail] explains why.
 *
 * [acceptable] means the user may choose to build anyway: the IDE stops blocking source generation and reports
 * the problem once per build instead. That is not a fix, and the compile is still expected to fail.
 */
data class UiToolchainWarning(
    val id: String,
    val moduleName: String,
    val title: String,
    val detail: String,
    val fixLabel: String? = null,
    val acceptable: Boolean = true,
)

/**
 * A module's Android packaging options (AGP's `packaging { }`) — the merge rules the user configures for
 * how Java resources + native libraries with the same archive path are combined. Null when the module is
 * not Android. [defaultResourceExcludes]/[defaultResourceMerges] are AGP's always-applied defaults, shown
 * read-only so the user sees what is already dropped/merged out of the box.
 */
data class UiPackagingOptions(
    val moduleName: String,
    val resources: UiPackagingRules,
    val jniLibs: UiPackagingRules,
    val defaultResourceExcludes: List<String>,
    val defaultResourceMerges: List<String>,
    /** AGP's `androidResources.noCompress`: file suffixes (`tflite`, `.bin`) packaged uncompressed. */
    val noCompress: List<String> = emptyList(),
    /** The suffixes that are never compressed whatever the module says (images, audio, video, `.tflite`). */
    val defaultNoCompress: List<String> = emptyList(),
)

/** The editable glob-pattern lists for one packaging category. [merges] is unused for native libs (binary). */
data class UiPackagingRules(
    val excludes: List<String> = emptyList(),
    val pickFirsts: List<String> = emptyList(),
    val merges: List<String> = emptyList(),
)

// ---------------------------------------------------------------------------
// Signing keystores
// ---------------------------------------------------------------------------

/** A registered signing keystore, with a best-effort summary of its key certificate (null if unreadable). */
data class UiKeystore(
    val id: String,
    val name: String,
    val fileName: String,
    val keyAlias: String,
    val certSubject: String?,
    val sha256: String?,
    val validUntilEpochMs: Long?,
    /** The key certificate's SHA-1, colon-separated like [sha256]: Firebase and Google sign-in ask for both. */
    val sha1: String? = null,
)

/** One certificate inside a keystore (owner/issuer, validity window, fingerprints). */
data class UiKeystoreCert(
    val alias: String,
    val subject: String,
    val issuer: String,
    val validFromEpochMs: Long,
    val validUntilEpochMs: Long,
    val sha1: String,
    val sha256: String,
)

/**
 * The fields for creating a new keystore (keypair + self-signed cert). Only [commonName] is required.
 * PKCS12 uses one password for both the store and the key, so [storePass] is it.
 */
data class UiKeystoreSpec(
    val name: String,
    val storePass: String,
    val keyAlias: String,
    val commonName: String,
    val organization: String? = null,
    val organizationalUnit: String? = null,
    val locality: String? = null,
    val state: String? = null,
    val country: String? = null,
    val validityYears: Int = 25,
)

data class UiKeystoreResult(val success: Boolean, val message: String, val keystoreId: String? = null)

/** A build type and the keystore assigned to sign it (null keystoreId ⇒ the default debug keystore). */
data class UiSigningAssignment(val buildType: String, val keystoreId: String?, val keystoreName: String?)

/** A module's per-build-type signing assignments plus the keystores available to assign. Null ⇒ not Android. */
data class UiSigningAssignments(
    val moduleName: String,
    val keystores: List<UiKeystore>,
    val assignments: List<UiSigningAssignment>,
)

/**
 * A keep-rule file an Android build type references that is module-relative and missing on disk (so R8
 * skips it). [buildType] is the build type that names it, [entry] the path as written in the model, and
 * [consumer] true when it came from `consumerProguardFiles` (an AAR-export rule) rather than `proguardFiles`.
 */
data class UiMissingProguardFile(val buildType: String, val entry: String, val consumer: Boolean)

data class ProjectInfo(
    val name: String,
    val rootPath: String,
    val moduleCount: Int,
    /** True when the project was imported from Gradle and runs in compatibility mode (may not be fully supported). */
    val compatibility: Boolean = false,
    /** True for an Android project; the picker asks the backend for its launcher icon (see [ProjectService.projectIcon]). */
    val isAndroid: Boolean = false,
    /** Epoch-ms of the last time the user opened this project (0 = unknown). The picker lists most-recent
     *  first and shows a relative "opened …" label. */
    val lastOpened: Long = 0L,
    /** True when the project was adopted from a folder no build system recognized (a clone), so it holds
     *  files the user can edit but nothing that can be built. See [UiUnrecognizedProject]. */
    val unrecognized: Boolean = false,
)

/** Options chosen in the Export-project screen (see [ProjectService.exportProject]). */
data class UiExportOptions(
    /** Bundle the resolved dependencies into the package so the recipient can build offline. */
    val bundleDependencies: Boolean = false,
    /** Optional author credited in the package manifest (not persisted into the project model). */
    val author: String = "",
    /** Optional description shown in the recipient's import preview. */
    val description: String = "",
    /** The modules to package, by name; null (the default) packages all of them. The screen keeps this
     *  dependency-closed — see [UiExportModule.dependsOn]. */
    val includedModules: Set<String>? = null,
    /** Image files to embed as preview screenshots, in display order. */
    val screenshotPaths: List<String> = emptyList(),
)

/**
 * One module the export screen offers to include, with the share of the package it accounts for and the
 * modules it needs. Dropping a module from an export has to drop everything in [dependsOn]'s reverse
 * direction too, or the recipient imports a project that can't build.
 */
data class UiExportModule(
    val name: String,
    /** Module type id (`android-app`, `java-lib`, ...); the screen maps it to a label. */
    val typeId: String,
    /** Directory relative to the project root (`""` at the root). */
    val path: String,
    val fileCount: Int,
    val sizeBytes: Long,
    /** Names of the modules this one depends on. */
    val dependsOn: List<String> = emptyList(),
)

/** What the export screen shows before packaging (see [ProjectService.exportPlan]): the project's modules
 *  and the extra bytes bundling the resolved dependencies would add. */
data class UiExportPlan(
    val modules: List<UiExportModule> = emptyList(),
    val bundledDepsBytes: Long = 0L,
)

/**
 * A finished Gradle export (see [ProjectService.exportGradleProject]): the archive that was written, and
 * the best-effort [notes] the render collected. A note names something the project model holds that Gradle
 * expresses differently or not at all (a signing config kept in the app keystore registry, a bundled
 * annotation processor, a library with no Maven coordinate), so the user learns what to finish by hand
 * instead of discovering it at the first sync. The same notes are written into the archive's
 * `GRADLE-EXPORT.md`.
 */
data class UiGradleExport(val path: String, val notes: List<String> = emptyList())

/** One file listed in an import preview's peek (path relative to the project root). */
data class UiPackagedEntry(val path: String, val sizeBytes: Long)

/**
 * One module inside a package being previewed for import: what it is and how much of the package it is.
 * [fileCount]/[sizeBytes] are 0 when the package predates the manifest carrying them and its layout didn't
 * let them be reconstructed — the screen then shows the module without numbers.
 */
data class UiPackagedModule(
    val name: String,
    val typeId: String,
    val fileCount: Int,
    val sizeBytes: Long,
)

/**
 * What a `.caproj` package contains, read for the import preview before it is extracted (see
 * [ProjectService.previewImportPackage]). [icon] reuses the picker's [UiProjectIcon] so the preview renders
 * it identically; a null [icon] falls back to the name-gradient tile. [compatible] is false when the package
 * format is newer than this build understands, with the reason in [incompatibleReason].
 */
data class UiImportPreview(
    val name: String,
    val description: String,
    val author: String,
    val createdBy: String,
    val isAndroid: Boolean,
    val packageName: String?,
    val moduleCount: Int,
    val modules: List<UiPackagedModule>,
    val fileCount: Int,
    val uncompressedSizeBytes: Long,
    val hasBundledDeps: Boolean,
    val icon: UiProjectIcon?,
    val files: List<UiPackagedEntry>,
    val compatible: Boolean,
    val incompatibleReason: String? = null,
    /** Explore screenshots embedded in the package (raster bytes), in display order; empty when none. */
    val screenshots: List<ByteArray> = emptyList(),
)

/**
 * Details of a **compatibility-mode** project (see [ProjectService.compatibilityInfo]): one whose model is read
 * from a foreign build system's files (Gradle, Amper, or one a plugin contributes). The files were read
 * statically, not evaluated, so its model is a best-effort approximation: builds and dependency resolution may
 * fail, and versions/config the reader couldn't extract are listed in [notes].
 */
data class UiCompatibilityInfo(
    val summary: String,
    val notes: List<String> = emptyList(),
    /** True when a watched build file changed since the last sync, so the model is out of date. */
    val syncNeeded: Boolean = false,
    /**
     * For a Kotlin Multiplatform project whose modules could be imported for either Android or the JVM:
     * which one they are, `"android"` or `"jvm"`. Null when the project has no such choice. Changed with
     * [ProjectService.setKmpTarget].
     */
    val kmpTarget: String? = null,
    /** The build system the model is read from, as the importer names it ("Gradle", "Amper", "Python"). */
    val buildSystem: String = "Gradle",
    /**
     * True when the project can be converted to a native one ([ProjectService.convertToNative]). Only a Gradle
     * import can: converting moves the Gradle build files aside, and for any other build system there is
     * nothing it would move, so the importer would keep claiming the folder and the mode would come straight back.
     */
    val canConvert: Boolean = true,
)

/**
 * Details of a project adopted from a folder no build system recognized: a clone (or other import) that is
 * neither a CodeAssist workspace nor anything an importer claims. The files are open for editing, but the
 * project has no modules, so building, running and code analysis have nothing to work from until the user
 * sets one up. [origin] is where the folder came from (a clone URL), or blank when it was not recorded.
 */
data class UiUnrecognizedProject(val summary: String, val origin: String = "")

/** The result of re-syncing a project from its build files (see [ProjectService.syncProject]). */
data class UiSyncResult(val ok: Boolean, val message: String, val notes: List<String> = emptyList())

/**
 * The result of converting a Gradle compatibility-mode project to a native CodeAssist project — or reverting
 * one (see [ProjectService.convertToNative]/[ProjectService.revertToGradle]). [canRevert] is true after a
 * successful convert (the Gradle files were backed up and can be restored).
 */
data class UiConvertResult(val ok: Boolean, val message: String, val canRevert: Boolean = false)

/** How the project tree is shaped — a curated module view, or the raw filesystem (see [IdeBackend.fileTree]). */
enum class TreeViewMode { Project, AllFiles }

/** The kind of content/source root the user can add to a module (maps to a backend `ContentRole`). */
enum class UiSourceRootRole { Source, Resource, AndroidRes, Assets, Aidl, JniLibs }

/**
 * What a source set holds, which decides how it builds: [Main] code goes into the module's output, [Test] code
 * is compiled apart from it against the test classpath and is what the test runner discovers. Maps to the
 * set's `scope` in `module.toml` (`IMPLEMENTATION` / `TEST_IMPLEMENTATION`).
 */
enum class UiSourceSetScope {
    Main, Test;

    companion object {
        /** The persisted scope name a [UiSourceSetInfo] carries, read as Main or Test. */
        fun of(scopeName: String): UiSourceSetScope =
            if (scopeName.equals("TEST_IMPLEMENTATION", ignoreCase = true)) Test else Main

        /** The scope a new set named [setName] most likely wants: `test`, `testDebug`, `androidTest`,
         *  `commonTest`, `integrationTest` are tests, anything else is main code. */
        fun suggestedFor(setName: String): UiSourceSetScope {
            val n = setName.trim()
            return if (n.startsWith("test") || n.endsWith("Test") || n.startsWith("androidTest")) Test else Main
        }
    }
}

/**
 * A typed source-file template the file-tree "New" submenu can scaffold. The prefix names the language
 * (Java → `.java`, Kotlin → `.kt`); the backend prepends the package resolved from the target directory.
 */
enum class UiNewFileTemplate {
    JavaClass, JavaInterface, JavaEnum, JavaAbstractClass, JavaAnnotation,
    KotlinFile, KotlinClass, KotlinInterface, KotlinDataClass, KotlinEnum, KotlinObject,
    AidlInterface, AidlParcelable,
}

/** Structural role of a tree node. The *icon* is chosen separately via [TreeNode.iconId]. */
enum class NodeKind { Workspace, Module, SourceRoot, Package, Folder, File }

enum class GitStatus { Added, Modified, Deleted, Untracked }

data class TreeNode(
    val id: String,
    val name: String,
    val kind: NodeKind,
    /** Absolute path if this node is an openable file; null for grouping nodes. */
    val filePath: String?,
    /** Icon id resolved by the UI's `TreeIcons` registry (e.g. `java`, `sourceset.android-res`, `package`). */
    val iconId: String = "file",
    val children: List<TreeNode> = emptyList(),
    val gitStatus: GitStatus? = null,
    /** The owning Java/Kotlin source root, for `SourceRoot`/`Package` nodes; null elsewhere. New-file targets. */
    val sourceRootPath: String? = null,
    /**
     * For a (possibly compacted) `Package` node, one entry per package level — its dotted package name and
     * directory — so a New-Class action can target any intermediate level (e.g. `com.tyron` inside a
     * collapsed `com.tyron.codeassist`). Empty for every other kind of node: only packages inside a source
     * root are compacted, never a plain folder.
     */
    val packageSegments: List<PackageSegment> = emptyList(),
    /**
     * For an Android `res/` folder node (or the `res/` root): the directory a new XML resource would be
     * created in. Non-null marks an XML new-file target — the counterpart to [sourceRootPath] for Java.
     */
    val resDirPath: String? = null,
    /**
     * For a node inside an `aidl/` source root (the root, a package under it, or a file beside one): the
     * root itself. AIDL is package-structured like Java, so those nodes also carry [sourceRootPath]; this
     * is what tells the "New ▸" menu to offer an AIDL interface rather than a Java class.
     */
    val aidlRootPath: String? = null,
    /**
     * When non-null, opening this node opens the Module Settings editor for the named module instead of a
     * text editor — set on a `module.toml` file (and the module node itself). The host only sets it for a
     * module that actually resolves, so the UI can route on it without re-validating.
     */
    val moduleConfigName: String? = null,
    /**
     * The on-disk directory this node represents (workspace/module/source-root/package/folder), so the UI
     * can create a new file or folder *anywhere* in the tree — into this dir for a directory node, or into a
     * file node's parent. Null only when no directory applies.
     */
    val dirPath: String? = null,
    /**
     * An optional rendering hint that dims/recolors the row, IntelliJ-style. Currently `"excluded"` — used
     * for derived build output (the curated *build outputs* node, the raw `build/` dir and everything under
     * it) so it reads as generated-not-source. Null = the default appearance.
     */
    val styleHint: String? = null,
)

/**
 * One level of a compacted package row: its cumulative dotted package ([packageName], like `com.example`) and
 * the [dirPath] backing it.
 */
data class PackageSegment(val packageName: String, val dirPath: String)

/**
 * The node ids a tree opens with before the user has expanded anything: the workspace, each module, each source
 * root, and the plain folders on the way down to a source root (`src`, `main`), so a fresh project shows its
 * sources rather than a column of closed folders. A dimmed output folder stays closed even when a generated root
 * sits inside it, as it does in IntelliJ. Packages and the rest stay closed.
 */
fun defaultExpandedTreeIds(root: TreeNode): Set<String> {
    val out = HashSet<String>()
    // Returns whether [n] is or holds a source root.
    fun walk(n: TreeNode): Boolean {
        val isRoot = n.kind == NodeKind.SourceRoot
        var holdsRoot = false
        // Below a source root there are only packages and folders of that root; no further roots to find.
        if (!isRoot) for (c in n.children) if (walk(c)) holdsRoot = true
        val open = when (n.kind) {
            NodeKind.Workspace, NodeKind.Module, NodeKind.SourceRoot -> true
            NodeKind.Folder -> holdsRoot && n.styleHint != "excluded"
            else -> false
        }
        if (open) out.add(n.id)
        return isRoot || holdsRoot
    }
    walk(root)
    return out
}

/**
 * One entry in the mobile move/copy directory browser: a subdirectory to descend into ([isDirectory] true)
 * or a file shown for context. [iconId] resolves via the UI's `TreeIcons` registry (e.g. `folder`, `java`).
 */
data class UiDirEntry(val name: String, val path: String, val isDirectory: Boolean, val iconId: String = "file")

enum class UiCompletionKind {
    Class, Interface, Enum, AnnotationType, Record,
    Method, Constructor, Field, EnumConstant,
    Variable, Parameter, TypeParameter,
    Package, Keyword, Snippet,
    /** A word lifted from the current buffer (hippie/word completion). */
    Word,
}

data class UiCompletionItem(
    val label: String,
    val insertText: String,
    val detail: String?,
    /** Right-aligned origin shown on the row: a type's package, or a member's declaring class. Null hides it. */
    val container: String? = null,
    /** Documentation (javadoc) for the side doc panel; null when none is known. */
    val documentation: String? = null,
    val kind: UiCompletionKind,
    val sortPriority: Int,
    /** Extra edits to apply on accept beyond the main insertion — e.g. an auto-`import`. */
    val additionalEdits: List<UiTextEdit> = emptyList(),
    /** Where the caret lands after accept, relative to [insertText]; null ⇒ end of the insertion. */
    val caret: UiCaret? = null,
    /**
     * Present for snippet/postfix items: tab stops to step through after the [insertText] is inserted, all
     * offsets relative to it. When set the editor drives a snippet session (Tab/Shift-Tab/Escape) instead of
     * just placing [caret]; [caret] still holds a sensible fallback (the first stop) for callers that don't.
     */
    val snippet: UiSnippet? = null,
    /** What follows this item as a finished call argument, typed or stepped over when Tab accepts it. */
    val argumentTail: UiArgumentTail? = null,
)

/** What comes after a finished call argument: a comma and the next one, or the call's closing parenthesis. */
enum class UiArgumentTail { Comma, CloseParen }

/** A snippet to drive after accept: ordered tab [stops] (offsets relative to the inserted text) + the final
 *  caret. A stop with more than one range is linked (mirrored) — the same placeholder in several places. */
data class UiSnippet(val stops: List<UiSnippetStop>, val finalCaretOffset: Int)

/** One tab stop: [index] (0 = final caret, otherwise visit order), its [ranges] (>1 ⇒ linked), and any
 *  choice [choices] to offer. Each range is `[start, end)` relative to the inserted text. */
data class UiSnippetStop(val index: Int, val ranges: List<UiTextRange>, val choices: List<String> = emptyList())

/** A half-open `[start, end)` span. */
data class UiTextRange(val start: Int, val end: Int)

/** A text edit: replace [start]..[end] with [newText]. */
data class UiTextEdit(val start: Int, val end: Int, val newText: String)

/**
 * What a code action produced: the edits for the buffer it was invoked in, and the edits it makes to OTHER
 * files, keyed by absolute path.
 *
 * The split is the two ways an edit has to be applied. [focal] goes through the editor session, so it lands
 * in the same undo step as typing and the caret can be placed against it. [others] goes through the
 * multi-file writer, which edits an open tab in place and writes a closed file through.
 *
 * [others] used to be discarded at this boundary: the round trip returned a flat edit list, so a fix that
 * touched a second file half-applied with no error and no log. None of the built-in fixes do it, which is
 * why it went unnoticed, and it is the ordinary case for a plugin's.
 */
data class UiActionEdits(
    val focal: List<UiTextEdit> = emptyList(),
    val others: Map<String, List<UiTextEdit>> = emptyMap(),
) {
    val isEmpty: Boolean get() = focal.isEmpty() && others.values.all { it.isEmpty() }
}

/**
 * Post-accept caret placement, neutral to the language that produced it: put the caret [offset] chars into
 * the inserted text and, if [selectionLength] > 0, select that many chars from there (a placeholder to
 * overtype). The editor clamps both into the inserted range.
 */
data class UiCaret(val offset: Int, val selectionLength: Int = 0)

/** Items already ranked; [replaceStart]..[replaceEnd] is the partial identifier an accept replaces. */
data class UiCompletionResult(
    val items: List<UiCompletionItem>,
    val replaceStart: Int,
    val replaceEnd: Int,
    /**
     * Whether the editor may narrow this set locally as the user types more of the identifier, instead
     * of waiting for a fresh query. True for ordinary prefix completion (the overwhelming case): the items
     * are the full candidate set for the token at [replaceStart], so the editor can keep the popup live and
     * filter it in-place while a slow provider catches up — no close/reopen flicker. A provider should set
     * this to false when its result is not a stable prefix set (e.g. server-side fuzzy ranking, or a
     * context-sensitive result that changes meaning as the token grows), forcing a re-query on each edit.
     */
    val mayFilterLocally: Boolean = true,
    /**
     * Whether the provider truncated its candidates (more matched than it returned). When true the editor must
     * NOT trust local narrowing to be complete — extending the prefix can surface candidates that didn't fit —
     * so it keeps re-querying the backend per keystroke instead of only filtering the cached set in place.
     */
    val isIncomplete: Boolean = false,
)

/** A go-to-definition target: open [path] and move the caret to [offset]. */
data class UiDefinition(val path: String, val offset: Int)

/** The source navigation actions the editor offers. [USAGES] lists where the symbol is referenced; [RELATED]
 *  pairs a layout with the classes that inflate it, and a class with its layouts. */
enum class UiNavKind { DECLARATION, IMPLEMENTATION, TYPE_DECLARATION, SUPER, USAGES, CALLERS, TYPE_HIERARCHY, RELATED }

/** One navigation destination: open [path] at [offset]. [label] names it in the multi-target picker and
 *  [kind] (a lowercase symbol/declaration kind, e.g. "class"/"method") picks its icon. */
data class UiNavTarget(val path: String, val offset: Int, val label: String, val kind: String)

/** A navigation action that's APPLICABLE at the caret: its [kind] plus the source [targets] it resolves to
 *  (precomputed, so the Go-to menu shows only usable actions and a pick is instant). */
data class UiNavOption(val kind: UiNavKind, val targets: List<UiNavTarget>)

/** The read-only display of a compiled LIBRARY class: [path] is the synthetic tab path (`library://<fqn>`,
 *  the host opens it read-only), [name] the file/tab name (`Foo.kt`/`Foo.java`), [text] the content, and
 *  [kind] one of `"source"`/`"decompiled_java"`/`"decompiled_kotlin"` (drives the banner + syntax language). */
data class UiLibraryContent(val path: String, val name: String, val text: String, val kind: String)

/** A gutter "implementations / is subclassed" marker: [offset] anchors the type declaration's name;
 *  [targets] are its direct inheritors. [isInterface] picks the glyph (implemented vs subclassed). */
data class UiInheritorMarker(val offset: Int, val isInterface: Boolean, val targets: List<UiInheritorTarget>)

/** One inheritor target for the gutter picker: its fully-qualified [fqn] and [kind] label (class/interface/…). */
data class UiInheritorTarget(val fqn: String, val kind: String)

/** The renameable symbol under the caret: its current [oldName] and a human [kind] label (e.g. "method"). */
data class UiRenameTarget(val oldName: String, val kind: String)

/** Outcome of a project-wide rename. [newPath] is set when the edited file was itself renamed (reopen it). */
data class UiRenameResult(
    val success: Boolean,
    val message: String,
    val occurrences: Int = 0,
    val filesChanged: Int = 0,
    val newPath: String? = null,
)

/** Whether an action fixes a problem ([QUICK_FIX]), is a context action with no diagnostic ([INTENTION]), or refactors ([REFACTOR]). Drives the menu icon. */
enum class UiActionKind { QUICK_FIX, INTENTION, REFACTOR }

/**
 * One entry in the editor's code-action menu, from either editor-action tier.
 *
 * An analysis-side fix or intention has [actionId] null and round-trips by its [id] index through
 * [IdeBackend.applyAction]. A plugin-side action (one placed on [UiActionPlaces.EDITOR]) carries its
 * registry id in [actionId] and is invoked through [IdeBackend.invokeAction] instead, which is what lets it
 * return the full effect set rather than only text edits. [id] stays unique across both so a UI can key a
 * list row on it either way.
 */
data class UiAction(
    val id: Int,
    val title: String,
    val kind: UiActionKind,
    val actionId: String? = null,
    val iconId: String? = null,
)

// ---- UI action DTOs (toolbar / menu / palette; distinct from the editor's code-action [UiAction]) ----

/** The built-in action places, by their string id. A plugin (or a new surface) may use its own id too. */
object UiActionPlaces {
    const val MAIN_TOOLBAR = "mainToolbar"
    const val MAIN_OVERFLOW = "mainToolbar.overflow"
    const val MORE_MENU = "moreMenu"

    /** The lower group of the wide layout's left tool-window stripe: icon-only buttons for the screens a
     *  project is configured from (modules, icons). An action here should name an icon id. */
    const val TOOL_STRIPE = "toolStripe"
    const val FILE_CONTEXT = "fileContext"
    const val EDITOR_TAB = "editorTab"
    const val COMMAND_PALETTE = "commandPalette"

    /** The editor content at the caret: the Alt-Enter popup, the editor overflow menu, and the palette
     *  while an editor is focused. [UiActionContext.caret] carries what the caret is on. */
    const val EDITOR = "editor"
}

/**
 * What an action is being resolved/invoked against — a neutral snapshot the UI builds and the host expands.
 * [place] is one of [UiActionPlaces]; [contextPath] is the tree/tab node a context menu opened on.
 */
data class UiActionContext(
    val place: String,
    val activeFilePath: String? = null,
    val selectionStart: Int? = null,
    val selectionEnd: Int? = null,
    val contextPath: String? = null,
    val caret: UiCaretContext? = null,
    /** The focused editor's live text, for an action that rewrites it. Null off the editor places. */
    val documentText: String? = null,
)

/**
 * What the caret is sitting on, as flat data: the DTO form of the engine's caret snapshot, carried on
 * [UiActionContext] for the editor places.
 *
 * The UI does not build this itself (it has no parse tree); it asks the backend for one via
 * [EditorService.caretContext] and passes it straight back when resolving or invoking an editor action.
 * [nodeKind] is an open string id from the engine's DOM (`"method_call"`, `"class_decl"`, …);
 * [ancestors] runs innermost-first to the file root, each with its own kind and span.
 */
data class UiCaretContext(
    val offset: Int,
    val languageId: String? = null,
    val nodeKind: String = "",
    val nodeStart: Int = offset,
    val nodeEnd: Int = offset,
    val nodeText: String = "",
    val nodeTextTruncated: Boolean = false,
    val ancestors: List<UiCaretAncestor> = emptyList(),
)

/** One ancestor of the caret's node: its kind id and its span `[start, end)`. */
data class UiCaretAncestor(val kind: String, val start: Int, val end: Int)

/** A resolved action ready to render. [id] round-trips through [IdeBackend.invokeAction]; [iconId] resolves
 *  via the UI icon registry; [enabled] is pre-evaluated for the context it was resolved in. */
data class UiActionItem(
    val id: String,
    val text: String,
    val iconId: String? = null,
    val enabled: Boolean = true,
)

/** A resolved context menu: a flat, ordered list of [UiMenuNode]s (items, submenus, separators). */
data class UiMenuGroup(val items: List<UiMenuNode> = emptyList())

/** One node in a resolved menu tree. */
sealed interface UiMenuNode {
    /** A leaf action. */
    data class Item(val action: UiActionItem) : UiMenuNode
    /** A nested submenu. */
    data class Submenu(val text: String, val iconId: String?, val items: List<UiMenuNode>) : UiMenuNode
    /** A divider. */
    data object Separator : UiMenuNode
}

/** The outcome of [IdeBackend.invokeAction]: a status [message] to surface, plus [effects] the UI applies. */
data class UiActionResult(
    val message: String? = null,
    val effects: List<UiActionEffect> = emptyList(),
)

/** A neutral instruction an action returns for the UI to carry out; the UI ignores effects it can't honor. */
sealed interface UiActionEffect {
    /** Open [path] in the editor, optionally moving the caret to [offset]. */
    data class OpenFile(val path: String, val offset: Int? = null) : UiActionEffect
    /** Navigate to a named UI destination (a screen / tool-window id). */
    data class Navigate(val target: String) : UiActionEffect
    /** Re-read the file tree. */
    data object RefreshTree : UiActionEffect
    /** Re-read [path] from disk into any open editor showing it. */
    data class ReloadFile(val path: String) : UiActionEffect

    /** Apply [edits] to the active editor's buffer, through the normal text path (so: one undo step). */
    data class ApplyEdits(val edits: List<UiTextEdit>) : UiActionEffect
    /** Apply edits across several files, keyed by absolute path. Open buffers are edited in place. */
    data class ApplyWorkspaceEdit(val edits: Map<String, List<UiTextEdit>>) : UiActionEffect
    /** Put the caret at [offset] in the active editor. */
    data class MoveCaret(val offset: Int) : UiActionEffect
    /** Select `[start, end)` in the active editor, e.g. to leave a generated name ready to type over. */
    data class Select(val start: Int, val end: Int) : UiActionEffect
    /** Create [path] with [text]; [open] opens it afterwards. Never overwrites an existing file. */
    data class CreateFile(val path: String, val text: String = "", val open: Boolean = false) : UiActionEffect
    /** Move/rename [from] to [to], following it in any tab that has it open. */
    data class RenameFile(val from: String, val to: String) : UiActionEffect
    /** Delete [path], closing any tab showing it. */
    data class DeleteFile(val path: String) : UiActionEffect
}

/**
 * One classified identifier from semantic highlighting: its `[startOffset, endOffset)` span, an open
 * string [kind] id (`class`/`method`/`property`/`parameter`/`localVariable`/… — the UI maps known ids to a
 * base color, an unknown id falls back), and orthogonal [modifiers] layered as color tweaks + font styles.
 */
data class UiSemanticToken(
    val startOffset: Int,
    val endOffset: Int,
    val kind: String,
    val modifiers: Set<UiHighlightModifier> = emptySet(),
)

/** One saved version of a file in local history: [id] is its time (epoch millis). */
data class UiHistoryVersion(val id: Long, val timeMs: Long, val sizeChars: Long)

/** One name that refers to the symbol under the caret: `[startOffset, endOffset)`, and whether it is assigned
 *  there ([write]: an assignment target, `++`/`--`, or the symbol's declaration), which is tinted apart. */
data class UiUsageHighlight(val startOffset: Int, val endOffset: Int, val write: Boolean)

/** Orthogonal facts a [UiSemanticToken] can carry — the editor layers these over the base kind color. */
enum class UiHighlightModifier {
    Declaration, Static, Abstract, Deprecated, Readonly, Mutable, Extension, Composable, Suspend,
}

/**
 * One foldable region: the `[startOffset, endOffset)` span to collapse, the [placeholder] shown in its place
 * (`...`, `import ...`, `/*...*/`), an open string [kind] id (`imports`/`functionBody`/`classBody`/`comment`/…
 * — the UI treats an unknown kind generically), and whether it [collapsedByDefault] (imports) when the file
 * first opens.
 */
data class UiFoldRegion(
    val startOffset: Int,
    val endOffset: Int,
    val placeholder: String,
    val kind: String,
    val collapsedByDefault: Boolean = false,
)

/** What an inlay hint conveys — drives its tint/affinity. */
enum class UiInlayKind { Type, Parameter, Chaining, Other }

/** One run of an inlay hint's label; [navOffset] (when set) is a document offset to jump to on click. */
data class UiInlayPart(val text: String, val navOffset: Int? = null)

/**
 * An inline annotation rendered between characters at [offset] (it does not change the document): an inferred
 * `var`/lambda type, a call-site parameter name, a fluent-chain type. [paddingLeft]/[paddingRight] add a thin
 * gap so it reads as separate from the code.
 */
data class UiInlayHint(
    val offset: Int,
    val parts: List<UiInlayPart>,
    val kind: UiInlayKind,
    val tooltip: String? = null,
    val paddingLeft: Boolean = false,
    val paddingRight: Boolean = false,
) {
    val text: String get() = parts.joinToString("") { it.text }

    /** Whether the hint belongs to the text before it (a type after a name, a chain's type at its line end)
     *  rather than the text after it (a parameter name before its argument); see `InlayPiece`. */
    val relatesToPreceding: Boolean get() = kind == UiInlayKind.Type || kind == UiInlayKind.Chaining
}

// ---------------------------------------------------------------------------
// Plugin editor decorations
// ---------------------------------------------------------------------------

/**
 * How a [UiTextDecoration] marks its range. Mirrors `dev.ide.plugin.editor.DecorationStyle`; the editor
 * resolves each to a draw in its own canvas.
 */
enum class UiDecorationStyle {
    Background, Underline, WavyUnderline, DottedUnderline, Strikethrough, Foreground, Box,
}

/**
 * The color role a decoration asks for, resolved against the active theme by the editor rather than sent as a
 * literal color. A plugin has no way to know which theme is active, and a value that reads on one does not on
 * the other. Mirrors `dev.ide.plugin.editor.DecorationTint`.
 */
enum class UiDecorationTint {
    Accent, Info, Success, Warning, Error, Muted, Added, Removed, Modified,
}

/**
 * A plugin's mark on a span of text: `[startOffset, endOffset)`, how to draw it, and which theme role colors
 * it. [order] decides which of two marks covering the same text draws last.
 */
data class UiTextDecoration(
    val startOffset: Int,
    val endOffset: Int,
    val style: UiDecorationStyle,
    val tint: UiDecorationTint,
    val tooltip: String? = null,
    val order: Int = 0,
)

/**
 * A plugin's glyph on one gutter line: an icon id from the IDE's registry, a theme role, and optionally the
 * action id to invoke when it is tapped. [line] is zero-based.
 */
data class UiGutterMark(
    val line: Int,
    val iconId: String,
    val tint: UiDecorationTint = UiDecorationTint.Muted,
    val tooltip: String? = null,
    val actionId: String? = null,
    val order: Int = 0,

    /**
     * The document offset the mark is really anchored to, with [line] derived from it. Set by the editor when
     * the mark arrives (from the line's start), which is why it defaults to unset here: a plugin thinks in
     * lines, and nothing outside the editor needs the offset.
     *
     * The anchor exists because a line number does not survive an edit. Everything else the editor holds for
     * a buffer is offset-anchored and shifts in place per keystroke; a mark that only knew its line would sit
     * on the wrong line for the ~300ms until the next pass, which is exactly when the user is looking at it.
     * This is the same arrangement [UiDiagnostic] has, where the offsets are authoritative and line/col are
     * recomputed from them.
     */
    val anchorOffset: Int = -1,
)

/**
 * Everything the plugin tier has to say about one file's appearance, as one pass result.
 *
 * The three lists travel together because they come from one collection over the same text: applying them
 * separately would let a decoration land against one revision and a gutter mark against another.
 * [inlays] reuses [UiInlayHint] so a plugin's hint renders through the same path as a language backend's.
 */
data class UiEditorDecorations(
    val ranges: List<UiTextDecoration> = emptyList(),
    val gutter: List<UiGutterMark> = emptyList(),
    val inlays: List<UiInlayHint> = emptyList(),
) {
    val isEmpty: Boolean get() = ranges.isEmpty() && gutter.isEmpty() && inlays.isEmpty()

    companion object {
        val EMPTY = UiEditorDecorations()
    }
}

/** One parameter within a [UiSignature]; [start]/[end] are its `[start, end)` offsets into [UiSignature.label]
 *  (for highlighting), both -1 when not located. [alreadyNamed] is true when a named argument earlier in the
 *  call has already supplied it, so the popup dims it. */
data class UiSignatureParam(val label: String, val start: Int = -1, val end: Int = -1, val alreadyNamed: Boolean = false)

/** One overload's rendered signature: the whole [label] (e.g. `format(String fmt, Object... args)`) plus each
 *  parameter's sub-range, and an optional per-overload [activeParameter] override (varargs). */
data class UiSignature(
    val label: String,
    val parameters: List<UiSignatureParam>,
    val documentation: String? = null,
    val activeParameter: Int? = null,
)

/** Parameter-info for the call at the caret: the applicable overloads, which one is active, and the index of
 *  the argument the caret is in (the parameter to highlight). */
data class UiSignatureHelp(
    val signatures: List<UiSignature>,
    val activeSignature: Int = 0,
    val activeParameter: Int = 0,
)

/**
 * A declaration in the file structure / outline (and the source of sticky scroll headers). [kind] is a
 * lowercase string ("class", "interface", "method", "field", "constructor", "enum", "enum_constant", …);
 * [nameOffset] is the navigation target (and the line pinned as a sticky header); [endOffset] the
 * declaration's end (for scroll-containment); [depth] the nesting level (0 = top-level).
 */
data class UiFileSymbol(
    val name: String,
    val detail: String?,
    val kind: String,
    val nameOffset: Int,
    val endOffset: Int,
    val depth: Int,
)

/**
 * Quick documentation for the symbol under the caret. [signature] is a display string (e.g.
 * `String format(String fmt, Object... args)`); [kind] is a lowercase symbol kind; [container] is the owning
 * type/package; [doc] is the doc comment in [docFormat] ("javadoc" | "kdoc" | "plain") — raw markup for a
 * source-backed symbol (rendered rich) or cleaned/plain text otherwise.
 */
data class UiQuickDoc(
    val signature: String,
    val name: String,
    val kind: String,
    val container: String?,
    val doc: String?,
    val docFormat: String,
)

/** Android platform-sources status: the [platform] (e.g. "android-36"), whether sources are [installed],
 *  and whether they're [downloadable] (an sdkmanager is present). */
data class UiAndroidSourcesInfo(val platform: String, val installed: Boolean, val downloadable: Boolean)

/** Aggregate SDK/JDK download progress. [busy]/[message]/[fraction] summarise the active work (fraction < 0
 *  ⇒ indeterminate); [downloads] is the per-item queue (active + recently finished). */
data class UiSdkManagerState(
    val busy: Boolean = false,
    val message: String = "",
    val fraction: Double = -1.0,
    val downloads: List<UiSdkDownload> = emptyList(),
)

/** One queued/in-flight/finished download. [id] is the package path or `jdk-<feature>`;
 *  [status] ∈ {DOWNLOADING, EXTRACTING, INSTALLING, DONE, FAILED}; [fraction] < 0 ⇒ indeterminate. A FAILED
 *  entry carries the raw error text in [detail] and its classification in [failure]. */
data class UiSdkDownload(
    val id: String,
    val label: String,
    val status: String,
    val fraction: Double = -1.0,
    val detail: String = "",
    val failure: UiSdkFailure? = null,
)

/** An installable Android SDK package. [category] is SOURCES or PLATFORMS. [incomplete] ⇒ a previous install
 *  was interrupted; re-installing resumes/repairs it. [license] is the id of the license the user must accept
 *  before installing ([licenseAccepted] once they have). */
data class UiSdkPackage(
    val path: String,
    val displayName: String,
    val category: String,
    val sizeBytes: Long,
    val installed: Boolean,
    val installable: Boolean,
    val incomplete: Boolean = false,
    val license: String? = null,
    val licenseAccepted: Boolean = true,
)

/**
 * An Android API [level] there is a platform for. [installed]: a module can be built against it now.
 * Otherwise [download] is the package that provides it.
 */
data class UiSdkPlatform(val level: Int, val installed: Boolean, val download: UiSdkPackage? = null)

/** The active JDK and whether its sources are available for docs. [androidRuntime] = true on ART, where the
 *  "JDK" is the Android runtime (`/apex/com.android.art`, version `0`) — the UI labels it as such, not "JDK 0". */
data class UiJdkInfo(val home: String, val version: String, val srcZip: String?, val androidRuntime: Boolean = false)

enum class UiSeverity { Error, Warning, Info, Hint }

// ---- settings DTOs (the Settings screen) ----

/**
 * App-global IDE settings, mirrored to/from the engine's `IdeSettings` — appearance, editor, completion, and
 * analysis *behaviour* (the same for every project). Per-project settings (inspections, conflict policy,
 * repositories) have their own methods. Neutral primitives only; the bounds match what the sliders enforce.
 */
data class UiSettings(
    /** "light" | "dark" | "system". */
    val themeMode: String = "dark",
    /** The interface language as a BCP 47 tag ("ar", "pt-BR"), or null to follow the device. */
    val language: String? = null,
    val accent: UiAccent = UiAccent.Lime,
    /** The seed color for [UiAccent.Custom], as an `0xAARRGGBB` ARGB long. Ignored unless accent is Custom. */
    val customAccentColor: Long = 0xFF8B5CF6L,
    /** The id of the plugin app theme the accent setting names (`ContributedAppThemes`), else null. */
    val appTheme: String? = null,
    /** Keep tool window header actions always visible (off = only while the tool window is hovered or active). */
    val alwaysShowToolWindowActions: Boolean = false,
    /** Open a run's terminal full screen instead of docking it in the wide layout. */
    val runFullScreen: Boolean = false,
    /** Date-windowed seasonal touches (Halloween's bats, winter snow, the Home cards); off turns every season off. */
    val seasonalTouches: Boolean = true,
    val editorFontScale: Float = 1f,
    /** "jetbrains" (bundled JetBrains Mono) | "monospace" (system monospace). */
    val codeFont: String = "jetbrains",
    /** Render programming ligatures (`->`, `!=`, `>=`, …) when the code font provides them (on by default). */
    val fontLigatures: Boolean = true,
    val inlayHints: Boolean = true,
    val semanticHighlighting: Boolean = true,
    val codeFolding: Boolean = true,
    val completionAutoPopup: Boolean = true,
    /** Enter (as well as Tab) accepts the highlighted completion; off = Enter always starts a new line. */
    val completionEnterAccepts: Boolean = true,
    val completionDelayMs: Int = 110,
    val completionMaxItems: Int = 200,
    val postfixTemplates: Boolean = true,
    val wordCompletion: Boolean = true,
    val analyzeOnTheFly: Boolean = true,
    val reparseDelayMs: Int = 300,
    /** Soft-wrap long lines at the viewport edge (off = one row per line + horizontal scroll). */
    val wordWrap: Boolean = false,
    /** Indent wrapped continuation rows to the line's own indent (IntelliJ-style); only when [wordWrap]. */
    val wrapIndent: Boolean = true,
    /** Draw a thin line above each function and constructor. */
    val methodSeparators: Boolean = false,
    /** After a paste, import the pasted names that have exactly one candidate. */
    val importOnPaste: Boolean = true,
    /** Draggable bar along the editor's bottom edge while a line runs past the view; none when [wordWrap]. */
    val horizontalScrollbar: Boolean = true,
    /** The line-number gutter scrolls sideways with the code instead of staying pinned at the left edge. */
    val scrollGutter: Boolean = false,
    /** "line" | "block" | "underline" | "candle" (the editor's `CaretStyle` ids). */
    val caretStyle: String = "line",
    /** Free (two-axis) touch scrolling: a single drag pans both axes (off = orientation-locked). */
    val twoAxisScroll: Boolean = true,
    /** Two-finger pinch zooms the code font. */
    val pinchZoom: Boolean = true,
    /** While typing on a phone, volume up / down move the caret left / right. */
    val volumeKeysMoveCaret: Boolean = false,
    /** Show who last changed the caret's line after its end. */
    val inlineBlame: Boolean = true,
    /** Allow the soft keyboard's autocorrect / suggestions / auto-space (off = raw code input). */
    val softKeyboardSuggestions: Boolean = true,
    /** The coding-symbol bar that sits on the soft keyboard while typing, on the phone and the wide layout alike. */
    val symbolBar: Boolean = true,
    /** Reformat the active file when it is saved (the editor's save handler reads this). */
    val formatOnSave: Boolean = false,
) {
    companion object {
        const val MIN_FONT_SCALE = 0.7f
        const val MAX_FONT_SCALE = 2.0f
        const val MIN_COMPLETION_DELAY_MS = 0
        const val MAX_COMPLETION_DELAY_MS = 1000
        const val MIN_COMPLETION_MAX_ITEMS = 10
        const val MAX_COMPLETION_MAX_ITEMS = 500
        const val MIN_REPARSE_DELAY_MS = 0
        const val MAX_REPARSE_DELAY_MS = 2000
    }
}

/**
 * The theme accent the design system ships. [Custom] uses [UiSettings.customAccentColor] as the seed;
 * [Dynamic] follows the device wallpaper (Material You, Android 12+; falls back to Violet elsewhere). A
 * preset / Custom always overrides wallpaper dynamic color.
 */
enum class UiAccent { Dynamic, Lime, Violet, Teal, Orange, Pumpkin, Aurora, Custom }

/**
 * A per-language code style profile the Code Style screen edits. Values are plain strings/ints/bools (preset,
 * brace style, and wrap modes are string ids) so the DTO stays transport-neutral; the host maps it to the
 * formatter's style. The Kotlin profile honors only indentation / tabs / blank-lines; the rest are Java-only,
 * except the `xml*` fields, which only the XML profile reads (alongside indentation / tabs / width / blank-lines).
 */
data class UiCodeStyle(
    val preset: String = "google",
    val indentSize: Int = 2,
    val continuationIndent: Int = 4,
    val maxLineLength: Int = 100,
    val useTabs: Boolean = false,
    val braceStyle: String = "endOfLine",
    val spaceBeforeParens: Boolean = true,
    val spaceWithinParens: Boolean = false,
    val spaceAfterComma: Boolean = true,
    val spaceAroundOperators: Boolean = true,
    val spaceBeforeBrace: Boolean = true,
    val blankLinesToKeep: Int = 1,
    val wrapMethodParameters: String = "ifLong",
    val wrapMethodArguments: String = "ifLong",
    val wrapChainedCalls: String = "ifLong",
    val wrapBinaryExpressions: String = "ifLong",
    val blankLinesAfterImports: Int = 1,
    val blankLinesBeforeMethod: Int = 1,
    val blankLinesBeforeField: Int = 0,
    val blankLinesBeforeFirstMember: Int = 0,
    val blankLinesBetweenTypes: Int = 1,
    val spaceBeforeSemicolon: Boolean = false,
    val spaceAroundLambdaArrow: Boolean = true,
    val spaceAroundTernary: Boolean = true,
    val spaceAfterTypeCast: Boolean = true,
    val formatComments: Boolean = true,
    val wrapComments: Boolean = false,
    /** Android Studio's per-file-type layout for resource and manifest files. */
    val xmlAndroidConventions: Boolean = true,
    /** Attribute wrapping for XML the Android conventions don't cover: "never" / "ifLong" / "onePerLine". */
    val xmlWrapAttributes: String = "ifLong",
    val xmlSpaceInEmptyTag: Boolean = true,
    val xmlRearrangeAttributes: Boolean = false,
)

/**
 * One inspection (analyzer) in the Analysis settings list. [enabled] off = the check never runs; [severity]
 * is its effective level (overridable from [defaultSeverity]). [language] is a display tag
 * ("Java"/"Kotlin"/"XML"/"All"); [tier] is "Syntax"/"Semantic"/"Project" for grouping.
 */
data class UiInspection(
    val id: String,
    val displayName: String,
    val language: String,
    val tier: String,
    val enabled: Boolean,
    val severity: UiSeverity,
    val defaultSeverity: UiSeverity,
)

/**
 * An installed plugin's inspection that CodeAssist switched off for this session because it slowed the editor
 * down or kept failing. Every inspection runs on the thread that also produces the compiler's errors and code
 * completion, so one that keeps running over its time budget is taken off it. It stays off until the user turns
 * it back on ([SettingsService.reenableInspection]), switches it off or on in the inspection settings, or
 * restarts.
 */
data class UiAutoDisabledInspection(
    /** The inspection's id, as in [UiInspection.id]. */
    val id: String,
    val displayName: String,
    /** The contributing plugin's name. */
    val pluginName: String,
    /** True when it ran over its budget; false when it kept throwing. */
    val slow: Boolean,
    /** The pass that tipped it over, in ms (0 when it was failing). */
    val tookMs: Long,
    /** The per-pass budget it was held to, in ms. */
    val budgetMs: Long,
    /** How many times it has been switched off this session; above 1, turning it back on did not help. */
    val times: Int,
)

/**
 * One category in the Settings screen, rendered generically from [controls] — built-in and plugin pages are
 * identical here. [scope] is "app" (IDE-wide) or "project". [inspectionsSection] true appends the per-
 * inspection enable/severity list (the Analysis page). [iconId] resolves through the UI icon registry.
 */
data class UiSettingsPage(
    val id: String,
    val title: String,
    val iconId: String,
    val scope: String,
    val controls: List<UiSettingControl>,
    val inspectionsSection: Boolean = false,
)

/**
 * One control on a settings page, carrying its current value. [key] is page-local; the UI writes back via
 * [IdeBackend.setSetting] (`pageId`, `key`). [advanced] tucks it into the page's collapsible Advanced group;
 * [group] is an optional shared sub-heading.
 */
sealed interface UiSettingControl {
    val key: String
    val title: String
    val description: String?
    val advanced: Boolean
    val group: String?

    data class Toggle(
        override val key: String, override val title: String, override val description: String? = null,
        val value: Boolean = false, override val advanced: Boolean = false, override val group: String? = null,
    ) : UiSettingControl

    data class Slider(
        override val key: String, override val title: String, override val description: String? = null,
        val value: Int = 0, val min: Int = 0, val max: Int = 100, val step: Int = 1, val unit: String? = null,
        override val advanced: Boolean = false, override val group: String? = null,
    ) : UiSettingControl

    data class Choice(
        override val key: String, override val title: String, override val description: String? = null,
        val value: String = "", val options: List<Option> = emptyList(),
        override val advanced: Boolean = false, override val group: String? = null,
    ) : UiSettingControl {
        data class Option(val value: String, val label: String)
    }

    data class Text(
        override val key: String, override val title: String, override val description: String? = null,
        val value: String = "", val placeholder: String = "",
        override val advanced: Boolean = false, override val group: String? = null,
    ) : UiSettingControl

    data class Action(
        override val key: String, override val title: String, override val description: String? = null,
        val buttonLabel: String = "Run", val destructive: Boolean = false,
        override val advanced: Boolean = false, override val group: String? = null,
    ) : UiSettingControl

    /**
     * A keyboard shortcut, recorded by pressing it.
     *
     * [value] is the spec in force and [defaultValue] the one the command ships with, so the row can show
     * what pressing "reset" would restore. [display] is [value] rendered for a human (`Ctrl/Cmd+Alt+L`),
     * formatted by the backend because the same formatting is used in menus.
     */
    data class Shortcut(
        override val key: String, override val title: String, override val description: String? = null,
        val value: String = "", val defaultValue: String = "", val display: String = "",
        override val advanced: Boolean = false, override val group: String? = null,
    ) : UiSettingControl

    /** A color value (`0xAARRGGBB` ARGB long) edited via a color picker. */
    data class Color(
        override val key: String, override val title: String, override val description: String? = null,
        val value: Long = 0xFF000000L, override val advanced: Boolean = false, override val group: String? = null,
    ) : UiSettingControl
}

data class UiDiagnostic(
    val severity: UiSeverity,
    val line: Int,
    val col: Int,
    val message: String,
    val startOffset: Int,
    val endOffset: Int,
    /** Tagged UNUSED (e.g. an unused import) — the editor renders it muted rather than alarming. */
    val unused: Boolean = false,
)

// ---- block-based editing DTOs (neutral; the host maps its BlockTree onto these) ----

/**
 * A projected block, neutral to the language that produced it. [parts] is the render order — interleaved
 * inline [UiBlockPart.Field]s (chrome + editable tokens) and child [UiBlockPart.Slot]s. [label] is the
 * short header chip (`if`, `method`, `call`; empty = render transparently). [start]/[end] is the source
 * span (for caret correspondence). [id] is stable only within one projection.
 */
data class UiBlockNode(
    val id: String,
    val kind: String,
    val label: String,
    val category: String,
    val start: Int,
    val end: Int,
    val parts: List<UiBlockPart>,
    /**
     * The value kind this block PRODUCES as an expression — drives the typed socket/pill shape.
     * One of "boolean" | "number" | "string" | "object" | "type" | "unknown".
     */
    val valueKind: String = "unknown",
)

sealed interface UiBlockPart {
    /** An inline token. Chrome (punctuation/keywords) is `editable = false`; names/literals are editable. */
    data class Field(val role: String, val text: String, val editable: Boolean, val start: Int, val end: Int) : UiBlockPart
    /**
     * A child position. [multiple] = a list slot (statements/members) vs a single slot (a condition).
     * [valueKind] is the value kind the slot EXPECTS ("boolean" | "number" | "string" | "object" |
     * "type" | "unknown") — drives the empty-socket shape and hint.
     */
    data class Slot(val category: String, val multiple: Boolean, val start: Int, val end: Int, val children: List<UiBlockNode>, val valueKind: String = "unknown") : UiBlockPart
}

/** A structural edit the block view issues; the host compiles it to surgical [UiTextEdit]s. */
sealed interface UiBlockEdit {
    /** Set an editable field's text in place (rename, re-literal, swap an operator). */
    data class SetField(val blockId: String, val role: String, val text: String) : UiBlockEdit
    /** Replace a slot's content with raw text — type-text→blocks; reparses and re-projects. */
    data class ReplaceSlot(val blockId: String, val slotIndex: Int, val text: String) : UiBlockEdit
    /** Delete a block (and the syntax that only held it — a trailing `;`/newline). */
    data class DeleteBlock(val blockId: String) : UiBlockEdit
    /** Insert [text] at position [index] in the list slot [slotIndex] of [ownerBlockId] (palette / `+ block`). */
    data class InsertTemplate(val ownerBlockId: String, val slotIndex: Int, val index: Int, val text: String) : UiBlockEdit
    /** Wrap a statement block in a fresh `if (true) { … }` (the action-bar Wrap-if). */
    data class WrapInIf(val blockId: String) : UiBlockEdit
    /** Relocate [blockId] to position [toIndex] in the list slot [toSlotIndex] of [toOwnerBlockId] (drag). */
    data class MoveBlock(val blockId: String, val toOwnerBlockId: String, val toSlotIndex: Int, val toIndex: Int) : UiBlockEdit
    /**
     * Relocate [count] consecutive statements starting at [blockId] (a block dragged with the stack below it)
     * to position [toIndex] in the list slot [toSlotIndex] of [toOwnerBlockId], re-indented for the new depth.
     */
    data class MoveRange(val blockId: String, val count: Int, val toOwnerBlockId: String, val toSlotIndex: Int, val toIndex: Int) : UiBlockEdit
    /** Delete [count] consecutive statements starting at [blockId], with the lines that only held them. */
    data class DeleteRange(val blockId: String, val count: Int) : UiBlockEdit
    /**
     * Wrap [count] consecutive statements starting at [blockId] in [template], whose [BODY_MARKER] marks
     * where the statements go (a C-block dropped around a stack).
     */
    data class WrapRange(val blockId: String, val count: Int, val template: String) : UiBlockEdit
    /**
     * Add an argument to segment [link] of call block [blockId] (0 = the call, `i` = a chain's `i`-th link), as
     * argument [index] among those written; [text] may be a named argument (`fontSize = 18.sp`).
     */
    data class InsertArgument(val blockId: String, val link: Int, val index: Int, val text: String) : UiBlockEdit
    /** Remove the argument in slot [slotIndex] of call block [blockId], with its separating comma. */
    data class RemoveArgument(val blockId: String, val slotIndex: Int) : UiBlockEdit

    companion object {
        /** The body marker a [WrapRange] template carries. */
        const val BODY_MARKER: Char = '\u2588'
    }
}
