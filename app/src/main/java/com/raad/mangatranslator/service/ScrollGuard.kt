package com.raad.mangatranslator.service

import java.nio.ByteBuffer
import kotlin.math.abs

/** Motion hints only, never a cache key. Ignore the edges and the floating control. */
internal object ScrollGuard {
    private const val COLS = 24
    private const val ROWS = 32

    // Keep the original upload deadline. One 50 ms sampling interval is
    // enough to start an exact replay lookup after a scroll event.
    fun captureDelay(originalMs: Long) = minOf(originalMs, 50L)

    fun confirmed(waitedNs: Long, exactMatch: Boolean): Boolean =
        exactMatch && waitedNs >= 32_000_000L
    fun sample(buffer: ByteBuffer, stride: Int, width: Int, top: Int, height: Int): IntArray {
        val origin = buffer.position()
        return IntArray(COLS * ROWS) { i ->
            val col = (2 + i % COLS) * width / (COLS + 5)
            val line = top + ((1 + i / COLS) * height / (ROWS + 1))
            buffer.get(origin + line * stride + col * 4 + 1).toInt() and 255
        }
    }

    fun moved(a: IntArray, b: IntArray): Boolean {
        if (a.size != b.size) return true
        var changed = 0
        for (i in a.indices) {
            if (abs(a[i] - b[i]) > 20 && ++changed >= 12) return true
        }
        return false
    }
}
