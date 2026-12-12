package dev.ide.ui.editor.preview

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap

actual fun decodeImageBytes(bytes: ByteArray): ImageBitmap? =
    if (bytes.isEmpty()) null
    else runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()

actual fun decodeImageBytesSampled(bytes: ByteArray, coverWidth: Int, coverHeight: Int): ImageBitmap? {
    if (bytes.isEmpty()) return null
    return runCatching {
        // Bounds first: the sample size is applied while decoding, so the full-size bitmap is never allocated.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = coverSampleSize(bounds.outWidth, bounds.outHeight, coverWidth, coverHeight)
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
    }.getOrNull()
}

actual fun nativeImageToBitmap(handle: Any?): ImageBitmap? =
    (handle as? android.graphics.Bitmap)?.let { runCatching { it.asImageBitmap() }.getOrNull() }

actual fun encodeImagePng(image: ImageBitmap): ByteArray? = runCatching {
    java.io.ByteArrayOutputStream().use { out ->
        // PNG ignores the quality argument, and lossless is what an icon needs.
        image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    }
}.getOrNull()

actual fun encodeImageJpeg(image: ImageBitmap, quality: Int): ByteArray? = runCatching {
    java.io.ByteArrayOutputStream().use { out ->
        image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.JPEG, quality.coerceIn(0, 100), out)
        out.toByteArray()
    }
}.getOrNull()
