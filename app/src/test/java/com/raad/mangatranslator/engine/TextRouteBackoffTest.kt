package com.raad.mangatranslator.engine

import org.junit.Assert.*
import org.junit.Test

class TextRouteBackoffTest {
    @Test fun failedRouteIsSkippedUntilCooldownEnds() {
        val backoff = TextRouteBackoff(30_000L)
        assertTrue(backoff.isAllowed(100L))
        backoff.recordFailure(100L)
        assertFalse(backoff.isAllowed(30_099L))
        assertTrue(backoff.isAllowed(30_100L))
    }

    @Test fun successResetsFailureState() {
        val backoff = TextRouteBackoff(30_000L)
        backoff.recordFailure(100L)
        backoff.recordSuccess()
        assertTrue(backoff.isAllowed(101L))
    }
}
