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
