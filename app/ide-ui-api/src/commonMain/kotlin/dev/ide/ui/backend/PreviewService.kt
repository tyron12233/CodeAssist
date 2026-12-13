package dev.ide.ui.backend

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Resource + Compose preview rendering for the Preview view. */
interface PreviewService {
    /** Live state of the real-view layout-render pipeline, for the floating status chip — non-null while a
     *  render is in progress (e.g. "Merging resources", "Linking resources", "Dexing", "Rendering"), null when
     *  idle/done. Drives a small spinner + label like the build/index status indicators. */
    val previewProgress: StateFlow<PreviewProgress?> get() = MutableStateFlow(null)

    /** A render-ready model of the drawable XML in [path] (live buffer [text]), or null. */
    suspend fun drawablePreview(path: String, text: String): UiDrawable? = null

    /** The `<color>` swatches of a `res/values` color file. */
    suspend fun colorResources(path: String, text: String): List<UiColorEntry> = emptyList()

    /** Raw bytes of an image resource at [path] for bitmap preview; null if unreadable. */
    suspend fun resourceImageBytes(path: String): ByteArray? = null

    /** The `@Preview @Composable` functions in [path]'s live buffer [text]. */
    suspend fun composePreviews(path: String, text: String): List<UiComposePreview> = emptyList()

    /** Run the `@Preview` composable [functionName] through the on-device interpreter. */
    suspend fun runComposePreview(path: String, text: String, functionName: String): UiPreviewResult =
        UiPreviewResult(ok = false, message = "Compose preview is not available")

    /** Whether [path]'s module can resolve library composables yet (the workspace index has finished building).
     *  The preview pane gates rendering on this: interpreting a preview while the index is still building resolves
     *  library calls (e.g. material3's `lightColorScheme`) to zero candidates and would latch a permanent
     *  "unresolved call" failure that never self-heals. Defaults to true so stub/non-indexing backends render
     *  immediately (unchanged behavior). */
    suspend fun composePreviewReady(path: String): Boolean = true

    /** Whether [text] differs from the last lowered buffer of a `@Preview` in [path] only inside one literal
     *  (a number, string, char or boolean). Such an edit is applied to the rendered preview directly, so the
     *  pane renders it at once instead of waiting out its typing debounce. False when unsure. */
    suspend fun isLiveLiteralEdit(path: String, text: String): Boolean = false
}

/** A stage of the real-view layout-render pipeline, shown in the floating status chip. [stage] is a short
 *  human label (e.g. "Linking resources", "Rendering"); a non-null value means that stage is in progress. */
data class PreviewProgress(val stage: String)
