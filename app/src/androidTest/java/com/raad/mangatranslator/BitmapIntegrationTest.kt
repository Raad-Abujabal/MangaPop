package com.raad.mangatranslator

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.raad.mangatranslator.engine.OcrEngine
import com.raad.mangatranslator.engine.OcrResult
import com.raad.mangatranslator.service.FrameSignature
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Device tests: real Bitmap pixels and the bundled ML Kit recognizer, no network. */
@RunWith(AndroidJUnit4::class)
class BitmapIntegrationTest {
    @Test fun smallEditBetweenCoarseSamplesChangesSignature() {
        val original = Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888)
        original.eraseColor(Color.WHITE)
        val changed = original.copy(Bitmap.Config.ARGB_8888, true)
        try {
            changed.setPixel(85, 85, Color.BLACK)
            val first = FrameSignature.compute(original, "session", 160, 160, "novel", "en")
            val second = FrameSignature.compute(changed, "session", 160, 160, "novel", "en")
            assertFalse(first.isVisuallyIdentical(second))
        } finally { original.recycle(); changed.recycle() }
    }

    @Test fun nativeOcrOwnsAndThenReleasesNovelInput() = runBlocking {
        val image = Bitmap.createBitmap(1000, 300, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        Canvas(image).drawText("The traveler opened the quiet library door.", 25f, 150f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 42f })
        val engine = OcrEngine()
        try {
            val result = withTimeout(30_000) {
                engine.recognizeText(image, "en", 0, "novel", recycleInputOnComplete = true)
            }
            assertTrue("Expected recognition using the real bundled model: $result", result is OcrResult.Success)
            assertTrue(image.isRecycled)
        } finally { engine.close() }
    }

    @Test fun rejectedInputOfClosedEngineIsReleased() = runBlocking {
        val engine = OcrEngine()
        engine.close()
        val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        val result = engine.recognizeText(image, "en", 0, "novel", recycleInputOnComplete = true)
        assertTrue(result is OcrResult.Failure)
        assertTrue(image.isRecycled)
    }
}
