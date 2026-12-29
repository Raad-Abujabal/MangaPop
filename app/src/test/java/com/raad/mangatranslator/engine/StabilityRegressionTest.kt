package com.raad.mangatranslator.engine

import android.content.SharedPreferences
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import com.raad.mangatranslator.model.TranslatedBubble
import com.raad.mangatranslator.service.FrameReplayCache
import com.raad.mangatranslator.service.FrameSignature
import com.raad.mangatranslator.service.ScrollAccessibilityService
import com.raad.mangatranslator.util.QuickPortalManager
import com.raad.mangatranslator.util.SecurePreferences
import com.raad.mangatranslator.view.GhostTranslationOverlayView
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StabilityRegressionTest {
    private class Renderer : TranslationRenderer {
        var renders = 0
        val renderedLists = mutableListOf<List<TranslatedBubble>>()
        override fun renderBubbles(bubbles: List<TranslatedBubble>) {
            renders++
            renderedLists.add(bubbles)
        }
        override fun clearOverlay() = Unit
    }

    private class FakeSharedPreferences(
        private val commitResult: Boolean = true
    ) : SharedPreferences {
        val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = data[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val staged = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { staged[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { staged[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { removals.add(key) }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                if (!commitResult) return false
                if (clearAll) data.clear()
                for (r in removals) data.remove(r)
                for ((k, v) in staged) {
                    if (v == null) data.remove(k) else data[k] = v
                }
                return true
            }
            override fun apply() { commit() }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    @Test fun inputRemainsOwnedUntilNativeCallback() {
        val releases = AtomicInteger()
        val lease = CompletionLease { releases.incrementAndGet() }
        lease.retain()
        lease.finish() // Caller exits on cancellation.
        assertEquals(0, releases.get())
        lease.finish() // Real task completion.
        assertEquals(1, releases.get())
    }

    @Test fun callbackBeforeCallerCancellationDoesNotLeak() {
        val releases = AtomicInteger()
        val lease = CompletionLease { releases.incrementAndGet() }
        lease.retain()
        lease.finish() // Native completes before cancellation resumes the caller.
        assertEquals(0, releases.get())
        lease.finish()
        assertEquals(1, releases.get())
    }

    @Test fun inputNeverSubmittedToNativeIsReleased() {
        var released = false
        CompletionLease { released = true }.finish()
        assertTrue(released)
    }

    @Test fun concurrentOwnersReleaseExactlyOnce() {
        repeat(100) {
            val releases = AtomicInteger()
            val lease = CompletionLease { releases.incrementAndGet() }
            lease.retain()
            val first = Thread { lease.finish() }
            val second = Thread { lease.finish() }
            first.start(); second.start(); first.join(); second.join()
            assertEquals(1, releases.get())
        }
    }

    @Test fun defaultContentChangeDiscardsStaleResult() = runTest {
        val renderer = Renderer()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        val coordinator = TranslationPipelineCoordinator(this, renderer) {
            runs++
            if (runs == 1) {
                started.complete(Unit)
                // Simulate a native operation that finishes after coroutine cancellation.
                withContext(NonCancellable) { gate.await() }
                PipelineResult.Success(emptyList())
            } else PipelineResult.TransientFailure()
        }
        coordinator.triggerCapture()
        started.await()
        val previous = coordinator.currentGeneration.get()
        coordinator.onContentChanged() // The actual default production path.
        val invalidated = coordinator.currentGeneration.get() > previous
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertTrue(invalidated)
        assertEquals(0, renderer.renders)
        assertEquals(2, runs)
    }

    @Test fun cancelledCleanupMustFinishBeforeReplacement() = runTest {
        val started = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        var runs = 0
        val c = TranslationPipelineCoordinator(this, Renderer()) {
            runs++
            if (runs == 1) {
                try { started.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { cleanup.await() } }
            } else PipelineResult.NoTextOnPage
        }
        c.triggerCapture(); started.await(); c.onContentChanged()
        testScheduler.runCurrent()
        val runsBeforeCleanup = runs
        val busyBeforeCleanup = c.isCapturing
        cleanup.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(1, runsBeforeCleanup)
        assertTrue(busyBeforeCleanup)
        assertEquals(2, runs)
        assertFalse(c.isCapturing)
    }

    @Test fun sameCoordinatorRecoversFromCancellationBeforeFirstDispatch() = runTest {
        var runs = 0
        val c = TranslationPipelineCoordinator(this, Renderer()) { runs++; PipelineResult.NoTextOnPage }
        c.triggerCapture(); c.setPowerState(false)
        testScheduler.runCurrent()
        c.setPowerState(true)
        testScheduler.advanceUntilIdle()
        assertEquals(1, runs)
        assertFalse(c.isCapturing)
    }

    @Test fun partialRetriesStopAfterTwoAttempts() = runTest {
        var runs = 0
        val c = TranslationPipelineCoordinator(this, Renderer()) {
            runs++; PipelineResult.Success(emptyList(), hasPartialFailures = true)
        }
        c.triggerCapture()
        testScheduler.advanceUntilIdle()
        assertEquals(3, runs)
    }

    @Test fun manualClearCancelsScheduledPartialRetry() = runTest {
        var runs = 0
        val c = TranslationPipelineCoordinator(this, Renderer()) {
            runs++; PipelineResult.Success(emptyList(), hasPartialFailures = true)
        }
        c.triggerCapture(); testScheduler.runCurrent(); c.manualClear()
        testScheduler.advanceUntilIdle()
        assertEquals(1, runs)
    }

    @Test fun scrollAndManualTapCannotOverrideProjectionVisibility() = runTest {
        var runs = 0
        val c = TranslationPipelineCoordinator(this, Renderer()) { runs++; PipelineResult.NoTextOnPage }
        c.onContentVisibilityChanged(false)
        c.onScrollStarted(); c.onScrollStopped(); c.triggerCapture("pill_tap")
        testScheduler.advanceUntilIdle()
        assertFalse(c.isContentVisible.get())
        assertEquals(0, runs)
    }

    // --- NEW PRODUCTION REGRESSION TESTS (v1.5.0) ---

    @Test fun pendingTriggerCaptureWhileBusyInvalidatesInFlightGeneration() = runTest {
        val renderer = Renderer()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var runs = 0
        val coordinator = TranslationPipelineCoordinator(this, renderer) { gen ->
            runs++
            if (runs == 1) {
                started.complete(Unit)
                withContext(NonCancellable) { gate.await() }
                PipelineResult.Success(listOf(TranslatedBubble(Rect(0, 0, 10, 10), "Stale", "قديم-$gen")))
            } else {
                PipelineResult.Success(listOf(TranslatedBubble(Rect(0, 0, 10, 10), "Fresh", "جديد-$gen")))
            }
        }
        coordinator.triggerCapture("initial")
        started.await()

        // User taps floating bubble while first capture is still in-flight
        coordinator.triggerCapture("floating_pill_tap")
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        // Only the second (fresh) result should be rendered; the first must be discarded!
        assertEquals(1, renderer.renders)
        assertEquals("جديد-3", renderer.renderedLists.single().single().translatedText)
    }

    @Test fun manualTriggerCancelsPendingPartialRetryTimer() = runTest {
        var runs = 0
        val coordinator = TranslationPipelineCoordinator(this, Renderer()) {
            runs++
            if (runs == 1) {
                PipelineResult.Success(emptyList(), hasPartialFailures = true)
            } else {
                PipelineResult.Success(emptyList(), hasPartialFailures = false)
            }
        }
        coordinator.triggerCapture("first")
        testScheduler.runCurrent()
        assertEquals(1, runs)

        // Advance 500ms (before the 1500ms partial retry fires) and trigger manual capture
        testScheduler.advanceTimeBy(500)
        coordinator.triggerCapture("floating_pill_tap")
        testScheduler.advanceUntilIdle()

        // Should only have run twice (initial + manual tap), NOT a third time from the old retry timer
        assertEquals(2, runs)
    }

    @Test fun fineGridSignatureToleratesSinglePixelNoiseButDetectsSmallTextChange() {
        val baseGrid = IntArray(1024) { 240 }
        val sigBase = FrameSignature(
            sessionId = "s1",
            width = 1080,
            height = 2000,
            readingMode = "novel",
            language = "en",
            dHash = 0x123456789ABCDEF0L,
            regionLuminances = IntArray(16) { 240 },
            pixelHash = 1001L,
            fineGridLuminances = baseGrid
        )

        // 1-LSB hardware composer noise in 1 cell (changes pixelHash, shifts 1 cell by 2)
        val noisyGrid = baseGrid.clone().also { it[512] = 238 }
        val sigNoisy = sigBase.copy(pixelHash = 9999L, fineGridLuminances = noisyGrid)
        assertTrue("1-LSB noise must NOT trigger false positive re-OCR", sigBase.isVisuallyIdentical(sigNoisy))

        // Small word/number change in a single cell (shifts cell contrast energy by 25)
        val textChangedGrid = baseGrid.clone().also { it[512] = 210 }
        val sigTextChanged = sigBase.copy(pixelHash = 8888L, fineGridLuminances = textChangedGrid)
        assertFalse("Small localized text change in 1 cell MUST be detected", sigBase.isVisuallyIdentical(sigTextChanged))
    }

    @Test fun browserAccessibilityFilterRejectsChromeAndAdsButAcceptsContent() {
        val screenW = 1080
        val screenH = 2400

        // 1. Address bar in Brave
        assertFalse(
            ScrollAccessibilityService.isRelevantContentChange(
                packageName = "com.brave.browser",
                selfPackageName = "com.raad.mangatranslator",
                contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT,
                viewIdResourceName = "com.brave.browser:id/url_bar",
                className = "android.widget.EditText",
                contentDescription = null,
                boundsLeft = 0,
                boundsTop = 50,
                boundsRight = 1080,
                boundsBottom = 180,
                screenWidth = screenW,
                screenHeight = screenH
            )
        )

        // 2. Ad container inside reading area
        assertFalse(
            ScrollAccessibilityService.isRelevantContentChange(
                packageName = "com.brave.browser",
                selfPackageName = "com.raad.mangatranslator",
                contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,
                viewIdResourceName = "com.brave.browser:id/ad_container_banner",
                className = "android.widget.FrameLayout",
                contentDescription = "Advertisement",
                boundsLeft = 0,
                boundsTop = 600,
                boundsRight = 1080,
                boundsBottom = 850,
                screenWidth = screenW,
                screenHeight = screenH
            )
        )

        // 3. Node inside top dead-zone (e.g. top 10% when dead-zone is 14%)
        assertFalse(
            ScrollAccessibilityService.isRelevantContentChange(
                packageName = "com.brave.browser",
                selfPackageName = "com.raad.mangatranslator",
                contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT,
                viewIdResourceName = null,
                className = "android.view.View",
                contentDescription = null,
                boundsLeft = 0,
                boundsTop = 100,
                boundsRight = 1080,
                boundsBottom = 300,
                screenWidth = screenW,
                screenHeight = screenH,
                topDeadZonePercent = 14,
                bottomDeadZonePercent = 7
            )
        )

        // 4. Genuine reader content change in the middle of the screen
        assertTrue(
            ScrollAccessibilityService.isRelevantContentChange(
                packageName = "com.brave.browser",
                selfPackageName = "com.raad.mangatranslator",
                contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE,
                viewIdResourceName = "com.brave.browser:id/compositor_view_holder",
                className = "android.webkit.WebView",
                contentDescription = null,
                boundsLeft = 0,
                boundsTop = 350,
                boundsRight = 1080,
                boundsBottom = 2100,
                screenWidth = screenW,
                screenHeight = screenH,
                topDeadZonePercent = 14,
                bottomDeadZonePercent = 7
            )
        )
    }

    @Test fun rtlMultiColumnAndWideHeaderSortingPreservesMangaOrder() {
        // Manga page with a wide top narrator box and two vertical columns below (Right column first, Left column second)
        val topNarrator = GeometricReadingOrder.Box(100, 40, 980, 110, "Narrator")
        val rightColTop = GeometricReadingOrder.Box(650, 200, 950, 350, "Right-1")
        val rightColBottom = GeometricReadingOrder.Box(660, 400, 940, 550, "Right-2")
        val leftColTop = GeometricReadingOrder.Box(120, 220, 420, 360, "Left-1")
        val leftColBottom = GeometricReadingOrder.Box(130, 420, 410, 580, "Left-2")

        val permuted = listOf(leftColBottom, rightColBottom, topNarrator, leftColTop, rightColTop)
        val sorted = GeometricReadingOrder.sortBoxes(permuted, isRtl = true)

        // Right column must precede Left column, and top-to-bottom order within each column must hold
        val texts = sorted.map { it.text }
        assertTrue("Right-1 must precede Right-2", texts.indexOf("Right-1") < texts.indexOf("Right-2"))
        assertTrue("Left-1 must precede Left-2", texts.indexOf("Left-1") < texts.indexOf("Left-2"))
        assertTrue("Right column must precede Left column in RTL mode", texts.indexOf("Right-2") < texts.indexOf("Left-1"))
    }

    @Test fun verticalObstacleLimitPreventsAdjacentBubbleOverlap() {
        val upper = LineRect(100, 200, 500, 350, "")
        val lowerSameColumn = LineRect(120, 390, 480, 550, "")
        val lowerDifferentColumn = LineRect(600, 360, 950, 500, "")

        val limit = GhostTranslationOverlayView.findNextVerticalObstacleLimit(
            currentBounds = upper,
            allBounds = listOf(upper, lowerSameColumn, lowerDifferentColumn),
            currentIndex = 0,
            viewScreenY = 0,
            padV = 8f,
            minClearancePx = 4f
        )

        assertNotNull(limit)
        // Must pick lowerSameColumn (390 - 8 - 4 = 378f), ignoring lowerDifferentColumn (360)
        assertEquals(378f, limit!!, 0.01f)
    }

    @Test fun geminiMarkdownCodeFenceStrippingParsesCleanly() {
        val engine = TranslationEngine()
        val fencedJson = """
            {
                "candidates": [{
                    "content": {
                        "parts": [{
                            "text": "```json\n[{\"box_2d\": [100, 100, 300, 500], \"translation\": \"فقاعة مانجا\"}]\n```"
                        }]
                    }
                }]
            }
        """.trimIndent()

        val parsed = engine.parseAndValidateGeminiResponse(fencedJson, 1000, 2000, 50)
        assertNotNull("Markdown-fenced JSON from Gemini must parse cleanly", parsed)
        assertEquals(1, parsed!!.size)
        assertEquals("فقاعة مانجا", parsed[0].translatedText)
    }

    @Test fun securePreferencesKeyMigrationPreservesNewerKeyAndScrubsPlaintext() {
        val legacy = FakeSharedPreferences()
        val secure = FakeSharedPreferences()

        // Case 1: Legacy has valid key, secure is empty -> migrates to secure & deletes legacy
        legacy.edit().putString("pref_gemini_key", "example_legacy_key_1234567890").commit()
        val res1 = SecurePreferences.performKeyMigration(legacy, secure)
        assertEquals("example_legacy_key_1234567890", res1)
        assertEquals("example_legacy_key_1234567890", secure.getString("secure_gemini_api_key", null))
        assertFalse("Legacy plaintext key must be removed after commit", legacy.contains("pref_gemini_key"))

        // Case 2: Both have keys -> existing encrypted key wins, legacy is still scrubbed
        legacy.edit().putString("pref_gemini_key", "example_old_key_0000000000").commit()
        secure.edit().putString("secure_gemini_api_key", "example_new_key_999999").commit()
        val res2 = SecurePreferences.performKeyMigration(legacy, secure)
        assertEquals("example_new_key_999999", res2)
        assertEquals("example_new_key_999999", secure.getString("secure_gemini_api_key", null))
        assertFalse(legacy.contains("pref_gemini_key"))

        // Case 3: Corrupt non-ASCII key in legacy -> rejected and scrubbed
        val legacyCorrupt = FakeSharedPreferences()
        val secureEmpty = FakeSharedPreferences()
        legacyCorrupt.edit().putString("pref_gemini_key", "مفتاح_غير_صالح").commit()
        val res3 = SecurePreferences.performKeyMigration(legacyCorrupt, secureEmpty)
        assertEquals("", res3)
        assertNull(secureEmpty.getString("secure_gemini_api_key", null))
        assertFalse(legacyCorrupt.contains("pref_gemini_key"))
    }

    // --- NEW HIKARI-INSPIRED PRODUCTION TESTS (v1.6.0) ---

    @Test fun singleRequestCoalescingTranslatesWholePageInOneHttpCall() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val engine = TranslationEngine(
                gtxBaseUrl = server.url("").toString().removeSuffix("/"),
                enableSingleRequestCoalescing = true
            )
            engine.clearCache()

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""[[["مرحبا بك\n|||MP_SEP_1|||\nكيف حالك؟\n|||MP_SEP_2|||\nلنذهب الآن","Hello\n|||MP_SEP_1|||\nHow are you?\n|||MP_SEP_2|||\nLet's go now",null,null,1]],null,"en"]""")
            )

            val batch = listOf("Hello", "How are you?", "Let's go now")
            val res = engine.translateBatchDetailed(batch, "en", "ar")
            assertTrue(res is TranslationBatchResult.FullSuccess)
            val translations = (res as TranslationBatchResult.FullSuccess).translations
            assertEquals(listOf("مرحبا بك", "كيف حالك؟", "لنذهب الآن"), translations)
            assertEquals("Must pack all 3 bubbles into a SINGLE HTTP request", 1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test fun persistentTranslationCacheSurvivesEngineRestart() = runTest {
        val prefs = FakeSharedPreferences()
        val engine1 = TranslationEngine(persistentPrefs = prefs)
        val key = engine1.makeCacheKey("I will never give up!", "en", "ar")
        engine1.putCachedTranslation(key, "لن أستسلم أبداً!")

        // Create a brand new TranslationEngine instance backed by the same SharedPreferences
        val engine2 = TranslationEngine(persistentPrefs = prefs)
        assertEquals("لن أستسلم أبداً!", engine2.getCachedTranslation(key))
    }

    @Test fun balloonCavityDetectorExpandsToSpeechBalloonInteriorAndStopsAtOutline() {
        val patchW = 120
        val patchH = 100
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val pixels = IntArray(patchW * patchH) { white }

        // Draw a black speech balloon border at x=10..110, y=10..90
        for (x in 10..110) {
            pixels[10 * patchW + x] = black
            pixels[90 * patchW + x] = black
        }
        for (y in 10..90) {
            pixels[y * patchW + 10] = black
            pixels[y * patchW + 110] = black
        }
        // Draw some black text pixels inside the tight text box (x=35..85, y=35..65)
        for (x in 40..80 step 4) {
            for (y in 40..60 step 4) {
                pixels[y * patchW + x] = black
            }
        }

        val analysis = BalloonCavityDetector.analyzePatch(
            pixels = pixels,
            patchWidth = patchW,
            patchHeight = patchH,
            patchOriginX = 0,
            patchOriginY = 0,
            textLeft = 35,
            textTop = 35,
            textRight = 85,
            textBottom = 65,
            topOffsetPx = 0
        )

        assertTrue("Clean white balloon interior must be flagged as uniform", analysis.isUniformBalloon)
        assertTrue("Cavity must expand left beyond tight textLeft (35)", analysis.cavityLeft < 30)
        assertTrue("Cavity must expand right beyond tight textRight (85)", analysis.cavityRight > 90)
        assertTrue("Cavity must stop safely inside left black border (10)", analysis.cavityLeft > 10)
        assertTrue("Cavity must stop safely inside right black border (110)", analysis.cavityRight < 110)
    }

    @Test fun arabicComicDiamondShaperProducesBalancedSilhouette() {
        val longArabic = "هذا المكان خطير للغاية ولا يمكننا البقاء هنا لفترة طويلة وإلا سنقع في الفخ"
        val shaped = GhostTranslationOverlayView.shapeArabicComicLines(longArabic)
        val lines = shaped.split("\n")
        assertTrue("Must split into multiple comic lines", lines.size in 3..5)
        val firstLen = lines.first().length
        val midLen = lines[lines.size / 2].length
        assertTrue("Middle line ($midLen chars) should be at least as wide as top/bottom lines ($firstLen chars) for oval balloon fit", midLen >= firstLen - 4)
        assertEquals("All words must be preserved without loss", longArabic, lines.joinToString(" "))
    }

    @Test fun frameReplayCacheRestoresTranslatedPageInstantly() {
        val cache = FrameReplayCache(maxPages = 5)
        val sig = FrameSignature(
            sessionId = "s1",
            width = 1080,
            height = 2400,
            readingMode = "manga",
            language = "en",
            dHash = 0x3AFEBABE12345678L,
            regionLuminances = IntArray(16) { 220 },
            pixelHash = 777L,
            fineGridLuminances = IntArray(1024) { 220 }
        )
        val bubbles = listOf(TranslatedBubble(Rect(10, 20, 100, 80), "Hello", "مرحبا"))
        cache.put(sig, bubbles)

        // Slight 1-LSB hardware dithering on scroll-back should still hit the instant replay cache
        val sigScrollBack = sig.copy(
            pixelHash = 888L,
            fineGridLuminances = IntArray(1024) { 220 }.also { it[100] = 219 }
        )
        val restored = cache.findMatch(sigScrollBack)
        assertNotNull("Must hit FrameReplayCache on visually identical scroll-back frame", restored)
        assertEquals("مرحبا", restored!!.single().translatedText)
    }

    // --- NEW QUICK PORTAL & ENCRYPTED VAULT TESTS (v1.8.0) ---

    @Test fun quickPortalUrlNormalizationAndTitleInferenceWorksCleanly() {
        assertEquals("https://mangadex.org/title/123", QuickPortalManager.normalizeUrl("mangadex.org/title/123"))
        assertEquals("https://example.com", QuickPortalManager.normalizeUrl("  https://example.com  "))
        assertNull(QuickPortalManager.normalizeUrl("not_a_domain"))
        assertEquals("Toomics", QuickPortalManager.inferTitleFromUrl("www.toomics.com/en"))
    }

    @Test fun quickPortalPrivateVaultAndBatchImportIsolateFromPublicSites() {
        val publicPrefs = FakeSharedPreferences()
        val encryptedVaultPrefs = FakeSharedPreferences()

        val bulkInput = """
            My Secret Manhwa 1 | secretmanhwa1.com/read
            https://secretmanhwa2.net/chapter-5
        """.trimIndent()

        val imported = QuickPortalManager.importBatchLinks(
            targetPrefs = encryptedVaultPrefs,
            multilineText = bulkInput,
            readingMode = "manga",
            isPrivateVault = true
        )
        assertEquals(2, imported)

        val vaultSites = QuickPortalManager.getPrivateVaultSites(encryptedVaultPrefs)
        assertEquals(2, vaultSites.size)
        assertTrue(vaultSites.all { it.isPrivateVault })

        // Public preferences must NOT contain private vault sites
        val publicSites = QuickPortalManager.getPublicSites(publicPrefs)
        assertTrue(publicSites.none { it.url.contains("secretmanhwa") })
    }
}
