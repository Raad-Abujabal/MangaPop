package com.raad.mangatranslator.service

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class ScrollGuardTest {
    @Test fun longSwipeDebouncesLookupsWithoutMovingTheProviderGate() {
        for (gap in listOf(60L, 80L, 106L, 120L)) {
            val motion = MotionWindow()
            repeat(20) { i ->
                val t = 1000L + i * gap
                val plan = motion.plan(t, t + 40)
                if (i >= 2) {
                    assertTrue(plan.lookupInMs > gap)
                    assertEquals(t + gap + 55L, plan.workAtMs)
                } else assertTrue(plan.lookupInMs <= 50L)
                assertTrue(t + 40 + plan.lookupInMs <= plan.workAtMs)
            }
            assertEquals(50L, motion.plan(6000, 6040).lookupInMs)
        }
    }

    @Test fun highFrequencyEventsStillUseEarlyLookup() {
        val motion = MotionWindow()
        repeat(20) { i ->
            val t = 1000L + 40 * i
            assertEquals(50L, motion.plan(t, t + 40).lookupInMs)
        }
    }

    @Test fun earlyLookupNeverExtendsTheDeadline() {
        assertEquals(50L, ScrollGuard.captureDelay(175))
        assertEquals(24L, ScrollGuard.captureDelay(24))
    }

    @Test fun rejectShortOrChangedRechecks() {
        assertFalse(ScrollGuard.confirmed(31_999_999, true))
        assertFalse(ScrollGuard.confirmed(56_000_000, false))
        assertTrue(ScrollGuard.confirmed(56_000_000, true))
    }

    @Test fun grantAloneDoesNotMeanConnected() {
        assertEquals(ScrollMode.DISCONNECTED, ReadingSession.mode(true, false, true))
        assertEquals(ScrollMode.OFF, ReadingSession.mode(false, false, true))
        assertEquals(ScrollMode.FOLLOWING, ReadingSession.mode(true, true, true))
    }

    @Test fun explicitPauseSurvivesARebind() {
        for (connected in listOf(true, false))
            assertEquals(ScrollMode.PAUSED, ReadingSession.mode(true, connected, false))
    }

    @Test fun removedActivityGetsNoFutureCallbacks() {
        var calls = 0
        val listener: () -> Unit = { calls++ }
        ReadingSession.observe(listener)
        ReadingSession.observe(listener)
        ReadingSession.update()
        ReadingSession.remove(listener)
        ReadingSession.update()
        assertEquals(1, calls)
    }

    @Test fun motionIgnoresPaddingAndChrome() {
        val image = ByteBuffer.allocate(1040 * 512 + 7).apply { position(7) }
        fun read() = ScrollGuard.sample(image, 1040, 256, 60, 380)
        val first = read()
        for (i in 0 until 512) {
            image.put(7+i*1040+1030, 100)
            if (i < 60) for (x in 0..1023) image.put(7+i*1040+x, 100)
        }
        assertArrayEquals(first, read())
        assertEquals(7, image.position())
        for (i in 180..220) for (x in 0..1023) image.put(7+i*1040+x, 100)
        assertTrue(ScrollGuard.moved(first, read()))
    }

    @Test fun noiseAndSmallDecorationsDoNotTriggerNewWork() {
        val a = IntArray(768) { 127 }
        val b = IntArray(768) { 128 }
        for (i in 0..10) b[i] = 220
        assertFalse(ScrollGuard.moved(a, b))
        b[11] = 0
        assertTrue(ScrollGuard.moved(a, b))
    }
}
