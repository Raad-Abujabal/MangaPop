package com.raad.mangatranslator.service

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class ScreenPixelsTest {
    private val pixels = ScreenPixels()
    @Test fun strideCropAndLastRowWithoutPadding() {
        val bytes = ByteBuffer.wrap(ByteArray(32) { it.toByte() })
        val roi = pixels.pack(bytes, 12, 2, 1, 2)
        val expected = ByteBuffer.wrap(ByteArray(16) { (it + 12 + if (it >= 8) 4 else 0).toByte() })
        assertEquals(expected, roi)
        assertEquals(0, bytes.position())
        assertEquals(pixels.fingerprint(expected), pixels.fingerprint(roi))
        assertEquals(0, roi.position())
    }
    @Test fun singleChangedOddPixelInvalidatesCache() {
        val b = ByteBuffer.allocateDirect(256)
        val prev = pixels.fingerprint(pixels.pack(b, 32, 8, 0, 8))
        b.put((3 * 8 + 5) * 4, 1)
        assertNotEquals(prev, pixels.fingerprint(pixels.pack(b, 32, 8, 0, 8)))
    }
    @Test fun paddingDoesNotAffectFingerprint() {
        val b = ByteBuffer.allocate(64)
        val old = pixels.fingerprint(pixels.pack(b, 16, 3, 0, 4))
        b.put(15, 42)
        assertEquals(old, pixels.fingerprint(pixels.pack(b, 16, 3, 0, 4)))
    }
    @Test(expected = IllegalArgumentException::class)
    fun truncatedPlaneIsRejected() {
        pixels.pack(ByteBuffer.allocate(12), 8, 2, 0, 2)
    }
    @Test fun fastAndSparseScrollHaveDifferentBoundedWindows() {
        val m = MotionWindow()
        assertEquals(112L, m.settle(1500))
        assertTrue(m.settle(1540) in 90L..110L)
        assertTrue(m.settle(1660) > 110L)
        assertEquals(112L, m.settle(2600))
        assertEquals(190L, m.settle(2800))
    }

    @Test fun pairedScrollCanReplayBeforeProviderAdmission() {
        val motion = MotionWindow()
        val first = motion.plan(1100, 1140)
        assertEquals(112L, first.captureInMs)
        val pair = motion.plan(1206, 1246)
        assertTrue(pair.captureInMs < pair.workAtMs - 1246)
        assertEquals(1206L + 106 + 55, pair.workAtMs)
        val continuous = motion.plan(1312, 1352)
        assertEquals(continuous.captureInMs, continuous.workAtMs - 1352)
        val reset = motion.plan(2400, 2400)
        assertEquals(112L, reset.captureInMs)
    }

    @Test fun denseScrollNeverStartsSpeculativeWork() {
        val motion = MotionWindow()
        repeat(20) {
            val time = 3500L + it * 40L
            val plan = motion.plan(time, time + 40)
            assertTrue(plan.captureInMs > 40)
            assertEquals(plan.captureInMs, plan.workAtMs - time - 40)
        }
    }
}
