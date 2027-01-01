package com.raad.mangatranslator.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.raad.mangatranslator.MainActivity
import com.raad.mangatranslator.engine.PageTrace
import com.raad.mangatranslator.engine.CompletionLease
import com.raad.mangatranslator.engine.OcrEngine
import com.raad.mangatranslator.engine.OcrResult
import com.raad.mangatranslator.engine.PipelineResult
import com.raad.mangatranslator.engine.TranslationBatchResult
import com.raad.mangatranslator.engine.TranslationEngine
import com.raad.mangatranslator.engine.TranslationPipelineCoordinator
import com.raad.mangatranslator.engine.TranslationRenderer
import com.raad.mangatranslator.engine.TextRouteBackoff
import com.raad.mangatranslator.model.TranslatedBubble
import com.raad.mangatranslator.util.SecurePreferences
import com.raad.mangatranslator.view.FloatingControlView
import com.raad.mangatranslator.view.GhostTranslationOverlayView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class CaptureSession(
    val imageReader: ImageReader,
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val sessionId: String = java.util.UUID.randomUUID().toString()
)

data class FrameSignature(
    val sessionId: String,
    val width: Int,
    val height: Int,
    val readingMode: String,
    val language: String,
    val dHash: Long,
    val regionLuminances: IntArray,
    val pixelHash: Long? = null,
    val fineGridLuminances: IntArray? = null,
    val exactDigest: String? = null,
    val pagePixels: PagePixels? = null
) {
    // The native Vision rescue is neither a regular Google result nor a
    // successful Gemini response. Keep its model and provider provenance.
    fun recoveryRoute(): FrameSignature = copy(sessionId = "$sessionId|recovery_gtx")

    fun sameViewport(other: FrameSignature): Boolean =
        sessionId == other.sessionId && width == other.width && height == other.height &&
            readingMode == other.readingMode && language == other.language

    fun isVisuallyIdentical(other: FrameSignature?): Boolean {
        if (other == null || !sameViewport(other)) return false
        if (exactDigest != null || other.exactDigest != null) return exactDigest == other.exactDigest
        if (regionLuminances.size != other.regionLuminances.size) return false

        // 1. Fast path: exact full-frame CRC match means zero pixels changed
        if (pixelHash != null && other.pixelHash != null && pixelHash == other.pixelHash) {
            return true
        }

        // 2. Coarse perceptual dHash & 16-region luminance check
        val hamming = java.lang.Long.bitCount(dHash xor other.dHash)
        if (hamming > 1) return false
        for (i in 0 until min(regionLuminances.size, other.regionLuminances.size)) {
            if (abs(regionLuminances[i] - other.regionLuminances[i]) > 3) {
                return false
            }
        }

        // 3. Fine-grid check (e.g. 32x32 = 1024 cells) to catch small text edits between coarse samples
        // while tolerating 1-2 LSB hardware composer dithering noise on unchanged frames
        val gridA = fineGridLuminances
        val gridB = other.fineGridLuminances
        if (gridA != null && gridB != null) {
            if (gridA.size != gridB.size) return false
            var changedCells = 0
            for (i in gridA.indices) {
                val diff = abs(gridA[i] - gridB[i])
                if (diff > 10) return false
                if (diff > 3) {
                    changedCells++
                    if (changedCells > 2) return false
                }
            }
            return true
        }

        // Fallback if only pixelHash was supplied without fineGridLuminances
        if (pixelHash != null || other.pixelHash != null) {
            return pixelHash != null && pixelHash == other.pixelHash
        }
        return true
    }

    companion object {
        private const val FINE_GRID_SIZE = 32

        fun compute(
            bitmap: Bitmap,
            sessionId: String,
            width: Int,
            height: Int,
            mode: String,
            lang: String
        ): FrameSignature {
            val w = bitmap.width
            val h = bitmap.height
            if (w <= 0 || h <= 0 || bitmap.isRecycled) {
                return FrameSignature(sessionId, width, height, mode, lang, 0L, IntArray(16))
            }

            // 1. Coarse perceptual dHash (9x8 bilinear downsample)
            val dHashBitmap = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
            var dHash = 0L
            var bit = 0
            for (y in 0 until 8) {
                for (x in 0 until 8) {
                    val pLeft = dHashBitmap.getPixel(x, y)
                    val pRight = dHashBitmap.getPixel(x + 1, y)
                    val lumLeft = (299 * ((pLeft shr 16) and 0xFF) + 587 * ((pLeft shr 8) and 0xFF) + 114 * (pLeft and 0xFF)) / 1000
                    val lumRight = (299 * ((pRight shr 16) and 0xFF) + 587 * ((pRight shr 8) and 0xFF) + 114 * (pRight and 0xFF)) / 1000
                    if (lumLeft > lumRight) {
                        dHash = dHash or (1L shl bit)
                    }
                    bit++
                }
            }
            if (dHashBitmap !== bitmap && !dHashBitmap.isRecycled) {
                try { dHashBitmap.recycle() } catch (e: Exception) {}
            }

            // 2. Bilinear downsampling to 4x4 for 16 regional luminances covering all 4 quadrants and corners
            val regionsBitmap = Bitmap.createScaledBitmap(bitmap, 4, 4, true)
            val regions = IntArray(16)
            for (y in 0 until 4) {
                for (x in 0 until 4) {
                    val p = regionsBitmap.getPixel(x, y)
                    val lum = (299 * ((p shr 16) and 0xFF) + 587 * ((p shr 8) and 0xFF) + 114 * (p and 0xFF)) / 1000
                    regions[y * 4 + x] = lum
                }
            }
            if (regionsBitmap !== bitmap && !regionsBitmap.isRecycled) {
                try { regionsBitmap.recycle() } catch (e: Exception) {}
            }

            // 3. Single-pass strided scan + 32x32 fine-grid contrast energy accumulation:
            // Computes both a fast exact digest AND a 32x32 fine-grid signature that detects small
            // localized text or punctuation changes without triggering false positives on 1-LSB noise.
            val gridSums = IntArray(FINE_GRID_SIZE * FINE_GRID_SIZE)
            val gridCounts = IntArray(FINE_GRID_SIZE * FINE_GRID_SIZE)
            val gridMaxDiff = IntArray(FINE_GRID_SIZE * FINE_GRID_SIZE)
            val crc = java.util.zip.CRC32()

            val rowStep = if (h > 512) 2 else 1
            val colStep = if (w > 512) 2 else 1
            val row = IntArray(w)

            for (y in 0 until h step rowStep) {
                bitmap.getPixels(row, 0, w, 0, y, w, 1)
                val gy = (y * FINE_GRID_SIZE) / h
                val gridRowOffset = gy * FINE_GRID_SIZE
                var prevLum = -1
                for (x in 0 until w step colStep) {
                    val pixel = row[x]
                    crc.update(pixel ushr 16)
                    crc.update(pixel ushr 8)
                    crc.update(pixel)

                    val r = (pixel ushr 16) and 0xFF
                    val g = (pixel ushr 8) and 0xFF
                    val b = pixel and 0xFF
                    val lum = (299 * r + 587 * g + 114 * b) / 1000
                    val gx = (x * FINE_GRID_SIZE) / w
                    val cellIdx = gridRowOffset + gx
                    gridSums[cellIdx] += lum
                    gridCounts[cellIdx]++
                    if (prevLum >= 0) {
                        val edge = abs(lum - prevLum)
                        if (edge > gridMaxDiff[cellIdx]) {
                            gridMaxDiff[cellIdx] = edge
                        }
                    }
                    prevLum = lum
                }
            }

            val fineGrid = IntArray(FINE_GRID_SIZE * FINE_GRID_SIZE)
            for (i in fineGrid.indices) {
                val count = gridCounts[i]
                val avgLum = if (count > 0) gridSums[i] / count else 0
                // Combine mean luminance and peak local contrast so even a tiny black character
                // inside a white cell shifts the cell value by > 25 points.
                fineGrid[i] = avgLum + (gridMaxDiff[i] / 4)
            }

            return FrameSignature(
                sessionId = sessionId,
                width = width,
                height = height,
                readingMode = mode,
                language = lang,
                dHash = dHash,
                regionLuminances = regions,
                pixelHash = crc.value,
                fineGridLuminances = fineGrid
            )
        }
    }
}

