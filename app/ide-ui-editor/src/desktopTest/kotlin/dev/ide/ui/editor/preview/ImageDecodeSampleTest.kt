package dev.ide.ui.editor.preview

import org.jetbrains.skia.Surface
import org.jetbrains.skia.EncodedImageFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ImageDecodeSampleTest {

    @Test
    fun sampleStillCoversTheBox() {
        // A 2160 x 4680 phone screenshot in a 300 x 600 card: 1/4 is 540 x 1170 (covers), 1/8 would not.
        assertEquals(4, coverSampleSize(2160, 4680, 300, 600))
        // Smaller than the box: never upscaled, never sampled.
        assertEquals(1, coverSampleSize(192, 192, 256, 256))
        // Only the height constrains (the listing's screenshot strip).
        assertEquals(2, coverSampleSize(1080, 2400, 0, 900))
    }

    @Test
    fun hugeImagesAreCappedEvenWithoutABox() {
        // 5000 x 10000 fits in a 2 MB upload as a flat PNG; it must not decode at full size.
        val s = coverSampleSize(5000, 10000, 0, 0)
        assertTrue(10000 / s <= MAX_DECODE_DIM, "sample $s leaves ${10000 / s} px")
    }

    @Test
    fun skiaPathDecodesAtTheSampledSize() {
        val surface = Surface.makeRasterN32Premul(1200, 2400)
        val png = surface.makeImageSnapshot().encodeToData(EncodedImageFormat.PNG)!!.bytes
        val image = assertNotNull(decodeImageBytesSampled(png, 300, 600))
        assertEquals(300, image.width)
        assertEquals(600, image.height)
    }
}
