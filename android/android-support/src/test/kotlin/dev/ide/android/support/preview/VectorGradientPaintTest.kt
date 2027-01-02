package dev.ide.android.support.preview

import dev.ide.android.support.icons.VectorDrawableWriter
import dev.ide.android.support.icons.recolored
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A vector path painted with a gradient. `fillColor`/`strokeColor` take more than a flat colour: a `<gradient>`
 * (or a colour `<selector>`) inlined through `<aapt:attr>`, or kept in a `res/color` file. Read as a flat colour
 * only, such a path had no paint at all, so the preview drew it as nothing while the app drew it normally.
 */
class VectorGradientPaintTest {

    private fun vector(body: String) = """
        <vector xmlns:android="http://schemas.android.com/apk/res/android"
            xmlns:aapt="http://schemas.android.com/aapt"
            android:width="100dp" android:height="100dp"
            android:viewportWidth="100" android:viewportHeight="100">
        $body
        </vector>
    """.trimIndent()

    private fun pathsOf(xml: String, resolver: DrawableResolver = DrawableResolver.NONE) =
        (DrawablePreviewParser.parse(xml, resolver) as DrawablePreview.Vector).spec.paths

    /** The path from the report, as written. */
    @Test
    fun anInlineLinearGradientIsThePathsFill() {
        val paths = pathsOf(
            vector(
                """
                <path android:pathData="M0,0h10v10h-10z" android:fillColor="#FF0000"/>
                <path android:pathData="M50,50m-27,0a27,27 0 1,0 54,0a27,27 0 1,0 -54,0">
                    <aapt:attr name="android:fillColor">
                        <gradient
                            android:type="linear"
                            android:startX="25"
                            android:startY="25"
                            android:endX="75"
                            android:endY="75">
                            <item android:offset="0.0" android:color="#5462E8" />
                            <item android:offset="0.55" android:color="#3B48D9" />
                            <item android:offset="1.0" android:color="#11187A" />
                        </gradient>
                    </aapt:attr>
                </path>
                """,
            ),
        )
        assertEquals(2, paths.size, "the gradient path is still one path, and its <aapt:attr> is not a node")
        assertEquals(0xFFFF0000L, paths[0].fillColor)
        assertNull(paths[0].fillGradient)

        val g = assertNotNull(paths[1].fillGradient, "the path has a fill")
        assertNull(paths[1].fillColor)
        assertEquals(GradientKind.LINEAR, g.kind)
        assertEquals(listOf(0xFF5462E8L, 0xFF3B48D9L, 0xFF11187AL), g.colors)
        assertEquals(listOf(0f, 0.55f, 1f), g.offsets)
        assertEquals(listOf(25f, 25f, 75f, 75f), listOf(g.startX, g.startY, g.endX, g.endY))
        assertEquals(GradientTile.CLAMP, g.tile)
        assertNull(paths[1].strokeGradient)
    }

    @Test
    fun aRadialStrokeGradientWithStartAndEndColours() {
        val path = pathsOf(
            vector(
                """
                <path android:pathData="M10,10h80" android:strokeWidth="4">
                    <aapt:attr name="android:strokeColor">
                        <gradient android:type="radial" android:centerX="50" android:centerY="50"
                            android:gradientRadius="40" android:tileMode="mirror"
                            android:startColor="#FFFFFF" android:centerColor="#80FF0000" android:endColor="#000000"/>
                    </aapt:attr>
                </path>
                """,
            ),
        ).single()
        val g = assertNotNull(path.strokeGradient)
        assertNull(path.fillGradient)
        assertEquals(GradientKind.RADIAL, g.kind)
        assertEquals(listOf(0xFFFFFFFFL, 0x80FF0000L, 0xFF000000L), g.colors)
        assertEquals(listOf(0f, 0.5f, 1f), g.offsets, "a centre colour sits halfway")
        assertEquals(listOf(50f, 50f, 40f), listOf(g.centerX, g.centerY, g.radius))
        assertEquals(GradientTile.MIRROR, g.tile)
    }