/** Bounded replay of completed translations only. No screen pixels are retained. */
class FrameReplayCache(private val maxPages: Int = 24) {
    private data class Entry(
        val signature: FrameSignature,
        val bubbles: List<TranslatedBubble>
    )

    private val lock = Any()
    private val entries = ArrayDeque<Entry>()

    fun findMatch(candidate: FrameSignature): List<TranslatedBubble>? = synchronized(lock) {
        val index = entries.indexOfFirst { it.signature.isVisuallyIdentical(candidate) }
        if (index == -1) return shiftedMatch(candidate)
        val matched = entries.removeAt(index)
        entries.addLast(matched) // promote to MRU
        matched.bubbles
    }

    // A shifted replay is a new list. The entry stays anchored to the original
    // coordinates, so going back and forth never accumulates offsets.
    private fun shiftedMatch(candidate: FrameSignature): List<TranslatedBubble>? {
        val next = candidate.pagePixels ?: return null
        if (candidate.exactDigest != next.exact || next.above + next.below == 0) return null
        val top = next.cropTop
        val bottom = top + candidate.height
        for (i in entries.indices.reversed()) {
            val entry = entries[i]
            val prev = entry.signature.pagePixels ?: continue
            if (!candidate.sameViewport(entry.signature) || entry.signature.exactDigest != prev.exact) continue
            val dy = prev.shiftTo(next) ?: continue
            if (entry.bubbles.any { b ->
                    b.bounds.top + dy < top || b.bounds.bottom + dy > bottom ||
                        b.bounds.bottom <= top + prev.above || b.bounds.top >= bottom - prev.below
                }) continue
            entries.removeAt(i)
            entries.addLast(entry)
            return entry.bubbles.map { b ->
                val moved = Rect(b.bounds).apply { offset(0, dy) }
                if (b.hasValidCavity) b.copy(bounds = moved,
                    cavityTop = max(top, b.cavityTop + dy), cavityBottom = min(bottom, b.cavityBottom + dy))
                else b.copy(bounds = moved)
            }
        }
        return null
    }

    fun put(signature: FrameSignature, bubbles: List<TranslatedBubble>) = synchronized(lock) {
        if (bubbles.isEmpty()) return
        val existingIdx = entries.indexOfFirst { it.signature.isVisuallyIdentical(signature) }
        if (existingIdx != -1) {
            entries.removeAt(existingIdx)
        }
        if (entries.size >= maxPages) {
            entries.removeFirst()
        }
        entries.addLast(Entry(signature, bubbles))
    }

    fun clear() = synchronized(lock) {
        entries.clear()
    }

