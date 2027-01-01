package com.raad.mangatranslator

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.raad.mangatranslator.engine.*
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/** Only synthetic pixels and in-process replies. No sockets or real credentials. */
@RunWith(AndroidJUnit4::class)
class DeviceSafetyTest {
    @Test fun mainScreenGateFollowsActivityRecreation() {
        if (InstrumentationRegistry.getArguments().getString("cloud") != "yes") return
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            activity.onActivity { assertTrue(MainActivity.isOnScreen) }
            activity.recreate()
            activity.onActivity { assertTrue(MainActivity.isOnScreen) }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertFalse(MainActivity.isOnScreen)
        }
    }

    @Test fun autoCanReadKoreanWhenLatinFindsNoText() = runBlocking {
        val bitmap = Bitmap.createBitmap(1080, 720, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 54f }
        val page = Canvas(bitmap)
        page.drawText("잠깐만 기다려 주세요.", 140f, 180f, ink)
        page.drawText("우리 내일 다시 만나요.", 135f, 560f, ink)
        val engine = OcrEngine()
        try {
            val primary = engine.recognizeText(bitmap, "en", 0, "manga")
            val result = engine.recognizeText(bitmap, "auto", 0, "manga", recycleInputOnComplete = true)
            assertTrue(bitmap.isRecycled)
            assertTrue(result is OcrResult.Success)
            val texts = (result as OcrResult.Success).candidates.map { it.text }
            val hits = texts.count { line -> line.any { it in '\uAC00'..'\uD7A3' } }
            android.util.Log.i("MPDevice", "auto latinEmpty=${primary === OcrResult.Empty} korean=$hits")
            if (primary === OcrResult.Empty) assertTrue(hits > 0)
        } finally { engine.close() }
    }

    @Test fun wholePageUsesOneVisionCallAndPreservesGeometry() = runBlocking {
        val calls = AtomicInteger()
        val expected = listOf("انتظرني!", "نستطيع اللحاق بالقطار.")
        val items = expected.mapIndexed { i, ar ->
            mapOf("box_2d" to listOf(i * 500 + 20, 100, i * 500 + 260, 900), "translation" to ar)
        }
        val gson = Gson()
        val reply = """data: {"candidates":[{"content":{"parts":[{"text":${gson.toJson(gson.toJson(items))}}]},"finishReason":"STOP"}]}""" + "\n\n"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .message("OK").code(200).body(reply.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val engine = TranslationEngine(geminiClient = client, geminiBaseUrl = "https://fixture.invalid")
        val bitmap = Bitmap.createBitmap(500, 1000, Bitmap.Config.ARGB_8888)
        try {
            val result = withTimeout(5000) {
                engine.translateWithGeminiVision(bitmap, 37, "fixture", "manga") { }
            }
            assertEquals(expected, result?.map { it.translatedText })
            assertEquals(listOf(57,557), result?.map { it.bounds.top })
            assertEquals(1, calls.get())
        } finally { bitmap.recycle() }
    }

    @Test fun denseLatinRecoveryReadsSmallTypeAtCaptureResolution() = runBlocking<Unit> {
        val image = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        val canvas = Canvas(image)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        val lines = listOf("Wait by the river", "Look at the sky", "Follow the path",
            "Where is the map", "We have no time", "Meet me at dawn",
            "I know the way", "Cross the bridge", "Open the gates",
            "Keep your promise", "Take my hand", "Come back soon")
        lines.forEachIndexed { i, line ->
            paint.textSize = 16f + (i % 4) * 2
            canvas.drawText(line, 100f + 510 * (i % 2), 180f + 295 * (i / 2), paint)
        }
        fun clean(s: String) = s.lowercase().filter { it.isLetter() }
        fun exact(result: OcrResult): Int {
            val found = (result as? OcrResult.Success)?.candidates.orEmpty().map { clean(it.text) }
            return lines.count { line -> found.any { clean(line) in it } }
        }
        val engine = OcrEngine()
        try {
            val normal = engine.recognizeText(image, "en", 37, "manga")
            val recovery = engine.recognizeText(image, "en", 37, "manga", recoverEmptyVision = true)
            val normalCount = exact(normal)
            val native = exact(recovery)
            android.util.Log.i("MPDevice", "denseRecovery phrases=${lines.size} normal=$normalCount native=$native")
            assertTrue("normal=$normalCount", normalCount >= 10)
            assertTrue("native=$native normal=$normalCount", native >= 10 && native >= normalCount)
            val items = (recovery as OcrResult.Success).candidates
            assertTrue(items.all { it.bounds.top >= 37 && it.bounds.bottom <= image.height + 37 })
            assertTrue(items.any { it.bounds.centerY() in 193..222 && it.bounds.centerX() < 500 })
        } finally { engine.close(); image.recycle() }
    }

    @Test fun failedVisionCanRecoverJapaneseWhenEnglishIsEmpty() = runBlocking<Unit> {
        val b = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.WHITE)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 47f; color = Color.BLACK }
        val canvas = Canvas(b)
        canvas.drawText("ここで待ってください。", 170f, 510f, p)
        canvas.drawText("明日また会いましょう。", 135f, 1270f, p)
        val engine = OcrEngine()
        try {
            val base = engine.recognizeText(b, "en", 0, "manga")
            val result = engine.recognizeText(b, "en", 0, "manga", recoverEmptyVision = true)
            assertTrue(result is OcrResult.Success)
            val success = result as OcrResult.Success
            if (base === OcrResult.Empty) {
                assertEquals("ja", success.recoveredLanguage)
                assertTrue(success.candidates.any { it.text.contains("待") })
            } else assertNull(success.recoveredLanguage)
            android.util.Log.i("MPDevice", "rescue empty=${base === OcrResult.Empty} recovered=${success.recoveredLanguage}")
        } finally { engine.close(); b.recycle() }
    }

    @Test fun repeatedUnsortedOverlayKeepsPixelsAndDetectsChangedBounds() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val a = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val b = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val items = listOf(
            com.raad.mangatranslator.model.TranslatedBubble(android.graphics.Rect(70, 600, 440, 720), "", "انتظرني عند الباب"),
            com.raad.mangatranslator.model.TranslatedBubble(android.graphics.Rect(600, 90, 990, 220), "", "أين أنت؟")
        )
        try {
            inst.runOnMainSync {
                val view = com.raad.mangatranslator.view.GhostTranslationOverlayView(inst.targetContext)
                view.layout(0, 0, 1080, 1920)
                view.setReadingMode("manga")
                view.updateBubbles(items)
                view.draw(Canvas(a))
                repeat(10) { view.updateBubbles(items) }
                view.draw(Canvas(b))
                assertTrue(a.sameAs(b))
                items[0].bounds.offset(0, 160)
                view.updateBubbles(items)
                b.eraseColor(Color.TRANSPARENT)
                view.draw(Canvas(b))
                assertFalse("Changed geometry must invalidate the previous overlay", a.sameAs(b))
                val fresh = com.raad.mangatranslator.view.GhostTranslationOverlayView(inst.targetContext)
                fresh.layout(0, 0, 1080, 1920)
                fresh.setReadingMode("manga")
                fresh.updateBubbles(items)
                a.eraseColor(Color.TRANSPARENT)
                fresh.draw(Canvas(a))
                assertTrue(a.sameAs(b))
            }
        } finally { a.recycle(); b.recycle() }
    }

    @Test fun sparseOcrCropPreservesTextAndScreenCoordinates() = runBlocking<Unit> {
        val b = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        b.eraseColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 54f; color = Color.BLACK }
        Canvas(b).drawText("Please wait for me", 280f, 1010f, paint)
        val reference = OcrEngine(enableUniformCrop = false)
        val candidate = OcrEngine()
        try {
            val a = reference.recognizeText(b, "en", 37, "manga") as OcrResult.Success
            val c = candidate.recognizeText(b, "en", 37, "manga") as OcrResult.Success
            assertEquals(a.candidates.map { it.text }, c.candidates.map { it.text })
            assertTrue(c.candidates.any { it.text.contains("wait", ignoreCase = true) })
            for ((before, after) in a.candidates.zip(c.candidates)) {
                assertTrue(kotlin.math.abs(before.bounds.left - after.bounds.left) <= 30)
                assertTrue(kotlin.math.abs(before.bounds.top - after.bounds.top) <= 30)
                assertTrue(kotlin.math.abs(before.bounds.right - after.bounds.right) <= 30)
                assertTrue(kotlin.math.abs(before.bounds.bottom - after.bounds.bottom) <= 30)
            }
        } finally { reference.close(); candidate.close(); b.recycle() }
    }

    @Test fun cropCandidateMatchesReferenceOnDenseAndSmallLatinText() = runBlocking<Unit> {
        val reference = OcrEngine(enableUniformCrop = false)
        val candidate = OcrEngine()
        try {
            for (dense in listOf(false, true)) {
                val b = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
                try {
                    b.eraseColor(Color.WHITE)
                    val canvas = Canvas(b)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 28f; color = Color.BLACK }
                    canvas.drawText("Please wait for me", 280f, 910f, paint)
                    canvas.drawText("We can catch the train", 280f, 1010f, paint)
                    if (dense) {
                        canvas.drawRect(0f, 0f, 1080f, 100f, paint)
                        canvas.drawRect(0f, 1820f, 1080f, 1920f, paint)
                    }
                    val a = reference.recognizeText(b, "en", 37, "manga")
                    val c = candidate.recognizeText(b, "en", 37, "manga")
                    assertTrue(a is OcrResult.Success)
                    assertTrue(c is OcrResult.Success)
                    val before = (a as OcrResult.Success).candidates
                    val after = (c as OcrResult.Success).candidates
                    assertEquals(before.map { it.text }, after.map { it.text })
                    for ((x, y) in before.zip(after)) {
                        assertTrue(kotlin.math.abs(x.bounds.left - y.bounds.left) <= 30)
                        assertTrue(kotlin.math.abs(x.bounds.top - y.bounds.top) <= 30)
                        assertTrue(kotlin.math.abs(x.bounds.right - y.bounds.right) <= 30)
                        assertTrue(kotlin.math.abs(x.bounds.bottom - y.bounds.bottom) <= 30)
                    }
                } finally { b.recycle() }
            }
        } finally { reference.close(); candidate.close() }
    }

    @Test fun shiftedExactCropReusesRawOcrWithoutReusingScreenGeometry() = runBlocking<Unit> {
        val fresh = OcrEngine(enableShiftReuse = false)
        val candidate = OcrEngine()
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 54f; color = Color.BLACK }
        fun frame(dy: Float, changed: Boolean = false): Bitmap {
            val b = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
            b.eraseColor(Color.WHITE)
            val c = Canvas(b)
            c.drawText(if (changed) "Please wait for us" else "Please wait for me", 280f, 890f + dy, ink)
            return b
        }
        val first = frame(0f)
        val moved = frame(160f)
        val changed = frame(160f, true)
        try {
            val initial = candidate.recognizeText(first, "en", 37, "manga")
            assertTrue(initial is OcrResult.Success)
            assertEquals(0, candidate.shiftedOcrHits.get())
            val startA = System.nanoTime()
            val expected = fresh.recognizeText(moved, "en", 37, "manga")
            val a = (System.nanoTime() - startA) / 1000
            val startB = System.nanoTime()
            val actual = candidate.recognizeText(moved, "en", 37, "manga")
            val b = (System.nanoTime() - startB) / 1000
            assertEquals(expected, actual)
            assertEquals(1, candidate.shiftedOcrHits.get())
            val orig = (initial as OcrResult.Success).candidates
            val shifted = (actual as OcrResult.Success).candidates
            assertEquals(orig.map { it.text }, shifted.map { it.text })
            assertEquals(orig.map { it.bounds.top + 160 }, shifted.map { it.bounds.top })
            // Both paths now warm. Time a second shifted replay separately from
            // the original fresh-frame benchmark (which never credits same-position hits).
            val before = System.nanoTime()
            val expectedAgain = fresh.recognizeText(moved, "en", 37, "manga")
            val freshUs = (System.nanoTime() - before) / 1000
            val after = System.nanoTime()
            val actualAgain = candidate.recognizeText(moved, "en", 37, "manga")
            val reusedUs = (System.nanoTime() - after) / 1000
            assertEquals(expectedAgain, actualAgain)
            assertEquals(2, candidate.shiftedOcrHits.get())
            android.util.Log.i("MPDevice", "shiftedOcr coldFreshUs=$a firstReplayUs=$b warmFreshUs=$freshUs warmReplayUs=$reusedUs")
            val changedExpected = fresh.recognizeText(changed, "en", 37, "manga")
            val changedActual = candidate.recognizeText(changed, "en", 37, "manga")
            assertEquals(changedExpected, changedActual)
            assertEquals(2, candidate.shiftedOcrHits.get())
        } finally {
            fresh.close(); candidate.close()
            first.recycle(); moved.recycle(); changed.recycle()
        }
    }

    @Test fun mangaOverlayBoundsAndOverflowStayInsideSourceRegion() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val image = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val longArabic = "انتظرني عند البوابة حتى أعود إليك ومعي كل ما نحتاج إليه. ".repeat(12).trim()
        val tiny = com.raad.mangatranslator.model.TranslatedBubble(
            android.graphics.Rect(70, 90, 164, 138), "small", longArabic,
            cavityLeft = 2, cavityTop = 2, cavityRight = 900, cavityBottom = 900,
            isUniformBalloon = false)
        val adjacent = com.raad.mangatranslator.model.TranslatedBubble(
            android.graphics.Rect(175, 90, 400, 170), "neighbor", "انتظرني")
        val edge = com.raad.mangatranslator.model.TranslatedBubble(
            android.graphics.Rect(1020, 600, 1100, 685), "edge", "نعم")
        try {
            inst.runOnMainSync {
                val view = com.raad.mangatranslator.view.GhostTranslationOverlayView(inst.targetContext)
                view.layout(0, 0, 1080, 1920)
                view.setReadingMode("manga")
                view.updateBubbles(listOf(tiny, adjacent, edge))
                val rendered = view.getRenderableBubbles()
                assertEquals(3, rendered.size)
                val overflow = rendered.single { it.overflowText == longArabic }
                assertEquals(android.graphics.RectF(tiny.bounds), overflow.maskRectF)
                assertEquals(listOf(longArabic), view.getOverflowTranslations())
                for (item in rendered) {
                    assertTrue(item.maskRectF.left >= 0f && item.maskRectF.top >= 0f)
                    assertTrue(item.maskRectF.right <= 1080f && item.maskRectF.bottom <= 1920f)
                }
                for (i in rendered.indices) for (j in i+1 until rendered.size) {
                    assertFalse(android.graphics.RectF.intersects(rendered[i].maskRectF, rendered[j].maskRectF))
                }
                image.eraseColor(Color.TRANSPARENT)
                view.draw(Canvas(image))
                assertEquals(Color.TRANSPARENT, image.getPixel(500, 250))
                view.clearImmediately()
                assertTrue(view.getOverflowTranslations().isEmpty())
            }
        } finally { image.recycle() }
    }

    @Test fun mangaOverflowShowsArabicAndCoversSourceCornersWithoutSpill() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val image = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val arabic = "انتظرني عند البوابة حتى أعود إليك ومعي كل ما نحتاج إليه. ".repeat(15).trim()
        val box = android.graphics.Rect(80, 90, 406, 218)
        val bubble = com.raad.mangatranslator.model.TranslatedBubble(box, "test", arabic)
        try {
            inst.runOnMainSync {
                val view = com.raad.mangatranslator.view.GhostTranslationOverlayView(inst.targetContext)
                view.layout(0, 0, 1080, 1920)
                view.setReadingMode("manga")
                view.updateBubbles(listOf(bubble))
                val item = view.getRenderableBubbles().single()
                val layout = item.staticLayout
                val last = layout.lineCount - 1
                assertEquals(-1, layout.getParagraphDirection(0))
                assertTrue(layout.getEllipsisCount(last) > 0)
                val end = layout.getLineStart(last) + layout.getEllipsisStart(last)
                assertTrue(end >= 4 && layout.text.toString().startsWith("انتظ"))
                assertTrue(item.textTop >= box.top && item.textTop + layout.height <= box.bottom)
                assertEquals(layout.text.toString(), item.strokeLayout!!.text.toString())
                assertEquals(listOf(arabic), view.getOverflowTranslations())
                assertEquals(1, view.overflowCount())
                image.eraseColor(Color.TRANSPARENT)
                view.draw(Canvas(image))
                for (x in listOf(box.left, box.right - 1)) for (y in listOf(box.top, box.bottom - 1)) {
                    assertEquals(255, Color.alpha(image.getPixel(x, y)))
                }
                assertEquals(0, Color.alpha(image.getPixel(box.left - 1, box.centerY())))
                assertEquals(0, Color.alpha(image.getPixel(box.centerX(), box.bottom)))
                android.util.Log.i("MPDevice", "overflow rtlLines=${layout.lineCount} beforeEllipsis=$end corners=4")
            }
        } finally { image.recycle() }
    }

    @Test fun progressiveMangaRetainsUnchangedLayoutsAndReflowsHardBreaks() {
        val inst = InstrumentationRegistry.getInstrumentation()
        inst.runOnMainSync {
            val view = com.raad.mangatranslator.view.GhostTranslationOverlayView(inst.targetContext)
            view.layout(0, 0, 1080, 1920)
            view.setReadingMode("manga")
            val line = com.raad.mangatranslator.model.TranslatedBubble(
                android.graphics.Rect(80, 100, 840, 196), "", "أين\nكنت\nطوال\nهذا\nالوقت؟")
            view.updateBubbles(listOf(line))
            val original = view.getRenderableBubbles().single()
            assertNull(original.overflowText)
            assertEquals("أين كنت طوال هذا الوقت؟", original.staticLayout.text.toString())
            val lower = line.copy(bounds = android.graphics.Rect(70, 551, 770, 770), translatedText = "أنا هنا")
            view.updateBubbles(listOf(line, lower))
            assertSame(original, view.getRenderableBubbles().single { it.maskRectF.top == 100f })
            assertEquals(0, view.overflowCount())
        }
    }

    @Test fun mangaVerifiedCavityIsBoundedAndDoesNotExpandIntoNeighbor() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val a = com.raad.mangatranslator.model.TranslatedBubble(
            android.graphics.Rect(100, 100, 240, 200), "a", "أين أنت؟",
            cavityLeft = 20, cavityTop = 10, cavityRight = 600, cavityBottom = 500,
            isUniformBalloon = true)
        val neighbor = com.raad.mangatranslator.model.TranslatedBubble(
            android.graphics.Rect(250, 120, 440, 210), "b", "أنا هنا")
        inst.runOnMainSync {
            val view = com.raad.mangatranslator.view.GhostTranslationOverlayView(inst.targetContext)
            view.layout(0, 0, 1080, 1920)
            view.setReadingMode("manga")
            view.updateBubbles(listOf(a))
            val single = view.getRenderableBubbles().single().maskRectF
            assertTrue(single.left >= 51f && single.right <= 289f && single.top >= 72f && single.bottom <= 228f)
            view.updateBubbles(listOf(a, neighbor))
            val pair = view.getRenderableBubbles().map { it.maskRectF }
            assertTrue(pair.contains(android.graphics.RectF(a.bounds)))
            assertTrue(pair.contains(android.graphics.RectF(neighbor.bounds)))
            assertFalse(android.graphics.RectF.intersects(pair[0], pair[1]))
            view.updateBubbles(listOf(a))
            assertEquals(single, view.getRenderableBubbles().single().maskRectF)
        }
    }

    @Test fun visionRejectsIncompletePagesAndKeepsSubpixelEdgeBoxes() {
        val engine = TranslationEngine()
        val gson = Gson()
        fun reply(items: String, reason: String = "STOP"): String =
            """{"candidates":[{"content":{"parts":[{"text":${gson.toJson(items)}}]},"finishReason":"$reason"}]}"""
        val valid = """{"box_2d":[999.8,999.8,1000,1000],"translation":"نعم"}"""
        val parsed = engine.parseAndValidateGeminiResponse(reply("[$valid]"), 100, 100, 20)
        assertEquals(android.graphics.Rect(99,119,100,120), parsed?.single()?.bounds)
        assertEquals("نعم", parsed?.single()?.translatedText)
        assertNull(engine.parseAndValidateGeminiResponse(reply("[$valid]", "MAX_TOKENS"),100,100,20))
        assertNull(engine.parseAndValidateGeminiResponse(reply("""[$valid,{"box_2d":[1,2,3,4],"translation":42}]"""),100,100,20, requireComplete = true))
        assertNull(engine.parseAndValidateGeminiResponse(reply("""[$valid,{"box_2d":[3,2,1,4],"translation":"خطأ"}]"""),100,100,20, requireComplete = true))
    }
}
