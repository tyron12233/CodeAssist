package dev.ide.ui.backend

/**
 * The interactive Learn experience: lesson tracks (Kotlin Basics, Java Basics, …), step-by-step content, and
 * exercises the app compiles + runs + auto-checks. Content is bundled today; the same contract is what a
 * remote (submission-backed) lesson catalog later implements, so the UI never changes. Progress is persisted
 * locally through this seam. A backend that wires no content inherits [LearnService.Unsupported] (the Learn
 * tab then shows only its jumping-off links).
 *
 * Exercise answers are checked here, on the backend ([check]) — they never cross to the UI. Quiz correctness
 * travels in the DTO ([UiLessonStep.Quiz.correctIndex]) and is graded client-side.
 */
interface LearnService {
    /** Whether a lesson catalog is configured. False ⇒ the Learn tab shows only its link cards. */
    fun learnAvailable(): Boolean = false

    /** The Learn landing payload: the ordered tracks with their lesson summaries. */
    suspend fun catalog(): UiLearnCatalog = UiLearnCatalog()

    /** The fully-loaded lesson [id] (its ordered steps), or null if unknown. */
    suspend fun lesson(id: String): UiLesson? = null

    /**
     * Ask the server for a newer lesson catalog than the one being served. True when one arrived, so the
     * caller should read [catalog] again; false when already current, offline, or not configured. Cheap to
     * call: the request names the version already held and the answer is empty when nothing changed.
     */
    suspend fun refreshCatalog(): Boolean = false

    /**
     * Open the real project lesson [lessonId]'s exercises are done in, as the active project, creating it
     * the first time. One workspace per exercise language, hidden from the project list. False when the
     * lesson has no exercises or the workspace could not be opened (the caller stays in the lesson player).
     */
    suspend fun openWorkspace(lessonId: String): Boolean = false

    /**
     * Put step [stepId]'s file in place in the open workspace and return its path for the editor to open.
     * The step's starter code is written when the step is new to the workspace; re-entering it keeps the
     * learner's edits. [content] replaces the file regardless (Copy solution). Null when the workspace for
     * that step is not the active project.
     */
    suspend fun prepareStep(lessonId: String, stepId: String, content: String? = null): String? = null

    /**
     * Code completion for an interactive exercise's editor: completes [code] at [offset] against the hidden
     * scratch project for [language] (`"kotlin"` | `"java"`), so a lesson buffer gets real member/keyword/
     * stdlib suggestions. Empty when no scratch engine is available.
     */
    suspend fun complete(language: String, code: String, offset: Int): UiCompletionResult =
        UiCompletionResult(emptyList(), offset, offset)

    /** Live diagnostics (errors/warnings) for an interactive exercise's [code], analyzed against the scratch
     *  project for [language] (`"kotlin"` | `"java"`). Empty when unavailable. */
    suspend fun analyze(language: String, code: String): List<UiDiagnostic> = emptyList()

    /** Inlay hints (inferred `val`/lambda types, parameter names, chained-call types) for an interactive
     *  exercise's [code] in `[startOffset, endOffset)`, computed against the scratch project for [language]
     *  (`"kotlin"` | `"java"`) — the same intelligence the project editor shows. Empty when unavailable. */
    suspend fun hints(language: String, code: String, startOffset: Int, endOffset: Int): List<UiInlayHint> = emptyList()

    /** Foldable regions for an interactive exercise's [code], computed against the scratch project for
     *  [language] — the same code-folding the project editor shows. Empty when unavailable. */
    suspend fun folds(language: String, code: String): List<UiFoldRegion> = emptyList()

    /**
     * Prepare the scratch project for [language] so a lesson's editor has real intelligence from the first
     * keystroke: create it (if needed) and wait until its index is built (bounded by a timeout). Returns true
     * once ready. Call before showing an interactive step.
     */
    suspend fun prepare(language: String): Boolean = true

    /** Whether the scratch project for [language] is still building its index (completion/diagnostics are
     *  limited until it finishes) — drives the lesson editor's "Indexing…" indicator + a re-analyze when done. */
    suspend fun indexing(language: String): Boolean = false

