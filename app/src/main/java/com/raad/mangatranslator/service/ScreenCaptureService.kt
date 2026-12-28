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
    val fineGridLuminances: IntArray? = null
) {
    fun isVisuallyIdentical(other: FrameSignature?): Boolean {
        if (other == null) return false
        if (sessionId != other.sessionId || width != other.width || height != other.height ||
            readingMode != other.readingMode || language != other.language) {
            return false
        }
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

/**
 * Instant Frame Replay Cache (L0 Visual Page Cache):
 * Stores complete translated bubble lists indexed by perceptual `FrameSignature`.
 * When the user scrolls slightly up/down or flips back to a previously translated page/panel,
 * the overlay renders in 0ms without re-running ML Kit OCR or network requests!
 */
class FrameReplayCache(private val maxPages: Int = 24) {
    private data class Entry(
        val signature: FrameSignature,
        val bubbles: List<TranslatedBubble>
    )

    private val lock = Any()
    private val entries = ArrayDeque<Entry>()

    fun findMatch(candidate: FrameSignature): List<TranslatedBubble>? = synchronized(lock) {
        val index = entries.indexOfFirst { it.signature.isVisuallyIdentical(candidate) }
        if (index == -1) return null
        val matched = entries.removeAt(index)
        entries.addLast(matched) // promote to MRU
        matched.bubbles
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
        trace.record("layout", start, "count=${bubbles.size}")
    }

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
        )
    }

    val currentGeneration get() = coordinator.currentGeneration

    private val readerLock = Any()
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var captureSession: CaptureSession? = null
    private lateinit var windowManager: WindowManager

    private var ghostOverlay: GhostTranslationOverlayView? = null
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
    private val frameReplayCache = FrameReplayCache(maxPages = 24)

    val isCapturing get() = coordinator.isCapturing
    val hasPendingCapture get() = coordinator.hasPendingCapture

    private val isCleaningUp = AtomicBoolean(false)
    private var lastFrameSignature: FrameSignature? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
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
                    } catch (e: Exception) {
                        Log.e(TAG, "Unable to start capture", e)
                        Toast.makeText(this, "تعذر بدء مشاركة الشاشة. أعد تشغيل المترجم وامنح الإذن.", Toast.LENGTH_LONG).show()
                        stopCaptureService()
                        return START_NOT_STICKY
                    }

                    // Trigger immediate initial capture once session is ready
                    serviceScope.launch {
                        delay(200)
                        triggerCapture("initial_startup")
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
                    Log.e(TAG, "Failed to add ghostOverlay to windowManager", e)
                }
            }
        }

        if (floatingPill == null) {
            val pillParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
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
                    coordinator.setPowerState(isRunning)
                    if (isRunning) {
                        lastFrameSignature = null
                        Toast.makeText(this@ScreenCaptureService, "⚡ تم تشغيل الترجمة", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@ScreenCaptureService, "⏸ تم إيقاف الترجمة", Toast.LENGTH_SHORT).show()
                    }
                },
                onTranslateRequested = {
                    Toast.makeText(this@ScreenCaptureService, "⚡ جاري التقاط وترجمة الشاشة...", Toast.LENGTH_SHORT).show()
                    lastFrameSignature = null
                    triggerCapture("floating_pill_tap")
                },
                onLongPress = {
                    if (coordinator.isActive.get()) {
                        lastFrameSignature = null
                        frameReplayCache.clear()
                        Toast.makeText(this@ScreenCaptureService, "⚡ إعادة ترجمة الشاشة...", Toast.LENGTH_SHORT).show()
                        triggerCapture("floating_pill_force_refresh")
                    } else {
                        floatingPill?.toggleState()
                    }
                }
            )
            try {
                windowManager.addView(floatingPill, pillParams)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add floatingPill to windowManager", e)
            }
        }
    }

    /**
     * Called when ScrollAccessibilityService connects while ScreenCaptureService is already running.
     * Upgrades the overlay from TYPE_APPLICATION_OVERLAY (limited to 0.8f opacity on Android 12+)
     * to TYPE_ACCESSIBILITY_OVERLAY (full 1.0f opacity + exempted touch pass-through).
     */
    fun onAccessibilityServiceConnected(accService: ScrollAccessibilityService) {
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

    fun onScrollStarted() {
        coordinator.onScrollStarted()
    }

    fun onScrollStopped() {
        coordinator.onScrollStopped()
    }

    fun invalidateContent(clearOverlay: Boolean = false) {
        coordinator.invalidateContent()
        if (clearOverlay) {
            ghostOverlay?.clearImmediately()
            lastFrameSignature = null
        }
    }

    fun onContentChanged(clearOverlay: Boolean = false) {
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
        coordinator.triggerCapture(reason)
    }

    private suspend fun executePipeline(gen: Long): PipelineResult {
        if (gen != coordinator.currentGeneration.get() || !coordinator.isActive.get()) {
            return PipelineResult.TransientFailure()
        }

        val startNs = System.nanoTime()
        val trace = PageTrace(gen, lastSignalNs.takeIf { it > 0 && startNs - it < 2_000_000_000L } ?: startNs)
        lastSignalNs = 0L
        activeTrace = trace
        trace.record("detect", trace.eventNanos)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        floatingPill?.setTranslating(true)
        try {
            return withContext(trace) { executePipelineInternal(gen) }
        } finally {
            Log.i("MangaPopPerf", "gen=$gen stage=pipeline elapsed_ms=${android.os.SystemClock.elapsedRealtime() - startedAt}")
            floatingPill?.setTranslating(false)
        }
    }

    private suspend fun executePipelineInternal(gen: Long): PipelineResult {
        val session = captureSession ?: return PipelineResult.TransientFailure()
        val snapW = session.width
        val snapH = session.height
        val snapTopPercent = topDeadZonePercent
        val snapBottomPercent = bottomDeadZonePercent

        // Only hide overlay if it actually has visible bubbles on screen
        val hasBubbles = ghostOverlay?.hasVisibleBubbles() == true
        if (hasBubbles) {
            ghostOverlay?.visibility = View.INVISIBLE
            // Wait ~1 choreographer frame (16ms) so SurfaceFlinger composites the underlying app
            // without our overlay before draining stale buffers and acquiring the fresh frame.
            delay(16)
            drainStaleFrames(session.imageReader)
        }

        val captureStartedAt = android.os.SystemClock.elapsedRealtime()
        val fullBitmap: Bitmap?
        try {
            fullBitmap = captureScreenBitmap(session.imageReader, snapW, snapH)
        } finally {
            Log.i("MangaPopPerf", "gen=$gen stage=capture elapsed_ms=${android.os.SystemClock.elapsedRealtime() - captureStartedAt}")
            if (hasBubbles && coordinator.isActive.get() && !coordinator.isScrolling.get() && coordinator.isContentVisible.get()) {
                ghostOverlay?.visibility = View.VISIBLE
            }
        }

        if (fullBitmap == null || gen != coordinator.currentGeneration.get()) {
            fullBitmap?.recycle()
            if (fullBitmap == null && gen == coordinator.currentGeneration.get()) {
                Toast.makeText(this, "لم يصل إطار للشاشة. حرّك الصفحة ثم اضغط ترجمة.", Toast.LENGTH_SHORT).show()
            }
            return PipelineResult.TransientFailure()
        }

        val prepStart = System.nanoTime()
        // Safe zone cropping with strict boundary checks
        val topCropPx = (snapH * (snapTopPercent / 100f)).toInt()
        val bottomCropPx = (snapH * (snapBottomPercent / 100f)).toInt()
        val validHeight = max(100, snapH - topCropPx - bottomCropPx)

        val safeTop = topCropPx.coerceIn(0, max(0, fullBitmap.height - 1))
        val safeHeight = validHeight.coerceIn(1, fullBitmap.height - safeTop)
        val safeWidth = snapW.coerceIn(1, fullBitmap.width)

        var pendingCrop: Bitmap? = null
        val croppedBitmap = try {
            withContext(Dispatchers.Default) {
                Bitmap.createBitmap(fullBitmap, 0, safeTop, safeWidth, safeHeight).also { pendingCrop = it }
            }
        } catch (e: Throwable) {
            pendingCrop?.takeIf { it !== fullBitmap && !it.isRecycled }?.recycle()
            if (!fullBitmap.isRecycled) fullBitmap.recycle()
            throw e
        }
        if (croppedBitmap !== fullBitmap && !fullBitmap.isRecycled) fullBitmap.recycle()

        // Multi-point visual difference detection with dHash, regional luminances, and 32x32 fine grid
        val hashStart = System.nanoTime()
        val signature = try {
            withContext(Dispatchers.Default) {
                computeVisualSignature(
                    croppedBitmap,
                    session.sessionId,
                    croppedBitmap.width,
                    croppedBitmap.height,
                    readingMode,
                    selectedLanguage
                )
            }
        } catch (e: Throwable) {
            if (!croppedBitmap.isRecycled) croppedBitmap.recycle()
            throw e
        }

        activeTrace?.record("fingerprint", hashStart)
        activeTrace?.record("image_prep", prepStart)
        if (hasBubbles && signature.isVisuallyIdentical(lastFrameSignature)) {
            croppedBitmap.recycle()
            Log.d(TAG, "Screen content visually unchanged, skipping re-OCR to prevent flicker.")
            return PipelineResult.ContentUnchanged
        }

        // Instant L0 Frame Replay Cache check: if user scrolled back to a recently translated frame,
        // restore its translated bubbles in 0ms without re-running OCR or network calls!
        frameReplayCache.findMatch(signature)?.let { cachedBubbles ->
            croppedBitmap.recycle()
            lastFrameSignature = signature
            activeTrace?.record("page_cache", prepStart, "count=${cachedBubbles.size}")
            return PipelineResult.Success(cachedBubbles, signature.dHash, hasPartialFailures = false)
        }

        var passedToOcr = false
        val geminiLease = CompletionLease {
            if (!passedToOcr && !croppedBitmap.isRecycled) {
                try { croppedBitmap.recycle() } catch (ignored: Exception) {}
            }
        }
        return try {
            if (gen != coordinator.currentGeneration.get() || !coordinator.isActive.get()) {
                return PipelineResult.TransientFailure()
            }

            val geminiKey = withContext(Dispatchers.IO) {
                SecurePreferences.getGeminiApiKey(this@ScreenCaptureService).trim()
            }
            if (geminiKey.length >= 20 && geminiKey.all { it.code in 33..126 }) {
                // In novel mode, try local OCR plus a single text-only Gemini request.
                // Keep the original bitmap for Vision fallback if OCR or translation fails.
                if (readingMode == "novel" && selectedLanguage == "en" &&
                    geminiTextBackoff.isAllowed(android.os.SystemClock.elapsedRealtime())) {
                    var pendingCopy: Bitmap? = null
                    val ocrCopy = try {
                        withContext(Dispatchers.Default) {
                            croppedBitmap.copy(Bitmap.Config.ARGB_8888, false).also { pendingCopy = it }
                        }
                    } catch (e: CancellationException) {
                        pendingCopy?.takeIf { !it.isRecycled }?.recycle()
                        throw e
                    } catch (e: Exception) {
                        pendingCopy?.takeIf { !it.isRecycled }?.recycle()
                        null
                    }
                    if (ocrCopy != null) {
                        val fast = runLocalOcrAndTranslation(ocrCopy, safeTop, gen, signature, geminiKey)
                        if (fast is PipelineResult.Success) return fast
                    }
                }
                try {
                    val visionStartedAt = android.os.SystemClock.elapsedRealtime()
                    val geminiResults = try { translationEngine.translateWithGeminiVision(
                        croppedBitmap,
                        safeTop,
                        geminiKey,
                        readingMode,
                        bitmapLease = geminiLease
                    ) } finally {
                        Log.i("MangaPopPerf", "gen=$gen stage=gemini_vision elapsed_ms=${android.os.SystemClock.elapsedRealtime() - visionStartedAt}")
                    }
                    if (geminiResults != null && geminiResults.isNotEmpty()) {
                        // Enrich Gemini bounding boxes with local speech balloon cavity & color analysis
                        val enrichStart = System.nanoTime()
                        val enriched = withContext(Dispatchers.Default) {
                            geminiResults.map { b ->
                                if (!croppedBitmap.isRecycled) {
                                    val analysis = ocrEngine.analyzeBubbleAndCavity(
                                        bitmap = croppedBitmap,
                                        left = b.bounds.left,
                                        top = (b.bounds.top - safeTop).coerceAtLeast(0),
                                        right = b.bounds.right,
                                        bottom = (b.bounds.bottom - safeTop).coerceAtMost(croppedBitmap.height),
                                        topOffsetPx = safeTop,
                                        expandCavity = readingMode != "novel"
                                    )
                                    b.copy(
                                        backgroundColor = analysis.backgroundColor,
                                        textColor = analysis.textColor,
                                        cavityLeft = analysis.cavityLeft,
                                        cavityTop = analysis.cavityTop,
                                        cavityRight = analysis.cavityRight,
                                        cavityBottom = analysis.cavityBottom,
                                        isUniformBalloon = analysis.isUniformBalloon
                                    )
                                } else b
                            }
                        }
                        lastFrameSignature = signature
                        activeTrace?.record("enrich", enrichStart)
                        frameReplayCache.put(signature, enriched)
                        return PipelineResult.Success(enriched, signature.dHash, hasPartialFailures = false)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Gemini vision failed (${e.message}), falling back to local OCR")
                }
            }

            passedToOcr = true
            runLocalOcrAndTranslation(croppedBitmap, safeTop, gen, signature)
        } finally {
            geminiLease.finish()
        }
    }

    private fun computeVisualSignature(
        bitmap: Bitmap,
        sessionId: String,
        width: Int,
        height: Int,
        mode: String,
        lang: String
    ): FrameSignature = FrameSignature.compute(bitmap, sessionId, width, height, mode, lang)

    private suspend fun runLocalOcrAndTranslation(
        croppedBitmap: Bitmap,
        topCropPx: Int,
        gen: Long,
        signature: FrameSignature,
        geminiTextKey: String? = null
    ): PipelineResult {
        val ocrStartedAt = android.os.SystemClock.elapsedRealtime()
        val ocrResult = try { ocrEngine.recognizeText(
            bitmap = croppedBitmap,
            language = selectedLanguage,
            topOffsetPx = topCropPx,
            readingMode = readingMode,
            recycleInputOnComplete = true
        ) } finally {
            Log.i("MangaPopPerf", "gen=$gen stage=local_ocr elapsed_ms=${android.os.SystemClock.elapsedRealtime() - ocrStartedAt}")
        }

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
                val translationStartedAt = android.os.SystemClock.elapsedRealtime()
                val batchResult = try {
                    if (geminiTextKey != null) {
                        val textResult = withTimeoutOrNull(5000L) {
                            translationEngine.translateNovelWithGemini(texts, selectedLanguage, geminiTextKey)
                        }
                        if (textResult == null) {
                            geminiTextBackoff.recordFailure(android.os.SystemClock.elapsedRealtime())
                            Log.i("MangaPopPerf", "gen=$gen stage=gemini_text_unavailable pause_ms=30000")
                            return PipelineResult.TransientFailure()
                        }
                        geminiTextBackoff.recordSuccess()
                        textResult
                    } else translationEngine.translateBatchDetailed(texts, selectedLanguage, "ar")
                } finally {
                    Log.i("MangaPopPerf", "gen=$gen stage=text_translation elapsed_ms=${android.os.SystemClock.elapsedRealtime() - translationStartedAt}")
                }

                if (gen != coordinator.currentGeneration.get()) {
                    return PipelineResult.TransientFailure()
                }

                when (batchResult) {
                    is TranslationBatchResult.Failure -> {
                        Log.w(TAG, "Batch translation error: ${batchResult.error.message}")
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@ScreenCaptureService, "تعذر الاتصال بخدمة الترجمة", Toast.LENGTH_SHORT).show()
                        }
                        PipelineResult.TransientFailure(batchResult.error)
                    }
                    is TranslationBatchResult.FullSuccess -> {
                        val bubbles = mutableListOf<TranslatedBubble>()
                        for (i in candidates.indices) {
                            val arabic = batchResult.translations.getOrNull(i)
                            if (!arabic.isNullOrBlank()) {
                                val c = candidates[i]
                                bubbles.add(
                                    TranslatedBubble(
                                        bounds = c.bounds,
                                        originalText = c.text,
                                        translatedText = arabic,
                                        originalLineHeight = c.originalLineHeight,
                                        lineCount = c.lineCount,
                                        backgroundColor = c.backgroundColor,
                                        textColor = c.textColor,
                                        cavityLeft = c.cavityLeft,
                                        cavityTop = c.cavityTop,
                                        cavityRight = c.cavityRight,
                                        cavityBottom = c.cavityBottom,
                                        isUniformBalloon = c.isUniformBalloon
                                    )
                                )
                            }
                        }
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
                        val bubbles = mutableListOf<TranslatedBubble>()
                        for (i in candidates.indices) {
                            val arabic = batchResult.translations.getOrNull(i)
                            if (!arabic.isNullOrBlank()) {
                                val c = candidates[i]
                                bubbles.add(
                                    TranslatedBubble(
                                        bounds = c.bounds,
                                        originalText = c.text,
                                        translatedText = arabic,
                                        originalLineHeight = c.originalLineHeight,
                                        lineCount = c.lineCount,
                                        backgroundColor = c.backgroundColor,
                                        textColor = c.textColor,
                                        cavityLeft = c.cavityLeft,
                                        cavityTop = c.cavityTop,
                                        cavityRight = c.cavityRight,
                                        cavityBottom = c.cavityBottom,
                                        isUniformBalloon = c.isUniformBalloon
                                    )
                                )
                            }
                        }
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

    private suspend fun captureScreenBitmap(reader: ImageReader?, targetW: Int, targetH: Int): Bitmap? {
        var produced: Bitmap? = null
        return try {
            withContext(Dispatchers.Default) {
                val deadline = android.os.SystemClock.elapsedRealtime() + 640L
                while (true) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    val frame = synchronized(readerLock) {
                        if (reader == null || captureSession?.imageReader !== reader) return@synchronized null
                        val image = try {
                            reader.acquireLatestImage()
                        } catch (_: IllegalStateException) {
                            null
                        } ?: return@synchronized null
                        image.use {
                            val plane = it.planes[0]
                            val padded = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, it.height, Bitmap.Config.ARGB_8888)
                            try {
                                padded.copyPixelsFromBuffer(plane.buffer)
                                Bitmap.createBitmap(padded, 0, 0, min(targetW, it.width), min(targetH, it.height)).also { clean ->
                                    if (clean !== padded) padded.recycle()
                                }
                            } catch (e: Throwable) {
                                if (!padded.isRecycled) padded.recycle()
                                throw e
                            }
                        }
                    }
                    if (frame != null) {
                        produced = frame
                        Log.i(TAG, "Captured frame ${frame.width}x${frame.height}")
                        return@withContext frame
                    }
                    if (reader !== captureSession?.imageReader || android.os.SystemClock.elapsedRealtime() >= deadline) break
                    delay(20)
                }
                Log.w(TAG, "No frame available within 640ms")
                null
            }
        } catch (e: CancellationException) {
            produced?.recycle()
            throw e
        } catch (e: Exception) {
            produced?.recycle()
            Log.e(TAG, "Screen capture failed", e)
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
        instance = null

        coordinator.setPowerState(false)
        serviceScope.cancel()

        ocrEngine.close()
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
