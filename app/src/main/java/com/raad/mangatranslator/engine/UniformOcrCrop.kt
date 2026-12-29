package com.raad.mangatranslator.engine

/**
 * Conservative experimental OCR input crop. Only removes exact opaque white
 * outer pixels; never changes recognition scale or crops any non-white pixel.
 * Leave generous padding and require a meaningful area saving.
 */
internal object UniformOcrCrop {
    data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
    }

    data class Fingerprint(val width: Int, val height: Int, val sha256: String)

    /** Hash every crop pixel in row order, not its position or the excluded white margin. */
    fun fingerprint(pixels: IntArray, stride: Int, crop: Bounds): Fingerprint {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val row = java.nio.ByteBuffer.allocate(crop.width * 4)
        val ints = row.asIntBuffer()
        for (y in crop.top until crop.bottom) {
            ints.clear()
            ints.put(pixels, y * stride + crop.left, crop.width)
            digest.update(row.array())
        }
        return Fingerprint(crop.width, crop.height,
            java.util.Base64.getEncoder().encodeToString(digest.digest()))
    }

    fun plan(pixels: IntArray, width: Int, height: Int): Bounds? {
        if (width < 256 || height < 256 || width.toLong() * height > pixels.size) return null
        val white = -1
        val area = width * height
        if (pixels[0] != white || pixels[width - 1] != white ||
            pixels[area - width] != white || pixels[area - 1] != white) return null
        var left = width
        var top = height
        var right = 0
        var bottom = 0
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                if (pixels[row + x] != white) {
                    if (x < left) left = x
                    if (x >= right) right = x + 1
                    if (y < top) top = y
                    bottom = y + 1
                }
            }
        }
        if (right <= left || bottom <= top) return null
        val pad = maxOf(48, minOf(width, height) / 12)
        fun interval(lo: Int, hi: Int, size: Int): Pair<Int, Int> {
            var a = (lo - pad).coerceAtLeast(0)
            var b = (hi + pad).coerceAtMost(size)
            if (b - a < 256) {
                a = (a - (256 - (b - a)) / 2).coerceAtLeast(0)
                b = (a + 256).coerceAtMost(size)
                a = (b - 256).coerceAtLeast(0)
            }
            return a to b
        }
        val (x0, x1) = interval(left, right, width)
        val (y0, y1) = interval(top, bottom, height)
        val crop = Bounds(x0, y0, x1, y1)
        return crop.takeIf { it.width.toLong() * it.height * 10 <= area.toLong() * 7 }
    }
}
