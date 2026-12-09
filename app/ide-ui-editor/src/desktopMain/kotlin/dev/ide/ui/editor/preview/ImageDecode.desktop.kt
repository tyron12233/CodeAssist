package dev.ide.ui.editor.preview

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface

actual fun decodeImageBytes(bytes: ByteArray): ImageBitmap? =
    if (bytes.isEmpty()) null
    else runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()

actual fun decodeImageBytesSampled(bytes: ByteArray, coverWidth: Int, coverHeight: Int): ImageBitmap? {
    if (bytes.isEmpty()) return null
    return runCatching {
        val image = Image.makeFromEncoded(bytes)
        val sample = coverSampleSize(image.width, image.height, coverWidth, coverHeight)
        if (sample == 1) return@runCatching image.toComposeImageBitmap()
        // Skia decodes at full size; draw it once into a surface of the sampled size and keep only that.
        val w = (image.width / sample).coerceAtLeast(1)
        val h = (image.height / sample).coerceAtLeast(1)
        val surface = Surface.makeRasterN32Premul(w, h)
        surface.canvas.drawImageRect(
            image,
            Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
            Rect.makeWH(w.toFloat(), h.toFloat()),
            SamplingMode.LINEAR,
            null,
            true,
        )
        val scaled = surface.makeImageSnapshot().toComposeImageBitmap()
        image.close(); surface.close()
        scaled
    }.getOrNull()
}

// Desktop has no real-view runtime (no android.graphics.Bitmap) — the PNG path via decodeImageBytes is used.
actual fun nativeImageToBitmap(handle: Any?): ImageBitmap? = null

actual fun encodeImagePng(image: ImageBitmap): ByteArray? = runCatching {
    Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)?.bytes
}.getOrNull()

actual fun encodeImageJpeg(image: ImageBitmap, quality: Int): ByteArray? = runCatching {
    Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.JPEG, quality.coerceIn(0, 100))?.bytes
}.getOrNull()
