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
import com.raad.mangatranslator.service.ScrollPreview
import com.raad.mangatranslator.service.ScreenCaptureService.Captured
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer

/** Sustained local processing on a disposable runner. Never opens the user's reader or network. */
@RunWith(AndroidJUnit4::class)
class RepeatedPageTest {
    @Test fun compareMidGestureReplaysWithFixedInputTimes() {
        val cache = FrameReplayCache()
        val row = TranslatedBubble(Rect(100, 100, 290, 280), "", "انتظر")
        val frame = FrameSignature("fixture", 1080, 1925, "manga", "en",
            0L, intArrayOf(), exactDigest = "known")
        cache.put(frame, listOf(row))
        var before = 0
        var after = 0
        for (gap in listOf(60L, 80L, 106L, 120L)) {
            val motion = com.raad.mangatranslator.service.MotionWindow()
            repeat(20) { i ->
                val t = 1000L + i * gap
                val plan = motion.plan(t, t + 40)
                if (i == 19) {
                    assertEquals(listOf(row), cache.findMatch(frame))
                    assertNull(cache.findMatch(frame.copy(exactDigest = "new")))
                } else {
                    // Count opportunities, not display frames. Fixed deliveries 40 ms after event.
                    if (minOf(50L, plan.captureInMs) < gap && cache.findMatch(frame) != null) before++
                    if (plan.lookupInMs < gap && cache.findMatch(frame) != null) after++
                }
            }
        }
        Log.i("MPDevice", "midGestureReplayDue old=$before new=$after")
        assertEquals(76, before)
        assertEquals(8, after)
    }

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

    @Test fun earlyMissRefreshesOnceWhileHitsAndCancellationKeepOwnership() = runBlocking<Unit> {
        val first = FrameSignature("capture", 100, 80, "manga", "en", 0L, intArrayOf(), exactDigest = "early")
        val late = first.copy(exactDigest = "settled")
        val replay = Captured(late, 0, null, listOf(TranslatedBubble(Rect(1,2,40,65), "", "أهلا")))
        fun capture() = Captured(first, 0, Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888), null)
        assertSame(replay, replay.atAdmission(1) { error("cache hit must not wait") })
        val blank = capture()
        assertSame(blank, blank.atAdmission(1) { null })
        assertFalse(blank.bitmap!!.isRecycled)
        val newer = blank.atAdmission(1) { blank.copy(signature = late) }
        assertEquals("settled", newer.signature.exactDigest)
        assertFalse(blank.bitmap!!.isRecycled)
        assertSame(replay, newer.atAdmission(1) { replay })
        assertTrue(blank.bitmap!!.isRecycled)
        val cancelled = capture()
        val started = CompletableDeferred<Unit>()
        val job = launch {
            cancelled.atAdmission(1) { started.complete(Unit); awaitCancellation() }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(cancelled.bitmap!!.isRecycled)
    }

