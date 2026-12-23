package dev.ide.android.layouteditor

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import dev.ide.android.layout.ANDROID_LAYOUT_MODEL
import dev.ide.android.layout.AndroidLayoutModel
import dev.ide.android.layout.ElementRef
import dev.ide.android.layout.LAYOUT_RENDERER
import dev.ide.android.layout.LayoutAttributeInfo
import dev.ide.android.layout.LayoutEdit
import dev.ide.android.layout.LayoutImage
import dev.ide.android.layout.LayoutRenderRequest
import dev.ide.android.layout.LayoutRenderResult
import dev.ide.android.layout.LayoutRenderer
import dev.ide.android.layout.LayoutResource
import dev.ide.android.layout.LayoutValueCompletion
import dev.ide.android.layout.LayoutViewClass
import dev.ide.android.layout.LayoutViewNode
import dev.ide.platform.ServiceKey
import dev.ide.plugin.ui.EditorPreviewContext
import dev.ide.plugin.ui.TextReplacement
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the designer shows and reports while the frame on screen is not of the text beside it. */
@OptIn(ExperimentalComposeUiApi::class)
class StaleFrameTest {

    private val empty = """<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android" android:layout_width="match_parent"></LinearLayout>"""
    private val filled = empty.replace("></LinearLayout>", """><Button android:id="@+id/b"/></LinearLayout>""")

    /** Renders as [behavior] says; every frame is a plain white screen, so only the designer's own drawing varies. */
    private class Renderer(var behavior: suspend (LayoutRenderRequest) -> Unit = {}) : LayoutRenderer {
        override val progress: StateFlow<String?> = MutableStateFlow(null)
        override fun prepareLibraries(path: String) = false
        override suspend fun render(request: LayoutRenderRequest): LayoutRenderResult {
            behavior(request)
            val w = request.widthPx
            val h = request.heightPx
            val root = parseTestLayout(request.text).root!!
            val views = root.children.map { LayoutViewNode(it.tag, it.id, 0, 0, w, 100, it.start) }
            return LayoutRenderResult(LayoutImage(w, h, argb = IntArray(w * h) { -1 }), LayoutViewNode(root.tag, null, 0, 0, w, h, root.start, children = views))
        }
    }

    private object Model : AndroidLayoutModel {
        override fun parse(text: String) = parseTestLayout(text)
        override suspend fun attributes(path: String, tag: String, parentTag: String?) = emptyList<LayoutAttributeInfo>()
        override suspend fun completeValue(path: String, text: String, element: ElementRef, attribute: String, fieldText: String, caret: Int) =
            LayoutValueCompletion(emptyList(), 0, 0)
        override suspend fun setAttribute(path: String, text: String, element: ElementRef, attribute: String, value: String) = emptyList<LayoutEdit>()
        override suspend fun removeAttribute(path: String, text: String, element: ElementRef, attribute: String) = emptyList<LayoutEdit>()
        override suspend fun resources(path: String, type: String) = emptyList<LayoutResource>()
        override suspend fun viewClasses(path: String) = emptyList<LayoutViewClass>()
        override suspend fun themeColors(path: String) = emptyList<LayoutResource>()
    }

    private class Context(private val renderer: Renderer, initial: String, name: String) : EditorPreviewContext {
        override var text by mutableStateOf(initial)
        var problems = emptyList<String>()
        val rendering = ArrayList<Boolean>()
        override val path = "/p/app/src/main/res/layout/$name.xml"
        override val isSplit = false
        override val caretOffset = 0
        override val dark = false
        override val canEdit = true
        override val projectPath = "/p"
        override val activeFilePath = path
        override fun reportProblems(problems: List<String>) { this.problems = problems }
        override fun reportRendering(rendering: Boolean) { this.rendering += rendering }
        override fun openFile(path: String, offset: Int) {}
        override fun openScreen(id: String) {}
        override fun applyEdits(edits: List<TextReplacement>) {}

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any> service(key: ServiceKey<T>): T? = when (key.id) {
            LAYOUT_RENDERER.id -> renderer as T
            ANDROID_LAYOUT_MODEL.id -> Model as T
            else -> null
        }
    }

    private class Stage(val ctx: Context) : AutoCloseable {
        private val scene = ImageComposeScene(412, 892, Density(1f)) {
            MaterialTheme(colorScheme = lightColorScheme()) { LayoutDesigner(ctx) }
        }
        private var t = 0L
        fun frames(n: Int) = repeat(n) { scene.render(t); t += 16_000_000L; Thread.sleep(16) }

        /** The middle of the canvas, where the empty layout's hint is written. */
        fun middle(): IntArray {
            val bitmap = org.jetbrains.skia.Bitmap.makeFromImage(scene.render(t))
            return IntArray(200 * 160) { bitmap.getColor(106 + it % 200, 360 + it / 200) }
        }
        override fun close() = scene.close()
    }

    @Test
    fun theEmptyHintWaitsForAFrameWithoutTheDeletedViews() {
        val renderer = Renderer()
        Stage(Context(renderer, filled, "stale_hint")).use { stage ->
            stage.frames(60)
            val noHint = stage.middle()
            val gate = CompletableDeferred<Unit>()
            renderer.behavior = { gate.await() }
            stage.ctx.text = empty
            stage.frames(30)
            assertContentEquals(noHint, stage.middle(), "the hint is not drawn over the views of the last frame")
            gate.complete(Unit)
            stage.frames(40)
            assertFalse(noHint.contentEquals(stage.middle()), "the hint shows once the empty layout is drawn")
        }
    }

    @Test
    fun aRenderThatThrowsIsReportedAndTheNextOneClearsIt() {
        val renderer = Renderer()
        Stage(Context(renderer, filled, "stale_throw")).use { stage ->
            stage.frames(60)
            assertEquals(emptyList(), stage.ctx.problems)
            renderer.behavior = { error("renderer broke") }
            stage.ctx.text = empty
            stage.frames(40)
            assertTrue("renderer broke" in stage.ctx.problems.single())
            renderer.behavior = {}
            stage.ctx.text = filled
            stage.frames(40)
            assertEquals(emptyList(), stage.ctx.problems)
        }
    }

    @Test
    fun aSupersededRenderDoesNotReportThePaneIdle() {
        val renderer = Renderer()
        Stage(Context(renderer, filled, "stale_cancel")).use { stage ->
            stage.frames(60)
            val gate = CompletableDeferred<Unit>()
            renderer.behavior = { gate.await() }
            stage.ctx.text = empty
            stage.frames(30)
            stage.ctx.rendering.clear()
            stage.ctx.text = filled
            stage.frames(30)
            assertFalse(false in stage.ctx.rendering, "a render is still running")
            assertEquals(emptyList(), stage.ctx.problems)
            gate.complete(Unit)
            stage.frames(40)
            assertEquals(false, stage.ctx.rendering.last())
        }
    }
}