    /** `android:fillColor="@color/brand"` where `res/color/brand.xml` is a `<gradient>`, or a `<selector>`. */
    @Test
    fun aColourFileThatIsAGradientOrASelectorIsRead() {
        val resolver = object : DrawableResolver {
            override fun resolveColor(ref: String): Long? = if (ref.endsWith("/ink")) 0xFF101010L else null
            override fun resolveDimenDp(ref: String): Float? = null
            override fun resolveDrawable(ref: String): ResolvedDrawable? = null
            override fun resolveXml(ref: String): String? = when (ref) {
                "@color/brand" -> """<gradient xmlns:android="http://schemas.android.com/apk/res/android"
                    android:type="sweep" android:centerX="12" android:centerY="12">
                    <item android:offset="0" android:color="@color/ink"/>
                    <item android:offset="1" android:color="#FFFFFF"/></gradient>"""
                "@color/states" -> """<selector xmlns:android="http://schemas.android.com/apk/res/android">
                    <item android:state_pressed="true" android:color="#FF0000"/>
                    <item android:color="#00FF00"/></selector>"""
                else -> null
            }
        }
        val paths = pathsOf(
            vector(
                """
                <path android:pathData="M0,0h24v24h-24z" android:fillColor="@color/brand"/>
                <path android:pathData="M0,0h24v24h-24z" android:fillColor="@color/states"/>
                <path android:pathData="M0,0h24v24h-24z" android:fillColor="@color/ink"/>
                """,
            ),
            resolver,
        )
        val g = assertNotNull(paths[0].fillGradient)
        assertEquals(GradientKind.SWEEP, g.kind)
        assertEquals(listOf(0xFF101010L, 0xFFFFFFFFL), g.colors, "a stop's @color is resolved")
        assertEquals(0xFF00FF00L, paths[1].fillColor, "a selector gives its default state's colour")
        assertEquals(0xFF101010L, paths[2].fillColor, "a plain @color is still a flat colour")
        assertNull(paths[2].fillGradient)
    }

    @Test
    fun anInlineSelectorAndAnUnreadableGradientDoNotBreakThePath() {
        val paths = pathsOf(
            vector(
                """
                <path android:pathData="M0,0h24v24h-24z">
                    <aapt:attr name="android:fillColor">
                        <selector><item android:color="#112233"/></selector>
                    </aapt:attr>
                </path>
                <path android:pathData="M0,0h24v24h-24z">
                    <aapt:attr name="android:fillColor"><gradient android:type="linear"/></aapt:attr>
                </path>
                """,
            ),
        )
        assertEquals(0xFF112233L, paths[0].fillColor)
        assertNull(paths[1].fillGradient, "a gradient with no colours paints nothing")
        assertNull(paths[1].fillColor)
    }

    /** The icon importer writes a parsed vector back out: a gradient has to survive that, and be readable again. */
    @Test
    fun aGradientSurvivesBeingWrittenBackOut() {
        val gradient = VectorGradient(
            kind = GradientKind.LINEAR,
            colors = listOf(0xFF5462E8L, 0x803B48D9L, 0xFF11187AL), offsets = listOf(0f, 0.55f, 1f),
            startX = 25f, startY = 25f, endX = 75f, endY = 75f, tile = GradientTile.REPEAT,
        )
        val radial = VectorGradient(
            kind = GradientKind.RADIAL, colors = listOf(0xFFFFFFFFL, 0xFF000000L), offsets = listOf(0f, 1f),
            centerX = 50f, centerY = 50f, radius = 30f,
        )
        val spec = VectorSpec(
            widthDp = 100f, heightDp = 100f, viewportWidth = 100f, viewportHeight = 100f,
            nodes = listOf(
                VectorGroup(
                    translateX = 5f,
                    children = listOf(VectorPath("M0,0h100v100h-100z", fillGradient = gradient, strokeGradient = radial, strokeWidthVp = 2f)),
                ),
                VectorPath("M0,0h10v10h-10z", fillColor = 0xFF00FF00L),
            ),
        )
        val xml = VectorDrawableWriter.write(spec)
        assertTrue("xmlns:aapt=\"http://schemas.android.com/aapt\"" in xml, xml)
        assertTrue("<aapt:attr name=\"android:fillColor\">" in xml, xml)
        assertEquals(spec, (DrawablePreviewParser.parse(xml) as DrawablePreview.Vector).spec, xml)

        val plain = VectorDrawableWriter.write(spec.copy(nodes = listOf(spec.nodes[1])))
        assertTrue("aapt" !in plain, "a vector with no gradient is written as before:\n$plain")
    }

    @Test
    fun repaintingInOneColourReplacesAGradient() {
        val gradient = VectorGradient(GradientKind.LINEAR, listOf(0xFFFFFFFFL, 0xFF000000L), listOf(0f, 1f), endX = 24f)
        val spec = VectorSpec(
            widthDp = 24f, heightDp = 24f, viewportWidth = 24f, viewportHeight = 24f,
            nodes = listOf(VectorPath("M0,0h24v24h-24z", fillGradient = gradient)),
        )
        val path = spec.recolored(0xFF6200EEL).paths.single()
        assertEquals(0xFF6200EEL, path.fillColor)
        assertNull(path.fillGradient)
        assertNull(path.strokeColor, "a path with no stroke still has none")
    }
}
