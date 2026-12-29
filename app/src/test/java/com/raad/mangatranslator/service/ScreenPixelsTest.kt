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
    @Test fun contentChangesCountOnlyKnownAndroidDeliveryTime() {
        fun waitFor(event: Long) = ScrollAccessibilityService.remainingQuietMs(180L, event, 2_000L)
        assertEquals(180L, waitFor(0))
        assertEquals(180L, waitFor(2_001))
        assertEquals(173L, waitFor(1_993))
        assertEquals(140L, waitFor(1_960))
        assertEquals(140L, waitFor(200))
    }

    @Test fun marginOffsetsRequireEveryContentPixelAndBothBorders() {
        val w = 17
        val h = 80
        fun frame(offset: Int, change: Int = -1, fill: Int = -1): PagePixels {
            val bytes = ByteBuffer.allocateDirect(8 + w * h * 4)
            bytes.position(8)
            repeat(h * w) { i ->
                val y = i / w - offset
                bytes.putInt(when {
                    i == change -> 123
                    y in 0..54 -> 1 + y * w + i % w
                    else -> fill
                })
            }
            bytes.position(8)
            return pixels.describe(bytes, w, h, 501).also { assertEquals(8, bytes.position()) }
        }
        val base = frame(3)
        val next = frame(18)
        assertNotEquals(base.exact, next.exact)
        assertEquals(15, base.shiftTo(next))
        assertEquals(-15, next.shiftTo(base))
        assertNull(base.shiftTo(frame(18, fill = 0)))
        assertNull(base.shiftTo(next.copy(cropTop = 502)))
        assertNull(base.shiftTo(frame(18, 7)))
        assertNull(base.shiftTo(frame(18, 41 * w + 3)))
        assertNull(base.shiftTo(frame(18, 79 * w + 6)))
        assertNull(base.shiftTo(frame(27))) // bottom of content has scrolled out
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
