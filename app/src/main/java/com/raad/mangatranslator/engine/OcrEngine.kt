package com.raad.mangatranslator.engine

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

sealed class OcrResult {
    data class Success(val candidates: List<BubbleCandidate>, val recoveredLanguage: String? = null) : OcrResult()
    object Empty : OcrResult()
    data class Failure(val error: Throwable) : OcrResult()
}

data class BubbleCandidate(
    val bounds: Rect,
    val text: String,
    val originalLineHeight: Float = 0f,
    val lineCount: Int = 1,
    val backgroundColor: Int = 0xFFFAFAFA.toInt(),
    val textColor: Int = 0xFF111111.toInt(),
    val cavityLeft: Int = 0,
    val cavityTop: Int = 0,
    val cavityRight: Int = 0,
    val cavityBottom: Int = 0,
    val isUniformBalloon: Boolean = false
)

data class LineRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val text: String
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

data class BalloonCavityAnalysis(
    val backgroundColor: Int,
    val textColor: Int,
    val cavityLeft: Int,
    val cavityTop: Int,
    val cavityRight: Int,
    val cavityBottom: Int,
    val isUniformBalloon: Boolean
)

/**
 * Shared geometric layout and reading order engine.
 * Obeying strict Comparator transitivity and handling both LTR and RTL multi-column text layouts.
 */
