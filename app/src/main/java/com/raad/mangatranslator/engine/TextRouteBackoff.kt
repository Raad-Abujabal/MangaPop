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

/** Limit silence only after the upload. Medium images must first establish
 * a working route. No shortened deadline for unknown or very large bodies. */
internal class VisionHeaderBudget {
    private val medium = 131_073L..524_288L
    private var observed = 0L
    private var mediumSuccesses = 0

    @Synchronized fun forBytes(bytes: Long): Long = when {
        bytes !in 1L..medium.last -> 20_000L
        bytes in medium && mediumSuccesses < 3 -> 20_000L
        else -> maxOf(14_500L, observed + 4_000L).coerceAtMost(20_000L)
    }

    @Synchronized fun observe(milliseconds: Long, bytes: Long) {
        if (milliseconds <= 0 || bytes <= 0) return
        observed = maxOf(observed, milliseconds.coerceAtMost(20_000L))
        if (bytes in medium) mediumSuccesses = minOf(mediumSuccesses + 1, 3)
    }

    @Synchronized fun stalled() {
        mediumSuccesses = 0
    }
}
