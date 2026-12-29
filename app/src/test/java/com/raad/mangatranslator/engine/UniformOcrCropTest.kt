package com.raad.mangatranslator.engine

import org.junit.Assert.*
import org.junit.Test

class UniformOcrCropTest {
    @Test fun retainsEveryNonWhitePixelAndPadding() {
        val w = 540
        val h = 960
        val pixels = IntArray(w * h) { -1 }
        for (y in 420..455) for (x in 170..290) pixels[y * w + x] = 0xff000000.toInt()
        pixels[512 * w + 390] = 0xfffefefe.toInt()
        val crop = checkNotNull(UniformOcrCrop.plan(pixels, w, h))
        assertTrue(crop.width >= 256 && crop.height >= 256)
        assertTrue(crop.width * crop.height < w * h)
        for (y in 0 until h) for (x in 0 until w) {
            if (pixels[y * w + x] != -1) {
                assertTrue(x in crop.left until crop.right && y in crop.top until crop.bottom)
            }
        }
        assertTrue(crop.left <= 170 - 48)
        assertTrue(crop.right >= 391 + 48)
    }

    @Test fun skipsBlankTexturedAndFullPages() {
        val w = 540
        val h = 960
        val pixels = IntArray(w * h) { -1 }
        assertNull(UniformOcrCrop.plan(pixels, w, h))
        pixels[0] = 0xff000000.toInt()
        assertNull(UniformOcrCrop.plan(pixels, w, h))
        pixels[0] = -1
        pixels[30 * w + 20] = 0xff000000.toInt()
        pixels[(h - 30) * w + w - 20] = 0xff000000.toInt()
        assertNull(UniformOcrCrop.plan(pixels, w, h))
    }

    @Test fun tinyInputsAreNotCropped() {
        assertNull(UniformOcrCrop.plan(IntArray(100 * 100) { -1 }, 100, 100))
    }

    @Test fun shiftedFingerprintMatchesOnlyIdenticalPixels() {
        val w = 540
        val h = 960
        val a = IntArray(w * h) { -1 }
        val b = IntArray(w * h) { -1 }
        for (y in 420..455) for (x in 170..290) {
            a[y * w + x] = 0xff000000.toInt()
            b[(y + 80) * w + x] = 0xff000000.toInt()
        }
        val x = checkNotNull(UniformOcrCrop.plan(a, w, h))
        val y = checkNotNull(UniformOcrCrop.plan(b, w, h))
        val first = UniformOcrCrop.fingerprint(a, w, x)
        val second = UniformOcrCrop.fingerprint(b, w, y)
        assertEquals(first, second)
        val cache = ShiftedOcrReuse<String>()
        cache.put(first, x.left, x.top, "raw")
        assertNull(cache.find(first, x.left, x.top))
        assertEquals("raw", cache.find(second, y.left, y.top))
        b[500 * w + 170] = 0xff010101.toInt()
        assertNull(cache.find(UniformOcrCrop.fingerprint(b, w, y), y.left, y.top))
        cache.clear()
        assertNull(cache.find(second, y.left, y.top))
    }
}
