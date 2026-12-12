package dev.ide.ui.editor.preview

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Decode encoded image bytes (PNG/WebP/JPEG/…) into a Compose [ImageBitmap] for the bitmap preview.
 * Resolved per platform: Skia (`org.jetbrains.skia.Image`) on desktop, `BitmapFactory` on Android.
 * Returns null on an undecodable/empty buffer.
 */
expect fun decodeImageBytes(bytes: ByteArray): ImageBitmap?

/**
 * Decode [bytes] at no more resolution than a [coverWidth] x [coverHeight] pixel box needs: the result still
 * covers that box (so a Crop draw stays sharp), but a 2160 x 4680 screenshot drawn into a 300 x 600 card is
 * no longer held as a 40 MB bitmap. Never larger than [MAX_DECODE_DIM] on a side either, so an image with
 * absurd dimensions cannot allocate past what a canvas will draw. A box dimension of 0 or less means
 * "no constraint on that side". Null on an undecodable/empty buffer.
 */
expect fun decodeImageBytesSampled(bytes: ByteArray, coverWidth: Int, coverHeight: Int): ImageBitmap?

/** The largest side [decodeImageBytesSampled] will produce. Android's canvas refuses bitmaps far beyond this. */
const val MAX_DECODE_DIM = 4096

/**
 * The power-of-two sample size for an [srcWidth] x [srcHeight] source that still covers the box, then halved
 * further until neither side exceeds [MAX_DECODE_DIM]. Shared so every platform downsizes by the same rule.
 */
fun coverSampleSize(srcWidth: Int, srcHeight: Int, coverWidth: Int, coverHeight: Int): Int {
    var sample = 1
    fun covers(s: Int) = (coverWidth <= 0 || srcWidth / s >= coverWidth) && (coverHeight <= 0 || srcHeight / s >= coverHeight)
    if (coverWidth > 0 || coverHeight > 0) while (covers(sample * 2) && sample < 64) sample *= 2
    while ((srcWidth / sample > MAX_DECODE_DIM || srcHeight / sample > MAX_DECODE_DIM) && sample < 256) sample *= 2
    return sample
}

/**
 * Wrap a live native image handle (an `android.graphics.Bitmap` from the on-device real-view render, carried
 * as `Any?`) into a Compose [ImageBitmap] with no encode/decode. Android wraps the Bitmap directly; desktop
 * never produces one and returns null (the PNG path via [decodeImageBytes] is used instead).
 */
expect fun nativeImageToBitmap(handle: Any?): ImageBitmap?

/**
 * Encode an [ImageBitmap] as PNG bytes. The app-icon studio rasterises its vector layers on a Compose canvas
 * (the only place a canvas exists) and hands the encoded bytes back to the engine to write, so this is the
 * one step that genuinely needs a platform image codec. Resolved per platform: Skia on desktop,
 * `Bitmap.compress` on Android. Returns null when encoding fails.
 */
expect fun encodeImagePng(image: ImageBitmap): ByteArray?

/**
 * Encode an [ImageBitmap] as JPEG at [quality] (0..100). For a photo or screenshot sent to a model, where PNG
 * would be several times the size for no visible gain. Returns null when encoding fails.
 */
expect fun encodeImageJpeg(image: ImageBitmap, quality: Int = 85): ByteArray?