    @Test fun realBitmapCarriesOnlyUnchangedDialogueAndNeverCommitsIt() = runBlocking<Unit> {
        val frame = FrameSignature("reader|341|gemini|ar", 1080, 1925, "manga", "en",
            0L, intArrayOf(), exactDigest = "first")
        val next = frame.copy(exactDigest = "next")
        val top = 341
        val image = Bitmap.createBitmap(1080, 1925, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 31f }
        val left = TranslatedBubble(Rect(150, top+530, 440, top+670), "", "انتظرني",
            cavityLeft = 136, cavityRight = 455, cavityTop = top+514, cavityBottom = top+680,
            isUniformBalloon = true)
        val right = TranslatedBubble(Rect(520, top+910, 820, top+1070), "", "أين نحن؟")
        fun draw(dy: Int, change: Boolean) {
            image.eraseColor(Color.WHITE)
            canvas.drawText("Wait for me", 172f, 620f + dy, ink)
            canvas.drawText(if (change) "Stop right here" else "Where are we", 540f, 995f + dy, ink)
            if (dy < 0) canvas.drawText("New panel", 460f, 1680f, ink)
        }
        try {
            draw(0, false)
            val proof = checkNotNull(ScrollPreview.build(image, frame, top, listOf(left, right)))
            draw(-280, true)
            val same = proof.match(image, next, top, -280)
            val preview = same.single()
            assertEquals("انتظرني", preview.translatedText)
            assertEquals(top + 250, preview.bounds.top)
            assertEquals(top + 234, preview.cavityTop)
            assertEquals(top + 530, left.bounds.top)
            assertTrue(proof.match(image, next, top, -279).isEmpty())
            assertTrue(proof.match(image, next.copy(language = "ja"), top, -280).isEmpty())
            assertTrue(proof.match(image, next.copy(sessionId = "other"), top, -280).isEmpty())
            assertTrue(proof.match(image, next, top+1, -280).isEmpty())
            val fresh = preview.copy(bounds = Rect(preview.bounds).apply { offset(1, 2) },
                translatedText = "تمهّل")
            assertEquals(listOf(fresh), ScrollPreview.combine(listOf(fresh), same))
            assertEquals(2, ScrollPreview.combine(listOf(right), same).size)
            image.setPixel(196, 270, Color.RED)
            assertTrue(proof.match(image, next, top, -280).isEmpty())
            draw(280, false)
            assertEquals(2, proof.match(image, next, top, 280).size)
            draw(-1120, false)
            assertTrue(proof.match(image, next, top, -1120).isEmpty())
            image.eraseColor(Color.WHITE)
            assertNull(ScrollPreview.build(image, frame, top, listOf(left)))
            val buildUs = mutableListOf<Long>()
            val checkUs = mutableListOf<Long>()
            val renderUs = mutableListOf<Long>()
            val inst = InstrumentationRegistry.getInstrumentation()
            val output = Bitmap.createBitmap(1080, 1925+top, Bitmap.Config.ARGB_8888)
            try {
                lateinit var view: com.raad.mangatranslator.view.GhostTranslationOverlayView
                inst.runOnMainSync {
                    view = com.raad.mangatranslator.view.GhostTranslationOverlayView(inst.targetContext)
                    view.layout(0, 0, 1080, 1925+top)
                    view.setReadingMode("manga")
                }
                repeat(24) { i ->
                    draw(0, false)
                    val build = System.nanoTime()
                    val page = checkNotNull(ScrollPreview.build(image, frame, top, listOf(left, right)))
                    val ready = System.nanoTime()
                    val dy = if (i % 2 == 0) -280 else 280
                    draw(dy, true)
                    val start = System.nanoTime()
                    val hits = page.match(image, next, top, dy)
                    val checked = System.nanoTime()
                    assertEquals(1, hits.size)
                    inst.runOnMainSync {
                        view.clearImmediately()
                        output.eraseColor(Color.TRANSPARENT)
                        view.updateBubbles(hits)
                        view.draw(Canvas(output))
                    }
                    val end = System.nanoTime()
                    assertTrue(Color.alpha(output.getPixel(left.bounds.centerX(), left.bounds.centerY()+dy)) > 0)
                    assertEquals(0, Color.alpha(output.getPixel(right.bounds.centerX(), right.bounds.centerY()+dy)))
                    if (i >= 4) {
                        buildUs.add((ready-build)/1000)
                        checkUs.add((checked-start)/1000)
                        renderUs.add((end-start)/1000)
                    }
                }
                Log.i("MPDevice", "scrollCarry n=20 same=20 stale=0 buildMedUs=${buildUs.sorted()[9]} " +
                    "verifyMedUs=${checkUs.sorted()[9]} verifyDrawMedUs=${renderUs.sorted()[9]} " +
                    "verifyDrawP95Us=${renderUs.sorted()[18]}")
            } finally { output.recycle() }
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
