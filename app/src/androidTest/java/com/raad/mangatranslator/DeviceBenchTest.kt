package com.raad.mangatranslator

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.raad.mangatranslator.engine.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Runs on the signed device build. No reading of user settings, keys, files or screenshots. */
@RunWith(AndroidJUnit4::class)
class DeviceBenchTest {
    private val lines = linkedMapOf(
        "en" to "Please wait for me",
        "ja" to "明日また会いましょう",
        "ko" to "잠깐만 기다려 주세요"
    )

    @Test fun bundledOcr() = runBlocking {
        val engine = OcrEngine()
        try {
            for ((lang, line) in lines) for (size in listOf(54, 28)) repeat(4) { trial ->
                val bitmap = Bitmap.createBitmap(1080, 720, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size.toFloat(); color = Color.BLACK }
                val page = Canvas(bitmap)
                page.drawText(line, 90f, 200f, paint)
                page.drawText(line, 220f, 570f, paint)
                val begin = System.nanoTime()
                val result = engine.recognizeText(bitmap, lang, 0, "manga", recycleInputOnComplete = true)
                val ms = (System.nanoTime() - begin) / 1_000_000
                val items = (result as? OcrResult.Success)?.candidates.orEmpty()
                val exact = items.count { it.text.replace(" ", "") == line.replace(" ", "") }
                Log.i("MPDevice", "ocr lang=$lang px=$size trial=$trial ms=$ms items=${items.size} exact=$exact")
                assertTrue(bitmap.isRecycled)
                assertFalse(result is OcrResult.Failure)
            }
        } finally { engine.close() }
    }

    @Test fun optInProviderComparison() = runBlocking {
        if (InstrumentationRegistry.getArguments().getString("online") != "yes") return@runBlocking
        val samples = listOf(
            listOf("Wait for me!", "We can still catch the train."),
            listOf("Keep your voice down.", "Someone is outside.", "Can you see him?",
                "No. Stay here.", "I will be right back.", "Please be careful.")
        )
        val clients = listOf(TranslationEngine(enableSingleRequestCoalescing = true), TranslationEngine())
        for (trial in 0..2) for ((page, lines) in samples.withIndex()) for (step in 0..1) {
            val index = (step + trial + page) % 2
            val engine = clients[index]
            engine.clearCache()
            val calls = engine.actualNetworkCallCount.get()
            val start = System.nanoTime()
            var first = -1L
            val result = withTimeoutOrNull(12_000) {
                engine.translateBatchDetailed(lines, "en", "ar") {
                    if (first < 0) first = (System.nanoTime() - start) / 1_000_000
                }
            }
            val elapsed = (System.nanoTime() - start) / 1_000_000
            val good = (result as? TranslationBatchResult.FullSuccess)?.translations
                ?.count { it.any { ch -> ch in '\u0600'..'\u06ff' } } ?: 0
            if (first < 0 && good > 0) first = elapsed
            val used = engine.actualNetworkCallCount.get() - calls
            Log.i("MPDevice", "gtx strategy=$index count=${lines.size} trial=$trial calls=$used ms=$elapsed first=$first arabic=$good")
            if (engine.rateLimitCooldownUntilMs > System.currentTimeMillis()) return@runBlocking
            delay(1000)
        }
    }
}
