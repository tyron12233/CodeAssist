package dev.ide.agent.ui

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.ide.ui.editor.preview.decodeImageBytes
import dev.ide.ui.editor.preview.decodeImageBytesSampled
import dev.ide.ui.editor.preview.encodeImageJpeg
import dev.ide.ui.editor.preview.encodeImagePng
import kotlin.math.max
import kotlin.math.roundToInt

/** An image ready to send to a model: [data] of [mediaType], [width] x [height], from a [sourceWidth] x [sourceHeight] original. */
class PreparedModelImage(
    val data: ByteArray,
    val mediaType: String,
    val width: Int,
    val height: Int,
    val sourceWidth: Int,
    val sourceHeight: Int,
)

/** The long edge an image for a model is scaled down to: what the providers resize to anyway, so more is waste. */
const val MODEL_IMAGE_EDGE = 1568

/** Under this, an image already small enough is sent as it is rather than re-encoded. */
private const val PASSTHROUGH_BYTES = 1_000_000

/** A re-encoded PNG larger than this is tried again at the next smaller edge. */
private const val MAX_PNG_BYTES = 1_500_000

/** The long edges a transparent image is tried at, largest first, until its PNG fits [MAX_PNG_BYTES]. */
private val PNG_EDGES = intArrayOf(MODEL_IMAGE_EDGE, 1024, 768)

/**
 * [bytes] made ready to send to a model, or null when they are not an image this platform can decode. An image
 * whose long edge is at most [MODEL_IMAGE_EDGE] and whose file is under [PASSTHROUGH_BYTES] is sent as it is.
 * Anything else is scaled to that edge and re-encoded: as PNG when it has transparency, since a sprite on a black
 * or white box would mislead the model about its edges, and as JPEG otherwise. [mediaType] is the file's own type,
 * or null when unknown, which rules out sending it unchanged.
 */
fun prepareModelImage(bytes: ByteArray, mediaType: String?): PreparedModelImage? {
    val header = imageDimensions(bytes)
    if (header != null && mediaType != null && fits(header.first, header.second, bytes)) {
        return PreparedModelImage(bytes, mediaType, header.first, header.second, header.first, header.second)
    }
    val decoded = if (header != null) {
        // Decode no larger than needed: the long edge stays at least MODEL_IMAGE_EDGE, the short one is free.
        val wide = header.first >= header.second
        decodeImageBytesSampled(bytes, if (wide) MODEL_IMAGE_EDGE else 0, if (wide) 0 else MODEL_IMAGE_EDGE)
    } else {
        decodeImageBytes(bytes)
    } ?: return null
    val sourceWidth = header?.first ?: decoded.width
    val sourceHeight = header?.second ?: decoded.height
    if (mediaType != null && fits(decoded.width, decoded.height, bytes)) {
        return PreparedModelImage(bytes, mediaType, decoded.width, decoded.height, sourceWidth, sourceHeight)
    }
    val first = scaledToEdge(decoded, MODEL_IMAGE_EDGE)
    val unscaled = first.width == sourceWidth && first.height == sourceHeight
    if (!hasTransparency(first)) {
        val jpeg = encodeImageJpeg(first, 85) ?: return null
        if (unscaled && mediaType != null && jpeg.size >= bytes.size) {
            return PreparedModelImage(bytes, mediaType, sourceWidth, sourceHeight, sourceWidth, sourceHeight)
        }
        return PreparedModelImage(jpeg, "image/jpeg", first.width, first.height, sourceWidth, sourceHeight)
    }
    for (edge in PNG_EDGES) {
        val image = if (edge == MODEL_IMAGE_EDGE) first else scaledToEdge(decoded, edge)
        val png = encodeImagePng(image) ?: return null
        if (edge == MODEL_IMAGE_EDGE && unscaled && mediaType != null && png.size >= bytes.size && bytes.size <= MAX_PNG_BYTES) {
            return PreparedModelImage(bytes, mediaType, sourceWidth, sourceHeight, sourceWidth, sourceHeight)
        }
        if (png.size <= MAX_PNG_BYTES || edge == PNG_EDGES.last()) {
            return PreparedModelImage(png, "image/png", image.width, image.height, sourceWidth, sourceHeight)
        }
    }
    return null
}

