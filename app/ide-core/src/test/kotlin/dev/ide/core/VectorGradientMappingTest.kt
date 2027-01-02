package dev.ide.core

import dev.ide.android.support.preview.DrawablePreviewParser
import dev.ide.core.backend.DrawableMapping
import dev.ide.ui.backend.UiDrawable
import dev.ide.ui.backend.UiVectorPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A vector path filled through `<aapt:attr name="android:fillColor">` reaches the canvas with its gradient.
 * The preview drew such a path as nothing, because a path's paint was only ever a flat colour on the way there.
 */
class VectorGradientMappingTest {

    @Test
    fun aPathsInlineGradientReachesTheUiModel() {
        val xml = """
            <vector xmlns:android="http://schemas.android.com/apk/res/android"
                xmlns:aapt="http://schemas.android.com/aapt"
                android:width="100dp" android:height="100dp"
                android:viewportWidth="100" android:viewportHeight="100">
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
            </vector>
        """.trimIndent()
        val vector = DrawableMapping.toUi(DrawablePreviewParser.parse(xml)) as UiDrawable.Vector
        val path = vector.nodes.single() as UiVectorPath
        val g = assertNotNull(path.fillGradient, "the path has a fill to draw")
        assertNull(path.fillColor)
        assertEquals("linear", g.kind)
        assertEquals(listOf(0xFF5462E8L, 0xFF3B48D9L, 0xFF11187AL), g.colors)
        assertEquals(listOf(0f, 0.55f, 1f), g.offsets)
        assertEquals(listOf(25f, 25f, 75f, 75f), listOf(g.startX, g.startY, g.endX, g.endY))
        assertEquals("clamp", g.tile)
        assertNull(path.strokeGradient)
    }
}
