package com.raad.mangatranslator.engine

/** Temporarily avoids repeating a failed text request for every new screen. */
class TextRouteBackoff(private val durationMs: Long = 30_000L) {
    private var retryAtMs = 0L

    @Synchronized fun isAllowed(nowMs: Long): Boolean = nowMs >= retryAtMs

    @Synchronized fun recordFailure(nowMs: Long) {
        retryAtMs = nowMs + durationMs
    }

    @Synchronized fun recordSuccess() {
        retryAtMs = 0L
    }
}