    fun size(): Int = synchronized(lock) {
        entries.size
    }
}

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"

        const val ACTION_START = "com.raad.mangatranslator.ACTION_START"
        const val ACTION_STOP = "com.raad.mangatranslator.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"
        const val EXTRA_TOP_DEAD_ZONE = "extra_top_dead_zone"
        const val EXTRA_BOTTOM_DEAD_ZONE = "extra_bottom_dead_zone"
        const val EXTRA_LANG = "extra_lang"
        const val EXTRA_FONT_SIZE = "extra_font_size"
        const val EXTRA_READING_MODE = "extra_reading_mode"

        private const val NOTIFICATION_ID = 8841
        private const val CHANNEL_ID = "manga_translator_channel"

        @SuppressLint("StaticFieldLeak")
        @Volatile
        var instance: ScreenCaptureService? = null
            private set
    }

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Uncaught service coroutine exception: ${throwable.message}", throwable)
    }

    // SupervisorJob prevents unexpected child failures from cancelling the service scope
    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + exceptionHandler)

    private var lastSignalNs = 0L
    private var activeTrace: PageTrace? = null

    fun notePageSignal(eventTimeMs: Long) {
        val dispatchMs = (android.os.SystemClock.uptimeMillis() - eventTimeMs).coerceIn(0L, 60_000L)
        lastSignalNs = System.nanoTime() - dispatchMs * 1_000_000
    }

    private fun renderMeasured(bubbles: List<TranslatedBubble>, complete: Boolean) {
        val trace = activeTrace ?: return
        if (trace.generation != currentGeneration.get()) return
        val start = System.nanoTime()
        ghostOverlay?.updateMeasured(bubbles) { count ->
            if (trace.generation == currentGeneration.get()) trace.draw(complete, count)
        }
        trace.record("layout", start, "count=${bubbles.size} overflow=${ghostOverlay?.overflowCount() ?: 0}")
    }

    private val visionSlot = VisionRequestSlot(serviceScope)
    private val coordinator: TranslationPipelineCoordinator by lazy {
        TranslationPipelineCoordinator(
            scope = serviceScope,
            renderer = object : TranslationRenderer {
                override fun renderBubbles(bubbles: List<TranslatedBubble>) {
                    ghostOverlay?.updateBubbles(bubbles)
                }

                override fun renderResult(bubbles: List<TranslatedBubble>, complete: Boolean) {
                    renderMeasured(bubbles, complete)
                }

                override fun clearOverlay() {
                    ghostOverlay?.clearImmediately()
                    lastFrameSignature = null
                }
            },
            fetcher = { gen ->
                executePipeline(gen)
            }
        ).also { it.onInvalidate = visionSlot::invalidate }
    }

    val currentGeneration get() = coordinator.currentGeneration

    private val readerLock = Any()
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var captureSession: CaptureSession? = null
    private lateinit var windowManager: WindowManager

    private var ghostOverlay: GhostTranslationOverlayView? = null
    private var overflowDialog: android.app.AlertDialog? = null
    private var floatingPill: FloatingControlView? = null
    private var overlayWindowManager: WindowManager? = null
    private var isUsingAccessibilityOverlay: Boolean = false

    @Volatile
    private var screenWidth = 1080
    @Volatile
    private var screenHeight = 2400
    @Volatile
    private var screenDensityDpi = 400

    private var topDeadZonePercent = 14
    private var bottomDeadZonePercent = 7
    private var selectedLanguage = "auto"
    private var userFontSizeSp = 15f
    private var readingMode = "novel"

    private val ocrEngine by lazy { OcrEngine() }
    private val geminiTextBackoff = TextRouteBackoff()
    private val translationEngine by lazy {
        val prefs = try {
            getSharedPreferences("raad_translation_cache_store", Context.MODE_PRIVATE)
        } catch (_: Exception) {
            null
        }
        TranslationEngine(
            persistentPrefs = prefs,
            enableSingleRequestCoalescing = true
        )
    }
    private val pixels = ScreenPixels()
    internal data class Captured(
        val signature: FrameSignature, val top: Int,
        val bitmap: Bitmap?, val replay: List<TranslatedBubble>?
    ) {
        /** An early cache miss is provisional until the normal provider gate.
         * Check once for a newer frame without polling or delaying an exact hit. */
        suspend fun atAdmission(waitMs: Long, refresh: suspend () -> Captured?): Captured {
            if (waitMs <= 0 || replay != null) return this
            var keep = false
            try {
                delay(waitMs)
                val selected = refresh() ?: this
                keep = selected.bitmap === bitmap
                return selected
            } finally {
                if (!keep) bitmap?.recycle()
            }
        }
    }
    private val ocrPages = object : LinkedHashMap<String, OcrResult.Success>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OcrResult.Success>) = size > 8
    }
    private val frameReplayCache = FrameReplayCache(maxPages = 24)

    val isCapturing get() = coordinator.isCapturing
    val hasPendingCapture get() = coordinator.hasPendingCapture

    private val isCleaningUp = AtomicBoolean(false)
    private var lastFrameSignature: FrameSignature? = null

    private val appOps by lazy { getSystemService(android.app.AppOpsManager::class.java) }
    private val overlayChanged = android.app.AppOpsManager.OnOpChangedListener { _, pkg ->
        if (pkg == packageName) serviceScope.launch {
            if (!android.provider.Settings.canDrawOverlays(this@ScreenCaptureService)) {
                Log.i("MangaPopPerf", "stage=overlay_revoked")
                stopCaptureService()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        appOps.startWatchingMode(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, overlayChanged)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        fetchDisplayMetrics()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START && intent?.action != ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                stopCaptureService()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }

                if (resultCode == 0 || resultData == null) {
                    if (mediaProjection == null) {
                        Toast.makeText(this, "Screen capture permission missing", Toast.LENGTH_SHORT).show()
                        stopSelf()
                        return START_NOT_STICKY
                    }
                }

                if (!android.provider.Settings.canDrawOverlays(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                isCleaningUp.set(false)
                startForegroundNotification()

                topDeadZonePercent = intent.getIntExtra(EXTRA_TOP_DEAD_ZONE, 14)
                bottomDeadZonePercent = intent.getIntExtra(EXTRA_BOTTOM_DEAD_ZONE, 7)
                selectedLanguage = intent.getStringExtra(EXTRA_LANG) ?: "auto"
                userFontSizeSp = intent.getFloatExtra(EXTRA_FONT_SIZE, 15f)
                readingMode = intent.getStringExtra(EXTRA_READING_MODE) ?: "novel"

                ghostOverlay?.setUserFontSize(userFontSizeSp)
                ghostOverlay?.setReadingMode(readingMode)

                if (resultCode != 0 && resultData != null && mediaProjection == null) {
                    try {
                        initMediaProjection(resultCode, resultData)
                        attachOverlays()
                        ReadingSession.update()
                    } catch (e: Exception) {
                        Log.e(TAG, "Unable to start capture", e)
                        Toast.makeText(this, "تعذر بدء مشاركة الشاشة. أعد تشغيل المترجم وامنح الإذن.", Toast.LENGTH_LONG).show()
                        stopCaptureService()
                        return START_NOT_STICKY
                    }

                    // Trigger immediate initial capture once session is ready
                    serviceScope.launch {
                        // Android 14+ may already have delivered a visibility/resize capture.
                        delay(200)
                        if (currentGeneration.get() == 0L) triggerCapture("initial_startup")
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.i(TAG, "MainActivity task removed from recents, ScreenCaptureService foreground execution continues.")
    }

    private fun fetchDisplayMetrics() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensityDpi = metrics.densityDpi
    }

    private fun startForegroundNotification() {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("MangaPop Translator")
            .setContentText("Screen translation active - Touch pass-through enabled")
            .setSmallIcon(android.R.drawable.ic_menu_crop)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Manga Translator Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Running background screen translation"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun initMediaProjection(resultCode: Int, data: Intent) {
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpManager.getMediaProjection(resultCode, data)

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                super.onStop()
                Log.i(TAG, "MediaProjection stopped by system.")
                cleanupMediaProjection()
                stopSelf()
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                super.onCapturedContentResize(width, height)
                Log.i(TAG, "MediaProjection content resized: $width x $height")
                handleDisplayResize(width, height)
            }

            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                super.onCapturedContentVisibilityChanged(isVisible)
                Log.i(TAG, "MediaProjection onCapturedContentVisibilityChanged: isVisible=$isVisible")
                if (!isVisible) forgetDialogue()
                coordinator.onContentVisibilityChanged(isVisible)
            }
        }, Handler(Looper.getMainLooper()))

        setupVirtualDisplayOnce()
    }

    private fun setupVirtualDisplayOnce() {
        if (virtualDisplay != null) return

        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        captureSession = CaptureSession(reader, screenWidth, screenHeight, screenDensityDpi)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "MangaPopVirtualDisplay",
            screenWidth,
            screenHeight,
            screenDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )
    }

    @Synchronized
    private fun handleDisplayResize(newWidth: Int, newHeight: Int) {
        if (newWidth <= 0 || newHeight <= 0) return
        val currentSess = captureSession
        if (currentSess != null && currentSess.width == newWidth && currentSess.height == newHeight) return

        Log.i(TAG, "Resizing VirtualDisplay: from ${currentSess?.width}x${currentSess?.height} to ${newWidth}x$newHeight")

        val newReader = ImageReader.newInstance(newWidth, newHeight, PixelFormat.RGBA_8888, 2)
        val oldReader = currentSess?.imageReader

        screenWidth = newWidth
        screenHeight = newHeight

        synchronized(readerLock) {
            captureSession = CaptureSession(newReader, newWidth, newHeight, screenDensityDpi)
            virtualDisplay?.resize(newWidth, newHeight, screenDensityDpi)
            virtualDisplay?.surface = newReader.surface
            try {
                oldReader?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing old ImageReader during resize: ${e.message}")
            }
        }

        frameReplayCache.clear()
        ocrPages.clear()
        forgetDialogue()
        coordinator.onResizeCompleted()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val newW = metrics.widthPixels
        val newH = metrics.heightPixels
        screenDensityDpi = metrics.densityDpi
        val currentSess = captureSession
        if (currentSess == null || newW != currentSess.width || newH != currentSess.height) {
            handleDisplayResize(newW, newH)
        }
    }

    private fun buildOverlayLayoutParams(useAccessibilityType: Boolean): WindowManager.LayoutParams {
        val windowType = if (useAccessibilityType) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (!useAccessibilityType && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val input = getSystemService(android.hardware.input.InputManager::class.java)
                val maxOpacity = input?.maximumObscuringOpacityForTouch ?: 0.8f
                alpha = min(0.8f, maxOpacity)
            } else {
                alpha = 1.0f
            }
        }
    }

    private fun attachOverlays() {
        if (ghostOverlay == null) {
            ghostOverlay = GhostTranslationOverlayView(this).apply {
                setUserFontSize(userFontSizeSp)
                setReadingMode(readingMode)
            }

            // Prefer TYPE_ACCESSIBILITY_OVERLAY from AccessibilityService for official touch pass-through exemption
            val accService = ScrollAccessibilityService.instance
            if (accService != null) {
                val accParams = buildOverlayLayoutParams(useAccessibilityType = true)
                val attached = accService.attachAccessibilityOverlay(ghostOverlay!!, accParams)
                if (attached) {
                    overlayWindowManager = accService.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                    isUsingAccessibilityOverlay = true
                }
            }

            if (overlayWindowManager == null) {
                try {
                    val appOverlayParams = buildOverlayLayoutParams(useAccessibilityType = false)
                    windowManager.addView(ghostOverlay, appOverlayParams)
                    overlayWindowManager = windowManager
                    isUsingAccessibilityOverlay = false
                } catch (e: Exception) {
                    overlayWindowManager = null
                    throw e
                }
            }
        }

        if (floatingPill == null) {
            val pillParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.END or Gravity.TOP
                x = (14 * resources.displayMetrics.density).toInt()
                y = (screenHeight * 0.35f).toInt()
            }

            floatingPill = FloatingControlView(
                context = this,
                windowManager = windowManager,
                layoutParams = pillParams,
                onToggleStateChanged = { isRunning ->
                    if (!isRunning) forgetDialogue()
                    coordinator.setPowerState(isRunning)
                    if (isRunning) {
                        lastFrameSignature = null
                        Toast.makeText(this@ScreenCaptureService, "⚡ تم تشغيل الترجمة", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@ScreenCaptureService, "⏸ تم إيقاف الترجمة", Toast.LENGTH_SHORT).show()
                    }
                },
                onTranslateRequested = {
                    manualPending = false
                    lastFrameSignature = null
                    triggerCapture("floating_pill_tap")
                },
                onLongPress = {
                    val overflow = ghostOverlay?.getOverflowTranslations().orEmpty()
                    if (overflow.isNotEmpty() && coordinator.isActive.get()) {
                        showOverflowTranslations(overflow)
                    } else if (coordinator.isActive.get()) {
                        lastFrameSignature = null
                        frameReplayCache.clear()
                        ocrPages.clear()
                        Toast.makeText(this@ScreenCaptureService, "⚡ إعادة ترجمة الشاشة...", Toast.LENGTH_SHORT).show()
                        triggerCapture("floating_pill_force_refresh")
                    } else {
                        floatingPill?.toggleState()
                    }
                },
                needsManualCapture = { manualPending && !following() }
            )
            floatingPill?.setOnTouchListener { _, event ->
                if (event.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE) {
                    outsideTouch()
                    true
                } else false
            }
            windowManager.addView(floatingPill, pillParams)
        }
    }

    private fun showOverflowTranslations(texts: List<String>) {
        if (overflowDialog != null || texts.isEmpty()) return
        val density = resources.displayMetrics.density
        val text = android.widget.TextView(this).apply {
            textSize = 18f
            textDirection = View.TEXT_DIRECTION_RTL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            gravity = Gravity.RIGHT
            setTextIsSelectable(true)
            val pad = (20 * density).toInt()
            setPadding(pad, pad, pad, pad)
            setText(texts.joinToString("\n\n"))
        }
        val scroll = android.widget.ScrollView(this).apply { addView(text) }
        val dialog = android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
            .setTitle("الترجمة الكاملة")
            .setView(scroll)
            .setPositiveButton("إغلاق", null)
            .setNegativeButton("إعادة الترجمة") { _, _ ->
                lastFrameSignature = null
                frameReplayCache.clear()
                ocrPages.clear()
            }
            .create()
        dialog.window?.setType(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        // Pause the pipeline before the reader becomes visible, so it never
        // captures or translates its own Arabic text.
        coordinator.setPowerState(false)
        overflowDialog = dialog
        dialog.setOnDismissListener {
            if (overflowDialog === dialog) {
                overflowDialog = null
                if (!isCleaningUp.get()) coordinator.setPowerState(true)
            }
        }
        try {
            dialog.show()
            dialog.window?.decorView?.layoutDirection = View.LAYOUT_DIRECTION_RTL
        } catch (_: Exception) {
            overflowDialog = null
            coordinator.setPowerState(true)
            Toast.makeText(this, "تعذّر فتح الترجمة الكاملة", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Called when ScrollAccessibilityService connects while ScreenCaptureService is already running.
     * Upgrades the overlay from TYPE_APPLICATION_OVERLAY (limited to 0.8f opacity on Android 12+)
     * to TYPE_ACCESSIBILITY_OVERLAY (full 1.0f opacity + exempted touch pass-through).
     */
    fun onAccessibilityServiceConnected(accService: ScrollAccessibilityService) {
        // Rebinding while paused must not turn a pending manual tap into power-off.
        if (accService.following) manualPending = false
        val overlay = ghostOverlay ?: return
        if (isUsingAccessibilityOverlay) return
        try {
            overlayWindowManager?.removeView(overlay)
        } catch (ignored: Exception) {}

        val accParams = buildOverlayLayoutParams(useAccessibilityType = true)
        if (accService.attachAccessibilityOverlay(overlay, accParams)) {
            overlayWindowManager = accService.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            isUsingAccessibilityOverlay = true
            Log.i(TAG, "Upgraded ghostOverlay to TYPE_ACCESSIBILITY_OVERLAY")
        } else {
            try {
                val fallbackParams = buildOverlayLayoutParams(useAccessibilityType = false)
                windowManager.addView(overlay, fallbackParams)
                overlayWindowManager = windowManager
                isUsingAccessibilityOverlay = false
            } catch (e: Exception) {
                Log.e(TAG, "Failed to re-attach fallback ghostOverlay", e)
            }
        }
    }

    /**
     * Called when ScrollAccessibilityService disconnects while ScreenCaptureService is still running.
     * Falls back cleanly to TYPE_APPLICATION_OVERLAY with Android 12+ safe touch-through opacity.
     */
    fun onAccessibilityServiceDisconnected() {
        onFollowChoiceChanged()
        val overlay = ghostOverlay ?: return
        if (!isUsingAccessibilityOverlay) return
        try {
            overlayWindowManager?.removeView(overlay)
        } catch (ignored: Exception) {}
        try {
            val fallbackParams = buildOverlayLayoutParams(useAccessibilityType = false)
            windowManager.addView(overlay, fallbackParams)
            overlayWindowManager = windowManager
            isUsingAccessibilityOverlay = false
            Log.i(TAG, "Downgraded ghostOverlay to TYPE_APPLICATION_OVERLAY after accessibility disconnect")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach fallback ghostOverlay after accessibility disconnect", e)
        }
    }

    fun getTopDeadZonePercent(): Int = topDeadZonePercent
    fun getBottomDeadZonePercent(): Int = bottomDeadZonePercent

    private var previousDialogue: ScrollPreview? = null
    private var previewBuilder: kotlinx.coroutines.Job? = null
    private var pendingShift = 0

    private fun forgetDialogue() {
        previousDialogue = null
        previewBuilder?.cancel()
        previewBuilder = null
        pendingShift = 0
    }

    private fun rememberDialogue(bitmap: Bitmap, frame: FrameSignature, top: Int,
                                 bubbles: List<TranslatedBubble>, lease: CompletionLease, trace: PageTrace) {
        forgetDialogue()
        if (frame.readingMode != "manga" || !ScrollAccessibilityService.isServiceRunning ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        lease.retain()
        previewBuilder = serviceScope.launch {
            val start = System.nanoTime()
            try {
                val proof = withContext(Dispatchers.Default) { ScrollPreview.build(bitmap, frame, top, bubbles) }
                if (trace.generation == currentGeneration.get()) previousDialogue = proof
                trace.record("scroll_prepare", start, "ready=${if (proof == null) 0 else 1}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: RuntimeException) {
                Log.w(TAG, "Scroll preview unavailable (${e.javaClass.simpleName})")
            }
        }.also { it.invokeOnCompletion { lease.finish() } }
    }

    private var manualPending = false
    private var touchProbe: kotlinx.coroutines.Job? = null
    private var checkMovement = false
    private fun following() = ScrollAccessibilityService.instance?.following == true

    fun onFollowChoiceChanged() {
        touchProbe?.cancel()
        checkMovement = false
        forgetDialogue()
        manualPending = !following()
        coordinator.manualClear()
    }

    // ACTION_OUTSIDE provides a single touch hint. Never inspect touch coordinates,
    // consume the gesture, retain images or start a request while following is off.
    private fun outsideTouch() {
        if (MainActivity.isOnScreen || !coordinator.isActive.get() || isCleaningUp.get()) return
        touchProbe?.cancel()
        if (!following()) {
            onFollowChoiceChanged()
            Log.i("MangaPopPerf", "stage=manual_clear")
            return
        }
        if (coordinator.isScrolling.get() || !coordinator.isContentVisible.get()) return
        val session = captureSession ?: return
        val observed = currentGeneration.get()
        // A reader can scroll without sending TYPE_VIEW_SCROLLED. Stop watching
        // as soon as a normal event arrives. Do not continuously poll idle screens.
        touchProbe = serviceScope.launch {
            var first: IntArray? = null
            repeat(18) {
                if (observed != currentGeneration.get() || !following() || MainActivity.isOnScreen ||
                    captureSession !== session || coordinator.isScrolling.get()) return@launch
                val next = motionSample(session)
                if (next != null) {
                    val start = first
                    if (start == null) first = next
                    else if (ScrollGuard.moved(start, next) && observed == currentGeneration.get() &&
                        !MainActivity.isOnScreen && following()) {
                        // Feed the same debounce as a real scroll. Do not race
                        // a fallback capture against the reader's delayed event.
                        val owner = ScrollAccessibilityService.instance ?: return@launch
                        owner.onVerifiedMotion()
                        return@launch
                    }
                }
                delay(if (it < 4) 48L else 92L)
            }
        }
    }

    private suspend fun motionSample(session: CaptureSession): IntArray? =
        withContext(Dispatchers.Default) {
            synchronized(readerLock) {
                if (captureSession !== session) return@synchronized null
                session.imageReader.acquireLatestImage()?.use { image ->
                    val p = image.planes[0]
                    if (p.pixelStride != 4) return@use null
                    val top = image.height * topDeadZonePercent / 100
                    ScrollGuard.sample(p.buffer, p.rowStride, image.width, top,
                        (image.height - top - image.height * bottomDeadZonePercent / 100).coerceAtLeast(1))
                }
            }
        }

    fun onScrollStarted() {
        checkMovement = true
        if (previousDialogue?.frame?.isVisuallyIdentical(lastFrameSignature) != true) forgetDialogue()
        coordinator.onScrollStarted()
    }

    private var workAtMs = 0L

    fun onScrollStopped(readyAtMs: Long = 0L, shiftPx: Int = 0) {
        pendingShift = shiftPx
        workAtMs = readyAtMs
        coordinator.onScrollStopped()
    }

    fun invalidateContent(clearOverlay: Boolean = false) {
        forgetDialogue()
        coordinator.invalidateContent()
        if (clearOverlay) {
            ghostOverlay?.clearImmediately()
            lastFrameSignature = null
        }
    }

    fun onContentChanged(clearOverlay: Boolean = false) {
        pendingShift = 0
        if (clearOverlay) {
            lastFrameSignature = null
        }
        coordinator.onContentChanged(clearOverlay = clearOverlay)
    }

    fun updateFontSize(newSizeSp: Float) {
        userFontSizeSp = newSizeSp
        ghostOverlay?.setUserFontSize(newSizeSp)
    }

    fun updateTopDeadZone(newTopPercent: Int) {
        val clamped = newTopPercent.coerceIn(0, 40)
        if (topDeadZonePercent != clamped) {
            topDeadZonePercent = clamped
            lastFrameSignature = null
            frameReplayCache.clear()
            coordinator.onContentChanged(clearOverlay = true)
        }
    }

    fun updateSelectedLanguage(newLang: String) {
        val normalized = newLang.ifBlank { "auto" }
        if (selectedLanguage != normalized) {
            selectedLanguage = normalized
            lastFrameSignature = null
            frameReplayCache.clear()
            coordinator.onContentChanged(clearOverlay = true)
        }
    }

    fun updateReadingMode(mode: String) {
        if (readingMode != mode) {
            readingMode = mode
            ghostOverlay?.clearImmediately()
            ghostOverlay?.setReadingMode(mode)
            lastFrameSignature = null
            frameReplayCache.clear()
            coordinator.onContentChanged(clearOverlay = true)
        }
    }

    fun triggerCapture(reason: String = "") {
        visionSlot.invalidate(false)
        coordinator.triggerCapture(reason)
    }

    private var readerWake: kotlinx.coroutines.Job? = null

    fun onReaderUncovered() {
        // When opening the reader from MangaPop, accessibility may have
        // already delivered the switch while the old window was still visible.
        val before = currentGeneration.get()
        readerWake?.cancel()
        readerWake = serviceScope.launch {
            delay(210)
            if (!MainActivity.isOnScreen && !isCleaningUp.get() &&
                before == currentGeneration.get() && !isCapturing && captureSession != null) {
                triggerCapture("reader_uncovered")
            }
        }
    }

    private suspend fun executePipeline(gen: Long): PipelineResult {
        if (MainActivity.isOnScreen || gen != coordinator.currentGeneration.get() || !coordinator.isActive.get()) {
            return PipelineResult.TransientFailure()
        }

        val startNs = System.nanoTime()
        val trace = PageTrace(gen, lastSignalNs.takeIf { it > 0 && startNs - it < 2_000_000_000L } ?: startNs)
        lastSignalNs = 0L
        activeTrace = trace
        trace.record("detect", trace.eventNanos)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        try {
            return withContext(trace) { executePipelineInternal(gen) }
        } finally {
            Log.i("MangaPopPerf", "gen=$gen stage=pipeline elapsed_ms=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            // Do not leave a held call behind on capture failure or a cache hit.
            if (gen == currentGeneration.get()) visionSlot.invalidate(false)
            floatingPill?.setTranslating(false)
        }
    }

    private suspend fun executePipelineInternal(gen: Long): PipelineResult {
        val session = captureSession ?: return PipelineResult.TransientFailure()
        val trace = checkNotNull(activeTrace)
        val shift = pendingShift
        pendingShift = 0
        val mode = readingMode
        val language = selectedLanguage
        val topPercent = topDeadZonePercent
        val bottomPercent = bottomDeadZonePercent
        val geminiKey = withContext(Dispatchers.IO) {
            // Loading encrypted preferences, the persistent cache and clients never blocks the UI.
            translationEngine
            SecurePreferences.getGeminiApiKey(this@ScreenCaptureService).trim()
        }
        val useGemini = geminiKey.length >= 20 && geminiKey.all { it.code in 33..126 }
        val route = if (useGemini) "gemini_${translationEngine.modelId}" else "gtx"
        val hadBubbles = ghostOverlay?.hasVisibleBubbles() == true
        val captureStart = System.nanoTime()
        val early = try {
            if (hadBubbles) {
                drainStaleFrames(session.imageReader)
                ghostOverlay?.visibility = View.INVISIBLE
            }
            if (hadBubbles || visionSlot.rechecking) {
                // Wait for the idle control and hidden translation layer to be
                // committed by the compositor. No fixed 60 Hz assumption.
                awaitFrame()
                awaitFrame()
            }
            captureScreenBitmap(session, topPercent, bottomPercent, trace, route, mode, language)
        } finally {
            if (hadBubbles) ghostOverlay?.visibility = View.VISIBLE
            trace.record("capture", captureStart)
        } ?: return PipelineResult.TransientFailure()

        val gate = System.nanoTime()
        val verify = checkMovement && !hadBubbles && following()
        checkMovement = false
        var verifiedAtGate = false
        val admitted = early.atAdmission(workAtMs - android.os.SystemClock.uptimeMillis()) {
            trace.record("settle", gate)
            if (hadBubbles || gen != currentGeneration.get() || captureSession !== session ||
                MainActivity.isOnScreen) null
            else {
                val refresh = System.nanoTime()
                val waitedNs = refresh - gate
                val newest = captureScreenBitmap(session, topPercent, bottomPercent, trace, route,
                    mode, language, replace = early)
                val changed = newest != null && !early.signature.isVisuallyIdentical(newest.signature)
                verifiedAtGate = ScrollGuard.confirmed(waitedNs, newest != null && !changed)
                trace.record("settle_refresh", refresh, "changed=${if (changed) 1 else 0}")
                newest
            }
        }
        // The last accessibility signal can precede the end of a fling. Only
        // miss-path frames need another display sample before paying for Vision.
        val frame = if (!verify || verifiedAtGate || admitted.replay != null) admitted else {
            var candidate = admitted
            val began = System.nanoTime()
            var moved = 0
            var accepted = false
            try {
                while (candidate.replay == null && moved < 48) {
                    repeat(3) { awaitFrame() }
                    if (captureSession !== session || gen != currentGeneration.get() ||
                        MainActivity.isOnScreen) return PipelineResult.TransientFailure()
                    val next = captureScreenBitmap(session, topPercent, bottomPercent,
                        trace, route, mode, language, replace = candidate) ?: break
                    val same = candidate.signature.isVisuallyIdentical(next.signature)
                    if (candidate.bitmap !== next.bitmap) candidate.bitmap?.recycle()
                    candidate = next
                    if (same) break
                    moved++
                }
                trace.record("motion_check", began, "changed=$moved")
                if (moved >= 48) return PipelineResult.TransientFailure()
                accepted = true
                candidate
            } finally {
                if (!accepted) candidate.bitmap?.recycle()
            }
        }
        val signature = frame.signature
        val safeTop = frame.top
        if (gen != currentGeneration.get() || captureSession !== session || MainActivity.isOnScreen) {
            frame.bitmap?.recycle()
            return PipelineResult.TransientFailure()
        }
        visionSlot.checkFrame(signature, geminiKey)
        if (hadBubbles && signature.isVisuallyIdentical(lastFrameSignature)) {
            frame.bitmap?.recycle()
            trace.record("unchanged", captureStart)
            return PipelineResult.ContentUnchanged
        }
        frame.replay?.let { cached ->
            lastFrameSignature = signature
            return PipelineResult.Success(cached)
        }
        val croppedBitmap = checkNotNull(frame.bitmap)
        val geminiLease = CompletionLease { if (!croppedBitmap.isRecycled) croppedBitmap.recycle() }
        return try {
            // Never show an old page's translations while a different frame is being processed.
            if (hadBubbles) ghostOverlay?.clearImmediately()
            val previous = previousDialogue
            forgetDialogue()
            lastFrameSignature = null
            floatingPill?.setTranslating(true)
            if (useGemini) {
                // Show the previously completed recovery for this verified frame while
                // Vision retries. Keep the preferred result separate and replace this
                // preview as soon as fresh Vision output is available.
                val recoveryPreview = withContext(Dispatchers.Default) {
                    frameReplayCache.findMatch(signature.recoveryRoute())
                }
                if (gen != currentGeneration.get()) return PipelineResult.TransientFailure()
                if (recoveryPreview != null && gen == currentGeneration.get()) {
                    ghostOverlay?.updateMeasured(recoveryPreview) { count ->
                        if (gen == currentGeneration.get()) {
                            trace.record("recovery_preview", trace.eventNanos, "count=$count")
                            if (count > 0) trace.draw(false, count)
                        }
                    }
                }
                // In novel mode, try local OCR plus a single text-only Gemini request.
                // Keep the original bitmap for Vision fallback if OCR or translation fails.
                if (!visionSlot.rechecking && readingMode == "novel" && selectedLanguage == "en" &&
                    geminiTextBackoff.isAllowed(android.os.SystemClock.elapsedRealtime())) {
                    val fast = runLocalOcrAndTranslation(croppedBitmap, safeTop, gen, signature, geminiLease, geminiKey)
                    if (fast is PipelineResult.Success) return fast
                }
                val carried = if (previous != null && shift != 0 && mode == "manga") {
                    val start = System.nanoTime()
                    val hits = try {
                        withContext(Dispatchers.Default) { previous.match(croppedBitmap, signature, safeTop, shift) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: RuntimeException) { emptyList() }
                    if (gen != currentGeneration.get()) return PipelineResult.TransientFailure()
                    trace.record("scroll_verify", start, "count=${hits.size}")
                    if (hits.isNotEmpty() && recoveryPreview == null) {
                        // A carried dialogue is not a newly translated bubble.
                        ghostOverlay?.updateMeasured(hits) { count ->
                            if (gen == currentGeneration.get())
                                trace.record("scroll_preview", trace.eventNanos, "count=$count")
                        }
                    }
                    hits
                } else emptyList()
                try {
                    val visionStartedAt = android.os.SystemClock.elapsedRealtime()
                    val enriched = mutableListOf<TranslatedBubble>()
                    suspend fun enrichNew(items: List<TranslatedBubble>) {
                        val start = System.nanoTime()
                        if (items.size <= enriched.size) return
                        val offset = enriched.size
                        val extra = withContext(Dispatchers.Default) {
                            items.drop(offset).map { b ->
                                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                val analysis = ocrEngine.analyzeBubbleAndCavity(
                                    bitmap = croppedBitmap, left = b.bounds.left,
                                    top = (b.bounds.top - safeTop).coerceAtLeast(0),
                                    right = b.bounds.right,
                                    bottom = (b.bounds.bottom - safeTop).coerceAtMost(croppedBitmap.height),
                                    topOffsetPx = safeTop, expandCavity = mode != "novel"
                                )
                                b.copy(
                                    backgroundColor = analysis.backgroundColor,
                                    textColor = analysis.textColor,
                                    cavityLeft = analysis.cavityLeft, cavityTop = analysis.cavityTop,
                                    cavityRight = analysis.cavityRight, cavityBottom = analysis.cavityBottom,
                                    isUniformBalloon = analysis.isUniformBalloon
                                )
                            }
                        }
                        enriched.addAll(extra)
                        trace.record("enrich", start, "count=${extra.size}")
                    }
                    val results = try {
                        visionSlot.translate(signature, geminiKey, trace, geminiLease, preview = { preview ->
                            if (gen == currentGeneration.get()) {
                                enrichNew(preview)
                                if (gen == currentGeneration.get()) renderMeasured(ScrollPreview.combine(enriched.toList(), carried), false)
                            }
                        }) { publish ->
                            translationEngine.translateWithGeminiVision(
                                croppedBitmap, safeTop, geminiKey, mode,
                                bitmapLease = geminiLease, onPreview = publish
                            )
                        }
                    } finally {
                        Log.i("MangaPopPerf", "gen=$gen stage=gemini_vision elapsed_ms=${android.os.SystemClock.elapsedRealtime() - visionStartedAt}")
                    }
                    if (!results.isNullOrEmpty()) {
                        enrichNew(results)
                        if (gen != currentGeneration.get()) return PipelineResult.TransientFailure()
                        lastFrameSignature = signature
                        val complete = enriched.toList()
                        frameReplayCache.put(signature, complete)
                        rememberDialogue(croppedBitmap, signature, safeTop, complete, geminiLease, trace)
                        return PipelineResult.Success(complete, signature.dHash)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Gemini vision failed (${e.javaClass.simpleName}), falling back to local OCR")
                }
                if (recoveryPreview == null && gen == currentGeneration.get() && ghostOverlay?.hasVisibleBubbles() == true)
                    ghostOverlay?.clearImmediately()
            }

            if (gen != currentGeneration.get()) return PipelineResult.TransientFailure()
            val fallback = if (useGemini) signature.recoveryRoute() else signature
            if (useGemini) {
                val lookup = System.nanoTime()
                frameReplayCache.findMatch(fallback)?.let { prior ->
                    trace.record("recovery_cache", lookup, "count=${prior.size}")
                    lastFrameSignature = fallback
                    return PipelineResult.Success(prior, signature.dHash)
                }
            }
            runLocalOcrAndTranslation(croppedBitmap, safeTop, gen, fallback, geminiLease, recoverEmptyVision = useGemini)
        } finally {
            geminiLease.finish()
        }
    }

    private suspend fun runLocalOcrAndTranslation(
        croppedBitmap: Bitmap,
        topCropPx: Int,
        gen: Long,
        signature: FrameSignature,
        lease: CompletionLease,
        geminiTextKey: String? = null,
        recoverEmptyVision: Boolean = false
    ): PipelineResult {
        val ocrStartedAt = System.nanoTime()
        // Never shadow native recovery with a cached half-size manga scan.
        val ocrKey = listOf(signature.width, signature.height, topCropPx, selectedLanguage,
            readingMode, recoverEmptyVision, signature.exactDigest).joinToString("|")
        val cachedOcr = ocrPages[ocrKey]
        val ocrResult = if (cachedOcr != null) {
            activeTrace?.record("ocr_cache", ocrStartedAt)
            cachedOcr
        } else {
            ocrEngine.recognizeText(
                bitmap = croppedBitmap, language = selectedLanguage, topOffsetPx = topCropPx,
                readingMode = readingMode, parentLease = lease, recoverEmptyVision = recoverEmptyVision
            ).also { if (it is OcrResult.Success) ocrPages[ocrKey] = it }
        }
        activeTrace?.record("local_ocr", ocrStartedAt)

        if (gen != coordinator.currentGeneration.get()) {
            return PipelineResult.TransientFailure()
        }

        return when (ocrResult) {
            is OcrResult.Empty -> {
                if (geminiTextKey != null) return PipelineResult.NoTextOnPage
                lastFrameSignature = signature
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@ScreenCaptureService, "لم يتم العثور على نصوص في الصفحة", Toast.LENGTH_SHORT).show()
                }
                PipelineResult.NoTextOnPage
            }
            is OcrResult.Failure -> {
                if (geminiTextKey != null) return PipelineResult.TransientFailure(ocrResult.error)
                Log.w(TAG, "OCR recognition error: ${ocrResult.error.message}")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@ScreenCaptureService, "تعذر قراءة النص: ${ocrResult.error.message ?: "خطأ غير معروف"}", Toast.LENGTH_SHORT).show()
                }
                PipelineResult.TransientFailure(ocrResult.error)
            }
            is OcrResult.Success -> {
                val candidates = ocrResult.candidates
                val texts = candidates.map { it.text }
                fun bubblesFor(values: List<String?>): List<TranslatedBubble> =
                    candidates.mapIndexedNotNull { i, c ->
                        val arabic = values.getOrNull(i)?.takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                        TranslatedBubble(
                            bounds = c.bounds, originalText = c.text, translatedText = arabic,
                            originalLineHeight = c.originalLineHeight, lineCount = c.lineCount,
                            backgroundColor = c.backgroundColor, textColor = c.textColor,
                            cavityLeft = c.cavityLeft, cavityTop = c.cavityTop, cavityRight = c.cavityRight,
                            cavityBottom = c.cavityBottom, isUniformBalloon = c.isUniformBalloon
                        )
                    }
                val translationStartedAt = android.os.SystemClock.elapsedRealtime()
                val batchResult = try {
                    if (geminiTextKey != null) {
                        val trace = activeTrace
                        val before = trace?.requestCount
                        val budget = geminiTextBackoff.requestBudgetMs(texts.size, texts.sumOf { it.length })
                        val textResult = withTimeoutOrNull(budget) {
                            translationEngine.translateNovelWithGemini(texts, selectedLanguage, geminiTextKey)
                        }
                        if (textResult == null) {
                            geminiTextBackoff.recordFailure(android.os.SystemClock.elapsedRealtime())
                            Log.i("MangaPopPerf", "gen=$gen stage=gemini_text_unavailable pause_ms=30000 budget_ms=$budget")
                            return PipelineResult.TransientFailure()
                        }
                        if (trace != null && before != trace.requestCount) {
                            geminiTextBackoff.observedNetwork(android.os.SystemClock.elapsedRealtime() - translationStartedAt)
                        }
                        geminiTextBackoff.recordSuccess()
                        textResult
                    } else translationEngine.translateBatchDetailed(texts, ocrResult.recoveredLanguage ?: selectedLanguage, "ar") { partial ->
                        val ready = bubblesFor(partial)
                        withContext(Dispatchers.Main.immediate) {
                            if (ready.isNotEmpty() && gen == currentGeneration.get()) renderMeasured(ready, false)
                        }
                    }
                } finally {
                    Log.i("MangaPopPerf", "gen=$gen stage=text_translation elapsed_ms=${android.os.SystemClock.elapsedRealtime() - translationStartedAt}")
                }

                if (gen != coordinator.currentGeneration.get()) {
                    return PipelineResult.TransientFailure()
                }

                when (batchResult) {
                    is TranslationBatchResult.Failure -> {
                        Log.w(TAG, "Batch translation error: ${batchResult.error.javaClass.simpleName}")
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@ScreenCaptureService, "تعذر الاتصال بخدمة الترجمة", Toast.LENGTH_SHORT).show()
                        }
                        PipelineResult.TransientFailure(batchResult.error)
                    }
                    is TranslationBatchResult.FullSuccess -> {
                        val bubbles = bubblesFor(batchResult.translations)
                        lastFrameSignature = signature
                        frameReplayCache.put(signature, bubbles)
                        withContext(Dispatchers.Main) {
                            if (bubbles.isNotEmpty()) {
                                Toast.makeText(this@ScreenCaptureService, "تمت ترجمة ${bubbles.size} فقاعة بنجاح ✓", Toast.LENGTH_SHORT).show()
                            }
                        }
                        PipelineResult.Success(bubbles, signature.dHash, hasPartialFailures = false)
                    }
                    is TranslationBatchResult.PartialSuccess -> {
                        val bubbles = bubblesFor(batchResult.translations)
                        // Do not lock signature so missing items can retry
                        lastFrameSignature = null
                        withContext(Dispatchers.Main) {
                            if (bubbles.isNotEmpty()) {
                                Toast.makeText(this@ScreenCaptureService, "ترجمة جزئية (${bubbles.size} فقاعة)", Toast.LENGTH_SHORT).show()
                            }
                        }
                        PipelineResult.Success(bubbles, signature.dHash, hasPartialFailures = true)
                    }
                }
            }
        }
    }

    private fun drainStaleFrames(reader: ImageReader?) = synchronized(readerLock) {
        try {
            var img = reader?.acquireLatestImage()
            while (img != null) {
                img.close()
                img = reader?.acquireLatestImage()
            }
        } catch (_: Exception) {}
    }

    private suspend fun captureScreenBitmap(
        session: CaptureSession, topPercent: Int, bottomPercent: Int, trace: PageTrace,
        route: String, mode: String, language: String, replace: Captured? = null
    ): Captured? {
        var produced: Bitmap? = null
        return try {
            withContext(Dispatchers.Default) {
                val deadline = android.os.SystemClock.elapsedRealtime() + 640L
                val waitStart = System.nanoTime()
                var pollMs = 4L
                while (captureSession === session) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val frame = synchronized(readerLock) {
                        if (captureSession !== session) return@synchronized null
                        val image = session.imageReader.acquireLatestImage() ?: return@synchronized null
                        image.use {
                            val start = System.nanoTime()
                            trace.record("acquire", waitStart)
                            val plane = it.planes[0]
                            check(plane.pixelStride == 4)
                            val w = min(session.width, it.width)
                            val top = (session.height * topPercent / 100).coerceIn(0, it.height - 1)
                            val h = (session.height - top - session.height * bottomPercent / 100)
                                .coerceIn(1, it.height - top)
                            val data = pixels.pack(plane.buffer, plane.rowStride, w, top, h)
                            val hashStart = System.nanoTime()
                            val page = pixels.describe(data, w, h, top)
                            trace.record("fingerprint", hashStart)
                            val signature = FrameSignature(
                                "${session.sessionId}|$top|$route|ar", w, h,
                                mode, language, 0L, intArrayOf(), exactDigest = page.exact, pagePixels = page
                            )
                            // Reuse a complete page before allocating the ~8 MiB ROI. The
                            // exact lookup is synchronized. The main thread rechecks generation.
                            val lookup = System.nanoTime()
                            val cached = frameReplayCache.findMatch(signature)
                            val bitmap = if (cached == null) {
                                // The early bitmap is exclusively owned until atAdmission
                                // returns. Never mutate one already leased to OCR or Vision.
                                val reusable = replace?.bitmap?.takeIf { it.width == w && it.height == h }
                                val output = reusable ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                    .also { produced = it }
                                if (reusable == null || !signature.isVisuallyIdentical(replace?.signature))
                                    output.copyPixelsFromBuffer(data)
                                output
                            } else {
                                trace.record("page_cache", lookup, "count=${cached.size}")
                                null
                            }
                            trace.record("image_prep", start, "width=$w height=$h bitmap=${if (bitmap == null) 0 else 1}")
                            Captured(signature, top, bitmap, cached)
                        }
                    }
                    if (frame != null) return@withContext frame
                    if (replace != null || android.os.SystemClock.elapsedRealtime() >= deadline) break
                    delay(pollMs)
                    pollMs = (pollMs * 2).coerceAtMost(32L)
                }
                null
            }
        } catch (e: CancellationException) {
            produced?.recycle()
            throw e
        } catch (e: Exception) {
            produced?.recycle()
            Log.w(TAG, "Capture failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun stopCaptureService() {
        coordinator.setPowerState(false)
        cleanupMediaProjection()
        stopSelf()
    }

    private fun cleanupMediaProjection() {
        if (!isCleaningUp.compareAndSet(false, true)) return

        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.e(TAG, "virtualDisplay.release error: ${e.message}")
        }
        virtualDisplay = null

        try {
            synchronized(readerLock) {
                captureSession?.imageReader?.close()
                captureSession = null
            }
        } catch (e: Exception) {
            Log.e(TAG, "imageReader.close error: ${e.message}")
        }

        try {
            mediaProjection?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "mediaProjection.stop error: ${e.message}")
        }
        mediaProjection = null
    }

    override fun onDestroy() {
        super.onDestroy()
        appOps.stopWatchingMode(overlayChanged)
        if (instance === this) instance = null
        ReadingSession.update()

        val reader = overflowDialog
        overflowDialog = null
        reader?.dismiss()
        coordinator.setPowerState(false)
        forgetDialogue()
        serviceScope.cancel()

        ocrEngine.close()
        ocrPages.clear()
        frameReplayCache.clear()

        ghostOverlay?.let {
            try {
                overlayWindowManager?.removeView(it)
            } catch (e: Exception) {
                try { windowManager.removeView(it) } catch (ignored: Exception) {}
            }
            ghostOverlay = null
        }

        floatingPill?.let {
            try { windowManager.removeView(it) } catch (e: Exception) {}
            floatingPill = null
        }

        cleanupMediaProjection()
    }
}
