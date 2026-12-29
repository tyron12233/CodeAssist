package dev.ide.platform

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A fork asked for a heap the runtime cannot place aborts, and Android files the abort as a crash of the app.
 * The limit does not move, so the record keeps a refused heap from being asked for at every start of the
 * Kotlin compiler VM (#1818: 2048MB aborted, then 1536MB started, each time the VM came up).
 */
class ForkHeapRecordTest {
    private fun file(): File = File(Files.createTempDirectory("fork-heap").toFile(), "fork-heap.properties")

    @Test
    fun aRefusedHeapIsRememberedAcrossSessions() {
        val f = file()
        ForkHeapRecord(f, "build-1").apply {
            assertFalse(refuses(2048), "nothing is known yet")
            started(1536); refused(2048)
        }
        val next = ForkHeapRecord(f, "build-1")
        assertTrue(next.refuses(2048))
        assertTrue(next.refuses(3072), "and anything larger")
        assertFalse(next.refuses(1792), "what lies between is unknown, so it may be tried")
        assertFalse(next.refuses(1536))
        assertEquals(2048, next.smallestRefusedMb)
    }

    @Test
    fun aSmallerRefusalLowersTheLimitAndALargerOneDoesNot() {
        val r = ForkHeapRecord(file(), "build-1")
        r.started(1024); r.refused(2048); r.refused(3072)
        assertEquals(2048, r.smallestRefusedMb)
        r.refused(1792)
        assertEquals(1792, r.smallestRefusedMb)
    }

    @Test
    fun anOsUpdateStartsTheRecordOver() {
        val f = file()
        ForkHeapRecord(f, "build-1").apply { started(1536); refused(2048) }
        val updated = ForkHeapRecord(f, "build-2")
        assertFalse(updated.refuses(2048), "another runtime, another limit")
        assertNull(updated.smallestRefusedMb)
    }

    @Test
    fun aHeapThatStartsOverrulesARecordThatSaysItCannot() {
        val f = file()
        val r = ForkHeapRecord(f, "build-1")
        r.started(1024); r.refused(1536)
        r.started(1536)
        assertFalse(r.refuses(1536))
        assertFalse(ForkHeapRecord(f, "build-1").refuses(2048), "the contradicted limit is gone, not kept")
    }

    @Test
    fun aRefusalBelowAHeapKnownToStartIsNotBelieved() {
        val r = ForkHeapRecord(file(), "build-1")
        r.started(1536)
        r.refused(1024)   // an abort for some other reason
        assertFalse(r.refuses(1024))
    }

    @Test
    fun anUnreadableOrMissingFileMeansNothingIsKnown() {
        val f = file()
        f.writeBytes(byteArrayOf(0, 1, 2, 3))
        val r = ForkHeapRecord(f, "build-1")
        assertFalse(r.refuses(4096))
        r.started(768)   // and it can be written again
        assertFalse(ForkHeapRecord(f, "build-1").refuses(4096))
    }
}
