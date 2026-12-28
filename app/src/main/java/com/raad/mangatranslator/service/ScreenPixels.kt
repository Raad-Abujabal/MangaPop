package com.raad.mangatranslator.service

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Single capture worker. A borrowed buffer is valid only until the Image closes or the next pack. */
internal class ScreenPixels {
    private var scratch: ByteBuffer? = null
    private val digest = MessageDigest.getInstance("SHA-256")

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

internal class MotionWindow {
    private var last = -1L
    private var interval = 0L
    fun settle(now: Long): Long {
        val gap = now - last
        interval = when {
            last < 0 || gap !in 1..240 -> 0L
            interval == 0L -> gap
            else -> (interval * 2 + gap) / 3
        }
        last = now
        // Sparse accessibility events need a wider window to avoid translating mid-gesture.
        return if (interval == 0L) 112L else (interval + 55).coerceIn(90L, 190L)
    }
}