/** The media type of an image file name a model can read, or null. */
fun modelImageMediaType(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    else -> null
}

private fun fits(width: Int, height: Int, bytes: ByteArray): Boolean =
    max(width, height) <= MODEL_IMAGE_EDGE && bytes.size <= PASSTHROUGH_BYTES

private fun scaledToEdge(image: ImageBitmap, edge: Int): ImageBitmap {
    val longest = max(image.width, image.height)
    if (longest <= edge) return image
    val scale = edge.toFloat() / longest
    val w = (image.width * scale).roundToInt().coerceAtLeast(1)
    val h = (image.height * scale).roundToInt().coerceAtLeast(1)
    val scaled = ImageBitmap(w, h)
    Canvas(scaled).drawImageRect(
        image,
        srcOffset = IntOffset.Zero,
        srcSize = IntSize(image.width, image.height),
        dstOffset = IntOffset.Zero,
        dstSize = IntSize(w, h),
        paint = Paint().apply { filterQuality = FilterQuality.High },
    )
    return scaled
}

/** Whether any pixel is less than fully opaque. Read a band of rows at a time, so a large image needs no full copy. */
internal fun hasTransparency(image: ImageBitmap): Boolean {
    val rows = 32
    val buffer = IntArray(image.width * rows)
    var y = 0
    while (y < image.height) {
        val h = minOf(rows, image.height - y)
        image.readPixels(buffer, startX = 0, startY = y, width = image.width, height = h)
        for (i in 0 until image.width * h) if (buffer[i] ushr 24 != 0xFF) return true
        y += h
    }
    return false
}

/**
 * Width and height read from the file header of a PNG, GIF, JPEG or WebP, without decoding it; null for anything
 * else or a header too short to say.
 */
internal fun imageDimensions(b: ByteArray): Pair<Int, Int>? {
    fun u8(i: Int) = b[i].toInt() and 0xFF
    fun be16(i: Int) = (u8(i) shl 8) or u8(i + 1)
    fun le16(i: Int) = u8(i) or (u8(i + 1) shl 8)
    fun le24(i: Int) = u8(i) or (u8(i + 1) shl 8) or (u8(i + 2) shl 16)
    fun be32(i: Int) = (u8(i) shl 24) or (u8(i + 1) shl 16) or (u8(i + 2) shl 8) or u8(i + 3)
    fun ascii(i: Int, s: String) = b.size >= i + s.length && s.indices.all { u8(i + it) == s[it].code }
    val size: Pair<Int, Int>? = when {
        b.size >= 24 && u8(0) == 0x89 && ascii(1, "PNG") -> be32(16) to be32(20)
        b.size >= 10 && ascii(0, "GIF8") -> le16(6) to le16(8)
        b.size >= 30 && ascii(0, "RIFF") && ascii(8, "WEBP") -> when {
            ascii(12, "VP8 ") -> (le16(26) and 0x3FFF) to (le16(28) and 0x3FFF)
            ascii(12, "VP8L") -> {
                val b1 = u8(22); val b2 = u8(23); val b3 = u8(24)
                (1 + (((b1 and 0x3F) shl 8) or u8(21))) to (1 + (((b3 and 0x0F) shl 10) or (b2 shl 2) or ((b1 and 0xC0) shr 6)))
            }
            ascii(12, "VP8X") -> (1 + le24(24)) to (1 + le24(27))
            else -> null
        }
        b.size >= 4 && u8(0) == 0xFF && u8(1) == 0xD8 -> jpegDimensions(b)
        else -> null
    }
    return size?.takeIf { it.first > 0 && it.second > 0 }
}

private fun jpegDimensions(b: ByteArray): Pair<Int, Int>? {
    fun u8(i: Int) = b[i].toInt() and 0xFF
    fun be16(i: Int) = (u8(i) shl 8) or u8(i + 1)
    var i = 2
    while (i + 9 < b.size) {
        if (u8(i) != 0xFF) return null
        val marker = u8(i + 1)
        when {
            marker == 0xFF -> { i++; continue }
            marker == 0x01 || marker in 0xD0..0xD9 -> { i += 2; continue }
            marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC ->
                return be16(i + 7) to be16(i + 5)
        }
        i += 2 + be16(i + 2)
    }
    return null
}
