package dev.ide.ui.editor.preview

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.Density
import dev.ide.ui.backend.UiDrawable
import dev.ide.ui.backend.UiVectorGradient
import dev.ide.ui.backend.UiVectorGroup
import dev.ide.ui.backend.UiVectorNode
import dev.ide.ui.backend.UiVectorPath
import org.jetbrains.skia.EncodedImageFormat
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A vector path whose fill or stroke is a gradient is drawn with it. Such a path used to reach the canvas with
 * no paint at all, so it was drawn as nothing: the circle below is the one from the report.
 */
class VectorGradientCanvasTest {

    private val reported = UiVectorGradient(
        kind = "linear",
        colors = listOf(0xFF5462E8L, 0xFF3B48D9L, 0xFF11187AL), offsets = listOf(0f, 0.55f, 1f),
        startX = 25f, startY = 25f, endX = 75f, endY = 75f,
    )
    private val circle = "M50,50m-27,0a27,27 0 1,0 54,0a27,27 0 1,0 -54,0"

    @Test
    fun aGradientFilledPathIsDrawnWithItsGradient() {
        val image = render(path(circle, fill = reported))
        assertEquals(0, alpha(image.getRGB(5, 5)), "outside the circle nothing is drawn")
        val start = image.getRGB(34, 34)
        val middle = image.getRGB(50, 50)
        val end = image.getRGB(66, 66)
        for (p in listOf(start, middle, end)) assertEquals(255, alpha(p), "the circle is filled, and opaque")
        // #5462E8 at the start runs to #11187A at the end: every channel falls along the gradient's line.
        assertTrue(blue(start) > blue(middle) && blue(middle) > blue(end), "blue falls: ${hex(start)} ${hex(middle)} ${hex(end)}")
        assertTrue(red(start) > red(end) + 30, "red falls: ${hex(start)} ${hex(end)}")
        assertTrue(blue(start) > 200 && blue(end) < 175, "the ends are near their stops: ${hex(start)} ${hex(end)}")
        // The gradient runs along the diagonal, so the two points across it from the centre match.
        assertTrue(kotlin.math.abs(blue(image.getRGB(60, 40)) - blue(image.getRGB(40, 60))) <= 6, "the cross diagonal is one colour")
    }

    /** The gradient's points are in the path's own coordinates, so a group carries the gradient with its path. */
    @Test
    fun aGroupMovesAPathsGradientWithIt() {
        val sideways = UiVectorGradient("linear", listOf(0xFFFF0000L, 0xFF0000FFL), listOf(0f, 1f), startX = 0f, endX = 40f)
        val plain = render(path("M0,0h40v40h-40z", fill = sideways))
        val moved = render(UiVectorGroup(translateX = 50f, translateY = 50f, children = listOf(path("M0,0h40v40h-40z", fill = sideways))))
        assertTrue(red(plain.getRGB(3, 20)) > 200 && blue(plain.getRGB(37, 20)) > 200, "red on the left, blue on the right")
        assertEquals(plain.getRGB(3, 20), moved.getRGB(53, 70), "the moved square starts with the same red")
        assertEquals(plain.getRGB(37, 20), moved.getRGB(87, 70), "and ends with the same blue")
    }

    @Test
    fun aGradientStrokeIsDrawnAndFillAlphaAppliesToAGradient() {
        val down = UiVectorGradient("linear", listOf(0xFF00FF00L, 0xFF00FF00L), listOf(0f, 1f), endY = 100f)
        val stroked = render(path("M10,50h80", stroke = down, strokeWidth = 10f))
        assertEquals(0xFF00FF00.toInt(), stroked.getRGB(50, 50), "the stroke is painted with its gradient")
        assertEquals(0, alpha(stroked.getRGB(50, 80)))

        val faded = render(path("M0,0h100v100h-100z", fill = down).copy(fillAlpha = 0.5f))
        assertTrue(alpha(faded.getRGB(50, 50)) in 120..135, "fillAlpha fades a gradient fill: ${alpha(faded.getRGB(50, 50))}")
    }

    @Test
    fun aRadialGradientIsCentredWhereItSays() {
        val radial = UiVectorGradient(
            "radial", listOf(0xFFFFFFFFL, 0xFF000000L), listOf(0f, 1f), centerX = 30f, centerY = 30f, radius = 30f,
        )
        val image = render(path("M0,0h100v100h-100z", fill = radial))
        assertTrue(red(image.getRGB(30, 30)) > 235, "white at the centre: ${hex(image.getRGB(30, 30))}")
        assertTrue(red(image.getRGB(45, 30)) in 90..165, "grey halfway out: ${hex(image.getRGB(45, 30))}")
        assertTrue(red(image.getRGB(90, 90)) < 10, "the last stop beyond the radius: ${hex(image.getRGB(90, 90))}")
    }

    /** Gradients a platform shader would refuse must not take the preview down with them. */
    @Test
    fun gradientsThatCannotBeShadersAreHandled() {
        assertNull(vectorGradientBrush(UiVectorGradient("linear", emptyList(), emptyList())))
        assertNull(
            vectorGradientBrush(UiVectorGradient("radial", listOf(0xFFFFFFFFL, 0xFF000000L), listOf(0f, 1f))),
            "a radial gradient with no radius paints nothing",
        )
        assertTrue(vectorGradientBrush(UiVectorGradient("linear", listOf(0xFF102030L), listOf(0f))) is SolidColor, "one stop is one colour")

        // Offsets written out of order, and fewer offsets than colours, still draw.
        val odd = UiVectorGradient("linear", listOf(0xFFFF0000L, 0xFF00FF00L, 0xFF0000FFL), listOf(0.8f, 0.2f), endX = 100f)
        assertEquals(255, alpha(render(path("M0,0h100v100h-100z", fill = odd)).getRGB(50, 50)))
    }

    private fun path(data: String, fill: UiVectorGradient? = null, stroke: UiVectorGradient? = null, strokeWidth: Float = 0f) =
        UiVectorPath(
            pathData = data, fillColor = null, strokeColor = null, strokeWidthVp = strokeWidth, fillAlpha = 1f, strokeAlpha = 1f,
            fillGradient = fill, strokeGradient = stroke,
        )

    /** A 100x100 vector holding [node], drawn one viewport unit to the pixel. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun render(node: UiVectorNode): BufferedImage {
        val vector = UiDrawable.Vector(
            widthDp = 100f, heightDp = 100f, viewportWidth = 100f, viewportHeight = 100f, rootAlpha = 1f, nodes = listOf(node),
        )
        val painter = UiDrawablePainter(vector, density = 1f)
        val scene = ImageComposeScene(width = 100, height = 100, density = Density(1f)) {
            Image(painter = painter, contentDescription = null, modifier = Modifier.fillMaxSize())
        }
        return try {
            scene.render()
            ImageIO.read(ByteArrayInputStream(scene.render(16_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes))
        } finally {
            scene.close()
        }
    }

    private fun alpha(argb: Int) = (argb ushr 24) and 0xFF
    private fun red(argb: Int) = (argb shr 16) and 0xFF
    private fun blue(argb: Int) = argb and 0xFF
    private fun hex(argb: Int) = "#%08X".format(argb)
}
