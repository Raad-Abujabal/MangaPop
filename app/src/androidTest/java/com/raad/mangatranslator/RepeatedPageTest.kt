package com.raad.mangatranslator

import android.graphics.*
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.raad.mangatranslator.engine.OcrEngine
import com.raad.mangatranslator.engine.OcrResult
import com.raad.mangatranslator.model.TranslatedBubble
import com.raad.mangatranslator.service.FrameReplayCache
import com.raad.mangatranslator.service.FrameSignature
import com.raad.mangatranslator.service.ScreenPixels
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

/** Sustained local processing on a disposable runner. Never opens the user's reader or network. */
@RunWith(AndroidJUnit4::class)
class RepeatedPageTest {
    @Test fun exactMarginsReplayAfterToolbarShiftWithoutMovingCachedBoxes() {
        val pixels = ScreenPixels()
        val cache = FrameReplayCache(24)
        val w = 1080
        val h = 1925
        val crop = 341
        val bytes = ByteBuffer.allocateDirect(w * h * 4)
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val paint = Paint().apply { color = Color.BLACK }
        fun draw(dy: Int) {
            image.eraseColor(Color.WHITE)
            canvas.drawRect(172f, 38f + dy, 780f, 1712f + dy, paint)
            bytes.clear()
            image.copyPixelsToBuffer(bytes)
            bytes.flip()
        }
        fun current(): FrameSignature {
            val page = pixels.describe(bytes, w, h, crop)
            return FrameSignature("screen|341|gemini_model|ar", w, h, "manga", "en",
                0L, intArrayOf(), exactDigest = page.exact, pagePixels = page)
        }
        try {
            draw(0)
            val base = current()
            val reference = FrameReplayCache(24)
            fun legacy() = base.copy(exactDigest = pixels.fingerprint(bytes), pagePixels = null)
            val bubble = TranslatedBubble(Rect(221, 500, 709, 640), "", "انتظرني",
                cavityLeft = 180, cavityRight = 760, cavityTop = 470, cavityBottom = 700,
                isUniformBalloon = true)
            reference.put(legacy(), listOf(bubble))
            assertEquals(bubble, reference.findMatch(legacy())!!.single())
            cache.put(base, listOf(bubble))
            draw(168)
            val target = current()
            assertFalse(base.isVisuallyIdentical(target))
            val shifted = cache.findMatch(target)!!.single()
            assertEquals(Rect(221, 668, 709, 808), shifted.bounds)
            assertEquals(638, shifted.cavityTop)
            assertEquals(868, shifted.cavityBottom)
            assertEquals(500, cache.findMatch(base)!!.single().bounds.top)
            assertNull(cache.findMatch(target.copy(sessionId = "screen|341|gtx|ar")))
            assertNull(cache.findMatch(target.copy(language = "ko")))
            val fallbackOnly = FrameReplayCache(4)
            fallbackOnly.put(base.recoveryRoute(), listOf(bubble))
            assertNull(fallbackOnly.findMatch(base))
            assertNull(fallbackOnly.findMatch(base.copy(sessionId = "screen|341|gtx|ar")))
            assertNull(fallbackOnly.findMatch(base.copy(sessionId = "screen|341|gemini_other|ar").recoveryRoute()))
            assertEquals(bubble, fallbackOnly.findMatch(base.recoveryRoute())!!.single())
            assertNull(cache.findMatch(target.copy(readingMode = "novel")))
            val fullUs = mutableListOf<Long>()
            val movedUs = mutableListOf<Long>()
            fun measure(i: Int, moved: Boolean) {
                val start = System.nanoTime()
                val result = if (moved) cache.findMatch(current()) else reference.findMatch(legacy())
                val elapsed = (System.nanoTime() - start) / 1000
                if (moved) assertEquals(shifted, result!!.single()) else assertNull(result)
                if (i >= 4) (if (moved) movedUs else fullUs).add(elapsed)
            }
            repeat(24) { i ->
                measure(i, i % 2 == 0)
                measure(i, i % 2 != 0)
            }
            bytes.putInt((973 * w + 561) * 4, Color.RED)
            assertNull(cache.findMatch(current()))
            assertEquals(1, cache.size())
            Log.i("MPDevice", "exactShift dy=168 n=20 oldHits=0 movedHits=20 changedHits=0 " +
                "missP50us=${fullUs.sorted()[9]} hitP50us=${movedUs.sorted()[9]}")
        } finally { image.recycle() }
    }

    @Test fun boundedReplayAndNativeOwnership() = runBlocking {
        if (InstrumentationRegistry.getArguments().getString("cloud") != "yes") return@runBlocking
        val engine = OcrEngine()
        val cache = FrameReplayCache(24)
        val pixels = ScreenPixels()
        val bytes = ByteBuffer.allocateDirect(1080 * 1925 * 4)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 52f }
        val start = SystemClock.elapsedRealtime()
        val cpu = android.os.Process.getElapsedCpuTime()
        var hits = 0
        try {
            repeat(120) { i ->
                val begin = SystemClock.elapsedRealtime()
                val image = Bitmap.createBitmap(1080, 1925, Bitmap.Config.ARGB_8888)
                image.eraseColor(Color.WHITE)
                val canvas = Canvas(image)
                canvas.drawText("Please wait for me", 100f, 350f, paint)
                canvas.drawText("The train is coming", 120f, 1460f, paint)
                image.setPixel(2 + i, 2, Color.BLUE)
                bytes.clear()
                image.copyPixelsToBuffer(bytes)
                bytes.flip()
                val signature = FrameSignature("synthetic", 1080, 1925, "manga", "en",
                    0L, intArrayOf(), exactDigest = pixels.fingerprint(bytes))
                assertNull(cache.findMatch(signature))
                val r = engine.recognizeText(image, "en", 0, "manga", recycleInputOnComplete = true)
                assertTrue(image.isRecycled)
                assertTrue(r is OcrResult.Success)
                val bubbles = (r as OcrResult.Success).candidates.map {
                    TranslatedBubble(it.bounds, it.text, "$i")
                }
                cache.put(signature, bubbles)
                val replay = cache.findMatch(signature.copy(exactDigest = pixels.fingerprint(bytes)))
                assertEquals(bubbles, replay)
                hits++
                assertTrue(cache.size() <= 24)
                val processing = SystemClock.elapsedRealtime() - begin
                if (i % 10 == 0 || i == 119) {
                    Log.i("MPDevice", "loop i=$i ms=$processing pss=${Debug.getPss()} pages=${cache.size()}")
                }
                delay((1500L - processing).coerceAtLeast(0L))
            }
            Log.i("MPDevice", "soak hits=$hits wall_ms=${SystemClock.elapsedRealtime()-start} cpu_ms=${android.os.Process.getElapsedCpuTime()-cpu}")
            assertEquals(120, hits)
            assertEquals(24, cache.size())
        } finally {
            cache.clear()
            engine.close()
        }
    }
}
