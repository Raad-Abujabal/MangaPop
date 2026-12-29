package com.raad.mangatranslator

import android.graphics.*
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.raad.mangatranslator.engine.*
import com.raad.mangatranslator.model.TranslatedBubble
import com.raad.mangatranslator.view.GhostTranslationOverlayView
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Same inputs on both revisions. No real provider, private files or system screenshots. */
@RunWith(AndroidJUnit4::class)
class PhaseTwoBenchTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()

    private fun bubbles(page: Int, n: Int, novel: Boolean) = List(n) { i ->
        val x = if (novel) 96 else 70 + (i % 2) * 515
        val y = 90 + (if (novel) i * 145 else i / 2 * 285)
        TranslatedBubble(Rect(x, y, x + if (novel) 860 else 370, y + 114),
            "fixture $page $i", "انتظرني عند البوابة، سنعود قبل أن يحلّ المساء. $page / $i",
            originalLineHeight = 44f, lineCount = 2)
    }

    @Test fun progressiveAndReplay() {
        for ((mode, n) in listOf("manga" to 2, "manga" to 12, "novel" to 10)) {
            lateinit var view: GhostTranslationOverlayView
            inst.runOnMainSync {
                view = GhostTranslationOverlayView(inst.targetContext)
                view.layout(0, 0, 1080, 1920)
                view.setReadingMode(mode)
            }
            for (trial in -2 until 20) {
                val batch = bubbles(trial, n, mode == "novel")
                inst.runOnMainSync {
                    view.clearImmediately()
                    val a = System.nanoTime()
                    view.updateBubbles(batch.take(1))
                    val b = System.nanoTime()
                    for (i in 2..n) view.updateBubbles(batch.take(i))
                    val c = System.nanoTime()
                    assertEquals(n, view.getRenderableBubbles().size)
                    view.clearImmediately()
                    val d = System.nanoTime()
                    view.updateBubbles(batch)
                    val e = System.nanoTime()
                    assertEquals(n, view.getRenderableBubbles().size)
                    if (trial >= 0) Log.i("MPDevice", "layout mode=$mode count=$n t=$trial firstUs=${(b-a)/1000} totalUs=${(c-a)/1000} replayUs=${(e-d)/1000}")
                }
            }
        }
    }

    @Test fun compareRenderedPixels() {
        val a = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val b = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        try {
            for (mode in listOf("manga","novel")) {
                lateinit var streamed: GhostTranslationOverlayView
                val values = bubbles(1, 8, mode == "novel").toMutableList()
                inst.runOnMainSync {
                    streamed = GhostTranslationOverlayView(inst.targetContext)
                    streamed.layout(0, 0, 1080, 1920)
                    streamed.setReadingMode(mode)
                }
                for (step in 1..12) {
                    if (step == 9) values[2] = values[2].copy(bounds = Rect(82, 214, 466, 315))
                    if (step == 10) values[0] = values[0].copy(translatedText = "أين أنت؟")
                    val shown = values.take(step)
                    val size = if (step >= 11) 19f else 15f
                    inst.runOnMainSync {
                        val fresh = GhostTranslationOverlayView(inst.targetContext)
                        fresh.layout(0, 0, 1080, 1920)
                        fresh.setReadingMode(mode)
                        if (step == 12) streamed.clearImmediately()
                        listOf(streamed to a, fresh to b).forEach { (v, image) ->
                            image.eraseColor(Color.TRANSPARENT)
                            v.setUserFontSize(size)
                            v.updateBubbles(shown)
                            v.draw(Canvas(image))
                        }
                    }
                    assertTrue("layout mismatch mode=$mode step=$step", a.sameAs(b))
                }
            }
        } finally { a.recycle(); b.recycle() }
    }

    @Test fun visionPayload() = runBlocking {
        val bitmap = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 28f; color = Color.BLACK }
        val reply = """{"candidates":[{"content":{"parts":[{"text":"[{\"box_2d\":[10,20,110,340],\"translation\":\"انتظر\"}]"}]},"finishReason":"STOP"}]}"""
        var bodyHash = ""
        var length = 0L
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = Buffer()
            chain.request().body!!.writeTo(buffer)
            length = buffer.size
            bodyHash = buffer.sha256().hex()
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .message("OK").code(200).body(reply.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val engine = TranslationEngine(geminiClient = client, geminiBaseUrl = "https://fixture.invalid")
        try {
            for (rows in listOf(6, 45)) {
                bitmap.eraseColor(Color.WHITE)
                repeat(rows) { canvas.drawText("Wait for me. Follow the signal to the gate. $it", 55f, 65f + it*40, ink) }
                for (trial in -3 until 20) {
                    val start = System.nanoTime()
                    val allocated = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong()
                    val result = withContext(PageTrace(trial.toLong())) {
                        engine.translateWithGeminiVision(bitmap, 0, "fixture", "manga")
                    }
                    val us = (System.nanoTime() - start) / 1000
                    val delta = Debug.getRuntimeStat("art.gc.bytes-allocated").toLong() - allocated
                    assertEquals("انتظر", result?.single()?.translatedText)
                    if (trial >= 0) Log.i("MPDevice", "vision rows=$rows t=$trial us=$us alloc=$delta bytes=$length sha=$bodyHash")
                }
            }
            assertEquals(46, calls)
        } finally { bitmap.recycle() }
    }
}