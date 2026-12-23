package dev.ide.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** [PreviewPacing]: the wait after a keystroke follows what a preview pass costs on this device. */
class PreviewPacingTest {

    @Test
    fun aFastDeviceKeepsTheShortestWait() {
        val pacing = PreviewPacing()
        assertEquals(PreviewPacing.MIN_DELAY, pacing.delay)
        pacing.onPass(100.milliseconds, completed = true)
        assertEquals(PreviewPacing.MIN_DELAY, pacing.delay)
    }

    @Test
    fun aSlowOneBacksOffToTheLongest() {
        val pacing = PreviewPacing()
        repeat(3) { pacing.onPass(900.milliseconds, completed = true) }
        assertEquals(PreviewPacing.MAX_DELAY, pacing.delay)
    }

    @Test
    fun aCancelledPassOnlyEverRaisesTheWait() {
        val pacing = PreviewPacing()
        pacing.onPass(200.milliseconds, completed = true)
        val before = pacing.delay
        pacing.onPass(5.milliseconds, completed = false)
        assertEquals(before, pacing.delay)
        pacing.onPass(400.milliseconds, completed = false)
        assertTrue(pacing.delay > before)
    }

    @Test
    fun oneStuckPassIsForgottenWithinAFewEdits() {
        val pacing = PreviewPacing()
        pacing.onPass(20.seconds, completed = true)
        repeat(4) { pacing.onPass(30.milliseconds, completed = true) }
        assertEquals(PreviewPacing.MIN_DELAY, pacing.delay)
    }
}