    /**
     * Compile + run the learner's [code] for the interactive step [stepId] of lesson [lessonId] and check it
     * against the exercise's expected result. Cold on the first call (compiler warm-up), fast afterwards.
     */
    suspend fun check(lessonId: String, stepId: String, code: String): UiExerciseResult =
        UiExerciseResult(passed = false, compiled = false, message = "Learning exercises are not available in this build")

    /** The locally-persisted progress (completed step ids per lesson). */
    fun progress(): UiLearnProgress = UiLearnProgress()

    /** Mark step [stepId] of lesson [lessonId] complete and record it as the resume point. */
    fun markStepComplete(lessonId: String, stepId: String) {}

    /** Record the learner's current place (for Resume) without marking it complete. */
    fun recordVisit(lessonId: String, stepIndex: Int) {}

    /** Where "Resume" on the Learn banner should go, or null if nothing has been started. */
    fun resume(): UiResumePoint? = null

    /**
     * Sync progress with the signed-in account: upload what this device did, merge in what was done
     * elsewhere. True when the device's progress changed, so the caller should re-read [progress].
     * A no-op returning false when signed out or offline.
     */
    suspend fun syncProgress(): Boolean = false

    /** The learner's account side (streak, badges), or null when this build has no accounts at all. */
    fun account(): UiLearnAccount? = null

    /** The Learn side of the public profile at [handle], or null when there is nothing to show. */
    suspend fun publicProfile(handle: String): UiLearnPublicProfile? = null

    // ---- community: lesson discussions and shared solutions ----

    /** Whether discussions and shared solutions are available in this build. */
    fun communityAvailable(): Boolean = false

    /** Questions asked about lesson [lessonId] (optionally one exercise [stepId]), newest activity first.
     *  Null when they could not be loaded (offline, not configured). */
    suspend fun threads(lessonId: String, stepId: String? = null): List<UiLearnThreadSummary>? = null

    /** How many questions lesson [lessonId] has, for the "Discussion (n)" entry. 0 when unknown. */
    suspend fun threadCount(lessonId: String): Int = 0

    /** One question with its answers, or null when it is gone, hidden or unreachable. */
    suspend fun thread(threadId: String): UiLearnThread? = null

    /** Ask a question. [code] and [errorText] are the learner's attempt and what went wrong, when attached. */
    suspend fun askQuestion(
        lessonId: String,
        stepId: String?,
        title: String,
        body: String,
        code: String?,
        errorText: String?,
    ): UiLearnWrite = UiLearnWrite(error = "Discussions are not available in this build")

    suspend fun answer(threadId: String, body: String, code: String?): UiLearnWrite =
        UiLearnWrite(error = "Discussions are not available in this build")

    /** Upvote (or take back an upvote on) an answer. Null on success, else why not. */
    suspend fun vote(answerId: String, up: Boolean): String? = "Not available"

    /** Mark [answerId] as the answer that solved the asker's question (null clears it). Asker only. */
    suspend fun accept(threadId: String, answerId: String?): String? = "Not available"

    /** Delete the caller's own question, answer or solution ([kind] `thread` | `post` | `solution`). */
    suspend fun deleteMine(kind: String, id: String): String? = "Not available"

    /** Report a question, answer or solution for a moderator to look at. */
    suspend fun report(kind: String, id: String, reason: String, detail: String?): String? = "Not available"

    /** Passing solutions to one exercise. Null when they could not be loaded. */
    suspend fun solutions(lessonId: String, stepId: String, sort: String = "top"): UiLearnSolutionPage? = null

    suspend fun likeSolution(solutionId: String, like: Boolean): String? = "Not available"

    /** Whether this learner's passing solutions are shared with others (on unless they turned it off). */
    fun shareSolutions(): Boolean = true

    suspend fun setShareSolutions(share: Boolean): String? = "Not available"

    /** Moderators: reported Learn content, oldest first. Null when not a moderator or unreachable. */
    suspend fun reportQueue(): List<UiLearnReport>? = null

    /** Moderators: hide the reported content, or dismiss the reports and leave it up. */
    suspend fun resolveReport(reportId: String, hide: Boolean): String? = "Not available"

    companion object {
        /** A Learn service with no content — the default for backends that wire none. */
        val Unsupported: LearnService = object : LearnService {}
    }
}
