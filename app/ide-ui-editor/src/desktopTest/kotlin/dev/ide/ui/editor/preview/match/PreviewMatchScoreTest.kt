package dev.ide.ui.editor.preview.match

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The score has to agree with a person looking at the two screens: these render a profile card and the near
 * misses a player would actually produce, and pin the order they score in rather than exact numbers.
 */
@OptIn(ExperimentalComposeUiApi::class)
class PreviewMatchScoreTest {

    /** The round's target, with the knobs a wrong attempt turns. */
    @Composable
    private fun ProfileCard(
        accent: Color = Color(0xFF3F51B5),
        showButton: Boolean = true,
        showAvatar: Boolean = true,
        top: Dp = 24.dp,
        name: String = "Ada Lovelace",
        buttonLabel: String = "Follow",
    ) {
        Column(Modifier.fillMaxSize().background(Color.White).padding(start = 24.dp, end = 24.dp, top = top)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showAvatar) Box(Modifier.size(56.dp).clip(CircleShape).background(accent))
                Column(Modifier.padding(start = 16.dp)) {
                    Text(name, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1B1B1F))
                    Text("Mathematician", fontSize = 14.sp, color = Color(0xFF5F5F66))
                }
            }
            Box(Modifier.padding(top = 20.dp).fillMaxWidth().height(96.dp).clip(RoundedCornerShape(16.dp)).background(Color(0xFFE8EAF6)))
            if (showButton) {
                Button(
                    onClick = {},
                    colors = ButtonDefaults.buttonColors(containerColor = accent),
                    modifier = Modifier.padding(top = 20.dp).fillMaxWidth(),
                ) { Text(buttonLabel) }
            }
        }
    }

    /** Something else entirely on the same canvas: a list of rows. */
    @Composable
    private fun SettingsList() {
        Column(Modifier.fillMaxSize().background(Color.White), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            repeat(7) { Box(Modifier.fillMaxWidth().height(48.dp).background(if (it % 2 == 0) Color(0xFF263238) else Color(0xFF455A64))) }
        }
    }

    private fun frame(density: Float = 2f, content: @Composable () -> Unit): PixelFrame {
        val scene = ImageComposeScene(width = (360 * density).toInt(), height = (320 * density).toInt(), density = Density(density)) {
            MaterialTheme { content() }
        }
        try {
            val image = scene.render().toComposeImageBitmap()
            val pixels = IntArray(image.width * image.height)
            image.readPixels(pixels)
            return PixelFrame(image.width, image.height, pixels)
        } finally {
            scene.close()
        }
    }

    private val target by lazy { frame { ProfileCard() } }
    private fun percent(density: Float = 2f, attempt: @Composable () -> Unit) = PreviewMatchScore.score(target, frame(density, attempt)).percent

    @Test
    fun theSameScreenIsAPerfectMatchAndABlankOneIsNone() {
        assertEquals(100, percent { ProfileCard() })
        assertEquals(0, percent { Box(Modifier.fillMaxSize().background(Color.White)) })
        // Two previews that have not drawn yet are not a perfect match: that ended a real round in a second.
        val blank = frame { Box(Modifier.fillMaxSize().background(Color.White)) }
        assertEquals(0, PreviewMatchScore.score(blank, blank).percent)
        assertEquals(false, PreviewMatchScore.hasContent(blank))
        assertEquals(true, PreviewMatchScore.hasContent(target))
    }

    @Test
    fun nearMissesScoreInTheOrderAPersonWouldRankThem() {
        val nudged = percent { ProfileCard(top = 28.dp) }
        val otherText = percent { ProfileCard(name = "Alan Turing") }
        val wrongColour = percent { ProfileCard(accent = Color(0xFFD32F2F)) }
        val noButton = percent { ProfileCard(showButton = false) }
        val onlyText = percent { ProfileCard(showButton = false, showAvatar = false) }
        val different = percent { SettingsList() }
        val report = "nudged=$nudged otherText=$otherText wrongColour=$wrongColour noButton=$noButton onlyText=$onlyText different=$different"
        println("PreviewMatchScore: $report")

        // A few dp off is close, and clearly short of a win.
        assertTrue(nudged in 60..94, report)
        // Missing or wrong pieces cost in proportion to how much of the screen they are.
        assertTrue(wrongColour < nudged, report)
        assertTrue(noButton < nudged, report)
        assertTrue(onlyText < noButton, report)
        assertTrue(wrongColour in 40..90 && noButton in 40..90, report)
        // Another screen altogether is nowhere near.
        assertTrue(different < 25 && different < onlyText, report)
        // Text is not read (documented): another name of similar length still scores high.
        assertTrue(otherText >= 85, report)
    }

    @Test
    fun theSameScreenAtAnotherDensityStillMatches() {
        // A phone with a different screen density renders the same dp canvas at another pixel size.
        val other = percent(density = 3f) { ProfileCard() }
        assertTrue(other >= 95, "same screen at 3x against a 2x target scored $other")
    }

    @Test
    fun theMismatchGridMarksWhereTheDifferenceIs() {
        val result = PreviewMatchScore.score(target, frame { ProfileCard(showButton = false) })
        val rowsWithMismatch = (0 until result.rows).filter { row -> (0 until result.columns).any { result.mismatch[row * result.columns + it] } }
        assertTrue(rowsWithMismatch.isNotEmpty(), "a missing button must be marked")
        // The button is in the lower half of the card; the header above it matches and stays unmarked.
        assertTrue(rowsWithMismatch.all { it > result.rows / 3 }, "marked rows $rowsWithMismatch of ${result.rows}")
    }

    @Test
    fun shrinkingAveragesEachBlockAndKeepsAFrameThatAlreadyFits() {
        // 4x2 down to 2x1: the left block is two black and two white pixels (mid grey), the right all red.
        val black = 0xFF000000.toInt(); val white = 0xFFFFFFFF.toInt(); val red = 0xFFFF0000.toInt()
        val small = shrink(intArrayOf(black, white, red, red, white, black, red, red), 4, 2, 2, 1)
        assertEquals(listOf(0xFF7F7F7F.toInt(), red), small.toList())
        val same = intArrayOf(1, 2, 3, 4)
        assertTrue(shrink(same, 2, 2, 2, 2) === same)
    }
}
