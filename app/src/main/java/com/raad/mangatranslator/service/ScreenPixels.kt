package com.raad.mangatranslator.service

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Single capture worker. A borrowed buffer is valid only until the Image closes or the next pack. */
internal class ScreenPixels {
    private var scratch: ByteBuffer? = null
    private val digest = MessageDigest.getInstance("SHA-256")
    private var row = IntArray(0)

    /** A whole page may move between solid margins when a browser bar toggles.
     * Encode every removed pixel by its color and run length. Hash the rest
     * once, never sample through text or retain a copy of the page. */
    fun describe(pixels: ByteBuffer, width: Int, height: Int, cropTop: Int): PagePixels {
        require(width > 0 && height > 0 && pixels.remaining().toLong() == width * 4L * height)
        val data = pixels.duplicate()
        val base = data.position()
        val stride = width * 4
        val color = data.getInt(base)
        val words = data.asIntBuffer()
        val end = data.limit()
        fun plain(y: Int): Boolean {
            val start = base + y * stride
            if (data.getInt(start) != color || data.getInt(start + stride - 4) != color) return false
            if (row.size != width) row = IntArray(width)
            words.position(y * width)
            words.get(row)
            for (x in row.indices) if (row[x] != color) return false
            return true
        }
        val limit = minOf(256, height / 3)
        var above = 0
        var below = 0
        while (above < limit && plain(above)) above++
        while (below < limit && plain(height - 1 - below)) below++
        row.fill(0)
        data.position(base + above * stride)
        data.limit(end - below * stride)
        return PagePixels(fingerprint(data), if (above + below == 0) 0 else color, above, below, cropTop)
    }

    fun pack(buffer: ByteBuffer, rowStride: Int, width: Int, top: Int, height: Int): ByteBuffer {
        val bytes = Math.multiplyExact(width, 4)
        val total = Math.multiplyExact(height, bytes)
        require(top >= 0 && height > 0 && bytes > 0 && rowStride >= bytes)
        val offset = buffer.position() + top.toLong() * rowStride
        require(offset + (height - 1L) * rowStride + bytes <= buffer.limit())
        val plane = buffer.duplicate()
        if (bytes == rowStride) {
            plane.position(offset.toInt())
            plane.limit(offset.toInt() + total)
            return plane.slice()
        }
        val packed = scratch?.takeIf { it.capacity() >= total && it.capacity() / 2 <= total }
            ?: ByteBuffer.allocateDirect(total).also { scratch = it }
        packed.clear()
        for (row in 0 until height) {
            val from = offset.toInt() + row * rowStride
            plane.limit(from + bytes)
            plane.position(from)
            packed.put(plane)
        }
        packed.flip()
        return packed
    }

    /** Includes every visible pixel and excludes row padding. No downsampling or raw image storage. */
    fun fingerprint(pixels: ByteBuffer): String {
        digest.reset()
        digest.update(pixels.duplicate())
        return java.util.Base64.getEncoder().encodeToString(digest.digest())
    }
}

/** Only color, lengths and a digest are kept. The exact key includes position. */
data class PagePixels(val digest: String, val color: Int, val above: Int, val below: Int, val cropTop: Int) {
    val exact: String = "$digest:$color:$above:$below:$cropTop"

    fun shiftTo(next: PagePixels): Int? {
        if (cropTop != next.cropTop || color != next.color || digest != next.digest ||
            above + below != next.above + next.below) return null
        return (next.above - above).takeIf { it != 0 }
    }
}

internal class MotionWindow {
    // A second notification can follow a discrete page jump. A cache hit can
    // be drawn before the normal network gate, but never during a dense gesture.
    private var samples = 0
    private var last = -1L
    private var interval = 0L
    fun plan(eventMs: Long, deliveredMs: Long): ScrollPlan {
        val quiet = settle(eventMs)
        // Accessibility events may already have spent part of the window in Android.
        val age = (deliveredMs - eventMs).coerceIn(0L, 40L)
        val wait = if (samples == 1) quiet else (quiet - age).coerceAtLeast(40L)
        val replayWait = when {
            samples == 2 && interval in 75L..135L -> (64L - age).coerceAtLeast(24L)
            else -> wait
        }
        return ScrollPlan(replayWait, deliveredMs + wait, samples >= 3 && interval >= 50L)
    }

    fun settle(now: Long): Long {
        val gap = now - last
        interval = when {
            last < 0 || gap !in 1..240 -> 0L
            interval == 0L -> gap
            else -> (interval * 2 + gap) / 3
        }
        samples = if (interval == 0L) 1 else (samples + 1).coerceAtMost(3)
        last = now
        // Sparse accessibility events need a wider window to avoid translating mid-gesture.
        return if (interval == 0L) 112L else (interval + 55).coerceIn(90L, 190L)
    }
}

internal data class ScrollPlan(val captureInMs: Long, val workAtMs: Long, private val sustained: Boolean) {
    // After three spaced notifications the 50 ms shortcut can run between
    // every pair of events. Respect the existing quiet window in that case.
    val lookupInMs: Long get() = if (sustained) captureInMs else ScrollGuard.captureDelay(captureInMs)
}