object GeometricReadingOrder {
    data class Box(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val text: String,
        val tag: Any? = null
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    fun sortBoxes(boxes: List<Box>, isRtl: Boolean = false): List<Box> {
        if (boxes.size <= 1) return boxes

        // Normalize initial iteration order by horizontal center (and top) so column formation
        // is completely invariant to input permutation.
        val normalized = boxes.sortedWith(
            Comparator { a, b ->
                val centerA = a.left + a.right
                val centerB = b.left + b.right
                val primary = if (isRtl) centerB.compareTo(centerA) else centerA.compareTo(centerB)
                if (primary != 0) primary else a.top.compareTo(b.top)
            }
        )

        val columns = mutableListOf<MutableList<Box>>()

        for (box in normalized) {
            var placed = false
            for (col in columns) {
                val colLeft = col.minOf { it.left }
                val colRight = col.maxOf { it.right }
                val colWidth = max(1, colRight - colLeft)
                val boxWidth = max(1, box.width)
                val overlap = min(box.right, colRight) - max(box.left, colLeft)
                val minWidth = min(boxWidth, colWidth)
                val maxWidth = max(boxWidth, colWidth)
                val marginAligned = if (isRtl) {
                    abs(box.right - colRight) < 50
                } else {
                    abs(box.left - colLeft) < 50
                }
                // Prevent a wide spanning banner from absorbing a narrow column unless they share compatible widths
                val widthCompatible = minWidth >= maxWidth * 0.45f
                if (widthCompatible && (overlap > minWidth * 0.35f || marginAligned)) {
                    col.add(box)
                    placed = true
                    break
                }
            }
            if (!placed) {
                columns.add(mutableListOf(box))
            }
        }

        // Primary: Sort columns (RTL for manga/Japanese/Chinese, LTR for Western)
        if (isRtl) {
            columns.sortByDescending { col -> col.maxOf { it.right } }
        } else {
            columns.sortBy { col -> col.minOf { it.left } }
        }

        // Secondary: Sort lines top-to-bottom within each column, with deterministic horizontal tie-breaker
        for (col in columns) {
            col.sortWith(
                Comparator { a, b ->
                    val vDiff = a.top - b.top
                    val minH = max(1, min(a.height, b.height))
                    // If two items are on the exact same vertical line band (within 30% line height), order horizontally
                    if (abs(vDiff) <= minH * 0.30f) {
                        if (isRtl) b.right.compareTo(a.right) else a.left.compareTo(b.left)
                    } else {
                        a.top.compareTo(b.top)
                    }
                }
            )
        }

        return columns.flatten()
    }
}

/**
 * Pure Kotlin speech balloon interior cavity & color analyzer (Hikari-style clean inpainting).
 * Works directly on a 1D pixel buffer (`IntArray`) so it executes without slow JNI `Bitmap.getPixel`
 * calls and is 100% unit-testable on JVM without Android framework mocks.
 */
object BalloonCavityDetector {
    fun analyzePatch(
        pixels: IntArray,
        patchWidth: Int,
        patchHeight: Int,
        patchOriginX: Int,
        patchOriginY: Int,
        textLeft: Int,
        textTop: Int,
        textRight: Int,
        textBottom: Int,
        topOffsetPx: Int = 0
    ): BalloonCavityAnalysis {
        if (patchWidth <= 0 || patchHeight <= 0 || pixels.size < patchWidth * patchHeight) {
            return BalloonCavityAnalysis(
                backgroundColor = 0xFFFAFAFA.toInt(),
                textColor = 0xFF111111.toInt(),
                cavityLeft = textLeft,
                cavityTop = textTop + topOffsetPx,
                cavityRight = textRight,
                cavityBottom = textBottom + topOffsetPx,
                isUniformBalloon = false
            )
        }

        val relLeft = (textLeft - patchOriginX).coerceIn(0, patchWidth - 1)
        val relTop = (textTop - patchOriginY).coerceIn(0, patchHeight - 1)
        val relRight = (textRight - patchOriginX).coerceIn(relLeft, patchWidth - 1)
        val relBottom = (textBottom - patchOriginY).coerceIn(relTop, patchHeight - 1)

        // 1. Sample 12 perimeter points around the text box to determine median background color
        val midX = (relLeft + relRight) / 2
        val midY = (relTop + relBottom) / 2
        val q1X = relLeft + (relRight - relLeft) / 4
        val q3X = relLeft + ((relRight - relLeft) * 3) / 4

        val sampleCoords = arrayOf(
            intArrayOf(relLeft + 2, relTop + 2),
            intArrayOf(relRight - 2, relTop + 2),
            intArrayOf(relLeft + 2, relBottom - 2),
            intArrayOf(relRight - 2, relBottom - 2),
            intArrayOf(midX, max(0, relTop - 3)),
            intArrayOf(midX, min(patchHeight - 1, relBottom + 3)),
            intArrayOf(max(0, relLeft - 3), midY),
            intArrayOf(min(patchWidth - 1, relRight + 3), midY),
            intArrayOf(q1X, max(0, relTop - 2)),
            intArrayOf(q3X, max(0, relTop - 2)),
            intArrayOf(q1X, min(patchHeight - 1, relBottom + 2)),
            intArrayOf(q3X, min(patchHeight - 1, relBottom + 2))
        )

        val rSamples = IntArray(sampleCoords.size)
        val gSamples = IntArray(sampleCoords.size)
        val bSamples = IntArray(sampleCoords.size)

        for (i in sampleCoords.indices) {
            val sx = sampleCoords[i][0].coerceIn(0, patchWidth - 1)
            val sy = sampleCoords[i][1].coerceIn(0, patchHeight - 1)
            val p = pixels[sy * patchWidth + sx]
            rSamples[i] = (p ushr 16) and 0xFF
            gSamples[i] = (p ushr 8) and 0xFF
            bSamples[i] = p and 0xFF
        }
        rSamples.sort()
        gSamples.sort()
        bSamples.sort()

        val midIdx = sampleCoords.size / 2
        val bgR = rSamples[midIdx]
        val bgG = gSamples[midIdx]
        val bgB = bSamples[midIdx]
        val bgColor = (0xFF shl 24) or (bgR shl 16) or (bgG shl 8) or bgB
        val bgLum = 0.299f * bgR + 0.587f * bgG + 0.114f * bgB

        // Check perimeter uniformity (standard deviation of perimeter luminance)
        var varianceSum = 0f
        for (i in sampleCoords.indices) {
            val sx = sampleCoords[i][0].coerceIn(0, patchWidth - 1)
            val sy = sampleCoords[i][1].coerceIn(0, patchHeight - 1)
            val p = pixels[sy * patchWidth + sx]
            val lum = 0.299f * ((p ushr 16) and 0xFF) + 0.587f * ((p ushr 8) and 0xFF) + 0.114f * (p and 0xFF)
            val diff = lum - bgLum
            varianceSum += diff * diff
        }
        val stdDev = sqrt(varianceSum / sampleCoords.size)
        val isUniformBalloon = stdDev <= 18f

        // 2. Grid-sample inner region to detect genuine text color
        val innerLeft = min(relLeft + 4, relRight)
        val innerRight = max(innerLeft, relRight - 4)
        val innerTop = min(relTop + 4, relBottom)
        val innerBottom = max(innerTop, relBottom - 4)

        var contrastR = 0L
        var contrastG = 0L
        var contrastB = 0L
        var contrastCount = 0

        val stepX = max(1, (innerRight - innerLeft) / 8)
        val stepY = max(1, (innerBottom - innerTop) / 6)

        for (y in innerTop..innerBottom step stepY) {
            val rowOffset = y * patchWidth
            for (x in innerLeft..innerRight step stepX) {
                val p = pixels[rowOffset + x]
                val pr = (p ushr 16) and 0xFF
                val pg = (p ushr 8) and 0xFF
                val pb = p and 0xFF
                val diff = abs(pr - bgR) + abs(pg - bgG) + abs(pb - bgB)
                if (diff > 85) {
                    contrastR += pr
                    contrastG += pg
                    contrastB += pb
                    contrastCount++
                }
            }
        }

        val finalTextColor = if (contrastCount >= 3) {
            val tr = (contrastR / contrastCount).toInt()
            val tg = (contrastG / contrastCount).toInt()
            val tb = (contrastB / contrastCount).toInt()
            (0xFF shl 24) or (tr shl 16) or (tg shl 8) or tb
        } else {
            if (bgLum < 128f) 0xFFEEEEEE.toInt() else 0xFF111111.toInt()
        }

        // 3. Directional ray-casting outward from text box to find the usable speech balloon cavity
        // without crossing the black outline border of the comic balloon
        val textW = max(1, relRight - relLeft)
        val textH = max(1, relBottom - relTop)
        val maxExpandX = min(patchWidth / 2, max(16, (textW * 0.35f).toInt()))
        val maxExpandY = min(patchHeight / 2, max(12, (textH * 0.28f).toInt()))
        val colorTolerance = 36

        fun matchesBackground(x: Int, y: Int): Boolean {
            if (x !in 0 until patchWidth || y !in 0 until patchHeight) return false
            val p = pixels[y * patchWidth + x]
            val pr = (p ushr 16) and 0xFF
            val pg = (p ushr 8) and 0xFF
            val pb = p and 0xFF
            return abs(pr - bgR) <= colorTolerance &&
                abs(pg - bgG) <= colorTolerance &&
                abs(pb - bgB) <= colorTolerance
        }

        var cavLeft = relLeft
        var cavRight = relRight
        var cavTop = relTop
        var cavBottom = relBottom

        if (isUniformBalloon) {
            val yRays = intArrayOf(
                relTop + (textH * 0.25f).toInt(),
                midY,
                relTop + (textH * 0.75f).toInt()
            )
            // Expand left
            for (step in 1..maxExpandX) {
                val candX = relLeft - step
                if (candX < 2) break
                val matchCount = yRays.count { ry -> matchesBackground(candX, ry.coerceIn(0, patchHeight - 1)) }
                if (matchCount >= 2) cavLeft = candX else break
            }
            // Expand right
            for (step in 1..maxExpandX) {
                val candX = relRight + step
                if (candX >= patchWidth - 2) break
                val matchCount = yRays.count { ry -> matchesBackground(candX, ry.coerceIn(0, patchHeight - 1)) }
                if (matchCount >= 2) cavRight = candX else break
            }

            val xRays = intArrayOf(
                relLeft + (textW * 0.25f).toInt(),
                midX,
                relLeft + (textW * 0.75f).toInt()
            )
            // Expand top
            for (step in 1..maxExpandY) {
                val candY = relTop - step
                if (candY < 2) break
                val matchCount = xRays.count { rx -> matchesBackground(rx.coerceIn(0, patchWidth - 1), candY) }
                if (matchCount >= 2) cavTop = candY else break
            }
            // Expand bottom
            for (step in 1..maxExpandY) {
                val candY = relBottom + step
                if (candY >= patchHeight - 2) break
                val matchCount = xRays.count { rx -> matchesBackground(rx.coerceIn(0, patchWidth - 1), candY) }
                if (matchCount >= 2) cavBottom = candY else break
            }

            // Inset by 3px from any detected outline border so we never erase the comic artist's ink line
            cavLeft = min(relLeft, cavLeft + 3)
            cavRight = max(relRight, cavRight - 3)
            cavTop = min(relTop, cavTop + 3)
            cavBottom = max(relBottom, cavBottom - 3)
        }

        return BalloonCavityAnalysis(
            backgroundColor = bgColor,
            textColor = finalTextColor,
            cavityLeft = patchOriginX + cavLeft,
            cavityTop = patchOriginY + cavTop + topOffsetPx,
            cavityRight = patchOriginX + cavRight,
            cavityBottom = patchOriginY + cavBottom + topOffsetPx,
            isUniformBalloon = isUniformBalloon
        )
    }
}

class OcrEngine(
    private val enableUniformCrop: Boolean = true,
    private val enableShiftReuse: Boolean = true
) {

    companion object {
        private const val TAG = "OcrEngine"
    }

    private val isClosed = AtomicBoolean(false)

    // Lazy delegates with explicit isInitialized() checks to avoid instantiating models during cleanup
    private val latinDelegate = lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val japaneseDelegate = lazy { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }
    private val koreanDelegate = lazy { TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build()) }
    private val chineseDelegate = lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }

    private val latinRecognizer get() = latinDelegate.value
    private val japaneseRecognizer get() = japaneseDelegate.value
    private val koreanRecognizer get() = koreanDelegate.value
    private val chineseRecognizer get() = chineseDelegate.value

    private val nativeLock = Any()
    private var nativeTasks = 0
    private val nativePermit = kotlinx.coroutines.sync.Semaphore(1)
    // One exact cropped-input result, no retained bitmap or disk storage.
    private val shiftedOcr = ShiftedOcrReuse<Text>()
    internal val shiftedOcrHits = java.util.concurrent.atomic.AtomicInteger()

    suspend fun recognizeText(
        bitmap: Bitmap,
        language: String, // "auto", "en", "ja", "ko", "zh"
        topOffsetPx: Int,
        readingMode: String = "novel", // "novel" or "manga"
        recycleInputOnComplete: Boolean = false,
        parentLease: CompletionLease? = null,
        recoverEmptyVision: Boolean = false
    ): OcrResult {
        parentLease?.retain()
        val lease = CompletionLease {
            if (recycleInputOnComplete && !bitmap.isRecycled) bitmap.recycle()
            parentLease?.finish()
        }
        return try {
            withContext(Dispatchers.Default) {
                // Only the recovery route has already lost a Vision page. Keep small
                // type at capture resolution here, without an extra recognizer pass.
                val rescue = recoverEmptyVision && language == "en"
                val nativeRecovery = recoverEmptyVision && readingMode == "manga" &&
                    (language == "en" || language == "auto")
                var initial = recognizeOwned(bitmap, language, topOffsetPx, readingMode, lease,
                    nativeSize = nativeRecovery)
                // Small Latin dialogue can disappear completely after downsampling.
                // Retry only an empty manga scan, keeping successful scans and Vision
                // recovery unchanged. Auto still tries other scripts if Latin is empty.
                if (initial === OcrResult.Empty && readingMode == "manga" && !nativeRecovery &&
                    (language == "en" || language == "auto")) {
                    coroutineContext.ensureActive()
                    val start = System.nanoTime()
                    initial = recognizeOwned(bitmap, language, topOffsetPx, readingMode, lease, nativeSize = true)
                    coroutineContext[PageTrace]?.record("ocr_native_retry", start)
                }
                if (initial !== OcrResult.Empty || (language != "auto" && !rescue)) return@withContext initial
                // Auto historically used Latin only. Only retry an empty result. Never
                // override the reader's language or run several native tasks at once.
                // For failed Vision only, compare the bounded rescue candidates:
                // the Korean model can hallucinate Hangul on Japanese pages.
                // Normal auto and explicitly selected OCR keep their existing path.
                var best: OcrResult.Success? = null
                var bestScore = 0
                var failure: OcrResult.Failure? = null
                for (script in AutoScript.retryOrder) {
                    coroutineContext.ensureActive()
                    val start = System.nanoTime()
                    val attempt = recognizeOwned(bitmap, script, topOffsetPx, readingMode, lease, nativeSize = rescue)
                    val matches = (attempt as? OcrResult.Success)?.candidates?.filter {
                        AutoScript.matches(script, it.text)
                    }.orEmpty()
                    val score = AutoScript.evidence(script, matches.map { it.text })
                    coroutineContext[PageTrace]?.record("ocr_retry", start, "lang=$script count=${matches.size} evidence=$score")
                    if (matches.isNotEmpty()) {
                        if (!rescue) return@withContext OcrResult.Success(matches)
                        if (score > bestScore) {
                            best = OcrResult.Success(matches, script)
                            bestScore = score
                        }
                    }
                    if (attempt is OcrResult.Failure) {
                        if (!rescue) return@withContext attempt
                        if (failure == null) failure = attempt
                    }
                }
                best ?: failure ?: initial
            }
        } finally {
            lease.finish()
        }
    }

    private suspend fun recognizeOwned(
        bitmap: Bitmap,
        language: String,
        topOffsetPx: Int,
        readingMode: String,
        lease: CompletionLease,
        nativeSize: Boolean = false,
        allowCrop: Boolean = true
    ): OcrResult {
        if (isClosed.get()) return OcrResult.Failure(IllegalStateException("OcrEngine is closed"))
        if (bitmap.isRecycled) return OcrResult.Failure(IllegalStateException("Input bitmap already recycled"))

        val isNovel = readingMode == "novel"

        // Scale setup: novels need full 1.0x resolution for small font accuracy; manga dialogues use 0.5x
        val scale = if (isNovel || nativeSize) 1.0f else 0.5f
        val scaledWidth = max(10, (bitmap.width * scale).roundToInt())
        val scaledHeight = max(10, (bitmap.height * scale).roundToInt())

        val trace = kotlin.coroutines.coroutineContext[PageTrace]
        val begin = System.nanoTime()
        nativePermit.acquire()
        var taskBitmap: Bitmap? = null
        var cropX = 0
        var cropY = 0
        var croppedInput = false
        var cropKey: UniformOcrCrop.Fingerprint? = null
        var registered = false
        val finished = AtomicBoolean(false)
        lease.retain()
        val finishNative = {
            if (finished.compareAndSet(false, true)) {
                taskBitmap?.takeIf { it !== bitmap && !it.isRecycled }?.recycle()
                lease.finish()
                synchronized(nativeLock) {
                    if (registered) nativeTasks--
                    if (isClosed.get() && nativeTasks == 0) closeRecognizers()
                }
                nativePermit.release()
            }
        }
        val visionText: Text = try {
            val recognizer = synchronized(nativeLock) {
                check(!isClosed.get()) { "OCR engine closed" }
                check(!bitmap.isRecycled) { "Input bitmap already recycled" }
                selectRecognizer(language).also {
                    nativeTasks++
                    registered = true
                }
            }
            val scaled = if (scale == 1.0f) {
                bitmap
            } else {
                Bitmap.createScaledBitmap(bitmap, scaledWidth, scaledHeight, true)
            }
            taskBitmap = scaled
            // The candidate keeps the same scale and all non-white pixels.
            // Do not alter novel OCR or the full-resolution language rescue.
            // Japanese and other non-Latin models keep the original input: the paired
            // benchmark demonstrated a Japanese exact-match regression after cropping.
            if (enableUniformCrop && allowCrop && !isNovel && !nativeSize &&
                language.lowercase() in setOf("en", "english") &&
                scaledWidth >= 256 && scaledHeight >= 256 &&
                scaled.getPixel(0, 0) == -1 &&
                scaled.getPixel(scaledWidth - 1, 0) == -1 &&
                scaled.getPixel(0, scaledHeight - 1) == -1 &&
                scaled.getPixel(scaledWidth - 1, scaledHeight - 1) == -1) {
                val cropStart = System.nanoTime()
                val pixelBuffer = IntArray(scaledWidth * scaledHeight)
                scaled.getPixels(pixelBuffer, 0, scaledWidth, 0, 0, scaledWidth, scaledHeight)
                val crop = UniformOcrCrop.plan(pixelBuffer, scaledWidth, scaledHeight)
                if (crop != null) {
                    if (enableShiftReuse) {
                        cropKey = UniformOcrCrop.fingerprint(pixelBuffer, scaledWidth, crop)
                    }
                    val cropped = Bitmap.createBitmap(scaled, crop.left, crop.top, crop.width, crop.height)
                    taskBitmap = cropped
                    cropX = crop.left
                    cropY = crop.top
                    croppedInput = true
                    if (scaled !== bitmap && scaled !== cropped) scaled.recycle()
                    trace?.record("ocr_crop", cropStart, "width=${crop.width} height=${crop.height}")
                }
            }
            trace?.record("ocr_prepare", begin, "native=${if (scale == 1f) 1 else 0}")
            val ocrStart = System.nanoTime()
            val key = cropKey
            val reused = key?.let { synchronized(nativeLock) {
                if (isClosed.get()) null else shiftedOcr.find(it, cropX, cropY)
            } }
            if (reused != null) {
                // Raw recognition coordinates are crop-local. Grouping and
                // cavity/color analysis below still use this frame and its offset.
                shiftedOcrHits.incrementAndGet()
                finishNative()
                trace?.record("ocr_shift_cache", ocrStart)
                reused
            } else {
                val fresh = try { processImageCancellable(recognizer, checkNotNull(taskBitmap), finishNative) }
                finally { trace?.record("ocr", ocrStart) }
                if (key != null && fresh.text.isNotBlank() && fresh.text.length <= 8192 &&
                    fresh.textBlocks.size <= 128) {
                    synchronized(nativeLock) {
                        if (!isClosed.get()) shiftedOcr.put(key, cropX, cropY, fresh)
                    }
                }
                fresh
            }
        } catch (e: CancellationException) {
            if (!registered) {
                finishNative()
            }
            throw e
        } catch (e: Exception) {
            finishNative()
            return OcrResult.Failure(e)
        }
        if (isClosed.get()) return OcrResult.Failure(IllegalStateException("OCR engine closed"))
        return run {
            val groupingStart = System.nanoTime()
            val candidates = mutableListOf<BubbleCandidate>()
            val invScale = 1f / scale
            val isRtl = (readingMode == "manga" || language.lowercase() in listOf("ja", "japanese", "zh", "chinese", "ko", "korean"))

            if (isNovel) {
                // Novel Mode: Collect all valid lines across the screen and cluster them into unified paragraphs
                val allValidLines = mutableListOf<Text.Line>()
                for (block in visionText.textBlocks) {
                    val blockText = block.text.trim()
                    if (isExcludedUiText(blockText)) continue
                    for (line in block.lines) {
                        val lineText = line.text.trim()
                        if (lineText.isNotEmpty() && !isExcludedUiText(lineText)) {
                            allValidLines.add(line)
                        }
                    }
                }

                // Sort lines by column and reading order (RTL for manga/Japanese, LTR for Western)
                sortLinesByReadingOrder(allValidLines, isRtl)

                val paragraphs = clusterLinesIntoParagraphs(allValidLines, scaledWidth, scaledHeight)
                for (para in paragraphs) {
                    val origLeft = (para.bounds.left * invScale).roundToInt()
                    val origTop = (para.bounds.top * invScale).roundToInt() + topOffsetPx
                    val origRight = (para.bounds.right * invScale).roundToInt()
                    val origBottom = (para.bounds.bottom * invScale).roundToInt() + topOffsetPx

                    val adjustedRect = Rect(
                        max(0, origLeft),
                        max(0, origTop),
                        min(bitmap.width, origRight),
                        origBottom
                    )

                    val analysis = analyzeBubbleAndCavity(
                        bitmap = bitmap,
                        left = max(0, origLeft),
                        top = max(0, origTop - topOffsetPx),
                        right = min(bitmap.width, origRight),
                        bottom = min(bitmap.height, origBottom - topOffsetPx),
                        topOffsetPx = topOffsetPx,
                        expandCavity = false
                    )

                    candidates.add(
                        BubbleCandidate(
                            bounds = adjustedRect,
                            text = para.text,
                            originalLineHeight = para.originalLineHeight * invScale,
                            lineCount = para.lineCount,
                            backgroundColor = analysis.backgroundColor,
                            textColor = analysis.textColor,
                            cavityLeft = analysis.cavityLeft,
                            cavityTop = analysis.cavityTop,
                            cavityRight = analysis.cavityRight,
                            cavityBottom = analysis.cavityBottom,
                            isUniformBalloon = analysis.isUniformBalloon
                        )
                    )
                }
            } else {
                // Manga Mode: Cluster lines into dialogue bubbles, then sort bubbles in RTL reading order
                val rawBubbles = mutableListOf<BubbleCandidate>()
                for (block in visionText.textBlocks) {
                    val blockText = block.text.trim()
                    if (isExcludedUiText(blockText)) continue

                    val validLines = block.lines.filter {
                        val t = it.text.trim()
                        t.isNotEmpty() && !isExcludedUiText(t)
                    }.toMutableList()
                    if (validLines.isEmpty()) continue

                    // Sort dialogue lines in RTL reading order for Japanese/Asian vertical/bubble text
                    sortLinesByReadingOrder(validLines, isRtl)

                    val clustered = clusterLinesIntoBubbles(validLines, scaledWidth, scaledHeight)
                    for (c in clustered) {
                        val origLeft = ((c.bounds.left + cropX) * invScale).roundToInt()
                        val origTop = ((c.bounds.top + cropY) * invScale).roundToInt() + topOffsetPx
                        val origRight = ((c.bounds.right + cropX) * invScale).roundToInt()
                        val origBottom = ((c.bounds.bottom + cropY) * invScale).roundToInt() + topOffsetPx

                        val adjustedRect = Rect(
                            max(0, origLeft),
                            max(0, origTop),
                            min(bitmap.width, origRight),
                            origBottom
                        )

                        val analysis = analyzeBubbleAndCavity(
                            bitmap = bitmap,
                            left = max(0, origLeft),
                            top = max(0, origTop - topOffsetPx),
                            right = min(bitmap.width, origRight),
                            bottom = min(bitmap.height, origBottom - topOffsetPx),
                            topOffsetPx = topOffsetPx,
                            expandCavity = true
                        )

                        rawBubbles.add(
                            BubbleCandidate(
                                bounds = adjustedRect,
                                text = c.text,
                                originalLineHeight = c.originalLineHeight * invScale,
                                lineCount = c.lineCount,
                                backgroundColor = analysis.backgroundColor,
                                textColor = analysis.textColor,
                                cavityLeft = analysis.cavityLeft,
                                cavityTop = analysis.cavityTop,
                                cavityRight = analysis.cavityRight,
                                cavityBottom = analysis.cavityBottom,
                                isUniformBalloon = analysis.isUniformBalloon
                            )
                        )
                    }
                }

                if (rawBubbles.size > 1) {
                    val sortedBoxes = GeometricReadingOrder.sortBoxes(
                        rawBubbles.map {
                            GeometricReadingOrder.Box(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom, it.text, it)
                        },
                        isRtl = true
                    )
                    candidates.addAll(sortedBoxes.map { it.tag as BubbleCandidate })
                } else {
                    candidates.addAll(rawBubbles)
                }
            }

            trace?.record("grouping", groupingStart, "count=${candidates.size}")
            if (candidates.isEmpty()) {
                // An empty cropped recognition is never accepted as authoritative.
                if (cropX != 0 || cropY != 0 || croppedInput) {
                    recognizeOwned(bitmap, language, topOffsetPx, readingMode, lease, nativeSize, allowCrop = false)
                } else OcrResult.Empty
            } else {
                OcrResult.Success(candidates)
            }
        }
    }

    private fun selectRecognizer(language: String) = when (language.lowercase()) {
        "ja", "japanese" -> japaneseRecognizer
        "ko", "korean" -> koreanRecognizer
        "zh", "chinese" -> chineseRecognizer
        else -> latinRecognizer
    }

    /**
     * Executes ML Kit task using suspendCancellableCoroutine.
     * onComplete callback is guaranteed to fire when ML Kit has finished with the image,
     * protecting against premature bitmap recycling if coroutine is cancelled.
     */
    suspend fun processImageCancellable(
        recognizer: com.google.mlkit.vision.text.TextRecognizer,
        bitmap: Bitmap,
        onComplete: () -> Unit
    ): Text = suspendCancellableCoroutine { cont ->
        if (bitmap.isRecycled) {
            onComplete()
            cont.resumeWithException(IllegalStateException("Bitmap already recycled before OCR"))
            return@suspendCancellableCoroutine
        }

        try {
            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val task = recognizer.process(inputImage)

            task.addOnCompleteListener { completed ->
                onComplete()
                if (cont.isActive) {
                    if (completed.isSuccessful) cont.resume(completed.result)
                    else cont.resumeWithException(completed.exception ?: IllegalStateException("OCR task cancelled"))
                }
            }
        } catch (e: Throwable) {
            onComplete()
            if (cont.isActive) {
                cont.resumeWithException(e)
            }
        }
    }

    fun sortLineRectsByReadingOrder(lines: MutableList<LineRect>, isRtl: Boolean = false) {
        if (lines.size <= 1) return
        val boxes = lines.map { GeometricReadingOrder.Box(it.left, it.top, it.right, it.bottom, it.text, it) }
        val sorted = GeometricReadingOrder.sortBoxes(boxes, isRtl)
        lines.clear()
        lines.addAll(sorted.map { it.tag as LineRect })
    }

    fun sortLinesByReadingOrder(lines: MutableList<Text.Line>, isRtl: Boolean = false) {
        if (lines.size <= 1) return
        val boxes = lines.map { line ->
            val box = line.boundingBox ?: Rect()
            GeometricReadingOrder.Box(box.left, box.top, box.right, box.bottom, line.text, line)
        }
        val sorted = GeometricReadingOrder.sortBoxes(boxes, isRtl)
        lines.clear()
        lines.addAll(sorted.map { it.tag as Text.Line })
    }

    /**
     * Fast bulk pixel patch extraction + speech balloon cavity detection.
     * Extracts a single regional `IntArray` via `bitmap.getPixels` instead of puluhan JNI `getPixel` calls.
     */
    fun analyzeBubbleAndCavity(
        bitmap: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        topOffsetPx: Int = 0,
        expandCavity: Boolean = true
    ): BalloonCavityAnalysis {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0 || right <= left || bottom <= top) {
            return BalloonCavityAnalysis(
                backgroundColor = 0xFFFAFAFA.toInt(),
                textColor = 0xFF111111.toInt(),
                cavityLeft = left,
                cavityTop = top + topOffsetPx,
                cavityRight = right,
                cavityBottom = bottom + topOffsetPx,
                isUniformBalloon = false
            )
        }

        val boxW = right - left
        val boxH = bottom - top
        val padX = if (expandCavity) max(12, (boxW * 0.35f).toInt()) else 6
        val padY = if (expandCavity) max(10, (boxH * 0.28f).toInt()) else 6

        val patchLeft = (left - padX).coerceIn(0, bitmap.width - 1)
        val patchTop = (top - padY).coerceIn(0, bitmap.height - 1)
        val patchRight = (right + padX).coerceIn(patchLeft + 1, bitmap.width)
        val patchBottom = (bottom + padY).coerceIn(patchTop + 1, bitmap.height)
        val patchW = patchRight - patchLeft
        val patchH = patchBottom - patchTop

        return try {
            val pixels = IntArray(patchW * patchH)
            bitmap.getPixels(pixels, 0, patchW, patchLeft, patchTop, patchW, patchH)
            val raw = BalloonCavityDetector.analyzePatch(
                pixels = pixels,
                patchWidth = patchW,
                patchHeight = patchH,
                patchOriginX = patchLeft,
                patchOriginY = patchTop,
                textLeft = left,
                textTop = top,
                textRight = right,
                textBottom = bottom,
                topOffsetPx = topOffsetPx
            )
            if (!expandCavity) {
                raw.copy(
                    cavityLeft = left,
                    cavityTop = top + topOffsetPx,
                    cavityRight = right,
                    cavityBottom = bottom + topOffsetPx
                )
            } else {
                raw
            }
        } catch (e: Exception) {
            BalloonCavityAnalysis(
                backgroundColor = 0xFFFAFAFA.toInt(),
                textColor = 0xFF111111.toInt(),
                cavityLeft = left,
                cavityTop = top + topOffsetPx,
                cavityRight = right,
                cavityBottom = bottom + topOffsetPx,
                isUniformBalloon = false
            )
        }
    }

    /**
     * Multi-point background color sampling preserved for backwards compatibility.
     */
    fun sampleBackgroundColor(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Pair<Int, Int> {
        val analysis = analyzeBubbleAndCavity(bitmap, left, top, right, bottom, topOffsetPx = 0, expandCavity = false)
        return Pair(analysis.backgroundColor, analysis.textColor)
    }

    fun clusterLinesIntoParagraphs(
        lines: List<Text.Line>,
        maxWidth: Int,
        maxHeight: Int
    ): List<BubbleCandidate> {
        if (lines.isEmpty()) return emptyList()

        val rects = lines.mapNotNull { line ->
            val box = line.boundingBox ?: return@mapNotNull null
            val clean = line.text.trim()
            if (clean.isEmpty()) null else LineRect(box.left, box.top, box.right, box.bottom, clean)
        }
        return clusterLineRectsIntoParagraphs(rects, maxWidth, maxHeight)
    }

    fun clusterLineRectsIntoParagraphs(
        lines: List<LineRect>,
        maxWidth: Int,
        maxHeight: Int
    ): List<BubbleCandidate> {
        if (lines.isEmpty()) return emptyList()

        val result = mutableListOf<BubbleCandidate>()
        var currentRect: Rect? = null
        val currentText = StringBuilder()
        var currentLineCount = 0
        var lastLineBottom = 0
        var avgLineHeightSum = 0f

        for (line in lines) {
            val cleanText = line.text.trim()
            if (cleanText.isEmpty()) continue
            val lineBox = Rect(line.left, line.top, line.right, line.bottom)

            if (currentRect == null) {
                currentRect = Rect(lineBox)
                currentText.append(cleanText)
                currentLineCount = 1
                lastLineBottom = lineBox.bottom
                avgLineHeightSum = lineBox.height().toFloat()
            } else {
                val verticalGap = lineBox.top - lastLineBottom
                val avgLineHeight = avgLineHeightSum / currentLineCount

                // Strict Column Check: Lines in the same column must overlap horizontally or share margin
                val overlap = min(currentRect.right, lineBox.right) - max(currentRect.left, lineBox.left)
                val minWidth = min(currentRect.width(), lineBox.width())
                val isAligned = abs(currentRect.left - lineBox.left) < 50
                val isSameColumn = (overlap >= minWidth * 0.30f) || isAligned

                // Typographic check: Headlines or large banners should NOT be merged into regular body paragraphs!
                val heightRatio = lineBox.height().toFloat() / max(1f, avgLineHeight)
                val isSimilarFontSize = heightRatio in 0.65f..1.50f

                // Paragraph gap check: normal line spacing in web novel is <= avgLineHeight * 1.85f
                val isSameParagraph = isSameColumn && isSimilarFontSize && (verticalGap <= avgLineHeight * 1.85f) && (verticalGap >= -avgLineHeight * 0.4f)

                if (isSameParagraph) {
                    currentRect.union(lineBox)
                    // If previous line ended with hyphen, join smoothly
                    if (currentText.endsWith("-")) {
                        currentText.deleteCharAt(currentText.length - 1)
                        currentText.append(cleanText)
                    } else {
                        currentText.append(" ").append(cleanText)
                    }
                    currentLineCount++
                    lastLineBottom = lineBox.bottom
                    avgLineHeightSum += lineBox.height().toFloat()
                } else {
                    val finalAvgHeight = avgLineHeightSum / max(1, currentLineCount)
                    result.add(
                        BubbleCandidate(
                            bounds = clampRect(currentRect, maxWidth, maxHeight),
                            text = currentText.toString().trim(),
                            originalLineHeight = finalAvgHeight,
                            lineCount = currentLineCount
                        )
                    )
                    currentRect = Rect(lineBox)
                    currentText.clear().append(cleanText)
                    currentLineCount = 1
                    lastLineBottom = lineBox.bottom
                    avgLineHeightSum = lineBox.height().toFloat()
                }
            }
        }

        currentRect?.let {
            val str = currentText.toString().trim()
            if (str.isNotEmpty()) {
                val finalAvgHeight = avgLineHeightSum / max(1, currentLineCount)
                result.add(
                    BubbleCandidate(
                        bounds = clampRect(it, maxWidth, maxHeight),
                        text = str,
                        originalLineHeight = finalAvgHeight,
                        lineCount = currentLineCount
                    )
                )
            }
        }

        return result
    }

    fun clusterLinesIntoBubbles(
        lines: List<Text.Line>,
        maxWidth: Int,
        maxHeight: Int
    ): List<BubbleCandidate> {
        if (lines.isEmpty()) return emptyList()

        val rects = lines.mapNotNull { line ->
            val box = line.boundingBox ?: return@mapNotNull null
            val clean = line.text.trim()
            if (clean.isEmpty()) null else LineRect(box.left, box.top, box.right, box.bottom, clean)
        }
        return clusterLineRectsIntoBubbles(rects, maxWidth, maxHeight)
    }

    fun clusterLineRectsIntoBubbles(
        lines: List<LineRect>,
        maxWidth: Int,
        maxHeight: Int
    ): List<BubbleCandidate> {
        if (lines.isEmpty()) return emptyList()

        val result = mutableListOf<BubbleCandidate>()
        var currentRect: Rect? = null
        val currentText = StringBuilder()
        var currentLineCount = 0

        for (line in lines) {
            val cleanText = line.text.trim()
            if (cleanText.isEmpty()) continue
            val lineBox = Rect(line.left, line.top, line.right, line.bottom)

            if (currentRect == null) {
                currentRect = Rect(lineBox)
                currentText.append(cleanText)
                currentLineCount = 1
            } else {
                val verticalGap = lineBox.top - currentRect.bottom
                val horizontalOverlap = min(currentRect.right, lineBox.right) - max(currentRect.left, lineBox.left)
                val avgLineHeight = (currentRect.height() / max(1, currentLineCount) + lineBox.height()) / 2

                if (verticalGap <= avgLineHeight * 1.6 && horizontalOverlap > -lineBox.width() * 0.35) {
                    currentRect.union(lineBox)
                    currentText.append(" ").append(cleanText)
                    currentLineCount++
                } else {
                    val avgHeight = currentRect.height().toFloat() / max(1, currentLineCount)
                    result.add(
                        BubbleCandidate(
                            bounds = clampRect(currentRect, maxWidth, maxHeight),
                            text = currentText.toString().trim(),
                            originalLineHeight = avgHeight,
                            lineCount = currentLineCount
                        )
                    )
                    currentRect = Rect(lineBox)
                    currentText.clear().append(cleanText)
                    currentLineCount = 1
                }
            }
        }

        currentRect?.let {
            val str = currentText.toString().trim()
            if (str.isNotEmpty()) {
                val avgHeight = it.height().toFloat() / max(1, currentLineCount)
                result.add(
                    BubbleCandidate(
                        bounds = clampRect(it, maxWidth, maxHeight),
                        text = str,
                        originalLineHeight = avgHeight,
                        lineCount = currentLineCount
                    )
                )
            }
        }

        return result
    }

    private fun clampRect(rect: Rect, maxWidth: Int, maxHeight: Int): Rect {
        return Rect(
            max(0, rect.left),
            max(0, rect.top),
            min(maxWidth, rect.right),
            min(maxHeight, rect.bottom)
        )
    }

    fun isExcludedUiText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed.length == 1 && !trimmed[0].isLetter()) return true

        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("www.", ignoreCase = true) ||
            trimmed.contains(".com", ignoreCase = true) ||
            trimmed.contains(".net", ignoreCase = true) ||
            trimmed.contains(".org", ignoreCase = true) ||
            trimmed.contains(".io", ignoreCase = true) ||
            trimmed.contains(".html", ignoreCase = true)
        ) return true

        if (trimmed.matches(Regex("""^\d+\s*/\s*\d+$"""))) return true
        if (trimmed.matches(Regex("""^[\d\s:%.,+\-#]+$"""))) return true

        val lower = trimmed.lowercase()
        if (lower in listOf(
                "brave", "tab", "tabs", "bookmark", "bookmarks", "download", "settings", "share",
                "advertisement", "sponsored", "adchoices", "إعلان", "اعلان"
            )
        ) {
            return true
        }

        return false
    }

    /**
     * Closes ONLY initialized recognizers to avoid triggering lazy instantiation of unneeded models.
     */
    fun close() = synchronized(nativeLock) {
        isClosed.set(true)
        shiftedOcr.clear()
        if (nativeTasks == 0) closeRecognizers()
    }

    private fun closeRecognizers() {
        if (latinDelegate.isInitialized()) {
            try { latinRecognizer.close() } catch (ignored: Exception) {}
        }
        if (japaneseDelegate.isInitialized()) {
            try { japaneseRecognizer.close() } catch (ignored: Exception) {}
        }
        if (koreanDelegate.isInitialized()) {
            try { koreanRecognizer.close() } catch (ignored: Exception) {}
        }
        if (chineseDelegate.isInitialized()) {
            try { chineseRecognizer.close() } catch (ignored: Exception) {}
        }
    }
}
