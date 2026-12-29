package com.raad.mangatranslator.engine

/** Temporarily avoids repeating a failed text request for every new screen. */
class TextRouteBackoff(private val durationMs: Long = 30_000L) {
    private var retryAtMs = 0L
    private var latestNetworkMs = 0L

    // Small English pages have a full-page Vision fallback. Keep the original
    // allowance for long passages or slow links. Never learn from a cache hit.
    @Synchronized fun requestBudgetMs(items: Int, chars: Int): Long {
        if (items > 8 || chars > 360) return 5_000L
        return maxOf(2_500L + chars * 4L, latestNetworkMs * 3L).coerceAtMost(5_000L)
    }

    @Synchronized fun observedNetwork(ms: Long) {
        latestNetworkMs = ms.coerceIn(1L, 5_000L)
    }

    @Synchronized fun isAllowed(nowMs: Long): Boolean = nowMs >= retryAtMs

    @Synchronized fun recordFailure(nowMs: Long) {
        retryAtMs = nowMs + durationMs
    }

    @Synchronized fun recordSuccess() {
        retryAtMs = 0L
    }
}
