package dev.ide.agent.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import dev.ide.ui.editor.preview.decodeImageBytes
import dev.ide.ui.editor.preview.encodeImageJpeg
import dev.ide.ui.editor.preview.encodeImagePng
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelImagesTest {
    /** A [w] x [h] picture: a red square in the middle, on clear pixels when [transparent], else on white. */
    private fun picture(w: Int, h: Int, transparent: Boolean): ImageBitmap {
        val image = ImageBitmap(w, h)
        val canvas = Canvas(image)
        if (!transparent) canvas.drawRect(Rect(0f, 0f, w.toFloat(), h.toFloat()), Paint().apply { color = Color.White })
        canvas.drawRect(Rect(w / 4f, h / 4f, w * 3 / 4f, h * 3 / 4f), Paint().apply { color = Color.Red })
        return image
    }

    @Test
    fun aSmallImageIsSentAsItIs() {
        val png = encodeImagePng(picture(200, 100, transparent = true))!!
        val out = prepareModelImage(png, "image/png")!!

        assertContentEquals(png, out.data)
        assertEquals(200 to 100, out.width to out.height)
    }

    @Test
    fun aLargeSpriteIsScaledAndKeepsItsTransparency() {
        val png = encodeImagePng(picture(3000, 1500, transparent = true))!!
        val out = prepareModelImage(png, "image/png")!!

        assertEquals("image/png", out.mediaType)
        assertEquals(1568 to 784, out.width to out.height)
        assertEquals(3000 to 1500, out.sourceWidth to out.sourceHeight)
        val decoded = decodeImageBytes(out.data)!!
        assertTrue(hasTransparency(decoded), "the clear background is still clear")
    }

    @Test
    fun aLargeOpaqueImageBecomesAJpeg() {
        val png = encodeImagePng(picture(1500, 3000, transparent = false))!!
        val out = prepareModelImage(png, "image/png")!!

        assertEquals("image/jpeg", out.mediaType)
        assertEquals(784 to 1568, out.width to out.height)
    }

    @Test
    fun aFileOverThePassthroughSizeIsReencodedEvenWhenItsEdgeFits() {
        // Noise compresses badly, so this 1200 x 1200 PNG is several megabytes.
        val bitmap = org.jetbrains.skia.Bitmap().apply { allocN32Pixels(1200, 1200, true) }
        var seed = 1
        bitmap.installPixels(ByteArray(1200 * 1200 * 4) { i ->
            seed = seed * 1103515245 + 12345
            if (i % 4 == 3) 0xFF.toByte() else (seed ushr 16).toByte()
        })
        val noisy = org.jetbrains.skia.Image.makeFromBitmap(bitmap).encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes
        assertTrue(noisy.size > 1_000_000, "${noisy.size}")

        val out = prepareModelImage(noisy, "image/png")!!
        assertEquals("image/jpeg", out.mediaType)
        assertTrue(out.data.size < noisy.size)
        assertEquals(1200 to 1200, out.width to out.height)
    }

    @Test
    fun aHeavySpriteWithinTheEdgeIsShrunkUntilItsPngFits() {
        // Noise with a clear corner: transparent, so it stays PNG, and too detailed to compress at 1200 px.
        val bitmap = org.jetbrains.skia.Bitmap().apply { allocN32Pixels(1200, 1200, false) }
        var seed = 7
        bitmap.installPixels(ByteArray(1200 * 1200 * 4) { i ->
            seed = seed * 1103515245 + 12345
            if (i % 4 == 3) (if (i < 4 * 1200 * 10) 0 else 0xFF).toByte()
            else if (i < 4 * 1200 * 10) 0 else (seed ushr 16).toByte()
        })
        val heavy = org.jetbrains.skia.Image.makeFromBitmap(bitmap).encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG)!!.bytes
        assertTrue(heavy.size > 1_500_000, "${heavy.size}")

        val out = prepareModelImage(heavy, "image/png")!!
        assertEquals("image/png", out.mediaType)
        assertTrue(out.width < 1200, "${out.width}")
        assertTrue(out.data.size < heavy.size)
    }

    @Test
    fun headersGiveTheSizeWithoutDecoding() {
        val pic = picture(321, 123, transparent = false)
        assertEquals(321 to 123, imageDimensions(encodeImagePng(pic)!!))
        assertEquals(321 to 123, imageDimensions(encodeImageJpeg(pic, 85)!!))
        val skia = org.jetbrains.skia.Image.makeFromEncoded(encodeImagePng(pic)!!)
        assertEquals(321 to 123, imageDimensions(skia.encodeToData(org.jetbrains.skia.EncodedImageFormat.WEBP, 80)!!.bytes))
        val gif = "GIF89a".encodeToByteArray() + byteArrayOf(0x41, 0x01, 0x7B, 0x00)
        assertEquals(321 to 123, imageDimensions(gif))
        assertNull(imageDimensions("hello, world, not an image".encodeToByteArray()))
    }

    @Test
    fun somethingThatIsNotAnImageGivesNull() {
        assertNull(prepareModelImage("plain text".encodeToByteArray(), "image/png"))
    }
}
