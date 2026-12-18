package dev.ide.agent.impl

import dev.ide.agent.AgentWorkspace
import dev.ide.agent.ModelImage
import dev.ide.agent.PreviewImage
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ViewImageScalingTest {
    private val big = ByteArray(3_000_000) { 7 }

    /** A host that scales every image to [out] and records what it was asked. */
    private inner class Scaling(private val out: ModelImage?) : AgentWorkspace by FakeWorkspace() {
        val asked = mutableListOf<String>()
        override suspend fun readBytes(path: String): ByteArray = big
        override suspend fun prepareImage(bytes: ByteArray, mediaType: String): ModelImage? {
            asked += mediaType
            return out
        }
        override suspend fun previewScreenshot(path: String?) = PreviewImage("Main.kt", "Phone", big, 1080, 2400)
    }

    private fun run(ws: AgentWorkspace, tool: String, json: String) = runBlocking {
        builtinTools(ws).single { it.spec.name == tool }.execute(JsonToolArgs(parseArgsObject(json)))
    }

    @Test
    fun aViewedImageIsSentAsTheHostScaledIt() {
        val ws = Scaling(ModelImage("image/png", byteArrayOf(1, 2, 3), 1568, 784, 3000, 1500))
        val result = run(ws, "view_image", """{"path":"res/drawable/christmas_santa.png"}""")

        assertEquals(listOf("image/png"), ws.asked)
        val image = result.images.single()
        assertEquals("image/png", image.mediaType)
        assertEquals("AQID", image.data)
        assertTrue("3000x1500, shown at 1568x784" in result.content, result.content)
    }

    @Test
    fun withoutAHostCodecTheFileGoesAsItIs() {
        val ws = Scaling(null)
        val result = run(ws, "view_image", """{"path":"a.png"}""")

        assertEquals(big.size, java.util.Base64.getDecoder().decode(result.images.single().data).size)
    }

    @Test
    fun aPreviewScreenshotIsScaledToo() {
        val ws = Scaling(ModelImage("image/jpeg", byteArrayOf(4, 5, 6), 706, 1568, 1080, 2400))
        val result = run(ws, "screenshot_preview", "{}")

        assertEquals("image/jpeg", result.images.single().mediaType)
        assertTrue("(1080x2400, shown at 706x1568)" in result.content, result.content)
    }
}
