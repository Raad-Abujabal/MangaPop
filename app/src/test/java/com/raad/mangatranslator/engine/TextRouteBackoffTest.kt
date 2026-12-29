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

    @Test fun densePagesAndSlowLinksKeepTheirBudget() {
        val route = TextRouteBackoff()
        assertEquals(5000L, route.requestBudgetMs(10, 100))
        assertEquals(5000L, route.requestBudgetMs(1, 900))
        val short = route.requestBudgetMs(2, 30)
        assertTrue(short in 2500L..3000L)
        route.observedNetwork(1900L)
        assertEquals(5000L, route.requestBudgetMs(2, 30))
        route.recordSuccess()
        assertEquals(5000L, route.requestBudgetMs(2, 30))
        route.observedNetwork(610L)
        assertEquals(short, route.requestBudgetMs(2, 30))
    }

    @Test fun headerBudgetProtectsLargePagesAndSlowSuccesses() {
        val budget = VisionHeaderBudget()
        assertEquals(20_000L, budget.forBytes(500_000))
        assertEquals(14_500L, budget.forBytes(76_281))
        budget.observe(12_150)
        assertEquals(16_150L, budget.forBytes(64_003))
        budget.observe(890)
        assertEquals(16_150L, budget.forBytes(64_003))
        budget.observe(18_000)
        assertEquals(20_000L, budget.forBytes(64_003))
    }
}
